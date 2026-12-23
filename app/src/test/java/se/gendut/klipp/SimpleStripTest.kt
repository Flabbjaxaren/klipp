package se.gendut.klipp

import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipe
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import com.github.takahirom.roborazzi.captureRoboImage
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode

/**
 * Simple mode's clip strip (SimpleStrip.kt, docs/simple-mode.md): it shows the storyline, a trim is the magnetic
 * timeline's own (one undo step, what follows ripples, other tracks' clips follow), trimmed-off material comes back,
 * an edge simple mode can't trim safely is left alone, and switching modes changes nothing in the project.
 *
 * The prototype timeline: V1 (row 2) holds four clips (0–8, 8–13, 13–22, 22–30 s), each with 2 s trimmed off its start
 * and 4 s after its end in the file; a title, an adjustment clip, sound and music lie on the other tracks.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class SimpleStripTest {
    @get:Rule val rule = createComposeRule()

    private fun simple() = EditorState().apply { switchMode(true); playhead = 0f }
    private fun EditorState.clip(id: Long) = clips.first { it.id == id }

    // ------------------------------------------------------------------ the model

    @Test fun theStripIsTheStorylineWithARowPerTrack() {
        val st = simple()
        assertEquals(listOf(1L, 2L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        // a row for each track with something on it, in the timeline's order: V3 (the title), V2 (the adjustment clip),
        // then A1, A2, A3 (the sound that isn't a video clip's own, and the music)
        val lanes = SimpleStripModel.lanes(st)
        assertEquals(listOf(0, 1, 3, 4, 5), lanes.map { it.track })
        assertEquals(listOf(SimpleStripModel.LaneKind.TEXT, SimpleStripModel.LaneKind.OVERLAY, SimpleStripModel.LaneKind.SOUND,
            SimpleStripModel.LaneKind.SOUND, SimpleStripModel.LaneKind.SOUND), lanes.map { it.kind })
        assertEquals(listOf(listOf(6L), listOf(5L), listOf(7L, 8L), listOf(9L, 10L), listOf(11L)), lanes.map { l -> l.clips.map { it.id } })
        assertEquals("nothing left unshown", 0, SimpleStripModel.others(st))
        // a video clip's own sound goes with it: not a row's
        st.commit(st.clips.map { if (it.id == 5L) it.copy(kind = ClipKind.VIDEO, link = 77L) else if (it.id == 9L) it.copy(link = 77L) else it })
        assertEquals(listOf(10L), SimpleStripModel.lanes(st).first { it.track == 4 }.clips.map { it.id })
        assertEquals(0, SimpleStripModel.others(st))
        // an emptied track is no row (it stays in the project)
        st.commit(st.clips.filter { it.id != 11L })
        assertFalse(SimpleStripModel.lanes(st).any { it.track == 5 })
        assertEquals(6, st.tracks.size)
    }

    @Test fun aLayerMovesAlongItsRowAsOneUndoStep() {
        val st = simple()
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.moveTo(st, st.clip(6), 17f, st.tracks.engineIndex(0)))
        assertEquals(undo0 + 1, st.undoCount)
        assertEquals(17f, st.clip(6).start, 1e-4f)
        assertEquals(0, st.clip(6).track)
        assertTrue(st.undo())
        assertEquals(15f, st.clip(6).start, 1e-4f)
    }

    @Test fun aLayerGoesIntoTheStorylineAndAClipOutOfIt() {
        val st = simple()
        // the adjustment clip made a video clip (B-roll over the film)
        st.commit(st.clips.map { if (it.id == 5L) it.copy(kind = ClipKind.VIDEO) else it })
        val c5 = st.clip(5)
        assertTrue(SimpleStripModel.fits(st, c5, null, main = true))
        assertFalse("a title can't go into the film's row", SimpleStripModel.fits(st, st.clip(6), null, main = true))
        val sound = SimpleStripModel.lanes(st).first { it.track == 3 }
        assertFalse("video doesn't go on a sound row", SimpleStripModel.fits(st, c5, sound, main = false))
        // dropped at 7.5 s: in at the nearest edit point (8 s), what follows makes room
        assertTrue(SimpleStripModel.moveTo(st, c5, 7.5f, 0))
        assertEquals(listOf(1L, 5L, 2L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        assertEquals(8f, st.clip(5).start, 1e-4f)
        assertEquals(13f, st.clip(2).start, 1e-4f)
        // and back out onto a row over the film: the storyline closes up again, one undo step
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.moveTo(st, st.clip(5), 8f, 1))
        assertEquals(undo0 + 1, st.undoCount)
        assertEquals(listOf(1L, 2L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        assertEquals(8f, st.clip(2).start, 1e-4f)
        assertTrue(SimpleStripModel.lanes(st).any { l -> l.kind == SimpleStripModel.LaneKind.OVERLAY && l.clips.any { it.id == 5L } })
    }

    /** Music trimmed in simple mode is pinned in time with the trim: undone together (it stayed pinned, the trim gone). */
    @Test fun undoingAMusicTrimInSimpleModeUndoesItsPinToo() {
        val st = simple()
        assertFalse(11L in st.magSide.disconnected)
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.trim(st, st.clip(11), false, -1f))
        assertTrue(11L in st.magSide.disconnected)
        assertEquals("one step", undo0 + 1, st.undoCount)
        assertTrue(st.undo())
        assertFalse(11L in st.magSide.disconnected)
        assertTrue(st.redo())
        assertTrue(11L in st.magSide.disconnected)
    }

    /** With the engine: the pin goes with the edit for the controller to tie to the edit's step. */
    @Test fun aMusicMoveHandsItsPinToTheEdit() {
        val st = simple()
        var got: Pair<MagSide, MagSide>? = null
        var plain = 0
        st.backend = object : EditBackend {
            override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) {}
            override fun trim(old: Clip, updated: Clip, ripple: Boolean) {}
            override fun split(id: Long, at: Float) {}
            override fun remove(id: Long, ripple: Boolean) {}
            override fun undo() {}
            override fun redo() {}
            override fun magnetic(label: String, plan: (MagTimeline) -> MPlan?) { plain++ }
            override fun magnetic(label: String, side: Pair<MagSide, MagSide>, plan: (MagTimeline) -> MPlan?) { got = side }
        }
        assertTrue(SimpleStripModel.moveTo(st, st.clip(11), 9f, st.tracks.engineIndex(5)))
        assertEquals(0, plain)
        assertFalse(11L in got!!.first.disconnected)
        assertTrue(11L in got!!.second.disconnected)
    }

    @Test fun musicMovedInSimpleModeStaysWhereItIsInTheFilm() {
        val st = simple()
        // the music to 9 s (over clip 2) – then clip 1 made 2 s shorter: clip 2 moves up, the music stays
        assertTrue(SimpleStripModel.moveTo(st, st.clip(11), 9f, st.tracks.engineIndex(5)))
        assertTrue(11L in st.magSide.disconnected)
        assertTrue(SimpleStripModel.trim(st, st.clip(1), false, -2f))
        assertEquals(6f, st.clip(2).start, 1e-4f)
        assertEquals(9f, st.clip(11).start, 1e-4f)
        // a title still hangs on its clip and goes with it
        assertEquals(13f, st.clip(6).start, 1e-4f)
    }

    @Test fun aTitleCanBeMadeLongerButNotBroughtBack() {
        val st = simple()
        val t = st.clip(6)
        assertEquals(0f, SimpleStripModel.hiddenHead(t), 0f)
        assertTrue(SimpleStripModel.hiddenTail(t) > 100f)
        assertFalse("nothing to bring back", SimpleStripModel.restore(st, t, false))
        assertTrue(SimpleStripModel.trim(st, t, false, 3f))
        assertEquals(8f, st.clip(6).length, 1e-4f)
    }

    @Test fun whatATrimCanBringBackIsWhatTheFileHas() {
        val c = simple().clip(2)
        assertEquals(2f, SimpleStripModel.hiddenHead(c), 1e-4f)
        assertEquals(4f, SimpleStripModel.hiddenTail(c), 1e-4f)
        // held to the file and to the shortest clip
        assertEquals(-2f, SimpleStripModel.clamp(c, true, -5f), 1e-4f)
        assertEquals(4f, SimpleStripModel.clamp(c, false, 9f), 1e-4f)
        assertEquals(c.length - SimpleStripModel.MIN_LEN, SimpleStripModel.clamp(c, true, 99f), 1e-4f)
        // a freeze frame or a reversed clip only shortens (its hidden material isn't the file's next frames)
        assertEquals(0f, SimpleStripModel.hiddenTail(c.copy(hold = true)), 0f)
        assertEquals(0f, SimpleStripModel.hiddenHead(c.copy(reverse = true)), 0f)
    }

    @Test fun shorteningTheEndRipplesAndIsOneUndoStep() {
        val st = simple()
        val before = st.clips
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.trim(st, st.clip(2), false, -2f))
        assertEquals("one trim, one undo step", undo0 + 1, st.undoCount)
        assertEquals(3f, st.clip(2).length, 1e-4f)
        // what follows on the storyline moves up – no gap
        assertEquals(11f, st.clip(3).start, 1e-4f)
        assertEquals(20f, st.clip(4).start, 1e-4f)
        // a connected clip on another track follows the clip it hangs on (the title on clip 3)
        assertEquals(13f, st.clip(6).start, 1e-4f)
        // undo: the timeline as it was; redo: the trim again
        assertTrue(st.undo())
        assertEquals(before, st.clips)
        assertTrue(st.redo())
        assertEquals(3f, st.clip(2).length, 1e-4f)
        assertEquals(11f, st.clip(3).start, 1e-4f)
    }

    @Test fun cuttingTheStartKeepsTheClipInPlaceAndMovesItsInPoint() {
        val st = simple()
        assertTrue(SimpleStripModel.trim(st, st.clip(2), true, 1.5f))
        val c = st.clip(2)
        assertEquals(8f, c.start, 1e-4f)
        assertEquals(3.5f, c.length, 1e-4f)
        assertEquals(3.5f, c.srcIn, 1e-4f)
        assertEquals(11.5f, st.clip(3).start, 1e-4f)
    }

    @Test fun trimmedOffMaterialComesBack() {
        val st = simple()
        SimpleStripModel.trim(st, st.clip(2), true, 1.5f)
        SimpleStripModel.trim(st, st.clip(2), false, -1f)
        val trimmed = st.clip(2)
        assertEquals(3.5f, SimpleStripModel.hiddenHead(trimmed), 1e-4f)
        assertEquals(5f, SimpleStripModel.hiddenTail(trimmed), 1e-4f)
        // the start back to the file's first frame, the end to its last – each one undo step
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.restore(st, trimmed, true))
        assertTrue(SimpleStripModel.restore(st, st.clip(2), false))
        assertEquals(undo0 + 2, st.undoCount)
        val c = st.clip(2)
        assertEquals(0f, c.srcIn, 1e-4f)
        assertEquals(c.srcLen, c.length, 1e-4f)
        assertEquals(0f, SimpleStripModel.hiddenHead(c), 1e-4f)
        assertEquals(0f, SimpleStripModel.hiddenTail(c), 1e-4f)
    }

    /**
     * In the storyline an edge with a transition trims: the clips still meet afterwards (the trim ripples) and the
     * transition is put back, so the trim only keeps what the transition needs – the part of each clip it covers, and
     * the footage it shows past the edit point.
     */
    @Test fun aStorylineEdgeWithATransitionTrimsAndKeepsWhatTheTransitionNeeds() {
        val st = simple()
        // (clip 2 is 8–13 s, clip 3 13–22 s; each has 2 s before it and 4 s after it in its file)
        st.transitions = listOf(UiTransition(90, 2, 12.5f, 13.5f, from = 2L, to = 3L))
        assertNull(SimpleStripModel.block(st, st.clip(2), false))
        assertNull(SimpleStripModel.block(st, st.clip(3), true))
        // lengthened: the 0.5 s the transition shows of clip 2 past the cut stays in the file
        assertEquals(3.5f, SimpleStripModel.clamp(st, st.clip(2), false, 10f), 1e-4f)
        assertEquals(-1.5f, SimpleStripModel.clamp(st, st.clip(3), true, -10f), 1e-4f)
        // shortened: the 0.5 s the transition covers of the clip stays in it (and the shortest clip)
        assertEquals(-(5f - 0.5f - SimpleStripModel.MIN_LEN), SimpleStripModel.clamp(st, st.clip(2), false, -10f), 1e-4f)
        assertEquals(9f - 0.5f - SimpleStripModel.MIN_LEN, SimpleStripModel.clamp(st, st.clip(3), true, 10f), 1e-4f)
        // the clip's other edge, without a transition: as before
        assertEquals(-2f, SimpleStripModel.clamp(st, st.clip(2), true, -10f), 1e-4f)
        // a trim and a restore are held the same way
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.restore(st, st.clip(3), true))
        assertEquals(undo0 + 1, st.undoCount)
        assertEquals(0.5f, st.clip(3).srcIn, 1e-4f)
        assertEquals("what is before it still meets it", st.clip(2).end, st.clip(3).start, 1e-3f)
    }

    /** On a row a trim parts two clips joined by a transition: it is left alone, and the transition can be taken away. */
    @Test fun aRowEdgeWithATransitionIsLeftAlone() {
        val st = simple()
        // (A1: clip 7 at 0–8 s, clip 8 moved to meet it)
        st.commit(st.clips.map { if (it.id == 8L) it.copy(start = 8f) else it })
        st.transitions = listOf(UiTransition(91, 3, 7.5f, 8.5f, from = 7L, to = 8L))
        val before = st.clips
        assertEquals(SimpleStripModel.Block.TRANSITION, SimpleStripModel.block(st, st.clip(7), false))
        assertEquals(SimpleStripModel.Block.TRANSITION, SimpleStripModel.block(st, st.clip(8), true))
        assertEquals(listOf(91L), SimpleStripModel.blockingTransitions(st, st.clip(7), false).map { it.id })
        assertNull("the other edge is free", SimpleStripModel.block(st, st.clip(7), true))
        assertFalse(SimpleStripModel.trim(st, st.clip(7), false, -1f))
        assertEquals(before, st.clips)
        // a fade (nothing on its other side) goes with its edge
        st.transitions = listOf(UiTransition(92, 3, 16f, 17f, anchor = 1, from = 8L, to = null))
        assertNull(SimpleStripModel.block(st, st.clip(8), false))
    }

    /** The strip's marks: every edit point (with its transition or none), and the fades on their clip's edge. */
    @Test fun theJointsAreTheEditPointsAndTheFades() {
        val st = simple()
        val v1 = st.tracks.videoRow(0)
        st.transitions = listOf(
            UiTransition(90, v1, 12.5f, 13.5f, from = 2L, to = 3L),
            UiTransition(93, v1, 0f, 1f, anchor = -1, from = null, to = 1L),
            UiTransition(94, v1, 29f, 30f, anchor = 1, from = 4L, to = null),
            // (another row's: not this one's)
            UiTransition(95, 3, 7f, 8f, anchor = 1, from = 7L, to = null),
        )
        val j = SimpleStripModel.joints(st, v1, SimpleStripModel.storyline(st))
        assertEquals(listOf(0f, 8f, 13f, 22f, 30f), j.map { it.t })
        assertEquals(listOf(93L, null, 90L, null, 94L), j.map { it.transition?.id })
        assertEquals(listOf(null to 1L, 1L to 2L, 2L to 3L, 3L to 4L, 4L to null), j.map { it.left to it.right })
    }

    @Test fun aLockedTrackIsLeftAlone() {
        val st = simple()
        st.setTrackFlag(st.clip(2).track, "locked", true)
        val before = st.clips
        assertEquals(SimpleStripModel.Block.LOCKED, SimpleStripModel.block(st, st.clip(2), false))
        assertFalse(SimpleStripModel.trim(st, st.clip(2), false, -1f))
        assertEquals(before, st.clips)
    }

    @Test fun switchingModesChangesNothingAndKeepsAdvancedSettings() {
        val st = EditorState()
        st.transitions = listOf(UiTransition(90, 2, 12.5f, 13.5f, from = 2L, to = 3L))
        st.clipExtras = mapOf(3L to ClipExtras(keyed = setOf("position")))
        val gs = GradeState().apply { setAll(mapOf(3L to ClipGrade(nodes = listOf(GradeNode(1, contrast = 1.3f)))), record = false) }
        val clips = st.clips; val tracks = st.trackStates; val side = st.magSide; val trans = st.transitions
        val extras = st.clipExtras; val grades = gs.grades.toMap(); val undo = st.undoCount
        repeat(3) { st.switchMode(true); st.switchMode(false) }
        assertEquals(clips, st.clips)
        assertEquals(tracks, st.trackStates)
        assertEquals(side, st.magSide)
        assertEquals(trans, st.transitions)
        assertEquals(extras, st.clipExtras)
        assertEquals(grades, gs.grades.toMap())
        assertEquals("switching is no edit", undo, st.undoCount)
        // a trim in simple mode keeps the clip's own settings (same clip, only its edges change)
        st.switchMode(true)
        // (its start edge has the transition: the end is trimmed)
        assertTrue(SimpleStripModel.trim(st, st.clip(3), false, -1f))
        assertEquals(extras, st.clipExtras)
        assertEquals(grades, gs.grades.toMap())
        assertEquals(3L, st.clip(3).id)
    }

    // ------------------------------------------------------------------ the strip on screen

    @Test fun theEditPageShowsTheStripInSimpleModeAndTheTimelineInAdvanced() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f }
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip").assertDoesNotExist()
        st.switchMode(true)
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip").assertIsDisplayed()
        rule.onNodeWithTag("simpleClip:1").assertIsDisplayed()
        rule.onNodeWithTag("simplePlayhead:time").assertIsDisplayed()
        rule.onNodeWithTag("undo").assertIsDisplayed()
        rule.onNodeWithTag("redo").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/s20_enkel_remsa.png")
        // the visible way back to advanced mode
        rule.onNodeWithTag("simpleStrip:advanced").performClick()
        rule.waitForIdle()
        assertFalse(st.simple)
        rule.onNodeWithTag("simpleStrip").assertDoesNotExist()
    }

    @Test fun aDragOnTheHandleIsOneTrimAndOneUndoStep() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleClip:1").performClick()
        rule.waitForIdle()
        assertEquals(1L, st.selected)
        rule.onRoot().captureRoboImage("build/shots/s21_enkel_vald.png")
        val undo0 = st.undoCount
        val len0 = st.clip(1).length
        // a drag of many small moves: still one trim
        rule.onNodeWithTag("simpleHandle:end").performTouchInput { swipeLeft(startX = centerX, endX = centerX - 120f, durationMillis = 400) }
        rule.waitForIdle()
        assertEquals(undo0 + 1, st.undoCount)
        assertTrue(st.clip(1).length < len0)
        assertEquals("what follows moved up", st.clip(1).end, st.clip(2).start, 1e-3f)
        // the screen reader's half second is a trim too
        rule.runOnIdle { rule.onNodeWithTag("simpleHandle:end").fetchSemanticsNode().config[SemanticsActions.CustomActions][0].action() }
        rule.waitForIdle()
        assertEquals(undo0 + 2, st.undoCount)
    }

    @Test fun aRowEdgeJoinedByATransitionExplainsAndOffersToRemoveIt() {
        val st = simple()
        val fake = FakeProps()
        st.props = fake
        st.commit(st.clips.map { if (it.id == 8L) it.copy(start = 8f) else it })
        st.transitions = listOf(UiTransition(91, 3, 7.5f, 8.5f, from = 7L, to = 8L))
        st.selected = 7L
        val before = st.clips
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleHandle:end").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:removeTransition").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/s22_enkel_overgang.png")
        rule.onNodeWithTag("simpleStrip:removeTransition").performClick()
        rule.waitForIdle()
        assertTrue(fake.log.contains("remove 91"))
        assertEquals(before, st.clips)
    }

    /** The transitions show on the edit points: a tap selects one (its card comes up), a + selects an edit point to add one. */
    @Test fun aTransitionIsShownOnItsEditPointAndATapSelectsIt() {
        val st = simple()
        st.props = FakeProps()
        val v1 = st.tracks.videoRow(0)
        // (between clips 1 and 2, at 8 s: in view)
        st.transitions = listOf(UiTransition(90, v1, 7.5f, 8.5f, from = 1L, to = 2L))
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleJoint:90").assertIsDisplayed()
        rule.onNodeWithTag("simpleJoint:90").performClick()
        rule.waitForIdle()
        assertEquals(90L, st.selectedTransition)
        rule.onNodeWithTag("simpleJoint:span").assertExists()
        rule.onRoot().captureRoboImage("build/shots/s22b_enkel_overgang_vald.png")
        // a tap again lets go of it
        rule.onNodeWithTag("simpleJoint:90").performClick()
        rule.waitForIdle()
        assertNull(st.selectedTransition)
        // the + (further on, at 13 s): the edit point between clips 2 and 3 is selected (the transitions to choose come up)
        rule.onNodeWithTag("simpleJoint:add:3").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(UiCut(v1, 13f, 2L, 3L), st.selectedCut)
        // a selected clip has its trim handles on its edges: no marks there
        st.clearSelection(); st.selected = 2L
        rule.waitForIdle()
        rule.onNodeWithTag("simpleJoint:90").assertDoesNotExist()
        rule.onNodeWithTag("simpleJoint:add:3").assertDoesNotExist()
        rule.onNodeWithTag("simpleJoint:add:4").assertExists()
    }

    @Test fun aLockedHandleExplainsAndOffersAdvancedMode() {
        val st = simple()
        st.setTrackFlag(st.clip(2).track, "locked", true)
        st.selected = 2L
        val before = st.clips
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleHandle:end").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:openAdvanced").assertIsDisplayed()
        rule.onNodeWithTag("simpleStrip:openAdvanced").performClick()
        rule.waitForIdle()
        assertFalse(st.simple)
        assertEquals(before, st.clips)
    }

    @Test fun audioOnlyUsesTheSameRowsAndEndWhenTheFirstFilmIsAppended() {
        val st = simple()
        val video = st.clip(1)
        val music = st.clip(11).copy(start = 2f, length = 58f, srcLen = 65f)
        st.commit(listOf(st.clip(7), music))
        // App pins standalone sound on import in simple mode.
        SimpleStripModel.pinInTime(st, listOf(7L, 11L))
        var asked: AddAction? = null
        st.onAddAction = { asked = it }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.onNodeWithTag("simpleStrip:advancedOnly").assertDoesNotExist()
        rule.onNodeWithTag("simpleStrip:ruler").assertIsDisplayed()
        rule.onNodeWithTag("simplePlayhead").assertIsDisplayed()
        rule.onNodeWithText("1:00", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("simpleStrip:add").performClick()
        assertEquals(AddAction.MEDIA, asked)
        val sound = rule.onNodeWithTag("simpleLaneClip:11")
        val zoomed = sound.fetchSemanticsNode().size.width
        rule.onNodeWithTag("simpleStrip:overview").performClick()
        rule.waitForIdle()
        val before = sound.fetchSemanticsNode().boundsInRoot
        assertTrue(before.width < zoomed)
        assertEquals(sound.fetchSemanticsNode().size.width.toFloat(), before.width, 1f)
        val voice = rule.onNodeWithTag("simpleLaneClip:7").fetchSemanticsNode().boundsInRoot
        assertTrue(voice.bottom < before.top)
        rule.runOnIdle {
            // As in placeAfterAll, stage the new clip beyond the sound before magnetic append.
            val staged = st.clips + video.copy(start = st.projectEnd)
            val plan = magTimelineOf(staged, st.tracks, st.transitions, st.magSide).append(listOf(video.id))!!
            st.commit(applyMagPlan(staged, plan, st.tracks) { error("unexpected split") })
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleClip:1").assertIsDisplayed()
        assertEquals(0f, st.clip(1).start, 1e-4f)
        assertEquals(music.start, st.clip(11).start, 1e-4f)
        assertEquals(before, sound.fetchSemanticsNode().boundsInRoot)
        assertEquals(voice, rule.onNodeWithTag("simpleLaneClip:7").fetchSemanticsNode().boundsInRoot)
        rule.onNodeWithText("1:00", substring = true).assertIsDisplayed()
        // The last seconds of music remain reachable past the eight-second film.
        rule.onNodeWithTag("simpleStrip:ruler").performTouchInput { click(Offset(width * 0.9f, centerY)) }
        rule.waitForIdle()
        assertTrue(st.playhead in 50f..60f)
    }

    @Test fun soundWithoutFilmCanBeMovedTrimmedAndDeleted() {
        val st = simple()
        st.commit(listOf(st.clip(7)))
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        val sound = rule.onNodeWithTag("simpleLaneClip:7")
        sound.performClick()
        rule.waitForIdle()
        assertEquals(7L, st.selected)
        rule.onNodeWithTag("simpleHandle:end").performTouchInput {
            swipeLeft(startX = centerX, endX = centerX - 160f, durationMillis = 400)
        }
        rule.waitForIdle()
        assertTrue(st.clip(7).length < 8f)
        sound.performTouchInput {
            down(center); advanceEventTime(800)
            repeat(6) { advanceEventTime(16); moveBy(Offset(20f, 0f)) }
            up()
        }
        rule.waitForIdle()
        assertTrue(st.clip(7).start > 0f)
        st.requestRemove(7L, ripple = true)
        rule.waitForIdle()
        sound.assertDoesNotExist()
        assertTrue(st.clips.isEmpty())
    }

    @Test fun audioOnlyHasVolumeAndACentredPlayhead() {
        val st = simple().apply {
            props = FakeProps().apply { p = p.copy(id = 7L, isAudio = true) }
            centerPlayhead = true
        }
        st.commit(listOf(st.clip(7)))
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        // (the app reads its mode and playhead settings as it starts)
        rule.runOnIdle { st.switchMode(true); st.centerPlayhead = true }
        rule.waitForIdle()
        rule.onNodeWithTag("simplePlayhead").assertIsDisplayed()
        rule.onNodeWithTag("simpleLaneClip:7").performClick()
        rule.onNodeWithTag("ctx:volume").performClick()
        rule.onNodeWithTag("dockVolume").assertIsDisplayed()
    }

    @Test fun titlesAndSoundStayEditableBeforeTheFirstFilm() {
        val st = simple()
        st.commit(listOf(st.clip(6).copy(start = 0f), st.clip(7)))
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.onNodeWithTag("simpleStrip:advancedOnly").assertDoesNotExist()
        rule.onNodeWithTag("simpleLaneClip:6").assertIsDisplayed()
        rule.onNodeWithTag("simpleLaneClip:7").assertIsDisplayed()
    }

    @Test fun theEndIncludesCaptionsOnEveryTrack() {
        val st = EditorState(emptyList())
        assertEquals(0f, st.projectEnd, 0f)
        st.captions = listOf(UiCaption(1, 1f, 4f, "a"))
        assertEquals(4f, st.projectEnd, 0f)
        st.commit(listOf(simple().clip(7)))
        assertEquals(8f, st.projectEnd, 0f)
        st.captions += UiCaption(2, 8f, 10f, "b", hidden = true)
        assertEquals(10f, st.projectEnd, 0f)
    }

    @Test fun aFilmOnlyOnOtherTracksIsLeftAsItIs() {
        val st = simple()
        val v2 = st.tracks.videoRow(1)
        st.commit(st.clips.map { if (it.track == st.tracks.videoRow(0)) it.copy(track = v2) else it })
        val before = st.clips
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:advancedOnly").assertIsDisplayed()
        assertEquals(before, st.clips)
        assertTrue(SimpleStripModel.storyline(st).isEmpty())
    }
    // ------------------------------------------------------------------ moving, scrubbing, zoom, the transport

    private fun order(st: EditorState) = SimpleStripModel.storyline(st).map { it.id }

    @Test fun aClipMovesAmongTheOthersAsOneUndoStep() {
        val st = simple()
        val undo0 = st.undoCount
        assertTrue(SimpleStripModel.moveBy(st, st.clip(1), 1))
        assertEquals(listOf(2L, 1L, 3L, 4L), order(st))
        assertEquals(undo0 + 1, st.undoCount)
        // no gap: the film is as long as before
        assertEquals(30f, SimpleStripModel.storyline(st).last().end, 1e-3f)
        assertTrue(SimpleStripModel.moveBy(st, st.clip(4), -1))
        assertEquals(listOf(2L, 1L, 4L, 3L), order(st))
        assertTrue(st.undo()); assertTrue(st.undo())
        assertEquals(listOf(1L, 2L, 3L, 4L), order(st))
        // the first can't go earlier, the last can't go later
        assertFalse(SimpleStripModel.moveBy(st, st.clip(1), -1))
        assertFalse(SimpleStripModel.moveBy(st, st.clip(4), 1))
    }

    @Test fun aDroppedClipGoesInAtTheNearestEditPoint() {
        val st = simple()
        val line = SimpleStripModel.storyline(st)
        // clip 1 (0–8) dropped with its start at 15 s: without it the film is 2 (0–5), 3 (5–14), 4 (14–22) – nearest is 14,
        // shown where 4 starts now (22)
        assertEquals(22f, SimpleStripModel.dropPoint(line, st.clip(1), 15f), 1e-3f)
        assertTrue(SimpleStripModel.move(st, st.clip(1), 15f))
        assertEquals(listOf(2L, 3L, 1L, 4L), order(st))
    }

    @Test fun aClipJoinedByATransitionMovesAndTakesItAlong() {
        val st = simple()
        st.transitions = listOf(UiTransition(90, 2, 12.5f, 13.5f, from = 2L, to = 3L))
        var got: MPlan? = null
        st.backend = object : EditBackend {
            override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) {}
            override fun trim(old: Clip, updated: Clip, ripple: Boolean) {}
            override fun split(id: Long, at: Float) {}
            override fun remove(id: Long, ripple: Boolean) {}
            override fun undo() {}
            override fun redo() {}
            override fun magnetic(label: String, plan: (MagTimeline) -> MPlan?) {
                got = plan(magTimelineOf(st.clips, st.tracks, st.transitions, st.magSide))
            }
        }
        // simple mode has no transition to select: the clip's own cross dissolve goes with it
        assertNull(SimpleStripModel.moveBlock(st, st.clip(2)))
        assertTrue(SimpleStripModel.moveBy(st, st.clip(2), -1))
        assertEquals(listOf(2L to 3L), got!!.carry.map { it.from to it.to })
        assertTrue(2L in got!!.dragged)
    }

    /**
     * Two clips joined by a transition are no place to put a clip in (the transition would go – dropped between them on
     * the vivo, a moved clip took their cross dissolve away without a word): a move one place on goes past them.
     */
    @Test fun aClipIsNotPutBetweenClipsJoinedByATransition() {
        val st = simple()
        st.transitions = listOf(UiTransition(90, 2, 12.5f, 13.5f, from = 2L, to = 3L))
        assertTrue(SimpleStripModel.joinedAtStart(st, st.clip(3)))
        assertFalse(SimpleStripModel.joinedAtStart(st, st.clip(2)))
        // 4 one place earlier: not between 2 and 3 – before 2
        assertTrue(SimpleStripModel.moveBy(st, st.clip(4), -1))
        assertEquals(listOf(1L, 4L, 2L, 3L), order(st))
        assertTrue(st.undo())
        // 1 one place later: not between 2 and 3 – after 3
        assertTrue(SimpleStripModel.moveBy(st, st.clip(1), 1))
        assertEquals(listOf(2L, 3L, 1L, 4L), order(st))
        assertEquals(30f, SimpleStripModel.storyline(st).last().end, 1e-3f)
    }

    @Test fun holdingAndDraggingAClipMovesIt() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val undo0 = st.undoCount
        // clip 2 (8–13 s, in view) held and dragged to the film's start
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(800); moveBy(androidx.compose.ui.geometry.Offset(-40f, 0f))
            repeat(10) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(-80f, 0f)) }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:moveInfo").assertIsDisplayed()
        rule.onNodeWithTag("simpleStrip:dropPoint").assertExists()
        rule.onRoot().captureRoboImage("build/shots/s23_enkel_flytta.png")
        rule.onNodeWithTag("simpleClip:2").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(undo0 + 1, st.undoCount)
        assertEquals(listOf(2L, 1L, 3L, 4L), order(st))
    }

    @Test fun draggingAlongTheRulerMovesThePlayhead() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:ruler").performTouchInput { swipeRight(startX = left + 80f, endX = left + 600f, durationMillis = 300) }
        rule.waitForIdle()
        assertTrue("moved through the film: ${st.playhead}", st.playhead > 3f)
        assertEquals("nothing edited", 0, st.undoCount)
    }

    /**
     * Without the centred line a drag along the clips moves the playhead (the strip stays where it is); under the clips it
     * moves the strip (the playhead stays).
     */
    @Test fun draggingOnTheClipsScrubsAndUnderThemScrolls() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        fun left(id: Long) = rule.onNodeWithTag("simpleClip:$id").fetchSemanticsNode().boundsInRoot.left
        val c2 = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().boundsInRoot
        val x0 = left(2)
        // along the storyline's clips, quickly (no hold): the playhead goes – by the finger's way, from where it was (at
        // the start, not to the finger at 8 s) – and the strip doesn't
        val pps = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width / 5f
        rule.onRoot().performTouchInput { swipe(Offset(c2.left + 20f, c2.center.y), Offset(c2.left + 260f, c2.center.y), 250) }
        rule.waitForIdle()
        assertTrue("the playhead moved by the finger's way: ${st.playhead}", st.playhead > 1f && st.playhead <= 240f / pps + 0.05f)
        assertEquals("the strip held still", x0, left(2), 0.5f)
        assertEquals("nothing edited", 0, st.undoCount)
        // under the clips: the strip goes, the playhead doesn't
        val ph = st.playhead
        val y = c2.bottom + 40f
        rule.onRoot().performTouchInput { swipe(Offset(c2.right, y), Offset(c2.right - 300f, y), 250) }
        rule.waitForIdle()
        assertTrue("the strip scrolled: $x0 → ${left(2)}", left(2) < x0 - 100f)
        assertEquals("the playhead stayed", ph, st.playhead, 0.001f)
    }

    /** The scrubbed playhead snaps to a cut near the finger (the strip's snapping); further from it, it follows the finger. */
    @Test fun theScrubbedPlayheadSnapsToACut() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val ruler = rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().boundsInRoot
        val pps = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width / 5f
        val y = ruler.center.y
        // from 6 s, the drag begun, then on to 4 px past the cut at 8 s and let go: on it
        fun dragTo(past: Float) {
            st.playhead = 6f
            rule.waitForIdle()
            rule.onRoot().performTouchInput { down(Offset(300f, y)); advanceEventTime(16); moveTo(Offset(360f, y)) }
            rule.waitForIdle()
            val left = (8f - st.playhead) * pps + past
            rule.onRoot().performTouchInput { repeat(10) { advanceEventTime(16); moveTo(Offset(360f + left * (it + 1) / 10, y)) }; up() }
            rule.mainClock.advanceTimeBy(1000)
            rule.waitForIdle()
        }
        dragTo(4f)
        assertEquals(8f, st.playhead, 0.0001f)
        // 120 px past it: where the finger took it
        dragTo(120f)
        assertTrue("past the cut, not on it: ${st.playhead}", st.playhead > 8.2f)
    }

    /** Caught on a cut, the strip shows it as the timeline shows a snap (a line that lights up); after letting go it goes. */
    @Test fun aCaughtCutIsShownWithASnapLine() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val ruler = rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().boundsInRoot
        val pps = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width / 5f
        val y = ruler.center.y
        st.playhead = 6f
        rule.waitForIdle()
        rule.onRoot().performTouchInput { down(Offset(300f, y)); advanceEventTime(16); moveTo(Offset(360f, y)) }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:snap").assertDoesNotExist()
        // on to the cut at 8 s, the finger still down: caught, the line shows
        val left = (8f - st.playhead) * pps
        rule.onRoot().performTouchInput { repeat(10) { advanceEventTime(16); moveTo(Offset(360f + left * (it + 1) / 10, y)) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:snap").assertExists()
        // let go: it settles on the cut, then the line goes
        rule.onRoot().performTouchInput { up() }
        rule.mainClock.advanceTimeBy(1500)
        rule.waitForIdle()
        assertEquals(8f, st.playhead, 0.0001f)
        rule.onNodeWithTag("simpleStrip:snap").assertDoesNotExist()
        rule.onNodeWithTag("simpleStrip:snapFading").assertDoesNotExist()
    }

    /** A finger resting at the edge of a cut's catch, trembling: caught once and held – not caught and let go each move. */
    @Test fun aTremblingFingerAtACutIsCaughtOnce() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val ruler = rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().boundsInRoot
        val pps = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width / 5f
        val reach = with(rule.density) { 16.dp.toPx() }
        val y = ruler.center.y
        st.playhead = 6f
        rule.waitForIdle()
        rule.onRoot().performTouchInput { down(Offset(300f, y)); advanceEventTime(16); moveTo(Offset(360f, y)) }
        rule.waitForIdle()
        // to the cut at 8 s (caught), then trembling ±0.1 of the reach around the edge of the catch
        val atCut = 360f + (8f - st.playhead) * pps
        rule.onRoot().performTouchInput { repeat(8) { advanceEventTime(16); moveTo(Offset(360f + (atCut - 360f) * (it + 1) / 8, y)) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:snap").assertExists()
        var lost = 0
        repeat(20) { i ->
            val x = atCut + reach * CATCH + (if (i % 2 == 0) 0.1f else -0.1f) * reach
            rule.onRoot().performTouchInput { advanceEventTime(16); moveTo(Offset(x, y)) }
            rule.waitForIdle()
            if (rule.onAllNodesWithTag("simpleStrip:snap").fetchSemanticsNodes().isEmpty()) lost++
        }
        assertEquals("held on the cut all through", 0, lost)
        rule.onRoot().performTouchInput { up() }
    }

    /**
     * A clip taken hold of and lifted out of the storyline: the others stay where they are (its place empty). Put down
     * on the storyline again, elsewhere: they show the film as it will be when it is let go. Lifted out again: back to
     * how it was when it was lifted.
     */
    @Test fun theOthersMakeRoomOnlyWhenALiftedClipIsPutDownAgain() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // (unclipped, from the ruler, which scrolls with the clips: taking hold selects the clip, the strip may scroll)
        fun left(id: Long) = rule.onNodeWithTag("simpleClip:$id").fetchSemanticsNode().positionInRoot.x -
            rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().positionInRoot.x
        fun settle() { rule.mainClock.advanceTimeBy(1000); rule.waitForIdle() }
        val a0 = left(1)
        val w2 = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width.toFloat()
        // clip 2 (8–13 s) taken hold of and lifted up out of the storyline: clip 1 stays
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(800); moveBy(Offset(0f, -40f))
            repeat(6) { advanceEventTime(16); moveBy(Offset(0f, -60f)) }
        }
        settle()
        assertEquals("taken out: clip 1 stays", a0, left(1), 2f)
        // moved over the film's start and put down on the storyline there: clip 1 makes room
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            repeat(10) { advanceEventTime(16); moveBy(Offset(-84f, 0f)) }
            repeat(6) { advanceEventTime(16); moveBy(Offset(0f, 60f)) }
            advanceEventTime(16); moveBy(Offset(0f, 40f))
        }
        settle()
        rule.onNodeWithTag("simpleStrip:dropPoint").assertExists()
        assertEquals("put down at the start: clip 1 made room", a0 + w2, left(1), 2f)
        // lifted out again: as it was when it was lifted
        rule.onNodeWithTag("simpleClip:2").performTouchInput { repeat(7) { advanceEventTime(16); moveBy(Offset(0f, -60f)) } }
        settle()
        assertEquals("lifted again: clip 1 back", a0, left(1), 2f)
        rule.onNodeWithTag("simpleClip:2").performTouchInput { up() }
        rule.waitForIdle()
    }

    /**
     * A clip held at the film's end shows the film as it will be: the others close up, its place last – and the clips
     * connected to them (the name title on clip 3) move with them. Let go, the film is so.
     */
    @Test fun aClipHeldAtTheEndShowsTheFilmAndItsConnectedClipsAsTheyWillBe() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        assertEquals("the title hangs on clip 3", 3L, st.mag().hangers()[6L])
        fun x(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.x -
            rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().positionInRoot.x
        val c1 = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode()
        val pps = c1.size.width / 8f
        val zero = x("simpleClip:1")
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val y = c1.positionInRoot.y + c1.size.height / 2f
        // clip 1 (0–8 s) taken hold of and carried to the strip's right edge: the strip runs on to the film's end
        rule.onRoot().performTouchInput {
            down(Offset(c1.positionInRoot.x + 100f, y)); advanceEventTime(800)
            repeat(12) { advanceEventTime(16); moveTo(Offset(100f + (root.width - 130f) * (it + 1) / 12, y)) }
        }
        rule.mainClock.advanceTimeBy(4000)
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:dropPoint").assertExists()
        assertEquals("clip 4 closed up to 14 s", zero + 14f * pps, x("simpleClip:4"), 3f)
        assertEquals("the title went with clip 3 (15 → 7 s)", zero + 7f * pps, x("simpleLaneClip:6"), 3f)
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(listOf(2L, 3L, 4L, 1L), order(st))
    }

    /** The playhead dragged to the strip's edge and held there: the strip pans that way, the playhead going on. */
    @Test fun thePlayheadHeldAtTheEdgePansTheStrip() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val ruler = rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().boundsInRoot
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        fun left(id: Long) = rule.onNodeWithTag("simpleClip:$id").fetchSemanticsNode().boundsInRoot.left
        val x0 = left(1)
        rule.onRoot().performTouchInput {
            down(Offset(root.width / 2, ruler.center.y))
            repeat(10) { advanceEventTime(16); moveTo(Offset(root.width / 2 + (root.width / 2 - 8f) * (it + 1) / 10, ruler.center.y)) }
        }
        val p0 = st.playhead
        rule.mainClock.advanceTimeBy(800)
        rule.waitForIdle()
        assertTrue("the strip panned: $x0 → ${left(1)}", left(1) < x0 - 50f)
        assertTrue("the playhead went on: $p0 → ${st.playhead}", st.playhead > p0 + 0.5f)
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
    }

    /**
     * A finger in the edge but moving out of it (dragged back from the right edge): no carry the other way – the edge
     * pushed the playhead forward between the finger's moves while the finger pulled it back, and at a cut the picture
     * flickered between the clips on both sides (measured on the vivo).
     */
    @Test fun aFingerLeavingTheEdgeIsNotCarriedTheOtherWay() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val ruler = rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().boundsInRoot
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val y = ruler.center.y
        // dragged into the right edge and held a moment (carried on, as it should), then slowly back to the left while
        // still inside the edge – with pauses between the moves
        val x0 = root.width - 8f
        // (the clock by hand: the carry runs every frame, and an idle wait would let it run to the film's end)
        rule.mainClock.autoAdvance = false
        rule.onRoot().performTouchInput {
            down(Offset(x0 - 150f, y))
            repeat(10) { advanceEventTime(16); moveTo(Offset(x0 - 150f + 15f * (it + 1), y)) }
        }
        rule.mainClock.advanceTimeBy(100)
        rule.waitForIdle()
        val seen = mutableListOf(st.playhead)
        repeat(6) { i ->
            rule.onRoot().performTouchInput { advanceEventTime(16); moveTo(Offset(x0 - 3f * (i + 1), y)) }
            rule.mainClock.advanceTimeBy(120)
            rule.waitForIdle()
            seen += st.playhead
        }
        rule.onRoot().performTouchInput { up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertTrue("well before the film's end: $seen", seen[0] < 29f)
        for (k in 1 until seen.size) assertTrue("never carried forward while the finger goes back: $seen", seen[k] <= seen[k - 1] + 1e-3f)
    }

    /** With the centred line the strip's drag snaps too: drawn to the cut at 8 s while the finger is down, on it when let go. */
    @Test fun theCentredStripSnapsToACutWhileDragged() {
        val st = simple().apply { centerPlayhead = true }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val c1 = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode()
        val pps = c1.size.width / 8f
        val y = c1.positionInRoot.y + c1.size.height / 2f
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        // the drag begun (the touch slop's own way moves nothing), then the film moved left under the line to 5 px
        // past 8 s – slowly, the finger kept down
        val x0 = root.width - 40f
        rule.onRoot().performTouchInput { down(Offset(x0, y)); advanceEventTime(40); moveTo(Offset(x0 - 100f, y)) }
        rule.waitForIdle()
        val left = (8f - st.playhead) * pps + 5f
        rule.onRoot().performTouchInput {
            repeat(20) { advanceEventTime(40); moveTo(Offset(x0 - 100f - left * (it + 1) / 20, y)) }
        }
        rule.waitForIdle()
        assertEquals("drawn to the cut while held", 8f, st.playhead, 0.005f)
        rule.onRoot().performTouchInput { advanceEventTime(400); up() }
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals("let go: on it", 8f, st.playhead, 0.0001f)
    }

    /**
     * Past a cut the scrubbed playhead holds on it and then catches up with the finger – it never jumps (let go of the
     * stop at the edge of its reach, it jumped back by that much; with the centred line the whole strip did). And the
     * centred strip doesn't jump by the touch slop when a drag begins.
     */
    @Test fun theScrubbedPlayheadPassesACutWithoutJumping() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val ruler = rule.onNodeWithTag("simpleStrip:ruler").fetchSemanticsNode().boundsInRoot
        val c2 = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode()
        val cut = c2.positionInRoot.x // 8 s
        val pps = c2.size.width / 5f
        val seen = ArrayList<Float>()
        // from 7 s: the drag begun, then 2 px at a time past the cut at 8 s
        st.playhead = 7f
        rule.waitForIdle()
        rule.onRoot().performTouchInput { down(Offset(cut - 120f, ruler.center.y)); moveTo(Offset(cut - 80f, ruler.center.y)) }
        var x = cut - 80f
        while (x < cut + 240f) {
            x += 2f
            rule.onRoot().performTouchInput { advanceEventTime(16); moveTo(Offset(x, ruler.center.y)) }
            rule.waitForIdle()
            seen += st.playhead
        }
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        // all but still on the cut for a while (within a hundredth of a second), easing on and off it
        assertTrue("drawn to the cut: ${seen.count { abs(it - 8f) < 0.01f }}", seen.count { abs(it - 8f) < 0.01f } >= 3)
        assertTrue("always forward", seen.dropWhile { it < 1f }.zipWithNext().all { (a, b) -> b >= a - 1e-4f })
        // (once the drag has begun: the playhead comes under the finger then)
        val most = seen.dropWhile { it < 1f }.drop(1).zipWithNext { a, b -> abs(b - a) }.maxOrNull() ?: 0f
        assertTrue("no jump: the largest step was ${most * pps} px for 2 px", most * pps <= 4.5f)
        // the centred strip: the first moves after the slop move it as little as the finger
        st.centerPlayhead = true
        rule.waitForIdle()
        val y = c2.positionInRoot.y + c2.size.height / 2f
        val p0 = st.playhead
        rule.onRoot().performTouchInput {
            down(Offset(600f, y)); advanceEventTime(16); moveTo(Offset(560f, y)); advanceEventTime(16); moveTo(Offset(558f, y))
        }
        rule.waitForIdle()
        // (the finger went 42 px; the slop's own way – about 21 px – isn't added)
        assertTrue("no jump by the slop: ${(st.playhead - p0) * pps} px", abs(st.playhead - p0) * pps < 30f)
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
    }

    /** The thumb coming down beside the playhead takes it from where it is: it never jumps to the thumb. */
    @Test fun aDragNeverPutsThePlayheadUnderTheThumbAtOnce() {
        val st = simple().apply { playhead = 2f }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val c3 = rule.onNodeWithTag("simpleClip:3").fetchSemanticsNode() // 13–22 s
        val pps = c3.size.width / 9f
        val y = c3.positionInRoot.y + c3.size.height / 2f
        val x = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().positionInRoot.x + 40f // in clip 2, about 8.5 s
        rule.onRoot().performTouchInput { down(Offset(x, y)); advanceEventTime(16); moveTo(Offset(x + 40f, y)); advanceEventTime(16); moveTo(Offset(x + 70f, y)) }
        rule.waitForIdle()
        assertTrue("from 2 s by the finger's way: ${st.playhead}", st.playhead > 2f && st.playhead < 2f + 70f / pps + 0.05f)
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
    }

    /** The playhead out of view when a drag begins: the thumb takes it where it came down (the strip doesn't jump to it). */
    @Test fun aDragWithThePlayheadOutOfViewTakesItWhereTheThumbIs() {
        val st = simple().apply { playhead = 29f }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        fun x(id: Long) = rule.onNodeWithTag("simpleClip:$id").fetchSemanticsNode().positionInRoot.x
        val x1 = x(1)
        val c2 = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode() // 8–13 s
        val pps = c2.size.width / 5f
        val y = c2.positionInRoot.y + c2.size.height / 2f
        val at = c2.positionInRoot.x + pps // about 9 s
        // (past the touch slop: the drag begins)
        rule.onRoot().performTouchInput { down(Offset(at, y)); advanceEventTime(16); moveTo(Offset(at + 40f, y)); advanceEventTime(16); moveTo(Offset(at + 70f, y)) }
        rule.waitForIdle()
        assertEquals("near the thumb", 9.5f, st.playhead, 0.7f)
        assertEquals("the strip didn't jump", x1, x(1), 0.5f)
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
    }

    /**
     * A pinch zooms about the playhead: it stays where it is on the screen through every step – the strip doesn't slide
     * sideways (its place was put right a frame after the zoom, and the fingers' own drift moved it).
     */
    @Test fun aPinchKeepsThePlayheadWhereItIs() {
        val st = simple().apply { playhead = 3f }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        fun lineX() = rule.onNodeWithTag("simplePlayhead").fetchSemanticsNode().positionInRoot.x
        fun clipW() = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width
        val x0 = lineX()
        val w0 = clipW()
        val seen = ArrayList<Float>()
        // two fingers moving apart – and both drifting to the right as they do
        rule.onNodeWithTag("simpleStrip:zoomable").performTouchInput {
            down(0, center - Offset(60f, 0f)); down(1, center + Offset(60f, 0f))
        }
        for (i in 1..12) {
            rule.onNodeWithTag("simpleStrip:zoomable").performTouchInput {
                advanceEventTime(16)
                updatePointerTo(0, center - Offset(60f + 12f * i, 0f) + Offset(6f * i, 0f))
                updatePointerTo(1, center + Offset(60f + 12f * i, 0f) + Offset(6f * i, 0f))
                move()
            }
            rule.waitForIdle()
            seen += lineX()
        }
        rule.onNodeWithTag("simpleStrip:zoomable").performTouchInput { up(0); up(1) }
        rule.waitForIdle()
        assertTrue("zoomed: $w0 → ${clipW()}", clipW() > w0 * 1.5f)
        assertTrue("the playhead stayed at $x0 through the pinch: $seen", seen.all { abs(it - x0) <= 1.5f })
        assertEquals("the playhead's time too", 3f, st.playhead, 0.0001f)
    }

    /** With the centred line a pinch leaves the film's place under the line: the same time, the line in the middle. */
    @Test fun aPinchUnderTheCentredLineKeepsTheTime() {
        val st = simple().apply { centerPlayhead = true; playhead = 10f }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        fun under(): Float { // the film's time under the middle of the strip, read from clip 2 (8–13 s)
            val c = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode()
            return 8f + (root.width / 2f - c.positionInRoot.x) / (c.size.width / 5f)
        }
        assertEquals(10f, under(), 0.05f)
        for (i in 1..10) {
            rule.onNodeWithTag("simpleStrip:zoomable").performTouchInput {
                if (i == 1) { down(0, center - Offset(60f, 0f)); down(1, center + Offset(60f, 0f)) }
                advanceEventTime(16)
                updatePointerTo(0, center - Offset(60f + 14f * i, 0f)); updatePointerTo(1, center + Offset(60f + 14f * i, 0f)); move()
            }
            rule.waitForIdle()
            assertEquals("step $i", 10f, under(), 0.05f)
        }
        rule.onNodeWithTag("simpleStrip:zoomable").performTouchInput { up(0); up(1) }
        assertEquals(10f, st.playhead, 0.0001f)
    }

    /**
     * The playhead standing near the strip's edge when a drag begins: the strip goes along no faster than the playhead
     * moves – it doesn't leap to make room (it jumped by up to the margin on the first move).
     */
    @Test fun theStripNeverLeapsToKeepThePlayheadInView() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val c1 = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode()
        val pps = c1.size.width / 8f
        val y = c1.positionInRoot.y + c1.size.height / 2f
        fun x1() = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode().positionInRoot.x
        // the playhead 20 px from the strip's right edge (inside the margin)
        st.playhead = (root.width - 20f - c1.positionInRoot.x) / pps
        rule.waitForIdle()
        var last = x1()
        val steps = ArrayList<Float>()
        rule.onRoot().performTouchInput { down(Offset(400f, y)); advanceEventTime(16); moveTo(Offset(440f, y)) }
        rule.waitForIdle()
        steps += abs(x1() - last); last = x1()
        for (i in 1..20) {
            rule.onRoot().performTouchInput { advanceEventTime(16); moveTo(Offset(440f + 3f * i, y)) }
            rule.waitForIdle()
            steps += abs(x1() - last); last = x1()
        }
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        // (the first move carries what is left of the touch slop – a few px; after it, 3 px a step)
        assertTrue("no leap: $steps", steps.first() <= 25f && steps.drop(1).all { it <= 4.5f })
        assertTrue("and the strip did go along: $steps", steps.sum() > 20f)
    }

    /**
     * A move is told the clip's place in the film closed up without it (what the preview shows): clip 1 (8 s) put
     * between 2 and 3 lands there – told the place in the film as it stands, it landed a cut too far.
     */
    @Test fun aMoveTakesThePlaceInTheFilmClosedUp() {
        val st = simple()
        // closed up without clip 1: clip 2 is 0–5, clip 3 is 5–14 – between them is 5 s
        assertTrue(SimpleStripModel.move(st, st.clip(1), 5f))
        assertEquals(listOf(2L, 1L, 3L, 4L), order(st))
    }

    @Test fun twoFingersZoomTheStrip() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val w0 = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width
        rule.onNodeWithTag("simpleStrip:zoomable").performTouchInput {
            pinch(center - androidx.compose.ui.geometry.Offset(30f, 0f), center - androidx.compose.ui.geometry.Offset(300f, 0f),
                center + androidx.compose.ui.geometry.Offset(30f, 0f), center + androidx.compose.ui.geometry.Offset(300f, 0f), durationMillis = 300)
        }
        rule.waitForIdle()
        val w1 = rule.onNodeWithTag("simpleClip:2").fetchSemanticsNode().size.width
        assertTrue("wider after the pinch: $w0 → $w1", w1 > w0 * 2)
        assertEquals("a zoom is no edit", 0, st.undoCount)
    }

    @Test fun theCentredPlayheadStaysInTheMiddleAndTheStripScrubs() {
        val st = simple().apply { centerPlayhead = true }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simplePlayhead").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/s24_enkel_centrerad.png")
        // the strip dragged left: later in the film
        rule.onNodeWithTag("simpleStrip:track").performTouchInput { swipeLeft(startX = right - 40f, endX = left + 40f, durationMillis = 400) }
        rule.waitForIdle()
        assertTrue("scrubbed: ${st.playhead}", st.playhead > 2f)
        assertEquals(0, st.undoCount)
    }

    @Test fun simpleModeHasStartPlayAndEndOnlyAndNoTranscript() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f }
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("timecode").assertExists()
        st.switchMode(true)
        rule.waitForIdle()
        rule.onNodeWithTag("simple:start").assertIsDisplayed()
        rule.onNodeWithTag("simple:play").assertIsDisplayed()
        rule.onNodeWithTag("simple:end").assertIsDisplayed()
        rule.onNodeWithTag("timecode").assertDoesNotExist()
        rule.onNodeWithTag("view:transcript").assertDoesNotExist()
        rule.onNodeWithTag("simple:end").performClick()
        rule.waitForIdle()
        assertEquals(st.projectEnd, st.playhead, 1e-4f)
        rule.onNodeWithTag("simple:start").performClick()
        rule.waitForIdle()
        assertEquals(0f, st.playhead, 0f)
        // the centred playhead is offered in simple mode too
        rule.onNodeWithTag("modes:menu").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("mode:center").assertIsDisplayed()
    }
    // ------------------------------------------------------------------ the mockup's layout

    @Test fun aLongFilmCanBeZoomedOutToTheWholeFilm() {
        val st = simple()
        // a long film: each storyline clip ten minutes
        var t = 0f
        st.commit(st.clips.map { c -> if (c.track == st.tracks.videoRow(0)) c.copy(start = t, length = 600f, srcLen = 606f).also { t += 600f } else c })
        val undo0 = st.undoCount
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // at first readable (the strip scrolls); the overview button shows the whole film
        val w0 = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode().size.width
        rule.onNodeWithTag("simpleStrip:overview").performClick()
        rule.waitForIdle()
        val w1 = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode().size.width
        assertTrue("zoomed out: $w0 → $w1", w1 < w0 / 10)
        val strip = rule.onNodeWithTag("simpleStrip:zoomable").fetchSemanticsNode().boundsInRoot
        val last = rule.onNodeWithTag("simpleClip:4").fetchSemanticsNode().boundsInRoot
        assertTrue("the last clip in view: $last in $strip", last.right <= strip.right + 1f)
        rule.onNodeWithTag("simpleStrip:overview").assertDoesNotExist()
        rule.onRoot().captureRoboImage("build/shots/s25_enkel_oversikt.png")
        assertEquals("zooming is no edit", undo0, st.undoCount)
    }

    @Test fun theRowsShowEachTracksClipsAndThereIsAnAddTile() {
        val st = simple()
        var asked: AddAction? = null
        st.onAddAction = { asked = it }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        for (id in listOf(5L, 6L, 7L, 8L, 9L, 10L, 11L)) rule.onNodeWithTag("simpleLaneClip:$id", useUnmergedTree = true).assertExists()
        // (the title lies past the screen's edge at the first zoom: its click action, as a screen reader would)
        rule.runOnIdle { rule.onNodeWithTag("simpleLaneClip:6").fetchSemanticsNode().config[SemanticsActions.OnClick].action?.invoke() }
        rule.waitForIdle()
        assertEquals(6L, st.selected)
        // a selected layer has its handles on its row
        rule.onNodeWithTag("simpleHandle:end").assertExists()
        rule.onNodeWithTag("simpleStrip:add").assertExists()
        rule.runOnIdle { rule.onNodeWithTag("simpleStrip:add").fetchSemanticsNode().config[SemanticsActions.OnClick].action?.invoke() }
        assertEquals(AddAction.MEDIA, asked)
    }

    @Test fun theTipShowsOnceUntilClosed() {
        val st = simple()
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleTip").assertIsDisplayed()
        rule.onNodeWithTag("simpleTip:ok").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("simpleTip").assertDoesNotExist()
        assertTrue(AppPrefs.simpleTipSeen(ctx))
    }

    @Test fun theMockupsBarsAreTheAdvancedActions() {
        // (B-roll_hamn with its sound linked, as an imported clip has it; C012_marknad without)
        val st = EditorState(EditorState.initialClips().map { if (it.id == 2L || it.id == 9L) it.copy(link = 42) else it }).apply { props = FakeProps(); playhead = 3f }
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        st.switchMode(true)
        rule.waitForIdle()
        // the top: the project and Save video, no workspaces
        rule.onNodeWithTag("simpleTop").assertIsDisplayed()
        rule.onNodeWithTag("simple:save").assertIsDisplayed()
        rule.onNodeWithTag("modes").assertDoesNotExist()
        // the bottom bar with nothing selected: Add, Music, Text, Filter, Format
        for (t in listOf("add:media", "add:sound", "add:title", "add:filter", "add:format")) rule.onNodeWithTag(t).assertIsDisplayed()
        rule.onNodeWithTag("add:captions").assertDoesNotExist()
        // a video clip without sound of its own: nothing for Sound to set, so no Sound (its level would be refused)
        st.selected = 4L
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:volume").assertDoesNotExist()
        // with its sound linked: split here, speed, sound, filter, zoom, delete – delete last
        st.selected = 2L
        rule.waitForIdle()
        val tags = listOf("ctx:split", "ctx:speed", "ctx:volume", "ctx:filter", "ctx:picture", "ctx:delete")
        val xs = tags.map { rule.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot.left }
        assertEquals("in the mockup's order", xs.sorted(), xs)
        rule.onRoot().captureRoboImage("build/shots/s26_enkel_klipp.png")
        // Text: captions from the speech are one tap away
        st.selected = null
        rule.waitForIdle()
        rule.onNodeWithTag("add:title").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("simple:captions").assertExists()
        rule.onRoot().captureRoboImage("build/shots/s27_enkel_text.png")
    }

    /**
     * A caption in simple mode: tapped it is selected, as in advanced mode – the bar offers edit, split, new and delete,
     * and Edit opens the caption's editor; tapped again it is let go.
     */
    @Test fun aCaptionIsSelectedAndEditedInSimpleMode() {
        // (the storyline alone: the captions' row is then in sight under it)
        val st = EditorState(EditorState.initialClips().filter { it.id in 1L..4L }).apply {
            props = FakeProps(); playhead = 0f
            captions = listOf(UiCaption(1, 0.5f, 2f, "Hej och välkommen"), UiCaption(2, 2.5f, 4f, "I dag ska vi"))
        }
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        st.switchMode(true)
        rule.waitForIdle()
        rule.onNodeWithTag("simpleCaption:2", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(2L, st.selectedCaption)
        assertEquals(2.5f, st.playhead, 0.0001f)
        for (t in listOf("cap:Redigera", "cap:Dela", "cap:Ny", "cap:Ta bort")) rule.onNodeWithTag(t).assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/s28_enkel_undertext.png")
        rule.onNodeWithTag("cap:Redigera").performClick()
        rule.waitForIdle()
        assertTrue("the caption's editor", st.editingCaption)
        rule.onNodeWithTag("captionText").assertExists()
        // back: the editor closes, the caption stays selected; a second tap on it lets it go
        st.editingCaption = false
        rule.waitForIdle()
        rule.onNodeWithTag("simpleCaption:2", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(null, st.selectedCaption)
        rule.onNodeWithTag("add:media").assertIsDisplayed()
    }

    /** A caption dragged in the strip: snapped, kept between its neighbours on its track, at least a frame long. */
    @Test fun aDraggedCaptionSnapsAndStaysBetweenItsNeighbours() {
        // (the storyline's cuts: 8, 13, 22 s)
        val st = EditorState(EditorState.initialClips().filter { it.id in 1L..4L }).apply {
            playhead = 20f
            captions = listOf(UiCaption(1, 0.5f, 2f, "a"), UiCaption(2, 2.5f, 4f, "b"), UiCaption(3, 9f, 10f, "c"))
        }
        val b = st.captions[1]
        // moved 3.9 s later: its end (7.9) snaps to the cut at 8 s
        val snapped = captionDrag(st, b, 0, 3.9f, 0.2f)
        assertEquals(6.5f, snapped.first, 1e-4f); assertEquals(8f, snapped.second, 1e-4f); assertEquals(8f, snapped.third!!, 1e-4f)
        // nothing within reach: where the finger took it, no snap
        val free = captionDrag(st, b, 0, 1f, 0.2f)
        assertEquals(3.5f, free.first, 1e-4f); assertEquals(null, free.third)
        // far later: stopped by the next caption (9 s); far earlier: by the one before (ends at 2 s)
        assertEquals(9f, captionDrag(st, b, 0, 10f, 0.2f).second, 1e-4f)
        assertEquals(2f, captionDrag(st, b, 0, -10f, 0.2f).first, 1e-4f)
        // the end trimmed past the next caption: stops at it; the start trimmed past the end: a frame stays
        assertEquals(9f, captionDrag(st, b, 1, 10f, 0.2f).second, 1e-4f)
        val short = captionDrag(st, b, -1, 10f, 0.2f)
        assertEquals(FRAME, short.second - short.first, 1e-4f)
    }

    /** In the strip: a selected caption's end handle makes it longer; held and dragged, it moves. One edit each. */
    @Test fun aCaptionIsTrimmedAndMovedInSimpleMode() {
        val fake = FakeProps()
        val st = EditorState(EditorState.initialClips().filter { it.id in 1L..4L }).apply {
            props = fake; playhead = 0f
            captions = listOf(UiCaption(1, 0.5f, 2f, "Hej och välkommen"), UiCaption(2, 8f, 9f, "I dag ska vi"))
        }
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        st.switchMode(true)
        rule.waitForIdle()
        val pps = rule.onNodeWithTag("simpleCaption:1", useUnmergedTree = true).fetchSemanticsNode().size.width / 1.5f
        rule.onNodeWithTag("simpleCaption:1", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        // the end handle 1 s later
        rule.onNodeWithTag("simpleCaption:1:end", useUnmergedTree = true).performTouchInput {
            down(center); repeat(10) { advanceEventTime(16); moveBy(Offset(pps / 10f, 0f)) }; up()
        }
        rule.waitForIdle()
        assertEquals(listOf("trimcaption 1 out 1.00"), fake.log.filter { it.startsWith("trimcaption") || it.startsWith("movecaption") })
        // held, then dragged 2 s later (the playhead away from it: it would be snapped to)
        st.playhead = 28f
        rule.waitForIdle()
        rule.onNodeWithTag("simpleCaption:1", useUnmergedTree = true).performTouchInput {
            down(center); advanceEventTime(800); repeat(20) { advanceEventTime(16); moveBy(Offset(pps / 10f, 0f)) }; up()
        }
        rule.waitForIdle()
        val moves = fake.log.filter { it.startsWith("movecaption") }
        assertEquals(1, moves.size)
        val dt = moves[0].substringAfterLast(' ').toFloat()
        assertTrue("about 2 s later: $dt", dt in 1.8f..2.2f)
        // the engine has moved it; dragged again, it goes on from where it is now
        st.captions = st.captions.map { if (it.id == 1L) it.copy(start = 4f, end = 5.5f) else it }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleCaption:1", useUnmergedTree = true).performTouchInput {
            down(center); advanceEventTime(800); repeat(10) { advanceEventTime(16); moveBy(Offset(pps / 10f, 0f)) }
        }
        rule.waitForIdle()
        assertEquals("shown a second later than its new place", 5f, st.playhead, 0.2f)
        rule.onNodeWithTag("simpleCaption:1", useUnmergedTree = true).performTouchInput { up() }
    }

    // ------------------------------------------------------------------ the strip's touch

    @Test fun aTapUnderTheClipsDeselectsAndLeavesThePlayhead() {
        val st = simple().apply { playhead = 4f; selected = 2L }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:track").performTouchInput { click(androidx.compose.ui.geometry.Offset(centerX, bottom - 20f)) }
        rule.waitForIdle()
        assertNull(st.selected)
        assertEquals(4f, st.playhead, 0f)
    }

    @Test fun aDragUnderTheClipsScrollsTheStrip() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val x0 = rule.onNodeWithTag("simpleClip:3").fetchSemanticsNode().positionInRoot.x
        rule.onNodeWithTag("simpleStrip:track").performTouchInput { swipeLeft(startX = right - 40f, endX = left + 40f, durationMillis = 300) }
        rule.waitForIdle()
        // (the swipe started low in the strip, under the clips)
        val x1 = rule.onNodeWithTag("simpleClip:3").fetchSemanticsNode().positionInRoot.x
        assertTrue("scrolled: $x0 → $x1", x1 < x0 - 100f)
        assertEquals(0, st.undoCount)
    }

    @Test fun withTheCentredPlayheadATrimMovesItOnlyWhenTheFingerLifts() {
        val st = simple().apply { centerPlayhead = true; playhead = 10f; selected = 2L }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleHandle:end").performTouchInput { down(center); repeat(8) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(-12f, 0f)) } }
        rule.waitForIdle()
        assertEquals("still while the finger is down", 10f, st.playhead, 0f)
        // the line says what letting go does, and the part cut off says how much
        rule.onNodeWithTag("simpleStrip:releaseHint", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("simpleClip:cut", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("simpleHandle:end").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(1, st.undoCount)
        assertTrue("at the edit afterwards: ${st.playhead}", abs(st.playhead - st.clip(2).end) < 0.1f)
    }

    @Test fun aClipHeldAtTheEdgeScrollsTheStrip() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // clip 1 taken to the right edge and held there: the strip scrolls on, the clip goes far along
        rule.onNodeWithTag("simpleClip:1").performTouchInput {
            down(center); advanceEventTime(800)
            repeat(9) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(70f, 0f)) }
        }
        rule.mainClock.advanceTimeBy(2500)
        rule.waitForIdle()
        rule.onNodeWithTag("simpleClip:1").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(1, st.undoCount)
        assertEquals("moved past what was in view", 1L, SimpleStripModel.storyline(st).last().id)
    }

    // ------------------------------------------------------------------ the rows under the clips

    @Test fun theVideoRowsAreOverTheStorylineAndTheSoundUnderIt() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        fun top(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        // as in the timeline and the picture: V3 (the title) over V2 (the adjustment clip) over the storyline, then A1–A3
        assertTrue(top("simpleLaneClip:6") < top("simpleLaneClip:5"))
        assertTrue(top("simpleLaneClip:5") < top("simpleClip:2"))
        assertTrue(top("simpleClip:2") < top("simpleLaneClip:7"))
        assertTrue(top("simpleLaneClip:7") < top("simpleLaneClip:9"))
        assertTrue(top("simpleLaneClip:9") < top("simpleLaneClip:11"))
    }

    @Test fun aClipDraggedUpLeavesTheStorylineForARowOverIt() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val undo0 = st.undoCount
        // clip 2 held and dragged straight up onto the row over it (V2)
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(800)
            repeat(5) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(0f, -30f)) }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleLane:target").assertExists()
        rule.onNodeWithTag("simpleClip:2").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(undo0 + 1, st.undoCount)
        assertEquals(listOf(1L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        assertTrue(SimpleStripModel.lanes(st).any { l -> l.kind != SimpleStripModel.LaneKind.SOUND && l.clips.any { it.id == 2L } })
    }

    @Test fun aClipDraggedOntoASoundRowStaysWhereItWas() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(800)
            repeat(6) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(0f, 30f)) }
            up()
        }
        rule.waitForIdle()
        assertEquals("video doesn't go on a sound track", 0, st.undoCount)
        assertEquals(listOf(1L, 2L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
    }

    @Test fun aLayerDraggedAlongItsRowMoves() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val s0 = st.clip(5).start
        rule.onNodeWithTag("simpleLaneClip:5").performTouchInput {
            down(center); advanceEventTime(800)
            repeat(6) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(20f, 0f)) }
            up()
        }
        rule.waitForIdle()
        assertEquals(1, st.undoCount)
        assertTrue("later: ${st.clip(5).start}", st.clip(5).start > s0 + 0.3f)
        assertEquals(1, st.clip(5).track)
    }

    @Test fun aLockedTrackShowsItsMarkAndExplains() {
        val st = simple()
        st.trackStates = st.trackStates.mapIndexed { i, t -> if (i == 1) t.copy(locked = true) else t }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleLane:marks:1").assertExists().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:openAdvanced").assertExists()
        assertEquals(SimpleStripModel.Block.LOCKED, SimpleStripModel.moveBlock(st, st.clip(5)))
    }

    @Test fun moreRowsThanRoomScrollUpAndDown() {
        val st = simple()
        rule.setContent { KlippTheme { androidx.compose.foundation.layout.Box(Modifier.height(400.dp)) { SimpleStrip(st) } } }
        rule.waitForIdle()
        // the storyline in view from the start; the rows past the strip's room a scroll away
        rule.onNodeWithTag("simpleClip:1").assertIsDisplayed()
        fun shown(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height > 1f
        assertFalse("the last sound row is out of view at first", shown("simpleLaneClip:11"))
        // a swipe up beside the clips (on a clip a quick swipe cuts or deletes it, as in the timeline): the rows under
        // the storyline
        rule.onNodeWithTag("simpleStrip:rows").performTouchInput { swipe(androidx.compose.ui.geometry.Offset(left + 10f, bottom - 10f), androidx.compose.ui.geometry.Offset(left + 10f, top + 10f), 300) }
        rule.waitForIdle()
        assertTrue(shown("simpleLaneClip:11"))
        // and down again: the rows over it
        rule.onNodeWithTag("simpleStrip:rows").performTouchInput { swipe(androidx.compose.ui.geometry.Offset(left + 10f, top + 10f), androidx.compose.ui.geometry.Offset(left + 10f, bottom - 10f), 300) }
        rule.waitForIdle()
        assertTrue(shown("simpleLaneClip:5"))
        rule.onRoot().captureRoboImage("build/shots/s24_enkel_rader.png")
    }

    // ------------------------------------------------------------------ delete, layers over layers, the magnet

    // ------------------------------------------------------------------ the timeline's quick swipes (the gesture tips)

    private fun quick(tag: String, dy: Float, holdMs: Long = 16) = rule.onNodeWithTag(tag).performTouchInput {
        down(center); advanceEventTime(holdMs)
        moveBy(androidx.compose.ui.geometry.Offset(2f, dy / 2)); advanceEventTime(16)
        moveBy(androidx.compose.ui.geometry.Offset(0f, dy / 2)); advanceEventTime(16)
        up()
    }

    @Test fun aQuickSwipeDownCutsTheClipWhereTheFingerWent() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // clip 2 (8–13 s), swiped down through its middle
        quick("simpleClip:2", 90f)
        rule.waitForIdle()
        val line = SimpleStripModel.storyline(st)
        assertEquals(5, line.size)
        val cut = line[2].start
        assertTrue("cut inside clip 2: $cut", cut > 9f && cut < 12f)
        assertEquals(8f, line[1].start, 1e-4f)
        assertEquals(13f, line[3].start, 1e-4f)
        assertEquals(1, st.undoCount)
    }

    @Test fun aSwipeCutsTheClipWhereItIsNowNotWhereItWas() {
        val st = simple()
        // the clip as the gesture was first given it: clip 2 at 40 s; since then it has moved to 8 s (the same clip, the
        // same zoom – the gesture isn't started again)
        val was = st.clip(2).copy(start = 40f)
        val pps = 100f
        rule.setContent {
            KlippTheme {
                val haptics = rememberHaptics()
                androidx.compose.foundation.layout.Box(
                    Modifier.size(with(androidx.compose.ui.platform.LocalDensity.current) { (was.length * pps).toDp() }, 80.dp)
                        .swipeCut(st, was, pps, haptics) { _, _ -> }.testTag("clip")
                )
            }
        }
        rule.waitForIdle()
        // swiped down 150 px into it: cut 1.5 s into the clip where it is now (at 40 + 1.5 s, where it was: no cut)
        rule.onNodeWithTag("clip").performTouchInput {
            down(centerLeft + androidx.compose.ui.geometry.Offset(150f, 0f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(2f, 30f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 30f)); advanceEventTime(16)
            up()
        }
        rule.waitForIdle()
        assertEquals(9.5f, SimpleStripModel.storyline(st).getOrNull(2)?.start ?: -1f, 0.05f)
        assertEquals(1, st.undoCount)
    }

    @Test fun theCutShowsAsARedLineWhileTheFingerIsDown() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(2f, 45f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 45f)); advanceEventTime(16)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:knife").assertExists()
        rule.onRoot().captureRoboImage("build/shots/s25_enkel_kniv.png")
        assertEquals("nothing cut yet", 4, SimpleStripModel.storyline(st).size)
        rule.onNodeWithTag("simpleClip:2").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(5, SimpleStripModel.storyline(st).size)
        rule.onNodeWithTag("simpleStrip:knife").assertDoesNotExist()
    }

    @Test fun aSwipeDownTheSystemTakesAwayCutsNothing() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(2f, 45f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 45f)); advanceEventTime(16)
            cancel()
        }
        rule.waitForIdle()
        assertEquals(4, SimpleStripModel.storyline(st).size)
        assertEquals(0, st.undoCount)
        rule.onNodeWithTag("simpleStrip:knife").assertDoesNotExist()
    }

    @Test fun aSwipeDownTakenBackBeforeLettingGoCutsNothing() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // down through clip 2, then back up to where the finger went down: the line goes grey
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(2f, 45f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 45f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(-2f, -88f)); advanceEventTime(16)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:knifeOff").assertExists()
        rule.onRoot().captureRoboImage("build/shots/s26_enkel_kniv_tillbaka.png")
        // let go there: nothing cut, no undo step
        rule.onNodeWithTag("simpleClip:2").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(4, SimpleStripModel.storyline(st).size)
        assertEquals(0, st.undoCount)
        // down, back up and down again: red again, and it cuts
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(2f, 45f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 45f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(-2f, -88f)); advanceEventTime(16)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 90f)); advanceEventTime(16)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:knife").assertExists()
        rule.onNodeWithTag("simpleClip:2").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(5, SimpleStripModel.storyline(st).size)
        assertEquals(1, st.undoCount)
    }

    @Test fun aQuickFlickUpDeletesNothing() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // (taken up, a clip is a layer over the film – the bar's Delete takes it out)
        quick("simpleClip:2", -90f)
        quick("simpleLaneClip:5", -60f)
        rule.waitForIdle()
        assertEquals(listOf(1L, 2L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        assertTrue(st.clips.any { it.id == 5L })
        assertEquals(0, st.undoCount)
    }

    @Test fun aSlowOrSidewaysDragIsNoSwipe() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // slow: the finger rested before it went down
        quick("simpleClip:2", 90f, holdMs = 250)
        // sideways: the strip scrolls
        rule.onNodeWithTag("simpleClip:2").performTouchInput {
            down(center); advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(-90f, 30f)); advanceEventTime(16); up()
        }
        rule.waitForIdle()
        assertEquals(listOf(1L, 2L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        assertEquals(0, st.undoCount)
    }

    @Test fun simpleModesTipsNameItsOwnGestures() {
        val keys = SIMPLE_TIPS.map { it.first }
        assertFalse("no transcript in simple mode", "text" in keys)
        assertTrue("knife" in keys)
        assertFalse("no flick up to delete", "out" in keys || "out" in TIPS.map { it.first })
    }

    @Test fun theBarsDeleteTakesTheClipOut() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // (the bar's Delete: a storyline clip closes up, a layer just goes)
        st.requestRemove(2L, ripple = true)
        rule.waitForIdle()
        assertEquals(listOf(1L, 3L, 4L), SimpleStripModel.storyline(st).map { it.id })
        assertEquals(8f, st.clip(3).start, 1e-4f)
        assertTrue(st.removing.isEmpty())
        st.requestRemove(5L, ripple = true)
        rule.waitForIdle()
        assertFalse(st.clips.any { it.id == 5L })
        assertEquals(2, st.undoCount)
    }

    @Test fun aLayerDraggedUpGoesOverTheOthersOnANewTrack() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // the adjustment clip (V2) held and dragged up past the title's row: a new row opens over them all
        rule.onNodeWithTag("simpleLaneClip:5").performTouchInput {
            down(center); advanceEventTime(800)
            repeat(12) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(0f, -40f)) }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleLane:new").assertExists()
        rule.onNodeWithTag("simpleLaneClip:5").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(1, st.undoCount)
        assertEquals("a new track over V3", 4, st.tracks.videoCount)
        assertEquals(3, st.tracks.engineIndex(st.clip(5).track))
        assertEquals(4f, st.clip(5).start, 1e-3f)
    }

    @Test fun aMovedLayerSnapsToTheEdgesOfTheOtherRows() {
        val st = simple()
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // the adjustment clip (4–9 s) dragged about 3.8 s later: its start (and end) catch clip 2's start (8 s)
        val pps = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode().size.width / 8f
        rule.onNodeWithTag("simpleLaneClip:5").performTouchInput {
            down(center); advanceEventTime(800)
            repeat(10) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(pps * 0.38f, 0f)) }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleStrip:snap").assertExists()
        rule.onNodeWithTag("simpleLaneClip:5").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals("snapped", 8f, st.clip(5).start, 1e-4f)
    }

    @Test fun aTrimmedLayerSnapsToTheEdgesOfTheOtherRows() {
        val st = simple().apply { selected = 5L }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        // its end (9 s) dragged about 3.8 s later: it catches 13 s (clip 3's start)
        val pps = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode().size.width / 8f
        rule.onNodeWithTag("simpleHandle:end").performTouchInput {
            down(center)
            repeat(10) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(pps * 0.38f + if (it == 0) viewConfiguration.touchSlop else 0f, 0f)) }
            up()
        }
        rule.waitForIdle()
        assertEquals("snapped", 13f, st.clip(5).end, 1e-4f)
    }

    @Test fun aTrimDragSurvivesTheClipBeingUpdatedUnderIt() {
        // (as the app does while a drag goes on: a proxy made, a file's length read – the same clip, read anew)
        val st = simple().apply { centerPlayhead = true; playhead = 10f; selected = 2L }
        rule.setContent { KlippTheme { SimpleStrip(st) } }
        rule.waitForIdle()
        val pps = rule.onNodeWithTag("simpleClip:1").fetchSemanticsNode().size.width / 8f
        rule.onNodeWithTag("simpleHandle:start").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(viewConfiguration.touchSlop + 1f, 0f))
            repeat(3) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(pps * 0.2f, 0f)) }
        }
        rule.waitForIdle()
        st.commit(st.clips.map { if (it.id == 2L) it.copy(label = ClipLabel.GREEN) else it })
        rule.waitForIdle()
        rule.onNodeWithTag("simpleHandle:start").performTouchInput {
            repeat(3) { advanceEventTime(16); moveBy(androidx.compose.ui.geometry.Offset(pps * 0.2f, 0f)) }
        }
        rule.waitForIdle()
        assertEquals("the strip didn't scroll: the centred playhead stayed", 10f, st.playhead, 0f)
        rule.onNodeWithTag("simpleHandle:start").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals("one trim (after the update's own step)", 2, st.undoCount)
        assertEquals("the whole drag (1.2 s, caught by the adjustment clip's end at 9 s)", 9f, st.clip(2).srcIn - 2f + 8f, 1e-3f)
    }
}
