package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.Craw
import se.gendut.klipp.engine.CrawSettings
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.CrawSource
import se.gendut.klipp.engine.DngSeq
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.McrawLib
import se.gendut.klipp.engine.RawKind
import se.gendut.klipp.engine.RawLib
import se.gendut.klipp.engine.RawSource
import se.gendut.klipp.engine.RawThumb
import se.gendut.klipp.engine.Rraw
import java.io.File
import java.nio.ByteBuffer

/** What the RAW decoders answer in these tests. */
object K90DevelopRaw {
    @Volatile var available = true
    /** The next open's handle (0: not this format). */
    @Volatile var handle = 7L
    @Volatile var crawError: RuntimeException? = null
    @Volatile var noInfo = false
    @Volatile var openError: RuntimeException? = null
    @Volatile var info = "{}"
    @Volatile var decodes = true
    @Volatile var previews = true
    @Volatile var emptyRows = 0
    @Volatile var soundSize = 0L
    @Volatile var sound = ShortArray(0)
    @Volatile var blocks: LongArray? = null
    @Volatile var opened = 0
    @Volatile var closed = 0
    /** The frame decoded for the preview, and the highest value a padding row may have. */
    @Volatile var frame = -1
    @Volatile var limit = -1

    fun reset() {
        crawError = null; noInfo = false
        available = true; handle = 7; openError = null; info = "{}"; decodes = true; previews = true; emptyRows = 0
        soundSize = 0; sound = ShortArray(0); blocks = null; opened = 0; closed = 0; frame = -1; limit = -1
    }

    internal fun open(): Long { openError?.let { throw it }; if (handle != 0L) opened++; return handle }
}

@Implements(value = Mcraw::class, isInAndroidSdk = false)
class K90DevelopMcrawShadow {
    @Implementation fun getAvailable(): Boolean = K90DevelopRaw.available

    companion object {
        private val raw = K90DevelopRaw
        @JvmStatic @Implementation fun nativeOpen(fd: Int): Long = raw.open()
        @JvmStatic @Implementation fun nativeClose(h: Long) { raw.closed++ }
        @JvmStatic @Implementation fun nativeInfo(h: Long): String = raw.info
        @JvmStatic @Implementation fun nativeDecode(h: Long, index: Int): Long { raw.frame = index; return if (raw.decodes) 0 else -1 }
        @JvmStatic @Implementation fun nativeEmptyBottomRows(h: Long, limit: Int): Int { raw.limit = limit; return raw.emptyRows }
        /** Each row in a colour of its own: its number. */
        @JvmStatic @Implementation fun nativePreview(h: Long, out: IntArray, w: Int, h2: Int): Boolean {
            if (raw.previews) for (i in 0 until w * h2) out[i] = (0xFF shl 24) or (i / w)
            return raw.previews
        }
        @JvmStatic @Implementation fun nativeLoadAudio(h: Long): Long = raw.soundSize
        @JvmStatic @Implementation fun nativeAudioStart(h: Long): Long = 123L
        @JvmStatic @Implementation fun nativeAudioCopy(h: Long, out: ShortArray) { raw.sound.copyInto(out) }
        @JvmStatic @Implementation fun nativeAudioBlocks(h: Long): LongArray? = raw.blocks
    }
}

@Implements(value = Craw::class, isInAndroidSdk = false)
class K90DevelopCrawShadow {
    @Implementation fun getAvailable(): Boolean = K90DevelopRaw.available

    companion object {
        private fun fail() { K90DevelopRaw.crawError?.let { throw it } }

        @JvmStatic @Implementation fun nativeOpen(fd: Int): Long = K90DevelopRaw.open()
        @JvmStatic @Implementation fun nativeClose(h: Long) { K90DevelopRaw.closed++ }
        @JvmStatic @Implementation fun nativeInfo(h: Long): String? {
            fail(); return if (K90DevelopRaw.noInfo) null else K90DevelopRaw.info
        }
        @JvmStatic @Implementation fun nativeDecodeTo(h: Long, index: Int, out: ByteBuffer): String? {
            fail(); K90DevelopRaw.frame = index
            return if (K90DevelopRaw.decodes) "{}" else null
        }
        @JvmStatic @Implementation fun nativeAudio(h: Long): ShortArray? {
            fail(); return K90DevelopRaw.sound.takeIf { it.isNotEmpty() }
        }
    }
}

/** Documents by the last part of their address: their names as the provider lists them, and which are folders. */
class K90DevelopDocs : ContentProvider() {
    companion object {
        const val AUTHORITY = "klipp.k90.develop"
        internal val names = HashMap<String, List<String?>>()
        internal val folders = HashSet<String>()
        fun uri(id: String): Uri = Uri.parse("content://$AUTHORITY/$id")
        fun reset() { names.clear(); folders.clear() }
    }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        if (uri.lastPathSegment == "revoked") throw SecurityException("no access any more")
        val rows = names[uri.lastPathSegment] ?: return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { rows.forEach { addRow(arrayOf<Any?>(it)) } }
    }
    override fun getType(uri: Uri): String? = if (uri.lastPathSegment in folders) DocumentsContract.Document.MIME_TYPE_DIR else null
    /** A provider that has the document but hands out no file. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** RAW files: which develop reads which file, what a picker card shows of it, and its sound – also of damaged files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Give this native singleton its own Robolectric sandbox. Its shadow lives as long as the class loader.
@Config(sdk = [35], instrumentedPackages = ["se.gendut.klipp.engine.Mcraw", "se.gendut.klipp.engine.Craw"], shadows = [K90DevelopMcrawShadow::class, K90DevelopCrawShadow::class])
class K90DevelopRawTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val raw = K90DevelopRaw
    private val dir = kotlin.io.path.createTempDirectory("k90-raw").toFile()

    @Before fun setUp() {
        raw.reset(); K90DevelopDocs.reset()
        Robolectric.setupContentProvider(K90DevelopDocs::class.java, K90DevelopDocs.AUTHORITY)
    }

    @After fun tearDown() { raw.reset(); K90DevelopDocs.reset(); dir.deleteRecursively() }

    private fun file(name: String): Uri = Uri.fromFile(File(dir, name).apply { writeText("raw") })

    // ------------------------------------------------------------------ which develop

    @Test fun aDocumentIsKnownByItsListedNameElseByItsAddress() {
        val docs = K90DevelopDocs
        docs.names["41"] = listOf("take.RRAW")
        docs.names["empty.mcraw"] = emptyList()
        docs.names["unnamed.craw"] = listOf(null)
        fun name(id: String) = RawKind.displayName(ctx, docs.uri(id))
        assertEquals("take.RRAW", name("41"))
        assertEquals("nothing listed", "empty.mcraw", name("empty.mcraw"))
        assertEquals("listed without a name", "unnamed.craw", name("unnamed.craw"))
        assertEquals("not listed at all", "unknown", name("unknown"))
        assertEquals("the access was taken back", "revoked", name("revoked"))
        assertEquals("an address without a path", "", RawKind.displayName(ctx, Uri.parse("content://${docs.AUTHORITY}")))
        assertEquals(RawKind.RRAW, RawKind.of(ctx, docs.uri("41")))
        assertNull(RawKind.of(ctx, docs.uri("unknown")))
    }

    @Test fun eachKindGoesToTheDevelopThatReadsIt() {
        K90DevelopDocs.folders += "take.mcraw"
        assertSame("a folder, whatever it is called", DngSeq, RawLib.of(ctx, K90DevelopDocs.uri("take.mcraw")))
        assertSame(McrawLib, RawLib.of(ctx, file("a.mcraw")))
        assertSame(Rraw, RawLib.of(ctx, file("a.rraw")))
        assertNull(RawLib.of(ctx, file("a.mp4")))
    }

    /** Only a CFA take is read by the shared develop: an RGB-cell one, and one that can't be read, have their own. */
    @Test fun aCrawTakeIsReadHereOnlyWhenItsCellsAreCfa() {
        raw.info = "{\"rgb\": false}"
        val cfa = file("cfa.craw")
        assertSame(Craw, RawLib.of(ctx, cfa))
        assertEquals(raw.opened, raw.closed)
        raw.info = "{\"rgb\": true}"
        assertNull(RawLib.of(ctx, file("rgb.craw")))
        assertSame("remembered per file: not opened again", Craw, RawLib.of(ctx, cfa))
        assertEquals(2, raw.opened)
        raw.info = "no metadata"
        assertNull(RawLib.of(ctx, file("damaged.craw")))
        raw.handle = 0
        assertNull(RawLib.of(ctx, file("other.craw")))
        assertEquals("every take opened was closed", raw.opened, raw.closed)
        raw.available = false
        assertNull("without the decoder", RawLib.of(ctx, cfa))
    }

    // ------------------------------------------------------------------ a card made from any format

    /** A format whose frames are [sites] (one value per place in the 2×2 cell) all over. */
    private class Format(val info: String, val sites: List<Int>, val meta: String? = "{}", val opens: Boolean = true) : RawLib {
        var closed = 0
        var index = -1
        override val available get() = true
        override fun openSource(ctx: Context, uri: Uri): RawSource? = if (opens) RawSource(3) { closed++ } else null
        override fun info(h: Long) = info
        override fun decodeTo(h: Long, index: Int, out: ByteBuffer): String? {
            this.index = index
            val w = JSONObject(info).getJSONObject("firstFrame").getInt("width")
            val s = out.asShortBuffer()
            for (i in 0 until s.capacity()) s.put(i, sites[(i / w % 2) * 2 + i % w % 2].toShort())
            return meta
        }
        override fun audio(h: Long): Pair<ShortArray, Long>? = shortArrayOf(1, 2) to h
        override fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb? = RawThumb.of(this, ctx, uri)
    }

    private fun info(times: List<Long>, w: Int = 8, h: Int = 4, container: JSONObject = JSONObject()) = JSONObject().put("container", container)
        .put("frames", JSONArray(times)).put("firstFrame", JSONObject().put("width", w).put("height", h).put("orientation", 0)).toString()

    private fun card(f: Format) = f.thumb(ctx, Uri.EMPTY).also { assertEquals("closed once", if (f.opens) 1 else 0, f.closed) }

    @Test fun aCardShowsTheMiddleFrameWithItsOwnLevelsAndWhiteBalance() {
        val container = JSONObject().put("sensorArrangment", "bggr").put("blackLevel", JSONArray(listOf(0, 0, 0, 0))).put("whiteLevel", 60_000)
        val meta = JSONObject().put("dynamicBlackLevel", JSONArray(listOf(100, 100, 100, 100))).put("dynamicWhiteLevel", 1100)
            .put("asShotNeutral", JSONArray(listOf(0.5, 1.0, 1.0))).toString()
        val f = Format(info(listOf(0L, 50_000_000L, 100_000_000L), container = container), listOf(225, 100, 100, 225), meta)
        val t = card(f)!!
        assertEquals(1, f.index)
        assertEquals(320 to 160, t.bitmap!!.width to t.bitmap!!.height)
        // the same light in red and blue; the white balance takes red to full, blue is half (186 with the gamma), green black
        for ((x, y) in listOf(0 to 0, 319 to 159)) assertEquals(0xFFFF00BA.toInt(), t.bitmap!!.getPixel(x, y))
        assertEquals(8 to 4, t.width to t.height)
        assertEquals(20.0, t.fps, 1e-9)
        assertEquals("the last frame's length counts", 0.15, t.seconds, 1e-9)
        assertEquals(90, t.rotation)
    }

    @Test fun aFrameWithoutLevelsOfItsOwnIsReadWithTheFiles() {
        val levels = JSONObject().put("blackLevel", JSONArray(listOf(100, 100, 100, 100))).put("whiteLevel", 1100)
        assertEquals("the file's levels", 0xFFBAFF00.toInt(), card(Format(info(listOf(0L), container = levels), listOf(225, 350, 350, 100)))!!.bitmap!!.getPixel(9, 9))
        // no levels anywhere: from 0 to 10 bits
        assertEquals("10-bit", 0xFFFF0000.toInt(), card(Format(info(listOf(0L)), listOf(1023, 0, 0, 0)))!!.bitmap!!.getPixel(9, 9))
    }

    @Test fun aCardWithoutARateOrAPictureStillSaysWhatTheFileIs() {
        val one = card(Format(info(listOf(5L)), List(4) { 0 }, meta = null))!!
        assertNull("the frame can't be read", one.bitmap)
        assertEquals(listOf(8, 4), listOf(one.width, one.height))
        assertEquals(30.0, one.fps, 0.0); assertEquals(0.0, one.seconds, 0.0)
        assertEquals("a clock that stands still", 30.0, card(Format(info(listOf(5L, 5L)), List(4) { 0 }))!!.fps, 0.0)
        val strip = card(Format(info(listOf(5L), w = 1000, h = 2), List(4) { 0 }))!!
        assertEquals("never a picture without height", 1, strip.bitmap!!.height)
        assertNull("not this format", card(Format("{}", emptyList(), opens = false)))
        assertNull("no metadata", card(Format("{}", emptyList())))
    }

    @Test fun aFormatWithoutPaddingOrACodecNeedsToSayNothingOfThem() {
        val f = Format("{}", emptyList())
        assertEquals(0, f.emptyBottomRows(3, 64))
        assertFalse(f.heavyFrames)
        val (pcm, at) = f.audio(3) { error("nothing to call off") }!!
        assertArrayEquals(shortArrayOf(1, 2), pcm); assertEquals(3L, at)
    }

    // ------------------------------------------------------------------ MotionCam's card

    private val fiveFrames = List(5) { 1_000_000_000L + it * 40_000_000L }
    private fun black(vararg v: Int) = JSONObject().put("blackLevel", JSONArray(v.toList())).put("sensorOrientation", 90)
    private fun thumb() = McrawLib.thumb(ctx, file("take.mcraw"))

    @Test fun motionCamsCardIsCutWhereThePaddingBegins() {
        raw.info = info(fiveFrames, 64, 48, black(64, 66, 65, 64))
        raw.emptyRows = 12
        val t = thumb()!!
        assertEquals("the middle frame", 2, raw.frame)
        assertEquals("padding is at most one over the highest black", 67, raw.limit)
        assertEquals(64 to 36, t.width to t.height)
        assertEquals(320 to 180, t.bitmap!!.width to t.bitmap!!.height)
        assertEquals("the picture's own rows, from the top", listOf(0xFF000000.toInt(), 0xFF0000B3.toInt()), listOf(0, 179).map { t.bitmap!!.getPixel(5, it) })
        assertEquals(25.0, t.fps, 1e-9); assertEquals(0.2, t.seconds, 1e-9); assertEquals(90, t.rotation)
        // a dark row or two is the picture's own
        raw.emptyRows = 1
        assertEquals(48 to 240, thumb()!!.let { it.height to it.bitmap!!.height })
        assertEquals(2, raw.closed)
    }

    @Test fun motionCamsPaddingIsFoundWithoutABlackLevel() {
        for (c in listOf(JSONObject(), black())) {
            raw.limit = -1
            raw.info = info(fiveFrames, 64, 48, c)
            assertNotNull(thumb()!!.bitmap)
            assertEquals(1, raw.limit)
        }
        raw.info = JSONObject(raw.info).apply { remove("container") }.toString()
        assertEquals("the usual sensor", 90, thumb()!!.rotation)
        assertEquals(1, raw.limit)
    }

    @Test fun motionCamsCardWithoutAPictureKeepsTheRest() {
        raw.info = info(fiveFrames, 64, 48, black(64))
        raw.decodes = false
        thumb()!!.let { assertNull(it.bitmap); assertEquals(64 to 48, it.width to it.height); assertEquals(25.0, it.fps, 1e-9) }
        raw.decodes = true; raw.previews = false
        assertNull(thumb()!!.bitmap)
        raw.previews = true
        for ((w, h) in listOf(0 to 48, 64 to 0)) { raw.info = info(fiveFrames, w, h); assertNull("$w×$h", thumb()!!.bitmap) }
        raw.info = JSONObject().put("frames", JSONArray(listOf(5L))).toString()
        thumb()!!.let { assertNull(it.bitmap); assertEquals(listOf(0.0, 0.0), listOf(it.fps, it.seconds)); assertEquals(0, it.width) }
        assertEquals(raw.opened, raw.closed)
    }

    @Test fun aMotionCamFileThatCantBeReadHasNoCardAndStaysClosed() {
        for (i in listOf("{}", "{\"frames\": []}", "not json", "{\"frames\": [\"a\", \"b\"]}")) { raw.info = i; assertNull(i, thumb()) }
        assertEquals(4, raw.closed)
        raw.openError = IllegalStateException("bad header")
        assertNull(thumb())
        raw.openError = null; raw.handle = 0
        assertNull(thumb())
        raw.handle = 7
        assertNull("the file is gone", McrawLib.thumb(ctx, Uri.fromFile(File(dir, "gone.mcraw"))))
        raw.available = false
        assertNull("without the decoder", thumb())
        assertEquals("nothing more was opened", 4, raw.opened)
        assertEquals(4, raw.closed)
    }

    // ------------------------------------------------------------------ MotionCam's sound

    @Test fun motionCamsSoundKeepsTheGapOfADroppedChunk() {
        raw.sound = ShortArray(1920) { if (it < 960) 1 else 2 }
        raw.soundSize = 1920
        // two chunks of 10 ms; what was recorded between 10 and 30 ms is gone
        raw.blocks = longArrayOf(0, 960, 30_000_000, 960)
        raw.info = "{\"audioRate\": 48000, \"audioChannels\": 2}"
        val (pcm, at) = McrawLib.audio(7)!!
        assertEquals(123L, at)
        assertEquals(40 * 48 * 2, pcm.size)
        assertEquals(listOf(1, 0, 0, 2), listOf(5, 15, 25, 35).map { pcm[it * 48 * 2].toInt() })
        // times without a rate to place them by, or none at all: the chunks one after the other
        raw.info = "damaged"
        assertArrayEquals(raw.sound, McrawLib.audio(7)!!.first)
        raw.blocks = null
        assertArrayEquals(raw.sound, McrawLib.audio(7)!!.first)
    }

    @Test fun aSoundOfNoSizeOrAnImpossibleOneIsNone() {
        for (n in listOf(0L, -1L, Int.MAX_VALUE + 1L)) { raw.soundSize = n; assertNull("$n samples", McrawLib.audio(7)) }
        assertTrue(raw.frame == -1 && raw.opened == 0)
    }

    @Test fun crawOpenFailuresGiveNoSource() {
        raw.available = false
        assertNull(Craw.openSource(ctx, file("unavailable.craw")))
        raw.available = true
        val uri = file("open.craw")
        assertNull(Craw.openSource(ctx, Uri.fromFile(File(dir, "missing.craw"))))
        raw.handle = 0
        assertNull(Craw.openSource(ctx, uri))
        raw.handle = 7; raw.openError = IllegalStateException("native")
        assertNull(Craw.openSource(ctx, uri))
        assertEquals(0, raw.opened)
        assertEquals(0, raw.closed)
    }

    @Test fun crawSoundAndPictureSurviveBadInput() {
        Craw.openSource(ctx, file("av.craw"))!!.use {
            val out = ByteBuffer.allocateDirect(8)
            assertNotNull(Craw.decodeTo(it.h, 3, out))
            assertEquals(3, raw.frame)
            raw.decodes = false
            assertNull(Craw.decodeTo(it.h, 4, out))

            assertNull(Craw.audio(it.h))
            raw.sound = shortArrayOf(1, -2)
            raw.info = """{"frames":[1234]}"""
            val (pcm, t0) = Craw.audio(it.h)!!
            assertArrayEquals(raw.sound, pcm)
            assertEquals(1234L, t0)
            for (bad in listOf("broken", "{}", """{"frames":[]}""")) {
                raw.info = bad
                assertEquals(0L, Craw.audio(it.h)!!.second)
            }
            raw.noInfo = true
            assertEquals(0L, Craw.audio(it.h)!!.second)

            raw.decodes = true
            raw.crawError = IllegalStateException("native")
            assertNull(Craw.decodeTo(it.h, 0, out))
            assertNull(Craw.audio(it.h))
        }
        assertEquals(raw.opened, raw.closed)
    }

    @Test fun crawUnreadableMetadataUsesCpuImport() {
        raw.noInfo = true
        assertTrue(Craw.isRgb(ctx, file("null.craw")))
        raw.noInfo = false; raw.crawError = IllegalStateException("native")
        assertTrue(Craw.isRgb(ctx, file("throws.craw")))
        assertEquals(2, raw.opened)
        assertEquals(2, raw.closed)
    }

    @Test fun oldCrawProjectsKeepSafeDefaults() {
        assertNull(CrawSource.fromJson(JSONObject()))
        val old = JSONObject().put("uri", "content://x/a.craw")
        val source = CrawSource.fromJson(old)!!
        assertEquals(Uri.parse("content://x/a.craw"), source.original)
        // Old projects use Input.of's fallback for absent and unrecognised keys.
        val legacy = CrawSettings(log = OpenDrt.Input.SLOG3)
        assertEquals(legacy, source.settings)
        old.put("log", "unknown").put("ei", "junk")
        assertEquals(legacy, CrawSource.fromJson(old)!!.settings)
        old.put("log", OpenDrt.Input.VLOG.key)
        assertEquals(CrawSettings(), CrawSource.fromJson(old)!!.settings)
        old.put("log", OpenDrt.Input.FLOG2.key).put("ei", 400)
        assertEquals(CrawSettings(OpenDrt.Input.FLOG2, 400, false), CrawSource.fromJson(old)!!.settings)
        for (log in CrawSettings.LOGS) {
            val saved = CrawSource(source.original, CrawSettings(log, 800, true))
            assertEquals(saved, CrawSource.fromJson(saved.toJson()))
        }
    }
}
