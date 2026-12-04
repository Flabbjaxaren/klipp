package se.gendut.klipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CubeLut
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.LookEffect
import se.gendut.klipp.engine.LookParams
import se.gendut.klipp.engine.NodeUniforms
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowUniforms
import kotlin.math.cos
import kotlin.math.sin

/**
 * The shader passes' uniform values that only change with the node's values (or the look) are made once and kept
 * between frames – the same arrays while the values are the same, new ones (with the new values) as soon as a live
 * edit hands the node new values or a new LUT. The values themselves are exactly what each frame used to compute.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NodeUniformsTest {
    private val nodes = listOf(
        GradeNode(1),
        GradeNode(2, hue = 40f, sat = 1.3f, lift = Wheel(0.02f, -0.01f, 0.05f), gain = Wheel(-0.1f, 0.1f, 0.2f)),
        GradeNode(3, qual = Qualifier(true, 120f, 50f, 0.2f, 0.8f, 0.1f, 0.9f, 0.05f, invert = true)),
        GradeNode(4, qual = Qualifier(true, 300f, 20f, 0f, 0.5f, 0.3f, 1f, 0.2f)),
    )

    /** What drawTimed computed inline every frame before the values were kept. */
    private fun golden(p: GradeNode.Params, lut: CubeLut): List<FloatArray> {
        val q = p.qual
        return listOf(
            GradeNodeEffect.transpose3(p.hueMat),
            floatArrayOf(lut.texWidth.toFloat(), lut.texHeight.toFloat()),
            floatArrayOf((q?.hue ?: 0f) / 360f, (q?.hueWidth ?: 360f) / 720f, q?.soft ?: 0.1f),
            floatArrayOf(q?.satLo ?: 0f, q?.satHi ?: 1f, q?.soft ?: 0.1f),
            floatArrayOf(q?.lumLo ?: 0f, q?.lumHi ?: 1f, q?.soft ?: 0.1f),
            p.ySide ?: floatArrayOf(0f, 1f, 1f),
        )
    }

    private fun values(u: NodeUniforms) = listOf(u.hue, u.lutTex, u.qualHue, u.qualSat, u.qualLum, u.ySide)

    @Test fun theKeptValuesAreTheOnesEachFrameComputed() {
        for (n in nodes) for (lut in listOf(CubeLut.identity(2), CubeLut.identity(33))) {
            val p = n.params()
            val u = NodeUniforms.of(p, lut)
            golden(p, lut).zip(values(u)).forEach { (want, got) -> assertArrayEquals("node ${n.id}, LUT ${lut.size}", want, got, 0f) }
        }
    }

    @Test fun theSameValuesKeepTheSameArraysFromFrameToFrame() {
        val p = nodes[2].params()
        val lut = CubeLut.identity(33)
        val first = NodeUniforms.of(p, lut)
        var u = first
        repeat(5) { u = u.forFrame(p, lut) }
        assertSame("no new uniform arrays for a frame with the same values", first, u)
        values(first).zip(values(u)).forEach { (a, b) -> assertSame(a, b) }
    }

    @Test fun aLiveEditOrANewLutGivesTheNewValues() {
        val lut = CubeLut.identity(2)
        val u = NodeUniforms.of(nodes[0].params(), lut)
        // a live edit: new values from LiveGrades (every edit is a new Params object)
        val edited = nodes[2].params()
        val v = u.forFrame(edited, lut)
        assertNotSame(u, v)
        golden(edited, lut).zip(values(v)).forEach { (want, got) -> assertArrayEquals(want, got, 0f) }
        // the node's LUT changed (a 33-point LUT in the texture): its texture size follows
        val big = CubeLut.identity(33)
        val w = v.forFrame(edited, big)
        assertNotSame(v, w)
        assertArrayEquals(floatArrayOf(big.texWidth.toFloat(), big.texHeight.toFloat()), w.lutTex, 0f)
    }

    /** What drawTimed built for the window every frame before the arrays were reused. */
    private fun goldenWin(w: Window?): List<FloatArray> {
        val ang = Math.toRadians((w?.angle ?: 0f).toDouble())
        return listOf(
            floatArrayOf(w?.cx ?: 0.5f, w?.cy ?: 0.5f, w?.rx ?: 0.3f, w?.ry ?: 0.3f),
            floatArrayOf((w?.shape ?: 1).toFloat(), w?.soft ?: 0.3f, if (w?.invert == true) 1f else 0f),
            floatArrayOf(cos(ang).toFloat(), sin(ang).toFloat()),
        )
    }

    @Test fun theWindowArraysAreReusedAndFullyRewrittenEachFrame() {
        val wu = WindowUniforms()
        val win = wu.win; val opt = wu.opt; val rot = wu.rot
        // a window, then a moved one (a tracked window), then none: nothing of the earlier frame stays
        for (w in listOf(Window(2, 0.2f, 0.7f, 0.1f, 0.4f, 0.15f, invert = true, angle = 30f), Window(1, 0.6f, 0.3f, 0.25f, 0.2f, angle = -75f), null)) {
            wu.fill(w)
            goldenWin(w).zip(listOf(wu.win, wu.opt, wu.rot)).forEach { (want, got) -> assertArrayEquals("$w", want, got, 0f) }
        }
        assertSame(win, wu.win); assertSame(opt, wu.opt); assertSame(rot, wu.rot)
    }

    @Test fun theLookIsComputedOnceForTheEffect() {
        val look = Look(exposure = 0.7f, contrast = 0.3f, sat = -0.4f, temp = 0.2f, tint = -0.1f, lutMix = 1.4f)
        val fx = LookEffect(look)
        val want = LookParams.of(look)
        assertArrayEquals(want.scale, fx.params.scale, 0f)
        assertEquals(want.contrastFactor, fx.params.contrastFactor, 0f)
        assertEquals(want.satShift, fx.params.satShift, 0f)
        assertEquals(1f, fx.lutMix, 0f)
        assertSame("the same values for every frame of the effect", fx.params, fx.params)
    }
}
