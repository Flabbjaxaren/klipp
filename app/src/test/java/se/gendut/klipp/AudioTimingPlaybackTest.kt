package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.Snapshot
import java.io.File
import java.util.Collections

/**
 * F90/F91: a file whose first audio stream has a gap or starts late plays from a stand-in placed by the stream's
 * times – in the export and the preview – instead of from the file, which Media3 plays by its sample count (the gap
 * closed up and the sound after it came early; a late start was lost or stretched the clip). The test files are real
 * (6 s, 16×16 picture, 48 kHz AAC – test/resources/audio_timing): a 1.5 s gap at 2 s, a start at 1.98 s, a start at
 * 0.98 s with a 1 s gap, and two without (an MP4, and the same stream in Matroska stamped in whole milliseconds).
 * The stand-in's decoding is replaced here (Robolectric has no decoder); where its blocks land is AudioStreamsPlacementTest's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioTimingPlaybackTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val dir = File(System.getProperty("java.io.tmpdir"), "timing-play-${System.nanoTime()}").apply { mkdirs() }
    private val made = Collections.synchronizedList(ArrayList<Pair<Uri, Int>>())

    /** (Robolectric's own extractor reads no real file: the device's reading is Media3's here) */
    @org.junit.Before fun deviceReads() { AudioStreams.deviceScanForTest = { c, u -> se.gendut.klipp.engine.AudioTiming.scan(c, u, 0, se.gendut.klipp.engine.AudioTiming.By.MEDIA3) } }

    @After fun clear() { AudioStreams.clearForTest(); AudioStreams.deviceScanForTest = null; dir.deleteRecursively() }

    private fun media(name: String): Uri {
        val f = File(dir, name)
        f.writeBytes(javaClass.classLoader!!.getResource("audio_timing/$name")!!.readBytes())
        return Uri.fromFile(f)
    }

    /** The fixture's timeline: A1's two clips of item 1 on its first stream (in at 1 s, 3 s long; the second at 3 s). */
    private fun snap(edit: (JSONObject) -> Unit = {}): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText())
        edit(o)
        return Snapshot.parse(o)
    }

    private fun a1Clips(o: JSONObject) = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")

    /** The stand-in's decode: a WAV of silence, noting which file and stream it was made for. */
    private fun stubDecode() {
        AudioStreams.decodeForTest = { _, u, k, out ->
            made += u to k
            out.writeBytes(AudioStreams.PcmPlacer.wavHeader(48_000, 1, 48_000L * 6) + ByteArray(2 * 48_000 * 6))
        }
    }

    private fun export(s: Snapshot, uri: Uri, master: Float = 1f, audio: Boolean = true) =
        runBlocking { runCatching { AudioStreams.await(ctx, s, { uri }, master, audio) } }

    /** The audio items the composition plays, with their files. */
    private fun audioOf(s: Snapshot, uri: Uri) =
        CompositionBuilder.build(s, { uri })!!.sequences.flatMap { it.editedMediaItems }.filter { it.removeVideo }

    private fun playsTheStandIn(name: String) {
        stubDecode()
        val u = media(name)
        val s = snap()
        val r = export(s, u)
        assertTrue(r.exceptionOrNull()?.toString(), r.isSuccess)
        assertEquals("the first stream's stand-in was made, once", listOf(u to 0), made.toList())
        val standIn = AudioStreams.standIn(u, 0)
        assertNotNull("no stand-in for $name's first stream", standIn)
        // (both clips, and their crossfade's pieces)
        val items = audioOf(s, u)
        assertTrue(items.size >= 2)
        for (e in items) assertEquals("$name played from the file (Media3 counts its samples – off its time)", standIn, e.mediaItem.localConfiguration!!.uri)
    }

    @Test fun anInternalGapPlaysFromTheStandIn() = playsTheStandIn("gap.mp4")

    @Test fun aLateStartPlaysFromTheStandIn() = playsTheStandIn("late.mp4")

    @Test fun aLateStartWithAGapPlaysFromTheStandIn() = playsTheStandIn("lategap.mp4")

    @Test fun millisecondStampsWithoutAGapPlayFromTheFileWithNoStandIn() {
        // (a guard, not a fix: before the fix nothing was ever made for the first stream – this must stay so for these)
        stubDecode()
        for (name in listOf("msround.mkv", "regular.mp4")) {
            val u = media(name)
            val s = snap()
            val r = export(s, u)
            assertTrue(r.exceptionOrNull()?.toString(), r.isSuccess)
            assertTrue("$name got a stand-in: $made", made.isEmpty())
            for (e in audioOf(s, u)) assertEquals(u, e.mediaItem.localConfiguration!!.uri)
        }
        val left = File(ctx.cacheDir, "streams").listFiles().orEmpty().filter { it.name.endsWith(".wav") }
        assertTrue("PCM cache for files in time: $left", left.isEmpty())
    }

    @Test fun theStandInPlaysTheClipsInPointLengthAndSpeedOnce() {
        // the stand-in's times are the file's: the clip's part of it, and its speed, are the same as from the file
        stubDecode()
        val edit = { o: JSONObject -> val c = a1Clips(o); c.getJSONObject(0).put("speed", 2.0).put("sourceIn", 1.5); Unit }
        val gap = media("gap.mp4")
        val plain = media("regular.mp4")
        val sGap = snap(edit)
        assertTrue(export(sGap, gap).isSuccess)
        val a = audioOf(sGap, gap)
        val b = audioOf(snap(edit), plain)
        assertEquals(b.size, a.size)
        for ((x, y) in a.zip(b)) {
            assertEquals(AudioStreams.standIn(gap, 0), x.mediaItem.localConfiguration!!.uri)
            assertEquals(y.mediaItem.clippingConfiguration.startPositionUs, x.mediaItem.clippingConfiguration.startPositionUs)
            assertEquals(y.mediaItem.clippingConfiguration.endPositionUs, x.mediaItem.clippingConfiguration.endPositionUs)
            assertEquals(y.durationUs, x.durationUs)
            assertEquals(y.speedProvider.getSpeed(0), x.speedProvider.getSpeed(0), 0f)
        }
        assertEquals(1_500_000L, a[0].mediaItem.clippingConfiguration.startPositionUs)
        assertEquals(2f, a[0].speedProvider.getSpeed(0), 0f)
    }

    @Test fun aFileWhoseSoundCantBeCheckedFailsTheExportItsNeverTakenForInTime() {
        stubDecode()
        val bad = File(dir, "broken.mp4").apply { writeBytes(ByteArray(4096) { (it * 7).toByte() }) }
        val r = export(snap(), Uri.fromFile(bad))
        assertTrue("the export went on with sound that wasn't checked", r.isFailure)
        val m = r.exceptionOrNull()!!.message!!
        assertTrue(m, m.contains("broken.mp4") || m.contains("klipp_a.mp4"))
    }

    @Test fun anExportWithoutSoundDoesntWaitForTheCheck() {
        stubDecode()
        val bad = Uri.fromFile(File(dir, "broken.mp4").apply { writeBytes(ByteArray(4096)) })
        assertTrue(export(snap(), bad, audio = false).isSuccess)
        assertTrue(export(snap(), bad, master = 0f).isSuccess)
        assertTrue(made.isEmpty())
    }
}
