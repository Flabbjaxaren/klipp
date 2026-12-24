package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.nio.ByteOrder

/**
 * Waveforms: audio is decoded once per file (MediaCodec) into peak values, [FINE_RATE] per second, and stored in the
 * app's cache (one byte per value). The timeline draws from a pyramid of them ([PeakLevels]: the fine values and
 * coarser ones, so a long clip zoomed out reads a few values per bar); [load] gives [RATE] per second to the others
 * (beat markers).
 */
object Peaks {
    /** The values [load] and [cached] give (per second). */
    const val RATE = 100
    /** The values stored and drawn when zoomed in (per second): one per millisecond – a bar per pixel at the deepest zoom. */
    const val FINE_RATE = 1000
    /**
     * The stored format: a new one makes every file be decoded again (the older files are removed). 3: named by a
     * SHA-256 of the key ([CacheNames]) and starting with the key itself, checked when read. 4: 24- and 32-bit PCM read
     * at their own scale (F16 – waveforms made of them before were noise). 5: also where the decoder says they are 16-bit.
     */
    private const val VERSION = 5
    /** The waveforms kept in memory (bytes, all levels; ~4.8 MB per hour of audio); the newest one is always kept. */
    private const val MEM_BYTES = 48L shl 20

    private val mem = LinkedHashMap<String, PeakLevels>(8, 0.75f, true)
    private val running = HashSet<String>()

    private fun keep(key: String, p: PeakLevels) = synchronized(mem) {
        mem[key] = p
        var total = mem.values.sumOf { it.bytes }
        val it = mem.entries.iterator()
        while (total > MEM_BYTES && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            total -= e.value.bytes
            it.remove()
        }
    }

    /**
     * The memory and file key: the file, and the channels of its audio track the waveform shows ([channels]: a clip of
     * one of a camera's microphone tracks, AudioChannels; empty = all).
     */
    private fun key(uri: Uri, channels: List<Int>) = uri.toString() + "|" + SourceIds.tag(uri) + if (channels.isEmpty()) "" else "#ch" + channels.joinToString(",")

    /** The waveform at all its levels if it is in memory (the timeline draws from it right away). */
    fun cachedLevels(uri: Uri, channels: List<Int> = emptyList()): PeakLevels? = synchronized(mem) { mem[key(uri, channels)] }

    /** [RATE] values per second if the waveform is in memory. */
    fun cached(uri: Uri): FloatArray? = cachedLevels(uri)?.coarse()

    private fun dir(context: Context) = File(context.cacheDir, "peaks").apply { mkdirs() }

    /**
     * The file name of [key]'s waveform. It was the key's String.hashCode and length, which two addresses can share:
     * the second file was shown the first one's waveform (or wrote its own over it).
     */
    internal fun fileName(key: String) = "p_" + CacheNames.id(key) + "_v$VERSION.pk"
    private fun file(context: Context, key: String) = File(dir(context), fileName(key))

    @Volatile private var swept = false

    /**
     * Removes the files of earlier versions, once a run. Those named by the hash code can't be told apart from another
     * file's (they hold no key), so none of them is read – each waveform is decoded once more instead.
     */
    private fun sweep(context: Context) {
        if (swept) return
        synchronized(this) {
            if (swept) return
            dir(context).listFiles()?.forEach { if (!it.name.startsWith("p_")) runCatching { it.delete() } }
            swept = true
        }
    }

    /** A stored waveform: the key (its length, then its UTF-8 bytes) and the peak bytes. */
    internal fun pack(key: String, peaks: ByteArray): ByteArray {
        val k = key.toByteArray()
        return java.nio.ByteBuffer.allocate(4 + k.size + peaks.size).putInt(k.size).put(k).put(peaks).array()
    }

    /** The peak bytes of a stored waveform if it is [key]'s, else null (another key's, or cut short). */
    internal fun unpack(key: String, data: ByteArray): ByteArray? {
        if (data.size < 4) return null
        val n = java.nio.ByteBuffer.wrap(data).int
        if (n < 0 || n > data.size - 4) return null
        if (String(data, 4, n) != key) return null
        return data.copyOfRange(4 + n, data.size)
    }

    /** Peak values for a file (0..1, [RATE] per second), or null if it has no audio. Blocks – run on a background thread. */
    fun load(context: Context, uri: Uri): FloatArray? = loadLevels(context, uri)?.coarse()

    /** The waveform at all its levels, or null if the file has no audio. Blocks – run on a background thread. */
    fun loadLevels(context: Context, uri: Uri, channels: List<Int> = emptyList()): PeakLevels? {
        val key = key(uri, channels)
        synchronized(mem) { mem[key]?.let { return it } }
        // another thread is already decoding the same file: wait for it
        while (true) {
            val mine = synchronized(running) { running.add(key) }
            if (mine) break
            Thread.sleep(60)
            synchronized(mem) { mem[key]?.let { return it } }
        }
        try {
            sweep(context)
            val f = file(context, key)
            // a file that isn't this key's (or can't be read) is decoded again and written over
            val b = (if (f.exists()) runCatching { unpack(key, f.readBytes()) }.getOrNull() else null)
                ?: decode(context, uri, channels)?.let { quantize(it) }?.also { runCatching { write(f, pack(key, it)) } }
            val p = b?.let { PeakLevels(it) }
            if (p != null) keep(key, p)
            return p
        } finally {
            synchronized(running) { running.remove(key) }
        }
    }

    /** 0..1 → one byte (0..255). */
    fun quantize(p: FloatArray): ByteArray = ByteArray(p.size) { (p[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte() }

    private fun write(f: File, b: ByteArray) {
        // via a temp file: an interrupted write never leaves a shorter waveform that looks valid
        val tmp = File(f.path + ".tmp")
        tmp.writeBytes(b)
        if (!tmp.renameTo(f)) { tmp.delete(); throw java.io.IOException("could not save the waveform") }
    }

    private val decodeLock = Any()

    /** Decodes the audio track into peak values per 1/FINE_RATE second – one file at a time (saves memory and decoders). */
    private fun decode(context: Context, uri: Uri, channels: List<Int>): FloatArray? = synchronized(decodeLock) { decodeNow(context, uri, channels) }

    private fun decodeNow(context: Context, uri: Uri, channels: List<Int>): FloatArray? {
        // (Android's extractor, or the player's for what Android doesn't read – AC-3 in Matroska)
        val ex = try { AudioExtractor.open(context, uri) } catch (e: Exception) { return null }
        var codec: MediaDecoder? = null
        try {
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            val acc = PeakAccumulator(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT), durUs, FINE_RATE, channels)
            val c = MediaDecoder.audio(mime)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            val feed = CodecInput(c)
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
            // (uncompressed: in the file's own encoding whatever the decoder says, as playback reads it)
            val raw = if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) PcmSamples.RawPassthrough(fmt) else null
            var said: Int? = null
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            // a decoder that never reaches the end (broken file) must not hold the lock forever: ~10 s without output
            var idle = 0
            while (!outDone && idle < 1000) {
                if (!inDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(feed.buffer(i), 0)
                        if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { val t = ex.sampleTime; raw?.queued(t, n); feed.queue(i, n, t, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) idle++ else idle = 0
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = c.outputFormat
                        said = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
                        encoding = said ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                        ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        acc.reformat(of.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch)
                    }
                    o >= 0 -> {
                        val buf = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val how = if (info.size > 0) raw?.encodingOf(info.presentationTimeUs, info.size, ch, said) else null
                        acc.addPcm(info.presentationTimeUs, buf.slice().order(how?.order ?: ByteOrder.nativeOrder()), info.size, how?.encoding ?: encoding)
                        c.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
            }
            // gave up (no output for a long time): no partial waveform in the cache
            if (!outDone) return null
            return acc.result()
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }
}

/** Collects peak values per 1/[perSecond] s from PCM blocks – of the channels [only], or all (pure logic, testable). */
class PeakAccumulator(private var rate: Int, private var channels: Int, durUs: Long, private val perSecond: Int = Peaks.RATE, private val only: List<Int> = emptyList()) {
    private var out = FloatArray(((durUs / 1e6) * perSecond).toInt().coerceAtLeast(16) + 2)
    private var n = 0

    fun reformat(r: Int, ch: Int) { rate = r; channels = ch.coerceAtLeast(1) }

    private fun put(bin: Int, v: Float) {
        if (bin < 0) return
        if (bin >= out.size) out = out.copyOf(maxOf(bin + 1, out.size * 2))
        if (v > out[bin]) out[bin] = v
        if (bin + 1 > n) n = bin + 1
    }

    fun addShort(ptsUs: Long, s: ShortArray) {
        val ch = channels.coerceAtLeast(1)
        val frames = s.size / ch
        for (f in 0 until frames) {
            var m = 0
            for (c in 0 until ch) { if (only.isNotEmpty() && c !in only) continue; val v = kotlin.math.abs(s[f * ch + c].toInt()); if (v > m) m = v }
            put(binOf(ptsUs, f), m / 32768f)
        }
    }

    /**
     * A decoder's output block of [size] bytes in [encoding] (8, 16, 24 packed, 32-bit integer or float): read at its own
     * scale ([PcmSamples.floats]) – everything that wasn't float was read as 16-bit, and 24- and 32-bit PCM came out as
     * noise (the alpha.15 review's F16).
     */
    fun addPcm(ptsUs: Long, b: java.nio.ByteBuffer, size: Int, encoding: Int) = addFloat(ptsUs, PcmSamples.floats(b, size, encoding))

    fun addFloat(ptsUs: Long, s: FloatArray) {
        val ch = channels.coerceAtLeast(1)
        val frames = s.size / ch
        for (f in 0 until frames) {
            var m = 0f
            for (c in 0 until ch) { if (only.isNotEmpty() && c !in only) continue; val v = kotlin.math.abs(s[f * ch + c]); if (v > m) m = v }
            put(binOf(ptsUs, f), m.coerceAtMost(1f))
        }
    }

    private fun binOf(ptsUs: Long, frame: Int): Int = ((ptsUs / 1e6 + frame.toDouble() / rate) * perSecond).toInt()

    fun result(): FloatArray = out.copyOf(n)
}

/**
 * A file's waveform at several resolutions: level 0 is [Peaks.FINE_RATE] values per second (one byte each, 0..255),
 * each next level [FACTOR] times coarser (the largest of the values it covers). A bar reads the coarsest level that
 * still has several values for it: drawing costs the same at any zoom, and a long file zoomed out reads little.
 * Pure logic (testable).
 */
class PeakLevels(fine: ByteArray) {
    companion object {
        const val FACTOR = 4
        /** A bar reads a level with at least this many values for it (fewer: the values' edges blur into the neighbours). */
        private const val PER_BAR = 8
    }

    private val levels: List<ByteArray> = buildList {
        add(fine)
        var cur = fine
        while (cur.size > 64) {
            val next = ByteArray((cur.size + FACTOR - 1) / FACTOR)
            for (i in next.indices) {
                var m = 0
                for (k in i * FACTOR until minOf(cur.size, i * FACTOR + FACTOR)) { val v = cur[k].toInt() and 255; if (v > m) m = v }
                next[i] = m.toByte()
            }
            add(next)
            cur = next
        }
    }

    /** Memory taken (all levels). */
    val bytes: Long = levels.sumOf { it.size.toLong() }

    /** How many resolutions there are (the fine one first). */
    val levelCount: Int get() = levels.size

    /** The source's length the values cover (s). */
    val seconds: Double get() = levels[0].size.toDouble() / Peaks.FINE_RATE

    /** The highest peak (0..1) between source times [t0] and [t1] (s); 0 outside the file. */
    fun peak(t0: Double, t1: Double): Float {
        val span = (t1 - t0).coerceAtLeast(0.0)
        // the coarsest level that still has PER_BAR values in the span
        var lv = 0
        var rate = Peaks.FINE_RATE.toDouble()
        while (lv + 1 < levels.size && span * rate / FACTOR >= PER_BAR) { lv++; rate /= FACTOR }
        val p = levels[lv]
        val a = kotlin.math.floor(t0 * rate).toInt().coerceAtLeast(0)
        val b = kotlin.math.ceil(t1 * rate).toInt().coerceAtLeast(a + 1).coerceAtMost(p.size)
        var m = 0
        for (k in a until b) { val v = p[k].toInt() and 255; if (v > m) m = v }
        return m / 255f
    }

    /** [Peaks.RATE] values per second (the largest of the fine ones each covers). */
    fun coarse(): FloatArray {
        val f = levels[0]
        val per = Peaks.FINE_RATE / Peaks.RATE
        return FloatArray((f.size + per - 1) / per) { i ->
            var m = 0
            for (k in i * per until minOf(f.size, i * per + per)) { val v = f[k].toInt() and 255; if (v > m) m = v }
            m / 255f
        }
    }
}
