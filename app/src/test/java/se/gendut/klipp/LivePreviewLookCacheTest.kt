package se.gendut.klipp

import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.Wheel

/** The stills kept while the player is in sight have the timeline look baked in: one with another look is let go. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [ProjectCoverageEngineShadow::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
class LivePreviewLookCacheTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    private var force by mutableStateOf(true)
    private var playerShowing by mutableStateOf(false)
    // held from the start: a forced preview then draws only a finished still, never one whose grade is still to come
    private var surfaceHeld by mutableStateOf(true)
    private var screenLook by mutableStateOf(false)
    private var look by mutableStateOf(Look(exposure = -0.5f))

    private fun level() = Color.green(stage.at(0.5f, 0.5f))
    private fun darkStill() = stage.shown("livepreview") && level() in 1..100

    /**
     * A still graded with the clip's own grade and the first look, then at rest with the player in sight. (The own grade:
     * without one a raw picture under the screen's look is rightly shown with no grading at all.)
     */
    private fun restAfterAStill() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        gs.set(100, ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f)))), record = false)
        stage.show {
            LivePreview(p.controller, p.state, gs = gs, look = look, force = force, playerShowing = playerShowing, surfaceHeld = surfaceHeld, screenLook = screenLook)
        }
        stage.until("the graded still", ::darkStill)
        force = false; playerShowing = true
        stage.untilColor(K75LayersStage.BEHIND)
    }

    /** The player is rebuilt while the next grading is held up: [check] runs with only what was kept to draw. */
    private fun rebuild(check: () -> Unit) {
        val gate = CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute { gate.await(30, TimeUnit.SECONDS) }
        try {
            force = true; playerShowing = false
            check()
        } finally { gate.countDown() }
    }

    private fun neverShown(what: String) = repeat(20) {
        stage.frames(1)
        assertFalse("frame $it: $what", stage.shown("livepreview"))
    }

    @Test fun aStillWithTheLookBeforeIsNotShownAtARebuild() {
        restAfterAStill()
        look = Look(exposure = 0.5f)
        stage.frames(5)
        rebuild { neverShown("the look before was shown") }
        stage.until("the new look's still") { stage.shown("livepreview") }
    }

    @Test fun aStillWithTheLookBakedInIsNotPutUnderTheScreensEffect() {
        restAfterAStill()
        screenLook = true
        stage.frames(5)
        rebuild { neverShown("the look twice") }
        stage.until("the still without the look") { stage.shown("livepreview") }
    }

    @Test fun aStillWithTheSameLookStandsWhileTheGradingWaits() {
        restAfterAStill()
        stage.frames(5)
        rebuild {
            stage.until("the kept still", ::darkStill)
            repeat(10) {
                stage.frames(1)
                assertTrue("frame $it: the kept still", darkStill())
            }
        }
    }
}
