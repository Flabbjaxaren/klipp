package se.gendut.klipp.engine

import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/**
 * Putting a whole, checked file in place of one the user chose to replace. A document from the system's file picker
 * can only be written in place – there is no sibling to write beside it and rename over it – and writing truncates
 * it first, so the earlier file's bytes are copied into the app before it is opened for writing. When the new file
 * doesn't land whole (a write error, a pulled card, a permission gone, a read-back that doesn't check out), that copy
 * is written back; when even that fails, the copy stays in the app ([Result.Kept]) for the user to save elsewhere.
 * A copy also stays when the app dies in the middle: [kept] finds it again.
 */
object PackagePublish {
    sealed class Result {
        /** The new file is in place, read back and checked; the copy of the earlier one is gone. */
        object Published : Result()
        /** The new file didn't land ([cause]); the earlier file is back as it was. */
        class Restored(val cause: Exception) : Result()
        /** The new file didn't land ([cause]) and the earlier one couldn't be put back: its bytes are in [keep]. */
        class Kept(val keep: File, val cause: Exception) : Result()
    }

    /** Thrown before the destination is opened for writing: its earlier bytes couldn't be read and kept. */
    class EarlierUnreadable(cause: Throwable?) : IOException(cause)

    /** Thrown inside [replace] when the destination, read back, doesn't hold the new file's bytes. */
    class NotLanded : IOException("the new file did not land: the read-back differs from it")

    /** What a copy is written as until it is whole (a name [kept] never lists). */
    private const val PART = ".part"
    private const val BUF = 1 shl 16

    /**
     * Whether the destination already holds bytes (an earlier file the user chose to replace), so a failed write must
     * not cut it off or remove it. [reportedSize]: the size the provider lists, null when it lists none. A provider that
     * lists no size, or 0 for a file that isn't empty, would otherwise make an earlier file look like the empty one
     * the picker just made: the first byte decides. Only an empty or missing destination is the export's own.
     */
    fun holdsBytes(reportedSize: Long?, open: () -> InputStream?): Boolean {
        if (reportedSize != null && reportedSize > 0) return true
        return try {
            open()?.use { it.read() >= 0 } ?: true
        } catch (e: FileNotFoundException) {
            false
        } catch (e: Exception) {
            // not readable: what it holds is unknown, so it counts as an earlier file (the copy then stops before writing)
            true
        }
    }

    /**
     * Replaces the destination ([openIn] reads it, [openOut] truncates and writes it) with [newFile]. Its earlier
     * bytes go to [keep] first (synced, written as a part file and then renamed, so a half copy is never taken for
     * one); if they can't be read, [EarlierUnreadable] is thrown and the destination is never opened for writing.
     * The destination is read back after the copy and counts as replaced only when it holds exactly [newFile]'s bytes:
     * a provider that takes the write but leaves the earlier file in place (itself a valid package) must not be taken
     * for the new one, or the only copy of the earlier file would go. [check] (optional) reads it back once more and
     * throws when it doesn't check out for the caller.
     */
    fun replace(
        newFile: File, keep: File, openIn: () -> InputStream?, openOut: () -> OutputStream?,
        check: ((InputStream) -> Unit)? = null,
    ): Result {
        val part = File(keep.parentFile, keep.name + PART)
        try {
            keep.parentFile?.mkdirs()
            (openIn() ?: throw IOException("cannot be read")).use { i ->
                FileOutputStream(part).use { o -> i.copyTo(o, BUF); o.flush(); o.fd.sync() }
            }
            if (!part.renameTo(keep)) throw IOException("cannot keep a copy")
        } catch (e: Exception) {
            part.delete()
            throw if (e is EarlierUnreadable) e else EarlierUnreadable(e)
        }
        val cause = try {
            (openOut() ?: throw IOException("cannot be written")).use { o -> newFile.inputStream().use { it.copyTo(o, BUF) } }
            if (!(openIn() ?: throw IOException("cannot be read back")).use { sameBytes(newFile, it) })
                throw NotLanded()
            if (check != null) (openIn() ?: throw IOException("cannot be read back")).use(check)
            keep.delete()
            return Result.Published
        } catch (e: Exception) {
            e
        }
        // the new file didn't land: the earlier one back (unless it never was touched)
        val back = runCatching {
            if (!sameAs(keep, openIn)) {
                (openOut() ?: throw IOException("cannot be written")).use { o -> keep.inputStream().use { it.copyTo(o, BUF) } }
                sameAs(keep, openIn)
            } else true
        }.getOrDefault(false)
        if (!back) return Result.Kept(keep, cause)
        keep.delete()
        return Result.Restored(cause)
    }

    /**
     * Saves a copy kept in the app ([find] gives it) to a destination the user chose, working on [io]. A destination
     * that [holds] an earlier file is replaced through [replace], which returns only once the copy is in place and
     * checked; an empty one is written ([openOut]) and read back ([openIn]; [notWhole] is thrown when it doesn't hold
     * the copy's bytes). The kept copy is removed only once the destination is known whole. On a failure or a
     * cancellation – also one that lands as [io] hands back, after the kept copy is already gone – the destination
     * is removed ([removeNew]) only while it is the save's own and not known whole, so one whole copy always stays.
     */
    suspend fun saveKept(
        io: CoroutineContext,
        find: () -> File,
        holds: () -> Boolean,
        replace: (File) -> Unit,
        openOut: () -> OutputStream,
        openIn: () -> InputStream,
        notWhole: () -> Exception,
        removeNew: () -> Unit,
    ) {
        val ours = AtomicBoolean(false)
        val published = AtomicBoolean(false)
        try {
            withContext(io) {
                val f = find()
                if (holds()) replace(f)
                else {
                    ours.set(true)
                    openOut().use { o -> f.inputStream().use { it.copyTo(o, BUF) } }
                    if (!openIn().use { sameBytes(f, it) }) throw notWhole()
                }
                published.set(true)
                f.delete()
            }
        } catch (e: Throwable) {
            if (ours.get() && !published.get()) removeNew()
            throw e
        }
    }

    /**
     * Writes a new package to a destination the user chose, working on [io]: [holds] tells whether it holds an earlier
     * file, [write] makes the package there (replacing that earlier file, or into the empty destination) and returns
     * only once the package is read back and checked. On a failure or a cancellation – also one that lands as [io]
     * hands back, after the package was already checked whole – the destination is removed ([removeNew]) only while
     * it was empty before and the package isn't known whole: a checked package is never taken away, and an earlier
     * file is never removed here (its replace puts it back or keeps it).
     */
    suspend fun <T> writeNew(io: CoroutineContext, holds: () -> Boolean, write: (replacing: Boolean) -> T, removeNew: () -> Unit): T {
        val ours = AtomicBoolean(false)
        val published = AtomicBoolean(false)
        try {
            return withContext(io) {
                val replacing = holds()
                ours.set(!replacing)
                write(replacing).also { published.set(true) }
            }
        } catch (e: Throwable) {
            if (ours.get() && !published.get()) removeNew()
            throw e
        }
    }

    /** Whether the destination holds exactly [file]'s bytes. */
    private fun sameAs(file: File, openIn: () -> InputStream?): Boolean = (openIn() ?: return false).use { sameBytes(file, it) }

    /** Whether [input] holds exactly [file]'s bytes (read to its end, or to the first difference). */
    fun sameBytes(file: File, input: InputStream): Boolean {
        val a = ByteArray(BUF)
        val b = ByteArray(BUF)
        file.inputStream().use { f ->
            while (true) {
                val n = fill(f, a)
                val m = fill(input, b)
                if (n != m || !a.copyOf(n).contentEquals(b.copyOf(m))) return false
                if (n < BUF) return true
            }
        }
    }

    /** Reads into [buf] until it is full or the stream ends (minSdk 29 has no readNBytes); the count read. */
    private fun fill(i: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) { val r = i.read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return n
    }

    /** The whole copies kept in [dir] (a half one, from an app that died while copying, is not listed). */
    fun kept(dir: File): List<File> = dir.listFiles { f -> f.isFile && !f.name.endsWith(PART) }.orEmpty().sortedBy { it.name }

    /** Removes the half copies in [dir] – only while no copy is being made (before a replace starts). */
    fun sweepParts(dir: File) { dir.listFiles { f -> f.name.endsWith(PART) }.orEmpty().forEach { it.delete() } }
}
