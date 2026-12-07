package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CrawSettings
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.OpenDrt

/** A MotionCam clip developed again into another log: the nodes that read the old log read the new one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class McrawRawTest {
    @Test fun openDrtAndFilmNodesFollowTheDevelopsLog() {
        val slog3 = OpenDrt.Input.SLOG3.key
        val di = OpenDrt.Input.DI.key
        val g = ClipGrade(nodes = listOf(
            GradeNode(1, drt = Drt(input = slog3)),
            GradeNode(2, film = Film(input = slog3)),
            // a node set to another input by hand stays as it is
            GradeNode(3, drt = Drt(input = OpenDrt.Input.VLOG.key)),
            GradeNode(4),
        ))
        val f = followDevelop(g, slog3, di)
        assertEquals(di, f.nodes[0].drt?.input)
        assertEquals(di, f.nodes[1].film?.input)
        assertEquals(OpenDrt.Input.VLOG.key, f.nodes[2].drt?.input)
        assertEquals(g.nodes[3], f.nodes[3])
    }

    /** F124: a CRAW developed again into another log – its film nodes follow too (only the OpenDRT ones did). */
    @Test fun aCrawsFilmNodesFollowItsDevelopsLog() {
        val slog3 = OpenDrt.Input.SLOG3.key
        val gs = GradeState()
        gs.set(5, ClipGrade(nodes = listOf(GradeNode(1, drt = Drt(input = slog3)), GradeNode(2, film = Film(input = slog3)))), record = false)
        gs.set(6, ClipGrade(nodes = listOf(GradeNode(1, film = Film(input = slog3)))), record = false)
        val seq = SequenceSnap(1920, 1080, 4.0, listOf(TrackSnap(1, "V1", false, false, listOf(
            ClipSnap(5, 9, "a", 0.0, 2.0, 0.0, 1.0, null), ClipSnap(6, 8, "other file", 2.0, 2.0, 0.0, 1.0, null)))), emptyList())
        updateCrawGrades(gs, seq, 9, CrawSettings(log = OpenDrt.Input.SLOG3), CrawSettings(log = OpenDrt.Input.DI))
        val di = OpenDrt.Input.DI.key
        assertEquals(di, gs.of(5).nodes[0].drt?.input)
        assertEquals(di, gs.of(5).nodes[1].film?.input)
        assertEquals("another item's clip is left alone", slog3, gs.of(6).nodes[0].film?.input)
    }
}
