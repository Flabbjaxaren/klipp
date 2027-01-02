package se.gendut.klipp.engine

import android.content.Context
import java.io.File
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.common.C
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Performance for the phone's (Snapdragon) hardware: how the players buffer, when late frames are dropped
 * before they are graded, HDR footage tone-mapped in the hardware decoder, and thermals/load.
 */
@OptIn(UnstableApi::class)
object Perf {
    /**
     * Editing: short buffer. The player starts showing after 250 ms instead of 2.5 s (fast start after
     * seeking and rebuilding), and doesn't decode far ahead (less memory and heat with several layers).
     */
    fun editingLoadControl(): LoadControl = ReadAheadLoadControl()

    /**
     * Media3's load control for the players that show the timeline, with one change: under [READ_AHEAD_US] reading goes
     * on although the minimum time (0.5 s) is held. Media3 counts the buffered time from the playback position to the last
     * frame read from the file, but the decoder and the effect chain take frames ahead of the position – about 12 with
     * 4K APV and a transition effect on the clip, all of the 0.5 s at 25 fps. Then there was no frame left to hand the
     * decoder: the renderer was not ready, the player went to buffering, the position stood still, the count stayed at
     * 0.5 s and nothing was read ("buffering without loading"; three stalls in 9 s on the vivo, none with 1 s).
     */
    private class ReadAheadLoadControl(private val queue: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)) :
        DefaultLoadControl(queue, /* min */ 500, 500, /* max */ 8_000, 8_000, /* for playback */ 250, 250, /* after rebuffer */ 500, 500, MAX_BUFFER_BYTES, true, true, 0, false) {
        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
            val base = super.shouldContinueLoading(parameters)
            val rt = Runtime.getRuntime(); val heap = rt.totalMemory() - rt.freeMemory()
            val mine = runCatching { getAllocator(parameters.playerId).totalBytesAllocated }.getOrDefault(-1)
            // this player's own queue: the composition's players (picture and each sound sequence) share one pool, and
            // the others' 100 MB stopped the picture's read-ahead at half a second (a stall at a sound crossfade)
            val ahead = !base && pictures[parameters.playerId] != false && readAhead(parameters.bufferedDurationUs, if (mine >= 0) mine else queue.totalBytesAllocated, heap, rt.maxMemory())
            if (asks.size > 16) { val old = android.os.SystemClock.uptimeMillis() - 5_000; asks.values.removeIf { it.at < old } }
            asks["${System.identityHashCode(this)}/${if (pictures[parameters.playerId] == false) "snd" else "pic"}${System.identityHashCode(parameters.playerId) % 1000}"] = Ask(android.os.SystemClock.uptimeMillis(), parameters.bufferedDurationUs, queue.totalBytesAllocated, base, ahead, mine, heap, rt.maxMemory())
            return base || ahead
        }

        /** Players that read a picture (false: sound only). A sound sequence's read-ahead was useless – nothing sits
         *  between its reader and the mix – and costly: its camera file has the sound after a second of APV, so it
         *  held up to 94 MB, filled the shared pool and the memory, and the picture's player stopped reading. */
        private val pictures = java.util.concurrent.ConcurrentHashMap<androidx.media3.exoplayer.analytics.PlayerId, Boolean>()

        override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: androidx.media3.exoplayer.source.TrackGroupArray, trackSelections: Array<out androidx.media3.exoplayer.trackselection.ExoTrackSelection?>) {
            super.onTracksSelected(parameters, trackGroups, trackSelections)
            pictures[parameters.playerId] = trackSelections.any { it != null && (it.trackGroup.type == C.TRACK_TYPE_VIDEO || it.trackGroup.type == C.TRACK_TYPE_IMAGE) }
        }

        override fun onStopped(playerId: androidx.media3.exoplayer.analytics.PlayerId) { super.onStopped(playerId); pictures.remove(playerId) }
        override fun onReleased(playerId: androidx.media3.exoplayer.analytics.PlayerId) { super.onReleased(playerId); pictures.remove(playerId) }
    }

    /** A load control's last answer (for the stall line in the trail): when, buffered, queued bytes, Media3's rule, read-ahead. */
    class Ask(val at: Long, val bufferedUs: Long, val bytes: Int, val base: Boolean, val ahead: Boolean, val mine: Int = 0, val heap: Long = 0, val heapMax: Long = 0)
    val asks = java.util.concurrent.ConcurrentHashMap<String, Ask>()

    /** The last answers of the timeline players' load controls, newest first: "ago ms, buffered ms, MB, yes/no". */
    fun asksLine(): String {
        val now = android.os.SystemClock.uptimeMillis()
        return asks.entries.sortedBy { now - it.value.at }.take(6).joinToString(" | ") { (k, it) ->
            "${k.substringAfter('/')} ${now - it.at} ms ago buf ${it.bufferedUs / 1000} ms own ${it.mine shr 20}/all ${it.bytes shr 20} MB heap ${it.heap shr 20}/${it.heapMax shr 20} ${if (it.base) "load" else if (it.ahead) "ahead" else "no"}"
        }
    }

    /** The time the timeline's players keep read beyond the playback position: the frames the decoder and effects hold, and as much again. */
    const val READ_AHEAD_US = 1_000_000L

    /** Byte cap for [READ_AHEAD_US]: 4K APV at 50 fps is 145 MB a second, and 0.5 s of it is already 25 frames. */
    const val READ_AHEAD_BYTES = 96 * 1024 * 1024

    /**
     * Whether a timeline player reads on although Media3 would wait: under [READ_AHEAD_US] and [READ_AHEAD_BYTES], and
     * only while a quarter of the Java memory is free (several layers with APV each have a queue of their own).
     */
    internal fun readAhead(bufferedUs: Long, queuedBytes: Int, heapUsed: Long, heapMax: Long): Boolean =
        bufferedUs < READ_AHEAD_US && (queuedBytes < READ_AHEAD_BYTES || bufferedUs < READ_AHEAD_FLOOR_US) && heapUsed < heapMax / 4 * 3

    /**
     * Below this a picture player's byte cap doesn't stop its read-ahead (only the memory guard does): the decoder and
     * the effects hold about half a second of frames, and 0.8 s of 4K APV at 50 fps is already more than
     * [READ_AHEAD_BYTES] – stopped at the cap, the player sat at 0.5 s and the picture froze.
     */
    const val READ_AHEAD_FLOOR_US = 800_000L

    /**
     * Buffer cap in bytes – but only beyond the minimum time (0.5 s, Media3's own lower bound), which is always filled.
     * A cap without a minimum time locked up playback: the camera's MP4 has audio in chunks after ≈ 1 s of video, and for
     * APV at 600 Mbit/s that is 80 MB – the player stopped reading before the audio arrived and stood still (position 0,
     * "playing"). Memory is instead protected by Media3's own guard (stops reading when Java memory is nearly full) and
     * the short minimum time: previously 2 s for the player and 50 s / 128 MB for Transformer, which with APV caused
     * OutOfMemoryError.
     */
    const val MAX_BUFFER_BYTES = 32 * 1024 * 1024

    /** Buffer for the source monitor and Transformer (export, proxy, node cache): at least 0.5 s, then at most [MAX_BUFFER_BYTES] - see [ExportLoadControl]. */
    fun boundedLoadControl(): LoadControl = ExportLoadControl()

    /**
     * [boundedLoadControl] with a guard for several 4K APV streams at once. Its 0.5 s minimum is always read,
     * whatever it weighs: APV at ~1.7 Gbit/s is ~110 MB per half second, and an export with four picture sequences (a
     * split screen over a clip) queued ~440 MB within seconds of starting - the 512 MB Java heap ran out
     * (OutOfMemoryError on ExoPlayer:Playback). A reader of pictures only (no sound on its track selection) stops at
     * [EXPORT_PICTURE_BYTES] once it holds [EXPORT_FLOOR_US] (more than it needs to start: [EXPORT_START_MS]); any reader
     * stops there while the Java heap is three quarters full. A reader with sound keeps Media3's rule (the camera's MP4
     * has its sound after a second of video: stopped by bytes it locked up, see [MAX_BUFFER_BYTES]).
     */
    private class ExportLoadControl(private val queue: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)) :
        DefaultLoadControl(queue, /* min */ 500, 500, /* max */ 4_000, 4_000, /* for start */ EXPORT_START_MS, EXPORT_START_MS,
            /* after rebuffer */ 500, 500, MAX_BUFFER_BYTES, true, true, 0, false) {
        private val picturesOnly = java.util.concurrent.ConcurrentHashMap<androidx.media3.exoplayer.analytics.PlayerId, Boolean>()

        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
            val base = super.shouldContinueLoading(parameters)
            if (!base || parameters.bufferedDurationUs < EXPORT_FLOOR_US) return base
            val mine = runCatching { getAllocator(parameters.playerId).totalBytesAllocated }.getOrDefault(queue.totalBytesAllocated)
            val rt = Runtime.getRuntime(); val heap = rt.totalMemory() - rt.freeMemory()
            if (heap > rt.maxMemory() / 4 * 3) return false
            return !(picturesOnly[parameters.playerId] == true && mine >= EXPORT_PICTURE_BYTES)
        }

        override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: androidx.media3.exoplayer.source.TrackGroupArray, trackSelections: Array<out androidx.media3.exoplayer.trackselection.ExoTrackSelection?>) {
            super.onTracksSelected(parameters, trackGroups, trackSelections)
            val chosen = trackSelections.filterNotNull().map { it.trackGroup.type }
            picturesOnly[parameters.playerId] = chosen.isNotEmpty() && chosen.none { it == C.TRACK_TYPE_AUDIO }
        }

        override fun onStopped(playerId: androidx.media3.exoplayer.analytics.PlayerId) { super.onStopped(playerId); picturesOnly.remove(playerId) }
        override fun onReleased(playerId: androidx.media3.exoplayer.analytics.PlayerId) { super.onReleased(playerId); picturesOnly.remove(playerId) }
    }

    /** An export reader's start: a tenth of a second read (Media3's 250 ms is ~55 MB of 4K APV per reader). */
    const val EXPORT_START_MS = 100

    /** Below this an export reader always reads on (it has to start and keep its decoder fed). */
    const val EXPORT_FLOOR_US = 150_000L

    /** A pictures-only export reader's queue beyond [EXPORT_FLOOR_US]: ~0.15 s of 4K APV. */
    const val EXPORT_PICTURE_BYTES = 32 * 1024 * 1024

    /**
     * Transformer's asset loading with [boundedLoadControl] (Media3's own has 128 MB for video). Still images work as
     * before; each loader gets its own LoadControl (they can run on different threads).
     */
    fun assetLoaderFactory(context: Context): androidx.media3.transformer.AssetLoader.Factory {
        val app = context.applicationContext
        val decoders = androidx.media3.transformer.DefaultDecoderFactory.Builder(app).build()
        // pictures: freeze frames read in floating point, the chain's own values (see HoldDecoders); others as Media3 reads them
        val images = androidx.media3.transformer.DefaultAssetLoaderFactory(app, HoldDecoders.loader(app))
        return androidx.media3.transformer.AssetLoader.Factory { item, looper, listener, settings ->
            if (item.mediaItem.localConfiguration?.imageDurationMs?.let { it != androidx.media3.common.C.TIME_UNSET } == true) {
                images.createAssetLoader(item, looper, listener, settings)
            } else {
                androidx.media3.transformer.ExoPlayerAssetLoader.Factory(app, decoders, androidx.media3.common.util.Clock.DEFAULT, null, null, null, boundedLoadControl())
                    .createAssetLoader(item, looper, listener, settings)
            }
        }
    }


    @Volatile private var app: Context? = null
    fun init(context: Context) { app = context.applicationContext }

    /** ADPF hint for the preview's grading thread (an image should take less than a frame) and the still-image thread. */
    val gradeHint by lazy { app?.let { Hint(it, 12) } }

    /** Preview image width (lower when the phone is hot). */
    fun previewWidth(): Int = app?.let { previewWidth(it) } ?: 1920

    // ------------------------------------------------------------------ HDR

    private val hdrCache = HashMap<String, Boolean>()
    /** An HDR file's transfer, by the same key (the transfer an export keeping HDR keeps, see HdrKeep.keepsPq). */
    private val hdrKinds = HashMap<String, VideoHdr.Kind>()
    /** Incremented when an HDR probe has finished (playback may need rebuilding). */
    var hdrRevision by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /**
     * Incremented when any file's HDR answer was found (HDR or SDR) – what the export dialog's HDR facts are computed
     * again on (an answer arriving after the dialog opened changed nothing there, review of 519; [hdrRevision] stays
     * for HDR found, as playback rebuilds on it).
     */
    var hdrAnswers by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /** Only what's already probed (null = not yet) – never blocks. */
    internal fun cachedHdrKind(uri: Uri): VideoHdr.Kind? = synchronized(hdrCache) { hdrKinds[hdrKey(uri)] }

    fun cachedHdr(uri: Uri): Boolean? = synchronized(hdrCache) { hdrCache[hdrKey(uri)] }

    /** (kept per file content, [SourceIds.tag]: a file replaced under the same name is probed again) */
    private fun hdrKey(uri: Uri) = "$uri|${SourceIds.tag(uri)}"

    /** Tests: [uri] as probed [hdr] (null: not probed). */
    @androidx.annotation.VisibleForTesting
    internal fun hdrForTest(uri: Uri, hdr: Boolean?, kind: VideoHdr.Kind = VideoHdr.Kind.HLG) = synchronized(hdrCache) {
        val k = hdrKey(uri)
        hdrKinds.remove(k)
        if (hdr == null) hdrCache.remove(k) else { hdrCache[k] = hdr; if (hdr) hdrKinds[k] = kind }
    }

    /** Files [prefetchHdr] is reading now. */
    private val hdrPending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Probe the files on a background thread (never on the main thread – that could freeze the app). A file another
     * prefetch is still reading is left to it: each refresh after an import used to open the same new files again.
     */
    suspend fun prefetchHdr(context: Context, uris: Collection<Uri>) {
        val todo = uris.filter { cachedHdr(it) == null && hdrPending.add(it.toString()) }
        if (todo.isEmpty()) return
        var any = false
        var answered = false
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { for (u in todo) when (isHdr(context, u)) { true -> { any = true; answered = true }; false -> answered = true; null -> Unit } }
        } finally {
            todo.forEach { hdrPending.remove(it.toString()) }
        }
        if (any) hdrRevision++
        if (answered) hdrAnswers++
    }

    /**
     * Is the file HDR (PQ/HDR10/HDR10+ or HLG)? Phones often record like that. null = unknown. The result is cached per
     * file content (probing takes a few milliseconds the first time).
     *
     * Read with Media3's own extractors – the reader the render and the player use, with their defaults: the file's
     * `colr` box, else the HEVC stream's own colour description; a video track that says no HDR transfer is SDR, as the
     * render takes it. Only a video track read gives an answer: bytes that could be read but hold no video track Media3
     * understands are unknown, not SDR (review of 519: the phone's extractor and Klipp's own box reading answered for
     * files the render reads otherwise, and "some bytes read" counted as SDR). A picture (a still file, or a file whose
     * only picture track is an image) is SDR. This is the one answer the export dialog, the plan, the render, the freeze
     * frames and the receipt go by.
     */
    fun isHdr(context: Context, uri: Uri): Boolean? {
        val key = hdrKey(uri)
        synchronized(hdrCache) { hdrCache[key]?.let { return it } }
        val kind: VideoHdr.Kind? = if (Stills.isStillFile(uri)) null else when (val r = media3Read(context, uri)) {
            null -> return null
            is Media3Read.Video -> r.kind
            Media3Read.Image -> null
        }
        // (kept for the content it was read from: a file replaced while it was read is asked again, its answer isn't
        // filed under the new content)
        synchronized(hdrCache) {
            if (hdrKey(uri) == key) { hdrCache[key] = kind != null; if (kind != null) hdrKinds[key] = kind }
        }
        return kind != null
    }

    /** The file's HDR transfer (null: SDR or unknown) – the same reading as [isHdr]. Blocking. */
    fun hdrKind(context: Context, uri: Uri): VideoHdr.Kind? {
        if (isHdr(context, uri) != true) return null
        return synchronized(hdrCache) { hdrKinds[hdrKey(uri)] }
    }

    private sealed interface Media3Read {
        /** A video track; its transfer (null: none said or an SDR one). */
        data class Video(val kind: VideoHdr.Kind?) : Media3Read
        /** No video track but a picture (an image file). */
        data object Image : Media3Read
    }

    /** What Media3's extractors make of the file; null = nothing read (no such file, or no track it understands). */
    @OptIn(UnstableApi::class)
    private fun media3Read(context: Context, uri: Uri): Media3Read? = runCatching {
        val m = androidx.media3.inspector.MediaExtractorCompat(
            androidx.media3.extractor.DefaultExtractorsFactory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try {
            m.setDataSource(uri, 0)
            val formats = (0 until m.trackCount).map { m.getTrackFormat(it) }
            val video = formats.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            when {
                video != null -> Media3Read.Video(
                    if (!video.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) null else when (video.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) {
                        MediaFormat.COLOR_TRANSFER_HLG -> VideoHdr.Kind.HLG
                        MediaFormat.COLOR_TRANSFER_ST2084 -> VideoHdr.Kind.PQ
                        else -> null
                    })
                formats.any { it.getString(MediaFormat.KEY_MIME)?.startsWith("image/") == true } -> Media3Read.Image
                else -> null
            }
        } finally {
            m.release()
        }
    }.getOrNull()

    // ------------------------------------------------------------------ heavy codecs (APV, ProRes …)

    /** What makes a file heavy to decode: codec, bitrate and whether the phone has a hardware decoder for it. */
    data class Codec(val mime: String, val bitrate: Long?, val hardware: Boolean, val decoder: String? = null, val width: Int = 0, val height: Int = 0)

    private val codecCache = HashMap<String, Codec>()

    /** Already probed codec (immediate, for building playback on the main thread), otherwise null. */
    fun cachedCodec(uri: Uri): Codec? = synchronized(codecCache) { codecCache[uri.toString()] }

    /** For tests: a probed codec without a file. */
    internal fun rememberCodec(uri: Uri, c: Codec) { synchronized(codecCache) { codecCache[uri.toString()] = c }; SourceSizes.probed(uri, c.width, c.height) }

    /** Probe the video track's codec (background thread). null = could not be read. */
    fun codec(context: Context, uri: Uri): Codec? {
        val key = uri.toString()
        synchronized(codecCache) { codecCache[key]?.let { return it } }
        val r = runCatching {
            val ex = MediaExtractor()
            try {
                ex.setSource(context, uri)
                val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                    ?: return@runCatching null
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                val w = if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
                var br = if (f.containsKey(MediaFormat.KEY_BIT_RATE)) f.getInteger(MediaFormat.KEY_BIT_RATE).toLong() else null
                if (br == null || br <= 0) {
                    // whole file size / duration (video accounts for nearly everything in a high-bitrate file)
                    val us = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
                    val size = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull()
                        ?: uri.path?.let { java.io.File(it).length() }
                    if (us > 0 && size != null && size > 0) br = size * 8 * 1_000_000 / us
                }
                Codec(mime, br, hardwareDecoder(mime, w, h), decoderName(mime, w, h), w, h)
            } finally {
                ex.release()
            }
        }.getOrNull() ?: return null
        synchronized(codecCache) { codecCache[key] = r }
        // the film's reference size where the project has none (see SourceSizes)
        SourceSizes.probed(uri, r.width, r.height)
        return r
    }

    /** Is there a hardware decoder for the codec at this resolution? (Before Android 10 there's no way to know: yes.) */
    fun hardwareDecoder(mime: String, w: Int, h: Int): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        return runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
                !ci.isEncoder && ci.isHardwareAccelerated && ci.supportedTypes.any { it.equals(mime, true) } &&
                    (w <= 0 || h <= 0 || runCatching { ci.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(w, h) != false }.getOrDefault(true))
            }
        }.getOrDefault(true)
    }

    /** The decoder Android picks for apps (hardware first), for diagnostics. */
    fun decoderName(mime: String, w: Int, h: Int): String? = runCatching {
        val all = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { ci -> !ci.isEncoder && ci.supportedTypes.any { it.equals(mime, true) } }
        val hw = if (Build.VERSION.SDK_INT >= 29) all.filter { it.isHardwareAccelerated } else emptyList()
        (hw.firstOrNull() ?: all.firstOrNull())?.let { ci ->
            ci.name + if (Build.VERSION.SDK_INT >= 29) (if (ci.isHardwareAccelerated) " (hardware)" else " (software)") else ""
        } ?: "no decoder for $mime"
    }.getOrNull()

    /** Bitrate at which decoding and file reading start to become a problem when scrubbing and with several layers. */
    const val HEAVY_BITRATE = 80_000_000L

    /** Does the file need a light proxy because of its codec? APV/ProRes/DNx (heavy intra codecs), software decoding or a very high bitrate. */
    fun heavy(c: Codec?): Boolean {
        if (c == null) return false
        val m = c.mime.lowercase()
        return m.contains("apv") || m.contains("prores") || m.contains("dnx") || !c.hardware || (c.bitrate ?: 0L) >= HEAVY_BITRATE
    }

    fun hdrFormat(f: MediaFormat): Boolean {
        if (!f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) return false
        val tr = f.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        return tr == MediaFormat.COLOR_TRANSFER_ST2084 || tr == MediaFormat.COLOR_TRANSFER_HLG
    }

    /**
     * How HDR footage is converted to SDR (Klipp grades and exports in SDR): in the decoder (Qualcomm's
     * hardware can do it from Android 13 – cheap) or with OpenGL (works everywhere, costs GPU).
     */
    fun hdrMode(anyHdr: Boolean, mediaCodecFailed: Boolean): Int = when {
        !anyHdr -> androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR
        Build.VERSION.SDK_INT >= 33 && !mediaCodecFailed -> androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
        else -> androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    }

    // ------------------------------------------------------------------ thermals and load

    /** How close the phone is to throttling the CPU due to heat (0 = cool, 1 = throttling). null = unknown. */
    @Volatile private var headroomAt = 0L
    @Volatile private var headroom: Float? = null

    /**
     * How close the phone is to throttling (1 = at the limit). Read at most every five seconds: Android returns NaN if
     * asked more than once per second (then "hot phone" never worked during scrubbing) – and every query is a system
     * call.
     */
    fun thermalHeadroom(context: Context): Float? {
        if (Build.VERSION.SDK_INT < 30) return null
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - headroomAt < 5000 && headroomAt != 0L) return headroom
        headroomAt = now
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return headroom
        runCatching { pm.getThermalHeadroom(5) }.getOrNull()?.takeIf { !it.isNaN() }?.let { headroom = it }
        return headroom
    }

    /**
     * Preview image width: about the screen's width in full screen (grading judged on a 960 px still showed blocks and
     * steps that playback didn't have); lower when the phone is hot, so it doesn't throttle even more.
     */
    fun previewWidth(context: Context): Int = when ((thermalHeadroom(context) ?: 0f)) {
        in 0.9f..Float.MAX_VALUE -> 1280
        else -> 1920
    }

    fun describe(context: Context): String = buildString {
        append("soc: ").append(if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE).append('\n')
        thermalHeadroom(context)?.let { append("thermal: %.0f %% of the limit\n".format(java.util.Locale.US, it * 100)) }
        append("gpu grade: ").append(if (GpuGrade.supported && !GpuGrade.broken) "yes" else "no" + (GpuGrade.lastError?.let { " ($it)" } ?: "")).append('\n')
    }

    /**
     * ADPF for a throughput job (export, pre-render, proxies, reversed clips, ProRes import): the encoding threads (Media3's
     * effect thread, the decoder and encoder loops, loading, the ProRes decoder's threads) are put in a hint session that keeps reporting that the work takes
     * longer than the target – then the scheduler keeps them on the big cores at a high clock. Transformer starts the
     * threads gradually, so they are looked up again every 500 ms. Closed when the job is done.
     */
    class Boost(context: Context) : AutoCloseable {
        private val manager: Any? = if (Build.VERSION.SDK_INT >= 31) runCatching { context.getSystemService(android.os.PerformanceHintManager::class.java) }.getOrNull() else null
        private var session: Any? = null
        private var tids = IntArray(0)
        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        private val tick = object : Runnable {
            override fun run() {
                if (Build.VERSION.SDK_INT < 31) return
                refresh()
                // reported above the target: "the job is not keeping up" – clock up
                runCatching { (session as? android.os.PerformanceHintManager.Session)?.reportActualWorkDuration(TARGET_NS * 2) }
                handler.postDelayed(this, 100)
            }
        }
        private var lastScan = 0L

        init { if (manager != null) handler.post(tick) }

        @androidx.annotation.RequiresApi(31)
        private fun refresh() {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastScan < 500) return
            lastScan = now
            val found = threads()
            if (found.isEmpty() || found.contentEquals(tids)) return
            tids = found
            runCatching {
                val s = session as? android.os.PerformanceHintManager.Session
                if (s != null && Build.VERSION.SDK_INT >= 34) s.setThreads(found)
                else { s?.close(); session = (manager as? android.os.PerformanceHintManager)?.createHintSession(found, TARGET_NS) }
            }
        }

        override fun close() {
            handler.removeCallbacks(tick)
            if (Build.VERSION.SDK_INT >= 31) runCatching { (session as? android.os.PerformanceHintManager.Session)?.close() }
            session = null
        }

        private companion object {
            const val TARGET_NS = 8_000_000L
            /** Thread name prefixes (Linux truncates them to 15 characters). */
            val PREFIXES = listOf("Effect:", "MediaCodec", "CodecLooper", "Transformer", "ExoPlayer:Load", "ExoPlayer:Play", "prores")

            fun threads(): IntArray = File("/proc/self/task").listFiles().orEmpty().mapNotNull { t ->
                val name = runCatching { File(t, "comm").readText().trim() }.getOrNull() ?: return@mapNotNull null
                if (PREFIXES.any { name.startsWith(it) }) t.name.toIntOrNull() else null
            }.sorted().toIntArray()
        }
    }

    /**
     * ADPF (Android 12+): tell the scheduler how long a job on its own thread may take, so the Snapdragon cores
     * clock up in time instead of after the job is already late.
     */
    class Hint(private val context: Context, private val targetMs: Long) {
        private var session: Any? = null
        private var tried = false

        fun <T> run(block: () -> T): T {
            if (Build.VERSION.SDK_INT < 31) return block()
            val t0 = System.nanoTime()
            try {
                return block()
            } finally {
                report(System.nanoTime() - t0)
            }
        }

        private fun report(ns: Long) {
            if (Build.VERSION.SDK_INT < 31) return
            if (!tried) {
                tried = true
                session = runCatching {
                    val m = context.getSystemService(android.os.PerformanceHintManager::class.java)
                    m?.createHintSession(intArrayOf(android.os.Process.myTid()), targetMs * 1_000_000L)
                }.getOrNull()
            }
            runCatching { (session as? android.os.PerformanceHintManager.Session)?.reportActualWorkDuration(ns) }
        }
    }
}
