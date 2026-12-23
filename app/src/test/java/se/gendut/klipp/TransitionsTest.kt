package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Mask
import se.gendut.klipp.engine.SegFx
import se.gendut.klipp.engine.WhipCurve
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TransitionType

/** The transitions: the geometry per piece and how they end up in the video layers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransitionsTest {
    private fun fx(type: TransitionType, incoming: Boolean, over: Boolean, reverse: Boolean = false) = SegFx(type, incoming, over, 2.0, 4.0, 3.0, reverse)

    @Test fun pushMovesBothClipsTogetherAndEndsInPlace() {
        assertEquals(1f, fx(TransitionType.PUSH, true, true).at(2.0).dx, 1e-6f)
        // at the edit point most of the way gone; the rest is a long soft landing
        assertEquals(1f - SegFx.THROWN, fx(TransitionType.PUSH, true, true).at(3.0).dx, 1e-4f)
        assertEquals(-SegFx.THROWN, fx(TransitionType.PUSH, false, false).at(3.0).dx, 1e-4f)
        assertEquals(0f, fx(TransitionType.PUSH, true, false).at(4.0).dx, 1e-6f)
        assertEquals(SegFx.THROWN - 1f, fx(TransitionType.PUSH, true, true, reverse = true).at(3.0).dx, 1e-4f)
    }

    @Test fun dipsReachTheColourAtTheCutSlowlyAndLeaveItAtOnce() {
        val dip = fx(TransitionType.DIP_WHITE, false, false)
        assertEquals(0f, dip.at(2.0).tint, 1e-6f); assertEquals(1f, dip.at(3.0).tint, 1e-3f)
        // halfway in: still mostly picture; halfway out: more than half the color already gone
        assertTrue(dip.at(2.5).tint < 0.25f)
        assertTrue(fx(TransitionType.DIP_WHITE, true, false).at(3.5).tint < 0.45f)
        assertEquals(0f, fx(TransitionType.DIP_WHITE, true, false).at(4.0).tint, 1e-3f)
        assertTrue(dip.at(3.0).tintWhite)
        assertFalse(fx(TransitionType.DIP_BLACK, true, true).visible)
    }

    @Test fun zoomGoesInToTheCutAndOutAgain() {
        val out = fx(TransitionType.ZOOM, false, false); val inc = fx(TransitionType.ZOOM, true, false)
        assertEquals(1f, out.at(2.0).scale, 1e-6f)
        assertEquals(kotlin.math.exp(SegFx.ZOOM_OUT), out.at(2.999).scale, 0.02f)
        assertEquals(kotlin.math.exp(-SegFx.ZOOM_IN), inc.at(3.0).scale, 0.02f)
        assertEquals(1f, inc.at(4.0).scale, 1e-6f)
        assertTrue(out.at(2.5).scale < out.at(2.8).scale)
        assertFalse(fx(TransitionType.ZOOM, true, true).visible)
        assertEquals(TransitionType.ZOOM, TransitionType.of("cross_zoom"))
    }

    private fun fxSnap(effect: String, reverse: Boolean = false): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val tr = o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("transitions").getJSONObject(0)
        tr.put("effect", effect).put("reverse", reverse)
        return Snapshot.parse(o)
    }

    @Test fun crossDissolveIsUnchanged() {
        val plan = LayerPlanner.plan(fxSnap("cross_dissolve")) { 30.0 }!!
        assertTrue(plan.layers.first().segs.all { it.fx == null && it.ramp != null })
        assertTrue(plan.layers.last().segs.all { it.fx == null })
    }

    @Test fun pushGivesBothClipsTheirRoleWithoutSplittingTheTrack() {
        val s = fxSnap("push", reverse = true)
        val x = s.sequence!!.video[0].transitions.single()
        val plan = LayerPlanner.plan(s) { 30.0 }!!
        val over = plan.layers.first().segs
        assertEquals(2, over.size)
        assertTrue(over.all { it.ramp == null && it.fx?.type == TransitionType.PUSH && it.fx!!.reverse && it.fx!!.over })
        // the track: the same pieces as without a transition (one per clip – every new piece made the player restart the file),
        // each with the transition's window and its role
        val base = plan.layers.last().segs
        val plain = LayerPlanner.plan(fxSnap("cross_dissolve")) { 30.0 }!!.layers.last().segs
        assertEquals(plain.map { it.start to it.end }, base.map { it.start to it.end })
        assertEquals(listOf(x.from, x.to), base.map { it.clip?.id })
        assertEquals(listOf(false, true), base.map { it.windows.single().incoming })
        assertTrue(base.all { it.windows.single().let { w -> w.t0 == x.start && w.t1 == x.end && !w.over && w.type == TransitionType.PUSH } })
        // outside the window: unchanged image; inside: shifted
        val outgoing = base.first()
        assertNull(outgoing.geomAt(x.start - 0.5))
        // reversed: the outgoing clip leaves to the right, part of the way a quarter into the transition
        assertTrue(outgoing.geomAt(x.start + x.duration / 4)!!.dx.let { it > 0.02f && it < SegFx.THROWN })
        assertNull(base.last().geomAt(x.end + 0.5))
        assertTrue(base.last().geomAt(x.end)!!.identity)
    }

    /** One of the transition's clips as a freeze frame (source time 1.0 s). */
    private fun holdSnap(effect: String, holdFrom: Boolean): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val v = o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0)
        val tr = v.getJSONArray("transitions").getJSONObject(0).put("effect", effect)
        val id = if (holdFrom) tr.getLong("from") else tr.getLong("to")
        val clips = v.getJSONArray("clips")
        for (i in 0 until clips.length()) if (clips.getJSONObject(i).getLong("id") == id) clips.getJSONObject(i).put("hold", 1.0)
        return Snapshot.parse(o)
    }

    @Test fun aFrozenClipStaysInTheTrackForTheWholeTransition() {
        // (two pictures at once: push and the dissolve – the whip shows one at a time, see theWhipShowsOnePictureAtATime)
        for (effect in listOf("push", "cross_dissolve")) for (holdFrom in listOf(true, false)) {
            val s = holdSnap(effect, holdFrom)
            val x = s.sequence!!.video[0].transitions.single()
            val still = if (holdFrom) x.from else x.to
            val moving = if (holdFrom) x.to else x.from
            val plan = LayerPlanner.plan(s) { 30.0 }!!
            val what = "$effect, freeze frame ${if (holdFrom) "outgoing" else "incoming"}"
            // the upper layer: only the moving clip, the whole transition, never a still
            val over = plan.layers.first().segs
            assertEquals(what, 1, over.size)
            assertEquals(what, moving, over.single().clip?.id)
            assertTrue(what, over.single().src is SegSrc.Media)
            assertEquals(what, x.start, over.single().start, 1e-6); assertEquals(what, x.end, over.single().end, 1e-6)
            // the track: the freeze frame for the whole transition
            val inside = plan.layers.last().segs.filter { it.start >= x.start - 1e-6 && it.end <= x.end + 1e-6 }
            assertEquals(what, x.duration, inside.sumOf { it.dur }, 1e-6)
            assertTrue(what, inside.all { it.clip?.id == still && it.src is SegSrc.Still && it.ramp == null })
            if (effect == "cross_dissolve") {
                assertTrue(what, inside.all { it.fx == null })
                // the upper clip fades in (incoming) or out (outgoing) over the whole transition
                val r = over.single().ramp!!
                assertEquals(what, if (holdFrom) 0f else 1f, r.a0); assertEquals(what, if (holdFrom) 1f else 0f, r.a1)
            } else {
                assertEquals(what, holdFrom, over.single().fx!!.incoming)
                assertTrue(what, inside.all { it.fx!!.incoming == !holdFrom && !it.fx!!.over })
                // outside the transition: the moving clip's pieces in the track only have the window (not split)
                assertTrue(what, plan.layers.last().segs.filter { it.clip?.id == moving }.all { it.fx == null && it.windows.size == 1 })
            }
        }
    }

    /**
     * The upper picture of a dissolve lies on black when no other track shows below it (the bars beside a portrait clip let
     * the other clip through at full strength: a jump half way) – with a picture on a lower track the bars still show that.
     */
    @Test fun aDissolveOnTheLowestTrackIsDrawnOnBlack() {
        val plan = LayerPlanner.plan(fxSnap("cross_dissolve")) { 30.0 }!!
        assertTrue(plan.layers.first().segs.all { it.flat })
        assertTrue("the track itself isn't", plan.layers.last().segs.none { it.flat })
        assertTrue("other transitions draw their own", LayerPlanner.plan(fxSnap("push")) { 30.0 }!!.layers.all { l -> l.segs.none { it.flat } })
        // the same on V2 over a clip on V1
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val v = o.getJSONObject("sequence").getJSONArray("video")
        val v1 = v.getJSONObject(0); v1.getJSONArray("transitions").getJSONObject(0).put("effect", "cross_dissolve")
        val below = JSONObject(v1.toString()).put("id", 900).put("name", "Below").put("transitions", org.json.JSONArray())
        val clip = JSONObject(v1.getJSONArray("clips").getJSONObject(0).toString()).put("id", 901).put("start", 0.0).put("duration", 6.0)
        below.put("clips", org.json.JSONArray().put(clip))
        o.getJSONObject("sequence").put("video", org.json.JSONArray().put(below).put(v1))
        assertTrue(LayerPlanner.plan(Snapshot.parse(o)) { 30.0 }!!.layers.all { l -> l.segs.none { it.flat } })
    }

    @Test fun dipThroughAColourHasNoOverlayLayer() {
        val plan = LayerPlanner.plan(fxSnap("dip_to_white")) { 30.0 }!!
        assertEquals(1, plan.layers.size)
        assertTrue(plan.layers.single().segs.any { s -> s.windows.any { it.type == TransitionType.DIP_WHITE } })
    }

    @Test fun whiteFadeInUsesATintNotOpacity() {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val v = o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0)
        val first = v.getJSONArray("clips").getJSONObject(0)
        v.put("transitions", org.json.JSONArray().put(JSONObject().put("id", 99).put("effect", "dip_to_white").put("start", first.getDouble("start"))
            .put("duration", 1.0).put("from", JSONObject.NULL).put("to", first.getLong("id"))))
        val plan = LayerPlanner.plan(Snapshot.parse(o)) { 30.0 }!!
        val seg = plan.layers.last().segs.first()
        assertNull(seg.ramp)
        assertEquals(TransitionType.DIP_WHITE, seg.fx!!.type)
        assertEquals(1f, seg.fx!!.at(first.getDouble("start")).tint, 0.01f)
        assertTrue(plan.blackFades.isEmpty())
    }

    /** The clips as in snapshot_fx but the incoming one starts [inSrc] s into the file. */
    private fun edgeSnap(effect: String, inSrc: Double): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val v = o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0)
        v.getJSONArray("transitions").getJSONObject(0).put("effect", effect)
        val clips = v.getJSONArray("clips")
        for (i in 0 until clips.length()) if (clips.getJSONObject(i).getLong("id") == 13L) clips.getJSONObject(i).put("sourceIn", inSrc)
        return Snapshot.parse(o)
    }

    @Test fun handlesUseRealFramesAndFreezeOnlyWhereTheFileEnds() {
        for (effect in listOf("slide", "push", "cross_dissolve")) {
            // plenty of material on both sides: only real frames, exactly the whole transition (2.6–3.4)
            val full = LayerPlanner.plan(edgeSnap(effect, 5.0)) { 30.0 }!!.layers.first().segs
            assertTrue(effect, full.all { it.src is SegSrc.Media })
            assertEquals(effect, 2.6, full.first().start, 1e-6); assertEquals(effect, 3.4, full.last().end, 1e-6)
            assertEquals(effect, 4.6, (full.first().src as SegSrc.Media).srcIn, 1e-6)
            assertEquals(effect, 4.0, (full.last().src as SegSrc.Media).srcIn, 1e-6)

            // the outgoing clip (source 1–4) in a 4.2 s file and the incoming one 0.2 s into the file:
            // 0.2 s of real frames on each side, the rest a freeze of the first/last frame
            val plan = LayerPlanner.plan(edgeSnap(effect, 0.2)) { 4.2 }!!
            val over = plan.layers.first().segs
            val what = "$effect: " + over.joinToString { "${"%.2f".format(it.start)}–${"%.2f".format(it.end)} ${it.clip?.id} ${it.src}" }
            // the upper layer: only moving images (a still there ends up two frames off in Media3's compositor)
            assertTrue(what, over.all { it.src is SegSrc.Media })
            assertEquals(what, listOf(10L, 13L, 10L, 13L), over.map { it.clip?.id })
            assertEquals(what, listOf(2.6, 2.8, 3.0, 3.2), over.map { it.start }.map { Math.round(it * 100) / 100.0 })
            assertEquals(what, 3.4, over.last().end, 1e-6)
            // real frames outside the clips: the incoming one's 0–0.2 s and the outgoing one's 4.0–4.2 s
            assertEquals(what, 0.0, (over[1].src as SegSrc.Media).srcIn, 1e-6); assertEquals(what, 4.0, (over[2].src as SegSrc.Media).srcIn, 1e-6)
            // above the freeze frame: the track's own clip at the same time (the outgoing 3.6 s, the incoming 0.4 s)
            assertEquals(what, 3.6, (over[0].src as SegSrc.Media).srcIn, 1e-6); assertEquals(what, 0.4, (over[3].src as SegSrc.Media).srcIn, 1e-6)
            // the roles follow the clip, not the layer
            if (effect != "cross_dissolve") assertEquals(what, listOf(false, true, false, true), over.map { it.fx!!.incoming })
            else assertEquals(what, listOf(1f, 0f, 1f, 0f), over.map { it.ramp!!.a0 })
            // the track: the freeze frames (first frame before, last after) with their clip's role
            val base = plan.layers.last().segs.filter { it.start >= 2.6 - 1e-6 && it.end <= 3.4 + 1e-6 }
            val bw = "$effect track: " + base.joinToString { "${"%.2f".format(it.start)}–${"%.2f".format(it.end)} ${it.clip?.id} ${it.src}" }
            assertEquals(bw, 0.8, base.sumOf { it.dur }, 1e-6)
            val stills = base.filter { it.src is SegSrc.Still }
            assertEquals(bw, listOf(SegSrc.Still(1, 0.0)), stills.filter { it.end <= 3.0 + 1e-6 }.map { it.src })
            assertEquals(bw, 2.6, stills.first().start, 1e-6); assertEquals(bw, 2.8, stills.first().end, 1e-6)
            assertEquals(bw, 13L, stills.first().clip?.id); assertEquals(bw, 10L, stills.last().clip?.id)
            assertEquals(bw, 4.2, (stills.last().src as SegSrc.Still).sec, 0.01); assertEquals(bw, 3.2, stills.last().start, 1e-6)
            assertTrue(bw, stills.all { it.ramp == null })
            if (effect != "cross_dissolve") assertEquals(bw, listOf(true, false), stills.map { it.fx!!.incoming })
            // the pieces in the track are in order without overlap
            val all = plan.layers.last().segs
            for (i in 1 until all.size) assertTrue(bw, all[i].start >= all[i - 1].end - 1e-6)
            // the freeze frames are produced ahead of time (playback and export)
            assertEquals(what, setOf(1L to 0.0, 1L to 4.199), LayerPlanner.stillsOf(plan).toSet())
        }
        // the clip ends exactly where the file ends: the whole second half is the last frame
        val endPlan = LayerPlanner.plan(edgeSnap("slide", 5.0)) { 4.0 }!!
        val end = endPlan.layers.last().segs.filter { it.clip?.id == 10L && it.src is SegSrc.Still }
        assertEquals(1, end.size)
        assertEquals(3.0, end.single().start, 1e-6); assertEquals(3.4, end.single().end, 1e-6)
        // above: the incoming one sliding in
        val top = endPlan.layers.first().segs.single { it.start >= 3.0 - 1e-6 }
        assertEquals(13L, top.clip?.id); assertTrue(top.fx!!.incoming && top.fx!!.over)
    }

    /** A whip of the base length, its edit point where the base move has it (0.133 s into 0.5 s). */
    private fun baseWhip(incoming: Boolean, reverse: Boolean = false) =
        SegFx(TransitionType.WHIP, incoming, false, 10.0, 10.0 + WhipCurve.TOTAL_S, 10.0 + WhipCurve.OUT_S, reverse)

    @Test fun theWhipFollowsItsCurves() {
        // values of the base move's curves at 29.97 fps frames
        val o = baseWhip(false); val i = baseWhip(true)
        val cut = 10.0 + WhipCurve.OUT_S
        assertEquals(0f, o.at(10.0).dx, 1e-4f)
        assertEquals(-0.0970f, o.at(10.1).dx, 2e-3f)
        assertEquals(-0.2074f, o.at(cut - 1e-9).dx, 2e-3f)
        // smear: the spread × √12 (a Gaussian's spread as a box), at 100 % the base blur's share
        val box = kotlin.math.sqrt(12f) / 1920f * SegFx.BASE_BLUR
        assertEquals(50.9f * box, o.at(cut - 1e-9).blurX, 1e-3f)
        assertEquals(0.4040f, i.at(cut).dx, 2e-3f)
        assertEquals(106f * box, i.at(cut).blurX, 1e-4f)
        assertEquals(0.0685f, i.at(cut + 0.1).dx, 2e-3f)
        assertEquals(0.0110f, i.at(cut + 0.2).dx, 2e-3f)
        assertEquals(0f, i.at(10.0 + WhipCurve.TOTAL_S).dx, 1e-4f)
        assertEquals(0f, i.at(10.0 + WhipCurve.TOTAL_S).blurX, 1e-4f)
        // a soft smear (the zoom keeps a shutter's even one)
        assertTrue(o.at(10.1).softBlur && i.at(cut).softBlur)
        assertFalse(SegFx(TransitionType.ZOOM, true, false, 2.0, 4.0, 3.0, false).at(3.0).softBlur)
        // mirrored edges, both ways; reversed: the other way round
        assertTrue(o.at(10.1).mirror && i.at(cut).mirror)
        assertEquals(-0.4040f, baseWhip(true, reverse = true).at(cut).dx, 2e-3f)
    }

    @Test fun aShortWhipKeepsItsSmearLongerThanItsMove() {
        // a 0.32 s whip at 25 fps, the edit point in the middle: the move is pressed, the smear keeps its own pace – six of
        // its eight frames are smeared (more than 5 px of a 1920 wide frame), not three
        val t0 = 3.24; val t1 = 3.56; val cut = 3.40
        val px = 1920f / (kotlin.math.sqrt(12f) * SegFx.BASE_BLUR)
        val smear = (0 until 8).map { k ->
            val t = t0 + k * 0.04
            SegFx(TransitionType.WHIP, t >= cut - 1e-9, false, t0, t1, cut, false).at(t).blurX * px
        }
        assertEquals(smear.toString(), 6, smear.count { it > 5f })
        // the most at the edit point, none at the transition's end
        assertEquals(106f, SegFx(TransitionType.WHIP, true, false, t0, t1, cut, false).at(cut).blurX * px, 0.5f)
        assertEquals(0f, SegFx(TransitionType.WHIP, true, false, t0, t1, cut, false).at(t1).blurX, 1e-6f)
    }

    @Test fun theWhipShowsOnePictureAtATime() {
        assertTrue(TransitionType.WHIP.sequential)
        assertFalse(SegFx(TransitionType.WHIP, true, true, 2.0, 4.0, 3.0, false).visible)
    }

    @Test fun aLongerWhipIsTheSameMoveStretchedAroundTheEditPoint() {
        // twice the base length, the edit point where the base move has it: the moves take twice as long, around it
        val t0 = 10.0; val t1 = t0 + 2 * WhipCurve.TOTAL_S; val cut = t0 + 2 * WhipCurve.OUT_S
        val o = SegFx(TransitionType.WHIP, false, false, t0, t1, cut, false)
        val i = SegFx(TransitionType.WHIP, true, false, t0, t1, cut, false)
        assertEquals(0f, o.at(t0).dx, 1e-6f)
        assertEquals(baseWhip(false).at(10.1).dx, o.at(cut - 2 * (10.0 + WhipCurve.OUT_S - 10.1)).dx, 1e-4f)
        assertEquals(baseWhip(true).at(10.0 + WhipCurve.OUT_S + 0.1).dx, i.at(cut + 0.2).dx, 1e-4f)
        // centred, twice as long: the outgoing clip stands still until its move begins
        val c = SegFx(TransitionType.WHIP, false, false, t0, t1, (t0 + t1) / 2, false)
        assertEquals(0f, c.at((t0 + t1) / 2 - 2 * WhipCurve.OUT_S - 0.01).dx, 1e-6f)
        // a short part is pressed: the move still ends exactly at the edit point and lands exactly at the end
        val s = SegFx(TransitionType.WHIP, false, false, 10.0, 10.4, 10.05, false)
        assertEquals(-0.2074f, s.at(10.05 - 1e-9).dx, 2e-3f)
        assertEquals(0f, s.at(10.0).dx, 1e-6f)
        assertEquals(0f, SegFx(TransitionType.WHIP, true, false, 10.0, 10.4, 10.35, false).at(10.4).dx, 1e-6f)
    }

    @Test fun theZoomIsOneMoveInward() {
        fun scale(t: Double) = (if (t < 3.0) fx(TransitionType.ZOOM, false, false) else fx(TransitionType.ZOOM, true, false)).at(t).scale
        // outgoing: from normal size up to ×2.53; incoming: from ×0.64 up to normal size
        assertEquals(1f, scale(2.0), 1e-3f)
        assertEquals(2.53f, fx(TransitionType.ZOOM, false, false).at(3.0).scale, 2e-2f)
        assertEquals(0.64f, fx(TransitionType.ZOOM, true, false).at(3.0).scale, 2e-2f)
        assertEquals(1f, scale(4.0), 1e-3f)
        // always growing on each side of the edit point
        val before = (0..9).map { scale(2.0 + it * 0.1) }
        val after = (0..10).map { scale(3.0 + it * 0.1) }
        assertTrue(before.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(after.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun theMovesAccelerateIntoTheCutAndSettleLonger() {
        val out = fx(TransitionType.ZOOM, false, false); val inc = fx(TransitionType.ZOOM, true, false)
        // the most smear at the edit point, none at the ends
        assertTrue(out.at(2.99).blurZoom > out.at(2.7).blurZoom)
        assertEquals(0f, out.at(2.0).blurZoom, 1e-3f); assertEquals(0f, inc.at(4.0).blurZoom, 1e-3f)
        // halfway into the outgoing half it has come a fifth of the way; halfway into the incoming half it has nearly arrived
        assertTrue(out.at(2.5).scale < 1.25f)
        assertTrue(inc.at(3.5).scale > 0.97f)
        // a twentieth into the incoming half, nearly two fifths of its way are gone
        assertEquals(0.38f, SegFx.settle(0.05f).first, 0.03f)
    }

    @Test fun theZoomIsSmearedAsBy360DegreeShutterAndKeepsItsSpeedThroughTheCut() {
        val out = fx(TransitionType.ZOOM, false, false); val inc = fx(TransitionType.ZOOM, true, false)
        // the zoom's speed in log scale per second on either side of the edit point: about the same
        val before = SegFx.ZOOM_OUT * SegFx.GATHER_SPEED / 1f; val after = SegFx.ZOOM_IN * SegFx.SETTLE_SPEED / 1f
        assertTrue("$before $after", after / before in 1f..1.6f)
        // (at 100 %: the base blur's share of the shutter's smear)
        assertEquals(before * SegFx.SHUTTER_S * SegFx.BASE_BLUR, out.at(2.9999).blurZoom, 1e-2f)
        assertEquals(after * SegFx.SHUTTER_S * SegFx.BASE_BLUR, inc.at(3.0001).blurZoom, 1e-2f)
        assertEquals(0f, out.at(2.0).blurZoom, 1e-4f); assertEquals(0f, inc.at(4.0).blurZoom, 1e-4f)
        // speeds and progress of the two halves
        assertEquals(1f, SegFx.gather(1f).first, 1e-5f); assertEquals(1f, SegFx.gather(1f).second, 1e-5f); assertEquals(0f, SegFx.gather(0f).second, 1e-5f)
        assertEquals(1f, SegFx.settle(0f).second, 1e-5f); assertEquals(1f, SegFx.settle(1f).first, 1e-5f)
        assertTrue(SegFx.settle(0.001f).second > 0.95f)
        val us = (0..100).map { SegFx.settle(it / 100f).first }
        assertTrue(us.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun theNewMovesLandStillAndKeepToTheTrack() {
        for (t in listOf(TransitionType.ROTATE, TransitionType.WHIP_VERTICAL, TransitionType.LIGHT_LEAK)) {
            assertFalse(fx(t, true, true).visible)
            val end = fx(t, true, false).at(4.0)
            assertEquals(0f, end.dx, 1e-3f); assertEquals(0f, end.dy, 1e-3f); assertEquals(0f, end.turn, 1e-3f); assertEquals(0f, end.leak, 1e-3f)
            assertEquals(t, TransitionType.of(t.effect))
        }
        assertEquals(1f, fx(TransitionType.LIGHT_LEAK, false, false).at(3.0).leak, 1e-3f)
    }

    @Test fun theMotionBlurCanBeSetPerTransition() {
        val base = fx(TransitionType.WHIP, true, true).at(3.0)
        val more = fx(TransitionType.WHIP, true, true).copy(blur = 2f).at(3.0)
        assertEquals(base.blurX * 2f, more.blurX, 1e-4f)
        assertEquals(base.dx, more.dx, 1e-6f)
        assertEquals(0f, fx(TransitionType.ZOOM, false, false).copy(blur = 0f).at(2.9).blurZoom, 0f)
        // kept by clip pair, the default not stored; saved and loaded
        val looks = se.gendut.klipp.engine.TransitionLooks
        looks.setBlur(5, 6, 1.5f)
        looks.setBlur(7, 8, 1f)
        assertEquals(1.5f, looks.blurOf(5, 6), 1e-6f)
        assertEquals(setOf("5>6"), looks.blur.keys.toSet())
        val j = looks.toJson()
        looks.load(null)
        assertEquals(1f, looks.blurOf(5, 6), 1e-6f)
        looks.load(j)
        assertEquals(1.5f, looks.blurOf(5, 6), 1e-6f)
        looks.load(null)
    }

    @Test fun rotateTurnsWithoutZoomAndSettlesLevel() {
        val out = fx(TransitionType.ROTATE, false, false); val inc = fx(TransitionType.ROTATE, true, false)
        assertEquals(0f, out.at(2.0).turn, 1e-4f)
        assertEquals(SegFx.ROTATE_OUT, out.at(2.9999).turn, 1e-2f)
        assertEquals(-SegFx.ROTATE_IN, inc.at(3.0).turn, 1e-3f)
        assertEquals(0f, inc.at(4.0).turn, 1e-4f)
        assertEquals(1f, out.at(2.9).scale, 0f); assertEquals(1f, inc.at(3.2).scale, 0f)
        assertTrue(out.at(2.99).blurTurn > 0.1f); assertTrue(inc.at(3.01).blurTurn > 0.1f); assertEquals(0f, inc.at(4.0).blurTurn, 1e-2f)
        assertEquals(-SegFx.ROTATE_OUT, fx(TransitionType.ROTATE, false, false, reverse = true).at(2.9999).turn, 1e-2f)
    }

    @Test fun removedTransitionsOpenAsTheirNearestKin() {
        assertEquals(TransitionType.ZOOM, TransitionType.of("zoom_blur"))
        assertEquals(TransitionType.WHIP, TransitionType.of("spin_3d"))
        assertEquals(TransitionType.PUSH, TransitionType.of("slide"))
        assertEquals(TransitionType.PUSH, TransitionType.of("wipe"))
        assertEquals(TransitionType.CROSS, TransitionType.of("iris_round"))
        assertEquals(TransitionType.ROTATE, TransitionType.of("radial_blur"))
    }

    @Test fun theCinemaFadeDrainsTheColourFirstAndEndsInBlack() {
        // a fade out over 2–4 s: nothing at its start, the color gone before the picture is dark, black at its end
        val out = SegFx(TransitionType.DIP_BLACK, false, false, 2.0, 4.0, 4.0, false, fade = true)
        assertEquals(0f, out.at(2.0).tint, 1e-4f); assertEquals(0f, out.at(2.0).film, 1e-4f)
        val mid = out.at(3.0)
        assertEquals(0.5f, mid.tint, 1e-3f)
        assertEquals(0.8f, mid.film, 1e-3f)
        assertEquals(1f, out.at(4.0).tint, 1e-4f)
        // a fade in is the same backwards
        val inn = SegFx(TransitionType.DIP_BLACK, true, false, 0.0, 2.0, 0.0, false, fade = true)
        assertEquals(1f, inn.at(0.0).tint, 1e-4f); assertEquals(0f, inn.at(2.0).tint, 1e-4f)
        // between two clips Dip to black is as before: no cinema look
        assertEquals(0f, fx(TransitionType.DIP_BLACK, false, false).at(2.5).film, 0f)
        assertTrue(TransitionType.DIP_BLACK in TransitionType.FADES)
    }
}
