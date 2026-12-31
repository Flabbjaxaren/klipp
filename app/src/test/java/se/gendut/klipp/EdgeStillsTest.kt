package se.gendut.klipp

import android.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.SegFx
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.TransitionType
import se.gendut.klipp.engine.playable

private fun edge(id: Long, effect: String, start: Double, dur: Double, from: Long?, to: Long?, reverse: Boolean = false) = JSONObject()
    .put("id", id).put("effect", effect).put("start", start).put("duration", dur).put("from", from ?: JSONObject.NULL).put("to", to ?: JSONObject.NULL).put("reverse", reverse)

/** The moves on a clip's own start or end, on the stills shown while the finger moves: the same as the export's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EdgeStillsTest {
    @Before fun clean() = TransitionLooks.load(null)
    @After fun cleanAgain() = TransitionLooks.load(null)

    /** V1: clips 10 (0–3 s) and 13 (3–6 s). */
    private fun snap(vararg fades: JSONObject): Snapshot {
        fun clip(id: Long, start: Double) = JSONObject().put("id", id).put("item", 1).put("name", "$id").put("start", start)
            .put("duration", 3.0).put("sourceIn", 1.0).put("speed", 1.0)
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").put("captions", JSONArray()).put("video", JSONArray(listOf(
            JSONObject().put("id", 2).put("name", "Video").put("enabled", true)
                .put("clips", JSONArray(listOf(clip(10, 0.0), clip(13, 3.0)))).put("transitions", JSONArray(fades.toList())))))
        return Snapshot.parse(o)
    }

    @Test fun theStillsMoveAsTheExport() {
        TransitionLooks.setBlur(null, 13, 2f)
        val s = snap(edge(1, "push", 2.0, 1.0, 10, null, reverse = true), edge(2, "whip", 3.0, 0.8, null, 13))
        val export = LayerPlanner.plan(s) { 30.0 }!!.layers.single()
        val stills = EdgeStills.segs(s.playable())
        for ((t, id) in listOf(2.0 to 10L, 2.4 to 10L, 2.96 to 10L, 3.0 to 13L, 3.2 to 13L, 3.76 to 13L))
            assertEquals("at $t", export.at(t)!!.geomAt(t)?.takeUnless { it.identity }, EdgeStills.geomAt(stills[id], t, 25.0))
        assertNull(EdgeStills.geomAt(stills[10], 1.0, 25.0))
        assertNull(EdgeStills.geomAt(stills[13], 4.0, 25.0))
    }

    @Test fun theOldFadesAndTransitionsStayOffTheStills() {
        val s = snap(edge(1, "dip_to_white", 0.0, 1.0, null, 10), edge(2, "whip", 2.5, 1.0, 10, 13), edge(3, "cross_dissolve", 5.0, 1.0, 13, null))
        assertTrue(EdgeStills.segs(s.playable()).isEmpty())
    }

    /** The track whose cut-away parts are made black: a hidden or empty one under it doesn't count, the one above isn't it. */
    @Test fun theLowestTrackIsTheExportsLowestLayer() {
        val s = snap()
        val q = s.sequence!!
        val v = q.video.single()
        val all = s.copy(sequence = q.copy(video = listOf(
            v.copy(id = 21, name = "hidden", enabled = false), v.copy(id = 22, name = "empty", clips = emptyList()),
            v.copy(id = 23, name = "lowest"), v.copy(id = 24, name = "above"))))
        assertEquals("lowest", LayerPlanner.plan(all) { 30.0 }!!.layers.last().name)
        assertEquals("lowest", EdgeStills.base(all.playable().sequence!!)?.name)
    }

    @Test fun onlyTheFrameAtTheEdgeReachesOutsideTheClip() {
        val segs = EdgeStills.segs(snap(edge(1, "push", 3.0, 1.0, null, 13), edge(2, "push", 5.0, 1.0, 13, null)).playable())[13]
        // a clip that starts a hair after the frame's time: from its beginning
        assertEquals(1f, EdgeStills.geomAt(segs, 2.99, 25.0)!!.dx, 1e-3f)
        // dragged with the playhead elsewhere it lies still, not outside the frame
        assertNull(EdgeStills.geomAt(segs, 2.9, 25.0))
        assertNull(EdgeStills.geomAt(segs, 6.0, 25.0))
        assertNotNull(EdgeStills.geomAt(segs, 5.96, 25.0))
    }
}

/** The move on the monitor, without the screen's shader (Android 12 and earlier): beside the moved picture lies the clip below. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [ProjectCoverageEngineShadow::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
class EdgeStillsPictureTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    @Test fun aPushedPictureLeavesTheClipBelowInSight() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.BLUE)),
            listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0))) { q ->
            q.getJSONArray("video").getJSONObject(1).put("transitions", JSONArray(listOf(edge(1, "push", 2.0, 1.0, 102, null))))
        }
        stage.show { LivePreview(p.controller, p.state) }
        p.state.scrubbing = true
        p.state.playhead = 1.6f
        stage.untilColor(Color.BLUE, 0.95f)
        p.state.playhead = 2.6f
        val right = 1f + SegFx(TransitionType.PUSH, false, false, 2.0, 3.0, 3.0, false, fade = true).at(2.6).dx
        assertTrue("$right", right in 0.2f..0.9f)
        stage.untilColor(Color.RED, right + 0.05f)
        stage.assertColor("the moved picture", Color.BLUE, right - 0.05f)
        p.state.playhead = 1.6f
        stage.untilColor(Color.BLUE, 0.95f)
    }

    /** Only the lowest layer's cropped-away part is black under its move: through a layer above, the clip below shows there. */
    @Test fun aCroppedLayerAboveStaysClearWhileItMoves() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.BLUE)),
            listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0))) { q ->
            q.getJSONArray("video").getJSONObject(1).put("transitions", JSONArray(listOf(edge(1, "push", 2.0, 1.0, 102, null))))
        }
        // its right half is left
        val gs = GradeState()
        gs.set(102, ClipGrade(layer = LayerFx(crop = LayerMask(cx = 0.75f, cy = 0.5f, w = 0.5f, h = 1f, feather = 0f))), record = false)
        stage.show { LivePreview(p.controller, p.state, gs = gs) }
        p.state.scrubbing = true
        p.state.playhead = 1.6f
        stage.untilColor(Color.BLUE, 0.95f)
        // a frame where the picture's right edge has come a little way in
        val push = SegFx(TransitionType.PUSH, false, false, 2.0, 3.0, 3.0, false, fade = true)
        val t = (51..74).map { it / 25.0 }.first { 1f + push.at(it).dx in 0.65f..0.9f }
        val right = 1f + push.at(t).dx
        p.state.playhead = t.toFloat()
        stage.untilColor(Color.RED, right + 0.05f)
        stage.assertColor("what is left of the moved picture", Color.BLUE, right - 0.05f)
        stage.assertColor("the part cropped away", Color.RED, right - 0.6f)
    }

    /** A clip scrubbed into has no still at first (the preview returns early then): the moves are not planned again for it. */
    @Test fun scrubbingPlansTheMovesOnce() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.BLUE)),
            listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 2.0))) { q ->
            q.getJSONArray("video").getJSONObject(0).put("transitions", JSONArray(listOf(edge(1, "push", 3.0, 1.0, 101, null))))
        }
        stage.show { LivePreview(p.controller, p.state) }
        p.state.scrubbing = true
        p.state.playhead = 0.5f
        stage.untilColor(Color.RED)
        LayerPlanner.planCalls.set(0)
        for (t in listOf(2.5f, 0.6f, 2.6f)) {
            p.state.playhead = t
            stage.untilColor(if (t < 2f) Color.RED else Color.BLUE)
        }
        assertEquals(0, LayerPlanner.planCalls.get())
    }

    /** The blur's slider: not a plan for each step, and always one with the value it ends on. */
    @Test fun theBlurSliderPlansOnceItRests() {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg")), listOf(stage.clip(100, 1, 0.0, 4.0))) { q ->
            q.getJSONArray("video").getJSONObject(0).put("transitions", JSONArray(listOf(edge(1, "whip", 0.0, 1.0, null, 100))))
        }
        var plan: se.gendut.klipp.engine.LayerPlan? = null
        val other = androidx.compose.runtime.mutableIntStateOf(0)
        rule.mainClock.autoAdvance = false
        rule.setContent { plan = rememberPreviewPlan(p.controller, p.state, { null }, other.intValue) }
        fun blur() = plan!!.layers.last().segs.first { it.fx != null }.fx!!.blur
        fun pass(ms: Long) { rule.waitForIdle(); rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }
        fun drag(v: Float) = rule.runOnIdle { TransitionLooks.setBlur(null, 100, v) }
        try {
            pass(1000)
            assertEquals(1f, blur(), 0f)
            LayerPlanner.planCalls.set(0)
            for (v in listOf(1.2f, 1.5f, 1.8f, 2f)) { drag(v); pass(60) }
            assertEquals("while it is dragged", 0, LayerPlanner.planCalls.get())
            pass(600)
            assertEquals(2f, blur(), 0f)
            // planned for another reason in the middle of a drag that then goes back to where it began
            drag(3f); pass(60)
            rule.runOnIdle { other.intValue++ }; pass(60)
            assertEquals(3f, blur(), 0f)
            drag(2f); pass(600)
            assertEquals(2f, blur(), 0f)
        } finally { TransitionLooks.load(null) }
    }
}
