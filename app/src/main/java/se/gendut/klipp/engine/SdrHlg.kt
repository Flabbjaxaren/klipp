package se.gendut.klipp.engine

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * [Video] expands SDR video via BT.2446. Graphics and the reference-white fallback use BT.2408.
 * In that mapping an SDR code value (BT.709, a 2.4
 * display gamma) becomes display light with SDR white at the 203 cd/m² reference of a 1000 cd/m² HLG display
 * (BT.709 → BT.2020 primaries, in linear light), then the HLG inverse OOTF (system gamma 1.2) and the OETF: SDR white
 * lands at 75 % HLG, as BT.2408 recommends.
 */
object SdrHlg {
    private const val REF_WHITE = 203f / 1000f
    private const val GAMMA = 1.2f
    private const val A = 0.17883277f
    private const val B = 0.28466892f
    private const val C = 0.55991073f

    // BT.709 → BT.2020 (linear light), ITU-R BT.2087
    private val M = floatArrayOf(
        0.6274f, 0.3293f, 0.0433f,
        0.0691f, 0.9195f, 0.0114f,
        0.0164f, 0.0880f, 0.8956f,
    )

    private fun oetf(e: Float): Float {
        val x = e.coerceAtLeast(0f)
        return if (x <= 1f / 12f) sqrt(3f * x) else A * ln(12f * x - B) + C
    }

    /** One SDR code value triple (0..1) → HLG code values (0..1). [rgb] is overwritten. */
    fun apply(rgb: FloatArray) {
        val r0 = rgb[0].coerceIn(0f, 1f).pow(2.4f)
        val g0 = rgb[1].coerceIn(0f, 1f).pow(2.4f)
        val b0 = rgb[2].coerceIn(0f, 1f).pow(2.4f)
        // display light on the 1000 cd/m² display, normalised to its peak
        val r = (M[0] * r0 + M[1] * g0 + M[2] * b0) * REF_WHITE
        val g = (M[3] * r0 + M[4] * g0 + M[5] * b0) * REF_WHITE
        val b = (M[6] * r0 + M[7] * g0 + M[8] * b0) * REF_WHITE
        // inverse OOTF: scene light = display light · Yd^(1/γ − 1)
        val yd = 0.2627f * r + 0.6780f * g + 0.0593f * b
        val k = if (yd > 0f) yd.pow(1f / GAMMA - 1f) else 0f
        rgb[0] = oetf(max(0f, r * k)); rgb[1] = oetf(max(0f, g * k)); rgb[2] = oetf(max(0f, b * k))
    }

    // BT.2020 → BT.709 (linear light): the exact inverse of [M], so a neutral round trip comes back unchanged
    private val MI: FloatArray by lazy {
        val m = DoubleArray(9) { M[it].toDouble() }
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val k = m[8]
        val det = a * (e * k - f * h) - b * (d * k - f * g) + c * (d * h - e * g)
        doubleArrayOf(
            e * k - f * h, c * h - b * k, b * f - c * e,
            f * g - d * k, a * k - c * g, c * d - a * f,
            d * h - e * g, b * g - a * h, a * e - b * d,
        ).map { (it / det).toFloat() }.toFloatArray()
    }

    private fun inverseOetf(h: Float): Float {
        val x = h.coerceAtLeast(0f)
        return if (x <= 0.5f) x * x / 3f else (kotlin.math.exp((x - C) / A) + B) / 12f
    }

    private fun signedPow(x: Float, p: Float): Float = if (x < 0f) -(-x).pow(p) else x.pow(p)

    /**
     * The inverse of [apply], unclamped: HLG code values (0..1) → SDR code values, reference white (75 % HLG) at 1 and
     * what is brighter above it, colors outside BT.709 negative. The HLG export's graded HDR clip ([Effect]): the grade
     * works on SDR values, and a neutral one comes back as the clip's own signal with [wide]. [rgb] is overwritten.
     */
    fun toSdr(rgb: FloatArray) {
        val r = inverseOetf(rgb[0]); val g = inverseOetf(rgb[1]); val b = inverseOetf(rgb[2])
        // OOTF: display light = scene light · Ys^(γ − 1)
        val ys = 0.2627f * r + 0.6780f * g + 0.0593f * b
        val k = if (ys > 0f) ys.pow(GAMMA - 1f) / REF_WHITE else 0f
        val dr = r * k; val dg = g * k; val db = b * k
        rgb[0] = signedPow(MI[0] * dr + MI[1] * dg + MI[2] * db, 1f / 2.4f)
        rgb[1] = signedPow(MI[3] * dr + MI[4] * dg + MI[5] * db, 1f / 2.4f)
        rgb[2] = signedPow(MI[6] * dr + MI[7] * dg + MI[8] * db, 1f / 2.4f)
    }

    /** [apply] without the clamp to 0..1: SDR code values above white and below black (see [toSdr]). [rgb] is overwritten. */
    fun wide(rgb: FloatArray) {
        val r0 = signedPow(rgb[0], 2.4f); val g0 = signedPow(rgb[1], 2.4f); val b0 = signedPow(rgb[2], 2.4f)
        val r = (M[0] * r0 + M[1] * g0 + M[2] * b0) * REF_WHITE
        val g = (M[3] * r0 + M[4] * g0 + M[5] * b0) * REF_WHITE
        val b = (M[6] * r0 + M[7] * g0 + M[8] * b0) * REF_WHITE
        val yd = 0.2627f * r + 0.6780f * g + 0.0593f * b
        val k = if (yd > 0f) yd.pow(1f / GAMMA - 1f) else 0f
        rgb[0] = oetf(max(0f, r * k)); rgb[1] = oetf(max(0f, g * k)); rgb[2] = oetf(max(0f, b * k))
    }

    /**
     * [toSdr] ([toSdr] = true) or [wide] on the GPU, for the HLG export's graded HDR clip: its HLG signal (KlippHlgPass)
     * to SDR values before the grade and back after it. The way through SDR used to be the decoder path's tone mapping
     * (HDR peak at SDR white) and BT.2408 back, which don't undo each other: a grade of +5 % saturation took the clip's
     * mean from 0.65 to 0.41 HLG and its peak to 0.74. Both ways are the same formulas, so a neutral grade is the clip.
     */
    class Effect(internal val toSdr: Boolean) : androidx.media3.effect.GlEffect {
        override fun toGlShaderProgram(context: android.content.Context, useHdr: Boolean): androidx.media3.effect.GlShaderProgram = Program(shader(toSdr), useHdr)

        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        internal class Program(source: String, useHdr: Boolean) : androidx.media3.effect.BaseGlShaderProgram(useHdr, 1) {
            private val program = androidx.media3.common.util.GlProgram(TetraShaders.VERTEX, source).apply {
                setBufferAttribute("aFramePosition", androidx.media3.common.util.GlUtil.getNormalizedCoordinateBounds(), androidx.media3.common.util.GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            }

            override fun configure(inputWidth: Int, inputHeight: Int) = androidx.media3.common.util.Size(inputWidth, inputHeight)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    program.use()
                    program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    program.bindAttributesAndUniforms()
                    android.opengl.GLES20.glDrawArrays(android.opengl.GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    androidx.media3.common.util.GlUtil.checkGlError()
                } catch (e: Exception) {
                    throw androidx.media3.common.VideoFrameProcessingException(e, presentationTimeUs)
                }
            }

            override fun release() {
                super.release()
                try { program.delete() } catch (e: Exception) { throw androidx.media3.common.VideoFrameProcessingException(e) }
            }
        }
    }

    /** SDR video uses inverse tone mapping. Preserve reference white for graphics. */
    internal object Video : androidx.media3.effect.GlEffect {
        override fun toGlShaderProgram(context: android.content.Context, useHdr: Boolean) =
            Effect.Program(shader(false, video = true), useHdr)
    }

    internal class MatchedVideo(private val power: Float) : androidx.media3.effect.GlEffect {
        override fun toGlShaderProgram(context: android.content.Context, useHdr: Boolean) =
            Effect.Program(shader(false, video = true, power = power), useHdr)
    }

    /** Apply the measured exposure in Rec.709 display light before film stock, print and grain. */
    internal class FilmInput(private val power: Float) : androidx.media3.effect.GlEffect {
        override fun toGlShaderProgram(context: android.content.Context, useHdr: Boolean) =
            Effect.Program("""#version 100
precision highp float;
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 c = texture2D(uTexSampler, vTexSamplingCoord);
  vec3 d = pow(max(c.rgb, vec3(0.0)), vec3(2.4));
  float yd = dot(d, vec3(0.2126, 0.7152, 0.0722));
  ${gain(power)}
  gl_FragColor = vec4(pow(d, vec3(1.0 / 2.4)), c.a);
}
""", useHdr)
    }

    private fun gain(power: Float) = """
  // Preserve hue, zero and peak. Ease out toward saturated highlights.
  float peak = max(d.r, max(d.g, d.b));
  float gain = pow(max(yd, 0.000001), $power - 1.0);
  d *= min(mix(gain, 1.0, smoothstep(0.4, 1.0, peak)), 1.0 / max(peak, 0.000001));
"""

    /** GLSL mat3 (column-major) of a row-major 3×3. */
    private fun mat3(m: FloatArray) = "mat3(" + (0..2).joinToString(", ") { c -> (0..2).joinToString(", ") { r -> "%.9f".format(java.util.Locale.ROOT, m[r * 3 + c]) } } + ")"

    /** The shader of [Effect] (the same math as [toSdr] / [wide]). */
    internal fun shader(toSdr: Boolean, video: Boolean = false, power: Float = 1f): String = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
const float A = $A;
const float B = $B;
const float C = $C;
const float W = $REF_WHITE;
const vec3 L = vec3(0.2627, 0.6780, 0.0593);
float oetf(float x) { x = max(x, 0.0); return x <= 1.0 / 12.0 ? sqrt(3.0 * x) : A * log(12.0 * x - B) + C; }
float ioetf(float h) { h = max(h, 0.0); return h <= 0.5 ? h * h / 3.0 : (exp((h - C) / A) + B) / 12.0; }
vec3 spow(vec3 v, float p) { return sign(v) * pow(abs(v), vec3(p)); }
${if (video) androidx.media3.effect.KlippVideoColor.GLSL else ""}
void main() {
  vec4 c = texture2D(uTexSampler, vTexSamplingCoord);
""" + (if (toSdr) """
  vec3 s = vec3(ioetf(c.r), ioetf(c.g), ioetf(c.b));
  float ys = dot(s, L);
  vec3 d = ys > 0.0 ? s * (pow(ys, ${GAMMA - 1f}) / W) : vec3(0.0);
  gl_FragColor = vec4(spow(${mat3(MI)} * d, 1.0 / 2.4), c.a);
}
""" else """
  vec3 d = ${if (video) "videoHdr(c.rgb)" else "${mat3(M)} * spow(c.rgb, 2.4) * W"};
  float yd = dot(d, L);
${if (power == 1f) "" else """
  ${gain(power)}
  yd = dot(d, L);
"""}
  vec3 s = yd > 0.0 ? d * pow(yd, ${1f / GAMMA - 1f}) : vec3(0.0);
  gl_FragColor = vec4(oetf(s.r), oetf(s.g), oetf(s.b), c.a);
}
""")

    /** As a 33³ LUT for a clip's chain ([GradeNode.sdrToHlg]). */
    val lut: CubeLut by lazy {
        val n = 33
        val d = FloatArray(n * n * n * 3)
        val px = FloatArray(3)
        var i = 0
        for (bb in 0 until n) for (gg in 0 until n) for (rr in 0 until n) {
            px[0] = rr / (n - 1f); px[1] = gg / (n - 1f); px[2] = bb / (n - 1f)
            apply(px)
            for (k in 0..2) d[i++] = px[k].coerceIn(0f, 1f)
        }
        CubeLut("SDR→HLG (BT.2408)", n, d, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))
    }

    /** A title's or caption's bitmap (ARGB_8888, not premultiplied in getPixels) to HLG code values, in place. */
    fun bitmap(bmp: android.graphics.Bitmap): android.graphics.Bitmap {
        val out = if (bmp.isMutable) bmp else bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        val w = out.width; val h = out.height
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)
        val memo = HashMap<Int, Int>()
        val c = FloatArray(3)
        for (i in px.indices) {
            val p = px[i]
            val a = p ushr 24
            if (a == 0) continue
            val rgbIn = p and 0xFFFFFF
            val rgbOut = memo.getOrPut(rgbIn) {
                c[0] = ((rgbIn shr 16) and 255) / 255f; c[1] = ((rgbIn shr 8) and 255) / 255f; c[2] = (rgbIn and 255) / 255f
                apply(c)
                (Math.round(c[0] * 255f) shl 16) or (Math.round(c[1] * 255f) shl 8) or Math.round(c[2] * 255f)
            }
            px[i] = (a shl 24) or rgbOut
        }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }
}
