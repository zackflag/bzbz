package blbl.cat3399.feature.player.engine.superres

internal enum class SuperResolutionBypassReason(
    val shortLabel: String,
    val displayText: String,
) {
    DISABLED("OFF", "禁用"),
    UNSUPPORTED_ENGINE("UNSUPPORTED", "当前内核不支持"),
    GLES_TOO_LOW("BYPASSED(GLES)", "设备不支持 GLES 3.0"),
    HDR_OR_DOLBY_VISION("BYPASSED(HDR)", "HDR/杜比视界自动旁路"),
    ALREADY_NATIVE_RES("BYPASSED(NATIVE)", "已达视口分辨率/4K 自动旁路"),
    RUNTIME_ERROR("BYPASSED(ERR)", "GPU 渲染异常已自动旁路"),
}

internal sealed interface SuperResolutionDecision {
    data class Apply(
        val mode: SuperResolutionMode,
    ) : SuperResolutionDecision

    data class Bypass(
        val reason: SuperResolutionBypassReason,
    ) : SuperResolutionDecision

    fun debugSummary(): String =
        when (this) {
            is Apply -> mode.name
            is Bypass -> reason.shortLabel
        }
}

internal object SuperResolutionGuard {
    const val MIN_GLES_VERSION = 0x30000

    fun evaluate(
        mode: SuperResolutionMode,
        engineSupported: Boolean,
        reqGlEsVersion: Int,
        isHdrOrDolby: Boolean,
        videoWidth: Int,
        videoHeight: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        runtimeDisabled: Boolean = false,
    ): SuperResolutionDecision {
        if (runtimeDisabled) {
            return SuperResolutionDecision.Bypass(SuperResolutionBypassReason.RUNTIME_ERROR)
        }
        if (mode == SuperResolutionMode.DISABLE) {
            return SuperResolutionDecision.Bypass(SuperResolutionBypassReason.DISABLED)
        }
        if (!engineSupported) {
            return SuperResolutionDecision.Bypass(SuperResolutionBypassReason.UNSUPPORTED_ENGINE)
        }
        if (reqGlEsVersion < MIN_GLES_VERSION) {
            return SuperResolutionDecision.Bypass(SuperResolutionBypassReason.GLES_TOO_LOW)
        }
        if (isHdrOrDolby) {
            return SuperResolutionDecision.Bypass(SuperResolutionBypassReason.HDR_OR_DOLBY_VISION)
        }
        if (videoWidth > 0 && videoHeight > 0 && viewportWidth > 0 && viewportHeight > 0) {
            if (videoWidth >= viewportWidth && videoHeight >= viewportHeight) {
                return SuperResolutionDecision.Bypass(SuperResolutionBypassReason.ALREADY_NATIVE_RES)
            }
        }
        return SuperResolutionDecision.Apply(mode)
    }
}
