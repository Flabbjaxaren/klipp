package se.gendut.klipp.engine

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * A freeze frame as live playback with one renderer shows it (A15-F23, see [HoldVideos]): the picture's own values, as
 * the preview's image decoder gives them – [HoldImage.decode] at the preview's factor ([HoldBitmaps.factorFor]), half
 * floats in the layout of the RGBA_F16 bitmap the image renderer uploads – stored uncompressed beside the picture, so the
 * chain uploads them at the cut in a moment ([HoldFrame]) while the one video renderer reads on through a black carrier
 * video ([LiveCuts.GAP_URI]). The freeze frame then reaches the effects with exactly the values it has when the picture
 * is played as an image: no codec, no 10 bits, no mapping in between. (The 10-bit video with the headroom mapping that
 * stood here cut everything outside −0.07..1.09 – the picture keeps −1.5..2.5.)
 *
 * The file: [HEADER] bytes ("klFR", the format, the byte order, width, height), then width × height RGBA half floats, top
 * row first. Made on the phone that reads it (native byte order, little-endian on every Android phone).
 */
object HoldFrames {
    /** The format, in the files' names and headers: one that changes is made again. */
    const val FORMAT = 1
    const val HEADER = 20
    private const val MAGIC = 0x6b6c4652 // "klFR"
    /** The ending of such a file. */
    const val SUFFIX = ".half"

    /** Whether [f] is such a file (by its name). */
    fun isFrame(f: File?): Boolean = f?.name?.endsWith("_f$FORMAT$SUFFIX") == true

    /** The file for the picture [still] read at [factor] (beside it: the picture's clean-up covers it). */
    fun fileFor(still: File, factor: Int): File = File(still.parentFile, "${still.nameWithoutExtension}_p${factor}_f$FORMAT$SUFFIX")

    /** The factor the preview's image decoder reads a picture with short side [short] at, for a preview of [previewShort]. */
    fun factorFor(short: Int, previewShort: Int): Int = HoldBitmaps.factorFor(short, short, previewShort)

    /** The short side of a picture with short side [short] read at [factor] (as [HoldImage.decode] makes it). */
    fun shortAt(short: Int, factor: Int): Int = (short + factor - 1) / factor

    /** Writes the picture [still] read at [factor] into [out] (through a temporary file; a reader never sees half of it). */
    fun write(still: File, factor: Int, out: File) {
        val h = still.inputStream().buffered(1 shl 16).use { HoldImage.decode(it, factor) } ?: error("not a freeze frame's picture: ${still.name}")
        write(h, out)
    }

    /** Writes the decoded halves [h] into [out]. */
    internal fun write(h: HoldImage.Halves, out: File) {
        val tmp = File(out.path + ".tmp")
        try {
            RandomAccessFile(tmp, "rw").use { f ->
                f.setLength(0)
                val head = ByteBuffer.allocate(HEADER).order(ByteOrder.BIG_ENDIAN)
                    .putInt(MAGIC).putInt(FORMAT).putInt(if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) 1 else 2).putInt(h.width).putInt(h.height)
                head.flip()
                val ch = f.channel
                while (head.hasRemaining()) ch.write(head)
                val d = h.data.duplicate().order(h.data.order())
                d.rewind()
                while (d.hasRemaining()) ch.write(d)
            }
            if (!tmp.renameTo(out)) error("could not save the freeze frame's frame")
        } finally {
            tmp.delete()
        }
    }

    /** A frame as the GPU gets it: [width] × [height] RGBA half floats (native order), top row first. */
    class Frame(val width: Int, val height: Int, val data: ByteBuffer) {
        /** Value of channel [c] at [x], [y] (tests and diagnostics). */
        fun at(x: Int, y: Int, c: Int): Float = HoldImage.fromHalf(data.getShort(((y * width + x) * 4 + c) * 2))
    }

    /** The frame in [f] (mapped, not read: the upload reads it), or null if it isn't one, is cut off or from another byte order. */
    fun read(f: File): Frame? {
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            if (len < HEADER) return null
            val map = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, len)
            val head = map.duplicate().order(ByteOrder.BIG_ENDIAN)
            if (head.getInt(0) != MAGIC || head.getInt(4) != FORMAT) return null
            if (head.getInt(8) != (if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) 1 else 2)) return null
            val w = head.getInt(12); val h = head.getInt(16)
            if (w <= 0 || h <= 0 || len != HEADER + w.toLong() * h * 8) return null
            map.position(HEADER)
            return Frame(w, h, map.slice().order(ByteOrder.nativeOrder()))
        }
    }
}

/**
 * The freeze frame's picture ([HoldFrames] file [file]) in place of each frame of the carrier video it plays over (see
 * [HoldVideos]): the halves are uploaded once, as they are, into an RGBA16F texture (as the image renderer uploads the
 * picture's bitmap) and drawn 1:1 – the frame has the picture's size, and the effects after it (the preview's downscale,
 * the grade) get exactly the image path's values. First in the item's effects after the pre-roll drop. A file that can't
 * be read passes the carrier's (black) frame on and says so in the notes – never a failed chain.
 */
@OptIn(UnstableApi::class)
data class HoldFrame(val file: File) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(file, useHdr)

    private class Program(file: File, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val program = GlProgram(TetraShaders.VERTEX, SHADER).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        private var tex = 0
        private var w = 0
        private var h = 0

        init {
            // (made on the GL thread when the chain is configured for the item: the file is mapped, read by the upload)
            val f = runCatching { HoldFrames.read(file) }.getOrNull()
            if (f == null) se.gendut.klipp.CrashReport.note("freeze frame: its frame ${file.name} can't be read – the carrier's frame passes")
            else try {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                tex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, f.width, f.height, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, f.data)
                GlUtil.checkGlError()
                w = f.width; h = f.height
            } catch (e: Exception) {
                se.gendut.klipp.CrashReport.note("freeze frame: its frame ${file.name} not uploaded (${e.message}) – the carrier's frame passes")
                if (tex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(tex), 0) }
                tex = 0
            }
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size = if (tex != 0) Size(w, h) else Size(inputWidth, inputHeight)

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", if (tex != 0) tex else inputTexId, 0)
                // (the picture's rows top first, as a bitmap: drawn upright, as the image renderer's shader draws a bitmap)
                program.setFloatUniform("uFlip", if (tex != 0) 1f else 0f)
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
                if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
                tex = 0
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e)
            }
        }

        companion object {
            private const val SHADER = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform float uFlip;
varying vec2 vTexSamplingCoord;
void main() {
  vec2 p = vTexSamplingCoord;
  if (uFlip > 0.5) p.y = 1.0 - p.y;
  gl_FragColor = texture2D(uTexSampler, p);
}
"""
        }
    }
}
