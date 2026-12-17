package se.gendut.klipp.engine

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A decoder with the calls of Android's MediaCodec that Klipp's own decoding loops make: the phone's ([Device]) or, for
 * AC-3 and E-AC-3, Klipp's own ([Ac3Decoder]). [audio] picks.
 */
abstract class MediaDecoder {
    abstract val name: String
    abstract fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int)
    abstract fun start()
    abstract fun flush()
    abstract fun stop()
    abstract fun release()
    abstract fun dequeueInputBuffer(timeoutUs: Long): Int
    abstract fun getInputBuffer(index: Int): ByteBuffer?
    abstract fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int)
    abstract fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int
    abstract val outputFormat: MediaFormat
    abstract fun getOutputBuffer(index: Int): ByteBuffer?
    abstract fun releaseOutputBuffer(index: Int, render: Boolean)

    /** The phone's decoder. */
    class Device(val codec: MediaCodec) : MediaDecoder() {
        override val name: String get() = codec.name
        override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) = codec.configure(format, surface, crypto, flags)
        override fun start() = codec.start()
        override fun flush() = codec.flush()
        override fun stop() = codec.stop()
        override fun release() = codec.release()
        override fun dequeueInputBuffer(timeoutUs: Long) = codec.dequeueInputBuffer(timeoutUs)
        override fun getInputBuffer(index: Int): ByteBuffer? = codec.getInputBuffer(index)
        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) =
            codec.queueInputBuffer(index, offset, size, presentationTimeUs, flags)
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = codec.dequeueOutputBuffer(info, timeoutUs)
        override val outputFormat: MediaFormat get() = codec.outputFormat
        override fun getOutputBuffer(index: Int): ByteBuffer? = codec.getOutputBuffer(index)
        override fun releaseOutputBuffer(index: Int, render: Boolean) = codec.releaseOutputBuffer(index, render)
    }

    companion object {
        /** A decoder for sound of type [mime]: Klipp's own for AC-3 and E-AC-3 (when its library is there), else the phone's. */
        fun audio(mime: String): MediaDecoder = (if (Ac3Decoder.handles(mime)) Ac3Decoder.open(mime) else null) ?: Device(MediaCodec.createDecoderByType(mime))
    }
}

/** libklipp_prores.so's AC-3 / E-AC-3 decoder (tools/ffmpeg/ac3_core.h). A handle is used from one thread at a time. */
object Ac3Native {
    val available: Boolean get() = ProResNative.available

    /** [eac3]: FFmpeg's E-AC-3 decoder (reads AC-3 frames too), else its AC-3 decoder. */
    @JvmStatic external fun open(eac3: Boolean): Long
    /**
     * [size] bytes of the direct buffer [input] (one packet: whole frames; 0 = the end) into the direct buffer [out] as
     * interleaved float; [info] gets sample rate, channels and Android's channel mask (0 = not known). The frames written.
     */
    @JvmStatic external fun decode(h: Long, input: ByteBuffer?, size: Int, out: ByteBuffer, info: IntArray): Int
    @JvmStatic external fun flush(h: Long)
    @JvmStatic external fun close(h: Long)
}

/**
 * Klipp's own decoder for AC-3 and E-AC-3 sound, with MediaCodec's behaviour as far as the loops use it: one input
 * buffer, decoded when queued; the output as 16-bit PCM, or float when the format asked for it
 * ([MediaFormat.KEY_PCM_ENCODING]); every channel the stream has, in Android's order with its channel mask.
 *
 * The phone's AC-3 decoder (the only one there is) can't be used for editing: it levels the sound for the phone's own
 * speaker. Measured on the OnePlus: a tone 40 dB below full scale came out 22 dB louder, one 10 dB below it 10 dB louder
 * and clipped – the gain depends on the level and on the stream's dialogue level, so it can't be undone. Asked for two
 * channels, it folded and spatialized a 5.1 itself (a right channel's tone louder on the left). A 5.1 film's sound in
 * the export was 20 dB too loud and clipped. FFmpeg's decoders give the samples as they were coded: no dynamic range
 * compression, the dialogue level not applied – what the file holds.
 */
class Ac3Decoder private constructor(private var handle: Long) : MediaDecoder() {
    override val name = "klipp.ac3.decoder"

    private val input: ByteBuffer = ByteBuffer.allocateDirect(INPUT_BYTES).order(ByteOrder.nativeOrder())
    private val decoded: ByteBuffer = ByteBuffer.allocateDirect(OUTPUT_FLOATS * 4).order(ByteOrder.nativeOrder())
    private val info = IntArray(3)
    private var float = false
    private var configured: MediaFormat = MediaFormat()
    private var reported: MediaFormat? = null
    private var current: MediaFormat? = null
    private var inputHeld = false
    private var ended = false

    private class Out(val data: ByteBuffer, val timeUs: Long, var flags: Int, val format: MediaFormat?)
    private val queue = ArrayDeque<Out>()
    private val held = HashMap<Int, Out>()
    private var nextIndex = 0
    private var lastEndUs = 0L

    override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        float = format.containsKey(MediaFormat.KEY_PCM_ENCODING) && format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
        configured = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_RAW)
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) setInteger(MediaFormat.KEY_SAMPLE_RATE, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            setInteger(MediaFormat.KEY_PCM_ENCODING, encoding())
        }
    }

    private fun encoding() = if (float) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT

    override fun start() {}

    override fun flush() {
        check(handle != 0L) { "released" }
        Ac3Native.flush(handle)
        queue.clear(); held.clear(); inputHeld = false; ended = false
    }

    override fun stop() { if (handle != 0L) flush() }

    override fun release() {
        val h = handle
        handle = 0L
        if (h != 0L) Ac3Native.close(h)
        queue.clear(); held.clear()
    }

    /** One input buffer, free again once its sound has been taken (a decoder holds back input while its output waits). */
    override fun dequeueInputBuffer(timeoutUs: Long): Int =
        if (handle == 0L || inputHeld || ended || queue.isNotEmpty()) MediaCodec.INFO_TRY_AGAIN_LATER else { inputHeld = true; 0 }

    override fun getInputBuffer(index: Int): ByteBuffer? {
        if (index != 0 || handle == 0L) return null
        input.clear()
        return input
    }

    override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        check(handle != 0L) { "released" }
        require(index == 0 && size in 0..INPUT_BYTES - offset) { "input buffer $index, $size bytes at $offset" }
        inputHeld = false
        if (size > 0) {
            val src = if (offset == 0) input else input.duplicate().also { it.position(offset); it.limit(offset + size) }.slice()
            add(decode(src, size), presentationTimeUs)
        }
        if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
            ended = true
            val frames = decode(null, 0)
            if (frames > 0) add(frames, lastEndUs)
            val last = queue.lastOrNull()
            if (last != null && frames > 0) last.flags = last.flags or MediaCodec.BUFFER_FLAG_END_OF_STREAM
            else queue.addLast(Out(ByteBuffer.allocateDirect(0), lastEndUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM, null))
        }
    }

    private fun decode(src: ByteBuffer?, size: Int): Int = try {
        Ac3Native.decode(handle, src, size, decoded, info)
    } catch (e: java.io.IOException) {
        throw IllegalStateException(e.message, e)
    }

    /** [frames] decoded frames, from [timeUs], into the output queue. */
    private fun add(frames: Int, timeUs: Long) {
        if (frames <= 0) return
        val (rate, channels, mask) = Triple(info[0], info[1], info[2])
        val fmt = current?.takeIf { it.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate && it.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels &&
            (if (it.containsKey(MediaFormat.KEY_CHANNEL_MASK)) it.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0) == mask }
            ?: MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, rate, channels).apply {
                if (mask != 0) setInteger(MediaFormat.KEY_CHANNEL_MASK, mask)
                setInteger(MediaFormat.KEY_PCM_ENCODING, encoding())
            }.also { current = it }
        val n = frames * channels
        val f = decoded.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val out: ByteBuffer
        if (float) {
            out = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            f.limit(n); out.asFloatBuffer().put(f)
        } else {
            out = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.nativeOrder())
            val s = out.asShortBuffer()
            for (k in 0 until n) s.put(k, toShort(f.get(k)))
        }
        queue.addLast(Out(out, timeUs, 0, fmt))
        lastEndUs = timeUs + frames * 1_000_000L / rate.coerceAtLeast(1)
    }

    override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        val head = queue.firstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        if (head.format != null && head.format !== reported) { reported = head.format; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
        queue.removeFirst()
        val i = nextIndex
        nextIndex = (nextIndex + 1) and 0x3FFFFFFF
        held[i] = head
        info.set(0, head.data.capacity(), head.timeUs, head.flags)
        return i
    }

    override val outputFormat: MediaFormat get() = reported ?: configured

    override fun getOutputBuffer(index: Int): ByteBuffer? = held[index]?.data?.duplicate()?.order(ByteOrder.nativeOrder())?.also { it.clear() }

    override fun releaseOutputBuffer(index: Int, render: Boolean) { held.remove(index) }

    companion object {
        /** One packet's bytes: an E-AC-3 sample holds up to six frames of up to 4 KB, each with its dependent frames. */
        const val INPUT_BYTES = 1 shl 18
        /** Room for the sound of one packet: six 1536-sample frames of 8 channels, many times over. */
        const val OUTPUT_FLOATS = 1 shl 20

        private val MIMES = setOf("audio/ac3", "audio/eac3", "audio/eac3-joc")

        fun handles(mime: String) = mime in MIMES

        /** Null when the library isn't there (a build without tools/ffmpeg/build.sh, an older library): the phone's then. */
        fun open(mime: String): MediaDecoder? {
            if (!Ac3Native.available) return null
            val h = try { Ac3Native.open(mime != "audio/ac3") } catch (_: java.io.IOException) { return null } catch (_: UnsatisfiedLinkError) { return null }
            return if (h == 0L) null else Ac3Decoder(h)
        }

        /** A float sample as 16-bit PCM: rounded, clamped at full scale. */
        internal fun toShort(v: Float): Short {
            val s = Math.round(v * 32768f)
            return s.coerceIn(-32768, 32767).toShort()
        }
    }
}
