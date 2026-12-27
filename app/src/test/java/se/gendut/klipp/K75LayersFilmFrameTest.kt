package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ScrubFrames
import java.io.File

/**
 * Which frame of which file the preview shows: the frame grabber stands in with frames that carry their file and number
 * ([K75LayersFrameGrabber]), and the numbers are read back from the monitor.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [K75LayersStills::class, ProjectCoverageEngineShadow::class, K75LayersFrameGrabber::class])
class K75LayersFilmFrameTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    private fun preview() = stage.show { LivePreview(p.controller, p.state) }
    private fun scrubTo(t: Float) { p.state.scrubbing = true; p.state.playhead = t }
    private fun untilFrame(file: Int, frame: Int, x: Float = 0.5f) = stage.untilColor(K75LayersFrameGrabber.colorOf(file, frame), x, tol = 0)

    @Test fun eachPlaceShowsItsClipsOwnSourceFrame() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 3.0)))
        preview()
        scrubTo(0f)
        untilFrame(1, 25)
        scrubTo(1f)
        untilFrame(1, 50)
        // one frame on: another picture
        scrubTo(1.04f)
        untilFrame(1, 51)
        scrubTo(1.96f)
        untilFrame(1, 74)
        scrubTo(2f)
        untilFrame(2, 25)
        // at the film's end its last frame, never one past the clip's out point
        scrubTo(5f)
        untilFrame(2, 99)
    }

    @Test fun speedReverseAndFreezeChangeTheFrameNotThePlace() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2), 3L to stage.film(3)), listOf(
            stage.clip(100, 1, 0.0, 2.0, "speed" to 2.0), stage.clip(101, 2, 2.0, 2.0, "reverse" to true), stage.clip(102, 3, 4.0, 2.0, "hold" to 4.0)))
        preview()
        scrubTo(1f)
        untilFrame(1, 75)
        // 0.52 s into the reversed clip: that far back from its out point (3 s)
        scrubTo(2.52f)
        untilFrame(2, 62)
        scrubTo(4f)
        untilFrame(3, 100)
        scrubTo(5.52f)
        untilFrame(3, 100)
    }

    @Test fun bothLayersShowTheSameMoment() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, "scale" to 50.0)))
        preview()
        for ((t, below, above) in listOf(Triple(1f, 50, 25), Triple(2f, 75, 50), Triple(1.48f, 62, 37))) {
            scrubTo(t)
            untilFrame(2, above)
            // (one scene: by the time the upper layer is at the new place, the lower is too)
            stage.assertColor("the lower layer at $t", K75LayersFrameGrabber.colorOf(1, below), 0.1f, 0.1f, tol = 0)
        }
    }

    @Test fun theScrubFramesColoursWinOverAGrabberThatHasThemWrong() {
        val film = stage.film(1)
        stage.open(mapOf(1L to film), listOf(stage.clip(100, 1, 0.0, 4.0)))
        // the file's own blue at 2 s, made ahead; the grabber makes the same frame another colour
        val root = File(p.context.cacheDir, "k75-scrub").apply { mkdirs() }
        ScrubFrames.useRoot(root)
        val key = ScrubFrames.keyOf(film)
        File(root, ScrubFrames.dirName(key)).apply {
            mkdirs()
            File(this, "key").writeText(key)
            File(this, "klar").createNewFile()
            val b = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            File(this, "2000.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 100, it) }
        }
        assertEquals(setOf(2000L), ScrubFrames.indexOf(key).keys)
        assertTrue(Frames.trusts(film))
        preview()
        scrubTo(1f)
        stage.untilColor(Color.BLUE)
        stage.until("the grabber's still compared") { !Frames.trusts(film) }
        stage.frames(10)
        stage.assertColor("the file's own colours stay", Color.BLUE)
        assertNull("the wrong still isn't handed out from the cache either", Frames.cached(film, 2.0))
    }

    // ---------------------------------------------------------------- the trim monitor

    private fun trimmed(): Pair<Int, Int> = stage.at(0.5f, 0.5f).let { Color.red(it) / 60 to Color.green(it) }

    @Test fun aTrimShowsTheEdgesFrameWithoutTheScrub() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0)))
        preview()
        p.state.trimView = TrimView(1, 2.0)
        stage.until("the frame at the edge") { stage.shown("trimframe") && trimmed().first == 1 }
        val start = trimmed().second
        assertTrue("$start", start in 49..51)
        // an out point is the end of the frame before it
        p.state.trimView = TrimView(1, 2.0, ending = true)
        stage.until("the clip's last frame") { trimmed().second == start - 1 }
        p.state.trimView = TrimView(1, 3.0)
        stage.until("the edge moved on") { trimmed() == 1 to start + 25 }
        p.state.trimView = null
        stage.untilColor(K75LayersStage.BEHIND)
        assertFalse(stage.shown("trimframe"))
    }

    @Test fun aRollShowsBothSidesOfTheCutWithALineBetween() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 2.0)))
        preview()
        fun files() = Color.red(stage.at(0.25f, 0.5f)) / 60 to Color.red(stage.at(0.75f, 0.5f)) / 60
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(2, 1.0))
        stage.until("the trimmed clip to the left") { stage.shown("trimframe2") && files() == 1 to 2 }
        stage.assertColor("the line", K.Primary.toArgb(), 0.5f, 0.5f, tol = 8)
        stage.assertColor("above the fitted frames", Color.BLACK, 0.25f, 0.05f)
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(2, 1.0), pairLeft = true)
        stage.until("the trimmed clip to the right") { files() == 2 to 1 }
        // a file that isn't there leaves its own half black, not the other
        p.state.trimView = TrimView(1, 2.0, pair = TrimView(77, 1.0))
        stage.untilColor(Color.BLACK, 0.75f)
        assertEquals(1, Color.red(stage.at(0.25f, 0.5f)) / 60)
    }

    // ---------------------------------------------------------------- the stills' cache

    @Test fun aStillIsReadOnceAndADamagedFileGivesNone() = runBlocking {
        val film = stage.film(3)
        assertNull(Frames.cached(film, 1.0))
        val first = checkNotNull(Frames.loadTimed(p.context, film, 1.0))
        assertEquals(1.0, first.first, 0.0)
        assertSame(first.second, Frames.load(p.context, film, 1.0))
        assertSame(first.second, Frames.cached(film, 1.0))
        assertNull("the next frame is another", Frames.cached(film, 1.04))
        // the same bytes no longer readable: the still read before is kept, a new one isn't made up
        val broken = stage.damaged("mp4")
        assertNull(Frames.load(p.context, broken, 1.0))
        assertNull(Frames.cached(broken, 1.0))
        assertNull(Frames.loadAlike(p.context, broken, 1.0, null))
    }

    @Test fun aPictureIsReadOnceForAllTimes() = runBlocking {
        val picture = stage.plain(Color.BLUE)
        assertNull(Frames.cachedPicture(picture))
        val read = Frames.loadPicture(p.context, picture)
        assertNotNull(read)
        assertSame(read, Frames.cachedPicture(picture))
        // (its file gone: what was read is still shown)
        File(checkNotNull(picture.path)).delete()
        assertSame(read, Frames.loadPicture(p.context, picture))
        assertNull(Frames.loadPicture(p.context, stage.damaged()))
        assertNull(Frames.loadPicture(p.context, Uri.fromFile(File(p.context.filesDir, "gone.png"))))
    }
}
