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
 * What the steps confirm, and what not. Klipp writes through the descriptor the destination hands it; fstat says what
 * kind of descriptor that is – how the bytes are taken, not where the file ends up (a local provider may hand over a
 * pipe, a cloud provider a regular file of its own):
 * - a regular file ([Sync.SYNCED]): fsync on it returned without error. For Movies/Klipp and a folder on the phone's or
 *   its card's storage that means the data reached that storage. Behind another provider's descriptor it is the
 *   acknowledgement of the filesystem or provider behind it – whether and where the provider keeps further copies
 *   (an upload) is not confirmed. A failure (EIO, ENOSPC, …) fails the save.
 * - not a regular file – a pipe or a socket ([Sync.NOT_A_FILE]): it can't be synced; the write and the close succeeding
 *   only means the provider took every byte.
 * - a regular file whose filesystem doesn't support syncing (EINVAL, ENOTSUP, ENOSYS – [Sync.UNSUPPORTED]): not a
 *   failure, or such folders couldn't be used at all; written and closed is what is known.
 * In every case step 5 then reads the destination back through the provider (its length where told, a video with
 * tracks). The physical durability of any storage behind the provider is never confirmed by Klipp. The trace says which
 * case it was.
 */
internal object ExportPublish {
    /** What step 3 could confirm (see the class comment). */
    enum class Sync {
        /** A regular file: fsync on its descriptor returned without error. */
        SYNCED,
        /** A pipe or a socket: can't be synced – written and closed is what is known. */
        NOT_A_FILE,
        /** A regular file whose filesystem doesn't support fsync (EINVAL, ENOTSUP, ENOSYS): written and closed is what is known. */
        UNSUPPORTED,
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
        /** A document from a provider (a chosen folder), not Movies: what lies behind its descriptor isn't Klipp's to see. */
        val provider: Boolean get() = false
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
        return try { copyToTarget(context, target, file, cancelled) } finally { file.delete() }
    }

    /** The selected provider can fail even after creating the document. Reuse the
     * verified render for Movies only before publication and never after Cancel. */
    internal fun folderOrMovies(context: Context, target: Target, file: File, cancelled: () -> Boolean,
                                movies: () -> Uri): Uri {
        try {
            var failed = false
            try {
                copyToTarget(context, target, file, cancelled) { failed = true }
                return target.uri
            } catch (e: Exception) {
                if (!failed || e is kotlinx.coroutines.CancellationException) throw e
                if (cancelled()) throw kotlinx.coroutines.CancellationException("export cancelled before fallback")
                se.gendut.klipp.CrashReport.note("export: folder copy failed: ${e.message}")
                return movies()
            }
        } finally { file.delete() }
    }

    internal val keptRevision = androidx.compose.runtime.mutableIntStateOf(0)

    /** Last destination. If even inserting the row fails, rescue the verified render
     * on the same filesystem without allocating a second copy. */
    internal fun moviesOrKeep(context: Context, file: File, name: String, cancelled: () -> Boolean,
                              create: () -> Target): Uri {
        var beforePublication = true
        try {
            if (cancelled()) throw kotlinx.coroutines.CancellationException("export cancelled")
            val target = create()
            beforePublication = false
            copyToTarget(context, target, file, cancelled) { beforePublication = true }
            return target.uri
        } catch (e: Exception) {
            if (!beforePublication || e is kotlinx.coroutines.CancellationException) throw e
            if (cancelled()) throw kotlinx.coroutines.CancellationException("export cancelled")
            val kept = runCatching {
                val dir = File(context.filesDir, "package-replace").apply { mkdirs() }
                val base = name.replace('/', '-').replace('\u0000', '-').take(48).ifBlank { "Klipp" }
                val extension = file.extension.takeIf { ext -> SoundFormat.entries.any { it.ext == ext } } ?: "mp4"
                val prefix = "video${java.util.UUID.randomUUID()}_"
                fun move(title: String) = java.nio.file.Files.move(file.toPath(),
                    File(dir, "$prefix$title.$extension").toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                try { move(base.dropLastWhile { it.isHighSurrogate() }) }
                catch (_: Exception) { move("Klipp") }
            }.isSuccess
            if (!kept) throw e
            keptRevision.intValue++
            throw IOException(Str.t(R.string.export_video_kept), e)
        } finally { file.delete() }
    }

    private fun copyToTarget(context: Context, target: Target, file: File, cancelled: () -> Boolean,
                             beforePublishFailure: () -> Unit = {}): Sync {
        var published = false
        try {
            // recorded before a byte is written: if the process dies before publishing, the next start removes the entry
            val length = file.length()
            ExportGuard.writing(context, target.uri, length)
            val sync = write(target.open(), file, length, cancelled)
            target.verify(length); step("verified")
            if (cancelled()) throw kotlinx.coroutines.CancellationException("export cancelled before its file was published")
            target.publish(); published = true; step("published")
            // (from here the file is saved: nothing after this removes it or makes the save fail)
            ExportLatch.atPublished()
            runCatching { ExportGuard.published(context) }.onFailure { se.gendut.klipp.CrashReport.note("export: published mark not written: ${it.message}") }
            step("noted")
            se.gendut.klipp.CrashReport.note(confirmed(sync, target.provider))
            return sync
        } catch (e: Exception) {
            if (!published) runCatching { target.discard() }.onFailure {
                se.gendut.klipp.CrashReport.note("export: unsaved file not removed: ${it.message}")
                // (the export may go on to Movies, whose entry takes this one's place in the marks)
                runCatching { ExportGuard.leave(context, target.uri, file.length()) }
            }
            if (!published) beforePublishFailure()
            throw e
        }
    }

    /** What the trace says a save confirmed – nothing more (see the class comment). */
    internal fun confirmed(sync: Sync, provider: Boolean): String =
        "export: saved – written, " + when (sync) {
            Sync.SYNCED -> "fsync returned, closed"
            Sync.NOT_A_FILE -> "closed (a pipe or socket: no fsync possible)"
            Sync.UNSUPPORTED -> "closed (fsync not supported by that filesystem)"
        } + ", read back (length, tracks)" + if (provider) "; storage behind the provider's descriptor not confirmed" else ""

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

    /** Syncs [fd] if it is a regular file (fstat): [Sync.SYNCED]; a pipe or socket is [Sync.NOT_A_FILE], a filesystem without fsync [Sync.UNSUPPORTED]. */
    fun syncFd(fd: FileDescriptor): Sync {
        val regular = try {
            OsConstants.S_ISREG(Os.fstat(fd).st_mode)
        } catch (e: ErrnoException) {
            throw IOException(Str.t(R.string.playback_sync_failed, e.message ?: "fstat"), e)
        }
        if (!regular) return Sync.NOT_A_FILE
        return try {
            Os.fsync(fd); Sync.SYNCED
        } catch (e: ErrnoException) {
            if (unsupported(e.errno)) Sync.UNSUPPORTED else throw IOException(Str.t(R.string.playback_sync_failed, e.message ?: "fsync"), e)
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
        override fun discard() { check(android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri)) { "the provider kept it" } }
        override val provider get() = true
    }
}
