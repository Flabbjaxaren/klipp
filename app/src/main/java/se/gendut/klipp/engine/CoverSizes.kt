package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * The pictures' shapes for [StackCover]: each source's display size (its rotation applied) and whether it may be
 * transparent, read once per file on a background thread and never on the caller's. Until read: null – the picture
 * then covers nothing (what is below it is kept, as before). When a size asked for becomes known, [revision] goes up once
 * and the plans are made again (an explicit change, never per frame).
 *
 * Strict on purpose: leaving a picture out that should have been seen is worse than playing one too many. A video
 * whose pixels aren't square (anamorphic), or whose size or rotation can't be read, stays unknown; a picture file is
 * opaque only as a JPEG (pictures are stored as JPEG, or PNG when they have transparency, see [Stills.normalize]).
 */
object CoverSizes {
    private val known = java.util.concurrent.ConcurrentHashMap<String, StackCover.Picture>()
    /** Read and found unknown (not readable, not square pixels): not read again until the file changes. */
    private val unknown = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val asked = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    @Volatile private var context: Context? = null
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val io by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "coversizes").apply { isDaemon = true } } }

    /** Goes up when a size asked for becomes known (the plans' key). */
    var revision by mutableIntStateOf(0)
        private set

    fun init(c: Context) { context = c.applicationContext }

    /** [uri]'s picture, or null while it isn't known (then it is read in the background). */
    fun of(uri: Uri?): StackCover.Picture? {
        val k = uri?.toString() ?: return null
        known[k]?.let { return it }
        if (unknown.containsKey(k)) return null
        val c = context ?: return null
        if (asked.putIfAbsent(k, true) == null) {
            val gen = generation[k] ?: 0
            io.execute {
                val p = runCatching { read(c, uri) }.getOrNull()
                // (the file changed while it was read: the old file's size is dropped, the next ask reads the new one)
                synchronized(this) {
                    if ((generation[k] ?: 0) == gen) { if (p != null) known[k] = p else unknown[k] = true }
                    asked.remove(k)
                }
                if (p != null) main.post { revision++ }
            }
        }
        return null
    }

    private val generation = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** [uri]'s content changed (SourceIds): its size is read again – the old file's never decides what the new one covers. */
    fun sourceChanged(uri: Uri) {
        val k = uri.toString()
        synchronized(this) { generation.merge(k, 1, Int::plus); known.remove(k); unknown.remove(k); asked.remove(k) }
        main.post { revision++ }
    }

    /** Tests: a known picture. */
    internal fun putForTest(uri: Uri, p: StackCover.Picture?) {
        if (p == null) known.remove(uri.toString()) else known[uri.toString()] = p
    }

    private fun read(c: Context, uri: Uri): StackCover.Picture? {
        if (Stills.isStillFile(uri)) {
            val name = (uri.lastPathSegment ?: "").lowercase()
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(uri.path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            val opaque = name.endsWith(".jpg") || name.endsWith(".jpeg")
            return StackCover.Picture(o.outWidth, o.outHeight, mayHaveAlpha = !opaque)
        }
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(c, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue
                val w = f.optInt(android.media.MediaFormat.KEY_WIDTH) ?: return null
                val h = f.optInt(android.media.MediaFormat.KEY_HEIGHT) ?: return null
                if (w <= 0 || h <= 0) return null
                // (pixels that aren't square: the picture's shape isn't its size – not judged)
                val sw = f.optInt("sar-width"); val sh = f.optInt("sar-height")
                if (sw != null && sh != null && sw > 0 && sh > 0 && sw != sh) return null
                // the rotation: the track's, else the file's (the retriever reads the container's)
                val rot = f.optInt(android.media.MediaFormat.KEY_ROTATION) ?: rotationOf(c, uri) ?: return null
                return if (rot % 180 != 0) StackCover.Picture(h, w) else StackCover.Picture(w, h)
            }
            return null
        } finally { ex.release() }
    }

    private fun rotationOf(c: Context, uri: Uri): Int? {
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setDataSource(c, uri)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) { null } finally { r.release() }
    }

    private fun android.media.MediaFormat.optInt(k: String): Int? = if (containsKey(k)) runCatching { getInteger(k) }.getOrNull() else null
}
