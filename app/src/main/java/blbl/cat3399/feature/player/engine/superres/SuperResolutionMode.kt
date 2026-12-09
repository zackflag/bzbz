package blbl.cat3399.feature.player.engine.superres

import blbl.cat3399.core.prefs.AppPrefs
import java.util.Locale

internal enum class SuperResolutionMode(
    val prefValue: String,
    val label: String,
    val shortLabel: String,
) {
    DISABLE(
        prefValue = AppPrefs.PLAYER_SUPER_RESOLUTION_DISABLE,
        label = "禁用",
        shortLabel = "关",
    ),
    EFFICIENCY(
        prefValue = AppPrefs.PLAYER_SUPER_RESOLUTION_EFFICIENCY,
        label = "效率（CAS 锐化）",
        shortLabel = "效率",
    ),
    QUALITY(
        prefValue = AppPrefs.PLAYER_SUPER_RESOLUTION_QUALITY,
        label = "画质（FSR 超分）",
        shortLabel = "画质",
    ),
    ;

    companion object {
        fun fromPrefValue(value: String?): SuperResolutionMode {
            val key = value?.trim()?.lowercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.prefValue == key } ?: DISABLE
        }
    }
}
