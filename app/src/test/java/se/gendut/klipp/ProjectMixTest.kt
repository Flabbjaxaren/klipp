package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.transformer.Composition
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.PendingSequence
import se.gendut.klipp.engine.ProjectMix
import se.gendut.klipp.engine.Snapshot
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The project's Mono/Stereo choice (the new-project dialog's, kept by the engine as the sequence's mix): a Mono project
 * plays both sides the same and exports one channel with the export's default settings; a Stereo project is built as
 * before, and an export set to Mono still downmixes it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectMixTest {
    // (export compositions built here without the export's wait for each file's audio check: their files count as
    // checked and in time – AudioStreams.await is AudioTimingPlaybackTest's)
    @org.junit.Before fun checkedInTime() { se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR } }
    @org.junit.After fun noTimingHook() { se.gendut.klipp.engine.AudioStreams.timingForTest = null }

    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///media/$it.mp4") }

    /** The test project (audio clips on A1) with the sequence's [mix] as the bridge sends it (null = no key, older bridge). */
    private fun snapshot(mix: String?): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText())
        if (mix != null) o.getJSONObject("sequence").put("mix", mix)
        return Snapshot.parse(o)
    }

    private fun mixers(c: Composition): List<ChannelMixingAudioProcessor> = c.effects.audioProcessors.filterIsInstance<ChannelMixingAudioProcessor>()

    /** Runs [p] on one stereo float frame (L, R) and returns the output frame. */
    private fun run(p: AudioProcessor, l: Float, r: Float): FloatArray {
        val out = p.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val inBuf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        inBuf.putFloat(l).putFloat(r).flip()
        p.queueInput(inBuf)
        val o = p.output.order(ByteOrder.nativeOrder())
        return FloatArray(out.channelCount) { o.getFloat() }
    }

    @Test fun monoProjectExportsOneChannelWithDefaultExportSettings() {
        val c = CompositionBuilder.build(snapshot("Mono"), uriOf, output = ExportSettings())!!
        val m = mixers(c)
        assertEquals("a Mono project's export downmixes without the export's own Mono switch", 1, m.size)
        assertEquals(floatArrayOf(0.5f).toList(), run(m[0], 1f, 0f).toList())
    }

    @Test fun monoProjectPlaysBothSidesTheSame() {
        val c = CompositionBuilder.buildFull(snapshot("Mono"), uriOf)!!.composition
        val m = mixers(c)
        assertEquals("the preview of a Mono project is downmixed after the mix", 1, m.size)
        // dual mono: the player's output stays two channels (the level meter and the audio output keep their format)
        assertEquals(listOf(0.5f, 0.5f), run(m[0], 1f, 0f).toList())
        assertEquals(listOf(0.25f, 0.25f), run(mixers(CompositionBuilder.buildFull(snapshot("Mono"), uriOf)!!.composition)[0], 0f, 0.5f).toList())
    }

    @Test fun stereoProjectIsBuiltAsBefore() {
        for (mix in listOf("Stereo", null)) {
            assertTrue("$mix: export with defaults", mixers(CompositionBuilder.build(snapshot(mix), uriOf, output = ExportSettings())!!).isEmpty())
            assertTrue("$mix: preview", CompositionBuilder.buildFull(snapshot(mix), uriOf)!!.composition.effects.audioProcessors.isEmpty())
        }
    }

    @Test fun exportMonoStillDownmixesAStereoProject() {
        val m = mixers(CompositionBuilder.build(snapshot("Stereo"), uriOf, output = ExportSettings(mono = true))!!)
        assertEquals(1, m.size)
        assertEquals(listOf(0.5f), run(m[0], 0f, 1f).toList())
    }

    @Test fun theSnapshotCarriesTheMix() {
        assertTrue(snapshot("Mono").sequence!!.let { it.mix == "Mono" && it.mono })
        assertNotNull(snapshot(null).sequence)
        assertEquals("Stereo", snapshot(null).sequence!!.mix)
        assertTrue(!snapshot("Stereo").sequence!!.mono)
    }

    @Test fun theExportInheritsTheProjectsMono() {
        assertTrue(ProjectMix.monoExport(projectMono = true, output = ExportSettings()))
        assertTrue(ProjectMix.monoExport(projectMono = false, output = ExportSettings(mono = true)))
        assertTrue(!ProjectMix.monoExport(projectMono = false, output = ExportSettings()))
    }

    /**
     * A project sized like its first clip makes its sequence at the first import: its Mono choice (and sample rate and
     * frame rate) is kept in the side file until then, and a side file without it – an older project, or one opened after
     * a Mono project was created – makes a Stereo sequence, not the last new project's choice.
     */
    @Test fun aPendingSequenceKeepsItsChoicesInTheSideFile() {
        val mono = PendingSequence(44_100, true, 24.0)
        assertEquals(mono, PendingSequence.fromJson(JSONObject(mono.toJson().toString())))
        val plain = PendingSequence(48_000, false, null)
        assertEquals(plain, PendingSequence.fromJson(JSONObject(plain.toJson().toString())))
        assertEquals(PendingSequence(), PendingSequence.fromJson(null))
        assertTrue(!PendingSequence.fromJson(null).mono)
        // a damaged entry falls back to the defaults field by field
        assertEquals(PendingSequence(48_000, true, null), PendingSequence.fromJson(JSONObject().put("sampleRate", 5).put("mono", true).put("fps", "x")))
    }
}
