package se.gendut.klipp

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.SegSrc

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90BridgePlaybackTest {
    private val fx = ProjectCoverageFixture()
    private val players = K75RealPlayers()
    private val bridge = K75BridgeCalls()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(fx).around(players).around(bridge)

    @After
    fun tearDown() {
        McpBridge.playbackRef = null
    }

    private fun open(name: String, change: (JSONObject) -> Unit = {}) {
        fx.k75Open(name, fx.k75Files(), change)
        McpBridge.attach(fx.state, AppUi(), fx.controller)
    }

    private fun program(): ProgramPlayback =
        players.program().also { McpBridge.playbackRef = it }

    private fun update(playback: ProgramPlayback) {
        fx.state.playhead = 1f
        fx.state.pictureAt = null
        playback.update(fx.controller.snapshot, fx.controller::uriOf, 1.0)
        fx.run { }
    }

    private fun edit(vararg args: Pair<String, Any?>): String {
        val a = k75Json(*args)
        val reply = bridge.onWorker({ fx.run { } }) {
            (K75BridgeCalls.function("appEdit", JSONObject::class.java)
                .invoke(McpBridge, a) as JSONArray).getJSONObject(0).getString("text")
        }
        fx.run { }
        return reply.substringBefore("; magnetic")
    }

    private fun assertPlan(playback: ProgramPlayback): JSONArray {
        val plan = playback.shownPlan
        assertNotNull(plan)
        val layers = JSONObject(edit("op" to "shown_plan")).getJSONArray("layers")
        assertEquals(plan!!.layers.size, layers.length())
        plan.layers.forEachIndexed { i, layer ->
            val json = layers.getJSONObject(i)
            assertEquals(layer.name.toString(), json.getString("name"))
            val segs = json.getJSONArray("segs")
            assertEquals(layer.segs.size, segs.length())
            layer.segs.forEachIndexed { n, sg ->
                val j = segs.getJSONObject(n)
                assertEquals(sg.src.item, j.getLong("item"))
                assertEquals(sg.clip?.id ?: -1L, j.getLong("clip"))
                assertEquals(sg.start, j.getDouble("start"), 1e-8)
                assertEquals(sg.dur, j.getDouble("dur"), 1e-8)
                assertEquals(sg.cut, j.getBoolean("cut"))
                assertEquals((sg.src as? SegSrc.Media)?.srcIn ?: -1.0, j.getDouble("srcIn"), 1e-8)
            }
        }
        return layers
    }

    @Test
    fun noPlanBeforeUpdate() {
        open("before")
        program()
        assertEquals("none", edit("op" to "shown_plan"))
    }

    @Test
    fun planMatchesShownPlanAfterUpdate() {
        open("after")
        val playback = program()
        update(playback)
        assertPlan(playback)
        assertTrue(playback.shownPlan!!.layers.any { layer ->
            layer.segs.count { it.src is SegSrc.Media } >= 2
        })
    }

    @Test
    fun aFreezeFrameIsNotReportedAsMovingMedia() {
        open("still") { film -> film.k75Clips("video").getJSONObject(1).put("hold", 1.0) }
        val playback = program()
        update(playback)
        assertPlan(playback)
        assertTrue(playback.shownPlan!!.layers.flatMap { it.segs }.any { it.src is SegSrc.Still && it.clip?.id == 101L })
    }

    @Test
    fun scrubBlockSetsAndResetsDeadline() {
        open("scrub")
        val playback = program()
        for (seconds in listOf(2, 0)) {
            val before = SystemClock.uptimeMillis()
            assertEquals("done", edit("op" to "scrub_block", "delta" to seconds))
            val after = SystemClock.uptimeMillis()
            val millis = seconds * 1000L
            assertTrue(playback.blockReceiptsUntil in (before + millis)..(after + millis))
        }
    }

    @Test
    fun missingPlaybackIsHarmless() {
        open("missing")
        McpBridge.playbackRef = null
        assertEquals("none", edit("op" to "shown_plan"))
        assertEquals("done", edit("op" to "scrub_block", "delta" to 1))
    }
}
