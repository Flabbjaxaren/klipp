package se.gendut.klipp

import android.net.Uri
import androidx.media3.effect.KlippSdrOverlay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HdrKeep
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerFxEffect
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TimeBase
import se.gendut.klipp.engine.TimedOverlay
import java.io.File

/**
 * An export that keeps HDR (GitHub #25): titles and captions are SDR pictures drawn at the HDR signal's SDR white, and the
 * empty stretches are a black HDR video – the blank image (SDR) and a title without a gain map stopped the export.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HdrKeepTest {
    @org.junit.Before fun checkedInTime() { se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR } }
    @org.junit.After fun noTimingHook() { se.gendut.klipp.engine.AudioStreams.timingForTest = null }

    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///media/$it.mp4") }

    /** BT.2100's HLG OETF, as Media3's shaders have it. */
    private fun hlgOetf(l: Double): Double {
        val a = 0.17883277; val b = 0.28466892; val c = 0.55991073
        return if (l <= 1.0 / 12.0) Math.sqrt(3.0 * l) else a * Math.log(12.0 * l - b) + c
    }

    @Test fun sdrWhiteIsTheSignalsReferenceWhite() {
        // HLG: 75 % of the signal; PQ: 203 cd/m² in the chain's light (1 = 1000 cd/m², Media3's scaleHdrLuminance)
        assertEquals(0.75, hlgOetf(HdrKeep.HLG_WHITE.toDouble()), 1e-4)
        assertEquals(203.0 / 1000.0, HdrKeep.PQ_WHITE.toDouble(), 1e-7)
        // white stays white (BT.709 → BT.2020 keeps it neutral), at that level; alpha unchanged
        for (w in listOf(HdrKeep.HLG_WHITE, HdrKeep.PQ_WHITE)) {
            val m = HdrKeep.matrix(w)
            for (row in 0..2) assertEquals("row $row", w.toDouble(), (m[row] + m[4 + row] + m[8 + row]).toDouble(), 1e-4)
            assertEquals(1f, m[15])
            assertEquals(0f, m[3] + m[7] + m[11] + m[12] + m[13] + m[14])
        }
    }

    @Test fun titlesAreSdrPicturesWithTheExportsWhite() {
        val o = TimedOverlay(emptyList(), false, 64, 36, TimeBase(1.0), hdrWhite = HdrKeep.PQ_WHITE)
        assertTrue("drawn as text on HDR, no gain map needed", o is KlippSdrOverlay)
        assertEquals(HdrKeep.matrix(HdrKeep.PQ_WHITE).toList(), (o as KlippSdrOverlay).sdrToHdrMatrix().toList())
    }

    /** The test project with its last clip moved to [lastAt] and the sequence [total] long (empty stretches between and after). */
    private fun snapshot(lastAt: Double, total: Double): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText())
        val q = o.getJSONObject("sequence")
        q.getJSONArray("video").getJSONObject(0).getJSONArray("clips").getJSONObject(2).put("start", lastAt)
        q.put("duration", total)
        return Snapshot.parse(o)
    }

    @Test fun emptyStretchesAreTheBlackHdrVideoInPieces() {
        val black = File.createTempFile("hdr_black", ".mp4").apply { writeBytes(ByteArray(16)); deleteOnExit() }
        val keep = HdrKeep(pq = false, black = black, blackSec = HdrKeep.BLACK_LENGTH_S)
        val s = snapshot(lastAt = 10.0, total = 40.0)
        val c = CompositionBuilder.build(s, uriOf, output = ExportSettings(hdr = true), hdrKeep = keep)!!
        val items = c.sequences[0].editedMediaItems
        val blacks = items.filter { it.mediaItem.localConfiguration?.uri == Uri.fromFile(black) }
        assertTrue("the stretches are the black video: ${items.map { it.mediaItem.localConfiguration?.uri }}", blacks.isNotEmpty())
        // no blank image anywhere (SDR)
        assertTrue(items.none { it.mediaItem.localConfiguration?.uri?.path?.endsWith(".png") == true })
        // each piece within the file (from 1 s on, 1 ms early), together the stretches' length
        val lens = blacks.map { b ->
            val cl = b.mediaItem.clippingConfiguration
            assertTrue("starts 1 ms before 1 s", cl.startPositionUs == 999_000L)
            assertTrue("ends inside the file", cl.endPositionUs <= (HdrKeep.BLACK_LENGTH_S * 1e6).toLong())
            assertTrue("no sound", b.removeAudio)
            (cl.endPositionUs - cl.startPositionUs) / 1e6
        }
        assertTrue("a long stretch in several pieces: $lens", lens.size >= 3 && lens.all { it <= keep.pieceSec + 1e-6 })
        val gaps = (10.0 - (2.0 + 2.04)) + (40.0 - (10.0 + 2.04))
        assertEquals(gaps, lens.sum(), 0.01)
    }

    private fun field(e: LayerFxEffect, name: String) = LayerFxEffect::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** The key pass's SDR white (0: keyed on the chain's values as they are; the mask pass has no key). */
    private fun keyWhites(c: androidx.media3.transformer.Composition): List<Float> =
        c.sequences.flatMap { it.editedMediaItems }.flatMap { it.effects.videoEffects }.filterIsInstance<LayerFxEffect>()
            .filter { field(it, "part").getInt(it) == LayerFxEffect.KEY }.map { field(it, "hdrWhite").getFloat(it) }

    @Test fun theGreenScreenIsKeyedOnItsSdrValuesInAnExportThatKeepsHdr() {
        // a green screen in HLG (signal 100/800/150 of 1023) is linear BT.2020 light in the chain: keyed on that, a quarter
        // stayed (measured on the phone: 21 %); on what it is in SDR (the way back of the titles' matrix, sRGB's curve) it goes
        val a = 0.17883277; val b = 0.28466892; val c = 0.55991073
        fun lin(e: Double) = if (e <= 0.5) e * e / 3 else (b + Math.exp((e - c) / a)) / 12
        val l = doubleArrayOf(lin(100 / 1023.0), lin(800 / 1023.0), lin(150 / 1023.0))
        val to709 = arrayOf(doubleArrayOf(1.6605, -0.5876, -0.0728), doubleArrayOf(-0.1246, 1.1329, -0.0083), doubleArrayOf(-0.0182, -0.1006, 1.1187))
        fun oetf(x0: Double): Double { val x = maxOf(x0, 0.0); return if (x <= 0.0031308) 12.92 * x else 1.055 * Math.pow(x, 1 / 2.4) - 0.055 }
        val sdr = FloatArray(3) { i -> oetf((0..2).sumOf { j -> to709[i][j] * l[j] } / HdrKeep.HLG_WHITE).toFloat() }
        val key = ChromaKey()
        assertTrue("keyed on the linear light it stays", key.apply(FloatArray(3) { l[it].toFloat() }) > 0.2f)
        assertEquals(0f, key.apply(sdr), 1e-6f)
        // the export hands the key the export's white; without HDR (and in playback) 0
        val s = snapshot(lastAt = 10.0, total = 40.0)
        val grades = mapOf(14L to ClipGrade(layer = LayerFx(key = ChromaKey())))
        for (pq in listOf(false, true)) {
            // (the empty stretch after the second clip: the black HDR video, as an export that keeps HDR has it)
            val black = File.createTempFile("hdr_black", ".mp4").apply { writeBytes(ByteArray(16)); deleteOnExit() }
            val keep = HdrKeep(pq = pq, black = black, blackSec = HdrKeep.BLACK_LENGTH_S)
            val withKeep = CompositionBuilder.build(s, uriOf, grades = grades, output = ExportSettings(hdr = true), hdrKeep = keep)!!
            assertEquals(listOf(keep.white), keyWhites(withKeep).distinct())
        }
        assertEquals(listOf(0f), keyWhites(CompositionBuilder.build(s, uriOf, grades = grades, output = ExportSettings())!!).distinct())
    }

    @Test fun inTheHlgExportAnUngradedClipIsMarkedSoHdrInputGoesInAsItIs() {
        // clip 14 (item 2) graded, without OpenDRT last: a marker before its grade (HDR input: its HLG signal to SDR values,
        // BT.2408 undone; SDR input: nothing) and one after it (HDR input: back to HLG with the same formula; SDR input:
        // SDR to HLG, as before). Clips 11 and 16 (item 1) ungraded: the marker, which Media3 resolves by the input – HDR
        // straight to HLG, SDR with the same conversion
        val s = snapshot(lastAt = 10.0, total = 40.0)
        val grades = mapOf(14L to ClipGrade(nodes = listOf(GradeNode(1, sat = 1.4f)), layer = LayerFx(key = ChromaKey())))
        val c = CompositionBuilder.build(s, uriOf, grades = grades, output = ExportSettings(hlg = true))!!
        val items = c.sequences[0].editedMediaItems // (the sound's sequence has no picture effects)
        fun of(item: Long) = items.filter { it.mediaItem.localConfiguration?.uri == uriOf(item) }.map { it.effects.videoEffects }
        assertTrue(of(1).isNotEmpty())
        for (fx in of(1)) {
            val marks = fx.filterIsInstance<androidx.media3.effect.KlippHlgPass>()
            assertEquals(1, marks.size)
            assertTrue("the SDR input's conversion", marks[0].sdrToHlg is se.gendut.klipp.engine.GradeNodeEffect)
            assertTrue("not converted twice", fx.none { it is se.gendut.klipp.engine.GradeNodeEffect })
        }
        assertTrue(of(2).isNotEmpty())
        for (fx in of(2)) {
            val marks = fx.filterIsInstance<androidx.media3.effect.KlippHlgPass>()
            assertEquals(2, marks.size)
            val (front, back) = marks
            assertTrue(front.sdrToHlg == null && front.hlgSignal is se.gendut.klipp.engine.SdrHlg.Effect)
            assertTrue(back.sdrToHlg is se.gendut.klipp.engine.GradeNodeEffect && back.hlgSignal is se.gendut.klipp.engine.SdrHlg.Effect)
            // the key, then the way to SDR values, the grade, the way back
            val node = fx.indexOfFirst { it is se.gendut.klipp.engine.GradeNodeEffect }
            assertTrue(fx.indexOfFirst { it is LayerFxEffect } < fx.indexOf(front))
            assertTrue(fx.indexOf(front) < node && node < fx.indexOf(back))
        }
        val graded = of(2).first()
        // the key, when its clip comes in as the HLG signal: decoded and keyed at the HLG white; the mask is the same
        val key = graded.filterIsInstance<LayerFxEffect>().first { field(it, "part").getInt(it) == LayerFxEffect.KEY }
        val hk = key.forHlgSignal() as LayerFxEffect
        assertEquals(HdrKeep.HLG_WHITE, field(hk, "hdrWhite").getFloat(hk), 0f)
        assertTrue(field(hk, "hlgSignal").getBoolean(hk))
        assertEquals(0f, field(key, "hdrWhite").getFloat(key), 0f)
        val mask = LayerFxEffect(LayerFx(key = ChromaKey()), null, LayerFxEffect.MASK, LayerFxEffect.STRAIGHT)
        assertTrue(mask.forHlgSignal() === mask)
        // not in the SDR export
        assertTrue(CompositionBuilder.build(s, uriOf, grades = grades, output = ExportSettings())!!.sequences.flatMap { it.editedMediaItems }
            .flatMap { it.effects.videoEffects }.none { it is androidx.media3.effect.KlippHlgPass })
    }

    /** The SDR video clips are named (an HDR export can't take them, see ExportPlan.Kind.HDR_SDR_VIDEO); not yet probed: not counted. */
    @Test fun theHlgExportsFreezeFrameOfAnHdrClipIsAPictureOfItsOwn() {
        // an HDR clip's freeze frame in the HLG export holds its HLG signal: another picture than the tone-mapped one
        // (never shown for it, nor it for this); an SDR clip's is the same in every mode
        val gl = androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        try {
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(1)!!, true)
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(2)!!, false)
            val hlg = se.gendut.klipp.engine.FrameHolds.colourOf(uriOf(1)!!, se.gendut.klipp.engine.FrameHolds.HLG)
            assertTrue(hlg, hlg.endsWith("|hlg"))
            assertTrue(hlg != se.gendut.klipp.engine.FrameHolds.colourOf(uriOf(1)!!, gl))
            assertTrue(se.gendut.klipp.engine.FrameHolds.key(uriOf(1)!!, 2.0, se.gendut.klipp.engine.FrameHolds.HLG) != se.gendut.klipp.engine.FrameHolds.key(uriOf(1)!!, 2.0, gl))
            assertEquals(se.gendut.klipp.engine.FrameHolds.colourOf(uriOf(2)!!, gl), se.gendut.klipp.engine.FrameHolds.colourOf(uriOf(2)!!, se.gendut.klipp.engine.FrameHolds.HLG))
        } finally {
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(1)!!, null)
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(2)!!, null)
        }
    }

    @Test fun sdrVideoClipsAreNamed() {
        val s = snapshot(lastAt = 10.0, total = 40.0)
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val names = s.sequence!!.video[0].clips.associate { it.item to it.name }
        try {
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(1)!!, true)
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(2)!!, false)
            assertEquals(listOf(names[2L]), CompositionBuilder.sdrVideoNames(ctx, s, uriOf = uriOf))
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(2)!!, true)
            assertEquals(emptyList<String>(), CompositionBuilder.sdrVideoNames(ctx, s, uriOf = uriOf))
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(2)!!, null)
            assertEquals(emptyList<String>(), CompositionBuilder.sdrVideoNames(ctx, s, uriOf = uriOf))
        } finally {
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(1)!!, null)
            se.gendut.klipp.engine.Perf.hdrForTest(uriOf(2)!!, null)
        }
    }

    @Test fun withoutHdrTheStretchesAreAsBefore() {
        val black = File.createTempFile("hdr_black", ".mp4").apply { writeBytes(ByteArray(16)); deleteOnExit() }
        val c = CompositionBuilder.build(snapshot(lastAt = 10.0, total = 40.0), uriOf, output = ExportSettings())!!
        assertTrue(c.sequences[0].editedMediaItems.none { it.mediaItem.localConfiguration?.uri == Uri.fromFile(black) })
    }
}
