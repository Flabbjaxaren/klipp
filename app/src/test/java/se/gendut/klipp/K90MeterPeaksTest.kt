package se.gendut.klipp

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.PcmSamples
import se.gendut.klipp.engine.PeakAccumulator
import se.gendut.klipp.engine.PeakLevels
import se.gendut.klipp.engine.Peaks
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import se.gendut.klipp.engine.speechCoverageWav
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Waveforms from the file to the drawn values: decoded once, kept in memory and on disk, read in the samples' own format,
 * and never kept from a decode that failed. Real WAV files go through the app's extractor; only the phone's decoder is
 * the test's. (Addresses are the test's own: the waveforms in memory outlive a test.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SpeechCoverageDecoders::class])
class K90MeterPeaksTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val run = System.nanoTime()

    @Before fun fresh() { SpeechCoverageNative.reset() }
    @After fun reset() { SpeechCoverageNative.reset() }

    private fun wav(name: String, channels: Int = 1, bits: Int = 16, seconds: Double = 1.0, sample: (Double, Int) -> Float): Uri =
        Uri.fromFile(speechCoverageWav(File(ctx.filesDir, "k90-$run-$name.wav"), 8_000, (seconds * 8_000).toInt(), channels, bits) { f, c -> sample(f / 8_000.0, c) })

    /** An address the phone's extractor finds one track of [format] at, holding [data]. */
    private fun track(name: String, format: MediaFormat, data: ByteArray): Uri = Uri.parse("content://k90.peaks/$run/$name").also {
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(ctx, it), format, data)
    }

    private fun aac(channels: Int = 1) = MediaFormat.createAudioFormat("audio/mp4a-latm", 1000, channels)
    private fun shorts(n: Int, v: (Int) -> Int) = ByteBuffer.allocate(n * 2).order(ByteOrder.nativeOrder()).also { b -> repeat(n) { b.putShort(v(it).toShort()) } }.array()

    /** Where the waveform of [uri]'s whole sound is kept, and the key it says it is of. */
    private fun kept(uri: Uri): Pair<File, String> = "$uri|${SourceIds.tag(uri)}".let { File(File(ctx.cacheDir, "peaks").apply { mkdirs() }, Peaks.fileName(it)) to it }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!ok()) { check(System.nanoTime() < end) { "still waiting: $what" }; Thread.sleep(2) }
    }

    // ---- decoded, kept, found again

    @Test fun aSoundIsDecodedOnceAndItsPeaksAreWhereItSounds() {
        val uri = wav("burst") { t, _ -> if (t in 0.4..0.5) -0.5f else 0f }
        assertNull(Peaks.cachedLevels(uri))
        assertNull(Peaks.cached(uri))
        val p = Peaks.loadLevels(ctx, uri)!!
        assertEquals("a value a millisecond", 1.0, p.seconds, 0.003)
        assertEquals("the loudest, whichever way it swings", 0.5f, p.peak(0.42, 0.48), 0.005f)
        assertEquals(0f, p.peak(0.1, 0.38), 0f)
        assertEquals(0f, p.peak(0.52, 0.9), 0f)
        assertEquals("nothing past the sound", 0f, p.peak(5.0, 6.0), 0f)
        assertSame("from memory", p, Peaks.loadLevels(ctx, uri))
        assertSame(p, Peaks.cachedLevels(uri))
        assertArrayEquals(p.coarse(), Peaks.cached(uri), 0f)
        assertArrayEquals(p.coarse(), Peaks.load(ctx, uri), 0f)
        assertEquals("decoded once", 1, SpeechCoverageNative.decoders.get())
        val (f, key) = kept(uri)
        val stored = Peaks.unpack(key, f.readBytes())!!
        assertEquals("the same waveform on disk", p.peak(0.42, 0.48), PeakLevels(stored).peak(0.42, 0.48), 0f)
        assertTrue("no half-written file left", f.parentFile!!.list()!!.none { it.endsWith(".tmp") })
    }

    @Test fun aWaveformFromAnEarlierRunNeedsNoDecoder() {
        val uri = Uri.parse("content://k90.peaks/$run/stored")
        val (f, key) = kept(uri)
        f.writeBytes(Peaks.pack(key, ByteArray(500) { if (it == 250) 255.toByte() else 51 }))
        val p = Peaks.loadLevels(ctx, uri)!!
        assertEquals(0.5, p.seconds, 0.0)
        assertEquals(1f, p.peak(0.25, 0.251), 0f)
        assertEquals(0.2f, p.peak(0.0, 0.1), 1e-6f)
        assertEquals(0, SpeechCoverageNative.decoders.get())
    }

    @Test fun aDamagedStoredWaveformIsMadeAgainAndWrittenOver() {
        fun header(length: Int) = ByteBuffer.allocate(12).putInt(length).array()
        val damaged = mapOf("negative" to header(-1), "too long" to header(9), "another's" to Peaks.pack("someone else", ByteArray(50)), "cut" to ByteArray(2))
        for ((what, bytes) in damaged) {
            val uri = wav("damaged-${what.hashCode()}") { _, _ -> 0.25f }
            val (f, key) = kept(uri)
            f.writeBytes(bytes)
            assertNull(what, Peaks.unpack(key, bytes))
            assertEquals(what, 0.25f, Peaks.loadLevels(ctx, uri)!!.peak(0.1, 0.9), 0.005f)
            assertEquals("$what: a good one in its place", 64, Peaks.unpack(key, f.readBytes())!![100].toInt())
        }
        assertEquals(damaged.size, SpeechCoverageNative.decoders.get())
    }

    /** The cache can't be written (here: something else stands in the file's place): the waveform is shown all the same. */
    @Test fun aWaveformThatCannotBeSavedIsStillShown() {
        val uri = wav("unsaved") { _, _ -> 0.5f }
        val (f, _) = kept(uri)
        File(f, "in the way").apply { parentFile!!.mkdirs(); writeText("x") }
        assertEquals(0.5f, Peaks.loadLevels(ctx, uri)!!.peak(0.2, 0.8), 0.005f)
        assertTrue("the half-made file is taken away", f.isDirectory && !File(f.path + ".tmp").exists())
    }

    @Test fun eachMicrophoneHasAWaveformOfItsOwn() {
        val uri = wav("mics", channels = 2) { _, c -> if (c == 0) 0.1f else 0.8f }
        fun level(channels: List<Int>) = Peaks.loadLevels(ctx, uri, channels)!!.peak(0.2, 0.8)
        assertEquals(0.1f, level(listOf(0)), 0.005f)
        assertEquals(0.8f, level(listOf(1)), 0.005f)
        assertEquals("all: the loudest", 0.8f, level(emptyList()), 0.005f)
        assertEquals("kept apart", 0.1f, Peaks.cachedLevels(uri, listOf(0))!!.peak(0.2, 0.8), 0.005f)
        assertEquals(3, SpeechCoverageNative.decoders.get())
    }

    // ---- the samples' format

    @Test fun uncompressedSoundIsReadAsTheFileHasItWhateverTheDecoderSays() {
        val said = MediaFormat.createAudioFormat("audio/raw", 8_000, 1).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) }
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder(said) }
        val deep = Peaks.loadLevels(ctx, wav("deep", bits = 24) { _, _ -> 0.3f })!!
        assertEquals("as long as the sound", 1.0, deep.seconds, 0.003)
        assertEquals(0.3f, deep.peak(0.0, 1.0), 0.005f)
        // big-endian, as Media3 says it: 0x2000 = a quarter (read the other way: 0x0020, silence)
        val swapped = MediaFormat.createAudioFormat("audio/raw", 1000, 1).apply { setInteger(PcmSamples.KEY_EXO_PCM_ENCODING, 0x10000000) }
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder() }
        val big = Peaks.loadLevels(ctx, track("big", swapped, ByteArray(400) { if (it % 2 == 0) 0x20 else 0 }))!!
        assertEquals(0.25f, big.peak(0.0, 0.2), 0.005f)
    }

    @Test fun theDecodersOwnRateChannelsAndEncodingAreUsed() {
        // said to be 1 kHz mono, decoded as 2 kHz stereo float: 400 frames are 0.2 s
        val float = MediaFormat.createAudioFormat("audio/raw", 2000, 2).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }
        val pcm = ByteBuffer.allocate(400 * 2 * 4).order(ByteOrder.nativeOrder()).also { b -> repeat(400) { f -> b.putFloat(0f); b.putFloat(if (f >= 200) -3f else 0.5f) } }.array()
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder(float) { _, _ -> pcm } }
        val p = Peaks.loadLevels(ctx, track("float", aac(), ByteArray(10)))!!
        assertEquals(0.2, p.seconds, 0.002)
        assertEquals(0.5f, p.peak(0.01, 0.09), 0.005f)
        assertEquals("over full scale is full", 1f, p.peak(0.11, 0.19), 0f)
        // no encoding said: 16-bit
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder(MediaFormat.createAudioFormat("audio/raw", 1000, 1)) { _, _ -> shorts(100) { 8192 } } }
        assertEquals(0.25f, Peaks.loadLevels(ctx, track("unsaid", aac(), ByteArray(10)))!!.peak(0.0, 0.1), 0.005f)
    }

    @Test fun aDecoderSlowToBeginIsWaitedFor() {
        val slow = object : SpeechCoverageDecoder() {
            var asked = 0
            override fun dequeueInputBuffer(timeoutUs: Long) = if (++asked < 20) -1 else 0
            // (the old "buffers changed" is no output and no end)
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = if (asked < 3) -3 else super.dequeueOutputBuffer(info, timeoutUs)
        }
        SpeechCoverageNative.decoder = { slow }
        assertEquals(0.5f, Peaks.loadLevels(ctx, track("slow", aac(), shorts(300) { 16384 }))!!.peak(0.0, 0.3), 0.005f)
        assertEquals(1, slow.released.get())
    }

    // ---- what can't be read

    @Test fun aFileWithoutReadableSoundHasNoWaveform() {
        val picture = track("picture", MediaFormat.createVideoFormat("video/avc", 64, 64), ByteArray(10))
        assertNull(Peaks.load(ctx, picture))
        assertNull(Peaks.cachedLevels(picture))
        assertNull("a track that doesn't say its rate", Peaks.loadLevels(ctx, track("rateless", MediaFormat().apply { setString(MediaFormat.KEY_MIME, "audio/mp4a-latm") }, ByteArray(10))))
        assertEquals("no decoder is asked", 0, SpeechCoverageNative.decoders.get())
        SpeechCoverageNative.decoder = { throw java.io.IOException("no codec") }
        assertNull(Peaks.loadLevels(ctx, track("codecless", aac(), ByteArray(10))))
        val d = SpeechCoverageDecoder()
        SpeechCoverageNative.decoder = { d }
        val odd = MediaFormat.createAudioFormat("audio/raw", 1000, 1).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_AC3) }
        assertNull("samples in no known form are never guessed at", Peaks.loadLevels(ctx, track("odd", odd, ByteArray(10))))
        assertEquals(1, d.released.get())
    }

    @Test fun aFailedDecodeIsReleasedNotKeptAndTriedAgain() {
        val uri = track("breaks", aac(), shorts(400) { 16384 })
        val broken = object : SpeechCoverageDecoder() {
            override fun getOutputBuffer(index: Int): ByteBuffer? = throw IllegalStateException("codec died")
            override fun stop() = throw IllegalStateException("not executing")
        }
        // gives sound but never the end: what came is no whole waveform
        val endless = object : SpeechCoverageDecoder() {
            var given = false
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
                if (given) MediaCodec.INFO_TRY_AGAIN_LATER else super.dequeueOutputBuffer(info, timeoutUs).also { given = it >= 0 }
        }
        for (d in listOf(broken, endless)) {
            SpeechCoverageNative.decoder = { d }
            assertNull(Peaks.loadLevels(ctx, uri))
            assertEquals(1, d.released.get())
            assertTrue("nothing kept", Peaks.cachedLevels(uri) == null && !kept(uri).first.exists())
        }
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder() }
        assertEquals(0.5f, Peaks.loadLevels(ctx, uri)!!.peak(0.0, 0.4), 0.005f)
    }

    // ---- two askers

    /** Two threads ask for the same file, the second while the first decodes with [first]; what each got. */
    private fun together(uri: Uri, first: (CountDownLatch) -> SpeechCoverageDecoder): Pair<PeakLevels?, PeakLevels?> {
        val open = CountDownLatch(1)
        val decoder = first(open)
        val c = ctx
        SpeechCoverageNative.decoder = { if (SpeechCoverageNative.decoders.get() == 1) decoder else SpeechCoverageDecoder() }
        val got = List(2) { AtomicReference<PeakLevels?>() }
        val threads = got.map { g -> Thread { g.set(Peaks.loadLevels(c, uri)) }.apply { isDaemon = true } }
        try {
            threads[0].start()
            until("the first decodes") { SpeechCoverageNative.decoders.get() == 1 }
            threads[1].start()
            until("the second waits") { threads[1].state == Thread.State.TIMED_WAITING }
        } finally { open.countDown() }
        threads.forEach { it.join(30_000); assertTrue("ended", !it.isAlive) }
        return got[0].get() to got[1].get()
    }

    @Test fun twoAskersShareOneDecode() {
        val uri = track("shared", aac(), shorts(200) { 16384 })
        val (a, b) = together(uri) { open -> object : SpeechCoverageDecoder() { override fun start() { open.await(30, TimeUnit.SECONDS) } } }
        assertNotNull(a)
        assertSame(a, b)
        assertEquals(1, SpeechCoverageNative.decoders.get())
    }

    @Test fun theSecondAskerDecodesWhenTheFirstOnesDecoderFails() {
        val uri = track("second", aac(), shorts(200) { 16384 })
        val (a, b) = together(uri) { open ->
            object : SpeechCoverageDecoder() { override fun start() { open.await(30, TimeUnit.SECONDS); throw IllegalStateException("codec died") } }
        }
        assertNull(a)
        assertEquals(0.5f, b!!.peak(0.0, 0.2), 0.005f)
        assertEquals(2, SpeechCoverageNative.decoders.get())
    }

    // ---- the values themselves

    @Test fun peaksAreCollectedByTimeNotByOrder() {
        val a = PeakAccumulator(1000, 1, 0)
        a.addFloat(-50_000, FloatArray(40) { 1f })
        assertEquals("priming before the file's start isn't shown", 0, a.result().size)
        a.addFloat(1_000_000, floatArrayOf(-3f))
        a.addFloat(200_000, floatArrayOf(0.25f, -0.5f, 0.1f))
        val r = a.result()
        assertEquals("grown past the length first guessed", 101, r.size)
        assertEquals(1f, r[100], 0f)
        assertEquals(0.5f, r[20], 0f)
        assertEquals(1.5f, r.sum(), 0f)
        // a decoder that says no channels at all: read as one
        val odd = PeakAccumulator(1000, 2, 0).apply { reformat(1000, 0); addFloat(0, FloatArray(20) { if (it < 10) 0.25f else 0.75f }) }
        assertArrayEquals(floatArrayOf(0.25f, 0.75f), odd.result(), 0f)
        // a chosen channel the block doesn't have is silence, not another channel's sound
        val none = PeakAccumulator(1000, 2, 0, only = listOf(5)).apply { addFloat(0, FloatArray(20) { 1f }) }
        assertArrayEquals(floatArrayOf(0f), none.result(), 0f)
    }

    @Test fun valuesOutsideTheScaleAreStoredAtItsEnds() {
        assertArrayEquals(byteArrayOf(0, 0, 128.toByte(), 255.toByte(), 255.toByte()), Peaks.quantize(floatArrayOf(-1f, 0f, 0.5f, 1f, 7f)))
        val empty = PeakLevels(ByteArray(0))
        assertEquals(1 to 0L, empty.levelCount to empty.bytes)
        assertEquals(0f, empty.peak(0.0, 1.0), 0f)
        assertEquals(0, empty.coarse().size)
    }
}
