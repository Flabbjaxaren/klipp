package se.gendut.klipp

import android.media.MediaCodec
import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.Snapshot
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The reversed files on disk after a restart, times read back to the original, a source that can't be read, and the PCM. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageReversalsTest {
    private val ctx = RuntimeEnvironment.getApplication()
    /** The folder is found once per process: put back as it was. */
    private val folder = Reversals::class.java.getDeclaredField("dir").apply { isAccessible = true }
    private var folderWas: Any? = null
    private val messageWas = Reversals.onMessage
    private lateinit var dir: File

    @Before fun setUp() {
        folderWas = folder.get(null)
        Reversals.clearForTest()
        folder.set(null, null)
        Reversals.init(ctx)
        dir = folder.get(null) as File
    }

    @After fun tearDown() {
        Reversals.onMessage = messageWas
        Reversals.clearForTest(); MediaProbe.clearForTest()
        folder.set(null, folderWas)
        dir.deleteRecursively()
    }

    private fun restart() { Reversals.clearForTest(); folder.set(null, null); Reversals.init(ctx) }
    private fun file(name: String) = File(dir, name).apply { writeBytes(ByteArray(8)) }
    private fun entry(uri: String, a: Double, b: Double, video: String?, audio: String?) =
        JSONObject().put("uri", uri).put("a", a).put("b", b).put("video", video ?: JSONObject.NULL).put("audio", audio ?: JSONObject.NULL)
    private fun index(vararg e: JSONObject) = File(dir, "index7.json").writeText(JSONArray(e.toList()).toString())
    private fun clip(stream: Int = 0) = ClipSnap(5, 1, "a", 0.0, 3.0, 5.0, 1.0, null, reverse = true, audioStream = stream)

    // ------------------------------------------------------------------ the index

    @Test fun aRestartFindsTheReversedFilesThatAreStillThere() {
        file("v.mp4"); file("a.wav"); file("only.wav")
        index(entry("content://gone", 0.0, 9.0, "gone.mp4", null), entry(URI, 4.0, 9.0, "v.mp4", "a.wav"), entry("content://sound", 0.0, 2.0, null, "only.wav"))
        restart()
        assertTrue(Reversals.any)
        // (the entry without its file takes no number)
        assertEquals("v.mp4", Reversals.uriOf(-2)!!.lastPathSegment)
        assertEquals("a.wav", Reversals.uriOf(-3)!!.lastPathSegment)
        assertNull("a sound file has no picture", Reversals.uriOf(-4))
        assertEquals("only.wav", Reversals.uriOf(-5)!!.lastPathSegment)
        assertNull(Reversals.uriOf(-6)); assertNull("a project item", Reversals.uriOf(1))
    }

    @Test fun anEntryWithoutStreamOrGenerationIsTheFirstStreams() {
        file("v.mp4"); file("a.wav")
        index(entry(URI, 4.0, 9.0, "v.mp4", "a.wav"))
        restart()
        // (says which file item 1 plays; the range is elsewhere)
        Reversals.putForTest(1, URI, 100.0, 101.0, File(dir, "x.mp4"), null)
        val first = Reversals.rewrite(clip(), audio = true)
        assertFalse(first.reverse); assertTrue(first.reversedFile)
        assertEquals(1.0, first.sourceIn, 1e-9) // 9 − 8
        assertEquals("a.wav", Reversals.uriOf(first.item)!!.lastPathSegment)
        val second = clip(stream = 1)
        assertSame("another microphone", second, Reversals.rewrite(second, audio = true))
    }

    @Test fun filesFromAnOlderIndexAreThrownAway() {
        val old = file("old.mp4")
        File(dir, "index6.json").writeText("[]")
        restart()
        assertFalse(old.exists()); assertFalse(File(dir, "index6.json").exists())
        assertFalse(Reversals.any)
    }

    @Test fun aDamagedIndexGivesNothingAndDeletesNothing() {
        val f = file("v.mp4")
        File(dir, "index7.json").writeText("[{\"uri\":")
        restart()
        assertFalse(Reversals.any); assertTrue(f.exists())
    }

    // ------------------------------------------------------------------ clips and times

    @Test fun timesInAReversedFileAreReadBackToTheOriginal() {
        Reversals.putForTest(1, URI, 4.0, 9.0, File("v.mp4"), File("a.wav"))
        assertEquals(8.0, Reversals.originalTime(-2, 1.0), 1e-9)
        assertEquals(6.5, Reversals.originalTime(-3, 2.5), 1e-9)
        assertEquals("the original itself", 2.5, Reversals.originalTime(1, 2.5), 0.0)
        assertEquals("a file not known", 2.5, Reversals.originalTime(-99, 2.5), 0.0)
    }

    @Test fun aFreezeFrameOrAForwardClipIsLeftAsItIs() {
        Reversals.putForTest(1, URI, 4.0, 9.0, File("v.mp4"), null)
        for (c in listOf(clip().copy(hold = 6.0), clip().copy(reverse = false))) assertSame(c, Reversals.rewrite(c, audio = false))
        assertFalse(Reversals.rewrite(clip(), audio = false).reverse)
    }

    // ------------------------------------------------------------------ a source that can't be read

    @Test fun theExportStopsWhenAReversedClipsFileCantBeRead() {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("clips").getJSONObject(1).put("reverse", true)
        val missing = Uri.fromFile(File(dir, "media-coverage-missing.mp4"))
        val said = ArrayList<String>()
        Reversals.onMessage = { said += it }
        val e = assertThrows(IllegalStateException::class.java) { runBlocking { Reversals.await(ctx, Snapshot.parse(o)) { missing } } }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(said.toString(), Str.t(R.string.reversals_failed, e.message!!) in said)
        assertFalse("nothing half-made is played", Reversals.any)
        assertEquals("nothing half-made is left", emptyList<String>(), dir.list()!!.toList())
    }

    // ------------------------------------------------------------------ PCM

    /** Takes every sample offered, then says a format and gives [out] as its one block. */
    private class Decoder(private val out: ByteArray, private val float: Boolean) : Reversals.PcmDecoder {
        val queued = ArrayList<Pair<Long, Int>>()
        private var ended = false
        private var said = false
        override fun dequeueInputBuffer(timeoutUs: Long) = 0
        override fun inputBuffer(index: Int): ByteBuffer = ByteBuffer.allocate(16)
        override fun queueInputBuffer(index: Int, size: Int, timeUs: Long, flags: Int) {
            queued += timeUs to flags
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
        }
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            if (!ended) return MediaCodec.INFO_TRY_AGAIN_LATER
            if (!said) { said = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
            info.set(0, out.size, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return 0
        }
        override fun outputFormat() = Triple(1000, 1, float)
        override fun outputMask() = 4
        override fun outputBuffer(index: Int): ByteBuffer = ByteBuffer.wrap(out)
        override fun releaseOutputBuffer(index: Int) {}
    }

    /** One-byte samples a millisecond apart. */
    private class Samples(private val count: Int) : Reversals.PcmSource {
        private var i = 0
        override fun readSampleData(buf: ByteBuffer) = if (i < count) 1 else -1
        override val sampleTime get() = if (i < count) i * 1000L else -1L
        override fun advance() { i++ }
    }

    @Test fun floatSoundIsWrittenAs16BitsWithinFullScale() {
        val f = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder()).apply { for (v in listOf(2f, -2f, 0.5f, 0f)) putFloat(v) }.array()
        val os = ByteArrayOutputStream()
        val masks = ArrayList<Int>()
        // the decoder's own rate and channels hold, not the file's (44100, 2)
        assertEquals(1000 to 1, Reversals.drainPcm(Decoder(f, float = true), Samples(0), 0, 4000, 44_100, 2, os, onMask = { masks += it }))
        val s = ByteBuffer.wrap(os.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(listOf<Short>(32767, -32767, 16383, 0), List(s.remaining()) { s.get() })
        assertEquals(listOf(4), masks)
    }

    @Test fun nothingPastTheRangeIsGivenToTheDecoder() {
        val dec = Decoder(ByteArray(0), float = false)
        val os = ByteArrayOutputStream()
        Reversals.drainPcm(dec, Samples(10), 0, 2500, 1000, 1, os)
        assertEquals(listOf(0L to 0, 1000L to 0, 2000L to 0, 0L to MediaCodec.BUFFER_FLAG_END_OF_STREAM), dec.queued)
        assertEquals("silence for the range's two whole frames", 4, os.size())
    }

    @Test fun aHalfFrameAtTheEndIsLeftOutOfTheReversedSound() {
        val raw = file("a.raw").apply { writeBytes(byteArrayOf(1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 99)) }
        val wav = File(dir, "a.wav")
        Reversals.writeReversedWav(raw, wav, 48_000, 2)
        val out = wav.readBytes()
        assertArrayEquals(byteArrayOf(5, 5, 6, 6, 3, 3, 4, 4, 1, 1, 2, 2), out.copyOfRange(44, out.size))
        assertEquals("the header counts whole frames", 12, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
    }

    private companion object { const val URI = "content://media-coverage/reversed" }
}
