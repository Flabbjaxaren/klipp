package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import se.gendut.klipp.R
import se.gendut.klipp.Str

/**
 * A file's audio streams (Android's extractor: each audio track's channel count, in file order – the engine's
 * audio_stream numbering) and, for an audio clip of stream k ≥ 1, a stand-in that holds just that stream: Media3 plays
 * only a file's first audio track. The stand-in is the stream decoded once to 16-bit WAV (lossless for PCM, a decode –
 * not a re-encode – for AAC and others), silence before it where the stream starts after the file, so its times are
 * the file's. Kept in the cache folder (made again when needed). See [AudioChannels].
 *
 * A reversed clip of stream k ≥ 1 of such a file plays from a reversed file of just that stream (Reversals decodes
 * that audio track); one with rendered effects (denoise …) renders from what its stream resolves to here, or from that
 * reversed file. ProRes intermediates hold every stream in one track and need neither.
 */
object AudioStreams {
    /**
     * Bumped when the stand-ins change (part of their names, so older ones are made again; [sweep] removes them).
     * 2: a stream that starts late, or has a gap, keeps its times however long the gap ([PcmPlacer]).
     * 3: blocks a few ms off the end of what is written follow straight on, priming before the file's 0 and overlaps
     * are cut ([PcmBlocks], as a decoded range): version 2 padded a millisecond-stamped stream with stray silence.
     */
    const val VERSION = 3

    /** Increments when a stand-in is ready (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    private val counts = ConcurrentHashMap<String, List<Int>>()
    private val sizes = ConcurrentHashMap<String, Long>()
    private val ready = ConcurrentHashMap<String, File>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "audio-streams").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    /** The channel counts of [uri]'s audio streams if probed (null = not yet). */
    fun cached(uri: Uri): List<Int>? = counts[uri.toString()]

    /** Probes [uri]'s audio tracks (blocking, a few ms; cached). Files Klipp makes itself (intermediates) need none. */
    fun probe(context: Context, uri: Uri): List<Int>? {
        val k = uri.toString()
        counts[k]?.let { return it }
        val r = runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(context, uri, null)
                (0 until ex.trackCount).map { ex.getTrackFormat(it) }.filter { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                    .map { f -> if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2 }
            } finally { ex.release() }
        }.getOrNull() ?: return null
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { sizes[k] = it.statSize } }
        counts[k] = r
        return r
    }

    private fun key(uri: Uri, stream: Int) = "$uri#$stream"

    /** Stream [stream]'s stand-in when it is ready, else null ([ensure] makes it). */
    fun standIn(uri: Uri, stream: Int): Uri? = ready[key(uri, stream)]?.let { Uri.fromFile(it) }

    private fun dir(c: Context) = File(c.cacheDir, "streams").apply { mkdirs() }

    private fun fileFor(c: Context, uri: Uri, stream: Int): File {
        val h = MessageDigest.getInstance("SHA-1").digest("$uri|${sizes[uri.toString()] ?: -1}|$stream|v$VERSION".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        return File(dir(c), "v$VERSION-$h.wav")
    }

    @Volatile private var swept = false

    /** Removes the stand-ins (and stopped attempts) of earlier versions, once a run: they may be large, and nothing uses them. */
    private fun sweep(c: Context) {
        if (swept) return
        swept = true
        dir(c).listFiles()?.forEach { if (!it.name.startsWith("v$VERSION-")) it.delete() }
    }

    /** The streams ≥ 1 the timeline's audio clips use, by file (uriOf: the file each item decodes). */
    private fun wanted(s: Snapshot, uriOf: (Long) -> Uri?): List<Pair<Uri, Int>> {
        val q = s.sequence ?: return emptyList()
        return q.audio.flatMap { it.clips }.filter { it.audioStream > 0 && it.item >= 0 }
            .mapNotNull { c -> uriOf(c.item)?.takeIf { ProRes.audioSlots(it) == null }?.let { it to c.audioStream } }.distinct()
    }

    /** Makes the missing stand-ins in the background (playback). */
    fun ensure(context: Context, s: Snapshot, uriOf: (Long) -> Uri?) {
        val c = context.applicationContext
        for ((u, k) in wanted(s, uriOf)) start(c, u, k)
    }

    /** Makes stream [k]'s stand-in in the background, unless it is ready, failed or already being made. */
    private fun start(c: Context, u: Uri, k: Int) {
        val key = key(u, k)
        if (ready.containsKey(key) || failed.containsKey(key) || !pending.add(key)) return
        worker.execute { make(c, u, k) }
    }

    /** A stream ≥ 1 the export plays from its stand-in: the file, the stream and the media's name (for the message). */
    internal data class Need(val uri: Uri, val stream: Int, val name: String)

    /**
     * The stand-ins the export actually plays: none without sound ([audio] off, [master] silent), and not for disabled
     * clips, clips on tracks that aren't played (muted, another track soloed, silent – as [CompositionBuilder.trackPlays]),
     * reversed clips (they play their stream's reversed file) or clips whose rendered effects are ready (they play the
     * rendered file). Clips with rendered effects still to be made need theirs: the render is made from it.
     */
    internal fun needed(s: Snapshot, uriOf: (Long) -> Uri?, master: Float = 1f, audio: Boolean = true): List<Need> {
        if (!audio) return emptyList()
        val q = s.sequence ?: return emptyList()
        val anySolo = q.audio.any { it.solo }
        val out = ArrayList<Need>()
        for (t in q.audio) {
            if (!CompositionBuilder.trackPlays(t, anySolo, master)) continue
            for (c in t.clips) {
                if (!c.enabled || c.reverse || c.audioStream <= 0 || c.item < 0) continue
                if (AudioRenders.rewrite(c, t) !== c) continue
                val u = uriOf(c.item)?.takeIf { ProRes.audioSlots(it) == null } ?: continue
                val name = s.media.firstOrNull { it.id == c.item }?.name?.takeIf { it.isNotEmpty() } ?: u.lastPathSegment ?: u.toString()
                out += Need(u, c.audioStream, name)
            }
        }
        return out.distinctBy { key(it.uri, it.stream) }
    }

    /** Stand-ins the export needs that couldn't be made: (the media's name, the stream, why). */
    class MissingStreamsException(val missing: List<Triple<String, Int, String>>) : IllegalStateException(
        Str.t(R.string.audio_streams_missing, missing.joinToString("; ") { (name, k, why) -> Str.t(R.string.audio_stream_missing_item, k + 1, name, why) })
    )

    /**
     * The export: every stand-in it plays ([needed]), made now. One that can't be made fails the export with the file
     * and stream named ([MissingStreamsException]) – it used to play silent, and the export reported success. A failure
     * from before (the preview's attempt, an earlier export) is tried once more: the space may have been freed since.
     */
    suspend fun await(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, master: Float = 1f, audio: Boolean = true) = withContext(Dispatchers.IO) {
        if (wanted(s, uriOf).isEmpty()) return@withContext
        val need = needed(s, uriOf, master, audio)
        // the others are made in the background for the preview, as before; the export doesn't wait for them
        if (need.isEmpty()) { ensure(context, s, uriOf); return@withContext }
        // a key this export has made (or seen made) an attempt of its own at: its failure is the answer. One still being
        // made (the preview's) is waited for, and if that fails it is tried once more here
        val tried = HashSet<String>()
        while (true) {
            var waiting = false
            for (n in need) {
                val key = key(n.uri, n.stream)
                if (ready.containsKey(key)) continue
                if (pending.contains(key)) { waiting = true; continue }
                if (failed.containsKey(key)) { if (key in tried) continue; failed.remove(key) }
                tried += key
                waiting = true
                start(context.applicationContext, n.uri, n.stream)
            }
            if (!waiting) break
            delay(200)
        }
        ensure(context, s, uriOf)
        val missing = need.mapNotNull { n -> val key = key(n.uri, n.stream); failed[key]?.takeIf { !ready.containsKey(key) }?.let { Triple(n.name, n.stream, it) } }
        if (missing.isNotEmpty()) throw MissingStreamsException(missing)
    }

    private fun make(c: Context, uri: Uri, stream: Int) {
        val key = key(uri, stream)
        try {
            sweep(c)
            if (probe(c, uri) == null) error("the file's audio can't be read")
            val out = fileFor(c, uri, stream)
            if (!out.isFile || out.length() <= 44) {
                val tmp = File(out.path + ".tmp")
                try { decodeForTest?.invoke(c, uri, stream, tmp) ?: decodeToWav(c, uri, stream, tmp) } catch (e: Throwable) { tmp.delete(); throw e }
                if (!tmp.renameTo(out)) error("the stand-in couldn't be saved")
            }
            ready[key] = out
            MediaProbe.probe(c, Uri.fromFile(out))
            se.gendut.klipp.CrashReport.note("audio stream $stream of ${uri.lastPathSegment}: stand-in ready (${out.length() / 1000} kB)")
            main.post { revision++ }
        } catch (e: Throwable) {
            failed[key] = e.message ?: e.javaClass.simpleName
            se.gendut.klipp.CrashReport.note("audio stream $stream of ${uri.lastPathSegment}: ${failed[key]}")
        } finally {
            pending.remove(key)
        }
    }

    /** Audio track [stream] (counted among the audio tracks) decoded into a 16-bit WAV that starts at the file's time 0. */
    private fun decodeToWav(c: Context, uri: Uri, stream: Int, out: File) {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        try {
            ex.setDataSource(c, uri, null)
            val track = (0 until ex.trackCount).filter { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                .getOrNull(stream) ?: error("the file has no audio stream $stream")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { dec = it }
            codec.configure(fmt, null, null, 0)
            codec.start()
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var float = false
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var idle = 0
            RandomAccessFile(out, "rw").use { raf ->
                raf.setLength(0)
                raf.write(ByteArray(44))
                val os = java.io.BufferedOutputStream(java.io.FileOutputStream(raf.fd), 1 shl 16)
                val placer = PcmPlacer(os)
                while (idle < 1000) {
                    if (!inDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { idle++; continue }
                    idle = 0
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        continue
                    }
                    if (o < 0) continue
                    val ob = codec.getOutputBuffer(o)!!
                    if (info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val pcm: ByteArray = if (float) {
                            val fb = ob.order(ByteOrder.nativeOrder()).asFloatBuffer()
                            val s = ByteArray(fb.remaining() * 2)
                            var k = 0
                            while (fb.hasRemaining()) { val v = (fb.get().coerceIn(-1f, 1f) * 32767f).toInt(); s[k++] = v.toByte(); s[k++] = (v shr 8).toByte() }
                            s
                        } else ByteArray(info.size).also { ob.get(it) }
                        placer.put(info.presentationTimeUs, rate, 2 * channels, pcm)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                os.flush()
                if (idle >= 1000) error("the decoder stopped")
                val h = placer.header(rate, channels)
                raf.seek(0)
                raf.write(h)
            }
        } finally {
            runCatching { dec?.stop() }; runCatching { dec?.release() }
            ex.release()
        }
    }

    /**
     * Writes the decoded blocks of one stream where they belong in the file's time, frame 0 at the file's 0, by the
     * rule a decoded range follows too ([PcmBlocks], [Reversals.RangePlacer]): silence up to a block that starts later
     * than the end of what is written (a stream that starts after the file, a gap in it), however long that is; the
     * first block strictly at its own time, its frames before the file's 0 cut (decoder priming); after it, a block
     * within [PcmBlocks.SLACK_US] of the end straight on (millisecond-rounded times), and one further before the end
     * with the frames already written cut (an overlap, a repeated block). The silence used to be one write of at most
     * 16 MiB per block and a gap of an hour or more got none; then any time more than a frame after the end was
     * silence, which put stray frames of it between the blocks of a stream stamped in whole milliseconds (crackle),
     * and a priming block or an overlap was written on, delaying the rest of the stream. One that would reach past
     * what a WAV can hold (4 GB of samples) is an error before anything of it is written – also for a nonsense time –
     * and the stand-in then fails, as one that can't be decoded does.
     */
    internal class PcmPlacer(sink: java.io.OutputStream) : PcmBlocks(sink) {
        /** Block [pcm] (16-bit samples, [frameBytes] a frame) at [ptsUs] in the file's time, [rate] frames a second. */
        fun put(ptsUs: Long, rate: Int, frameBytes: Int, pcm: ByteArray) {
            val n = (pcm.size / frameBytes).toLong()
            val limit = MAX_DATA / frameBytes
            // checked (and an hour before the file's 0 at most) before the multiplication, which a nonsense time would overflow
            if (ptsUs > limit * 1_000_000 / rate) error(TOO_LONG)
            val own = Math.floorDiv(maxOf(ptsUs, -3_600_000_000L) * rate, 1_000_000L)
            val (at, skip) = place(own, n, rate) ?: return
            if (at + (n - skip) > limit) error(TOO_LONG)
            write(at, pcm, skip, n - skip, frameBytes)
        }

        /** The WAV header for what was written, as 16-bit samples of [channels] channels at [rate]. */
        fun header(rate: Int, channels: Int): ByteArray = wavHeader(rate, channels, written)

        companion object {
            /** A 16-bit PCM WAV header for [frames] sample frames of [channels] channels at [rate]. */
            fun wavHeader(rate: Int, channels: Int, frames: Long): ByteArray {
                val data = frames * 2 * channels
                // the sizes are 32 bits: a longer stream's header would wrap and the stand-in play cut short
                if (data > MAX_DATA) error(TOO_LONG)
                val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
                h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * 2 * channels).putShort((2 * channels).toShort()).putShort(16)
                h.put("data".toByteArray()).putInt(data.toInt())
                return h.array()
            }

            /** The most sample bytes a WAV can hold: its RIFF size (the data and 36 bytes of header) is 32 bits. */
            internal const val MAX_DATA = 0xFFFFFFFFL - 36
            internal const val TOO_LONG = "the stream reaches past what a WAV stand-in can hold (4 GB)"
        }
    }

    /** Tests: replaces the decode of a stream into its stand-in (a decoder or disk that fails, then works). */
    @Volatile internal var decodeForTest: ((Context, Uri, Int, File) -> Unit)? = null

    internal fun putForTest(uri: Uri, channelCounts: List<Int>, standIns: Map<Int, File> = emptyMap()) {
        counts[uri.toString()] = channelCounts
        for ((k, f) in standIns) ready[key(uri, k)] = f
    }

    internal fun clearForTest() { counts.clear(); ready.clear(); failed.clear(); pending.clear(); decodeForTest = null; swept = false }
}
