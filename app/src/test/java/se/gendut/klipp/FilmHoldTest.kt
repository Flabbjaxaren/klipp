package se.gendut.klipp

import org.junit.Assert.assertEquals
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
}
