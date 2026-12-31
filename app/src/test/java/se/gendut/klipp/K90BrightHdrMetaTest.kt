package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** What Android's extractor says about the file of a test: its tracks and the first sample. */
object K90BrightReader {
    var mimes: List<String?> = emptyList()
    var sample: ByteArray? = null
    var refuses = false
    var opened = 0
    var released = 0
    var selected = -1
    fun reset() { mimes = emptyList(); sample = null; refuses = false; opened = 0; released = 0; selected = -1 }
}

@Implements(MediaExtractor::class)
class K90BrightExtractorShadow {
    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) {
        K90BrightReader.opened++
        if (K90BrightReader.refuses) throw IOException("Failed to instantiate extractor.")
    }
    @Implementation fun getTrackCount(): Int = K90BrightReader.mimes.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = MediaFormat().apply { K90BrightReader.mimes[index]?.let { setString(MediaFormat.KEY_MIME, it) } }
    @Implementation fun selectTrack(index: Int) { K90BrightReader.selected = index }
    @Implementation fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        val s = K90BrightReader.sample ?: return -1
        // (as Android does: the buffer's position and limit are the sample's)
        buffer.clear(); buffer.position(offset); buffer.put(s); buffer.position(offset); buffer.limit(offset + s.size)
        return s.size
    }
    @Implementation fun release() { K90BrightReader.released++ }
}

/** A provider that has the document but gives no descriptor for it. */
class K90BrightNoFile : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** HDR10's metadata from files as they come: every way a box says its size, damaged ones, and the SEI when there are no boxes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90BrightExtractorShadow::class])
class K90BrightHdrMetaTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        K90BrightReader.reset()
        K75PropsDocuments.docs.clear()
        Robolectric.buildContentProvider(K75PropsDocuments::class.java).create(K75PropsDocuments.AUTHORITY)
    }

    @After fun tearDown() { K90BrightReader.reset(); K75PropsDocuments.docs.clear() }

    // ---------------------------------------------------------------- bytes

    private fun int(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun long(v: Long) = ByteBuffer.allocate(8).putLong(v).array()
    private fun shorts(vararg v: Int) = ByteBuffer.allocate(v.size * 2).also { b -> v.forEach { b.putShort(it.toShort()) } }.array()
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun box(type: String, body: ByteArray) = int(body.size + 8) + type.toByteArray() + body

    private val screen = intArrayOf(13250, 34500, 7500, 3000, 34000, 16000, 15635, 16450)
    private fun mdcv(primaries: IntArray = screen, max: Int = 10_000_000, min: Int = 50) = shorts(*primaries) + int(max) + int(min)
    private fun clli(cll: Int = 1000, fall: Int = 400) = shorts(cll, fall)
    private val light = box("clli", clli())
    private val ftyp = box("ftyp", "isom".toByteArray() + int(0))

    private var files = 0
    private fun read(file: ByteArray): HdrMeta.Static? {
        val name = "k90-bright-${files++}.mp4"
        K75PropsDocuments.docs[name] = K75PropsDocuments.Doc(name, File(ctx.cacheDir, name).apply { writeBytes(file) })
        return HdrMeta.read(ctx, Uri.parse("content://${K75PropsDocuments.AUTHORITY}/document/$name"))
    }

    /** An SEI message: the type and the size in steps of 255. */
    private fun message(type: Int, body: ByteArray): ByteArray {
        fun coded(n: Int) = ByteArray(n / 255) { -1 } + bytes(n % 255)
        return coded(type) + coded(body.size) + body
    }

    /** A NAL unit of [type] with emulation prevention, as an encoder writes it. */
    private fun nal(payload: ByteArray, type: Int = 39): ByteArray {
        val o = ByteArrayOutputStream(); var zeros = 0
        for (b in payload) {
            val v = b.toInt() and 255
            if (zeros >= 2 && v <= 3) { o.write(3); zeros = 0 }
            o.write(v); zeros = if (v == 0) zeros + 1 else 0
        }
        return bytes(type shl 1, 1) + o.toByteArray()
    }
    private val end = bytes(0x80)
    private val start = bytes(0, 0, 0, 1)
    private fun sei(vararg messages: ByteArray) = nal(messages.fold(ByteArray(0)) { a, b -> a + b } + end)

    // ---------------------------------------------------------------- the file's boxes

    @Test fun theMovieBoxIsFoundHoweverTheBoxesSayTheirSize() {
        val moov = box("moov", light)
        val media = ByteArray(40) { 0x55 }
        val files = mapOf(
            "at the front" to ftyp + moov + box("mdat", media),
            "at the end" to ftyp + box("mdat", media) + moov,
            "after a 64-bit media box" to ftyp + int(1) + "mdat".toByteArray() + long(16L + media.size) + media + moov,
            "itself 64-bit" to ftyp + int(1) + "moov".toByteArray() + long(16L + light.size) + light,
            "to the end of the file" to ftyp + int(0) + "moov".toByteArray() + light,
        )
        for ((name, f) in files) {
            val h = read(f)
            assertEquals(name, 1000, h?.maxCll)
            assertEquals(name, 400, h?.maxFall)
        }
        assertEquals("the extractor isn't needed", 0, K90BrightReader.opened)
    }

    @Test fun aDamagedOrEmptyFileHasNoMetadataAndEndsTheWalk() {
        val moov = box("moov", light)
        val files = mapOf(
            "empty" to ByteArray(0),
            "shorter than a box" to bytes(0, 0, 0),
            "no movie box" to ftyp + box("mdat", ByteArray(20)),
            "a movie box without them" to ftyp + box("moov", box("mvhd", ByteArray(40))),
            "a box smaller than its header" to int(7) + "free".toByteArray() + moov,
            "a 64-bit size cut off" to ftyp + int(1) + "mdat".toByteArray() + int(0),
            "a negative 64-bit size" to int(1) + "mdat".toByteArray() + long(-16) + moov,
            "media to the end of the file" to int(0) + "mdat".toByteArray() + moov,
            "media past the end of the file" to int(5000) + "mdat".toByteArray() + moov,
            // (not read into memory: 32 MB is the limit)
            "a huge movie box" to ftyp + int((32 shl 20) + 1) + "moov".toByteArray() + light,
        )
        for ((name, f) in files) assertNull(name, read(f))
        assertEquals("each was then tried with the extractor", files.size, K90BrightReader.opened)
        assertEquals(files.size, K90BrightReader.released)
    }

    @Test fun oneBoxAloneIsEnoughAndZeroMeansNotGiven() {
        val l = HdrMeta.boxes(box("moov", light))!!
        assertNull(l.primaries); assertNull(l.gamut); assertNull(l.maxNits); assertNull(l.minNits)
        assertEquals(1000 to 400, l.maxCll to l.maxFall)
        val m = HdrMeta.boxes(box("moov", box("mdcv", mdcv())))!!
        assertArrayEquals(screen, m.primaries)
        assertEquals(1000.0, m.maxNits!!, 1e-9); assertEquals(0.005, m.minNits!!, 1e-9)
        assertNull(m.maxCll); assertNull(m.maxFall)
        val zero = HdrMeta.boxes(box("moov", box("clli", clli(0, 0))))!!
        assertNull(zero.maxCll); assertNull(zero.maxFall)
        val half = HdrMeta.boxes(box("moov", box("clli", clli(65535, 0))))!!
        assertEquals("unsigned", 65535, half.maxCll); assertNull(half.maxFall)
        assertEquals("unsigned", 429_496.7295, HdrMeta.boxes(box("moov", box("mdcv", mdcv(max = -1))))!!.maxNits!!, 1e-6)
    }

    @Test fun textThatLooksLikeABoxIsNotOne() {
        // names in the file's own metadata, and a box of the right name too small for its values, before the real one
        val names = box("name", "m md mdc mdcx mxcv cl cll clix".toByteArray())
        val small = box("mdcv", ByteArray(10)) + box("clli", ByteArray(2))
        assertNull(HdrMeta.boxes(box("moov", names + small + ByteArray(40))))
        val h = HdrMeta.boxes(box("moov", names + small + box("mdcv", mdcv()) + light))!!
        assertEquals(1000.0, h.maxNits!!, 1e-9)
        assertEquals(1000, h.maxCll)
        assertNull("too short to hold one", HdrMeta.boxes(ByteArray(6)))
    }

    @Test fun theScreensColoursAreNamedOnlyWhenTheyMatch() {
        fun gamut(p: IntArray) = HdrMeta.boxes(box("moov", box("mdcv", mdcv(p))))!!.gamut
        val a = intArrayOf(13250, 34500, 7500, 3000, 34000, 16000, 15635, 16450)
        val b = intArrayOf(8500, 39850, 6550, 2300, 35400, 14600, 15635, 16450)
        val sdr = intArrayOf(15000, 30000, 7500, 3000, 32000, 16500, 15635, 16450)
        assertEquals("BT.709", gamut(sdr))
        assertEquals("Display P3 (DCI-P3 D65)", gamut(a))
        assertEquals("BT.2020", gamut(b))
        assertEquals("Display P3 (DCI-P3 D65)", gamut(a.copyOf().also { it[6] += 50; it[7] -= 50 }))
        assertEquals("P3", gamut(a.copyOf().also { it[6] = 15700; it[7] = 17550 }))
        assertEquals("P3", gamut(a.copyOf().also { it[7] += 51 }))
        for (p in listOf(a, b, sdr)) {
            assertEquals("rounded by the camera", gamut(p), gamut(p.copyOf().also { it[0] += 50; it[5] -= 50 }))
            assertNull("one value too far off", gamut(p.copyOf().also { it[5] -= 51 }))
        }
        assertNull(gamut(IntArray(8)))
    }

    // ---------------------------------------------------------------- the first frame's SEI

    @Test fun withoutBoxesTheFirstHevcFrameIsRead() {
        K90BrightReader.mimes = listOf(null, "audio/mp4a-latm", "video/hevc", "video/hevc")
        K90BrightReader.sample = start + sei(message(137, mdcv()), message(144, clli())) + start + bytes(0x26, 1, 0xAF)
        val h = read(ftyp + box("mdat", ByteArray(8)))!!
        assertEquals(1000.0, h.maxNits!!, 1e-9)
        assertEquals(1000 to 400, h.maxCll to h.maxFall)
        assertEquals("the first picture track", 2, K90BrightReader.selected)
        assertEquals(1, K90BrightReader.released)
        val bt2020 = intArrayOf(8500, 39850, 6550, 2300, 35400, 14600, 15635, 16450)
        assertEquals("BT.2020", HdrMeta.sei(start + sei(message(137, mdcv(bt2020))))!!.gamut)
        // the boxes go first when both are there
        assertEquals(300, read(box("moov", box("clli", clli(300, 100))))!!.maxCll)
        assertEquals(1, K90BrightReader.opened)
    }

    @Test fun aFileTheProviderGivesNoDescriptorForIsStillReadByTheExtractor() {
        Robolectric.buildContentProvider(K90BrightNoFile::class.java).create("se.gendut.klipp.k90.nofile")
        val uri = Uri.parse("content://se.gendut.klipp.k90.nofile/document/1")
        assertNull(HdrMeta.read(ctx, uri))
        K90BrightReader.mimes = listOf("video/hevc")
        K90BrightReader.sample = start + sei(message(144, clli()))
        assertEquals(1000, HdrMeta.read(ctx, uri)?.maxCll)
        // a document that is gone
        assertEquals(1000, HdrMeta.read(ctx, Uri.parse("content://${K75PropsDocuments.AUTHORITY}/document/gone"))?.maxCll)
    }

    @Test fun theExtractorIsReleasedHoweverTheReadEnds() {
        val setups = listOf<Pair<String, () -> Unit>>(
            "no HEVC" to { K90BrightReader.mimes = listOf("video/avc", null) },
            "no sample" to { K90BrightReader.mimes = listOf("video/hevc") },
            "an empty sample" to { K90BrightReader.mimes = listOf("video/hevc"); K90BrightReader.sample = ByteArray(0) },
            "a frame without SEI" to { K90BrightReader.mimes = listOf("video/hevc"); K90BrightReader.sample = start + bytes(0x26, 1, 0xAF, 5) },
            "a file it can't open" to { K90BrightReader.refuses = true },
        )
        for ((name, setup) in setups) {
            K90BrightReader.reset(); setup()
            assertNull(name, read(ftyp))
            assertEquals(name, 1 to 1, K90BrightReader.opened to K90BrightReader.released)
        }
    }

    @Test fun otherMessagesAreSteppedOverByTheirFullSize() {
        val light = message(144, clli())
        // types and sizes past 255, a payload type 128 (the end marker's byte, but not at the end), and a type that is
        // 255 + 137: not the mastering display
        val before = message(260, ByteArray(300) { 0x11 }) + message(128, bytes(1, 2)) + message(255 + 137, mdcv(max = 1))
        val h = HdrMeta.sei(start + sei(before, message(137, mdcv()), light))!!
        assertEquals(1000.0, h.maxNits!!, 1e-9)
        assertEquals(1000, h.maxCll)
        // no end marker: the last message counts all the same
        assertEquals(1000, HdrMeta.sei(start + nal(light))!!.maxCll)
        // in two NAL units, one each
        val two = HdrMeta.sei(start + sei(message(137, mdcv())) + start + sei(light))!!
        assertNotNull(two.primaries); assertEquals(400, two.maxFall)
    }

    @Test fun aCutMessageGivesNothingAndKeepsWhatCameBefore() {
        val cut = mapOf(
            "a type without a size" to bytes(137),
            "a type that never ends" to bytes(255, 255),
            "a size that never ends" to bytes(137, 255),
            "longer than what is left" to bytes(137, 24) + ByteArray(10) { 9 },
            "a mastering display too short" to message(137, ByteArray(23) { 9 }),
            "light levels too short" to message(144, ByteArray(3) { 9 }),
        )
        for ((name, m) in cut) {
            assertNull(name, HdrMeta.sei(start + nal(m)))
            val h = HdrMeta.sei(start + nal(message(144, clli()) + m))
            assertEquals(name, 1000, h?.maxCll)
            assertNull(name, h?.primaries)
        }
    }

    @Test fun startCodesOfBothLengthsAndPaddingAreRead() {
        val unit = sei(message(144, clli()))
        val short = bytes(0, 0, 1)
        assertEquals(1000, HdrMeta.sei(short + unit)?.maxCll)
        // other NAL units, an empty one, one with only its header, zeros before the next start code
        assertEquals(1000, HdrMeta.sei(start + bytes(0x40, 1, 12) + bytes(0, 0, 0) + short + short + bytes(0x4e, 1) + short + unit + bytes(0, 0))?.maxCll)
        // a suffix SEI (type 40) isn't where the metadata is
        assertNull(HdrMeta.sei(start + nal(message(144, clli()) + end, type = 40)))
    }

    @Test fun lengthPrefixedUnitsAreReadUpToTheFirstBadLength() {
        val unit = sei(message(144, clli()))
        assertEquals(1000, HdrMeta.sei(int(3) + bytes(0x40, 1, 12) + int(unit.size) + unit)?.maxCll)
        // long units: their length's bytes aren't a start code
        for (filler in listOf(600, 70_000)) {
            val long = sei(message(4, ByteArray(filler) { 0x11 }), message(144, clli()))
            assertTrue(long.size > filler)
            assertEquals("$filler bytes before it", 1000, HdrMeta.sei(int(long.size) + long)?.maxCll)
        }
        // a length of zero or past the end: nothing after it is read, what came before is kept
        for (bad in listOf(0, 5000, -5)) {
            assertNull("length $bad", HdrMeta.sei(int(bad) + unit))
            assertEquals("length $bad", 1000, HdrMeta.sei(int(unit.size) + unit + int(bad) + bytes(1, 2))?.maxCll)
        }
        for (tiny in listOf(ByteArray(0), bytes(0, 0, 1), bytes(0, 0, 1, 0x4e))) assertNull(HdrMeta.sei(tiny))
    }
}
