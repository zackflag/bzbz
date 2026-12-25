package blbl.cat3399.feature.video

import android.content.Context
import blbl.cat3399.BlblApp
import blbl.cat3399.R
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.api.BiliApiException
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.ui.AppToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

sealed interface VideoCardDismissBehavior {
    data object LocalNotInterested : VideoCardDismissBehavior

    data object DeleteHistory : VideoCardDismissBehavior

    data object DeleteToView : VideoCardDismissBehavior

    data class DeleteFavFolderItem(
        val mediaId: Long,
    ) : VideoCardDismissBehavior
}

class VideoCardActionController(
    private var context: Context,
    private var scope: CoroutineScope,
    private val dismissBehavior: VideoCardDismissBehavior,
    private val onOpenDetail: (VideoCard, Int) -> Unit,
    private val onOpenUp: (VideoCard) -> Unit,
    private val onCardRemoved: (String) -> Unit = {},
    private val onCardRestored: ((VideoCard, Int) -> Unit)? = null,
    private val longPressActionProvider: () -> String = { BiliClient.prefs.videoCardLongPressAction },
) : VideoCardActionDelegate {
    private val inFlightActionKeys = HashSet<String>()
    @Volatile
    private var lastLocalDismissed: VideoCardVisibilityFilter.DismissedCardEntry? = null
    private val cancelledDislikeKeys: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val pendingDislikeJobs = ConcurrentHashMap<String, Job>()
    private val dislikeTokens = ConcurrentHashMap<String, Any>()

    fun updateScope(
        context: Context,
        scope: CoroutineScope,
    ) {
        this.context = context
        this.scope = scope
    }

    override fun resolveLongPressAction(
        card: VideoCard,
        position: Int,
    ): VideoCardConfiguredLongPressAction = VideoCardConfiguredLongPressAction.fromPref(longPressActionProvider())

    override fun manualActions(
        card: VideoCard,
        position: Int,
    ): List<VideoCardQuickAction> {
        return buildList {
            add(VideoCardQuickAction.watchLater(context.getString(R.string.video_card_action_watch_later)))
            add(VideoCardQuickAction.openDetail(context.getString(R.string.video_card_action_open_detail)))
            add(VideoCardQuickAction.openUp(context.getString(R.string.video_card_action_open_up)))
            add(VideoCardQuickAction.dismiss(context.getString(dismissActionLabelRes())))
            if (dismissBehavior == VideoCardDismissBehavior.LocalNotInterested &&
                onCardRestored != null &&
                lastLocalDismissed != null
            ) {
                add(VideoCardQuickAction.undoDismiss("撤销上次不感兴趣"))
            }
        }
    }

    override fun onActionSelected(
        card: VideoCard,
        position: Int,
        action: VideoCardQuickAction,
    ) {
        when (action.id) {
            VideoCardQuickActionId.WATCH_LATER -> addToWatchLater(card)
            VideoCardQuickActionId.OPEN_DETAIL -> openDetail(card, position)
            VideoCardQuickActionId.OPEN_UP -> onOpenUp(card)
            VideoCardQuickActionId.DISMISS -> dismissCard(card, position)
            VideoCardQuickActionId.UNDO_DISMISS -> undoLastDismiss()
        }
    }

    private fun openDetail(
        card: VideoCard,
        position: Int,
    ) {
        if (!card.hasVideoDetailIdentity()) {
            AppToast.show(context, context.getString(R.string.video_card_action_open_detail_unsupported))
            return
        }
        onOpenDetail(card, position)
    }

    private fun addToWatchLater(card: VideoCard) {
        val safeBvid = card.bvid.trim()
        val safeAid = card.aid?.takeIf { it > 0L }
        if (safeBvid.isBlank() && safeAid == null) {
            AppToast.show(context, context.getString(R.string.video_card_action_missing_video_id))
            return
        }
        val actionKey = buildActionKey(card = card, suffix = "watch_later")
        if (!markInFlight(actionKey)) return

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    BiliApi.toViewAdd(
                        bvid = safeBvid.takeIf { it.isNotBlank() },
                        aid = safeAid,
                    )
                }
                AppToast.show(context, context.getString(R.string.video_card_action_watch_later_done))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLog.w("VideoCardAction", "watch later failed bvid=$safeBvid aid=$safeAid", t)
                AppToast.show(context, errorMessage(t))
            } finally {
                clearInFlight(actionKey)
            }
        }
    }

    private fun undoLastDismiss() {
        val restored = lastLocalDismissed
        if (restored == null) {
            AppToast.show(context, "暂无可撤销的不感兴趣记录")
            return
        }
        lastLocalDismissed = null
        cancelledDislikeKeys.add(restored.stableKey)
        dislikeTokens.remove(restored.stableKey)
        pendingDislikeJobs.remove(restored.stableKey)?.cancel()
        clearInFlight(buildActionKey(card = restored.card, suffix = "not_interested"))
        VideoCardVisibilityFilter.unhide(restored.stableKey)
        onCardRestored?.invoke(restored.card, restored.position)
        AppToast.show(context, "已撤销不感兴趣：${restored.card.title.take(18)}")
    }

    private fun dismissCard(card: VideoCard, position: Int) {
        when (dismissBehavior) {
            VideoCardDismissBehavior.LocalNotInterested -> {
                val actionKey = buildActionKey(card = card, suffix = "not_interested")
                if (!markInFlight(actionKey)) return

                val stableKey = card.stableKey()
                cancelledDislikeKeys.remove(stableKey)
                VideoCardVisibilityFilter.hide(stableKey)
                if (onCardRestored != null) {
                    lastLocalDismissed =
                        VideoCardVisibilityFilter.DismissedCardEntry(
                            card = card,
                            position = position.coerceAtLeast(0),
                            stableKey = stableKey,
                        )
                }
                onCardRemoved(stableKey)
                val hint =
                    if (onCardRestored != null) {
                        "已标记不感兴趣（长按卡片可撤销）"
                    } else {
                        context.getString(R.string.video_card_action_not_interested_done)
                    }
                AppToast.show(context, hint)

                // Run on app-scoped IO so switching tabs within 4s does not silently drop feedback.
                val shouldDelay = onCardRestored != null
                val token = Any()
                dislikeTokens[stableKey] = token
                val job =
                    BlblApp.launchIo {
                        try {
                            if (shouldDelay) {
                                delay(4_000L)
                                if (cancelledDislikeKeys.remove(stableKey)) return@launchIo
                                // Undo window expired: clear undo offer once feedback is dispatched.
                                if (lastLocalDismissed?.stableKey == stableKey) {
                                    lastLocalDismissed = null
                                }
                            }
                            BiliApi.videoFeedbackDislike(card)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            AppLog.w("VideoCardAction", "report not interested failed stableKey=$stableKey", t)
                        } finally {
                            if (dislikeTokens.remove(stableKey, token)) {
                                cancelledDislikeKeys.remove(stableKey)
                                pendingDislikeJobs.remove(stableKey)
                                clearInFlight(actionKey)
                            }
                        }
                    }
                if (dislikeTokens[stableKey] === token) {
                    pendingDislikeJobs[stableKey] = job
                }
            }

            else -> {
                val actionKey = buildActionKey(card = card, suffix = "dismiss")
                if (!markInFlight(actionKey)) return

                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            when (val behavior = dismissBehavior) {
                                VideoCardDismissBehavior.DeleteHistory -> {
                                    BiliApi.historyDelete(kid = buildHistoryKid(card))
                                }

                                VideoCardDismissBehavior.DeleteToView -> {
                                    BiliApi.toViewDelete(aid = resolveAid(card))
                                }

                                is VideoCardDismissBehavior.DeleteFavFolderItem -> {
                                    val aid = resolveAid(card)
                                    BiliApi.favResourceDelete(
                                        aid = aid,
                                        mediaId = behavior.mediaId,
                                    )
                                }

                                VideoCardDismissBehavior.LocalNotInterested -> Unit
                            }
                        }
                        onCardRemoved(card.stableKey())
                        AppToast.show(context, context.getString(R.string.video_card_action_delete_done))
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        AppLog.w("VideoCardAction", "delete failed key=${card.stableKey()} behavior=$dismissBehavior", t)
                        AppToast.show(context, errorMessage(t))
                    } finally {
                        clearInFlight(actionKey)
                    }
                }
            }
        }
    }

    private suspend fun resolveAid(card: VideoCard): Long {
        card.aid?.takeIf { it > 0L }?.let { return it }
        val bvid = card.bvid.trim().takeIf { it.isNotBlank() } ?: throw BiliApiException(apiCode = -400, apiMessage = "missing_video_id")
        return BiliApi.videoDetail(bvid).aid?.takeIf { it > 0L }
            ?: throw BiliApiException(apiCode = -400, apiMessage = "missing_video_id")
    }

    private suspend fun buildHistoryKid(card: VideoCard): String {
        return when (card.business?.trim()) {
            "archive" -> "archive_${resolveAid(card)}"
            "pgc" -> {
                val seasonId = card.seasonId?.takeIf { it > 0L } ?: throw BiliApiException(apiCode = -400, apiMessage = "missing_history_kid")
                "pgc_$seasonId"
            }

            else -> throw BiliApiException(apiCode = -400, apiMessage = "missing_history_kid")
        }
    }

    private fun dismissActionLabelRes(): Int {
        return when (dismissBehavior) {
            VideoCardDismissBehavior.LocalNotInterested -> R.string.video_card_action_not_interested
            else -> R.string.video_card_action_delete
        }
    }

    private fun buildActionKey(
        card: VideoCard,
        suffix: String,
    ): String = "${card.stableKey()}|$suffix"

    private fun markInFlight(actionKey: String): Boolean {
        synchronized(inFlightActionKeys) {
            return inFlightActionKeys.add(actionKey)
        }
    }

    private fun clearInFlight(actionKey: String) {
        synchronized(inFlightActionKeys) {
            inFlightActionKeys.remove(actionKey)
        }
    }

    private fun errorMessage(t: Throwable): String {
        val raw = (t as? BiliApiException)?.apiMessage?.trim().orEmpty().ifBlank { t.message.orEmpty().trim() }
        return when {
            raw.isBlank() -> context.getString(R.string.video_card_action_failed)
            raw == "missing_history_kid" -> context.getString(R.string.video_card_action_missing_video_id)
            raw == "missing_video_id" -> context.getString(R.string.video_card_action_missing_video_id)
            else -> raw
        }
    }
}
