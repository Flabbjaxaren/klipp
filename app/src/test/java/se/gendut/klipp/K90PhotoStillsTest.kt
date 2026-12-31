package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Size
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.Stills
import se.gendut.klipp.engine.TiffDecoder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/** A file app's documents: a type (or none, or a crash when it is asked for), and a file (or none). */
class K90PhotoProvider : ContentProvider() {
    class Doc(val type: String?, val file: File? = null, val crashes: Boolean = false, val nothing: Boolean = false)

    override fun onCreate() = true
    private fun doc(uri: Uri) = docs[uri.lastPathSegment ?: ""]
    override fun getType(uri: Uri): String? = doc(uri)?.let { if (it.crashes) throw SecurityException("not yours") else it.type }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val d = doc(uri)
        if (d?.nothing == true) return null
        return ParcelFileDescriptor.open(d?.file ?: throw FileNotFoundException("$uri"), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "se.gendut.klipp.k90.photos"
        val docs = ConcurrentHashMap<String, Doc>()

        fun start() {
            docs.clear()
            Robolectric.buildContentProvider(K90PhotoProvider::class.java).create(AUTHORITY)
        }

        fun put(name: String, doc: Doc): Uri {
            docs[name] = doc
            return Uri.parse("content://$AUTHORITY/$name")
        }
    }
}

/**
 * Decode the registered pictures and the preview tests' local files. Shadow only the platform decoder:
 * replacing Stills itself changes its bytecode between sandboxes and loses coverage of the real class.
 * The file fixtures have no EXIF rotation.
 */
@Implements(ImageDecoder::class)
class K90PhotoDecoderShadow {
    class Picture(val bitmap: Bitmap, val mime: String)

    private var target: Size? = null
    private var allocator = -1

    @Implementation fun setTargetSize(width: Int, height: Int) { require(width > 0 && height > 0); target = Size(width, height) }
    @Implementation fun setAllocator(allocator: Int) { this.allocator = allocator }
    @Implementation fun close() {}

    companion object {
        val pictures = ConcurrentHashMap<Uri, Picture>()
        /** Pictures handed out from the in-memory registry, in order. */
        val given = ArrayList<Bitmap>()

        @JvmStatic @Implementation fun decodeBitmap(src: ImageDecoder.Source, listener: ImageDecoder.OnHeaderDecodedListener): Bitmap {
            val uri = ReflectionHelpers.getField<Uri>(src, "mUri")
            val held = pictures[uri]
            val p = held ?: fromFile(uri)
            try {
                val decoder = Shadow.newInstanceOf(ImageDecoder::class.java)
                val info = Shadow.newInstanceOf(ImageDecoder.ImageInfo::class.java)
                Shadow.extract<K90PhotoImageInfoShadow>(info).picture = p
                listener.onHeaderDecoded(decoder, info, src)
                val asked = Shadow.extract<K90PhotoDecoderShadow>(decoder)
                check(asked.allocator == ImageDecoder.ALLOCATOR_SOFTWARE) { "a hardware bitmap: it can't be compressed" }
                val t = asked.target ?: Size(p.bitmap.width, p.bitmap.height)
                val out = Bitmap.createScaledBitmap(p.bitmap, t.width, t.height, true).copy(Bitmap.Config.ARGB_8888, true)
                out.setHasAlpha(p.bitmap.hasAlpha())
                if (held != null) given += out
                return out
            } finally {
                if (held == null) p.bitmap.recycle()
            }
        }

        private fun fromFile(uri: Uri): Picture {
            val path = uri.path?.takeIf { uri.scheme == "file" } ?: throw IOException("not a file")
            val options = BitmapFactory.Options()
            val bitmap = BitmapFactory.decodeFile(path, options) ?: throw IOException("cannot decode picture")
            return Picture(bitmap, options.outMimeType ?: "application/octet-stream")
        }
    }
}

@Implements(ImageDecoder.ImageInfo::class)
class K90PhotoImageInfoShadow {
    lateinit var picture: K90PhotoDecoderShadow.Picture

    @Implementation fun getSize(): Size = Size(picture.bitmap.width, picture.bitmap.height)
    @Implementation fun getMimeType(): String = picture.mime
}

/** Pictures on their way into a project: what counts as one, and the file each becomes – its size, turn and transparency. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90PhotoStillsTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private lateinit var media: File

    @Before fun setUp() {
        dir = File(ctx.cacheDir, "k90-stills").apply { deleteRecursively(); mkdirs() }
        media = File(dir, "project/media")
        K90PhotoProvider.start()
    }

    @After fun tearDown() {
        K90PhotoDecoderShadow.pictures.clear(); K90PhotoDecoderShadow.given.clear()
        K90PhotoProvider.docs.clear()
        dir.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray): Uri = Uri.fromFile(File(dir, name).apply { writeBytes(bytes) })

    private fun picture(name: String, w: Int, h: Int, mime: String, alpha: Boolean, clear: Boolean = false): Uri {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED); if (clear) setPixel(w - 1, h - 1, 0) }
        b.setHasAlpha(alpha)
        return Uri.fromFile(File(dir, name)).also { K90PhotoDecoderShadow.pictures[it] = K90PhotoDecoderShadow.Picture(b, mime) }
    }

    /** An uncompressed little-endian 8-bit TIFF; [extra] adds or replaces tags (tag to value, as LONG). */
    private fun tiff(w: Int, h: Int, orientation: Int = 1, alpha: Boolean = false, extra: Map<Int, Int> = emptyMap(), px: (x: Int, y: Int) -> Int = { _, _ -> Color.RED }): ByteArray {
        val n = if (alpha) 4 else 3
        val tags = sortedMapOf(256 to w, 257 to h, 258 to 0, 259 to 1, 262 to 2, 273 to 0, 274 to orientation, 277 to n, 278 to h, 279 to w * h * n)
        if (alpha) tags[338] = 2
        tags.putAll(extra)
        val depths = 8 + 2 + tags.size * 12 + 4
        val data = depths + 8
        tags[273] = data
        val b = ByteBuffer.allocate(data + w * h * n).order(ByteOrder.LITTLE_ENDIAN)
        b.put("II".toByteArray()).putShort(42).putInt(8).putShort(tags.size.toShort())
        for ((tag, v) in tags) {
            val list = tag == 258
            b.putShort(tag.toShort()).putShort(if (list) 3 else 4).putInt(if (list) n else 1).putInt(if (list) depths else v)
        }
        b.putInt(0)
        repeat(4) { b.putShort(8) }
        for (y in 0 until h) for (x in 0 until w) px(x, y).let { c ->
            b.put(Color.red(c).toByte()).put(Color.green(c).toByte()).put(Color.blue(c).toByte())
            if (alpha) b.put(Color.alpha(c).toByte())
        }
        return b.array()
    }

    private fun saved(): List<String> = media.list().orEmpty().toList()

    // ---------------------------------------------------------------- what is a picture

    @Test fun theTypeDecidesAndTheNameWhenTheTypeSaysNothing() {
        fun put(name: String, type: String?) = K90PhotoProvider.put(name, K90PhotoProvider.Doc(type))
        assertFalse(Stills.isImage(ctx, null, "photo.jpg"))
        assertTrue(Stills.isImage(ctx, put("1001", "image/heic")))
        assertFalse("a film, whatever it is called", Stills.isImage(ctx, put("film.jpg", "video/mp4"), "film.jpg"))
        val any = "application/octet-stream"
        assertTrue(Stills.isImage(ctx, put("scan.tif", any)))
        assertTrue("the file's own name", Stills.isImage(ctx, put("1002", any), "Scan.TIFF"))
        assertTrue("the address's, when the name given has no ending", Stills.isImage(ctx, put("logo.png", any), "logo"))
        assertFalse(Stills.isImage(ctx, put("1003", any)))
        assertFalse(Stills.isImage(ctx, put("1004", any), "notes.txt"))
        assertTrue("no type at all", Stills.isImage(ctx, put("a.webp", null)))
        assertTrue("a file app that fails", Stills.isImage(ctx, K90PhotoProvider.put("b.avif", K90PhotoProvider.Doc(null, crashes = true))))
        assertFalse("an address without a name", Stills.isImage(ctx, Uri.parse("content://${K90PhotoProvider.AUTHORITY}")))
        assertTrue(Stills.isImage(ctx, Uri.parse("content://${K90PhotoProvider.AUTHORITY}"), "x.gif"))
    }

    @Test fun onlyAFileOfKlippsOwnIsAStillByItsAddress() {
        assertFalse(Stills.isStillFile(null))
        assertFalse(Stills.isStillFile(Uri.parse("file:///")))
        assertFalse(Stills.isStillFile(Uri.parse("file:///media/film.mp4")))
        assertFalse(Stills.isStillFile(Uri.parse("content://media/1.png")))
        assertTrue(Stills.isStillFile(Uri.parse("file:///media/1.PNG")))
    }

    @Test fun aCameraRawIsNoTiffThoughItStartsAsOne() {
        val bytes = tiff(4, 4)
        val plain = File(dir, "scan").apply { writeBytes(bytes) }
        fun doc(name: String, type: String?, file: File? = plain) = Stills.isTiff(ctx, K90PhotoProvider.put(name, K90PhotoProvider.Doc(type, file)))
        assertTrue(doc("2001", "image/tiff"))
        assertTrue("known by its bytes, not its name", doc("2002", null))
        assertFalse("by its type", doc("2003", "image/x-adobe-DNG"))
        assertFalse("by its name", doc("IMG.DNG", null))
        assertFalse("by its version tag", Stills.isTiff(ctx, file("raw.tif", tiff(4, 4, extra = mapOf(50706 to 0x0401)))))
        assertFalse("nothing there", doc("2004", null, null))
        assertFalse("the file app gives nothing", Stills.isTiff(ctx, K90PhotoProvider.put("2005", K90PhotoProvider.Doc(null, nothing = true))))
        assertFalse(Stills.isTiff(ctx, Uri.parse("content://${K90PhotoProvider.AUTHORITY}")))
        assertFalse("an empty file", Stills.isTiff(ctx, file("empty.tif", ByteArray(0))))
        assertFalse("a picture of another kind", Stills.isTiff(ctx, file("wrong.tif", "\u0089PNG\r\n\u001a\n0123456789".toByteArray(Charsets.ISO_8859_1))))
    }

    // ---------------------------------------------------------------- import through the phone's decoder

    @Test fun aLargePhotoIsBroughtDownAndItsDecodedPictureLetGo() {
        val (f, w, h) = Stills.normalize(ctx, picture("wide.jpg", 6000, 10, "image/jpeg", alpha = false), media)
        assertEquals("the folder is made", media, f.parentFile)
        assertEquals("jpg", f.extension)
        assertEquals(4096 to 6, w to h)
        val back = BitmapFactory.decodeFile(f.path)
        assertEquals(4096 to 6, back.width to back.height)
        assertTrue(K75LayersStage.near(Color.RED, back.getPixel(2000, 3)))
        assertTrue(K90PhotoDecoderShadow.given.single().isRecycled)
        assertEquals("a line is still one pixel high", 4096 to 1, Stills.normalize(ctx, picture("line.jpg", 5000, 1, "image/jpeg", false), media).let { it.second to it.third })
        assertEquals("a small one keeps its size", 30 to 20, Stills.normalize(ctx, picture("small.jpg", 30, 20, "image/jpeg", false), media).let { it.second to it.third })
        assertEquals(3, saved().size)
    }

    @Test fun transparencyIsKeptWhereThereIsAny() {
        fun kind(name: String, mime: String, alpha: Boolean, clear: Boolean = false) = Stills.normalize(ctx, picture(name, 8, 6, mime, alpha, clear), media).first
        for (type in listOf("png", "webp", "gif")) {
            assertEquals("$type says it has transparency", "png", kind("a.$type", "image/$type", alpha = true).extension)
            assertEquals("$type without", "jpg", kind("b.$type", "image/$type", alpha = false).extension)
        }
        assertEquals("an alpha channel a photo doesn't use", "jpg", kind("photo.heic", "image/heic", alpha = true).extension)
        val clear = kind("cut.avif", "image/avif", alpha = true, clear = true)
        assertEquals("png", clear.extension)
        val back = BitmapFactory.decodeFile(clear.path)
        assertEquals(0, Color.alpha(back.getPixel(7, 5)))
        assertEquals(Color.RED, back.getPixel(0, 0))
    }

    @Test fun aPictureThatCannotBeReadOrKeptLeavesNothing() {
        assertThrows(IOException::class.java) { Stills.normalize(ctx, Uri.fromFile(File(dir, "broken.heic")), media) }
        assertEquals(emptyList<String>(), saved())
        // the project's folder can't be made: a file has its name
        val taken = File(dir, "taken").apply { writeText("x") }
        val photo = picture("p.jpg", 4, 4, "image/jpeg", false)
        assertThrows(IllegalStateException::class.java) { Stills.normalize(ctx, photo, taken) }
        assertTrue("not even decoded", K90PhotoDecoderShadow.given.isEmpty())
        // the finished part can't take its name: the part goes, what was there stays
        val out = File(dir, "out.jpg").apply { mkdirs() }
        File(out, "inside").writeText("kept")
        assertThrows(IllegalStateException::class.java) { Stills.publish(out) { it.write(1) } }
        assertFalse(File(out.path + ".part").exists())
        assertEquals("kept", File(out, "inside").readText())
    }

    @Test fun aThumbnailIsAtMostTheSizeAskedFor() {
        fun size(uri: Uri) = Stills.thumbnail(ctx, uri, 100)!!.let { it.width to it.height }
        assertEquals(100 to 50, size(picture("t1.jpg", 1000, 500, "image/jpeg", false)))
        assertEquals(40 to 80, size(picture("t2.jpg", 40, 80, "image/jpeg", false)))
        assertEquals(1 to 100, size(picture("t3.jpg", 2, 3000, "image/jpeg", false)))
        assertNull(Stills.thumbnail(ctx, Uri.fromFile(File(dir, "gone.jpg")), 100))
    }

    // ---------------------------------------------------------------- import of a TIFF

    @Test fun aTiffIsTurnedUprightByEachOrientation() {
        // six blocks of 8×8 pixels, each its own colour, stored three beside and two above each other
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA)
        val w = 3; val h = 2
        val upright: Map<Int, (Int, Int) -> Pair<Int, Int>> = mapOf(
            1 to { x, y -> x to y }, 2 to { x, y -> w - 1 - x to y }, 3 to { x, y -> w - 1 - x to h - 1 - y }, 4 to { x, y -> x to h - 1 - y },
            5 to { x, y -> y to x }, 6 to { x, y -> h - 1 - y to x }, 7 to { x, y -> h - 1 - y to w - 1 - x }, 8 to { x, y -> y to w - 1 - x },
        )
        for ((o, place) in upright) {
            val uri = file("turned$o.tif", tiff(w * 8, h * 8, o) { x, y -> colors[y / 8 * w + x / 8] })
            val b = Stills.thumbnail(ctx, uri, 1000)!!
            assertEquals("orientation $o", if (o < 5) 24 to 16 else 16 to 24, b.width to b.height)
            for (y in 0 until h) for (x in 0 until w) {
                val (u, v) = place(x, y)
                val c = b.getPixel(u * 8 + 4, v * 8 + 4)
                assertTrue("orientation $o, block $x,$y: ${K75LayersStage.hex(c)}", K75LayersStage.near(colors[y * w + x], c))
            }
        }
    }

    @Test fun aTiffBecomesAPictureTheExportCanShow() {
        val (jpg, w, h) = Stills.normalize(ctx, file("portrait.tif", tiff(24, 16, orientation = 6)), media)
        assertEquals("jpg", jpg.extension)
        assertEquals("upright", 16 to 24, w to h)
        assertTrue(K75LayersStage.near(Color.RED, BitmapFactory.decodeFile(jpg.path).getPixel(8, 12)))
        val (png) = Stills.normalize(ctx, file("logo.tif", tiff(8, 8, alpha = true) { x, _ -> if (x < 4) Color.GREEN else 0 }), media)
        assertEquals("png", png.extension)
        val back = BitmapFactory.decodeFile(png.path)
        assertEquals(listOf(Color.GREEN, 0), listOf(back.getPixel(1, 4), back.getPixel(6, 4)))
        assertTrue("the phone's decoder isn't asked", K90PhotoDecoderShadow.given.isEmpty())
    }

    @Test fun aLongTiffIsBroughtDownButNeverToNothing() {
        fun size(name: String, w: Int, h: Int) = Stills.normalize(ctx, file(name, tiff(w, h)), media).let { it.second to it.third }
        assertEquals(4096 to 1, size("row.tif", 5000, 1))
        assertEquals(1 to 4096, size("column.tif", 1, 5000))
        assertEquals(20 to 10, Stills.thumbnail(ctx, file("thumb.tif", tiff(40, 20)), 20)!!.let { it.width to it.height })
    }

    @Test fun aTiffOfAnUnreadKindSaysWhyAndLeavesNothing() {
        // (its size can be read, its picture not)
        val uri = file("jpeg.tif", tiff(8, 8, extra = mapOf(259 to 7)))
        val e = assertThrows(TiffDecoder.Unsupported::class.java) { Stills.normalize(ctx, uri, media) }
        assertEquals("JPEG compression", e.what)
        assertNull(Stills.thumbnail(ctx, uri, 100))
        assertEquals(emptyList<String>(), saved())
        assertNotNull("the next one comes in", Stills.normalize(ctx, file("fine.tif", tiff(8, 8)), media))
        assertEquals(1, saved().size)
    }
}
