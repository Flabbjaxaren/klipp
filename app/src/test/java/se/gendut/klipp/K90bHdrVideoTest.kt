package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.VideoHdr
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** MP4 / QuickTime boxes, byte by byte. */
internal object K90bHdrBoxes {
    fun int(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
    fun shorts(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 2).also { b -> v.forEach { b.putShort(it.toShort()) } }.array()
    fun join(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { a, b -> a + b }
    fun box(type: String, vararg body: ByteArray): ByteArray = join(*body).let { int(it.size + 8) + type.toByteArray(Charsets.US_ASCII) + it }
    /** The same with its length in 64 bits. */
    fun longBox(type: String, body: ByteArray): ByteArray =
        int(1) + type.toByteArray(Charsets.US_ASCII) + ByteBuffer.allocate(8).putLong(body.size + 16L).array() + body
    /** A box whose length is 0: to the end of the file. */
    fun openBox(type: String, body: ByteArray): ByteArray = int(0) + type.toByteArray(Charsets.US_ASCII) + body

    fun colr(transfer: Int, type: String = "nclx", primaries: Int = 9, matrix: Int = 9, full: Boolean = false): ByteArray =
        box("colr", type.toByteArray(Charsets.US_ASCII), shorts(primaries, transfer, matrix), if (type == "nclx") byteArrayOf(if (full) 0x80.toByte() else 0) else ByteArray(0))
}

/** A cloud folder: a film it can't hand over right now is no descriptor at all. */
class K90bHdrCloud : ContentProvider() {
    companion object { @Volatile var film: File? = null }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = film?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
}

/** What the media picker's tags read from a file: the phone's reader first, then the file's own boxes, whole or damaged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90bHdrVideoTest {
    @get:Rule val folder = TemporaryFolder()
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val hlg = VideoHdr.Kind.HLG
    private val pq = VideoHdr.Kind.PQ

    @Before fun setUp() { SourceIds.resetForTest(); K90bHdrCloud.film = null }
    @After fun tearDown() { SourceIds.resetForTest(); K90bHdrCloud.film = null }

    private fun int(v: Int) = K90bHdrBoxes.int(v)
    private fun box(type: String, vararg body: ByteArray) = K90bHdrBoxes.box(type, *body)
    private fun colr(transfer: Int, type: String = "nclx") = K90bHdrBoxes.colr(transfer, type)
    private fun moov(vararg body: ByteArray) = box("moov", box("mvhd", ByteArray(100)), *body)

    private fun file(name: String, vararg parts: ByteArray): File = folder.newFile(name).apply { outputStream().use { o -> parts.forEach(o::write) } }
    private fun of(f: File) = VideoHdr.of(ctx, Uri.fromFile(f))
    private fun extra(f: File) = VideoHdr.extra(ctx, Uri.fromFile(f))
    private fun File.reads(vararg tracks: MediaFormat) = apply { for (t in tracks) ShadowMediaExtractor.addTrack(DataSource.toDataSource(ctx, Uri.fromFile(this)), t, ByteArray(0)) }
    private fun video(transfer: Int? = null) = MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply { transfer?.let { setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) } }
    private val sound get() = MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2)

    // ---------------------------------------------------------------- the transfer

    @Test fun thePhonesReaderDecidesAndTheFilesOwnBoxFillsIn() {
        // (a timecode track has no type the reader knows; it comes before the picture in a camera's MOV)
        assertEquals("the reader before the box", hlg, of(file("a.mov", moov(colr(16))).reads(sound, MediaFormat(), video(MediaFormat.COLOR_TRANSFER_HLG))))
        assertEquals(pq, of(file("b.mp4", moov()).reads(video(MediaFormat.COLOR_TRANSFER_ST2084))))
        assertEquals("the reader doesn't say", pq, of(file("c.mov", moov(colr(16, "nclc"))).reads(video())))
        assertNull("SDR", of(file("d.mp4", moov(colr(1))).reads(video(MediaFormat.COLOR_TRANSFER_SDR_VIDEO))))
        assertNull("sound only", of(file("e.m4a", moov()).reads(sound)))
    }

    @Test fun anAnswerIsKeptForTheFilesContentBothHdrAndSdr() {
        val hdr = file("hdr.mov", moov(colr(18))); val sdr = file("sdr.mov", moov(colr(1)))
        assertEquals(hlg, of(hdr)); assertNull(of(sdr))
        for (f in listOf(hdr, sdr)) f.writeBytes(moov(colr(16)))
        assertEquals("not read again", hlg, of(hdr))
        assertNull("SDR is an answer too", of(sdr))
    }

    @Test fun aFilmThatCannotBeOpenedYetIsReadAgain() {
        Robolectric.setupContentProvider(K90bHdrCloud::class.java, "klipp.k90b.cloud")
        val u = Uri.parse("content://klipp.k90b.cloud/film.mov")
        val nothing = VideoHdr.Extra(dolby = false, xiaomiLog = false)
        assertNull(VideoHdr.of(ctx, u))
        assertEquals(nothing, VideoHdr.extra(ctx, u))
        K90bHdrCloud.film = file("cloud.mov", moov(colr(18), box("dvvC", ByteArray(24))))
        assertEquals("not kept as SDR", hlg, VideoHdr.of(ctx, u))
        assertEquals(nothing.copy(dolby = true), VideoHdr.extra(ctx, u))
        K90bHdrCloud.film = null
        assertEquals("known now", nothing.copy(dolby = true), VideoHdr.extra(ctx, u))
    }

    @Test fun theMovieBoxIsFoundWhereverItLies() {
        // every film holds a PQ colour box among its samples: only its description counts
        val ftyp = box("ftyp", "qt  ".toByteArray(), int(0))
        val samples = colr(16)
        val whole = moov(colr(18))
        val films = mapOf(
            "after the samples" to listOf(box("mdat", samples), whole),
            "after samples with a 64-bit length" to listOf(K90bHdrBoxes.longBox("mdat", samples), whole),
            "before the maker's own box" to listOf(box("mdat", samples), whole, box("uuid", ByteArray(40))),
            "to the end of the file" to listOf(box("mdat", samples), K90bHdrBoxes.openBox("moov", colr(18))),
            "a copy that stopped inside it" to listOf(box("mdat", samples), int(5_000) + whole.copyOfRange(4, whole.size)),
        )
        for ((i, f) in films.entries.withIndex()) assertEquals(f.key, hlg, of(file("$i.mov", ftyp, *f.value.toTypedArray())))
    }

    @Test fun withoutAMovieBoxToFollowTheFilesEndsAreRead() {
        val far = ByteArray(600_000)
        val films = mapOf(
            "no movie box, a small last box" to listOf(box("meta", colr(18)), box("free")),
            "a 64-bit length cut off by the end" to listOf(box("meta", colr(18)), int(1) + "mdat".toByteArray()),
            "an impossible length, the description at the end" to listOf(int(4) + "junk".toByteArray(), far, moov(colr(18))),
            "an impossible length, the description at the start" to listOf(box("meta", colr(18)), int(7) + "junk".toByteArray(), far),
            "a recording never closed" to listOf(K90bHdrBoxes.openBox("mdat", far), moov(colr(18))),
        )
        for ((i, f) in films.entries.withIndex()) assertEquals(f.key, hlg, of(file("$i.mov", *f.value.toTypedArray())))
    }

    @Test fun theTenThousandthBoxIsTheLastOneSearched() {
        val empty = box("free")
        val free = ByteArray(empty.size * 9998) { empty[it % empty.size] }
        assertEquals(pq, of(file("moov-is-box-10000.mov", box("meta", colr(18)), free, moov(colr(16)))))
        assertEquals(hlg, of(file("moov-is-box-10001.mov", box("meta", colr(18)), free, empty, moov(colr(16)))))
    }

    @Test fun aHugeMovieBoxIsNotReadWhole() {
        // 9 MB of description (a sparse file): only its ends are read, and a colour box between them isn't found
        fun huge(name: String, at: Int): File {
            val size = 9 * 1024 * 1024
            return folder.newFile(name).also { f -> RandomAccessFile(f, "rw").use {
                it.setLength(size.toLong()); it.write(int(size) + "moov".toByteArray())
                it.seek(at.toLong()); it.write(colr(18))
            } }
        }
        assertEquals(hlg, of(huge("end.mov", 9 * 1024 * 1024 - 200)))
        assertEquals(hlg, of(huge("start.mov", 200)))
        assertNull(of(huge("middle.mov", 4 * 1024 * 1024)))
    }

    @Test fun onlyAColourBoxWithNumbersNamesTheTransfer() {
        val icc = box("colr", "prof".toByteArray(), ByteArray(40))
        assertEquals("past an ICC profile", hlg, VideoHdr.colr(icc + colr(18)))
        assertNull(VideoHdr.colr(icc))
        assertEquals("past words that begin like it", pq, VideoHdr.colr("cab com cold colr".toByteArray() + ByteArray(8) + colr(16, "nclc")))
        assertNull("the first one that says decides", VideoHdr.colr(colr(1) + colr(18)))
        assertNull("cut inside its numbers", VideoHdr.colr(colr(18).copyOf(17)))
        assertNull(VideoHdr.colr(ByteArray(0)))
    }

    // ---------------------------------------------------------------- the maker's metadata

    private val log = "com.xiaomi.record_log"
    private fun key(name: String, length: Int = name.length + 8) = int(length) + "mdta".toByteArray() + name.toByteArray()
    private fun keys(vararg k: ByteArray, count: Int = k.size) = box("keys", int(0), int(count), *k)
    private fun data(vararg v: Int, type: String = "data") = box(type, int(21), int(0), ByteArray(v.size) { v[it].toByte() })
    private fun item(index: Int, data: ByteArray, length: Int = data.size + 8) = int(length) + int(index) + data

    @Test fun aWholeNumberIsReadByItsKey() {
        val two = keys(key("com.android.version"), key(log))
        val version = item(1, data(0x31, 0x35))
        for ((bytes, value) in listOf(intArrayOf(1) to 1, intArrayOf(1, 2) to 0x102, intArrayOf(0, 0, 0, 200) to 200, intArrayOf(1, 2, 3, 4, 5) to 0x1020304))
            assertEquals(value, VideoHdr.mdtaValue(two + box("ilst", version, item(2, data(*bytes))), log))
        assertNull("another key", VideoHdr.mdtaValue(two + box("ilst", version), "com.xiaomi.other"))
        assertNull("no value for it", VideoHdr.mdtaValue(two + box("ilst", version), log))
        assertNull("no values", VideoHdr.mdtaValue(two, log))
        assertNull("no keys", VideoHdr.mdtaValue(box("ilst", version), log))
    }

    @Test fun metadataThatDoesNotAddUpIsNoValue() {
        val good = keys(key(log)); val one = item(1, data(1))
        assertEquals(1, VideoHdr.mdtaValue(good + box("ilst", one), log))
        val broken = mapOf(
            "the box's length is cut away" to good.copyOfRange(4, good.size) + box("ilst", one),
            "keys longer than what was read" to int(500) + good.copyOfRange(4, good.size) + box("ilst", one),
            "keys cut inside its header" to int(12) + "keys".toByteArray() + int(0),
            "more keys said than there are" to keys(key("other"), count = 9) + box("ilst", one),
            "a key without room for its name" to keys(key(log, length = 7)) + box("ilst", one),
            "a key past its box" to keys(key(log, length = 200)) + box("ilst", one),
            "a value without room for its header" to good + box("ilst", item(1, data(1), length = 7)),
            "a value past its box" to good + box("ilst", item(1, data(1), length = 200)),
            "a value too short for its data" to good + box("ilst", item(1, box("data", int(21)))),
            "a value that isn't data" to good + box("ilst", item(1, data(1, type = "name"))),
        )
        for ((what, b) in broken) assertNull(what, VideoHdr.mdtaValue(b, log))
    }

    @Test fun theMakersMarksAreTold() {
        fun xiaomi(v: Int) = box("meta", keys(key(log)), box("ilst", item(1, data(v))))
        fun gopro(v: String) = box("udta", box("GPMF", "PTCL".toByteArray(), byteArrayOf('c'.code.toByte(), 1, 0, 10), v.toByteArray().copyOf(10)))
        val plain = VideoHdr.Extra(dolby = false, xiaomiLog = false)
        for (type in listOf("dvcC", "dvvC", "dvwC")) assertEquals(type, plain.copy(dolby = true), extra(file("$type.mp4", moov(box(type, ByteArray(24))))))
        assertEquals(plain.copy(xiaomiLog = true), extra(file("log.mp4", box("mdat", ByteArray(50)), moov(xiaomi(1)), box("uuid", ByteArray(50)))))
        assertEquals("the switch is off", plain, extra(file("off.mp4", moov(xiaomi(0)))))
        assertEquals(plain.copy(gopro = OpenDrt.Input.GPLOG2), extra(file("gopro.mp4", moov(gopro("GPLOG2")))))
        assertEquals(plain, extra(file("flat.mp4", moov(gopro("FLAT")))))
    }

    @Test fun aLengthBeyondEveryFileIsNoErrorAndHidesNoOtherMark() {
        // a key of 2 GB: past the end of what can be counted as well as of the file
        val f = file("huge-key.mp4", moov(box("dvvC", ByteArray(24)), box("meta", keys(key(log, length = Int.MAX_VALUE)), box("ilst", item(1, data(1))))))
        val e = extra(f)
        assertEquals(VideoHdr.Extra(dolby = true, xiaomiLog = false), e)
        assertTrue(f.delete())
        assertEquals("read once", e, extra(f))
    }
}
