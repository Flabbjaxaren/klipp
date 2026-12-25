package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.CaptionWords
import se.gendut.klipp.engine.SpeechLine

class CaptionWordsTest {
    private val heard = listOf(SpeechLine(1.2, 1.5, "Hej"), SpeechLine(1.6, 2.0, "på"), SpeechLine(2.5, 3.0, "dig."))

    private fun assertSpans(expected: List<Pair<Double, Double>>, got: List<Pair<Double, Double>>) {
        assertEquals(expected.size, got.size)
        expected.zip(got).forEach { (e, g) -> assertEquals(e.first, g.first, 1e-6); assertEquals(e.second, g.second, 1e-6) }
    }

    @Test fun wordsFollowTheTranscriptWithoutGaps() =
        assertSpans(listOf(1.0 to 1.6, 1.6 to 2.5, 2.5 to 3.5), CaptionWords.spans("Hej på dig.", 1.0, 3.5, heard))

    @Test fun withoutTranscriptTheTimeFollowsWordLength() =
        assertSpans(listOf(0.0 to 1.0, 1.0 to 4.0), CaptionWords.spans("a bbb", 0.0, 4.0, emptyList()))

    @Test fun anEditedWordKeepsItsNeighborsTimes() {
        val s = CaptionWords.spans("Hej alla på dig.", 1.0, 3.5, heard)
        assertEquals(4, s.size)
        assertEquals(1.6, s[2].first, 1e-6)
        assertEquals(2.5, s[3].first, 1e-6)
        assertEquals(s[0].second, s[1].first, 1e-6)
    }

    @Test fun theStepFollowsTime() {
        assertEquals(1, CaptionWords.stepAt("Hej på dig.", 1.0, 3.5, heard, 0, 2.0)?.word)
        assertEquals(null, CaptionWords.stepAt("Hej på dig.", 1.0, 3.5, heard, 0, 3.6))
    }

    @Test fun pagesShowAFewWordsAtATime() {
        val s = CaptionWords.steps("Hej på dig.", 1.0, 3.5, heard, 2)
        assertEquals(listOf("Hej på", "Hej på", "dig."), s.map { it.text })
        assertEquals(listOf(0, 1, 0), s.map { it.word })
        assertEquals(1.0, s[0].start, 1e-6)
        assertEquals(3.5, s[2].end, 1e-6)
    }

    @Test fun aWordHeardWithTheNextOneIsStillShown() {
        // "på" and "dig." heard at the same moment: "på" had no time and never showed, one word a page
        val same = listOf(SpeechLine(1.2, 1.5, "Hej"), SpeechLine(1.6, 1.6, "på"), SpeechLine(1.6, 2.0, "dig."))
        val s = CaptionWords.spans("Hej på dig.", 1.0, 3.5, same)
        assertSpans(listOf(1.0 to 1.575, 1.575 to 1.625, 1.625 to 3.5), s)
        val steps = CaptionWords.steps("Hej på dig.", 1.0, 3.5, same, 1)
        assertEquals(listOf("Hej", "på", "dig."), steps.filter { it.end > it.start }.map { it.text })
        assertEquals("på", CaptionWords.stepAt("Hej på dig.", 1.0, 3.5, same, 1, 1.6)?.text)
    }

    @Test fun aLineTooShortForEveryWordSharesItEvenly() {
        val same = listOf(SpeechLine(1.0, 1.0, "a"), SpeechLine(1.0, 1.0, "b"), SpeechLine(1.0, 1.0, "c"))
        val s = CaptionWords.spans("a b c", 1.0, 1.1, same)
        val third = 0.1 / 3
        assertSpans(listOf(1.0 to 1.0 + third, 1.0 + third to 1.0 + 2 * third, 1.0 + 2 * third to 1.1), s)
    }

    @Test fun wordSettingsAreReadFromTheTrackName() {
        val st = CaptionStyle().withWordsOf("Auto" + CaptionStyle.wordTag("#ffd400ff", 3, 1.3f))
        assertEquals(0xFFFFD400.toInt(), st.wordColor)
        assertEquals(3, st.wordCount)
        assertEquals(1.3f, st.wordZoom, 1e-3f)
        assertEquals(0, CaptionStyle().withWordsOf("Auto;klipp:word=#ffd400ff").wordCount)
    }

    @Test fun wordColorIsReadFromTheTrackName() {
        assertEquals(0xFFFFD400.toInt(), CaptionStyle.wordColorOf("Auto;klipp:word=#ffd400ff"))
        assertEquals(null, CaptionStyle.wordColorOf("Auto"))
    }
}

class TitleStyleTest {
    @org.junit.Test fun theNewSettingsSurviveEncoding() {
        val look = se.gendut.klipp.engine.TitleLook(plate = se.gendut.klipp.engine.TitlePlate(on = true, color = 0x123456, opacity = 0.5f), opacity = 0.75f, stroke = 0.04f, strokeColor = 0xff0000, tracking = 0.1f, leading = 1.5f, align = "l")
        org.junit.Assert.assertEquals(look, se.gendut.klipp.engine.TitleLook.parse(look.encode()))
    }

}

class PathSmoothingTest {
    private val gauss = se.gendut.klipp.engine.WindowTrack.Companion::gauss

    @org.junit.Test fun aSteadyPanIsKeptAllTheWay() {
        val pan = FloatArray(200) { it * 2f }
        val out = gauss(pan, 20f)
        for (i in pan.indices) assertEquals(pan[i], out[i], 0.05f)
    }

    @org.junit.Test fun theFirstFrameIsSmoothedToo() {
        val shake = FloatArray(200) { if (it % 2 == 0) 5f else -5f }
        assertEquals(0f, gauss(shake, 20f)[0], 1f)
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CropTest {
    private val aspect = 16f / 9f

    @org.junit.Test fun afeatheredCropFadesInsideItsEdgeOnly() {
        val c = se.gendut.klipp.engine.LayerMask(cx = 0.6f, cy = 0.5f, w = 0.8f, h = 1f, feather = 0.2f).cropDrawn(aspect)
        assertEquals(0f, c.coverage(0.2f, 0.5f, aspect), 0.01f)
        assertEquals(1f, c.coverage(0.6f, 0.5f, aspect), 0.01f)
    }

    @org.junit.Test fun anUncroppedSideStaysHardAtTheFrameEdge() {
        val c = se.gendut.klipp.engine.LayerMask(cx = 0.6f, cy = 0.5f, w = 0.8f, h = 1f, feather = 0.2f).cropDrawn(aspect)
        assertEquals(1f, c.coverage(0.999f, 0.5f, aspect), 0.01f)
        assertEquals(1f, c.coverage(0.6f, 0.001f, aspect), 0.01f)
    }

    /** Cropped away entirely (two edges met): nothing of the picture shows, feathered or not – it kept a hairline. */
    @org.junit.Test fun aCropThatMeetsShowsNothing() {
        for (f in listOf(0f, 0.2f)) {
            val m = se.gendut.klipp.engine.LayerMask(cx = 0.5f, cy = 0.5f, w = 1f, h = 1f, feather = f).withEdges(0f, 0.5f, 0f, 0.5f)
            assertEquals(0f, m.h, 1e-6f)
            val c = m.cropDrawn(aspect)
            for (x in listOf(0.1f, 0.5f, 0.9f)) for (y in listOf(0.49f, 0.5f, 0.51f)) assertEquals("f=$f ($x, $y)", 0f, c.coverage(x, y, aspect), 1e-6f)
        }
        // (and a sliver still shows)
        val s = se.gendut.klipp.engine.LayerMask(cx = 0.5f, cy = 0.5f, w = 1f, h = 1f, feather = 0f).withEdges(0f, 0.45f, 0f, 0.45f).cropDrawn(aspect)
        assertEquals(1f, s.coverage(0.5f, 0.5f, aspect), 1e-3f)
    }

    /** Two edges across from each other: the one that changed stops at the other, which isn't pushed. */
    @org.junit.Test fun theEdgeThatChangedStopsAtTheOther() {
        fun near(a: Float, b: Float, p: Pair<Float, Float>) { assertEquals(a, p.first, 1e-6f); assertEquals(b, p.second, 1e-6f) }
        near(0.5f, 0.5f, edgesStop(0.5f, 0.6f, 0.5f, 0.2f))   // the second moved: it stops
        near(0.4f, 0.6f, edgesStop(0.7f, 0.6f, 0.2f, 0.6f))   // the first moved: it stops
        near(0.7f, 0.3f, edgesStop(0.7f, 0.6f, 0.2f, 0.2f))   // both: the second gives way
        near(0.3f, 0.2f, edgesStop(0.3f, 0.2f, 0f, 0f))       // room for both: as they are
        near(1f, 0f, edgesStop(1.2f, -0.1f, 0f, 0f))          // inside the picture
        // the graph writes a pair: typed 60 % top with the bottom at 50 % – the top stops at 50 %
        val k = se.gendut.klipp.engine.MaskKey(0.0, 0.5f, 0.25f, 1f, 0.5f)
        assertEquals(listOf(0.0, 50.0), BoxPair.CROP_TB.read(k.cx, k.cy, k.w, k.h))
        val w = BoxPair.CROP_TB.write(k, listOf(60.0, 50.0))
        assertEquals(listOf(50.0, 50.0), BoxPair.CROP_TB.read(w.cx, w.cy, w.w, w.h))
        val w2 = BoxPair.CROP_TB.write(se.gendut.klipp.engine.MaskKey(0.0, 0.5f, 0.5f, 1f, 1f), listOf(50.0, 50.0))
        assertEquals(listOf(50.0, 50.0), BoxPair.CROP_TB.read(w2.cx, w2.cy, w2.w, w2.h))
    }

    @org.junit.Test fun theCropSurvivesSaving() {
        val fx = se.gendut.klipp.engine.LayerFx(crop = se.gendut.klipp.engine.LayerMask(cx = 0.4f, w = 0.5f, h = 0.5f, feather = 0.1f))
        assertEquals(fx.crop!!.feather, se.gendut.klipp.engine.LayerFx.fromJson(fx.toJson())!!.crop!!.feather, 1e-4f)
    }
}
