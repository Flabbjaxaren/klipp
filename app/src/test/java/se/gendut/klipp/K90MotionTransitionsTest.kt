package se.gendut.klipp

import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.BaseGlShaderProgram
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.Geom
import se.gendut.klipp.engine.Mask
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegFx
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.TransitionFxEffect
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.TransitionType
import java.time.Duration

/** The transitions' moves at their limits, the amounts kept for them and what their shaders are given for each frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90MotionGlShadow::class])
class K90MotionTransitionsTest {
    private val gl = K90MotionGl

    @Before fun clean() { gl.reset(); TransitionLooks.load(null) }
    @After fun cleanAgain() { gl.reset(); TransitionLooks.load(null) }

    /** A transition 2–4 s with its edit point at 3 s. */
    private fun fx(type: TransitionType, incoming: Boolean, reverse: Boolean = false) = SegFx(type, incoming, false, 2.0, 4.0, 3.0, reverse)

    // ---------------------------------------------------------------- the moves

    @Test fun onlyTheMovesWithMotionBlurAreSmearedAndTheAmountLeavesTheMove() {
        for (type in TransitionType.entries) for (incoming in listOf(false, true)) {
            val f = fx(type, incoming)
            val t = if (incoming) 3.02 else 2.98
            val g = f.at(t)
            fun smear(x: Geom) = x.blurX + x.blurY + x.blurZoom + x.blurTurn
            assertEquals("$type incoming=$incoming", type.blurs, smear(g) > 0f)
            val sharp = f.copy(blur = 0f).at(t)
            assertEquals(0f, smear(sharp), 0f)
            assertEquals("the move itself is the same", g.copy(blurX = 0f, blurY = 0f, blurZoom = 0f, blurTurn = 0f), sharp)
            assertEquals(2 * smear(g), smear(f.copy(blur = 2f).at(t)), 1e-4f)
        }
    }

    @Test fun reversedMovesGoTheOtherWay() {
        for (type in listOf(TransitionType.WHIP, TransitionType.WHIP_VERTICAL, TransitionType.PUSH, TransitionType.ROTATE)) for (incoming in listOf(false, true)) {
            val t = if (incoming) 3.05 else 2.9
            val a = fx(type, incoming).at(t); val b = fx(type, incoming, reverse = true).at(t)
            assertTrue("$type moves", a.dx != 0f || a.dy != 0f || a.turn != 0f)
            assertEquals(a.copy(dx = 0f, dy = 0f, turn = 0f), b.copy(dx = 0f, dy = 0f, turn = 0f))
            assertEquals(0f, a.dx + b.dx, 0f); assertEquals(0f, a.dy + b.dy, 0f); assertEquals(0f, a.turn + b.turn, 0f)
        }
    }

    @Test fun aTransitionWithoutLengthIsAlreadyDone() {
        fun at(type: TransitionType, incoming: Boolean) = SegFx(type, incoming, false, 2.0, 2.0, 2.0, false).at(2.0)
        assertEquals("the incoming clip is in place", 0f, at(TransitionType.PUSH, true).dx, 1e-6f)
        assertEquals("the outgoing one is out", -1f, at(TransitionType.PUSH, false).dx, 1e-6f)
        assertEquals(0f, at(TransitionType.DIP_WHITE, true).tint, 1e-6f)
        assertEquals(1f, at(TransitionType.DIP_BLACK, false).tint, 1e-6f)
        assertTrue(at(TransitionType.CROSS, true).identity)
    }

    @Test fun easesWithAnUprightHandleHaveNoSlopeThere() {
        assertEquals(0f to 0f, SegFx.bezier(0f, 0f, 0.5f, 0.5f, 1f))
        assertEquals(0f to 2f, SegFx.bezier(-1f, 0.25f, 0.5f, 0.5f, 1f))
        assertEquals(1f to 0f, SegFx.bezier(1f, 0.5f, 0.5f, 1f, 0.25f))
        assertEquals(1f to 1.5f, SegFx.bezier(2f, 0.5f, 0.5f, 0.5f, 0.25f))
        val (v, slope) = SegFx.bezier(0.3f, 1f / 3, 1f / 3, 2f / 3, 2f / 3)
        assertEquals("a straight line", 0.3f, v, 1e-5f)
        assertEquals(1f, slope, 1e-4f)
    }

    @Test fun anyPartOfAMoveCountsAsOne() {
        val moved = listOf(Geom(dx = 0.1f), Geom(dy = -0.1f), Geom(scale = 0.9f), Geom(mask = Mask(Mask.LEFT_OF, 0.5f)), Geom(tint = 0.2f), Geom(film = 0.2f), Geom(turn = 0.1f))
        val smeared = listOf(Geom(blurX = 0.1f), Geom(blurY = 0.1f), Geom(blurZoom = 0.1f), Geom(blurTurn = 0.1f), Geom(leak = 0.1f))
        for (g in moved) { assertFalse("$g", g.identity); assertFalse("$g: the cheap shader does", g.heavy) }
        for (g in smeared) { assertFalse("$g", g.identity); assertTrue("$g", g.heavy) }
        assertTrue(Geom().identity && !Geom().heavy)
        assertTrue("mirrored edges need the other shader", Geom(mirror = true).heavy)
    }

    @Test fun theOverlapLayerIsSeenOnlyWhereTwoPicturesAre() {
        val seen = TransitionType.entries.filter { fx(it, true).copy(over = true).visible }
        assertEquals(setOf(TransitionType.CROSS, TransitionType.PUSH), seen.toSet())
        assertTrue("the track's own piece always is", TransitionType.entries.all { fx(it, true).visible })
    }

    // ---------------------------------------------------------------- the amounts

    @Test fun amountsNeedAClipAndStayWithinTheirRange() {
        TransitionLooks.setBlur(null, null, 2f)
        assertTrue(TransitionLooks.blur.isEmpty())
        assertEquals(1f, TransitionLooks.blurOf(null, null), 0f)
        TransitionLooks.setBlur(1, 2, 99f); TransitionLooks.setBlur(2, 3, -1f); TransitionLooks.setBlur(3, 4, 0.5f)
        assertEquals(TransitionLooks.MAX_BLUR, TransitionLooks.blurOf(1, 2), 0f)
        assertEquals(0f, TransitionLooks.blurOf(2, 3), 0f)
        val kept = TransitionLooks.frozen()
        TransitionLooks.setBlur(3, 4, 1.01f)
        assertEquals("the usual amount isn't stored", setOf("1>2", "2>3"), TransitionLooks.blur.keys.toSet())
        assertEquals("an export's stay", 0.5f, kept(3, 4), 0f)
        assertEquals(1f, kept(null, null), 0f)
        assertEquals(1f, kept(8, 9), 0f)
    }

    @Test fun aSavedFileWithWrongAmountsIsReadAsFarAsItGoes() {
        TransitionLooks.setBlur(8, 9, 2f)
        TransitionLooks.load(JSONObject("""{"1>2":"NaN","2>3":9,"3>4":-1,"4>5":"much","5>x":2,"6>7":0.5}"""))
        assertEquals("the other project's are gone", 1f, TransitionLooks.blurOf(8, 9), 0f)
        assertFalse("1>2" in TransitionLooks.blur)
        assertEquals(listOf(1f, 3f, 0f, 1f, 0.5f), listOf(1L to 2L, 2L to 3L, 3L to 4L, 4L to 5L, 6L to 7L).map { (a, b) -> TransitionLooks.blurOf(a, b) })
        val before = TransitionLooks.blur.toMap()
        TransitionLooks.handOn(5, listOf(10L))
        assertEquals("no clip to hand it on to", before, TransitionLooks.blur.toMap())
        TransitionLooks.handOn(2, listOf(11L, 12L))
        assertEquals(3f, TransitionLooks.blurOf(12, 3), 0f)
        assertEquals(before.size + 2, TransitionLooks.toJson().length())
    }

    // ---------------------------------------------------------------- the shader's frames

    private fun program(vararg windows: SegFx, whole: SegFx? = null, time: (Long) -> Double? = { it / 1e6 }): BaseGlShaderProgram {
        val seg = Seg(0.0, 10.0, SegSrc.Media(1, 0.0, 1.0), null, fx = whole, windows = windows.toList())
        return TransitionFxEffect(seg, time).toGlShaderProgram(RuntimeEnvironment.getApplication(), false) as BaseGlShaderProgram
    }

    private fun BaseGlShaderProgram.draw(t: Double) = drawFrame(7, Math.round(t * 1e6)).let { gl.draws.last() }

    private fun K90MotionGl.Draw.copied() = uniforms["uOffset"] == listOf(0f, 0f) && value("uScale") == 1f && value("uTint") == 0f && value("uFilm") == 0f

    @Test fun framesOutsideTheTransitionOrWithoutATimeAreCopied() {
        val push = fx(TransitionType.PUSH, false)
        val p = program(push)
        assertTrue(p.draw(1.0).copied())
        assertTrue(p.draw(5.0).copied())
        val moved = p.draw(3.0)
        assertEquals(-SegFx.THROWN, moved.uniforms.getValue("uOffset")[0], 1e-4f)
        assertEquals("a cut away edge, not a mask", 0f, moved.value("uMaskKind"), 0f)
        assertEquals(7, moved.sampled("uTexSampler"))
        val lost = program(whole = push, time = { null })
        assertTrue(lost.draw(3.0).copied())
        assertEquals("the cheap shader for all of it", setOf(TransitionFxEffect.FRAGMENT), gl.draws.map { it.program.sources.last() }.toSet())
    }

    @Test fun dipsAndTheCinemaFadeColourThePicture() {
        val white = program(fx(TransitionType.DIP_WHITE, false)).draw(3.0)
        assertEquals(listOf(1f, 1f, 0f), listOf("uTint", "uTintWhite", "uFilm").map(white::value))
        val black = program(fx(TransitionType.DIP_BLACK, false)).draw(3.0)
        assertEquals(listOf(1f, 0f, 0f), listOf("uTint", "uTintWhite", "uFilm").map(black::value))
        val cinema = program(whole = SegFx(TransitionType.DIP_BLACK, false, false, 8.0, 10.0, 10.0, false, fade = true))
        val half = cinema.draw(9.0)
        assertEquals("half way dark", 0.5f, half.value("uTint"), 1e-4f)
        assertEquals("most of the color gone already", 0.8f, half.value("uFilm"), 1e-4f)
        assertEquals(1f, cinema.draw(10.0).value("uFilm"), 0f)
    }

    @Test fun theBlurShaderIsBuiltOnceAndOnlyWhenAMoveNeedsIt() {
        val whip = fx(TransitionType.WHIP, true)
        val p = program(whip)
        p.draw(1.0)
        assertEquals(1, gl.programs.size)
        // a driver that takes long over it: the frame is still drawn
        gl.linking = { ShadowSystemClock.advanceBy(Duration.ofMillis(50)) }
        val d = p.draw(3.02)
        gl.linking = { }
        val g = whip.at(3.02)
        assertEquals(TransitionFxEffect.FRAGMENT_BLUR, d.program.sources.last())
        assertTrue(g.blurX > 0f && g.dx > 0f)
        assertEquals(g.blurX, d.value("uBlurX"), 1e-6f)
        assertEquals(g.dx, d.uniforms.getValue("uOffset")[0], 1e-6f)
        assertEquals("mirrored and soft", listOf(1f, 1f), listOf("uMirror", "uBlurSoft").map(d::value))
        assertEquals("the same program again", d.program.id, p.draw(3.06).program.id)
        assertEquals("the cheap one after it", TransitionFxEffect.FRAGMENT, p.draw(5.0).program.sources.last())
        assertEquals(2, gl.programs.size)
        p.release()
        assertEquals(setOf(1, 2), gl.deletedPrograms.toSet())
    }

    @Test fun turnsZoomsAndLeaksReachTheBlurShader() {
        fun check(type: TransitionType, incoming: Boolean, t: Double): K90MotionGl.Draw {
            val g = fx(type, incoming).at(t)
            val d = program(fx(type, incoming)).draw(t)
            val sent = listOf("uScale", "uBlurX", "uBlurY", "uBlurZoom", "uTurn", "uBlurTurn", "uLeak", "uDrift", "uSoft").map(d::value)
            val want = listOf(g.scale, g.blurX, g.blurY, g.blurZoom, g.turn, g.blurTurn, g.leak, g.drift, g.soft)
            for ((a, b) in want.zip(sent)) assertEquals("$type", a, b, 1e-6f)
            assertEquals("$type: an even smear", 0f, d.value("uBlurSoft"), 0f)
            return d
        }
        check(TransitionType.ROTATE, false, 2.95).let { assertTrue(it.value("uTurn") > 0.5f && it.value("uBlurTurn") > 0f) }
        check(TransitionType.ZOOM, false, 2.95).let { assertTrue(it.value("uScale") > 1.5f && it.value("uBlurZoom") > 0f) }
        check(TransitionType.WHIP_VERTICAL, true, 3.02).let { assertTrue(it.uniforms.getValue("uOffset")[1] > 0f && it.value("uBlurY") > 0f) }
        val leak = check(TransitionType.LIGHT_LEAK, true, 3.0)
        assertEquals("all light at the edit point", 1f, leak.value("uLeak"), 1e-3f)
        assertEquals(0.5f, leak.value("uDrift"), 1e-6f)
        assertEquals("nothing mirrored", 0f, leak.value("uMirror"), 0f)
    }

    @Test fun thePicturesShapeIsTheLastOneKnown() {
        val p = program(fx(TransitionType.PUSH, false))
        assertEquals(16f / 9f, p.draw(3.0).value("uAspect"), 1e-6f)
        assertEquals(500, p.configure(1000, 500).height)
        assertEquals(2f, p.draw(3.0).value("uAspect"), 0f)
        p.configure(0, 500); p.configure(1000, 0)
        assertEquals(2f, p.draw(3.0).value("uAspect"), 0f)
    }

    @Test fun aFrameTheGpuRefusesSaysWhichOneAndTheNextIsDrawn() {
        val p = program(fx(TransitionType.PUSH, false))
        gl.errors += GLES20.GL_INVALID_OPERATION
        val e = assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(7, 3_000_000) }
        assertEquals(3_000_000L, e.presentationTimeUs)
        assertTrue(gl.draws.isEmpty())
        p.draw(3.0)
        assertEquals(1, gl.draws.size)
        gl.errors += GLES20.GL_INVALID_VALUE
        assertNotNull(assertThrows(VideoFrameProcessingException::class.java) { p.release() }.cause)
        program(fx(TransitionType.WHIP, true)).release()
        assertEquals("never needed, never built: one program each", 2, gl.programs.size)
    }
}
