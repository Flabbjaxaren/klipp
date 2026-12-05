package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.LutStore
import java.io.File

/**
 * F58: a .cube imported under a name already in use changes nothing in the project, so the preview – whose passes hold
 * the values they were built with – went on showing the old table while an export showed the new one. The store now
 * raises a UI revision the preview follows ([se.gendut.klipp.PlaybackSync]) for every import, replacement and delete.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LutRevisionTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = File(ctx.cacheDir, "lutrev-${System.nanoTime()}").apply { mkdirs() }

    @After fun tearDown() { LutStore.delete(listOf("LUT")); dir.deleteRecursively() }

    private fun cube(sub: String, f: (Double, Double, Double) -> DoubleArray): Uri {
        val n = 2
        val sb = StringBuilder("LUT_3D_SIZE $n\n")
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) f(r.toDouble(), g.toDouble(), b.toDouble()).let { sb.append("${it[0]} ${it[1]} ${it[2]}\n") }
        // (a file Uri has no display name: the store names it "LUT", as it names every unnamed one)
        return Uri.fromFile(File(File(dir, sub).apply { mkdirs() }, "LUT.cube").apply { writeText(sb.toString()) })
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun anImportUnderANameInUseRaisesTheRevisionThePreviewFollows() {
        LutStore.init(ctx)
        idle()
        val red = cube("a") { r, g, b -> doubleArrayOf(0.5 + r * 0.5, g * 0.3, b * 0.3) }
        val green = cube("b") { r, g, b -> doubleArrayOf(r * 0.3, 0.5 + g * 0.5, b * 0.3) }
        assertEquals(listOf("LUT"), LutStore.importAll(ctx, listOf(red)).names)
        idle()
        val r0 = LutStore.revision
        val id0 = LutStore.cacheId("LUT")
        assertEquals(listOf("LUT"), LutStore.importAll(ctx, listOf(green)).names)
        idle()
        assertNotEquals("the contents changed", id0, LutStore.cacheId("LUT"))
        assertTrue("the preview isn't told: revision $r0 → ${LutStore.revision}", LutStore.revision > r0)
        // a delete too
        val r1 = LutStore.revision
        LutStore.delete(listOf("LUT")); idle()
        assertTrue(LutStore.revision > r1)
    }

    /** The preview follows the revision: PlaybackSync refreshes playback on it (and a paused frame is drawn again). */
    @Test fun thePreviewRefreshesOnTheRevision() {
        val src = File("src/main/java/se/gendut/klipp/RealMode.kt").readText()
        assertTrue("PlaybackSync doesn't follow LutStore.revision", Regex("""LaunchedEffect\(lutRevision\)[\s\S]{0,200}playback\.refresh\(""").containsMatchIn(src))
        val pb = File("src/main/java/se/gendut/klipp/engine/Playback.kt").readText()
        assertTrue("a paused frame isn't drawn again for a new LUT", "LutStore.generation != shownLuts" in pb)
    }
}
