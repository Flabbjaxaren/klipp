package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import se.gendut.klipp.engine.RawKind
import se.gendut.klipp.engine.OpenDrt
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Color
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.view.Surface
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
import se.gendut.klipp.engine.DngSeq
import se.gendut.klipp.engine.McrawStore
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Picked folders, each document with a size and a time of its own; one without a name has no row of its own. */
class K90RawDocs : ContentProvider() {
    class Doc(val name: String?, val size: Long = 0, val time: Long = 0, val file: File? = null, val children: MutableList<String>? = null)

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val id = DocumentsContract.getDocumentId(uri)
        val ids = if (uri.lastPathSegment == "children") docs[id]?.children ?: error("$id is gone") else listOf(id).filter { docs[it]?.name != null }
        return MatrixCursor(projection!!).apply {
            for (i in ids) docs.getValue(i).let { d -> addRow(projection.map { c -> when (c) {
                Document.COLUMN_DOCUMENT_ID -> i
                Document.COLUMN_DISPLAY_NAME -> d.name
                Document.COLUMN_MIME_TYPE -> if (d.children != null) Document.MIME_TYPE_DIR else "application/octet-stream"
                Document.COLUMN_LAST_MODIFIED -> d.time
                else -> d.size
            } }) }
        }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(docs.getValue(DocumentsContract.getDocumentId(uri)).file!!, ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri): String? = docs[DocumentsContract.getDocumentId(uri)]?.let { if (it.children != null) Document.MIME_TYPE_DIR else "application/octet-stream" }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "se.gendut.klipp.k90.raw"
        val docs = java.util.concurrent.ConcurrentHashMap<String, Doc>()
        fun setUp() { docs.clear(); Robolectric.setupContentProvider(K90RawDocs::class.java, AUTHORITY) }
        fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, id)
        fun uri(id: String, tree: String = id): Uri = DocumentsContract.buildDocumentUriUsingTree(tree(tree), id)
        fun folder(id: String, name: String? = id, time: Long = 0) { docs[id] = Doc(name, time = time, children = ArrayList()) }
        fun put(parent: String, name: String?, bytes: ByteArray = ByteArray(8), size: Long = bytes.size.toLong(), time: Long = 0): String {
            val id = "$parent/${name ?: "unnamed"}"
            docs[id] = Doc(name, size, time, File.createTempFile("k90", ".raw", RuntimeEnvironment.getApplication().cacheDir).apply { writeBytes(bytes) })
            docs.getValue(parent).children!! += id
            return id
        }
    }
}

/** What the DNG reader, the phone's extractor and its sound decoder (which gives back what it is fed) do in these tests. */
object K90RawFolder {
    @Volatile var info: () -> String? = { null }
    @Volatile var decode: () -> String? = { null }
    @Volatile var tracks = listOf<MediaFormat>()
    @Volatile var chunks = listOf<ByteArray>()
    @Volatile var soundError: IOException? = null
    @Volatile var decoded = MediaFormat()
    @Volatile var silent = false
    @Volatile var codecs = 0
    /** Extractors and decoders let go, and the places in a ZIP read from. */
    @Volatile var extractorsReleased = 0
    @Volatile var codecsReleased = 0
    val places = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, Long>>()

    fun frame(vararg more: Pair<String, Any>) = JSONObject().put("width", 4).put("height", 2).apply { more.forEach { (k, v) -> put(k, v) } }.toString()
    fun reset() {
        info = { frame() }; decode = { "{}" }; tracks = emptyList(); chunks = emptyList(); soundError = null; decoded = MediaFormat(); silent = false
        codecs = 0; extractorsReleased = 0; codecsReleased = 0; places.clear()
    }
}

@Implements(value = DngSeq::class, isInAndroidSdk = false)
class K90RawFolderShadow {
    companion object {
        private val f = K90RawFolder
        @JvmStatic @Implementation fun nativeInfo(fd: Int): String? = f.info()
        @JvmStatic @Implementation fun nativeInfoAt(fd: Int, at: Long, len: Long): String? { f.places += at to len; return f.info() }
        @JvmStatic @Implementation fun nativeDecodeTo(fd: Int, out: ByteBuffer): String? { K90RawFile.write(out); return f.decode() }
        @JvmStatic @Implementation fun nativeDecodeToAt(fd: Int, at: Long, len: Long, out: ByteBuffer): String? { f.places += at to len; return f.decode() }
    }
}

@Implements(MediaExtractor::class)
class K90RawExtractorShadow {
    private val f = K90RawFolder
    private var at = 0
    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) { f.soundError?.let { throw it } }
    @Implementation fun setDataSource(path: String) {}
    @Implementation fun getTrackCount(): Int = f.tracks.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = f.tracks[index]
    @Implementation fun selectTrack(index: Int) { check(f.tracks[index].getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")) }
    @Implementation fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        val s = f.chunks.getOrNull(at) ?: return -1
        s.forEachIndexed { i, b -> buffer.put(offset + i, b) }
        return s.size
    }
    @Implementation fun getSampleTime(): Long = at * 1000L
    @Implementation fun advance(): Boolean = ++at < f.chunks.size
    @Implementation fun release() { f.extractorsReleased++ }
}

@Implements(MediaCodec::class)
class K90RawDecoderShadow {
    init { K90RawFolder.codecs++ }
    private val f = K90RawFolder
    private val input = ByteBuffer.allocateDirect(64)
    private val outs = ArrayDeque<ByteArray>()
    private var said = false
    private var held = ByteArray(0)
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean) {}
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean, pid: Int, uid: Int) {}
    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) = check(flags == 0) { "not a decoder" }
    @Implementation fun start() {}
    @Implementation fun stop() {}
    @Implementation fun release() { f.codecsReleased++ }
    @Implementation fun dequeueInputBuffer(timeoutUs: Long): Int = 0
    @Implementation fun getInputBuffer(index: Int): ByteBuffer? = input
    @Implementation fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) { outs += ByteArray(size) { input.get(offset + it) } }
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (f.silent || outs.isEmpty()) return MediaCodec.INFO_TRY_AGAIN_LATER
        if (!said) { said = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
        held = outs.removeFirst()
        info.set(2, held.size, 0, if (held.isEmpty()) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
        return 0
    }
    /** (The samples begin two bytes into the buffer.) */
    @Implementation fun getOutputBuffer(index: Int): ByteBuffer? = ByteBuffer.wrap(byteArrayOf(99, 99) + held)
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) {}
    @Implementation fun getOutputFormat(): MediaFormat = f.decoded
}

/** A folder of DNGs opened as a clip: its rate and frames, frames inside a large ZIP, its sound in any form, its card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90RawFolderShadow::class, K90RawExtractorShadow::class, K90RawDecoderShadow::class])
class K90RawFolderTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val fake = K90RawFolder
    private val take = K90RawDocs.uri("take")

    @Before fun setUp() { K90RawDocs.setUp(); fake.reset(); K90RawDocs.folder("take") }

    private fun frames(vararg n: Int) = n.forEach { K90RawDocs.put("take", "RAW_0000$it.dng") }
    private fun audio(mime: String, encoding: Int? = null) =
        MediaFormat.createAudioFormat(mime, 48_000, 2).apply { encoding?.let { setInteger(MediaFormat.KEY_PCM_ENCODING, it) } }
    private fun <T> open(block: (Long) -> T): T = DngSeq.openSource(ctx, take)!!.use { block(it.h) }

    @Test fun aRateNoCameraHasIsReadAsThirty() {
        frames(1, 3)
        for ((said, fps) in listOf(25.0 to 25.0, 0.0 to 30.0, 5000.0 to 30.0)) {
            fake.info = { fake.frame("frameRate" to said, "bits" to 12) }
            val i = open { JSONObject(DngSeq.info(it)) }
            assertEquals(List(3) { (it * 1e9 / fps).toLong().toDouble() }, i.getJSONArray("frames").k90())
            assertEquals(1, i.getJSONObject("dng").getInt("missing"))
            assertEquals(List(3) { 1.0 }, i.getJSONObject("firstFrame").getJSONArray("asShotNeutral").k90())
        }
        for (bad in listOf<() -> String?>({ null }, { error("damaged") })) { fake.info = bad; assertNull(DngSeq.openSource(ctx, take)) }
    }

    @Test fun aFrameThatIsNotThereOrCantBeReadIsNoFrame() {
        frames(1, 2)
        val buf = ByteBuffer.allocateDirect(16)
        val h = open { h ->
            assertEquals("{}", DngSeq.decodeTo(h, 1, buf))
            assertNull(DngSeq.decodeTo(h, 2, buf))
            fake.decode = { error("damaged") }
            assertNull(DngSeq.decodeTo(h, 0, buf))
            h
        }
        assertThrows("closed", IllegalStateException::class.java) { DngSeq.info(h) }
    }

    private val name = "dng/RAW_00001.dng"
    /** A ZIP64 with one stored frame: [all] its numbers in the 64-bit field, or its offset only; [end] the 64-bit end record's mark. */
    private fun zip64(data: ByteArray, all: Boolean, end: Int = 0x06064b50, stated: Int = data.size, wideOffset: Boolean = true): ByteArray {
        val b = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        fun skip(n: Int) { b.position(b.position() + n) }
        fun short(v: Int) { b.putShort(v.toShort()) }
        b.putInt(0x04034b50); skip(22); short(name.length); short(0); b.put(name.toByteArray()).put(data)
        val cd = b.position()
        val field = (if (all) 16 else 0) + (if (wideOffset) 8 else 0)
        b.putInt(0x02014b50); skip(16); b.putInt(if (all) -1 else stated).putInt(if (all) -1 else data.size)
        short(name.length); short(5 + 4 + field); short(0); skip(8); b.putInt(if (wideOffset) -1 else 0).put(name.toByteArray())
        short(0x5455); short(1); b.put(7) // (another field first)
        short(1); short(field); if (all) b.putLong(data.size.toLong()).putLong(data.size.toLong())
        if (wideOffset) b.putLong(0)
        val z = b.position()
        b.putInt(end); skip(28); b.putLong(1).putLong((z - cd).toLong()).putLong(cd.toLong())
        b.putInt(0x07064b50); skip(4); b.putLong(z.toLong()); skip(4)
        b.putInt(0x06054b50); skip(6); short(0xFFFF); b.putInt(-1).putInt(-1); short(0)
        return b.array().copyOf(b.position())
    }

    @Test fun framesInAZipOverFourGigabytesAreReadInPlace() {
        val data = ByteArray(50) { (it + 1).toByte() }
        for (bytes in listOf(zip64(data, true), zip64(data, false), zip64(data, true, wideOffset = false))) {
            fake.places.clear(); K90RawDocs.folder("take")
            K90RawDocs.put("take", "dng.zip", bytes)
            open { assertEquals("{}", DngSeq.decodeTo(it, 0, ByteBuffer.allocateDirect(16))) }
            assertEquals("the details and the frame from the same place", 1, fake.places.distinct().size)
            assertEquals(2, fake.places.size)
            val (at, len) = fake.places[0]
            assertArrayEquals(data, bytes.copyOfRange(at.toInt(), (at + len).toInt()))
        }
        for (bad in listOf(zip64(data, true, end = 7), zip64(data, false, stated = 49), zip64(data, true).let { it.copyOfRange(it.size - 22, it.size) },
                ByteArray(22).also { it[0] = 0x50; it[1] = 0x4b; it[2] = 5; it[3] = 6 })) {
            K90RawDocs.folder("take"); K90RawDocs.put("take", "dng.zip", bad)
            assertNull(DngSeq.contents(ctx, take))
        }
    }

    @Test fun aWavIsReadAtItsOwnDepth() {
        frames(1); K90RawDocs.put("take", "RAW_MIC.wav")
        fake.tracks = listOf(MediaFormat.createVideoFormat("video/avc", 4, 2), audio("audio/raw", AudioFormat.ENCODING_PCM_24BIT_PACKED))
        fake.chunks = listOf(byteArrayOf(0, 0, 0x40), byteArrayOf(0, 0, 0xC0.toByte()))
        open { h ->
            assertEquals(48_000, JSONObject(DngSeq.info(h)).getInt("audioRate"))
            val (pcm, start) = DngSeq.audio(h)!!
            assertArrayEquals(shortArrayOf(16384, -16384), pcm); assertEquals(0L, start)
            assertEquals("stopped", assertThrows(IllegalStateException::class.java) { DngSeq.audio(h) { true } }.message)
            fake.chunks = emptyList()
            assertNull("nothing in it", DngSeq.audio(h))
            fake.tracks = listOf(audio("audio/raw")); fake.chunks = listOf(byteArrayOf(5, 1))
            assertArrayEquals("no depth said: 16 bits", shortArrayOf(261), DngSeq.audio(h)!!.first)
            fake.tracks = listOf(audio("audio/raw", AudioFormat.ENCODING_AC3))
            assertThrows("never noise", IllegalStateException::class.java) { DngSeq.audio(h) }
        }
        assertEquals("each reader let go", 6, fake.extractorsReleased)
        assertEquals(0, fake.codecs)
    }

    @Test fun compressedSoundIsReadAsItsDecoderGivesIt() {
        frames(1); K90RawDocs.put("take", "RAW_MIC.flac")
        fake.tracks = listOf(audio("audio/flac"))
        fake.chunks = listOf(byteArrayOf(1, 0, 2, 0), byteArrayOf(3, 0))
        open { h ->
            assertArrayEquals(shortArrayOf(1, 2, 3), DngSeq.audio(h)!!.first)
            fake.decoded = MediaFormat().apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }
            fake.chunks = listOf(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-1f).array())
            assertArrayEquals(shortArrayOf(16384, -32768), DngSeq.audio(h)!!.first)
            assertEquals("stopped", assertThrows(IllegalStateException::class.java) { DngSeq.audio(h) { true } }.message)
            fake.silent = true
            assertTrue(assertThrows(IllegalStateException::class.java) { DngSeq.audio(h) }.message!!.contains("gave nothing back"))
        }
        assertEquals(4 to 4, fake.codecs to fake.codecsReleased)
    }

    @Test fun aSoundThatCantBeReadIsAnErrorAndAMissingOneIsNot() {
        frames(1)
        open { assertNull("no sound file", DngSeq.audio(it)) }
        K90RawDocs.put("take", "RAW_MIC.m4a")
        fake.tracks = listOf(MediaFormat(), MediaFormat.createVideoFormat("video/avc", 4, 2))
        open { assertNull("no sound track", DngSeq.audio(it)) }
        fake.soundError = IOException("damaged")
        open { h ->
            assertEquals(0, JSONObject(DngSeq.info(h)).getInt("audioRate"))
            assertEquals("damaged", assertThrows(IOException::class.java) { DngSeq.audio(h) }.message)
        }
        assertEquals(4, fake.extractorsReleased)
    }

    @Test fun theCardShowsTheMiddleFrameInItsColours() {
        frames(1, 3)
        val levels = arrayOf("frameRate" to 25.0, "sensorArrangment" to "bggr", "whiteLevel" to 1088, "blackLevel" to org.json.JSONArray(List(4) { 64 }))
        fake.info = { fake.frame(*levels) }
        fake.decode = { """{"asShotNeutral":[1,2,1]}""" }
        val t = DngSeq.thumb(ctx, take)!!
        assertEquals(0.12, t.seconds, 1e-9)
        assertEquals(0xFF0000FF.toInt(), t.bitmap!!.getPixel(0, 0))
        assertEquals("green halved by the white balance", 0xFF008700.toInt(), t.bitmap!!.getPixel(319, 159))
        fake.info = { fake.frame() }; fake.decode = { "{}" }
        assertEquals("no levels said: 16 bits from zero", 42, Color.red(DngSeq.thumb(ctx, take)!!.bitmap!!.getPixel(0, 0)))
        fake.decode = { null }
        DngSeq.thumb(ctx, take)!!.let { assertNull(it.bitmap); assertEquals(4 to 2, it.width to it.height) }
        fake.decode = { "{}" }; fake.info = { fake.frame("width" to 0) }
        assertNull(DngSeq.thumb(ctx, take))
    }

    /** A develop whose picture has no length is told from one with a length, and from a file without a picture. */
    @Test fun aPictureWithoutALengthIsSeen() {
        val f = File(ctx.cacheDir, "a.mp4")
        val video = MediaFormat.createVideoFormat("video/hevc", 4, 2)
        fake.tracks = listOf(audio("audio/mp4a-latm")); assertFalse(McrawStore.saysNoLength(f))
        fake.tracks += video; assertTrue(McrawStore.saysNoLength(f))
        video.setLong(MediaFormat.KEY_DURATION, 40_000); assertFalse(McrawStore.saysNoLength(f))
    }

    @Test fun anOutputFormatWithNoDepthIs16Bits() {
        frames(1); K90RawDocs.put("take", "RAW_MIC.flac")
        fake.tracks = listOf(audio("audio/flac", AudioFormat.ENCODING_PCM_FLOAT))
        fake.decoded = MediaFormat()
        fake.chunks = listOf(byteArrayOf(5, 1, 6, 1))
        open { h ->
            val before = fake.extractorsReleased
            assertArrayEquals(shortArrayOf(261, 262), DngSeq.audio(h)!!.first)
            fake.chunks = emptyList()
            assertNull(DngSeq.audio(h))
            assertEquals(before + 2, fake.extractorsReleased)
        }
        assertEquals(2 to 2, fake.codecs to fake.codecsReleased)
    }

    @Test fun aClosedHandleHasNoSound() {
        frames(1); K90RawDocs.put("take", "RAW_MIC.wav")
        fake.tracks = listOf(audio("audio/raw"))
        val h = open { it }
        assertNull(DngSeq.decodeTo(h, 0, ByteBuffer.allocateDirect(16)))
        val released = fake.extractorsReleased
        assertNull(DngSeq.audio(h))
        assertNull(DngSeq.audio(h) { true })
        assertEquals(released, fake.extractorsReleased)
    }
    @Test fun anEmptyFolderHasNoCard() {
        assertNull(DngSeq.thumb(ctx, take))
        assertEquals(0, fake.codecs)
    }

    @Test fun mixedFilesKeepOnlyNamedMcrawNewestFirst() {
        val a = K90RawDocs.put("take", "a.mcraw", size = 11, time = 1)
        val b = K90RawDocs.put("take", "B.MCRAW", size = 22, time = 2)
        K90RawDocs.put("take", "c.rraw", time = 3)
        K90RawDocs.put("take", "d.mcraw.tmp", time = 4)
        K90RawDocs.put("take", null, time = 5)
        frames(1)
        McrawFolder.setTree(ctx, K90RawDocs.tree("take"))

        val files = McrawFolder.list(ctx)
        assertEquals(listOf("B.MCRAW", "a.mcraw"), files.map { it.name })
        assertEquals(listOf(22L, 11L), files.map { it.bytes })
        assertEquals(listOf(2L, 1L), files.map { it.time })
        assertEquals(listOf(b, a).map { K90RawDocs.uri(it, "take") }, files.map { it.uri })
    }

    @Test fun unreadableTreeIsEmptyAndKept() {
        val gone = K90RawDocs.tree("gone")
        McrawFolder.setTree(ctx, gone)
        assertTrue(McrawFolder.list(ctx).isEmpty())
        assertEquals(gone, McrawFolder.tree(ctx))
    }

    @Test fun oldOutputsFallBackWithoutRewriting() {
        val prefs = ctx.getSharedPreferences("klipp_mcraw", Context.MODE_PRIVATE)
        for (old in listOf("unknown-old-key", OpenDrt.Input.REC709.key)) {
            McrawFolder.setOut(ctx, old)
            assertEquals(OpenDrt.Input.SLOG3.key, McrawFolder.out(ctx))
            assertTrue(McrawFolder.crawSettings(ctx).log in se.gendut.klipp.engine.CrawSettings.LOGS)
            assertEquals(old, prefs.getString("out", null))
        }
    }

    @Test fun dngFolderIsRawClipButNotMcraw() {
        frames(1, 2)
        McrawFolder.setTree(ctx, K90RawDocs.tree("take"))
        assertTrue(McrawFolder.list(ctx).isEmpty())
        assertEquals(listOf(RawKind.DNG), RawSources.files(ctx).map { it.kind })
    }

    @Test fun invalidLegacyLocationDoesNotHideTheNextFolder() {
        assertTrue(McrawFolder.list(ctx).isEmpty())
        McrawFolder.setTree(ctx, Uri.parse("content://${K90RawDocs.AUTHORITY}/document/take"))
        K90RawDocs.put("take", "clip.mcraw")
        RawSources.add(ctx, K90RawDocs.tree("take"))
        assertEquals(listOf("clip.mcraw"), RawSources.files(ctx).map { it.name })
    }
}
