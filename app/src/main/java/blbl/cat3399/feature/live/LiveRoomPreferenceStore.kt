package blbl.cat3399.feature.live

import blbl.cat3399.core.prefs.AppPrefs

data class LiveRoomMemory(
    val targetQn: Int,
    val lineOrder: Int,
)

/**
 * Bounded LRU per-room live quality & CDN line memory stored as compact semicolon-delimited
 * records (`roomId:qn:lineOrder;...`) so it works identically in Android and pure JVM unit tests.
 */
object LiveRoomPreferenceStore {
    private const val MAX_ROOMS = 100

    fun load(prefs: AppPrefs, roomId: Long): LiveRoomMemory? {
        if (roomId <= 0L) return null
        return parseAll(prefs.liveRoomMemoryJson)[roomId]
    }

    fun save(
        prefs: AppPrefs,
        roomId: Long,
        targetQn: Int,
        lineOrder: Int,
    ) {
        if (roomId <= 0L) return
        val updated = upsert(prefs.liveRoomMemoryJson, roomId, targetQn, lineOrder)
        prefs.liveRoomMemoryJson = updated
    }

    internal fun parseAll(raw: String): LinkedHashMap<Long, LiveRoomMemory> {
        val out = LinkedHashMap<Long, LiveRoomMemory>()
        if (raw.isBlank()) return out
        for (token in raw.split(';')) {
            val parts = token.trim().split(':')
            if (parts.size != 3) continue
            val rid = parts[0].toLongOrNull()?.takeIf { it > 0L } ?: continue
            val qn = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: continue
            val line = parts[2].toIntOrNull()?.takeIf { it >= 1 } ?: 1
            out[rid] = LiveRoomMemory(targetQn = qn, lineOrder = line)
        }
        return out
    }

    internal fun upsert(
        raw: String,
        roomId: Long,
        targetQn: Int,
        lineOrder: Int,
        maxRooms: Int = MAX_ROOMS,
    ): String {
        val map = parseAll(raw)
        map.remove(roomId)
        map[roomId] = LiveRoomMemory(targetQn = targetQn.coerceAtLeast(0), lineOrder = lineOrder.coerceAtLeast(1))
        while (map.size > maxRooms.coerceAtLeast(1)) {
            val oldest = map.entries.firstOrNull()?.key ?: break
            map.remove(oldest)
        }
        return map.entries.joinToString(";") { (rid, mem) ->
            "$rid:${mem.targetQn}:${mem.lineOrder}"
        }
    }
}
