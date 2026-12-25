package blbl.cat3399.feature.player

import android.os.Build
import android.os.SystemClock
import android.view.Display
import androidx.lifecycle.lifecycleScope
import blbl.cat3399.core.api.AiSummaryApi
import blbl.cat3399.core.api.video.AudioTrack
import blbl.cat3399.core.api.video.VideoChapter
import blbl.cat3399.core.api.video.VideoTrack
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.prefs.AppPrefs
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.ui.popup.AppPopup
import blbl.cat3399.feature.player.engine.BlblPlayerEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class PlayerSleepTimerOption(
    val label: String,
    val minutes: Int?,
    val endOfCurrentVideo: Boolean = false,
) {
    OFF("关闭", null),
    END_OF_VIDEO("播完当前视频", null, endOfCurrentVideo = true),
    MIN_15("15 分钟", 15),
    MIN_30("30 分钟", 30),
    MIN_45("45 分钟", 45),
    MIN_60("60 分钟", 60),
    MIN_90("90 分钟", 90),
    MIN_120("120 分钟", 120),
}

internal object PlayerTrackBadgeFormatter {
    fun formatVideoQualityLabel(
        qn: Int,
        baseLabel: String,
        tracks: List<VideoTrack>,
        availableQns: Set<Int>,
        preferCodec: String,
    ): String {
        val matching = tracks.filter { it.qn == qn }
        if (matching.isEmpty()) {
            return if (availableQns.contains(qn)) "${baseLabel}（可用）" else baseLabel
        }
        val preferCodecid =
            when (preferCodec.trim().uppercase(Locale.US)) {
                "HEVC" -> 12
                "AV1" -> 13
                else -> 7
            }
        val picked =
            matching.firstOrNull { it.codecid == preferCodecid }
                ?: matching.maxByOrNull { it.info.bandwidth ?: 0L }
                ?: matching.first()

        val badges = ArrayList<String>(4)
        parseFpsBadge(picked.info.frameRate)?.let(badges::add)
        codecBadge(picked.codecid)?.let(badges::add)
        if (picked.isDolbyVision || qn == 126) {
            badges.add("杜比视界")
        } else if (qn == 125) {
            badges.add("HDR")
        }
        formatBitrateMbps(picked.info.bandwidth)?.let(badges::add)

        return if (badges.isEmpty()) {
            "${baseLabel}（可用）"
        } else {
            "$baseLabel · ${badges.joinToString(" / ")}"
        }
    }

    fun formatAudioTrackLabel(
        audioId: Int,
        baseLabel: String,
        tracks: List<AudioTrack>,
        availableIds: Set<Int>,
    ): String {
        val picked = tracks.filter { it.id == audioId }.maxByOrNull { it.info.bandwidth ?: 0L }
        if (picked == null) {
            return if (availableIds.contains(audioId)) "${baseLabel}（可用）" else baseLabel
        }
        val bitrate = formatBitrateKbpsOrMbps(picked.info.bandwidth)
        return if (bitrate != null) {
            "$baseLabel · $bitrate"
        } else {
            "${baseLabel}（可用）"
        }
    }

    internal fun parseFpsBadge(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val fps =
            if (text.contains('/')) {
                val parts = text.split('/')
                val num = parts.getOrNull(0)?.toDoubleOrNull()
                val den = parts.getOrNull(1)?.toDoubleOrNull()
                if (num != null && den != null && den > 0.0) num / den else null
            } else {
                text.toDoubleOrNull()
            } ?: return null
        if (!fps.isFinite() || fps < 10.0 || fps > 240.0) return null
        val rounded = fps.roundToInt()
        return if (abs(fps - rounded) < 0.15) "${rounded}fps" else String.format(Locale.US, "%.1ffps", fps)
    }

    private fun codecBadge(codecid: Int): String? =
        when (codecid) {
            7 -> "AVC"
            12 -> "HEVC"
            13 -> "AV1"
            else -> null
        }

    private fun formatBitrateMbps(bandwidthBps: Long?): String? {
        val bps = bandwidthBps?.takeIf { it > 0L } ?: return null
        return if (bps >= 1_000_000L) {
            String.format(Locale.US, "%.1fMbps", bps / 1_000_000.0)
        } else {
            "${(bps / 1000L).coerceAtLeast(1L)}kbps"
        }
    }

    private fun formatBitrateKbpsOrMbps(bandwidthBps: Long?): String? {
        val bps = bandwidthBps?.takeIf { it > 0L } ?: return null
        return if (bps >= 1_000_000L) {
            String.format(Locale.US, "%.2fMbps", bps / 1_000_000.0)
        } else {
            "${(bps / 1000L).coerceAtLeast(1L)}kbps"
        }
    }
}

internal object DisplayFrameRateMatcher {
    data class ModeCandidate(
        val modeId: Int,
        val width: Int,
        val height: Int,
        val refreshRate: Float,
    )

    /**
     * Picks the display mode matching [currentWidth]x[currentHeight] whose refresh rate is an exact
     * or integer multiple (e.g. 24fps -> 24Hz / 48Hz / 120Hz) of [targetFps].
     */
    fun pickBestModeId(
        modes: List<ModeCandidate>,
        currentWidth: Int,
        currentHeight: Int,
        targetFps: Float,
        currentModeId: Int? = null,
    ): Int? {
        if (!targetFps.isFinite() || targetFps < 15f || targetFps > 144f) return null
        val sameRes = modes.filter { it.width == currentWidth && it.height == currentHeight && it.refreshRate > 0f }
        if (sameRes.size <= 1) return null

        if (currentModeId != null) {
            val current = sameRes.firstOrNull { it.modeId == currentModeId }
            if (current != null) {
                val curMult = (current.refreshRate / targetFps).roundToInt().coerceAtLeast(1)
                val curErr = abs(current.refreshRate - targetFps * curMult) / targetFps
                if (curErr <= 0.0015f) return current.modeId
            }
        }

        var bestMode: ModeCandidate? = null
        var bestScore = Float.MAX_VALUE
        for (mode in sameRes) {
            val hz = mode.refreshRate
            val mult = (hz / targetFps).roundToInt().coerceAtLeast(1)
            val err = abs(hz - targetFps * mult) / targetFps
            if (err > 0.03f) continue
            // Exactness dominates; on ties prefer smooth >=48Hz integer multiples (e.g. 59.94Hz/119.88Hz)
            // over low-Hz modes so TV OSD and danmaku stay fluid without 3:2 pulldown judder.
            val lowHzPenalty = if (hz < 48f) 0.0003f else 0f
            val score = err + (mult - 1) * 0.00005f + lowHzPenalty
            if (score < bestScore) {
                bestScore = score
                bestMode = mode
            }
        }
        return bestMode?.modeId
    }
}

internal fun PlayerActivity.applyDisplayFrameRateIfNeeded(targetFps: Float?) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val mode = BiliClient.prefs.playerAutoFrameRateMode
    if (mode != AppPrefs.PLAYER_AUTO_FRAME_RATE_ALWAYS) return
    val fps = targetFps?.takeIf { it.isFinite() && it >= 15f } ?: return
    val display: Display =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            this.display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

    val current = display.mode
    val candidates =
        display.supportedModes.map { m ->
            DisplayFrameRateMatcher.ModeCandidate(
                modeId = m.modeId,
                width = m.physicalWidth,
                height = m.physicalHeight,
                refreshRate = m.refreshRate,
            )
        }
    val chosenId =
        DisplayFrameRateMatcher.pickBestModeId(
            modes = candidates,
            currentWidth = current.physicalWidth,
            currentHeight = current.physicalHeight,
            targetFps = fps,
            currentModeId = current.modeId,
        ) ?: return
    if (chosenId == current.modeId) return
    val attrs = window.attributes
    if (attrs.preferredDisplayModeId == chosenId) return
    attrs.preferredDisplayModeId = chosenId
    window.attributes = attrs
    AppLog.i("PlayerAFR", "switched preferredDisplayModeId=$chosenId for targetFps=$fps")
}

internal fun PlayerActivity.resetDisplayFrameRateIfModified() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val attrs = window.attributes
    if (attrs.preferredDisplayModeId != 0) {
        attrs.preferredDisplayModeId = 0
        window.attributes = attrs
    }
}

internal fun PlayerActivity.applyVideoChapters(
    chapters: List<VideoChapter>,
    durationMs: Long,
) {
    currentVideoChapters = chapters
    val dur = durationMs.takeIf { it > 0L } ?: player?.duration?.takeIf { it > 0L } ?: currentViewDurationMs ?: 0L
    if (chapters.isEmpty() || dur <= 0L) {
        binding.seekProgress.clearChapters()
        binding.progressSeekOsd.clearChapters()
        binding.progressPersistentBottom.clearChapters()
    } else {
        val fractions = chapters.mapNotNull { ch -> (ch.startMs.toFloat() / dur.toFloat()).takeIf { it > 0.002f && it < 0.998f } }
        binding.seekProgress.setChapterFractions(fractions)
        binding.progressSeekOsd.setChapterFractions(fractions)
        binding.progressPersistentBottom.setChapterFractions(fractions)
    }
    (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
}

internal fun PlayerActivity.applyHighEnergyCurve(curve: FloatArray?) {
    currentHighEnergyCurve = curve
    if (curve == null || !BiliClient.prefs.playerHighEnergyBarEnabled) {
        binding.seekProgress.clearHighEnergyCurve()
        binding.progressSeekOsd.clearHighEnergyCurve()
    } else {
        binding.seekProgress.setHighEnergyCurve(curve)
        binding.progressSeekOsd.setHighEnergyCurve(curve)
    }
}

internal fun PlayerActivity.showChaptersDialog() {
    val chapters = currentVideoChapters
    if (chapters.isEmpty()) {
        AppToast.show(this, "当前视频无章节分段")
        return
    }
    val curPos = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
    val activeIdx =
        chapters.indexOfLast { curPos >= it.startMs }.coerceAtLeast(0)
    val labels =
        chapters.map { ch ->
            "${formatHms(ch.startMs)}  ${ch.title}"
        }
    showSettingsSingleChoiceDialog(
        title = "章节分段（共 ${chapters.size} 段）",
        items = labels,
        checkedIndex = activeIdx,
    ) { which, _ ->
        val target = chapters.getOrNull(which) ?: return@showSettingsSingleChoiceDialog
        val engine = player ?: return@showSettingsSingleChoiceDialog
        engine.seekTo(target.startMs)
        binding.danmakuView.notifySeek(target.startMs)
        showSeekHint("已跳转：${target.title}", hold = false)
        setControlsVisible(false)
    }
}

internal fun PlayerActivity.sleepTimerSubtitle(): String {
    if (sleepTimerEndOfVideo) return "播完当前视频"
    val badge = formatSleepTimerBadge() ?: return "关闭"
    return "剩余 $badge"
}

internal fun PlayerActivity.formatSleepTimerBadge(): String? {
    if (sleepTimerEndOfVideo) return "本集后"
    val deadline = sleepTimerDeadlineElapsedMs
    if (deadline <= 0L) return null
    val remainMs = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    if (remainMs <= 0L) return null
    val totalSec = ((remainMs + 999L) / 1000L).toInt()
    val mins = totalSec / 60
    val secs = totalSec % 60
    return if (mins >= 60) {
        String.format(Locale.US, "%d:%02d:%02d", mins / 60, mins % 60, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

internal fun PlayerActivity.cancelSleepTimer() {
    sleepTimerJob?.cancel()
    sleepTimerJob = null
    sleepTimerDeadlineElapsedMs = 0L
    sleepTimerEndOfVideo = false
}

internal fun PlayerActivity.applySleepTimerOption(option: PlayerSleepTimerOption) {
    cancelSleepTimer()
    when {
        option == PlayerSleepTimerOption.OFF -> {
            AppToast.show(this, "已关闭定时关闭")
        }
        option.endOfCurrentVideo -> {
            sleepTimerEndOfVideo = true
            AppToast.show(this, "已设置：播完当前视频后停止播放")
        }
        option.minutes != null -> {
            val durationMs = option.minutes * 60_000L
            sleepTimerDeadlineElapsedMs = SystemClock.elapsedRealtime() + durationMs
            AppToast.show(this, "已设置定时关闭：${option.minutes} 分钟后停止播放")
            sleepTimerJob =
                lifecycleScope.launch {
                    while (isActive) {
                        val remainMs = sleepTimerDeadlineElapsedMs - SystemClock.elapsedRealtime()
                        if (remainMs <= 0L) {
                            triggerSleepTimerStop()
                            break
                        }
                        delay(minOf(remainMs, 1_000L))
                    }
                }
        }
    }
    player?.let { applyPlaybackMode(it) }
    (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
}

internal fun PlayerActivity.handleSleepTimerOnPlaybackEnded(engine: BlblPlayerEngine): Boolean {
    if (!sleepTimerEndOfVideo) return false
    cancelSleepTimer()
    applyPlaybackMode(engine)
    clearAutoNextState(reason = "sleep_timer", resetUserCancellation = false)
    engine.pause()
    stopBackgroundAudioServiceIfNeeded()
    AppToast.showLong(this, "定时关闭：当前视频已播完，已停止播放")
    (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
    return true
}

private fun PlayerActivity.triggerSleepTimerStop() {
    cancelSleepTimer()
    clearAutoNextState(reason = "sleep_timer", resetUserCancellation = false)
    player?.let { engine ->
        applyPlaybackMode(engine)
        engine.pause()
    }
    stopBackgroundAudioServiceIfNeeded()
    AppToast.showLong(this, "定时关闭时间已到，已暂停播放")
    (binding.recyclerSettings.adapter as? PlayerSettingsAdapter)?.let { refreshSettings(it) }
}

internal fun PlayerActivity.showSleepTimerDialog() {
    val options = PlayerSleepTimerOption.entries
    val checked =
        when {
            sleepTimerEndOfVideo -> options.indexOf(PlayerSleepTimerOption.END_OF_VIDEO)
            sleepTimerDeadlineElapsedMs > SystemClock.elapsedRealtime() -> {
                val remainMin = ((sleepTimerDeadlineElapsedMs - SystemClock.elapsedRealtime()) / 60_000L).toInt()
                options.indexOfFirst { (it.minutes ?: -1) >= remainMin }.takeIf { it >= 0 } ?: 0
            }
            else -> 0
        }
    showSettingsSingleChoiceDialog(
        title = "定时关闭播放",
        items = options.map { it.label },
        checkedIndex = checked.coerceAtLeast(0),
    ) { which, _ ->
        val picked = options.getOrNull(which) ?: PlayerSleepTimerOption.OFF
        applySleepTimerOption(picked)
    }
}

internal fun PlayerActivity.showAiSummaryDialog() {
    val safeBvid = currentBvid.trim()
    val safeCid = currentCid.takeIf { it > 0L }
    if (safeBvid.isBlank() || safeCid == null) {
        AppToast.show(this, "当前视频不支持 AI 总结")
        return
    }
    if (aiSummaryJob?.isActive == true) return
    AppToast.show(this, "正在获取 AI 视频总结…")
    aiSummaryJob =
        lifecycleScope.launch {
            try {
                val upMid = currentUpMid.takeIf { it > 0L }
                val summary = AiSummaryApi.fetch(bvid = safeBvid, cid = safeCid, upMid = upMid)
                if (isFinishing || isDestroyed || currentCid != safeCid) return@launch
                if (!summary.hasContent) {
                    AppToast.show(this@showAiSummaryDialog, AiSummaryApi.emptyReasonText(summary))
                    return@launch
                }
                val rows = AiSummaryApi.buildDisplayRows(summary)
                if (rows.size == 1 && rows[0].timestampMs == null) {
                    AppPopup.message(
                        context = this@showAiSummaryDialog,
                        title = "AI 视频总结",
                        message = rows[0].fullText ?: rows[0].label,
                        positiveText = "关闭",
                    )
                    return@launch
                }
                showSettingsSingleChoiceDialog(
                    title = "AI 视频总结（点击时间点跳转）",
                    items = rows.map { it.label },
                    checkedIndex = 0,
                ) { which, _ ->
                    val row = rows.getOrNull(which) ?: return@showSettingsSingleChoiceDialog
                    val tsMs = row.timestampMs
                    if (tsMs == null) {
                        AppPopup.message(
                            context = this@showAiSummaryDialog,
                            title = "AI 视频摘要",
                            message = row.fullText ?: row.label,
                            positiveText = "关闭",
                        )
                        return@showSettingsSingleChoiceDialog
                    }
                    val engine = player ?: return@showSettingsSingleChoiceDialog
                    engine.seekTo(tsMs)
                    binding.danmakuView.notifySeek(tsMs)
                    showSeekHint("已跳转至 ${formatHms(tsMs)}", hold = false)
                    setControlsVisible(false)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!isFinishing && !isDestroyed) {
                    AppToast.show(this@showAiSummaryDialog, "获取 AI 总结失败：${t.message ?: "请稍后重试"}")
                }
            } finally {
                aiSummaryJob = null
            }
        }
}
