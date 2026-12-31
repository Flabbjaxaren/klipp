package se.gendut.klipp

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.*
import android.view.TextureView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.media3.common.*
import androidx.media3.common.util.Clock
import androidx.media3.effect.*
import androidx.media3.exoplayer.*
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.*
import java.lang.reflect.*

/** A player that stands where it is put and tells its listeners what Media3 tells: ready a moment after a prepare, and frames when [draw]n. */
internal class K90LayersPlayer : InvocationHandler {
    val seeks = ArrayList<Pair<Int, Long>>()
    var items = emptyList<MediaItem>(); var effects = emptyList<Effect>()
    var index = 0; var position = 0L; var state = Player.STATE_IDLE; var play = false; var speed = 1f; var scrubbing = false; var released = false
    private var error: ExoPlaybackException? = null
    private var size = VideoSize.UNKNOWN
    private var frames: VideoFrameMetadataListener? = null
    private val listeners = ArrayList<Player.Listener>()
    val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java), this) as ExoPlayer

    private fun tell(what: (Player.Listener) -> Unit) = listeners.toList().forEach(what)
    private fun changing(what: () -> Unit) { val was = player.isPlaying; what(); if (player.isPlaying != was) tell { it.onIsPlayingChanged(!was) } }
    private fun seek(i: Int, ms: Long) { seeks += i to ms; position = ms; if (i != index) { index = i; tell { it.onMediaItemTransition(items[i], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) } } }
    fun draw(pts: Long, stamp: Long) { frames!!.onVideoFrameAboutToBeRendered(pts, stamp, Format.Builder().build(), null); K90LayersSurface.stamp = stamp; tell { it.onRenderedFirstFrame() } }
    fun surface(w: Int, h: Int) = tell { it.onSurfaceSizeChanged(w, h) }
    fun shape(w: Int, h: Int) { size = VideoSize(w, h); tell { it.onVideoSizeChanged(size) } }
    fun fail() { changing { state = Player.STATE_IDLE }; val e = ExoPlaybackException.createForUnexpected(RuntimeException("no codec")); error = e; tell { it.onPlayerError(e) } }

    override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
        val a = args.orEmpty()
        return when (m.name) {
            "addListener" -> { listeners += a[0] as Player.Listener; null }
            "removeListener" -> { listeners -= a[0] as Player.Listener; null }
            "setMediaItems" -> { @Suppress("UNCHECKED_CAST") (a[0] as List<MediaItem>).let { items = it }; index = a[1] as Int; position = a[2] as Long; null }
            "clearMediaItems" -> { items = emptyList(); null }
            "prepare" -> { error = null; state = Player.STATE_BUFFERING; Handler(Looper.getMainLooper()).post { if (state == Player.STATE_BUFFERING) { changing { state = Player.STATE_READY }; tell { it.onPlaybackStateChanged(state) } } }; null }
            "stop" -> { changing { state = Player.STATE_IDLE }; null }
            "seekTo" -> { if (a.size == 2) seek(a[0] as Int, a[1] as Long) else seek(index, a[0] as Long); null }
            "pause" -> { changing { play = false }; null }
            "setPlayWhenReady" -> { changing { play = a[0] as Boolean }; null }
            "setPlaybackSpeed" -> { speed = a[0] as Float; null }
            "setScrubbingModeEnabled" -> { scrubbing = a[0] as Boolean; null }
            "setVideoEffects" -> { @Suppress("UNCHECKED_CAST") (a[0] as List<Effect>).let { effects = it }; null }
            "setVideoFrameMetadataListener" -> { frames = a[0] as VideoFrameMetadataListener; null }
            "setVideoTextureView" -> { ReflectionHelpers.setField(TextureView::class.java, a[0], "mSurface", SurfaceTexture(false)); null }
            "createMessage" -> PlayerMessage({ it.target.handleMessage(it.type, it.payload) }, a[0] as PlayerMessage.Target, Timeline.EMPTY, 0, Clock.DEFAULT, Looper.getMainLooper())
            "release" -> { released = true; null }
            "isPlaying" -> play && state == Player.STATE_READY
            "isScrubbingModeEnabled" -> scrubbing
            "getPlayWhenReady" -> play
            "getPlaybackState" -> state
            "getPlayerError" -> error
            "getVideoSize" -> size
            "getMediaItemCount" -> items.size
            "getCurrentMediaItemIndex" -> index
            "getCurrentPosition" -> position
            "getPlaybackParameters" -> PlaybackParameters(speed)
            "getTrackSelectionParameters" -> TrackSelectionParameters.DEFAULT
            "hashCode" -> System.identityHashCode(this)
            "equals" -> proxy === a[0]
            "toString" -> "player $index/$position"
            else -> ReflectionHelpers.defaultValueForType(m.returnType.name)
        }
    }
}

@Implements(value = ExoPlayer.Builder::class, isInAndroidSdk = false)
class K90LayersPlayerBuilder {
    @Implementation fun build(): ExoPlayer = K90LayersPlayer().also { built += it }.player
    companion object { internal val built = ArrayList<K90LayersPlayer>() }
}

/** The time of the frame a surface holds. */
@Implements(SurfaceTexture::class)
class K90LayersSurface { @Implementation fun getTimestamp(): Long = stamp; companion object { var stamp = 0L } }

/** An upper layer's player beside the main one: where it is sought, when it runs, and what happens when it fails. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class, K90LayersPlayerBuilder::class, K90LayersSurface::class])
class K90LayersPlayerTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }
    private val built get() = K90LayersPlayerBuilder.built
    private val top get() = built.last()
    private val main = K90LayersPlayer().apply { state = Player.STATE_READY }

    @Before fun byHand() { rule.mainClock.autoAdvance = false; reset(); ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1)) }
    @After fun reset() { built.clear(); K90LayersSurface.stamp = 0L; LiveCuts.oneRenderer = true; Preroll.off = false; BackgroundWork.export(false); BackgroundWork.trying(false); Occlusion.clear(); SyncStats.reset() }

    /** A film on V2 from [start] over a picture, and the monitor with the playhead at [at]. */
    private fun film(at: Float, start: Double = 1.0, seconds: Double = 4.0, vararg values: Pair<String, Any>) {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 10.0)),
            listOf(stage.clip(102, 2, start, seconds, *values))) { it.put("duration", 10.0) }
        show(at)
    }
    private fun show(at: Float) { stage.go(at); stage.show { UpperLayers(p.controller, p.state, main.player) } }
    private fun paused() { film(2f); stage.until("the paused frame sought") { top.position == 1001L && top.state == Player.STATE_READY }; stage.frames(3) }
    /** The player's time of the frame at timeline time [t]. */
    private fun pts(t: Double) = p.state.layerFilmUs.getValue("V2")(102, t)!!
    private fun play(ticks: Int) = repeat(ticks) {
        main.position += 16
        for (l in built) if (l.player.isPlaying) l.position += Math.round(16 * l.speed)
        stage.frames(1)
    }
    private fun start(ms: Long) { main.position = ms; main.play = true; p.state.playing = true; stage.frames(5) }

    @Test fun aPausedOrDraggedLayerIsReadyOnlyWithThatPlacesFrame() {
        paused()
        assertEquals("a millisecond before the in point, a little past the end", 999L to 5200L, top.items.single().clippingConfiguration.let { it.startPositionMs to it.endPositionMs })
        val landed = p.state.layerAtTarget.getValue("V2")
        assertFalse(landed())
        top.draw(pts(2.0), 5_000L)
        assertTrue(landed() && p.state.layersReady.getValue("V2")())
        stage.go(2.4f)
        assertFalse("the old place's frame", landed())
        stage.until("sought on") { top.position == 1401L }
        top.draw(pts(2.4), 6_000L); stage.frames(2)
        assertTrue(landed())
        p.state.scrubbing = true; p.state.dragTarget = 3.0
        stage.until("dragged") { top.scrubbing && top.position in 1950L..2001L }
        assertEquals(false, p.state.dragLayers.getValue("V2")(3.0))
        top.draw(pts(3.0), 7_000L)
        assertEquals(true, p.state.dragLayers.getValue("V2")(3.0))
        p.state.dragSeeks.getValue("V2")(3.4)
        assertTrue("at once, without a display frame", top.position in 2350L..2401L)
        p.state.dragTarget = null; p.state.scrubbing = false
        stage.until("back on the playhead") { !top.scrubbing && top.position == 1401L }
    }

    @Test fun aPlayingLayerWaitsForTheMainPlayerAndSeeksOnlyAfterAHiccup() {
        paused(); start(2000)
        assertFalse("the main player stands still", top.play)
        play(3); assertTrue(top.play)
        val before = top.seeks.size
        top.shape(1280, 720)
        play(70); assertEquals(before, top.seeks.size)
        stage.until("the covered clip's film is skipped") { Occlusion.hidden(100) }
        top.position -= 500; play(1)
        assertEquals("ahead of the main player by a seek's time", main.position - 999 + 120, top.seeks.last().second)
        main.position = 5000; play(2)
        assertFalse("past its clip", top.play)
    }

    @Test fun aFailedLayerIsMadeAnewOnceThenPlaybackStops() {
        paused(); start(2000); top.fail()
        stage.until("a new player") { built.size == 2 && top.state == Player.STATE_READY }
        assertTrue(built[0].released && p.state.playing)
        top.fail()
        stage.until("stopped") { !p.state.playing }
        assertEquals(2, built.size)
    }

    @Test fun anExportTakesTheDecoderAndAFailedPlayerIsReplacedAfterIt() {
        paused(); BackgroundWork.export(true)
        stage.until("let go") { top.state == Player.STATE_IDLE }
        BackgroundWork.export(false)
        stage.until("back where it stood") { top.state == Player.STATE_READY && top.position == 1001L }
        BackgroundWork.export(true); stage.frames(3); top.fail(); stage.frames(5)
        assertEquals("nothing is tried during the export", 1, built.size)
        BackgroundWork.export(false)
        stage.until("a new player") { built.size == 2 }
    }

    @Test fun aFarLayerRestsWhileCodecsAreShort() {
        BackgroundWork.trying(true); film(0f, start = 8.0, seconds = 1.0)
        stage.until("resting") { top.items.size == 1 && top.state == Player.STATE_IDLE }
        stage.go(4f)
        stage.until("woken in good time") { top.state == Player.STATE_READY && top.position == 0L }
    }

    /** At half speed slot 2.0 s has no frame of its own: the one before it is found, shown, and played on from. */
    @Test fun aSlowedLayerPausesOnTheFrameItsSlotHolds() {
        film(2f, values = arrayOf("speed" to 0.5)); stage.frames(30)
        assertEquals(0.5f, top.speed, 0f)
        assertTrue("V2" in p.state.layersPicking && top.position < 501L)
        val select = (top.effects.first() as GlEffect).toGlShaderProgram(p.context, false)
        fun decode(vararg at: Double) { repeat(2) { select.flush() }; for (t in at) select.queueInputFrame(DefaultGlObjectsProvider(), GlTextureInfo(1, -1, -1, 16, 16), pts(t)) }
        decode(1.88, 1.96, 2.04)
        stage.until("sought to the frame held") { top.position in 478L..481L }
        val held = top.position
        decode(1.96); stage.frames(2); top.draw(pts(1.96), 5_000L)
        stage.until("shown") { p.state.layersPicking.isEmpty() }
        start(2000); assertEquals(held, top.position)
        play(3); assertTrue("faster until it has caught up", top.play && top.speed > 0.52f)
    }

    @Test fun theEditPointLayerCoversTheCutUntilTheMainPlayerHasTheClip() {
        LiveCuts.oneRenderer = false
        stage.open(mapOf(2L to stage.film(2), 3L to stage.film(3)), listOf(stage.clip(102, 2, 0.0, 2.0), stage.clip(103, 3, 2.0, 4.0)))
        show(1.7f); stage.until("ready") { top.state == Player.STATE_READY }; top.shape(1280, 720); start(1700)
        play(2); assertFalse(top.play)
        play(3); assertTrue("unseen before the cut", top.play)
        play(16); assertTrue("the main player's film is skipped under it", Occlusion.hiddenMain(103))
        repeat(4) { Occlusion.sawMain(103) }; play(2); assertFalse(Occlusion.hiddenMain(103))
        assertTrue(top.play)
        repeat(2) { Occlusion.filmed(103) }; play(14); assertFalse("it has stood down", top.play)
    }

    private fun two(at: Float, second: Double = 4.0) {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.film(2), 3L to stage.film(3)),
            listOf(stage.clip(100, 1, 0.0, 10.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0), stage.clip(103, 3, second, 2.0))) { it.put("duration", 10.0) }
        show(at)
    }
    private fun ready() = p.state.layerAtTarget.getValue("V2")()
    private fun dragged(t: Double) = p.state.dragLayers.getValue("V2")(t)
    private fun drag(t: Double) { p.state.dragTarget = t; p.state.dragSeeks.getValue("V2")(t) }
    private fun pts(id: Long, t: Double) = p.state.layerFilmUs.getValue("V2")(id, t)!!
    private fun sought(i: Int, ms: Long) {
        stage.until("item $i at $ms") {
            top.index == i && top.state == Player.STATE_READY && top.position in ms - 1..ms + 1
        }
        stage.frames(3)
    }

    @Test fun twoFilmsOnOneTrackEachShowTheirOwnFrame() {
        two(2f); sought(0, 1001L)
        assertEquals(2, top.items.size)
        top.draw(pts(102, 2.0), 5_000L)
        assertTrue(ready())
        stage.go(4.4f); sought(1, 401L)
        assertFalse(ready())
        top.draw(pts(103, 4.4), 6_000L); stage.frames(2)
        assertTrue(ready())
    }

    @Test fun pausedBoundsAreExactAndTheGapWaitsForNothing() {
        two(2f); sought(0, 1001L)
        for (t in listOf(0.96, 3.0, 3.96, 6.0)) assertNull("outside at $t", dragged(t))
        for (t in listOf(1.0, 2.96, 4.0, 5.96)) assertNotNull("inside at $t", p.state.dragSurfaces.getValue("V2")(t))
        stage.go(3f); stage.frames(3)
        assertTrue(ready())
        stage.go(3.96f); stage.frames(3)
        assertTrue(ready())
        stage.go(4f); stage.frames(3)
        assertFalse(ready())
    }

    @Test fun aDirectDragGoesForwardAndBackAtOnce() {
        paused()
        top.draw(pts(2.0), 5_000L)
        p.state.scrubbing = true; p.state.dragTarget = 2.6
        stage.until("dragging") { top.scrubbing && top.position in 1550L..1601L }
        top.draw(pts(2.6), 6_000L); stage.frames(2)
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
        drag(3.4)
        assertTrue("forward: ${top.position}", top.position in 2350L..2401L)
        top.draw(pts(3.4), 7_000L)
        assertEquals(true, dragged(3.4))
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(200))
        drag(1.6)
        assertTrue("back: ${top.position}", top.position in 550L..601L)
        assertEquals(false, dragged(1.6))
        top.draw(pts(1.6), 8_000L)
        assertEquals(true, dragged(1.6))
    }

    @Test fun afterAChangeOfFilmItWaitsForTheFrameAndForBuffering() {
        two(1.4f); sought(0, 401L)
        top.draw(pts(102, 1.4), 5_000L)
        stage.go(4.4f); sought(1, 401L)
        val shows = p.state.dragSurfaces.getValue("V2")(4.4)!!
        assertFalse("the old film's frame", shows(5_000L))
        assertFalse(ready())
        top.state = Player.STATE_BUFFERING
        top.draw(pts(103, 4.4), 6_000L)
        assertTrue(p.state.dragSurfaces.getValue("V2")(4.4)!!(6_000L))
        assertFalse("still buffering", ready())
        assertEquals(false, dragged(4.4))
        top.state = Player.STATE_READY
        stage.frames(2)
        assertTrue(ready())
        assertEquals("paused, not a drag receipt", false, dragged(4.4))
    }

    @Test fun anInvisibleLayerHoldsNothingBack() {
        film(2f, values = arrayOf("opacity" to 0.0))
        stage.frames(5)
        assertTrue(ready())
        assertNull(dragged(2.0))
        assertNull(p.state.dragSurfaces.getValue("V2")(2.0))
    }

    @Test fun aDragIsIgnoredWhilePlaying() {
        paused()
        top.draw(pts(2.0), 5_000L)
        start(2000L)
        assertTrue(p.state.playing)
        val before = built.map { it.seeks.toList() }
        p.state.dragSeeks.getValue("V2")(3.4)
        assertEquals(before, built.map { it.seeks.toList() })
    }

    @Test fun atACutOnlyTheIncomingFilmHasATimestamp() {
        two(2f, second = 3.0)
        // Adjacent films alternate between two players. Only one can own the cut.
        stage.until("both films prepared") {
            built.size == 2 && built.all { it.state == Player.STATE_READY } &&
                p.state.layerFilmUs.keys == setOf("V2", "V2 B")
        }
        val first = p.state.layerFilmUs.getValue("V2")
        val second = p.state.layerFilmUs.getValue("V2 B")
        assertNotNull(first(102, 2.96))
        assertNull(first(102, 3.0))
        assertNull(second(103, 2.96))
        assertNotNull(second(103, 3.0))
        fun bothReady() = p.state.layerAtTarget.values.all { it() }
        val a = built.first()
        val b = built.last()
        stage.until("first film sought") { a.position == 1001L }
        a.draw(first(102, 2.0)!!, 5_000L); stage.frames(2)
        assertTrue(bothReady())
        stage.go(3f); stage.frames(4)
        assertTrue(ready())
        assertFalse(p.state.layerAtTarget.getValue("V2 B")())
        assertFalse(bothReady())
        b.draw(second(103, 3.0)!!, 6_000L); stage.frames(2)
        assertTrue(bothReady())
        stage.go(1.6f); stage.frames(4)
        assertFalse(ready())
        assertTrue(p.state.layerAtTarget.getValue("V2 B")())
        a.draw(first(102, 1.6)!!, 7_000L); stage.frames(2)
        assertTrue(bothReady())
    }

    @Test fun aDragAcrossAGapAndBackWaitsForTheRequestedFrame() {
        two(2f); sought(0, 1001L)
        top.draw(pts(102, 2.0), 5_000L)
        p.state.scrubbing = true
        drag(4.4)
        assertEquals(1, top.index)
        assertEquals(false, dragged(4.4))
        drag(1.6)
        assertEquals(0, top.index)
        assertEquals("no new picture on either item", false, dragged(1.6))
        stage.until("returned to A") { top.state == Player.STATE_READY && top.index == 0 }
        top.draw(pts(102, 1.6), 6_000L)
        assertEquals(true, dragged(1.6))
        drag(4.4)
        assertEquals(1, top.index)
        assertEquals(false, dragged(4.4))
        stage.until("prepared B") { top.state == Player.STATE_READY && top.index == 1 }
        top.draw(pts(103, 4.4), 7_000L)
        assertEquals(true, dragged(4.4))
    }

    private fun surfaceReady() = p.state.layersReady.getValue("V2")()
    private fun drawn() { paused(); stage.frames(25); top.draw(pts(2.0), 5_000L); stage.frames(2) }
    private fun sized() { drawn(); top.surface(640, 360); stage.frames(2); assertTrue(ready() && surfaceReady()) }

    @Test fun initialAndInvalidSurfaceSizesDoNotRepaint() {
        drawn()
        val before = top.seeks.size
        top.surface(0, 360); top.surface(640, -1); top.surface(640, 360)
        assertTrue("the first valid size only registers", ready() && surfaceReady())
        top.surface(0, 0); top.surface(-1, 360)
        assertTrue(ready() && surfaceReady())
        stage.frames(30)
        assertEquals(before, top.seeks.size)
    }

    @Test fun quickPausedResizesRepaintOnceAfterTheLast() {
        sized()
        val before = top.seeks.size
        repeat(3) {
            top.surface(800 + it, 450)
            assertFalse(ready() || surfaceReady())
            stage.frames(4)
        }
        assertEquals("not settled yet", before, top.seeks.size)
        stage.until("repainted") { top.seeks.size > before }
        stage.frames(30)
        assertEquals(before + 1, top.seeks.size)
        top.draw(pts(2.0), 6_000L)
        stage.until("landed again") { ready() && surfaceReady() }
    }

    @Test fun playBeforeSettleReleasesTheLayer() {
        sized()
        top.surface(800, 450)
        stage.frames(2)
        assertFalse(surfaceReady())
        start(2000)
        play(10)
        assertTrue(surfaceReady())
    }

    @Test fun resizeDuringPlaybackNeitherBlocksNorSeeks() {
        sized()
        start(2000)
        play(5)
        assertTrue(surfaceReady())
        val before = top.seeks.size
        top.surface(800, 450)
        assertTrue(surfaceReady())
        play(20)
        assertTrue(surfaceReady())
        assertEquals(before, top.seeks.size)
    }

    @Test fun resizeDuringDragClosesTheGateUntilSettled() {
        sized()
        p.state.scrubbing = true; p.state.dragTarget = 3.0
        stage.until("dragged") { top.scrubbing && top.position in 1950L..2001L }
        top.draw(pts(3.0), 7_000L)
        val atDrag = p.state.dragLayers.getValue("V2")
        assertEquals(true, atDrag(3.0))

        top.surface(800, 450)
        assertEquals(false, atDrag(3.0))
        p.state.dragTarget = 3.4
        p.state.dragSeeks.getValue("V2")(3.4)
        assertTrue("drag still seeks", top.position in 2350L..2401L)
        assertEquals(false, atDrag(3.4))

        stage.frames(30)
        top.draw(pts(3.4), 8_000L)
        stage.until("new place shown") { atDrag(3.4) == true }
    }

    private fun link(uri: android.net.Uri) {
        p.controller.projectSession.uris[2L] = uri
        p.call { refresh(force = true) }
        stage.frames(3)
    }

    private fun assertWaitsForFrame(uri: android.net.Uri, stamp: Long) {
        stage.until("new file loaded") {
            top.items.singleOrNull()?.localConfiguration?.uri == uri &&
                top.state == Player.STATE_READY && top.position == 1001L
        }
        stage.frames(25)
        assertFalse(ready())
        assertFalse(surfaceReady())
        top.draw(pts(2.0), stamp)
        stage.frames(2)
        assertTrue(ready())
        assertTrue(surfaceReady())
    }

    @Test fun aRelinkedLayerWaitsForTheNewFilesFrame() {
        drawn()
        assertTrue(ready())
        val old = top.items.single().localConfiguration!!.uri
        val new = stage.film(3)
        link(new)
        assertWaitsForFrame(new, 6_000L)
        link(old)
        assertWaitsForFrame(old, 7_000L)
    }

    @Test fun aLayerRelinkedToAPngAndBackWaitsOnlyForFilm() {
        drawn()
        val old = top.items.single().localConfiguration!!.uri
        link(stage.plain(Color.BLUE))
        stage.frames(25)
        assertTrue(ready() && surfaceReady())
        assertNull(p.state.dragLayers.getValue("V2")(2.0))
        assertTrue(top.items.isEmpty())
        link(old)
        assertWaitsForFrame(old, 6_000L)
    }

    @Test fun aRefreshWithoutAChangeReloadsNothing() {
        drawn()
        val player = top
        val items = top.items
        val count = built.size
        p.call { refresh(force = true) }
        stage.frames(25)
        assertEquals(count, built.size)
        assertSame(player, top)
        assertSame(items, top.items)
        assertTrue(ready())
        assertTrue(surfaceReady())
    }

    @Test fun aStillWaitingForItsVideoDoesNotKeepTheOldMovie() {
        drawn()
        link(stage.plain(Color.BLUE, "jpg"))
        stage.frames(10)
        assertTrue(top.items.isEmpty())
        assertFalse(surfaceReady())
        assertFalse(ready())
    }

    @Test fun aProxyForTheSameFileKeepsTheLayerVisible() {
        val enabled = Proxies.enabled
        Proxies.switchForSession(true)
        drawn()
        val u = top.items.single().localConfiguration!!.uri
        val proxy = stage.film(4)
        val file = java.io.File(proxy.path!!)
        try {
            Proxies.putReadyForTest(u, file, Proxies.sigForTest(false, 8))
            Proxies.bumpForTest()
            stage.until("proxy replaces the original") { top.items.singleOrNull()?.localConfiguration?.uri == proxy }
            assertTrue(surfaceReady())
        } finally {
            Proxies.putReadyForTest(u, file, null)
            Proxies.switchForSession(enabled)
        }
    }

    @Test fun relinkingALaterCutKeepsTheCurrentPicture() {
        two(2f)
        sought(0, 1001L)
        stage.frames(25)
        top.draw(pts(102, 2.0), 5_000L)
        stage.frames(2)
        assertTrue(surfaceReady())
        val next = stage.film(4)
        p.controller.projectSession.uris[3L] = next
        p.call { refresh(force = true) }
        stage.until("later file replaced") { top.items.getOrNull(1)?.localConfiguration?.uri == next }
        assertEquals(0, top.index)
        assertTrue(surfaceReady())
    }

    private fun replaceLaterWith(ext: String): java.io.File {
        two(2f)
        sought(0, 1001L)
        stage.frames(25)
        top.draw(pts(102, 2.0), 5_000L)
        stage.frames(2)
        assertTrue(surfaceReady())
        val first = top.items.first().localConfiguration!!.uri
        val image = stage.plain(Color.BLUE, ext)
        p.controller.projectSession.uris[3L] = image
        p.call { refresh(force = true) }
        stage.frames(10)
        assertTrue("first frame remains visible", surfaceReady())
        assertEquals(listOf(first), top.items.map { it.localConfiguration!!.uri })
        stage.go(4.5f)
        stage.frames(5)
        assertNull(p.state.layerFilmUs.getValue("V2")(103, 4.5))
        return java.io.File(image.path!!)
    }

    @Test fun aLaterPngNeverBlocksTheFilmOrAsksForVideo() {
        replaceLaterWith("png")
        assertTrue(ready() && surfaceReady())
        assertNull(dragged(4.5))
    }

    @Test fun aLaterPictureWaitsOnlyAtItsOwnTimeAndJoinsWhenReady() {
        val image = replaceLaterWith("jpg")
        assertFalse(ready())
        assertFalse(surfaceReady())
        assertEquals(false, dragged(4.5))
        val out = HoldVideos.outFor(image, HoldVideos.lengthFor(2.0)!!, HoldVideos.shortFor(image))
        out.writeText("ready")
        p.call { refresh(force = true) }
        stage.until("picture added at its own index") {
            top.items.getOrNull(1)?.localConfiguration?.uri == android.net.Uri.fromFile(out) && top.index == 1
        }
        assertFalse(surfaceReady())
        top.draw(pts(103, 4.5), 7_000L)
        stage.frames(3)
        assertTrue(surfaceReady())
    }

    private fun withStillEncoder(block: () -> Unit) {
        val app = ReflectionHelpers.getStaticField<android.content.Context?>(HoldVideos::class.java, "app")
        K75ExportingEncoder.reset()
        HoldVideos.init(p.context)
        try {
            block()
        } finally {
            val failed = ReflectionHelpers.getStaticField<MutableSet<String>>(HoldVideos::class.java, "failed")
            K75ExportingEncoder.attempts.forEach { failed.remove(it.path.removeSuffix(".tmp")) }
            ReflectionHelpers.setStaticField(HoldVideos::class.java, "app", app)
            K75ExportingEncoder.reset()
        }
    }

    @Test
    @Config(shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class, K90LayersPlayerBuilder::class,
        K90LayersSurface::class, K75ExportingTransformerShadow::class])
    fun aFailedStillDoesNotBlockTheMonitorForever() {
        drawn()
        withStillEncoder {
            val failures = HoldVideos.failureRevision
            K75ExportingEncoder.plan = { error("codec unavailable") }
            link(stage.plain(Color.BLUE, "jpg"))
            val revision = p.controller.revision
            stage.until("failed once") { K75ExportingEncoder.attempts.size == 1 && HoldVideos.busy == 0 }
            stage.frames(10)
            assertEquals(1, K75ExportingEncoder.attempts.size)
            assertEquals(failures + 1, HoldVideos.failureRevision)
            assertEquals(revision, p.controller.revision)
            assertTrue(ready() && surfaceReady())
            assertNull(dragged(2.0))
            assertTrue(top.items.isEmpty())
        }
    }

    @Test
    @Config(shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class, K90LayersPlayerBuilder::class,
        K90LayersSurface::class, K75ExportingTransformerShadow::class])
    fun aPictureInsertedBeforeTheCurrentFilmPreservesItsSurfaceAtBothIndices() {
        two(4.4f)
        sought(1, 401L)
        stage.frames(25)
        top.draw(pts(103, 4.4), 5_000L)
        stage.frames(2)
        val current = top.items[1].localConfiguration!!.uri
        fun shown(index: Int) {
            assertEquals(index, top.index)
            assertEquals(current, top.items[index].localConfiguration!!.uri)
            assertTrue(surfaceReady())
        }
        shown(1)
        withStillEncoder {
            K75ExportingEncoder.plan = {}
            link(stage.plain(Color.BLUE, "jpg"))
            stage.until("preparing earlier picture") { K75ExportingEncoder.attempts.size == 1 }
            val attempt = K75ExportingEncoder.attempts.single()
            try {
                shown(0)
            } finally {
                attempt.finish()
                stage.frames(6)
            }
            stage.until("earlier picture inserted") { top.items.size == 2 && HoldVideos.busy == 0 }
            shown(1)
            assertEquals(1, K75ExportingEncoder.attempts.size)
        }
    }
}
