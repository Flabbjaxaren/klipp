package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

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
 * otherwise from the blocks' own steps when they are even. A stream whose blocks have no one length (a codec with
 * variable frames – Vorbis, mixed Opus frames) is judged by its own steps instead: a step far longer than its
 * longest ordinary block is a gap.
 */
object AudioTiming {
    /** A stream starting later than this after the file's 0 is a late start (a camera's own offset is ≤ a few ms). */
    const val LATE_US = 40_000L

    /** A block further than this off the sample count's time is a gap (or an overlap); rounding and jitter stay far under. */
    const val DRIFT_US = 20_000L

    /** Bumped when the rules change (part of a stored verdict's key, so earlier verdicts are judged again). */
    const val VERSION = 1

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
    )

    /** One jump of the deviation this large between two blocks is listed in [Report.gaps]. */
    private const val JUMP_US = 5_000L

    /**
     * Judges a stream from its blocks: [times] (µs, in the extractor's order) and [sizes] (bytes), the first [count] of
     * them; [mime] the stream's type, [rate] its sample rate, [channels] its channels, [pcmBytes] bytes per sample for
     * raw PCM (ignored otherwise).
     */
    fun judge(times: LongArray, sizes: IntArray, count: Int, mime: String, rate: Int, channels: Int, pcmBytes: Int = 2): Report {
        if (count <= 0) return Report(Verdict.REGULAR, 0, 0, 0, 0, 0.0, "no blocks")
        val first = times[0]
        val raw = mime == MediaFormat.MIMETYPE_AUDIO_RAW
        var how: String
        var block = 0.0
        var variable = false
        if (raw) {
            how = "pcm sizes"
        } else if (count < 2) {
            how = "one block"
        } else {
            // per block: the step to the next time, shared by the blocks stamped alike (laced Matroska: a lace's
            // blocks all carry its time – each is a block's length, not a zero step)
            val list = ArrayList<Long>()
            var g = 0
            while (g < count) {
                var e = g + 1
                while (e < count && times[e] == times[g]) e++
                if (e < count) { val per = (times[e] - times[g]) / (e - g); repeat(e - g) { list += per } }
                g = e
            }
            val steps = if (list.isEmpty()) longArrayOf(0) else list.toLongArray()
            val med = steps.copyOf().also { it.sort() }[steps.size / 2]
            var sum = 0.0; var n = 0; var lo = Long.MAX_VALUE; var hi = Long.MIN_VALUE
            for (s in steps) if (med > 0 && s * 2 >= med && s * 2 <= med * 3) { sum += s; n++; if (s < lo) lo = s; if (s > hi) hi = s }
            val mean = if (n > 0) sum / n else med.toDouble()
            val aac = 1024.0 * 1_000_000.0 / rate.coerceAtLeast(1)
            when {
                mime == MediaFormat.MIMETYPE_AUDIO_AAC && Math.abs(mean - aac) <= aac * 0.02 -> { block = aac; how = "aac 1024" }
                mime == MediaFormat.MIMETYPE_AUDIO_AAC && Math.abs(mean - 2 * aac) <= aac * 0.04 -> { block = 2 * aac; how = "aac 2048" }
                else -> {
                    block = mean
                    how = "even steps %.1f µs".format(java.util.Locale.ROOT, mean)
                    // steps of no one length (beyond rounding to the ms and a little jitter): a codec with blocks of
                    // several lengths (Vorbis' long and short blocks, Opus' frames) – judged by its own steps below
                    if (med <= 0 || n == 0 || hi - lo > mean * 0.25 + 2_000) { variable = true; how = "uneven steps ($lo–$hi µs)" }
                }
            }
        }
        val frameBytes = (channels.coerceAtLeast(1) * pcmBytes.coerceAtLeast(1)).toDouble()
        var pos = first.toDouble()
        var worst = 0L; var worstAt = first
        var prev = 0L
        val gaps = ArrayList<Pair<Long, Long>>()
        for (i in 0 until count) {
            // (a block stamped as the one before it is the next block of a lace: it follows on, by count)
            if (i > 0 && times[i] == times[i - 1]) { pos += if (raw) sizes[i] / frameBytes * 1_000_000.0 / rate.coerceAtLeast(1) else block; continue }
            val dev = Math.round(times[i] - pos)
            if (Math.abs(dev) > Math.abs(worst)) { worst = dev; worstAt = times[i] }
            if (Math.abs(dev - prev) > JUMP_US && gaps.size < 8) gaps += times[i] to (dev - prev)
            prev = dev
            pos += if (raw) sizes[i] / frameBytes * 1_000_000.0 / rate.coerceAtLeast(1) else block
        }
        if (variable) {
            // blocks of several lengths: each block's length is its step to the next, so a sample count can't be
            // followed – a gap shows as a step far longer than the stream's longest ordinary block (its 95th percentile)
            val sorted = (1 until count).map { times[it] - times[it - 1] }.filter { it > 0 }.sorted()
            val usual = if (sorted.isEmpty()) 0L else sorted[minOf(sorted.size - 1, (sorted.size * 95) / 100)]
            var big = 0L; var bigAt = first
            for (i in 1 until count) { val st = times[i] - times[i - 1] - usual; if (st > big) { big = st; bigAt = times[i] } }
            val off = first > LATE_US || big > DRIFT_US || sorted.isEmpty()
            return Report(if (off) Verdict.IRREGULAR else Verdict.REGULAR, first, big, bigAt, count, usual.toDouble(), how, gaps)
        }
        val irregular = first > LATE_US || Math.abs(worst) > DRIFT_US
        return Report(if (irregular) Verdict.IRREGULAR else Verdict.REGULAR, first, worst, worstAt, count, block, how, gaps)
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

    /** The check could not read the stream (no such stream, or the extractor can't read it). */
    class Unreadable(why: String) : Exception(why)

    /** What [scan] reads with: Android's extractor (the one the stand-in decodes with) or Media3's (the player's). */
    private interface Reader {
        val trackCount: Int
        fun format(i: Int): MediaFormat
        fun select(i: Int)
        val track: Int
        val time: Long
        val size: Long
        fun advance(): Boolean
        fun release()
    }

    private fun android(context: Context, uri: Uri): Reader {
        val ex = MediaExtractor()
        try { ex.setDataSource(context, uri, null) } catch (e: Exception) { ex.release(); throw Unreadable("the file can't be read (${e.message ?: e.javaClass.simpleName})") }
        return object : Reader {
            override val trackCount get() = ex.trackCount
            override fun format(i: Int) = ex.getTrackFormat(i)
            override fun select(i: Int) = ex.selectTrack(i)
            override val track get() = ex.sampleTrackIndex
            override val time get() = ex.sampleTime
            override val size get() = ex.sampleSize
            override fun advance() = ex.advance()
            override fun release() = ex.release()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun media3(context: Context, uri: Uri): Reader {
        val ex = androidx.media3.inspector.MediaExtractorCompat(androidx.media3.extractor.DefaultExtractorsFactory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try { ex.setDataSource(uri, 0) } catch (e: Exception) { ex.release(); throw Unreadable("the file can't be read (${e.message ?: e.javaClass.simpleName})") }
        return object : Reader {
            override val trackCount get() = ex.trackCount
            override fun format(i: Int) = ex.getTrackFormat(i)
            override fun select(i: Int) = ex.selectTrack(i)
            override val track get() = ex.sampleTrackIndex
            override val time get() = ex.sampleTime
            override val size get() = ex.sampleSize
            override fun advance() = ex.advance()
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
            // (the end is no track index: a time below 0 is a real block – decoder priming is stamped before the file's 0)
            while (ex.track >= 0) {
                if (n == times.size) { times = times.copyOf(n * 2); sizes = sizes.copyOf(n * 2) }
                times[n] = ex.time; sizes[n] = ex.size.toInt().coerceAtLeast(0); n++
                if (n and 1023 == 0 && stop()) throw InterruptedException("the check was stopped")
                if (!ex.advance()) break
            }
            val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            val channels = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            if (rate <= 0) throw Unreadable("the audio stream has no sample rate")
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            val bytes = if (mime == MediaFormat.MIMETYPE_AUDIO_RAW)
                pcmBytes(if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null, times, sizes, n, rate, channels) else 2
            return judge(times, sizes, n, mime, rate, channels, bytes)
        } finally {
            ex.release()
        }
    }
}
