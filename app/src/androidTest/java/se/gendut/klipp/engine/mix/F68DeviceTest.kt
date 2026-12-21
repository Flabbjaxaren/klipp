package se.gendut.klipp.engine.mix

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.Transformer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.Engine
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin

/**
 * F68 step 4 on the phone: the continuous core with the REAL native effect chains (libklipp_bridge, through NativeDsp)
 * and the REAL decoder (the player's extractor and the device's codecs, through ClipAudioSource) – what the JVM tests
 * can't reach. The expected audio is never made by the mixer under test: it is the voices' sum worked out in loops,
 * put through one native chain in one call (the adapter alone), or click positions worked out by hand.
 *
 * Runs against the test package (release-signed, its projects untouched; see app/build.gradle.kts testBuildType). Its
 * files go to the app's cache and are removed afterwards. Results are logged under the tag "F68".
 */
@RunWith(AndroidJUnit4::class)
class F68DeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.cacheDir, "f68-device-test")
    private var chainsBefore = 0

    @Before fun setUp() {
        dir.deleteRecursively(); dir.mkdirs()
        assertTrue("the native library is loaded", Engine.nativeLoaded())
        chainsBefore = Engine.nativeFxCount()
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        assertEquals("every native chain made was freed", chainsBefore, Engine.nativeFxCount())
    }

    private fun log(s: String) { Log.i("F68", s) }

    // ---------------------------------------------------------------- fixtures

    /** A voice's audio from an array, opened at voice frame [from]. */
    private class ArraySource(val data: FloatArray, val channels: Int, val from: Long = 0) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) { System.arraycopy(data, ((from + at) * channels).toInt(), dest, 0, frames * channels) }
    }

    /** Deterministic stereo material: noise, a tone that comes and goes, clicks. */
    private fun material(frames: Int, rate: Int, seed: Int): FloatArray {
        var x = 0x2545F491 xor seed
        return FloatArray(frames * 2).also { s ->
            for (f in 0 until frames) {
                x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
                val n = (x.toFloat() / Int.MAX_VALUE) * 0.04f
                val t = f.toDouble() / rate
                val tone = if ((t * 3).toInt() % 2 == 0) (sin(t * 2 * Math.PI * (220 + 50 * seed)) * 0.3).toFloat() else 0f
                val click = if (f % (rate / 4) == 37) 0.8f else 0f
                s[f * 2] = n + tone + click; s[f * 2 + 1] = n * 0.5f + tone * 0.7f - click
            }
        }
    }

    private fun fx(vararg e: Pair<String, Map<String, Double>>) = e.mapIndexed { i, (id, p) -> AfxSnap(i, id, true, p) }
    private val echo = fx("delay" to mapOf("delay" to 0.3, "feedback" to 50.0, "mix" to 50.0))
    private val all = fx(
        "denoise" to mapOf("amount" to 60.0), "speech_enhance" to mapOf("mix" to 100.0), "parametric_eq" to mapOf("master_gain" to 3.0),
        "dynamics_rack" to mapOf("comp_threshold" to -30.0, "comp_ratio" to 4.0, "lim_on" to 1.0), "hard_limiter" to mapOf("max" to -3.0, "boost" to 6.0),
        "pitch_shifter" to mapOf("semitones" to 3.0), "delay" to mapOf("delay" to 0.25, "feedback" to 40.0, "mix" to 50.0),
        "chorus_flanger" to mapOf("speed" to 1.5, "intensity" to 60.0, "mix" to 50.0),
    )

    private fun render(plan: MixPlan, block: (Int) -> Int = { 1024 }, at: Long = 0, live: LiveBus? = null, between: (Long) -> Unit = {}): FloatArray {
        val ch = plan.format.channels
        val out = FloatArray(((plan.totalFrames - at) * ch).toInt())
        MixSession.open(plan, at, live, maxBlockFrames = 1024).use { s ->
            var f = at; var k = 0
            val buf = FloatArray(1024 * ch)
            while (f < plan.totalFrames) {
                between(f)
                val n = minOf(block(k++).coerceIn(1, 1024).toLong(), plan.totalFrames - f).toInt()
                s.render(f, n, buf)
                System.arraycopy(buf, 0, out, ((f - at) * ch).toInt(), n * ch)
                f += n
            }
        }
        return out
    }

    /** [input] (frames of [fmt]) through ONE native chain in one call, latency made up for: the reference. */
    private fun through(effects: List<AfxSnap>, fmt: TrackFormat, input: FloatArray, change: Pair<Int, () -> Unit>? = null, dspOut: ((NativeDsp) -> Unit)? = null): FloatArray {
        val d = NativeDsp.of(effects, fmt)!!
        try {
            dspOut?.invoke(d)
            val ch = fmt.channels
            val lat = d.latency
            val x = input.copyOf(input.size + lat * ch)
            if (change == null) d.process(x, x.size / ch)
            else {
                val p = change.first + lat
                val a = x.copyOfRange(0, p * ch); d.process(a, p)
                change.second()
                val b = x.copyOfRange(p * ch, x.size); d.process(b, b.size / ch)
                System.arraycopy(a, 0, x, 0, a.size); System.arraycopy(b, 0, x, a.size, b.size)
            }
            return x.copyOfRange(lat * ch, lat * ch + input.size)
        } finally { d.close() }
    }

    private fun maxDiff(a: FloatArray, b: FloatArray): Float { require(a.size == b.size); var m = 0f; for (i in a.indices) m = maxOf(m, abs(a[i] - b[i])); return m }

    // ---------------------------------------------------------------- the native chains in the core

    /**
     * The F68 case with the real echo (0.3 s, 50 % feedback) as a TRACK effect: two clips with a gap between them. The
     * mix is bit for bit the track's input sum through one chain – so the echo carries on over the boundary and through
     * the gap – at 44.1 and 48 kHz, in blocks of 1024, 127 and a changing number.
     */
    @Test fun aTrackEchoCarriesOnOverTheBoundaryAndTheGap() {
        for (rate in listOf(44100, 48000)) {
            val fmt = TrackFormat(rate, 2)
            val a = material(rate, rate, 1); val b = material(rate / 2, rate, 2)
            val total = rate * 3L
            val bStart = rate * 2L  // a 0–1 s, gap 1–2 s, b 2–2.5 s
            fun plan() = MixPlan(fmt, total, listOf(TrackPlan(1, listOf(
                PlannedVoice(1, 0, rate.toLong(), { from -> ArraySource(a, 2, from) }),
                PlannedVoice(2, bStart, bStart + rate / 2, { from -> ArraySource(b, 2, from) }),
            ), { NativeDsp.of(echo, fmt)!! }, { 1f })))
            val sum = FloatArray((total * 2).toInt()).also { s -> a.copyInto(s, 0); for (i in b.indices) s[(bStart * 2).toInt() + i] += b[i] }
            val ref = through(echo, fmt, sum)
            for ((name, blk) in listOf<Pair<String, (Int) -> Int>>("1024" to { 1024 }, "127" to { 127 }, "varying" to { k -> listOf(5, 1, 333, 64, 1000, 17)[k % 6] })) {
                val out = render(plan(), block = blk)
                val d = maxDiff(ref, out)
                log("track echo @ $rate, blocks $name: max diff $d")
                assertEquals("track echo @ $rate, blocks $name", 0f, d, 0f)
            }
            // (and it is an echo that carries on: in the gap, where no clip sounds, there is sound 0.3 s after clip a)
            val gap = (rate * 1.05).toInt() until (rate * 1.25).toInt()
            assertTrue("the echo rings into the gap @ $rate", gap.any { abs(ref[it * 2]) > 0.01f })
        }
    }

    /** A clip effect goes on into the clip's dissolve handle: the clip and its handle are one voice, one chain. */
    @Test fun aClipEffectGoesOnIntoItsHandle() {
        val rate = 48000; val fmt = TrackFormat(rate, 2)
        val src = material(rate * 2, rate, 3)
        val gain = { f: Long -> if (f < rate * 1.5) 1f else ((rate * 2 - f).toFloat() / (rate * 0.5f)) }  // the handle fades out
        val plan = MixPlan(fmt, rate * 2L, listOf(TrackPlan(1, listOf(
            PlannedVoice(1, 0, rate * 2L, { from -> ArraySource(src, 2, from) }, gain, { NativeDsp.of(echo, fmt)!! }),
        ), null, { 1f })))
        val input = src.copyOf().also { for (f in 0 until rate * 2) { val g = gain(f.toLong()); it[f * 2] *= g; it[f * 2 + 1] *= g } }
        val d = maxDiff(through(echo, fmt, input), render(plan, block = { 300 }))
        log("clip echo into handle: max diff $d")
        assertEquals(0f, d, 0f)
    }

    /**
     * Every catalog effect at once on the track, an echo on a clip: the result doesn't depend on the block size – from
     * the start, and from a seek's target, where every chain starts afresh – bit for bit, with the real chains (the noise
     * reduction's warm-up included), at 44.1 and 48 kHz.
     */
    @Test fun blockSizesAndSeeksWithTheRealChains() {
        for (rate in listOf(44100, 48000)) {
            val fmt = TrackFormat(rate, 2)
            val a = material(rate, rate, 4); val b = material(rate, rate, 5)
            fun plan() = MixPlan(fmt, rate * 2L, listOf(
                TrackPlan(1, listOf(
                    PlannedVoice(1, 0, rate.toLong(), { from -> ArraySource(a, 2, from) }, dsp = { NativeDsp.of(echo, fmt)!! }),
                    PlannedVoice(2, rate / 2L, rate * 3L / 2, { from -> ArraySource(b, 2, from) }, gain = { f -> 0.5f + (f % 1000) / 2000f }),
                ), { NativeDsp.of(all, fmt)!! }, { f -> if (f < rate) 1f else 0.7f }),
            ))
            val whole = render(plan())
            for ((name, blk) in listOf<Pair<String, (Int) -> Int>>("127" to { 127 }, "varying" to { k -> listOf(5, 1, 333, 64, 1000, 17)[k % 6] })) {
                val d = maxDiff(whole, render(plan(), block = blk))
                log("all effects @ $rate, blocks $name: max diff $d")
                assertEquals("all effects @ $rate, blocks $name", 0f, d, 0f)
            }
            for (at in listOf(1L, rate / 3L, rate.toLong(), rate * 2L - 5)) {
                val tail = render(plan(), at = at, block = { 97 })
                val d = maxDiff(render(plan(), at = at, block = { k -> listOf(5, 1, 333, 64, 1000, 17)[k % 6] }), tail)
                log("seek to $at @ $rate, blocks 97 / varying: max diff $d")
                assertEquals("seek to $at @ $rate", 0f, d, 0f)
            }
            // (blocks of one frame: a shorter piece, the slowest case)
            if (rate == 48000) {
                fun short() = MixPlan(fmt, rate / 4L, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, rate / 4L, { from -> ArraySource(a, 2, from) })), { NativeDsp.of(all, fmt)!! }, { 1f })))
                val d = maxDiff(render(short()), render(short(), block = { 1 }))
                log("all effects, blocks of 1: max diff $d")
                assertEquals(0f, d, 0f)
            }
        }
    }

    /** The latency the chain reports is where its sound comes out: with a limiter and a pitch shift on the track the mix is in time. */
    @Test fun latencyIsMadeUpForWithTheRealChains() {
        for (rate in listOf(44100, 48000)) {
            val fmt = TrackFormat(rate, 2)
            val passing = fx("hard_limiter" to mapOf("max" to 0.0, "boost" to 0.0), "pitch_shifter" to mapOf("semitones" to 0.0))
            val lat = NativeDsp.of(passing, fmt)!!.use { it.latency }
            log("limiter + pitch latency @ $rate: $lat")
            assertEquals("latency @ $rate", (if (rate == 48000) 248 else 229) + 2048, lat)
            val click = FloatArray(rate * 2).also { it[5000 * 2] = 0.5f; it[5000 * 2 + 1] = 0.5f }
            val plan = MixPlan(fmt, rate.toLong(), listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, rate.toLong(), { from -> ArraySource(click, 2, from) })), { NativeDsp.of(passing, fmt)!! }, { 1f })))
            val out = render(plan, block = { 333 })
            val peak = (0 until rate).maxByOrNull { abs(out[it * 2]) }!!
            log("click at 5000 comes out at $peak @ $rate")
            assertEquals("in time @ $rate", 5000, peak)
            // a seek before the click (the chains started afresh at 3000): still in time; a click before the target unheard
            val click2 = click.copyOf().also { it[2000 * 2] = 0.9f; it[2000 * 2 + 1] = 0.9f }
            val plan2 = MixPlan(fmt, rate.toLong(), listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, rate.toLong(), { from -> ArraySource(click2, 2, from) })), { NativeDsp.of(passing, fmt)!! }, { 1f })))
            val tail = render(plan2, at = 3000, block = { 333 })
            val p2 = (0 until rate - 3000).maxByOrNull { abs(tail[it * 2]) }!!
            log("after a seek to 3000: the click at 5000 comes out at ${3000 + p2}, peak ${tail[p2 * 2]} @ $rate")
            assertEquals("in time after a seek @ $rate", 5000, 3000 + p2)
            assertTrue("the click before the target unheard @ $rate", abs(tail[p2 * 2]) < 0.6f)
        }
    }

    /**
     * A live parameter on a real chain: taken between blocks, its replaced value read back from the chain, and the
     * revert gives the chain's own value again – the same audio as one chain changed at that frame by hand.
     */
    @Test fun aLiveParameterOnARealChain() {
        val rate = 48000; val fmt = TrackFormat(rate, 2)
        val src = material(rate * 2, rate, 6)
        val plan = MixPlan(fmt, rate * 2L, listOf(TrackPlan(1, listOf(
            PlannedVoice(1, 0, rate * 2L, { from -> ArraySource(src, 2, from) }, dsp = { NativeDsp.of(echo, fmt)!! }),
        ), null, { 1f })))
        val bus = LiveBus("P")
        val p = 1024 * 30
        val out = render(plan, live = bus) { f -> if (f == p.toLong()) bus.post(LiveChange.Param("P", 1, 0, "feedback", 10f)) }
        var dsp: NativeDsp? = null
        val ref = through(echo, fmt, src, change = p to { assertEquals(50f, dsp!!.setParam(0, "feedback", 10f)) }, dspOut = { dsp = it })
        val d = maxDiff(ref, out)
        log("live feedback 50 → 10 at $p: max diff $d")
        assertEquals(0f, d, 0f)
        val r = NativeDsp.of(echo, fmt)!!
        r.use {
            assertEquals(50f, it.setParam(0, "feedback", 10f)); assertEquals(10f, it.setParam(0, "feedback", 50f))
            assertEquals(null, it.setParam(0, "nothing", 1f)); assertEquals(null, it.setParam(5, "feedback", 1f))
        }
    }

    // ---------------------------------------------------------------- the source path with the device's decoder

    /** A WAV of [bits] 16 or 24 (integer) or 32 (float). */
    private fun writeWav(f: File, rate: Int, ch: Int, frames: Int, bits: Int = 16, fill: (Int, Int) -> Float) {
        val bps = bits / 8
        val data = ByteBuffer.allocate(frames * ch * bps).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) for (c in 0 until ch) {
            val v = fill(i, c).coerceIn(-1f, 1f)
            when (bits) {
                16 -> data.putShort((v * 32767).toInt().toShort())
                24 -> { val x = (v * 8_388_607).toInt(); data.put(x.toByte()); data.put((x shr 8).toByte()); data.put((x shr 16).toByte()) }
                else -> data.putFloat(v)
            }
        }
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + data.capacity()).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16)
            .putShort(if (bits == 32) 3 else 1).putShort(ch.toShort()).putInt(rate).putInt(rate * ch * bps).putShort((ch * bps).toShort()).putShort(bits.toShort())
            .put("data".toByteArray()).putInt(data.capacity())
        RandomAccessFile(f, "rw").use { it.setLength(0); it.write(h.array()); it.write(data.array()) }
    }

    /** An AAC file in MP4 made with the device's encoder, from 16-bit PCM. */
    private fun writeAac(f: File, rate: Int, ch: Int, frames: Int, fill: (Int, Int) -> Float) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
        val mux = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1; var fed = 0; var inDone = false
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                if (!inDone) {
                    val i = enc.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val b = enc.getInputBuffer(i)!!.order(ByteOrder.nativeOrder())
                        val n = minOf(b.capacity() / (2 * ch), frames - fed, 1024)
                        if (n <= 0) { enc.queueInputBuffer(i, 0, 0, fed * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else {
                            for (k in 0 until n) for (c in 0 until ch) b.putShort((fill(fed + k, c).coerceIn(-1f, 1f) * 32767).toInt().toShort())
                            enc.queueInputBuffer(i, 0, n * ch * 2, fed * 1_000_000L / rate, 0); fed += n
                        }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mux.addTrack(enc.outputFormat); mux.start() }
                else if (o >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) mux.writeSampleData(track, enc.getOutputBuffer(o)!!, info)
                    enc.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally { enc.stop(); enc.release(); runCatching { mux.stop() }; mux.release() }
    }

    private fun source(file: File, srcStartUs: Long, speed: Double, picks: List<Int>, fmt: TrackFormat, frames: Long) =
        ClipAudioSource(MediaPcmDecoder(ctx, Uri.fromFile(file)), srcStartUs, speed, picks, fmt, frames)

    private fun readAll(s: PcmSource, frames: Long, ch: Int): FloatArray {
        val out = FloatArray((frames * ch).toInt()); val buf = FloatArray(700 * ch); var f = 0L
        while (f < frames) { val n = minOf(700L, frames - f).toInt(); s.read(f, n, buf); System.arraycopy(buf, 0, out, (f * ch).toInt(), n * ch); f += n }
        s.close()
        return out
    }

    /** Peaks over [over] on channel [c], one per click (a click's neighbours folded in). */
    private fun clicks(x: FloatArray, ch: Int, c: Int = 0, over: Float = 0.25f): List<Int> {
        val out = ArrayList<Int>()
        for (i in 0 until x.size / ch) if (abs(x[i * ch + c]) > over) {
            if (out.isNotEmpty() && i - out.last() < 50) { if (abs(x[i * ch + c]) > abs(x[out.last() * ch + c])) out[out.size - 1] = i } else out += i
        }
        return out
    }

    /** Verify the actual encoder, MP4 edit list and decoder together, including the final partial AAC block. */
    @Test fun exportedAacKeepsBothEndsAndTheTiming() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (rate in listOf(44100, 48000)) {
            val frames = rate * 2 + 137
            val peaks = listOf(100, rate, frames - 100)
            val wav = File(dir, "input-$rate.wav")
            writeWav(wav, rate, 2, frames) { i, _ -> if (i in peaks) 0.9f else 0f }
            val mp4 = File(dir, "output-$rate.mp4")
            val done = java.util.concurrent.CompletableFuture<Unit>()
            instrumentation.runOnMainSync {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        done.complete(Unit)
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        done.completeExceptionally(exportException)
                    }
                }
                Transformer.Builder(ctx).setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                    .addListener(listener).build().start(androidx.media3.common.MediaItem.fromUri(Uri.fromFile(wav)), mp4.absolutePath)
            }
            done.get(45, java.util.concurrent.TimeUnit.SECONDS)
            val n = frames.toLong()
            val got = clicks(readAll(source(mp4, 0, 1.0, emptyList(), TrackFormat(rate, 2), n), n, 2), 2, over = 0.2f)
            log("AAC export $rate: expected $peaks, decoded $got")
            assertEquals("$rate: missing or extra peaks $got", peaks.size, got.size)
            for ((p, q) in peaks.zip(got)) assertTrue("$rate: decoded $q instead of $p", abs(p - q) <= 2)
        }
    }

    /** A WAV is read on the sample: the clip's source start, channel picks, speed and 44.1 → 48 kHz. */
    @Test fun theDecoderPathOnWavFiles() {
        val st = File(dir, "st48.wav")
        writeWav(st, 48000, 2, 48000) { i, c -> if ((c == 0 && (i == 1000 || i == 20000)) || (c == 1 && i == 30000)) 0.5f else 0f }
        val fmt48 = TrackFormat(48000, 2)
        val a = readAll(source(st, 10_000, 1.0, emptyList(), fmt48, 40000), 40000, 2)
        log("wav 48k from 10 ms: left ${clicks(a, 2, 0)}, right ${clicks(a, 2, 1)}")
        assertEquals(listOf(520, 19520), clicks(a, 2, 0))
        assertEquals(listOf(29520), clicks(a, 2, 1))
        assertEquals("on the sample", 0.5f, a[520 * 2], 1f / 32767)

        val quad = File(dir, "q44.wav")
        writeWav(quad, 44100, 4, 44100) { i, c -> if (i == 4410 * (c + 1)) 0.5f else 0f }
        val fmt = TrackFormat(48000, 2)
        val one = readAll(source(quad, 0, 1.0, listOf(2), fmt, 40000), 40000, 2)
        val two = readAll(source(quad, 0, 1.0, listOf(3, 0), fmt, 40000), 40000, 2)
        val e = { i: Int -> Math.round(i * 48000.0 / 44100).toInt() }
        log("4-channel 44.1k: pick [2] → ${clicks(one, 2, 0)} / ${clicks(one, 2, 1)}; picks [3,0] → ${clicks(two, 2, 0)} / ${clicks(two, 2, 1)}; expected ${e(13230)}, ${e(17640)}, ${e(4410)}")
        fun near(got: List<Int>, want: Int, what: String) = assertTrue("$what: $got, expected $want ± 2", got.size == 1 && abs(got[0] - want) <= 2)
        near(clicks(one, 2, 0), e(13230), "pick 2, left"); near(clicks(one, 2, 1), e(13230), "pick 2, right")
        near(clicks(two, 2, 0), e(17640), "pick 3"); near(clicks(two, 2, 1), e(4410), "pick 0")

        val sp = File(dir, "sp48.wav")
        writeWav(sp, 48000, 1, 48000 * 2) { i, _ -> if (i > 0 && i % 9600 == 0) 0.5f else 0f }
        val fast = clicks(readAll(source(sp, 0, 2.0, emptyList(), fmt48, 40000), 40000, 2), 2)
        val slow = clicks(readAll(source(sp, 0, 0.5, emptyList(), fmt48, 60000), 60000, 2), 2)
        log("speed 2: $fast; speed 0.5: $slow")
        for ((i, p) in listOf(4800, 9600, 14400).withIndex()) assertTrue("2×: $fast", abs(fast[i] - p) <= 2)
        for ((i, p) in listOf(19200, 38400, 57600).withIndex()) assertTrue("½×: $slow", abs(slow[i] - p) <= 2)
        // 24-bit and float WAVs: the same positions, the same values
        for (bits in listOf(24, 32)) {
            val w = File(dir, "b$bits.wav")
            writeWav(w, 48000, 2, 48000, bits) { i, c -> if ((c == 0 && i == 1000) || (c == 1 && i == 30000)) 0.5f else 0f }
            val x = readAll(source(w, 10_000, 1.0, emptyList(), fmt48, 40000), 40000, 2)
            log("wav $bits-bit: left ${clicks(x, 2, 0)}, right ${clicks(x, 2, 1)}, value ${x[520 * 2]}")
            assertEquals("$bits-bit left", listOf(520), clicks(x, 2, 0)); assertEquals("$bits-bit right", listOf(29520), clicks(x, 2, 1))
            assertEquals("$bits-bit value", 0.5f, x[520 * 2], 1e-4f)
        }
        // the voice is exactly its length, silent where the file ended
        val pad = readAll(source(st, 900_000, 1.0, emptyList(), fmt48, 10000), 10000, 2)
        assertTrue("silent after the file's end", (4800 * 2 until 10000 * 2).all { pad[it] == 0f })
    }

    /** AAC from the device's encoder at 44.1 and 48 kHz: every click lands the same (codec) offset from where it was put. */
    @Test fun theDecoderPathOnAacFiles() {
        for (rate in listOf(44100, 48000)) {
            val f = File(dir, "a$rate.m4a")
            val at = listOf(rate / 2, rate, rate * 3 / 2)
            writeAac(f, rate, 2, rate * 2) { i, c -> if (c == 0 && i in at) 0.9f else 0f }
            val out = readAll(source(f, 0, 1.0, emptyList(), TrackFormat(rate, 2), rate * 2L), rate * 2L, 2)
            val got = clicks(out, 2, 0, over = 0.2f)
            val offsets = got.zip(at) { g, a -> g - a }
            log("aac $rate: clicks $got, offsets from where they were put $offsets")
            assertEquals("aac $rate: three clicks", 3, got.size)
            assertTrue("aac $rate: one offset for all ($offsets)", offsets.max() - offsets.min() <= 1)
        }
    }

    /**
     * AAC as cameras and ffmpeg write it, with the encoder's priming in the file's edit list (the test media of the old
     * path's timing measurements; pushed to the app's files by the test run – see the log): the player's extractor puts
     * the priming before 0, and the clicks land where they were put, on the sample or within a frame or two.
     */
    @Test fun theDecoderPathOnAacWithItsPrimingInTheEditList() {
        // Some Android builds make shell-created folders under Android/data unreadable by the app.
        // adb shell -T run-as <test-target> tee files/f68/clicks44100.m4a < clicks44100.m4a > /dev/null
        val internal = File(ctx.filesDir, "f68")
        val files = if (internal.isDirectory) internal else File(ctx.getExternalFilesDir(null), "f68")
        for (rate in listOf(44100, 48000)) {
            val f = File(files, "clicks$rate.m4a")
            assertTrue("$f pushed for the test", f.isFile)
            val ex = androidx.media3.inspector.MediaExtractorCompat(androidx.media3.extractor.DefaultExtractorsFactory(), androidx.media3.datasource.DefaultDataSource.Factory(ctx))
            ex.setDataSource(Uri.fromFile(f), 0)
            val tf = ex.getTrackFormat(0)
            ex.selectTrack(0)
            log("ffmpeg aac $rate: first sample at ${ex.sampleTime} µs, encoder delay ${runCatching { tf.getInteger(MediaFormat.KEY_ENCODER_DELAY) }.getOrNull()}, padding ${runCatching { tf.getInteger(MediaFormat.KEY_ENCODER_PADDING) }.getOrNull()}")
            ex.release()
            val at = listOf(rate / 2, rate, rate * 3 / 2)
            val out = readAll(source(f, 0, 1.0, emptyList(), TrackFormat(rate, 2), rate * 2L), rate * 2L, 2)
            val got = clicks(out, 2, 0, over = 0.2f)
            log("ffmpeg aac $rate: clicks $got, put at $at")
            assertEquals("ffmpeg aac $rate: three clicks", 3, got.size)
            for ((g, a) in got.zip(at)) assertTrue("ffmpeg aac $rate: $g, put at $a", abs(g - a) <= 2)
            // (from a source start inside the file, too: 0.25 s in)
            val inner = clicks(readAll(source(f, 250_000, 1.0, emptyList(), TrackFormat(rate, 2), rate.toLong()), rate.toLong(), 2), 2, 0, over = 0.2f)
            log("ffmpeg aac $rate from 0.25 s: $inner")
            assertTrue("ffmpeg aac $rate from 0.25 s: $inner", inner.size == 2 && abs(inner[0] - rate / 4) <= 2 && abs(inner[1] - rate * 3 / 4) <= 2)
        }
    }

    /** The whole path: two WAV clips through the device's decoder, the core and a real track echo – equal to the reference. */
    @Test fun decodedClipsThroughTheCoreWithARealEcho() {
        val rate = 48000; val fmt = TrackFormat(rate, 2)
        val w1 = File(dir, "c1.wav"); val w2 = File(dir, "c2.wav")
        writeWav(w1, 44100, 2, 44100) { i, c -> (sin(i * 2 * Math.PI * 330 / 44100) * 0.2).toFloat() + if (i == 30000 && c == 0) 0.6f else 0f }
        writeWav(w2, 48000, 1, 48000) { i, _ -> if (i % 12000 == 100) 0.7f else 0f }
        fun s1(from: Long = 0) = source(w1, 100_000 + from * 1_000_000 / rate, 1.0, emptyList(), fmt, rate / 2L - from)
        fun s2(from: Long = 0) = source(w2, from * 1_000_000 / rate, 1.0, emptyList(), fmt, rate / 2L - from)
        val total = rate * 2L
        val plan = MixPlan(fmt, total, listOf(TrackPlan(1, listOf(
            PlannedVoice(1, 0, rate / 2L, { from -> s1(from) }),
            PlannedVoice(2, rate.toLong(), rate * 3L / 2, { from -> s2(from) }),
        ), { NativeDsp.of(echo, fmt)!! }, { 1f })))
        val sum = FloatArray((total * 2).toInt())
        readAll(s1(), rate / 2L, 2).copyInto(sum, 0)
        readAll(s2(), rate / 2L, 2).forEachIndexed { i, v -> sum[rate * 2 + i] += v }
        val ref = through(echo, fmt, sum)
        val out = render(plan, block = { 512 })
        val d = maxDiff(ref, out)
        log("decoded clips + track echo: max diff $d")
        assertEquals(0f, d, 0f)
        // a seek inside the second clip (1.25 s): its source opened there by the decoder, the echo started afresh – what
        // the echo makes of the sum from there, and nothing of the first clip's echo
        val seek = render(plan, at = rate * 5L / 4, block = { 200 })
        val fromThere = through(echo, fmt, sum.copyOfRange(rate * 5 / 2, sum.size))
        val ds = maxDiff(fromThere, seek)
        log("seek with decoded sources: max diff $ds")
        assertEquals("seek with decoded sources", 0f, ds, 0f)
    }
}
