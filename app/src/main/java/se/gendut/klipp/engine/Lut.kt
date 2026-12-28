package se.gendut.klipp.engine

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.SingleColorLut
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A 3D LUT (.cube). `data` is RGB floats in .cube order: red varies fastest, then green, then blue.
 */
class CubeLut(val name: String, val size: Int, val data: FloatArray, val domainMin: FloatArray, val domainMax: FloatArray) {
    init {
        require(size in 2..MAX_SIZE) { Str.t(R.string.lut_error_size_unsupported, size) }
        require(data.size == size * size * size * 3) { "LUT data has the wrong length" }
    }

    /**
     * What a cache key must hold of this LUT: the table and the domain (the same table over another DOMAIN_MIN/MAX is
     * another picture). With the usual 0..1 domain it is the table's hash alone, as the keys always were, so the files
     * already made for such LUTs keep their keys. Computed once: a LUT object never changes, an import replaces it.
     */
    val cacheId: String by lazy {
        val d = data.contentHashCode().toString()
        if (domainMin.all { it == 0f } && domainMax.all { it == 1f }) d
        else d + "d" + domainMin.joinToString(",") + ":" + domainMax.joinToString(",")
    }

    private fun idx(r: Int, g: Int, b: Int) = ((b * size + g) * size + r) * 3

    fun at(r: Int, g: Int, b: Int, out: FloatArray) {
        val i = idx(r, g, b)
        out[0] = data[i]; out[1] = data[i + 1]; out[2] = data[i + 2]
    }

    /** Tetrahedral interpolation (CPU reference, the same math as the GPU shader). */
    fun applyTetrahedral(rIn: Float, gIn: Float, bIn: Float): FloatArray {
        val n1 = (size - 1).toFloat()
        fun norm(v: Float, c: Int) = ((v - domainMin[c]) / (domainMax[c] - domainMin[c])).coerceIn(0f, 1f) * n1
        val pr = norm(rIn, 0); val pg = norm(gIn, 1); val pb = norm(bIn, 2)
        val r0 = minOf(floor(pr).toInt(), size - 2); val g0 = minOf(floor(pg).toInt(), size - 2); val b0 = minOf(floor(pb).toInt(), size - 2)
        val fr = pr - r0; val fg = pg - g0; val fb = pb - b0
        val c000 = FloatArray(3).also { at(r0, g0, b0, it) }
        val c111 = FloatArray(3).also { at(r0 + 1, g0 + 1, b0 + 1, it) }
        fun c(dr: Int, dg: Int, db: Int) = FloatArray(3).also { at(r0 + dr, g0 + dg, b0 + db, it) }
        val out = FloatArray(3)
        fun mix4(w0: Float, a: FloatArray, w1: Float, b: FloatArray, w2: Float, cc: FloatArray, w3: Float, d: FloatArray) {
            for (k in 0..2) out[k] = w0 * a[k] + w1 * b[k] + w2 * cc[k] + w3 * d[k]
        }
        if (fr >= fg) {
            when {
                fg >= fb -> mix4(1 - fr, c000, fr - fg, c(1, 0, 0), fg - fb, c(1, 1, 0), fb, c111)
                fr >= fb -> mix4(1 - fr, c000, fr - fb, c(1, 0, 0), fb - fg, c(1, 0, 1), fg, c111)
                else -> mix4(1 - fb, c000, fb - fr, c(0, 0, 1), fr - fg, c(1, 0, 1), fg, c111)
            }
        } else {
            when {
                fb >= fg -> mix4(1 - fb, c000, fb - fg, c(0, 0, 1), fg - fr, c(0, 1, 1), fr, c111)
                fb >= fr -> mix4(1 - fg, c000, fg - fb, c(0, 1, 0), fb - fr, c(0, 1, 1), fr, c111)
                else -> mix4(1 - fg, c000, fg - fr, c(0, 1, 0), fr - fb, c(1, 1, 0), fb, c111)
            }
        }
        return out
    }

    /** Number of LUT tiles per row in the texture (square packing so even 65-point LUTs fit). */
    val tilesPerRow: Int get() = ceil(sqrt(size.toDouble())).toInt()
    val texWidth: Int get() = size * tilesPerRow
    val texHeight: Int get() = size * ceil(size.toDouble() / tilesPerRow).toInt()

    /** RGBA8 texture: tile b sits at (b % tpr, b / tpr); within the tile x = red, y = green. */
    fun textureBytes(): ByteBuffer {
        val w = texWidth
        val buf = ByteBuffer.allocateDirect(w * texHeight * 4).order(ByteOrder.nativeOrder())
        val px = FloatArray(3)
        val tpr = tilesPerRow
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            at(r, g, b, px)
            val x = (b % tpr) * size + r
            val y = (b / tpr) * size + g
            val o = (y * w + x) * 4
            buf.put(o, (px[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
            buf.put(o + 1, (px[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
            buf.put(o + 2, (px[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
            buf.put(o + 3, 255.toByte())
        }
        buf.position(0)
        return buf
    }

    /** Media3's own (trilinear) LUT – fallback if the tetrahedral shader does not work. */
    @OptIn(UnstableApi::class)
    fun toTrilinear(): SingleColorLut {
        val px = FloatArray(3)
        val cube = Array(size) { r -> Array(size) { g -> IntArray(size) { b ->
            at(r, g, b, px)
            val ri = (px[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val gi = (px[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val bi = (px[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
        } } }
        return SingleColorLut.createFromCube(cube)
    }

    companion object {
        /** The largest LUT supported (129³). */
        const val MAX_SIZE = 129
        /** The most values a .cube may hold (a 129³ LUT's). */
        const val MAX_VALUES = MAX_SIZE * MAX_SIZE * MAX_SIZE * 3

        fun identity(n: Int, name: String = "Identity"): CubeLut {
            val d = FloatArray(n * n * n * 3)
            var i = 0
            for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
                d[i++] = r / (n - 1f); d[i++] = g / (n - 1f); d[i++] = b / (n - 1f)
            }
            return CubeLut(name, n, d, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))
        }

        private val WS = Regex("\\s+")

        /** The numbers on a value line into [out] (up to 4; a '#' ends the line): how many, or -1 if one isn't a number. */
        private fun floats(line: String, out: FloatArray): Int {
            var n = 0
            var i = 0
            val len = line.length
            while (i < len) {
                val c = line[i]
                if (c == '#') break
                if (c == ' ' || c == '\t' || c == '\r') { i++; continue }
                val start = i
                while (i < len && line[i] != ' ' && line[i] != '\t' && line[i] != '\r' && line[i] != '#') i++
                if (n >= out.size) return -1
                out[n++] = number(line, start, i) ?: return -1
            }
            return n
        }

        /** A plain decimal (sign, digits, point, exponent) read without making a string; null if it isn't one. */
        private fun number(s: String, from: Int, to: Int): Float? {
            var i = from
            var neg = false
            if (i < to && (s[i] == '-' || s[i] == '+')) { neg = s[i] == '-'; i++ }
            var mant = 0L; var digits = 0; var scale = 0; var any = false
            while (i < to && s[i].isDigit()) { if (digits < 18) { mant = mant * 10 + (s[i] - '0'); digits++ } else scale++; i++; any = true }
            if (i < to && s[i] == '.') {
                i++
                while (i < to && s[i].isDigit()) { if (digits < 18) { mant = mant * 10 + (s[i] - '0'); digits++; scale-- }; i++; any = true }
            }
            if (!any) return null
            if (i < to && (s[i] == 'e' || s[i] == 'E')) {
                i++
                var eneg = false
                if (i < to && (s[i] == '-' || s[i] == '+')) { eneg = s[i] == '-'; i++ }
                var e = 0; var ed = false
                while (i < to && s[i].isDigit()) { e = e * 10 + (s[i] - '0'); i++; ed = true }
                if (!ed) return null
                scale += if (eneg) -e else e
            }
            // anything else (NaN, a hex float…): the platform's parser decides, as before
            if (i != to) return s.substring(from, to).toFloatOrNull()
            val v = if (scale >= 0) mant * Math.pow(10.0, scale.toDouble()) else mant / Math.pow(10.0, -scale.toDouble())
            return (if (neg) -v else v).toFloat()
        }

        /** Parses a .cube file (3D). */
        fun parseCube(name: String, text: String): CubeLut {
            var size = 0
            var dmin = floatArrayOf(0f, 0f, 0f)
            var dmax = floatArrayOf(1f, 1f, 1f)
            // the values in a growing FloatArray (not a list of boxed Floats – a 65³ LUT has 824,000 values)
            var values = FloatArray(3 * 33 * 33 * 33)
            var count = 0
            // the value lines (all but a few) are read without a regex or new strings – a 65³ LUT has 275,000 of them,
            // and splitting each with a regex made a .zip of large LUTs take about a minute to import
            val tmp = FloatArray(4)
            // values are never taken past what the declared size holds (or, before the size line, the largest LUT): a
            // file claiming a huge LUT_3D_SIZE, or with endless value lines, grew the array to gigabytes before the
            // size was checked
            fun limit() = if (size > 0) size * size * size * 3 else MAX_VALUES
            fun grow() {
                if (count + 3 > limit()) throw IllegalArgumentException(Str.t(R.string.lut_error_value_count, count / 3 + 1, limit() / 3))
                if (count + 3 > values.size) values = values.copyOf(minOf(limit(), maxOf(values.size * 2, if (size > 0) size * size * size * 3 else 0)))
            }
            for (raw in text.lineSequence()) {
                val c0 = raw.firstOrNull { it != ' ' && it != '\t' } ?: continue
                if (c0.isDigit() || c0 == '-' || c0 == '+' || c0 == '.') {
                    val n = floats(raw, tmp)
                    if (n != 3) continue
                    grow()
                    values[count++] = tmp[0]; values[count++] = tmp[1]; values[count++] = tmp[2]
                    continue
                }
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                val parts = line.split(WS)
                when (parts[0].uppercase()) {
                    "TITLE" -> {}
                    "LUT_3D_SIZE" -> {
                        size = parts[1].toInt()
                        // (checked here, before anything is set aside for it)
                        require(size in 2..MAX_SIZE) { Str.t(R.string.lut_error_size_unsupported, size) }
                    }
                    "LUT_1D_SIZE" -> throw IllegalArgumentException(Str.t(R.string.lut_error_1d_unsupported))
                    "DOMAIN_MIN" -> dmin = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                    "DOMAIN_MAX" -> dmax = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                    "LUT_3D_INPUT_RANGE" -> { dmin = FloatArray(3) { parts[1].toFloat() }; dmax = FloatArray(3) { parts[2].toFloat() } }
                    else -> {
                        if (parts.size != 3) continue
                        val r = parts[0].toFloatOrNull() ?: continue
                        val g = parts[1].toFloatOrNull() ?: continue
                        val b = parts[2].toFloatOrNull() ?: continue
                        grow()
                        values[count++] = r; values[count++] = g; values[count++] = b
                    }
                }
            }
            require(size > 0) { Str.t(R.string.lut_error_no_size) }
            require(count == size * size * size * 3) { Str.t(R.string.lut_error_value_count, count / 3, size * size * size) }
            // an empty or reversed range caused division by zero (black or NaN in the image)
            for (i in 0..2) require(dmin[i].isFinite() && dmax[i].isFinite() && dmax[i] > dmin[i]) { Str.t(R.string.lut_error_domain) }
            // (F106: NaN, Infinity or a value too large for a float – an exponent past the float's range – was taken,
            // and drew black or garbage through the GPU)
            for (i in 0 until count) require(values[i].isFinite()) { Str.t(R.string.lut_error_not_finite, i / 3 + 1) }
            return CubeLut(name, size, if (count == values.size) values else values.copyOf(count), dmin, dmax)
        }
    }
}

/** GLSL for the tetrahedral LUT effect (OpenGL ES 2.0). Validated with glslang in the build tests. */
object TetraShaders {
    const val VERTEX = """#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform sampler2D uLut;
uniform float uSize;
uniform float uTilesPerRow;
uniform vec2 uTexSize;
uniform vec3 uDomainMin;
uniform vec3 uDomainMax;
uniform float uMix;
varying vec2 vTexSamplingCoord;

vec3 fetchLut(vec3 i) {
  float tile = i.b;
  // (half a tile in: a division that should come out whole may land just under it – the Galaxy S22 Ultra's GPU read the
  // wrong tile at every row's first, and any LUT or OpenDRT looked like a negative)
  float ty = floor((tile + 0.5) / uTilesPerRow);
  float tx = tile - ty * uTilesPerRow;
  vec2 uv = vec2((tx * uSize + i.r + 0.5) / uTexSize.x, (ty * uSize + i.g + 0.5) / uTexSize.y);
  return texture2D(uLut, uv).rgb;
}

void main() {
  vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
  vec3 p = clamp((src.rgb - uDomainMin) / (uDomainMax - uDomainMin), 0.0, 1.0) * (uSize - 1.0);
  vec3 b = min(floor(p), vec3(uSize - 2.0));
  vec3 f = p - b;
  vec3 c000 = fetchLut(b);
  vec3 c111 = fetchLut(b + vec3(1.0));
  vec3 res;
  if (f.r >= f.g) {
    if (f.g >= f.b) {
      res = (1.0 - f.r) * c000 + (f.r - f.g) * fetchLut(b + vec3(1.0, 0.0, 0.0)) + (f.g - f.b) * fetchLut(b + vec3(1.0, 1.0, 0.0)) + f.b * c111;
    } else if (f.r >= f.b) {
      res = (1.0 - f.r) * c000 + (f.r - f.b) * fetchLut(b + vec3(1.0, 0.0, 0.0)) + (f.b - f.g) * fetchLut(b + vec3(1.0, 0.0, 1.0)) + f.g * c111;
    } else {
      res = (1.0 - f.b) * c000 + (f.b - f.r) * fetchLut(b + vec3(0.0, 0.0, 1.0)) + (f.r - f.g) * fetchLut(b + vec3(1.0, 0.0, 1.0)) + f.g * c111;
    }
  } else {
    if (f.b >= f.g) {
      res = (1.0 - f.b) * c000 + (f.b - f.g) * fetchLut(b + vec3(0.0, 0.0, 1.0)) + (f.g - f.r) * fetchLut(b + vec3(0.0, 1.0, 1.0)) + f.r * c111;
    } else if (f.b >= f.r) {
      res = (1.0 - f.g) * c000 + (f.g - f.b) * fetchLut(b + vec3(0.0, 1.0, 0.0)) + (f.b - f.r) * fetchLut(b + vec3(0.0, 1.0, 1.0)) + f.r * c111;
    } else {
      res = (1.0 - f.g) * c000 + (f.g - f.r) * fetchLut(b + vec3(0.0, 1.0, 0.0)) + (f.r - f.b) * fetchLut(b + vec3(1.0, 1.0, 0.0)) + f.b * c111;
    }
  }
  gl_FragColor = vec4(mix(src.rgb, res, uMix), src.a);
}
"""
}

/** Media3 effect: tetrahedral 3D LUT on the GPU. */
@OptIn(UnstableApi::class)
class TetrahedralLutEffect(val lut: CubeLut, val mix: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(lut, mix, useHdr)

    private class Program(private val lut: CubeLut, private val mix: Float, useHdr: Boolean) :
        BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ useHdr, /* texturePoolCapacity= */ 1) {
        private val program: GlProgram
        private val lutTex: Int

        /** The texture size as a uniform (created once, not every frame). */
        private val texSize = floatArrayOf(lut.texWidth.toFloat(), lut.texHeight.toFloat())

        init {
            var pg: GlProgram? = null
            val ids = IntArray(1)
            try {
                pg = GlProgram(TetraShaders.VERTEX, TetraShaders.FRAGMENT)
                program = pg
                program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                GLES20.glGenTextures(1, ids, 0)
                lutTex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lut.texWidth, lut.texHeight, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lut.textureBytes()
                )
                GlUtil.checkGlError()
            } catch (e: Exception) {
                runCatching { pg?.delete() }
                runCatching { GLES20.glDeleteTextures(1, ids, 0) }
                throw VideoFrameProcessingException(e)
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) = PassTimes.measure("lut") { drawTimed(inputTexId, presentationTimeUs) }

        private fun drawTimed(inputTexId: Int, presentationTimeUs: Long) {
            try {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setSamplerTexIdUniform("uLut", lutTex, 1)
                program.setFloatUniform("uSize", lut.size.toFloat())
                program.setFloatUniform("uTilesPerRow", lut.tilesPerRow.toFloat())
                program.setFloatsUniform("uTexSize", texSize)
                program.setFloatsUniform("uDomainMin", lut.domainMin)
                program.setFloatsUniform("uDomainMax", lut.domainMax)
                program.setFloatUniform("uMix", mix)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try {
                program.delete()
                GLES20.glDeleteTextures(1, intArrayOf(lutTex), 0)
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e)
            }
        }
    }
}

/**
 * A map that keeps its most recently used entries within a byte budget: past [budget] the least recently used go. The
 * entry just put in always stays, even alone over the budget. Thread-safe (every call holds the map's lock briefly).
 */
internal class ByteBudgetLru<K : Any, V : Any>(private val budget: () -> Long, private val cost: (V) -> Long) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var total = 0L

    @Synchronized fun get(k: K): V? = map[k]

    /** Puts [v] under [k] unless something is there already; returns what is there afterwards. */
    @Synchronized fun putIfAbsent(k: K, v: V): V {
        map[k]?.let { return it }
        map[k] = v
        total += cost(v)
        trim()
        return v
    }

    @Synchronized fun remove(k: K) {
        map.remove(k)?.let { total -= cost(it) }
    }

    @Synchronized fun bytes(): Long = total

    @Synchronized fun keys(): Set<K> = map.keys.toSet()

    private fun trim() {
        val it = map.entries.iterator()
        // (the newest entry is the last in access order: the size check keeps it)
        while (total > budget() && map.size > 1 && it.hasNext()) {
            val e = it.next()
            total -= cost(e.value)
            it.remove()
        }
    }
}

/** LUT library: built-in + imported (.cube in the app's files). */
object LutStore {
    val names = androidx.compose.runtime.mutableStateListOf<String>()
    /**
     * How many bytes of tables the store keeps in memory: about four 129³ LUTs or forty 65³ ones. A LUT that went is read
     * again from its file when it is used (the same text, so the same table); what renders with it holds its own reference.
     */
    @androidx.annotation.VisibleForTesting
    internal var budgetBytes: Long = minOf(128L shl 20, Runtime.getRuntime().maxMemory() / 4)
    /**
     * The tables last used, within [budgetBytes]: a pack imported or browsed in the LUT list is not all kept in memory.
     * Used from several threads (image, playback, color tools) – hence thread-safe.
     */
    private val cache = ByteBudgetLru<String, CubeLut>({ budgetBytes }, { it.data.size * 4L + 64 })

    /** The bytes of the tables kept in memory. */
    internal fun cachedBytes() = cache.bytes()

    /** The names of the LUTs kept in memory. */
    internal fun cachedNames() = cache.keys()
    /** LUTs that do not exist (so the disk is not queried on every draw); cleared on import. */
    private val missing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var dir: java.io.File? = null

    const val TEAL_ORANGE = "Teal & Orange"
    // (stored by name in projects and grades – do not translate)
    const val BLEACH = "Blekt"

    init {
        names += TEAL_ORANGE
        names += BLEACH
    }

    fun init(context: Context) {
        if (dir != null) return
        dir = java.io.File(context.filesDir, "luts").apply { mkdirs() }
        refreshNames()
    }

    private fun refreshNames() {
        names.clear()
        names += TEAL_ORANGE
        names += BLEACH
        val d = dir ?: return
        d.listFiles { f -> f.isFile && f.name.endsWith(".cube", true) }?.sortedBy { it.name.lowercase() }
            // (one imported earlier under a built-in LUT's name: the name means the built-in one, listed once)
            ?.forEach { f -> f.nameWithoutExtension.let { if (!isBuiltIn(it)) names += it } }
        // a folder is a group (from a zip's folders); its LUTs are named "Group/Name"
        d.listFiles { f -> f.isDirectory }?.sortedBy { it.name.lowercase() }?.forEach { g ->
            g.listFiles { f -> f.isFile && f.name.endsWith(".cube", true) }?.sortedBy { it.name.lowercase() }
                ?.forEach { names += g.name + "/" + it.nameWithoutExtension }
        }
    }

    // ------------------------------------------------------------------ groups, zip import, delete

    /** The built-in LUTs (not files: they can't be deleted). */
    fun isBuiltIn(name: String) = name == TEAL_ORANGE || name == BLEACH

    /** The group of [name]: its folder, "" for a LUT imported on its own (or a built-in one). */
    fun groupOf(name: String): String = name.substringBeforeLast('/', "")

    /** The name shown for [name]: without its group. */
    fun shortName(name: String): String = name.substringAfterLast('/')

    /**
     * A name part as an import stores it: letters, digits, space, _ . - only, no leading dots or spaces (". ." or ".."
     * from a zip's folder names would point outside the LUT folder), no trailing spaces, 40 characters at the most. A
     * cleaned name is cleaned to itself: a project names it, its package carries it, and an import of that package on
     * this phone ([ProjectResources.install]) finds the file under the same name. (The trim before the cut to 40 left a
     * space at the end of a long name, and ". .x" came out as ".x" – names the next cleaning changed.)
     */
    internal fun clean(s: String) = safe(s).take(MAX_NAME).trimEnd()

    /** [clean] before the cut to [MAX_NAME] characters. */
    private fun safe(s: String) = s.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").trimStart { it == '.' || it == ' ' }

    private const val MAX_NAME = 40

    /**
     * [name], the cleaned name of the file [whole] (without its extension) – unless it was cut to [MAX_NAME] and is
     * [taken] by another file: files whose long names differ only after the cut (a pack's "… D55" and "… D65", a font
     * family's "…-ExtraLight" and "…-ExtraBold") took each other's place, and one was left of them all. Then a mark of
     * the whole name ends it, and a number too if another file has that name ([numbered]). A name that was not cut is
     * itself: importing it again replaces what is there.
     */
    internal fun apart(name: String, whole: String, taken: (String) -> Boolean): String {
        if (safe(whole).trimEnd().length <= MAX_NAME || !taken(name)) return name
        val tag = Integer.toHexString(whole.hashCode()).padStart(8, '0')
        return numbered(name.take(MAX_NAME - tag.length - 3).trimEnd() + " - " + tag, taken)
    }

    /** [name], or the first of "[name] 2", "[name] 3" … that is not [taken], within [MAX_NAME] characters. */
    private fun numbered(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        var n = 2
        while (true) {
            val end = " ${n++}"
            val next = name.take(MAX_NAME - end.length).trimEnd() + end
            if (!taken(next)) return next
        }
    }

    /**
     * What the LUT [text] from the file [whole] (its name without the extension) is stored as in [group] ("" = none):
     * [clean] of it, so a LUT imported again takes its own place. A name made up here (see [apart]) never takes another
     * LUT's: it is free, or the file there holds this very text. No file is named as a built-in LUT: it was never read,
     * and the two alike in the LUT list closed the app.
     */
    private fun storedName(d: java.io.File, group: String, whole: String, text: String): String {
        val prefix = if (group.isEmpty()) "" else "$group/"
        val name = clean(whole).ifEmpty { "LUT" }
        val taken = { n: String ->
            val there = java.io.File(d, "$prefix$n.cube")
            isBuiltIn(prefix + n) || (there.exists() && !sameText(there, text))
        }
        return prefix + if (isBuiltIn(prefix + name)) numbered(name, taken) else apart(name, whole, taken)
    }

    /** Whether [f] holds [text] (UTF-8), read in pieces and no further than the first that differs; false if it can't be read. */
    internal fun sameText(f: java.io.File, text: String): Boolean = try {
        java.io.InputStreamReader(f.inputStream(), Charsets.UTF_8).use { r ->
            val buf = CharArray(16 shl 10)
            var at = 0
            var same = true
            while (same) {
                val n = r.read(buf)
                if (n < 0) break
                same = n <= text.length - at
                var i = 0
                while (same && i < n) { same = buf[i] == text[at + i]; i++ }
                at += n
            }
            same && at == text.length
        }
    } catch (_: java.io.IOException) {
        false
    }

    /** Whether [f] and [input] hold the same bytes, read in pieces and no further than the first that differs. */
    internal fun sameBytes(f: java.io.File, input: java.io.InputStream): Boolean = f.inputStream().use { there ->
        // (a read may give less than asked for: both pieces are filled before they are compared)
        fun fill(s: java.io.InputStream, b: ByteArray): Int {
            var n = 0
            while (n < b.size) { val k = s.read(b, n, b.size - n); if (k < 0) break; n += k }
            return n
        }
        val a = ByteArray(32 shl 10)
        val b = ByteArray(a.size)
        var same = true
        while (same) {
            val n = fill(there, a)
            same = fill(input, b) == n
            var i = 0
            while (same && i < n) { same = a[i] == b[i]; i++ }
            if (n < a.size) break
        }
        same
    }

    /**
     * The name a picked file ([display], as its provider names it) is stored under: [clean] of it without its extension,
     * [fallback] when nothing is left. The LUT and font imports both name their files so.
     */
    internal fun importName(display: String, fallback: String): String = clean(display.substringBeforeLast('.')).ifEmpty { fallback }

    /** The largest .cube read (a 129³ LUT is about 60 MB of text): a bigger zip entry is skipped, not read into memory. */
    private const val MAX_CUBE = 96L shl 20

    /** The text of [input], or null when it is longer than [max] bytes (not read into memory past that). */
    internal fun readCapped(input: java.io.InputStream, max: Long = MAX_CUBE): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 shl 10)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) return null
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun forget(name: String) {
        cache.remove(name)
        missing.remove(name)
    }

    /**
     * After a project's import put LUT files in place ([ProjectResources.install]): those names are read anew (one
     * looked for before, and not there then, is no longer taken for missing), and what was baked with them rebuilt.
     */
    fun installed(names: Collection<String>) {
        if (names.isEmpty()) return
        for (n in names) forget(n)
        changed()
    }

    /** After files changed: LUTs baked into OpenDRT or film with an old file are rebuilt, the list is reloaded. */
    /** Rises whenever a LUT's contents may have changed (imported, replaced, deleted): what caches a LUT's output keys on it. */
    @Volatile var generation = 0
        private set

    /**
     * [generation] as UI state (raised on the main thread, after the names): the preview follows it. A file imported
     * under a name already in use changes nothing in the project – no grade, no clip – so the preview went on showing
     * the old table (its passes hold the values they were built with) while an export showed the new one.
     */
    var revision by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    private fun announce() {
        android.os.Handler(android.os.Looper.getMainLooper()).post { refreshNames(); revision++ }
    }

    private fun changed() {
        // the bakes go before the generation rises: what reads the new generation never finds a bake of the old table
        OpenDrt.clearCache()
        Spektra.clearCache()
        generation++
        // the name list is UI state: changed on the main thread
        announce()
    }

    /**
     * Imports .cube files and zips of them (a zip's folders become groups; a .cube at its top goes into a group named
     * after the zip). Returns the names imported, in order; a file that is not a valid 3D LUT is skipped and counted in
     * [ImportResult.failed].
     */
    fun importAll(context: Context, uris: List<android.net.Uri>): ImportResult {
        init(context)
        val d = dir ?: return ImportResult(emptyList(), uris.size)
        val done = ArrayList<String>()
        var failed = 0
        for (uri in uris) {
            val display = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.takeIf { it.scheme == "file" }?.lastPathSegment ?: "LUT"
            if (display.endsWith(".zip", true)) {
                val zipGroup = clean(display.substringBeforeLast('.'))
                runCatching {
                    context.contentResolver.openInputStream(uri)!!.use { input ->
                        val zip = java.util.zip.ZipInputStream(input)
                        while (true) {
                            val e = zip.nextEntry ?: break
                            val path = e.name.replace('\\', '/')
                            val file = path.substringAfterLast('/')
                            if (e.isDirectory || !file.endsWith(".cube", true) || file.startsWith(".") || path.startsWith("__MACOSX/")) continue
                            val folder = path.substringBeforeLast('/', "").substringAfterLast('/')
                            val group = clean(folder.ifEmpty { zipGroup }).ifEmpty { "LUT" }
                            val text = readCapped(zip)
                            if (text == null) { failed++; continue }
                            val key = storedName(d, group, file.substringBeforeLast('.'), text)
                            // (named by its whole name, as [load] names it: what bakes a LUT into the film or OpenDRT
                            // keys on the name, and A/Warm and B/Warm are two LUTs)
                            val lut = runCatching { CubeLut.parseCube(key, text) }.getOrNull()
                            if (lut == null) { failed++; continue }
                            java.io.File(d, group).mkdirs()
                            writeAtomically(java.io.File(d, "$key.cube"), text)
                            forget(key)
                            // only the first is kept (the app applies it at once): the rest of a pack is read from its
                            // file when used, not held in memory all together
                            if (done.isEmpty()) cache.putIfAbsent(key, lut)
                            done += key
                        }
                    }
                }.onFailure { failed++ }
            } else {
                runCatching {
                    // (capped, as a zip's entries: a video picked by mistake was read whole into memory)
                    val text = context.contentResolver.openInputStream(uri)!!.use { readCapped(it) } ?: error("too big for a LUT")
                    val name = storedName(d, "", display.substringBeforeLast('.'), text)
                    val lut = CubeLut.parseCube(name, text) // throws if the file is not a valid 3D LUT
                    writeAtomically(java.io.File(d, "$name.cube"), text)
                    forget(name)
                    if (done.isEmpty()) cache.putIfAbsent(name, lut)
                    done += name
                }.onFailure { failed++ }
            }
        }
        if (done.isNotEmpty()) changed()
        return ImportResult(done, failed)
    }

    class ImportResult(val names: List<String>, val failed: Int)

    /**
     * [text] into [f] whole or not at all: written beside it, flushed, then moved over it (F105: a LUT imported under a
     * name already there was written straight over the old file – a full disk or a death halfway left neither).
     */
    internal fun writeAtomically(f: java.io.File, text: String) {
        val tmp = java.io.File(f.parentFile, ".${f.name}.${System.nanoTime()}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { o -> o.write(text.toByteArray(Charsets.UTF_8)); o.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }

    /** Deletes imported LUTs (built-in ones are kept); an emptied group folder goes too. */
    fun delete(toDelete: Collection<String>) {
        val d = dir ?: return
        for (name in toDelete) {
            if (isBuiltIn(name)) continue
            java.io.File(d, "$name.cube").delete()
            forget(name)
            val group = groupOf(name)
            if (group.isNotEmpty()) java.io.File(d, group).takeIf { it.isDirectory && it.list()?.isEmpty() == true }?.delete()
        }
        changed()
    }

    /** The LUT's part of a cache key ([CubeLut.cacheId]), or null when there is no such LUT. */
    fun cacheId(name: String): String? = runCatching { get(name) }.getOrNull()?.cacheId

    fun get(name: String): CubeLut? {
        cache.get(name)?.let { return it }
        if (name in missing) return null
        // (read outside the cache's lock: a 129³ file takes a while, other LUTs are not held up)
        val l = load(name)
        if (l == null) { missing += name; return null }
        // two threads at once: both get the same object (the GPU uploads it once)
        return cache.putIfAbsent(name, l)
    }

    private fun load(name: String): CubeLut? = run {
        when (name) {
            TEAL_ORANGE -> generated(name, 33) { r, g, b ->
                // shadows toward teal, highlights and skin tones toward orange
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val t = (l - 0.5f) * 0.16f
                floatArrayOf(r + t + 0.02f, g + 0.01f, b - t * 1.2f + 0.01f)
            }
            BLEACH -> generated(name, 33) { r, g, b ->
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val c = { v: Float -> 0.5f + (v - 0.5f) * 1.25f }
                floatArrayOf(c(l + (r - l) * 0.45f), c(l + (g - l) * 0.45f), c(l + (b - l) * 0.45f))
            }
            else -> {
                val f = java.io.File(dir ?: return null, "$name.cube")
                if (!f.exists()) return null
                runCatching { CubeLut.parseCube(name, f.readText()) }.getOrNull() ?: return null
            }
        }
    }

    /** Imports a .cube from a Uri. Returns the name or throws with an understandable error. */
    fun import(context: Context, uri: android.net.Uri): String {
        init(context)
        val raw = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "LUT"
        val text = context.contentResolver.openInputStream(uri)!!.use { readCapped(it) } ?: throw IllegalArgumentException(Str.t(R.string.lut_error_size_unsupported, 0))
        val name = storedName(dir!!, "", raw.substringBeforeLast('.'), text)
        val lut = CubeLut.parseCube(name, text) // throws if the file is not a valid 3D LUT
        writeAtomically(java.io.File(dir, "$name.cube"), text)
        cache.remove(name)
        cache.putIfAbsent(name, lut)
        missing.remove(name)
        // a LUT with the same name may have been baked together with OpenDRT – those are re-baked with the new one
        // (emptied before the generation rises, as in [changed])
        OpenDrt.clearCache()
        Spektra.clearCache()
        generation++
        // the name list is UI state: changed on the main thread
        announce()
        return name
    }

    private fun generated(name: String, n: Int, f: (Float, Float, Float) -> FloatArray): CubeLut {
        val d = FloatArray(n * n * n * 3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val o = f(r / (n - 1f), g / (n - 1f), b / (n - 1f))
            d[i++] = o[0].coerceIn(0f, 1f); d[i++] = o[1].coerceIn(0f, 1f); d[i++] = o[2].coerceIn(0f, 1f)
        }
        return CubeLut(name, n, d, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))
    }
}


/** GLSL for the timeline's look in a single pass (RGB scale, LUT, contrast, saturation) – see [LookEffect]. */
object LookShaders {
    const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform sampler2D uLut;
uniform vec3 uScale;
uniform float uContrastFactor;
uniform float uSatShift;
uniform float uUseLut;
uniform float uSize;
uniform float uTilesPerRow;
uniform vec2 uTexSize;
uniform vec3 uDomainMin;
uniform vec3 uDomainMax;
uniform float uMix;
varying vec2 vTexSamplingCoord;

vec3 fetchLut(vec3 i) {
  float ty = floor((i.b + 0.5) / uTilesPerRow);
  float tx = i.b - ty * uTilesPerRow;
  vec2 uv = vec2((tx * uSize + i.r + 0.5) / uTexSize.x, (ty * uSize + i.g + 0.5) / uTexSize.y);
  return texture2D(uLut, uv).rgb;
}

vec3 lut3(vec3 rgb) {
  vec3 p = clamp((rgb - uDomainMin) / (uDomainMax - uDomainMin), 0.0, 1.0) * (uSize - 1.0);
  vec3 b = min(floor(p), vec3(uSize - 2.0));
  vec3 f = p - b;
  vec3 c000 = fetchLut(b);
  vec3 c111 = fetchLut(b + vec3(1.0));
  vec3 res;
  if (f.r >= f.g) {
    if (f.g >= f.b) {
      res = (1.0 - f.r) * c000 + (f.r - f.g) * fetchLut(b + vec3(1.0, 0.0, 0.0)) + (f.g - f.b) * fetchLut(b + vec3(1.0, 1.0, 0.0)) + f.b * c111;
    } else if (f.r >= f.b) {
      res = (1.0 - f.r) * c000 + (f.r - f.b) * fetchLut(b + vec3(1.0, 0.0, 0.0)) + (f.b - f.g) * fetchLut(b + vec3(1.0, 0.0, 1.0)) + f.g * c111;
    } else {
      res = (1.0 - f.b) * c000 + (f.b - f.r) * fetchLut(b + vec3(0.0, 0.0, 1.0)) + (f.r - f.g) * fetchLut(b + vec3(1.0, 0.0, 1.0)) + f.g * c111;
    }
  } else {
    if (f.b >= f.g) {
      res = (1.0 - f.b) * c000 + (f.b - f.g) * fetchLut(b + vec3(0.0, 0.0, 1.0)) + (f.g - f.r) * fetchLut(b + vec3(0.0, 1.0, 1.0)) + f.r * c111;
    } else if (f.b >= f.r) {
      res = (1.0 - f.g) * c000 + (f.g - f.b) * fetchLut(b + vec3(0.0, 1.0, 0.0)) + (f.b - f.r) * fetchLut(b + vec3(0.0, 1.0, 1.0)) + f.r * c111;
    } else {
      res = (1.0 - f.g) * c000 + (f.g - f.r) * fetchLut(b + vec3(0.0, 1.0, 0.0)) + (f.r - f.b) * fetchLut(b + vec3(1.0, 1.0, 0.0)) + f.b * c111;
    }
  }
  return res;
}

void main() {
  vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
  vec3 c = clamp(src.rgb * uScale, 0.0, 1.0);
  if (uUseLut > 0.5) {
    c = mix(c, clamp(lut3(c), 0.0, 1.0), uMix);
  }
  c = clamp(uContrastFactor * (c - 0.5) + 0.5, 0.0, 1.0);
  if (abs(uSatShift) > 0.0001) {
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float li = (mx + mn) * 0.5;
    float d = mx - mn;
    if (d > 0.00001) {
      float s0 = li > 0.5 ? d / (2.0 - mx - mn) : d / (mx + mn);
      float s1 = clamp(s0 + uSatShift, 0.0, 1.0);
      c = clamp(vec3(li) + (c - vec3(li)) * (s1 / s0), 0.0, 1.0);
    }
  }
  gl_FragColor = vec4(c, src.a);
}
"""
}

/**
 * The timeline's whole look in a single GPU pass (instead of up to four: RGB, LUT, contrast, saturation) –
 * one read and write of the image per frame instead of four, which is noticeable in 4K on mobile GPUs.
 * The same math as Look.applyTo (the CPU) and AgslShaders.LOOK (the preview).
 */
@OptIn(UnstableApi::class)
class LookEffect(val look: Look) : GlEffect {

    /** The look's uniform values – the look is fixed for the effect, so they are computed once, not every frame. */
    internal val params = LookParams.of(look)
    /** The LUT's share as a uniform (0..1). */
    internal val lutMix = look.lutMix.coerceIn(0f, 1f)

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(look, params, lutMix, useHdr)

    private class Program(look: Look, private val params: LookParams, private val lutMix: Float, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val program: GlProgram
        private val lutTex: Int
        private val lut: CubeLut = look.lut?.takeIf { look.lutMix > 0.005f } ?: CubeLut.identity(2)
        private val useLut = look.lut != null && look.lutMix > 0.005f

        /** The texture size as a uniform (created once, not every frame). */
        private val texSize = floatArrayOf(lut.texWidth.toFloat(), lut.texHeight.toFloat())

        init {
            var pg: GlProgram? = null
            val ids = IntArray(1)
            try {
                pg = GlProgram(TetraShaders.VERTEX, LookShaders.FRAGMENT)
                program = pg
                program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                GLES20.glGenTextures(1, ids, 0)
                lutTex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lut.texWidth, lut.texHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lut.textureBytes())
                GlUtil.checkGlError()
            } catch (e: Exception) {
                runCatching { pg?.delete() }
                runCatching { GLES20.glDeleteTextures(1, ids, 0) }
                throw VideoFrameProcessingException(e)
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) = PassTimes.measure("look") { drawTimed(inputTexId, presentationTimeUs) }

        private fun drawTimed(inputTexId: Int, presentationTimeUs: Long) {
            try {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setSamplerTexIdUniform("uLut", lutTex, 1)
                program.setFloatsUniform("uScale", params.scale)
                program.setFloatUniform("uContrastFactor", params.contrastFactor)
                program.setFloatUniform("uSatShift", params.satShift)
                program.setFloatUniform("uUseLut", if (useLut) 1f else 0f)
                program.setFloatUniform("uSize", lut.size.toFloat())
                program.setFloatUniform("uTilesPerRow", lut.tilesPerRow.toFloat())
                program.setFloatsUniform("uTexSize", texSize)
                program.setFloatsUniform("uDomainMin", lut.domainMin)
                program.setFloatsUniform("uDomainMax", lut.domainMax)
                program.setFloatUniform("uMix", lutMix)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                // (the video graph's inputs, compositor and finishing passes share one GL context: the LUT's unit 1 is
                // not left active for them – also when this pass runs outside BaseGlShaderProgram's queue)
                if (androidx.media3.effect.KlippPrecision.restoreTextureUnit) GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try {
                program.delete()
                GLES20.glDeleteTextures(1, intArrayOf(lutTex), 0)
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e)
            }
        }
    }
}

/** The look's values as shader uniforms (shared by GLSL, AGSL and tests). */
data class LookParams(val scale: FloatArray, val contrastFactor: Float, val satShift: Float) {
    companion object {
        fun of(l: Look): LookParams {
            val e = Math.pow(2.0, l.exposure.toDouble()).toFloat()
            val c = l.contrast.coerceIn(-1f, 1f)
            return LookParams(
                floatArrayOf(e * (1f + 0.18f * l.temp), e * (1f - 0.12f * l.tint), e * (1f - 0.18f * l.temp)),
                if (kotlin.math.abs(l.contrast) > 0.005f) (1f + c) / (1.0001f - c) else 1f,
                if (kotlin.math.abs(l.sat) > 0.005f) (l.sat * 100f).coerceIn(-100f, 100f) / 100f else 0f,
            )
        }
    }
}
