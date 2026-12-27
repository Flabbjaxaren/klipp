package se.gendut.klipp

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.captionAddTiming

/** A new line at the end of a caption: snap, plus, After, Next and saving all take the first frame that is free there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionFreeFrameTest {
    @get:Rule val rule = createComposeRule()

    private val rates = listOf(24000.0 / 1001, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0)
    private val saved = projectFps
    @Before fun rate() { projectFps = 25.0 }
    @After fun rateBack() { projectFps = saved }

    /** Saves as the app and the engine do: the start through captionAddTiming, refused where a caption already covers it. */
    private class Backend(val st: EditorState, val fake: FakeProps, exact: List<Pair<Double, Double>>) : PropsBackend by fake {
        /** The captions' times before they became Floats. */
        val times = exact.toMutableList()
        val starts = ArrayList<Double>()
        var refused = 0
        private var next = 100L
        override fun saveWrittenCaption(slot: CaptionSlot, text: String, track: Long?, newTrackName: String, done: (Long?, Long?) -> Unit) {
            val (tick, len) = captionAddTiming(slot.start, slot.length.toDouble(), projectFps)
            val at = tick.toDouble() / TICKS_PER_SECOND
            if (times.any { (a, b) -> at >= a - 1e-9 && at < b - 1e-9 }) { refused++; done(null, null); return }
            val end = minOf(at + Math.floor(len * projectFps) / projectFps, times.filter { it.first > at }.minOfOrNull { it.first } ?: Double.MAX_VALUE)
            times += at to end
            starts += at
            val id = next++
            st.captions = (st.captions + UiCaption(id, at.toFloat(), end.toFloat(), text, track = track!!)).sortedBy { it.start }
            done(id, track)
        }
    }

    private fun editor(vararg exact: Pair<Double, Double>): Backend {
        val st = EditorState(emptyList())
        st.captions = exact.mapIndexed { i, (a, b) -> UiCaption(i + 1L, a.toFloat(), b.toFloat(), "Rad ${i + 1}", track = 10) }
        return Backend(st, FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", exact.size, true), CaptionTrackUi(20, "Annat", 0, true)) }, exact.toList())
            .also { st.props = it }
    }

    private fun frame(t: Double) = Math.round(t * projectFps)
    private fun write(st: EditorState) = Placement(st, PanelTask.CAPTION, captionTrack = 10, flushCaption = {})

    /** Every rate, near the start and an hour in: an end on a frame, and ends between two on both sides of the middle. */
    private fun everyEnd(test: (end: Double, free: Long, what: String) -> Unit) {
        for (fps in rates) for (sec in listOf(5.44, 3600.0)) for (past in listOf(0.0, 0.03, 0.4, 0.6, 0.97)) {
            projectFps = fps
            val n = Math.round(sec * fps)
            test((n + past) / fps, if (past == 0.0) n else n + 1, "$fps fps, frame $n + $past")
        }
    }

    @Test fun snapPlusDoneAndNextUseTheFirstFreeFrame() = everyEnd { end, free, what ->
        val be = editor(end - 4 to end - 2, end - 2 to end)
        val st = be.st
        val before = st.captions
        // the playhead snapped to the end, as Write's strip puts it there
        st.playhead = snapFrame(writeSnapPoints(write(st)).last())
        assertEquals(what, free, frame(st.playhead.toDouble()))
        captionPlus(st)
        assertFalse(what, st.captionWrite.choosing)
        assertEquals(what, free, frame(st.captionWrite.draft!!.start.toDouble()))
        // the paused picture is not the caption before
        assertTrue(what, st.monitorTime() >= end - 1e-6)
        st.captionDraft = "Tja"
        finishCaptionDraft(st, next = true)
        assertEquals(what, 0, be.refused)
        assertEquals(what, free, frame(be.starts.single()))
        val second = frame(be.times.last().second)
        assertEquals(what, second, frame(st.captionWrite.draft!!.start.toDouble()))
        st.captionDraft = "Igen"
        finishCaptionDraft(st, next = false)
        assertEquals(what, listOf(free, second), be.starts.map { frame(it) })
        assertEquals("$what: the others as they were", before, st.captions.take(2))
    }

    @Test fun afterAndNextFromACaptionUseItToo() = everyEnd { end, free, what ->
        for (after in listOf(true, false)) {
            val be = editor(end - 2 to end)
            val st = be.st
            if (after) startCaptionDraft(st, captionPlaces(st.captions, 10, (end - 1).toFloat(), 2f).after!!, 10)
            else writeCaptionAfter(st, st.captions[0].end, 10, 1)
            assertEquals(what, free, frame(st.playhead.toDouble()))
            st.captionDraft = "Tja"
            finishCaptionDraft(st, next = false)
            assertEquals("$what, after $after", 0, be.refused)
            assertEquals(what, free, frame(be.starts.single()))
            assertEquals("", st.captionDraft)
        }
    }

    /** Less than the old tolerance (0.1 ms) past the frame: called free, and refused by the engine. */
    @Test fun aHairPastTheFrameIsStillTaken() {
        val end = 5.44 + 0.00005
        val be = editor(3.0 to end)
        assertEquals(CaptionSlotProblem.INSIDE_CAPTION, captionWriteSlot(be.st.captions, 10, 5.44f, 2f, 0.3f).problem)
        assertEquals(5.48f, captionWriteSlot(be.st.captions, 10, end.toFloat(), 2f, 0.3f).start, 1e-5f)
    }

    @Test fun realOverlapsAndShortGapsAreStillNoPlace() {
        val end = 136.4 / 25
        // frame 137 is free, but the next caption starts 0.28 s after it
        val st = editor(3.0 to end, 144.0 / 25 to 8.0).st
        assertEquals(CaptionSlotProblem.INSIDE_CAPTION, captionWriteSlot(st.captions, 10, 5f, 2f, 0.3f).problem)
        assertEquals("on the caption's last frame", CaptionSlotProblem.INSIDE_CAPTION, captionWriteSlot(st.captions, 10, 5.44f, 2f, 0.3f).problem)
        val p = captionPlaces(st.captions, 10, end.toFloat(), 2f)
        assertEquals(CaptionSlotProblem.NO_ROOM, p.here.problem)
        assertNull("no room between them", p.before)
        assertEquals(8f, p.after!!.start, 1e-5f)
        // the whole room there is, from the free frame
        st.captions = listOf(st.captions[0], st.captions[1].copy(start = 145f / 25))
        val slot = captionWriteSlot(st.captions, 10, end.toFloat(), 2f, 0.3f)
        assertEquals(137f / 25, slot.start, 1e-5f)
        assertEquals(145f / 25, slot.end, 1e-5f)
        assertEquals(137f / 25, captionPlaces(st.captions, 10, 7f, 2f).before!!.start, 1e-5f)
    }

    /** 5.39 s at 30 fps is frame 161.7: rounded up to the free frame, 162 (5.40 s), and the room is counted from there. */
    @Test fun anEndRoundedUpCountsTheRoomFromTheFreeFrameToo() {
        projectFps = 30.0
        val be = editor(3.0 to 5.39, 5.69 to 8.0)
        val st = be.st
        // 0.30 s from the end, but 0.29 s from the frame the line would start on
        assertEquals(CaptionSlotProblem.NO_ROOM, captionWriteSlot(st.captions, 10, 5.39f, 2f, 0.3f).problem)
        assertNull("After", captionPlaces(st.captions, 10, 5f, 2f).after)
        writeCaptionAfter(st, st.captions[0].end, 10, 1)
        assertEquals("plus goes on to the next gap", 8f, st.captionWrite.draft!!.start, 1e-5f)
        // with room enough: the start is the free frame itself, and the line ends where the next one starts
        st.captions = listOf(st.captions[0], st.captions[1].copy(start = 5.71f))
        be.times[1] = 5.71 to 8.0
        val slot = captionPlaces(st.captions, 10, 5f, 2f).after!!
        assertEquals(5.4f, slot.start, 1e-5f)
        assertEquals(5.71f, slot.end, 1e-5f)
        writeCaptionAfter(st, st.captions[0].end, 10, 1)
        assertEquals(5.4f, st.captionWrite.draft!!.start, 1e-5f)
        assertEquals(5.4f, st.playhead, 1e-5f)
        st.captionDraft = "Tja"
        finishCaptionDraft(st, next = false)
        assertEquals(0, be.refused)
        assertEquals(162L, frame(be.starts.single()))
    }

    /** Only a start before the free frame is moved: other times are kept as asked, also between two frames. */
    @Test fun otherTimesAreKeptAsAsked() {
        projectFps = 30.0
        val lines = editor(3.0 to 5.39).st.captions
        for (at in listOf(1.01f, 5.41f, 5.79f)) assertEquals(at, captionWriteSlot(lines, 10, at, 1f, 0.3f).start, 0f)
        assertEquals(5.4f, captionWriteSlot(lines, 10, 5.395f, 1f, 0.3f).start, 1e-5f)
    }

    @Test fun aLineMovedToAnotherTrackKeepsItsTextAndStartsOnAFreeFrame() {
        val end = 136.4 / 25
        val be = editor()
        val st = be.st
        st.captions = listOf(UiCaption(1, 3f, end.toFloat(), "Annat spår", track = 20))
        be.times += 3.0 to end
        st.playhead = 4f
        startCaptionDraft(st, captionWriteSlot(st.captions, 10, 4f, 2f, 0.3f), 10)
        st.captionDraft = "Tja"
        selectCaptionTrack(st, 20)
        assertEquals("Tja", st.captionDraft)
        assertEquals(137f / 25, st.captionWrite.draft!!.start, 1e-5f)
        finishCaptionDraft(st, next = false)
        assertEquals(0, be.refused)
        assertEquals(137L, frame(be.starts.single()))
    }

    /** The finger itself: also when the caption is the last thing in the project, whose end is then between two frames. */
    @Test fun theFingerSnapsToTheFreeFrameAlsoAtTheProjectsEnd() {
        val st = editor(0.5 to 2.0, 2.0 to 86.4 / 25).st.apply { magnet = true; markers = emptyList() }
        rule.setContent { KlippTheme { PlacementInput(write(st), 100f, { 0f }, Modifier.fillMaxSize()) } }
        rule.onNodeWithTag("placementStrip").performTouchInput { click(Offset(338f, 80f)) }
        rule.runOnIdle {
            assertEquals(87f / 25, st.playhead, 1e-5f)
            captionPlus(st)
            assertEquals(87f / 25, st.captionWrite.draft!!.start, 1e-5f)
        }
    }

    @Test fun aCopyNeedsRoomFromTheFreeFrame() {
        // 1–2.016 s: the copy goes in on frame 51 (2.04 s) and is 1.016 s long
        val st = editor(1.0 to 50.4 / 25, 3.04 to 5.0).st
        assertFalse(canDuplicateCaption(st, st.captions[0]))
        st.captions = listOf(st.captions[0], st.captions[1].copy(start = 3.08f))
        assertTrue(canDuplicateCaption(st, st.captions[0]))
        assertEquals(51L, frame(captionFree(st.captions[0].end).toDouble()))
    }
}
