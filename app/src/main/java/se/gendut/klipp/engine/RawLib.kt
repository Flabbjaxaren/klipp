package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteBuffer

/**
 * A RAW video format developed like MotionCam RAW ([McrawConvert]: levels, lens shading, white balance, demosaic, colour
 * and log curve on the GPU): MotionCam's .mcraw ([McrawLib]), Rawr's .rraw ([Rraw]) and a folder of DNGs ([DngSeq]).
 * Each reads its files into the same shape – the metadata as JSON with MotionCam's keys (container, frames, firstFrame,
 * per-frame levels and white balance), the frames as 16-bit CFA samples, the sound as 16-bit PCM – so one develop reads
 * them all. Cinematic RAW (.CRAW) keeps its own develop ([CrawImport]).
 */
internal interface RawLib {
    val available: Boolean
    /** Opens [uri] (a file, or a folder of DNGs); null when it can't be read as this format. */
    fun openSource(ctx: Context, uri: Uri): RawSource?
    /** Container metadata, the frame timestamps (ns) and the first frame's metadata, as one JSON object. */
    fun info(h: Long): String
    /** Decodes frame [index] into [out] (16-bit CFA samples); its metadata as JSON, or null on failure. */
    fun decodeTo(h: Long, index: Int, out: ByteBuffer): String?
    /** Padding rows at the bottom of the frame last decoded (all at or under [limit]). */
    fun emptyBottomRows(h: Long, limit: Int): Int = 0
    /** All the sound, interleaved 16-bit, and the time (ns, the frames' clock) of its first sample; null when none. */
    fun audio(h: Long): Pair<ShortArray, Long>?
    /** A picker card's preview and what the clip is (blocking). */
    fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb?
    /** Reading a frame costs CPU time of its own (lossless JPEG tiles, a DNG file per frame): more threads read. */
    val heavyFrames: Boolean get() = false

    companion object {
        /** The develop for [uri]; null when it is no RAW video this develop reads (a .CRAW goes to [CrawImport]). */
        fun of(ctx: Context, uri: Uri): RawLib? = when (RawKind.of(ctx, uri)) {
            RawKind.MCRAW -> McrawLib
            RawKind.RRAW -> Rraw
            RawKind.DNG -> DngSeq
            RawKind.CRAW, null -> null
        }
    }
}

/** An open RAW source: its handle, closed with what it was read from. */
internal class RawSource(val h: Long, private val onClose: () -> Unit) : AutoCloseable {
    override fun close() = onClose()
}

/** The RAW video the import takes, as the picker's cards name them. */
enum class RawKind(val badge: String) {
    RRAW("RAWR"), MCRAW("MCRAW"), CRAW("CRAW"), DNG("DNG");

    companion object {
        /** By a file's name; a folder of DNGs has no extension and is found by [of]. */
        fun ofName(name: String): RawKind? = when {
            name.endsWith(".mcraw", ignoreCase = true) -> MCRAW
            name.endsWith(".rraw", ignoreCase = true) -> RRAW
            name.endsWith(".craw", ignoreCase = true) -> CRAW
            else -> null
        }

        fun of(ctx: Context, uri: Uri): RawKind? = if (DngSeq.isSeq(ctx, uri)) DNG else ofName(displayName(ctx, uri))

        fun displayName(ctx: Context, uri: Uri): String = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty()
    }
}

/** MotionCam .mcraw through [Mcraw] (MotionCam's own decoder library). */
internal object McrawLib : RawLib {
    override val available get() = Mcraw.available
    override fun openSource(ctx: Context, uri: Uri): RawSource? = Mcraw.openSource(ctx, uri)?.let { s -> RawSource(s.h) { s.close() } }
    override fun info(h: Long) = Mcraw.info(h)
    override fun decodeTo(h: Long, index: Int, out: ByteBuffer) = Mcraw.decodeTo(h, index, out)
    override fun emptyBottomRows(h: Long, limit: Int) = Mcraw.emptyBottomRows(h, limit)
    override fun audio(h: Long) = Mcraw.audio(h)
    override fun thumb(ctx: Context, uri: Uri) = Mcraw.thumb(ctx, uri)
}
