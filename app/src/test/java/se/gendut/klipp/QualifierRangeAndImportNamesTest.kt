package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Fonts
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeShaders
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.Qualifier
import java.io.File

/** What a qualifier selects above white, and the names imported LUTs are stored under. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QualifierRangeAndImportNamesTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = File(ctx.cacheDir, "names-${System.nanoTime()}").apply { mkdirs() }
    private val imported = ArrayList<String>()

    @After fun tearDown() { LutStore.delete(imported); dir.deleteRecursively(); idle() }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun key(q: Qualifier, r: Float, g: Float, b: Float) = GradeNode.key(GradeNode(1, sat = 1.5f, qual = q).params(), r, g, b, 0.5f, 0.5f)

    // ------------------------------------------------------------------ qualifier

    /** The nodes don't clamp: a sky lifted by node 1 comes into node 2 above 1. A range over everything takes it. */
    @Test fun aQualifierOverEverythingTakesWhatIsAboveWhite() {
        val all = Qualifier(on = true)
        for (c in listOf(floatArrayOf(1.2f, 1.2f, 1.2f), floatArrayOf(1.3f, 1.1f, 1f), floatArrayOf(1.6f, 0.9f, 0.4f), floatArrayOf(-0.1f, 0.2f, 0.4f)))
            assertEquals(c.toList().toString(), 1f, key(all, c[0], c[1], c[2]), 1e-4f)
        // the highlights only: white and what is above it alike, and not the midtones
        val high = Qualifier(on = true, lumLo = 0.8f, soft = 0.05f)
        assertEquals(1f, key(high, 1f, 1f, 1f), 1e-4f)
        assertEquals(1f, key(high, 1.4f, 1.4f, 1.4f), 1e-4f)
        assertEquals(0f, key(high, 0.4f, 0.4f, 0.4f), 1e-4f)
    }

    /** The dropper on a color above white: the qualifier it makes takes that color. */
    @Test fun aColorPickedAboveWhiteIsSelected() {
        for (c in listOf(floatArrayOf(1.5f, 1.5f, 1.5f), floatArrayOf(1.6f, 1.2f, 0.7f)))
            assertEquals(c.toList().toString(), 1f, key(Qualifier.around(c[0], c[1], c[2]), c[0], c[1], c[2]), 1e-4f)
    }

    @Test fun colorsWithinTheRangeAreReadAsBefore() {
        val (h, s, l) = Qualifier.hsl(0.6f, 0.2f, 0.2f)
        assertEquals(0f, h, 1e-6f); assertEquals(0.5f, s, 1e-6f); assertEquals(0.4f, l, 1e-6f)
    }

    /** The picture is made by the shaders: they read the color the same way. */
    @Test fun theShadersReadItTheSameWay() {
        assertTrue("toHsl(clamp(inRgb, 0.0, 1.0))" in GradeShaders.FRAGMENT)
        assertTrue("toHsl(clamp(inRgb, 0.0, 1.0))" in File("src/main/java/se/gendut/klipp/engine/GpuGrade.kt").readText())
    }

    // ------------------------------------------------------------------ names

    private fun cube(file: String, k: Float, sub: String = "a"): Uri {
        val sb = StringBuilder("LUT_3D_SIZE 2\n")
        for (b in 0..1) for (g in 0..1) for (r in 0..1) sb.append("${r * k} ${g * k} ${b * k}\n")
        return Uri.fromFile(File(File(dir, sub).apply { mkdirs() }, file).apply { writeText(sb.toString()) })
    }

    private fun import(vararg u: Uri): List<String> {
        val r = LutStore.importAll(ctx, u.toList())
        assertEquals(0, r.failed)
        imported += r.names
        idle()
        return r.names
    }

    @Test fun longNamesThatDifferAtTheEndStayTwoLuts() {
        val a = "Klipptest Utskriftsfilm Dagsljus Normal Kontrast D55"
        val b = "Klipptest Utskriftsfilm Dagsljus Normal Kontrast D65"
        val names = import(cube("$a.cube", 0.5f), cube("$b.cube", 0.9f))
        assertEquals(LutStore.clean(a), names[0])
        assertNotEquals("the second took the first one's place", names[0], names[1])
        assertEquals("a project's package keeps the name", names[1], LutStore.clean(names[1]))
        assertFalse(LutStore.get(names[0])!!.data contentEquals LutStore.get(names[1])!!.data)
        // both once more: each its own place, none new
        assertEquals(names, import(cube("$a.cube", 0.5f), cube("$b.cube", 0.9f)))
    }

    @Test fun aShortNameIsReplacedAsBefore() {
        val first = import(cube("Klipptest kort.cube", 0.5f)).single()
        val before = LutStore.get(first)!!.data
        assertEquals(first, import(cube("Klipptest kort.cube", 0.9f)).single())
        assertFalse(before contentEquals LutStore.get(first)!!.data)
    }

    /** The LUT list is keyed by name: two alike closed the app as it was opened. */
    @Test fun aFileNamedAsABuiltInLutGetsANameOfItsOwn() {
        val name = import(cube("${LutStore.BLEACH}.cube", 0.5f)).single()
        assertNotEquals(LutStore.BLEACH, name)
        assertTrue(name in LutStore.names)
        assertEquals("no name twice", LutStore.names.toSet().size, LutStore.names.size)
        assertFalse(LutStore.get(name)!!.data contentEquals LutStore.get(LutStore.BLEACH)!!.data)
    }

    /** One stored under that name by an earlier version. */
    @Test fun aBuiltInNameIsListedOnceWithAnOldFileThere() {
        LutStore.init(ctx)
        val store = LutStore::class.java.getDeclaredField("dir").apply { isAccessible = true }.get(LutStore) as File
        val old = File(store, "${LutStore.BLEACH}.cube").apply { writeText("LUT_3D_SIZE 2\n") }
        try {
            import(cube("Klipptest annan.cube", 0.5f))
            assertEquals(1, LutStore.names.count { it == LutStore.BLEACH })
        } finally { old.delete() }
    }

    /** The same rule for fonts: a family's static files have long names that differ last. */
    @Test fun aCutNameTakenByAnotherFileIsMarked() {
        val light = "BricolageGrotesque_24pt_SemiCondensed-ExtraLight"
        val bold = "BricolageGrotesque_24pt_SemiCondensed-ExtraBold"
        val cut = LutStore.clean(bold)
        assertEquals("both are cut alike", LutStore.clean(light), cut)
        assertEquals("free: as before", cut, LutStore.apart(cut, bold) { false })
        val marked = LutStore.apart(cut, bold) { it == cut }
        assertNotEquals(cut, marked)
        assertEquals(marked, LutStore.clean(marked))
        assertNotEquals(marked, LutStore.apart(cut, light) { it == cut })
        assertEquals("a short name is itself", "Inter-Bold", LutStore.apart("Inter-Bold", "Inter-Bold") { true })
        // the marked name is another file's too, and so are the first numbers
        val seen = ArrayList<String>()
        val free = LutStore.apart(cut, bold) { seen += it; seen.size < 12 }
        assertEquals("each tried once", 12, seen.toSet().size)
        assertEquals(marked, seen[1])
        assertTrue(free, free.endsWith(" 11"))
        for (n in seen) { assertTrue(n, n.length <= 40); assertEquals(n, LutStore.clean(n)) }
    }

    private fun stored(name: String): String {
        val store = LutStore::class.java.getDeclaredField("dir").apply { isAccessible = true }.get(LutStore) as File
        return File(store, "$name.cube").readText()
    }

    /** The name made up for a file named as a built-in LUT may be that of a LUT the user has. */
    @Test fun aBuiltInNamesNumberNeverTakesAnotherLutsPlace() {
        val two = import(cube("${LutStore.BLEACH} 2.cube", 0.3f)).single()
        assertEquals("${LutStore.BLEACH} 2", two)
        val before = stored(two)
        val name = import(cube("${LutStore.BLEACH}.cube", 0.5f)).single()
        assertEquals("${LutStore.BLEACH} 3", name)
        assertEquals("the user's own is untouched", before, stored(two))
        assertEquals("the same file again: no new one", name, import(cube("${LutStore.BLEACH}.cube", 0.5f)).single())
        assertEquals("other contents: a place of their own", "${LutStore.BLEACH} 4", import(cube("${LutStore.BLEACH}.cube", 0.7f)).single())
    }

    @Test fun aMarkedNameNeverTakesAnotherLutsPlace() {
        val a = "Klipptest Kollision med ett mycket langt namn D55"
        val b = "Klipptest Kollision med ett mycket langt namn D65"
        val cut = import(cube("$a.cube", 0.5f)).single()
        // another LUT has the marked name already
        val marked = LutStore.apart(LutStore.clean(b), b) { it == cut }
        assertEquals(marked, import(cube("$marked.cube", 0.3f)).single())
        val before = listOf(stored(cut), stored(marked))
        val name = import(cube("$b.cube", 0.9f)).single()
        assertFalse(name, name == cut || name == marked)
        assertEquals("both are untouched", before, listOf(stored(cut), stored(marked)))
        assertEquals("the same file again: no new one", name, import(cube("$b.cube", 0.9f)).single())
    }

    /** Fonts by the same rule, whichever extension the other font has. */
    @Test fun aLongFontNameNeverTakesAnotherFontsPlace() {
        val fonts = File(dir, "fonts").apply { mkdirs() }
        val raw = "BricolageGrotesque_24pt_SemiCondensed-ExtraBold.ttf"
        val mine = "this font".toByteArray()
        fun name() = Fonts.storedName(fonts, raw) { mine.inputStream() }
        val cut = LutStore.importName(raw, "x")
        assertEquals("free", cut, name())
        File(fonts, "$cut.otf").writeText("another one")
        val marked = name()
        assertNotEquals(cut, marked)
        File(fonts, "$marked.ttf").writeText("a third one")
        val third = name()
        assertFalse(third, third == cut || third == marked)
        File(fonts, "$third.ttf").writeBytes(mine)
        assertEquals("there already", third, name())
        // a name that was not cut is replaced as before, without a comparison
        File(fonts, "Kort.ttf").writeText("another one")
        assertEquals("Kort", Fonts.storedName(fonts, "Kort.ttf") { error("not read") })
    }

    /** Compared in pieces: a difference far in, another length, reads that come up short. */
    @Test fun filesAreComparedInPieces() {
        val text = "åäö 0.123456 €\n".repeat(20_000)
        val f = File(dir, "stor").apply { writeText(text) }
        assertTrue(LutStore.sameText(f, text))
        for (other in listOf(text.dropLast(1), text + "x", text.dropLast(1) + "x", "x" + text.drop(1), "")) assertFalse(LutStore.sameText(f, other))
        assertFalse("no such file", LutStore.sameText(File(dir, "saknas"), text))
        val bytes = f.readBytes()
        fun slow(data: ByteArray) = object : java.io.FilterInputStream(data.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 777))
        }
        assertTrue(LutStore.sameBytes(f, slow(bytes)))
        for (other in listOf(bytes.copyOf(bytes.size - 1), bytes.copyOf(bytes.size + 1), bytes.copyOf().also { it[it.size - 1] = 0 }, ByteArray(0)))
            assertFalse(LutStore.sameBytes(f, slow(other)))
        // whole pieces exactly, and one byte more
        val even = File(dir, "jamn").apply { writeBytes(ByteArray(64 shl 10)) }
        assertTrue(LutStore.sameBytes(even, ByteArray(64 shl 10).inputStream()))
        assertFalse(LutStore.sameBytes(even, ByteArray((64 shl 10) + 1).inputStream()))
    }
}
