package se.gendut.klipp

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.SimpleStripModel.Block
import se.gendut.klipp.SimpleStripModel.LaneKind
import se.gendut.klipp.engine.AfxSnap

/** Simple mode's strip: how far edges go, where clips land, what is refused, and the strip's own buttons. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75DockSimpleStripTest {
    @get:Rule val rule = createComposeRule()

    private fun c(id: Long, kind: ClipKind, track: Int, start: Float, len: Float) = Clip(id, "c$id", kind, track, start, len, 1f, 10f, 0)

    /** 0–4, 4–10 and 10–13 in the storyline; each file is 10 s, used from its first second. */
    private fun line() = listOf(c(1, ClipKind.VIDEO, 2, 0f, 4f), c(2, ClipKind.VIDEO, 2, 4f, 6f), c(3, ClipKind.VIDEO, 2, 10f, 3f))
    private fun state(vararg more: Clip) = EditorState(line() + more).apply { switchMode(true) }
    private fun EditorState.clip(id: Long) = clips.first { it.id == id }
    private fun EditorState.order() = SimpleStripModel.storyline(this).map { it.id }

    // ------------------------------------------------------------------ the model

    @Test fun anEdgeGoesAsFarAsItsFile() {
        val v = line()[0]
        fun both(c: Clip) = SimpleStripModel.clamp(c, true, -99f) to SimpleStripModel.clamp(c, false, 99f)
        assertEquals(-1f to 5f, both(v))
        assertEquals("twice the speed: half the time", -0.5f to 0.5f, both(v.copy(speed = 2f)))
        for (still in listOf(v.copy(reverse = true), v.copy(hold = true), v.copy(srcLen = 0f))) {
            assertFalse(SimpleStripModel.canExtend(still))
            assertEquals(0f, SimpleStripModel.hiddenHead(still), 0f)
            assertEquals(0f, SimpleStripModel.hiddenTail(still), 0f)
        }
        val title = c(9, ClipKind.TITLE, 1, 0f, 3f)
        assertEquals("a title is as long as wanted", SimpleStripModel.FREE_TAIL - 3f, SimpleStripModel.hiddenTail(title), 0f)
        assertEquals(3.9f, SimpleStripModel.clamp(v, true, 99f), 1e-4f)
        assertEquals(-3.9f, SimpleStripModel.clamp(v, false, -99f), 1e-4f)
        assertEquals(3f, SimpleStripModel.lengthAfter(v, true, 1f), 0f)
        assertEquals(5f, SimpleStripModel.lengthAfter(v, false, 1f), 0f)
    }

    @Test fun aTransitionKeepsWhatItNeedsOfTheClip() {
        val st = state()
        st.transitions = listOf(UiTransition(30, 2, 3.5f, 4.5f, from = 1L, to = 2L))
        fun end(d: Float) = SimpleStripModel.clamp(st, st.clip(1), false, d)
        fun start(d: Float) = SimpleStripModel.clamp(st, st.clip(2), true, d)
        assertEquals(-3.4f, end(-99f), 1e-4f)
        assertEquals("the half second it shows past the cut", 4.5f, end(99f), 1e-4f)
        assertEquals(5.4f, start(99f), 1e-4f)
        assertEquals(-0.5f, start(-99f), 1e-4f)
        assertEquals("a clip without one", 6f, SimpleStripModel.clamp(st, st.clip(3), false, 99f), 1e-4f)
        assertNull("in the storyline the clips still meet", SimpleStripModel.block(st, st.clip(1), false))
    }

    @Test fun whatStopsATrimOrAMove() {
        val st = state(c(20, ClipKind.TITLE, 1, 2f, 3f), c(21, ClipKind.TITLE, 1, 5f, 3f))
        st.transitions = listOf(UiTransition(30, 1, 4.5f, 5.5f, from = 20L, to = 21L), UiTransition(31, 1, 2f, 3f, anchor = -1, to = 20L))
        assertEquals(Block.TRANSITION, SimpleStripModel.block(st, st.clip(20), false))
        assertEquals(Block.TRANSITION, SimpleStripModel.block(st, st.clip(21), true))
        assertNull("a fade goes with its edge", SimpleStripModel.block(st, st.clip(20), true))
        assertFalse(SimpleStripModel.trim(st, st.clip(20), false, 1f))
        st.transitions = listOf(UiTransition(32, 2, 3.5f, 4.5f))
        assertEquals("one whose clips are not known", Block.TRANSITION, SimpleStripModel.block(st, st.clip(1), false))
        assertNull(SimpleStripModel.block(st, st.clip(1), true))
        st.setTrackFlag(2, "locked", true)
        assertEquals(Block.LOCKED, SimpleStripModel.block(st, st.clip(1), true))
        assertFalse(SimpleStripModel.move(st, st.clip(1), 10f))
        assertFalse(SimpleStripModel.moveTo(st, st.clip(1), 10f, 1))
        assertEquals(0, st.undoCount)
    }

    @Test fun rowsHoldWhatIsOnTheirTracks() {
        val st = state(c(20, ClipKind.TITLE, 1, 2f, 3f), c(7, ClipKind.MUSIC, 4, 0f, 8f), c(8, ClipKind.AUDIO, 3, 0f, 4f).copy(link = 5))
        st.commit(st.clips.map { if (it.id == 1L) it.copy(link = 5) else it })
        st.captions = listOf(UiCaption(71, 3f, 4f, "b"), UiCaption(70, 1f, 2f, "a"), UiCaption(72, 5f, 6f, "c", hidden = true))
        val lanes = SimpleStripModel.lanes(st)
        assertEquals("a clip's own sound is part of it", listOf(1 to LaneKind.TEXT, 4 to LaneKind.SOUND, -1 to LaneKind.CAPTIONS), lanes.map { it.track to it.kind })
        assertEquals(listOf(70L, 71L), lanes.last().captions.map { it.id })
        assertEquals(0, SimpleStripModel.others(st))
        val (text, sound, caps) = lanes
        val video = st.clip(2); val title = st.clip(20); val music = st.clip(7)
        val fresh = SimpleStripModel.Lane(SimpleStripModel.NEW_LAYER, LaneKind.OVERLAY, emptyList(), newLevel = 2)
        assertEquals(listOf(true, false, false), listOf(video, title, music).map { SimpleStripModel.fits(st, it, null, true) })
        assertEquals(listOf(true, true, false), listOf(video, title, music).map { SimpleStripModel.fits(st, it, text, false) })
        assertEquals(listOf(true, true, false), listOf(video, title, music).map { SimpleStripModel.fits(st, it, fresh, false) })
        assertTrue(SimpleStripModel.fits(st, music, sound, false))
        assertFalse(SimpleStripModel.fits(st, music, caps, false)); assertFalse(SimpleStripModel.fits(st, music, null, false))
        assertEquals(listOf(0, 0, 2, 1), listOf(SimpleStripModel.levelOf(st, text, true), SimpleStripModel.levelOf(st, null, false),
            SimpleStripModel.levelOf(st, fresh, false), SimpleStripModel.levelOf(st, sound, false)))
        // an adjustment beside a title: an overlay row
        st.commit(st.clips + c(22, ClipKind.ADJUST, 1, 6f, 1f))
        assertEquals(LaneKind.OVERLAY, SimpleStripModel.lanes(st).first().kind)
    }

    @Test fun musicStaysWhereItIsPut() {
        val st = state(c(7, ClipKind.MUSIC, 4, 1f, 4f))
        assertTrue(SimpleStripModel.moveTo(st, st.clip(7), 3f, 1))
        assertEquals(3f, st.clip(7).start, 1e-3f)
        assertEquals(setOf(7L), st.magSide.disconnected)
        assertNull("already so", SimpleStripModel.pinInTime(st, listOf(7L)))
        assertTrue(SimpleStripModel.trim(st, st.clip(1), false, -2f))
        assertEquals("the film before it got shorter", 3f, st.clip(7).start, 1e-3f)
        assertTrue(st.undo()); assertTrue(st.undo())
        assertEquals(1f, st.clip(7).start, 1e-3f)
        assertTrue("the pin goes with its step", st.magSide.disconnected.isEmpty())
        // an edit that does not happen pins nothing
        val full = state(c(7, ClipKind.MUSIC, 4, 0f, 4f), c(8, ClipKind.MUSIC, 4, 4f, 4f))
        assertFalse(SimpleStripModel.trim(full, full.clip(7), false, 1f))
        assertTrue(full.magSide.disconnected.isEmpty())
    }

    @Test fun aClipGoesInAtTheNearestCut() {
        val l = line()
        assertEquals(4f, SimpleStripModel.insertPoint(l, 5f), 0f)
        assertEquals(0f, SimpleStripModel.insertPoint(emptyList(), 5f), 0f)
        assertEquals("shown past its own old place", 13f, SimpleStripModel.dropPoint(l, l[0], 8f), 0f)
        assertEquals(0f, SimpleStripModel.dropPoint(l, l[2], 1f), 0f)
        assertEquals(4f, SimpleStripModel.dropPoint(l, l[1], 4f), 0f)
        val st = state()
        assertTrue(SimpleStripModel.move(st, st.clip(3), 0f))
        assertEquals(listOf(3L, 1L, 2L), st.order())
        assertFalse("where it is", SimpleStripModel.move(st, st.clip(3), 0f))
        // a title into the film is a layer, a video clip out of it too
        assertTrue(SimpleStripModel.moveTo(st, st.clip(1), 0f, 1))
        assertEquals(listOf(3L, 2L), st.order())
        assertEquals(1, st.clip(1).track)
    }

    @Test fun oneStepAlongGoesPastClipsThatAreJoined() {
        val st = state()
        assertFalse(SimpleStripModel.moveBy(st, st.clip(1), -1)); assertFalse(SimpleStripModel.moveBy(st, st.clip(3), 1))
        assertTrue(SimpleStripModel.moveBy(st, st.clip(1), 1))
        assertEquals(listOf(2L, 1L, 3L), st.order())
        assertTrue(SimpleStripModel.moveBy(st, st.clip(1), -1))
        assertEquals(listOf(1L, 2L, 3L), st.order())
        st.transitions = listOf(UiTransition(30, 2, 9.5f, 10.5f, from = 2L, to = 3L))
        assertTrue(SimpleStripModel.joinedAtStart(st, st.clip(3)))
        assertTrue(SimpleStripModel.moveBy(st, st.clip(1), 1))
        assertEquals("not in between the two", listOf(2L, 3L, 1L), st.order())
    }

    @Test fun everyTransitionAndCutHasItsPlace() {
        val st = state()
        st.transitions = listOf(
            UiTransition(30, 2, 3.5f, 4.5f, from = 1L, to = 2L), UiTransition(31, 2, 0f, 1f, anchor = -1, to = 1L),
            UiTransition(32, 2, 12f, 13f, anchor = 1, from = 3L), UiTransition(33, 1, 0f, 1f, from = 1L, to = 2L), UiTransition(34, 2, 5f, 6f, from = 88L, to = 99L),
        )
        val j = SimpleStripModel.joints(st, 2, SimpleStripModel.storyline(st).reversed())
        assertEquals(listOf(0f to 31L, 4f to 30L, 10f to null, 13f to 32L), j.map { it.t to it.transition?.id })
        assertEquals(listOf(null to 1L, 1L to 2L, 2L to 3L, 3L to null), j.map { it.left to it.right })
        // clips that do not meet have no cut between them
        assertTrue(SimpleStripModel.joints(state(), 2, listOf(line()[0], line()[2])).isEmpty())
    }

    @Test fun timesAndTheScrubbedPlayhead() {
        val dot = java.text.DecimalFormatSymbols.getInstance().decimalSeparator
        assertEquals(listOf("0:00${dot}0", "0:06${dot}5", "0:10", "1:15"), listOf(-1f, 6.5f, 10f, 75.9f).map { SimpleStripModel.clock(it) })
        val st = state()
        assertEquals(setOf(0f, 4f, 10f, 13f), scrubStops(st, 13f).toSet())
        assertEquals(4f, scrubSnap(st, 13f, 4.1f, 0.2f)!!, 0f)
        assertNull(scrubSnap(st, 13f, 4.3f, 0.2f))
        assertEquals(4f to 4f, scrubDetent(st, 13f, 4f, 0.2f))
        assertEquals("free of every stop", 7f to null, scrubDetent(st, 13f, 7f, 0.2f))
        val (t, caught) = scrubDetent(st, 13f, 4.1f, 0.2f)
        assertEquals("half way: drawn half of it back", 4.05f, t, 1e-3f)
        assertNull(caught)
        st.requestRemove(2, true)
        assertEquals("a clip on its way out stops nothing", setOf(0f, 4f, 10f, 13f), scrubStops(st, 13f).toSet())
        st.requestRemove(3, true)
        assertEquals(setOf(0f, 4f, 13f), scrubStops(st, 13f).toSet())
    }

    // ------------------------------------------------------------------ the strip

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun ui(f: () -> Unit) { rule.runOnUiThread(f); rule.waitForIdle() }
    private fun strip(st: EditorState) { rule.setContent { KlippTheme { SimpleStrip(st) } }; rule.waitForIdle() }
    private fun action(tag: String, i: Int): Boolean {
        val a = rule.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.CustomActions][i]
        var done = false
        ui { done = a.action() }
        return done
    }

    @Test fun whatWasTrimmedOffComesBackFromTheMenu() {
        val st = state().apply { selected = 1L }
        strip(st)
        tap("simpleStrip:restore"); tap("simpleStrip:restoreStart")
        assertEquals(5f, st.clip(1).length, 1e-3f)
        assertEquals(0f, st.clip(1).srcIn, 1e-3f)
        assertEquals("what follows made room", 5f, st.clip(2).start, 1e-3f)
        assertFalse("only the end is left: a button of its own", has("simpleStrip:restore"))
        tap("simpleStrip:restoreEnd")
        assertEquals(10f, st.clip(1).length, 1e-3f)
        assertFalse(has("simpleStrip:restoreEnd"))
        assertEquals(2, st.undoCount)
        ui { st.selected = null }
        tap("simpleStrip:advanced")
        assertFalse(st.simple)
    }

    @Test fun aScreenReaderMovesAndTrims() {
        val st = state()
        strip(st)
        assertTrue(action("simpleClip:1", 1))
        assertEquals(listOf(2L, 1L, 3L), st.order())
        assertFalse("the first can't go earlier", action("simpleClip:2", 0))
        ui { st.selected = 2L }
        assertTrue(action("simpleHandle:start", 0))
        assertEquals(5.5f, st.clip(2).length, 1e-3f)
        assertTrue(action("simpleHandle:start", 1)); assertTrue(action("simpleHandle:end", 1))
        assertEquals(6.5f, st.clip(2).length, 1e-3f)
        assertTrue(action("simpleHandle:end", 0))
        assertEquals(6f, st.clip(2).length, 1e-3f)
    }

    @Test fun theMarksOnTheCutsAreSelectedAndLetGo() {
        val st = state().apply { props = FakeProps(); playing = true }
        st.transitions = listOf(UiTransition(30, 2, 3.5f, 4.5f, from = 1L, to = 2L))
        strip(st)
        tap("simpleJoint:30")
        assertEquals(30L, st.selectedTransition)
        assertFalse(st.playing)
        assertTrue(has("simpleJoint:span"))
        tap("simpleJoint:30")
        assertNull(st.selectedTransition)
        tap("simpleJoint:add:3")
        assertEquals(UiCut(2, 10f, 2L, 3L), st.selectedCut)
        tap("simpleJoint:add:3")
        assertNull(st.selectedCut)
        // the selected clip's edges have its handles instead
        ui { st.selected = 2L }
        assertFalse(has("simpleJoint:30")); assertFalse(has("simpleJoint:add:3"))
    }

    @Test fun aBlockedEdgeSaysWhyAndOffersTheWayOn() {
        val props = FakeProps()
        val st = state(c(20, ClipKind.TITLE, 1, 0f, 3f), c(21, ClipKind.TITLE, 1, 3f, 3f)).apply { this.props = props; selected = 20L }
        st.transitions = listOf(UiTransition(30, 1, 2.5f, 3.5f, from = 20L, to = 21L))
        strip(st)
        rule.onNodeWithTag("simpleHandle:end").performTouchInput { click() }
        rule.waitForIdle()
        tap("simpleStrip:removeTransition")
        assertEquals(listOf("remove 30"), props.log)
        assertFalse(has("simpleStrip:removeTransition"))
        // a locked row: only advanced mode can unlock it
        ui { st.setTrackFlag(1, "locked", true) }
        tap("simpleLane:marks:1")
        assertFalse(has("simpleStrip:removeTransition"))
        tap("simpleStrip:openAdvanced")
        assertFalse(st.simple)
    }

    @Test fun rowsSayWhatTheirTracksHave() {
        val st = state(c(20, ClipKind.TITLE, 1, 0f, 3f), c(7, ClipKind.MUSIC, 4, 0f, 8f))
        strip(st)
        assertFalse(has("simpleLane:marks:1")); assertFalse(has("simpleLane:marks:4"))
        ui {
            st.trackStates = st.trackStates.mapIndexed { i, t ->
                when (i) { 1 -> t.copy(enabled = false, muted = true); 4 -> t.copy(muted = true, enabled = false, afx = listOf(AfxSnap(0, "denoise", true, emptyMap()))); else -> t }
            }
        }
        rule.onNodeWithTag("simpleLane:marks:1").assertContentDescriptionEquals(Str.t(R.string.simple_lane_hidden))
        rule.onNodeWithTag("simpleLane:marks:4").assertContentDescriptionEquals(Str.t(R.string.simple_lane_muted) + ", " + Str.t(R.string.simple_lane_effects))
    }

    @Test fun gapsTheTipAndTheWholeFilm() {
        val st = EditorState(listOf(c(1, ClipKind.VIDEO, 2, 0f, 4f), c(2, ClipKind.VIDEO, 2, 40f, 4f))).apply { switchMode(true) }
        strip(st)
        assertTrue(has("simpleGap"))
        tap("simpleTip:ok")
        assertFalse(has("simpleTip"))
        tap("simpleStrip:overview")
        assertFalse("the whole film is in view", has("simpleStrip:overview"))
        // a tap brings the playhead into the clip, a second lets it go
        ui { st.playhead = 20f }
        tap("simpleClip:2")
        assertEquals(40f, st.playhead, 0f)
        assertEquals(2L, st.selected)
        tap("simpleClip:2")
        assertNull(st.selected)
    }

    @Test fun aFilmOnOtherTracksIsLeftToAdvancedMode() {
        val st = EditorState(listOf(c(1, ClipKind.VIDEO, 1, 0f, 4f))).apply { switchMode(true) }
        strip(st)
        assertTrue(has("simpleStrip:advancedOnly")); assertFalse(has("simpleClip:1"))
        tap("simpleStrip:openAdvanced")
        assertFalse(st.simple)
        assertEquals("nothing was moved", 1, st.clip(1).track)
        assertEquals(0, st.undoCount)
    }
}
