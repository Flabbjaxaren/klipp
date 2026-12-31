package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.CoverSizes
import se.gendut.klipp.engine.QtMeta
import se.gendut.klipp.engine.StackCover
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What Android's two readers say about the files in these tests, and how they were opened. */
object K90PhotoReaders {
    val tracks = ConcurrentHashMap<Uri, List<MediaFormat>>()
    /** What the container says about its rotation; an address that isn't here can't be opened by the retriever. */
    val rotations = ConcurrentHashMap<Uri, String>()
    val opened = AtomicInteger()
    val released = AtomicInteger()
    /** Run while a file is being opened, after its tracks were read. */
    @Volatile var onOpen: (Uri) -> Unit = {}
    /** What the last reader was given in the file's place; null: it got the address. */
    @Volatile var source: MediaDataSource? = null

    fun reset() {
        tracks.clear(); rotations.clear(); opened.set(0); released.set(0)
        onOpen = {}; source = null
    }
}

@Implements(MediaExtractor::class)
class K90PhotoExtractorShadow {
    private var tracks = emptyList<MediaFormat>()

    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) {
        K90PhotoReaders.opened.incrementAndGet()
        K90PhotoReaders.source = null
        val t = K90PhotoReaders.tracks[uri]
        K90PhotoReaders.onOpen(uri)
        tracks = t ?: throw IOException("Failed to instantiate extractor.")
    }
    @Implementation fun setDataSource(source: MediaDataSource) { K90PhotoReaders.source = source }
    @Implementation fun getTrackCount(): Int = tracks.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = tracks[index]
    @Implementation fun release() { K90PhotoReaders.released.incrementAndGet() }
}

@Implements(MediaMetadataRetriever::class)
class K90PhotoRetrieverShadow {
    private var rotation: String? = null

    @Implementation fun setDataSource(context: Context, uri: Uri) {
        K90PhotoReaders.source = null
        rotation = K90PhotoReaders.rotations[uri] ?: throw IllegalArgumentException("setDataSource failed: status = 0x80000000")
    }
    @Implementation fun setDataSource(source: MediaDataSource) { K90PhotoReaders.source = source }
    @Implementation fun extractMetadata(key: Int): String? = rotation?.takeIf { key == MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION && it != "" }
    @Implementation fun release() { K90PhotoReaders.released.incrementAndGet() }
}

/** The sizes that decide which tracks are left out of the preview: only what is certain, and never the old file's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90PhotoExtractorShadow::class, K90PhotoRetrieverShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90PhotoCoverSizesTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var dir: File

    @Before fun setUp() {
        K90PhotoReaders.reset()
        dir = File(ctx.cacheDir, "k90-cover").apply { deleteRecursively(); mkdirs() }
        CoverSizes.init(ctx)
    }

    @After fun tearDown() { settle(); K90PhotoReaders.reset(); dir.deleteRecursively() }

    /** Everything asked for has been read (one thread reads, in order) and told to the main thread. */
    private fun settle() {
        val io = ReflectionHelpers.getStaticField<Lazy<ExecutorService>>(CoverSizes::class.java, "io\$delegate").value
        val last = io.submit(Runnable {})
        K75MediaPlatform.until("the sizes are read") { last.isDone }
    }

    private fun format(vararg values: Pair<String, Any>, mime: String? = "video/avc") = MediaFormat().apply {
        mime?.let { setString(MediaFormat.KEY_MIME, it) }
        for ((k, v) in values) if (v is Float) setFloat(k, v) else setInteger(k, v as Int)
    }
    private fun video(w: Int, h: Int, vararg more: Pair<String, Any>) = format(MediaFormat.KEY_WIDTH to w, MediaFormat.KEY_HEIGHT to h, *more)
    private val upright = MediaFormat.KEY_ROTATION to 0

    // (the sizes are kept for as long as the app runs: every file its own address)
    private fun uri(name: String): Uri = Uri.parse("file:///k90/$name-${unique.incrementAndGet()}.mp4")
    private fun film(name: String, vararg tracks: MediaFormat) = uri(name).also { K90PhotoReaders.tracks[it] = tracks.toList() }

    private fun read(uri: Uri): StackCover.Picture? {
        assertNull("not known at once", CoverSizes.of(uri))
        settle()
        return CoverSizes.of(uri)
    }

    @Test fun aFilmIsReadOnceBesideTheCallerAndThePlansAreMadeAgain() {
        val go = CountDownLatch(1)
        K90PhotoReaders.onOpen = { check(go.await(20, TimeUnit.SECONDS)) }
        val before = CoverSizes.revision
        val u = film("one", format(mime = "audio/mp4a-latm"), format(mime = null), video(1920, 1080, upright))
        repeat(3) { assertNull(CoverSizes.of(u)) }
        go.countDown()
        settle()
        assertEquals("the first film track", StackCover.Picture(1920, 1080), CoverSizes.of(u))
        assertEquals(before + 1, CoverSizes.revision)
        assertEquals(1, K90PhotoReaders.opened.get())
        assertEquals(1, K90PhotoReaders.released.get())
        assertNull(CoverSizes.of(null))
    }

    @Test fun theRotationIsTheTracksElseTheFiles() {
        assertEquals(StackCover.Picture(1080, 1920), read(film("turned", video(1920, 1080, MediaFormat.KEY_ROTATION to 90))))
        assertEquals(StackCover.Picture(1920, 1080), read(film("over", video(1920, 1080, MediaFormat.KEY_ROTATION to 180))))
        fun fromFile(said: String) = read(film("file", video(1920, 1080)).also { K90PhotoReaders.rotations[it] = said })
        assertEquals(StackCover.Picture(1080, 1920), fromFile("270"))
        assertEquals(StackCover.Picture(1920, 1080), fromFile("0"))
        assertEquals("nothing said: as it is stored", StackCover.Picture(1920, 1080), fromFile(""))
        val opened = K90PhotoReaders.opened.get()
        assertNull("the rotation can't be read", read(film("unread", video(1920, 1080))))
        assertEquals(opened + 1, K90PhotoReaders.opened.get())
        assertEquals("both readers let go, each time", 6 + 4, K90PhotoReaders.released.get())
    }

    @Test fun aPictureThatIsntCertainStaysUnknownAndIsNotReadAgain() {
        val w = MediaFormat.KEY_WIDTH; val h = MediaFormat.KEY_HEIGHT
        val unsure = mapOf(
            "sound only" to film("sound", format(mime = "audio/mp4a-latm")), "no tracks" to film("none"), "no such file" to uri("gone"),
            "no width" to film("w", format(h to 1080, upright)), "no height" to film("h", format(w to 1920, upright)),
            "a width that is no whole number" to film("f", format(w to 1920f, h to 1080, upright)),
            "zero wide" to film("zw", video(0, 1080, upright)), "zero high" to film("zh", video(1920, 0, upright)),
            "anamorphic" to film("sar", video(1440, 1080, upright, "sar-width" to 4, "sar-height" to 3)),
        )
        val before = CoverSizes.revision
        for ((what, u) in unsure) assertNull(what, read(u))
        assertEquals("each opened once", unsure.size, K90PhotoReaders.opened.get())
        assertEquals("and let go", unsure.size, K90PhotoReaders.released.get())
        assertEquals("no plan is made again for them", before, CoverSizes.revision)
        // square pixels, however they are said – or said badly
        for (sar in listOf(listOf("sar-width" to 1, "sar-height" to 1), listOf("sar-width" to 0, "sar-height" to 1), listOf("sar-width" to 4, "sar-height" to 0), listOf("sar-width" to 4)))
            assertEquals("$sar", StackCover.Picture(1440, 1080), read(film("square", video(1440, 1080, upright, *sar.toTypedArray()))))
    }

    @Test fun onlyAJpegIsCertainlyOpaque() {
        fun picture(type: String) = File(dir, "${unique.incrementAndGet()}.$type").also { f ->
            val b = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            f.outputStream().use { b.compress(if (type == "PNG") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90, it) }
        }
        for (type in listOf("jpg", "JPEG")) assertEquals(type, StackCover.Picture(64, 36, mayHaveAlpha = false), read(Uri.fromFile(picture(type))))
        assertEquals(StackCover.Picture(64, 36, mayHaveAlpha = true), read(Uri.fromFile(picture("PNG"))))
        assertNull("damaged", read(Uri.fromFile(File(dir, "${unique.incrementAndGet()}.jpg").apply { writeText("no picture") })))
        assertEquals("no film reader for pictures", 0, K90PhotoReaders.opened.get())
    }

    @Test fun aReplacedFileIsReadAgainAndTheOldOnesSizeNeverUsed() {
        val u = film("known", video(1920, 1080, upright))
        assertEquals(StackCover.Picture(1920, 1080), read(u))
        K90PhotoReaders.tracks[u] = listOf(video(640, 480, upright))
        val before = CoverSizes.revision
        CoverSizes.sourceChanged(u)
        assertEquals(StackCover.Picture(640, 480), read(u))
        assertEquals("the change, and the new size", before + 2, CoverSizes.revision)
        // unreadable at first (still being copied), whole later
        val late = uri("late")
        assertNull(read(late))
        K90PhotoReaders.tracks[late] = listOf(video(1280, 720, upright))
        CoverSizes.sourceChanged(late)
        assertEquals(StackCover.Picture(1280, 720), read(late))
    }

    @Test fun aFileReplacedWhileItIsReadIsAskedForAnew() {
        val u = film("race", video(1920, 1080, upright))
        K90PhotoReaders.onOpen = {
            K90PhotoReaders.onOpen = {}
            K90PhotoReaders.tracks[u] = listOf(video(640, 480, upright))
            CoverSizes.sourceChanged(u)
        }
        assertNull(CoverSizes.of(u))
        settle()
        assertEquals("the old file's size is dropped", StackCover.Picture(640, 480), read(u))
        assertEquals(2, K90PhotoReaders.opened.get())
    }

    @Test fun beforeTheAppHasStartedNothingIsRead() {
        val u = film("early", video(1920, 1080, upright))
        ReflectionHelpers.setStaticField(CoverSizes::class.java, "context", null)
        try {
            assertNull(read(u))
            assertEquals(0, K90PhotoReaders.opened.get())
        } finally { CoverSizes.init(ctx) }
        assertEquals("and it isn't remembered as unknown", StackCover.Picture(1920, 1080), read(u))
    }

    private companion object { val unique = AtomicInteger() }
}

/** A film whose metadata Android's readers stumble on, as they get it: the same file, without the empty fields. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90PhotoExtractorShadow::class, K90PhotoRetrieverShadow::class])
class K90PhotoQtMetaTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var dir: File

    @Before fun setUp() { K90PhotoReaders.reset(); dir = File(ctx.cacheDir, "k90-qt").apply { deleteRecursively(); mkdirs() } }
    @After fun tearDown() { K90PhotoReaders.source?.close(); K90PhotoReaders.reset(); dir.deleteRecursively() }

    private fun int(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun long(v: Long) = ByteBuffer.allocate(8).putLong(v).array()
    private fun join(vararg parts: ByteArray) = ByteArrayOutputStream().also { o -> parts.forEach(o::write) }.toByteArray()
    private fun box(type: String, vararg body: ByteArray) = join(*body).let { join(int(it.size + 8), type.toByteArray(), it) }
    /** A box with its length in 64 bits. */
    private fun wide(type: String, vararg body: ByteArray) = join(*body).let { join(int(1), type.toByteArray(), long(it.size + 16L), it) }
    private fun entry(index: Int, value: String) = box("data", int(1), int(0), value.toByteArray()).let { join(int(it.size + 8), int(index), it) }
    private val hdlr = box("hdlr", int(0), int(0), "mdta".toByteArray(), ByteArray(13))
    private fun meta(vararg entries: ByteArray) = box("meta", hdlr, box("ilst", *entries))
    private val ftyp = box("ftyp", "qt  ".toByteArray(), int(0))
    private val stumbles = meta(entry(1, "Blackmagic Cam"), entry(2, ""), entry(3, "Reel 7"))
    private val film = join(ftyp, box("moov", box("mvhd", ByteArray(100)), stumbles), box("mdat", ByteArray(200) { it.toByte() }))

    private var n = 0
    private fun file(bytes: ByteArray) = File(dir, "${n++}-${System.nanoTime()}.mov").apply { writeBytes(bytes) }
    private fun scan(bytes: ByteArray): QtMeta.Patch? = RandomAccessFile(file(bytes), "r").use { QtMeta.scan(it.channel) }

    private fun openExtractor(uri: Uri) = MediaExtractor().let { with(QtMeta) { it.setSource(ctx, uri) } }
    private fun openRetriever(uri: Uri) = MediaMetadataRetriever().let { with(QtMeta) { it.setSource(ctx, uri) } }

    @Test fun bothReadersGetTheFileWithoutItsEmptyFields() {
        val f = file(film)
        val uri = Uri.fromFile(f)
        for (open in listOf(::openExtractor, ::openRetriever)) {
            K90PhotoReaders.source = null
            open(uri)
            val s = K90PhotoReaders.source!!
            assertEquals(film.size.toLong(), s.size)
            val whole = ByteArray(film.size)
            assertEquals(film.size, s.readAt(0, whole, 0, whole.size))
            assertNull("no empty field is left", scan(whole))
            val text = String(whole, Charsets.ISO_8859_1)
            assertTrue(text.contains("Blackmagic Cam") && text.contains("Reel 7"))
            // all but the metadata is the file's own
            val at = film.size - 208 - stumbles.size
            assertArrayEquals(film.copyOf(at), whole.copyOf(at))
            assertArrayEquals(film.copyOfRange(at + stumbles.size, film.size), whole.copyOfRange(at + stumbles.size, film.size))
            // read a little at a time, into the middle of a buffer: the same bytes
            for (step in listOf(7, 64)) {
                val pieces = ByteArrayOutputStream()
                val buf = ByteArray(step + 5)
                while (true) { val k = s.readAt(pieces.size().toLong(), buf, 3, step); if (k < 0) break; pieces.write(buf, 3, k) }
                assertArrayEquals("$step at a time", whole, pieces.toByteArray())
            }
            assertEquals("at the end", -1, s.readAt(film.size.toLong(), whole, 0, 1))
            s.close()
            assertThrows(IOException::class.java) { s.readAt(0, whole, 0, 8) }
            K90PhotoReaders.source = null
        }
        assertArrayEquals("the file itself isn't touched", film, f.readBytes())
        assertSame("the metadata is read once", QtMeta.patchFor(ctx, uri), QtMeta.patchFor(ctx, uri))
    }

    @Test fun anOrdinaryFileIsOpenedByItsAddress() {
        val uri = Uri.fromFile(file(join(ftyp, box("moov", meta(entry(1, "Apple"))))))
        K90PhotoReaders.tracks[uri] = emptyList(); K90PhotoReaders.rotations[uri] = "0"
        repeat(2) {
            assertNull(QtMeta.patchFor(ctx, uri))
            openExtractor(uri); assertNull(K90PhotoReaders.source)
            openRetriever(uri); assertNull(K90PhotoReaders.source)
        }
        assertEquals(2, K90PhotoReaders.opened.get())
        // one that can't be opened fails as Android says it
        val gone = Uri.fromFile(File(dir, "gone.mov"))
        assertNull(QtMeta.patchFor(ctx, gone))
        assertThrows(IOException::class.java) { openExtractor(gone) }
        assertThrows(IllegalArgumentException::class.java) { openRetriever(gone) }
        K90PhotoProvider.start()
        assertNull(QtMeta.patchFor(ctx, K90PhotoProvider.put("k90-nothing.mov", K90PhotoProvider.Doc("video/quicktime", nothing = true))))
    }

    @Test fun aFileCutShortOrGoneWhileItIsUsedEndsTheRead() {
        val f = file(film)
        openExtractor(Uri.fromFile(f))
        val s = K90PhotoReaders.source!!
        val left = film.size - 50
        RandomAccessFile(f, "rw").use { it.setLength(left.toLong()) }
        val buf = ByteArray(film.size)
        assertEquals("what there is", left, s.readAt(0, buf, 0, buf.size))
        assertNull(scan(buf.copyOf(left - 150) + box("free")))
        assertEquals(10, s.readAt(left - 10L, buf, 0, 40))
        assertEquals("nothing there any more", -1, s.readAt(left + 5L, buf, 0, 8))
        assertTrue(f.delete())
        assertThrows(IOException::class.java) { openRetriever(Uri.fromFile(f)) }
    }

    @Test fun theMetadataIsFoundHoweverTheBoxesSayTheirLength() {
        fun at(vararg parts: ByteArray) = scan(join(*parts))!!.also { assertEquals(stumbles.size, it.bytes.size) }.at.toInt()
        val media = wide("mdat", ByteArray(40))
        assertEquals("a film over 4 GB says it in 64 bits", ftyp.size + media.size + 8, at(ftyp, media, box("moov", stumbles)))
        assertEquals(ftyp.size + 16, at(ftyp, wide("moov", stumbles)))
        assertEquals("no length: to the file's end", ftyp.size + 8, at(ftyp, int(0), "moov".toByteArray(), stumbles))
    }

    @Test fun aLengthThatCannotBeTrueIsLeftAlone() {
        val moov = box("moov", stumbles)
        assertNotNull(scan(join(ftyp, moov)))
        assertNull("shorter than its own header", scan(join(int(5), "mdat".toByteArray(), moov)))
        assertNull("64 bits, shorter than that header", scan(join(int(1), "mdat".toByteArray(), long(10), moov)))
        assertNull("negative", scan(join(int(1), "mdat".toByteArray(), long(-20), moov)))
        assertNull("past the file's end", scan(join(int(1), "mdat".toByteArray(), long(1L shl 40), moov)))
        assertNull("64 bits that aren't there", scan(join(ftyp, int(1), "mdat".toByteArray())))
        assertNull("too large to be metadata", scan(join(ftyp, box("moov", box("meta", hdlr, box("ilst", entry(1, "")), box("free", ByteArray(1 shl 20)))))))
    }

    @Test fun damagedMetadataIsNotRebuilt() {
        val empty = entry(1, "")
        assertNull(QtMeta.rebuildMeta(ByteArray(15)))
        assertNotNull(QtMeta.rebuildMeta(meta(empty)))
        for (bad in listOf(int(7), int(4000), int(-1))) {
            assertNull("a box", QtMeta.rebuildMeta(box("meta", hdlr, box("ilst", empty), bad, "keys".toByteArray())))
            assertNull("an entry", QtMeta.rebuildMeta(meta(empty, join(bad, int(2), ByteArray(16)))))
        }
    }

    @Test fun onlyFieldsWithoutAValueAreLeftOut() {
        // too short to hold a value's box, and one with a name before its value: not judged, kept
        val short = join(int(20), int(2), ByteArray(12))
        val named = box("name", ByteArray(12)).let { join(int(it.size + 8), int(3), it) }
        val out = QtMeta.rebuildMeta(meta(short, entry(1, ""), named))!!
        val want = meta(short, named)
        assertArrayEquals(want, out.copyOf(want.size))
        // the MP4 kind of 'meta' has a version before its boxes: it stays
        val iso = QtMeta.rebuildMeta(box("meta", int(0), hdlr, box("ilst", entry(1, "x"), entry(2, ""))))!!
        val isoWant = box("meta", int(0), hdlr, box("ilst", entry(1, "x")))
        assertArrayEquals(isoWant, iso.copyOf(isoWant.size))
        assertEquals("the rest is free", iso.size - isoWant.size, ByteBuffer.wrap(iso, isoWant.size, 4).int)
        assertFalse(iso.contentEquals(isoWant))
    }
}
