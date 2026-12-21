package se.gendut.klipp.engine

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * The motion of every part of a clip's picture, frame by frame (dense optical flow, rust/src/flow.rs), for motion
 * blur: per source frame a grid of velocities (how far the content there moves in one source frame, as fractions of
 * the picture, display orientation, y down), centered on the frame (the mean of the flow to the next frame and from the
 * previous one).
 *
 * Kept in a file of its own in the app's storage – too big for the project – named by [id]; a project that comes to
 * another phone without it falls back to the camera's movement (see [MotionBlur]). The file: "KFLW", version, grid
 * width and height, frame count, then per frame its source time and the length of its data, then the frames, each
 * gw × gh × 2 16-bit values (fraction × [SCALE], x then y) deflated.
 */
object MotionFlow {
    private const val MAGIC = 0x4B464C57 // "KFLW"
    private const val VERSION = 1
    /** 1/8192 of the picture: a quarter pixel at 1920; at most 4 pictures per frame. */
    private const val SCALE = 8192f

    fun dir(context: Context) = File(context.filesDir, "flow")
    fun file(context: Context, id: String) = File(dir(context), "$id.kflw")

    private val started = System.currentTimeMillis()

    /**
     * The flow files no project names go: each analysis makes a new one, and the one before stayed for good. Kept: one made
     * in this run (Undo may ask for it), and every one when a project's file couldn't be read.
     * Once a run, before the first project is there to edit. Blocking.
     */
    fun sweep(context: Context, projectDir: File, before: Long = started): Int {
        val old = dir(context).listFiles { f -> f.isFile && f.name.endsWith(".kflw") && f.lastModified() < before }.orEmpty().toMutableList()
        if (old.isEmpty()) return 0
        var whole = true
        MediaRefs.eachText(projectDir, 3, { ".media.json" in it.name }) { _, text ->
            if (text == null) whole = false else old.removeAll { it.name.substringBefore('.') in text }
            whole && old.isNotEmpty()
        }
        return if (whole) old.count { it.delete() } else 0
    }

    /** The flow of [id], or null if it is not on this phone (or unreadable). */
    fun open(context: Context, id: String): Field? = file(context, id).takeIf { it.isFile }?.let { runCatching { Field(it) }.getOrNull() }

    /**
     * Collects the frames of an analysis and writes the file at [close]. [rotation]: degrees clockwise from the
     * decoder's buffer to display orientation – the grid and the vectors are turned upright here.
     */
    class Writer(private val out: File, private val rotation: Int) {
        private val times = ArrayList<Double>()
        private val blobs = ArrayList<ByteArray>()
        private var gw = 0
        private var gh = 0
        private val deflater = Deflater(6)

        /**
         * One frame: [grid] = nativeFlowFrame's response (`[gw, gh, dx, dy, …]`, px per frame at the work size
         * [workW]×[workH], buffer orientation).
         */
        fun add(t: Double, grid: FloatArray, workW: Int, workH: Int) {
            if (grid.size < 2) return
            val bw = grid[0].toInt(); val bh = grid[1].toInt()
            if (bw <= 0 || bh <= 0 || grid.size < 2 + bw * bh * 2) return
            val turned = rotation == 90 || rotation == 270
            val dw = if (turned) bh else bw
            val dh = if (turned) bw else bh
            if (gw == 0) { gw = dw; gh = dh }
            if (dw != gw || dh != gh) return
            val bytes = java.nio.ByteBuffer.allocate(dw * dh * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (j in 0 until dh) for (i in 0 until dw) {
                // the buffer cell under display cell (i, j), and its vector as fractions of the buffer picture
                val (ib, jb) = when (rotation) {
                    90 -> j to (bh - 1 - i)
                    180 -> (bw - 1 - i) to (bh - 1 - j)
                    270 -> (bw - 1 - j) to i
                    else -> i to j
                }
                val k = 2 + (jb * bw + ib) * 2
                val du = grid[k] / workW; val dv = grid[k + 1] / workH
                // (as WindowTracker.toDisplay)
                val (dx, dy) = when (rotation) {
                    90 -> -dv to du
                    180 -> -du to -dv
                    270 -> dv to -du
                    else -> du to dv
                }
                bytes.putShort((dx * SCALE).coerceIn(-32767f, 32767f).toInt().toShort())
                bytes.putShort((dy * SCALE).coerceIn(-32767f, 32767f).toInt().toShort())
            }
            deflater.reset()
            deflater.setInput(bytes.array())
            deflater.finish()
            val o = ByteArrayOutputStream(dw * dh)
            val buf = ByteArray(16384)
            while (!deflater.finished()) { val n = deflater.deflate(buf); o.write(buf, 0, n) }
            times += t
            blobs += o.toByteArray()
        }

        val frames get() = times.size

        /** Writes the file (atomically: a temporary file renamed). False if there was nothing to write. */
        fun close(): Boolean {
            deflater.end()
            if (times.isEmpty()) return false
            out.parentFile?.mkdirs()
            val tmp = File(out.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { d ->
                d.writeInt(MAGIC); d.writeInt(VERSION); d.writeInt(gw); d.writeInt(gh); d.writeInt(times.size)
                for (i in times.indices) { d.writeDouble(times[i]); d.writeInt(blobs[i].size) }
                for (b in blobs) d.write(b)
            }
            return tmp.renameTo(out)
        }
    }

    /** A flow file, read a frame at a time (the frames last read are kept). */
    class Field(file: File) : AutoCloseable {
        val gw: Int
        val gh: Int
        /** Source times of the frames, rising. */
        val times: DoubleArray
        private val offsets: LongArray
        private val lengths: IntArray
        private val raf = RandomAccessFile(file, "r")
        private val cache = object : LinkedHashMap<Int, FloatArray>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, FloatArray>?) = size > 4
        }

        init {
            val d = DataInputStream(file.inputStream().buffered())
            try {
                require(d.readInt() == MAGIC) { "not a flow file" }
                require(d.readInt() == VERSION) { "unknown flow version" }
                gw = d.readInt(); gh = d.readInt()
                val n = d.readInt()
                require(gw in 1..4096 && gh in 1..4096 && n in 1..1_000_000) { "bad flow header" }
                times = DoubleArray(n); lengths = IntArray(n); offsets = LongArray(n)
                for (i in 0 until n) { times[i] = d.readDouble(); lengths[i] = d.readInt() }
                var at = 20L + n * 12L
                for (i in 0 until n) { offsets[i] = at; at += lengths[i] }
            } finally {
                d.close()
            }
        }

        /** The source frame interval (the median spacing). */
        val dt: Double = if (times.size < 2) 1.0 / 30 else times.toList().zipWithNext { a, b -> b - a }.sorted()[(times.size - 1) / 2].coerceAtLeast(1e-3)

        /** The frame nearest source time [t]. */
        fun nearest(t: Double): Int {
            val i = times.binarySearch(t)
            if (i >= 0) return i
            val n = -i - 1
            if (n <= 0) return 0
            if (n >= times.size) return times.size - 1
            return if (t - times[n - 1] <= times[n] - t) n - 1 else n
        }

        /** Frame [k]'s velocities: gw × gh × [x, y], fractions of the picture per source frame, y down. */
        @Synchronized
        fun frame(k: Int): FloatArray {
            cache[k]?.let { return it }
            val packed = ByteArray(lengths[k])
            raf.seek(offsets[k]); raf.readFully(packed)
            val raw = ByteArray(gw * gh * 4)
            val inf = Inflater()
            try { inf.setInput(packed); var n = 0; while (n < raw.size && !inf.finished()) n += inf.inflate(raw, n, raw.size - n) } finally { inf.end() }
            val b = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val v = FloatArray(gw * gh * 2) { b.short.toFloat() / SCALE }
            cache[k] = v
            return v
        }

        @Synchronized
        override fun close() = raf.close()
    }

    /** A new id for a flow file. */
    fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(20)
}
