package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * A folder of DNGs as a RAW video – PhotonCamera's raw video ("DNG (folder)": the frames RAW_00001.dng … in a hidden
 * .dng folder, the sound beside it as RAW_MIC.flac; or its ZIP container, the frames in dng.zip) and CinemaDNG folders
 * (uncompressed or lossless JPEG). Each frame is read by the app's own DNG reader (src/main/cpp/dng_jni.cpp) and developed on the GPU like MotionCam RAW (McrawConvert): levels, white
 * balance, the file's lens shading maps, demosaic, colour, log curve. The frames are taken in the order of the number
 * in their names; a number that is missing (a frame the camera dropped) repeats the frame before it, so the clip keeps
 * its length and its sound stays in sync. The rate is the files' FrameRate tag (30 when they have none).
 */
internal object DngSeq : RawLib {
    private val loadError: Throwable? = runCatching { System.loadLibrary("klipp_raw") }.exceptionOrNull()
    override val available get() = loadError == null

    @JvmStatic private external fun nativeInfo(fd: Int): String?
    @JvmStatic private external fun nativeDecodeTo(fd: Int, out: ByteBuffer): String?
    @JvmStatic private external fun nativeInfoAt(fd: Int, at: Long, len: Long): String?
    @JvmStatic private external fun nativeDecodeToAt(fd: Int, at: Long, len: Long, out: ByteBuffer): String?

    /** A frame: a DNG file, or a DNG stored uncompressed in a ZIP – [at] / [len] within [uri]. */
    class Frame(val uri: Uri, val at: Long = 0, val len: Long = -1) {
        fun info(ctx: Context): String? = ctx.contentResolver.openFileDescriptor(uri, "r")?.use { if (len < 0) nativeInfo(it.fd) else nativeInfoAt(it.fd, at, len) }
        fun decodeTo(ctx: Context, out: ByteBuffer): String? =
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { if (len < 0) nativeDecodeTo(it.fd, out) else nativeDecodeToAt(it.fd, at, len, out) }
    }

    private class Seq(val ctx: Context, val frames: List<Frame>, val sound: Uri?, val info: String)
    private val open = ConcurrentHashMap<Long, Seq>()
    private val ids = AtomicLong(1)

    /** A folder (a document of a picked tree) that holds DNGs itself or in a ".dng" folder inside it. */
    fun isSeq(ctx: Context, uri: Uri): Boolean =
        runCatching { ctx.contentResolver.getType(uri) == DocumentsContract.Document.MIME_TYPE_DIR }.getOrDefault(false)

    private class Child(val uri: Uri, val name: String, val dir: Boolean, val size: Long)

    private fun children(ctx: Context, dir: Uri): List<Child> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(dir, DocumentsContract.getDocumentId(dir))
        val out = ArrayList<Child>()
        runCatching {
            ctx.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    out += Child(DocumentsContract.buildDocumentUriUsingTree(dir, c.getString(0)), name,
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR, c.getLong(3))
                }
            }
        }
        return out
    }

    private class ZipDng(val name: String, val at: Long, val len: Long)

    /**
     * The DNGs in a ZIP and where each one's bytes lie, read from the ZIP's central directory (ZIP64 too) and
     * each entry's local header. Only stored (uncompressed) entries can be read in place; null when there are none, or
     * when any DNG in it is compressed.
     */
    private fun zipDngs(ctx: Context, uri: Uri): List<ZipDng>? = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val ch = java.io.FileInputStream(pfd.fileDescriptor).channel
            val size = ch.size()
            fun read(at: Long, n: Int): ByteBuffer {
                val b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
                while (b.hasRemaining()) { if (ch.read(b, at + b.position()) <= 0) break }
                b.flip(); return b
            }
            val tailLen = minOf(size, 65_557L).toInt()
            val tail = read(size - tailLen, tailLen)
            var e = tailLen - 22
            while (e >= 0 && tail.getInt(e) != 0x06054b50) e--
            if (e < 0) return@use null
            var count = (tail.getShort(e + 10).toInt() and 0xFFFF).toLong()
            var cdSize = tail.getInt(e + 12).toLong() and 0xFFFFFFFFL
            var cdOff = tail.getInt(e + 16).toLong() and 0xFFFFFFFFL
            if (e >= 20 && tail.getInt(e - 20) == 0x07064b50) {
                val z = read(tail.getLong(e - 20 + 8), 56)
                if (z.getInt(0) == 0x06064b50) { count = z.getLong(32); cdSize = z.getLong(40); cdOff = z.getLong(48) }
            }
            if (cdSize <= 0 || cdSize > 256L shl 20) return@use null
            val cd = read(cdOff, cdSize.toInt())
            val out = ArrayList<ZipDng>()
            var p = 0
            var n = 0L
            while (n < count && p + 46 <= cd.limit() && cd.getInt(p) == 0x02014b50) {
                val method = cd.getShort(p + 10).toInt() and 0xFFFF
                var comp = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
                var plain = cd.getInt(p + 24).toLong() and 0xFFFFFFFFL
                val nl = cd.getShort(p + 28).toInt() and 0xFFFF
                val el = cd.getShort(p + 30).toInt() and 0xFFFF
                val cl = cd.getShort(p + 32).toInt() and 0xFFFF
                var local = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
                val nameBytes = ByteArray(nl); cd.position(p + 46); cd.get(nameBytes)
                val name = String(nameBytes, Charsets.UTF_8)
                // ZIP64: the sizes and offset that didn't fit, in this order
                var x = p + 46 + nl
                val xEnd = x + el
                while (x + 4 <= xEnd) {
                    val id = cd.getShort(x).toInt() and 0xFFFF; val len = cd.getShort(x + 2).toInt() and 0xFFFF
                    if (id == 0x0001) {
                        var q = x + 4
                        if (plain == 0xFFFFFFFFL) { plain = cd.getLong(q); q += 8 }
                        if (comp == 0xFFFFFFFFL) { comp = cd.getLong(q); q += 8 }
                        if (local == 0xFFFFFFFFL) { local = cd.getLong(q) }
                    }
                    x += 4 + len
                }
                if (name.endsWith(".dng", true) && !name.endsWith("/")) {
                    if (method != 0 || comp != plain) return@use null
                    val lh = read(local, 30)
                    if (lh.getInt(0) != 0x04034b50) return@use null
                    val at = local + 30 + (lh.getShort(26).toInt() and 0xFFFF) + (lh.getShort(28).toInt() and 0xFFFF)
                    out += ZipDng(name.substringAfterLast('/'), at, plain)
                }
                p += 46 + nl + el + cl; n++
            }
            out.ifEmpty { null }
        }
    }.getOrNull()

    /** What a folder holds: its DNG frames ([names] theirs, as listed) and its sound file. */
    class Contents(private val files: List<Frame>, private val names: List<String>, val sound: Uri?, val bytes: Long) {
        val count get() = files.size
        /** The take's first frame (by the number in its name): its rate is the take's. */
        val first: Frame get() = files[frameOrder(names, 0.0).first()]
        /** The frames in their names' number order, the places of dropped ones filled at the take's rate [fps] ([frameOrder]). */
        fun frames(fps: Double): List<Frame> = frameOrder(names, fps).map { files[it] }
    }

    fun contents(ctx: Context, dir: Uri): Contents? {
        val top = children(ctx, dir)
        val dngDir = top.firstOrNull { it.dir && it.name.equals(".dng", true) }
        val loose = (if (dngDir != null) children(ctx, dngDir.uri) else top).filter { !it.dir && it.name.endsWith(".dng", true) }
        // PhotonCamera's "ZIP" container: the frames stored (uncompressed) in dng.zip beside the sound
        val zip = if (loose.isNotEmpty()) null else top.firstOrNull { !it.dir && it.name.endsWith(".zip", true) }?.let { z -> zipDngs(ctx, z.uri)?.let { z to it } }
        val files: List<Child> = loose.ifEmpty { zip?.second?.map { Child(zip.first.uri, it.name, false, it.len) }.orEmpty() }
        val where: Map<String, Frame> = zip?.second?.associate { it.name to Frame(zip.first.uri, it.at, it.len) }.orEmpty()
        fun frameOf(f: Child) = where[f.name] ?: Frame(f.uri)
        if (files.isEmpty()) return null
        val sound = top.firstOrNull { !it.dir && it.name.substringAfterLast('.').lowercase() in setOf("flac", "wav", "m4a", "aac", "mp3", "ogg") }?.uri
        return Contents(files.map { frameOf(it) }, files.map { it.name }, sound, files.sumOf { it.size })
    }

    /**
     * The frames' order, as indices into [names]: by the number at the end of each name; a number that is missing (a
     * frame the camera dropped) repeats the frame before it – at most a second's worth at the take's rate [fps], a
     * bigger gap is another take – so the clip keeps its length and its sound stays in sync. Names without numbers: by
     * name. (A fixed 60 frames was half a second at 120 fps and two and a half at 24, A15-F22.)
     */
    fun frameOrder(names: List<String>, fps: Double): List<Int> {
        fun num(n: String) = Regex("(\\d+)(?!.*\\d)").find(n.substringBeforeLast('.'))?.value?.toLongOrNull()
        val numbered = names.indices.mapNotNull { i -> num(names[i])?.let { it to i } }
        if (numbered.size != names.size) return names.indices.sortedBy { names[it] }
        val limit = Math.ceil(fps).toLong()
        val out = ArrayList<Int>()
        var prev: Long? = null
        for ((n, i) in numbered.sortedBy { it.first }) {
            if (prev != null && n > prev + 1 && n - prev <= limit) repeat((n - prev - 1).toInt()) { out += out.last() }
            out += i; prev = n
        }
        return out
    }

    /** Opens the folder [dir] as a clip; 0 when it can't be read (no DNGs, or a DNG this reader can't develop). */
    fun openSeq(ctx: Context, dir: Uri): Long {
        if (!available) return 0
        val c = contents(ctx, dir) ?: return 0
        val first = runCatching { c.first.info(ctx) }.getOrNull() ?: return 0
        val fi = JSONObject(first)
        val fps = fi.optDouble("frameRate", 30.0).takeIf { it in 1.0..1000.0 } ?: 30.0
        // (ordered once the rate is known: a dropped frame's place is filled up to a second's worth of frames)
        val order = c.frames(fps)
        val frames = JSONArray()
        for (i in order.indices) frames.put((i * 1e9 / fps).toLong())
        val (rate, channels) = c.sound?.let { soundFormat(ctx, it) } ?: (0 to 0)
        val container = JSONObject()
        for (k in listOf("blackLevel", "whiteLevel", "sensorArrangment", "colorMatrix1", "colorMatrix2", "forwardMatrix1", "forwardMatrix2",
                "calibrationMatrix1", "calibrationMatrix2")) fi.opt(k)?.let { container.put(k, it) }
        val info = JSONObject().put("container", container).put("frames", frames)
            .put("firstFrame", JSONObject().put("width", fi.getInt("width")).put("height", fi.getInt("height"))
                .put("asShotNeutral", fi.optJSONArray("asShotNeutral") ?: JSONArray(listOf(1, 1, 1))))
            .put("audioRate", rate).put("audioChannels", channels).put("dng", JSONObject().put("bits", fi.optInt("bits"))
                .put("missing", order.size - c.count).put("frameRate", fps))
        val h = ids.getAndIncrement()
        open[h] = Seq(ctx.applicationContext, order, c.sound, info.toString())
        return h
    }

    override val heavyFrames get() = true
    override fun openSource(ctx: Context, uri: Uri): RawSource? = openSeq(ctx, uri).takeIf { it != 0L }?.let { h -> RawSource(h) { close(h) } }
    private fun close(h: Long) { open.remove(h) }
    override fun info(h: Long): String = open[h]?.info ?: error("DNG folder not open")
    override fun decodeTo(h: Long, index: Int, out: ByteBuffer): String? {
        val s = open[h] ?: return null
        val f = s.frames.getOrNull(index) ?: return null
        return runCatching { f.decodeTo(s.ctx, out) }.getOrNull()
    }

    /** The sound file's rate and channels; (0, 0) when it has no sound track. */
    private fun soundFormat(ctx: Context, uri: Uri): Pair<Int, Int> = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setSource(ctx, uri)
            val i = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return@runCatching 0 to 0
            val f = ex.getTrackFormat(i)
            f.getInteger(MediaFormat.KEY_SAMPLE_RATE) to f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } finally { ex.release() }
    }.getOrDefault(0 to 0)

    override fun audio(h: Long): Pair<ShortArray, Long>? = audio(h) { false }

    /**
     * All the sound, decoded to interleaved 16-bit (FLAC, WAV, AAC… through the phone's decoders); it starts with the first
     * frame. Null when the folder has no sound; an error when it has one that can't be read – a decoder that stops
     * answering ([CodecLoop]), [cancelled] (the develop gave up on the sound), samples in a format that can't be read.
     * (A15-F19: the decoder's loop waited for good when the decoder stopped answering, and a failure looked like a folder
     * without sound – the develop went on silently.)
     */
    override fun audio(h: Long, cancelled: () -> Boolean): Pair<ShortArray, Long>? {
        val s = open[h] ?: return null
        val uri = s.sound ?: return null
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setSource(s.ctx, uri)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
            val pcm = java.io.ByteArrayOutputStream()
            // (the samples' encoding: a WAV's own – 8, 16, 24 or 32-bit, float – or the decoder's output; F117: every
            // one was read as 16-bit, so a 24-bit WAV came out as noise)
            var encoding = runCatching { fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull() ?: android.media.AudioFormat.ENCODING_PCM_16BIT
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                // WAV: the samples as they are
                val buf = ByteBuffer.allocate(1 shl 16)
                while (true) {
                    if (cancelled()) error("stopped")
                    val n = ex.readSampleData(buf, 0); if (n < 0) break; pcm.write(buf.array(), 0, n); buf.clear(); ex.advance()
                }
            } else {
                val c = MediaCodec.createDecoderByType(mime); codec = c
                fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
                c.configure(fmt, null, null, 0); c.start()
                val feed = CodecInput(c)
                val info = MediaCodec.BufferInfo()
                CodecLoop.run(
                    dequeueIn = { c.dequeueInputBuffer(10_000) },
                    input = { ii ->
                        val n = ex.readSampleData(feed.buffer(ii), 0)
                        if (n < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); true }
                        else { feed.queue(ii, n, ex.sampleTime, 0); ex.advance(); false }
                    },
                    dequeueOut = { c.dequeueOutputBuffer(info, 10_000) },
                    output = { oi ->
                        val ob = c.getOutputBuffer(oi)!!
                        val bytes = ByteArray(info.size); ob.position(info.offset); ob.get(bytes)
                        pcm.write(bytes)
                        c.releaseOutputBuffer(oi, false)
                        info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    },
                    onFormat = {
                        encoding = runCatching { c.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull() ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                    },
                    cancelled = cancelled,
                )
            }
            val out = toShorts(pcm.toByteArray(), encoding) ?: error("the sound's samples can't be read (encoding $encoding)")
            return if (out.isEmpty()) null else out to 0L
        } catch (e: Throwable) {
            android.util.Log.e("KlippDng", "sound", e)
            throw e
        } finally {
            CodecLoop.close(codec)
            runCatching { ex.release() }
        }
    }

    /** A picker card's preview (the middle frame, each 2×2 block one pixel, white balance and a plain gamma) and what the clip is. */
    override fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb? {
        val dir = uri
        val h = openSeq(ctx, dir)
        if (h == 0L) return null
        try {
            val info = JSONObject(info(h))
            val n = info.getJSONArray("frames").length()
            val ff = info.getJSONObject("firstFrame")
            val w = ff.getInt("width"); val hh = ff.getInt("height")
            val fps = info.getJSONObject("dng").optDouble("frameRate", 30.0)
            val c = info.getJSONObject("container")
            val buf = ByteBuffer.allocateDirect(w * hh * 2).order(ByteOrder.nativeOrder())
            val meta = decodeTo(h, n / 2, buf)?.let { JSONObject(it) }
            var bmp: Bitmap? = null
            if (meta != null) {
                val sb = buf.asShortBuffer()
                val black = c.optJSONArray("blackLevel")?.optDouble(0, 0.0) ?: 0.0
                val white = c.optDouble("whiteLevel", 65535.0)
                val ns = meta.optJSONArray("asShotNeutral")
                val neutral = DoubleArray(3) { ns?.optDouble(it, 1.0) ?: 1.0 }
                val pat = c.optString("sensorArrangment", "rggb")
                val pw = 320; val ph = (pw.toLong() * hh / w).toInt().coerceAtLeast(1)
                val px = IntArray(pw * ph)
                val rgb = DoubleArray(3)
                for (y in 0 until ph) for (x in 0 until pw) {
                    val bx = (x * (w / 2) / pw) * 2; val by = (y * (hh / 2) / ph) * 2
                    rgb.fill(0.0)
                    for (k in 0 until 4) {
                        val v = ((sb.get((by + k / 2) * w + bx + k % 2).toInt() and 0xFFFF) - black) / (white - black)
                        when (pat[k]) { 'r' -> rgb[0] += v; 'b' -> rgb[2] += v; else -> rgb[1] += v / 2 }
                    }
                    var col = 0xFF shl 24
                    for (i in 0..2) {
                        val l = (rgb[i] / neutral[i] * 4).coerceIn(0.0, 1.0)
                        col = col or ((Math.pow(l, 1 / 2.2) * 255).toInt() shl (16 - 8 * i))
                    }
                    px[y * pw + x] = col
                }
                bmp = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888)
            }
            return Mcraw.Thumb(bmp, w, hh, fps, n / fps)
        } catch (_: Throwable) {
            return null
        } finally { close(h) }
    }
}

/** Little-endian PCM [bytes] in [encoding] as 16-bit samples (null: an encoding that can't be read – no sound, not noise). */
internal fun toShorts(bytes: ByteArray, encoding: Int): ShortArray? {
    val per = PcmSamples.bytesPer(encoding) ?: return null
    if (encoding == android.media.AudioFormat.ENCODING_PCM_16BIT)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { b -> ShortArray(b.remaining()).also { b.get(it) } }
    val f = PcmSamples.floats(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), bytes.size / per * per, encoding)
    return ShortArray(f.size) { k -> (f[k] * 32768f).toInt().coerceIn(-32768, 32767).toShort() }
}
