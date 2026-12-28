package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Backups
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.PackageZip
import se.gendut.klipp.engine.ProjectPackage
import se.gendut.klipp.engine.SaveFaults
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Projects as packages: exported, imported, backed up – and what is left when the writing or the reading fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75ControllerPackageTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    private fun ids() = fx.controller.listProjects().map { it.id }.toSet()
    private fun startOf(id: Int) = Str.t(id, "§").substringBefore("§")
    private fun whole(name: String) = desk.file(name).inputStream().use { ProjectPackage.verify(it) }
    private fun said() = fx.messages.toList().also { fx.messages.clear() }
    private fun idle() { assertNull(fx.controller.packProgress); assertNull(fx.controller.packWhat) }

    /** Imports [from] and gives the new project's id. */
    private fun imported(from: Uri): String {
        val before = ids()
        fx.run { importProject(from) }
        idle()
        return (ids() - before).single()
    }

    private fun side(id: String) = JSONObject(fx.side(id).readText())
    private fun link(id: String, item: Long) = K75ControllerDesk.objs(side(id).getJSONArray("media")).first { it.getLong("item") == item }.getString("uri")

    @Test fun aPackageWithoutMediaLinksTheSameFiles() {
        desk.openFilm()
        ExportSettings.save(fx.context, "film", ExportSettings(height = 720))
        fx.run { addMarker(1f) }
        fx.run { exportProject("film", false, desk.uri("out.klipp")) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_exported)), said())
        idle()
        assertTrue(whole("out.klipp").ok)
        val id = imported(desk.uri("out.klipp"))
        val name = Str.t(R.string.projectcontroller_imported_name, "Filmen")
        assertEquals("told apart from the one here", listOf(Str.t(R.string.projectcontroller_imported, name)), said())
        assertEquals(name, fx.controller.listProjects().first { it.id == id }.name)
        assertEquals(desk.uri("beach.mp4").toString(), link(id, 1))
        assertEquals(720, ExportSettings.load(fx.context, id).height)
        assertFalse("the settings are not in the side file", side(id).has("exportSettings"))
        assertEquals("film", fx.controller.currentId)
        fx.run { openProject(id) }
        assertEquals("the unsaved marker went along", 1, fx.seq.markers.size)
        assertEquals(0, fx.controller.missingCount)
    }

    @Test fun aPackageWithMediaBringsTheFiles() {
        desk.openFilm(size = 70_000)
        fx.run { exportProject("film", true, desk.uri("out.klipp")) }
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_exported_media, 2, 2)), said())
        val beach = desk.file("beach.mp4").readBytes()
        desk.file("beach.mp4").delete(); desk.file("forest.mp4").delete()
        val id = imported(desk.uri("out.klipp"))
        val file = File(Uri.parse(link(id, 1)).path!!)
        assertEquals(File(fx.context.filesDir, "media/$id"), file.parentFile)
        assertArrayEquals(beach, file.readBytes())
        fx.run { openProject(id) }
        assertEquals(0, fx.controller.missingCount)
        assertEquals(Uri.fromFile(file), fx.controller.originalUriOf(1))
        // deleted, its files go with it
        fx.run { openProject("film") }
        fx.run { deleteProject(id) }
        assertFalse(file.exists())
    }

    @Test fun mediaThatCantBeReadAreCounted() {
        desk.openFilm(missing = setOf(2))
        fx.messages.clear()
        fx.run { exportProject("film", true, desk.uri("out.klipp")) }
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_exported_missing, 1, 1)), said())
        assertFalse(whole("out.klipp").complete)
        val id = imported(desk.uri("out.klipp"))
        assertEquals(listOf(Str.t(R.string.projectcontroller_imported_incomplete, Str.t(R.string.projectcontroller_imported_name, "Filmen"), 1)), said())
        assertTrue(link(id, 1).startsWith("file:"))
        assertEquals("still where it was", desk.uri("forest.mp4").toString(), link(id, 2))
    }

    @Test fun aFileThatIsReplacedIsReplacedWhole() {
        desk.openFilm(size = 70_000)
        desk.put("old.klipp", "earlier file".toByteArray())
        fx.run { exportProject("film", true, desk.uri("old.klipp")) }
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_exported_media, 2, 2)), said())
        assertTrue(whole("old.klipp").ok)
        assertEquals("no copy of the earlier one is needed", emptyList<Any>(), fx.controller.keptPackages())
    }

    @Test fun aWriteThatBreaksPutsTheEarlierFileBack() {
        desk.openFilm(size = 70_000)
        desk.put("old.klipp", "earlier file".toByteArray())
        SaveFaults.arm(SaveFaults.At.PACKAGE_WRITE)
        fx.run { exportProject("film", true, desk.uri("old.klipp")) }
        assertEquals(PackageFailure("film", "Filmen", Str.t(R.string.projectcontroller_export_failed_earlier_unchanged, "Card removed (test fault)")), fx.controller.packageFailure)
        assertEquals("earlier file", desk.file("old.klipp").readText())
        assertEquals(emptyList<Any>(), fx.controller.keptPackages())
        idle()
        fx.run { exportProject("film", true, desk.uri("new.klipp")) }
        assertNull("the next one is judged on its own", fx.controller.packageFailure)
    }

    @Test fun anEarlierFileThatCantBePutBackIsKeptAndSaved() {
        desk.openFilm(size = 70_000)
        desk.put("old.klipp", "earlier file".toByteArray())
        SaveFaults.arm(SaveFaults.At.PACKAGE_WRITE)
        SaveFaults.arm(SaveFaults.At.PACKAGE_RESTORE)
        fx.run { exportProject("film", true, desk.uri("old.klipp")) }
        assertEquals(Str.t(R.string.projectcontroller_export_failed_earlier_kept, "Card removed (test fault)"), fx.controller.packageFailure!!.message)
        val (key, name) = fx.controller.keptPackages().single()
        assertEquals("old.klipp", name)
        said()
        // a save that fails keeps it
        K75ControllerFiles.readOnly = true
        fx.run { saveKept(key, desk.uri("saved.klipp")) }
        assertTrue(said().single().startsWith(startOf(R.string.projectcontroller_kept_save_failed)))
        assertEquals(1, fx.controller.keptPackages().size)
        K75ControllerFiles.readOnly = false
        // and one over another file replaces that
        desk.put("saved.klipp", "something else".toByteArray())
        fx.run { saveKept(key, desk.uri("saved.klipp")) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_kept_saved)), said())
        assertEquals("earlier file", desk.file("saved.klipp").readText())
        assertEquals(emptyList<Any>(), fx.controller.keptPackages())
        fx.run { saveKept(key, desk.uri("again.klipp")) }
        assertEquals("gone", listOf(Str.t(R.string.projectcontroller_kept_save_failed, Str.t(R.string.projectcontroller_package_read_failed))), said())
        assertFalse(desk.file("again.klipp").exists())
        idle()
    }

    @Test fun onlyKeptFilesAreDropped() {
        val dir = File(fx.context.filesDir, "package-replace").apply { mkdirs() }
        File(dir, "5_a.klipp").writeText("a"); File(dir, "6_b.klipp").writeText("b"); File(dir, "7_c.klipp.part").writeText("half")
        val outside = File(fx.context.filesDir, "outside.klipp").apply { writeText("mine") }
        assertEquals(listOf("5_a.klipp" to "a.klipp", "6_b.klipp" to "b.klipp"), fx.controller.keptPackages())
        fx.run { dropKept("../outside.klipp"); dropKept("nothing"); dropKept("5_a.klipp") }
        assertTrue(outside.exists())
        assertEquals(listOf("6_b.klipp"), fx.controller.keptPackages().map { it.first })
        fx.run { saveKept("6_b.klipp", desk.uri("b.klipp")) }
        assertEquals("b", desk.file("b.klipp").readText())
        assertEquals(emptyList<Any>(), fx.controller.keptPackages())
    }

    @Test fun anExportThatCantBeMadeIsSaid() {
        desk.openFilm()
        K75ControllerFiles.readOnly = true
        fx.run { exportProject("film", false, desk.uri("out.klipp")) }
        assertTrue(said().single().startsWith(startOf(R.string.projectcontroller_export_project_failed)))
        assertNull("nothing less to offer", fx.controller.packageFailure)
        fx.run { exportProject("film", true, desk.uri("out.klipp")) }
        assertEquals("film", fx.controller.packageFailure!!.id)
        assertEquals(emptyList<String>(), said())
        K75ControllerFiles.readOnly = false
        assertFalse(desk.file("out.klipp").exists())
        SaveFaults.arm(SaveFaults.At.PROJECT_FILE)
        fx.run { exportProject("film", false, desk.uri("out.klipp")) }
        assertEquals("not the older work", Str.t(R.string.projectcontroller_copy_save_failed), said().last())
        assertFalse(desk.file("out.klipp").exists())
        idle()
        // (the project isn't held any more)
        fx.write("two", "Andra")
        fx.run { exportProject("gone", false, desk.uri("out.klipp")) }
        fx.run { deleteProject("two") }
        assertFalse("two" in ids())
    }

    @Test fun oneAtATimeAndNothingIsDeletedMeanwhile() {
        desk.openFilm()
        fx.write("two", "Andra")
        desk.put("in.klipp", ByteArray(5))
        fx.run { setBackupFolder(desk.tree("backup")) }
        fx.run {
            exportProject("two", false, desk.uri("a.klipp"))
            exportProject("film", false, desk.uri("b.klipp"))
            importProject(desk.uri("in.klipp"))
            backupProject("film", "Filmen")
            saveKept("x", desk.uri("c.klipp"))
            deleteProject("two")
        }
        val wait = Str.t(R.string.projectcontroller_pack_wait, Str.t(R.string.projectcontroller_pack_exporting, "Andra"))
        val said = said()
        assertEquals(4, said.count { it == wait })
        assertTrue(Str.t(R.string.projectcontroller_delete_while_packing) in said)
        assertTrue(Str.t(R.string.projectcontroller_exported) in said)
        assertTrue(whole("a.klipp").ok)
        for (n in listOf("b.klipp", "c.klipp")) assertFalse(n, desk.file(n).exists())
        assertTrue("two" in ids())
        idle()
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { z -> for ((n, t) in entries) { z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    }.toByteArray()

    @Test fun aFileThatIsNoProjectLeavesNothing() {
        desk.openFilm()
        val project = PackageZip.PROJECT to ProjectCoverageFilm.file(ProjectCoverageFilm.content())
        val sideFile = PackageZip.SIDE to "{}"
        val listed = JSONArray().put(JSONObject().put("item", 1).put("name", "a").put("file", "media/1_a").put("size", 3))
        val none = Str.t(R.string.projectcontroller_not_a_package)
        val cases = listOf(
            zip("notes.txt" to "hi") to none,
            zip(project, sideFile) to none,
            zip(project, PackageZip.MANIFEST to "{\"format\":1}") to none,
            zip(project, sideFile, PackageZip.MANIFEST to "{\"format\":99}") to Str.t(R.string.projectcontroller_package_newer),
            zip(project, sideFile, PackageZip.MANIFEST to JSONObject().put("format", 1).put("media", listed).toString()) to none,
            zip(project, sideFile, "media/1_a" to "toolong", PackageZip.MANIFEST to JSONObject().put("format", 1).put("media", listed).toString()) to none,
        )
        val before = fx.dir.list()!!.toSet()
        for ((i, c) in cases.withIndex()) {
            fx.run { importProject(desk.put("in$i.klipp", c.first)) }
            assertEquals("case $i", listOf(Str.t(R.string.projectcontroller_import_project_failed, c.second)), said())
            assertEquals(before, fx.dir.list()!!.toSet())
            assertEquals(emptyList<String>(), File(fx.context.filesDir, "media").list().orEmpty().toList())
            idle()
        }
        fx.run { importProject(desk.uri("gone.klipp")) }
        assertTrue(said().single().startsWith(startOf(R.string.projectcontroller_import_project_failed)))
        assertEquals(before, fx.dir.list()!!.toSet())
    }

    @Test fun aPackageWithoutANameGetsOne() {
        desk.openFilm()
        val bytes = zip(PackageZip.PROJECT to ProjectCoverageFilm.file(ProjectCoverageFilm.content()), PackageZip.SIDE to "{}", PackageZip.MANIFEST to "{\"format\":1}")
        val id = imported(desk.put("in.klipp", bytes))
        val name = Str.t(R.string.projectcontroller_project_fallback_name)
        assertEquals(listOf(Str.t(R.string.projectcontroller_imported, name)), said())
        assertEquals(name, side(id).getJSONObject("meta").getString("name"))
    }

    // ---------------------------------------------------------------- the project's LUTs

    private val luts get() = File(fx.context.filesDir, "luts")
    private fun cube(v: String) = "LUT_3D_SIZE 2\n" + List(8) { "$v $v $v" }.joinToString("\n") + "\n"

    private fun exportWithLut() {
        desk.openFilm()
        fx.controller.extraSave = { JSONObject().put("look", JSONObject().put("lut", "Look A")) }
        fx.run { exportProject("film", false, desk.uri("out.klipp")) }
    }

    @Test fun aLutGoesWithTheProject() {
        luts.mkdirs()
        File(luts, "Look A.cube").writeText(cube("0.5"))
        exportWithLut()
        assertEquals(listOf(Str.t(R.string.projectcontroller_exported)), said())
        File(luts, "Look A.cube").delete()
        val id = imported(desk.uri("out.klipp"))
        assertEquals(cube("0.5"), File(luts, "Look A.cube").readText())
        assertEquals("Look A", side(id).getJSONObject("extra").getJSONObject("look").getString("lut"))
        // another LUT of the same name here: neither is lost
        File(luts, "Look A.cube").writeText(cube("0.25"))
        val second = imported(desk.uri("out.klipp"))
        val name = side(second).getJSONObject("extra").getJSONObject("look").getString("lut")
        assertTrue(name, name.startsWith("Look A - "))
        assertEquals(cube("0.5"), File(luts, "$name.cube").readText())
        assertEquals(cube("0.25"), File(luts, "Look A.cube").readText())
    }

    @Test fun aLutThatIsGoneIsSaidAtBothEnds() {
        exportWithLut()
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_resources_left_out, 1, Str.t(R.string.projectcontroller_exported), 1)), said())
        imported(desk.uri("out.klipp"))
        val done = Str.t(R.string.projectcontroller_imported, Str.t(R.string.projectcontroller_imported_name, "Filmen"))
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_resources_not_brought, 1, done, 1)), said())
    }

    // ---------------------------------------------------------------- backups

    private fun backups() = desk.file("backup").list().orEmpty().toList()

    @Test fun aBackupIsKnownUntilTheProjectChanges() {
        desk.openFilm()
        desk.file("backup").mkdirs()
        fx.run { backupProject("film", "Filmen") }
        assertEquals("no folder chosen", emptyList<String>(), said())
        assertNull(fx.controller.backupFolderName())
        fx.run { setBackupFolder(desk.tree("backup")) }
        assertEquals("backup", fx.controller.backupFolderName())
        assertEquals(Backups.Status.NEVER, fx.controller.backupStatus("film").second)
        fx.run { backupProject("film", "Filmen") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_backup_done, "backup")), said())
        val (last, status) = fx.controller.backupStatus("film")
        assertEquals(Backups.Status.CURRENT, status)
        assertTrue(last!!.complete)
        assertEquals(listOf(last.file), backups())
        assertTrue(whole("backup/${last.file}").ok)
        fx.run { addMarker(1f) }
        fx.call { save() }
        assertEquals(Backups.Status.CHANGED, fx.controller.backupStatus("film").second)
        idle()
    }

    @Test fun aBackupWithoutAllItsMediaSaysSo() {
        desk.openFilm(missing = setOf(1))
        desk.file("backup").mkdirs()
        fx.messages.clear()
        fx.run { setBackupFolder(desk.tree("backup")); backupProject("film", "Filmen") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_backup_incomplete, 1)), said())
        assertFalse(fx.controller.backupStatus("film").first!!.complete)
    }

    /**
     * A closed project whose side file and its backup are damaged: read as one without media, it was backed up without a
     * film and called complete. And looking at its status kept another rescue copy of the damaged file each time.
     */
    @Test fun aProjectWithADamagedSideFileIsNotBackedUpAsComplete() {
        desk.openFilm()
        fx.write("two", "Andra", desk.links(1L to desk.uri("beach.mp4")))
        fx.side("two").writeText("{\"media\":[{\"item\":1")
        desk.file("backup").mkdirs()
        fx.run { setBackupFolder(desk.tree("backup")) }
        val before = fx.dir.list()!!.toSet()
        repeat(3) { fx.controller.backupStatus("two"); Thread.sleep(2) }
        assertEquals("only looked at", before, fx.dir.list()!!.toSet())
        fx.messages.clear()
        fx.run { backupProject("two", "Andra") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_backup_failed, Str.t(R.string.projectcontroller_side_refused))), said())
        assertEquals(emptyList<String>(), backups())
        assertEquals(Backups.Status.NEVER, fx.controller.backupStatus("two").second)
        idle()
    }

    @Test fun aFailedBackupLeavesTheEarlierOnes() {
        desk.openFilm()
        desk.put("backup/earlier.klipp", "earlier".toByteArray())
        fx.run { setBackupFolder(desk.tree("backup")) }
        K75ControllerFiles.refuseNew = true
        fx.run { backupProject("film", "Filmen") }
        assertTrue(said().single().startsWith(startOf(R.string.projectcontroller_backup_failed)))
        K75ControllerFiles.refuseNew = false
        K75ControllerFiles.readOnly = true
        fx.run { backupProject("film", "Filmen") }
        assertTrue(said().single().startsWith(startOf(R.string.projectcontroller_backup_failed)))
        K75ControllerFiles.readOnly = false
        SaveFaults.arm(SaveFaults.At.PROJECT_FILE)
        fx.run { backupProject("film", "Filmen") }
        assertEquals(Str.t(R.string.projectcontroller_copy_save_failed), said().last())
        assertEquals("the half one is gone", listOf("earlier.klipp"), backups())
        assertEquals("earlier", desk.file("backup/earlier.klipp").readText())
        assertEquals(Backups.Status.NEVER, fx.controller.backupStatus("film").second)
        assertEquals("the folder is still the one", "backup", fx.controller.backupFolderName())
        idle()
    }

    @Test fun aLostFolderIsAskedForAgain() {
        desk.openFilm()
        fx.run { setBackupFolder(Uri.parse("content://${K75ControllerFiles.AUTHORITY}/moved")) }
        fx.run { backupProject("film", "Filmen") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_backup_folder_lost)), said())
        assertNull(fx.controller.backupFolderName())
        idle()
    }

    @Test fun aBackupThatIsRecordedStaysWhenItIsCancelled() {
        desk.openFilm()
        desk.file("backup").mkdirs()
        fx.run { setBackupFolder(desk.tree("backup")) }
        SaveFaults.arm(SaveFaults.At.CANCEL_AFTER_BACKUP)
        fx.run { backupProject("film", "Filmen") }
        assertEquals(emptyList<String>(), said())
        val (last, status) = fx.controller.backupStatus("film")
        assertEquals(Backups.Status.CURRENT, status)
        assertEquals("the file it names is there", listOf(last!!.file), backups())
        idle()
    }
}
