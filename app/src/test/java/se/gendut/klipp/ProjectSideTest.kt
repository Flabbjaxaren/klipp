package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Follow
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.ProjectSide
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TitleFollow
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import se.gendut.klipp.engine.placementOf

/**
 * What an export takes along from its project beside the timeline, the files, the look and the grades: the app keeps the
 * transitions' blur and what titles follow for the open project only, and an export reads them later – and for every
 * frame – perhaps with another project open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectSideTest {
    @After fun clear() { TitleFollow.publish(emptyMap(), emptyMap(), null); TransitionLooks.load(null) }

    // the object moves 0.01 of the frame width to the right per frame (25 fps), from source time 2 s
    private val track = WindowTrack(2.0, 0.04, FloatArray(100) { it * 0.01f }, FloatArray(100) { -it * 0.002f }, FloatArray(100) { 1f }, FloatArray(100) { 1f }, smooth = 0f)
    private val grade = ClipGrade(listOf(GradeNode(1, win = Window(shape = 1, track = track))))
    private val clip = ClipSnap(7, 1, "A", 10.0, 4.0, 2.0, 1.0, null)

    @Test fun anExportsTitlesFollowWhatItsOwnProjectHadThemFollow() {
        // title 5 follows the window on clip 7 in the project the export was ordered in
        val own = TitleFollow.Data(mapOf(5L to Follow(7, 1)), mapOf(7L to grade), mapOf(7L to clip), 1920, 1080)
        assertEquals(0.2f, TitleFollow.offset(5, 10.4, 11.2, 1920, 1080, own)!![0], 1e-5f)
        // another project is opened: what the app has now knows no such follow …
        TitleFollow.publish(emptyMap(), emptyMap(), null)
        assertNull(TitleFollow.offset(5, 10.4, 11.2, 1920, 1080))
        // … but the export's titles are placed from what it took along
        val title = ClipSnap(5, 0, "T", 10.4, 3.6, 0.0, 1.0, null)
        val item = OverlayItem(10.4, 14.0, Overlay.Title(TextSnap("T", 60.0, null, null)), title)
        val still = placementOf(item, 11.2, 1920, 1080)
        val followed = placementOf(item.copy(follow = own), 11.2, 1920, 1080)
        assertNotEquals("the title has moved with the object", still.bgX, followed.bgX, 1e-3f)
        assertEquals(still.bgX + 0.2f * 2f, followed.bgX, 1e-4f)
    }

    @Test fun anExportsTransitionsKeepTheirBlur() {
        TransitionLooks.setBlur(1, 2, 2.5f)
        val side = ProjectSide.frozen()
        // another project: its transitions' amounts are loaded in the first one's place
        TransitionLooks.load(null)
        assertEquals(1f, TransitionLooks.blurOf(1, 2), 0f)
        assertEquals(2.5f, side.blurOf(1, 2), 0f)
        assertEquals(1f, side.blurOf(1, null), 0f)
        // what is built for the open project reads the amounts as they are
        TransitionLooks.setBlur(1, 2, 0.5f)
        assertEquals(0.5f, ProjectSide.live().blurOf(1, 2), 0f)
    }

    /** A move on one edge of a clip has a blur of its own: per side, saved, frozen for an export, and along with a cut. */
    @Test fun aMoveOnOneEdgeHasItsOwnBlur() {
        TransitionLooks.load(null)
        TransitionLooks.setBlur(null, 7, 2f)
        TransitionLooks.setBlur(7, null, 0.5f)
        assertEquals(2f, TransitionLooks.blurOf(null, 7), 0f)
        assertEquals(0.5f, TransitionLooks.blurOf(7, null), 0f)
        assertEquals("not a pair's", 1f, TransitionLooks.blurOf(7, 8), 0f)
        val side = ProjectSide.frozen()
        val saved = org.json.JSONObject(TransitionLooks.toJson().toString())
        TransitionLooks.load(null)
        assertEquals(1f, TransitionLooks.blurOf(null, 7), 0f)
        assertEquals(2f, side.blurOf(null, 7), 0f)
        TransitionLooks.load(saved)
        assertEquals(0.5f, TransitionLooks.blurOf(7, null), 0f)
        TransitionLooks.handOn(7, listOf(9L))
        assertEquals("the end is the last piece's now", 0.5f, TransitionLooks.blurOf(9, null), 0f)
        assertEquals("the start stays the first piece's", 1f, TransitionLooks.blurOf(null, 9), 0f)
        TransitionLooks.load(null)
    }

    /** A clip cut by an edit: the transition out of it starts from its last piece now, and keeps its blur. */
    @Test fun theTransitionOutOfACutClipKeepsItsAmount() {
        TransitionLooks.setBlur(1, 2, 2.5f)
        TransitionLooks.setBlur(5, 1, 0.4f)
        TransitionLooks.handOn(1, listOf(8L, 9L))
        assertEquals(2.5f, TransitionLooks.blurOf(9, 2), 0f)
        assertEquals(2.5f, TransitionLooks.blurOf(8, 2), 0f)
        // the transition into the clip stays with its first piece (the clip's own id)
        assertEquals(0.4f, TransitionLooks.blurOf(5, 1), 0f)
        assertEquals(1f, TransitionLooks.blurOf(5, 9), 0f)
    }
}
