package se.gendut.klipp

import android.graphics.Rect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The monitor gets another size: its surface doesn't. A paused surface given one showed its old frame cropped, or a frame
 * at the wrong scale, until the player had drawn again – as filmed, and for good when the app began with a small monitor.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class MonitorBufferChangeTest {
    @get:Rule(order = 0) val project = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private val cover = SurfaceCover()
    private var height by mutableStateOf(320.dp)
    private var window by mutableStateOf(IntSize(1233, 2673))
    private val state get() = project.state
    private val holder get() = cover.surfaceView!!.holder as K75SurfaceHolder

    private val info = object : WindowInfo {
        override val isWindowFocused = true
        override val containerSize: IntSize get() = window
    }

    /** An upright film, paused at 1 s in a monitor [at] high. */
    private fun monitor(at: Dp = 320.dp, before: () -> Unit = {}) {
        project.k75Open("format") { it.k75Sequence().put("width", 1080).put("height", 1920) }
        before()
        height = at
        state.playhead = 1f
        val player = players.program()
        player.update(project.controller.snapshot, project.controller::uriOf, state.monitorTime())
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalWindowInfo provides info) {
                KlippTheme {
                    ProgramMonitor(project.controller, player, state, null, modifier = Modifier.size(360.dp, height),
                        onFullscreen = {}, cover = cover, onImport = {})
                }
            }
        }
        rule.k75Step(500)
    }

    private fun resize(to: Dp) { height = to; rule.k75Step(400) }

    /** From the largest to the smallest and back, paused, playing and landing: one surface, given its size once. */
    @Test fun theSurfaceHasOneSizeHoweverTheMonitorIsMade() {
        monitor(440.dp)
        val view = cover.surfaceView!!
        val moves = listOf<(Boolean) -> Unit>({ }, { state.playing = it }, { state.landing = if (it) 1.0 else null }, { state.scrubbing = it })
        for (move in moves) {
            move(true)
            for (h in listOf(120, 121, 300, 440, 120, 440)) {
                resize(h.dp)
                assertSame(view, cover.surfaceView)
                assertEquals("the view follows", h * 3f, view.height.toFloat(), 2f)
                assertNull("nothing to hide", cover.standing)
            }
            move(false)
            rule.k75Step(400)
        }
        assertEquals(listOf(Rect(0, 0, 720, 1280)), holder.given)
    }

    /** As the app starts with the monitor as it was left: the size is there before anything has been measured. */
    @Test fun aSmallMonitorBeginsWithTheSizeItKeeps() {
        monitor(120.dp)
        assertEquals(listOf(Rect(0, 0, 720, 1280)), holder.given)
        resize(440.dp)
        assertEquals(listOf(Rect(0, 0, 720, 1280)), holder.given)
    }

    /** Split screen, a phone unfolded or turned. */
    @Test fun anotherWindowIsNoOtherSurface() {
        monitor()
        for (w in listOf(IntSize(2673, 1233), IntSize(1233, 900), IntSize(2200, 2400))) { window = w; rule.k75Step(400) }
        assertEquals(1, holder.given.size)
    }

    @Test fun anotherFormatIsAnotherSize() {
        monitor()
        val view = cover.surfaceView!!
        project.k75Open("wide") { it.k75Sequence().put("width", 1920).put("height", 1080) }
        rule.k75Step(400)
        assertSame(view, cover.surfaceView)
        assertEquals(listOf(Rect(0, 0, 720, 1280), Rect(0, 0, 1280, 720)), holder.given)
    }

    /** What can be zoomed has the full size, and keeps it too: the view itself doesn't follow the monitor. */
    @Test fun aTextureKeepsItsFullSize() {
        monitor { state.pinEdit = 999L }
        val view = checkNotNull(cover.textureView)
        fun size() = IntSize(view.width, view.height)
        assertEquals(IntSize(1080, 1920), size())
        for (h in listOf(120, 440, 200)) {
            resize(h.dp)
            window = IntSize(1233, 600 + h)
            rule.k75Step(200)
            assertSame(view, cover.textureView)
            assertEquals("at $h dp", IntSize(1080, 1920), size())
        }
    }

    /** Laid out at its own size, seen over all of its room and nowhere else. */
    @Test fun whatKeepsItsSizeFillsTheRoomItIsGiven() {
        var room by mutableStateOf(60.dp)
        var laidOut = IntSize.Zero
        rule.setContent {
            Box(Modifier.size(200.dp).background(Color.Green).testTag("around")) {
                Box(Modifier.size(room)) {
                    Box(Modifier.fillMaxSize().heldSize(IntSize(300, 500)).onSizeChanged { laidOut = it }.background(Color.Red))
                }
            }
        }
        for (r in listOf(60, 150, 30)) {
            room = r.dp
            rule.waitForIdle()
            assertEquals(IntSize(300, 500), laidOut)
            val shot = rule.onNodeWithTag("around").captureToImage().asAndroidBitmap()
            val edge = r * 3
            for ((x, y) in listOf(2 to 2, edge - 3 to 2, 2 to edge - 3, edge - 3 to edge - 3))
                assertEquals("inside $r dp at $x, $y", android.graphics.Color.RED, shot.getPixel(x, y))
            for ((x, y) in listOf(edge + 3 to 2, 2 to edge + 3))
                assertEquals("outside $r dp at $x, $y", android.graphics.Color.GREEN, shot.getPixel(x, y))
        }
    }
}
