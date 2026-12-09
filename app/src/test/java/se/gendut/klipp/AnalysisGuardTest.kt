package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.WindowTrack

/**
 * Background analyses (stabilization, tracking, mask, pin, reframe, speech) finish long after they were started, in
 * jobs that outlive the project: their results land only in the project and on the clip they were made for. Both
 * projects number their clips from 1, so another project's clip 5 – or this project's clip 5 after an Undo – is not
 * the clip the work was done on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AnalysisGuardTest {
    private val fileA = Uri.parse("content://media/a.mp4")
    private val fileB = Uri.parse("content://media/b.mp4")
    private fun clip(uri: Uri?, item: Long = 2, srcIn: Double = 0.0) = ColorClip(5L, "c", 0f, 4f, uri, srcIn, 0, item = item)
    private fun stab() = Stabilization(WindowTrack(0.0, 1.0 / 30, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0)), 0.6f, 0, 1.2f)

    /** Project B's grades, with clip 5 (A had a clip 5 too) graded but not stabilized. */
    private fun projectB() = JSONObject().put("5", ClipGrade(nodes = listOf(GradeNode(1, contrast = 1.2f))).toJson())

    /** A's stabilization, finished after B was opened, is not written onto B's clip 5 – and no step lands in B's Undo. */
    @Test fun aStabilizationFromTheLastProjectDoesNotLand() {
        val gs = GradeState()
        var steps = 0
        gs.history = { _, _, _ -> steps++ }
        val a = clip(fileA)
        val session = gs.session
        gs.load(projectB())
        assertFalse(gs.publish(session, a) { it.copy(stab = stab()) })
        assertNull(gs.of(5L).stab)
        assertEquals(1.2f, gs.of(5L).nodes.first().contrast)
        assertEquals(0, steps)
        // B had no clip 9: no grade appears for it either (it was saved, and inherited by the next clip 9)
        assertFalse(gs.publish(session, a.copy(id = 9L)) { it.copy(stab = stab()) })
        assertFalse(gs.grades.containsKey(9L))
    }

    /** In the same project, the clip it was started on gets it – one undo step – also after a trim meanwhile. */
    @Test fun theSameClipGetsItsResult() {
        val gs = GradeState()
        var steps = 0
        gs.history = { _, _, _ -> steps++ }
        gs.load(projectB())
        val c = clip(fileB)
        val session = gs.session
        // (the clip was trimmed while it ran: a stabilization is in source time, it still fits)
        gs.clipInfo = { id -> if (id == 5L) c.copy(srcIn = 1.0) else null }
        assertTrue(gs.publish(session, c) { it.copy(stab = stab()) })
        assertTrue(gs.of(5L).stab != null)
        assertEquals(1, steps)
    }

    /** Clip 5 now plays another file (deleted, a new import, the same number after Undo): not the clip it was for. */
    @Test fun anotherClipUnderTheSameNumberDoesNotGetIt() {
        val gs = GradeState()
        gs.load(projectB())
        val session = gs.session
        gs.clipInfo = { id -> if (id == 5L) clip(fileB, item = 3) else null }
        assertFalse(gs.publish(session, clip(fileA, item = 2)) { it.copy(stab = stab()) })
        assertNull(gs.of(5L).stab)
        // the clip is gone
        gs.clipInfo = { null }
        assertFalse(gs.publish(session, clip(fileB, item = 3)) { it.copy(stab = stab()) })
        assertNull(gs.of(5L).stab)
    }

    /** The mask tracker's live preview and the window tracker's playhead follow only while the clip is still theirs. */
    @Test fun livePreviewsStopAtTheSwitch() {
        val gs = GradeState()
        val a = clip(fileA)
        val session = gs.session
        assertTrue(gs.stillSame(session, a))
        gs.load(projectB())
        assertFalse(gs.stillSame(session, a))
        assertFalse(gs.publishLive(session, a) { it.copy(nodes = listOf(GradeNode(1, contrast = 0.5f))) })
        assertNull(gs.live)
    }

    /** A corner-pin track made in A does not pin B's title with the same number. */
    @Test fun aPinTrackFromTheLastProjectDoesNotLand() {
        val gs = GradeState()
        var steps = 0
        gs.history = { _, _, _ -> steps++ }
        val pin = CornerPin(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f))
        gs.setPin(7L, pin)
        steps = 0
        val session = gs.session
        gs.load(JSONObject())
        assertFalse(gs.publishPin(session, 7L, clip(fileA), pin))
        assertNull(gs.pins[7L])
        assertEquals(0, steps)
        // in its own project it lands
        gs.setPin(7L, pin)
        steps = 0
        assertTrue(gs.publishPin(gs.session, 7L, clip(fileA), CornerPin(floatArrayOf(0f, 0f, 2f, 0f, 2f, 2f, 0f, 2f))))
        assertEquals(1, steps)
    }

    /** Reframe keyframes are timeline times: the clip must still begin where it did and run its source the same way. */
    @Test fun reframeNeedsTheSameTiming() {
        val was = ClipSnap(5L, 2L, "c", 1.0, 4.0, 0.5, 1.0, null)
        assertTrue(AnalysisGuard.sameTiming(was, was.copy(duration = 3.0)))
        assertFalse(AnalysisGuard.sameTiming(was, null))
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(item = 3L)))
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(start = 2.0)))
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(sourceIn = 0.7)))
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(speed = 2.0)))
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(reverse = true)))
    }

    /**
     * A reversed clip runs its source down from its out point (sourceIn + duration · speed): that point is what keys are
     * placed from. A ripple trim of its In edge keeps start and sourceIn but moves the out point – the face positions
     * would land on other frames – while a trim of its Out edge moves sourceIn and keeps the out point (harmless, as a
     * forward clip's end trim is).
     */
    @Test fun aReversedClipsMappingIsCheckedFromItsOutPoint() {
        val was = ClipSnap(5L, 2L, "c", 1.0, 4.0, 0.5, 2.0, null, reverse = true)
        // In edge rippled 1 s shorter: the out point moved from 8.5 to 6.5
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(duration = 3.0)))
        // Out edge trimmed 1 s shorter: sourceIn moves up 2 s, the out point stays at 8.5
        assertTrue(AnalysisGuard.sameTiming(was, was.copy(duration = 3.0, sourceIn = 2.5)))
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(start = 1.5, duration = 3.5)))
        // forward: an end trim still keeps the keys
        val fwd = was.copy(reverse = false)
        assertTrue(AnalysisGuard.sameTiming(fwd, fwd.copy(duration = 2.0)))
    }

    /** A clip made a freeze frame (or released from one) meanwhile shows other pictures than the faces were found in. */
    @Test fun aChangedFreezeFrameIsNotReframed() {
        val was = ClipSnap(5L, 2L, "c", 1.0, 4.0, 0.5, 1.0, null)
        assertFalse(AnalysisGuard.sameTiming(was, was.copy(hold = 1.2)))
        assertFalse(AnalysisGuard.sameTiming(was.copy(hold = 1.2), was))
        assertTrue(AnalysisGuard.sameTiming(was.copy(hold = 1.2), was.copy(hold = 1.2)))
    }

    /** A relink keeps the media item's number: the reframe found on the old file does not land on the new one. */
    @Test fun aReframeFromBeforeARelinkDoesNotLand() {
        val was = ClipSnap(5L, 2L, "c", 1.0, 4.0, 0.5, 1.0, null)
        assertTrue(AnalysisGuard.sameReframeTarget(was, fileA, was, fileA))
        assertFalse(AnalysisGuard.sameReframeTarget(was, fileA, was, fileB))
        assertFalse(AnalysisGuard.sameReframeTarget(was, fileA, was, null))
        assertFalse(AnalysisGuard.sameReframeTarget(was, fileA, was.copy(start = 2.0), fileA))
    }

    /**
     * A MotionCam quick develop is replaced by its full develop on its own when that is done – the same clip, length and
     * timing – and a develop at other RAW settings likewise: a reframe analysed meanwhile still lands. A relink by the
     * person to another file, or a placeholder (one still picture) replaced by its develop, still turns it away.
     */
    @Test fun aDevelopSwapKeepsTheReframeButARelinkDoesNot() {
        val dir = "file:///data/user/0/se.gendut.klipp/files/mcraw/"
        val draft = Uri.parse(dir + "clip_ei800_draft_0123456789abcdef.mp4")
        val full = Uri.parse(dir + "clip_ei800_fedcba9876543210.mp4")
        val other = Uri.parse(dir + "clip_ei1600_00112233aabbccdd.mp4")
        val card = Uri.parse(dir + "clip_placeholder_q1.mp4")
        val was = ClipSnap(5L, 2L, "c", 1.0, 4.0, 0.5, 1.0, null)
        val lines = SameFrames()
        // the analysis starts on the quick develop; the full one takes its place before it is done
        val file = lines.identity(draft)
        lines.replaced(draft, full)
        assertTrue(AnalysisGuard.sameReframeTarget(was, file, was, lines.identity(full)))
        // one started after the swap matches too
        assertTrue(AnalysisGuard.sameReframeTarget(was, lines.identity(full), was, lines.identity(full)))
        // a develop at other RAW settings: still the same frames
        lines.replaced(full, other)
        assertTrue(AnalysisGuard.sameReframeTarget(was, file, was, lines.identity(other)))
        // the person relinks the clip to another file: turned away
        assertFalse(AnalysisGuard.sameReframeTarget(was, file, was, fileB))
        // a placeholder's develop is not the card the faces were looked for in
        val fresh = SameFrames()
        val onCard = fresh.identity(card)
        fresh.replaced(card, draft)
        assertFalse(AnalysisGuard.sameReframeTarget(was, onCard, was, fresh.identity(draft)))
        // a new project load forgets the lines
        lines.clear()
        assertFalse(AnalysisGuard.sameReframeTarget(was, file, was, lines.identity(full)))
    }

    /** Speech: a transcript or captions made for one project load are not stored in the next (or after a failed open). */
    @Test fun speechResultsNeedTheSameProjectLoad() {
        assertTrue(AnalysisGuard.sameLoad(null, 4L))
        assertTrue(AnalysisGuard.sameLoad(4L, 4L))
        assertFalse(AnalysisGuard.sameLoad(3L, 4L))
        assertTrue(AnalysisGuard.sameFile(fileA, fileA))
        assertFalse(AnalysisGuard.sameFile(fileA, fileB))
        assertFalse(AnalysisGuard.sameFile(fileA, null))
    }

    // ------------------------------------------------------------------ the final integration review (F08 × analyses)

    /**
     * A file replaced at the same address while it was analysed (same size and time, other bytes – found by its hash,
     * a new generation): the stabilization made of the old content doesn't land on the clip.
     */
    @Test fun aStabilizationOfAReplacedFileDoesNotLand() {
        val gs = GradeState()
        gs.load(projectB())
        val session = gs.session
        val was = ColorClip(5L, "c", 0f, 4f, fileA, 0.0, 0, item = 2, gen = 1)
        gs.clipInfo = { id -> if (id == 5L) was.copy(gen = 2) else null }
        assertFalse(gs.publish(session, was) { it.copy(stab = stab()) })
        assertNull(gs.of(5L).stab)
        // the same content: it lands
        gs.clipInfo = { id -> if (id == 5L) was else null }
        assertTrue(gs.publish(session, was) { it.copy(stab = stab()) })
    }

    /** Reframe and follow-person compare the file with its generation: the replaced file's keys don't land. */
    @Test fun aReframeOfAReplacedFileDoesNotLand() {
        val was = ClipSnap(5L, 2L, "c", 1.0, 4.0, 0.5, 1.0, null)
        assertTrue(AnalysisGuard.sameReframeTarget(was, AnalysisGuard.stamped(fileA, 1), was, AnalysisGuard.stamped(fileA, 1)))
        assertFalse(AnalysisGuard.sameReframeTarget(was, AnalysisGuard.stamped(fileA, 1), was, AnalysisGuard.stamped(fileA, 2)))
    }

    /** Speech: words heard in the old content aren't stored for the new (the generation asked for vs now). */
    @Test fun wordsOfAReplacedFileAreNotStored() {
        assertTrue(AnalysisGuard.sameContent(1, 1))
        assertFalse(AnalysisGuard.sameContent(1, 2))
        assertTrue("not known: the file and load checks decide", AnalysisGuard.sameContent(null, 2))
    }

    /**
     * Area 2: a clip's file replaced by other content – its analyses go (the stabilization's and blur's paths and flow,
     * the windows' tracking, a title's corner-pin track of it) and the person's settings stay (strength, mode, zoom,
     * shutter, the windows, the pin's corners); an Undo or Redo of an earlier step never hands the analyses back; the
     * kept settings survive a save and reopen.
     */
    @Test fun aReplacedFileKeepsTheSettingsAndUndoNeverBringsTheAnalysisBack() {
        val steps = ArrayList<Pair<() -> Unit, () -> Unit>>()
        val gs = GradeState()
        gs.history = { _, undo, redo -> steps += undo to redo }
        val path = WindowTrack(0.0, 1.0 / 30, floatArrayOf(0f, 0.01f), floatArrayOf(0f, 0f), floatArrayOf(1f, 1f), floatArrayOf(1f, 1f))
        val track = WindowTrack(0.0, 1.0 / 30, floatArrayOf(0f, 0.02f), floatArrayOf(0f, 0f), floatArrayOf(1f, 1f), floatArrayOf(1f, 1f))
        val node = GradeNode(1, contrast = 1.2f).let { it.copy(win = it.win.copy(track = track)) }
        val g = ClipGrade(nodes = listOf(node), stab = Stabilization(path, 0.8f, 1, 1.1f), mblur = se.gendut.klipp.engine.MotionBlur(path, 270f, "flow1"))
        gs.set(5L, g)                                        // step 1: analyses made
        gs.set(5L, gs.of(5L).copy(nodes = listOf(node.copy(contrast = 1.4f))))   // step 2: a later grade change
        val pin = se.gendut.klipp.engine.CornerPin(FloatArray(8) { it * 0.1f }, se.gendut.klipp.engine.PinTrack(5L, 0.0, FloatArray(8), emptyList()))
        gs.setPin(9L, pin)
        gs.sourceReplaced(listOf(5L))
        fun check(where: String) {
            val now = gs.of(5L)
            val st = now.stab
            assertTrue("$where: the stabilization's settings stay", st != null && st.strength == 0.8f && st.mode == 1 && st.maxZoom == 1.1f)
            assertTrue("$where: its path goes", st!!.needsAnalysis)
            val mb = now.mblur
            assertTrue("$where: the shutter stays, the path and flow go", mb != null && mb.shutter == 270f && mb.needsAnalysis)
            assertTrue("$where: the window stays, its tracking goes", now.nodes.single().win.track == null)
        }
        check("after the change")
        assertNull("the pin's track goes", gs.pins[9L]?.track)
        assertTrue("its corners stay", gs.pins[9L]!!.quad.contentEquals(pin.quad))
        // undo both steps and redo them: never the old analyses
        steps.reversed().forEach { it.first() }
        assertNull(gs.of(5L).stab)
        steps.forEach { it.second() }
        check("after undo and redo")
        // the kept settings survive a save and reopen
        val back = GradeState().apply { load(gs.toJson()) }.of(5L)
        assertTrue(back.stab?.needsAnalysis == true && back.stab?.strength == 0.8f)
        assertTrue(back.mblur?.needsAnalysis == true && back.mblur?.shutter == 270f)
    }
}
