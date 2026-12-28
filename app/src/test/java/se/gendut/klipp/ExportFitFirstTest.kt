package se.gendut.klipp

import androidx.media3.common.Effect
import androidx.media3.effect.KlippFrameFill
import androidx.media3.effect.KlippPrecision
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.transformer.Composition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*

/** The export fits a clip much larger than the frame before the fill's two copies – only where the picture stays the same. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportFitFirstTest {
    private val silent = ExportSettings(audio = false)

    // (the fixture's timeline is 1280×720)
    @Before fun sizes() {
        SourceSizes.clear()
        SourceSizes.probed(uriOf(1)!!, 3840, 2160)
        SourceSizes.probed(uriOf(2)!!, 1280, 720)
    }

    @After fun clear() = SourceSizes.clear()

    private fun one(c: ClipSnap) = snap(listOf(track(1, listOf(c))))
    private fun fx(s: Snapshot, output: ExportSettings? = silent, grades: Map<Long, ClipGrade> = emptyMap(), range: ClosedFloatingPointRange<Double>? = null, layer: Int = 0,
                   hdrMode: Int = Composition.HDR_MODE_KEEP_HDR, hdrKeep: HdrKeep? = null): List<Effect> =
        CompositionBuilder.buildFull(s, uriOf, output = output, grades = grades, range = range, hdrMode = hdrMode, hdrKeep = hdrKeep)!!.composition.sequences[layer].editedMediaItems
            .first { it.mediaItem.localConfiguration?.uri in listOf(uriOf(1), uriOf(2)) }.effects.videoEffects
    /** The chains of every item of the large clip, in all layers. */
    private fun large(c: Composition): List<List<Effect>> = c.sequences.flatMap { it.editedMediaItems }
        .filter { it.mediaItem.localConfiguration?.uri == uriOf(1) }.map { it.effects.videoEffects }
    private fun fitFirst(fx: List<Effect>): Boolean {
        assertEquals("one fill, one fit: $fx", 1 to 1, fx.count { it is KlippFrameFill } to fx.count { it is Presentation })
        return fx.indexOfFirst { it is Presentation } < fx.indexOfFirst { it is KlippFrameFill }
    }

    @Test fun aPlainLargeClipIsFittedBeforeTheFill() {
        assertTrue(fitFirst(fx(one(clip(1, 0.0, 2.0)))))
        assertFalse("already the frame's size", fitFirst(fx(one(clip(2, 0.0, 2.0)))))
        // a size not known: as before
        SourceSizes.clear()
        assertFalse(fitFirst(fx(one(clip(1, 0.0, 2.0)))))
    }

    @Test fun everyLayerForItself() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))), track(2, listOf(clip(2, 0.0, 2.0).copy(scale = 50.0)))))
        val n = CompositionBuilder.buildFull(s, uriOf, output = silent)!!.composition.sequences
        assertEquals(2, n.size)
        for (q in n) for (i in q.editedMediaItems) {
            val u = i.mediaItem.localConfiguration?.uri
            if (u == uriOf(1)) assertTrue(fitFirst(i.effects.videoEffects))
            if (u == uriOf(2)) assertFalse(fitFirst(i.effects.videoEffects))
        }
    }

    @Test fun workAtTheSourcesSizeKeepsItsOrder() {
        // a zoomed clip is sampled from the full size source
        assertFalse(fitFirst(fx(one(clip(1, 0.0, 2.0).copy(scale = 200.0)))))
        val graded = ClipGrade(listOf(GradeNode(1, contrast = 1.3f)))
        val g = fx(one(clip(1, 0.0, 2.0)), grades = mapOf(1L to graded))
        assertTrue("the grade is there: $g", g.any { it is GradeNodeEffect })
        assertFalse(fitFirst(g))
    }

    @Test fun aKeyAMaskOrACropKeepsTheOrder() {
        for (l in listOf(LayerFx(key = ChromaKey()), LayerFx(mask = LayerMask()), LayerFx(crop = LayerMask()))) {
            val e = fx(one(clip(1, 0.0, 2.0)), grades = mapOf(1L to ClipGrade(layer = l)))
            assertTrue("drawn: $l", e.any { it is LayerFxEffect })
            assertTrue("no grade that stops it instead", e.none { it is GradeNodeEffect })
            assertFalse("$l", fitFirst(e))
        }
    }

    @Test fun hlgAndKeptHdrKeepTheOrder() {
        val s = one(clip(1, 0.0, 2.0))
        assertFalse(fitFirst(fx(s, silent.copy(hlg = true))))
        for (pq in listOf(false, true))
            assertFalse("pq $pq", fitFirst(fx(s, silent.copy(hdr = true), hdrKeep = HdrKeep(pq, null, HdrKeep.BLACK_LENGTH_S))))
    }

    /** HDR tone mapped to SDR is included: Media3 tone maps before the clip's whole chain. */
    @Test fun hdrToneMappedToSdrIsFittedFirst() {
        try {
            Perf.hdrForTest(uriOf(1)!!, true)
            assertTrue(fitFirst(fx(one(clip(1, 0.0, 2.0)), hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)))
        } finally {
            Perf.hdrForTest(uriOf(1)!!, null)
        }
    }

    /** With 8 bits between the passes, one pass more is one rounding more. */
    @Test fun eightBitsKeepTheOrder() {
        val was = KlippPrecision.highPrecision
        try {
            KlippPrecision.highPrecision = false
            assertFalse(fitFirst(fx(one(clip(1, 0.0, 2.0)))))
            KlippPrecision.highPrecision = true
            assertTrue(fitFirst(fx(one(clip(1, 0.0, 2.0)))))
        } finally {
            KlippPrecision.highPrecision = was
        }
    }

    @Test fun aTurnedClipKeepsTheOrderOnlyWhenItIsAlone() {
        val turned = clip(1, 0.0, 2.0).copy(rotation = 90.0)
        val alone = fx(one(turned))
        assertTrue(alone.any { it is MotionMatrix })
        assertFalse(fitFirst(alone))
        // over another clip the compositor turns it, after the clip's chain
        val b = CompositionBuilder.buildFull(snap(listOf(track(1, listOf(clip(2, 0.0, 2.0))), track(2, listOf(turned)))), uriOf, output = silent)!!
        assertTrue(b.multi)
        val over = large(b.composition)
        assertTrue(over.isNotEmpty())
        for (e in over) {
            assertTrue(e.none { it is MotionMatrix })
            assertTrue(fitFirst(e))
        }
    }

    @Test fun opacityIsDrawnAfterTheFill() {
        val c = clip(1, 0.0, 2.0)
        val half = fx(one(c.copy(opacity = 50.0)))
        assertTrue(fitFirst(half))
        assertTrue("$half", half.indexOfFirst { it is RgbAdjustment } > half.indexOfFirst { it is KlippFrameFill })
        // keyframes are read at the slot's time, which the fill gives
        val keyed = fx(one(c.copy(kf = mapOf(KfKeys.OPACITY to listOf(Kf(0, 0.0, listOf(0.0)), Kf(1, 1.0, listOf(100.0)))))))
        assertTrue(fitFirst(keyed))
        assertTrue("$keyed", keyed.indexOfFirst { it is KeyframedOpacity } > keyed.indexOfFirst { it is KlippFrameFill })
    }

    /** A transition moves at the timeline's rate: it is drawn on the filled frames. */
    @Test fun transitionsAreDrawnAfterTheFill() {
        fun check(effect: String, drawn: (Effect) -> Boolean) {
            val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)), listOf(TransitionSnap(7, effect, 1.5, 1.0, 1, 2)))))
            val all = large(CompositionBuilder.buildFull(s, uriOf, output = silent)!!.composition)
            assertTrue("$effect is there", all.any { e -> e.any(drawn) })
            for (e in all) {
                assertTrue(effect, fitFirst(e))
                val at = e.indexOfFirst(drawn)
                assertTrue("$effect: $e", at < 0 || at > e.indexOfFirst { it is KlippFrameFill })
            }
        }
        check("push") { it is TransitionFxEffect }
        check("cross_dissolve") { it is FlattenBlack }
    }

    @Test fun preRendersAndPlaybackAreAsBefore() {
        val s = one(clip(1, 0.0, 4.0))
        assertFalse(fitFirst(fx(s, range = 1.0..3.0)))
        assertTrue("playback has no fill", fx(s, output = null).none { it is KlippFrameFill })
    }

    @Test fun onlyWhereItIsFewerPixels() {
        fun early(short: Int, w: Int = 1920, h: Int = 1080, next: Effect? = null) = CompositionBuilder.fitBeforeFill(short, w, h, next)
        assertTrue(early(2160))
        assertTrue("portrait frame", early(2160, 1080, 1920))
        assertFalse(early(1080))
        assertFalse(early(2160, 3840, 2160))
        assertFalse(early(0))
        assertFalse("a matrix after the fit", early(2160, next = Presentation.createForHeight(1080)))
        assertTrue("colour after the fit", early(2160, next = RgbAdjustment.Builder().setRedScale(0.5f).build()))
    }
}
