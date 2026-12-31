package se.gendut.klipp

import android.content.Context
import android.content.ContextWrapper
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.inspector.MediaExtractorCompat
import androidx.media3.transformer.AssetLoader
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ImageAssetLoader
import androidx.media3.transformer.SampleConsumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.util.DataSource
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.SourceSizes
import se.gendut.klipp.engine.VideoHdr
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the phone answers in these tests: its heat, its scheduler, its threads and the tracks of its files. */
object K90EnginePhone {
    @Volatile var heat: () -> Float = { 0f }
    val heatAsked = AtomicInteger()

    val sessions = CopyOnWriteArrayList<K90EngineSessionShadow>()
    @Volatile var noSessions = false
    @Volatile var threads = IntArray(0)

    /** The tracks of the files that can be read, by address. */
    val files = ConcurrentHashMap<String, List<MediaFormat>>()
    val reads = CopyOnWriteArrayList<String>()
    val released = AtomicInteger()
    @Volatile var onRead: () -> Unit = {}

    fun reset() {
        heat = { 0f }; heatAsked.set(0)
        sessions.clear(); noSessions = false; threads = IntArray(0)
        files.clear(); reads.clear(); released.set(0); onRead = {}
    }
}

@Implements(PowerManager::class)
class K90EnginePowerShadow {
    @Implementation fun getThermalHeadroom(forecastSeconds: Int): Float { K90EnginePhone.heatAsked.incrementAndGet(); return K90EnginePhone.heat() }
}

@Implements(PerformanceHintManager::class)
class K90EngineHintShadow {
    @Implementation fun createHintSession(tids: IntArray, targetNs: Long): PerformanceHintManager.Session? {
        if (K90EnginePhone.noSessions) return null
        return Shadow.newInstanceOf(PerformanceHintManager.Session::class.java).also {
            K90EnginePhone.sessions += Shadow.extract<K90EngineSessionShadow>(it).apply { of = tids.toList(); target = targetNs }
        }
    }
}

@Implements(PerformanceHintManager.Session::class)
class K90EngineSessionShadow {
    var of = emptyList<Int>()
    var target = 0L
    var closed = false
    val reports = ArrayList<Long>()
    @Implementation fun reportActualWorkDuration(ns: Long) { reports += ns }
    @Implementation fun setThreads(tids: IntArray) { of = tids.toList() }
    @Implementation fun close() { closed = true }
}

/** The process's encoding threads: read from Linux's /proc, which the machine running the tests may not have. */
@Implements(className = "se.gendut.klipp.engine.Perf\$Boost\$Companion", isInAndroidSdk = false)
class K90EngineThreadsShadow {
    @Implementation fun threads(): IntArray = K90EnginePhone.threads
}

@Implements(value = MediaExtractorCompat::class, isInAndroidSdk = false)
class K90EngineExtractorShadow {
    private var tracks = emptyList<MediaFormat>()
    @Implementation fun setDataSource(uri: Uri, offset: Long) {
        K90EnginePhone.reads += uri.toString()
        K90EnginePhone.onRead()
        tracks = K90EnginePhone.files[uri.toString()] ?: throw IOException("can't be read: $uri")
    }
    @Implementation fun getTrackCount(): Int = tracks.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = tracks[index]
    @Implementation fun release() { K90EnginePhone.released.incrementAndGet() }
}

/** Buffering, HDR and codec probing, heat and the scheduler's hints, against a phone the tests decide over. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90EnginePowerShadow::class, K90EngineHintShadow::class, K90EngineSessionShadow::class,
    K90EngineThreadsShadow::class, K90EngineExtractorShadow::class])
class K90EnginePerfTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val phone = K90EnginePhone
    private val main get() = shadowOf(Looper.getMainLooper())

    private fun forgetHeat() {
        ReflectionHelpers.setStaticField(Perf::class.java, "headroomAt", 0L)
        ReflectionHelpers.setStaticField(Perf::class.java, "headroom", null)
    }

    @Before fun setUp() {
        phone.reset(); forgetHeat()
        ShadowMediaCodecList.reset(); SourceIds.resetForTest(); SourceSizes.clear(); Perf.asks.clear()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
    }

    @After fun tearDown() {
        phone.reset(); forgetHeat()
        ShadowMediaCodecList.reset(); SourceIds.resetForTest(); SourceSizes.clear(); Perf.asks.clear()
    }

    private fun onSdk(v: Int, block: () -> Unit) {
        val own = Build.VERSION.SDK_INT
        try { ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", v); block() }
        finally { ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", own) }
    }

    // ---------------------------------------------------------------- buffering

    private val timeline = SinglePeriodTimeline(60_000_000L, true, false, false, null, MediaItem.fromUri("file:///film.mp4"))

    private fun at(id: PlayerId, bufferedMs: Long) = LoadControl.Parameters(id, timeline, MediaPeriodId(timeline.getUidOfPeriod(0)), 0L,
        bufferedMs * 1000, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET)

    private fun LoadControl.reads(id: PlayerId, mime: String) {
        val g = TrackGroup(Format.Builder().setSampleMimeType(mime).build())
        onTracksSelected(at(id, 0), TrackGroupArray(g), arrayOf<ExoTrackSelection?>(null, FixedTrackSelection(g, 0)))
    }

    /** Filled up to the maximum, then played down to 0.6 s: Media3's own rule waits there. */
    private fun LoadControl.goesOnAtHalfASecond(id: PlayerId): Boolean {
        assertFalse("eight seconds are enough", shouldContinueLoading(at(id, 8_000)))
        return shouldContinueLoading(at(id, 600))
    }

    @Test fun onlyPlayersWithAPictureReadAheadOfMedia3() {
        System.gc()
        val control = Perf.editingLoadControl()
        val picture = PlayerId("picture"); val sound = PlayerId("sound"); val still = PlayerId("still")
        for (id in listOf(picture, sound, still)) control.onPrepared(id)
        assertTrue("under the minimum everyone reads", control.shouldContinueLoading(at(sound, 100)))
        assertTrue("before its tracks are known a player counts as a picture's", control.goesOnAtHalfASecond(sound))
        control.reads(picture, "video/hevc"); control.reads(sound, "audio/mp4a-latm"); control.reads(still, "image/png")
        assertTrue(control.goesOnAtHalfASecond(picture))
        assertTrue(control.goesOnAtHalfASecond(still))
        assertFalse(control.goesOnAtHalfASecond(sound))
        // stopped or released, what it read is forgotten
        control.onStopped(sound); control.onPrepared(sound)
        assertTrue(control.goesOnAtHalfASecond(sound))
        control.reads(sound, "audio/mp4a-latm")
        control.onReleased(sound); control.onPrepared(sound)
        assertTrue(control.goesOnAtHalfASecond(sound))
    }

    @Test fun oldAnswersAreClearedOutWhenManyPlayersHaveAsked() {
        val now = SystemClock.uptimeMillis()
        repeat(17) { Perf.asks["1/old$it"] = Perf.Ask(now - 6_000, 0, 0, true, false) }
        Perf.asks["1/recent"] = Perf.Ask(now - 4_000, 0, 0, true, false)
        val control = Perf.editingLoadControl(); val id = PlayerId("p")
        control.onPrepared(id)
        control.shouldContinueLoading(at(id, 100))
        assertEquals("the recent one and this player's own", 2, Perf.asks.size)
        assertTrue(Perf.asks.containsKey("1/recent"))
        assertEquals(100_000L, Perf.asks.entries.single { it.key != "1/recent" }.value.bufferedUs)
    }

    @Test fun theStallLineNamesTheSixNewestAnswers() {
        val now = SystemClock.uptimeMillis(); val mb = 1 shl 20
        Perf.asks["9/snd2"] = Perf.Ask(now - 300, 600_000, 0, false, false)
        Perf.asks["9/pic1"] = Perf.Ask(now - 100, 250_000, 4 * mb, true, false, 3 * mb, 5L * mb, 6L * mb)
        Perf.asks["9/pic3"] = Perf.Ask(now - 200, 700_000, 0, false, true)
        assertEquals("pic1 100 ms ago buf 250 ms own 3/all 4 MB heap 5/6 load | pic3 200 ms ago buf 700 ms own 0/all 0 MB heap 0/0 ahead" +
            " | snd2 300 ms ago buf 600 ms own 0/all 0 MB heap 0/0 no", Perf.asksLine())
        repeat(5) { Perf.asks["9/late$it"] = Perf.Ask(now - 400 - it, 0, 0, false, false) }
        val line = Perf.asksLine()
        assertEquals(6, line.split(" | ").size)
        assertTrue("late2" in line && "late3" !in line)
    }

    @Test fun picturesWithALengthGetTheImageLoaderAndEverythingElseThePlayers() {
        val listener = object : AssetLoader.Listener {
            override fun onDurationUs(durationUs: Long) {}
            override fun onTrackCount(trackCount: Int) {}
            override fun onTrackAdded(inputFormat: Format, supportedOutputTypes: Int) = false
            override fun onOutputFormat(format: Format): SampleConsumer? = null
            override fun onError(exportException: ExportException) { throw exportException }
        }
        val factory = Perf.assetLoaderFactory(ctx)
        fun loader(m: MediaItem): Class<*> {
            val l = factory.createAssetLoader(EditedMediaItem.Builder(m).setFrameRate(25).build(), Looper.getMainLooper(), listener,
                AssetLoader.CompositionSettings(Composition.HDR_MODE_KEEP_HDR, false))
            return l.javaClass.also { l.release() }
        }
        val png = MediaItem.Builder().setUri("file:///a.png").setMimeType("image/png")
        assertEquals(ExoPlayerAssetLoader::class.java, loader(png.build()))
        assertEquals(ImageAssetLoader::class.java, loader(png.setImageDurationMs(2_000).build()))
        assertEquals(ExoPlayerAssetLoader::class.java, loader(MediaItem.fromUri("file:///a.mp4")))
    }

    // ---------------------------------------------------------------- HDR

    private fun video(transfer: Int? = null) = MediaFormat.createVideoFormat("video/hevc", 1920, 1080).apply { transfer?.let { setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) } }
    private val sound get() = MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2)
    private fun file(name: String, vararg tracks: MediaFormat): Uri = Uri.parse("content://k90/$name").also { phone.files[it.toString()] = tracks.toList() }

    @Test fun theFilesOwnTransferDecidesAndIsReadOnce() {
        val hlg = file("hlg", sound, video(MediaFormat.COLOR_TRANSFER_HLG))
        val pq = file("pq", video(MediaFormat.COLOR_TRANSFER_ST2084))
        assertEquals(VideoHdr.Kind.HLG, Perf.hdrKind(ctx, hlg))
        assertEquals(VideoHdr.Kind.PQ, Perf.hdrKind(ctx, pq))
        assertEquals(VideoHdr.Kind.PQ, Perf.cachedHdrKind(pq))
        for (sdr in listOf(file("sdr", video(MediaFormat.COLOR_TRANSFER_SDR_VIDEO)), file("unsaid", video()), file("picture", MediaFormat().apply { setString(MediaFormat.KEY_MIME, "image/heic") }))) {
            assertEquals("$sdr", false, Perf.isHdr(ctx, sdr))
            assertNull(Perf.hdrKind(ctx, sdr))
        }
        assertEquals("each file once", 5, phone.reads.size)
        // no picture at all is no answer, and is asked again
        val only = file("sound", sound, MediaFormat())
        repeat(2) { assertNull(Perf.isHdr(ctx, only)); assertNull(Perf.cachedHdr(only)) }
        assertEquals(7, phone.reads.size)
        assertEquals("every reader closed", 7, phone.released.get())
    }

    @Test fun aFileReplacedWhileItIsReadIsReadAgain() {
        val u = file("replaced", video(MediaFormat.COLOR_TRANSFER_HLG))
        SourceIds.cheapForTest = { 1L to 1L }
        SourceIds.checkCheap(ctx, u)
        phone.onRead = { phone.onRead = {}; SourceIds.cheapForTest = { 2L to 2L }; SourceIds.checkCheap(ctx, u) }
        assertEquals(true, Perf.isHdr(ctx, u))
        assertNull("not kept as the new content's answer", Perf.cachedHdr(u))
        phone.files[u.toString()] = listOf(video())
        assertEquals(false, Perf.isHdr(ctx, u))
        assertEquals(false, Perf.cachedHdr(u))
    }

    @Test fun prefetchTellsOfAnswersAndLeavesFilesBeingReadAlone() = runBlocking {
        val hdr = file("pre-hdr", video(MediaFormat.COLOR_TRANSFER_HLG)); val sdr = file("pre-sdr", video()); val gone = Uri.parse("content://k90/gone")
        val found = Perf.hdrRevision; val answers = Perf.hdrAnswers
        Perf.prefetchHdr(ctx, listOf(gone))
        assertEquals("unknown is no answer", answers, Perf.hdrAnswers)
        Perf.prefetchHdr(ctx, listOf(sdr))
        assertEquals("SDR rebuilds no playback", listOf(found, answers + 1), listOf(Perf.hdrRevision, Perf.hdrAnswers))
        val reached = CountDownLatch(1); val open = CountDownLatch(1)
        phone.onRead = { reached.countDown(); check(open.await(20, TimeUnit.SECONDS)) }
        phone.reads.clear()
        val first = launch(Dispatchers.Default) { Perf.prefetchHdr(ctx, listOf(hdr, sdr)) }
        try {
            assertTrue(reached.await(20, TimeUnit.SECONDS))
            Perf.prefetchHdr(ctx, listOf(hdr))
            assertEquals("only the first one reads it", listOf(hdr.toString()), phone.reads.toList())
        } finally { open.countDown() }
        first.join()
        assertEquals(listOf(found + 1, answers + 2), listOf(Perf.hdrRevision, Perf.hdrAnswers))
        assertEquals(true, Perf.cachedHdr(hdr))
    }

    @Test fun hdrIsConvertedInTheDecoderOnlyWhereItCan() {
        assertEquals(Composition.HDR_MODE_KEEP_HDR, Perf.hdrMode(false, true))
        assertEquals(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC, Perf.hdrMode(true, false))
        assertEquals(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, Perf.hdrMode(true, true))
        onSdk(32) { assertEquals(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, Perf.hdrMode(true, false)) }
        assertEquals(listOf(false, false, true, true), listOf(null, MediaFormat.COLOR_TRANSFER_SDR_VIDEO, MediaFormat.COLOR_TRANSFER_HLG, MediaFormat.COLOR_TRANSFER_ST2084).map { Perf.hdrFormat(video(it)) })
    }

    // ---------------------------------------------------------------- codecs

    private fun decoder(name: String, hardware: Boolean) {
        val level = MediaCodecInfo.CodecProfileLevel().apply { profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh; level = MediaCodecInfo.CodecProfileLevel.AVCLevel31 }
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(MediaFormat.createVideoFormat("video/avc", 1280, 720))
            .setProfileLevels(arrayOf(level)).setColorFormats(intArrayOf(K75MediaPlatform.YUV8)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsHardwareAccelerated(hardware).setCapabilities(caps).build())
    }

    @Test fun aHardwareDecoderIsPreferredAndMustManageTheSize() {
        K75MediaPlatform.addHevc("k90.encoder"); decoder("k90.soft", false)
        assertFalse(Perf.hardwareDecoder("video/avc", 1280, 720))
        assertEquals("k90.soft (software)", Perf.decoderName("video/avc", 1280, 720))
        assertEquals("an encoder decodes nothing", "no decoder for video/hevc", Perf.decoderName("video/hevc", 0, 0))
        assertFalse(Perf.hardwareDecoder("video/hevc", 0, 0))
        ShadowMediaCodecList.reset(); decoder("k90.soft", false); decoder("k90.hard", true)
        assertEquals("k90.hard (hardware)", Perf.decoderName("video/avc", 1280, 720))
        assertTrue(Perf.hardwareDecoder("video/avc", 1280, 720))
        assertFalse("level 3.1 ends far below 4K", Perf.hardwareDecoder("video/avc", 3840, 2160))
        assertTrue("size not known", Perf.hardwareDecoder("video/avc", 3840, 0))
        onSdk(28) {
            assertEquals("k90.soft", Perf.decoderName("video/avc", 1280, 720))
            assertTrue("nothing tells before Android 10", Perf.hardwareDecoder("video/hevc", 0, 0))
        }
    }

    private fun film(name: String, vararg tracks: MediaFormat): Uri {
        val u = Uri.fromFile(File(ctx.cacheDir, "k90-$name").apply { writeBytes(ByteArray(1000)) })
        for (t in tracks) ShadowMediaExtractor.addTrack(DataSource.toDataSource(ctx, u), t, ByteArray(0))
        return u
    }
    private fun track(vararg ints: Pair<String, Int>, us: Long? = null) = MediaFormat().apply {
        setString(MediaFormat.KEY_MIME, "video/avc")
        for ((k, v) in ints) setInteger(k, v)
        us?.let { setLong(MediaFormat.KEY_DURATION, it) }
    }

    @Test fun aBitrateTheFileDoesNotSayIsWorkedOutFromItsSize() {
        val none = "no decoder for video/avc"
        val bare = film("bare.mp4", sound, track(us = 2_000_000))
        val c = Perf.codec(ctx, bare)
        assertEquals("1000 bytes in 2 s", Perf.Codec("video/avc", 4_000, false, none), c)
        assertSame("probed once", c, Perf.codec(ctx, bare))
        assertSame(c, Perf.cachedCodec(bare))
        assertNull("no size to go by", SourceSizes.short(bare))
        assertEquals(8_000L, Perf.codec(ctx, film("zero.mp4", track(MediaFormat.KEY_BIT_RATE to 0, us = 1_000_000)))!!.bitrate)
        assertNull("neither rate nor length", Perf.codec(ctx, film("nothing.mp4", track()))!!.bitrate)
        val said = film("said.mp4", track(MediaFormat.KEY_BIT_RATE to 5_000_000, MediaFormat.KEY_WIDTH to 1920, MediaFormat.KEY_HEIGHT to 1080, us = 1_000_000))
        assertEquals(Perf.Codec("video/avc", 5_000_000, false, none, 1920, 1080), Perf.codec(ctx, said))
        assertEquals("the film's reference size", 1080, SourceSizes.short(said))
        val song = film("song.m4a", sound)
        assertNull(Perf.codec(ctx, song))
        assertNull(Perf.cachedCodec(song))
    }

    @Test fun intraCodecsAndUnknownBitratesAreWeighedByWhatIsKnown() {
        for (mime in listOf("video/ProRes", "video/x-dnxhd")) assertTrue(mime, Perf.heavy(Perf.Codec(mime, null, true)))
        assertFalse(Perf.heavy(Perf.Codec("video/hevc", null, true)))
        assertTrue(Perf.heavy(Perf.Codec("video/hevc", Perf.HEAVY_BITRATE, true)))
        assertFalse(Perf.heavy(Perf.Codec("video/hevc", Perf.HEAVY_BITRATE - 1, true)))
    }

    // ---------------------------------------------------------------- heat

    @Test fun aHotPhoneGetsASmallerPreviewAndIsAskedEveryFiveSeconds() {
        phone.heat = { 0.95f }
        assertEquals(1280, Perf.previewWidth(ctx))
        phone.heat = { 0.2f }
        ShadowSystemClock.advanceBy(Duration.ofMillis(4_999))
        assertEquals("the last answer still holds", 1280, Perf.previewWidth(ctx))
        assertEquals(1, phone.heatAsked.get())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertEquals(1920, Perf.previewWidth(ctx))
        // no answer (NaN), a refusal or no such service: what was last known
        phone.heat = { Float.NaN }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertEquals(0.2f, Perf.thermalHeadroom(ctx)!!, 0f)
        phone.heat = { throw SecurityException("no") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertEquals(0.2f, Perf.thermalHeadroom(ctx)!!, 0f)
        assertEquals(4, phone.heatAsked.get())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertEquals(0.2f, Perf.thermalHeadroom(without(Context.POWER_SERVICE))!!, 0f)
        onSdk(29) { assertNull(Perf.thermalHeadroom(ctx)); assertEquals(1920, Perf.previewWidth(ctx)) }
    }

    private fun without(service: String) = object : ContextWrapper(ctx) {
        override fun getSystemService(name: String): Any? = if (name == service) null else super.getSystemService(name)
    }

    @Test fun theAppsOwnPreviewWidthAndTheReport() {
        val app = ReflectionHelpers.getStaticField<Context?>(Perf::class.java, "app")
        val soc = listOf("SOC_MANUFACTURER", "SOC_MODEL", "HARDWARE").associateWith { ReflectionHelpers.getStaticField<String>(Build::class.java, it) }
        try {
            phone.heat = { 0.9f }
            ReflectionHelpers.setStaticField(Perf::class.java, "app", null)
            assertEquals("before the app has started", 1920, Perf.previewWidth())
            Perf.init(ctx)
            assertEquals(1280, Perf.previewWidth())
            ReflectionHelpers.setStaticField(Build::class.java, "SOC_MANUFACTURER", "QTI")
            ReflectionHelpers.setStaticField(Build::class.java, "SOC_MODEL", "SM8850")
            ReflectionHelpers.setStaticField(Build::class.java, "HARDWARE", "qcom")
            assertTrue(Perf.describe(ctx).startsWith("soc: QTI SM8850\nthermal: 90 % of the limit\ngpu grade: no"))
            forgetHeat()
            onSdk(30) { assertTrue(Perf.describe(without(Context.POWER_SERVICE)).startsWith("soc: qcom\ngpu grade: no")) }
        } finally {
            for ((k, v) in soc) ReflectionHelpers.setStaticField(Build::class.java, k, v)
            ReflectionHelpers.setStaticField(Perf::class.java, "app", app)
        }
    }

    // ---------------------------------------------------------------- the scheduler's hints

    private fun scheduler(there: Boolean = true) = object : ContextWrapper(ctx) {
        private val manager = if (there) Shadow.newInstanceOf(PerformanceHintManager::class.java) else null
        override fun getSystemServiceName(c: Class<*>): String? = if (c == PerformanceHintManager::class.java) HINTS else super.getSystemServiceName(c)
        override fun getSystemService(name: String): Any? = if (name == HINTS) manager else super.getSystemService(name)
    }

    @Test fun aBoostFollowsTheJobsThreadsInOneSessionUntilItIsClosed() {
        phone.threads = intArrayOf(11, 12)
        val boost = Perf.Boost(scheduler())
        main.idle()
        val s = phone.sessions.single()
        assertEquals(listOf(11, 12) to 8_000_000L, s.of to s.target)
        assertEquals("slower than the target: clock up", listOf(16_000_000L), s.reports)
        phone.threads = intArrayOf(11, 12, 13)
        main.idleFor(Duration.ofMillis(400))
        assertEquals("looked up again only every half second", listOf(11, 12), s.of)
        assertEquals(5, s.reports.size)
        main.idleFor(Duration.ofMillis(100))
        assertEquals(listOf(11, 12, 13), s.of)
        phone.threads = IntArray(0)
        main.idleFor(Duration.ofMillis(500))
        assertEquals("between two threads the session stays", listOf(11, 12, 13), s.of)
        assertFalse(s.closed)
        boost.close()
        val said = s.reports.size
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(s.closed)
        assertEquals("nothing after it was closed", said, s.reports.size)
        assertEquals(1, phone.sessions.size)
    }

    @Test fun beforeAndroid14NewThreadsNeedANewSession() = onSdk(33) {
        phone.noSessions = true; phone.threads = intArrayOf(11)
        val boost = Perf.Boost(scheduler())
        main.idle()
        assertEquals("refused: the job runs on without", 0, phone.sessions.size)
        phone.noSessions = false; phone.threads = intArrayOf(11, 12)
        main.idleFor(Duration.ofMillis(500))
        phone.threads = intArrayOf(12)
        main.idleFor(Duration.ofMillis(500))
        assertEquals(listOf(listOf(11, 12), listOf(12)), phone.sessions.map { it.of })
        assertEquals(listOf(true, false), phone.sessions.map { it.closed })
        boost.close()
        assertTrue(phone.sessions.all { it.closed })
    }

    @Test fun withoutASchedulerServiceABoostDoesNothing() {
        phone.threads = intArrayOf(11)
        Perf.Boost(scheduler(there = false)).use { main.idleFor(Duration.ofSeconds(1)) }
        onSdk(30) { Perf.Boost(scheduler()).use { main.idleFor(Duration.ofSeconds(1)) } }
        assertEquals(0, phone.sessions.size)
    }

    @Test fun aHintReportsEveryRunAlsoOneThatFails() {
        val hint = Perf.Hint(scheduler(), 12)
        assertEquals("graded", hint.run { "graded" })
        assertEquals("no", assertThrows(IllegalStateException::class.java) { hint.run<Unit> { error("no") } }.message)
        val s = phone.sessions.single()
        assertEquals(12_000_000L, s.target)
        assertEquals(listOf(android.os.Process.myTid()), s.of)
        assertEquals(2, s.reports.size)
        assertTrue(s.reports.all { it >= 0 })
        // no service, or Android 11: the job is done all the same
        assertEquals(7, Perf.Hint(scheduler(there = false), 12).run { 7 })
        onSdk(30) { assertEquals(8, Perf.Hint(scheduler(), 12).run { 8 }) }
        assertEquals(1, phone.sessions.size)
    }

    private companion object { const val HINTS = "performance_hint" }
}
