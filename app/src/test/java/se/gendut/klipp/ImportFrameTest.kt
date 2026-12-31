package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ImportFrameTest {
    @get:Rule val rule = createComposeRule()
    @After fun reset() { Thumbs.testSource = null }

    @Test fun portraitInWideList() = checkEdges(true, 160, 90)
    @Test fun portraitInGrid() = checkEdges(true, 160, 160)
    @Test fun landscapeInGrid() = checkEdges(false, 160, 160)

    private fun checkEdges(portrait: Boolean, w: Int, h: Int) {
        val bitmap = Bitmap.createBitmap(if (portrait) 90 else 160, if (portrait) 160 else 90, Bitmap.Config.ARGB_8888)
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            bitmap.setPixel(x, y, when (if (portrait) y else x) {
                in 0..19 -> Color.RED
                in 140..159 -> Color.BLUE
                else -> Color.GREEN
            })
        }
        Thumbs.testSource = { _, _ -> bitmap.asImageBitmap() }
        rule.setContent { Thumb(Uri.parse("file:///edges.mp4"), Modifier.size(w.dp, h.dp).testTag("thumb")) }
        rule.waitForIdle()
        val shot = rule.onNodeWithTag("thumb").captureToImage().asAndroidBitmap()
        fun sample(percent: Int) = if (portrait) shot.getPixel(shot.width / 2, shot.height * percent / 100)
            else shot.getPixel(shot.width * percent / 100, shot.height / 2)
        assertEquals(Color.RED, sample(5))
        assertEquals(Color.GREEN, sample(50))
        assertEquals(Color.BLUE, sample(95))
    }

    @Test fun portraitCanOpenFullscreen() {
        val state = EditorState()
        val media = se.gendut.klipp.engine.MediaInfo(
            1, "portrait.mp4", null, 4.0, true, false, 360, 640, 25.0, null, null,
        )
        var opened = 0
        rule.setContent {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val src = androidx.compose.runtime.remember { se.gendut.klipp.engine.SourcePlayback(ctx) }
            androidx.compose.runtime.DisposableEffect(src) { onDispose { src.release() } }
            KlippTheme {
                SourcePanel(media, Uri.parse("file:///portrait.mp4"), src, state,
                    setMarks = { _, _ -> true }, edit = { _, done -> done() }, onClose = {}, onFullscreen = { opened++ })
            }
        }
        rule.onNodeWithTag("source:picture").performTouchInput { doubleClick() }
        rule.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun replayFromInUnlessItIsTheLastFrame() {
        assertEquals(0.0, sourceRestart(null, 4.0, 0.04), 0.0)
        assertEquals(1.2, sourceRestart(1.2, 4.0, 0.04), 0.0)
        assertEquals(0.0, sourceRestart(3.96, 4.0, 0.04), 0.0)
        assertEquals(0.0, sourceRestart(4.0, 4.0, 0.04), 0.0)
    }

    @Test fun displayAspect() {
        assertEquals(9f / 16f, sourceAspect(1080, 1920), 0f)
        assertEquals(1f, sourceAspect(720, 720), 0f)
        assertEquals(16f / 9f, sourceAspect(1080, 0), 0f)
    }
}
