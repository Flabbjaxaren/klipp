package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CubeLut
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.OpenDrt
import java.io.File

/**
 * A LUT imported again under a name that is already in use reaches the nodes that already computed their values with
 * the old contents – the same node object (a clip nobody touched, a node brought back by undo) applies the new table in
 * the preview, the export and the pre-render, SDR and HLG alike.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GradeNodeLutReloadTest {
    private val ctx = RuntimeEnvironment.getApplication()

    @Before fun setUp() { LutStore.init(ctx) }

    private fun cube(v: Float) = "LUT_3D_SIZE 2\n" + (0 until 8).joinToString("\n") { "$v $v $v" }

    /** Imports a flat LUT (every point [v]) the way the app does – through [LutStore.importAll] – and returns its name. */
    private fun import(v: Float): String {
        val f = File(ctx.cacheDir, "Reload.cube").apply { writeText(cube(v)) }
        return LutStore.importAll(ctx, listOf(Uri.fromFile(f))).names.single()
    }

    @Test fun theSameNodeSeesALutImportedAgainUnderItsName() {
        val name = import(0.2f)
        val n = GradeNode(1, "P", lut = name)
        assertEquals(0.2f, n.params().lut!!.data[0], 1e-6f)
        import(0.8f)
        assertEquals(0.8f, n.params().lut!!.data[0], 1e-6f)
        // the export and the pre-render reach the node through its effects
        val fx = ClipGrade(listOf(n)).effects(null).first() as GradeNodeEffect
        assertEquals(0.8f, fx.p.lut!!.data[0], 1e-6f)
    }

    @Test fun aNodeBroughtBackByUndoSeesTheNewTable() {
        val name = import(0.3f)
        val old = GradeNode(1, "P", lut = name, lutMix = 0.5f)
        old.params()
        // the edit that came with the import is a new node; undo puts the old object back
        val edited = old.copy(lutMix = 1f)
        import(0.7f)
        assertEquals(0.7f, edited.params().lut!!.data[0], 1e-6f)
        assertEquals(0.7f, old.params().lut!!.data[0], 1e-6f)
    }

    @Test fun withOpenDrtBothTheSdrAndTheHlgValuesAreBakedAgain() {
        val name = import(0.2f)
        val n = GradeNode(2, "P", lut = name, drt = Drt())
        val s1 = n.params(false).lut!!.applyTetrahedral(0.5f, 0.5f, 0.5f).toList()
        val h1 = n.params(true).lut!!.applyTetrahedral(0.5f, 0.5f, 0.5f).toList()
        import(0.8f)
        assertNotEquals(s1, n.params(false).lut!!.applyTetrahedral(0.5f, 0.5f, 0.5f).toList())
        assertNotEquals(h1, n.params(true).lut!!.applyTetrahedral(0.5f, 0.5f, 0.5f).toList())
    }

    @Test fun anOpenDrtBakeIsNeverReusedForOtherContentsUnderTheSameName() {
        // a bake that was running with the old table when the new one came in stores its result under the name after
        // the cache was emptied: the next bake with the new table must not get it back
        fun flat(v: Float) = CubeLut("Same", 2, FloatArray(24) { v }, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))
        val a = OpenDrt.composite(flat(0.2f), 1f, Drt())
        val b = OpenDrt.composite(flat(0.8f), 1f, Drt())
        assertNotSame(a, b)
        assertNotEquals(a.applyTetrahedral(0.5f, 0.5f, 0.5f).toList(), b.applyTetrahedral(0.5f, 0.5f, 0.5f).toList())
        // the same table object: the same bake (the GPU uploads it once)
        val base = flat(0.4f)
        assertSame(OpenDrt.composite(base, 1f, Drt()), OpenDrt.composite(base, 1f, Drt()))
    }

    @Test fun valuesAreReusedWhenNothingTheyReadChanged() {
        val name = import(0.2f)
        val n = GradeNode(1, "P", lut = name)
        assertSame(n.params(), n.params())
        val plain = GradeNode(3, "P", contrast = 1.2f)
        val p = plain.params()
        import(0.6f)
        // a node without a LUT reads nothing from the store: an import doesn't compute it again
        assertSame(p, plain.params())
        assertSame(n.params(), n.params())
    }
}
