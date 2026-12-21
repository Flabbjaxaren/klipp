package se.gendut.klipp

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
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

/**
 * The color page's small pictures of the clips show the clips as graded – the clip's grade and the timeline's look –
 * and follow a change. They were the source's own pictures, whatever the grade.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ClipThumbGradeTest {
    @get:Rule val rule = createComposeRule()
    private val uri = Uri.parse("file:///thumb-grade-test.mp4")
    private val clips = listOf(ColorClip(1, "a", 0f, 8f, uri, 0.0, 2), ColorClip(2, "b", 8f, 13f, uri, 0.0, 2))
    private val gray = Bitmap.createBitmap(240, 135, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }.asImageBitmap()
    private val dark = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f))))
    private val bright = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = 0.5f))))

    @Before fun pictures() { Thumbs.testSource = { _, _ -> gray } }
    @After fun files() { Thumbs.testSource = null }

    private fun strip(gs: GradeState, look: () -> Look = { Look.NONE }) {
        val st = EditorState().apply { playhead = 0f; selected = 1L }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalTimelineLook provides look) { Box(Modifier.fillMaxSize()) { ClipStrip(clips, 1L, gs, st) {} } } } }
        rule.waitForIdle()
    }

    /** The green of the clip's picture in the strip, [x] of the way across it (0..255). */
    private fun level(clip: Long, x: Float = 0.5f): Int {
        val b = rule.onNodeWithTag("colorClip:$clip").captureToImage().asAndroidBitmap()
        return (b.getPixel((b.width * x).toInt(), b.height / 2) shr 8) and 255
    }
    private fun until(what: String, ok: () -> Boolean) {
        runCatching { rule.waitUntil(5000) { ok() } }
        assertTrue(what, ok())
    }

    @Test fun aGradedClipsPictureIsGraded() {
        val gs = GradeState().apply { set(2, dark, record = false) }
        strip(gs)
        until("the graded clip's picture is darker than its source (${level(2)})") { level(2) < 100 }
        // (the clip without a grade: the source's picture as it is)
        assertEquals(128f, level(1, 0.75f).toFloat(), 3f)
    }

    @Test fun thePictureFollowsTheGrade() {
        val gs = GradeState()
        strip(gs)
        until("ungraded: the source's picture (${level(2)})") { kotlin.math.abs(level(2) - 128) <= 3 }
        rule.runOnIdle { gs.set(2, dark, record = false) }
        until("graded darker: the picture is (${level(2)})") { level(2) < 100 }
        // a drag's live values, before anything is saved
        rule.runOnIdle { gs.setLive(2, bright) }
        until("dragged brighter: the picture is (${level(2)})") { level(2) > 150 }
        // the grade removed: the source's picture again
        rule.runOnIdle { gs.releaseOriginal(); gs.set(2, ClipGrade(), record = false) }
        until("reset: the source's picture (${level(2)})") { kotlin.math.abs(level(2) - 128) <= 3 }
    }

    @Test fun theSelectedClipsFilmstripIsGraded() {
        val gs = GradeState()
        strip(gs)
        until("ungraded (${level(1, 0.5f)}, ${level(1, 0.75f)})") { kotlin.math.abs(level(1, 0.5f) - 128) <= 3 && kotlin.math.abs(level(1, 0.75f) - 128) <= 3 }
        rule.runOnIdle { gs.set(1, dark, record = false) }
        until("graded darker: every part of the filmstrip is (${level(1, 0.5f)}, ${level(1, 0.75f)})") { level(1, 0.5f) < 100 && level(1, 0.75f) < 100 }
    }

    @Test fun theTimelineLookIsOnThePictures() {
        var look by mutableStateOf(Look.NONE)
        strip(GradeState()) { look }
        until("no look: the source's picture (${level(2)})") { kotlin.math.abs(level(2) - 128) <= 3 }
        rule.runOnIdle { look = Look(exposure = -1f) }
        until("a darker look: the pictures are (${level(2)}, ${level(1, 0.75f)})") { level(2) < 100 && level(1, 0.75f) < 100 }
    }

    @Test fun aPictureIsMadeOncePerGrade() {
        val raw = gray
        kotlinx.coroutines.runBlocking {
            // nothing colors it: the source's picture itself
            assertSame(raw, GradedThumbs.of("p", 0.0, raw, null, Look.NONE, 0))
            assertSame(raw, GradedThumbs.of("p", 0.0, raw, ClipGrade(), Look.NONE, 0))
            val a = GradedThumbs.of("p", 0.0, raw, dark, Look.NONE, 0)
            assertTrue("graded darker", (a.asAndroidBitmap().getPixel(10, 10) shr 8) and 255 < 100)
            assertSame("the same grade: the picture kept", a, GradedThumbs.of("p", 0.0, raw, dark, Look.NONE, 0))
            val b = GradedThumbs.of("p", 0.0, raw, bright, Look.NONE, 0)
            assertTrue("another grade: another picture", (b.asAndroidBitmap().getPixel(10, 10) shr 8) and 255 > 150)
            // another place has its own
            assertTrue(GradedThumbs.of("q", 0.0, raw, bright, Look.NONE, 0) !== b)
        }
    }

    @Test fun filmstripFollowsSameClipAfterSlipSpeedAndFreezeEdits() {
        var clip by mutableStateOf(Clip(1, "a", ClipKind.VIDEO, 0, 0f, 4f, 0f, 100f, 0))
        val requested = mutableListOf<Double>()
        Thumbs.testSource = { _, time -> requested += time; gray }
        rule.setContent {
            val c = clip
            Filmstrip(c, uri, { c.srcIn.toDouble() to (c.srcIn + c.length * c.speed).toDouble() },
                { 192f }, Modifier.fillMaxSize())
        }
        rule.runOnIdle {
            assertEquals(listOf(0.0, 1.0, 2.0, 3.0), requested)
            requested.clear()
            clip = clip.copy(srcIn = 10f, speed = 2f)
        }
        rule.runOnIdle {
            assertEquals(listOf(11.0, 13.0, 15.0, 17.0), requested)
            requested.clear()
            clip = clip.copy(hold = true, srcIn = 25f)
        }
        rule.runOnIdle { clip = clip.copy(srcIn = 35f) }
        rule.runOnIdle { assertEquals(listOf(25.0, 35.0), requested) }
    }
}
