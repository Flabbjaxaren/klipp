package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The strip in Write: its captions take the caption lane's gestures, everything else only moves the playhead. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionWriteStripTest {
    @get:Rule val rule = createComposeRule()

    private val fps = projectFps
    @Before fun rate() { projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private val a = UiCaption(1, 2f, 6f, "Nu ska jag gå", 7)
    private val b = UiCaption(2, 7f, 11f, "Vi ses", 7)
    /** On a track the strip doesn't show. */
    private val other = UiCaption(3, 12f, 15f, "En annan rad", 8)

    private class Backend(val st: EditorState) : PropsBackend by FakeProps() {
        val log = mutableListOf<String>()
        override fun splitCaption(id: Long, at: Float) { log += "split $id ${"%.2f".format(java.util.Locale.ROOT, at)}" }
        /** How far the last move or trim went (s). */
        var by = 0f
        override fun moveCaption(id: Long, dt: Float) { log += "move $id"; by = dt }
        override fun trimCaption(id: Long, inEdge: Boolean, dt: Float) { log += "trim $id"; by = dt }
        override fun swapCaptionTexts(a: UiCaption, b: UiCaption, done: (Boolean) -> Unit) {
            log += "swap ${a.id} ${b.id}"
            st.captions = st.captions.map { c -> when (c.id) { a.id -> c.copy(text = b.text); b.id -> c.copy(text = a.text); else -> c } }
            done(true)
        }
    }

    private var editing by mutableStateOf(true)
    private var shown by mutableStateOf(true)
    private var typed: String? = null

    /** Write open on [a], the playhead in it. */
    private fun write(strip: Boolean = true): Backend {
        val st = EditorState(listOf(Clip(3, "B", ClipKind.VIDEO, 2, 0f, 20f, 0f, 20f, 0))).apply {
            playhead = 3f; magnet = false; markers = emptyList(); hasCaptionLane = true; captions = listOf(a, b, other)
            selectedCaption = 1; editingCaption = true
        }
        val be = Backend(st).also { st.props = it }
        val flush = {
            be.log += "flush"
            typed?.let { t -> st.captions = st.captions.map { if (it.id == 1L) it.copy(text = t) else it } }
            typed = null
        }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) {
            if (shown) Timeline(st, Tool.SELECT, Modifier.fillMaxSize(),
                if (strip) Placement(st, PanelTask.CAPTION, captionTrack = 7, captionEditing = editing, flushCaption = flush) else null)
        } } }
        rule.waitForIdle()
        return be
    }

    /** 16 dp a second; the caption lane is 28–58 dp down. */
    private fun at(sec: Float, yDp: Float = 43f) = rule.density.density.let { Offset(sec * 16f * it, yDp * it) }
    private fun TouchInjectionScope.go(from: Offset, to: Offset, steps: Int = 8) { for (i in 1..steps) moveTo(from + (to - from) * (i / steps.toFloat())) }
    private fun touch(block: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag("timeline").performTouchInput(block); rule.waitForIdle() }
    /** (long after the one before: no double tap) */
    private fun tap(where: Offset) { rule.mainClock.advanceTimeBy(1000); touch { advanceEventTime(1000); down(where); advanceEventTime(30); up() } }
    private fun drag(from: Offset, to: Offset) = touch { down(from); go(from, to); up() }

    private fun Backend.edits() = log.filter { it != "flush" }
    private fun assertOpen(id: Long, be: Backend) {
        assertEquals(id, be.st.selectedCaption)
        assertTrue("Write stays open", be.st.editingCaption)
    }

    @Test fun aTapNeverLetsGoOfTheOpenCaption() {
        val be = write()
        tap(at(4f))
        assertOpen(1, be)
        tap(at(6.5f))
        assertOpen(1, be)
        assertEquals("the gap seeks", 6.5f, be.st.playhead, 0.05f)
        tap(at(9f))
        assertOpen(2, be)
        assertEquals("the playhead goes into the one opened", 7f, be.st.playhead, 1e-3f)
        assertEquals(emptyList<String>(), be.edits())
    }

    /** Right beside the open caption its edge can be grabbed: a drag there trims it, a tap opens the block under the finger. */
    @Test fun aTapOnTheNeighborWithinTheOpenOnesReachOpensTheNeighbor() {
        val be = write()
        rule.runOnUiThread { be.st.captions = listOf(a, b.copy(start = 6f, end = 8f), other) }
        rule.waitForIdle()
        tap(at(6.5f))
        assertOpen(2, be)
        assertEquals("into the one opened", 6f, be.st.playhead, 1e-3f)
        tap(at(5.7f))
        assertOpen(1, be)
        assertEquals(2f, be.st.playhead, 1e-3f)
        assertEquals("nothing is edited", emptyList<String>(), be.edits())
        rule.mainClock.advanceTimeBy(2000)
        drag(at(6.4f), at(5f))
        assertEquals("the edge is still the open one's", listOf("trim 1"), be.edits())
        assertOpen(1, be)
    }

    @Test fun twoTapsOpenTheKeyboard() {
        val be = write()
        touch { down(at(4f)); advanceEventTime(30); up(); advanceEventTime(100); down(at(4f)); advanceEventTime(30); up() }
        assertOpen(1, be)
        assertEquals(1L, be.st.captionWrite.keyboard)
    }

    @Test fun onlyTheTrackThatIsDrawnIsTouched() {
        val be = write()
        tap(at(13f))
        assertOpen(1, be)
        assertEquals("nothing is drawn there: it seeks", 13f, be.st.playhead, 0.05f)
        drag(at(13f), at(13f, 91f))
        assertEquals(emptyList<String>(), be.log)
    }

    @Test fun whatIsTypedIsSavedBeforeASplit() {
        val be = write()
        drag(at(4f), at(4f, 91f))
        assertEquals(listOf("flush", "split 1 4.00"), be.log)
        assertOpen(1, be)
        assertTrue("the playhead stays in the first part", be.st.playhead >= 2f && be.st.playhead < 4f)
    }

    @Test fun aSwapTakesWhatWasTypedAndIsFollowed() {
        val be = write()
        typed = "Nu ska jag inte gå"
        drag(at(4f), at(9.5f))
        assertEquals(listOf("flush", "swap 1 2"), be.log)
        assertEquals(listOf("Vi ses", "Nu ska jag inte gå"), be.st.captions.take(2).map { it.text })
        assertEquals("the times stay", listOf(2f to 6f, 7f to 11f), be.st.captions.take(2).map { it.start to it.end })
        assertOpen(2, be)
        assertEquals(7f, be.st.playhead, 1e-3f)
    }

    @Test fun aTrimLeavesThePlayheadInTheCaption() {
        val be = write()
        drag(at(5.9f), at(4.4f))
        assertEquals(listOf("trim 1"), be.edits())
        assertOpen(1, be)
        assertTrue("${be.st.playhead}", be.st.playhead > 4.25f && be.st.playhead < 4.55f)
    }

    @Test fun aTrimSnapsToThePlayheadWithTheMagnetOnOnly() {
        for ((magnet, by) in listOf(true to -2f, false to -1.5f)) {
            val be = held ?: write().also { held = it }
            rule.runOnUiThread { be.st.magnet = magnet; be.st.playhead = 4f }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(2000)
            drag(at(5.9f), at(4.4f))
            assertEquals("trim 1", be.edits().last())
            assertEquals("magnet $magnet", by, be.by, 0.05f)
        }
    }
    private var held: Backend? = null

    /** Simple mode's Write: its own magnet decides for a trim and a move, whatever the advanced mode's choice is. */
    @Test fun inSimpleModeWritesOwnMagnetDecides() {
        val be = write()
        rule.runOnUiThread { be.st.simple = true; be.st.markers = listOf(13f) }
        for ((magnet, trim, move) in listOf(Triple(true, -2f, 2f), Triple(false, -1.5f, 1.7f))) {
            rule.runOnUiThread { be.st.writeMagnet = magnet; be.st.playhead = 4f; be.st.selectedCaption = 1 }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(2000)
            drag(at(5.9f), at(4.4f))
            assertEquals("trim 1", be.edits().last())
            assertEquals("trim, magnet $magnet", trim, be.by, 0.05f)
            rule.runOnUiThread { be.st.playhead = 3f }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(2000)
            // (its end goes to 12.7: 0.3 s from the marker)
            drag(at(9f), at(10.7f))
            assertEquals("move 2", be.edits().last())
            assertEquals("move, magnet $magnet", move, be.by, 0.05f)
            assertTrue("the simple timeline snaps", be.st.magnet)
        }
    }

    @Test fun aMoveSnapsToAMarkerButNotToAnotherTrack() {
        val be = write()
        rule.runOnUiThread { be.st.magnet = true }
        rule.waitForIdle()
        // (19 dp, past the 16 dp slop here; its end goes to 12.2: 0.2 s from the other track's caption, which would give 1.0)
        drag(at(9f), at(10.2f))
        assertEquals(listOf("move 2"), be.edits())
        assertEquals("not to the other track", 1.2f, be.by, 0.05f)
        // (the backend here moves nothing: the caption is back at 7–11. The playhead went with the drag, and goes back
        // out of its reach: the marker is all there is to snap to)
        rule.runOnUiThread { be.st.markers = listOf(13f); be.st.playhead = 3f; be.by = 0f }
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        // (its end goes to 12.7: 0.3 s from the marker)
        drag(at(9f), at(10.7f))
        assertEquals("a move of its own", listOf("move 2", "move 2"), be.edits())
        assertEquals("its end on the marker", 2f, be.by, 0.05f)
    }

    @Test fun anotherCaptionIsOpenedWhenItsDragIsDone() {
        val be = write()
        touch { down(at(9f)); go(at(9f), at(10.5f)); cancel() }
        assertOpen(1, be)
        assertEquals("the playhead goes back", 3f, be.st.playhead, 1e-3f)
        drag(at(9f), at(10.5f))
        assertEquals(listOf("move 2"), be.edits())
        assertOpen(2, be)
    }

    /** Each drag stopped halfway by [stop], then lifted. */
    private fun stopped(stop: (Backend) -> Unit, start: (Backend) -> Unit) {
        val be = write()
        for (to in listOf(at(4f, 91f), at(9.5f), at(5f))) {
            touch { down(at(4f)); go(at(4f), to) }
            rule.runOnUiThread { stop(be) }
            rule.waitForIdle()
            rule.onRoot().performTouchInput { up() }
            rule.waitForIdle()
            assertEquals(emptyList<String>(), be.edits())
            assertEquals(listOf(a, b, other), be.st.captions)
            assertEquals("the playhead goes back", 3f, be.st.playhead, 1e-3f)
            assertOpen(1, be)
            rule.runOnUiThread { start(be) }
            rule.waitForIdle()
        }
        drag(at(4f), at(4f, 91f))
        assertEquals("and works again after", listOf("split 1 4.00"), be.edits())
    }

    @Test fun aStripLockedUnderTheFingerChangesNothing() = stopped({ editing = false }) { editing = true }
    @Test fun aStripGoneUnderTheFingerChangesNothing() = stopped({ shown = false }) { shown = true }
    @Test fun theKeyboardUnderTheFingerChangesNothing() = stopped({ it.st.keyboard(true) }) { it.st.keyboard(false) }

    @Test fun aLockedStripOnlySeeks() {
        editing = false
        val be = write()
        drag(at(4f), at(9.5f))
        assertEquals(9.5f, be.st.playhead, 0.3f)
        drag(at(4f), at(4f, 91f))
        assertEquals(emptyList<String>(), be.log)
        assertOpen(1, be)
    }

    @Test fun clipsAndTheLassoAreOutOfReach() {
        val be = write()
        val clips = be.st.clips
        drag(at(4f, 200f), at(8f, 200f))
        assertEquals("a track seeks", 8f, be.st.playhead, 0.3f)
        touch { down(at(11.6f)); advanceEventTime(1000); go(at(11.6f), at(10f, 200f)); up() }
        assertSame(clips, be.st.clips)
        assertFalse(be.st.groupSelected)
        assertEquals(null, be.st.selected)
        assertEquals(emptyList<String>(), be.log)
        assertOpen(1, be)
        val zoom = be.st.timelineZoom.floatValue
        touch {
            down(0, at(8f, 200f)); down(1, at(10f, 200f))
            for (i in 1..8) { updatePointerTo(0, at(8f - i * 0.4f, 200f)); updatePointerTo(1, at(10f + i * 0.4f, 200f)); move() }
            up(0); up(1)
        }
        assertTrue("two fingers zoom", be.st.timelineZoom.floatValue > zoom)
        assertSame(clips, be.st.clips)
    }

    @Test fun theWholeTimelineKeepsWriteOpenToo() {
        val be = write(strip = false)
        // (two caption tracks: the upper row is a's and b's)
        for (where in listOf(at(4f, 35f), at(6.5f, 35f), at(20.5f, 130f))) {
            tap(where)
            assertOpen(1, be)
        }
        // nothing can save what is typed from here: the texts are left alone
        drag(at(4f, 35f), at(4f, 91f))
        drag(at(4f, 35f), at(9.5f, 35f))
        assertTrue(be.log.toString(), be.log.none { it.startsWith("split") || it.startsWith("swap") })
    }
}
