package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Clip edits asked for in quick succession: the second is called while the first still holds the edit lock (its engine
 * call is on the engine's thread), so whatever it reads at the call is the timeline from before the first. Each must
 * work from the timeline as it is when its turn comes. Also: a group moved by n and a half frames keeps its captions on
 * the frame its clips landed on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class ProjectControllerQueuedEditsTest {
    @get:Rule val film = ProjectCoverageFixture()

    private val V1 = ProjectCoverageFilm.V1
    private val A1 = ProjectCoverageFilm.A1

    @Test fun twoQuickRazorCutsGiveEachPieceOnlyItsOwnClip() {
        film.openFilm()
        val origins = HashMap<Long, MutableSet<Long>>()
        film.controller.onSplit = { old, pieces -> for (p in pieces) origins.getOrPut(p) { HashSet() } += old }
        // (both called before either has run: the second waited for the lock with the first's "before" missing)
        film.run { razorTracks(1f, listOf(V1, A1)); razorTracks(3f, listOf(V1, A1)) }
        val v1 = film.seq.video[0].clips
        val a1 = film.seq.audio[0].clips
        val beachTail = v1.single { it.start == 1.0 }.id
        val forestTail = v1.single { it.start == 3.0 }.id
        val beachSound = a1.single { it.start == 1.0 }.id
        val forestSound = a1.single { it.start == 3.0 }.id
        assertEquals("$origins", setOf(100L), origins[beachTail])
        assertEquals("$origins", setOf(110L), origins[beachSound])
        assertEquals("$origins", setOf(101L), origins[forestTail])
        assertEquals("$origins", setOf(111L), origins[forestSound])
        assertEquals(emptyList<String>(), film.messages.toList())
    }

    @Test fun aSecondQuickRippleTrimMovesTheCaptionsFromTheClipsNewEnd() {
        film.openFilm()
        val o = film.ui(100)
        // (the second from the same clip as shown: the screen hadn't been refreshed in between)
        film.run { trim(o, o.copy(length = 1.6f), true); trim(o, o.copy(length = 1.2f), true) }
        val end = film.clip(100).let { it.start + it.duration }
        assertEquals(0.8, end, 1e-9)
        assertEquals(end, film.clip(101).start, 1e-9)
        assertEquals("the caption after the clip stays with the clip after it", end.toFloat(), film.caption(401).start, 1e-4f)
    }

    @Test fun aRazorCutTakesTheGradeAtItsActualFrame() {
        // the cut between Beach and Forest a quarter frame off the 25 fps grid (as a phone clip's end can be)
        film.write("film", "Filmen") { c ->
            val q = c.getJSONObject("sequence")
            for (kind in listOf("video", "audio")) {
                val clips = q.getJSONArray(kind).getJSONObject(0).getJSONArray("clips")
                clips.getJSONObject(0).put("duration", 2.01)
                clips.getJSONObject(1).put("start", 2.01).put("duration", 2.99)
            }
        }
        film.run { openProject("film") }
        film.messages.clear()
        val origins = mutableMapOf<Long, Long>()
        film.controller.onSplit = { old, pieces -> for (piece in pieces) origins[piece] = old }
        // The finger is over the second clip, but the nearest frame is still in the first one.
        film.run { razorTracks(2.013f, listOf(V1)) }
        val tail = film.seq.video[0].clips.single { it.start == 2.0 }
        assertEquals(100L, origins[tail.id])
    }

    @Test fun aSecondQuickRollOfAnOffGridCutLandsOnTheGrid() {
        // the cut between Beach and Forest a quarter frame off the 25 fps grid (as a phone clip's end can be)
        film.write("film", "Filmen") { c ->
            val q = c.getJSONObject("sequence")
            for (kind in listOf("video", "audio")) {
                val clips = q.getJSONArray(kind).getJSONObject(0).getJSONArray("clips")
                clips.getJSONObject(0).put("duration", 2.01)
                clips.getJSONObject(1).put("start", 2.01).put("duration", 2.99)
            }
        }
        film.run { openProject("film") }
        film.messages.clear()
        val left = film.ui(100)
        val right = film.ui(101)
        film.run { roll(left, right, 0.4f); roll(left, right, 0.4f) }
        assertEquals("two rolls of 10 frames from the grid frame 2.40", 2.8, film.clip(101).start, 1e-6)
        assertEquals(2.8, film.clip(100).duration, 1e-6)
    }

    @Test fun aGroupMovedTwoAndAHalfFramesKeepsItsCaptionOnItsClip() {
        film.openFilm()
        val d = 0.1f // 2.5 frames at 25 fps
        val a = film.ui(101)
        val s = film.ui(111)
        film.oneStep { moveGroup(listOf(Triple(a, a.start + d, V1), Triple(s, s.start + d, A1)), false, listOf(401L), d) }
        val landed = film.clip(101).start
        assertEquals("the clip went to a whole frame", 0.0, (landed * 25.0) - Math.round(landed * 25.0), 1e-6)
        assertEquals("the caption went as far as its clip", landed.toFloat(), film.caption(401).start, 1e-4f)
    }
}
