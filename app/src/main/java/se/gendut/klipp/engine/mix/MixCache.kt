package se.gendut.klipp.engine.mix

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
 *
 * Ownership, one registry for all of it (under this object's lock): a key's [Handle] is one object in this process while
 * anyone uses it – an order, a writer ([open] / [Handle.release]); its read handle is closed when the last use is
 * released, and a use released can't read any more. One writer at a time per file ([fill] waits, on its own thread, for
 * the one before). A fill reserves the file's whole size before it writes; room is made by deleting only files no one
 * uses, counting what is reserved, and never past the disk's free space less [freeReserve].
 */
internal object MixCache {
    const val FORMAT = 1
    private const val MAGIC = 0x4B4D5843 // "KMXC"
    const val HEADER = 64
    @Volatile var capBytes = 1L shl 30
    /** What a fill leaves free on the disk (as the export's own check). */
    @Volatile var freeReserve = 256L shl 20
    /** (tests) the disk's free space. */
    @Volatile internal var usable: (File) -> Long = { it.usableSpace }
    @Volatile private var root: File? = null
    /** (tests) called when a fill has ended, before it returns. */
    @Volatile internal var afterFill: ((Handle) -> Unit)? = null
    /** (tests) how a file made room for is removed. */
    @Volatile internal var unlink: (File) -> Unit = { it.delete() }

    /**
     * When a writer may go on (checked between its blocks): the app in front, no export running, no seek warming up –
     * playback, seeks and the export go first. A writer waits, it doesn't stop.
     */
    @Volatile var mayFill: () -> Boolean = { foreground && !exporting && !MixPreview.anyWarming }
    @Volatile var foreground = true
    @Volatile var exporting = false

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

    private val lock = Object()
    /** The handles in use: one per key. */
    private val handles = HashMap<String, Handle>()

    /** A key's file in use: what is filled of it; read it while the use isn't released. */
    class Handle internal constructor(val key: String, val file: File, val format: TrackFormat, val totalFrames: Long, filledFrom: Long) {
        internal val filled = AtomicLong(filledFrom)
        /** Frames filled from the start (all of them: complete). */
        val frontier: Long get() = filled.get()
        val complete: Boolean get() = frontier >= totalFrames
        // (under MixCache's lock)
        internal var users = 0
        internal var writer: Any? = null
        internal var reserved = 0L
        // (under this handle's monitor)
        private var raf: RandomAccessFile? = null
        private var bb: ByteBuffer? = null
        @Volatile private var released = false

        /** The file's size when complete. */
        val size: Long get() = HEADER + totalFrames * format.channels * 4L

        /**
         * Up to [frames] frames from [frame] into [dest] – only what is filled; the frames read (0: none there yet). A file
         * gone or cut short – or every use released – throws [java.io.IOException]: a cache miss, not a failure.
         */
        @Synchronized fun read(frame: Long, frames: Int, dest: FloatArray): Int {
            if (released) throw java.io.IOException("the mix cache's file $key is released")
            val n = minOf(frames.toLong(), frontier - frame).toInt()
            if (n <= 0) return 0
            if (!file.isFile || file.length() < HEADER + (frame + n) * format.channels * 4L) {
                closeLocked()
                filled.set(if (file.isFile) maxOf(0L, (file.length() - HEADER) / (format.channels * 4L)) else 0L)
                throw java.io.IOException("the mix cache's file $key is gone or shorter than said")
            }
            val ch = format.channels
            val r = raf ?: RandomAccessFile(file, "r").also { raf = it }
            val buf = bb?.takeIf { it.capacity() >= n * ch * 4 } ?: ByteBuffer.allocate(n * ch * 4).order(ByteOrder.LITTLE_ENDIAN).also { bb = it }
            buf.clear(); buf.limit(n * ch * 4)
            try { r.channel.read(buf, HEADER + frame * ch * 4) } catch (e: java.io.IOException) { closeLocked(); throw e }
            buf.flip()
            buf.asFloatBuffer().get(dest, 0, n * ch)
            return n
        }

        /** One use less: the last one closes the read handle (and this object leaves the registry). */
        fun release() = MixCache.release(this)

        /** (tests) the read handle open. */
        internal val isOpen: Boolean @Synchronized get() = raf != null

        @Synchronized internal fun closeForGood() { released = true; closeLocked() }
        private fun closeLocked() { runCatching { raf?.close() }; raf = null }

        /** What this process knows checked against the file: one deleted or cut short holds what it holds. */
        internal fun recheck() {
            val holds = if (!file.isFile) 0L else minOf(filled.get(), maxOf(0L, (file.length() - HEADER) / (format.channels * 4L)))
            if (holds < filled.get()) filled.set(holds)
        }
    }

    /** A use of [key]'s file for an order of [format] and [totalFrames] – the one handle there is for it, or a new one. */
    fun open(dir: File, key: String, format: TrackFormat, totalFrames: Long): Handle {
        val file = File(dir, "$key.f32")
        // (the file read outside the registry's lock: used only if there is no handle for it yet)
        val onDisk = readFilled(file, format, totalFrames)
        val h = synchronized(lock) {
            (handles[key]?.takeIf { it.format == format && it.totalFrames == totalFrames }
                ?: Handle(key, file, format, totalFrames, onDisk).also { handles[key] = it }).also { it.users++ }
        }
        h.recheck()
        if (h.file.exists()) h.file.setLastModified(System.currentTimeMillis())
        return h
    }

    /** [open] (the name the callers had). */
    fun handle(dir: File, key: String, format: TrackFormat, totalFrames: Long): Handle = open(dir, key, format, totalFrames)

    /** One more use of [h] (a writer of it). */
    internal fun retain(h: Handle) = synchronized(lock) { h.users++ }

    private fun release(h: Handle) {
        if (synchronized(lock) { dropUse(h) }) h.closeForGood()
    }

    /** (under the lock) one use of [h] less; true when it was the last – [h] out of the registry, to be closed. */
    private fun dropUse(h: Handle): Boolean {
        if (h.users <= 0) return false
        h.users--
        return (h.users == 0 && h.writer == null).also { if (it && handles[h.key] === h) handles.remove(h.key) }
    }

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
     * it is complete or [stopped] (checked between blocks). The file's one writer: another writing it now is waited for (on
     * this thread – never the UI's or the player's); its whole size reserved first (nothing written if there is no room).
     * Between blocks it waits while [mayFill] says no. What is filled already is rendered again (no state can be had
     * without it) but not written again. Returns the frames filled.
     */
    fun fill(handle: Handle, plan: MixPlan, stopped: () -> Boolean, threads: Int = 1, block: Int = 4096, said: (Long) -> Unit = {}, adopt: Boolean = false): Long {
        val me = Any()
        // (the writer's use of the file: its own, or the one its caller took for it – [adopt])
        if (!adopt) retain(handle)
        var owned = false
        try {
            if (!own(handle, me, stopped)) return handle.frontier
            owned = true
            // (room: waited for while other fills still hold theirs – on this thread, as long as it isn't stopped)
            while (true) when (reserve(handle)) {
                Room.Yes -> break
                Room.No -> return handle.frontier
                Room.Wait -> synchronized(lock) { if (stopped()) return handle.frontier; lock.wait(50) }
            }
            write(handle, plan, stopped, block, said)
            return handle.frontier
        } finally {
            // (the writer's end in one step – its place, its reservation and its use: a writer waiting for room, woken by
            // it, finds this file reserved still or no one's, never in use with nothing to wait for)
            val last = synchronized(lock) {
                if (owned) { handle.writer = null; handle.reserved = 0 }
                dropUse(handle).also { lock.notifyAll() }
            }
            if (last) handle.closeForGood()
            afterFill?.invoke(handle)
        }
    }

    /** [me] the file's one writer – waiting for the one before (stopped meanwhile: not). */
    private fun own(h: Handle, me: Any, stopped: () -> Boolean): Boolean = synchronized(lock) {
        while (h.writer != null) { if (stopped()) return false; lock.wait(50) }
        h.writer = me
        true
    }

    internal enum class Room { Yes, No, Wait }

    /**
     * Room for [h]'s whole file under the cap, counting what every fill going on has reserved, and on the disk: the least
     * recently used files no one uses are deleted first. [Room.No]: there is none (nothing deleted for it then);
     * [Room.Wait]: there will be when other fills let their reservations go (one stopped, finishing its block).
     * The directory's listing, the disk's free space and the deleting are done outside the registry's lock – an order
     * opening or letting go of its file never waits for them; under it only the reckoning, and the files to delete
     * renamed out of the cache's names (no order can open one after that).
     */
    internal fun reserve(h: Handle): Room {
        val dir = h.file.parentFile!!.apply { mkdirs() }
        val listed = dir.listFiles { f -> f.isFile && (f.name.endsWith(".f32") || f.name.endsWith(".gone")) }.orEmpty()
        // (a deleting that didn't finish – the process killed in it – finished now)
        listed.filter { it.name.endsWith(".gone") }.forEach { unlink(it) }
        val files = listed.filter { it.name.endsWith(".f32") }.map { Triple(it, it.length(), it.lastModified()) }
        val disk = usable(dir)
        val gone: List<File> = synchronized(lock) {
            val need = h.size
            if (need > capBytes) return Room.No
            // (the disk: what this file still grows by, and a reserve left free)
            val mine = if (h.file.exists()) h.file.length() else 0L
            if (disk - (need - mine) < freeReserve) return Room.No
            // (every file in use counted from the registry – what it holds or has reserved, whether the listing caught it
            // being made or not – and the other files as they were listed)
            val inUse = handles.values.mapTo(HashSet()) { it.file }
            var used = handles.values.filter { it !== h }.sumOf { maxOf(if (it.file.exists()) it.file.length() else 0L, it.reserved) } +
                files.filter { it.first != h.file && it.first !in inUse }.sumOf { it.second }
            val free = files.filter { it.first != h.file && it.first !in inUse }.sortedBy { it.third }
            val pick = ArrayList<File>()
            for ((f, len, _) in free) {
                if (used + need <= capBytes) break
                used -= len; pick += f
            }
            if (used + need > capBytes) return if (handles.values.any { it !== h && it.reserved > 0 }) Room.Wait else Room.No
            h.reserved = need
            pick.mapNotNull { f -> File(dir, "${f.name}.${System.nanoTime()}.gone").takeIf { f.renameTo(it) } }
        }
        gone.forEach { unlink(it) }
        return Room.Yes
    }

    private fun write(handle: Handle, plan: MixPlan, stopped: () -> Boolean, block: Int, said: (Long) -> Unit) {
        val ch = plan.format.channels
        val dir = handle.file.parentFile!!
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
                    // (playback, seeks and the export go first: wait, between blocks)
                    while (!mayFill() && !stopped()) Thread.sleep(100)
                    if (stopped()) break
                    // (the disk again – it may have filled while this waited: what the file still grows by, and the reserve)
                    if (usable(dir) - (handle.size - r.length()) < freeReserve) break
                    val n = minOf(block.toLong(), plan.totalFrames - at).toInt()
                    s.render(at, n, buf)
                    if (at + n > handle.frontier) {
                        // (only what isn't there yet: a block that reaches past the frontier is written from it)
                        val from = maxOf(at, handle.frontier)
                        val skip = (from - at).toInt()
                        bb.clear(); bb.asFloatBuffer().put(buf, skip * ch, (n - skip) * ch)
                        bb.limit((n - skip) * ch * 4)
                        r.channel.write(bb, HEADER + from * ch * 4)
                        // (the file removed meanwhile – the system cleared the cache: written to nothing; nothing is said
                        // filled, and this writer stops)
                        if (!handle.file.isFile) { handle.filled.set(0); break }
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
    }

    private fun header(r: RandomAccessFile, plan: MixPlan, filled: Long) {
        val h = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        h.putInt(MAGIC).putInt(FORMAT).putInt(plan.format.sampleRate).putInt(plan.format.channels).putLong(plan.totalFrames).putLong(filled)
        h.position(HEADER); h.flip()
        r.channel.write(h, 0)
    }

    /** (tests) forget every handle (closed) – as a restart. */
    internal fun forget() {
        val all = synchronized(lock) { handles.values.toList().also { handles.clear() } }
        all.forEach { it.closeForGood() }
    }
}
