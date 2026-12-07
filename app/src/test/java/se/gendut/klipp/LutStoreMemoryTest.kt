package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.Spektra
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A zip of LUTs is checked and written one LUT at a time without keeping every table in memory, a LUT that left the
 * memory comes back from its file as the same table, and LUTs with the same file name in two of its folders stay two
 * LUTs for what bakes a LUT into the film.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LutStoreMemoryTest {
    companion object {
        @BeforeClass @JvmStatic fun data() {
            Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }
        }
        private const val N = 33
        /** The bytes of one 33³ table. */
        private const val ONE = N * N * N * 3 * 4L
    }

    /** Hands out one zip under a name ending in .zip, as a file picker does. */
    class ZipProvider : ContentProvider() {
        companion object { var file: File? = null }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf<Any>("pack.zip")) }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file!!, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private val ctx = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        LutStore.init(ctx)
        Robolectric.setupContentProvider(ZipProvider::class.java, "klipp.test.luts")
    }

    /** A 33³ LUT that scales every color by [k]. */
    private fun cube(k: Float) = buildString {
        append("LUT_3D_SIZE $N\n")
        for (b in 0 until N) for (g in 0 until N) for (r in 0 until N)
            append(r / (N - 1f) * k).append(' ').append(g / (N - 1f) * k).append(' ').append(b / (N - 1f) * k).append('\n')
    }

    /** Twelve LUTs in folders A and B (both with a Warm.cube), imported the way the app does. Returns importAll's names. */
    private fun importPack(): List<String> {
        val zip = File(ctx.cacheDir, "pack.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            fun put(path: String, k: Float) { z.putNextEntry(ZipEntry(path)); z.write(cube(k).toByteArray()); z.closeEntry() }
            put("A/Warm.cube", 0.5f)
            put("B/Warm.cube", 0.9f)
            for (i in 0 until 5) put("A/L$i.cube", 0.55f + i * 0.02f)
            for (i in 0 until 5) put("B/L$i.cube", 0.75f + i * 0.02f)
        }
        ZipProvider.file = zip
        val r = LutStore.importAll(ctx, listOf(Uri.parse("content://klipp.test.luts/pack.zip")))
        assertEquals(0, r.failed)
        return r.names
    }


    @Test fun sameShortNameInTwoGroupsBakesSeparately() {
        importPack()
        val a = LutStore.get("A/Warm")!!
        val b = LutStore.get("B/Warm")!!
        assertFalse(a.data contentEquals b.data)
        val film = Film()
        val fa = Spektra.composite(a, 1f, film)
        val fb = Spektra.composite(b, 1f, film)
        assertFalse("B/Warm got A/Warm's film bake", fa.data contentEquals fb.data)
    }

    @Test fun aZipPackIsNotKeptInMemory() {
        val names = importPack()
        assertEquals(12, names.size)
        assertTrue(names.containsAll(listOf("A/Warm", "B/Warm", "A/L0", "B/L4")))
        // (the LUT folder of the first test that set LutStore up: the store is one object for the whole run)
        val dir = LutStore::class.java.getDeclaredField("dir").apply { isAccessible = true }.get(LutStore) as File
        for (n in names) assertTrue(n, File(dir, "$n.cube").isFile)
        // the first LUT (the one the app applies at once) stays; the other eleven are read from their files when used
        val kept = LutStore.cachedNames().filter { it in names }
        assertEquals(listOf(names.first()), kept)
    }

    @Test fun aLutThatWentIsReadBackTheSame() {
        val names = importPack()
        val budget = LutStore.budgetBytes
        LutStore.budgetBytes = 1_000_000 // two 33³ tables
        try {
            val a = LutStore.get("A/Warm")!!
            for (n in names) LutStore.get(n)!!
            assertTrue(LutStore.cachedBytes() <= 1_000_000 + ONE + 64)
            assertFalse("A/Warm" in LutStore.cachedNames())
            val again = LutStore.get("A/Warm")!!
            assertNotSame(a, again)
            assertEquals(a.name, again.name)
            assertEquals(a.size, again.size)
            assertTrue(a.data contentEquals again.data)
            assertTrue(a.domainMin contentEquals again.domainMin)
            assertTrue(a.domainMax contentEquals again.domainMax)
            assertEquals(a.cacheId, again.cacheId)
        } finally {
            LutStore.budgetBytes = budget
        }
    }
}
