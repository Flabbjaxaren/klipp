package se.gendut.klipp.engine

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * What a project package may hold, counted in the bytes the zip actually gives (never its headers' claimed sizes).
 * The project, side file, manifest and thumbnail are read into memory, so they are bounded each and together; media
 * are streamed to disk (bounded by the free space, see [ProjectPackage.read]) and only by [maxTotalBytes].
 * [ProjectPackage.write] keeps to the same limits, so a package Klipp writes is always one it reads back.
 */
internal data class PackageLimits(
    val maxEntries: Int = 50_000,
    val maxNameChars: Int = 1_024,
    val maxProjectBytes: Long = 64L shl 20,
    val maxSideBytes: Long = 64L shl 20,
    val maxManifestBytes: Long = 16L shl 20,
    val maxThumbBytes: Long = 16L shl 20,
    /** Entries this Klipp doesn't know: passed over, still counted. */
    val maxOtherEntryBytes: Long = 64L shl 20,
    /** Everything but media, together. */
    val maxMetadataBytes: Long = 128L shl 20,
    val maxTotalBytes: Long = 1L shl 40,
)

/** The package is larger than [PackageLimits] allow. */
internal class PackageTooLarge(msg: String) : IOException(msg)

/**
 * A project package's zip, read entry by entry with [PackageLimits]. It wraps (does not extend) [ZipInputStream], so
 * every byte – of the entry being read, and of an entry passed over by [next] – goes through one counted [read]: no
 * inherited closeEntry/skip/readAllBytes path can get around the limits. [check] runs before every read (a coroutine's
 * ensureActive); a thread's interrupt stops it too.
 */
internal class PackageZip(
    input: InputStream,
    private val limits: PackageLimits = PackageLimits(),
    private val check: () -> Unit = {},
) : Closeable {
    private val zip = ZipInputStream(input.buffered(1 shl 16))
    private val names = HashSet<String>()
    private var entries = 0
    private var entry: ZipEntry? = null
    private var entryBytes = 0L
    private var entryLimit = 0L
    private var media = false
    private var totalBytes = 0L
    private var metadataBytes = 0L
    private val skipBuf = ByteArray(1 shl 16)

    /** The next entry (the rest of the current one is read through, counted), or null at the end. */
    fun next(): ZipEntry? {
        if (entry != null) while (read(skipBuf, 0, skipBuf.size) >= 0) Unit
        stop()
        val e = zip.nextEntry
        entry = e
        if (e == null) return null
        if (++entries > limits.maxEntries) throw PackageTooLarge("more than ${limits.maxEntries} entries")
        if (e.name.length > limits.maxNameChars) throw PackageTooLarge("an entry's name is too long")
        if (!names.add(e.name)) throw IOException("the entry ${e.name} is there twice")
        media = !e.isDirectory && e.name.startsWith("media/")
        entryBytes = 0L
        entryLimit = limitOf(e, limits)
        if (e.size > entryLimit) throw PackageTooLarge("${e.name} is too large")
        return e
    }

    /** Reads from the current entry; -1 at its end (or before the first [next]). */
    fun read(b: ByteArray, off: Int, len: Int): Int {
        if (entry == null) return -1
        stop()
        val n = zip.read(b, off, len)
        if (n <= 0) return n
        entryBytes += n
        totalBytes += n
        if (!media) metadataBytes += n
        if (entryBytes > entryLimit) throw PackageTooLarge("${entry?.name} is too large")
        if (totalBytes > limits.maxTotalBytes) throw PackageTooLarge("too large unpacked")
        if (metadataBytes > limits.maxMetadataBytes) throw PackageTooLarge("the project's files are too large")
        return n
    }

    fun read(b: ByteArray): Int = read(b, 0, b.size)

    /** The rest of the current entry (bounded by its limit). */
    fun readBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        while (true) { val n = read(buf, 0, buf.size); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    private fun stop() {
        check()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("interrupted")
    }

    override fun close() = zip.close()

    companion object {
        const val PROJECT = "project.fcproj"
        const val SIDE = "side.json"
        const val MANIFEST = "klipp.json"
        const val THUMB = "thumb.jpg"

        fun limitOf(e: ZipEntry, l: PackageLimits): Long = when {
            e.isDirectory -> 0L
            e.name == PROJECT -> l.maxProjectBytes
            e.name == SIDE -> l.maxSideBytes
            e.name == MANIFEST -> l.maxManifestBytes
            e.name == THUMB -> l.maxThumbBytes
            e.name.startsWith("media/") -> l.maxTotalBytes
            else -> l.maxOtherEntryBytes
        }
    }
}
