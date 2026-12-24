package se.gendut.klipp.engine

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
 * [ProjectPackage.write] keeps to the same limits, so a package Klipp writes is always one it reads back – on a phone
 * with the memory for it: these are the format's limits, and a phone reads within what its own heap holds ([forHeap]).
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
) {
    companion object {
        /**
         * The limits for reading a package into an app heap of [heap] bytes. Under the format's limits is not the same
         * as fitting in this phone's memory: a side file is held as its bytes, then as text, then as parsed JSON –
         * together about seven times its size – so what is read into memory is bounded by a sixteenth of the heap each
         * (the manifest, parsed too, by half of that), never by more than the format allows. Media and entries that
         * are passed over are streamed, and keep the format's limits.
         */
        fun forHeap(heap: Long = Runtime.getRuntime().maxMemory()): PackageLimits {
            val f = PackageLimits()
            val one = (heap / 16).coerceAtLeast(1L shl 20)
            return f.copy(
                maxProjectBytes = minOf(f.maxProjectBytes, one), maxSideBytes = minOf(f.maxSideBytes, one),
                maxManifestBytes = minOf(f.maxManifestBytes, one / 2), maxThumbBytes = minOf(f.maxThumbBytes, one / 2),
            )
        }
    }
}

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
    /** How the names are written when the zip doesn't say UTF-8 itself (a sound pack zipped by an older program: [OwnSounds]). */
    names: java.nio.charset.Charset = Charsets.UTF_8,
) : Closeable {
    private val zip = ZipInputStream(input.buffered(1 shl 16), names)
    private val seen = HashSet<String>()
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
        if (!seen.add(e.name)) throw IOException("the entry ${e.name} is there twice")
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

    /**
     * The rest of the current entry (bounded by its limit). Gathered in pieces and joined once: twice the entry's size
     * at the most, where a growing buffer holds its old and new halves and then the copy (three times and more).
     */
    fun readBytes(): ByteArray {
        val parts = ArrayList<ByteArray>()
        var size = 0
        var buf = ByteArray(1 shl 16)
        var at = 0
        while (true) {
            val n = read(buf, at, buf.size - at)
            if (n < 0) break
            at += n; size += n
            if (at == buf.size) { parts += buf; buf = ByteArray(1 shl 16); at = 0 }
        }
        val out = ByteArray(size)
        var o = 0
        for (p in parts) { p.copyInto(out, o); o += p.size }
        buf.copyInto(out, o, 0, at)
        return out
    }

    /** The current entry as a stream (every byte through the counted [read]). */
    fun stream(): InputStream = object : InputStream() {
        private val one = ByteArray(1)
        override fun read(): Int { while (true) { val n = this@PackageZip.read(one, 0, 1); if (n < 0) return -1; if (n > 0) return one[0].toInt() and 0xFF } }
        override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else this@PackageZip.read(b, off, len)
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
