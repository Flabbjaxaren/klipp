package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.Window
import org.json.JSONObject

/**
 * A whole film renders the picture for the display: an OpenDRT in its node or after it is left out (it rendered the
 * picture a second time). A film limited by a window or qualifier, or "Effects only", keeps the OpenDRT after it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FilmDrtTest {
    private val film = Film()
    private fun g(vararg n: GradeNode) = ClipGrade(n.toList())

    @Test fun anOpenDrtAfterAWholeFilmIsLeftOut() {
        val grade = g(GradeNode(1, "a"), GradeNode(2, "film", film = film), GradeNode(3, "drt", drt = Drt()))
        assertNull(grade.chain[2].drt)
        assertTrue(ClipGrade.drtIgnored(grade, 3))
        // nothing else left in that node: it computes nothing, and the film is the last rendering (no HLG from it)
        assertTrue(grade.chain[2].isNeutral)
        assertFalse(grade.hlgReady)
    }

    @Test fun anOpenDrtInTheFilmsOwnNodeIsLeftOut() {
        val grade = g(GradeNode(1, "film+drt", film = film, drt = Drt()))
        assertNull(grade.chain[0].drt)
        assertNotNull(grade.chain[0].film)
    }

    @Test fun anOpenDrtBeforeTheFilmStays() {
        val grade = g(GradeNode(1, "drt", drt = Drt()), GradeNode(2, "film", film = film))
        assertNotNull(grade.chain[0].drt)
        assertFalse(ClipGrade.drtIgnored(grade, 1))
    }

    @Test fun effectsOnlyKeepsTheOpenDrtAfterIt() {
        val grade = g(GradeNode(1, "fx", film = film.copy(effectsOnly = true)), GradeNode(2, "drt", drt = Drt()))
        assertNotNull(grade.chain[1].drt)
        assertTrue(grade.hlgReady)
    }

    @Test fun aFilmOffOrAtZeroMixKeepsTheOpenDrt() {
        assertNotNull(g(GradeNode(1, "film", enabled = false, film = film), GradeNode(2, "drt", drt = Drt())).chain[1].drt)
        assertNotNull(g(GradeNode(1, "film", film = film, mix = 0f), GradeNode(2, "drt", drt = Drt())).chain[1].drt)
    }

    @Test fun aFilmInAWindowOrQualifierKeepsTheOpenDrt() {
        // the rest of the picture is still log: the OpenDRT after it renders it
        val win = GradeNode(1, "film", film = film, win = Window(shape = 1))
        val qual = GradeNode(1, "film", film = film, qual = Qualifier(on = true))
        assertNotNull(g(win, GradeNode(2, "drt", drt = Drt())).chain[1].drt)
        assertNotNull(g(qual, GradeNode(2, "drt", drt = Drt())).chain[1].drt)
    }

    @Test fun theProjectKeepsTheOpenDrt() {
        // only what is computed changes: the node still holds its OpenDRT (it works again when the film goes)
        val grade = g(GradeNode(1, "film", film = film), GradeNode(2, "drt", drt = Drt()))
        assertNotNull(grade.nodes[1].drt)
        val back = ClipGrade.fromJson(grade.toJson())
        assertNotNull(back.nodes[1].drt)
        assertNotNull(g(GradeNode(1, "film"), grade.nodes[1]).chain[1].drt)
    }

    @Test fun motionCamTurnFromThePhonesOrientation() {
        fun rot(o: Int?, sensor: Int?) = Mcraw.rotationOf(
            JSONObject().apply { if (sensor != null) put("sensorOrientation", sensor) },
            JSONObject().apply { if (o != null) put("orientation", o) })
        // a back camera mounted at 90°: landscape stands as it is, portrait turns a quarter, the others follow
        assertEquals(90, rot(0, 90))
        assertEquals(270, rot(1, 90))
        assertEquals(0, rot(2, 90))
        assertEquals(180, rot(3, 90))
        // an older file without the orientation: as it was
        assertEquals(0, rot(null, 90))
        assertEquals(0, Mcraw.rotationOf(null, null))
        // no sensorOrientation: 90, the usual mounting
        assertEquals(90, rot(0, null))
    }
}
