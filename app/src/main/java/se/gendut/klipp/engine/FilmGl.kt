package se.gendut.klipp.engine

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * The film (spektrafilm, [FilmFx]) on the GPU for playback and export: the same steps and tables as the
 * CPU path, in float textures (RGBA16F, OpenGL ES 3). If the phone has no float render targets, only the
 * color is applied (a baked LUT, as before) – better that than no image.
 *
 * [live] = (clip, node): the settings are read from [LiveGrades] every frame (playback), otherwise fixed (export).
 */
@UnstableApi
class FilmEffect(val film: Film, val live: Pair<Long, Int>? = null, val main: Boolean = false,
                 /** The short side of the clip's original (the film's input in the export), 0 = unknown: see [FilmFx.Frame]. */
                 val refShort: Int = 0,
                 /** The node's mix: the film is blended with its input by it, like the node's color (live: read from [LiveGrades]). */
                 val mix: Float = 1f,
                 /** The node's key (window, qualifier) from its color pass: the film applies only there. */
                 val link: se.gendut.klipp.engine.NodeKeyLink? = null,
                 val wide: Boolean = false,
                 val filmSource: VideoHdr.Kind? = null,
                 internal val expandPrint: Boolean = false) : GlEffect {
    private val curve = when {
        expandPrint && film.input != OpenDrt.Input.REC709.key -> 4
        expandPrint -> 3
        !wide || film.effectsOnly || filmSource == null -> 1
        else -> 2
    }
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (FilmGl.floatTargets()) {
            try {
                return FilmGl.Program(film, live, useHdr, main, refShort, mix, link, wide, curve)
            } catch (e: Exception) {
                se.gendut.klipp.CrashReport.note("film: GPU path could not start (${e.message}) – color only")
            }
        }
        if (live == null) FilmGl.colorOnly.incrementAndGet()
        // the colors alone, still within the node's window and qualifier (its key)
        try {
            return FilmGl.ColorProgram(film, live, useHdr, mix, link, wide, curve)
        } catch (e: Exception) {
            se.gendut.klipp.CrashReport.note("film: color pass could not start (${e.message}) – LUT")
        }
        // color only: spektrafilm's chain baked into a LUT (as the node did before the spatial effects); effects only:
        // nothing
        // (and nothing where the film was only for a part of the picture: this pass doesn't know which)
        val p = if (film.effectsOnly || link?.keyed == true) GradeNode(0).params() else GradeNode(0).params().let { n ->
            GradeNode.Params(n.lift, n.gammaExp, n.gain, n.offset, n.contrast, n.pivot, n.wb, n.sat, n.hueMat, mix.coerceIn(0f, 1f), null, Spektra.composite(null, 0f, film), 1f)
        }
        return GradeNodeEffect(p, wideGrade = wide, filmFallback = curve).toGlShaderProgram(context, useHdr)
    }

    override fun equals(other: Any?) = other is FilmEffect && other.film == film && other.live == live && other.main == main && other.refShort == refShort && other.mix == mix && other.wide == wide && other.curve == curve
    override fun hashCode() = (((((film.hashCode() * 31 + (live?.hashCode() ?: 0)) * 31 + main.hashCode()) * 31 + refShort) * 31 + mix.hashCode()) * 31 + wide.hashCode()) * 31 + curve
}

@UnstableApi
object FilmGl {
    @Volatile private var probed: Boolean? = null
    /** How many times a film that isn't being edited live (an export, a render) got its colors without grain, halation and the rest. */
    internal val colorOnly = java.util.concurrent.atomic.AtomicInteger()
    // The export dialog has no GL context. Only the renderer may run the probe.
    internal val knownColorOnlyFallback: Boolean get() = probed == false

    /** EXT_disjoint_timer_query's GPU time query. */
    private const val GL_TIME_ELAPSED = 0x88BF

    /** Benchmarks only: each stage's GPU time (timer queries; waits for the results after each frame). Null in the app. */
    @Volatile var profile: ((String, Double) -> Unit)? = null

    /**
     * The full-resolution blurs of a pyramid in two passes (see [BLUR_H4], [BLUR_V_SUM]) instead of two per element
     * plus the sum. Off: the original pass per element (tests compare the two).
     */
    @Volatile var fusedBlur = true

    /**
     * The grain's sublayer table ([FilmFx.Setup.layerTab], a row per color and layer) as a row per color with the three
     * layers in r, g and b: they are read at the same density, so one read replaces three.
     */
    internal fun packLayers(t: FloatArray) = FloatArray(9 * FilmFx.LAYER_N) {
        val i = it / 3 % FilmFx.LAYER_N; val c = it / 3 / FilmFx.LAYER_N
        t[(c * 3 + it % 3) * FilmFx.LAYER_N + i]
    }

    /** Can this context render to RGBA16F (OpenGL ES 3 + EXT_color_buffer_(half_)float)? Probed once. */
    fun floatTargets(): Boolean {
        probed?.let { return it }
        val ok = runCatching {
            val ver = GLES20.glGetString(GLES20.GL_VERSION) ?: ""
            if (!ver.contains("OpenGL ES 3")) return@runCatching false
            val tex = GlUtil.createTexture(16, 16, true)
            val fbo = GlUtil.createFboForTexture(tex)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
            st == GLES20.GL_FRAMEBUFFER_COMPLETE
        }.getOrDefault(false)
        if (!ok) se.gendut.klipp.CrashReport.note("film: no float textures – color only (LUT)")
        probed = ok
        return ok
    }

    // ------------------------------------------------------------------------------------------- shaders

    private const val VS = """#version 300 es
in vec4 aPos;
void main() { gl_Position = aPos; }
"""

    /** The shaders' start without the single output (for the passes that write several images at once). */
    private const val HEAD_BASE = """#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp sampler3D;
int reflectI(int i, int n) {
  if (i >= 0 && i < n) return i;
  int p = 2 * n;
  i = i % p;
  if (i < 0) i += p;
  return i >= n ? p - 1 - i : i;
}
ivec2 reflect2(ivec2 p, ivec2 n) { return ivec2(reflectI(p.x, n.x), reflectI(p.y, n.y)); }
"""

    private const val HEAD = HEAD_BASE + """out vec4 outColor;
"""

    // Reference white = 1 in the extended BT.709 signal. Keep one scale for
    // all channels. Film sees its usual range, including the spatial passes.
    // Restore the scale before key/mix so a zero mask passes the original.
    // 0 SDR, 1 extended (effects only or a later print), 2 HDR display light,
    // 3 SDR video printed for HDR, 4 camera Log. Both use the stock's original input.
    internal const val FILM_RANGE = androidx.media3.effect.KlippVideoColor.GLSL + """
uniform int uWideFilm;
float filmPeak(vec3 c) { return max(1.0, max(c.r, max(c.g, c.b))); }
vec3 filmDisplay(vec3 c) {
  return videoTo2020 * (sign(c) * pow(abs(c), vec3(2.4)) * 0.203);
}
vec3 filmBase(vec3 c) {
  if (uWideFilm == 0 || uWideFilm >= 3) return c;
  if (uWideFilm == 1) return max(c, vec3(0.0)) / filmPeak(c);
  // Print the same colours as the SDR monitor, including bright saturated lights.
  return videoSdr(filmDisplay(c));
}
// The unprinted side of a partial mix or mask must reach the same HDR
// values as an ungraded video. Convert it to the print's working space.
vec3 filmDry(vec3 src, float amount) {
  if (uWideFilm != 3 || amount >= 1.0) return src;
  vec3 light = videoTo709 * videoHdr(src) / 0.203;
  return sign(light) * pow(abs(light), vec3(1.0 / 2.4));
}
vec3 filmResult(vec3 src, vec3 result) {
  // The colour-only fallback lacks the camera decode table. Keep its
  // original print instead of treating Log codes as display light.
  if (uWideFilm == 0 || uWideFilm == 4) return result;
  if (uWideFilm == 1) return result * filmPeak(src) + min(src, vec3(0.0));
  // Restore only the luminance above reference white. A single hot channel
  // must not change the stock's input colour or tint the resulting print.
  // Use the pre-print signal for the highlight scale. The print has already
  // compressed these differences and must not itself be inverse tone mapped.
  vec3 display = uWideFilm == 3 ? videoHdr(src) : filmDisplay(src);
  float y = dot(videoLuma, display);
  float scale = pow(max(1.0, y / 0.203), 1.0 / 2.4);
  float limit = pow(1.0 / 0.203, 1.0 / 2.4) / filmPeak(result);
  return result * min(scale, limit);
}
"""

    /** The input (code values) → the film's raw exposure; the image is mirrored out to the padded size. */
    private const val EXPOSE = HEAD + FILM_RANGE + """
uniform sampler2D uIn;
uniform ivec2 uInSize;
uniform sampler2D uDecode;
uniform float uDecodeN;
uniform sampler3D uLutE;
uniform float uLutN;
uniform float uEv;
float dec(float v) { return texture(uDecode, vec2((clamp(v, 0.0, 1.0) * (uDecodeN - 1.0) + 0.5) / uDecodeN, 0.5)).r; }
void main() {
  ivec2 p = reflect2(ivec2(gl_FragCoord.xy), uInSize);
  vec3 c = filmBase(texelFetch(uIn, p, 0).rgb);
  vec3 lin = max(vec3(dec(c.r), dec(c.g), dec(c.b)), vec3(0.0));
  float m = max(lin.r, max(lin.g, lin.b));
  vec3 raw = vec3(0.0);
  if (m > 1e-12) {
    vec3 n = lin / m;
    raw = texture(uLutE, (n * (uLutN - 1.0) + 0.5) / uLutN).rgb * m * uEv;
  }
  outColor = vec4(max(raw, vec3(0.0)), 1.0);
}
"""

    /** Halving with the largest value (2×2) – the image's largest raw exposure, level by level down to 1×1. */
    private const val MAXHALF = HEAD + """
uniform sampler2D uSrc;
uniform ivec2 uSrcSize;
void main() {
  ivec2 q = ivec2(gl_FragCoord.xy) * 2;
  vec3 a = max(texelFetch(uSrc, reflect2(q, uSrcSize), 0).rgb, texelFetch(uSrc, reflect2(q + ivec2(1, 0), uSrcSize), 0).rgb);
  vec3 b = max(texelFetch(uSrc, reflect2(q + ivec2(0, 1), uSrcSize), 0).rgb, texelFetch(uSrc, reflect2(q + ivec2(1, 1), uSrcSize), 0).rgb);
  outColor = vec4(max(a, b), 1.0);
}
"""

    /** Highlight boost (spektrafilm's boost_highlights, like [FilmFx.boost]) with the image's largest raw exposure. */
    private const val BOOST = HEAD + """
uniform sampler2D uSrc;
uniform sampler2D uMax;
uniform float uBoostEv;
uniform float uProtectEv;
uniform float uRange;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 x = texelFetch(uSrc, p, 0).rgb;
  vec3 m3 = texelFetch(uMax, ivec2(0, 0), 0).rgb;
  float mx = max(m3.r, max(m3.g, m3.b));
  float x0 = clamp(0.184 * exp2(uProtectEv), 0.0, mx);
  if (mx > 0.0 && x0 < mx) {
    float a = pow(28.0, 1.0 - uRange);
    // mx is a spatial average. Keep point lights above it at the requested gain.
    // Normalize before scaling, using the quadratic limit near the protected range.
    float t = a * ((mx - x0) / mx);
    vec3 u = (clamp(x, vec3(x0), vec3(mx)) - x0) / (mx - x0);
    vec3 v = t * u;
    vec3 ratio = t < 0.01 ? u * u :
        max(exp(v) - v - 1.0, vec3(0.0)) / (exp(t) - t - 1.0);
    x += (exp2(uBoostEv) - 1.0) * min(x, max(x, vec3(mx)) * ratio);
  }
  outColor = vec4(x, 1.0);
}
"""

    /** Separable Gaussian (mirrored edges). With uAcc: the result × uW is added to the accumulator. */
    private const val BLUR = HEAD + """
uniform sampler2D uSrc;
uniform ivec2 uSrcSize;
uniform ivec2 uDir;
uniform int uR;
uniform float uK[24];
uniform int uUseAcc;
uniform sampler2D uAcc;
uniform vec3 uW;
// 1: the detail (the source minus its blur) instead of the blur – small numbers, kept precisely in a half-float image
uniform int uDetail;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 s = vec3(0.0);
  // the source has the target's size: only the blurred axis can leave the image, and only near its edges
  int a = uDir.x == 1 ? p.x : p.y;
  int n = uDir.x == 1 ? uSrcSize.x : uSrcSize.y;
  if (a >= uR && a + uR < n) {
    for (int t = 0; t <= 2 * uR; t++) s += uK[t] * texelFetch(uSrc, p + uDir * (t - uR), 0).rgb;
  } else {
    for (int t = 0; t <= 2 * uR; t++) s += uK[t] * texelFetch(uSrc, reflect2(p + uDir * (t - uR), uSrcSize), 0).rgb;
  }
  if (uDetail == 1) s = texelFetch(uSrc, p, 0).rgb - s;
  if (uUseAcc == 1) s = texelFetch(uAcc, p, 0).rgb + uW * s;
  outColor = vec4(s, 1.0);
}
"""

    /**
     * Vertical Gaussian and halving in one: 2×2 mean of four vertical blurs (the start of the next level). The two rows
     * of a column share all texels but one, so each texel is read once and carried to the next tap: 4R + 4 reads instead
     * of 8R + 4. Every sum has the same terms in the same order as four separate blurs.
     */
    internal const val BLUR_V_HALF = HEAD + """
uniform sampler2D uSrc;
uniform ivec2 uSrcSize;
uniform int uR;
uniform float uK[24];
vec3 at(ivec2 p) { return texelFetch(uSrc, reflect2(p, uSrcSize), 0).rgb; }
void main() {
  ivec2 q = ivec2(gl_FragCoord.xy) * 2;
  vec3 s00 = vec3(0.0); vec3 s10 = vec3(0.0); vec3 s01 = vec3(0.0); vec3 s11 = vec3(0.0);
  vec3 a = at(q + ivec2(0, -uR));
  vec3 b = at(q + ivec2(1, -uR));
  for (int t = 0; t <= 2 * uR; t++) {
    vec3 an = at(q + ivec2(0, t + 1 - uR));
    vec3 bn = at(q + ivec2(1, t + 1 - uR));
    s00 += uK[t] * a; s10 += uK[t] * b; s01 += uK[t] * an; s11 += uK[t] * bn;
    a = an; b = bn;
  }
  outColor = vec4(0.25 * (s00 + s10 + s01 + s11), 1.0);
}
"""

    /** Halving (2×2 mean) of a level. */
    private const val HALF = HEAD + """
uniform sampler2D uSrc;
uniform ivec2 uSrcSize;
void main() {
  ivec2 q = ivec2(gl_FragCoord.xy) * 2;
  vec3 s = texelFetch(uSrc, reflect2(q, uSrcSize), 0).rgb + texelFetch(uSrc, reflect2(q + ivec2(1, 0), uSrcSize), 0).rgb
         + texelFetch(uSrc, reflect2(q + ivec2(0, 1), uSrcSize), 0).rgb + texelFetch(uSrc, reflect2(q + ivec2(1, 1), uSrcSize), 0).rgb;
  outColor = vec4(0.25 * s, 1.0);
}
"""

    /** A level's sum: the coarser level's sum upscaled (bilinearly) + weight × element (up to two). */
    private const val LEVEL = HEAD + """
uniform int uUseUp;
uniform sampler2D uUp;
uniform vec2 uUpSize;
uniform int uN;
uniform sampler2D uE0;
uniform sampler2D uE1;
uniform vec3 uW0;
uniform vec3 uW1;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 s = vec3(0.0);
  if (uUseUp == 1) s = texture(uUp, (vec2(p) + 0.5) * 0.5 / uUpSize).rgb;
  if (uN > 0) s += uW0 * texelFetch(uE0, p, 0).rgb;
  if (uN > 1) s += uW1 * texelFetch(uE1, p, 0).rgb;
  outColor = vec4(s, 1.0);
}
"""

    /**
     * The horizontal Gaussians of up to four elements in one pass (one image per element): the source is read once
     * per tap. Each element's taps sit centered in its array (zeros outside its radius), so every element's sum is
     * exactly the one [BLUR] makes.
     */
    private const val BLUR_H4 = HEAD_BASE + """
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
layout(location = 2) out vec4 o2;
layout(location = 3) out vec4 o3;
uniform sampler2D uSrc;
uniform ivec2 uSrcSize;
uniform int uR;
uniform float uK0[24];
uniform float uK1[24];
uniform float uK2[24];
uniform float uK3[24];
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 s0 = vec3(0.0); vec3 s1 = vec3(0.0); vec3 s2 = vec3(0.0); vec3 s3 = vec3(0.0);
  if (p.x >= uR && p.x + uR < uSrcSize.x) {
    for (int t = 0; t <= 2 * uR; t++) {
      vec3 v = texelFetch(uSrc, p + ivec2(t - uR, 0), 0).rgb;
      s0 += uK0[t] * v; s1 += uK1[t] * v; s2 += uK2[t] * v; s3 += uK3[t] * v;
    }
  } else {
    for (int t = 0; t <= 2 * uR; t++) {
      vec3 v = texelFetch(uSrc, reflect2(p + ivec2(t - uR, 0), uSrcSize), 0).rgb;
      s0 += uK0[t] * v; s1 += uK1[t] * v; s2 += uK2[t] * v; s3 += uK3[t] * v;
    }
  }
  o0 = vec4(s0, 1.0); o1 = vec4(s1, 1.0); o2 = vec4(s2, 1.0); o3 = vec4(s3, 1.0);
}
"""

    /**
     * Full resolution in one pass: the coarser sum upscaled + weight × the image + each element's vertical Gaussian
     * (of its horizontal image from [BLUR_H4]) × its weight – what [LEVEL] and one [BLUR] per element did, summed in
     * 32 bits instead of being stored at 16 bits after every element.
     */
    private val BLUR_V_SUM = HEAD + """
uniform sampler2D uSrc;
uniform ivec2 uSrcSize;
uniform vec3 uW0;
uniform int uUseUp;
uniform sampler2D uUp;
uniform vec2 uUpSize;
uniform int uN;
uniform sampler2D uH0;
uniform sampler2D uH1;
uniform sampler2D uH2;
uniform sampler2D uH3;
uniform int uR0;
uniform int uR1;
uniform int uR2;
uniform int uR3;
uniform float uK0[24];
uniform float uK1[24];
uniform float uK2[24];
uniform float uK3[24];
uniform vec3 uWe0;
uniform vec3 uWe1;
uniform vec3 uWe2;
uniform vec3 uWe3;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 s = vec3(0.0);
  if (uUseUp == 1) s = texture(uUp, (vec2(p) + 0.5) * 0.5 / uUpSize).rgb;
  s += uW0 * texelFetch(uSrc, p, 0).rgb;
""" + (0..3).joinToString("") { i -> """  if (uN > $i) {
    vec3 v = vec3(0.0);
    if (p.y >= uR$i && p.y + uR$i < uSrcSize.y) {
      for (int t = 0; t <= 2 * uR$i; t++) v += uK$i[t] * texelFetch(uH$i, p + ivec2(0, t - uR$i), 0).rgb;
    } else {
      for (int t = 0; t <= 2 * uR$i; t++) v += uK$i[t] * texelFetch(uH$i, reflect2(p + ivec2(0, t - uR$i), uSrcSize), 0).rgb;
    }
    s += uWe$i * v;
  }
""" } + """  outColor = vec4(s, 1.0);
}
"""

    private const val CURVES = """
uniform sampler2D uCurve;
uniform float uCurveN;
uniform vec2 uLe;
float curveAt(float row, int c, float v) {
  float x = clamp((v - uLe.x) / (uLe.y - uLe.x), 0.0, 1.0) * (uCurveN - 1.0);
  vec3 t = texture(uCurve, vec2((x + 0.5) / uCurveN, (row + 0.5) / 2.0)).rgb;
  return c == 0 ? t.r : (c == 1 ? t.g : t.b);
}
vec3 curves(float row, vec3 le) { return vec3(curveAt(row, 0, le.r), curveAt(row, 1, le.g), curveAt(row, 2, le.b)); }
"""

    /** The couplers' inhibition: density without couplers → silver → the inhibition per receiving layer. */
    private const val DEVELOP1 = HEAD + CURVES + """
uniform sampler2D uRaw;
uniform mat3 uM;
uniform int uPositive;
uniform vec3 uDmax;
void main() {
  vec3 le = log(max(texelFetch(uRaw, ivec2(gl_FragCoord.xy), 0).rgb, vec3(0.0)) + 1e-10) / log(10.0);
  vec3 d = curves(0.0, le);
  vec3 silver = uPositive == 1 ? uDmax - d : d;
  outColor = vec4(uM * silver, 1.0);
}
"""

    /** Development with the couplers (their diffused inhibition) and the grain. */
    private const val DEVELOP2 = HEAD + CURVES + """
uniform sampler2D uRaw;
uniform int uCouplers;
uniform sampler2D uCorr;
uniform int uGrain;
uniform sampler2D uLayer;
uniform float uLayerN;
uniform vec3 uDmax;
uniform vec3 uN[3];
uniform vec3 uOd[3];
uniform vec3 uLo[3];
uniform vec3 uHi[3];
uniform vec3 uUniformity;
uniform vec3 uGrainDmin;
uniform float uChroma;
uniform float uGrainAmount;
uniform uint uSeed;
uint st;
uint pcg(uint v) { uint s = v * 747796405u + 2891336453u; uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u; return (w >> 22u) ^ w; }
float uni() { st = pcg(st); return (float(st >> 8u) + 0.5) / 16777216.0; }
float normal() { return sqrt(-2.0 * log(uni())) * cos(6.283185307179586 * uni()); }
float poisson(float mu) {
  if (mu <= 0.0) return 0.0;
  if (mu < 6.0) {
    float l = exp(-mu);
    float k = 0.0;
    float p = uni();
    for (int i = 0; i < 64; i++) { if (p <= l) break; k += 1.0; p *= uni(); }
    return k;
  }
  return max(0.0, floor(mu + sqrt(mu) * normal() + 0.5));
}
// the three sublayers of color c in one read (see packLayers)
vec3 layersAt(int c, float d) {
  float dm = c == 0 ? uDmax.r : (c == 1 ? uDmax.g : uDmax.b);
  float x = dm > 0.0 ? clamp(d / dm, 0.0, 1.0) * (uLayerN - 1.0) : 0.0;
  return texture(uLayer, vec2((x + 0.5) / uLayerN, (float(c) + 0.5) / 3.0)).rgb;
}
float comp(vec3 v, int c) { return c == 0 ? v.r : (c == 1 ? v.g : v.b); }
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 le = log(max(texelFetch(uRaw, p, 0).rgb, vec3(0.0)) + 1e-10) / log(10.0);
  vec3 d;
  if (uCouplers == 1) d = curves(1.0, le - texelFetch(uCorr, p, 0).rgb); else d = curves(0.0, le);
  if (uGrain == 1) {
    st = pcg(uint(p.x) + pcg(uint(p.y) + pcg(uSeed)));
    vec3 g = vec3(0.0);
    for (int c = 0; c < 3; c++) {
      vec3 dls = layersAt(c, comp(d, c));
      float sum = 0.0;
      for (int l = 0; l < 3; l++) {
        float n = comp(uN[l], c);
        if (n <= 0.0) continue;
        float dl = comp(dls, l) + comp(uLo[l], c);
        float pr = clamp(dl / comp(uHi[l], c), 1e-6, 1.0 - 1e-6);
        float sat = 1.0 - pr * comp(uUniformity, c) * (1.0 - 1e-6);
        sum += poisson(n * pr / sat) * comp(uOd[l], c) * sat;
      }
      g[c] = sum - comp(uGrainDmin, c);
    }
    // grain color: the noise is pulled toward its mean over the channels; the amount amplifies it
    vec3 nz = g - d;
    float m = (nz.r + nz.g + nz.b) / 3.0;
    d = d + uGrainAmount * (vec3(m) + uChroma * (nz - vec3(m)));
  }
  outColor = vec4(d, 1.0);
}
"""

    /** Printing and scanning → linear sRGB (+ glare in the paper). */
    private const val PRINT = HEAD + """
uniform sampler2D uD;
uniform int uPrinting;
uniform sampler3D uLutP;
uniform float uPrintOff;
uniform vec3 uPLo;
uniform vec3 uPHi;
uniform float uLutN;
uniform sampler2D uPrintCurve;
uniform float uCurveN;
uniform vec2 uPrLe;
uniform sampler3D uScan;
uniform float uScanN;
uniform vec3 uScanLo;
uniform vec3 uScanHi;
uniform int uGlare;
uniform vec2 uGlareLn;
uniform uint uSeed;
uniform int uMode;
uint pcg(uint v) { uint s = v * 747796405u + 2891336453u; uint w = ((s >> ((s >> 28u) + 4u)) ^ s) * 277803737u; return (w >> 22u) ^ w; }
vec3 fracOf(vec3 v, vec3 lo, vec3 hi) { return clamp((v - lo) / (hi - lo), 0.0, 1.0); }
float pc(int c, float v) {
  float x = clamp((v - uPrLe.x) / (uPrLe.y - uPrLe.x), 0.0, 1.0) * (uCurveN - 1.0);
  vec3 t = texture(uPrintCurve, vec2((x + 0.5) / uCurveN, 0.5)).rgb;
  return c == 0 ? t.r : (c == 1 ? t.g : t.b);
}
float dec(float v) { return v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4); }
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 c = texelFetch(uD, p, 0).rgb;
  if (uPrinting == 1) {
    // uMode 1: uD is the paper's exposure (linear, blurred by the enlarger's filter); 2: write it and stop
    vec3 le = uMode == 1 ? log(max(c, vec3(0.0)) + 1e-10) / log(10.0)
                         : texture(uLutP, (fracOf(c, uPLo, uPHi) * (uLutN - 1.0) + 0.5) / uLutN).rgb + vec3(uPrintOff);
    if (uMode == 2) { outColor = vec4(exp2(le * log2(10.0)), 1.0); return; }
    c = vec3(pc(0, le.r), pc(1, le.g), pc(2, le.b));
  }
  vec3 e = texture(uScan, (fracOf(c, uScanLo, uScanHi) * (uScanN - 1.0) + 0.5) / uScanN).rgb;
  vec3 lin = vec3(dec(e.r), dec(e.g), dec(e.b));
  if (uGlare == 1) {
    uint s = pcg(uint(p.x) * 7919u + pcg(uint(p.y) * 104729u + pcg(uSeed ^ 0x9e3779b9u)));
    s = pcg(s); float u1 = (float(s >> 8u) + 0.5) / 16777216.0;
    s = pcg(s); float u2 = (float(s >> 8u) + 0.5) / 16777216.0;
    float z = sqrt(-2.0 * log(u1)) * cos(6.283185307179586 * u2);
    lin += vec3(exp(uGlareLn.x + uGlareLn.y * z) / 100.0);
  }
  outColor = vec4(lin, 1.0);
}
"""

    /** Last: the scanner's sharpening (vertical half of the blur here), the display encoding. */
    private const val FINAL = HEAD + FILM_RANGE + """
uniform sampler2D uL;
uniform int uSharp;
uniform sampler2D uH;
uniform ivec2 uSrcSize;
uniform int uR;
uniform float uK[24];
uniform float uAmount;
// 1: uH holds the horizontal pass as detail (l − blur): the vertical pass rebuilds the blur from l − detail in 32 bits
uniform int uSharpDetail;
uniform int uDisplay;
// the image's own alpha (green screen before the grade) – the film steps only process color
uniform sampler2D uA;
// the node's mix: the film blended with its input (the node's own output), like the node's color
uniform float uMix;
// the node's key (window × qualifier) from its color pass – the film only applies there (see NodeKeyLink)
uniform int uUseKey;
uniform sampler2D uKey;
// effects only (FilmFx.keepColors): the input × the film's output / the film's colors alone (uLut), in linear light
uniform int uKeep;
uniform sampler3D uLut;
uniform float uLutN;
uniform sampler2D uDecode;
uniform float uDecodeN;
uniform sampler2D uEncode;
uniform float uEncodeN;
uniform float uLinMax;
float enc(float v) { return v <= 0.0031308 ? v * 12.92 : 1.055 * pow(v, 1.0 / 2.4) - 0.055; }
float dsp(float v) { return v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4); }
float tab(sampler2D t, float n, float x) { return texture(t, vec2((clamp(x, 0.0, 1.0) * (n - 1.0) + 0.5) / n, 0.5)).r; }
vec3 encodeLin(vec3 lin) {
  vec3 u = sqrt(sqrt(clamp(lin / uLinMax, 0.0, 1.0)));
  return vec3(tab(uEncode, uEncodeN, u.r), tab(uEncode, uEncodeN, u.g), tab(uEncode, uEncodeN, u.b));
}
uniform vec3 uSceneY;
vec3 cameraLight(vec3 c) {
  return vec3(tab(uDecode, uDecodeN, c.r), tab(uDecode, uDecodeN, c.g), tab(uDecode, uDecodeN, c.b));
}
vec3 logPrint(vec3 c, vec3 result) {
  // Use the same scene-linear decode as EXPOSE. Y=1 is diffuse white.
  // A smooth shoulder in stops leaves everything below it untouched
  // and approaches the 1000 nit target without flattening bright lights.
  float y = dot(uSceneY, cameraLight(c));
  float stops = log2(max(1.0, y));
  float s2 = stops * stops;
  float gain = 1.0 + (1.0 / 0.203 - 1.0) * s2 / (s2 + 5.0);
  return result * pow(gain, 1.0 / 2.4);
}
vec3 keepColors(vec3 l, vec3 c) {
  // The denominator is particularly sensitive to interpolation near
  // black. Match FilmFx.trilinear with highp weights at the LUT edges too.
  vec3 pos = clamp(c, 0.0, 1.0) * (uLutN - 1.0);
  ivec3 cell = min(ivec3(pos), ivec3(int(uLutN) - 2));
  vec3 w = pos - vec3(cell);
  vec3 lo = mix(
      mix(texelFetch(uLut, cell, 0).rgb, texelFetch(uLut, cell + ivec3(1,0,0), 0).rgb, w.x),
      mix(texelFetch(uLut, cell + ivec3(0,1,0), 0).rgb, texelFetch(uLut, cell + ivec3(1,1,0), 0).rgb, w.x), w.y);
  vec3 hi = mix(
      mix(texelFetch(uLut, cell + ivec3(0,0,1), 0).rgb, texelFetch(uLut, cell + ivec3(1,0,1), 0).rgb, w.x),
      mix(texelFetch(uLut, cell + ivec3(0,1,1), 0).rgb, texelFetch(uLut, cell + ivec3(1,1,1), 0).rgb, w.x), w.y);
  vec3 f0 = clamp(mix(lo, hi, w.z), 0.0, 1.0);
  vec3 l0 = uDisplay == 1 ? pow(f0, vec3(2.4)) : vec3(dsp(f0.r), dsp(f0.g), dsp(f0.b));
  vec3 r = clamp((l + vec3(0.002)) / (l0 + vec3(0.002)), 0.0, 16.0);
  vec3 lin = cameraLight(c);
  // as a change in code values (below a log curve's black the code stays)
  return c + encodeLin(lin * r) - encodeLin(lin);
}
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec3 l = texelFetch(uL, p, 0).rgb;
  if (uSharp == 1) {
    vec3 b = vec3(0.0);
    for (int t = 0; t <= 2 * uR; t++) {
      ivec2 q = reflect2(p + ivec2(0, t - uR), uSrcSize);
      b += uK[t] * (uSharpDetail == 1 ? texelFetch(uL, q, 0).rgb - texelFetch(uH, q, 0).rgb : texelFetch(uH, q, 0).rgb);
    }
    l = l + uAmount * (l - b);
  }
  l = clamp(l, 0.0, 1.0);
  vec4 src = texelFetch(uA, p, 0);
  vec3 o = uKeep == 1 ? keepColors(l, filmBase(src.rgb)) : (uDisplay == 1 ? pow(l, vec3(1.0 / 2.4)) : vec3(enc(l.r), enc(l.g), enc(l.b)));
  float m = uMix * (uUseKey == 1 ? texelFetch(uKey, p, 0).r : 1.0);
  vec3 printed = uWideFilm == 4 ? logPrint(src.rgb, o) : filmResult(src.rgb, o);
  outColor = vec4(mix(filmDry(src.rgb, m), printed, m), src.a);
}
"""

    /** Fallback: color only (spektrafilm's chain baked into a LUT), if the float path fails on the phone. */
    private const val COLOR_ONLY = HEAD + FILM_RANGE + """
uniform sampler2D uIn;
uniform sampler3D uLut;
uniform float uLutN;
// effects only: the image unchanged
uniform int uPass;
uniform float uMix;
uniform int uUseKey;
uniform sampler2D uKey;
void main() {
  vec4 c = texelFetch(uIn, ivec2(gl_FragCoord.xy), 0);
  float m = uMix * (uUseKey == 1 ? texelFetch(uKey, ivec2(gl_FragCoord.xy), 0).r : 1.0);
  vec3 base = clamp(filmBase(c.rgb), 0.0, 1.0);
  vec3 color = texture(uLut, (base * (uLutN - 1.0) + 0.5) / uLutN).rgb;
  outColor = uPass == 1 ? c : vec4(mix(filmDry(c.rgb, m), filmResult(c.rgb, color), m), c.a);
}
"""

    private const val COPY = HEAD + """
uniform sampler2D uIn;
void main() { outColor = texelFetch(uIn, ivec2(gl_FragCoord.xy), 0); }
"""

    // ------------------------------------------------------------------------------------------- GL helpers

    private class Prog(fs: String) {
        val id: Int
        private val loc = HashMap<String, Int>()
        private var unit = 0

        init {
            val v = compile(GLES20.GL_VERTEX_SHADER, VS)
            val f = try { compile(GLES20.GL_FRAGMENT_SHADER, fs) } catch (e: Exception) { GLES20.glDeleteShader(v); throw e }
            id = GLES20.glCreateProgram()
            GLES20.glAttachShader(id, v); GLES20.glAttachShader(id, f)
            GLES20.glBindAttribLocation(id, 0, "aPos")
            GLES20.glLinkProgram(id)
            val st = IntArray(1)
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, st, 0)
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            if (st[0] != GLES20.GL_TRUE) { val log = GLES20.glGetProgramInfoLog(id); GLES20.glDeleteProgram(id); throw IllegalStateException("film: link: $log") }
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val st = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
            if (st[0] != GLES20.GL_TRUE) { val log = GLES20.glGetShaderInfoLog(s); GLES20.glDeleteShader(s); throw IllegalStateException("film: shader: $log") }
            return s
        }

        private fun l(name: String) = loc.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }

        fun use() { GLES20.glUseProgram(id); unit = 0 }
        fun i1(n: String, v: Int) = GLES20.glUniform1i(l(n), v)
        fun i2(n: String, a: Int, b: Int) = GLES20.glUniform2i(l(n), a, b)
        fun u1(n: String, v: Int) = GLES30.glUniform1ui(l(n), v)
        fun f1(n: String, v: Float) = GLES20.glUniform1f(l(n), v)
        fun f2(n: String, a: Float, b: Float) = GLES20.glUniform2f(l(n), a, b)
        fun f3(n: String, a: Float, b: Float, c: Float) = GLES20.glUniform3f(l(n), a, b, c)
        fun f3v(n: String, v: FloatArray) = GLES20.glUniform3fv(l(n), v.size / 3, v, 0)
        fun fv(n: String, v: FloatArray) = GLES20.glUniform1fv(l(n), v.size, v, 0)
        fun mat3(n: String, m: FloatArray) = GLES20.glUniformMatrix3fv(l(n), 1, false, m, 0)
        fun tex(n: String, target: Int, texId: Int) {
            val u = unit++
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u)
            GLES20.glBindTexture(target, texId)
            GLES20.glUniform1i(l(n), u)
        }
        fun delete() = GLES20.glDeleteProgram(id)
    }

    /**
     * The node's key this frame ([NodeKeyLink]: its window/qualifier); none = the film applies everywhere. The sampler
     * gets its own unit also without a key ([input] stands in, unread): a program keeps its uniforms, so uKey would stay
     * on the unit of the last frame with a key, which the next table then takes – a sampler3D there makes the draw fail.
     */
    private fun bindKey(p: Prog, link: NodeKeyLink?, input: Int) {
        val k = link?.key()
        p.i1("uUseKey", if (k != null) 1 else 0)
        p.tex("uKey", GLES20.GL_TEXTURE_2D, k ?: input)
    }

    /** A float image to render into. */
    private class Tex(val w: Int, val h: Int) {
        val id: Int = GlUtil.createTexture(w, h, true)
        val fbo: Int = GlUtil.createFboForTexture(id)
        init {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        fun delete() { GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0); GLES20.glDeleteTextures(1, intArrayOf(id), 0) }
    }

    // Half.toHalf gives the half-float bit pattern, which is exactly what the 16-bit texture upload expects
    @android.annotation.SuppressLint("HalfFloat")
    private fun halfBuf(v: FloatArray, comps: Int, outComps: Int): ShortBuffer {
        val n = v.size / comps
        val b = ByteBuffer.allocateDirect(n * outComps * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (i in 0 until n) for (c in 0 until outComps) b.put(android.util.Half.toHalf(if (c < comps) v[i * comps + c] else 1f))
        b.flip()
        return b
    }

    private fun tex3(data: FloatArray, n: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, ids[0])
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, n, n, n, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, halfBuf(data, 3, 4))
        return ids[0]
    }

    /** A table (width × rows) as a 2D float texture, linearly filtered. */
    private fun tex2(data: FloatArray, w: Int, h: Int, comps: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, halfBuf(data, comps, 4))
        return ids[0]
    }

    private val QUAD: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); flip()
    }

    // ------------------------------------------------------------------------------------------- the program

    /**
     * The film's colors alone, where [Program] can't be made: its chain baked into a LUT, blended by the node's mix and
     * its key. (A plain grade node was used, which knows neither: a film in a window colored the whole picture.)
     */
    class ColorProgram(first: Film, private val live: Pair<Long, Int>?, useHdr: Boolean, private val fixedMix: Float,
                       private val link: se.gendut.klipp.engine.NodeKeyLink?, private val wide: Boolean, private val curve: Int) : BaseGlShaderProgram(useHdr, 1) {
        private val prog = Prog(COLOR_ONLY)
        private var film = first
        private var made: Film? = null
        private var tLut = 0
        private var lutN = 0

        init { try { lut() } catch (e: Exception) { prog.delete(); throw e } }

        private fun lut() {
            if (made == film) return
            val l = Spektra.composite(null, 0f, film)
            if (tLut != 0) GLES20.glDeleteTextures(1, intArrayOf(tLut), 0)
            tLut = tex3(l.data, l.size); lutN = l.size; made = film
        }

        override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth, inputHeight)

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val now = live?.let { LiveGrades.get(it) }
                film = now?.film ?: film
                lut()
                GLES20.glDisable(GLES20.GL_BLEND)
                prog.use()
                prog.tex("uIn", GLES20.GL_TEXTURE_2D, inputTexId)
                prog.tex("uLut", GLES30.GL_TEXTURE_3D, tLut)
                prog.i1("uWideFilm", if (wide) curve else 0)
                prog.i1("uPass", if (film.effectsOnly) 1 else 0)
                prog.f1("uMix", (now?.mix ?: fixedMix).coerceIn(0f, 1f))
                bindKey(prog, link, inputTexId)
                prog.f1("uLutN", lutN.toFloat())
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
                GLES20.glEnableVertexAttribArray(0)
                GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            runCatching { prog.delete(); GLES20.glDeleteTextures(1, intArrayOf(tLut), 0) }
        }
    }

    /** [main]: in the main player's chain (see Occlusion.hideMain). */
    class Program(private var film: Film, private val live: Pair<Long, Int>?, useHdr: Boolean, private val main: Boolean = false,
                  private val refShort: Int = 0, private val fixedMix: Float = 1f,
                  private val link: se.gendut.klipp.engine.NodeKeyLink? = null,
                  private val wide: Boolean = false, private val curve: Int = 1) : BaseGlShaderProgram(useHdr, 1) {
        /** The node's mix now (playback: the node's live values, so the slider works while it is dragged). */
        private fun mixNow(): Float = ((live?.let { LiveGrades.get(it) }?.mix) ?: fixedMix).coerceIn(0f, 1f)
        private val expose = Prog(EXPOSE)
        private val blur = Prog(BLUR)
        private val blurVHalf = Prog(BLUR_V_HALF)
        private val half = Prog(HALF)
        private val level = Prog(LEVEL)
        private val develop1 = Prog(DEVELOP1)
        private val develop2 = Prog(DEVELOP2)
        private val print = Prog(PRINT)
        private val final = Prog(FINAL)
        private val maxHalf = Prog(MAXHALF)
        private val boostP = Prog(BOOST)
        private val blurH4 = Prog(BLUR_H4)
        private val blurVSum = Prog(BLUR_V_SUM)
        /** A framebuffer with up to four images attached (for [BLUR_H4]). */
        private val mrtFbo: Int = IntArray(1).also { GLES20.glGenFramebuffers(1, it, 0) }[0]
        /** How many images one pass can write (OpenGL ES 3 guarantees four). */
        private val maxDraw: Int = IntArray(1).also { GLES20.glGetIntegerv(GLES30.GL_MAX_DRAW_BUFFERS, it, 0) }[0]

        private var setup: FilmFx.Setup = FilmFx.setup(film)
        /** The float path failed at runtime (e.g. out of GPU memory): color only from here on. */
        private var broken = false
        internal val usingColorOnly: Boolean get() = broken
        private var colorOnly: Prog? = null
        private var tColor = 0
        private var colorFor: Film? = null
        // the tables on the GPU (reloaded when the settings change)
        private var tLutE = 0; private var tDecode = 0; private var tCurve = 0; private var tLayer = 0
        private var tLutP = 0; private var tPrintCurve = 0; private var tScan = 0
        /** Linear → input code value (effects only), made when first needed. */
        private var tEncode = 0

        private var w = 0; private var h = 0
        private var pw = 0; private var ph = 0
        private var frame: FilmFx.Frame? = null
        /** Five images at (padded) full resolution and the coarser levels' images (per level k: accumulator, element, intermediate). */
        private val full = ArrayList<Tex>()
        private val levels = HashMap<String, Tex>()

        init { upload() }

        private fun upload() {
            deleteTables()
            val s = setup
            tLutE = tex3(s.lutE, FilmFx.LUT_N)
            tDecode = tex2(FloatArray(FilmFx.DECODE_N * 3) { s.decode[it / 3] }, FilmFx.DECODE_N, 1, 3)
            tCurve = tex2(s.curve + s.curve0, FilmFx.CURVE_N, 2, 3)
            tLayer = tex2(packLayers(s.layerTab), FilmFx.LAYER_N, 3, 3)
            s.lutP?.let { tLutP = tex3(it, FilmFx.LUT_N) }
            s.printCurve?.let { tPrintCurve = tex2(it, FilmFx.CURVE_N, 1, 3) }
            tScan = tex3(s.scan, s.scanN)
        }

        private fun deleteTables() {
            val ids = intArrayOf(tLutE, tDecode, tCurve, tLayer, tLutP, tPrintCurve, tScan, tEncode).filter { it != 0 }.toIntArray()
            if (ids.isNotEmpty()) GLES20.glDeleteTextures(ids.size, ids, 0)
            tLutE = 0; tDecode = 0; tCurve = 0; tLayer = 0; tLutP = 0; tPrintCurve = 0; tScan = 0; tEncode = 0
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            if (inputWidth != w || inputHeight != h) {
                w = inputWidth; h = inputHeight; frame = null; freeImages()
                // test builds: the film's working size and reference (the trail, see FrameProbe)
                if (se.gendut.klipp.BuildConfig.TEST_HOOKS) se.gendut.klipp.CrashReport.note("film program ${live?.first?.let { "clip $it " } ?: ""}${w}×$h ref $refShort${if (main) " main" else ""}")
            }
            PassTimes.noteSize(inputWidth, inputHeight)
            return Size(inputWidth, inputHeight)
        }

        private fun freeImages() {
            full.forEach { it.delete() }; full.clear()
            levels.values.forEach { it.delete() }; levels.clear()
            pw = 0; ph = 0
        }

        // A pyramid returns a full-size pool texture. Its smaller levels are written before use,
        // so the next pyramid (camera, couplers or enlarger) can share the same scratch textures.
        private fun lv(name: String, k: Int): Tex {
            val d = FilmFx.Pyramid.dims(pw, ph, k)
            return levels.getOrPut("$name:$k") { Tex(d[0], d[1]) }
        }

        private fun prepare() {
            if (frame != null) return
            FilmFx.noteSize(w, h, refShort)
            val fr = setup.forImage(w, h, refShort)
            frame = fr
            val shift = maxOf(FilmFx.Pyramid.padShift(fr.camera), fr.couplers?.let { FilmFx.Pyramid.padShift(it) } ?: 0, fr.enlarger?.let { FilmFx.Pyramid.padShift(it) } ?: 0)
            val step = 1 shl shift
            val nw = (w + step - 1) / step * step; val nh = (h + step - 1) / step * step
            if (nw != pw || nh != ph) {
                freeImages()
                pw = nw; ph = nh
                // five for the chain; a sixth for the fused pyramid (it keeps each full-resolution element's horizontal
                // image until the sum)
                repeat(6) { full += Tex(pw, ph) }
            }
        }

        private fun target(t: Tex) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
            GLES20.glViewport(0, 0, t.w, t.h)
        }

        private fun draw() {
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            GLES20.glEnableVertexAttribArray(0)
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Program-local, used only by the owning GL thread. glUniform1fv copies
        // synchronously, so a single zero-padded buffer covers every blur pass.
        private val kernel = FloatArray(24)
        private val previousFbo = IntArray(1)
        private val viewport = IntArray(4)
        private fun taps(p: Prog, k: FloatArray) {
            val a = kernel.apply { fill(0f) }; k.copyInto(a)
            p.i1("uR", k.size / 2)
            p.fv("uK", a)
        }

        /** Separable blur [src] → [dst] (horizontal and vertical via [tmp]); with [acc]/[out] weight × result is added. */
        private fun blurPass(src: Tex, dst: Tex, dir: Int, k: FloatArray, acc: Tex? = null, wt: FloatArray? = null, detail: Boolean = false) {
            target(dst)
            blur.use()
            blur.tex("uSrc", GLES20.GL_TEXTURE_2D, src.id)
            blur.i2("uSrcSize", src.w, src.h)
            blur.i2("uDir", if (dir == 0) 1 else 0, if (dir == 0) 0 else 1)
            blur.i1("uDetail", if (detail) 1 else 0)
            taps(blur, k)
            blur.i1("uUseAcc", if (acc != null) 1 else 0)
            blur.tex("uAcc", GLES20.GL_TEXTURE_2D, (acc ?: src).id)
            blur.f3("uW", wt?.get(0) ?: 1f, wt?.get(1) ?: 1f, wt?.get(2) ?: 1f)
            draw()
        }

        private fun wOf(fit: FilmFx.Fit, j: Int) = floatArrayOf(fit.w[0][j], fit.w[1][j], fit.w[2][j])
        private fun used(fit: FilmFx.Fit, e: Int) = e < fit.count && (0..2).any { fit.w[it][e + 1] != 0f }

        /**
         * The kernel [fit] on [src] (full resolution, padded). [tmp], [a], [b] = free images at full resolution.
         * The result ends up in [a] or [b] (returned). The same order and math as [FilmFx.Pyramid].
         */
        /** The kernel [fit] on [src] (full resolution, padded) using images from [pool] (not [src]); returns one of them. */
        private fun pyramid(src: Tex, fit: FilmFx.Fit, pool: List<Tex>, tag: String): Tex =
            (if (fusedBlur) pyramidFused(src, fit, pool, tag) else null) ?: pyramidSplit(src, fit, pool[0], pool[1], pool[2])

        /**
         * [pyramidSplit] with the full-resolution work in two passes: [BLUR_H4] writes the horizontal Gaussian of every
         * full-resolution element (and of the coarse chain's start, which [pyramidSplit] computed a second time) into
         * images of their own, [BLUR_V_SUM] adds their vertical Gaussians, the image and the coarser sum. The coarse
         * levels are as before. Null when it doesn't apply (more than four such elements, too few free images).
         */
        /** Benchmarks: marks a stage inside a pyramid (set by drawFilm while profiling). */
        private var subMark: ((String) -> Unit)? = null

        private fun pyramidFused(src: Tex, fit: FilmFx.Fit, pool: List<Tex>, tag: String): Tex? {
            val els = FilmFx.Pyramid.ELS
            val need = FilmFx.Pyramid.needed(fit)
            val k0 = (0 until fit.count).filter { els[it].k == 0 && used(fit, it) }
            // the coarse chain starts from a full-resolution element's Gaussian (blurred, then halved)
            val chainParents = els.indices.filter { need[it] && els[it].k > 0 && els[it].decimate && els[els[it].parent].k == 0 }.map { els[it].parent }
            val hEls = (k0 + chainParents).distinct()
            if (k0.size > 4 || hEls.size > 4 || hEls.size > maxDraw || pool.size < hEls.size + 1) return null
            val hTex = HashMap<Int, Tex>()
            hEls.forEachIndexed { i, e -> hTex[e] = pool[i] }
            val out = pool[hEls.size]
            // 1. the horizontal Gaussians, all at once
            if (hEls.isNotEmpty()) {
                val r = hEls.maxOf { FilmFx.Pyramid.TAPS[it].size / 2 }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mrtFbo)
                for (i in 0 until 4) GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0 + i, GLES20.GL_TEXTURE_2D, if (i < hEls.size) hTex.getValue(hEls[i]).id else 0, 0)
                GLES30.glDrawBuffers(hEls.size, IntArray(hEls.size) { GLES20.GL_COLOR_ATTACHMENT0 + it }, 0)
                GLES20.glViewport(0, 0, src.w, src.h)
                blurH4.use()
                blurH4.tex("uSrc", GLES20.GL_TEXTURE_2D, src.id)
                blurH4.i2("uSrcSize", src.w, src.h)
                blurH4.i1("uR", r)
                for (i in 0 until 4) {
                    val a = kernel.apply { fill(0f) }
                    if (i < hEls.size) { val k = FilmFx.Pyramid.TAPS[hEls[i]]; k.copyInto(a, r - k.size / 2) }
                    blurH4.fv("uK$i", a)
                }
                draw()
                // (back to a single output for the other passes on this framebuffer)
                GLES30.glDrawBuffers(1, intArrayOf(GLES20.GL_COLOR_ATTACHMENT0), 0)
                subMark?.invoke("$tag:h4")
            }
            // 2. the coarser levels: the elements (the chain) level by level, as in pyramidSplit
            var maxK = 0
            for (i in 0 until fit.count) if (used(fit, i)) maxK = maxOf(maxK, els[i].k)
            for (e in els.indices) {
                if (!need[e]) continue
                val el = els[e]
                if (el.k == 0) continue
                val parent = el.parent
                val pk = els[parent].k
                val base: Tex
                if (el.decimate) {
                    base = lv("half", el.k)
                    if (pk == 0) {
                        val h = hTex.getValue(parent)
                        target(base)
                        blurVHalf.use()
                        blurVHalf.tex("uSrc", GLES20.GL_TEXTURE_2D, h.id)
                        blurVHalf.i2("uSrcSize", h.w, h.h)
                        taps(blurVHalf, FilmFx.Pyramid.TAPS[parent])
                        draw()
                    } else {
                        val pt = lv("e$parent", pk)
                        target(base)
                        half.use()
                        half.tex("uSrc", GLES20.GL_TEXTURE_2D, pt.id)
                        half.i2("uSrcSize", pt.w, pt.h)
                        draw()
                    }
                } else base = lv("e$parent", pk)
                val t = lv("tmp", el.k)
                val o = lv("e$e", el.k)
                blurPass(base, t, 0, FilmFx.Pyramid.TAPS[e])
                blurPass(t, o, 1, FilmFx.Pyramid.TAPS[e])
            }
            // 3. the coarser sum, bottom-up, as in pyramidSplit
            var acc: Tex? = null
            for (k in maxK downTo 1) {
                val es = (0 until fit.count).filter { els[it].k == k && used(fit, it) }
                val lo = lv("acc", k)
                target(lo)
                level.use()
                level.i1("uUseUp", if (acc != null) 1 else 0)
                level.tex("uUp", GLES20.GL_TEXTURE_2D, (acc ?: src).id)
                level.f2("uUpSize", (acc ?: src).w.toFloat(), (acc ?: src).h.toFloat())
                level.i1("uN", es.size)
                level.tex("uE0", GLES20.GL_TEXTURE_2D, es.getOrNull(0)?.let { lv("e$it", k).id } ?: src.id)
                level.tex("uE1", GLES20.GL_TEXTURE_2D, es.getOrNull(1)?.let { lv("e$it", k).id } ?: src.id)
                es.getOrNull(0)?.let { val wv = wOf(fit, it + 1); level.f3("uW0", wv[0], wv[1], wv[2]) }
                es.getOrNull(1)?.let { val wv = wOf(fit, it + 1); level.f3("uW1", wv[0], wv[1], wv[2]) }
                draw()
                acc = lo
            }
            subMark?.invoke("$tag:coarse")
            // 4. full resolution in one pass
            target(out)
            blurVSum.use()
            blurVSum.tex("uSrc", GLES20.GL_TEXTURE_2D, src.id)
            blurVSum.i2("uSrcSize", src.w, src.h)
            val w0 = wOf(fit, 0); blurVSum.f3("uW0", w0[0], w0[1], w0[2])
            blurVSum.i1("uUseUp", if (acc != null) 1 else 0)
            blurVSum.tex("uUp", GLES20.GL_TEXTURE_2D, (acc ?: src).id)
            blurVSum.f2("uUpSize", (acc ?: src).w.toFloat(), (acc ?: src).h.toFloat())
            blurVSum.i1("uN", k0.size)
            for (i in 0 until 4) {
                val e = k0.getOrNull(i)
                blurVSum.tex("uH$i", GLES20.GL_TEXTURE_2D, (e?.let { hTex.getValue(it) } ?: src).id)
                val k = e?.let { FilmFx.Pyramid.TAPS[it] } ?: floatArrayOf(1f)
                val a = kernel.apply { fill(0f) }; k.copyInto(a)
                blurVSum.i1("uR$i", k.size / 2)
                blurVSum.fv("uK$i", a)
                val wv = e?.let { wOf(fit, it + 1) } ?: floatArrayOf(0f, 0f, 0f)
                blurVSum.f3("uWe$i", wv[0], wv[1], wv[2])
            }
            draw()
            subMark?.invoke("$tag:vsum")
            return out
        }

        /** The kernel [fit] on [src] one pass per element (the original order, see [pyramidFused]). */
        private fun pyramidSplit(src: Tex, fit: FilmFx.Fit, tmp: Tex, a: Tex, b: Tex): Tex {
            val els = FilmFx.Pyramid.ELS
            val need = FilmFx.Pyramid.needed(fit)
            var maxK = 0
            for (i in 0 until fit.count) if (used(fit, i)) maxK = maxOf(maxK, els[i].k)
            // coarser levels: the elements (the chain) level by level
            for (e in els.indices) {
                if (!need[e]) continue
                val el = els[e]
                if (el.k == 0) continue
                val parent = el.parent
                val pk = els[parent].k
                val base: Tex
                if (el.decimate) {
                    base = lv("half", el.k)
                    if (pk == 0) {
                        // the parent (σ = 2 at full resolution) is blurred and halved in one: horizontal into tmp, vertical + 2×2
                        blurPass(src, tmp, 0, FilmFx.Pyramid.TAPS[parent])
                        target(base)
                        blurVHalf.use()
                        blurVHalf.tex("uSrc", GLES20.GL_TEXTURE_2D, tmp.id)
                        blurVHalf.i2("uSrcSize", tmp.w, tmp.h)
                        taps(blurVHalf, FilmFx.Pyramid.TAPS[parent])
                        draw()
                    } else {
                        val pt = lv("e$parent", pk)
                        target(base)
                        half.use()
                        half.tex("uSrc", GLES20.GL_TEXTURE_2D, pt.id)
                        half.i2("uSrcSize", pt.w, pt.h)
                        draw()
                    }
                } else base = lv("e$parent", pk)
                val t = lv("tmp", el.k)
                val out = lv("e$e", el.k)
                blurPass(base, t, 0, FilmFx.Pyramid.TAPS[e])
                blurPass(t, out, 1, FilmFx.Pyramid.TAPS[e])
            }
            // the sum bottom-up: coarsest level first, upscaled level by level
            var acc: Tex? = null
            for (k in maxK downTo 1) {
                val es = (0 until fit.count).filter { els[it].k == k && used(fit, it) }
                val out = lv("acc", k)
                target(out)
                level.use()
                level.i1("uUseUp", if (acc != null) 1 else 0)
                level.tex("uUp", GLES20.GL_TEXTURE_2D, (acc ?: src).id)
                level.f2("uUpSize", (acc ?: src).w.toFloat(), (acc ?: src).h.toFloat())
                level.i1("uN", es.size)
                level.tex("uE0", GLES20.GL_TEXTURE_2D, es.getOrNull(0)?.let { lv("e$it", k).id } ?: src.id)
                level.tex("uE1", GLES20.GL_TEXTURE_2D, es.getOrNull(1)?.let { lv("e$it", k).id } ?: src.id)
                es.getOrNull(0)?.let { val wv = wOf(fit, it + 1); level.f3("uW0", wv[0], wv[1], wv[2]) }
                es.getOrNull(1)?.let { val wv = wOf(fit, it + 1); level.f3("uW1", wv[0], wv[1], wv[2]) }
                draw()
                acc = out
            }
            // full resolution: the image × weight + the coarser sum, then each element (directly from the image)
            target(a)
            level.use()
            level.i1("uUseUp", if (acc != null) 1 else 0)
            level.tex("uUp", GLES20.GL_TEXTURE_2D, (acc ?: src).id)
            level.f2("uUpSize", (acc ?: src).w.toFloat(), (acc ?: src).h.toFloat())
            level.i1("uN", 1)
            level.tex("uE0", GLES20.GL_TEXTURE_2D, src.id)
            level.tex("uE1", GLES20.GL_TEXTURE_2D, src.id)
            val w0 = wOf(fit, 0); level.f3("uW0", w0[0], w0[1], w0[2])
            draw()
            var cur = a; var other = b
            for (e in 0 until fit.count) {
                if (els[e].k != 0 || !used(fit, e)) continue
                blurPass(src, tmp, 0, FilmFx.Pyramid.TAPS[e])
                blurPass(tmp, other, 1, FilmFx.Pyramid.TAPS[e], acc = cur, wt = wOf(fit, e + 1))
                val t = cur; cur = other; other = t
            }
            return cur
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) = PassTimes.measure("film") { drawTimed(inputTexId, presentationTimeUs) }

        private fun drawTimed(inputTexId: Int, presentationTimeUs: Long) {
            // covered by an opaque layer above (preview playback): the picture isn't seen – passed through, see Occlusion
            // (the main player's picture also while the edit point layer covers it, see Occlusion.hideMain)
            if (live != null && (Occlusion.hidden(live.first) || main && Occlusion.hiddenMain(live.first))) { Occlusion.skipped++; drawCopy(inputTexId, presentationTimeUs); return }
            if (main && live != null) Occlusion.filmed(live.first)
            live?.let { LiveGrades.get(it) }?.film?.let { f -> if (f != film) adopt(f) }
            if (broken) { drawColorOnly(inputTexId, presentationTimeUs); return }
            val prevFbo = previousFbo; GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
            val vp = viewport; GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0)
            try {
                drawFilm(inputTexId, presentationTimeUs, prevFbo[0], vp)
            } catch (e: Exception) {
                // better color only than no image: free the images and continue with the baked LUT
                se.gendut.klipp.CrashReport.note("film: GPU path failed (${e.message}) – color only")
                broken = true
                if (live == null) FilmGl.colorOnly.incrementAndGet()
                runCatching { freeImages() }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
                drawColorOnly(inputTexId, presentationTimeUs)
            }
        }

        /** The film's colors alone (spektrafilm's chain baked into a LUT) on the GPU, for the current settings. */
        private fun colorLut(): Int {
            if (colorFor != film || tColor == 0) {
                if (tColor != 0) GLES20.glDeleteTextures(1, intArrayOf(tColor), 0)
                val lut = Spektra.composite(null, 0f, film)
                tColor = tex3(lut.data, lut.size)
                colorFor = film
            }
            return tColor
        }

        private var copy: Prog? = null

        /** The input unchanged (a covered clip, see [Occlusion]). */
        private fun drawCopy(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val p = copy ?: Prog(COPY).also { copy = it }
                p.use()
                p.tex("uIn", GLES20.GL_TEXTURE_2D, inputTexId)
                draw()
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        private fun drawColorOnly(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val p = colorOnly ?: Prog(COLOR_ONLY).also { colorOnly = it }
                val lut = colorLut()
                p.use()
                p.tex("uIn", GLES20.GL_TEXTURE_2D, inputTexId)
                p.tex("uLut", GLES30.GL_TEXTURE_3D, lut)
                p.i1("uWideFilm", if (wide) curve else 0)
                p.i1("uPass", if (film.effectsOnly) 1 else 0)
                p.f1("uMix", mixNow())
                bindKey(p, link, inputTexId)
                p.f1("uLutN", Spektra.composite(null, 0f, film).size.toFloat())
                draw()
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        private fun drawFilm(inputTexId: Int, presentationTimeUs: Long, outFbo: Int, vp: IntArray) {
            run {
                prepare()
                val fr = frame!!
                val s = setup
                // benchmarks: each stage's GPU time from timer queries (no glFinish – it would let the clock drop)
                val prof = profile
                val marks = ArrayList<Pair<String, Int>>()
                fun newQuery(): Int { val q = IntArray(1); GLES30.glGenQueries(1, q, 0); GLES30.glBeginQuery(GL_TIME_ELAPSED, q[0]); return q[0] }
                var q0 = if (prof != null) newQuery() else 0
                fun mark(stage: String) { if (prof != null) { GLES30.glEndQuery(GL_TIME_ELAPSED); marks += stage to q0; q0 = newQuery() } }
                subMark = if (prof != null) { st -> mark(st) } else null
                GLES20.glDisable(GLES20.GL_BLEND)
                val (f0, f1, f2, f3, f4) = full
                // 1. exposure
                target(f0)
                expose.use()
                expose.i1("uWideFilm", if (wide) curve else 0)
                expose.tex("uIn", GLES20.GL_TEXTURE_2D, inputTexId)
                expose.i2("uInSize", w, h)
                expose.tex("uDecode", GLES20.GL_TEXTURE_2D, tDecode)
                expose.f1("uDecodeN", FilmFx.DECODE_N.toFloat())
                expose.tex("uLutE", GLES30.GL_TEXTURE_3D, tLutE)
                expose.f1("uLutN", FilmFx.LUT_N.toFloat())
                expose.f1("uEv", s.evScale)
                draw()
                mark("expose")
                // highlight boost: the image's largest raw exposure (as FilmFx.boostRef: averaged down to at most
                // BOOST_REF_W wide, then max-halving down to 1×1), then the curve. Only the image itself (w × h, not the
                // mirrored padding), so the averages match the CPU's
                var exposed = f0
                if (s.f.boostEv > 0f) {
                    var src = f0; var sw = w; var sh = h; var k = 0
                    while (sw > 1 || sh > 1) {
                        k++
                        val d = FilmFx.Pyramid.dims(w, h, k)
                        val dst = levels.getOrPut("mx${d[0]}x${d[1]}") { Tex(d[0], d[1]) }
                        target(dst)
                        val p = if (sw > FilmFx.BOOST_REF_W) half else maxHalf
                        p.use()
                        p.tex("uSrc", GLES20.GL_TEXTURE_2D, src.id)
                        p.i2("uSrcSize", sw, sh)
                        draw()
                        src = dst; sw = d[0]; sh = d[1]
                    }
                    target(f4)
                    boostP.use()
                    boostP.tex("uSrc", GLES20.GL_TEXTURE_2D, f0.id)
                    boostP.tex("uMax", GLES20.GL_TEXTURE_2D, src.id)
                    boostP.f1("uBoostEv", s.f.boostEv)
                    boostP.f1("uProtectEv", s.f.protectEv)
                    boostP.f1("uRange", s.f.boostRange.coerceIn(0f, 1f))
                    draw()
                    exposed = f4
                    mark("boost")
                }
                // 2. the camera's blurs (diffusion filter, lens, scatter, halation)
                val spare = full.filter { it !== exposed }
                val raw = if (fr.camera.isIdentity) exposed else pyramid(exposed, fr.camera, spare, "c")
                mark("camera")
                val free = full.filter { it !== raw }.toMutableList()
                // 3. the couplers' inhibition and its diffusion
                var corr: Tex? = null
                if (s.couplersOn) {
                    val c0 = free.removeAt(0)
                    target(c0)
                    develop1.use()
                    curveUniforms(develop1)
                    develop1.tex("uRaw", GLES20.GL_TEXTURE_2D, raw.id)
                    develop1.mat3("uM", s.couplerM)
                    develop1.i1("uPositive", if (s.positive) 1 else 0)
                    develop1.f3("uDmax", s.dmax[0], s.dmax[1], s.dmax[2])
                    draw()
                    mark("develop1")
                    val cf = fr.couplers
                    corr = if (cf == null || cf.isIdentity) c0 else pyramid(c0, cf, free, "k")
                    free.remove(corr); if (corr !== c0) free.add(c0)
                    mark("couplers")
                }
                // 4. development and grain
                val seed = (presentationTimeUs / 1000L).toInt() * 1103515245 + 12345
                val dens = free.removeAt(0)
                target(dens)
                develop2.use()
                curveUniforms(develop2)
                develop2.tex("uRaw", GLES20.GL_TEXTURE_2D, raw.id)
                develop2.i1("uCouplers", if (corr != null) 1 else 0)
                develop2.tex("uCorr", GLES20.GL_TEXTURE_2D, (corr ?: raw).id)
                develop2.i1("uGrain", if (fr.grainOn) 1 else 0)
                develop2.tex("uLayer", GLES20.GL_TEXTURE_2D, tLayer)
                develop2.f1("uLayerN", FilmFx.LAYER_N.toFloat())
                develop2.f3("uDmax", s.dmax[0], s.dmax[1], s.dmax[2])
                develop2.f3v("uN", fr.grainN)
                develop2.f3v("uOd", fr.grainOd)
                develop2.f3v("uLo", fr.grainLo)
                develop2.f3v("uHi", fr.grainHi)
                develop2.f3("uUniformity", s.uniformity[0], s.uniformity[1], s.uniformity[2])
                develop2.f3("uGrainDmin", s.grainDmin[0], s.grainDmin[1], s.grainDmin[2])
                develop2.f1("uChroma", s.f.grainColor)
                develop2.f1("uGrainAmount", s.f.grainAmount)
                develop2.u1("uSeed", seed)
                draw()
                mark("develop")
                free.add(raw); corr?.let { free.add(it) }
                var d = dens
                fr.grainBlur?.let { k ->
                    val t = free.removeAt(0); val o = free.removeAt(0)
                    blurPass(d, t, 0, k); blurPass(t, o, 1, k)
                    free.add(d); free.add(t); d = o
                    mark("grainBlur")
                }
                // 5. printing and scanning; with the enlarger's diffusion filter, first the paper's exposure, blurred
                var src = d
                var mode = 0
                val ek = fr.enlarger
                if (ek != null && s.printing) {
                    val pr = free.removeAt(0)
                    target(pr)
                    printUniforms(s, d, 2, seed)
                    draw()
                    val blurred = pyramid(pr, ek, free, "p")
                    free.remove(blurred); free.add(pr); free.add(d)
                    src = blurred; mode = 1
                    mark("enlarger")
                }
                val lin = free.removeAt(0)
                target(lin)
                printUniforms(s, src, mode, seed)
                draw()
                free.add(src)
                mark("print")
                // the scanner's blur
                var l = lin
                fr.scanBlur?.let { k ->
                    val t = free.removeAt(0); val o = free.removeAt(0)
                    blurPass(l, t, 0, k); blurPass(t, o, 1, k)
                    free.add(l); free.add(t); l = o
                    mark("scanBlur")
                }
                // 6. sharpening (horizontal here, vertical in the last step) and the display encoding
                val us = fr.unsharp
                var hb: Tex? = null
                // a frame smaller than the export (N1: σ shrinks, its taps' neighbour weights become tiny): the horizontal
                // pass is kept as detail (l − blur), which a half-float image holds precisely – the blur itself rounded
                // away the mask's faint high-pass on grain (the preview's grain came out up to 8 % too strong, and more so
                // across than down). At the export's size the original order, unchanged.
                val sharpDetail = us != null && fr.pxScale < 1.0
                if (us != null) { hb = free.removeAt(0); blurPass(l, hb, 0, us, detail = sharpDetail); mark("sharpenH") }
                // effects only: the film's colors alone and the inverse input curve – made before anything is bound
                // (making a texture binds it to the active unit and would replace an input bound just before)
                if (s.f.effectsOnly && tEncode == 0) tEncode = tex2(FloatArray(FilmFx.ENCODE_N * 3) { s.encode[it / 3] }, FilmFx.ENCODE_N, 1, 3)
                val keepLut = if (s.f.effectsOnly) colorLut() else tScan
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
                GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
                final.use()
                final.tex("uL", GLES20.GL_TEXTURE_2D, l.id)
                final.i1("uSharp", if (us != null) 1 else 0)
                final.i1("uSharpDetail", if (sharpDetail) 1 else 0)
                final.tex("uH", GLES20.GL_TEXTURE_2D, (hb ?: l).id)
                final.i2("uSrcSize", l.w, l.h)
                taps(final, us ?: floatArrayOf(1f))
                final.f1("uAmount", s.f.sharpen)
                final.i1("uDisplay", s.f.display)
                final.i1("uWideFilm", if (wide) curve else 0)
                final.tex("uA", GLES20.GL_TEXTURE_2D, inputTexId)
                final.f1("uMix", mixNow())
                bindKey(final, link, inputTexId)
                final.i1("uKeep", if (s.f.effectsOnly) 1 else 0)
                // every sampler gets its own unit even when unused: an unbound sampler3D would share unit 0 with a
                // sampler2D, and then the draw fails (the film fell back to color only)
                final.tex("uLut", GLES30.GL_TEXTURE_3D, keepLut)
                final.tex("uDecode", GLES20.GL_TEXTURE_2D, tDecode)
                final.tex("uEncode", GLES20.GL_TEXTURE_2D, if (tEncode != 0) tEncode else tDecode)
                if (curve == 4) {
                    val xyz = OpenDrt.Input.of(s.f.input).gamut
                    final.f3("uSceneY", xyz[3], xyz[4], xyz[5])
                }
                if (curve == 4 || s.f.effectsOnly) final.f1("uDecodeN", FilmFx.DECODE_N.toFloat())
                if (s.f.effectsOnly) {
                    final.f1("uLutN", Spektra.composite(null, 0f, film).size.toFloat())
                    final.f1("uEncodeN", FilmFx.ENCODE_N.toFloat())
                    final.f1("uLinMax", s.linMax)
                }
                draw()
                mark("final")
                if (prof != null) {
                    GLES30.glEndQuery(GL_TIME_ELAPSED); GLES30.glDeleteQueries(1, intArrayOf(q0), 0)
                    val v = IntArray(1)
                    for ((stage, q) in marks) { GLES30.glGetQueryObjectuiv(q, GLES30.GL_QUERY_RESULT, v, 0); prof(stage, (v[0].toLong() and 0xffffffffL) / 1e6); GLES30.glDeleteQueries(1, intArrayOf(q), 0) }
                }
                GlUtil.checkGlError()
            }
        }

        /** The print and scan uniforms ([mode] 0: from the density, 1: from the paper's exposure, 2: write the exposure). */
        private fun printUniforms(s: FilmFx.Setup, src: Tex, mode: Int, seed: Int) {
            print.use()
            print.tex("uD", GLES20.GL_TEXTURE_2D, src.id)
            print.i1("uMode", mode)
            print.i1("uPrinting", if (s.printing) 1 else 0)
            print.tex("uLutP", GLES30.GL_TEXTURE_3D, if (tLutP != 0) tLutP else tScan)
            print.f3("uPLo", s.pLo[0].toFloat(), s.pLo[1].toFloat(), s.pLo[2].toFloat())
            print.f3("uPHi", s.pHi[0].toFloat(), s.pHi[1].toFloat(), s.pHi[2].toFloat())
            print.f1("uLutN", FilmFx.LUT_N.toFloat())
            print.f1("uPrintOff", s.printOffset)
            print.tex("uPrintCurve", GLES20.GL_TEXTURE_2D, if (tPrintCurve != 0) tPrintCurve else tCurve)
            print.f1("uCurveN", FilmFx.CURVE_N.toFloat())
            print.f2("uPrLe", s.prLo.toFloat(), s.prHi.toFloat())
            print.tex("uScan", GLES30.GL_TEXTURE_3D, tScan)
            print.f1("uScanN", s.scanN.toFloat())
            print.f3("uScanLo", s.scanLo[0].toFloat(), s.scanLo[1].toFloat(), s.scanLo[2].toFloat())
            print.f3("uScanHi", s.scanHi[0].toFloat(), s.scanHi[1].toFloat(), s.scanHi[2].toFloat())
            val glare = FilmFx.glareLn(s)
            print.i1("uGlare", if (glare != null) 1 else 0)
            if (glare != null) print.f2("uGlareLn", glare.first.toFloat(), glare.second.toFloat())
            print.u1("uSeed", seed)
        }

        private fun curveUniforms(p: Prog) {
            p.tex("uCurve", GLES20.GL_TEXTURE_2D, tCurve)
            p.f1("uCurveN", FilmFx.CURVE_N.toFloat())
            p.f2("uLe", setup.leLo.toFloat(), setup.leHi.toFloat())
        }

        /** New settings from [LiveGrades] (playback): the tables and kernels are replaced. */
        private fun adopt(f: Film) {
            film = f
            setup = FilmFx.setup(f)
            upload()
            frame = null
        }

        override fun release() {
            super.release()
            try {
                freeImages()
                deleteTables()
                if (tColor != 0) GLES20.glDeleteTextures(1, intArrayOf(tColor), 0)
                colorOnly?.delete()
                copy?.delete()
                listOf(expose, blur, blurVHalf, half, level, develop1, develop2, print, final, maxHalf, boostP, blurH4, blurVSum).forEach { it.delete() }
                GLES20.glDeleteFramebuffers(1, intArrayOf(mrtFbo), 0)
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e)
            }
        }
    }
}

