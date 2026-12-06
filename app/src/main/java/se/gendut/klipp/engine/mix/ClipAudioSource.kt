package se.gendut.klipp.engine.mix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.inspector.MediaExtractorCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * F68 step 4: a logical clip's sound for the continuous core – the file the player plays for it, as the player plays it.
 *
 * What it plays comes from the same resolver as the old path (AudioChannels.played: the original, its time-placed
 * stand-in, a reversed or rendered file, the ProRes intermediate, and the channel picks) – resolved by the planner and
 * frozen into the plan, not here. From there, in order, as the old path did per piece:
 *   decode (the player's extractor, every channel) → from the first sample at or after the clip's source time, then by
 *   sample count (what the player does with every file it plays: a file whose timing is off plays from its stand-in,
 *   which is already placed by time) → the channel picks → speed as varispeed (pitch not kept, Sonic, as the player's
 *   speed) together with the resampling to the timeline's rate → mono to both sides → exactly the voice's frames: silence
 *   where the material ends.
 * Deliberate differences: float throughout (the player made it 16-bit first), and one Sonic for speed and rate (the old
 * path ran one for speed at the file's rate and another to the mix rate, after the effects).
 */

/** Decoded audio of one file, in order: interleaved float blocks at the file's rate, all its channels. */
internal interface PcmDecoder : AutoCloseable {
    /** Starts at the sync point at or before [us]. */
    fun seek(us: Long)
    /** The next block (its first frame's time in µs, rate, channels, samples), or null at the end. */
    fun next(): Block?
    class Block(val timeUs: Long, val rate: Int, val channels: Int, val samples: FloatArray)
}

/**
 * One clip's voice from its played file: [srcStartUs] is the source time at voice frame 0 (where the clip's audible
 * part – handles included – starts in the file), [speed] the clip's speed (> 0: a reversed clip plays its reversed file
 * forwards), [picks] the channels to play (empty: the stream as it is, at most 2 channels), [frames] the voice's length at
 * [format]'s rate. Read in order only.
 */
internal class ClipAudioSource(
    private val decoder: PcmDecoder,
    private val srcStartUs: Long,
    speed: Double,
    private val picks: List<Int>,
    private val format: TrackFormat,
    private val frames: Long,
) : PcmSource {
    // (the player applies a speed only when it differs by more than 0.1 %: the same here)
    private val speed = if (kotlin.math.abs(speed - 1.0) > 0.001) speed else 1.0
    private var next = 0L
    private var ended = false
    private var started = false
    private var sonic: SonicAudioProcessor? = null
    private var inRate = 0
    private var inChannels = 0
    private var outChannels = 0
    /** Frames ready for the voice, at the timeline's rate, picked and mixed (outChannels each). */
    private var fifo = FloatArray(0)
    private var fifoFrames = 0
    private var sonicIn: ByteBuffer = ByteBuffer.allocateDirect(0)

    init {
        require(speed > 0) { "speed" }
        require(srcStartUs >= 0) { "source start" }
        require(frames > 0) { "length" }
        require(picks.size <= 2) { "at most two channels are picked" }
        decoder.seek(srcStartUs)
    }

    override val randomAccess: Boolean get() = false

    override fun read(at: Long, frames: Int, dest: FloatArray) {
        require(at == next) { "a decoded source is read in order" }
        require(at + frames <= this.frames) { "past the voice's end" }
        val ch = format.channels
        var done = 0
        while (done < frames) {
            if (fifoFrames == 0 && !fill()) break
            val n = minOf(frames - done, fifoFrames)
            for (f in 0 until n) {
                val src = f * outChannels
                val dst = (done + f) * ch
                if (outChannels == 1) for (c in 0 until ch) dest[dst + c] = fifo[src]
                else for (c in 0 until ch) dest[dst + c] = fifo[src + minOf(c, outChannels - 1)]
            }
            System.arraycopy(fifo, n * outChannels, fifo, 0, (fifoFrames - n) * outChannels)
            fifoFrames -= n
            done += n
        }
        // (the material ended: silence, as the old path padded to the piece's length)
        java.util.Arrays.fill(dest, done * ch, frames * ch, 0f)
        next += frames
    }

    /** More frames into the fifo; false when there are none (the file ended). */
    private fun fill(): Boolean {
        while (fifoFrames == 0) {
            if (ended) return false
            val b = decoder.next()
            if (b == null) {
                ended = true
                sonic?.let { s -> s.queueEndOfStream(); drain(s) }
                return fifoFrames > 0
            }
            if (!started) {
                started = true
                setUp(b.rate, b.channels)
            }
            check(b.rate == inRate && b.channels == inChannels) { "the file's format changed mid-stream" }
            // from the first frame at or after the source start; after that every frame, by count
            var k0 = 0
            if (!pastStart) {
                val skip = Math.ceil((srcStartUs - b.timeUs) * b.rate / 1e6 - 1e-9).toLong()
                val blockFrames = b.samples.size / b.channels
                if (skip >= blockFrames) continue
                k0 = skip.coerceAtLeast(0).toInt()
                pastStart = true
            }
            val picked = pick(b.samples, k0, b.samples.size / b.channels)
            val s = sonic
            if (s == null) append(picked, picked.size / outChannels)
            else {
                if (sonicIn.capacity() < picked.size * 4) sonicIn = ByteBuffer.allocateDirect(picked.size * 4).order(ByteOrder.nativeOrder())
                sonicIn.clear()
                sonicIn.asFloatBuffer().put(picked)
                sonicIn.limit(picked.size * 4)
                while (sonicIn.hasRemaining()) {
                    s.queueInput(sonicIn)
                    drain(s)
                }
            }
        }
        return true
    }

    private var pastStart = false

    private fun setUp(rate: Int, channels: Int) {
        inRate = rate
        inChannels = channels
        outChannels = if (picks.isEmpty()) minOf(channels, 2) else picks.size
        if (speed == 1.0 && rate == format.sampleRate) return
        sonic = SonicAudioProcessor().apply {
            setSpeed(speed.toFloat())
            setPitch(speed.toFloat())
            setOutputSampleRateHz(format.sampleRate)
            configure(AudioProcessor.AudioFormat(rate, outChannels, C.ENCODING_PCM_FLOAT))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
    }

    /** Frames [from, until) of an interleaved block, picked: outChannels each. */
    private fun pick(s: FloatArray, from: Int, until: Int): FloatArray {
        val n = until - from
        val out = FloatArray(n * outChannels)
        for (f in 0 until n) {
            val base = (from + f) * inChannels
            for (o in 0 until outChannels) {
                // (a channel past the input's last reads the last, as AudioChannels.matrix)
                val c = if (picks.isEmpty()) o else picks[o].coerceIn(0, inChannels - 1)
                out[f * outChannels + o] = s[base + c]
            }
        }
        return out
    }

    private fun drain(s: SonicAudioProcessor) {
        val out = s.output.order(ByteOrder.nativeOrder())
        val n = out.remaining() / 4
        if (n == 0) return
        val tmp = FloatArray(n)
        out.asFloatBuffer().get(tmp)
        out.position(out.limit())
        append(tmp, n / outChannels)
    }

    private fun append(samples: FloatArray, n: Int) {
        val need = (fifoFrames + n) * outChannels
        if (fifo.size < need) fifo = fifo.copyOf(maxOf(need, fifo.size * 2))
        System.arraycopy(samples, 0, fifo, fifoFrames * outChannels, n * outChannels)
        fifoFrames += n
    }

    override fun close() {
        sonic?.reset()
        decoder.close()
    }
}

/**
 * The device's decoder on the player's extractor (Media3's, as playback reads the file), the file's first audio track
 * (stream 0 of an original; a stand-in, a reversed or rendered file and the ProRes intermediate have one), every channel
 * kept, float out (8, 16, 24 and 32-bit integer PCM scaled, never clamped). The output encoding is what the codec gives:
 * for uncompressed audio KEY_PCM_ENCODING describes the INPUT, so it is read, never asked for.
 *
 * An encoder's priming (the edit list's delay, KEY_ENCODER_DELAY – 1024 frames for AAC from ffmpeg and cameras) is taken
 * off the blocks' times here, not by the codec: a codec told the delay drops that many frames from whatever it decodes
 * first – right at the file's start, but a real 23 ms of sound when decoding starts inside the file (measured on the
 * phone: a clip from 0.25 s came 785 frames late). And decoding starts 100 ms before the asked time, so a codec's first,
 * unprimed frame (AAC's overlap) falls before the clip and is dropped with it.
 */
internal class MediaPcmDecoder(context: Context, uri: Uri) : PcmDecoder {
    private val ex = MediaExtractorCompat(androidx.media3.extractor.DefaultExtractorsFactory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var rate: Int
    private var channels: Int
    private var encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
    /** The encoder's priming, as time: subtracted from every block's time. */
    private val delayUs: Long

    init {
        ex.setDataSource(uri, 0)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: run { ex.release(); throw java.io.IOException("no audio in $uri") }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        // (every channel: the picks may name any of them)
        fmt.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, maxOf(channels, 2))
        // (uncompressed: the bytes pass through in the file's own encoding)
        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
        // (the priming is taken off the times here; the codec mustn't drop frames itself)
        val delay = if (fmt.containsKey(MediaFormat.KEY_ENCODER_DELAY)) fmt.getInteger(MediaFormat.KEY_ENCODER_DELAY) else 0
        delayUs = delay * 1_000_000L / rate
        fmt.removeKey(MediaFormat.KEY_ENCODER_DELAY)
        fmt.removeKey(MediaFormat.KEY_ENCODER_PADDING)
        codec = try { MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!) } catch (e: Throwable) { ex.release(); throw e }
        try {
            codec.configure(fmt, null, null, 0)
            codec.start()
        } catch (e: Throwable) {
            codec.release(); ex.release(); throw e
        }
    }

    override fun seek(us: Long) {
        ex.seekTo((us + delayUs - 100_000).coerceAtLeast(0), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
    }

    override fun next(): PcmDecoder.Block? {
        while (!outputDone) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(5_000)
                if (i >= 0) {
                    val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 5_000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else if (o >= 0) {
                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                var block: PcmDecoder.Block? = null
                if (info.size > 0) {
                    val b = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    b.position(info.offset); b.limit(info.offset + info.size)
                    block = PcmDecoder.Block(info.presentationTimeUs - delayUs, rate, channels, samples(b, info.size))
                }
                codec.releaseOutputBuffer(o, false)
                if (block != null) return block
            }
        }
        return null
    }

    /** [size] bytes of [b] (from its position) in [encoding] as float samples. */
    private fun samples(b: ByteBuffer, size: Int): FloatArray = when (encoding) {
        android.media.AudioFormat.ENCODING_PCM_FLOAT -> FloatArray(size / 4).also { b.asFloatBuffer().get(it) }
        android.media.AudioFormat.ENCODING_PCM_16BIT -> FloatArray(size / 2).also { val sh = b.asShortBuffer(); for (k in it.indices) it[k] = sh.get(k) / 32768f }
        android.media.AudioFormat.ENCODING_PCM_8BIT -> FloatArray(size).also { for (k in it.indices) it[k] = ((b.get(b.position() + k).toInt() and 0xff) - 128) / 128f }
        android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> FloatArray(size / 3).also {
            val p = b.position()
            for (k in it.indices) {
                val v = (b.get(p + 3 * k).toInt() and 0xff) or ((b.get(p + 3 * k + 1).toInt() and 0xff) shl 8) or (b.get(p + 3 * k + 2).toInt() shl 16)
                it[k] = v / 8_388_608f
            }
        }
        android.media.AudioFormat.ENCODING_PCM_32BIT -> FloatArray(size / 4).also { val ib = b.asIntBuffer(); for (k in it.indices) it[k] = ib.get(k) / 2_147_483_648f }
        else -> throw java.io.IOException("PCM encoding $encoding isn't supported")
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        ex.release()
    }
}
