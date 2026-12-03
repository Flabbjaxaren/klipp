package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode

/**
 * The film tool's two ways of reaching a clip's grade from outside the moment they were asked for: a held card (the
 * tried film on the picture until the finger lets go) and a film change, which is worked out in the background and
 * lands later.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FilmHoldTest {
    private fun film(gs: GradeState, clip: Long) = gs.shown(clip)?.nodes?.first()?.film?.film

    private fun state() = GradeState().apply { set(5L, ClipGrade(nodes = listOf(GradeNode(1, film = Film(film = "a")))), record = false) }

    /** Letting go of a held card brings the clip's own film back – the page's "current node" is the held one by then. */
    @Test fun lettingGoBringsTheClipsOwnFilmBack() {
        val gs = state()
        val own = gs.of(5L).nodes.first()
        gs.holdNode(5L, 1, own.copy(film = Film(film = "b")))
        assertEquals("b", film(gs, 5L))
        // what the colour page has as its node now: the shown one – the tried film
        val pageNode = gs.shown(5L)!!.nodes.first()
        assertEquals("b", pageNode.film?.film)
        // (letting go with the page's node kept the tried film on the picture)
        val back = gs.holdNode(5L, 1, null)
        assertEquals("a", back?.film?.film)
        assertEquals("a", film(gs, 5L))
        assertEquals("the grade itself was never changed", "a", gs.of(5L).nodes.first().film?.film)
        // a node that is gone meanwhile: nothing to bring back
        assertEquals(null, gs.holdNode(5L, 9, null))
    }

    /** A film change lands only where it was made, and brings only the film. */
    @Test fun aFilmChangeLandsOnlyInItsOwnPlace() {
        val gs = state()
        val session = gs.session
        val started = gs.of(5L).nodes.first()
        // meanwhile the node's contrast was changed in another tool
        gs.commitNode(5L, started.copy(contrast = 1.3f))
        assertTrue(gs.commitFilm(session, 5L, 1, started.copy(film = Film(film = "b"))))
        val n = gs.of(5L).nodes.first()
        assertEquals("b", n.film?.film)
        assertEquals("the later change stays", 1.3f, n.contrast, 1e-6f)
        // a node that is no longer there
        assertFalse(gs.commitFilm(session, 5L, 7, started.copy(film = Film(film = "c"))))
        // a clip that is no longer on the timeline (the editor knows its clips)
        gs.clipInfo = { null }
        assertFalse(gs.commitFilm(session, 5L, 1, started.copy(film = Film(film = "c"))))
        gs.clipInfo = null
        // another project opened meanwhile – its clip 5 is another clip
        gs.load(JSONObject().put("5", ClipGrade(nodes = listOf(GradeNode(1, film = Film()))).toJson()))
        assertFalse(gs.commitFilm(session, 5L, 1, started.copy(film = Film(film = "c"))))
        assertEquals(Film().film, gs.of(5L).nodes.first().film?.film)
        assertTrue(gs.commitFilm(gs.session, 5L, 1, gs.of(5L).nodes.first().copy(film = Film(film = "y"))))
        assertEquals("y", gs.of(5L).nodes.first().film?.film)
    }

    /** A project's grades loaded: no held or dragged state of the last project's clip stays on the same clip number. */
    @Test fun loadingAProjectDropsTheLiveState() {
        val gs = state()
        gs.holdNode(5L, 1, gs.of(5L).nodes.first().copy(film = Film(film = "b")))
        gs.load(JSONObject().put("5", ClipGrade(nodes = listOf(GradeNode(1, film = Film()))).toJson()))
        assertEquals(Film().film, film(gs, 5L))
    }
}
