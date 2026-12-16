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
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.HdrKeep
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
        // HLG: 75 % of the signal; PQ: 203 of 10 000 cd/m²
        assertEquals(0.75, hlgOetf(HdrKeep.HLG_WHITE.toDouble()), 1e-4)
        assertEquals(203.0 / 10000.0, HdrKeep.PQ_WHITE.toDouble(), 1e-9)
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

    @Test fun withoutHdrTheStretchesAreAsBefore() {
        val black = File.createTempFile("hdr_black", ".mp4").apply { writeBytes(ByteArray(16)); deleteOnExit() }
        val c = CompositionBuilder.build(snapshot(lastAt = 10.0, total = 40.0), uriOf, output = ExportSettings())!!
        assertTrue(c.sequences[0].editedMediaItems.none { it.mediaItem.localConfiguration?.uri == Uri.fromFile(black) })
    }
}
