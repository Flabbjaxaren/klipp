package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.PackageLimits
import se.gendut.klipp.engine.PackageTooLarge
import se.gendut.klipp.engine.ProjectPackage
import se.gendut.klipp.engine.ProjectPackage.Media
import se.gendut.klipp.engine.ProjectPackage.Resource
import se.gendut.klipp.engine.ProjectPair
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Packages at their limits and packages Klipp didn't write: what is refused, what is left out, and what is said. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90ProjectPackageTest {
    @get:Rule val tmp = TemporaryFolder()

    private val project = "film".toByteArray()
    private fun resource(name: String, text: String, ext: String = "cube", kind: String = "lut", size: Long = text.length.toLong()) =
        Resource(kind, name, ext, size) { text.byteInputStream() }

    /** A zip of a project, its side file, [extra] and (last) the manifest [m]; [leave]: the entries it lacks. */
    private fun zip(m: String?, vararg extra: Pair<String, String>, leave: Set<String> = emptySet()): ByteArray {
        val out = ByteArrayOutputStream()
        val all = listOf("project.fcproj" to "film", "side.json" to "{}") + extra + listOfNotNull(m?.let { "klipp.json" to it })
        ZipOutputStream(out).use { z -> for ((n, t) in all) if (n !in leave) { z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun read(b: ByteArray, media: File = File(tmp.root, "media"), res: File? = File(tmp.root, "res")) =
        ProjectPackage.read(b.inputStream(), media, PackageLimits(), resDir = res)
    private fun problem(b: ByteArray) = ProjectPackage.verify(b.inputStream()).problem
    private fun left() = listOf("media", "res").flatMap { File(tmp.root, it).list().orEmpty().toList() }

    @Test fun aProjectThatCantFitIsRefusedBeforeAnythingIsWritten() {
        val clip = Media(1, "a.mov") { "x".byteInputStream() }
        for (l in listOf(PackageLimits(maxSideBytes = 1), PackageLimits(maxManifestBytes = 4096), PackageLimits(maxEntries = 4))) {
            val out = ByteArrayOutputStream()
            assertThrows(PackageTooLarge::class.java) { ProjectPackage.write(out, project, JSONObject(), null, listOf(clip), limits = l) }
            assertEquals("$l", 0, out.size())
        }
        assertThrows(PackageTooLarge::class.java) {
            ProjectPackage.write(ByteArrayOutputStream(), project, JSONObject(), null, listOf(Media(1, "a.mov") { ByteArray(100).inputStream() }), limits = PackageLimits(maxTotalBytes = 50))
        }
    }

    @Test fun aResourceThatCantGoInIsListedAndTheRestComeThrough() {
        val out = ByteArrayOutputStream()
        val w = ProjectPackage.write(out, project, JSONObject(), null, emptyList(), limits = PackageLimits(maxOtherEntryBytes = 10), resources = listOf(
            resource("Unknown size", "x", size = -1), resource("Too large", "0123456789A"),
            Resource("lut", "Gone", "cube", 1) { null }, Resource("lut", "Unreadable", "cube", 1) { throw IOException("read refused") },
            resource("Mjuk", "font", ext = "", kind = "font"),
        ))
        assertEquals(listOf("Unknown size", "Too large", "Gone", "Unreadable"), w.missingResources)
        assertEquals(mapOf(("font" to "Mjuk") to ProjectPair.sha256("font".toByteArray())), w.resourceSha)
        val v = ProjectPackage.verify(out.toByteArray().inputStream())
        assertTrue(v.ok); assertFalse("not all of it is inside", v.complete)
        val u = read(out.toByteArray())
        assertEquals(4, u.missingResources)
        val font = u.resources.single()
        assertEquals(listOf("font", "Mjuk", "font"), listOf(font.kind, font.name, font.file.readText()))
        assertEquals(w.resourceSha.values.single(), font.sha256)
        assertArrayEquals(project, u.project)
    }

    @Test fun withoutRoomForTheirNamesTheResourcesAreStillCounted() {
        val two = listOf(resource("A", "a"), resource("B", "b"))
        for (l in listOf(PackageLimits(maxManifestBytes = 4096), PackageLimits(maxEntries = 4))) {
            val out = ByteArrayOutputStream()
            assertEquals(listOf("A", "B"), ProjectPackage.write(out, project, JSONObject(), null, emptyList(), limits = l, resources = two).missingResources)
            val u = read(out.toByteArray())
            assertEquals("$l", 2, u.missingResources)
            assertTrue(u.resources.isEmpty())
        }
    }

    @Test fun aResourceThatGrewWhileItWasPackedStopsThePackage() {
        val e = assertThrows(PackageTooLarge::class.java) {
            ProjectPackage.write(ByteArrayOutputStream(), project, JSONObject(), null, emptyList(), limits = PackageLimits(maxOtherEntryBytes = 4),
                resources = listOf(resource("Look", "grown a lot", size = 3)))
        }
        assertTrue(e.message!!.startsWith("Look "))
    }

    @Test fun whatAPackageListsBadlyIsPassedOver() {
        val sha = ProjectPair.sha256("LUT!".toByteArray())
        fun lut(kind: String, name: String) = JSONObject().put("kind", kind).put("name", name).put("file", "res/lut/x.cube").put("size", 4).put("sha256", sha)
        val m = JSONObject().put("format", 1)
            .put("media", JSONArray().put(7).put(JSONObject().put("item", 3)).put(JSONObject().put("item", -1).put("file", "media/1_a.mov"))
                .put(JSONObject().put("item", 1).put("file", "media/1_a.mov")))
            .put("resources", JSONArray().put(7).put(JSONObject()).put(lut("sound", "Pling")).put(lut("lut", " ")).put(lut("lut", "n".repeat(201))).put(lut("lut", "Look")))
        val b = zip(m.toString(), "media/" to "", "media/..." to "no name", "res/..." to "no name", "media/1_a.mov" to "film", "res/lut/x.cube" to "LUT!")
        val u = read(b)
        assertEquals("an older package gives no size", mapOf(1L to "film"), u.media.mapValues { it.value.readText() })
        assertEquals(listOf("Look"), u.resources.map { it.name })
        assertEquals(setOf("1_a.mov", "lut_x.cube"), left().toSet())
        assertTrue(ProjectPackage.verify(b.inputStream()).ok)
    }

    @Test fun aDamagedResourceLeavesNothingBehind() {
        val sha = ProjectPair.sha256("LUT!".toByteArray())
        fun one(size: Int, sha: String) = """{"resources":[{"kind":"lut","name":"X","file":"res/lut/x.cube","size":$size,"sha256":"$sha"}]}"""
        val lut = "res/lut/x.cube" to "LUT!"
        for ((why, b) in listOf(
            "a LUT or font is missing: res/lut/x.cube" to zip(one(4, sha)),
            "a LUT or font is damaged: res/lut/x.cube" to zip(one(5, sha), lut),
            "a LUT or font is damaged: res/lut/x.cube" to zip(one(4, "0".repeat(64)), lut),
            "the file lut_a_.cube is there twice" to zip("{}", "res/lut/a?.cube" to "1", "res/lut/a*.cube" to "2"),
        )) {
            assertEquals(why, assertThrows(ProjectPackage.NotAPackage::class.java) { read(b) }.message)
            assertEquals(why, emptyList<String>(), left())
        }
        val file = tmp.newFile("taken")
        assertThrows(IOException::class.java) { read(zip("{}", "media/1_a.mov" to "film"), media = File(file, "m")) }
        assertThrows(IOException::class.java) { read(zip("{}", lut), res = File(file, "r")) }
        assertEquals("not unpacked when nobody asks for them", 0, read(zip(one(4, "bad"), lut), res = null).resources.size)
    }

    @Test fun theCheckSaysWhatIsWrong() {
        val media = "media/1_a.mov" to "film"
        val lut = "res/lut/x.cube" to "LUT!"
        for ((why, b) in listOf(
            "no manifest" to zip(null), "no project" to zip("{}", leave = setOf("project.fcproj")), "no side file" to zip("{}", leave = setOf("side.json")),
            "made by a newer Klipp (format 9)" to zip("""{"format":9}"""),
            "a media file is missing: media/1_a.mov" to zip("""{"media":[{"file":"media/1_a.mov"}]}"""),
            "a media file is cut short: media/1_a.mov" to zip("""{"media":[{"file":"media/1_a.mov","size":9}]}""", media),
            "a LUT or font is missing: res/lut/x.cube" to zip("""{"resources":[{"file":"res/lut/x.cube"}]}"""),
            "a LUT or font is cut short: res/lut/x.cube" to zip("""{"resources":[{"file":"res/lut/x.cube"}]}""", lut),
        )) assertEquals(why, problem(b))
        assertEquals(null, problem(zip("{}")))
        val cut = "cut short (no end of the zip)"
        assertEquals(cut, problem(ByteArray(10)))
        // the last 22 bytes begin like an end record, and go on as something else
        for (head in listOf(byteArrayOf(0x50), byteArrayOf(0x50, 0x4B), byteArrayOf(0x50, 0x4B, 5))) assertEquals(cut, problem(zip("{}") + head.copyOf(22)))
    }

    @Test fun namesAndLinksKeepWhatTheyCan() {
        val long = "a".repeat(100) + "." + "b".repeat(40)
        assertEquals("not an extension: cut like any name", long.take(120), ProjectPackage.safeName(long))
        val side = JSONObject("""{"media":[5,{"item":1,"uri":"old"},{"uri":"other"}]}""")
        val new = ProjectPackage.relinked(side, mapOf(1L to "new", 2L to "added")).getJSONArray("media")
        assertEquals(listOf("new", "other", "added"), (1 until new.length()).map { new.getJSONObject(it).getString("uri") })
        assertEquals("the one given is as it was", "old", side.getJSONArray("media").getJSONObject(1).getString("uri"))
        assertEquals("added", ProjectPackage.relink(JSONObject(), mapOf(2L to "added")).getJSONArray("media").getJSONObject(0).getString("uri"))
    }
}
