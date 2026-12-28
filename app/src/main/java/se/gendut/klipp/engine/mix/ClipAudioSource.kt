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
 *   speed; within 0.1 % of 1 [NearSpeed]) together with the resampling to the timeline's rate → mono to both sides → exactly the voice's frames: silence
 *   where the material ends.
 * Deliberate differences: float throughout (the player made it 16-bit first), and one Sonic for speed and rate (the old
 * path ran one for speed at the file's rate and another to the mix rate, after the effects) – not the same sound: see
 * the design's list of signal changes.
 *
 * Decoding checks for cancellation between its calls and gives up on a decoder that stops making progress
 * ([DecodeGuard]); every resource made is released on every failure path and on close. A single call blocked inside the
 * extractor or the codec (a file provider that doesn't answer) can't be interrupted from here: it is noticed when it
 * returns, not before.
 */

/** Decoded audio of one file, in order: interleaved float blocks at the file's rate, all its channels. */
internal interface PcmDecoder : AutoCloseable {
    /** Starts at the sync point at or before [us]. */
    fun seek(us: Long)
    /** The next block (its first frame's time in µs, rate, channels, samples), or null at the end. */
    fun next(): Block?
    /** [mask]: the decoder's channel mask for [channels] (Android's AudioFormat bits; 0 = not said). */
    class Block(val timeUs: Long, val rate: Int, val channels: Int, val samples: FloatArray, val mask: Int = 0)
}

/**
 * How decoding is kept from hanging: [checkCancelled] is called at every step (a cancelled export or a replaced
 * preview session stops within one step), and a decoder that neither takes input nor gives sound for [stallNs] – only
 * format changes, empty buffers or nothing – or gives blocks that never get anywhere is given up on with an error.
 * [nanoTime] is the clock (replaceable in tests).
 */
internal class DecodeGuard(
    /**
     * Cancelled? Throws. By default the mix session rendering on this thread ([MixCancel]): the preview's sources are
     * made without one, and a decoder waiting inside them went on through a seek or a project switch until its own
     * stall limit (F101) – the session's check only came between blocks.
     */
    val checkCancelled: () -> Unit = MixCancel::check,
    val stallNs: Long = 10_000_000_000L,
    val nanoTime: () -> Long = System::nanoTime,
) {
    private var lastProgress = Long.MIN_VALUE

    /** Something moved (input taken, output given). */
    fun progressed() { lastProgress = nanoTime() }

    /** One step of waiting: cancelled, or stalled for too long, throws. */
    fun step() {
        checkCancelled()
        val now = nanoTime()
        if (lastProgress == Long.MIN_VALUE) lastProgress = now
        if (now - lastProgress > stallNs) throw java.io.IOException("the audio decoder stopped making progress")
    }
}

/**
 * One clip's voice from its played file: [srcStartUs] is the source time at voice frame 0 (where the clip's audible
 * part – handles included – starts in the file), [speed] the clip's speed (> 0: a reversed clip plays its reversed file
 * forwards), [picks] the channels to play (empty: the whole stream – more than two folded down to stereo, [se.gendut.klipp.engine.Downmix]), [frames] the voice's length at
 * [format]'s rate. Read in order only. It owns [decoder]: closed with it, and if it can't be made.
 */
internal class ClipAudioSource(
    private val decoder: PcmDecoder,
    private val srcStartUs: Long,
    speed: Double,
    private val picks: List<Int>,
    private val format: TrackFormat,
    private val frames: Long,
    private val guard: DecodeGuard = DecodeGuard(),
    /** Speed and rate in one: [sonicResampler] (replaceable in tests). */
    private val resampler: (speed: Float, outRate: Int) -> AudioProcessor = ::sonicResampler,
    /**
     * The stream's layout as known for the pick ([AudioChannels.Pick.layout]): the user's choice wins over the decoder's
     * own mask, which wins over the file's and the assumed order – more than two channels are folded down by it (F15).
     */
    private val layout: se.gendut.klipp.engine.ChannelLayout? = null,
) : PcmSource {
    // (the clip's own speed however near 1 – the picture's too, CompositionBuilder.itemSpeed; 1 only when it is 1 as a float)
    private val speed = if (speed.toFloat() == 1f) 1.0 else speed
    /** The speed when it is within 0.1 % of 1 (Sonic then only changes the rate). */
    private var near: NearSpeed? = null
    private var next = 0L
    private var ended = false
    private var started = false
    private var pastStart = false
    private var sonic: AudioProcessor? = null
    private var inRate = 0
    private var inChannels = 0
    private var inLayout: se.gendut.klipp.engine.ChannelLayout? = null
    private var outChannels = 0
    /** Frames ready for the voice, at the timeline's rate, picked and mixed (outChannels each). */
    private var fifo = FloatArray(0)
    private var fifoFrames = 0
    private var sonicIn: ByteBuffer = ByteBuffer.allocateDirect(0)
    /** Blocks in a row that gave nothing and didn't move on in time (a decoder going round in circles). */
    private var idle = 0
    private var lastBlockUs = Long.MIN_VALUE
    private var closed = false

    init {
        try {
            require(speed > 0) { "speed" }
            require(srcStartUs >= 0) { "source start" }
            require(frames > 0) { "length" }
            decoder.seek(srcStartUs)
        } catch (e: Throwable) {
            runCatching { decoder.close() }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    override fun read(at: Long, frames: Int, dest: FloatArray) {
        check(!closed) { "source closed" }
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
            guard.checkCancelled()
            if (ended) return false
            val b = decoder.next()
            if (b == null) {
                ended = true
                sonic?.let { s -> s.queueEndOfStream(); drain(s) }
                near?.let { put(it.next(FloatArray(0), end = true)) }
                return fifoFrames > 0
            }
            if (!started) {
                started = true
                setUp(b.rate, b.channels)
                // (the whole stream folded: by the user's layout, else the decoder's mask, else the file's or the usual)
                if (inChannels > 2) inLayout = se.gendut.klipp.engine.ChannelLayouts.resolve(inChannels, b.mask, layout)
            }
            check(b.rate == inRate && b.channels == inChannels) { "the file's format changed mid-stream" }
            val blockFrames = b.samples.size / b.channels
            // (blocks that give nothing – empty, or before the start – must at least move on in time)
            if (blockFrames == 0 || b.timeUs <= lastBlockUs) {
                if (++idle > MAX_IDLE_BLOCKS) throw java.io.IOException("the audio decoder gives blocks that get nowhere")
            } else idle = 0
            lastBlockUs = maxOf(lastBlockUs, b.timeUs)
            if (blockFrames == 0) continue
            // from the first frame at or after the source start; after that every frame, by count
            var k0 = 0
            if (!pastStart) {
                val skip = Math.ceil((srcStartUs - b.timeUs) * b.rate / 1e6 - 1e-9).toLong()
                if (skip >= blockFrames) continue
                k0 = skip.coerceAtLeast(0).toInt()
                pastStart = true
            }
            val picked = pick(b.samples, k0, blockFrames)
            val s = sonic
            if (s == null) append(picked)
            else {
                if (sonicIn.capacity() < picked.size * 4) sonicIn = ByteBuffer.allocateDirect(picked.size * 4).order(ByteOrder.nativeOrder())
                sonicIn.clear()
                sonicIn.asFloatBuffer().put(picked)
                sonicIn.limit(picked.size * 4)
                while (sonicIn.hasRemaining()) {
                    guard.checkCancelled()
                    s.queueInput(sonicIn)
                    drain(s)
                }
            }
        }
        return true
    }

    private fun setUp(rate: Int, channels: Int) {
        inRate = rate
        inChannels = channels
        outChannels = if (picks.isEmpty()) minOf(channels, 2) else minOf(picks.size, 2)
        val hair = speed != 1.0 && speed in 0.999..1.001
        if (hair) near = NearSpeed(speed, outChannels)
        val rest = if (hair) 1.0 else speed
        if (rest == 1.0 && rate == format.sampleRate) return
        val s = resampler(rest.toFloat(), format.sampleRate)
        try {
            s.configure(AudioProcessor.AudioFormat(rate, outChannels, C.ENCODING_PCM_FLOAT))
            s.flush(AudioProcessor.StreamMetadata.DEFAULT)
        } catch (e: Throwable) {
            runCatching { s.reset() }.onFailure { e.addSuppressed(it) }
            throw e
        }
        sonic = s
    }

    /** Frames [from, until) of an interleaved block, picked: outChannels each. */
    private fun pick(s: FloatArray, from: Int, until: Int): FloatArray {
        val n = until - from
        // the whole stream of more than two channels: folded down to stereo (a film's 5.1 – its dialogue is in the centre)
        if (picks.isEmpty() && inChannels > 2) return se.gendut.klipp.engine.Downmix.toStereo(s, inLayout ?: se.gendut.klipp.engine.ChannelLayouts.assumed(inChannels), from, n)
        // more than two picks: those channels – a stream of several inside a wider track – folded down the same way (F04)
        if (picks.size > 2) {
            val k = picks.size
            val sub = FloatArray(n * k)
            for (f in 0 until n) for (j in 0 until k) sub[f * k + j] = s[(from + f) * inChannels + picks[j].coerceIn(0, inChannels - 1)]
            return se.gendut.klipp.engine.Downmix.toStereo(sub, layout?.takeIf { it.count == k } ?: se.gendut.klipp.engine.ChannelLayouts.assumed(k), 0, n)
        }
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

    private fun drain(s: AudioProcessor) {
        val out = s.output.order(ByteOrder.nativeOrder())
        val n = out.remaining() / 4
        if (n == 0) return
        val tmp = FloatArray(n)
        out.asFloatBuffer().get(tmp)
        out.position(out.limit())
        append(tmp)
    }

    /** Frames at the timeline's rate, through a speed near 1, into the fifo. */
    private fun append(samples: FloatArray) = put(near?.next(samples) ?: samples)

    private fun put(samples: FloatArray) {
        val n = samples.size / outChannels
        val need = (fifoFrames + n) * outChannels
        if (fifo.size < need) fifo = fifo.copyOf(maxOf(need, fifo.size * 2))
        System.arraycopy(samples, 0, fifo, fifoFrames * outChannels, n * outChannels)
        fifoFrames += n
    }

    override fun close() {
        if (closed) return
        closed = true
        closeAll(listOf({ sonic?.reset() }, { decoder.close() }))
    }

    companion object {
        /** Blocks in a row that give nothing and don't move on in time before a decoder is given up on. */
        const val MAX_IDLE_BLOCKS = 1000
    }
}

/**
 * Varispeed for a speed a hair off 1: output frame n is the input at n × [speed], between frames by a cubic through the
 * four around it. Not Sonic: its processor counts speeds very near 1 as 1, and it rounds the ratio to whole hertz.
 * The place is counted from the start, so nothing adds up however long the clip and however the input is split.
 */
internal class NearSpeed(private val speed: Double, private val channels: Int) {
    /** Input frames still needed, the first of them being input frame [first]. */
    private var kept = FloatArray(0)
    private var first = 0L
    private var out = 0L

    /** What [samples] (the next input, interleaved) makes possible to give; [end]: no more comes, the rest is given. */
    fun next(samples: FloatArray, end: Boolean = false): FloatArray {
        val x = kept + samples
        val until = first + x.size / channels
        // (the cubic reads two frames on; at the end the last frame stands in for those that never come)
        val limit = if (end) until else until - 2
        var n = 0
        while (at(out + n) < limit) n++
        val y = FloatArray(n * channels)
        for (k in 0 until n) {
            val i = at(out + k)
            val f = ((out + k) * speed - i).toFloat()
            for (c in 0 until channels) {
                fun s(frame: Long) = x[(frame.coerceIn(0L, until - 1) - first).toInt() * channels + c]
                val a = s(i - 1); val b = s(i); val d = s(i + 1); val e = s(i + 2)
                y[k * channels + c] = b + 0.5f * f * (d - a + f * (2 * a - 5 * b + 4 * d - e + f * (3 * (b - d) + e - a)))
            }
        }
        out += n
        val from = (at(out) - 1).coerceIn(first, until)
        kept = x.copyOfRange((from - first).toInt() * channels, x.size)
        first = from
        return y
    }

    private fun at(n: Long): Long = Math.floor(n * speed).toLong()
}

/** Varispeed (pitch follows speed, as the player's speed) and the output rate, in one Sonic. */
internal fun sonicResampler(speed: Float, outRate: Int): AudioProcessor = SonicAudioProcessor().apply {
    setSpeed(speed)
    setPitch(speed)
    setOutputSampleRateHz(outRate)
}

/** Runs every [steps] even when some throw; the first failure is thrown, the others suppressed in it. */
internal fun closeAll(steps: List<() -> Unit>) {
    var failure: Throwable? = null
    for (s in steps) try { s() } catch (e: Throwable) { failure?.addSuppressed(e) ?: run { failure = e } }
    failure?.let { throw it }
}

/** The extractor's calls a decoder makes (the real one: [Media3Extractor]). */
internal interface AudioExtractor : AutoCloseable {
    val trackCount: Int
    fun format(track: Int): MediaFormat
    fun select(track: Int)
    fun seekTo(us: Long)
    /** A sample into [buf]; -1 at the end. */
    fun readSample(buf: ByteBuffer): Int
    val sampleTime: Long
    fun advance()
}

/** The codec's calls a decoder makes (the real one: [DeviceCodec]). */
internal interface AudioCodec {
    fun configure(format: MediaFormat)
    fun start()
    fun dequeueInput(timeoutUs: Long): Int
    fun inputBuffer(i: Int): ByteBuffer
    fun queueInput(i: Int, size: Int, timeUs: Long, end: Boolean)
    /** An output buffer index, [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED], or another negative INFO_ value. */
    fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long): Int
    val outputFormat: MediaFormat
    fun outputBuffer(i: Int): ByteBuffer
    fun releaseOutput(i: Int)
    fun stop()
    fun release()
}

/** The player's extractor (Media3's, as playback reads the file). */
internal class Media3Extractor(context: Context, uri: Uri) : AudioExtractor {
    private val ex = MediaExtractorCompat(se.gendut.klipp.engine.PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))

    init {
        try { ex.setDataSource(uri, 0) } catch (e: Throwable) { runCatching { ex.release() }.onFailure { e.addSuppressed(it) }; throw e }
    }

    override val trackCount get() = ex.trackCount
    override fun format(track: Int): MediaFormat = ex.getTrackFormat(track)
    override fun select(track: Int) = ex.selectTrack(track)
    override fun seekTo(us: Long) = ex.seekTo(us, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
    override fun readSample(buf: ByteBuffer) = ex.readSampleData(buf, 0)
    override val sampleTime get() = ex.sampleTime
    override fun advance() { ex.advance() }
    override fun close() = ex.release()
}

/** The device's decoder for [mime] (Klipp's own for AC-3 and E-AC-3, see [se.gendut.klipp.engine.Ac3Decoder]). */
internal class DeviceCodec(mime: String) : AudioCodec {
    private val c = se.gendut.klipp.engine.MediaDecoder.audio(mime)
    // (read into a buffer of ours, copied into the decoder's when queued – see CodecInput)
    private val feed = se.gendut.klipp.engine.CodecInput(c)
    override fun configure(format: MediaFormat) = c.configure(format, null, null, 0)
    override fun start() = c.start()
    override fun dequeueInput(timeoutUs: Long) = c.dequeueInputBuffer(timeoutUs)
    override fun inputBuffer(i: Int): ByteBuffer = feed.buffer(i)
    override fun queueInput(i: Int, size: Int, timeUs: Long, end: Boolean) =
        feed.queue(i, size, timeUs, if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
    override fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long) = c.dequeueOutputBuffer(info, timeoutUs)
    override val outputFormat: MediaFormat get() = c.outputFormat
    override fun outputBuffer(i: Int): ByteBuffer = c.getOutputBuffer(i)!!
    override fun releaseOutput(i: Int) = c.releaseOutputBuffer(i, false)
    override fun stop() = c.stop()
    override fun release() = c.release()
}

/**
 * The device's decoder on the player's extractor, the file's first audio track (stream 0 of an original; a stand-in, a
 * reversed or rendered file and the ProRes intermediate have one), every channel kept, float out (8, 16, 24 and 32-bit
 * integer PCM scaled, never clamped). The output encoding is what the codec gives: for uncompressed audio
 * KEY_PCM_ENCODING describes the INPUT, so it is read, never asked for – and for uncompressed input the bytes are read
 * in the input's encoding even when the codec's output format says another ([se.gendut.klipp.engine.PcmSamples.RawPassthrough]:
 * 24-bit WAV on a OnePlus 7 Pro was read as 16-bit, 1.5 times the frames, noise).
 *
 * An encoder's priming (the edit list's delay, KEY_ENCODER_DELAY – 1024 frames for AAC from ffmpeg and cameras) is taken
 * off the blocks' times here, not by the codec: a codec told the delay drops that many frames from whatever it decodes
 * first – right at the file's start, but a real 23 ms of sound when decoding starts inside the file (measured on the
 * phone: a clip from 0.25 s came 785 frames late). And decoding starts 100 ms before the asked time, so a codec's first,
 * unprimed frame (AAC's overlap) falls before the clip and is dropped with it.
 *
 * Made in steps, and whatever of it was made is released if a later step throws; closed in steps that all run.
 */
internal class MediaPcmDecoder(
    openExtractor: () -> AudioExtractor,
    openCodec: (String) -> AudioCodec,
    private val guard: DecodeGuard = DecodeGuard(),
) : PcmDecoder {
    constructor(context: Context, uri: Uri, guard: DecodeGuard = DecodeGuard()) : this({ Media3Extractor(context, uri) }, ::DeviceCodec, guard)

    private val ex: AudioExtractor
    private val codec: AudioCodec
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var rate = 0
    private var channels = 0
    private var mask = 0
    private var encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
    /** The output format's own word on its encoding (for uncompressed input only a hint: [raw]). */
    private var saidEncoding: Int? = null
    /** Uncompressed input: the bytes keep the input's encoding whatever the decoder says ([se.gendut.klipp.engine.PcmSamples.RawPassthrough]). */
    private var raw: se.gendut.klipp.engine.PcmSamples.RawPassthrough? = null
    /** The encoder's priming, as time: subtracted from every block's time. */
    private val delayUs: Long
    private var closed = false

    init {
        val made = ArrayList<() -> Unit>()
        try {
            ex = openExtractor()
            made += { ex.close() }
            val track = (0 until ex.trackCount).firstOrNull { ex.format(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw java.io.IOException("no audio in the file")
            ex.select(track)
            val fmt = ex.format(track)
            rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            mask = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_MASK)) fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0
            // (every channel: the picks may name any of them)
            fmt.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, maxOf(channels, 2))
            // (uncompressed: the bytes pass through in the file's own encoding)
            if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            // (an encoding this can't read – big-endian float … – fails here, not as noise later)
            if (fmt.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) raw = se.gendut.klipp.engine.PcmSamples.RawPassthrough(fmt)
            // (the priming is taken off the times here; the codec mustn't drop frames itself)
            val delay = if (fmt.containsKey(MediaFormat.KEY_ENCODER_DELAY)) fmt.getInteger(MediaFormat.KEY_ENCODER_DELAY) else 0
            delayUs = delay * 1_000_000L / rate
            fmt.removeKey(MediaFormat.KEY_ENCODER_DELAY)
            fmt.removeKey(MediaFormat.KEY_ENCODER_PADDING)
            codec = openCodec(fmt.getString(MediaFormat.KEY_MIME)!!)
            made.add(0) { codec.release() }
            codec.configure(fmt)
            codec.start()
        } catch (e: Throwable) {
            runCatching { closeAll(made) }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    override fun seek(us: Long) {
        check(!closed) { "decoder closed" }
        ex.seekTo((us + delayUs - 100_000).coerceAtLeast(0))
        raw?.reset()
    }

    override fun next(): PcmDecoder.Block? {
        check(!closed) { "decoder closed" }
        guard.progressed()
        while (!outputDone) {
            guard.step()
            if (!inputDone) {
                val i = codec.dequeueInput(5_000)
                if (i >= 0) {
                    val n = ex.readSample(codec.inputBuffer(i))
                    if (n < 0) {
                        codec.queueInput(i, 0, 0, true)
                        inputDone = true
                    } else {
                        val t = ex.sampleTime
                        raw?.queued(t, n)
                        codec.queueInput(i, n, t, false)
                        ex.advance()
                    }
                    guard.progressed()
                }
            }
            val o = codec.dequeueOutput(info, 5_000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                mask = if (f.containsKey(MediaFormat.KEY_CHANNEL_MASK)) f.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0
                if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) { encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING); saidEncoding = encoding }
                // (not progress: a codec that only changes its format, or gives empty buffers, gets nowhere)
            } else if (o >= 0) {
                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                var block: PcmDecoder.Block? = null
                try {
                    if (info.size > 0) {
                        val r = raw
                        // (uncompressed: read as the input is, unless the decoder really converted – see RawPassthrough)
                        val how = r?.encodingOf(info.presentationTimeUs, info.size, channels, saidEncoding)
                        val b = codec.outputBuffer(o).order(how?.order ?: ByteOrder.nativeOrder())
                        b.position(info.offset); b.limit(info.offset + info.size)
                        val s = se.gendut.klipp.engine.PcmSamples.floats(b, info.size, how?.encoding ?: encoding)
                        block = PcmDecoder.Block(info.presentationTimeUs - delayUs, rate, channels, s, mask)
                    }
                } finally {
                    codec.releaseOutput(o)
                }
                if (block != null) { guard.progressed(); return block }
            }
        }
        return null
    }

    override fun close() {
        if (closed) return
        closed = true
        closeAll(listOf({ codec.stop() }, { codec.release() }, { ex.close() }))
    }
}
