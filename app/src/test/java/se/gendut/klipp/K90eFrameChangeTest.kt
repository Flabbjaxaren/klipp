package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.*

class K90eFrameChangeTest {
    private fun clip(x: Double?, y: Double?, kf: Map<String, List<Kf>> = emptyMap()) =
        ClipSnap(1, 1, "c", 0.0, 4.0, 0.0, 1.0, null, x = x, y = y, kf = kf)
    private fun seq(c: ClipSnap, w: Int = 1920, h: Int = 1080) =
        SequenceSnap(w, h, 4.0, listOf(TrackSnap(1, "V1", false, false, listOf(c))), emptyList())
    private fun moves(c: ClipSnap, w: Int = 960, h: Int = 2160) = FormatChange.moves(seq(c), w, h)

    @Test fun missingCoordinateUsesCenter() {
        assertEquals(listOf(FormatChange.Move(1, 50.0, 1080.0)), moves(clip(100.0, null)))
        assertEquals(listOf(FormatChange.Move(1, 480.0, 400.0)), moves(clip(null, 200.0)))
    }
    @Test fun incompleteKeyValuesAreSkipped() {
        val keys = listOf(Kf(0, 0.0, listOf(100.0)), Kf(1, 1.0, listOf(200.0, 300.0)), Kf(2, 2.0, emptyList()))
        val result = moves(clip(null, null, mapOf(KfKeys.POSITION to keys)))
        assertEquals(listOf(FormatChange.Move(1, 480.0, 1080.0, listOf(1L to listOf(100.0, 600.0)))), result)
    }
    @Test fun zeroSourceDimensionGivesNoMoves() {
        val c = clip(100.0, 200.0)
        assertEquals(emptyList<FormatChange.Move>(), FormatChange.moves(seq(c, w = 0), 960, 2160))
        assertEquals(emptyList<FormatChange.Move>(), FormatChange.moves(seq(c, h = 0), 960, 2160))
    }
    @Test fun oneDimensionCanChange() =
        assertEquals(listOf(FormatChange.Move(1, 100.0, 400.0)), moves(clip(100.0, 200.0), 1920, 2160))
    @Test fun emptyScaleAloneGivesNoMove() = assertEquals(
        emptyList<FormatChange.Move>(), moves(clip(null, null, mapOf(KfKeys.SCALE to emptyList()))))

    @Test fun anEmptyScaleKeyFallsBackToTheRestingScale() {
        val keys = listOf(Kf(0, 0.0, listOf(100.0)), Kf(1, 1.0, emptyList()))
        val c = clip(null, null, mapOf(KfKeys.SCALE to keys))
        val writes = FormatChange.refitWrites(listOf(c), mapOf(1L to (1920 to 1080)), 1920, 1080, 1920, 540, true)
        assertEquals(listOf(FormatChange.ScaleWrite(1, 200.0, listOf(0L to 200.0, 1L to 200.0))), writes)
    }

    @Test fun anImplicitTitleAnchorStaysImplicit() {
        val title = TextSnap("A", 80.0, null, null)
        assertEquals(title.copy(size = 40.0), FormatChange.title(title, seq(clip(null, null)), 960, 540))
    }
}
