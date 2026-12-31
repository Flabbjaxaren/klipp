package se.gendut.klipp

import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ProResNative
import se.gendut.klipp.engine.ProResPlan
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SourceIds
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** FFmpeg's side of a conversion: the source it describes and what it was asked to write. */
object K75MediaProResSource {
    class Prepared(val streams: List<Int>?, val channels: Int, val copy: Int)

    @Volatile var loadError: Throwable? = null
    @Volatile var info = JSONObject()
    @Volatile var frames = 4
    @Volatile var onOpen: () -> Unit = {}
    @Volatile var onFinish: () -> Unit = {}
    @Volatile var onFrame: (Int) -> Unit = {}
    @Volatile var csd = listOf<Byte>()
    @Volatile private var out: File? = null
    @Volatile private var next = 0
    val open = AtomicInteger()
    val opened = AtomicInteger()
    val prepared = CopyOnWriteArrayList<Prepared>()
    val layouts = CopyOnWriteArrayList<List<Int>>()
    val bits = CopyOnWriteArrayList<Int>()
    val written = CopyOnWriteArrayList<Pair<Long, Boolean>>()

    fun reset() {
        loadError = null; info = picture(); frames = 4; onFrame = {}; onOpen = {}; onFinish = {}; csd = emptyList(); out = null; next = 0
        open.set(0); opened.set(0); prepared.clear(); bits.clear(); written.clear(); layouts.clear()
    }

    fun picture(codec: String = "prores", vararg audio: JSONObject): JSONObject = JSONObject().put("durationUs", 160_000)
        .put("video", JSONObject().put("codec", codec).put("width", 64).put("height", 48).put("fpsNum", 25).put("fpsDen", 1))
        .put("audio", JSONArray(audio.toList()))

    fun sound(index: Int, codec: String, channels: Int, rate: Int = 48_000): JSONObject =
        JSONObject().put("index", index).put("codec", codec).put("channels", channels).put("rate", rate).put("decodable", codec.startsWith("pcm"))

    fun begin(): Long { onOpen(); open.incrementAndGet(); next = 0; written.clear(); return opened.incrementAndGet().toLong() }
    fun prepare(path: String, p: Prepared) { out = File(path).apply { writeText("begun") }; prepared += p }
    fun read(b: Int): Long { val i = next++; onFrame(i); bits += b; return if (i < frames) i * 40_000L else -1L }
    fun finish() { onFinish(); out!!.writeText("intermediate of ${written.size} pictures") }
}

@Implements(value = ProResNative::class, isInAndroidSdk = false)
class K75MediaProResShadow {
    @Implementation fun getLoadError(): Throwable? = K75MediaProResSource.loadError

    companion object {
        private val s = K75MediaProResSource
        @JvmStatic @Implementation fun open(fd: Int): Long = s.begin()
        @JvmStatic @Implementation fun info(h: Long): String = s.info.toString()
        @JvmStatic @Implementation fun prepare(h: Long, out: String, threads: Int, streams: IntArray?, mix: FloatArray?, outChannels: Int, copyStream: Int) {
            check((mix?.size ?: 0) == outChannels * outChannels)
            s.prepare(out, K75MediaProResSource.Prepared(streams?.toList(), outChannels, copyStream))
        }
        @JvmStatic @Implementation fun readFrame(h: Long, y: ByteBuffer, yStride: Int, u: ByteBuffer, uStride: Int, uPixel: Int, v: ByteBuffer, vStride: Int, vPixel: Int, w: Int, ht: Int, bits: Int): Long {
            val bytes = if (bits == 10) 2 else 1
            check(yStride >= w * bytes && uPixel == 2 * bytes && vPixel == 2 * bytes) { "planes $yStride $uPixel $vPixel for $bits bits" }
            check(y.capacity() >= yStride * ht && u.capacity() >= uStride * ht / 2 - 2 * bytes && v.capacity() >= vStride * ht / 2 - 2 * bytes) { "the picture doesn't fit its planes" }
            s.layouts += listOf(yStride, uStride, uPixel, vPixel, y.capacity() - u.capacity(), y.capacity() - v.capacity())
            return s.read(bits)
        }
        @JvmStatic @Implementation fun startMux(h: Long, csd: ByteArray, w: Int, ht: Int, primaries: Int, transfer: Int, matrix: Int, range: Int) { s.csd = csd.toList() }
        @JvmStatic @Implementation fun writeVideo(h: Long, buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, key: Boolean) { s.written += ptsUs to key }
        @JvmStatic @Implementation fun finish(h: Long) = s.finish()
        @JvmStatic @Implementation fun close(h: Long) { s.open.decrementAndGet() }
    }
}

/** A ProRes file's conversion as it runs: found, queued, decoded, encoded, put in place – and every way it can end instead. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaProResShadow::class, K75MediaCodecShadow::class])
class K75MediaProResRunTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val native = K75MediaProResSource
    private val messages = CopyOnWriteArrayList<String>()
    private val changes = AtomicInteger()
    private var serial = 0
    private val dir get() = File(ctx.filesDir, "prores")
    private val made get() = dir.list().orEmpty().filter { it.endsWith(".mov") }

    @Before fun setUp() {
        K75MediaPlatform.reset(); native.reset(); ProRes.clearForTest()
        MediaProbe.clearForTest()
        MediaProbe.reader = { _, _ -> MediaProbe.Info(0.16, 0.0, 25.0) }
        ProRes.onMessage = { messages += it }
        ProRes.onChange = { changes.incrementAndGet() }
    }

    @After fun tearDown() {
        ProRes.onMessage = null; ProRes.onChange = null
        ProRes.clearForTest(); CameraLog.clearForTest(); MediaProbe.clearForTest(); K75MediaPlatform.reset()
    }

    private fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(type: String, vararg body: ByteArray): ByteArray = body.fold(ByteArray(0)) { a, b -> a + b }.let { int(8 + it.size) + type.toByteArray() + it }

    /** A camera file whose picture track is [entry]. */
    private fun source(entry: String = "apcn"): Uri {
        val track = box("trak", box("tkhd", ByteArray(84)), box("mdia", box("mdhd", ByteArray(24)),
            box("hdlr", ByteArray(4), "mhlrvide".toByteArray(), ByteArray(12)),
            box("minf", box("stbl", box("stsd", int(0), int(1), box(entry, ByteArray(70))), box("stsz", ByteArray(12))))))
        val f = File(ctx.cacheDir, "k75-${serial++}-${System.nanoTime()}.mov")
        f.writeBytes(box("ftyp", "qt  ".toByteArray(), int(0)) + box("moov", track))
        return Uri.fromFile(f)
    }

    private fun media(name: String): MediaInfo =
        Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())).media.first().copy(name = name)

    private fun ensure(u: Uri) = ProRes.ensure(ctx, listOf(u to media("take.mov")))

    private fun convert(u: Uri) {
        ensure(u)
        K75MediaPlatform.until("$u is converted") {
            check(u.toString() !in ProRes.failures.keys) { "Conversion failed: ${ProRes.failures}" }
            ProRes.statusOf(u) == ProRes.Status.Ready && ProRes.progress.isEmpty()
        }
        assertEquals(0, native.open.get())
        assertTrue(K75MediaPlatform.codecs.all { it.released })
    }

    private fun failure(u: Uri): String {
        ensure(u)
        K75MediaPlatform.until("$u has failed") {
            check(ProRes.statusOf(u) != ProRes.Status.Ready) { "Accepted ${native.written.size} of ${native.frames} frames" }
            ProRes.failures.containsKey(u.toString())
        }
        assertNull(ProRes.playable(u))
        assertEquals("files left", emptyList<String>(), made)
        assertEquals(0, native.open.get())
        assertTrue(K75MediaPlatform.codecs.all { it.released })
        assertFalse(ProRes.progress.containsKey(u.toString()))
        return ProRes.failures.getValue(u.toString())
    }

    @Test fun aCameraFileIsConvertedPlayedAndKeptUntilNoProjectUsesIt() {
        K75MediaPlatform.addHevc("k75.hevc")
        native.info = native.picture("prores", native.sound(1, "pcm_s24be", 1), native.sound(2, "pcm_s24be", 1), native.sound(3, "pcm_s24be", 2, 44_100))
        val u = source()
        convert(u)
        assertEquals(listOf(0L to true, 40_000L to false, 80_000L to false, 120_000L to false), native.written.toList())
        assertEquals(listOf<Byte>(0, 0, 0, 1, 9), native.csd)
        assertEquals(setOf(10), native.bits.toSet())
        native.prepared.single().let { assertEquals(listOf(1, 2), it.streams); assertEquals(2, it.channels); assertEquals(-1, it.copy) }
        val file = ProRes.playable(u)!!
        assertEquals("intermediate of 4 pictures", File(file.path!!).readText())
        assertEquals(u, ProRes.originalOf(file))
        assertEquals(listOf(ProResPlan.Slot(0, 1), ProResPlan.Slot(1, 1), null), ProRes.audioSlots(file))
        assertEquals(listOf(Str.t(R.string.prores_converting, "take.mov"), ProRes.readyMessage("take.mov", ProRes.audioSlots(file)!!)), messages.toList())
        assertTrue(changes.get() > 0)
        assertTrue(ProRes.describe(), ProRes.describe().contains("k75.hevc 64x48 10-bit"))
        assertTrue(ProRes.size(ctx) > 0)

        // the app starts again: played at once, nothing converted a second time; a half-made file of an earlier run goes
        File(dir, "left.tmp.mov").writeText("x"); File(dir, "unknown.mov").writeText("x")
        ProRes.clearForTest()
        ensure(u)
        assertEquals(file, ProRes.playable(u))
        assertEquals(listOf(File(file.path!!).name), made)
        assertTrue(ProRes.probe(ctx, u))
        assertEquals(1, native.opened.get())

        // a project that can't be read may use it: kept. Used: kept. Used by none: gone
        ProRes.sweep(ctx, MediaRefs.Inventory(emptySet(), unreadable = listOf(File("p.json"))))
        ProRes.sweep(ctx, MediaRefs.Inventory(setOf(u.toString())))
        assertEquals(file, ProRes.playable(u))
        ProRes.sweep(ctx, MediaRefs.Inventory(emptySet()))
        assertNull(ProRes.playable(u))
        assertEquals(emptyList<String>(), made)
        assertEquals(0, JSONObject(File(dir, "index.json").readText()).getJSONObject("items").length())
    }

    @Test fun whenTheTenBitEncoderDiesTheEightBitOneMakesTheFile() {
        K75MediaPlatform.addHevc("k75.ten"); K75MediaPlatform.addHevc("k75.eight", tenBit = false)
        K75MediaPlatform.behaviour("k75.ten").apply { failAtSample = 1; outputError = K75MediaPlatform.codecError("Error 0x80001001") }
        // (this one has no picture access: its plain input buffer is filled)
        K75MediaPlatform.behaviour("k75.eight").imageFormat = null
        val u = source()
        convert(u)
        assertEquals(listOf("k75.ten", "k75.eight"), K75MediaPlatform.codecs.map { it.name })
        assertEquals(10, native.bits.first())
        assertEquals(8, native.bits.last())
        assertEquals("from the first picture again", listOf(0L, 40_000L, 80_000L, 120_000L), native.written.map { it.first })
        assertTrue(ProRes.describe(), ProRes.describe().contains("k75.eight 64x48 8-bit"))
        assertEquals(1, made.size)
    }

    @Test fun anOlderEncoderGetsItsLevelAndCompressedSoundIsCopied() {
        K75MediaPlatform.addHevc("OMX.k75.hevc")
        K75MediaPlatform.behaviour("OMX.k75.hevc").apply { csd = "buffer"; imageFormat = null }
        native.info = native.picture("cfhd", native.sound(3, "aac", 2))
        val u = source("cfhd")
        convert(u)
        assertTrue(K75MediaPlatform.codecs.single().format.containsKey(MediaFormat.KEY_LEVEL))
        assertEquals("the parameter sets from their own buffer", listOf<Byte>(0, 0, 0, 1, 7), native.csd)
        assertEquals(4, native.written.size)
        native.prepared.single().let { assertNull(it.streams); assertEquals(3, it.copy) }
        // the source is replaced: its intermediate is the old file's
        ProRes.sourceChanged(ctx, u)
        assertEquals(u, ProRes.playable(u))
        assertNull(ProRes.isProRes(u))
        assertEquals(emptyList<String>(), made)
    }

    @Test fun whatCannotBeConvertedSaysWhyAndLeavesNothing() {
        K75MediaPlatform.addHevc("k75.hevc")
        fun because(words: String, set: () -> Unit) {
            K75MediaPlatform.codecs.clear()
            native.reset()
            messages.clear()
            set()
            val why = failure(source())
            assertTrue("$why – not: $words", why.contains(words))
            assertEquals(Str.t(R.string.prores_failed, "take.mov", why), messages.last())
        }
        val b = K75MediaPlatform.behaviour("k75.hevc")
        because("the picture is hevc, not ProRes") { native.info = native.picture("hevc") }
        because("the file has no picture") { native.info = JSONObject() }
        because(Str.t(R.string.apv_no_decoder)) { native.info = native.picture("apv") }
        because(Str.t(R.string.prores_no_decoder)) { native.loadError = UnsatisfiedLinkError("no klipp_prores") }
        because("No space left on device") { native.onFrame = { if (it == 2) throw java.io.IOException("No space left on device") } }
        because("the encoder refused the format (too large)") { b.configureError = IllegalArgumentException("too large") }
        b.configureError = null
        because("the encoder gave no parameter sets") { b.csd = "none" }
        b.csd = "format"
        because("the encoder stopped giving pictures") { b.silent = true }
        b.silent = false
        // a failed file isn't tried again by itself
        val u = source()
        native.reset(); native.info = JSONObject()
        failure(u)
        ensure(u); K75MediaPlatform.until("nothing is queued") { ProRes.progress.isEmpty() }
        assertEquals(1, native.opened.get())
    }

    @Test fun aPhoneWithoutAnHevcEncoderSaysSo() {
        assertEquals(Str.t(R.string.prores_no_encoder, 64, 48), failure(source()))
    }

    @Test fun aConversionCalledOffStopsAndIsMadeWhenTheFileIsUsedAgain() {
        K75MediaPlatform.addHevc("k75.hevc")
        val u = source()
        native.onFrame = { if (it == 1) ProRes.cancel(u) }
        ensure(u)
        K75MediaPlatform.until("the conversion has ended") { native.opened.get() == 1 && native.open.get() == 0 && made.isEmpty() }
        assertNull(ProRes.playable(u))
        assertTrue("called off is no failure", ProRes.failures.isEmpty())
        assertTrue("stopped at its next picture", native.bits.size <= 2)
        assertEquals(listOf(Str.t(R.string.prores_converting, "take.mov")), messages.toList())
        native.onFrame = {}
        convert(u)
        assertEquals(1, made.size)
    }

    @Test fun theExportWaitsForTheFileAndStopsWithTheReasonWhenItCannotBeMade() {
        K75MediaPlatform.addHevc("k75.hevc")
        val good = source()
        val plain = source("hvc1")
        K75MediaPlatform.offMain { runBlocking { ProRes.await(ctx, listOf(good, plain)) } }
        assertEquals(ProRes.Status.Ready, ProRes.statusOf(good))
        assertEquals("an ordinary file is left alone", plain, ProRes.playable(plain))
        assertEquals(1, native.opened.get())
        val bad = source()
        native.info = JSONObject()
        val e = assertThrows(IllegalStateException::class.java) { K75MediaPlatform.offMain { runBlocking { ProRes.await(ctx, listOf(good, bad)) } } }
        assertTrue(e.message, e.message!!.contains("the file has no picture"))
        assertEquals("the good one is not made again", 2, native.opened.get())
    }

    private fun apv(decodable: Boolean?) = native.picture("apv").apply {
        if (decodable != null) getJSONObject("video").put("decodable", decodable)
    }

    @Test fun acceptedApvNeedsADecodableNativePicture() {
        K75MediaPlatform.addHevc("k75.hevc")
        ProRes.apvDecoderForTest = false
        try {
            for (decodable in listOf(null, true)) {
                native.reset(); messages.clear()
                native.info = apv(decodable)
                val u = source("apv1")
                ProRes.acceptApv(ctx, listOf(u.toString()))
                if (decodable == true) convert(u)
                else {
                    assertTrue(failure(u).contains(Str.t(R.string.apv_no_decoder)))
                    assertTrue("no picture is read", native.bits.isEmpty())
                }
                assertTrue(Str.t(R.string.apv_converting, "take.mov") in messages)
            }
        } finally { ProRes.apvDecoderForTest = null }
    }

    @Test fun missingDurationFrameRateAudioAndCallbacksStillConvert() {
        K75MediaPlatform.addHevc("k75.hevc")
        ProRes.onChange = null
        ProRes.onMessage = null
        native.info = native.picture().apply {
            remove("durationUs"); remove("audio")
            getJSONObject("video").put("fpsNum", 0).put("fpsDen", 0)
        }
        convert(source())
        assertEquals(1, made.size)
        assertEquals(30f, K75MediaPlatform.codecs.single().format.getFloat(MediaFormat.KEY_FRAME_RATE), 0f)
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), native.written.map { it.first })
    }

    private fun replaceDuringRead(u: Uri): Int {
        SourceIds.validate(ctx, listOf(u), full = false)
        val generation = SourceIds.gen(u)
        native.onFrame = {
            if (it == 1) {
                native.onFrame = {}
                File(u.path!!).appendBytes(byteArrayOf(0))
                SourceIds.checkCheap(ctx, u)
            }
        }
        return generation
    }

    @Test fun aSourceChangedDuringConversionIsNotKept() {
        K75MediaPlatform.addHevc("k75.hevc")
        val u = source()
        val generation = replaceDuringRead(u)
        ensure(u)
        K75MediaPlatform.until("obsolete conversion finished") {
            SourceIds.gen(u) != generation && !ProRes.progress.containsKey(u.toString())
        }
        assertEquals(generation + 1, SourceIds.gen(u))
        assertTrue(made.isEmpty())
        assertNull(ProRes.failures[u.toString()])
        convert(u)
        assertEquals(2, native.opened.get())
    }

    @Test fun refreshQueuesTheReplacementOnce() {
        K75MediaPlatform.addHevc("k75.hevc")
        val u = source()
        replaceDuringRead(u)
        ProRes.onChange = { ensure(u) }
        convert(u)
        assertEquals(2, native.opened.get())
        assertEquals(1, made.size)
        assertNull(ProRes.failures[u.toString()])
    }

    @Test fun changingAFailedSourceAllowsAnImmediateRetry() {
        K75MediaPlatform.addHevc("k75.hevc")
        val u = source()
        SourceIds.validate(ctx, listOf(u), full = false)
        native.info = JSONObject()
        assertTrue(failure(u).contains("no picture"))
        native.info = native.picture()
        File(u.path!!).appendBytes(byteArrayOf(0))
        assertEquals(true, SourceIds.checkCheap(ctx, u))
        assertNull(ProRes.failures[u.toString()])
        convert(u)
    }

    @Test fun exportDoesNotSubstituteTheNewSource() {
        K75MediaPlatform.addHevc("k75.hevc")
        val u = source()
        replaceDuringRead(u)
        val e = assertThrows(IllegalStateException::class.java) {
            K75MediaPlatform.offMain { runBlocking { ProRes.await(ctx, listOf(u)) } }
        }
        K75MediaPlatform.until("worker finished") { ProRes.progress.isEmpty() }
        assertEquals(Str.t(R.string.playback_source_changed_during, u.lastPathSegment!!), e.message)
        assertEquals(1, native.opened.get())
        assertTrue(made.isEmpty())
    }

    @Test fun aReadyFileIsNotConvertedAgain() {
        K75MediaPlatform.addHevc("k75.hevc")
        val u = source()
        convert(u)
        ensure(u)
        convert(source()) // a later job drains the queue without sleeping
        assertEquals(2, native.opened.get())
        assertEquals(2, made.size)
    }

    private fun padded(tenBit: Boolean, stride: Int, expected: List<Int>) {
        K75MediaPlatform.addHevc("k75.pad", tenBit = tenBit)
        K75MediaPlatform.behaviour("k75.pad").also { it.imageFormat = null; it.stride = stride; it.slice = 64; it.inputCapacity = expected[0] * 64 * 3 / 2 }
        convert(source())
        assertEquals(if (tenBit) 10 else 8, native.bits.first())
        assertEquals(setOf(expected), native.layouts.toSet())
        assertEquals(4, native.written.size)
    }

    @Test fun p010WithoutImageUsesStrideAndSliceHeight() =
        padded(true, 192, listOf(192, 192, 4, 4, 12288, 12290))

    @Test fun p010StrideStatedInPixelsIsDoubled() =
        padded(true, 96, listOf(192, 192, 4, 4, 12288, 12290))

    @Test fun nv12WithoutImageUsesStrideAndSliceHeight() =
        padded(false, 96, listOf(96, 96, 2, 2, 6144, 6145))

    private fun twoEncoders(eightLoses: Int) {
        K75MediaPlatform.addHevc("k75.ten"); K75MediaPlatform.addHevc("k75.eight", tenBit = false)
        K75MediaPlatform.behaviour("k75.ten").loses = 2
        K75MediaPlatform.behaviour("k75.eight").apply { imageFormat = K75MediaPlatform.YUV8; loses = eightLoses }
    }

    @Test fun aPictureLostByBothEncodersRefusesTheFile() {
        twoEncoders(eightLoses = 2)
        assertTrue(failure(source()).contains("3 of 4"))
        assertEquals(listOf("k75.ten", "k75.eight"), K75MediaPlatform.codecs.map { it.name })
    }

    @Test fun aPictureLostAtTenBitIsMadeAgainAtEight() {
        twoEncoders(eightLoses = -1)
        convert(source())
        assertEquals(listOf("k75.ten", "k75.eight"), K75MediaPlatform.codecs.map { it.name })
        assertEquals(8, native.bits.last())
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), native.written.map { it.first })
        assertEquals(1, made.size)
    }

    @Test fun aSourceWithoutPicturesIsRefused() {
        K75MediaPlatform.addHevc("k75.hevc")
        native.frames = 0
        assertTrue(failure(source()).contains("no pictures"))
    }

    @Test fun aMissingLastPictureIsNotACompleteCopy() {
        K75MediaPlatform.addHevc("k75.hevc")
        K75MediaPlatform.behaviour("k75.hevc").loses = 3
        assertTrue(failure(source()).contains("3 of 4"))
    }

    @Test fun incompleteAccessUnitsCannotBeMuxedAsWholePictures() {
        K75MediaPlatform.addHevc("k75.hevc")
        K75MediaPlatform.behaviour("k75.hevc").partialAt = 1
        assertTrue(failure(source()).contains("partial"))
        assertEquals(listOf(0L), native.written.map { it.first })
    }

    @Test fun partialOutputRetriesWithACompleteEncoder() {
        K75MediaPlatform.addHevc("k75.ten"); K75MediaPlatform.addHevc("k75.eight", tenBit = false)
        K75MediaPlatform.behaviour("k75.ten").partialAt = 0
        K75MediaPlatform.behaviour("k75.eight").imageFormat = null
        convert(source())
        assertEquals(listOf("k75.ten", "k75.eight"), K75MediaPlatform.codecs.map { it.name })
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), native.written.map { it.first })
    }

    @Test fun matchingCountsAtPrematureEndDoNotMeanTheCopyIsComplete() {
        K75MediaPlatform.addHevc("k75.hevc")
        K75MediaPlatform.behaviour("k75.hevc").endAt = 1
        assertTrue(failure(source()).contains("before"))
        assertEquals(listOf(0L, 40_000L), native.written.map { it.first })
    }

    private fun encoder(): K75MediaBehaviour {
        K75MediaPlatform.addHevc("k75.hevc")
        return K75MediaPlatform.behaviour("k75.hevc")
    }

    @Test fun sourceLostAfterProbeFails() {
        encoder()
        val u = source()
        assertTrue(ProRes.probe(ctx, u))
        assertTrue(File(u.path!!).delete())
        assertTrue(failure(u).isNotBlank())
        assertEquals(0, native.opened.get())
    }

    @Test fun openErrorFails() {
        encoder()
        native.onOpen = { throw java.io.IOException("open broke") }
        assertTrue(failure(source()).contains("open broke"))
    }

    @Test fun zeroWidthFails() {
        encoder()
        native.info.getJSONObject("video").put("width", 0)
        assertEquals(Str.t(R.string.prores_no_encoder, 0, 48), failure(source()))
    }

    @Test fun negativeHeightFails() {
        encoder()
        native.info.getJSONObject("video").put("height", -48)
        assertEquals(Str.t(R.string.prores_no_encoder, 64, -48), failure(source()))
    }

    @Test fun errorWithoutMessageUsesClassName() {
        encoder()
        native.onFrame = { if (it == 1) throw IllegalStateException() }
        assertEquals("IllegalStateException", failure(source()))
    }

    @Test fun noEncoderCanBeOpened() {
        encoder().openError = java.io.IOException("no resources")
        val why = failure(source())
        assertTrue(why, why.contains("no encoder"))
        assertTrue(K75MediaPlatform.codecs.isEmpty())
    }

    @Test fun refusalWithoutAMessageStillReportsTheFormat() {
        encoder().configureError = IllegalArgumentException()
        assertTrue(failure(source()).contains("refused the format"))
    }

    @Test fun codecOutputErrorFails() {
        encoder().apply {
            outputError = IllegalStateException("output broke")
            failAtSample = 1
        }
        assertTrue(failure(source()).contains("output broke"))
    }

    @Test fun errorInFinishLeavesNoFile() {
        encoder()
        native.onFinish = { throw java.io.IOException("finish broke") }
        assertTrue(failure(source()).contains("finish broke"))
    }

    @Test fun cancelInFinishCanBeRecovered() {
        encoder()
        val u = source()
        val reached = java.util.concurrent.atomic.AtomicBoolean()
        native.onFinish = { ProRes.cancel(u); reached.set(true) }
        ensure(u)
        K75MediaPlatform.until("cancelled in finish") {
            reached.get() && native.open.get() == 0 && made.isEmpty() &&
                K75MediaPlatform.codecs.all { it.released }
        }
        assertNull(ProRes.playable(u))
        assertTrue(ProRes.failures.isEmpty())

        native.onFinish = {}
        convert(u)
        assertEquals(1, made.size)
    }

    @Test fun intermediateThatCannotBeRenamedFails() {
        encoder()
        val u = source()
        assertTrue(ProRes.probe(ctx, u))
        val target = File(dir, ProRes.keyOf(u, File(u.path!!).length()) + ".mov")
        assertTrue(target.mkdirs())
        val keep = File(target, "keep").apply { writeText("old") }
        ensure(u)
        K75MediaPlatform.until("failed rename") { ProRes.failures.containsKey(u.toString()) }
        assertTrue(ProRes.failures.getValue(u.toString()).contains("couldn't be saved"))
        assertNull(ProRes.playable(u))
        assertEquals("old", keep.readText())
        assertEquals(listOf(target.name), made)
        assertEquals(0, native.open.get())
    }

    @Test fun unsaveableIndexKeepsTheInMemoryCopyPlayable() {
        encoder()
        val index = File(dir, "index.json")
        assertTrue(index.mkdirs())
        val keep = File(index, "block").apply { writeText("protected") }
        val u = source()
        convert(u)
        assertEquals("protected", keep.readText())
        assertTrue(File(ProRes.playable(u)!!.path!!).isFile)
        assertTrue(ProRes.failures.isEmpty())
    }

    private fun noApv(block: () -> Unit) {
        K75MediaPlatform.addHevc("k75.hevc")
        ProRes.apvDecoderForTest = false
        try { block() } finally { ProRes.apvDecoderForTest = null }
    }

    private fun legacyCopy(): Uri {
        native.info = apv(true)
        val u = source("apv1")
        ProRes.acceptApv(ctx, listOf(u.toString()))
        convert(u)
        ctx.getSharedPreferences("prores_apv", 0).edit().clear().commit()
        val index = File(dir, "index.json")
        val json = JSONObject(index.readText())
        val items = json.getJSONObject("items")
        for (k in items.keys()) items.getJSONObject(k).remove("mark")
        index.writeText(json.toString())
        ProRes.clearForTest()
        ProRes.init(ctx)
        ProRes.apvDecoderForTest = false
        return u
    }

    @Test fun unmarkedApvCopyCountsAsConsent() = noApv {
        val u = legacyCopy()
        val before = requireNotNull(ProRes.playable(u))
        assertTrue(before != u)
        assertTrue(ProRes.probe(ctx, u))
        assertTrue(u.toString() in ctx.getSharedPreferences("prores_apv", 0).getStringSet("accepted", null).orEmpty())
        assertEquals(before, ProRes.playable(u))
        assertTrue(ProRes.apvUndecided(listOf(u)).isEmpty())
        ProRes.clearForTest()
        ProRes.apvDecoderForTest = false
        assertTrue(ProRes.probe(ctx, u))
    }

    @Test fun staleApvCopyIsNoConsent() = noApv {
        val u = legacyCopy()
        val copy = File(ProRes.playable(u)!!.path!!)
        File(u.path!!).appendBytes(byteArrayOf(0, 0, 0, 8) + "free".toByteArray())
        assertFalse(ProRes.probe(ctx, u))
        assertTrue(File(u.path!!).isFile)
        assertFalse(copy.exists())
        assertEquals(listOf(u), ProRes.apvUndecided(listOf(u)))
        assertNull(ProRes.playable(u))
    }

    @Test fun unacceptedApvIsNotConvertedByAwait() = noApv {
        native.info = apv(true)
        val u = source("apv1")
        K75MediaPlatform.offMain { runBlocking { ProRes.await(ctx, listOf(u)) } }
        assertEquals(0, native.opened.get())
        assertNull(ProRes.playable(u))
        assertEquals(listOf(u), ProRes.apvUndecided(listOf(u)))
    }

    @Test fun requeuedApvKeepsItsName() = noApv {
        native.info = apv(false)
        val u = source("apv1")
        ProRes.acceptApv(ctx, listOf(u.toString()))
        failure(u)
        val e = assertThrows(IllegalStateException::class.java) {
            K75MediaPlatform.offMain { runBlocking { ProRes.await(ctx, listOf(u)) } }
        }
        assertTrue(e.message!!.contains("take.mov"))
        native.info = apv(true); messages.clear()
        ProRes.acceptApv(ctx, listOf(u.toString()))
        K75MediaPlatform.offMain { runBlocking { ProRes.await(ctx, listOf(u)) } }
        assertTrue(Str.t(R.string.apv_converting, "take.mov") in messages)
    }

    @Test fun ordinaryReplacementNeverPlaysTheOldApvCopy() = noApv {
        val u = legacyCopy()
        val copy = File(ProRes.playable(u)!!.path!!)
        File(u.path!!).writeBytes(File(source("avc1").path!!).readBytes())
        assertFalse(ProRes.probe(ctx, u))
        assertEquals(u, ProRes.playable(u))
        assertFalse(copy.exists())
        assertFalse(ProRes.isApvSource(u))
    }

    @Test fun explicitChoiceSurvivesAStaleApvCopy() = noApv {
        val u = legacyCopy()
        ProRes.acceptApv(ctx, listOf(u.toString()))
        val copy = File(ProRes.playable(u)!!.path!!)
        File(u.path!!).appendBytes(byteArrayOf(0, 0, 0, 8) + "free".toByteArray())
        assertTrue(ProRes.probe(ctx, u))
        assertFalse(copy.exists())
        assertNull(ProRes.playable(u))
        assertTrue(ProRes.apvUndecided(listOf(u)).isEmpty())
    }

    private fun used(name: String) = K75MediaPlatform.codecs.single { it.name == name }

    @Test fun refusedTenBitFallsBackToEightBit() {
        K75MediaPlatform.addHevc("k75.ten")
        K75MediaPlatform.addHevc("k75.eight", tenBit = false)
        K75MediaPlatform.behaviour("k75.eight").imageFormat = K75MediaPlatform.YUV8
        K75MediaPlatform.behaviour("k75.ten").configureError = IllegalArgumentException("refused")
        convert(source())
        assertEquals(0L, used("k75.ten").inputBytes)
        assertTrue(used("k75.eight").inputBytes > 0)
        assertEquals(8, native.bits.first())
    }

    @Test fun awkwardButValidEncoderStillGivesEveryPicture() {
        K75MediaPlatform.addHevc("k75.odd")
        K75MediaPlatform.behaviour("k75.odd").also {
            it.noInputBuffer = true
            it.inputBusy = 2
            it.csd = "both"
            it.nullEos = true
            it.signals = intArrayOf(
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED,
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
        }
        convert(source())
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), native.written.map { it.first })
        assertEquals(listOf<Byte>(0, 0, 0, 1, 9), native.csd)
        assertTrue(used("k75.odd").refused > 0)
        assertEquals(2, used("k75.odd").signalled)
    }

    @Test fun noImageAndNoBufferNeverPublishesACopy() {
        encoder().apply { noInputBuffer = true; imageFormat = null }
        assertTrue(failure(source()).contains("no input buffer"))
    }
}
