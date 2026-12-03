package se.gendut.klipp.engine

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import org.json.JSONObject

/**
 * A matte: black bars of a cinema shape ([aspect], width / height) over the whole picture, the frame keeping its size –
 * bars at the top and bottom for a wider shape, at the sides for a narrower one. Titles and captions stay on top.
 * [reveal]: none, [OPEN] (the bars open to the whole frame) or [CLOSE] (they close in), over [dur] seconds from timeline
 * time [at].
 */
data class Matte(val aspect: Float, val reveal: Int = NONE, val at: Double = 0.0, val dur: Double = 2.0) {

    /** How much of the frame stays (fractions of the width and height, 1 = all) at timeline time [t] for a frame [frameAspect]. */
    fun keep(t: Double?, frameAspect: Float): Pair<Float, Float> {
        val (kx, ky) = if (aspect >= frameAspect) 1f to (frameAspect / aspect) else (aspect / frameAspect) to 1f
        // 1 = the bars shown in full, 0 = no bars
        val bars = when {
            reveal == NONE || t == null -> 1f
            else -> {
                val u = ((t - at) / dur.coerceAtLeast(0.04)).coerceIn(0.0, 1.0).toFloat()
                val p = u * u * (3f - 2f * u) // smooth start and end
                if (reveal == OPEN) 1f - p else p
            }
        }
        return (1f - (1f - kx) * bars) to (1f - (1f - ky) * bars)
    }

    fun toJson(): JSONObject = JSONObject().put("aspect", aspect.toDouble()).put("reveal", reveal).put("at", at).put("dur", dur)

    companion object {
        const val NONE = 0
        const val OPEN = 1
        const val CLOSE = 2
        fun fromJson(o: JSONObject?): Matte? {
            if (o == null) return null
            val a = o.optDouble("aspect", 0.0).toFloat()
            if (a.isNaN() || a < 0.3f || a > 5f) return null
            return Matte(a, o.optInt("reveal", NONE).coerceIn(NONE, CLOSE), o.optDouble("at", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                o.optDouble("dur", 2.0).takeIf { !it.isNaN() }?.coerceIn(0.1, 30.0) ?: 2.0)
        }
    }
}

/**
 * The open project's matte (saved with the project in its extra data); null = none. The preview draws it itself, over
 * every picture it shows (player, layers, stills) and under the titles – never through the player, so changing a grade
 * or a film can't make it flash away; the export draws it with [MatteEffect].
 */
object ProjectMatte {
    var value by mutableStateOf<Matte?>(null)
    /** The shapes offered. */
    val ASPECTS = listOf(1.85f, 2.0f, 2.2f, 2.39f, 2.76f)
    fun label(a: Float) = "%.2f".format(java.util.Locale.ROOT, a).trimEnd('0').trimEnd('.')
    fun toJson(): Any = value?.toJson() ?: JSONObject.NULL
    fun load(o: JSONObject?) { value = Matte.fromJson(o) }
}

/**
 * What a project has beside its timeline, files, look and grades, for building its picture: the [matte], the
 * transitions' motion blur ([blur]; null = the open project's, read when used) and what its titles follow ([follow];
 * null = the open project's, read for each frame). The app keeps these for the open project only, so whatever outlives
 * the project being open – an export – takes them along ([frozen]).
 */
class ProjectSide(val matte: Matte?, val blur: ((Long?, Long?) -> Float)? = null, val follow: TitleFollow.Data? = null) {
    val blurOf: (Long?, Long?) -> Float get() = blur ?: TransitionLooks::blurOf

    companion object {
        /** The open project's, read as they are when used (playback, pre-renders, the preview). */
        fun live() = ProjectSide(ProjectMatte.value)
        /** The open project's as they are now, kept. */
        fun frozen() = ProjectSide(ProjectMatte.value, TransitionLooks.frozen(), TitleFollow.now)
    }
}

/** The matte drawn over the whole picture in the export (the composition's effects, before the titles). */
@OptIn(UnstableApi::class)
class MatteEffect(private val m: Matte, private val time: TimeBase) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(m, time, useHdr)

    private class Program(private val m: Matte, private val time: TimeBase, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val program = GlProgram(TetraShaders.VERTEX, FRAGMENT).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        private var aspect = 16f / 9f

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            if (inputWidth > 0 && inputHeight > 0) aspect = inputWidth.toFloat() / inputHeight
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val (kx, ky) = m.keep(time.seconds(presentationTimeUs), aspect)
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setFloatsUniform("uKeep", floatArrayOf(kx, ky))
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try { program.delete() } catch (e: Exception) { throw VideoFrameProcessingException(e) }
        }

        companion object {
            const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uKeep;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 c = texture2D(uTexSampler, vTexSamplingCoord);
  vec2 d = abs(vTexSamplingCoord - 0.5) * 2.0;
  gl_FragColor = (d.x > uKeep.x || d.y > uKeep.y) ? vec4(0.0, 0.0, 0.0, c.a) : c;
}
"""
        }
    }
}
