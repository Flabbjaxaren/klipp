package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Whether a file's audio stream plays in time when it is played by its sample count. Media3 places a file's audio by
 * counting decoded samples from the first block it reads: a stream that starts after the file's 0 or has a gap in it
 * plays early (the gap closes up) and a stream starting late can stretch a clip at the start of a sequence (findings
 * F90/F91). Such a stream plays from a stand-in placed by its times ([AudioStreams]); the rest keep playing from the
 * file as they are – camera files almost always start at the file's 0 and run on without gaps.
 *
 * The check reads the stream's block times (the extractor's, no decoding) and follows the stream the way a sample count
 * plays it: from the first block's time, each block as long as its samples. Where a block's own time is off that count
 * by more than [DRIFT_US], the count would play it off its time. What isn't counted as a deviation:
 * - rounding of the times (containers that stamp whole milliseconds: 21 / 22 / 21 ms … for 21.33 ms blocks), a few ms
 *   of jitter – far under [DRIFT_US], and they don't add up: the count is checked against each block's own time;
 * - decoder priming before the file's 0 (the first block's time below 0, as AAC's 1024–2112 samples are stamped);
 * - a start up to [LATE_US] after the file's 0;
 * - blocks stamped with the time of the block before them (a laced Matroska block's frames): they follow on.
 * The block length comes from the codec where it is fixed (AAC: 1024 samples, HE-AAC 2048), from the size for PCM, and
 * otherwise the stream is judged by its own steps ([bySteps]): blocks of several lengths are normal there (Opus' 20 and
 * 60 ms frames, Vorbis' long and short blocks), and a gap is a step past the longest length the stream uses often.
 */
object AudioTiming {
    /** A stream starting later than this after the file's 0 is a late start (a camera's own offset is ≤ a few ms). */
    const val LATE_US = 40_000L

    /** A block further than this off the sample count's time is a gap (or an overlap); rounding and jitter stay far under. */
    const val DRIFT_US = 20_000L

    /** Bumped when the rules change (part of a stored verdict's key, so earlier verdicts are judged again). */
    const val VERSION = 6

    enum class Verdict { REGULAR, IRREGULAR }

    /**
     * What a check found: [verdict]; [firstUs] the first block's time; [worstUs] the largest deviation of a block's time
     * from the sample count (+ = the block is later than the count: a gap), at [worstAtUs]; [packets] blocks;
     * [blockUs] the length used per block (0 = from the sizes); [how] the rule that gave it; [gaps] the first few places
     * where the deviation jumps by more than a few ms (time, jump), for the record.
     */
    data class Report(
        val verdict: Verdict, val firstUs: Long, val worstUs: Long, val worstAtUs: Long, val packets: Int,
        val blockUs: Double, val how: String, val gaps: List<Pair<Long, Long>> = emptyList(),
        /** Whether "in time" is verified: each block's length known (PCM sizes, AAC, a codec's fixed frames, packet
         *  lengths, one length throughout) – not inferred from the steps of a stream of several lengths. */
        val verified: Boolean = true,
        /** The last block's time: where the reading ended (two readings that end far apart: one stopped short). */
        val lastUs: Long = -1,
        /** Whether a stand-in can be decoded from this reading (raw PCM other than 16-bit little-endian or float: no). */
        val decodable: Boolean = true,
    )

    /** One jump of the deviation this large between two blocks is listed in [Report.gaps]. */
    private const val JUMP_US = 5_000L

    /**
     * Judges a stream from its blocks: [times] (µs, in the extractor's order) and [sizes] (bytes), the first [count] of
     * them; [mime] the stream's type, [rate] its sample rate, [channels] its channels, [pcmBytes] bytes per sample for
     * raw PCM (ignored otherwise); [durations] each block's own length (µs) where the packets say it (Opus: [opusUs]).
     */
    fun judge(times: LongArray, sizes: IntArray, count: Int, mime: String, rate: Int, channels: Int, pcmBytes: Int = 2, durations: DoubleArray? = null): Report {
        // (no blocks read from a stream that is there: nothing verified)
        if (count <= 0) return Report(Verdict.REGULAR, 0, 0, 0, 0, 0.0, "no blocks", verified = false)
        // Vorbis: the first packet only primes the overlap – it gives no sound, and the next one carries its time (once)
        if (mime == MediaFormat.MIMETYPE_AUDIO_VORBIS && count > 2 && times[1] == times[0])
            return judgeAll(times.copyOfRange(1, count), sizes.copyOfRange(1, count), count - 1, mime, rate, channels, pcmBytes, durations?.copyOfRange(1, count)).copy(packets = count)
        return judgeAll(times, sizes, count, mime, rate, channels, pcmBytes, durations)
    }

    private fun judgeAll(times: LongArray, sizes: IntArray, count: Int, mime: String, rate: Int, channels: Int, pcmBytes: Int, durations: DoubleArray?): Report {
        val first = times[0]
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) return byCount(times, count, first, "pcm sizes") { i -> sizes[i] / (channels.coerceAtLeast(1) * pcmBytes.coerceAtLeast(1)).toDouble() * 1_000_000.0 / rate.coerceAtLeast(1) }
        // each packet's own length (Opus' TOC byte: 20 and 60 ms frames side by side are normal there): followed by it
        if (durations != null && durations[0] >= 0 && (1 until count).all { durations[it] > 0 }) return byCount(times, count, first, "packet lengths") { i -> durations[i] }
        if (count < 2) return Report(if (first > LATE_US) Verdict.IRREGULAR else Verdict.REGULAR, first, 0, first, count, 0.0, "one block")
        // AAC's blocks are all 1024 samples (2048 with SBR): followed by the sample count, which also finds small gaps
        // adding up, overlaps and repeated blocks
        val aac = 1024.0 * 1_000_000.0 / rate.coerceAtLeast(1)
        val med = medianFrameStep(times, count)
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC && Math.abs(med - aac) <= aac * 0.05) return byCount(times, count, first, "aac 1024") { aac }
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC && Math.abs(med - 2 * aac) <= aac * 0.1) return byCount(times, count, first, "aac 2048") { 2 * aac }
        // another codec: one length (MP3's 1152 samples, AC-3's 1536, AMR's 20 ms …) is followed by the count like AAC;
        // several lengths in real use (Vorbis' long and short blocks) by the steps ([bySteps])
        val lengths = usualLengths(times, count)
        // no usable steps (every block at one time): nothing to follow – not verified
        if (lengths.isEmpty()) return Report(if (first > LATE_US) Verdict.IRREGULAR else Verdict.REGULAR, first, 0, first, count, 0.0, "no steps", verified = false)
        // (a codec whose frames have one length whatever the stream – a step of another length is a gap there, however
        // often it comes)
        if (mime in FIXED_FRAMES) {
            // the codec's own frame length (the median of steps stamped in whole µs or ms is off it, and that adds up)
            val nominal = when (mime) {
                MediaFormat.MIMETYPE_AUDIO_MPEG -> (if (rate >= 32_000) 1152 else 576) * 1_000_000.0 / rate.coerceAtLeast(1)
                MediaFormat.MIMETYPE_AUDIO_AC3, MediaFormat.MIMETYPE_AUDIO_EAC3 -> 1536 * 1_000_000.0 / rate.coerceAtLeast(1)
                else -> 20_000.0
            }
            val one = if (Math.abs(med - nominal) <= nominal * 0.05) nominal else lengths.minByOrNull { Math.abs(it - med) } ?: med
            return byCount(times, count, first, "fixed frames %.1f µs".format(java.util.Locale.ROOT, one)) { one }
        }
        if (lengths.size == 1) {
            val one = lengths.first()
            return byCount(times, count, first, "one length %.1f µs".format(java.util.Locale.ROOT, one)) { one }
        }
        return bySteps(times, count, first, lengths)
    }

    /**
     * The block lengths a stream uses: the per-block steps (a lace's blocks share its step), counted once per step in
     * 2 ms bins (a bin and its neighbour together: ms rounding and jitter), each bin's mean; a bin counts when it holds
     * at least [USUAL_SHARE] of the steps – a gap, even one repeated now and then, stays under it.
     */
    private fun usualLengths(times: LongArray, count: Int): List<Double> {
        val per = ArrayList<Double>()
        var g = 0
        while (g < count) {
            var e = g + 1
            while (e < count && times[e] == times[g]) e++
            if (e < count && times[e] > times[g]) per += (times[e] - times[g]).toDouble() / (e - g)
            g = e
        }
        if (per.isEmpty()) return emptyList()
        val bins = per.groupBy { Math.round(it / 2_000.0) }.toSortedMap()
        // neighbouring bins merged (a length rounded either way)
        val groups = ArrayList<MutableList<Double>>()
        var last = Long.MIN_VALUE
        for ((b, v) in bins) { if (b == last + 1 && groups.isNotEmpty()) groups.last().addAll(v) else groups += v.toMutableList(); last = b }
        val n = per.size.toDouble()
        val big = groups.maxByOrNull { it.size }!!
        return groups.filter { it.size >= n * USUAL_SHARE }.map { it.average() }.sorted().ifEmpty { listOf(big.average()) }
    }

    /** Codecs whose frames all have one length (MP3, AC-3, E-AC-3, AMR): followed by the count with it. */
    private val FIXED_FRAMES = setOf(MediaFormat.MIMETYPE_AUDIO_MPEG, MediaFormat.MIMETYPE_AUDIO_AC3, MediaFormat.MIMETYPE_AUDIO_EAC3,
        MediaFormat.MIMETYPE_AUDIO_AMR_NB, MediaFormat.MIMETYPE_AUDIO_AMR_WB)

    /** A length used by at least this share of the steps is one of the stream's own (not a gap). */
    private const val USUAL_SHARE = 0.01

    /** The median step per block (a lace's blocks share its step: laced Matroska stamps them all with its time). */
    private fun medianFrameStep(times: LongArray, count: Int): Double {
        val per = ArrayList<Double>()
        var g = 0
        while (g < count) {
            var e = g + 1
            while (e < count && times[e] == times[g]) e++
            if (e < count && times[e] > times[g]) { val v = (times[e] - times[g]).toDouble() / (e - g); repeat(e - g) { per += v } }
            g = e
        }
        if (per.isEmpty()) return 0.0
        per.sort()
        return per[per.size / 2]
    }

    /**
     * Followed by the sample count (block i lasts [lengthOf] µs): a block whose own time is off the count by more than
     * [DRIFT_US] is a gap (or an overlap, a repeated block); small gaps add up, jitter and rounding don't.
     */
    private fun byCount(times: LongArray, count: Int, first: Long, how: String, lengthOf: (Int) -> Double): Report {
        var pos = first.toDouble()
        var worst = 0L; var worstAt = first
        var prev = 0L
        val gaps = ArrayList<Pair<Long, Long>>()
        var len = 0.0
        for (i in 0 until count) {
            len = lengthOf(i)
            // (a block stamped as the one before it is the next block of a lace: it follows on, by count)
            if (i > 0 && times[i] == times[i - 1]) { pos += len; continue }
            val dev = Math.round(times[i] - pos)
            if (Math.abs(dev) > Math.abs(worst)) { worst = dev; worstAt = times[i] }
            if (Math.abs(dev - prev) > JUMP_US && gaps.size < 8) gaps += times[i] to (dev - prev)
            prev = dev
            pos += len
        }
        val irregular = first > LATE_US || Math.abs(worst) > DRIFT_US
        return Report(if (irregular) Verdict.IRREGULAR else Verdict.REGULAR, first, worst, worstAt, count, len, how, gaps)
    }

    /**
     * Followed by its own steps (blocks of several lengths in real use – [lengths] – and no packet lengths to count):
     * each block lasts until the next one's time, so a gap is a step past the longest length (per block of a lace), and
     * the excesses add up (with no credit below 0 – a short block is a block); a step back is an overlap. A length used
     * by under [USUAL_SHARE] of the steps counts as a gap: the stand-in, placed by the times, is right either way.
     */
    private fun bySteps(times: LongArray, count: Int, first: Long, lengths: List<Double>): Report {
        val longest = lengths.max()
        var sum = 0.0
        var worst = 0L; var worstAt = first
        val gaps = ArrayList<Pair<Long, Long>>()
        var g = 0
        while (g < count) {
            var e = g + 1
            while (e < count && times[e] == times[g]) e++
            if (e < count) {
                val step = times[e] - times[g]
                val excess = step - (e - g) * longest
                // (2 ms of rounding and jitter per step not counted)
                if (excess > 2_000) { sum += excess; if (gaps.size < 8) gaps += times[e] to Math.round(excess) }
                val dev = if (step < 0) step else Math.round(sum)
                if (Math.abs(dev) > Math.abs(worst)) { worst = dev; worstAt = times[e] }
            }
            g = e
        }
        val irregular = first > LATE_US || Math.abs(worst) > DRIFT_US
        // (in time by the steps is inferred, not verified: a drop repeated often enough reads as one of the lengths)
        return Report(if (irregular) Verdict.IRREGULAR else Verdict.REGULAR, first, worst, worstAt, count, longest,
            "steps (lengths ${lengths.joinToString("/") { "%.1f".format(java.util.Locale.ROOT, it / 1000) }} ms)", gaps, verified = false)
    }

    /**
     * Where an Ogg file's sound ends by its own pages (µs): the last page's granule position less Opus' pre-skip, at
     * 48 kHz for Opus or the Vorbis stream's rate – what the packets' lengths must add up to (Media3 times an Ogg file's
     * packets by adding their lengths, so its times alone can't show a gap; the pages can). Null when it can't be read.
     */
    fun oggEndUs(head: ByteArray, tail: ByteArray): Long? {
        fun i32(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
        fun i64(b: ByteArray, o: Int) = (i32(b, o).toLong() and 0xFFFFFFFFL) or (i32(b, o + 4).toLong() shl 32)
        if (head.size < 28 || String(head, 0, 4, Charsets.US_ASCII) != "OggS") return null
        val serial = i32(head, 14)
        val data = 27 + (head[26].toInt() and 0xFF)
        if (head.size < data + 16) return null
        val (rate, skip) = when {
            String(head, data, 8, Charsets.US_ASCII) == "OpusHead" -> 48_000 to ((head[data + 10].toInt() and 0xFF) or ((head[data + 11].toInt() and 0xFF) shl 8))
            head[data].toInt() == 1 && String(head, data + 1, 6, Charsets.US_ASCII) == "vorbis" -> i32(head, data + 12) to 0
            else -> return null
        }
        if (rate <= 0) return null
        // the last page of the same stream in the tail
        var i = tail.size - 27
        while (i >= 0) {
            if (tail[i] == 'O'.code.toByte() && tail[i + 1] == 'g'.code.toByte() && tail[i + 2] == 'g'.code.toByte() && tail[i + 3] == 'S'.code.toByte() && i32(tail, i + 14) == serial) {
                val g = i64(tail, i + 6)
                if (g >= 0) return (g - skip) * 1_000_000L / rate
            }
            i--
        }
        return null
    }

    /**
     * An Opus packet's length (µs) from its TOC byte (RFC 6716 §3.1: the configuration's frame size × the frames in the
     * packet), 0 when it can't be read.
     */
    fun opusUs(b0: Int, b1: Int): Long {
        val config = (b0 shr 3) and 0x1F
        val frame = when {
            config < 12 -> longArrayOf(10_000, 20_000, 40_000, 60_000)[config and 3]
            config < 16 -> longArrayOf(10_000, 20_000)[config and 1]
            else -> longArrayOf(2_500, 5_000, 10_000, 20_000)[config and 3]
        }
        val frames = when (b0 and 3) { 0 -> 1; 1, 2 -> 2; else -> if (b1 < 0) 0 else b1 and 0x3F }
        return frame * frames
    }

    /**
     * Bytes per sample of a raw PCM stream: what its format says, unless its blocks say otherwise (Media3's extractor
     * gives big-endian PCM an encoding of its own, and a format may say nothing): bytes ÷ (channels × samples) of the
     * blocks, from their sizes and steps.
     */
    internal fun pcmBytes(encoding: Int?, times: LongArray, sizes: IntArray, count: Int, rate: Int, channels: Int): Int {
        val said = when (encoding) {
            android.media.AudioFormat.ENCODING_PCM_8BIT -> 1
            android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED, 0x50000000 /* Media3: 24-bit big endian */ -> 3
            android.media.AudioFormat.ENCODING_PCM_32BIT, android.media.AudioFormat.ENCODING_PCM_FLOAT, 0x60000000 /* Media3: 32-bit big endian */ -> 4
            android.media.AudioFormat.ENCODING_PCM_16BIT, 0x10000000 /* Media3: 16-bit big endian */ -> 2
            else -> 0
        }
        val seen = ArrayList<Double>()
        for (i in 0 until minOf(count - 1, 200)) {
            val step = times[i + 1] - times[i]
            if (step > 0) seen += sizes[i] / (channels.coerceAtLeast(1) * step * rate / 1_000_000.0)
        }
        if (seen.isEmpty()) return if (said > 0) said else 2
        seen.sort()
        val b = Math.round(seen[seen.size / 2]).toInt()
        return if (b in 1..4 && (said == 0 || b != said)) b else if (said > 0) said else 2
    }

    /** The extractor reads no such stream (none, or one without a sample rate): a fact about the file. */
    class Unreadable(why: String) : Exception(why)

    /** The extractor couldn't open the file now (a provider still fetching it, a grant, an I/O error): no verdict. */
    class CantOpen(why: String) : java.io.IOException(why)

    /** What [scan] reads with: Android's extractor (the one the stand-in decodes with) or Media3's (the player's). */
    private interface Reader {
        val trackCount: Int
        fun format(i: Int): MediaFormat
        fun select(i: Int)
        val track: Int
        val time: Long
        val size: Long
        fun advance(): Boolean
        fun read(buf: java.nio.ByteBuffer): Int
        fun release()
    }

    private fun android(context: Context, uri: Uri): Reader {
        val ex = MediaExtractor()
        try { ex.setSource(context, uri) } catch (e: Exception) { ex.release(); throw CantOpen("the file can't be opened (${e.message ?: e.javaClass.simpleName})") }
        return object : Reader {
            override val trackCount get() = ex.trackCount
            override fun format(i: Int) = ex.getTrackFormat(i)
            override fun select(i: Int) = ex.selectTrack(i)
            override val track get() = ex.sampleTrackIndex
            override val time get() = ex.sampleTime
            override val size get() = ex.sampleSize
            override fun advance() = ex.advance()
            override fun read(buf: java.nio.ByteBuffer) = ex.readSampleData(buf, 0)
            override fun release() = ex.release()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun media3(context: Context, uri: Uri): Reader {
        val ex = androidx.media3.inspector.MediaExtractorCompat(se.gendut.klipp.engine.PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try { ex.setDataSource(uri, 0) } catch (e: Exception) { ex.release(); throw CantOpen("the file can't be opened (${e.message ?: e.javaClass.simpleName})") }
        return object : Reader {
            override val trackCount get() = ex.trackCount
            override fun format(i: Int) = ex.getTrackFormat(i)
            override fun select(i: Int) = ex.selectTrack(i)
            override val track get() = ex.sampleTrackIndex
            override val time get() = ex.sampleTime
            override val size get() = ex.sampleSize
            override fun advance() = ex.advance()
            override fun read(buf: java.nio.ByteBuffer) = ex.readSampleData(buf, 0)
            override fun release() = ex.release()
        }
    }

    /** Which extractor [scan] reads with. */
    enum class By { ANDROID, MEDIA3 }

    /**
     * Reads audio stream [stream]'s block times and sizes from [uri] with [by]'s extractor (blocking; the extractor
     * reads the stream's blocks: a long file takes a second or a few) and judges them. [stop] is polled between blocks
     * (a stopped check throws InterruptedException). Throws [Unreadable] when that extractor can't read the stream.
     */
    fun scan(context: Context, uri: Uri, stream: Int = 0, by: By = By.ANDROID, stop: () -> Boolean = { false }): Report {
        val ex = if (by == By.ANDROID) android(context, uri) else media3(context, uri)
        try {
            val track = (0 until ex.trackCount).filter { ex.format(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                .getOrNull(stream) ?: throw Unreadable("the file has no audio stream ${stream + 1} the ${if (by == By.ANDROID) "device's" else "player's"} extractor can read")
            val f = ex.format(track)
            ex.select(track)
            var times = LongArray(4096)
            var sizes = IntArray(4096)
            var n = 0
            // each packet's length where the packet says it (frames of several lengths side by side are normal there):
            // Opus by its TOC byte; Vorbis by the sample count Media3's Ogg reader puts after each packet (4 bytes)
            val opus = f.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS
            val vorbis = f.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_VORBIS && by == By.MEDIA3
            var durations = if (opus || vorbis) DoubleArray(4096) else null
            val buf = if (opus || vorbis) java.nio.ByteBuffer.allocate(1 shl 16) else null
            val rate0 = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            // (the end is no track index: a time below 0 is a real block – decoder priming is stamped before the file's 0)
            while (ex.track >= 0) {
                if (n == times.size) { times = times.copyOf(n * 2); sizes = sizes.copyOf(n * 2) }
                if (durations != null && n == durations.size) durations = durations.copyOf(n * 2)
                if (durations != null) {
                    buf!!.clear()
                    val k = runCatching { ex.read(buf) }.getOrDefault(-1)
                    durations[n] = when {
                        opus -> if (k >= 1) opusUs(buf.get(0).toInt() and 0xFF, if (k >= 2) buf.get(1).toInt() and 0xFF else -1).toDouble() else 0.0
                        // (in fractions of a µs: whole µs lost up to one a packet, which added up over minutes)
                        k >= 5 && rate0 > 0 -> buf.order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(k - 4).let { if (it in 0..16_384) it * 1_000_000.0 / rate0 else -1.0 }
                        else -> -1.0
                    }
                }
                times[n] = ex.time; sizes[n] = ex.size.toInt().coerceAtLeast(0); n++
                if (n and 1023 == 0 && stop()) throw InterruptedException("the check was stopped")
                if (!ex.advance()) break
            }
            // (a track it lists and gives not one block of – Android 11's reader with PCM in a .mov: it can't read the stream,
            // the other reader's word counts. Taken for a reading that ended at 0, the check failed and the clip was silent)
            if (n == 0) throw Unreadable("the ${if (by == By.ANDROID) "device's" else "player's"} extractor gives no sound from the stream")
            val rate = rate0
            val channels = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            if (rate <= 0) throw Unreadable("the audio stream has no sample rate")
            // Vorbis' sample counts: used only when they add up to the stream's span (another reader puts none there)
            if (vorbis && durations != null) {
                val d = durations
                val sum = (1 until n).sumOf { maxOf(0.0, d[it - 1]) }
                val span = if (n > 1) (times[n - 1] - times[0]).toDouble() else 0.0
                if ((0 until n).any { d[it] < 0 } || span <= 0 || Math.abs(sum - span) > span / 50 + 50_000) durations = null
            }
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            val bytes = if (mime == MediaFormat.MIMETYPE_AUDIO_RAW)
                pcmBytes(if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null, times, sizes, n, rate, channels) else 2
            // raw PCM the stand-in's decode can't take as it is (big-endian, 24 or 32 bits): Media3 marks big-endian in a key
            // of its own; the stand-in decodes 16-bit little-endian and float only
            val enc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
            val bigEndian = f.containsKey("exo-pcm-encoding-int") && f.getInteger("exo-pcm-encoding-int") >= 0x10000000
            val decodable = mime != MediaFormat.MIMETYPE_AUDIO_RAW || (!bigEndian && (enc == android.media.AudioFormat.ENCODING_PCM_FLOAT || (bytes == 2 && (enc == null || enc == android.media.AudioFormat.ENCODING_PCM_16BIT))))
            return judge(times, sizes, n, mime, rate, channels, bytes, durations).copy(lastUs = if (n > 0) times[n - 1] else 0L, decodable = decodable)
        } finally {
            ex.release()
        }
    }
}
