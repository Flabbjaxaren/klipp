package se.gendut.klipp.engine

import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * The blur vectors of one output frame, from the clip's flow (pure, testable): for every cell of the flow grid, how far
 * the picture there moves while the shutter is open – the whole streak, in output pixels, y down – and a stand-in for
 * depth. Then, per tile, the longest streak among it and its neighbors: how far the gather must reach.
 *
 * With stabilization the motion is what is left after it: a point p of the source moves to p + v in the next source
 * frame, which is shown at T₁(p + v); it is now shown at T₀(p) – the streak is T₁(p + v) − T₀(p), scaled to the shutter.
 *
 * Depth is not known; what moves with the frame's dominant motion (the median – the background in a pan, the still
 * world when the camera stands) is taken as behind, and the further a part's motion is from it, the nearer. So a car
 * crossing a still shot smears over the street, and a person the camera follows stays sharp while the background
 * streaks behind them.
 */
internal object FlowBlurField {
    /** The longest streak, as a fraction of the picture's width: a whip pan would otherwise wash the picture out. */
    const val MAX = 0.12f

    class Out(
        /** gw × gh × [x, y, depth, 0]: the streak in output px (y down) and the depth stand-in (px; smaller = nearer). */
        val cells: FloatArray,
        /** tw × th × [x, y]: the longest streak around each tile (px, y down). */
        val tiles: FloatArray,
        val tw: Int, val th: Int,
        /** The longest streak in the frame (px). */
        val longest: Float,
    )

    /**
     * [flow]: gw × gh × [x, y], fractions per source frame (see [MotionFlow.Field.frame]); [w]×[h] the output picture;
     * [t0], [t1]: the stabilization's correction now and one source frame later (null = none); [scale]: source frames
     * of motion per open shutter (shutter/360 × speed × output frame ÷ source frame).
     */
    fun compute(flow: FloatArray, gw: Int, gh: Int, w: Float, h: Float, t0: Affine?, t1: Affine?, scale: Float): Out {
        val n = gw * gh
        val cells = FloatArray(n * 4)
        val inv = t0?.inverse()
        val cap = MAX * w
        val xs = FloatArray(n); val ys = FloatArray(n)
        fun flowAt(fx: Float, fy: Float): FloatArray {
            // bilinear on the grid, clamped (cell centers at (i + 0.5) / gw)
            val gx = (fx * gw - 0.5f).coerceIn(0f, (gw - 1).toFloat()); val gy = (fy * gh - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val x0 = gx.toInt(); val y0 = gy.toInt(); val x1 = (x0 + 1).coerceAtMost(gw - 1); val y1 = (y0 + 1).coerceAtMost(gh - 1)
            val kx = gx - x0; val ky = gy - y0
            val o = FloatArray(2)
            for (c in 0..1) {
                val a = flow[(y0 * gw + x0) * 2 + c] + (flow[(y0 * gw + x1) * 2 + c] - flow[(y0 * gw + x0) * 2 + c]) * kx
                val b = flow[(y1 * gw + x0) * 2 + c] + (flow[(y1 * gw + x1) * 2 + c] - flow[(y1 * gw + x0) * 2 + c]) * kx
                o[c] = a + (b - a) * ky
            }
            return o
        }
        for (j in 0 until gh) for (i in 0 until gw) {
            val k = j * gw + i
            var ux: Float; var uy: Float
            if (t0 == null || t1 == null || inv == null) {
                ux = flow[k * 2] * w; uy = flow[k * 2 + 1] * h
            } else {
                // the cell's center in the output (px around the center, y down) → the source point shown there
                val qx = ((i + 0.5f) / gw - 0.5f) * w; val qy = ((j + 0.5f) / gh - 0.5f) * h
                val p = inv.map(qx, qy)
                val v = flowAt(p[0] / w + 0.5f, p[1] / h + 0.5f)
                val q1 = t1.map(p[0] + v[0] * w, p[1] + v[1] * h)
                ux = q1[0] - qx; uy = q1[1] - qy
            }
            ux *= scale; uy *= scale
            val len = hypot(ux, uy)
            if (len > cap) { ux *= cap / len; uy *= cap / len }
            if (!ux.isFinite() || !uy.isFinite()) { ux = 0f; uy = 0f }
            cells[k * 4] = ux; cells[k * 4 + 1] = uy
            xs[k] = ux; ys[k] = uy
        }
        xs.sort(); ys.sort()
        val mx = xs[n / 2]; val my = ys[n / 2]
        var longest = 0f
        for (k in 0 until n) {
            val ux = cells[k * 4]; val uy = cells[k * 4 + 1]
            cells[k * 4 + 2] = -hypot(ux - mx, uy - my)
            longest = maxOf(longest, hypot(ux, uy))
        }
        // tiles as wide as the longest possible half streak, so the 3 × 3 around a pixel always reach far enough
        val side = ceil(MAX * 0.5f * gw).toInt().coerceAtLeast(1)
        val tw = (gw + side - 1) / side; val th = (gh + side - 1) / side
        val tmax = FloatArray(tw * th * 2)
        for (j in 0 until gh) for (i in 0 until gw) {
            val k = j * gw + i; val t = (j / side) * tw + i / side
            if (hypot(cells[k * 4], cells[k * 4 + 1]) > hypot(tmax[t * 2], tmax[t * 2 + 1])) { tmax[t * 2] = cells[k * 4]; tmax[t * 2 + 1] = cells[k * 4 + 1] }
        }
        val tiles = FloatArray(tw * th * 2)
        for (j in 0 until th) for (i in 0 until tw) {
            var bx = 0f; var by = 0f
            for (dj in -1..1) for (di in -1..1) {
                val a = i + di; val b = j + dj
                if (a !in 0 until tw || b !in 0 until th) continue
                val t = b * tw + a
                if (hypot(tmax[t * 2], tmax[t * 2 + 1]) > hypot(bx, by)) { bx = tmax[t * 2]; by = tmax[t * 2 + 1] }
            }
            tiles[(j * tw + i) * 2] = bx; tiles[(j * tw + i) * 2 + 1] = by
        }
        return Out(cells, tiles, tw, th, longest)
    }

    /** Source frames per open shutter: [shutter] degrees of an output frame ([outFrame] s) at [speed], over a source frame of [srcFrame] s. */
    fun scale(shutter: Float, speed: Double, outFrame: Double, srcFrame: Double): Float =
        (shutter / 360.0 * abs(speed) * outFrame / srcFrame.coerceAtLeast(1e-4)).toFloat()
}

/**
 * Per-pixel motion blur ([MotionBlur] with a flow): the reconstruction filter of McGuire et al., "A Reconstruction
 * Filter for Plausible Motion Blur" (I3D 2012). Every pixel gathers samples along the longest streak around it (its
 * tile's neighbor maximum) and weighs each by whether that sample's own streak reaches it (a moving thing smears over
 * what is behind it), whether its own streak reaches the sample (it smears over its surroundings) and which of the two
 * is nearer ([FlowBlurField]). A sample per pixel of streak (at least 8 – fewer left a short streak's edge grainy – at most 32),
 * jittered per pixel, so a long streak is smooth rather than a row of copies; the picture's edge is mirrored, not stretched.
 */
@OptIn(UnstableApi::class)
internal class FlowBlurProgram(
    private val field: MotionFlow.Field, private val shutter: Float, private val stab: Stabilization?, private val clock: (Long) -> Double?, useHdr: Boolean,
) : androidx.media3.effect.BaseGlShaderProgram(useHdr, 1) {
    private val program = androidx.media3.common.util.GlProgram(VERTEX, FRAGMENT).apply {
        setBufferAttribute("aFramePosition", androidx.media3.common.util.GlUtil.getNormalizedCoordinateBounds(), androidx.media3.common.util.GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }
    private var w = 1920f
    private var h = 1080f
    private val tex = IntArray(2)
    private var tileSize = 0 to 0
    private var cellBuf: ShortBuffer? = null

    init {
        GLES20.glGenTextures(2, tex, 0)
        for ((i, filter) in listOf(GLES20.GL_LINEAR, GLES20.GL_NEAREST).withIndex()) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        // the cells' texture has the flow grid's size for good (filled per frame); the tiles' is made per frame
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, field.gw, field.gh, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): androidx.media3.common.util.Size {
        if (inputWidth > 0 && inputHeight > 0) { w = inputWidth.toFloat(); h = inputHeight.toFloat() }
        return androidx.media3.common.util.Size(inputWidth, inputHeight)
    }

    /** Uploads [v] (rows top to bottom, uv units: x / w, −y / h) bottom row first – texture coordinates have y up. */
    // (the half floats' bits go into the short buffer of a GL_HALF_FLOAT texture on purpose)
    @android.annotation.SuppressLint("HalfFloat")
    private fun upload(id: Int, v: FloatArray, comps: Int, gw: Int, gh: Int, full: Boolean, reuse: ShortBuffer?): ShortBuffer {
        val b = reuse?.takeIf { it.capacity() == gw * gh * 4 } ?: ByteBuffer.allocateDirect(gw * gh * 4 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        b.clear()
        for (r in 0 until gh) {
            val j = gh - 1 - r
            for (i in 0 until gw) {
                val k = (j * gw + i) * comps
                b.put(android.util.Half.toHalf(v[k] / w)); b.put(android.util.Half.toHalf(-v[k + 1] / h))
                b.put(android.util.Half.toHalf(if (comps > 2) v[k + 2] else 0f)); b.put(0)
            }
        }
        b.flip()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        if (full) GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, gw, gh, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, b)
        else GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, gw, gh, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, b)
        return b
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val src = clock(presentationTimeUs)
            var longest = 0f
            if (src != null) {
                // the clip's speed here: source time per output time (reversed clips run backward, the streak is the same)
                val ahead = clock(presentationTimeUs + 10_000)
                val speed = if (ahead != null) (ahead - src) / 0.01 else clock(presentationTimeUs - 10_000)?.let { (src - it) / 0.01 } ?: 1.0
                val outFrame = 1.0 / se.gendut.klipp.projectFps.coerceAtLeast(1.0)
                val k = field.nearest(src)
                val t0 = stab?.transform(src, w, h)
                val t1 = stab?.transform(src + field.dt, w, h)
                val o = FlowBlurField.compute(field.frame(k), field.gw, field.gh, w, h, t0, t1, FlowBlurField.scale(shutter, speed, outFrame, field.dt))
                longest = o.longest
                cellBuf = upload(tex[0], o.cells, 4, field.gw, field.gh, false, cellBuf)
                upload(tex[1], o.tiles, 2, o.tw, o.th, true, null)
                tileSize = o.tw to o.th
            }
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            program.setSamplerTexIdUniform("uVel", tex[0], 1)
            program.setSamplerTexIdUniform("uMax", tex[1], 2)
            program.setFloatsUniform("uRes", floatArrayOf(w, h))
            // (a frame without motion is copied)
            program.setFloatUniform("uOn", if (longest >= 0.75f) 1f else 0f)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            androidx.media3.common.util.GlUtil.checkGlError()
        } catch (e: Exception) {
            throw androidx.media3.common.VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
            GLES20.glDeleteTextures(2, tex, 0)
            field.close()
        } catch (e: Exception) {
            throw androidx.media3.common.VideoFrameProcessingException(e)
        }
    }

    private companion object {
        const val VERTEX = """#version 300 es
in vec4 aFramePosition;
out vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""
        const val FRAGMENT = """#version 300 es
precision highp float;
uniform sampler2D uTexSampler;
uniform sampler2D uVel;
uniform sampler2D uMax;
uniform vec2 uRes;
uniform float uOn;
in vec2 vTexSamplingCoord;
out vec4 outColor;
// the picture's edge mirrored (a streak reaching out of the picture reads the picture back, not its last pixel stretched)
vec2 mir(vec2 p) { p = abs(p); return 1.0 - abs(1.0 - p); }
// does a streak of half length l reach distance d (soft at its end)
float cone(float d, float l) { return clamp(1.0 - d / max(l, 1e-3), 0.0, 1.0); }
float cyl(float d, float l) { return 1.0 - smoothstep(0.95 * l, 1.05 * l + 1e-3, d); }
// a nearer than b (depth stand-in, px; 2 px soft)
float nearer(float za, float zb) { return clamp(1.0 - (za - zb) / 2.0, 0.0, 1.0); }
float hash(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
  vec2 uv = vTexSamplingCoord;
  vec4 cX = texture(uTexSampler, uv);
  vec2 vn = texture(uMax, uv).xy;
  float ln = length(vn * uRes);
  if (uOn < 0.5 || ln < 0.75) { outColor = cX; return; }
  vec4 x4 = texture(uVel, uv);
  float lX = 0.5 * length(x4.xy * uRes);
  float zX = x4.z;
  int n = int(clamp(ln, 8.0, 32.0));
  float j = hash(gl_FragCoord.xy) - 0.5;
  float wsum = 1.0 / max(lX, 1.0);
  vec4 sum = cX * wsum;
  for (int i = 0; i < 32; i++) {
    if (i >= n) break;
    float t = (float(i) + 0.5 + j) / float(n) - 0.5;
    if (abs(t) < 1e-4) continue;
    vec2 uvY = mir(uv + vn * t);
    float d = abs(t) * ln;
    vec4 y4 = texture(uVel, uvY);
    float lY = 0.5 * length(y4.xy * uRes);
    float a = nearer(y4.z, zX) * cone(d, lY) + nearer(zX, y4.z) * cone(d, lX) + cyl(d, lY) * cyl(d, lX) * 2.0;
    sum += a * texture(uTexSampler, uvY);
    wsum += a;
  }
  outColor = sum / wsum;
}
"""
    }
}
