package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.hasFixedFrame
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.FormatChange
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TrackSnap

class FormatChangeTest {
    private fun clip(id: Long, x: Double?, y: Double?, kf: Map<String, List<Kf>> = emptyMap()) =
        ClipSnap(id, 1, "c", 0.0, 4.0, 0.0, 1.0, null, x = x, y = y, kf = kf)

    private fun seq(vararg c: ClipSnap) = SequenceSnap(1920, 1080, 4.0, listOf(TrackSnap(1, "V1", false, false, c.toList())), emptyList())

    @Test fun onlyTitlesFollowTheFirstVideo() {
        val text = TextSnap("a", 90.0, 480.0, 810.0)
        val picture = clip(1, 960.0, 540.0)
        val q = seq(picture.copy(text = text))
        assertTrue(!q.hasFixedFrame())
        assertEquals(text.copy(size = 60.0, x = 180.0, y = 960.0), FormatChange.title(text, q, 720, 1280))
        assertTrue(seq(picture).hasFixedFrame())
        val captions = listOf(CaptionSnap(2, 0.0, 2.0, "a"))
        assertTrue(q.copy(captions = captions).hasFixedFrame())
        assertTrue(q.copy(hiddenCaptions = captions).hasFixedFrame())
    }

    /** The trial's short film: 9:16 made square – the closing title at 1,574 px was 494 px below the picture. */
    @Test fun aTitleStaysInThePictureWhenPortraitTurnsSquare() {
        val text = TextSnap("a", 97.2, 540.0, 1574.4)
        val q = SequenceSnap(1080, 1920, 4.0, listOf(TrackSnap(1, "V1", false, false, listOf(clip(1, 540.0, 960.0).copy(text = text)))), emptyList())
        val t = FormatChange.title(text, q, 1080, 1080)
        assertEquals(885.6, t.y!!, 1e-6)
        assertEquals(540.0, t.x!!, 1e-6)
        assertEquals("the shorter side is the same", 97.2, t.size, 1e-6)
    }

    @Test fun centeredClipStaysCenteredWhenLandscapeTurnsPortrait() {
        // the engine writes the center when a clip is placed: (960, 540) in 1920×1080
        val m = FormatChange.moves(seq(clip(9, 960.0, 540.0)), 1080, 1920).single()
        assertEquals(540.0, m.x, 1e-9)
        assertEquals(960.0, m.y, 1e-9)
    }

    @Test fun movedClipKeepsItsPlaceRelativeToTheFrame() {
        val m = FormatChange.moves(seq(clip(9, 1440.0, 270.0)), 1080, 1920).single()
        assertEquals(810.0, m.x, 1e-9)   // 3/4 across
        assertEquals(480.0, m.y, 1e-9)   // 1/4 down
    }

    @Test fun positionKeyframesFollowToo() {
        val kf = mapOf(KfKeys.POSITION to listOf(Kf(0, 0.0, listOf(0.0, 540.0)), Kf(100, 1.0, listOf(1920.0, 540.0))))
        val m = FormatChange.moves(seq(clip(9, 960.0, 540.0, kf)), 1080, 1920).single()
        assertEquals(listOf(0L to listOf(0.0, 960.0), 100L to listOf(1080.0, 960.0)), m.keys)
    }

    @Test fun nothingMovesWithoutAPositionOrASizeChange() {
        assertTrue(FormatChange.moves(seq(clip(9, null, null)), 1080, 1920).isEmpty())
        assertTrue(FormatChange.moves(seq(clip(9, 960.0, 540.0)), 1920, 1080).isEmpty())
    }

    /** Which clips follow the frame when it changes: fitted or filling – a zoom out as much as a zoom in. */
    @Test fun aZoomOutFollowsTheFrameAsAZoomInDoes() {
        // 16:9 picture in a 16:9 frame: fitted and filling are the same (ratio 1); in 2.39 the fill is 1.344
        assertEquals(100.0, FormatChange.refitBase(emptyList(), 100.0, 1.0)!!, 1e-9)
        // zoom in 100 → 115 %: its first keyframe
        assertEquals(100.0, FormatChange.refitBase(listOf(100.0, 115.0), 100.0, 1.0)!!, 1e-9)
        // zoom out 115 → 100 %: it rests at 100 (judged by 115 it was "set by hand" and kept its bars)
        assertEquals(100.0, FormatChange.refitBase(listOf(115.0, 100.0), 115.0, 1.0)!!, 1e-9)
        // a filling clip's zooms (the frame was 2.39 already)
        assertEquals(134.4, FormatChange.refitBase(listOf(134.4, 154.6), 134.4, 1.344)!!, 1e-9)
        assertEquals(134.4, FormatChange.refitBase(listOf(154.6, 134.4), 154.6, 1.344)!!, 1e-9)
        // a size set by hand, moving or not, is left alone
        assertEquals(null, FormatChange.refitBase(emptyList(), 80.0, 1.0))
        assertEquals(null, FormatChange.refitBase(listOf(60.0, 75.0), 60.0, 1.344))
    }

    /**
     * OPT02: the refit's scales, now worked out from a size table read beforehand (off the main thread), are the
     * ones the controller wrote before – the old expressions are the oracle here, compared exactly.
     */
    @Test fun refitWritesMatchTheOldMath() {
        val land = 1920 to 1080
        val sizes = mapOf(1L to land, 2L to land, 3L to (1080 to 1920), 4L to land, 5L to null)
        fun c(id: Long, item: Long, scale: Double = 100.0, kf: Map<String, List<Kf>> = emptyMap(), text: TextSnap? = null) =
            ClipSnap(id, item, "c", 0.0, 4.0, 0.0, 1.0, null, scale = scale, kf = kf, text = text)
        val zoom = mapOf(KfKeys.SCALE to listOf(Kf(0, 0.0, listOf(100.0)), Kf(48000, 1.0, listOf(115.0))))
        val clips = listOf(
            c(10, 1),                                        // fitted 16:9
            c(11, 2, kf = zoom),                             // a zoom in from fitted
            c(12, 3, scale = 150.0),                         // set by hand: stays
            c(13, 4, text = TextSnap("T", 80.0, null, null)), // a title: stays
            c(14, 5),                                        // size unknown: stays
            c(15, 3),                                        // portrait, fitted
        )
        // the old math, as refitClips had it
        fun ratio(sz: Pair<Int, Int>, w: Int, h: Int): Double {
            val fx = w.toDouble() / sz.first; val fy = h.toDouble() / sz.second
            return maxOf(fx, fy) / minOf(fx, fy)
        }
        for (fill in listOf(true, false)) {
            val got = FormatChange.refitWrites(clips, sizes, 1920, 1080, 1080, 1920, fill)
            val want = mutableListOf<FormatChange.ScaleWrite>()
            for (cl in clips) {
                if (cl.text != null) continue
                val sz = sizes[cl.item] ?: continue
                val keys = cl.kf[KfKeys.SCALE].orEmpty()
                val base = FormatChange.refitBase(keys.mapNotNull { it.v.firstOrNull() }, cl.scale, ratio(sz, 1920, 1080)) ?: continue
                val ns = if (fill) 100.0 * ratio(sz, 1080, 1920) else 100.0
                if (kotlin.math.abs(ns - base) <= 0.01) continue
                want += FormatChange.ScaleWrite(cl.id, ns, keys.map { k -> k.mt to (k.v.firstOrNull() ?: base) * ns / base })
            }
            assertEquals(want, got)
        }
        // and what they are: a landscape picture filling a portrait frame is 316 % (16:9 against 9:16) and its zoom
        // keeps its 1.15 step; the portrait picture already fits (and fills) the portrait frame, so it isn't written
        val fill = FormatChange.refitWrites(clips, sizes, 1920, 1080, 1080, 1920, true)
        val r = (1920.0 / 1080) * (1920.0 / 1080)
        assertEquals(listOf(10L, 11L), fill.map { it.clip })
        assertEquals(100.0 * r, fill[0].static, 1e-9)
        assertTrue(fill[0].keys.isEmpty())
        assertEquals(listOf(0L, 48000L), fill[1].keys.map { it.first })
        assertEquals(100.0 * r, fill[1].keys[0].second, 1e-9)
        assertEquals(115.0 * r, fill[1].keys[1].second, 1e-9)
        // fitting the portrait frame instead: every clip was fitted already, so nothing is written
        assertTrue(FormatChange.refitWrites(clips, sizes, 1920, 1080, 1080, 1920, false).isEmpty())
    }
}
