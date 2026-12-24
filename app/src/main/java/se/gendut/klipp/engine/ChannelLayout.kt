package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Where each channel of a sound stream plays – its speaker. A stream of more than two channels is folded down to stereo
 * by its speakers, not by its channel count: the count alone said four channels were always quad and three always
 * left-right-centre, so a 2.1 stream's LFE went into the centre and an L-C-R-S stream's surround onto the back left
 * (the alpha.15 review's F15).
 */
enum class Speaker(val left: Float, val right: Float, val label: String) {
    FL(1f, 0f, "L"), FR(0f, 1f, "R"), FC(H, H, "C"), LFE(0f, 0f, "LFE"),
    BL(H, 0f, "Lb"), BR(0f, H, "Rb"), FLC(0.9239f, 0.3827f, "Lc"), FRC(0.3827f, 0.9239f, "Rc"), BC(0.5f, 0.5f, "Cb"),
    SL(H, 0f, "Ls"), SR(0f, H, "Rs"), TC(0.5f, 0.5f, "Ct"), TFL(H, 0f, "Ltf"), TFC(0.5f, 0.5f, "Ctf"), TFR(0f, H, "Rtf"),
    TBL(H, 0f, "Ltb"), TBC(0.5f, 0.5f, "Ctb"), TBR(0f, H, "Rtb"),
    /** A channel of no known place (a microphone of a multitrack recorder): on both sides, at −6 dB. */
    OTHER(0.5f, 0.5f, "?"),
}

/** −3 dB. */
private const val H = 0.70710677f

/**
 * A stream's channels in order, and where that order came from: the user ([Source.USER]), the file or its decoder
 * ([Source.FILE]), or assumed from the count ([Source.ASSUMED] – shown to the user, who can say otherwise).
 */
data class ChannelLayout(val speakers: List<Speaker>, val source: Source) {
    enum class Source { USER, FILE, ASSUMED }
    val count get() = speakers.size
    /** The order, as stored and compared ("FL,FR,FC,LFE,BL,BR"). */
    val code get() = speakers.joinToString(",") { it.name }
    /** Short, for the UI ("L R C LFE Lb Rb"). */
    val label get() = speakers.joinToString(" ") { it.label }
    fun sameOrder(o: ChannelLayout?) = o != null && o.speakers == speakers
}

object ChannelLayouts {
    /** Android's channel mask bits (AudioFormat.CHANNEL_OUT_*), in channel order. */
    private val BITS = listOf(
        0x4 to Speaker.FL, 0x8 to Speaker.FR, 0x10 to Speaker.FC, 0x20 to Speaker.LFE, 0x40 to Speaker.BL, 0x80 to Speaker.BR,
        0x100 to Speaker.FLC, 0x200 to Speaker.FRC, 0x400 to Speaker.BC, 0x800 to Speaker.SL, 0x1000 to Speaker.SR,
        0x2000 to Speaker.TC, 0x4000 to Speaker.TFL, 0x8000 to Speaker.TFC, 0x10000 to Speaker.TFR, 0x20000 to Speaker.TBL,
        0x40000 to Speaker.TBC, 0x80000 to Speaker.TBR,
    )

    /** The layout an Android channel mask gives [count] channels; null when it doesn't name exactly that many. */
    fun fromMask(mask: Int, count: Int): ChannelLayout? {
        if (mask <= 0 || count <= 0) return null
        val s = BITS.filter { (bit, _) -> mask and bit != 0 }.map { it.second }
        return if (s.size == count) ChannelLayout(s, ChannelLayout.Source.FILE) else null
    }

    /**
     * The usual order for [count] channels (WAVE order: L R C LFE, back, side), marked as assumed – the file didn't say.
     * Mono and stereo are what they are.
     */
    fun assumed(count: Int): ChannelLayout {
        val s = when (count) {
            1 -> listOf(Speaker.FC)
            2 -> listOf(Speaker.FL, Speaker.FR)
            3 -> listOf(Speaker.FL, Speaker.FR, Speaker.FC)
            4 -> listOf(Speaker.FL, Speaker.FR, Speaker.BL, Speaker.BR)
            5 -> listOf(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.BL, Speaker.BR)
            6 -> listOf(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.BL, Speaker.BR)
            7 -> listOf(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.BC, Speaker.SL, Speaker.SR)
            8 -> listOf(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.BL, Speaker.BR, Speaker.SL, Speaker.SR)
            else -> List(count.coerceAtLeast(1)) { k -> if (k == 0) Speaker.FL else if (k == 1) Speaker.FR else Speaker.OTHER }
        }
        return ChannelLayout(s, if (count <= 2) ChannelLayout.Source.FILE else ChannelLayout.Source.ASSUMED)
    }

    /** The orders offered for [count] channels when the file doesn't say (the assumed one first). */
    fun choices(count: Int): List<ChannelLayout> {
        fun l(vararg s: Speaker) = ChannelLayout(s.toList(), ChannelLayout.Source.USER)
        val named = when (count) {
            3 -> listOf(l(Speaker.FL, Speaker.FR, Speaker.FC), l(Speaker.FL, Speaker.FR, Speaker.LFE), l(Speaker.FL, Speaker.FR, Speaker.BC))
            4 -> listOf(l(Speaker.FL, Speaker.FR, Speaker.BL, Speaker.BR), l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.BC),
                l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE))
            5 -> listOf(l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.BL, Speaker.BR), l(Speaker.FL, Speaker.FR, Speaker.LFE, Speaker.BL, Speaker.BR),
                l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.SL, Speaker.SR))
            6 -> listOf(l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.BL, Speaker.BR),
                l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.SL, Speaker.SR),
                // (the film order: L C R Ls Rs LFE)
                l(Speaker.FL, Speaker.FC, Speaker.FR, Speaker.SL, Speaker.SR, Speaker.LFE))
            7 -> listOf(l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.BC, Speaker.SL, Speaker.SR))
            8 -> listOf(l(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.LFE, Speaker.BL, Speaker.BR, Speaker.SL, Speaker.SR),
                l(Speaker.FL, Speaker.FC, Speaker.FR, Speaker.SL, Speaker.SR, Speaker.BL, Speaker.BR, Speaker.LFE))
            else -> emptyList()
        }
        // and always: separate channels of no place (a multitrack recorder's microphones) – every one on both sides
        return named + l(*Array(count) { Speaker.OTHER })
    }

    fun decode(code: String, source: ChannelLayout.Source = ChannelLayout.Source.USER): ChannelLayout? =
        runCatching { ChannelLayout(code.split(',').map { Speaker.valueOf(it.trim()) }, source) }.getOrNull()?.takeIf { it.count > 0 }

    /**
     * The layout [count] channels are folded by: the user's for the stream ([chosen], when it has that many), else what
     * the decoder's output says ([decoderMask] – a decoder may give another order or fewer channels than the file holds),
     * else the file's ([file], when it has that many), else the usual order, marked as assumed.
     */
    fun resolve(count: Int, decoderMask: Int, chosen: ChannelLayout?): ChannelLayout {
        chosen?.takeIf { it.source == ChannelLayout.Source.USER && it.count == count }?.let { return it }
        fromMask(decoderMask, count)?.let { return it }
        chosen?.takeIf { it.count == count }?.let { return it }
        return assumed(count)
    }

    // ------------------------------------------------------------------ what is known per file and stream

    /** Increases when a stream's layout became known or was chosen (playback is planned again). */
    var revision by mutableIntStateOf(0)
        private set

    /** Layouts the files' own formats or decoders gave, per "uri#stream". */
    private val files = ConcurrentHashMap<String, ChannelLayout>()
    /** Layouts the user chose, per "uri#stream" (the project's, by media item: [ProjectChannelLayouts]). */
    @Volatile private var users: Map<String, ChannelLayout> = emptyMap()
    /** Streams being probed, or probed without a layout found. */
    private val asked = ConcurrentHashMap.newKeySet<String>()
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "channel-layouts").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    private fun key(uri: Uri, stream: Int) = "$uri#$stream"

    /**
     * The layout of [uri]'s stream [stream] of [count] channels as known now: the user's, the file's, else assumed. null
     * for mono and stereo (nothing to fold).
     */
    fun of(uri0: Uri, stream: Int, count: Int): ChannelLayout? {
        if (count <= 2) return null
        // (an export's copy of a source: what was chosen and learned for the source holds for it – ExportSources)
        val uri = ExportSources.originalOf(uri0) ?: uri0
        val k = key(uri, stream)
        users[k]?.takeIf { it.count == count }?.let { return it }
        files[k]?.takeIf { it.count == count }?.let { return it }
        return assumed(count)
    }

    /** The user's choices, per "uri#stream" (set from the project's media items, [ProjectChannelLayouts.apply]). */
    fun setUsers(m: Map<String, ChannelLayout>) {
        if (m == users) return
        users = m
        main.post { revision++ }
    }

    /** A file's own format said a stream's layout (its extractor's channel mask). */
    fun learned(uri: Uri, stream: Int, layout: ChannelLayout) {
        if (files.put(key(uri, stream), layout) != layout) main.post { revision++ }
    }

    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** Told (on the main thread) when neither the file nor its decoder says a stream's layout: (file, stream, count). */
    @Volatile var onUnknown: ((Uri, Int, Int) -> Unit)? = null

    /**
     * Asks [uri]'s streams of more than two channels for their layout in the background: the extractor's channel mask,
     * else the decoder's output mask (an AAC stream in MP4 names its layout only there). Once per stream and run.
     */
    fun probe(context: Context, uri: Uri, counts: List<Int>) {
        for ((stream, n) in counts.withIndex()) {
            if (n <= 2) continue
            val k = key(uri, stream)
            if (files.containsKey(k) || !asked.add(k)) continue
            val c = context.applicationContext
            val gen = SourceIds.gen(uri)
            worker.execute {
                val found = runCatching { probeNow(c, uri, stream, n) }.getOrNull()
                // (the file replaced while it was probed: its answer is the old file's – asked again)
                if (SourceIds.gen(uri) != gen) { asked.remove(k); return@execute }
                if (found != null) learned(uri, stream, found)
                // (nothing said by the file or its decoder: the assumed order is told, never used silently)
                else main.post { onUnknown?.invoke(uri, stream, n) }
            }
        }
    }

    private fun probeNow(c: Context, uri: Uri, stream: Int, count: Int): ChannelLayout? {
        val ex = AudioExtractor.open(c, uri)
        var codec: MediaDecoder? = null
        try {
            val tracks = (0 until ex.trackCount).filter { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            // (streams numbered by another extractor that lists more of them – AudioStreams.probe: this one's stream k may be
            // another stream; nothing learned rather than another stream's layout)
            if (AudioStreams.cached(uri)?.size?.let { it != tracks.size } == true) return null
            val track = tracks.getOrNull(stream) ?: return null
            val fmt = ex.getTrackFormat(track)
            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_MASK)) fromMask(fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK), count)?.let { return it }
            ex.selectTrack(track)
            if (android.os.Build.VERSION.SDK_INT >= 32) fmt.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, count.coerceIn(1, 8))
            val dec = MediaDecoder.audio(fmt.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            dec.configure(fmt, null, null, 0)
            dec.start()
            val feed = CodecInput(dec)
            val info = MediaCodec.BufferInfo()
            repeat(400) {
                val i = dec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val n = ex.readSampleData(feed.buffer(i), 0)
                    if (n < 0) dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    else { feed.queue(i, n, ex.sampleTime, 0); ex.advance() }
                }
                val o = dec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || o >= 0) {
                    val f = dec.outputFormat
                    if (o >= 0) dec.releaseOutputBuffer(o, false)
                    val n = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                    // (a decoder that gives fewer channels than the file holds has folded them itself: nothing to say)
                    return if (n == count && f.containsKey(MediaFormat.KEY_CHANNEL_MASK)) fromMask(f.getInteger(MediaFormat.KEY_CHANNEL_MASK), count) else null
                }
            }
            return null
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            ex.release()
        }
    }

    /** [uri]'s content changed ([SourceIds], F08): the layouts its streams were found to have are asked again. */
    fun sourceChanged(uri: Uri) {
        val p = "$uri#"
        files.keys.removeIf { it.startsWith(p) }; asked.removeIf { it.startsWith(p) }
        main.post { revision++ }
    }

    /** Tests: forget what was learned and chosen. */
    internal fun clearForTest() { files.clear(); users = emptyMap(); asked.clear() }
}

/**
 * The project's chosen layouts, per media item and stream ("<item>:<stream>" → order), kept in the project's side file
 * and handed to [ChannelLayouts] by the items' current files.
 */
object ProjectChannelLayouts {
    @Volatile var chosen: Map<String, String> = emptyMap()
        private set

    fun key(item: Long, stream: Int) = "$item:$stream"

    fun toJson(): JSONObject = JSONObject().apply { for ((k, v) in chosen) put(k, v) }

    fun load(o: JSONObject?) {
        chosen = o?.keys()?.asSequence()?.mapNotNull { k -> o.optString(k).takeIf { ChannelLayouts.decode(it) != null }?.let { k to it } }?.toMap().orEmpty()
    }

    fun set(item: Long, stream: Int, layout: ChannelLayout?) {
        val k = key(item, stream)
        chosen = if (layout == null) chosen - k else chosen + (k to layout.code)
    }

    /** The choices by file ([uriOf] = the items' current files) – after a load, a relink or a choice. */
    fun apply(uriOf: (Long) -> Uri?) {
        val m = HashMap<String, ChannelLayout>()
        for ((k, code) in chosen) {
            val item = k.substringBefore(':').toLongOrNull() ?: continue
            val stream = k.substringAfter(':').toIntOrNull() ?: continue
            val uri = uriOf(item) ?: continue
            ChannelLayouts.decode(code)?.let { m["$uri#$stream"] = it }
        }
        ChannelLayouts.setUsers(m)
    }
}
