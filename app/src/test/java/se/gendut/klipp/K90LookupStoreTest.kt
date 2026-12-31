package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ByteBudgetLru
import se.gendut.klipp.engine.CubeLut
import se.gendut.klipp.engine.LutStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A LUT folder of the test's own: the store is one object for the whole run and keeps the first folder it was given. */
internal object K90LookupLuts {
    private val field = LutStore::class.java.getDeclaredField("dir").apply { isAccessible = true }
    private var before: File? = null

    /** The store as in an app just started, not set up yet. Returns the folder it will use. */
    fun open(ctx: Context): File {
        before = field.get(LutStore) as File?
        field.set(LutStore, null)
        return File(ctx.filesDir, "luts").apply { deleteRecursively(); mkdirs() }
    }

    fun close() {
        LutStore.delete(LutStore.names.filterNot { LutStore.isBuiltIn(it) })
        idle()
        field.set(LutStore, before)
        LutStore.delete(emptyList())
        idle()
    }

    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** A 2³ LUT that scales every color by [k]. */
    fun cube(k: Float) = buildString {
        append("LUT_3D_SIZE 2\n")
        for (b in 0..1) for (g in 0..1) for (r in 0..1) append("${r * k} ${g * k} ${b * k}\n")
    }

    fun put(dir: File, name: String, k: Float = 0.5f) = File(dir, "$name.cube").apply { parentFile!!.mkdirs(); writeText(cube(k)) }
}

/** The files a picker hands out: each with the name its provider gives it (null: a row without one is not there). */
class K90LookupProvider : ContentProvider() {
    class Doc(val display: String?, val bytes: ByteArray?, val cursor: Boolean = true)
    companion object { val docs = HashMap<String, Doc>() }
    private fun doc(uri: Uri) = docs.getValue(uri.lastPathSegment!!)
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val d = doc(uri)
        if (!d.cursor) return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { if (d.display != null) addRow(arrayOf<Any>(d.display)) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val b = doc(uri).bytes ?: throw FileNotFoundException("gone")
        val f = File(context!!.cacheDir, "k90-${uri.lastPathSegment}").apply { writeBytes(b) }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** The LUT library over its files: what is listed, imported, refused and deleted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90LookupStoreTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private val builtIn = listOf(LutStore.TEAL_ORANGE, LutStore.BLEACH)

    @Before fun setUp() {
        dir = K90LookupLuts.open(ctx)
        Robolectric.setupContentProvider(K90LookupProvider::class.java, "klipp.test.k90lookup")
    }

    @After fun tearDown() { K90LookupLuts.close(); K90LookupProvider.docs.clear() }

    private fun doc(id: String, display: String?, bytes: ByteArray?, cursor: Boolean = true): Uri {
        K90LookupProvider.docs[id] = K90LookupProvider.Doc(display, bytes, cursor)
        return Uri.parse("content://klipp.test.k90lookup/$id")
    }
    private fun cube(id: String, display: String?, k: Float = 0.5f, cursor: Boolean = true) = doc(id, display, K90LookupLuts.cube(k).toByteArray(), cursor)

    private fun zip(vararg entries: Pair<String, String?>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> for ((name, text) in entries) { z.putNextEntry(ZipEntry(name)); text?.let { z.write(it.toByteArray()) }; z.closeEntry() } }
    }.toByteArray()

    /** The white corner of the stored LUT: what [K90LookupLuts.cube] scaled it to. */
    private fun white(name: String) = LutStore.get(name)!!.applyTetrahedral(1f, 1f, 1f)[0]

    @Test fun theFolderIsListedByGroupAndOnlyItsLuts() {
        // before the store has its folder: only the built-in ones, and nothing to delete
        val g = LutStore.generation
        LutStore.delete(listOf("K90 ingen"))
        assertEquals(g, LutStore.generation)
        assertNull(LutStore.get("K90 ingen mapp"))

        K90LookupLuts.put(dir, "K90 beta"); K90LookupLuts.put(dir, "K90 Alfa")
        K90LookupLuts.put(dir, "Natt/K90 blå"); K90LookupLuts.put(dir, "dag/K90 sol")
        K90LookupLuts.put(dir, "Mapp.cube/K90 inne") // (a folder may be named as a file)
        File(dir, "anteckning.txt").writeText("x"); File(dir, "Natt/läs mig.txt").writeText("x")
        File(dir, "Natt/Under.cube").mkdirs()
        LutStore.init(ctx)
        assertEquals(builtIn + listOf("K90 Alfa", "K90 beta", "dag/K90 sol", "Mapp.cube/K90 inne", "Natt/K90 blå"), LutStore.names.toList())
        // the folder is gone (the app's storage cleared under it): the built-in ones are still there
        dir.deleteRecursively()
        LutStore.delete(listOf("K90 beta")); K90LookupLuts.idle()
        assertEquals(builtIn, LutStore.names.toList())
        assertNotNull(LutStore.get(LutStore.BLEACH))
    }

    @Test fun aZipsFoldersBecomeGroups() {
        LutStore.init(ctx)
        val z = zip("Pack/" to null, "Pack/readme.txt" to "hej", "Pack/.dold.cube" to K90LookupLuts.cube(1f), "__MACOSX/Pack/skugga.cube" to K90LookupLuts.cube(1f),
            "Pack\\Natt.cube" to K90LookupLuts.cube(0.2f), "Lös.cube" to K90LookupLuts.cube(0.3f), "Djup/Inre/Mjuk.CUBE" to K90LookupLuts.cube(0.4f),
            "Djup/Inre/Hård.cube" to K90LookupLuts.cube(0.6f), "Pack/Trasig.cube" to "LUT_3D_SIZE 2\n0 0 0\n", ". ./Udda.cube" to K90LookupLuts.cube(0.7f))
        val r = LutStore.importAll(ctx, listOf(doc("z", "Mitt paket.ZIP", z)))
        assertEquals(listOf("Pack/Natt", "Mitt paket/Lös", "Inre/Mjuk", "Inre/Hård", "LUT/Udda"), r.names)
        assertEquals("only the broken LUT counts as failed", 1, r.failed)
        K90LookupLuts.idle()
        assertEquals(builtIn + listOf("Inre/Hård", "Inre/Mjuk", "LUT/Udda", "Mitt paket/Lös", "Pack/Natt"), LutStore.names.toList())
        assertEquals(0.2f, white("Pack/Natt"), 1e-6f)
        assertEquals(0.4f, white("Inre/Mjuk"), 1e-6f)

        // a group's folder goes with its last LUT, and only then; a built-in LUT can't be deleted
        LutStore.delete(listOf("Pack/Natt", "Inre/Mjuk", "Finns inte/x", LutStore.TEAL_ORANGE)); K90LookupLuts.idle()
        assertFalse(File(dir, "Pack").exists())
        assertEquals(listOf("Hård.cube"), File(dir, "Inre").list()!!.toList())
        assertNull(LutStore.get("Pack/Natt"))
        assertNotNull(LutStore.get(LutStore.TEAL_ORANGE))
        assertEquals(builtIn + listOf("Inre/Hård", "LUT/Udda", "Mitt paket/Lös"), LutStore.names.toList())
    }

    /** A download that broke off: the LUTs before the break are kept, and the failure is counted. */
    @Test fun aZipCutShortKeepsWhatCameWhole() {
        val first = "A/K90 hel.cube"; val second = "A/K90 halv.cube"
        val whole = zip(first to K90LookupLuts.cube(0.5f), second to K90LookupLuts.cube(0.9f))
        val at = String(whole, Charsets.ISO_8859_1).indexOf("PK\u0003\u0004", 4)
        val r = LutStore.importAll(ctx, listOf(doc("half", "h.zip", whole.copyOf(at + 30 + second.length + 5)), doc("gone", "g.zip", null)))
        assertEquals(listOf("A/K90 hel"), r.names)
        assertEquals(2, r.failed)
        assertEquals(listOf("K90 hel.cube"), File(dir, "A").list()!!.toList())
    }

    @Test fun failedFilesAreCountedAndChangeNothing() {
        LutStore.init(ctx)
        val g = LutStore.generation
        val bad = listOf(doc("text", "K90 text.cube", "hej".toByteArray()), doc("gone", "K90 borta.cube", null))
        val r = LutStore.importAll(ctx, bad)
        assertEquals(emptyList<String>(), r.names); assertEquals(2, r.failed)
        assertEquals("nothing to draw anew", g, LutStore.generation)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
        val mixed = LutStore.importAll(ctx, bad + cube("ok", "K90 bra.cube"))
        assertEquals(listOf("K90 bra"), mixed.names); assertEquals(2, mixed.failed)
        assertEquals(g + 1, LutStore.generation)
        // without a name from the provider, whether it has no row or no answer at all
        assertEquals(listOf("LUT", "LUT"), LutStore.importAll(ctx, listOf(cube("norow", null), cube("nocursor", null, cursor = false))).names)
    }

    @Test fun aSingleImportReplacesItsOwnFileAndRefusesOthers() {
        LutStore.init(ctx)
        assertNull("not there yet", LutStore.get("K90 Varm"))
        val g = LutStore.generation; val rev = LutStore.revision
        assertEquals("K90 Varm", LutStore.import(ctx, cube("a", "K90 Varm.cube", 0.5f)))
        assertEquals("no longer taken for missing", 0.5f, white("K90 Varm"), 1e-6f)
        assertEquals("K90 Varm", LutStore.import(ctx, cube("b", "K90 Varm.cube", 0.8f)))
        assertEquals(0.8f, white("K90 Varm"), 1e-6f)
        K90LookupLuts.idle()
        assertEquals(g + 2, LutStore.generation); assertEquals(rev + 2, LutStore.revision)
        assertEquals(builtIn + "K90 Varm", LutStore.names.toList())

        val e = assertThrows(IllegalArgumentException::class.java) { LutStore.import(ctx, doc("c", "K90 Varm.cube", "LUT_1D_SIZE 4".toByteArray())) }
        assertEquals(Str.t(R.string.lut_error_1d_unsupported), e.message)
        assertEquals("the old one is untouched", 0.8f, white("K90 Varm"), 1e-6f)
        assertEquals(g + 2, LutStore.generation)

        assertEquals("a built-in name is never taken", "${LutStore.BLEACH} 2", LutStore.import(ctx, cube("d", "${LutStore.BLEACH}.cube")))
        assertEquals("nothing left of the name", "LUT", LutStore.import(ctx, cube("e", ".cube")))
        assertEquals("LUT", LutStore.import(ctx, cube("f", null)))
        assertEquals("LUT", LutStore.import(ctx, cube("g", null, cursor = false)))
    }

    /** A project's package puts the file there after the store looked for it in vain. */
    @Test fun aMissingLutIsLookedForAgainOnceInstalled() {
        LutStore.init(ctx)
        assertNull(LutStore.cacheId("K90 sen"))
        val f = K90LookupLuts.put(dir, "K90 sen", 0.5f)
        assertNull("the disk isn't asked for every frame", LutStore.get("K90 sen"))
        val g = LutStore.generation
        LutStore.installed(emptyList()); assertEquals(g, LutStore.generation)
        LutStore.installed(listOf("K90 sen")); K90LookupLuts.idle()
        assertEquals(g + 1, LutStore.generation)
        assertEquals(LutStore.get("K90 sen")!!.cacheId, LutStore.cacheId("K90 sen"))
        assertTrue("K90 sen" in LutStore.names)
        // the file damaged later: no LUT, and no crash
        f.writeText("LUT_3D_SIZE 2\n0 0"); LutStore.installed(listOf("K90 sen"))
        assertNull(LutStore.get("K90 sen")); assertNull(LutStore.cacheId("K90 sen"))
    }

    @Test fun theMemoryBudgetLetsTheLeastUsedGo() {
        var budget = 10L
        val m = ByteBudgetLru<String, String>({ budget }, { it.length.toLong() })
        val first = "aaaa"
        assertSame(first, m.putIfAbsent("a", first))
        assertSame("what is there stays", first, m.putIfAbsent("a", "other"))
        m.putIfAbsent("b", "bbbb")
        assertEquals("aaaa", m.get("a")) // (used: b is the oldest now)
        m.putIfAbsent("c", "cccc")
        assertEquals(setOf("a", "c"), m.keys()); assertEquals(8L, m.bytes())
        m.putIfAbsent("big", "x".repeat(50))
        assertEquals("the newest stays though it is over alone", setOf("big"), m.keys()); assertEquals(50L, m.bytes())
        m.remove("a"); assertEquals("not there: nothing taken off", 50L, m.bytes())
        m.remove("big"); assertEquals(0L, m.bytes()); assertNull(m.get("big"))
        budget = 0
        m.putIfAbsent("d", "d"); assertEquals(setOf("d"), m.keys())
    }

    // ------------------------------------------------------------------ the .cube reader

    private fun eight(vararg first: String) = "LUT_3D_SIZE 2\n" + (first.toList() + List(8 - first.size) { "0" }).joinToString("\n") { "$it 0 1" }

    @Test fun numbersInEveryFormAreRead() {
        val forms = listOf("+0.5" to 0.5f, ".5" to 0.5f, "5." to 5f, "-1E+2" to -100f, "25e-2" to 0.25f,
            "0.12345678901234567890123" to 0.12345679f, "1234567890123456789012e-21" to 1.2345679f, "0.5f" to 0.5f)
        val l = CubeLut.parseCube("t", eight(*forms.map { it.first }.toTypedArray()))
        for ((i, f) in forms.withIndex()) assertEquals(f.first, f.second, l.data[i * 3], 1e-6f)
    }

    /** Lines that aren't three numbers are other programs' own: skipped, the table is whole without them. */
    @Test fun linesThatAreNotValuesAreSkipped() {
        val odd = listOf("- 0 0", "+ 0 0", ". 0 0", "1e 0 0", "1e+ 0 0", "1x 0 0", "1 2", "foo 1 2", "NaN y 2", "NaN 1 z", "FOO BAR", "   ", "# 1 2 3", "\t# x")
        val clean = eight("0.1", "0.2", "0.3")
        val l = CubeLut.parseCube("t", clean.replaceFirst("\n", "\n" + odd.joinToString("\n") + "\n").replace("LUT_3D_SIZE", "lut_3d_size"))
        assertArrayEquals(CubeLut.parseCube("t", clean).data, l.data, 0f)
    }

    /** The size line may come after the values, also for a LUT larger than what is first set aside. */
    @Test fun theSizeMayComeLast() {
        val n = 34
        val values = buildString { for (i in 0 until n * n * n) append(i % 97).append(" 0 ").append(i % 89).append('\n') }
        val last = CubeLut.parseCube("t", values + "LUT_3D_SIZE $n\n")
        assertEquals(n * n * n * 3, last.data.size)
        val i = n * n * n - 1
        assertEquals((i % 97).toFloat(), last.data[i * 3], 0f); assertEquals((i % 89).toFloat(), last.data[i * 3 + 2], 0f)
        assertArrayEquals(CubeLut.parseCube("t", "LUT_3D_SIZE $n\n$values").data, last.data, 0f)
    }

    @Test fun whatIsWrongWithAFileIsSaid() {
        fun said(text: String) = assertThrows(text.take(40), IllegalArgumentException::class.java) { CubeLut.parseCube("x", text) }.message
        assertEquals(Str.t(R.string.lut_error_no_size), said("0 0 0\n"))
        assertEquals(Str.t(R.string.lut_error_size_unsupported, 1), said("LUT_3D_SIZE 1\n0 0 0"))
        assertEquals(Str.t(R.string.lut_error_value_count, 1, 8), said("LUT_3D_SIZE 2\n0 0 0"))
        assertEquals("a value named in words", Str.t(R.string.lut_error_not_finite, 1), said("LUT_3D_SIZE 2\nNaN 0 0\n" + "0 0 0\n".repeat(7)))
        for (d in listOf("DOMAIN_MIN NaN 0 0", "DOMAIN_MAX 1 Infinity 1", "DOMAIN_MAX 1 1 0", "DOMAIN_MIN 0 2 0", "LUT_3D_INPUT_RANGE 1 0"))
            assertEquals(d, Str.t(R.string.lut_error_domain), said(d + "\n" + eight()))
        val zero = FloatArray(3); val one = FloatArray(3) { 1f }
        for (n in listOf(1, 130)) assertThrows(IllegalArgumentException::class.java) { CubeLut("x", n, FloatArray(3), zero, one) }
        assertThrows(IllegalArgumentException::class.java) { CubeLut("x", 2, FloatArray(23), zero, one) }
    }
}
