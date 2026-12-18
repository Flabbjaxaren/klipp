package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HdrKeep
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.VideoHdr
import java.io.File

/**
 * What the HDR decisions go by (the 516 HDR review): only the tracks and clips the picture is made of, and what is known
 * of a file's current content – a hidden SDR clip made an export that keeps HDR SDR, a file replaced under the same name
 * kept the old one's answer, and a moment a file couldn't be read was kept as "SDR" for good.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HdrInputsTest {
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///media/$it.mp4") }
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before fun regularTiming() {
        se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR }
        Perf.hdrForTest(uriOf(1)!!, true)
        Perf.hdrForTest(uriOf(2)!!, false)
    }

    @After fun clean() {
        se.gendut.klipp.engine.AudioStreams.timingForTest = null
        Perf.hdrForTest(uriOf(1)!!, null)
        Perf.hdrForTest(uriOf(2)!!, null)
        SourceIds.resetForTest()
    }

    /** The fixture's V1 (item 1 HDR, item 2 SDR, item 1 HDR); [edit] changes its JSON first. */
    private fun snapshot(edit: (JSONObject) -> Unit = {}): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText())
        edit(o.getJSONObject("sequence"))
        return Snapshot.parse(o)
    }

    private fun JSONObject.v(i: Int): JSONObject = getJSONArray("video").getJSONObject(i)

    /** The SDR clip (item 2) moved from V1 to V2, V2 [shown] or hidden. */
    private fun sdrOnV2(shown: Boolean) = snapshot { q ->
        val v1 = q.v(0).getJSONArray("clips")
        val kept = JSONArray()
        var sdr: JSONObject? = null
        for (i in 0 until v1.length()) v1.getJSONObject(i).let { c -> if (c.getLong("item") == 2L) sdr = c else kept.put(c) }
        q.v(0).put("clips", kept)
        q.v(1).put("clips", JSONArray().put(sdr!!)).put("enabled", shown)
    }

    @Test fun aHiddenTracksSdrClipDoesNotStopKeepingHdr() {
        val name = snapshot().sequence!!.video[0].clips.first { it.item == 2L }.name
        assertEquals(listOf(name), CompositionBuilder.sdrVideoNames(ctx, sdrOnV2(shown = true), uriOf = uriOf))
        assertEquals(emptyList<String>(), CompositionBuilder.sdrVideoNames(ctx, sdrOnV2(shown = false), uriOf = uriOf))
    }

    @Test fun aDisabledSdrClipDoesNotStopKeepingHdr() {
        val s = snapshot { q -> val c = q.v(0).getJSONArray("clips"); for (i in 0 until c.length()) c.getJSONObject(i).let { if (it.getLong("item") == 2L) it.put("enabled", false) } }
        assertEquals(emptyList<String>(), CompositionBuilder.sdrVideoNames(ctx, s, uriOf = uriOf))
        assertTrue(CompositionBuilder.anyHdr(ctx, s, uriOf = uriOf))
    }

    @Test fun hdrOnlyOnAHiddenTrackIsNoHdr() {
        // every clip on V1, V1 hidden: nothing HDR is seen
        val s = snapshot { q -> q.v(0).put("enabled", false) }
        assertFalse(CompositionBuilder.anyHdr(ctx, s, uriOf = uriOf))
        assertTrue(CompositionBuilder.anyHdr(ctx, snapshot(), uriOf = uriOf))
    }

    @Test fun aHiddenClipsGradeIsNotAGradeInUse() {
        val s = sdrOnV2(shown = false)
        val hidden = s.sequence!!.video[1].clips.single().id
        val shown = s.sequence!!.video[0].clips.first().id
        val g = ClipGrade(nodes = listOf(GradeNode(1, sat = 1.2f)))
        assertEquals(emptyList<ClipGrade>(), gradesInUse(s, mapOf(hidden to g)))
        assertEquals(listOf(g), gradesInUse(s, mapOf(shown to g)))
        assertEquals(listOf(g), gradesInUse(sdrOnV2(shown = true), mapOf(hidden to g)))
    }

    @Test fun aReplacedFileIsProbedAgain() {
        val u = uriOf(3)!!
        var cheap = 10L to 1L
        SourceIds.resetForTest()
        SourceIds.cheapForTest = { cheap }
        SourceIds.checkCheap(ctx, u)
        Perf.hdrForTest(u, true)
        assertEquals(true, Perf.cachedHdr(u))
        // the same name, another file: what was known is the old file's
        cheap = 20L to 2L
        assertEquals(true, SourceIds.checkCheap(ctx, u))
        assertNull(Perf.cachedHdr(u))
    }

    @Test fun aReplacedFilesColourIsReadAgain() {
        val f = File(kotlin.io.path.createTempDirectory("hdr_in").toFile(), "clip.mov")
        val u = Uri.fromFile(f)
        // the file's own colour box: nclx with [transfer] (1 = BT.709, 18 = HLG)
        fun write(transfer: Byte) {
            val colr = byteArrayOf(0, 0, 0, 19) + "colr".toByteArray() + "nclx".toByteArray() + byteArrayOf(0, 9, 0, transfer, 0, 9, 0)
            f.writeBytes(byteArrayOf(0, 0, 0, (8 + colr.size).toByte()) + "moov".toByteArray() + colr)
        }
        SourceIds.resetForTest()
        var cheap = 27L to 1L
        SourceIds.cheapForTest = { cheap }
        write(1)
        SourceIds.checkCheap(ctx, u)
        assertNull("SDR", VideoHdr.of(ctx, u))
        // replaced by an HLG file under the same name: a new generation, read again
        write(18)
        cheap = 27L to 2L
        assertEquals(true, SourceIds.checkCheap(ctx, u))
        assertEquals(VideoHdr.Kind.HLG, VideoHdr.of(ctx, u))
    }

    @Test fun keepingHdrWithoutItsBlackVideoSaysSo() {
        // the empty stretches need the black HDR video; without it the SDR blank image went in and Media3 refused it
        val s = snapshot { q -> q.v(0).getJSONArray("clips").getJSONObject(2).put("start", 10.0); q.put("duration", 40.0) }
        val keep = HdrKeep(pq = false, black = null, blackSec = HdrKeep.BLACK_LENGTH_S)
        val thrown = runCatching { CompositionBuilder.build(s, uriOf, output = ExportSettings(hdr = true), hdrKeep = keep) }.exceptionOrNull()
        assertTrue("$thrown", thrown is CompositionBuilder.HdrBlackMissing)
    }
}
