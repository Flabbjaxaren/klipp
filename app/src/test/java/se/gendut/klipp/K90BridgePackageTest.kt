package se.gendut.klipp

import java.lang.reflect.InvocationTargetException
import se.gendut.klipp.engine.ProjectPackage
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SaveFaults

/** The bridge's package, backup and kept-file operations, checked against the bytes on disk. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90BridgePackageTest {
    private val fx = ProjectCoverageFixture()
    private val bridge = K75BridgeCalls()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(fx).around(bridge)

    private lateinit var desk: K75ControllerDesk
    private var faultsWere = false
    private val earlier = "earlier file".toByteArray()

    @Before fun setUp() {
        faultsWere = SaveFaults.enabled
        desk = K75ControllerDesk(fx)
        desk.openFilm(size = 70_000)
        McpBridge.attach(fx.state, AppUi(), fx.controller)
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
        SaveFaults.enabled = true
        SaveFaults.clear()
    }

    @After fun tearDown() {
        try {
            SaveFaults.clear()
            SaveFaults.enabled = faultsWere
            K75ControllerFiles.readOnly = false
            K75ControllerFiles.refuseNew = false
        } finally {
            desk.close()
        }
    }


    private fun fault(vararg args: Pair<String, Any?>): String {
        val a = k75Json(*args)
        val reply = bridge.onWorker({ fx.run { } }) {
            (K75BridgeCalls.function("saveFault", JSONObject::class.java).invoke(McpBridge, a) as JSONArray)
                .getJSONObject(0).getString("text")
        }
        fx.run { }
        return reply
    }

    private fun json(vararg args: Pair<String, Any?>) = JSONObject(fault(*args))
    private fun kept() = JSONArray(fault("op" to "kept"))
    private fun whole(name: String) = desk.file(name).inputStream().use { assertTrue(ProjectPackage.verify(it).ok) }

    private fun assertSize(name: String, reply: JSONObject) {
        val size = reply.getLong("size")
        assertTrue("size $size", size == -1L || size == desk.file(name).length())
    }

    private fun export(name: String, media: Boolean) =
        json("op" to "export", "id" to "film", "media" to media, "uri" to desk.uri(name).toString())

    private fun doc(name: String) =
        json("op" to "doc", "tree" to desk.tree("out").toString(), "name" to name)

    private fun keepEarlier(): String {
        desk.put("old.klipp", earlier)
        fault("op" to "arm", "at" to SaveFaults.At.PACKAGE_WRITE.name)
        fault("op" to "arm", "at" to SaveFaults.At.PACKAGE_RESTORE.name)
        export("old.klipp", true)
        return kept().getJSONObject(0).getString("key")
    }

    private fun saveKept(key: String, name: String) =
        json("op" to "save_kept", "key" to key, "uri" to desk.uri(name).toString())

    @Test fun aDocumentIsCreatedOnceAndThenFound() {
        desk.file("out").mkdirs()
        val first = doc("new.klipp")
        val file = desk.file("out/new.klipp")
        assertTrue(file.isFile)
        assertEquals(0L, file.length())
        file.writeBytes(earlier)
        val second = doc("new.klipp")
        assertEquals(first.getString("uri"), second.getString("uri"))
        assertArrayEquals(earlier, file.readBytes())
        assertEquals(listOf("new.klipp"), desk.file("out").list()!!.toList())
    }

    @Test fun aRefusedNewFileIsAnError() {
        desk.file("out").mkdirs()
        doc("allowed.klipp") // the operation itself works
        K75ControllerFiles.refuseNew = true
        val e = assertThrows(java.util.concurrent.ExecutionException::class.java) { doc("denied.klipp") }
        assertEquals("could not create", (e.cause as InvocationTargetException).targetException.message)
        assertFalse(desk.file("out/denied.klipp").exists())
    }

    @Test fun exportWithoutMediaWritesAWholePackage() {
        desk.put("plain.klipp", ByteArray(0))
        val reply = export("plain.klipp", false)
        whole("plain.klipp")
        assertSize("plain.klipp", reply)
        assertEquals(0, reply.getJSONArray("kept").length())
        val bytes = desk.file("plain.klipp").readBytes()
        desk.put("cut.klipp", bytes.copyOf(bytes.size / 2))
        desk.file("cut.klipp").inputStream().use { assertFalse(ProjectPackage.verify(it).ok) }
    }

    @Test fun exportWithMediaIsLargerAndWhole() {
        desk.put("plain.klipp", ByteArray(0))
        desk.put("full.klipp", ByteArray(0))
        export("plain.klipp", false)
        val reply = export("full.klipp", true)
        whole("full.klipp")
        assertSize("full.klipp", reply)
        assertTrue(desk.file("full.klipp").length() > desk.file("plain.klipp").length())
    }

    @Test fun aFailedExportPutsTheEarlierFileBack() {
        desk.put("old.klipp", earlier)
        fault("op" to "arm", "at" to SaveFaults.At.PACKAGE_WRITE.name)
        val reply = export("old.klipp", true)
        assertArrayEquals(earlier, desk.file("old.klipp").readBytes())
        assertEquals(0, reply.getJSONArray("kept").length())
        assertEquals(0, kept().length())
    }

    @Test fun backupGoesToTheChosenFolder() {
        desk.file("backups").mkdirs()
        val tree = desk.tree("backups").toString()
        assertEquals(tree, json("op" to "backup_folder", "tree" to tree).getString("folder"))
        assertTrue(json("op" to "backup", "id" to "film").has("last"))
        val made = desk.file("backups").walk().filter { it.isFile }.toList()
        assertTrue(made.isNotEmpty())
        made.forEach { file -> file.inputStream().use { assertTrue(ProjectPackage.verify(it).ok) } }
    }

    @Test fun backupWithoutAFolderRecordsNothing() {
        assertFalse(json("op" to "backup", "id" to "film").has("last"))
    }

    @Test fun anEarlierFileThatCantBePutBackIsListed() {
        assertEquals(0, kept().length())
        val key = keepEarlier()
        assertEquals(1, kept().length())
        assertEquals(key, kept().getJSONObject(0).getString("key"))
        assertEquals("old.klipp", kept().getJSONObject(0).getString("name"))
    }

    @Test fun aKeptFileSurvivesAWriteError() {
        val key = keepEarlier()
        val there = "something else".toByteArray()
        desk.put("saved.klipp", there)
        K75ControllerFiles.readOnly = true
        val reply = saveKept(key, "saved.klipp")
        assertEquals(key, reply.getJSONArray("kept").getString(0))
        assertArrayEquals(there, desk.file("saved.klipp").readBytes())
        K75ControllerFiles.readOnly = false
        saveKept(key, "saved.klipp")
        assertArrayEquals(earlier, desk.file("saved.klipp").readBytes())
    }

    @Test fun aSavedKeptFileHasTheEarlierBytesAndIsForgotten() {
        val key = keepEarlier()
        desk.put("saved.klipp", "something else".toByteArray())
        val reply = saveKept(key, "saved.klipp")
        assertArrayEquals(earlier, desk.file("saved.klipp").readBytes())
        assertSize("saved.klipp", reply)
        assertEquals(0, reply.getJSONArray("kept").length())
        assertEquals(0, kept().length())
    }
}
