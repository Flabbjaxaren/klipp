package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionPresets
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.PackageLimits
import se.gendut.klipp.engine.ProjectPackage
import se.gendut.klipp.engine.ProjectResources
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * A project's imported LUTs and fonts travel in its package: they are found where the project names them, packed with
 * their fingerprints (a package without one is not complete), unpacked and put in place on import without ever
 * replacing a different file of the same name – the project then names the copy it got.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectResourcesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun cube(shift: Float): String = buildString {
        append("LUT_3D_SIZE 2\n")
        for (b in 0..1) for (g in 0..1) for (r in 0..1) append("${(r + shift).coerceIn(0f, 1f)} $g $b\n")
    }

    private val keptLook = CaptionPresets.encode(mapOf("font" to "Acme3", "size" to 60.0))

    /** The engine's project: a title's look string, a caption track's style and kept look, a phone font, a big id. */
    private val project = ("{\"format\":\"fc\",\"project\":{\"id\":18446744073709551615,\"items\":[" +
        "{\"name\":\"klipp:mall=lower;in=fade;font=Acme;b=0\",\"text\":\"Hej \\\"du\\\"\"}," +
        "{\"captions\":{\"name\":\"Tal${CaptionStyle.WORD_TAG};n=0;zoom=1.0;c=$keptLook\",\"style\":{\"font\":\"Acme2\",\"size\":54.0}}}," +
        "{\"style\":{\"font\":\"Inter\"}},{\"tags\":[\"font\",\"Acme\"]}]}}").toByteArray()

    private fun side() = JSONObject()
        .put("media", JSONArray())
        .put("meta", JSONObject().put("name", "Sommar"))
        .put("extra", JSONObject().put("lut", "Brand").put("grades", JSONObject()
            .put("c1", JSONObject().put("nodes", JSONArray()
                .put(JSONObject().put("lut", "Looks/Night")).put(JSONObject().put("lut", JSONObject.NULL))
                .put(JSONObject().put("lut", LutStore.TEAL_ORANGE))))
            .put("c2", JSONObject().put("nodes", JSONArray().put(JSONObject().put("lut", "Other/Night"))))))

    private class Dirs(val luts: File, val fonts: File)

    private fun phone(name: String, brand: String = cube(0.1f), acme2: Boolean = false): Dirs {
        val luts = tmp.newFolder("$name-luts")
        val fonts = tmp.newFolder("$name-fonts")
        File(luts, "Brand.cube").writeText(brand)
        File(luts, "Looks").mkdirs(); File(luts, "Looks/Night.cube").writeText(cube(0.2f))
        File(luts, "Other").mkdirs(); File(luts, "Other/Night.cube").writeText(cube(0.3f))
        File(fonts, "Acme.ttf").writeBytes(ByteArray(300) { 1 })
        File(fonts, "Acme3.otf").writeBytes(ByteArray(200) { 3 })
        if (acme2) File(fonts, "Acme2.ttf").writeBytes(ByteArray(100) { 2 })
        return Dirs(luts, fonts)
    }

    private fun pack(d: Dirs, limits: PackageLimits = PackageLimits()): Pair<ByteArray, ProjectPackage.Written> {
        val res = ProjectResources.files(ProjectResources.referenced(project, side()), d.luts, d.fonts)
        val out = ByteArrayOutputStream()
        val w = ProjectPackage.write(out, project, side(), null, emptyList(), "test", limits, res)
        return out.toByteArray() to w
    }

    private fun entries(bytes: ByteArray): Map<String, ByteArray> = HashMap<String, ByteArray>().also { m ->
        ZipInputStream(ByteArrayInputStream(bytes)).use { z -> while (true) { val e = z.nextEntry ?: break; m[e.name] = z.readBytes() } }
    }

    @Test fun customLutsAndFontsAreFoundAndPacked() {
        val refs = ProjectResources.referenced(project, side())
        // the built-in LUT and the phone's font come with every Klipp: not the project's files
        assertEquals(setOf("Brand", "Looks/Night", "Other/Night"), refs.luts)
        assertEquals(setOf("Acme", "Acme2", "Acme3"), refs.fonts)

        val (bytes, w) = pack(phone("a"))
        val e = entries(bytes)
        val manifest = JSONObject(String(e.getValue("klipp.json")))
        val packed = manifest.getJSONArray("resources")
        val byName = (0 until packed.length()).associate { packed.getJSONObject(it).let { o -> o.getString("name") to o } }
        assertEquals(setOf("Brand", "Looks/Night", "Other/Night", "Acme", "Acme3"), byName.keys)
        // two LUTs called Night in different groups are two files, each with its whole name
        assertArrayEquals(cube(0.2f).toByteArray(), e.getValue(byName.getValue("Looks/Night").getString("file")))
        assertArrayEquals(cube(0.3f).toByteArray(), e.getValue(byName.getValue("Other/Night").getString("file")))
        assertTrue(byName.getValue("Acme3").getString("file").endsWith(".otf"))
        // a font the project uses with no file here: the package says so, and isn't complete
        assertEquals(listOf("Acme2"), w.missingResources)
        assertFalse(manifest.getBoolean("complete"))
        assertFalse(ProjectPackage.verify(ByteArrayInputStream(bytes)).complete)

        val (whole, w2) = pack(phone("b", acme2 = true))
        assertTrue(w2.missingResources.isEmpty())
        val v = ProjectPackage.verify(ByteArrayInputStream(whole))
        assertTrue(v.problem, v.ok)
        assertTrue(v.complete)
    }

    @Test fun importInstallsBesideADifferentFileOfTheSameName() {
        val (bytes, _) = pack(phone("from", acme2 = true))
        // the phone it comes to: another Brand, the same Looks/Night, no Other group, another Acme3, no Acme
        val luts = tmp.newFolder("to-luts")
        val fonts = tmp.newFolder("to-fonts")
        val ownBrand = cube(0.9f)
        File(luts, "Brand.cube").writeText(ownBrand)
        File(luts, "Looks").mkdirs(); File(luts, "Looks/Night.cube").writeText(cube(0.2f))
        File(fonts, "Acme3.ttf").writeBytes(ByteArray(50) { 9 })
        val before = luts.walk().filter { it.isFile }.toSet() + fonts.walk().filter { it.isFile }

        val resDir = File(tmp.root, "res")
        val u = ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("media"), resDir = resDir)
        assertEquals(6, u.resources.size)
        val inst = ProjectResources.install(u.resources, luts, fonts)

        // what was here is untouched; the package's Brand went in beside it under its fingerprint
        assertEquals(ownBrand, File(luts, "Brand.cube").readText())
        val brand = inst.luts.getValue("Brand")
        assertTrue(brand, brand.matches(Regex("Brand - [0-9a-f]{8}")))
        assertEquals(cube(0.1f), File(luts, "$brand.cube").readText())
        // the same LUT already here is used as it is (no copy); a new group is made
        assertEquals("Looks/Night", inst.luts.getValue("Looks/Night"))
        assertEquals("Other/Night", inst.luts.getValue("Other/Night"))
        assertEquals(cube(0.3f), File(luts, "Other/Night.cube").readText())
        assertEquals("Acme", inst.fonts.getValue("Acme"))
        assertArrayEquals(ByteArray(300) { 1 }, File(fonts, "Acme.ttf").readBytes())
        val acme3 = inst.fonts.getValue("Acme3")
        assertTrue(acme3, acme3.matches(Regex("Acme3 - [0-9a-f]{8}")))
        assertArrayEquals(ByteArray(50) { 9 }, File(fonts, "Acme3.ttf").readBytes())
        assertArrayEquals(ByteArray(200) { 3 }, File(fonts, "$acme3.otf").readBytes())

        // the project names what it got
        val s = u.side.also { ProjectResources.renameLuts(it, inst.luts) }
        val extra = s.getJSONObject("extra")
        assertEquals(brand, extra.getString("lut"))
        assertEquals("Looks/Night", extra.getJSONObject("grades").getJSONObject("c1").getJSONArray("nodes").getJSONObject(0).getString("lut"))
        val p = String(ProjectResources.renameFonts(u.project, inst.fonts))
        assertTrue(p, "klipp:mall=lower;in=fade;font=Acme;b=0" in p)
        val title = JSONObject(p).getJSONObject("project").getJSONArray("items").getJSONObject(1).getJSONObject("captions").getString("name")
        assertEquals(acme3, CaptionPresets.decode(title.substringAfter(";c="))!!["font"])
        // nothing else of the engine's file changes (its big ids stay as they are)
        assertTrue("18446744073709551615" in p)
        assertTrue("\"Hej \\\"du\\\"\"" in p)
        assertEquals(String(project).replace(";c=$keptLook", ";c=" + CaptionPresets.encode(mapOf("font" to acme3, "size" to 60.0))), p)

        // a failed import takes away only what it made
        ProjectResources.remove(inst.created)
        assertEquals(before, luts.walk().filter { it.isFile }.toSet() + fonts.walk().filter { it.isFile })
        assertFalse(File(luts, "Other").exists())
    }

    @Test fun aPackedFontThatIsNotAFontIsNotInstalled() {
        // the package is whole (each file has the fingerprint and size it was packed with), but its "fonts" are not
        // fonts: the import's check refuses them as the ordinary font import does, and counts them as not brought
        val (bytes, _) = pack(phone("nf", acme2 = true))
        val luts = tmp.newFolder("nf-to-luts")
        val fonts = tmp.newFolder("nf-to-fonts")
        val u = ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("nf-media"), resDir = File(tmp.root, "nf-res"))
        assertEquals(3, u.resources.count { it.kind == ProjectResources.FONT })
        val inst = ProjectResources.install(u.resources, luts, fonts, ProjectResources::valid)

        assertEquals("the three non-fonts are counted as not brought", 3, inst.failed)
        assertTrue(inst.fonts.toString(), inst.fonts.isEmpty())
        assertTrue("no font file was put in place", fonts.listFiles().isNullOrEmpty())
        // the LUTs of the same package are real and go in as before
        assertEquals(setOf("Brand", "Looks/Night", "Other/Night"), inst.luts.keys)
        assertEquals(cube(0.1f), File(luts, "Brand.cube").readText())
    }

    /** One unpacked resource of an import: [name] as the package names it, its bytes in a file of [ext]. */
    private fun unpacked(kind: String, name: String, bytes: ByteArray, ext: String): ProjectPackage.UnpackedResource {
        val f = File(tmp.newFolder(), "r.$ext").apply { writeBytes(bytes) }
        return ProjectPackage.UnpackedResource(kind, name, f, ProjectResources.sha256(f))
    }

    private fun filesIn(vararg dirs: File) = dirs.flatMap { d -> d.walk().filter { it.isFile }.toList() }.toSet()

    @Test fun aRenamedResourceKeepsItsNameWhenItsPackageComesBackToTheSamePhone() {
        val luts = tmp.newFolder("same-luts")
        val fonts = tmp.newFolder("same-fonts")
        File(luts, "Brand.cube").writeText(cube(0.9f))
        File(luts, "Looks").mkdirs(); File(luts, "Looks/Night.cube").writeText(cube(0.8f))
        File(fonts, "Acme.ttf").writeBytes(ByteArray(50) { 9 })
        val brand = cube(0.1f).toByteArray()
        val night = cube(0.2f).toByteArray()
        val acme = ByteArray(300) { 1 }

        // the first import: every name is taken here by another file, so each goes in under its fingerprint
        val first = ProjectResources.install(listOf(
            unpacked(ProjectResources.LUT, "Brand", brand, "cube"),
            unpacked(ProjectResources.LUT, "Looks/Night", night, "cube"),
            unpacked(ProjectResources.FONT, "Acme", acme, "ttf"),
        ), luts, fonts)
        val gotBrand = first.luts.getValue("Brand")
        val gotNight = first.luts.getValue("Looks/Night")
        val gotAcme = first.fonts.getValue("Acme")
        assertTrue(gotBrand, gotBrand != "Brand")
        assertTrue(gotNight, gotNight.startsWith("Looks/") && gotNight != "Looks/Night")
        assertTrue(gotAcme, gotAcme != "Acme")
        // a made name is one an import keeps as it is
        for (n in listOf(gotBrand, gotNight.substringAfter('/'), gotAcme)) assertEquals(n, LutStore.clean(n))
        val after = filesIn(luts, fonts)

        // the project names them so, its package carries them under those names; back on this phone they are the same files
        val again = ProjectResources.install(listOf(
            unpacked(ProjectResources.LUT, gotBrand, brand, "cube"),
            unpacked(ProjectResources.LUT, gotNight, night, "cube"),
            unpacked(ProjectResources.FONT, gotAcme, acme, "ttf"),
        ), luts, fonts)
        assertEquals(mapOf(gotBrand to gotBrand, gotNight to gotNight), again.luts)
        assertEquals(mapOf(gotAcme to gotAcme), again.fonts)
        assertEquals(after, filesIn(luts, fonts))
        assertTrue(again.created.isEmpty())
    }

    @Test fun aNameAnOlderImportMadeWithItsFingerprintInBracketsIsStillFound() {
        val luts = tmp.newFolder("old-luts")
        val fonts = tmp.newFolder("old-fonts")
        val brand = cube(0.1f).toByteArray()
        val acme = ByteArray(300) { 1 }
        File(luts, "Brand.cube").writeText(cube(0.9f))
        File(luts, "Brand (12ab34cd).cube").writeBytes(brand)
        File(fonts, "Acme (56ef78ab-2).ttf").writeBytes(acme)
        val before = filesIn(luts, fonts)

        val got = ProjectResources.install(listOf(
            unpacked(ProjectResources.LUT, "Brand (12ab34cd)", brand, "cube"),
            unpacked(ProjectResources.FONT, "Acme (56ef78ab-2)", acme, "ttf"),
        ), luts, fonts)
        assertEquals(mapOf("Brand (12ab34cd)" to "Brand (12ab34cd)"), got.luts)
        assertEquals(mapOf("Acme (56ef78ab-2)" to "Acme (56ef78ab-2)"), got.fonts)
        assertEquals(before, filesIn(luts, fonts))

        // an old name with other content here is never used: the package's file goes in under a name of its own
        val other = cube(0.4f).toByteArray()
        val moved = ProjectResources.install(listOf(unpacked(ProjectResources.LUT, "Brand (12ab34cd)", other, "cube")), luts, fonts)
        val name = moved.luts.getValue("Brand (12ab34cd)")
        assertTrue(name, name != "Brand (12ab34cd)" && name == LutStore.clean(name))
        assertArrayEquals(other, File(luts, "$name.cube").readBytes())
        assertArrayEquals(brand, File(luts, "Brand (12ab34cd).cube").readBytes())
    }

    @Test fun aNameTheLutOrFontImportGivesStaysTheSameWhenItsPackageComesBack() {
        val luts = tmp.newFolder("import-luts")
        val fonts = tmp.newFolder("import-fonts")
        // what a provider may call a picked file: spaces and dots at the ends, a long name cut at a space, nothing left
        val picked = listOf("Look .cube", " Look2.cube", ". .x.cube", "..y.cube", "a".repeat(39) + " b.cube", ".cube", "Brand (2).cube")
        for ((i, d) in picked.withIndex()) {
            val lut = LutStore.importName(d, "LUT")
            val font = LutStore.importName(d.replace(".cube", ".ttf"), "Typsnitt")  // as Fonts.import names it
            for (n in listOf(lut, font)) {
                assertTrue("$d -> '$n'", n.isNotEmpty())
                // a stored name is one the next import keeps as it is
                assertEquals("$d -> '$n'", n, LutStore.clean(n))
            }
            // the import stored the file under it; the project's package carries that name back to this phone
            val lutBytes = cube(0.1f + i / 20f).toByteArray()
            val fontBytes = ByteArray(100 + i) { (i + 1).toByte() }
            File(luts, "$lut.cube").writeBytes(lutBytes)
            File(fonts, "$font.ttf").writeBytes(fontBytes)
            val before = filesIn(luts, fonts)
            val got = ProjectResources.install(listOf(
                unpacked(ProjectResources.LUT, lut, lutBytes, "cube"),
                unpacked(ProjectResources.FONT, font, fontBytes, "ttf"),
            ), luts, fonts)
            assertEquals(d, mapOf(lut to lut), got.luts)
            assertEquals(d, mapOf(font to font), got.fonts)
            assertEquals(d, before, filesIn(luts, fonts))
        }
    }

    @Test fun aNameAnOlderImportKeptWithSpacesOrDotsAtItsEndsIsStillFound() {
        // the LUT and font imports kept "Look " and " Acme" as they were; their packages carry those names
        val luts = tmp.newFolder("kept-luts")
        val fonts = tmp.newFolder("kept-fonts")
        val look = cube(0.3f).toByteArray()
        val acme = ByteArray(300) { 4 }
        File(luts, "Look .cube").writeBytes(look)
        File(luts, "Looks").mkdirs(); File(luts, "Looks/.x.cube").writeBytes(look)
        File(fonts, " Acme.ttf").writeBytes(acme)
        val before = filesIn(luts, fonts)
        val got = ProjectResources.install(listOf(
            unpacked(ProjectResources.LUT, "Look ", look, "cube"),
            unpacked(ProjectResources.LUT, "Looks/.x", look, "cube"),
            unpacked(ProjectResources.FONT, " Acme", acme, "ttf"),
        ), luts, fonts)
        assertEquals(mapOf("Look " to "Look ", "Looks/.x" to "Looks/.x"), got.luts)
        assertEquals(mapOf(" Acme" to " Acme"), got.fonts)
        assertEquals(before, filesIn(luts, fonts))

        // other content under such a name is never used, and nothing is written under it: a clean name of its own
        val other = cube(0.6f).toByteArray()
        val moved = ProjectResources.install(listOf(unpacked(ProjectResources.LUT, "Look ", other, "cube")), luts, fonts)
        val name = moved.luts.getValue("Look ")
        assertTrue(name, name != "Look " && name == LutStore.clean(name))
        assertArrayEquals(other, File(luts, "$name.cube").readBytes())
        assertArrayEquals(look, File(luts, "Look .cube").readBytes())
        // a name that would leave its folder is never taken as it is
        File(luts, "x.cube").writeBytes(look)
        val up = ProjectResources.install(listOf(unpacked(ProjectResources.LUT, "../x", look, "cube")), File(luts, "Looks"), fonts)
        assertTrue(up.luts.getValue("../x"), !up.luts.getValue("../x").contains(".."))
    }

    @Test fun aLutTooLargeForThePackageIsLeftOutNotFatal() {
        val limits = PackageLimits(maxOtherEntryBytes = 400)
        // Brand is larger than an entry may be: the package is made, without it, and says so
        val (bytes, w) = pack(phone("big", brand = cube(0.1f) + "# a comment line\n".repeat(60), acme2 = true), limits)
        assertEquals(listOf("Brand"), w.missingResources)
        val v = ProjectPackage.verify(ByteArrayInputStream(bytes), limits)
        assertTrue(v.problem, v.ok)
        assertFalse(v.complete)
        val u = ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("m"), limits = limits, resDir = File(tmp.root, "r"))
        assertEquals(1, u.missingResources)
        assertEquals(setOf("Looks/Night", "Other/Night", "Acme", "Acme2", "Acme3"), u.resources.map { it.name }.toSet())
    }

    @Test fun resourcesWhoseNamesDontFitTheManifestAreStillCountedAsMissing() {
        // room in the manifest for the media list (none here) but not for the LUTs' and fonts' names: none of them
        // goes in, and the import must still say how many weren't brought
        val limits = PackageLimits(maxManifestBytes = 4096 + 500)
        val (bytes, w) = pack(phone("nofit", acme2 = true), limits)
        assertEquals(6, w.missingResources.size)
        val manifest = JSONObject(String(entries(bytes).getValue("klipp.json")))
        assertFalse(manifest.getBoolean("complete"))
        assertTrue("the names are left out", !manifest.has("missingResources"))
        val v = ProjectPackage.verify(ByteArrayInputStream(bytes), limits)
        assertTrue(v.problem, v.ok)
        assertFalse(v.complete)
        val u = ProjectPackage.read(ByteArrayInputStream(bytes), tmp.newFolder("nofit-m"), limits = limits, resDir = File(tmp.root, "nofit-r"))
        assertTrue(u.resources.isEmpty())
        assertEquals(6, u.missingResources)
    }

    @Test fun anOlderPackageListingMissingResourcesWithoutACountStillCountsThem() {
        val out = ByteArrayOutputStream()
        val manifest = "{\"format\":1,\"media\":[],\"complete\":false,\"resources\":[]," +
            "\"missingResources\":[{\"kind\":\"lut\",\"name\":\"Brand\"},{\"kind\":\"font\",\"name\":\"Acme\"}]}"
        ZipOutputStream(out).use { z ->
            for ((n, b) in listOf("project.fcproj" to "P", "side.json" to "{}", "klipp.json" to manifest)) {
                z.putNextEntry(ZipEntry(n)); z.write(b.toByteArray()); z.closeEntry()
            }
        }
        val u = ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), tmp.newFolder("old-m"), resDir = File(tmp.root, "old-r"))
        assertEquals(2, u.missingResources)
    }

    @Test fun aDamagedResourceIsRefused() {
        val (bytes, _) = pack(phone("d", acme2 = true))
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in entries(bytes)) {
                z.putNextEntry(ZipEntry(n))
                z.write(if (n.endsWith("Acme.ttf")) ByteArray(b.size) { 7 } else b)
                z.closeEntry()
            }
        }
        val resDir = File(tmp.root, "rd")
        try {
            ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), tmp.newFolder("md"), resDir = resDir)
            fail("a LUT or font that isn't what was packed")
        } catch (_: ProjectPackage.NotAPackage) {}
        assertTrue("what it unpacked is gone", resDir.listFiles().isNullOrEmpty())
    }

    @Test fun anOlderPackageWithoutResourcesStillReads() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in listOf("project.fcproj" to "P", "side.json" to "{\"extra\":{\"lut\":\"Brand\"}}", "klipp.json" to "{\"format\":1,\"media\":[],\"complete\":true}")) {
                z.putNextEntry(ZipEntry(n)); z.write(b.toByteArray()); z.closeEntry()
            }
        }
        val v = ProjectPackage.verify(ByteArrayInputStream(out.toByteArray()))
        assertTrue(v.problem, v.ok)
        val u = ProjectPackage.read(ByteArrayInputStream(out.toByteArray()), tmp.newFolder("o"), resDir = File(tmp.root, "ro"))
        assertTrue(u.resources.isEmpty())
        assertEquals(0, u.missingResources)
        // and a project without imported LUTs or fonts packs as before: nothing listed
        val plain = ByteArrayOutputStream()
        ProjectPackage.write(plain, "{}".toByteArray(), JSONObject(), null, emptyList(),
            resources = ProjectResources.files(ProjectResources.referenced("{}".toByteArray(), JSONObject()), tmp.newFolder("l"), tmp.newFolder("f")))
        assertFalse(JSONObject(String(entries(plain.toByteArray()).getValue("klipp.json"))).has("resources"))
    }

    @Test fun aMissingLutKeepsItsNameInTheSavedLook() {
        // the timeline's look names a LUT this phone doesn't have: it renders without it, and saving keeps the name
        val o = JSONObject().put("exposure", 0.0).put("lut", "Brand").put("lutMix", 1.0)
        val g = ColorGrade(); val m = AudioMix()
        kotlinx.coroutines.runBlocking { gradeFromJson(o, g, m) }
        assertEquals("Brand", gradeToJson(g, m).getString("lut"))
        assertEquals(null, lookOf(g).lut)
    }

    @Test fun failedSecondResourceRollsBackOnlyTheFilesMadeByThisImport() {
        val lut = unpacked(ProjectResources.LUT, "Looks/Night", cube(0.1f).toByteArray(), "cube")
        val font = unpacked(ProjectResources.FONT, "Acme", "font".toByteArray(), "otf")
        for (lutFirst in listOf(true, false)) {
            val root = tmp.newFolder()
            val luts = File(root, "luts").apply { mkdir() }
            val fonts = File(root, "fonts")
            val blocker = if (lutFirst) fonts else File(luts, "Looks")
            blocker.writeText("do not replace")
            val kept = File(luts, "Earlier.cube").apply { writeText(cube(0.5f)) }
            val initial = filesIn(root).associateWith { it.readText() }
            val installed = if (lutFirst) File(luts, "Looks/Night.cube") else File(fonts, "Acme.otf")
            val order = if (lutFirst) listOf(lut, font) else listOf(font, lut)
            val checked = mutableListOf<String>()
            val error = org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                ProjectResources.install(order, luts, fonts) { kind, _ ->
                    if (checked.isNotEmpty()) assertArrayEquals(order.first().file.readBytes(), installed.readBytes())
                    checked += kind
                    true
                }
            }
            assertEquals(order.map { it.kind }, checked)
            assertEquals("cannot make ${blocker.name}", error.message)
            assertEquals(initial, filesIn(root).associateWith { it.readText() })
            assertTrue(kept.isFile && luts.isDirectory)
            assertFalse(installed.parentFile!!.exists())
        }
    }

    @Test fun importedCopiesUseTheNextFreeSuffixThenReuseIt() {
        for ((kind, ext) in listOf("lut" to "cube", "font" to "otf")) {
            val dir = tmp.newFolder()
            val r = unpacked(kind, "Match", "incoming".toByteArray(), ext)
            val stem = "Match - ${r.sha256.take(8)}"
            for (base in listOf("Match", stem)) File(dir, "$base.$ext").writeText("earlier")
            val first = ProjectResources.install(listOf(r), dir, dir)
            val target = File(dir, "$stem-2.$ext")
            assertEquals(listOf(target), first.created)
            assertEquals("$stem-2", (first.fonts + first.luts)["Match"])
            assertArrayEquals(r.file.readBytes(), target.readBytes())
            val second = ProjectResources.install(listOf(r), dir, dir)
            assertTrue(second.created.isEmpty())
            assertEquals(first.luts + first.fonts, second.luts + second.fonts)
            assertEquals(0, second.failed)
            for (base in listOf("Match", stem)) assertEquals("earlier", File(dir, "$base.$ext").readText())
        }
    }

    @Test fun exhaustingCopyNamesCannotOverwriteAnyLocalResource() {
        for ((kind, ext) in listOf("lut" to "cube", "font" to "ttf")) {
            val dir = tmp.newFolder()
            val r = unpacked(kind, "Match", "new".toByteArray(), ext)
            val stem = "Match - ${r.sha256.take(8)}"
            val names = listOf("Match", stem) + (2..99).map { "$stem-$it" }
            val expected = names.associate { File(dir, "$it.$ext") to "existing $it" }
            expected.forEach { (file, bytes) -> file.writeText(bytes) }
            val result = ProjectResources.install(listOf(r), dir, dir)
            assertEquals(1, result.failed)
            assertTrue(result.luts.isEmpty() && result.fonts.isEmpty() && result.created.isEmpty())
            assertEquals(expected, filesIn(dir).associateWith { it.readText() })
        }
    }

    @Test fun invalidResourcesAndMismatchedExtensionsStayOutOfTheLibrary() {
        val dir = tmp.newFolder()
        val lut = unpacked("lut", "Bad", "not a cube".toByteArray(), "cube")
        val wrongLut = unpacked("lut", "Wrong", cube(0f).toByteArray(), "txt")
        val wrongFont = unpacked("font", "Wrong", byteArrayOf(1), "txt")
        val unknown = unpacked("other", "Other", byteArrayOf(2), "cube")
        val checked = mutableListOf<String>()
        val result = ProjectResources.install(listOf(lut, wrongLut, wrongFont, unknown), dir, dir) { kind, file ->
            checked += kind
            ProjectResources.valid(kind, file)
        }
        assertEquals(listOf("lut"), checked)
        assertFalse(ProjectResources.valid("other", unknown.file))
        assertFalse(ProjectResources.valid("lut", File(dir, "absent.cube")))
        assertEquals(3, result.failed)
        assertTrue(result.created.isEmpty() && filesIn(dir).isEmpty())
    }

    @Test fun onlyNamedLutsInsideNestedArraysAreCollectedAndRewritten() {
        val look = JSONObject().put("lut", "Night").put("label", "Night")
        val nested = JSONArray().put("Night").put(42).put(look).put(JSONObject().put("lut", " "))
        val sidecar = JSONObject().put("looks", JSONArray().put(nested))
        val refs = ProjectResources.referenced("{}".toByteArray(), sidecar, { false }, { false })
        assertEquals(setOf("Night"), refs.luts)
        ProjectResources.renameLuts(sidecar, mapOf("Night" to "Night 2"))
        assertEquals("Night 2", look.getString("lut"))
        assertEquals("Night", look.getString("label"))
        assertEquals("Night", nested.getString(0))
        assertEquals(42, nested.getInt(1))
    }

    @Test fun fontEditsPreserveUnrelatedEscapesAndTheFullUnsignedId() {
        val source = """{ "id":18446744073709551615, "text" : "å\n\r\t\b\f\/\\\"","fo\u006et" : "B\u00e5t" }"""
        val original = source.toByteArray()
        val seen = mutableMapOf<String?, String>()
        assertTrue(source === ProjectResources.strings(source) { key, v -> seen[key] = v; null })
        assertEquals("å\n\r\t\b\u000c/\\\"", seen["text"])
        assertEquals("Båt", seen["font"])
        val replacement = "Å\n\r\t\b\u000c\\\""
        val result = ProjectResources.renameFonts(original, mapOf("Båt" to replacement)).decodeToString()
        assertTrue(result.startsWith(source.substringBefore("B\\u00e5t")))
        assertEquals(replacement, JSONObject(result).getString("font"))
        assertEquals(seen["text"], JSONObject(result).getString("text"))
        assertTrue(original === ProjectResources.renameFonts(original, mapOf("Unrelated" to "Alternative")))
    }

    @Test fun missingOrBrokenCaptionLooksDoNotInventFonts() {
        val tag = CaptionStyle.WORD_TAG
        val noFont = CaptionPresets.encode(mapOf("size" to 54.0))
        val data = JSONArray(listOf("klipp:in=fade", "klipp:font= ", "text$tag;n=0",
            "text$tag;c=???", "text$tag;c=$noFont", "text$tag;c=$keptLook")).toString().toByteArray()
        assertEquals(setOf("Acme3"), ProjectResources.referenced(data, JSONObject(), { false }, { false }).fonts)
        assertTrue(data === ProjectResources.renameFonts(data, mapOf("Elsewhere" to "New")))
        val changed = ProjectResources.renameFonts(data, mapOf("Acme3" to "New"))
        val before = JSONArray(data.decodeToString())
        val after = JSONArray(changed.decodeToString())
        for (i in 0..4) assertEquals(before.getString(i), after.getString(i))
        assertEquals(setOf("New"), ProjectResources.referenced(changed, JSONObject(), { false }, { false }).fonts)
    }
}
