package se.gendut.klipp.engine.mix

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.common.TrackGroup
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.amr.AmrExtractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.datasource.TransferListener
import java.nio.ByteOrder

/*
 * F68 step 6: the preview's continuous mix as a Media3 source. The composition's one audio item is
 * `klippmix://<token>/<version>`; the player's MediaSource factory ([MixSourceFactory]) makes this source for it and
 * the default one for everything else. The source reads the [MixFeeder] of that order ([MixPreview]): float stereo PCM
 * at the project's rate (quantised to 16 bits by the player at the same point as the export), timestamps from its
 * frames, never waiting – while the feeder's session opens a read gives nothing and the player buffers.
 *
 * Media3 merges each audio item with a silence of the item's length (the composition player); every position the
 * period takes and gives is clamped exactly as that silence clamps it, and its length is the item's, or the merge fails.
 */
@OptIn(UnstableApi::class)
internal class MixMediaSource(private val entry: MixPreview.Entry, private val durationUs: Long, private var item: MediaItem) : BaseMediaSource() {
    private val rate = entry.plan.format.sampleRate
    private val ch = entry.plan.format.channels
    private val format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW).setChannelCount(ch).setSampleRate(rate).setPcmEncoding(C.ENCODING_PCM_FLOAT).build()

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        refreshSourceInfo(SinglePeriodTimeline(durationUs, true, false, false, null, getMediaItem()))
    }

    override fun maybeThrowSourceInfoRefreshError() {}
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod = Period()
    override fun releasePeriod(mediaPeriod: MediaPeriod) { (mediaPeriod as Period).release() }
    override fun getMediaItem(): MediaItem = synchronized(this) { item }
    override fun canUpdateMediaItem(mediaItem: MediaItem) = true
    override fun updateMediaItem(mediaItem: MediaItem) { synchronized(this) { item = mediaItem } }
    override fun releaseSourceInternal() {}

    private fun clamp(us: Long) = Util.constrainValue(us, 0, durationUs)
    /** (test builds: what the source is asked and gives, for the device measurements) */
    private fun trace(s: String) { if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippMix", "${entry.token}/${entry.version} $s") }
    private fun frameOf(us: Long) = SampleClock.frameAt(us * (se.gendut.klipp.engine.TICKS_PER_SECOND / 1_000_000), rate).coerceAtMost(entry.plan.totalFrames)
    private fun usOf(frame: Long) = frame * 1_000_000 / rate

    private inner class Period : MediaPeriod {
        private val streams = ArrayList<Stream>()
        // (the period that attached last owns the order's feeder – a composition rebuilt for its picture takes it over,
        // its session and what it rendered with it; a period no longer owning it reads and seeks nothing. The feeder is
        // always the order's current one: one that failed is replaced, and a period owning the order again plays that)
        // (an order let go before its period came – the project left while the player still played it, a voice-over
        // stopped by the switch: its attach refused on the player's own thread, where nothing caught it, and the app
        // died. Such a period plays silence to its end and is replaced with the player)
        private val orphan = runCatching { entry.attach(this) }.isFailure
        private var released = false

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) { callback.onPrepared(this) }
        override fun maybeThrowPrepareError() {}
        override fun getTrackGroups() = TrackGroupArray(TrackGroup(format))

        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray, streams: Array<SampleStream?>,
            streamResetFlags: BooleanArray, positionUs: Long,
        ): Long {
            val p = clamp(positionUs)
            for (i in selections.indices) {
                if (streams[i] != null && (selections[i] == null || !mayRetainStreamFlags[i])) { this.streams.remove(streams[i]); streams[i] = null }
                if (streams[i] == null && selections[i] != null) {
                    val s = Stream().also { it.seekTo(p) }
                    this.streams += s; streams[i] = s; streamResetFlags[i] = true
                }
            }
            return p
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {}
        override fun readDiscontinuity(): Long = C.TIME_UNSET
        override fun seekToUs(positionUs: Long): Long { val p = clamp(positionUs); trace("period seekToUs $positionUs"); streams.forEach { it.seekTo(p) }; return p }
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long = clamp(positionUs)

        /** As far as the feeder has rendered past the read point (the end: everything). */
        override fun getBufferedPositionUs(): Long {
            if (orphan) return C.TIME_END_OF_SOURCE
            val s = streams.firstOrNull() ?: return C.TIME_END_OF_SOURCE
            val f = entry.ownedBy(this)?.second ?: return usOf(s.frame)
            // (a start's silence before the playhead is there already: the mix follows from the playhead)
            val end = maxOf(s.frame, s.silentUntil) + f.buffered
            return if (end >= entry.plan.totalFrames) C.TIME_END_OF_SOURCE else usOf(end)
        }
        override fun getNextLoadPositionUs(): Long = bufferedPositionUs
        override fun continueLoading(loadingInfo: LoadingInfo) = false
        /** Honestly loading while the feeder's session opens or fills its ring (Media3's stuck-buffering check reads this). */
        override fun isLoading(): Boolean = bufferedPositionUs != C.TIME_END_OF_SOURCE
        override fun reevaluateBuffer(positionUs: Long) {}

        fun release() { if (!released) { released = true; entry.detach(this) } }

        private inner class Stream : SampleStream {
            var frame = 0L
            private var sentFormat = false
            private val buf = FloatArray(1024 * ch)
            /** (test builds: see [StallTest]) */
            private var stalled = false
            private fun stall(): Boolean {
                if (se.gendut.klipp.BuildConfig.TEST_HOOKS && !stalled && StallTest.take(usOf(frame))) stalled = true
                return stalled && StallTest.mode != StallTest.OFF
            }
            /** Frames read from the feeder and not yet given (a peek keeps them). */
            private var held = 0
            private var readSince = false
            /**
             * Frames before this are given as silence, never read from the feeder (which starts at it): a start moved
             * back before the playhead – nothing before the playhead is heard, and nothing before it is rendered.
             */
            var silentUntil = -1L
                private set
            /** The ownership this stream last sought the feeder under (a period owning it again seeks it to its own frame). */
            private var synced = -1L

            fun seekTo(us: Long) {
                stalled = stalled && StallTest.mode == StallTest.KEEP
                frame = frameOf(us); held = 0; readSince = false
                val own = entry.ownedBy(this@Period)
                if (own == null) { silentUntil = -1; trace("seek $us µs → frame $frame (not owning the feeder)"); return }
                synced = own.first
                // (a start's seek: a new session, or the one the user started going on – at the playhead, silent until it if
                // the start was moved back before it; any other seek is the picture's)
                val start = entry.takeStart(us, frame)
                begin(own.second, start)
                trace("seek $us µs → frame $frame" + (start?.let { if (it.fresh) ", a new start" else ", a start going on" } ?: "") + if (silentUntil > frame) ", silent until frame $silentUntil" else "")
            }

            /**
             * The feeder sought for this stream's frame: as start [start] says. Null: the picture's seek – a start's
             * silence before the playhead holds on through it (the silence is the start's: nothing before the playhead is
             * heard, whatever the picture seeks).
             */
            private fun begin(f: MixFeeder, start: MixPreview.Start?) {
                silentUntil = when {
                    start != null -> start.silentUntil
                    frame < silentUntil -> silentUntil
                    else -> -1
                }
                f.seek(maxOf(frame, silentUntil), if (start == null) MixFeeder.Seek.PICTURE else if (start.fresh) MixFeeder.Seek.START else MixFeeder.Seek.ON)
            }

            /** The order's feeder if this period owns it (synced: sought to this stream's frame when it came back); null: not. */
            private fun owned(): MixFeeder? {
                val (own, f) = entry.ownedBy(this@Period) ?: return null
                if (own != synced) { synced = own; held = 0; f.seek(maxOf(frame, silentUntil)) }
                return f
            }

            override fun isReady(): Boolean {
                if (stall()) return false
                if (orphan) return true
                val f = owned() ?: return false
                return !f.isClosed && (frame < silentUntil || held > 0 || f.buffered > 0 || frame >= entry.plan.totalFrames || f.failed != null)
            }
            override fun maybeThrowError() { entry.ownedBy(this@Period)?.second?.failed?.let { throw java.io.IOException("the continuous mix failed", it) } }

            override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                if (!sentFormat || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
                    formatHolder.format = format; sentFormat = true
                    return C.RESULT_FORMAT_READ
                }
                if (stall()) return C.RESULT_NOTHING_READ
                if (frame >= entry.plan.totalFrames) { buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM); return C.RESULT_BUFFER_READ }
                if (orphan) {
                    // (an order let go: silence to its end)
                    val n = minOf(1024L, entry.plan.totalFrames - frame).toInt()
                    buffer.timeUs = usOf(frame)
                    buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
                    if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                        buffer.ensureSpaceForWrite(n * ch * 4)
                        val b = buffer.data!!.order(ByteOrder.nativeOrder())
                        for (i in 0 until n * ch) b.putFloat(0f)
                    }
                    if (readFlags and SampleStream.FLAG_PEEK == 0) frame += n
                    return C.RESULT_BUFFER_READ
                }
                // (a block kept by a peek is given only while its mix still plays: after the project is left or the
                // order replaced, nothing of it is heard)
                val feeder = owned()
                if (feeder == null || feeder.isClosed) { held = 0; return C.RESULT_NOTHING_READ }
                // (the start's seek wasn't made – the player stood there already: it starts here all the same)
                entry.startHere(frame)?.let { held = 0; begin(feeder, it) }
                if (frame < silentUntil) {
                    // (before the playhead the start was moved back to: silence, made here – the feeder starts at the playhead)
                    val n = minOf(1024L, silentUntil - frame).toInt()
                    buffer.timeUs = usOf(frame)
                    buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
                    if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                        buffer.ensureSpaceForWrite(n * ch * 4)
                        val b = buffer.data!!.order(ByteOrder.nativeOrder())
                        for (i in 0 until n * ch) b.putFloat(0f)
                    }
                    if (readFlags and SampleStream.FLAG_PEEK == 0) frame += n
                    return C.RESULT_BUFFER_READ
                }
                if (held == 0) {
                    val n = feeder.read(frame, 1024, buf)
                    if (n <= 0) return C.RESULT_NOTHING_READ
                    if (!readSince) { readSince = true; trace("first read at frame $frame") }
                    held = n
                }
                buffer.timeUs = usOf(frame)
                buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
                if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                    buffer.ensureSpaceForWrite(held * ch * 4)
                    val b = buffer.data!!.order(ByteOrder.nativeOrder())
                    for (i in 0 until held * ch) b.putFloat(buf[i])
                }
                if (readFlags and SampleStream.FLAG_PEEK == 0) { frame += held; held = 0 }
                return C.RESULT_BUFFER_READ
            }

            override fun skipData(positionUs: Long): Int { val before = frame; seekTo(clamp(positionUs)); return ((frame - before) / 1024).toInt().coerceAtLeast(0) }
        }
    }
}

/**
 * The preview player's MediaSource factory: the continuous mix for a `klippmix://` item, Media3 with Klipp's fast
 * video preroll for everything else. Export uses a separate factory.
 */
@OptIn(UnstableApi::class)
internal class MixSourceFactory(context: Context) : MediaSource.Factory {
    private val default = DefaultMediaSourceFactory(
        context,
        DefaultExtractorsFactory()
            .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
            .setAmrExtractorFlags(AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING),
    ).setKlippPreview().setEnableClippingInMediaPeriod(true)

    override fun setDrmSessionManagerProvider(p: DrmSessionManagerProvider): MediaSource.Factory = apply { default.setDrmSessionManagerProvider(p) }
    override fun setLoadErrorHandlingPolicy(p: LoadErrorHandlingPolicy): MediaSource.Factory = apply { default.setLoadErrorHandlingPolicy(p) }
    override fun getSupportedTypes(): IntArray = default.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val uri = mediaItem.localConfiguration?.uri
        if (uri?.scheme == MixPreview.SCHEME) {
            val entry = MixPreview.entryOf(uri) ?: throw IllegalStateException("no continuous mix for $uri")
            return MixMediaSource(entry, entry.durationUs, mediaItem)
        }
        return default.createMediaSource(mediaItem)
    }
}

/**
 * The preview's continuous mixes: per order – a project's load (token: its id and load) and plan version – the plan,
 * its live controls and the feeder the player's period reads. A feeder lives while a period of its order is attached;
 * when the order is replaced (a saved edit, another project) or the project left, its feeder is closed and a read hears
 * nothing more. Everything runs from the player's thread, except [prepared]/[leave], which may come from the main thread.
 */
internal object MixPreview {
    const val SCHEME = "klippmix"
    /**
     * The feeder's ring ahead of the read point: a quarter of a second. Media3 holds about 1.8 s of the mix ahead itself
     * (measured on the phone: a slider's change is heard ~1.8 s on in the old path); a ring of a whole second on top made
     * a drag heard ~2.9 s on.
     */
    const val AHEAD_PER_SECOND = 4

    /** What a feeder keeps behind its read point (seconds): a picture's rebuild seeks back to the playhead, ~2 s behind. */
    const val TRAIL_SECONDS = 4

    /** How long a feeder no period holds is kept (a rebuilt composition takes it over); then it is closed. */
    @Volatile internal var parkMs = 5000L
    private val parker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "klipp-mix-park").apply { isDaemon = true } }

    /** How a feeder's state is told to its listener ([Entry.onFailure]): at once; a test holds events back to order them. */
    @Volatile internal var deliver: (() -> Unit) -> Unit = { it() }

    /** (tests) the core's block for the feeders made from now on (a test at 1 kHz takes small blocks to hear changes soon). */
    @Volatile internal var blockFrames = 1024

    /**
     * One order of project load [token]: its structure [gen] (the address the player plays) and its current plan. A saved
     * value that changes no structure ([swap]) moves the order to a new plan in place – no new address, no rebuild of the
     * player: the playing session keeps the value it has (the live controls'), sessions opened after it the new plan's.
     */
    class Entry(val token: String, val gen: Long, plan: MixPlan, val bus: LiveBus?) {
        private var feeder: MixFeeder? = null
        /** The periods attached, in order: the last one owns the feeder. */
        private val holders = ArrayList<Any>()
        /** Rises at every change of owner (a stream syncs to the feeder when it owns it again). */
        private var ownership = 0L
        private var parked: java.util.concurrent.ScheduledFuture<*>? = null
        private var closed = false
        @Volatile var plan: MixPlan = plan; private set
        val version: Long get() = plan.version
        val durationUs: Long get() = plan.totalFrames * 1_000_000 / plan.format.sampleRate
        val uri: Uri get() = Uri.parse("$SCHEME://${Uri.encode(token)}/$gen")

        /**
         * Period [by] attaches (a composition built with this order): it owns the feeder from now – the one there is, with
         * its session and what it rendered (a parked one too), or a new one.
         */
        fun attach(by: Any): MixFeeder {
            var renewed: Long? = null
            val f = synchronized(this) {
                check(!closed) { "the continuous mix $token/$gen was replaced" }
                parked?.cancel(false); parked = null
                // (a feeder that failed is never handed on: a rebuilt composition tries afresh – and says so, below)
                feeder?.takeIf { it.failed != null }?.let { it.close(); feeder = null }
                holders.remove(by); holders += by; ownership++
                feeder ?: MixFeeder(
                    plan, bus, aheadFrames = plan.format.sampleRate / AHEAD_PER_SECOND, block = blockFrames, current = ::currentPlan,
                    trailFrames = plan.format.sampleRate * TRAIL_SECONDS, onFailed = ::failedFeeder,
                    meter = TrackMeter(se.gendut.klipp.engine.Meters::report),
                ).also { feeder = it; feederGen++; renewed = feederGen }
            }
            // (said outside this order's lock: the listener takes the preview's, which publishes plans holding its own
            // first and then this one's – never the other way round)
            renewed?.let { g -> deliver { onFailure?.invoke(g, null) } }
            return f
        }

        /** [by] owns the order: its ownership and the order's current feeder; null: it doesn't. */
        @Synchronized fun ownedBy(by: Any): Pair<Long, MixFeeder>? {
            if (closed || holders.lastOrNull() !== by) return null
            return ownership to (feeder ?: return null)
        }

        /**
         * What the order's sound is doing, for the screen (C1): (the feeder's generation, a failure of that feeder while it
         * plays – a decoder or an effect throwing – or null: a fresh feeder). Never called under this order's lock. The
         * listener applies an event only if its generation is still [currentFeederGen] when it applies it: a failure of a
         * feeder replaced meanwhile says nothing.
         */
        @Volatile var onFailure: ((Long, Throwable?) -> Unit)? = null
        /** Rises with every feeder this order makes. */
        private var feederGen = 0L
        /** The generation of the order's feeder now (0: none yet). */
        @Synchronized fun currentFeederGen(): Long = if (closed) -1 else feederGen
        private fun failedFeeder(f: MixFeeder, e: Throwable) {
            val g = synchronized(this) { if (!closed && feeder === f) feederGen else null } ?: return
            deliver { onFailure?.invoke(g, e) }
        }

        /**
         * Period [by] is released. If it owned the feeder the period before it owns it again; the last one gone, the
         * feeder is parked – kept [parkMs] for a composition rebuilt meanwhile, then closed (its decoders and chains).
         */
        @Synchronized fun detach(by: Any) {
            if (holders.lastOrNull() === by) ownership++
            holders.remove(by)
            if (holders.isNotEmpty() || closed) return
            val f = feeder ?: return
            if (f.failed != null) { f.close(); feeder = null; return }
            parked = parker.schedule({ closeParked(f) }, parkMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        @Synchronized private fun closeParked(f: MixFeeder) {
            if (holders.isEmpty() && feeder === f) { f.close(); feeder = null }
        }

        /** (tests) the feeder now, if any. */
        internal val feederNow: MixFeeder? @Synchronized get() = feeder

        /** The plan a session is opened from now. */
        @Synchronized fun currentPlan(): MixPlan = plan

        /**
         * A new plan of the same structure (a saved value): [commit] moves the live controls to it in the same step, so a
         * session is never opened from one plan with the other's overrides.
         */
        @Synchronized fun swap(next: MixPlan, commit: () -> Unit) {
            require(next.totalFrames == plan.totalFrames && next.format == plan.format) { "a swap keeps the structure" }
            commit()
            plan = next
            if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippMix", "$token/$gen swaps to plan ${next.version} in place")
        }

        val isClosed: Boolean @Synchronized get() = closed

        /** Nothing ready where the player reads ([MixFeeder.waiting]). */
        val waiting: Boolean @Synchronized get() = feeder?.waiting == true

        @Synchronized fun close() {
            closed = true; parked?.cancel(false); parked = null; feeder?.close(); feeder = null; holders.clear()
        }

        /** The start registered ([start]): its seeks (µs, in order) not yet taken, and what it is. */
        private var startSeeks = ArrayDeque<Long>()
        private var pending: Start? = null

        /**
         * A start of playback made with the player's seeks to [seeksUs] (in order – the millisecond on, if any, and the
         * target), as [start] says: [Start.fresh] – the user's new start, a new session at the playhead with no history
         * (a new place, the end, a sound changed while paused); otherwise a start going on – a pause and play on – with
         * the session the user started, where it holds the frame. [Start.silentUntil] (≥ 0): the start was moved back
         * before the playhead ([CutSeek.startSec], the picture's or a rendered piece's edge) – silence up to that frame,
         * the mix from it. Those very seeks take it, however late they come – also when only a later one of them arrives
         * (the audio sequence's own player drops a seek to the millisecond it already stands at, and its position is its
         * own: the millisecond on can be dropped and the target come alone). The picture's seeks between them (a paused
         * pick still on its way) pass by; the next start replaces it, and the last of its seeks taken ends it.
         */
        @Synchronized fun start(seeksUs: List<Long>, start: Start) {
            startSeeks = ArrayDeque(seeksUs.map { clampUs(it) })
            pending = if (startSeeks.isEmpty()) null else start
        }

        /** The start for a seek to [us] (frame [frame]): the registered one if it is its next seek; else none, and it ends. */
        @Synchronized internal fun takeStart(us: Long, frame: Long): Start? {
            val s = pending ?: return null
            val at = startSeeks.indexOf(us)
            if (at < 0) return null
            // (earlier ones of them that never came – dropped by the player – are passed over)
            repeat(at + 1) { startSeeks.removeFirst() }
            if (startSeeks.isEmpty()) pending = null
            // (a silence that ends where it starts is none)
            return if (s.silentUntil >= 0 && frame >= s.silentUntil) s.copy(silentUntil = -1) else s
        }

        /**
         * The start's target seek wasn't made because the player stood at it already (the player drops a seek to where it
         * stands): a stream exactly at that target takes the start when it reads.
         */
        @Synchronized internal fun startHere(frame: Long): Start? {
            val s = pending ?: return null
            if (startSeeks.isEmpty()) return null
            // (the start's target: the last of its seeks – none of them came)
            val target = SampleClock.frameAt(startSeeks.last() * (se.gendut.klipp.engine.TICKS_PER_SECOND / 1_000_000), plan.format.sampleRate)
            if (frame != target) return null
            pending = null; startSeeks.clear()
            return if (s.silentUntil >= 0 && frame >= s.silentUntil) s.copy(silentUntil = -1) else s
        }

        private fun clampUs(us: Long) = us.coerceIn(0, durationUs)
    }

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    /**
     * A start of playback ([Entry.start]): [fresh] – a new session at the playhead, with no history; [silentUntil] (≥ 0) –
     * silence up to that timeline frame, the playhead, from a start moved back before it.
     */
    data class Start(val fresh: Boolean, val silentUntil: Long = -1)

    /** A ready order for [token]: replaces the older one of that token (its feeder closed). */
    fun prepared(token: String, gen: Long, plan: MixPlan, bus: LiveBus?): Entry {
        val e = Entry(token, gen, plan, bus)
        entries.put(token, e)?.close()
        return e
    }

    fun entryOf(uri: Uri): Entry? {
        val token = Uri.decode(uri.host ?: return null)
        val gen = uri.lastPathSegment?.toLongOrNull() ?: return null
        return entries[token]?.takeIf { it.gen == gen }
    }

    /** The project's load [token] is left (another project, closed, released): its mix stops at once. */
    fun leave(token: String) { entries.remove(token)?.close() }

    /** Every mix stops (the player released). */
    fun leaveAll() { entries.keys.toList().forEach(::leave) }

    /** Some mix has nothing ready where its player reads (the stall watch waits: a seek on would start it over). */
    val anyWaiting: Boolean get() = entries.values.any { it.waiting }

}

/**
 * Test builds: the preview's sound stops coming at a place, so the player buffers without loading – the stall the watch
 * is for. SEEK: until the next seek; KEEP: until the player is built anew; [times] players or seeks in a row.
 */
internal object StallTest {
    const val OFF = 0
    const val SEEK = 1
    const val KEEP = 2
    @Volatile var mode = OFF
    @Volatile var atUs = 0L
    @Volatile var times = 0

    @Synchronized fun take(us: Long): Boolean {
        if (times <= 0 || us < atUs) return false
        times--
        se.gendut.klipp.CrashReport.note("stall test: held at ${us / 1000} ms (mode $mode, $times left)")
        return true
    }
}
