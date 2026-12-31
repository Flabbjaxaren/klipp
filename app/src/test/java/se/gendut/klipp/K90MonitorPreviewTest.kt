package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CoverSizes
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GlStill
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.ScrubFrames
import se.gendut.klipp.engine.StackCover
import java.io.File

/**
 * Which of a clip's stills the monitor shows, read from the screen: the frame grabber's are reddish, the video chain's
 * bluish, and both carry their frame number in the green.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi",
    shadows = [ProjectCoverageEngineShadow::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, K75LayersFrameGrabber::class, K90MonitorChainShadow::class])
class K90MonitorPreviewTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    @Before fun fresh() = K90MonitorChain.reset()
    @After fun back() = K90MonitorChain.reset()

    private fun preview(gs: GradeState? = null) = stage.show { LivePreview(p.controller, p.state, gs = gs) }
    private fun untilGrabbed(frame: Int) = stage.untilColor(K75LayersFrameGrabber.colorOf(1, frame), tol = 0)
    private fun untilChained(frame: Int) = stage.untilColor(K90MonitorChain.colorOf(frame), tol = 0)

    /** One film on V1, 0–4 s, from 1 s into the file. */
    private fun openOne(): Uri = stage.film(1).also { stage.open(mapOf(1L to it), listOf(stage.clip(100, 1, 0.0, 4.0))) }

    @Test fun atRestTheColorPageFetchesOnlyTheStillThatCanBeSeen() {
        val top = stage.film(2)
        CoverSizes.putForTest(top, StackCover.Picture(1280, 720))
        try {
            stage.open(mapOf(1L to stage.film(1), 2L to top), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0)))
            stage.go(2f)
            val gs = GradeState()
            preview(gs)
            stage.until("the still ahead of a drag") { K90MonitorChain.reads.isNotEmpty() }
            assertEquals(listOf(top), K90MonitorChain.reads.map { it.uri })
            assertEquals(2.0, K90MonitorChain.reads.single().sec, 1e-3)
            assertFalse("the player's picture is left alone", stage.shown("livepreview"))
            // frames stepped past are not fetched, the one rested on is
            for (t in listOf(2.04f, 2.08f, 2.12f)) { p.state.playhead = t; stage.frames(2) }
            stage.until("the still of the place rested on") { K90MonitorChain.reads.size > 1 }
            stage.frames(40)
            assertEquals(2, K90MonitorChain.reads.size)
            assertEquals(2.12, K90MonitorChain.reads.last().sec, 1e-3)
            // another page
            gs.active = false
            p.state.playhead = 2.4f
            stage.frames(40)
            assertEquals(2, K90MonitorChain.reads.size)
        } finally { CoverSizes.putForTest(top, null) }
    }

    @Test fun onTheColorPageTheChainsStillFollowsTheGrabbers() {
        openOne()
        preview(GradeState())
        p.state.scrubbing = true
        p.state.playhead = 1f
        untilChained(50)
        // where the chain gives none, the grabber's stands
        K90MonitorChain.gives = { false }
        p.state.playhead = 1.48f
        untilGrabbed(62)
        stage.until("the chain asked") { K90MonitorChain.reads.any { it.sec > 2.4 } }
        stage.frames(20)
        stage.assertColor("it stays", K75LayersFrameGrabber.colorOf(1, 62), tol = 0)
    }

    /** The grabber's conversion goes dark or wildly saturated under a film: even a still already kept is not shown. */
    @Test fun aFilmClipNeverShowsTheGrabbersStillWhileItMoves() {
        val film = openOne()
        val grade = ClipGrade(listOf(GradeNode(1, film = Film())))
        assertTrue(GlStill.wants(grade))
        val gs = GradeState()
        gs.set(100, grade, record = false)
        runBlocking { assertNotNull(Frames.load(p.context, film, 2.0)) }
        K90MonitorChain.gives = { false }
        preview(gs)
        p.state.scrubbing = true
        p.state.playhead = 1f
        stage.until("the chain asked") { K90MonitorChain.reads.isNotEmpty() }
        stage.frames(30)
        assertFalse(stage.shown("livepreview"))
        stage.assertColor("the player's frame stands", K75LayersStage.BEHIND)
        assertFalse(p.state.previewCovers)
    }

    @Test fun aSeekThatWaitsForThePlayerStandsOnTheChainsStill() {
        openOne()
        stage.go(1f)
        p.state.landing = 1.0
        p.state.holdStill = true
        preview(GradeState())
        untilChained(50)
        assertTrue(p.state.previewCovers)
    }

    @Test fun aSeekThatWaitsWithoutTheChainStandsOnTheGrabbers() {
        openOne()
        K90MonitorChain.gives = { false }
        stage.go(1f)
        p.state.landing = 1.0
        p.state.holdStill = true
        preview(GradeState())
        untilGrabbed(50)
    }

    /** Before a gap the player has only black: the clip's last frame, and no chain read past the file's last sample. */
    @Test fun pausedOnAnOutPointTheClipsLastFrameIsShown() {
        stage.open(mapOf(1L to stage.film(1), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 3.0, 2.0)))
        stage.go(2f)
        preview()
        untilGrabbed(74)
        assertTrue(p.state.previewCovers)
        assertTrue(K90MonitorChain.reads.isEmpty())
        p.state.playhead = 2.04f
        stage.untilColor(K75LayersStage.BEHIND)
        assertFalse(p.state.previewCovers)
    }

    // ---------------------------------------------------------------- a grabber with other colours than the file

    /** The file's own blue at 2 s as a scrub frame made ahead, and the still to stand there. */
    private fun heldOverABlueFile(): Uri {
        val film = openOne()
        val root = File(p.context.cacheDir, "k90-scrub").apply { mkdirs() }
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
        stage.go(1f)
        p.state.holdStill = true
        return film
    }

    @Test fun aStillThatIsToStandIsMadeByTheChainWhenTheGrabberIsWrong() {
        val film = heldOverABlueFile()
        preview()
        untilChained(50)
        assertFalse(Frames.trusts(film))
        stage.frames(20)
        stage.assertColor("it stays", K90MonitorChain.colorOf(50), tol = 0)
    }

    @Test fun withoutTheChainTheScrubFrameStandsRatherThanTheWrongColours() {
        K90MonitorChain.gives = { false }
        val film = heldOverABlueFile()
        preview()
        stage.untilColor(Color.BLUE)
        assertFalse(Frames.trusts(film))
        stage.frames(20)
        stage.assertColor("it stays", Color.BLUE)
    }

    // ---------------------------------------------------------------- a title's live values

    @Test fun aTitleDraggedWithoutNewTextKeepsItsOwn() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.title(103, "HEJ", 1.0, 2.0)))
        stage.go(2f)
        preview()
        fun green(c: Int) = Color.green(c) > 170 && Color.red(c) < 90 && Color.blue(c) < 90
        fun drag(text: String?) = ClipProps(103, "title", isAudio = false, x = null, y = null, title = text, textSize = 240f, textColor = 0x00FF00)
        p.state.live = drag(null)
        stage.until("the green title") { stage.count(::green) > 30 }
        val own = stage.count(::green)
        p.state.live = drag("HEJ")
        stage.frames(10)
        assertEquals("the same letters", own, stage.count(::green))
    }
}
