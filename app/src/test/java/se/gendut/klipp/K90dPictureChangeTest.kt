package se.gendut.klipp

import android.graphics.Color
import android.os.Looper
import android.view.PixelCopy
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.transformer.CompositionPlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.*

/**
 * The monitor tests deliver the first frame and PixelCopy themselves. Keep Media3 from reading
 * k75Files' text placeholders, including on a later refresh. Stopping after prepare races the loader.
 */
@Implements(value = CompositionPlayer::class, isInAndroidSdk = false)
class K90dPrepareShadow {
    @Implementation
    protected fun handlePrepare(): ListenableFuture<*> {
        calls++
        return Futures.immediateVoidFuture()
    }

    companion object { var calls = 0 }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi",
    shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class, K90cPixelCopy::class, K90dPrepareShadow::class])
class K90dPictureChangeTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    @Test fun pausedMaskChangeWithSuccessfulCopy() = maskChange(PixelCopy.SUCCESS)

    @Test fun pausedMaskChangeWithNoSourceData() = maskChange(PixelCopy.ERROR_SOURCE_NO_DATA)

    private fun prepareMonitor(playback: ProgramPlayback) {
        val before = K90dPrepareShadow.calls
        check(playback.update(fix.controller.snapshot, fix.controller::uriOf, 1.0) == null)
        assertTrue("the test must intercept preparation", K90dPrepareShadow.calls > before)
    }

    private fun showFirstFrame(playback: ProgramPlayback) {
        pass(1000)
        assertTrue(playback.hasContent)
        val listener = org.robolectric.util.ReflectionHelpers
            .getField<androidx.media3.common.Player.Listener>(playback, "listener")
        listener.onRenderedFirstFrame()
        assertTrue("the current monitor must accept its first frame", playback.canCopyFrame)
    }

    private fun maskChange(copyResult: Int) {
        K90cPixelCopy.color = Color.RED
        K90cPixelCopy.result = copyResult
        K90cPixelCopy.calls = 0
        fix.k75Open("film", fix.k75Files())
        val state = fix.state
        state.playhead = 1f
        state.pictureAt = null
        val playback = players.program()
        prepareMonitor(playback)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                ProgramMonitor(fix.controller, playback, state, null, modifier = Modifier.size(320.dp, 180.dp),
                    onFullscreen = {}, cover = cover, onImport = {})
            }
        }
        showFirstFrame(playback)

        val plan = checkNotNull(playback.shownPlan)
        val id = plan.layers.firstNotNullOf { it.at(1.0)?.clip?.id }
        val grade = ClipGrade(layer = LayerFx(mask = LayerMask()))
        assertTrue("monitor must be free before the change", playback.canHideChange())

        playback.grades = mapOf(id to grade)
        assertTrue("change must wait", checkNotNull(playback.beforePictureChange)(plan, true))
        assertFalse("monitor must be busy while waiting", playback.canHideChange())

        pass(7000)

        assertTrue("PixelCopy path was not exercised", K90cPixelCopy.calls > 0)
        assertEquals(grade, playback.planGrades[id])
        assertTrue("monitor must be released", playback.canHideChange())
    }

    private fun pass(ms: Long) {
        repeat((ms / 16).toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            rule.mainClock.advanceTimeBy(16)
        }
        rule.k75Step()
    }

    @Test fun projectChangeAtSamePlayheadDropsStandIn() = switchProject(coveredMonitor())

    @Test fun projectChangesAfterMaskWasApplied() {
        val playback = coveredMonitor()
        assertTrue(stepUntil(500) { playback.planGrades == playback.grades })
        assertTrue(standIn())
        switchProject(playback, recomposeFirst = true)
    }

    @Test fun projectChangesWhileWaitingForTexture() {
        val playback = coveredMonitor(ClipGrade(layer = LayerFx(blend = BlendMode.DIFFERENCE)))
        assertTrue(stepUntil(500) { cover.textureView != null })
        assertTrue(standIn())
        switchProject(playback)
    }

    @Test fun projectChangeDuringCaptureDoesNotPublishOldImage() {
        val playback = coveredMonitor(wait = false)
        rule.mainClock.advanceTimeBy(16)
        assertFalse(standIn())
        assertFalse(playback.canHideChange())
        switchProject(playback)
    }

    @Test fun leavingTheMonitorCommitsThePendingEditInTheSameProject() {
        val playback = coveredMonitor()
        assertFalse("edit still pending", playback.planGrades == playback.grades)
        mounted.value = false
        rule.k75Step()
        assertEquals(playback.grades, playback.planGrades)
        assertEquals(null, playback.beforePictureChange)
        assertFalse(standIn())
    }

    private fun switchProject(playback: ProgramPlayback, recomposeFirst: Boolean = false) {
        fix.k75Open("film2", fix.k75Files())
        fix.state.playhead = 1f
        fix.state.pictureAt = null
        if (recomposeFirst) rule.k75Step()
        val id = clipId(playback, 1.0)
        val next = ClipGrade(layer = LayerFx(mask = LayerMask(invert = true)))
        playback.grades = mapOf(id to next)
        prepareMonitor(playback)

        assertTrue("old project's picture stayed", stepUntil(500) { !standIn() })
        assertTrue("new grade not applied",
            stepUntil(500) { playback.planGrades[id] == next })
        pass(350)
        assertFalse("a late stand-in appeared", standIn())
        assertEquals(next, playback.planGrades[id])
    }

    @Test fun seekDropsStandIn() {
        val playback = coveredMonitor()
        val id = clipId(playback, 1.0)
        val grade = playback.grades.getValue(id)
        fix.state.playhead = 2f
        fix.state.pictureAt = null

        assertTrue("stand-in stayed after seek", stepUntil(500) { !standIn() })
        assertTrue("grade not applied", stepUntil(500) { playback.planGrades[id] == grade })
    }

    @Test fun twoQuickGradesStayCoveredAndLastWins() {
        val playback = coveredMonitor()
        val id = clipId(playback, 1.0)
        val last = ClipGrade(layer = LayerFx(mask = LayerMask(invert = true)))
        playback.grades = mapOf(id to last)
        playback.refresh(fix.state.monitorTime())
        rule.mainClock.advanceTimeBy(16)

        assertTrue("monitor uncovered between grades", standIn())
        assertTrue("last grade waited for timeout",
            stepUntil(500) { playback.planGrades[id] == last })
        assertTrue("stand-in never released", stepUntil(7000) { !standIn() })
        assertEquals(last, playback.planGrades[id])
    }

    private val mounted = androidx.compose.runtime.mutableStateOf(true)
    private val cover = SurfaceCover()

    private fun coveredMonitor(
        grade: ClipGrade = ClipGrade(layer = LayerFx(mask = LayerMask())),
        wait: Boolean = true,
    ): ProgramPlayback {
        K90cPixelCopy.color = Color.RED
        K90cPixelCopy.result = PixelCopy.SUCCESS
        K90cPixelCopy.calls = 0
        fix.k75Open("film", fix.k75Files())
        val state = fix.state
        state.playhead = 1f
        state.pictureAt = null
        val playback = players.program()
        playback.mixToken = { fix.controller.snapshotProject + "#" + fix.controller.projectEpoch }
        prepareMonitor(playback)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                if (mounted.value) ProgramMonitor(fix.controller, playback, state, null,
                    modifier = Modifier.size(320.dp, 180.dp),
                    onFullscreen = {}, cover = cover, onImport = {})
            }
        }
        showFirstFrame(playback)
        val id = clipId(playback, 1.0)
        playback.grades = mapOf(id to grade)
        playback.refresh(state.monitorTime())
        if (wait) assertTrue("stand-in never appeared", stepUntil(1000) { standIn() })
        return playback
    }

    private fun clipId(playback: ProgramPlayback, at: Double) =
        checkNotNull(playback.shownPlan).layers.firstNotNullOf { it.at(at)?.clip?.id }

    private fun standIn() =
        rule.onAllNodesWithTag("pictureSwitch", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun stepUntil(limitMs: Int, done: () -> Boolean): Boolean {
        var elapsed = 0
        while (!done() && elapsed < limitMs) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            rule.mainClock.advanceTimeBy(16)
            elapsed += 16
        }
        return done()
    }

    @Test fun anOldMonitorCannotClearTheNewMonitorsBlendRequest() {
        val old = Any()
        val new = Any()
        cover.requestBlend(old, 1, true)
        assertEquals(true, cover.nextBlendFor(1))
        assertEquals(null, cover.nextBlendFor(2))
        cover.requestBlend(new, 2, false)
        cover.releaseBlend(old)
        assertEquals(false, cover.nextBlendFor(2))
        cover.releaseBlend(new)
        assertEquals(null, cover.nextBlendFor(2))
    }
}
