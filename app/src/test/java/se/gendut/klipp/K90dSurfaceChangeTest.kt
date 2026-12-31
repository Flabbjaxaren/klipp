package se.gendut.klipp

import android.os.Looper
import android.view.Surface
import androidx.media3.effect.KlippPrecision
import se.gendut.klipp.engine.FrameHook
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.playable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K90dSurfaceChangeTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private val cover = SurfaceCover()
    private val state get() = fix.state

    private fun monitor(withPicture: Boolean = false, whole: Boolean = true): ProgramPlayback {
        fix.openFilm()
        state.playhead = 1f
        state.pictureAt = null
        cover.standing = if (withPicture) standing(whole) else null
        val playback = players.program()
        if (withPicture) {
            // openFilm has no media links. Build a video composition for the simulated frame callbacks.
            val video = java.io.File(fix.context.cacheDir, "surface-sdr.mp4")
            video.writeBytes(checkNotNull(javaClass.classLoader?.getResource("hdr/sdr.mp4")).readBytes())
            assertNull(playback.update(fix.controller.snapshot, { android.net.Uri.fromFile(video) }, state.monitorTime()))
            check(playback.hasContent)
            // Drive the surface events manually, without an asynchronous Android decoder in Robolectric.
            check(playback.picking)
            playback.dragSeek(state.monitorTime())
            playback.endDrag()
            playback.player.stop()
        } else playback.update(fix.controller.snapshot, fix.controller::uriOf, state.monitorTime())
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                ProgramMonitor(fix.controller, playback, state, null, modifier = Modifier.size(320.dp, 180.dp),
                    onFullscreen = {}, cover = cover, onImport = {})
            }
        }
        rule.k75Step()
        return playback
    }

    private fun pass(ms: Long) {
        repeat((ms / 16).toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            rule.mainClock.advanceTimeBy(16)
        }
        rule.k75Step()
    }

    private fun standing(whole: Boolean = true) = StandingPicture(ImageBitmap(32, 18), 1.0, whole = whole, epoch = fix.controller.snapshotEpoch)

    private fun withDraws(whole: Boolean = true, test: (ProgramPlayback, Surface, Int, Int) -> Unit) {
        val trace = KlippPrecision.frameTrace
        val oldMonitor = FrameHook.monitor
        val drawn = FrameHook.drawn
        val output = org.robolectric.util.ReflectionHelpers.callConstructor(Surface::class.java)
        try {
            FrameHook.install()
            val playback = monitor(withPicture = true, whole = whole)
            val sequence = checkNotNull(fix.controller.snapshot.playable().sequence)
            val size = checkNotNull(editorBufferSize(sequence.width, sequence.height))
            FrameHook.monitor = output
            test(playback, output, size.width, size.height)
        } finally {
            KlippPrecision.frameTrace = trace
            FrameHook.monitor = oldMonitor
            output.release()
            org.robolectric.util.ReflectionHelpers.setStaticField(FrameHook::class.java, "drawn", drawn)
        }
    }

    private fun shown(playback: ProgramPlayback) {
        org.robolectric.util.ReflectionHelpers.getField<androidx.media3.common.Player.Listener>(playback, "listener")
            .onRenderedFirstFrame()
        check(playback.pictureReady(true))
    }

    private fun held(ms: Long = 224) {
        pass(ms)
        assertNotNull(cover.standing)
    }

    @Test fun onlyANewMonitorDrawOfTheRightSizeStartsThePausedSettleTime() = withDraws { player, output, w, h ->
        shown(player)
        val trace = checkNotNull(KlippPrecision.frameTrace)
        val other = org.robolectric.util.ReflectionHelpers.callConstructor(Surface::class.java)
        try {
            trace.onDrawn(other, w, h)
            held()
            trace.onDrawn(output, w + 1, h)
            held()
            trace.onDrawn(output, w, h + 1)
            held()
            trace.onDrawn(output, w, h)
            held(64)
            pass(208)
            assertNull(cover.standing)
        } finally {
            other.release()
        }
    }

    @Test fun wholePictureWaitsForMainFrameThenLayerSeekAndLayerReadiness() = withDraws { player, output, w, h ->
        KlippPrecision.frameTrace!!.onDrawn(output, w, h)
        held()
        state.layersPicking["title"] = 1L
        shown(player)
        held()
        state.layersReady["title"] = { true }
        state.layersReady["foreground"] = { false }
        state.layersPicking.clear()
        held()
        state.layersReady["foreground"] = { true }
        pass(256)
        assertNull(cover.standing)
        rule.onNodeWithTag("wholeStandIn", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun mainSurfaceAloneDoesNotWaitForOverlays() = withDraws(whole = false) { player, output, w, h ->
        state.layersPicking["title"] = 1L
        state.layersReady["foreground"] = { false }
        rule.onNodeWithTag("surfaceStandIn", useUnmergedTree = true).assertExists()
        shown(player)
        KlippPrecision.frameTrace!!.onDrawn(output, w, h)
        pass(256)
        assertNull(cover.standing)
        rule.onNodeWithTag("surfaceStandIn", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun aStandingPictureGivesWayWhenThePlayheadMoves() {
        monitor(withPicture = true)
        pass(100)
        assertNotNull(cover.standing)
        rule.runOnUiThread { state.playhead = 4f }
        pass(600)
        assertNull(cover.standing)
    }

    @Test fun aStandingPictureGivesWayAfterTheTimeout() {
        monitor(withPicture = true)
        pass(800)
        assertNotNull(cover.standing)
        pass(3200)
        assertNull(cover.standing)
        assertEquals(1f, state.playhead, 0f)
    }

    @Test fun theSurfaceChangesThereAndBackWithoutRemounting() {
        monitor()
        assertView(texture = false)
        rule.runOnUiThread { state.pinEdit = 999L }
        pass(4500)
        assertView(texture = true)
        rule.runOnUiThread { state.pinEdit = null }
        pass(4500)
        assertView(texture = false)
    }

    @Test fun changingProjectsAtTheSameTimeDropsTheFullscreenPicture() {
        monitor(withPicture = true)
        pass(100)
        rule.onNodeWithTag("wholeStandIn", useUnmergedTree = true).assertExists()
        switchProject()
        rule.onNodeWithTag("wholeStandIn", useUnmergedTree = true).assertDoesNotExist()
        assertNull(cover.standing)
    }

    @Test fun changingProjectsAtTheSameTimeDropsTheSurfacePicture() {
        monitor()
        rule.runOnUiThread { cover.image = standing() }
        pass(64)
        rule.onNodeWithTag("surfaceCover", useUnmergedTree = true).assertExists()
        switchProject()
        assertView(texture = false)
    }

    private fun switchProject() {
        rule.runOnUiThread {
            fix.k75Open("film2", fix.k75Files())
            state.playhead = 1f
            state.pictureAt = null
        }
        pass(64)
    }

    @Test fun aNewStandingSurvivesThePreviousJob() {
        monitor(withPicture = true)
        pass(800)
        val next = standing()
        rule.runOnUiThread { cover.standing = next }
        pass(2000)
        org.junit.Assert.assertSame(next, cover.standing)
        pass(1200)
        assertNull(cover.standing)
    }

    @Test fun quickReturnKeepsThePausedPictureUntilReload() {
        monitor()
        rule.runOnUiThread { state.pinEdit = 999L }
        pass(48)
        assertNotNull(cover.textureView)
        val held = standing()
        rule.runOnUiThread {
            cover.image = held
            state.pinEdit = null
        }
        pass(64)
        assertNotNull(cover.surfaceView)
        org.junit.Assert.assertSame(held, cover.image)
        pass(4500)
        assertView(texture = false)
    }

    @Test fun switchingWhilePlayingDoesNotFreezeTheMonitor() {
        monitor()
        rule.runOnUiThread {
            cover.image = standing()
            state.playing = true
            state.pinEdit = 999L
        }
        pass(80)
        assertView(texture = true)
        rule.runOnUiThread { state.pinEdit = null }
        pass(240)
        assertView(texture = false)
    }

    private fun assertView(texture: Boolean) {
        if (texture) {
            assertNotNull(cover.textureView)
            assertNull(cover.surfaceView)
        } else {
            assertNotNull(cover.surfaceView)
            assertNull(cover.textureView)
        }
        assertNull(cover.image)
        rule.onNodeWithTag("surfaceCover", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(1f, state.playhead, 0f)
    }
}
