package blbl.cat3399.feature.following

import android.content.Context
import android.content.Intent
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import blbl.cat3399.core.api.BiliApi
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.ui.AppToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

fun Fragment.openUpDetailFromVideoCard(card: VideoCard) {
    val ctx = context ?: return
    val mid = card.ownerMid?.takeIf { it > 0L }
    if (mid != null) {
        startUpDetail(context = ctx, mid = mid, card = card)
        return
    }

    val safeAid = card.aid?.takeIf { it > 0L }
    if (card.bvid.isBlank() && safeAid == null) {
        AppToast.show(ctx, "未获取到 UP 主信息")
        return
    }

    val scope = runCatching { viewLifecycleOwner.lifecycleScope }.getOrElse { lifecycleScope }
    scope.launch {
        try {
            val detail = if (card.bvid.isNotBlank()) BiliApi.videoDetail(card.bvid) else BiliApi.videoDetail(safeAid ?: 0L)
            val aliveCtx = context ?: return@launch
            val viewMid = detail.owner?.mid ?: 0L
            if (viewMid <= 0L) {
                AppToast.show(aliveCtx, "未获取到 UP 主信息")
                return@launch
            }
            startUpDetail(context = aliveCtx, mid = viewMid, card = card)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            context?.let { AppToast.show(it, "未获取到 UP 主信息") }
        }
    }
}

private fun Fragment.startUpDetail(context: Context, mid: Long, card: VideoCard) {
    if (!isAdded) return
    startActivity(
        Intent(context, UpDetailActivity::class.java)
            .putExtra(UpDetailActivity.EXTRA_MID, mid)
            .apply {
                card.ownerName.takeIf { it.isNotBlank() }?.let { putExtra(UpDetailActivity.EXTRA_NAME, it) }
                card.ownerFace?.takeIf { it.isNotBlank() }?.let { putExtra(UpDetailActivity.EXTRA_AVATAR, it) }
            },
    )
}
