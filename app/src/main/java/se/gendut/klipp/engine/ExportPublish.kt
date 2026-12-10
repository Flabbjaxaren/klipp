package se.gendut.klipp.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Puts a finished export's file where it goes – Movies/Klipp through MediaStore, or a new document in the folder the
 * user chose (Storage Access Framework) – so that it counts as saved only once it is whole and, where the destination
 * is a file, synced to storage. In this order:
 *
 * 1. the whole file is written through the destination's own file descriptor,
 * 2. the stream's buffers are flushed,
 * 3. the data are synced through the still open, writable descriptor ([Out.sync]),
 * 4. the descriptor is closed – once, by its one owner – and an error closing it is the save's error,
 * 5. the destination is checked: its length (where the provider tells it) and that it opens as a video with tracks,
 * 6. it is published (Movies: IS_PENDING=0; a document is visible from its making and counts from here),
 * 7. the export notes it as saved ([ExportGuard.published]); the caller then says so.
 *
 * A cancel or an error before 6 removes only the job's own new entry or document, and nothing is said saved; once
 * published the file stays, whatever comes after. A process killed before 6 leaves a pending entry or an unconfirmed
 * document, which the next start removes ([ExportGuard.interrupted]); killed after 6, the export is reported saved.
 *
 * What syncing can confirm: a MediaStore entry and a document on the phone's or a card's storage are files – fsync
 * returns once the data are on the storage device, and a failure there (EIO, ENOSPC, …) fails the save. A document
 * provider can hand over a pipe instead (a cloud folder, a provider that streams): a pipe can't be synced, and its being
 * closed only means the provider has taken the stream – not that the bytes are stored, let alone durably. There the
 * check in 5 (the length and tracks the provider reports back) is all that can be confirmed, and the save says so in
 * the trace. A file whose filesystem doesn't support syncing (EINVAL, ENOTSUP, ENOSYS) is treated like a pipe – it is
 * not a failure, or such folders couldn't be used at all.
 */
internal object ExportPublish {
    /** What step 3 could confirm. */
    enum class Sync {
        /** fsync returned: the data are on the storage device. */
        SYNCED,
        /** A pipe, or a file whose filesystem doesn't sync: only the provider's own report (step 5) is known. */
        NOT_SUPPORTED,
    }

    /** The destination's writable side. It owns its descriptor: [close] closes it, once; [sync] only while open. */
    interface Out : java.io.Closeable {
        val stream: OutputStream
        fun sync(): Sync
    }

    /** Where the file goes (Movies or a chosen folder; tests give their own). */
    interface Target {
        val uri: Uri
        fun open(): Out
        /** Throws unless the closed file is [length] bytes (where the provider tells) and opens as a video. */
        fun verify(length: Long)
        /** Makes it visible and saved; after this it is never removed. */
        fun publish()
        /** Removes the job's own new entry or document – before [publish] only. */
        fun discard()
    }

    /** The steps as they happen (tests). */
    @Volatile internal var steps: ((String) -> Unit)? = null

    private fun step(s: String) { steps?.invoke(s) }

    /**
     * [file] (the finished export, in the cache) → [target], in the order above; [cancelled] is asked during the copy
     * and once more before publishing, never after. [file] is deleted in the end, saved or not. Returns what the sync
     * confirmed.
     */
    fun save(context: Context, target: Target, file: File, cancelled: () -> Boolean): Sync {
        // recorded before a byte is written: if the process dies before publishing, the next start removes the entry
        ExportGuard.writing(context, target.uri)
        var published = false
        try {
            val length = file.length()
            val sync = write(target.open(), file, length, cancelled)
            target.verify(length); step("verified")
            if (cancelled()) throw kotlinx.coroutines.CancellationException("export cancelled before its file was published")
            target.publish(); published = true; step("published")
            // (from here the file is saved: nothing after this removes it or makes the save fail)
            ExportLatch.atPublished()
            runCatching { ExportGuard.published(context) }.onFailure { se.gendut.klipp.CrashReport.note("export: published mark not written: ${it.message}") }
            step("noted")
            se.gendut.klipp.CrashReport.note(
                if (sync == Sync.SYNCED) "export: saved, synced to storage"
                else "export: saved – the destination can't be synced (a pipe or a filesystem without sync); its length and tracks were checked",
            )
            return sync
        } catch (e: Exception) {
            if (!published) runCatching { target.discard() }.onFailure { se.gendut.klipp.CrashReport.note("export: unsaved file not removed: ${it.message}") }
            throw e
        } finally {
            file.delete()
        }
    }

    /** Steps 1–4 on [out], which this owns from here: written, flushed, synced while open, closed once. */
    internal fun write(out: Out, file: File, length: Long, cancelled: () -> Boolean): Sync {
        var closed = false
        try {
            file.inputStream().use { Exporter.copyFile(it, out.stream, length, cancelled) }
            step("written")
            out.stream.flush(); step("flushed")
            val sync = out.sync(); step("synced ${sync.name.lowercase()}")
            closed = true
            out.close(); step("closed")
            return sync
        } finally {
            // (an error before the close: closed here, its own error not hiding the first)
            if (!closed) runCatching { out.close() }
        }
    }

    // ------------------------------------------------------------------ the real destinations

    /** A descriptor from the provider as an [Out]: the stream owns it (closing the stream closes it). */
    class FdOut(private val s: FileOutputStream) : Out {
        override val stream: OutputStream get() = s
        override fun sync(): Sync = syncFd(s.fd)
        override fun close() = s.close()
    }

    /** Syncs [fd] if it is a file (fstat); a pipe or socket, or a filesystem without sync, is [Sync.NOT_SUPPORTED]. */
    fun syncFd(fd: FileDescriptor): Sync {
        val regular = try {
            OsConstants.S_ISREG(Os.fstat(fd).st_mode)
        } catch (e: ErrnoException) {
            throw IOException(Str.t(R.string.playback_sync_failed, e.message ?: "fstat"), e)
        }
        if (!regular) return Sync.NOT_SUPPORTED
        return try {
            Os.fsync(fd); Sync.SYNCED
        } catch (e: ErrnoException) {
            if (unsupported(e.errno)) Sync.NOT_SUPPORTED else throw IOException(Str.t(R.string.playback_sync_failed, e.message ?: "fsync"), e)
        }
    }

    /** fsync's errors that mean "this file can't be synced" rather than "syncing it failed". */
    fun unsupported(errno: Int) =
        errno == OsConstants.EINVAL || errno == OsConstants.ENOTSUP || errno == OsConstants.EOPNOTSUPP || errno == OsConstants.ENOSYS

    private fun openFd(context: Context, uri: Uri, mode: String): Out {
        val afd = context.contentResolver.openAssetFileDescriptor(uri, mode) ?: error(Str.t(R.string.playback_write_file_failed))
        val s = try { afd.createOutputStream() } catch (e: Exception) { runCatching { afd.close() }; throw e }
        return FdOut(s)
    }

    /** Movies/Klipp: a pending MediaStore entry, published with IS_PENDING=0. */
    class Movies(private val context: Context, override val uri: Uri) : Target {
        override fun open() = openFd(context, uri, "w")
        override fun verify(length: Long) = Exporter.verifyCopy(context, uri, length)
        override fun publish() {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                if (context.contentResolver.update(uri, v, null, null) < 1) error(Str.t(R.string.playback_write_file_failed))
            }
        }
        override fun discard() { context.contentResolver.delete(uri, null, null) }
    }

    /** A new document in the chosen folder: visible from its making; it counts as saved once checked. */
    class Folder(private val context: Context, override val uri: Uri) : Target {
        override fun open() = openFd(context, uri, "wt")
        override fun verify(length: Long) = Exporter.verifyCopy(context, uri, length)
        override fun publish() = Unit
        override fun discard() { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
    }
}
