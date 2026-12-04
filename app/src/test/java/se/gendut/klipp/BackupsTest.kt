package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Backups
import se.gendut.klipp.engine.ProjectPackage
import se.gendut.klipp.engine.ProjectResources
import java.io.ByteArrayOutputStream
import java.io.File

/** Backups: the fingerprint follows the content (not the save time), and what is recorded comes back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aSaveWithoutAnEditIsNoChange() {
        val f = tmp.newFile("p.fcproj").apply { writeText("PROJECT") }
        val side = JSONObject().put("media", org.json.JSONArray()).put("meta", JSONObject().put("modified", 1L))
        val a = Backups.fingerprint(f, side)
        assertEquals("only the save time differs", a, Backups.fingerprint(f, JSONObject(side.toString()).put("meta", JSONObject().put("modified", 2L))))
        f.writeText("PROJECT2")
        assertNotEquals("an edit", a, Backups.fingerprint(f, side))
        assertNotEquals("a grade", a, Backups.fingerprint(tmp.newFile("q.fcproj").apply { writeText("PROJECT") }, JSONObject(side.toString()).put("extra", JSONObject().put("g", 1))))
    }

    @Test fun theLastBackupIsRemembered() {
        val c = RuntimeEnvironment.getApplication()
        assertEquals(Backups.Status.NEVER, Backups.status(Backups.last(c, "p9"), "x"))
        Backups.record(c, "p9", Backups.Last(123L, "Sommar 2026-11-11 1420.klipp", "fp", complete = false))
        val l = Backups.last(c, "p9")!!
        assertEquals(123L, l.time)
        assertEquals(false, l.complete)
        assertEquals(Backups.Status.CURRENT, Backups.status(l, "fp"))
        assertEquals(Backups.Status.CHANGED, Backups.status(l, "other"))
        Backups.forget(c, "p9")
        assertEquals(null, Backups.last(c, "p9"))
    }

    private fun cube(shift: Float): String = buildString {
        append("LUT_3D_SIZE 2\n")
        for (b in 0..1) for (g in 0..1) for (r in 0..1) append("${(r + shift).coerceIn(0f, 1f)} $g $b\n")
    }

    private val project = "{\"items\":[{\"style\":{\"font\":\"Acme\"}}]}".toByteArray()
    private fun side() = JSONObject().put("media", org.json.JSONArray()).put("extra", JSONObject().put("lut", "Looks/Brand"))

    /** Rewrites [f] later than it was written (as an import some time after does). */
    private fun replace(f: File, bytes: ByteArray) { val t = f.lastModified(); f.writeBytes(bytes); f.setLastModified(t + 5_000) }

    /**
     * F86: a LUT or font the project uses, imported again under the same name, changes its look with neither project
     * file changing – the backup holds the old bytes, so the status is "changed"; the same bytes again are not.
     */
    @Test fun aLutOrFontReplacedUnderTheSameNameIsAChange() {
        val luts = tmp.newFolder("luts").also { File(it, "Looks").mkdirs() }
        val fonts = tmp.newFolder("fonts")
        val lut = File(luts, "Looks/Brand.cube").apply { writeText(cube(0.1f)) }
        val font = File(fonts, "Acme.ttf").apply { writeBytes(ByteArray(300) { 1 }) }
        fun now() = Backups.fingerprint(project, side(), Backups.resources(project, side(), luts, fonts))
        val backedUp = now()
        val last = Backups.Last(1L, "b.klipp", backedUp, complete = true)
        assertEquals(Backups.Status.CURRENT, Backups.status(last, now()))

        replace(lut, cube(0.2f).toByteArray())
        assertEquals("another LUT under the same name", Backups.Status.CHANGED, Backups.status(last, now()))
        replace(lut, cube(0.1f).toByteArray())
        assertEquals("the same LUT again", Backups.Status.CURRENT, Backups.status(last, now()))

        replace(font, ByteArray(300) { 2 })
        assertEquals("another font under the same name", Backups.Status.CHANGED, Backups.status(last, now()))
        replace(font, ByteArray(300) { 1 })
        assertEquals(Backups.Status.CURRENT, Backups.status(last, now()))
        assertNotEquals("a project with them is not fingerprinted as one without", Backups.fingerprint(project, side()), backedUp)

        lut.delete()
        assertEquals("the LUT gone", Backups.Status.CHANGED, Backups.status(last, now()))
    }

    /**
     * F86: a backup's fingerprint takes the LUTs and fonts as they were packed – the same as the status reads from the
     * files when nothing changed since, and the order they are listed in doesn't matter.
     */
    @Test fun aBackupFingerprintsTheResourcesItPacked() {
        val luts = tmp.newFolder("luts").also { File(it, "Looks").mkdirs() }
        val fonts = tmp.newFolder("fonts")
        val lut = File(luts, "Looks/Brand.cube").apply { writeText(cube(0.1f)) }
        File(fonts, "Acme.ttf").writeBytes(ByteArray(300) { 1 })
        val w = ProjectPackage.write(ByteArrayOutputStream(), project, side(), null, emptyList(), "test",
            resources = ProjectResources.files(ProjectResources.referenced(project, side()), luts, fonts))
        assertEquals(setOf(ProjectResources.LUT to "Looks/Brand", ProjectResources.FONT to "Acme"), w.resourceSha.keys)
        val packed = Backups.resources(project, side(), luts, fonts, packed = w.resourceSha)
        val fp = Backups.fingerprint(project, side(), packed)
        assertEquals(fp, Backups.fingerprint(project, side(), Backups.resources(project, side(), luts, fonts)))
        assertEquals(fp, Backups.fingerprint(project, side(), packed.reversed()))
        // packed, then replaced: the backup holds the earlier LUT
        replace(lut, cube(0.3f).toByteArray())
        assertNotEquals(fp, Backups.fingerprint(project, side(), Backups.resources(project, side(), luts, fonts)))
        assertEquals("what was packed stands for the file", fp, Backups.fingerprint(project, side(), Backups.resources(project, side(), luts, fonts, packed = w.resourceSha)))
    }
}
