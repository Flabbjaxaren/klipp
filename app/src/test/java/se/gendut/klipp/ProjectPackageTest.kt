package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProjectPackage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The project package (.klipp): what goes in comes out, media are unpacked safely and relinked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectPackageTest {
    @get:Rule val tmp = TemporaryFolder()

    private val side = JSONObject()
        .put("media", JSONArray().put(JSONObject().put("item", 3).put("uri", "content://picker/3")).put(JSONObject().put("item", 5).put("uri", "content://picker/5")))
        .put("meta", JSONObject().put("name", "Sommar"))
        .put("extra", JSONObject().put("grades", JSONObject().put("k", 1)))

    @Test fun roundTripWithMedia() {
        val video = ByteArray(300_000) { (it * 7).toByte() }
        val out = ByteArrayOutputStream()
        var last = 0L
        val w = ProjectPackage.write(out, "PROJECT".toByteArray(), side, byteArrayOf(1, 2, 3), listOf(
            ProjectPackage.Media(3, "28.mp4") { ByteArrayInputStream(video) },
            ProjectPackage.Media(5, "gone.mp4") { null },
        ), "0.18.14") { last = it }
        assertEquals(listOf(3L), w.packed)
        assertEquals(listOf(5L), w.unreadable)
        assertTrue("progress reached the media", last >= video.size)

        val dir = tmp.newFolder("media")
        val u = ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), dir)
        assertArrayEquals("PROJECT".toByteArray(), u.project)
        assertArrayEquals(byteArrayOf(1, 2, 3), u.thumb)
        assertEquals("Sommar", u.side.getJSONObject("meta").getString("name"))
        assertEquals(1, u.side.getJSONObject("extra").getJSONObject("grades").getInt("k"))
        assertEquals(setOf(3L), u.media.keys)
        assertArrayEquals(video, u.media.getValue(3).readBytes())
        assertEquals(dir, u.media.getValue(3).parentFile)

        // the unpacked file replaces item 3's link; item 5 keeps its old link
        val r = ProjectPackage.relinked(u.side, mapOf(3L to "file:///x/3_28.mp4"))
        val links = (0 until r.getJSONArray("media").length()).associate { i -> r.getJSONArray("media").getJSONObject(i).let { it.getLong("item") to it.getString("uri") } }
        assertEquals(mapOf(3L to "file:///x/3_28.mp4", 5L to "content://picker/5"), links)
    }

    @Test fun projectOnlyIsSmall() {
        val out = ByteArrayOutputStream()
        ProjectPackage.write(out, ByteArray(1000), side, null, emptyList())
        assertTrue(out.size() < 4000)
        val u = ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), tmp.newFolder("m"))
        assertTrue(u.media.isEmpty())
        assertEquals(null, u.thumb)
    }

    @Test fun pathsStayInTheMediaFolder() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun e(n: String, b: ByteArray) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() }
            e("project.fcproj", byteArrayOf(9))
            e("side.json", "{}".toByteArray())
            e("media/../../evil.sh", "x".toByteArray())
            e("klipp.json", "{\"format\":1,\"media\":[]}".toByteArray())
        }
        val dir = tmp.newFolder("safe")
        ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), dir)
        assertFalse(java.io.File(tmp.root, "evil.sh").exists())
        assertTrue(dir.listFiles()!!.all { it.parentFile == dir })
    }

    @Test(expected = ProjectPackage.NotAPackage::class)
    fun notAPackage() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> z.putNextEntry(ZipEntry("hello.txt")); z.write(1); z.closeEntry() }
        ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), tmp.newFolder("n"))
    }

    @Test fun fileName() {
        assertEquals("Sommar_ 2026.klipp", ProjectPackageName.of("Sommar/ 2026"))
        assertEquals("Klipp.klipp", ProjectPackageName.of("  "))
    }

    /** A long file name is cut in its stem: the extension (which picks the reader for some sound formats) stays. */
    @Test fun aLongMediaNameKeepsItsExtension() {
        val long = "a".repeat(116) + ".mp3"
        val longer = "b".repeat(200) + ".flac"
        val bytes = pkg(listOf(
            ProjectPackage.Media(7, long) { ByteArrayInputStream(ByteArray(100)) },
            ProjectPackage.Media(12, longer) { ByteArrayInputStream(ByteArray(100)) },
        ))
        val u = ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("long"))
        assertTrue(u.media.getValue(7).name, u.media.getValue(7).name.endsWith(".mp3"))
        assertTrue(u.media.getValue(12).name, u.media.getValue(12).name.endsWith(".flac"))
        assertTrue(u.media.getValue(12).name.length <= 120)
        assertEquals("short.mov", ProjectPackage.safeName("short.mov"))
        assertEquals(120, ProjectPackage.safeName("c".repeat(300)).length)
    }

    private fun pkg(media: List<ProjectPackage.Media>): ByteArray =
        ByteArrayOutputStream().also { ProjectPackage.write(it, "PROJECT".toByteArray(), side, null, media, "0.18.52") }.toByteArray()

    @Test fun aWholePackageChecksOut() {
        val bytes = pkg(listOf(ProjectPackage.Media(3, "a.mp4") { ByteArrayInputStream(ByteArray(200_000) { it.toByte() }) }))
        val v = ProjectPackage.verify(ByteArrayInputStream(bytes))
        assertTrue(v.problem, v.ok)
        assertTrue(v.complete)
        assertEquals(ProjectPackage.FORMAT, v.format)
    }

    /**
     * Another compression level is another compressor, never a used one changed (Android 11's zlib then writes a damaged
     * stream; this computer's doesn't, so the compressor itself is looked at).
     */
    @Test fun aNewLevelTakesANewCompressor() {
        val out = ByteArrayOutputStream()
        val def = java.util.zip.DeflaterOutputStream::class.java.getDeclaredField("def")
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        val text = ByteArray(50_000) { 'a'.code.toByte() }
        val sizes = ArrayList<Int>()
        ProjectPackage.PackageOut(out).use { z ->
            for ((i, level) in listOf(java.util.zip.Deflater.DEFAULT_COMPRESSION, java.util.zip.Deflater.NO_COMPRESSION, java.util.zip.Deflater.DEFAULT_COMPRESSION).withIndex()) {
                if (i > 0) z.level(level)
                runCatching { def.isAccessible = true; seen += def.get(z) }
                val before = out.size()
                z.putNextEntry(ZipEntry("e$i")); z.write(text); z.closeEntry(); z.flush()
                sizes += out.size() - before
            }
        }
        if (seen.isNotEmpty()) assertEquals(3, seen.size)
        assertTrue("$sizes", sizes[0] < 1000 && sizes[1] > 50_000 && sizes[2] < 1000)
        java.util.zip.ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { z ->
            repeat(3) { z.nextEntry; org.junit.Assert.assertArrayEquals(text, z.readBytes()) }
        }
    }

    @Test fun aCutOffPackageDoesNotCheckOut() {
        val bytes = pkg(listOf(ProjectPackage.Media(3, "a.mp4") { ByteArrayInputStream(ByteArray(200_000) { it.toByte() }) }))
        for (keep in listOf(bytes.size / 2, bytes.size - 30, 100)) {
            assertFalse("cut at $keep", ProjectPackage.verify(ByteArrayInputStream(bytes.copyOf(keep))).ok)
        }
        assertFalse(ProjectPackage.verify(ByteArrayInputStream("not a zip".toByteArray())).ok)
    }

    @Test fun missingMediaMakeThePackageIncomplete() {
        val bytes = pkg(listOf(
            ProjectPackage.Media(3, "a.mp4") { ByteArrayInputStream(ByteArray(1000)) },
            ProjectPackage.Media(5, "gone.mp4") { null },
        ))
        val v = ProjectPackage.verify(ByteArrayInputStream(bytes))
        assertTrue("whole as a file", v.ok)
        assertFalse("but not complete", v.complete)
        assertEquals("the import says so", 1, ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("mm")).missing)
    }

    @Test fun aPackageFromANewerKlippIsRefused() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in listOf("project.fcproj" to "P", "side.json" to "{}", "klipp.json" to "{\"format\":99,\"media\":[]}")) {
                z.putNextEntry(ZipEntry(n)); z.write(b.toByteArray()); z.closeEntry()
            }
        }
        val v = ProjectPackage.verify(ByteArrayInputStream(out.toByteArray()))
        assertFalse(v.ok)
        assertEquals(99, v.format)
    }

    @Test fun anOlderPackageWithoutSizesStillChecksOut() {
        // format 1 from before 0.18.53: no "size" or "complete" in the manifest
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in listOf("project.fcproj" to "P", "side.json" to "{}", "media/3_a.mp4" to "VIDEO",
                "klipp.json" to "{\"format\":1,\"media\":[{\"item\":3,\"name\":\"a.mp4\",\"file\":\"media/3_a.mp4\"}]}")) {
                z.putNextEntry(ZipEntry(n)); z.write(b.toByteArray()); z.closeEntry()
            }
        }
        val v = ProjectPackage.verify(ByteArrayInputStream(out.toByteArray()))
        assertTrue(v.problem, v.ok)
        assertTrue(v.complete)
    }

    /** A zip of the given entries, in that order. */
    private fun zip(vararg entries: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b.toByteArray()); z.closeEntry() } }
    }.toByteArray()

    /** [read] refuses [bytes] as not a package, and leaves nothing in the media folder. */
    private fun refused(bytes: ByteArray, what: String): ProjectPackage.NotAPackage {
        val dir = tmp.newFolder()
        val e = try { ProjectPackage.read(ByteArrayInputStream(bytes), dir); null } catch (e: ProjectPackage.NotAPackage) { e }
        assertTrue("$what: refused", e != null)
        assertEquals("$what: nothing left in the media folder", 0, dir.listFiles().orEmpty().size)
        return e!!
    }

    @Test fun readRefusesAPackageWithoutManifest() {
        // Klipp writes the manifest last: a package without one is cut short (or not made by Klipp)
        refused(zip("project.fcproj" to "P", "side.json" to "{}", "media/3_a.mp4" to "VIDEO"), "no manifest")
        refused(zip("project.fcproj" to "P", "side.json" to "{}", "media/3_a.mp4" to "VIDEO", "klipp.json" to "{not json"), "a damaged manifest")
    }

    @Test fun readRefusesANewerFormat() {
        val e = refused(zip("project.fcproj" to "P", "side.json" to "{}", "klipp.json" to "{\"format\":99,\"media\":[]}"), "format 99")
        assertEquals("told as a newer Klipp's", 99, (e as ProjectPackage.NewerFormat).format)
    }

    @Test fun readRefusesAManifestNamingAMissingFile() {
        refused(zip("project.fcproj" to "P", "side.json" to "{}",
            "klipp.json" to "{\"format\":1,\"media\":[{\"item\":3,\"name\":\"a.mp4\",\"file\":\"media/3_a.mp4\",\"size\":5}]}"), "a listed file missing")
        refused(zip("project.fcproj" to "P", "side.json" to "{}", "media/3_a.mp4" to "VID",
            "klipp.json" to "{\"format\":1,\"media\":[{\"item\":3,\"name\":\"a.mp4\",\"file\":\"media/3_a.mp4\",\"size\":5}]}"), "a listed file of another size")
    }

    @Test fun readRefusesAPackageCutBetweenEntries() {
        val bytes = pkg(listOf(
            ProjectPackage.Media(3, "a.mp4") { ByteArrayInputStream(ByteArray(200_000) { it.toByte() }) },
            ProjectPackage.Media(5, "b.mp4") { ByteArrayInputStream(ByteArray(200_000) { (it * 3).toByte() }) },
        ))
        fun localHeader(name: String): Int {
            val n = name.toByteArray()
            val at = (0..bytes.size - n.size).first { i -> n.indices.all { bytes[i + it] == n[it] } }
            return at - 30
        }
        // cut inside the next entry's local header: the zip reader takes it for the end of the entries
        for (start in listOf(localHeader("media/5_b.mp4"), localHeader("klipp.json"))) {
            for (keep in listOf(start, start + 10)) {
                val cut = bytes.copyOf(keep)
                refused(cut, "cut at $keep")
                assertFalse("and it doesn't check out either", ProjectPackage.verify(ByteArrayInputStream(cut)).ok)
            }
        }
        // cut after the manifest (in the zip's directory): every file is there, so it still imports whole
        val u = ProjectPackage.read(ByteArrayInputStream(bytes.copyOf(bytes.size - 30)), tmp.newFolder())
        assertEquals(setOf(3L, 5L), u.media.keys)
    }

    @Test fun readStillAcceptsAnOlderPackageWithoutSizes() {
        val u = ProjectPackage.read(ByteArrayInputStream(zip("project.fcproj" to "P", "side.json" to "{}", "media/3_a.mp4" to "VIDEO",
            "klipp.json" to "{\"format\":1,\"media\":[{\"item\":3,\"name\":\"a.mp4\",\"file\":\"media/3_a.mp4\"},{\"item\":5,\"name\":\"gone.mp4\"}],\"missing\":[5]}")), tmp.newFolder())
        assertEquals("VIDEO", u.media.getValue(3).readText())
        assertEquals(1, u.missing)
    }

    @Test fun aFileThatIsNoZipIsRefusedAtOnce() {
        // the picker takes any file: a large video picked by mistake is refused after its first bytes, not read through
        var consumed = 0L
        val video = object : java.io.InputStream() {
            override fun read(): Int = if (consumed++ < 1L shl 30) 0x11 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (consumed >= 1L shl 30) return -1
                java.util.Arrays.fill(b, off, off + len, 0x11); consumed += len; return len
            }
        }
        refused(ByteArray(0), "an empty file")
        val dir = tmp.newFolder()
        try { ProjectPackage.read(video, dir); org.junit.Assert.fail() } catch (_: ProjectPackage.NotAPackage) {}
        assertTrue("read only $consumed bytes", consumed < 1L shl 20)
    }
}
