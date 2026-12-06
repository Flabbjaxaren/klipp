package se.gendut.klipp.engine.mix

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/*
 * F68 step 7b: the preview's mix cache (design 3.5, decision 5). One file per order – the whole mix as the reference
 * renders it from the timeline's start (a session with no live controls: the frozen plan), f32 interleaved, bit for bit.
 * A background writer fills it from the start; a feeder plays from it where it is filled, while its own session warms
 * up behind, and hands over to that session at a block's edge (MixFeeder).
 *
 * In the app's cache directory (the system may clear it: nothing is lost), at most [capBytes] in all – the least recently
 * used files go first – and kept across sessions: an order met again (a project opened again, an undo) finds its file.
 * The key is the order's audio (the snapshot's sound, its files and what is made of them, the master), the files'
 * identities, the format and the app's version (another version may render differently): a change of any of them is
 * another file.
 */
internal object MixCache {
    const val FORMAT = 1
    private const val MAGIC = 0x4B4D5843 // "KMXC"
    const val HEADER = 64
    @Volatile var capBytes = 1L shl 30
    @Volatile private var root: File? = null

    /** The cache's directory ([context]'s cache dir; tests set their own). */
    fun init(dir: File) { root = dir.apply { mkdirs() } }
    fun dir(context: android.content.Context): File = root ?: File(context.cacheDir, "mixcache").also { init(it) }

    /** A key's file name: the hex of a hash of everything the mix depends on. */
    fun keyOf(parts: List<String>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update("klippmix:$FORMAT".toByteArray())
        for (p in parts) { md.update(0); md.update(p.toByteArray()) }
        return md.digest().take(16).joinToString("") { "%02x".format(it) }
    }

    /** What is filled of each file now (frames), in this process: the writers say it as they go. */
    private val frontiers = ConcurrentHashMap<String, AtomicLong>()

    /** A file of [key] for [plan]'s format and length: what is filled of it, or null when there is none. */
    class Handle(val key: String, val file: File, val format: TrackFormat, val totalFrames: Long) {
        internal val filled: AtomicLong = frontiers.getOrPut(key) { AtomicLong(readFilled(file, format, totalFrames)) }.also { f ->
            // (what this process knows is checked against the file: one deleted or cut short – the system clears caches –
            // holds only what its length holds)
            val holds = if (!file.isFile) 0L else minOf(f.get(), maxOf(0L, (file.length() - HEADER) / (format.channels * 4L)))
            if (holds < f.get()) f.set(holds)
        }
        /** Frames filled from the start (all of them: complete). */
        val frontier: Long get() = filled.get()
        val complete: Boolean get() = frontier >= totalFrames
        private var raf: RandomAccessFile? = null
        private var bb: ByteBuffer? = null

        /** Up to [frames] frames from [frame] into [dest] – only what is filled; the frames read (0: none there yet). */
        /** As [read]; a file gone or cut short throws [java.io.IOException] (the frontier then held back to what it holds). */
        @Synchronized fun read(frame: Long, frames: Int, dest: FloatArray): Int {
            val n = minOf(frames.toLong(), frontier - frame).toInt()
            if (n <= 0) return 0
            if (!file.isFile || file.length() < HEADER + (frame + n) * format.channels * 4L) {
                runCatching { raf?.close() }; raf = null
                filled.set(if (file.isFile) maxOf(0L, (file.length() - HEADER) / (format.channels * 4L)) else 0L)
                throw java.io.IOException("the mix cache's file $key is gone or shorter than said")
            }
            val ch = format.channels
            val r = raf ?: RandomAccessFile(file, "r").also { raf = it }
            val buf = bb?.takeIf { it.capacity() >= n * ch * 4 } ?: ByteBuffer.allocate(n * ch * 4).order(ByteOrder.LITTLE_ENDIAN).also { bb = it }
            buf.clear(); buf.limit(n * ch * 4)
            r.channel.read(buf, HEADER + frame * ch * 4)
            buf.flip()
            buf.asFloatBuffer().get(dest, 0, n * ch)
            return n
        }

        @Synchronized fun close() { runCatching { raf?.close() }; raf = null }
    }

    /** The handle of [key]'s file for an order of [format] and [totalFrames] (made when it is filled first). */
    fun handle(dir: File, key: String, format: TrackFormat, totalFrames: Long): Handle =
        Handle(key, File(dir, "$key.f32"), format, totalFrames).also { touch(it.file) }

    private fun touch(f: File) { if (f.exists()) f.setLastModified(System.currentTimeMillis()) }

    /** The frames a file says are filled (0: none, or not a file of this format and length). */
    internal fun readFilled(file: File, format: TrackFormat, totalFrames: Long): Long {
        if (!file.isFile || file.length() < HEADER) return 0
        return runCatching {
            RandomAccessFile(file, "r").use { r ->
                val h = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
                r.channel.read(h, 0); h.flip()
                if (h.int != MAGIC || h.int != FORMAT || h.int != format.sampleRate || h.int != format.channels || h.long != totalFrames) return 0
                val filled = h.long
                // (what the file holds: never more than its length says)
                minOf(filled, (file.length() - HEADER) / (format.channels * 4L), totalFrames)
            }
        }.getOrDefault(0)
    }

    /**
     * Fills [handle]'s file from the start with [plan] rendered from the timeline's start, without live controls, until
     * it is complete or [stopped] (checked between blocks). What is filled already is rendered again (no state can be had
     * without it) but not written again. Returns the frames filled. Room is made first: the least recently used files go
     * until this one fits under [capBytes]; if it can't, nothing is written.
     */
    fun fill(handle: Handle, plan: MixPlan, stopped: () -> Boolean, threads: Int = 1, block: Int = 4096, said: (Long) -> Unit = {}): Long {
        val ch = plan.format.channels
        val size = HEADER + plan.totalFrames * ch * 4
        if (!makeRoom(handle.file.parentFile!!, size, keep = handle.file)) return handle.frontier
        // (the file as it is now: one deleted or cut short since is filled from where it really ends)
        val onDisk = if (handle.file.isFile) readFilled(handle.file, plan.format, plan.totalFrames) else 0L
        if (onDisk < handle.frontier) handle.filled.set(onDisk)
        RandomAccessFile(handle.file, "rw").use { r ->
            if (handle.frontier == 0L) { r.setLength(0); header(r, plan, 0) }
            val buf = FloatArray(block * ch)
            val bb = ByteBuffer.allocate(block * ch * 4).order(ByteOrder.LITTLE_ENDIAN)
            var lastSaid = 0L
            try { MixSession.open(plan, checkCancelled = { if (stopped()) throw java.util.concurrent.CancellationException("the cache's order went") }, maxBlockFrames = block).use { s ->
                var at = 0L
                while (at < plan.totalFrames) {
                    if (stopped()) break
                    val n = minOf(block.toLong(), plan.totalFrames - at).toInt()
                    s.render(at, n, buf)
                    if (at + n > handle.frontier) {
                        // (only what isn't there yet: a block that reaches past the frontier is written from it)
                        val from = maxOf(at, handle.frontier)
                        val skip = (from - at).toInt()
                        bb.clear(); bb.asFloatBuffer().put(buf, skip * ch, (n - skip) * ch)
                        bb.limit((n - skip) * ch * 4)
                        r.channel.write(bb, HEADER + from * ch * 4)
                        handle.filled.set(at + n)
                        // (the header says it now and then – a restart finds what is filled – and at the end)
                        if (at + n - lastSaid >= plan.format.sampleRate || at + n == plan.totalFrames) { header(r, plan, at + n); lastSaid = at + n; said(at + n) }
                    }
                    at += n
                }
            } } catch (e: java.util.concurrent.CancellationException) {
                // (stopped inside a block: what is filled stays)
            }
            // (however it ended – done, stopped between blocks or inside one – the header says what is filled)
            header(r, plan, handle.frontier)
        }
        return handle.frontier
    }

    private fun header(r: RandomAccessFile, plan: MixPlan, filled: Long) {
        val h = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        h.putInt(MAGIC).putInt(FORMAT).putInt(plan.format.sampleRate).putInt(plan.format.channels).putLong(plan.totalFrames).putLong(filled)
        h.position(HEADER); h.flip()
        r.channel.write(h, 0)
    }

    /** Room for [size] more bytes under the cap, the least recently used files deleted first ([keep] never). */
    @Synchronized internal fun makeRoom(dir: File, size: Long, keep: File): Boolean {
        if (size > capBytes) return false
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".f32") }.orEmpty().filter { it != keep }.sortedBy { it.lastModified() }
        var used = files.sumOf { it.length() } + (if (keep.exists()) keep.length() else 0)
        val need = size - (if (keep.exists()) keep.length() else 0)
        for (f in files) {
            if (used + need <= capBytes) break
            val l = f.length()
            if (f.delete()) { used -= l; frontiers.remove(f.name.removeSuffix(".f32")) }
        }
        return used + need <= capBytes
    }

    /** (tests) forget what this process knows of the files' frontiers. */
    internal fun forget() = frontiers.clear()
}
