@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package blbl.cat3399.feature.player.engine.superres

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import kotlin.math.roundToInt

/**
 * Two-pass AMD FidelityFX Super Resolution (FSR 1.0) pipeline:
 * 1) Edge-Adaptive Spatial Upsampling (EASU) bounded to viewport or 2x input size
 * 2) Robust Contrast-Adaptive Sharpening (RCAS)
 */
internal object FsrUpscaleEffects {
    fun build(
        viewportWidth: Int,
        viewportHeight: Int,
        rcasSharpness: Float = FsrRcasGlEffect.DEFAULT_SHARPNESS,
    ): List<Effect> =
        listOf(
            FsrEasuGlEffect(viewportWidth = viewportWidth, viewportHeight = viewportHeight),
            FsrRcasGlEffect(sharpness = rcasSharpness),
        )
}

internal class FsrEasuGlEffect(
    private val viewportWidth: Int,
    private val viewportHeight: Int,
) : GlEffect {
    override fun toGlShaderProgram(
        context: Context,
        useHdr: Boolean,
    ): GlShaderProgram = FsrEasuShaderProgram(viewportWidth = viewportWidth, viewportHeight = viewportHeight, useHdr = useHdr)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FsrEasuGlEffect) return false
        return viewportWidth == other.viewportWidth && viewportHeight == other.viewportHeight
    }

    override fun hashCode(): Int = 31 * viewportWidth + viewportHeight

    private class FsrEasuShaderProgram(
        private val viewportWidth: Int,
        private val viewportHeight: Int,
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
                throw VideoFrameProcessingException("Failed to initialize FSR EASU GL program", e)
            }

        private var inputWidth: Int = 1
        private var inputHeight: Int = 1

        override fun configure(
            inputWidth: Int,
            inputHeight: Int,
        ): Size {
            val safeW = inputWidth.coerceAtLeast(1)
            val safeH = inputHeight.coerceAtLeast(1)
            this.inputWidth = safeW
            this.inputHeight = safeH

            val scale =
                if (viewportWidth > 0 && viewportHeight > 0) {
                    minOf(
                        viewportWidth.toFloat() / safeW.toFloat(),
                        viewportHeight.toFloat() / safeH.toFloat(),
                    ).coerceIn(1.0f, 2.0f)
                } else {
                    1.5f
                }

            val outW = (safeW * scale).roundToInt().coerceAtLeast(safeW).coerceAtMost(safeW * 2)
            val outH = (safeH * scale).roundToInt().coerceAtLeast(safeH).coerceAtMost(safeH * 2)
            return Size(outW, outH)
        }

        override fun drawFrame(
            inputTexId: Int,
            presentationTimeUs: Long,
        ) {
            try {
                glProgram.use()
                glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                glProgram.setFloatsUniform(
                    "uInputSize",
                    floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat()),
                )
                glProgram.setFloatsUniform(
                    "uInvInputSize",
                    floatArrayOf(1f / inputWidth.toFloat(), 1f / inputHeight.toFloat()),
                )
                glProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException("FSR EASU drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            runCatching { glProgram.delete() }
        }
    }

    private companion object {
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
precision highp float;

uniform sampler2D uTexSampler;
uniform vec2 uInputSize;
uniform vec2 uInvInputSize;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

float luma(vec3 c) {
    return c.g * 0.5 + c.r * 0.25 + c.b * 0.25;
}

void easuSet(
    inout vec2 dir,
    inout float len,
    vec2 pp,
    bool biS, bool biT, bool biU, bool biV,
    float lA, float lB, float lC, float lD, float lE
) {
    float w = 0.0;
    if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
    if (biT) w = pp.x * (1.0 - pp.y);
    if (biU) w = (1.0 - pp.x) * pp.y;
    if (biV) w = pp.x * pp.y;

    float dc = lD - lC;
    float cb = lC - lB;
    float lenX = max(abs(dc), abs(cb));
    lenX = 1.0 / max(lenX, 1e-5);
    float dirX = lD - lB;
    dir.x += dirX * w;
    lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
    lenX *= lenX;
    len += lenX * w;

    float ec = lE - lC;
    float ca = lC - lA;
    float lenY = max(abs(ec), abs(ca));
    lenY = 1.0 / max(lenY, 1e-5);
    float dirY = lE - lA;
    dir.y += dirY * w;
    lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
    lenY *= lenY;
    len += lenY * w;
}

void easuTap(
    inout vec3 aC,
    inout float aW,
    vec2 off,
    vec2 dir,
    vec2 len2,
    float lob,
    float clp,
    vec3 c
) {
    vec2 v;
    v.x = (off.x * dir.x) + (off.y * dir.y);
    v.y = (off.x * (-dir.y)) + (off.y * dir.x);
    v *= len2;
    float d2 = min(dot(v, v), clp);
    float wB = 0.4 * d2 - 1.0;
    float wA = lob * d2 - 1.0;
    wB *= wB;
    wA *= wA;
    wB = 1.5625 * wB - 0.5625;
    float w = wB * wA;
    aC += c * w;
    aW += w;
}

void main() {
    vec2 pp = vTexSamplingCoord * uInputSize - 0.5;
    vec2 fp = floor(pp);
    pp -= fp;

    vec2 p0 = (fp + 0.5) * uInvInputSize;
    vec3 f = texture(uTexSampler, p0).rgb;
    vec3 b = texture(uTexSampler, p0 + vec2(0.0, -uInvInputSize.y)).rgb;
    vec3 c = texture(uTexSampler, p0 + vec2(uInvInputSize.x, -uInvInputSize.y)).rgb;
    vec3 e = texture(uTexSampler, p0 + vec2(-uInvInputSize.x, 0.0)).rgb;
    vec3 g = texture(uTexSampler, p0 + vec2(uInvInputSize.x, 0.0)).rgb;
    vec3 h = texture(uTexSampler, p0 + vec2(2.0 * uInvInputSize.x, 0.0)).rgb;
    vec3 i = texture(uTexSampler, p0 + vec2(-uInvInputSize.x, uInvInputSize.y)).rgb;
    vec3 j = texture(uTexSampler, p0 + vec2(0.0, uInvInputSize.y)).rgb;
    vec3 k = texture(uTexSampler, p0 + vec2(uInvInputSize.x, uInvInputSize.y)).rgb;
    vec3 l = texture(uTexSampler, p0 + vec2(2.0 * uInvInputSize.x, uInvInputSize.y)).rgb;
    vec3 n = texture(uTexSampler, p0 + vec2(0.0, 2.0 * uInvInputSize.y)).rgb;
    vec3 o = texture(uTexSampler, p0 + vec2(uInvInputSize.x, 2.0 * uInvInputSize.y)).rgb;

    float bL = luma(b);
    float cL = luma(c);
    float eL = luma(e);
    float fL = luma(f);
    float gL = luma(g);
    float hL = luma(h);
    float iL = luma(i);
    float jL = luma(j);
    float kL = luma(k);
    float lL = luma(l);
    float nL = luma(n);
    float oL = luma(o);

    vec2 dir = vec2(0.0);
    float len = 0.0;
    easuSet(dir, len, pp, true, false, false, false, bL, eL, fL, gL, jL);
    easuSet(dir, len, pp, false, true, false, false, cL, fL, gL, hL, kL);
    easuSet(dir, len, pp, false, false, true, false, fL, iL, jL, kL, nL);
    easuSet(dir, len, pp, false, false, false, true, gL, jL, kL, lL, oL);

    float dirR = dot(dir, dir);
    bool zro = dirR < (1.0 / 32768.0);
    dir = zro ? vec2(1.0, 0.0) : normalize(dir);
    len *= 0.5;
    len *= len;

    float stretch = 1.0 / max(abs(dir.x), abs(dir.y));
    vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
    float lob = 0.5 - 0.29 * len;
    float clp = 1.0 / lob;

    vec3 min4 = min(min(f, g), min(j, k));
    vec3 max4 = max(max(f, g), max(j, k));

    vec3 aC = vec3(0.0);
    float aW = 0.0;
    easuTap(aC, aW, vec2(0.0, -1.0) - pp, dir, len2, lob, clp, b);
    easuTap(aC, aW, vec2(1.0, -1.0) - pp, dir, len2, lob, clp, c);
    easuTap(aC, aW, vec2(-1.0, 0.0) - pp, dir, len2, lob, clp, e);
    easuTap(aC, aW, vec2(0.0, 0.0) - pp, dir, len2, lob, clp, f);
    easuTap(aC, aW, vec2(1.0, 0.0) - pp, dir, len2, lob, clp, g);
    easuTap(aC, aW, vec2(2.0, 0.0) - pp, dir, len2, lob, clp, h);
    easuTap(aC, aW, vec2(-1.0, 1.0) - pp, dir, len2, lob, clp, i);
    easuTap(aC, aW, vec2(0.0, 1.0) - pp, dir, len2, lob, clp, j);
    easuTap(aC, aW, vec2(1.0, 1.0) - pp, dir, len2, lob, clp, k);
    easuTap(aC, aW, vec2(2.0, 1.0) - pp, dir, len2, lob, clp, l);
    easuTap(aC, aW, vec2(0.0, 2.0) - pp, dir, len2, lob, clp, n);
    easuTap(aC, aW, vec2(1.0, 2.0) - pp, dir, len2, lob, clp, o);

    vec3 color = clamp(aC / max(aW, 1e-5), min4, max4);
    fragColor = vec4(color, 1.0);
}"""
    }
}

internal class FsrRcasGlEffect(
    private val sharpness: Float = DEFAULT_SHARPNESS,
) : GlEffect {
    override fun toGlShaderProgram(
        context: Context,
        useHdr: Boolean,
    ): GlShaderProgram = FsrRcasShaderProgram(sharpness = sharpness, useHdr = useHdr)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FsrRcasGlEffect) return false
        return sharpness == other.sharpness
    }

    override fun hashCode(): Int = sharpness.hashCode()

    private class FsrRcasShaderProgram(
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
                throw VideoFrameProcessingException("Failed to initialize FSR RCAS GL program", e)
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
                throw VideoFrameProcessingException("FSR RCAS drawFrame failed", e)
            }
        }

        override fun release() {
            super.release()
            runCatching { glProgram.delete() }
        }
    }

    companion object {
        const val DEFAULT_SHARPNESS = 0.75f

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
precision highp float;

uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform float uSharpness;
in vec2 vTexSamplingCoord;
out vec4 fragColor;

float luma(vec3 c) {
    return c.g * 0.5 + c.r * 0.25 + c.b * 0.25;
}

void main() {
    vec3 b = texture(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexelSize.y)).rgb;
    vec3 d = texture(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, 0.0)).rgb;
    vec3 e = texture(uTexSampler, vTexSamplingCoord).rgb;
    vec3 f = texture(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, 0.0)).rgb;
    vec3 h = texture(uTexSampler, vTexSamplingCoord + vec2(0.0, uTexelSize.y)).rgb;

    float bL = luma(b);
    float dL = luma(d);
    float eL = luma(e);
    float fL = luma(f);
    float hL = luma(h);

    float nz = clamp(abs(0.25 * (bL + dL + fL + hL) - eL) / max(max(max(abs(bL - eL), abs(dL - eL)), max(abs(fL - eL), abs(hL - eL))), 1e-4), 0.0, 1.0);
    nz = 1.0 - 0.5 * nz;

    vec3 mn4 = min(min(b, d), min(f, h));
    vec3 mx4 = max(max(b, d), max(f, h));
    vec3 mn4E = min(mn4, e);
    vec3 mx4E = max(mx4, e);
    vec3 hitMin = mn4E / max(4.0 * mx4E, vec3(1e-4));
    vec3 hitMax = (vec3(1.0) - mx4E) / max(4.0 * (1.0 - mn4E), vec3(1e-4));
    vec3 lobeRGB = max(vec3(0.0), min(hitMin, hitMax));
    float lobe = -min(0.1875, min(lobeRGB.r, min(lobeRGB.g, lobeRGB.b))) * uSharpness * nz;

    float rcpL = 1.0 / (4.0 * lobe + 1.0);
    vec3 outColor = clamp(((b + d + f + h) * lobe + e) * rcpL, 0.0, 1.0);
    fragColor = vec4(outColor, 1.0);
}"""
    }
}
