package se.gendut.klipp

import android.graphics.Rect
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class WriteMonitorTest {
    @get:Rule(order = 0) val project = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    @Test fun portraitSurfaceKeepsItsBufferThroughTypingAndReturn() {
        project.k75Open("portrait") { it.k75Sequence().put("width", 1080).put("height", 1920) }
        val state = project.state
        state.playhead = 1f
        state.writeMotion.page = true
        val player = players.program()
        player.update(project.controller.snapshot, project.controller::uriOf, state.monitorTime())
        val cover = SurfaceCover()
        var height by mutableStateOf(320.dp)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                ProgramMonitor(project.controller, player, state, null, modifier = Modifier.size(360.dp, height),
                    onFullscreen = {}, cover = cover, onImport = {})
            }
        }
        rule.k75Step(500)
        val view = checkNotNull(cover.surfaceView)
        val buffer = Rect(view.holder.surfaceFrame)
        val originalHeight = view.height
        assertTrue(buffer.height() > 0)
        assertEquals(9f / 16, buffer.width().toFloat() / buffer.height(), 0.02f)
        openCaptionWriteHere(state, null)
        assertTrue(state.captionWriteShown)
        for (h in listOf(230, 150, 230, 150, 230, 320)) {
            if (h == 320) closeCaptionWrite(state)
            height = h.dp
            // (long enough for anything that would answer the new size)
            rule.k75Step(750)
            assertSame(view, cover.surfaceView)
            assertEquals("at $h dp", buffer, view.holder.surfaceFrame)
            assertEquals(9f / 16, view.width.toFloat() / view.height, 0.02f)
            if (h == 150) assertTrue(view.height < originalHeight)
        }
        assertEquals(originalHeight, view.height)
        // (not even for a moment on the way)
        assertEquals("one size, from the start", listOf(buffer), (view.holder as K75SurfaceHolder).given)
    }
}
