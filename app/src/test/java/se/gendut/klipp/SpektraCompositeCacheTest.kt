package se.gendut.klipp

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CubeLut
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.Spektra
import java.io.File

/**
 * The film bake's cache ([Spektra.composite]) keys on the base LUT's name, but a LUT imported again keeps its name
 * with other contents: a bake may only be reused for the same table object. (A bake still running with the old table
 * when the new one came in stores its result after [Spektra.clearCache] – left as an entry under the same key.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpektraCompositeCacheTest {
    @Before fun data() {
        Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }
        Spektra.clearCache()
    }

    /** A 2³ table that maps every color to [v]. */
    private fun flat(name: String, v: Float) = CubeLut(name, 2, FloatArray(2 * 2 * 2 * 3) { v }, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))

    private fun mid(l: CubeLut) = l.applyTetrahedral(0.5f, 0.5f, 0.5f)[1]

    @Test fun aNewTableUnderTheSameNameIsBakedAgain() {
        val old = Spektra.composite(flat("Look", 0.1f), 1f, Film())
        // the old table's bake is still there under the same key (as a bake finishing after clearCache leaves it)
        val new = Spektra.composite(flat("Look", 0.9f), 1f, Film())
        assertTrue("a different table under the same name got the old bake", old !== new)
        assertNotEquals(mid(old), mid(new), 1e-3f)
    }

    @Test fun aNewTableAfterClearingIsBakedAgain() {
        val a = flat("Look", 0.1f)
        val old = Spektra.composite(a, 1f, Film())
        Spektra.clearCache()
        val new = Spektra.composite(flat("Look", 0.9f), 1f, Film())
        assertNotEquals(mid(old), mid(new), 1e-3f)
    }

    @Test fun theSameTableAndNoTableReuseTheirBake() {
        val a = flat("Look", 0.4f)
        assertSame(Spektra.composite(a, 1f, Film()), Spektra.composite(a, 1f, Film()))
        assertSame(Spektra.composite(null, 0f, Film()), Spektra.composite(null, 0f, Film()))
    }
}
