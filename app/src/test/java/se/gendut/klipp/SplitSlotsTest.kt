package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.playable

/** The slots where a drag shows the stills, since the player stands still there: only before the splits a move makes in a clip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SplitSlotsTest {
    @Before fun clean() = TransitionLooks.load(null)
    @After fun cleanAgain() = TransitionLooks.load(null)

    private fun move(effect: String, start: Double, dur: Double, from: Long?, to: Long?) = JSONObject()
        .put("id", 1).put("effect", effect).put("start", start).put("duration", dur)
        .put("from", from ?: JSONObject.NULL).put("to", to ?: JSONObject.NULL).put("reverse", false)

    /** On each track two clips, 0–2 s and 2–6 s (10 and 13 on V1, 110 and 113 on V2), at 25 fps. [tracks]: their transitions, V1 first. */
    private fun plan(vararg tracks: List<JSONObject>): LayerPlan {
        fun clip(id: Long, start: Double, dur: Double) = JSONObject().put("id", id).put("item", 1).put("name", "$id").put("start", start)
            .put("duration", dur).put("sourceIn", 1.0).put("speed", 1.0)
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").put("captions", JSONArray()).put("video", JSONArray(tracks.mapIndexed { i, moves ->
            JSONObject().put("id", 2 + i).put("name", "V${i + 1}").put("enabled", true)
                .put("clips", JSONArray(listOf(clip(10L + 100 * i, 0.0, 2.0), clip(13L + 100 * i, 2.0, 4.0))))
                .put("transitions", JSONArray(moves))
        }))
        return LayerPlanner.plan(Snapshot.parse(o).playable(), transitions = false) { 30.0 }!!
    }
    private fun slotsAt(fps: Double, vararg moves: JSONObject) = ScrubDrive.splitSlots(plan(moves.toList()), fps)
    private fun slots(vararg tracks: List<JSONObject>) = ScrubDrive.splitSlots(plan(*tracks), 25.0)

    /** The measured case is a whip from 2 to 2.8 s; the cut before it is left as it is. */
    @Test fun theLastTwoSlotsBeforeTheSplit() {
        assertEquals(setOf(68L, 69L), slots(listOf(move("whip", 2.0, 0.8, null, 13))))
        assertEquals("before a move out begins", setOf(123L, 124L), slots(listOf(move("push", 5.0, 1.0, 13, null))))
        assertEquals("a split between two frames", setOf(69L, 70L), slots(listOf(move("whip", 2.0, 0.81, null, 13))))
    }

    /** The same time before the split at every rate. Measured at 60 fps over 25 fps material: 161 was shown, none from 162 on. */
    @Test fun asLongBeforeTheSplitAtEveryRate() {
        val whip = move("whip", 2.0, 0.8, null, 13)
        assertEquals((162L..167L).toSet(), slotsAt(60.0, whip))
        assertEquals((162L..167L).toSet(), slotsAt(60000 / 1001.0, whip))
        assertEquals((135L..139L).toSet(), slotsAt(50.0, whip))
        assertEquals((81L..83L).toSet(), slotsAt(30.0, whip))
        assertEquals(setOf(66L, 67L), slotsAt(24.0, whip))
        assertEquals("before a move out", (294L..299L).toSet(), slotsAt(60.0, move("push", 5.0, 1.0, 13, null)))
    }

    /** Never past the piece's own beginning, and two splits close together make one stretch. */
    @Test fun shortPiecesAndSplitsCloseTogether() {
        assertEquals("a move of three frames", (120L..122L).toSet(), slotsAt(60.0, move("whip", 2.0, 0.05, null, 13)))
        assertEquals((231L..242L).toSet(), slotsAt(60.0, move("whip", 2.0, 1.95, null, 13), move("push", 4.05, 1.95, 13, null).put("id", 2)))
    }

    @Test fun nothingElseIsTouched() {
        assertEquals(emptySet<Long>(), slots(emptyList()))
        for (old in listOf("cross_dissolve", "dip_to_white", "dip_to_black"))
            assertEquals(old, emptySet<Long>(), slots(listOf(move(old, 2.0, 0.8, null, 13))))
        assertEquals("between two clips", emptySet<Long>(), slots(listOf(move("whip", 1.5, 1.0, 10, 13))))
        assertEquals("a layer above has a player of its own", emptySet<Long>(), slots(emptyList(), listOf(move("whip", 2.0, 0.8, null, 113))))
        assertEquals(emptySet<Long>(), ScrubDrive.splitSlots(null, 25.0))
    }

    /** Pre-rendered, the move is a file of its own (no clip, no effect): there is nothing to hide. */
    @Test fun aRenderedMoveHasNoSplit() {
        val p = plan(listOf(move("whip", 2.0, 0.8, null, 13)))
        val main = p.layers.last()
        val rendered = main.copy(segs = main.segs.map { if (it.fx != null) it.copy(clip = null, fx = null) else it })
        assertEquals(emptySet<Long>(), ScrubDrive.splitSlots(p.copy(layers = p.layers.dropLast(1) + rendered), 25.0))
    }

    @Test fun onlyAnAdjacentUnrenderedChangeWithinTheSameClipCounts() {
        val p = plan(listOf(move("whip", 2.0, 0.8, null, 13)))
        val main = p.layers.last()
        val first = main.segs.first { it.fx?.edgeMove == true }
        val next = main.segs[main.segs.indexOf(first) + 1]
        val whip = checkNotNull(first.fx)
        fun split(a: Seg, b: Seg) = ScrubDrive.splitSlots(
            p.copy(layers = listOf(main.copy(segs = listOf(a, b)))), 24.0)
        val none = emptySet<Long>()
        assertEquals(setOf(66L, 67L), split(first, next))
        assertEquals(none, split(first.copy(clip = null), next))
        assertEquals(none, split(first, next.copy(clip = null)))
        assertEquals(none, split(first, next.copy(clip = next.clip!!.copy(id = 77))))
        assertEquals(none, split(first, next.copy(start = next.start + 0.25)))
        assertEquals(none, split(first, next.copy(fx = whip)))
        assertEquals(none, split(first.copy(windows = listOf(whip)), next))
        assertEquals(none, split(first, next.copy(windows = listOf(whip))))
        assertEquals(none, ScrubDrive.splitSlots(null, 24.0))
        assertEquals(none, ScrubDrive.splitSlots(p.copy(layers = emptyList()), 24.0))
        assertEquals(none, ScrubDrive.splitSlots(p, 0.0))
    }
}
