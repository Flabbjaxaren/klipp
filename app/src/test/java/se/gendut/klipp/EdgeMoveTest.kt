package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.MotionMatrix
import se.gendut.klipp.engine.PlaybackKey
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.SegFx
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.StackCover
import se.gendut.klipp.engine.TransitionFxEffect
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.TransitionType

/** Whip, push, zoom … on a clip's own start or end, with nothing on the other side: the geometry and every path to the picture. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class EdgeMoveTest {
    @Before fun clean() = TransitionLooks.load(null)
    @After fun cleanAgain() = TransitionLooks.load(null)

    private val uriOf: (Long) -> Uri? = { id -> Uri.parse("file:///media/$id.mp4") }

    private fun into(type: TransitionType, reverse: Boolean = false, len: Double = 2.0) = SegFx(type, true, false, 10.0, 10.0 + len, 10.0, reverse, fade = true)
    private fun out(type: TransitionType, reverse: Boolean = false, len: Double = 2.0) = SegFx(type, false, false, 10.0, 10.0 + len, 10.0 + len, reverse, fade = true)

    private fun clip(id: Long, start: Double, dur: Double) = JSONObject().put("id", id).put("item", 1).put("name", "$id").put("start", start)
        .put("duration", dur).put("sourceIn", 1.0).put("speed", 1.0).put("scale", 100.0).put("opacity", 100.0).put("x", 640.0).put("y", 360.0)

    private fun fade(id: Long, effect: String, start: Double, dur: Double, from: Long?, to: Long?, reverse: Boolean = false) = JSONObject()
        .put("id", id).put("effect", effect).put("start", start).put("duration", dur).put("from", from ?: JSONObject.NULL).put("to", to ?: JSONObject.NULL).put("reverse", reverse)

    /** V1: clips 10 (0–3 s) and 13 (3–6 s) that meet, with [v1]'s fades. V2: clip 20 (1–5 s) with [v2]'s, when given. */
    private fun snap(v1: List<JSONObject>, v2: List<JSONObject>? = null, change: (JSONObject) -> Unit = {}): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val q = o.getJSONObject("sequence").put("captions", JSONArray())
        fun track(id: Long, clips: List<JSONObject>, fades: List<JSONObject>) = JSONObject().put("id", id).put("name", "Video $id").put("enabled", true)
            .put("clips", JSONArray(clips)).put("transitions", JSONArray(fades))
        q.put("video", JSONArray(listOfNotNull(track(2, listOf(clip(10, 0.0, 3.0).also(change), clip(13, 3.0, 3.0)), v1), v2?.let { track(3, listOf(clip(20, 1.0, 4.0)), it) })))
        return Snapshot.parse(o)
    }

    // ---------------------------------------------------------------- the geometry

    @Test fun everyMoveRestsAtTheClipsSideAndFillsTheWholeLength() {
        for (type in TransitionType.EDGE_MOVES) for (len in listOf(0.1, 0.2, 1.0, 3.0)) {
            val a = into(type, len = len); val b = out(type, len = len)
            val end = a.at(10.0 + len); val start = b.at(10.0)
            // exactly still, no smear left
            assertTrue("$type in, $len s, at rest: $end", end.identity)
            assertTrue("$type out, $len s, from rest: $start", start.identity)
            // and no jump there: a thousandth of the length from its rest the move is next to nothing
            for (g in listOf(a.at(10.0 + len * 0.999), b.at(10.0 + len * 0.001))) {
                val most = listOf(g.dx, g.dy, g.turn, g.scale - 1f, g.leak, g.blurX, g.blurY, g.blurZoom, g.blurTurn).maxOf { kotlin.math.abs(it) }
                assertTrue("$type, $len s, beside its rest: $g", most < 5e-3f)
            }
            // the first and the last tenth both do something: the move is not squeezed into a part of the length
            assertFalse("$type in, early", a.at(10.0 + len * 0.05).identity)
            assertFalse("$type out, late", b.at(10.0 + len * 0.95).identity)
            // no value is lost on the way, a hair outside the edges included
            for (k in -1..101) for (fx in listOf(a, b)) fx.at(10.0 + len * k / 100).let { g ->
                assertTrue("$type at $k %: $g", listOf(g.dx, g.dy, g.scale, g.turn, g.leak, g.drift, g.blurX, g.blurY, g.blurZoom, g.blurTurn).all { it.isFinite() } && g.scale > 0f)
            }
        }
    }

    @Test fun aPushGoesTheWholeWayInBothDirections() {
        assertEquals(1f, into(TransitionType.PUSH).at(10.0).dx, 1e-3f)
        assertEquals(-1f, into(TransitionType.PUSH, reverse = true).at(10.0).dx, 1e-3f)
        assertEquals(-1f, out(TransitionType.PUSH).at(12.0).dx, 1e-3f)
        assertEquals(1f, out(TransitionType.PUSH, reverse = true).at(12.0).dx, 1e-3f)
        assertFalse("what is below shows beside it", into(TransitionType.PUSH).at(10.1).mirror)
    }

    @Test fun aWhipOnOneEdgeIsItsPartOfTheWhipStretchedOverTheLength() {
        // the in part of a whole whip takes 0.362 of its 0.5 s: alone, 0.362 s long, it is that part exactly
        val whole = SegFx(TransitionType.WHIP, true, false, 10.0 - 0.138, 10.362, 10.0, false)
        val alone = into(TransitionType.WHIP, len = 0.362)
        for (t in listOf(10.0, 10.05, 10.2, 10.36)) {
            assertEquals(whole.at(t).dx, alone.at(t).dx, 1e-4f)
            assertEquals(whole.at(t).blurX, alone.at(t).blurX, 1e-4f)
        }
        // twice as long: the same move at half the pace
        assertEquals(alone.at(10.1).dx, into(TransitionType.WHIP, len = 0.724).at(10.2).dx, 1e-4f)
    }

    @Test fun betweenTwoClipsNothingHasChanged() {
        fun fx(type: TransitionType, incoming: Boolean) = SegFx(type, incoming, false, 2.0, 4.0, 3.0, false)
        assertEquals(-SegFx.THROWN, fx(TransitionType.PUSH, false).at(3.0).dx, 1e-4f)
        assertEquals(1f, fx(TransitionType.LIGHT_LEAK, true).at(3.0).leak, 1e-3f)
        // the turn keeps its own ease, with the trace of speed it has always ended with
        assertEquals(SegFx.ROTATE_IN * (0.02f / 0.69f) * SegFx.SHUTTER_S * 320f / 360f * SegFx.BASE_BLUR, fx(TransitionType.ROTATE, true).at(4.0).blurTurn, 1e-5f)
        assertFalse(TransitionType.EDGE_MOVES.any { it in TransitionType.FADES })
        assertEquals(TransitionType.entries.toSet(), (TransitionType.EDGE_MOVES + TransitionType.FADES).toSet())
    }

    // ---------------------------------------------------------------- the plan

    @Test fun clipsThatMeetEachHaveTheirOwnMove() {
        TransitionLooks.setBlur(null, 13, 2f)
        val s = snap(listOf(fade(1, "push", 2.0, 1.0, 10, null, reverse = true), fade(2, "whip", 3.0, 0.8, null, 13)))
        val full = LayerPlanner.plan(s) { 30.0 }!!
        // playback (transitions as cuts) and the export: the same pieces, nothing between the clips
        assertEquals(full.layers, LayerPlanner.plan(s, transitions = false) { 30.0 }!!.layers)
        val segs = full.layers.single().segs
        assertEquals(listOf(0.0, 2.0, 3.0, 3.8), segs.map { it.start })
        assertTrue(segs.none { it.ramp != null || it.windows.isNotEmpty() })
        assertEquals(SegFx(TransitionType.PUSH, false, false, 2.0, 3.0, 3.0, true, fade = true), segs[1].fx)
        assertEquals(SegFx(TransitionType.WHIP, true, false, 3.0, 3.8, 3.0, false, 2f, fade = true), segs[2].fx)
        assertNull(segs[0].fx); assertNull(segs[3].fx)
        assertTrue(full.blackFades.isEmpty())
    }

    @Test fun theOldFadesAreAsTheyWere() {
        val black = LayerPlanner.plan(snap(listOf(fade(1, "cross_dissolve", 0.0, 1.0, null, 10)))) { 30.0 }!!
        assertNull(black.layers.single().segs.first().fx)
        assertEquals(1, black.blackFades.size)
        // (a direction or a blur saved with them never counted, and must not change their render's key)
        TransitionLooks.setBlur(null, 10, 2f)
        for ((effect, type) in listOf("dip_to_white" to TransitionType.DIP_WHITE, "dip_to_black" to TransitionType.DIP_BLACK)) {
            val fx = LayerPlanner.plan(snap(listOf(fade(1, effect, 0.0, 1.0, null, 10, reverse = true)))) { 30.0 }!!.layers.single().segs.first().fx
            assertEquals(SegFx(type, true, false, 0.0, 1.0, 0.0, false, fade = true), fx)
        }
    }

    @Test fun whatLiesBelowIsKeptWhileTheClipMoves() {
        val s = snap(emptyList(), listOf(fade(1, "push", 1.0, 1.0, null, 20), fade(2, "whip", 4.0, 1.0, 20, null)))
        val plan = LayerPlanner.plan(s, transitions = false) { 30.0 }!!
        val played = StackCover.flatten(plan, 25.0, { StackCover.Picture(1280, 720) }, { null })
        val upper = played.layers.dropLast(1).flatMap { it.segs }
        assertEquals(listOf(1.0 to 2.0, 4.0 to 5.0), upper.filter { it.fx != null }.map { it.start to it.end })
        // V1 plays under both moves; between them V2 covers it
        val base = played.layers.last()
        for (t in listOf(1.0, 1.5, 1.99, 4.0, 4.5, 4.99)) assertTrue("V1 at $t", base.at(t)?.clip?.id in setOf(10L, 13L))
        assertEquals(20L, base.at(3.0)?.clip?.id)
    }

    // ---------------------------------------------------------------- the render cache and playback

    @Test fun theMovesDirectionAndBlurAreInTheRendersKey() {
        fun hashes(effect: String, reverse: Boolean = false) = RenderCache.chunks(LayerPlanner.plan(snap(listOf(fade(1, effect, 0.0, 1.0, null, 10, reverse)))) { 30.0 }!!, { null }, uriOf, 25.0, 720)
        val whip = hashes("whip")
        assertEquals("the move is a piece of its own", listOf(0.0, 1.0), whip.take(2).map { it.a })
        assertTrue(whip[0].heavy)
        assertNotEquals(whip[0].hash, hashes("roll")[0].hash)
        assertNotEquals(whip[0].hash, hashes("whip", reverse = true)[0].hash)
        TransitionLooks.setBlur(null, 10, 2f)
        val blurred = hashes("whip")
        assertNotEquals(whip[0].hash, blurred[0].hash)
        assertEquals("the rest of the clip keeps its file", whip.drop(1).map { it.hash }, blurred.drop(1).map { it.hash })
    }

    @Test fun anotherBlurOnAnEdgeRebuildsPlayback() {
        fun key(s: Snapshot) = PlaybackKey.timeline(s, "") { it }
        val edge = snap(listOf(fade(1, "whip", 0.0, 1.0, null, 10)))
        val before = key(edge)
        TransitionLooks.setBlur(null, 10, 2f)
        assertNotEquals(before, key(edge))
        TransitionLooks.setBlur(null, 10, 1f)
        assertEquals(before, key(edge))
    }

    @Test fun withoutTheScreensShaderAnUpperLayersMoveIsRendered() {
        val s = snap(listOf(fade(1, "whip", 0.0, 1.0, null, 10)), listOf(fade(2, "push", 1.0, 1.0, null, 20), fade(3, "dip_to_white", 4.0, 1.0, 20, null)))
        assertEquals(emptyList<Any>(), RenderCache.transitionWindows(s, edges = false))
        // (not the lowest track's: the main player draws it; the old fades play as before)
        assertEquals(listOf(1.0..2.0), RenderCache.transitionWindows(s, edges = true))
    }

    // ---------------------------------------------------------------- the picture

    /** The order of the clip's effects: the move comes before the clip's own place, as when the compositor places it. */
    @Test fun theMoveComesBeforeTheClipsOwnPlace() {
        fun effects(effect: String): List<Any> {
            val s = snap(listOf(fade(1, effect, 0.0, 1.0, null, 10))) { it.put("scale", 50.0).put("x", 320.0) }
            val c = CompositionBuilder.buildFull(s, uriOf, forceSingle = true, transitions = false)!!.composition
            return c.sequences.first().editedMediaItems.first().effects.videoEffects
        }
        fun List<Any>.move() = indexOfFirst { it is TransitionFxEffect }
        fun List<Any>.place() = indexOfFirst { it is MotionMatrix }
        effects("push").let { l -> assertTrue("$l", l.move() in 1 until l.place()) }
        effects("dip_to_white").let { l -> assertTrue("as before: $l", l.place() in 1 until l.move()) }
    }

    /** Cropped, masked and keyed-away pixels keep their color in the export's texture: the smear must not bring it back. */
    @Test fun theExportsSmearLeavesOutWhatIsCutAway() {
        val loop = TransitionFxEffect.FRAGMENT_BLUR.substringAfter("for (int i = 0; i < 32; i++)").substringBefore("color /= wsum")
        assertTrue(loop, "color += w * (s.a > 0.0 ? s.rgb : vec3(0.0));" in loop)
        assertFalse("no sample's color is taken without its alpha", Regex("""texture2D\(.*\)\.rgb""").containsMatchIn(loop))
    }

    /** Without the screen's shader the moved layer is clipped to the clip's own frame, where that lay before the move. */
    @Test fun aMovedLayerStaysInsideItsClipsFrame() {
        val size = androidx.compose.ui.geometry.Size(320f, 180f)
        fun bounds(g: se.gendut.klipp.engine.Geom) = MovedFrameShape(g, 320f, 180f)
            .createOutline(size, androidx.compose.ui.unit.LayoutDirection.Ltr, androidx.compose.ui.unit.Density(1f)).bounds
        // a quarter of the width to the right: the layer's last quarter would lie outside
        bounds(se.gendut.klipp.engine.Geom(dx = 0.25f)).let { b -> assertEquals(-80f, b.left, 1e-2f); assertEquals(240f, b.right, 1e-2f); assertEquals(180f, b.bottom, 1e-2f) }
        // twice as large: the middle half of it
        bounds(se.gendut.klipp.engine.Geom(scale = 2f)).let { b -> assertEquals(80f, b.left, 1e-2f); assertEquals(240f, b.right, 1e-2f); assertEquals(45f, b.top, 1e-2f) }
        // a quarter turn clockwise and a quarter of the width to the right: the frame as the turned layer sees it
        bounds(se.gendut.klipp.engine.Geom(dx = 0.25f, turn = (Math.PI / 2).toFloat())).let { b ->
            assertEquals(70f, b.left, 1e-2f); assertEquals(250f, b.right, 1e-2f)
            assertEquals(10f, b.top, 1e-2f); assertEquals(330f, b.bottom, 1e-2f)
        }
    }

    /** The upper layers' shader takes every value a fade has (a uniform it lacks throws). */
    @Test fun theScreensShaderTakesEveryFade() {
        val shader = TransitionBlurApi33()
        for (type in TransitionType.EDGE_MOVES + TransitionType.DIP_WHITE + TransitionType.DIP_BLACK) shader.effect(1280f, 720f, into(type).at(10.3))
    }
}
