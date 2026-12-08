package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File

/**
 * Pictures (photos, graphics) as media. On import a picture becomes a file of its own in the project's media folder,
 * upright and at most [MAX_SIDE] pixels on its long side: the phone's decoder reads what the engine can't (HEIC, the
 * phone camera's usual format) and turns the picture by its EXIF orientation (a portrait photo stored on its side came
 * in lying down), and a 50-megapixel photo would take 200 MB as a texture in every frame it is in. A picture with
 * transparency is kept as PNG (a logo over the film), the rest as JPEG. The engine knows the file as a still; playback
 * and the export show it as an image for as long as its clip lasts.
 */
object Stills {
    /** The long side a picture is brought down to: room for a 4K film and a slow zoom into it. */
    const val MAX_SIDE = 4096

    private val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "gif", "bmp")

    /** Whether the file name is a picture's. */
    fun isImageName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in EXTENSIONS

    /** Whether [uri] is a picture: its type, or (a file of Klipp's own) its name. */
    fun isImage(context: Context, uri: Uri?): Boolean {
        if (uri == null) return false
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (type != null) return type.startsWith("image/")
        return isImageName(uri.lastPathSegment ?: "")
    }

    /** A picture of Klipp's own (a file made by [normalize]): by its name alone, without a context. */
    fun isStillFile(uri: Uri?): Boolean = uri != null && uri.scheme == "file" && isImageName(uri.lastPathSegment ?: "")

    /**
     * The picture at [uri] decoded upright and at most [MAX_SIDE] on its long side, written into [dir]: the file (JPEG,
     * or PNG with transparency) and its size.
     */
    fun normalize(context: Context, uri: Uri, dir: File): Triple<File, Int, Int> {
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create project media folder" }
        val src = ImageDecoder.createSource(context.contentResolver, uri)
        var alpha = false
        val bmp = ImageDecoder.decodeBitmap(src) { d, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val long = maxOf(w, h)
            if (long > MAX_SIDE) {
                val k = MAX_SIDE.toDouble() / long
                d.setTargetSize((w * k).toInt().coerceAtLeast(1), (h * k).toInt().coerceAtLeast(1))
            }
            // (a software bitmap: compress() can't read a hardware one)
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            alpha = info.mimeType == "image/png" || info.mimeType == "image/webp" || info.mimeType == "image/gif"
        }
        try {
            // PNG when the picture has transparency: a PNG, WebP or GIF that says it has (as before), or any other
            // format whose decoded picture really holds a pixel that isn't opaque (F110: an AVIF or HEIF with
            // transparency became a JPEG – black where it was clear). A photo decoded with an alpha channel it doesn't
            // use stays a JPEG.
            val png = bmp.hasAlpha() && (alpha || hasTransparentPixel(bmp))
            val out = File(dir, "${java.util.UUID.randomUUID()}.${if (png) "png" else "jpg"}")
            publish(out) { o ->
                check(bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, if (png) 100 else 94, o)) { "Cannot write the picture" }
            }
            return Triple(out, bmp.width, bmp.height)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * [out] written by [write] whole or not at all: to a part file of its own, renamed once written – a failure (a full
     * disk, an error mid-compress) deletes the part. The picture was written straight into the project's media folder,
     * and a failure left a half file there that nothing knew of (the alpha.14 review's B15).
     */
    internal fun publish(out: File, write: (java.io.OutputStream) -> Unit) {
        val part = File(out.path + ".part")
        try {
            part.outputStream().use(write)
            check(part.renameTo(out)) { "Cannot write the picture" }
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
    }

    /** The bitmap has a pixel that isn't fully opaque (read row by row). */
    internal fun hasTransparentPixel(bmp: Bitmap): Boolean {
        val row = IntArray(bmp.width)
        for (y in 0 until bmp.height) {
            bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
            for (p in row) if ((p ushr 24) != 0xFF) return true
        }
        return false
    }

    /** A small picture for the media panel and the timeline (at most [size] on its long side). */
    fun thumbnail(context: Context, uri: Uri, size: Int): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
            val long = maxOf(info.size.width, info.size.height)
            if (long > size) {
                val k = size.toDouble() / long
                d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
            }
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull()
}
