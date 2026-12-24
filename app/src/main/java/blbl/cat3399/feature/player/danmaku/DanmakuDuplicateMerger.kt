package blbl.cat3399.feature.player.danmaku

import blbl.cat3399.core.model.Danmaku
import java.util.Locale

/**
 * Merges identical danmaku texts occurring within a short sliding window (per display mode) into
 * `"<text> ×N"` so spam bursts don't obscure the video or spike draw cost on TV devices.
 */
object DanmakuDuplicateMerger {
    const val DEFAULT_WINDOW_MS: Int = 8_000

    private data class Bucket(
        val first: Danmaku,
        var count: Int = 1,
        var maxWeight: Int = first.weight,
        var mergedAttr: Int = first.attr,
    )

    fun merge(
        sortedDanmakus: List<Danmaku>,
        windowMs: Int = DEFAULT_WINDOW_MS,
    ): List<Danmaku> {
        if (sortedDanmakus.size <= 1) return sortedDanmakus
        val safeWindow = windowMs.coerceAtLeast(1_000)

        val slots = ArrayList<Any>(sortedDanmakus.size)
        val activeByKey = HashMap<String, Bucket>(minOf(sortedDanmakus.size, 256))

        for (dm in sortedDanmakus) {
            if (dm.mode !in 1..6) {
                slots.add(dm)
                continue
            }
            val normText = normalizeKey(dm.text)
            if (normText.isEmpty()) {
                slots.add(dm)
                continue
            }
            val key = "${dm.mode}|$normText"
            val existing = activeByKey[key]
            if (existing != null && dm.timeMs - existing.first.timeMs <= safeWindow) {
                existing.count++
                if (dm.weight > existing.maxWeight) existing.maxWeight = dm.weight
                existing.mergedAttr = existing.mergedAttr or dm.attr
            } else {
                val bucket = Bucket(first = dm)
                activeByKey[key] = bucket
                slots.add(bucket)
            }
        }

        val out = ArrayList<Danmaku>(slots.size)
        for (slot in slots) {
            when (slot) {
                is Danmaku -> out.add(slot)
                is Bucket -> {
                    val first = slot.first
                    if (slot.count <= 1) {
                        out.add(first)
                    } else {
                        out.add(
                            first.copy(
                                text = "${first.text.trim()} ×${slot.count}",
                                weight = slot.maxWeight,
                                attr = slot.mergedAttr,
                            ),
                        )
                    }
                }
            }
        }
        return out
    }

    internal fun normalizeKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var lastSpace = false
        for (ch in trimmed) {
            if (ch.isWhitespace()) {
                if (!lastSpace) {
                    sb.append(' ')
                    lastSpace = true
                }
            } else {
                sb.append(ch.lowercaseChar())
                lastSpace = false
            }
        }
        return sb.toString().trim().lowercase(Locale.US)
    }
}
