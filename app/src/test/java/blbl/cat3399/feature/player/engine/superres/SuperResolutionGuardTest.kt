package blbl.cat3399.feature.player.engine.superres

import blbl.cat3399.core.prefs.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Test

class SuperResolutionGuardTest {
    @Test
    fun mode_fromPrefValue_normalizes_safely() {
        assertEquals(SuperResolutionMode.DISABLE, SuperResolutionMode.fromPrefValue(null))
        assertEquals(SuperResolutionMode.DISABLE, SuperResolutionMode.fromPrefValue("unknown"))
        assertEquals(SuperResolutionMode.EFFICIENCY, SuperResolutionMode.fromPrefValue(" EFFICIENCY "))
        assertEquals(SuperResolutionMode.QUALITY, SuperResolutionMode.fromPrefValue(AppPrefs.PLAYER_SUPER_RESOLUTION_QUALITY))
    }

    @Test
    fun evaluate_bypasses_all_guarded_conditions() {
        assertEquals(
            SuperResolutionDecision.Bypass(SuperResolutionBypassReason.DISABLED),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.DISABLE,
                engineSupported = true,
                reqGlEsVersion = 0x30002,
                isHdrOrDolby = false,
                videoWidth = 1280,
                videoHeight = 720,
                viewportWidth = 1920,
                viewportHeight = 1080,
            ),
        )

        assertEquals(
            SuperResolutionDecision.Bypass(SuperResolutionBypassReason.UNSUPPORTED_ENGINE),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.EFFICIENCY,
                engineSupported = false,
                reqGlEsVersion = 0x30002,
                isHdrOrDolby = false,
                videoWidth = 1280,
                videoHeight = 720,
                viewportWidth = 1920,
                viewportHeight = 1080,
            ),
        )

        assertEquals(
            SuperResolutionDecision.Bypass(SuperResolutionBypassReason.GLES_TOO_LOW),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.QUALITY,
                engineSupported = true,
                reqGlEsVersion = 0x20000,
                isHdrOrDolby = false,
                videoWidth = 1280,
                videoHeight = 720,
                viewportWidth = 3840,
                viewportHeight = 2160,
            ),
        )

        assertEquals(
            SuperResolutionDecision.Bypass(SuperResolutionBypassReason.HDR_OR_DOLBY_VISION),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.EFFICIENCY,
                engineSupported = true,
                reqGlEsVersion = 0x30000,
                isHdrOrDolby = true,
                videoWidth = 1920,
                videoHeight = 1080,
                viewportWidth = 3840,
                viewportHeight = 2160,
            ),
        )

        assertEquals(
            SuperResolutionDecision.Bypass(SuperResolutionBypassReason.ALREADY_NATIVE_RES),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.QUALITY,
                engineSupported = true,
                reqGlEsVersion = 0x30000,
                isHdrOrDolby = false,
                videoWidth = 3840,
                videoHeight = 2160,
                viewportWidth = 3840,
                viewportHeight = 2160,
            ),
        )

        assertEquals(
            SuperResolutionDecision.Bypass(SuperResolutionBypassReason.RUNTIME_ERROR),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.QUALITY,
                engineSupported = true,
                reqGlEsVersion = 0x30000,
                isHdrOrDolby = false,
                videoWidth = 1280,
                videoHeight = 720,
                viewportWidth = 1920,
                viewportHeight = 1080,
                runtimeDisabled = true,
            ),
        )
    }

    @Test
    fun evaluate_applies_efficiency_and_quality_on_sdr_subnative_video() {
        assertEquals(
            SuperResolutionDecision.Apply(SuperResolutionMode.EFFICIENCY),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.EFFICIENCY,
                engineSupported = true,
                reqGlEsVersion = 0x30000,
                isHdrOrDolby = false,
                videoWidth = 1920,
                videoHeight = 1080,
                viewportWidth = 3840,
                viewportHeight = 2160,
            ),
        )

        assertEquals(
            SuperResolutionDecision.Apply(SuperResolutionMode.QUALITY),
            SuperResolutionGuard.evaluate(
                mode = SuperResolutionMode.QUALITY,
                engineSupported = true,
                reqGlEsVersion = 0x30002,
                isHdrOrDolby = false,
                videoWidth = 1920,
                videoHeight = 1080,
                viewportWidth = 3840,
                viewportHeight = 2160,
            ),
        )
    }
}
