package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.CutSeek
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.PlaybackPlans
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Snapshot
import java.util.IdentityHashMap

/**
 * Playback's update plans each thing once (PlaybackPlans): the plan with the transitions for the pre-render chunks, the
 * plan with the transitions as cuts for both the paused seeks' cuts and the build, and each chunk's readiness (a file
 * check) once – and what it plays is what the separate steps made before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackPlanReuseTest {
    /** Item 3 has no file: the layer holding only its clips is left out. */
    private val uriOf: (Long) -> Uri? = { id -> if (id == 3L) null else Uri.parse("file:///media/$id.mp4") }
    private val videoUri: (Long) -> Uri? = { id -> uriOf(id)?.let { se.gendut.klipp.engine.Proxies.videoUri(it) } }

    private fun clip(id: Long, item: Long, start: Double, dur: Double, enabled: Boolean = true) = JSONObject()
        .put("id", id).put("item", item).put("start", start).put("duration", dur).put("sourceIn", 1.0).put("speed", 1.0)
        .put("name", "c$id").put("opacity", 100.0).put("rotation", 0.0).put("scale", 100.0).put("x", 640.0).put("y", 360.0)
        .put("enabled", enabled)

    private fun track(id: Long, clips: List<JSONObject>, transitions: List<JSONObject> = emptyList()) = JSONObject()
        .put("id", id).put("name", "V$id").put("enabled", true).put("locked", false).put("muted", false).put("solo", false)
        .put("pan", 0.0).put("volumeDb", 0.0).put("clips", JSONArray(clips)).put("transitions", JSONArray(transitions))

    private fun transition(id: Long, from: Long, to: Long, at: Double, effect: String) = JSONObject()
        .put("id", id).put("from", from).put("to", to).put("start", at - 0.4).put("duration", 0.8).put("effect", effect)

    /**
     * 20 clips of 2 s on V1 with three transitions (a dissolve, a dip, a push) and a disabled clip; four upper tracks
     * overlapping at 10–14 s (more than the live players carry: RenderCache.liveLanes), and one with only clips of a
     * missing file.
     */
    private fun snap(): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val media = JSONArray()
        for (id in 1L..3L) media.put(JSONObject().put("id", id).put("name", "m$id.mp4").put("path", "/media/$id.mp4").put("duration", 10.0)
            .put("fps", 25.0).put("hasAudio", false).put("hasVideo", true).put("width", 1280).put("height", 720).put("codec", "H.264"))
        o.put("media", media)
        val v1 = (0 until 20).map { i -> clip(100L + i, if (i % 2 == 0) 1L else 2L, i * 2.0, 2.0, enabled = i != 15) }
        val x = listOf(transition(200, 102, 103, 6.0, "cross_dissolve"), transition(201, 108, 109, 18.0, "dip_to_black"), transition(202, 112, 113, 26.0, "push"))
        val uppers = (0 until 4).map { k ->
            track(3L + k, listOfNotNull(clip(300L + k, 1, 10.0 + k * 0.25, 4.0), if (k == 0) clip(310, 2, 30.0, 2.0) else null))
        }
        val missing = track(7, listOf(clip(400, 3, 2.0, 2.0), clip(401, 3, 20.0, 2.0)))
        val q = o.getJSONObject("sequence")
        q.put("duration", 40.0).put("captions", JSONArray()).put("audio", JSONArray())
        // tracks bottom to top
        q.put("video", JSONArray(listOf(track(2, v1, x)) + uppers + missing))
        return Snapshot.parse(o)
    }

    /** Some chunks ready: the dissolve's all over, the push's only in part (it stays a cut), the overload's. */
    private fun readyOf(chunks: List<RenderCache.Chunk>): (RenderCache.Chunk) -> Boolean {
        fun over(c: RenderCache.Chunk, a: Double, b: Double) = c.a < b - 1e-6 && c.b > a + 1e-6
        val push = chunks.filter { over(it, 25.6, 26.4) }
        val ready = chunks.filter { over(it, 5.6, 6.4) || over(it, 10.0, 14.75) }.toMutableList()
        if (push.size > 1) ready += push.first()
        val set = ready.map { it.hash }.toSet()
        return { c -> c.hash in set }
    }

    @Test fun oneUpdatePlansTheCutsOnceAndAsksEachChunkOnce() {
        val s = snap()
        val chunks0 = PlaybackPlans.of(s, uriOf, videoUri, emptyMap()) { false }.chunks
        assertTrue(chunks0.size > 5)
        val base = readyOf(chunks0)
        val asked = IdentityHashMap<RenderCache.Chunk, Int>()
        val counting = { c: RenderCache.Chunk -> asked[c] = (asked[c] ?: 0) + 1; base(c) }

        LayerPlanner.planCalls.set(0)
        val plans = PlaybackPlans.of(s, uriOf, videoUri, emptyMap(), counting)
        val built = CompositionBuilder.buildFull(s, uriOf, forceSingle = true, videoUriOf = videoUri, liveGrades = true,
            planTransform = plans::transform, transitions = false, planned = plans.planned)
        assertNotNull(built)
        // one plan with the transitions (the chunks), one with them as cuts (the cuts, the key and the build)
        assertEquals(2, LayerPlanner.planCalls.get())
        assertEquals(1, asked.values.max())
    }

    @Test fun whatPlaysIsWhatTheSeparateStepsMade() {
        val s = snap()
        val first = PlaybackPlans.of(s, uriOf, videoUri, emptyMap()) { false }
        val ready = readyOf(first.chunks)
        val plans = PlaybackPlans.of(s, uriOf, videoUri, emptyMap(), ready)
        val chunks = plans.chunks
        val windows = RenderCache.transitionWindows(s)
        assertEquals(chunks.map { it.hash }, first.chunks.map { it.hash })
        assertEquals(windows, plans.windows)
        // the cuts plan as playback made it for its cuts before (CompositionBuilder.playPlan's steps)
        val separate = RenderCache.playPlan(CompositionBuilder.previewPlan(s, uriOf, transitions = false)!!, chunks, windows, s.fps, ready)
        assertEquals(separate, plans.play)
        assertTrue(plans.play!!.rendered.isNotEmpty())
        assertArrayEquals(CutSeek.cutsOf(separate.layers.lastOrNull()), plans.cuts, 0.0)
        assertEquals(RenderCache.usedFiles(RenderCache.playable(chunks, windows, ready), ready), plans.usedFiles)
        // the missing file's layer is left out, the overload packed into the live lanes
        assertTrue(plans.play!!.layers.none { l -> l.segs.any { it.src.item == 3L } })
        assertTrue(plans.play!!.layers.size - 1 <= RenderCache.liveUpperLayers)

        // the build with the plan given and the build planning itself: the same plan and the same composition
        fun build(reuse: Boolean) = CompositionBuilder.buildFull(s, uriOf, forceSingle = true, videoUriOf = videoUri, liveGrades = true,
            planTransform = if (reuse) plans::transform else { p -> RenderCache.playPlan(p, chunks, windows, s.fps, ready) },
            transitions = false, planned = if (reuse) plans.planned else null)!!
        val a = build(true)
        val b = build(false)
        assertEquals(b.plan, a.plan)
        assertEquals(b.multi, a.multi)
        fun items(x: CompositionBuilder.Built) = x.composition.sequences.map { q ->
            q.editedMediaItems.map { listOf(it.mediaItem.localConfiguration?.uri, it.mediaItem.clippingConfiguration.startPositionUs, it.mediaItem.clippingConfiguration.endPositionUs, it.durationUs) }
        }
        assertEquals(items(b), items(a))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aPlannedSnapshotIsForTheWholeTimeline() {
        val s = snap()
        val planned = CompositionBuilder.planned(s, uriOf, videoUri, transitions = false)
        CompositionBuilder.buildFull(s, uriOf, videoUriOf = videoUri, transitions = false, range = 0.0..4.0, planned = planned)
    }
}
