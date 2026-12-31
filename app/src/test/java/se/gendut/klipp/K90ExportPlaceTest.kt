package se.gendut.klipp

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.MutableState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportPlace

private const val AUTH = "se.gendut.klipp.test.docs"
private const val SD_AUTH = "com.android.externalstorage.documents"

class K90DocsProvider : ContentProvider() {
    @Volatile var queries = 0
    @Volatile var answer: (String) -> Cursor? = { null }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        queries++
        return answer(DocumentsContract.getDocumentId(uri))
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90ExportPlaceTest {
    private val c = RuntimeEnvironment.getApplication()
    private val prefs get() = c.getSharedPreferences("export_place", Context.MODE_PRIVATE)
    private val a = DocumentsContract.buildTreeDocumentUri(AUTH, "a-id")
    private val b = DocumentsContract.buildTreeDocumentUri(AUTH, "b-id")
    private lateinit var docs: K90DocsProvider

    @Before fun setUp() {
        Str.init(c)
        clean()
        docs = Robolectric.buildContentProvider(K90DocsProvider::class.java).create(AUTH).get()
    }

    @After fun clean() {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        c.contentResolver.persistedUriPermissions.filter { it.uri.authority in setOf(AUTH, SD_AUTH) }.forEach { c.contentResolver.releasePersistableUriPermission(it.uri, rw) }
        prefs.edit().clear().commit()
        restart()
    }

    /** As in a new process: nothing in memory, preferences and grants kept. */
    private fun restart() {
        fun field(name: String) = ExportPlace::class.java.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field("tree\$delegate").get(null) as MutableState<Uri?>).value = null
        field("loaded").set(null, false)
    }

    private fun name(n: String?) = MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)).apply { addRow(arrayOf<Any?>(n)) }

    @Test fun resolvedNameSurvivesRestartWithoutAsking() {
        ExportPlace.choose(c, a)
        assertEquals("a-id", ExportPlace.label(c))
        assertEquals(0, docs.queries)
        val cursor = name("Alfa")
        docs.answer = { cursor }
        assertEquals("Alfa", ExportPlace.resolveLabel(c, a))
        assertTrue(cursor.isClosed)
        restart()
        assertEquals(a, ExportPlace.load(c))
        assertEquals("Alfa", ExportPlace.label(c))
        assertEquals(1, docs.queries)
    }

    @Test fun noUsableNameFallsBackAndKeepsAnyCache() {
        ExportPlace.choose(c, a)
        val bad = listOf<() -> Cursor?>(
            { null }, { MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)) },
            { name(null) }, { name("  ") }, { MatrixCursor(emptyArray()).apply { addRow(emptyArray<Any>()) } },
            { throw SecurityException("gone") }, { throw IllegalStateException("broken") },
        )
        bad.forEach { reply ->
            docs.answer = { reply() }
            assertEquals("a-id", ExportPlace.resolveLabel(c, a))
            assertFalse(prefs.contains("label"))
        }
        docs.answer = { name("Alfa") }
        ExportPlace.resolveLabel(c, a)
        bad.forEach { reply ->
            docs.answer = { reply() }
            assertEquals("Alfa", ExportPlace.resolveLabel(c, a))
        }
    }

    @Test fun anotherFolderNeverBorrowsTheCachedName() {
        ExportPlace.choose(c, a)
        docs.answer = { name("Alfa") }
        ExportPlace.resolveLabel(c, a)
        ExportPlace.choose(c, b)
        assertEquals("b-id", ExportPlace.label(c))
    }

    /** Starts resolving [a], runs [change] while the provider is still busy, then lets it answer. */
    private fun resolveWhile(change: () -> Unit): String {
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        docs.answer = { id ->
            if (id == "a-id") {
                asked.countDown()
                check(go.await(5, SECONDS))
                name("Alfa")
            } else name("Beta")
        }
        ExportPlace.choose(c, a)
        val task = FutureTask<String> { ExportPlace.resolveLabel(c, a) }
        Thread(task).start()
        val result: String
        try {
            assertTrue(asked.await(5, SECONDS))
            change()
        } finally {
            go.countDown()
            result = task.get(5, SECONDS)
        }
        return result
    }

    @Test fun lateAnswerDoesNotReplaceTheNewFolder() {
        assertEquals("Alfa", resolveWhile {
            ExportPlace.choose(c, b)
            ExportPlace.resolveLabel(c, b)
        })
        assertEquals("Beta", ExportPlace.label(c))
        assertEquals(b.toString(), prefs.getString("labelTree", null))
    }

    @Test fun lateAnswerAfterGoingBackToMoviesIsNotCached() {
        resolveWhile { ExportPlace.choose(c, null) }
        assertNull(ExportPlace.load(c))
        assertFalse(prefs.contains("label"))
        assertEquals(Str.t(R.string.exportui_place_default), ExportPlace.label(c))
    }

    @Test fun sdCardIsNamedFromItsAddressAndNeedsItsGrant() {
        val provider = Robolectric.buildContentProvider(K90DocsProvider::class.java).create(SD_AUTH).get()
        val sd = DocumentsContract.buildTreeDocumentUri(SD_AUTH, "1A2B-3C4D:Film")
        ExportPlace.choose(c, sd)
        restart()
        assertEquals(sd, ExportPlace.usable(c))
        assertEquals("1A2B-3C4D/Film", ExportPlace.resolveLabel(c, sd))
        assertEquals(0, provider.queries)
        c.contentResolver.releasePersistableUriPermission(sd, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertNull(ExportPlace.usable(c))
        assertEquals("1A2B-3C4D/Film", ExportPlace.label(c))
    }

    @Test
    fun labelReadsNameAndTreeFromSameCacheState() {
        prefs.edit().putString("labelTree", a.toString()).putString("label", "Name A").commit()

        var swapped = false
        fun swapOnce() {
            if (swapped) return
            swapped = true
            prefs.edit().putString("labelTree", b.toString()).putString("label", "Name B").commit()
        }
        val swapping = object : SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? =
                prefs.getString(key, defValue).also { swapOnce() }

            override fun getAll(): MutableMap<String, *> {
                val snapshot = HashMap(prefs.all)
                swapOnce()
                return snapshot
            }
        }
        val context = object : ContextWrapper(c) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == "export_place") swapping else super.getSharedPreferences(name, mode)
        }

        assertEquals("Name A", ExportPlace.label(context, a))
        assertTrue("the cache was never read", swapped)
    }

    @Test fun mediaAudio() = assertEquals(Str.t(R.string.sound_place),
        ExportPlace.labelOf(c, Uri.parse("content://media/external/audio/media/1")))

    @Test fun brokenUri() = assertEquals(ExportPlace.label(c),
        ExportPlace.labelOf(c, Uri.parse("content://other.provider/junk")))

    @Test fun sdRoot() = assertEquals(
        "1A2B-3C4D",
        ExportPlace.labelOf(c, DocumentsContract.buildDocumentUri(SD_AUTH, "1A2B-3C4D:film.mp4")))

    @Test fun incompleteCache() {
        val t = DocumentsContract.buildTreeDocumentUri("other.provider", "folder-id")
        prefs.edit().clear().putString("labelTree", t.toString()).commit()
        assertEquals("folder-id", ExportPlace.label(c, t))
    }
}
