package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.FxNative
import se.gendut.klipp.engine.FxRegistry
import se.gendut.klipp.engine.GainRampProcessor
import se.gendut.klipp.engine.LiveLevel
import se.gendut.klipp.engine.Snapshot
import java.nio.ByteBuffer

/**
 * F45: a clip's level while it is dragged is heard in the interactive preview only, on that clip of the open project –
 * an export (and any render) built through the same composition code reads no live state. Built through the real
 * builder paths, on A1 of snapshot_audio.json (two clips with a cross dissolve 2.6–3.4 s: base and overlapping pieces).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveLevelScopeTest {
    // (export compositions built here without the export's wait for each file's audio check: their files count as
    // checked and in time – AudioStreams.await is AudioTimingPlaybackTest's)
    @org.junit.Before fun checkedInTime() { se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR } }
    @org.junit.After fun noTimingHook() { se.gendut.klipp.engine.AudioStreams.timingForTest = null }

    @After fun noDrag() = LiveLevel.clear()

    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private fun snap(withFx: Boolean = false): Snapshot {
        val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
        if (!withFx) return s
        val q = s.sequence!!
        val gain = listOf(AfxSnap(0, "gain", true, mapOf("gain" to 0.0)))
        return s.copy(sequence = q.copy(audio = q.audio.map { t -> t.copy(clips = t.clips.map { it.copy(afx = gain) }) }))
    }

    /** Effect chains without the engine: every chain gets a handle, so the pieces take the effects' path. */
    private object FakeFx : FxNative {
        override fun create(json: String): Long = 7L
        override fun free(fx: Long) {}
        override fun set(fx: Long, index: Int, param: String, value: Double) = true
        override fun latency(fx: Long, rate: Int) = 0
        override fun reset(fx: Long) {}
        override fun process(fx: Long, data: FloatArray, len: Int, channels: Int, rate: Int) {}
        override fun processDirect(fx: Long, buf: ByteBuffer, offset: Int, frames: Int, channels: Int, float: Boolean, rate: Int) = false
    }

    private fun ramps(c: androidx.media3.transformer.Composition) =
        c.sequences.flatMap { it.editedMediaItems }.flatMap { it.effects.audioProcessors }.filterIsInstance<GainRampProcessor>()

    /** The clip level's gain of every ramp that applies a clip's level, a moment into its piece. */
    private fun gains(c: androidx.media3.transformer.Composition) = ramps(c).filter { it.appliesClipLevel }.map { it.clipId to it.gainAt(0.05) }

    private fun export(s: Snapshot, fx: FxRegistry? = null) =
        CompositionBuilder.build(s, uriOf, fx = fx, output = ExportSettings())!!

    private fun preview(s: Snapshot, project: String, fx: FxRegistry? = null) =
        CompositionBuilder.buildFull(s, uriOf, fx = fx, meters = true, liveGrades = true, liveLevel = LiveLevel.provider { project })!!.composition

    private fun draggedClip(s: Snapshot) = s.sequence!!.audio[0].clips.first().id

    /** The export's gains don't move when a clip in it is dragged – with and without effects, base and dissolve pieces. */
    @Test fun anExportReadsNoLiveLevel() {
        for (withFx in listOf(false, true)) {
            val s = snap(withFx)
            val fx = if (withFx) FxRegistry(FakeFx) else null
            val clip = draggedClip(s)
            val comp = export(s, fx)
            assertTrue("the dragged clip has pieces in the export", gains(comp).count { it.first == clip } >= 2)
            val before = gains(comp)
            for (db in listOf(6f, -12f)) {
                LiveLevel.set("p1", clip, db)
                assertEquals("fx=$withFx, $db dB dragged", before, gains(comp))
                // (built while the drag is on, too)
                assertEquals("fx=$withFx, built at $db dB", before, gains(export(s, fx)))
            }
        }
    }

    /** The preview: +6 / −12 dB on the dragged clip alone – every piece of it (base and dissolve), with and without effects. */
    @Test fun thePreviewChangesTheDraggedClipOnly() {
        for (withFx in listOf(false, true)) {
            val s = snap(withFx)
            val fx = if (withFx) FxRegistry(FakeFx) else null
            val clip = draggedClip(s)
            val comp = preview(s, "p1", fx)
            val base = gains(comp)
            assertTrue("the dragged clip has a base and a dissolve piece", base.count { it.first == clip } >= 2)
            assertTrue("another clip is in the mix", base.any { it.first != clip })
            for ((db, factor) in listOf(6f to 1.9953f, -12f to 0.2512f)) {
                LiveLevel.set("p1", clip, db)
                val now = gains(comp)
                for ((i, g) in now.withIndex()) {
                    val want = if (g.first == clip) base[i].second * factor else base[i].second
                    assertEquals("fx=$withFx, $db dB, clip ${g.first}", want, g.second, 1e-3f)
                }
            }
            // let go (or called off): as saved
            LiveLevel.clear()
            assertEquals(base, gains(comp))
        }
    }

    /** A drag in one project is never heard on another project's clip with the same id. */
    @Test fun anotherProjectsDragIsNotHeard() {
        val s = snap()
        val clip = draggedClip(s)
        val comp = preview(s, "new", null)
        val base = gains(comp)
        LiveLevel.set("old", clip, 6f)
        assertEquals(base, gains(comp))
    }

    /**
     * The old path (the continuous mix switched off – the default – or a project it can't play): the track's volume ramps
     * (after the effects) never apply a clip's drag, so it isn't heard twice. (The continuous mix: the level once, before
     * the clip's chain – LivePreviewTest.aDraggedLevelIsHeardOnItsClipAlone.)
     */
    @Test fun theDragIsAppliedOncePerPiece() {
        val s = snap(withFx = true)
        val comp = preview(s, "p1", FxRegistry(FakeFx))
        val clip = draggedClip(s)
        val all = ramps(comp).filter { it.clipId == clip }
        val trackSide = all.filter { !it.appliesClipLevel }.map { it.gainAt(0.05) }
        LiveLevel.set("p1", clip, 6f)
        assertEquals(trackSide, all.filter { !it.appliesClipLevel }.map { it.gainAt(0.05) })
    }
}
