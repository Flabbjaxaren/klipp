package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The magnetic timeline: where every clip ends up after each edit, and what the editor refuses. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75DockMagneticTest {
    @get:Rule val rule = createComposeRule()

    private fun v(id: Long, start: Float, len: Float, level: Int = 0, link: Long? = null, group: Long? = null) =
        MClip(id, true, level, start, len, link, group = group)
    private fun a(id: Long, start: Float, len: Float, level: Int = 0, link: Long? = null) = MClip(id, false, level, start, len, link)

    /** Three storyline clips with sound (0–10, 10–15, 15–25) and clip 10 connected over the second one (12–14). */
    private val base = listOf(
        v(1, 0f, 10f, link = 1), a(101, 0f, 10f, link = 1),
        v(2, 10f, 5f, link = 2), a(102, 10f, 5f, link = 2),
        v(3, 15f, 10f, link = 3), a(103, 15f, 10f, link = 3),
        v(10, 12f, 2f, level = 1),
    )

    private fun film(vararg captions: MCaption, side: MagSide = MagSide(), maxVideo: Int = MAX_VIDEO_TRACKS, extra: List<MClip> = emptyList(), transitions: List<Pair<Long, Long>> = emptyList()) =
        MagTimeline(base + extra, transitions, side, videoLanes = 2, audioLanes = 2, maxVideo = maxVideo, captions = captions.toList())

    /** Two clips with a gap (4–7) between them, and clip 10 hanging on the gap. */
    private fun gapped() = MagTimeline(listOf(v(1, 0f, 4f), v(2, 7f, 4f), v(10, 5f, 1f, level = 1)))

    /** Clip [id] lies at [start] for [len] s on [level]. */
    private fun MPlan?.at(id: Long, start: Float, len: Float? = null, level: Int? = null, head: Float? = null) {
        val c = this?.clip(id)
        assertNotNull("clip $id is there", c)
        assertEquals("start of $id", start, c!!.start, 2e-3f)
        if (len != null) assertEquals("length of $id", len, c.len, 2e-3f)
        if (level != null) assertEquals("level of $id", level, c.level)
        if (head != null) assertEquals("cut off $id's start", head, c.head, 2e-3f)
    }

    // ------------------------------------------------------------------ the model: what is there

    @Test fun theStorylineAndWhatHangsOnIt() {
        val m = film()
        assertEquals(setOf(1L, 2L, 3L, 101L, 102L, 103L), m.primary)
        assertEquals(listOf(MConnection(10, 12f, 2)), m.connections())
        assertEquals(mapOf<Long, Long?>(10L to 2L), m.hangers())
        assertEquals(listOf(2L, 2L, null, null), listOf(2L, 102L, 10L, 999L).map { m.leadOf(it) })
        assertEquals(25f, m.storyEnd, 0f)
        assertEquals(listOf(1L, 2L, null), listOf(3f, 10f, 25f).map { m.storylineClipAt(it) })
        assertTrue(m.gaps().isEmpty())
        // let go of on purpose, it hangs on nothing; a moved point is where it hangs
        assertTrue(film(side = MagSide(disconnected = setOf(10L))).connections().isEmpty())
        assertEquals(listOf(MConnection(10, 13.5f, 2)), film(side = MagSide(points = mapOf(10L to 1.5f))).connections())
        val g = gapped()
        assertEquals(listOf(MGap(4f, 7f)), g.gaps())
        assertEquals(MGap(4f, 7f), g.gapAt(5f))
        assertNull(g.gapAt(3.9f)); assertNull(g.gapAt(7f)); assertNull(g.storylineClipAt(5f))
        assertEquals(mapOf<Long, Long?>(10L to null), g.hangers())
        assertEquals("nothing there", 0f, MagTimeline(emptyList()).storyEnd, 0f)
    }

    @Test fun aFreeTrackIsFoundPastTakenAndLockedOnes() {
        val m = film()
        assertEquals(1, m.connectLevel(true, 0f, 1f))
        assertEquals(2, m.connectLevel(true, 12f, 1f))
        assertEquals("up to its edge is free", 1, m.connectLevel(true, 14f, 1f))
        assertEquals(2, m.connectLevel(true, 0f, 1f) { it == 1 })
        assertEquals(1, m.connectLevel(false, 0f, 5f))
        assertNull(film(maxVideo = 2).connectLevel(true, 12f, 1f))
    }

    // ------------------------------------------------------------------ the model: delete

    @Test fun deletingClosesUpAndTakesWhatHangs() {
        val p = film().delete(setOf(2L))!!
        assertEquals(setOf(2L, 102L, 10L), p.removed)
        p.at(3, 10f); p.at(103, 10f); p.at(1, 0f)
        val kept = film().delete(setOf(2L), keep = true)!!
        assertEquals(setOf(2L, 102L), kept.removed)
        kept.at(10, 12f, level = 1)
        val sound = film().delete(setOf(102L))!!
        assertEquals(setOf(102L), sound.removed)
        sound.at(2, 10f); sound.at(3, 15f)
        assertEquals(setOf(10L), film().delete(setOf(10L))!!.removed)
        assertNull(film().delete(setOf(999L)))
        val gap = gapped().delete(emptySet(), listOf(4f))!!
        gap.at(2, 4f)
        assertEquals(setOf(10L), gap.removed)
    }

    @Test fun aGapInItsPlaceMovesNothing() {
        val p = film().replaceWithGap(setOf(2L))!!
        assertEquals(setOf(2L, 102L), p.removed)
        p.at(10, 12f); p.at(3, 15f)
        assertEquals(setOf(101L), film().replaceWithGap(setOf(101L))!!.removed)
        assertEquals(setOf(10L), film().replaceWithGap(setOf(10L))!!.removed)
        assertNull(film().replaceWithGap(setOf(999L)))
    }

    // ------------------------------------------------------------------ the model: move

    @Test fun aStorylineClipMovesToTheNearestEditPoint() {
        val p = film().move(3, 0.5f, 0)!!
        p.at(3, 0f); p.at(1, 10f); p.at(2, 20f); p.at(10, 22f); p.at(103, 0f)
        assertNull("dropped where it was", film().move(2, 11f, 0))
        val bySound = film().move(101, 16f, 0)!!
        bySound.at(2, 0f); bySound.at(3, 5f); bySound.at(1, 15f)
        val kept = film().move(2, 0f, 0, keep = true)!!
        kept.at(2, 0f); kept.at(10, 12f)
        assertNull(film().move(999, 0f, 0))
    }

    @Test fun offTheStorylineAClipIsConnectedAndTheRestClosesUp() {
        val p = film().move(2, 12f, 1)!!
        p.at(2, 12f, level = 1); p.at(102, 12f, level = 1); p.at(3, 10f)
        p.at(10, 14f, level = 2)
        val kept = film().move(2, 12f, 1, keep = true)!!
        kept.at(10, 12f, level = 1); kept.at(2, 12f, level = 2)
        // linked selection off: the sound alone, past the one that lies there
        val alone = film().move(102, 20f, 0, alone = true)!!
        alone.at(102, 20f, level = 1); alone.at(2, 10f)
    }

    @Test fun aConnectedClipIsMovedOrPutIntoTheStoryline() {
        val into = film().move(10, 0.2f, 0)!!
        into.at(10, 0f, level = 0); into.at(1, 2f); into.at(3, 17f)
        film().move(10, 3f, 1)!!.at(10, 3f, level = 1)
        film().move(10, 3f, 2)!!.at(10, 3f, level = 2)
        film().move(10, -4f, 1)!!.at(10, 0f)
        // a group, or two joined by a transition, is a storyline of its own
        val grouped = MagTimeline(base.filter { it.id != 10L } + v(10, 12f, 2f, 1, group = 5) + v(11, 16f, 1f, 1, group = 5))
        assertEquals(mapOf<Long, Long?>(10L to 2L, 11L to 2L), grouped.hangers())
        grouped.move(10, 3f, 1)!!.at(11, 7f)
        val joined = film(extra = listOf(v(11, 14f, 1f, level = 1)), transitions = listOf(10L to 11L))
        joined.move(11, 5f, 1)!!.at(10, 3f)
    }

    @Test fun severalClipsMoveAsABlock() {
        val p = film().moveBlock(setOf(1L), 20f)!!
        p.at(2, 0f); p.at(3, 5f); p.at(1, 15f); p.at(10, 2f)
        val withTitle = film().moveBlock(setOf(2L, 10L), -10f)!!
        withTitle.at(2, 0f); withTitle.at(10, 2f); withTitle.at(1, 5f)
        film().moveBlock(setOf(10L), 5f)!!.at(10, 17f)
        film().moveBlock(setOf(2L), -10f, keep = true)!!.at(10, 12f)
        assertNull(film().moveBlock(setOf(999L), 5f))
    }

    @Test fun positionModeOverwritesAndLeavesAGap() {
        val p = film().positionMove(3, 2f)!!
        p.at(1, 0f, len = 2f); p.at(3, 2f, len = 10f); p.at(2, 12f, len = 3f, head = 2f); p.at(102, 12f, len = 3f); p.at(10, 12f)
        // into the middle of a longer clip: it is cut in two
        val cut = film().positionMove(2, 17f)!!
        cut.at(2, 17f); cut.at(3, 15f, len = 2f); cut.at(10, 19f)
        assertEquals(setOf(3L to 22f, 103L to 22f), cut.pieces.map { it.from to it.at }.toSet())
        for (x in cut.pieces) cut.at(x.id, 22f, len = 3f)
        val past = film().positionMove(1, 30f)!!
        past.at(1, 30f); past.at(2, 10f)
        assertNull(film().positionMove(2, 10f))
        film().positionMove(10, 3f)!!.at(10, 3f)
        assertNull(film().positionMove(999, 3f))
    }

    // ------------------------------------------------------------------ the model: trim

    @Test fun aTrimRipplesAndConnectedClipsKeepTheirFrame() {
        val head = film().trim(2, true, 1f)!!
        head.at(2, 10f, len = 4f, head = 1f); head.at(3, 14f); head.at(10, 11f)
        film().trim(2, true, 3f)!!.at(10, 10f)
        val longer = film().trim(2, false, 2f)!!
        longer.at(3, 17f); longer.at(102, 10f, len = 7f); longer.at(10, 12f)
        film().trim(1, false, -1f)!!.at(10, 11f)
        film().trim(1, false, -1f, keep = true)!!.at(10, 12f)
        assertNull(film().trim(2, true, 0f))
        assertNull(film().trim(999, true, 1f))
        // a caption that began in what was cut away is told apart
        val caps = film(MCaption(70, 10.5f, 11f), MCaption(71, 13f, 14f))
        assertEquals(setOf(70L), caps.trim(2, true, 1f)!!.captionsCut)
        assertEquals(setOf(71L), caps.trim(2, false, -3f)!!.captionsCut)
        assertTrue(caps.trim(2, false, 1f)!!.captionsCut.isEmpty())
    }

    @Test fun aSoundOrAConnectedClipIsTrimmedAlone() {
        val s = film().trim(102, true, 1f)!!
        s.at(102, 11f, len = 4f, head = 1f); s.at(2, 10f, len = 5f); s.at(3, 15f)
        assertNull("the next sound is in the way", film().trim(102, false, 3f))
        film().trim(10, true, -1f)!!.at(10, 11f, len = 3f, head = -1f)
        film().trim(10, false, 5f)!!.at(10, 12f, len = 7f)
        film(extra = listOf(v(11, 15f, 1f, level = 1))).trim(10, false, 5f)!!.at(10, 12f, len = 3f)
        assertNull(film(extra = listOf(v(11, 11f, 1f, level = 1))).trim(10, true, -5f))
    }

    @Test fun aPositionTrimMovesNothingElse() {
        val head = film().positionTrim(2, true, 1f)!!
        head.at(2, 11f, len = 4f, head = 1f); head.at(3, 15f); head.at(10, 12f)
        val back = film().positionTrim(2, true, -3f)!!
        back.at(1, 0f, len = 7f); back.at(2, 7f, len = 8f, head = -3f); back.at(10, 12f)
        val tail = film().positionTrim(2, false, -2f)!!
        tail.at(2, 10f, len = 3f); tail.at(3, 15f)
        film().positionTrim(2, false, 4f)!!.at(3, 19f, len = 6f, head = 4f)
        val over = film().positionTrim(2, false, 12f)!!
        over.at(2, 10f, len = 17f)
        assertEquals(setOf(3L, 103L), over.removed)
        assertEquals(setOf(1L, 101L), film().positionTrim(2, true, -10f)!!.removed)
        assertNull("nothing before the film's start", film().positionTrim(1, true, -1f))
        assertNull(film().positionTrim(1, true, 0f))
        film().positionTrim(10, false, 1f)!!.at(10, 12f, len = 3f)
    }

    @Test fun aGapIsTrimmedLikeAClip() {
        val longer = gapped().trimGap(4f, 2f)!!
        longer.at(2, 9f); longer.at(10, 5f)
        gapped().trimGap(4f, -2f)!!.at(2, 5f)
        gapped().trimGap(4f, -9f)!!.at(2, 4f)
        assertNull(gapped().trimGap(4f, 0f)); assertNull(gapped().trimGap(3f, 1f))
        gapped().positionTrimGap(4f, false, 1f)!!.at(2, 8f, len = 3f, head = 1f)
        gapped().positionTrimGap(4f, true, 1f)!!.at(1, 0f, len = 3f)
        assertNull("shorter leaves a gap: no change", gapped().positionTrimGap(4f, true, -1f))
        assertNull(gapped().positionTrimGap(9f, true, 1f))
    }

    // ------------------------------------------------------------------ the model: insert, replace, lift, overwrite

    @Test fun insertingCutsWhatLiesThere() {
        val p = film().insert(listOf(3L), 5f)!!
        p.at(1, 0f, len = 5f); p.at(3, 5f); p.at(2, 20f); p.at(10, 22f)
        assertEquals(setOf(1L, 101L), p.pieces.map { it.from }.toSet())
        for (x in p.pieces) p.at(x.id, 15f, len = 5f)
        val between = film().insert(listOf(3L), 10f)!!
        assertTrue(between.pieces.isEmpty())
        between.at(3, 10f); between.at(2, 20f)
        film().insert(listOf(1L), 100f)!!.at(1, 15f)
        assertNull(film().insert(listOf(999L), 5f))
    }

    @Test fun openingRoomMovesOnlyWhatHangsWhenTheEngineDoesTheRest() {
        val p = film().openAt(5f, 2f)!!
        p.at(2, 12f); p.at(10, 14f)
        val own = p.connectedOnly(film().primary)
        assertEquals(listOf(10L), own.clips.map { it.id })
        assertTrue(own.removed.isEmpty() && own.pieces.isEmpty())
        assertNull(film().openAt(5f, 0f))
    }

    @Test fun replacingAndAppending() {
        val p = film().replace(2, 3)!!
        p.at(3, 10f); p.at(10, 12f)
        assertEquals(setOf(2L, 102L), p.removed)
        assertNull(film().replace(2, 2)); assertNull(film().replace(9, 3)); assertNull(film().replace(2, 9))
        val end = film().append(listOf(1L))!!
        end.at(2, 0f); end.at(1, 15f); end.at(10, 2f)
        assertNull(film().append(listOf(999L)))
        // after what hangs past the storyline's end, not under it
        MagTimeline(listOf(v(1, 0f, 4f), v(10, 5f, 1f, level = 1), v(2, 20f, 2f))).append(listOf(2L))!!.at(2, 6f)
    }

    @Test fun liftingAndPuttingDownKeepTheTimes() {
        val up = film().liftFromStoryline(2)!!
        up.at(10, 12f, level = 1); up.at(2, 10f, level = 2); up.at(102, 10f, level = 1); up.at(3, 15f)
        assertTrue(up.removed.isEmpty())
        assertEquals(0, up.stuck)
        assertEquals("no track left for it", 1, film(maxVideo = 2).liftFromStoryline(2)!!.stuck)
        assertNull(film().liftFromStoryline(10))
        val down = film().overwriteToPrimary(10)!!
        down.at(10, 12f, level = 0); down.at(2, 10f, len = 2f); down.at(3, 15f)
        // the covered picture goes, its sound stays: one piece of picture, two of sound
        val pieces = down.pieces.mapNotNull { down.clip(it.id) }
        assertEquals(listOf(14f), pieces.filter { it.video }.map { it.start })
        assertEquals(listOf(12f, 14f), pieces.filter { !it.video }.map { it.start }.sorted())
        assertNull(film().overwriteToPrimary(1)); assertNull(film().overwriteToPrimary(101)); assertNull(film().overwriteToPrimary(999))
    }

    @Test fun thePlanBecomesEngineStepsInOrder() {
        val m = film()
        val steps = magSteps(m.trim(2, true, 1f)!!, m.clips.associateBy { it.id })
        assertEquals(setOf(MagTrim(2, true, 1f), MagTrim(102, true, 1f)), steps.shrink.toSet())
        assertEquals(setOf(2L, 102L, 3L, 103L, 10L), steps.moves.map { it.id }.toSet())
        assertTrue(steps.extend.isEmpty())
        val longer = magSteps(m.positionTrim(2, true, -3f)!!, m.clips.associateBy { it.id })
        assertEquals(setOf(2L, 102L), longer.extend.map { it.id }.toSet())
        assertEquals("the clip before gives way first", setOf(1L, 101L), longer.shrink.map { it.id }.toSet())
    }

    @Test fun whatIsKeptWithTheProjectSurvivesAFile() {
        val s = MagSide(setOf(4L, 2L), mapOf(7L to 1.5f))
        assertEquals(s, MagSide.fromJson(JSONObject(s.toJson().toString())))
        assertEquals(MagSide(), MagSide.fromJson(null))
        assertEquals(MagSide(), MagSide.fromJson(JSONObject()))
        assertEquals(MagSide(setOf(3L)), MagSide.fromJson(JSONObject("""{"disconnected":["x",3],"points":{"y":2}}""")))
        assertEquals(MagSide(setOf(2L)), s.keepOnly(setOf(2L, 9L)))
    }

    @Test fun aCarriedTransitionFindsItsNewNeighbour() {
        fun t(from: Long, to: Long) = CarriedTransition(from, to, "push", false, 1f, -0.5f, false)
        val after = listOf(TrackSpan(1, 1, 0.0, 4.0), TrackSpan(2, 1, 4.0, 6.0), TrackSpan(3, 1, 6.0, 9.0), TrackSpan(4, 2, 4.0, 6.0))
        assertEquals(listOf(1L to 2L), carryTargets(listOf(t(9, 2)), setOf(2L), after, 0.02).map { it.first to it.second })
        assertEquals(listOf(2L to 3L), carryTargets(listOf(t(2, 9)), setOf(2L), after, 0.02).map { it.first to it.second })
        assertTrue("both moved, or neither", carryTargets(listOf(t(1, 2), t(3, 9)), setOf(1L, 2L), after, 0.02).isEmpty())
        assertTrue("no one meets it there", carryTargets(listOf(t(9, 4), t(4, 9), t(9, 8), t(8, 9)), setOf(4L, 8L), after, 0.02).isEmpty())
    }

    // ------------------------------------------------------------------ the editor

    private val notices = ArrayList<String>()

    private fun c(id: Long, kind: ClipKind, track: Int, start: Float, len: Float, link: Long? = null) =
        Clip(id, "c$id", kind, track, start, len, 5f, 100f, 0, item = 1, link = link)

    private fun state() = EditorState(listOf(
        c(1, ClipKind.VIDEO, 2, 0f, 10f, 1), c(2, ClipKind.VIDEO, 2, 10f, 5f, 2), c(3, ClipKind.VIDEO, 2, 15f, 10f, 3),
        c(101, ClipKind.AUDIO, 3, 0f, 10f, 1), c(102, ClipKind.AUDIO, 3, 10f, 5f, 2), c(103, ClipKind.AUDIO, 3, 15f, 10f, 3),
        c(10, ClipKind.TITLE, 1, 12f, 2f),
    )).apply { magnetic = true; onNotice = { notices += it } }

    private fun EditorState.clip(id: Long) = clips.first { it.id == id }

    @Test fun anEditIsOneStepAndTheCaptionsFollow() {
        val st = state()
        st.captions = listOf(UiCaption(70, 16f, 17f, "Hej"))
        assertTrue(st.magTrim(2, true, 1f))
        assertEquals(6f, st.clip(2).srcIn, 1e-3f)
        assertEquals(14f, st.clip(3).start, 1e-3f)
        assertEquals(15f, st.captions.single().start, 2e-3f)
        assertTrue(st.undo())
        assertEquals(15f, st.clip(3).start, 0f)
        assertEquals(5f, st.clip(2).length, 0f)
        assertFalse("one step", st.undo())
        assertFalse(st.magTrim(999, true, 1f))
        assertTrue(notices.isEmpty())
    }

    @Test fun aLockedTrackStopsTheWholeEdit() {
        val st = state()
        st.setTrackFlag(1, "locked", true)
        val before = st.clips
        assertFalse("the title over it would have to go", st.magDelete(setOf(2L), ripple = true))
        assertFalse(st.magMove(st.clip(10), 3f, 1, false))
        assertFalse(st.magMove(st.clip(2), 3f, 1, false))
        assertFalse(st.magTrim(10, false, 1f))
        assertEquals(before, st.clips)
        assertEquals(List(4) { Str.t(R.string.model_track_locked) }, notices)
        assertTrue("nothing on the locked track is touched", st.magTrim(3, false, 2f))
        assertEquals(12f, st.clip(3).length, 1e-3f)
    }

    @Test fun positionModeAndMagneticMoveOnTheSameTimeline() {
        val st = state()
        assertTrue(st.magMove(st.clip(3), 0f, 2, position = false))
        assertEquals(listOf(3L, 1L, 2L), st.clips.filter { it.track == 2 }.sortedBy { it.start }.map { it.id })
        st.undo()
        assertTrue(st.magMove(st.clip(3), 2f, 2, position = true))
        assertEquals(2f, st.clip(1).length, 1e-3f)
        assertEquals(12f, st.clip(2).start, 1e-3f)
        st.undo()
        st.positionMode = true
        assertTrue(st.magTrim(2, false, -2f))
        assertEquals(listOf(MGap(13f, 15f)), st.mag().gaps())
        assertTrue(st.magTrimGap(13f, 1f))
        assertEquals(16f, st.clip(3).start, 1e-3f)
        assertFalse(st.magTrimGap(13f, -1f))
        st.positionMode = false
        assertTrue(st.magTrimGap(13f, -3f))
        assertEquals(13f, st.clip(3).start, 1e-3f)
    }

    @Test fun liftedAndPutBackDown() {
        val st = state()
        assertTrue(st.liftFromStoryline(2))
        assertEquals("over the title's track", 0, st.clip(2).track)
        assertEquals(4, st.clip(102).track)
        assertEquals(listOf(MGap(10f, 15f)), st.mag().gaps())
        assertTrue(st.isConnected(2)); assertTrue(st.isConnected(102))
        assertFalse(st.liftFromStoryline(2))
        assertTrue(st.overwriteToPrimary(2))
        assertEquals(2, st.clip(2).track)
        assertTrue(st.mag().gaps().isEmpty())
        assertFalse(st.isConnected(2)); assertFalse(st.isConnected(999))
        assertTrue(st.isConnected(10))
        st.magnetic = false
        assertFalse("tracks have no connected clips", st.isConnected(10))
    }

    @Test fun aDisconnectedClipStaysWhenItsClipGoes() {
        val st = state()
        st.setDisconnected(listOf(10L), true)
        assertTrue(st.mag().connections().isEmpty())
        st.setDisconnected(listOf(10L), true)
        assertTrue(st.undo())
        assertEquals("choosing it again was no step", 1, st.mag().connections().size)
        st.redo()
        assertTrue(st.magDelete(setOf(2L), ripple = true))
        assertEquals(12f, st.clip(10).start, 0f)
        st.setDisconnected(listOf(10L), false)
        assertEquals(3L, st.mag().connections().single().parent)
    }

    @Test fun theConnectionPointDecidesWhichClipItFollows() {
        val st = state()
        st.commit(st.clips.map { if (it.id == 10L) it.copy(start = 9f, length = 3f) else it })
        assertEquals(1L, st.mag().connections().single().parent)
        st.setConnectionPoint(10, 11f)
        assertEquals(mapOf(10L to 2f), st.magSide.points)
        assertEquals(2L, st.mag().connections().single().parent)
        st.setConnectionPoint(10, 30f)
        assertTrue("outside the clip: its first frame again", st.magSide.points.isEmpty())
        st.setConnectionPoint(999, 1f)
        assertTrue(st.magSide.points.isEmpty())
    }

    @Test fun onlyChosenTransitionsGoWithADragOrAllInSimpleMode() {
        val st = state()
        st.transitions = listOf(
            UiTransition(20, 2, 9.5f, 10.5f, effect = "push", from = 1L, to = 2L),
            UiTransition(21, 3, 14.5f, 15.5f, from = 102L, to = 103L),
            UiTransition(22, 2, 0f, 1f, anchor = -1, to = 1L),
        )
        assertTrue(st.carried(setOf(2L)).isEmpty())
        val all = st.carried(setOf(2L, 102L), all = true)
        assertEquals(listOf("push" to false, "cross_dissolve" to true), all.map { it.effect to it.audio })
        assertEquals(-0.5f, all[0].offset, 1e-3f)
        assertEquals(1f, all[0].duration, 1e-3f)
        assertTrue("a fade belongs to no pair, the others to other clips", st.carried(setOf(3L), all = true).isEmpty())
    }

    // ------------------------------------------------------------------ the dock's Magnetic row

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun ui(f: () -> Unit) { rule.runOnUiThread(f); rule.waitForIdle() }

    @Test fun theDockLiftsConnectsAndLeavesGaps() {
        val st = state()
        rule.setContent { KlippTheme { Box { Dock(st, { 0f }, emptyList()) } } }
        ui { st.selected = 2L }
        tap("ctx:more"); tap("ctx:magnetic")
        assertTrue(has("mag:lift")); assertTrue(has("mag:gap")); assertFalse(has("mag:primary")); assertFalse(has("mag:point"))
        tap("mag:lift")
        assertTrue(st.isConnected(2))
        // (the row stays open: it now shows a connected clip's commands, and the storyline's again after undo)
        assertTrue(has("mag:primary")); assertFalse(has("mag:lift"))
        ui { st.undo() }
        assertTrue("clip 10 hangs on it", has("mag:disconnectAll"))
        tap("mag:gap")
        assertEquals(listOf(MGap(10f, 15f)), st.mag().gaps())
        // a connected clip: down into the storyline, let go of, or hung somewhere else
        ui { st.clearSelection(); st.selected = 10L; st.playhead = 13f }
        tap("ctx:magnetic")
        assertFalse(has("mag:lift")); assertTrue(has("mag:primary"))
        tap("mag:point")
        assertEquals(1f, st.magSide.points.getValue(10L), 1e-3f)
        tap("mag:disconnect")
        assertEquals(setOf(10L), st.magSide.disconnected)
        assertFalse("disconnected, it has no connection point", has("mag:point"))
        tap("mag:primary")
        assertEquals(2, st.clip(10).track)
    }
}
