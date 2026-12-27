package se.gendut.klipp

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
    @Volatile var onFrame: (Int) -> Unit = {}
    @Volatile var csd = listOf<Byte>()
    @Volatile private var out: File? = null
    @Volatile private var next = 0
    val open = AtomicInteger()
    val opened = AtomicInteger()
    val prepared = CopyOnWriteArrayList<Prepared>()
    val bits = CopyOnWriteArrayList<Int>()
    val written = CopyOnWriteArrayList<Pair<Long, Boolean>>()

    fun reset() {
        loadError = null; info = picture(); frames = 4; onFrame = {}; csd = emptyList(); out = null; next = 0
        open.set(0); opened.set(0); prepared.clear(); bits.clear(); written.clear()
    }

    fun picture(codec: String = "prores", vararg audio: JSONObject): JSONObject = JSONObject().put("durationUs", 160_000)
        .put("video", JSONObject().put("codec", codec).put("width", 64).put("height", 48).put("fpsNum", 25).put("fpsDen", 1))
        .put("audio", JSONArray(audio.toList()))

    fun sound(index: Int, codec: String, channels: Int, rate: Int = 48_000): JSONObject =
        JSONObject().put("index", index).put("codec", codec).put("channels", channels).put("rate", rate).put("decodable", codec.startsWith("pcm"))

    fun begin(): Long { open.incrementAndGet(); next = 0; written.clear(); return opened.incrementAndGet().toLong() }
    fun prepare(path: String, p: Prepared) { out = File(path).apply { writeText("begun") }; prepared += p }
    fun read(b: Int): Long { val i = next++; onFrame(i); bits += b; return if (i < frames) i * 40_000L else -1L }
    fun finish() { out!!.writeText("intermediate of ${written.size} pictures") }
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
        K75MediaPlatform.until("$u is converted: ${ProRes.failures}") { ProRes.statusOf(u) == ProRes.Status.Ready && ProRes.progress.isEmpty() }
        assertEquals(0, native.open.get())
        assertTrue(K75MediaPlatform.codecs.all { it.released })
    }

    private fun failure(u: Uri): String {
        ensure(u)
        K75MediaPlatform.until("$u has failed") { ProRes.failures.containsKey(u.toString()) }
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
}
