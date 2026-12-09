@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package blbl.cat3399.feature.player.engine.superres

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/**
 * Single-pass AMD FidelityFX Contrast Adaptive Sharpening (CAS) effect for Media3.
 */
internal class CasSharpenGlEffect(
    private val sharpness: Float = DEFAULT_SHARPNESS,
) : GlEffect {
    override fun toGlShaderProgram(
        context: Context,
        useHdr: Boolean,
    ): GlShaderProgram = CasSharpenShaderProgram(sharpness = sharpness, useHdr = useHdr)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CasSharpenGlEffect) return false
        return sharpness == other.sharpness
    }

    override fun hashCode(): Int = sharpness.hashCode()

    private class CasSharpenShaderProgram(
        private val sharpness: Float,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, 1) {
        private val glProgram: GlProgram =
            try {
                GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
            } catch (e: Exception) {
                throw VideoFrameProcessingException("Failed to initialize CAS GL program", e)
            }

        private var width: Int = 1
        private var height: Int = 1

        override fun configure(
            inputWidth: Int,
            inputHeight: Int,
        ): Size {
            width = inputWidth.coerceAtLeast(1)
            height = inputHeight.coerceAtLeast(1)
            return Size(width, height)
        }

        override fun drawFrame(
            inputTexId: Int,
            presentationTimeUs: Long,
        ) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / width.toFloat(), 1f / height.toFloat()))
                glProgram.setFloatUniform("uSharpness", sharpness.coerceIn(0f, 1f))
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException("CAS drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            runCatching { glProgram.delete() }
        }
    }

    companion object {
        const val DEFAULT_SHARPNESS = 0.65f

        private val VERTEX_SHADER =
            """#version 300 es
in vec4 aFramePosition;
out vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}"""

        private val FRAGMENT_SHADER =
            """#version 300 es
precision mediump float;

uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform float uSharpness;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

void main() {
    vec3 a = texture(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, -uTexelSize.y)).rgb;
    vec3 b = texture(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexelSize.y)).rgb;
    vec3 c = texture(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, -uTexelSize.y)).rgb;
    vec3 d = texture(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, 0.0)).rgb;
    vec3 e = texture(uTexSampler, vTexSamplingCoord).rgb;
    vec3 f = texture(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, 0.0)).rgb;
    vec3 g = texture(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, uTexelSize.y)).rgb;
    vec3 h = texture(uTexSampler, vTexSamplingCoord + vec2(0.0, uTexelSize.y)).rgb;
    vec3 i = texture(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, uTexelSize.y)).rgb;

    vec3 mnRGB = min(min(min(d, e), min(f, b)), h);
    vec3 mnRGB2 = min(mnRGB, min(min(a, c), min(g, i)));
    mnRGB += mnRGB2;

    vec3 mxRGB = max(max(max(d, e), max(f, b)), h);
    vec3 mxRGB2 = max(mxRGB, max(max(a, c), max(g, i)));
    mxRGB += mxRGB2;

    vec3 rcpMRGB = 1.0 / max(mxRGB, vec3(1e-5));
    vec3 ampRGB = clamp(min(mnRGB, 2.0 - mxRGB) * rcpMRGB, 0.0, 1.0);
    ampRGB = inversesqrt(max(ampRGB, vec3(1e-5)));

    float peak = -3.0 * uSharpness + 8.0;
    vec3 wRGB = -1.0 / (ampRGB * peak);
    vec3 rcpWeightRGB = 1.0 / (1.0 + 4.0 * wRGB);

    vec3 window = (b + d) + (f + h);
    vec3 outColor = clamp((window * wRGB + e) * rcpWeightRGB, 0.0, 1.0);
    fragColor = vec4(outColor, 1.0);
}"""
    }
}
