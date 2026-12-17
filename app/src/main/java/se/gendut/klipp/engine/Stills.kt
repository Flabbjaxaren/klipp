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

    private val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "gif", "bmp", "tif", "tiff")

    /** Whether the file name is a picture's. */
    fun isImageName(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in EXTENSIONS

    /**
     * Whether [uri] is a picture: its type, or – without one, or with a type that says nothing (a file app's
     * "application/octet-stream" for a .tif) – its name ([name], the file's own name when the address doesn't end in it).
     */
    fun isImage(context: Context, uri: Uri?, name: String? = null): Boolean {
        if (uri == null) return false
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (type != null && type != "application/octet-stream") return type.startsWith("image/")
        return isImageName(name ?: uri.lastPathSegment ?: "") || isImageName(uri.lastPathSegment ?: "")
    }

    /** A picture of Klipp's own (a file made by [normalize]): by its name alone, without a context. */
    fun isStillFile(uri: Uri?): Boolean = uri != null && uri.scheme == "file" && isImageName(uri.lastPathSegment ?: "")

    /**
     * The picture at [uri] decoded upright and at most [MAX_SIDE] on its long side, written into [dir]: the file (JPEG,
     * or PNG with transparency) and its size.
     */
    fun normalize(context: Context, uri: Uri, dir: File): Triple<File, Int, Int> {
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create project media folder" }
        // a TIFF: read by Klipp's own decoder (the phone's reads none) – a DNG, a TIFF too, stays with the phone's
        if (isTiff(context, uri)) return tiff(context, uri, MAX_SIDE).let { (bmp, alpha) ->
            try { write(bmp, alpha, dir) } finally { bmp.recycle() }
        }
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
            return write(bmp, alpha, dir)
        } finally {
            bmp.recycle()
        }
    }

    private fun write(bmp: Bitmap, alpha: Boolean, dir: File): Triple<File, Int, Int> {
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
    }

    /**
     * Whether the file at [uri] is a TIFF for [TiffDecoder]: its first bytes say TIFF, and it isn't a DNG (a camera raw,
     * also a TIFF, that the phone's decoder develops) – by its type, its name, or the DNG version tag it carries.
     */
    fun isTiff(context: Context, uri: Uri): Boolean {
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        if (type.contains("dng", ignoreCase = true) || (uri.lastPathSegment ?: "").endsWith(".dng", ignoreCase = true)) return false
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                val src = FdSource(pfd)
                val head = ByteArray(minOf(16L, src.size).toInt())
                src.read(0, head, head.size)
                TiffDecoder.sniff(head) && !TiffDecoder.isDng(src)
            }
        }.getOrDefault(false)
    }

    /** A TIFF decoded upright, at most [maxSide] on its long side, and whether it has transparency. */
    private fun tiff(context: Context, uri: Uri, maxSide: Int): Pair<Bitmap, Boolean> =
        context.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
            val src = FdSource(pfd)
            val head = TiffDecoder.info(src)
            val k = if (maxOf(head.width, head.height) > maxSide) maxSide.toDouble() / maxOf(head.width, head.height) else 1.0
            val w = if (k < 1) (head.width * k).toInt().coerceAtLeast(1) else head.width
            val h = if (k < 1) (head.height * k).toInt().coerceAtLeast(1) else head.height
            val bmp = androidx.core.graphics.createBitmap(w, h)
            try {
                bmp.setHasAlpha(head.alpha)
                TiffDecoder.decode(src, maxSide) { y, argb -> bmp.setPixels(argb, 0, w, 0, y, w, 1) }
                upright(bmp, head.orientation).also { if (it !== bmp) bmp.recycle() } to head.alpha
            } catch (e: Throwable) {
                bmp.recycle()
                throw e
            }
        }

    /** [bmp] turned by TIFF/EXIF Orientation [o] (1 = as stored; 2–8 mirrored and/or turned). */
    private fun upright(bmp: Bitmap, o: Int): Bitmap {
        if (o == 1) return bmp
        val m = android.graphics.Matrix()
        when (o) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> m.setScale(1f, -1f)
            5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
        }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /** An open file as [TiffDecoder.Source], read where asked. */
    private class FdSource(pfd: android.os.ParcelFileDescriptor) : TiffDecoder.Source {
        private val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
        override val size: Long = ch.size()
        override fun read(offset: Long, buf: ByteArray, len: Int) {
            val bb = java.nio.ByteBuffer.wrap(buf, 0, len)
            var at = offset
            while (bb.hasRemaining()) {
                val n = ch.read(bb, at)
                if (n < 0) throw java.io.EOFException("TIFF: read past the end")
                at += n
            }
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
    fun thumbnail(context: Context, uri: Uri, size: Int): Bitmap? = if (isTiff(context, uri)) runCatching { tiff(context, uri, size).first }.getOrNull() else runCatching {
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
