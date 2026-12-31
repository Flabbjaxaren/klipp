package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.core.app.ActivityOptionsCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.RawKind
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/** The folders a phone's folder picker hands out. */
class K90SourcesDocs : ContentProvider() {
    class Doc(val name: String?, val mime: String, val bytes: Long, val time: Long, val file: File?)

    companion object {
        const val AUTHORITY = "klipp.test.k90raw"
        private val docs = ConcurrentHashMap<String, Doc>()
        private val kids = ConcurrentHashMap<String, List<String>>()
        /** Folders whose storage doesn't answer. */
        val failing: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun forget() { docs.clear(); kids.clear(); failing.clear() }
        fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, id)
        fun uri(tree: String, id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree(tree), id)

        fun add(parent: String, name: String?, bytes: Long = 10, time: Long = 0, folder: Boolean = false, file: File? = null, id: String = "$parent/$name"): String {
            docs[id] = Doc(name, if (folder) Document.MIME_TYPE_DIR else "application/octet-stream", bytes, time, file)
            kids[parent] = kids[parent].orEmpty() + id
            return id
        }
        /** The picked folder's own details. */
        fun root(id: String, name: String, time: Long) { docs[id] = Doc(name, Document.MIME_TYPE_DIR, 0, time, null) }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val id = DocumentsContract.getDocumentId(uri)
        check(id !in failing) { "the storage is gone" }
        val out = MatrixCursor(projection!!)
        val ids = if (uri.lastPathSegment == "children") kids[id].orEmpty() else listOf(id)
        for (i in ids) docs[i]?.let { d ->
            out.addRow(projection.map<String, Any?> {
                when (it) {
                    Document.COLUMN_DOCUMENT_ID -> i
                    Document.COLUMN_DISPLAY_NAME -> d.name
                    Document.COLUMN_MIME_TYPE -> d.mime
                    Document.COLUMN_SIZE -> d.bytes
                    Document.COLUMN_LAST_MODIFIED -> d.time
                    else -> null
                }
            })
        }
        return out
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(docs[DocumentsContract.getDocumentId(uri)]?.file ?: throw FileNotFoundException("$uri"), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri): String? = docs[DocumentsContract.getDocumentId(uri)]?.mime
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** The RAW tab over real folders: what is found in them, its cards, and the sources added, removed and read again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [K75MediaMcrawShadow::class])
class K90SourcesPickerTest {
    @get:Rule val rule = createComposeRule()

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val docs = K90SourcesDocs
    private val movies = "primary:DCIM/Movies"
    private val card = "1234-ABCD:Raw"
    private lateinit var take: File

    /** The folder picker: the last request, answered by [answer]. */
    private val phone = object : ActivityResultRegistryOwner {
        var code = -1
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) { code = requestCode }
        }
    }
    private fun answer(u: Uri?) { rule.runOnIdle { phone.activityResultRegistry.dispatchResult<Uri?>(phone.code, u) }; rule.waitForIdle() }

    private var picked by mutableStateOf(emptyList<Uri>())
    private var sort by mutableStateOf(PickSort.NEWEST)
    private var refresh by mutableIntStateOf(0)
    private var listed = emptyList<Uri>()
    private val toggled = ArrayList<Uri>()

    @Before fun setUp() {
        docs.forget(); K75MediaRawTake.reset(); RawThumbs.cache.clear()
        Robolectric.setupContentProvider(K90SourcesDocs::class.java, K90SourcesDocs.AUTHORITY)
        take = File(ctx.cacheDir, "k90picker.mcraw").apply { writeText("raw") }
    }

    @After fun tearDown() { docs.forget(); K75MediaRawTake.reset(); RawThumbs.cache.clear(); take.delete() }

    private fun show() {
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone) {
                KlippTheme { Column { RawPanel(picked, sort, refresh, { listed = it }) { toggled += it } } }
            }
        }
        rule.waitForIdle()
    }
    private fun wait(what: () -> Boolean) = rule.waitUntil(10_000) { what() }
    private fun there(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun tap(tag: String) { rule.onNodeWithTag(tag, useUnmergedTree = true).performClick(); rule.waitForIdle() }
    private fun reads(text: String) = rule.onNodeWithText(text, substring = true, useUnmergedTree = true).assertExists()

    private fun frames(parent: String) { docs.add(parent, "RAW_00001.dng", bytes = 40); docs.add(parent, "RAW_00002.dng", bytes = 50) }

    // ------------------------------------------------------------------ the sources

    @Test fun theSourcesStartWithTheOldFolderAndAreKeptInOrder() {
        assertEquals(emptyList<Uri>(), RawSources.list(ctx))
        ctx.getSharedPreferences("klipp_raw", 0).edit().clear().commit()
        val old = docs.tree(movies); val new = docs.tree(card)
        McrawFolder.setTree(ctx, old)
        assertEquals("the folder from before the RAW tab", listOf(old), RawSources.list(ctx))
        RawSources.add(ctx, new); RawSources.add(ctx, new)
        assertEquals("once each", listOf(old, new), RawSources.list(ctx))
        RawSources.remove(ctx, new)
        assertEquals(listOf(old), RawSources.list(ctx))
        assertTrue("the grant stays: other parts of the app may need it (F113)", ctx.contentResolver.persistedUriPermissions.any { it.uri == new })
        RawSources.remove(ctx, old)
        assertEquals("the old folder doesn't come back once removed", emptyList<Uri>(), RawSources.list(ctx))
    }

    @Test fun aSourceIsCalledByItsOwnFolder() {
        assertEquals("Movies", RawSources.label(docs.tree(movies)))
        assertEquals("Raw", RawSources.label(docs.tree(card)))
        assertEquals("the whole storage", "Storage", RawSources.label(docs.tree("primary:")))
        assertEquals("no folder of a picker's", "Storage", RawSources.label(Uri.parse("file:///x")))
    }

    @Test fun everyRawClipInTheSourcesIsFoundNewestFirst() {
        docs.add(movies, "clip.mcraw", bytes = 500, time = 5); docs.add(movies, "old.RRAW", time = 1); docs.add(movies, "take.CRAW", time = 4)
        docs.add(movies, "notes.txt", time = 8); docs.add(movies, null, time = 8, id = "$movies/nameless")
        docs.add(movies, ".dng", folder = true, time = 8); docs.add(movies, "empty", folder = true, time = 8)
        frames(docs.add(movies, "scene", folder = true, time = 3))
        docs.root(card, "PhotonTake", 9); frames(card)
        frames("primary:unnamed")
        docs.failing += "primary:pulled"
        for (id in listOf("primary:pulled", movies, card, "primary:unnamed")) RawSources.add(ctx, docs.tree(id))
        val f = RawSources.files(ctx)
        assertEquals(listOf("PhotonTake", "clip.mcraw", "take.CRAW", "scene", "old.RRAW", "DNG"), f.map { it.name })
        assertEquals(listOf(RawKind.DNG, RawKind.MCRAW, RawKind.CRAW, RawKind.DNG, RawKind.RRAW, RawKind.DNG), f.map { it.kind })
        assertEquals("a folder is as big as its frames", listOf(90L, 500L, 10L, 90L, 10L, 90L), f.map { it.bytes })
        assertEquals(docs.uri(movies, "$movies/clip.mcraw"), f[1].uri)
        assertEquals(0L, f.last().time)
    }

    // ------------------------------------------------------------------ the page

    @Test fun theCardsSayWhatEachClipIs() {
        val tall = docs.uri(movies, docs.add(movies, "tall.mcraw", bytes = 2_500_000_000, time = 1_700_000_000_000))
        val wide = docs.uri(movies, docs.add(movies, "wide.rraw", bytes = 7_000_000))
        val new = docs.uri(movies, docs.add(movies, "new.mcraw", time = 5, file = take))
        val bmp = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        RawThumbs.cache["$tall"] = Mcraw.Thumb(bmp, 4000, 3000, 24.0, 75.0, 90)
        RawThumbs.cache["$wide"] = Mcraw.Thumb(bmp, 1920, 1080, 60.0, 130.0)
        RawSources.add(ctx, docs.tree(movies))
        picked = listOf(wide, tall)
        show()
        wait { there("raw:new.mcraw") && RawThumbs.cache.containsKey("$new") }
        rule.waitForIdle()
        reads("3000×4000 · 24 fps · ${"%.1f GB".format(2.5)} · ")
        reads("1920×1080 · 60 fps · 7 MB")
        reads("64×48 · 25 fps")
        reads("1:15"); reads("2:10"); reads(durText(0.2))
        assertTrue(there("raw:badge:RAWR"))
        // the places they were picked in
        rule.onNodeWithText("1", useUnmergedTree = true).assertExists(); rule.onNodeWithText("2", useUnmergedTree = true).assertExists()
        assertEquals("the preview's file is closed", 0, K75MediaRawTake.open.get())
        assertEquals(listOf(tall, new, wide), listed)
        rule.runOnIdle { sort = PickSort.LONGEST }
        rule.waitForIdle()
        assertEquals("the longest first", listOf(wide, tall, new), listed)
        tap("raw:tall.mcraw")
        assertEquals(listOf(tall), toggled)
    }

    @Test fun theKindsFilterTheListUntilTheirFilesAreGone() {
        val a = docs.uri(movies, docs.add(movies, "a.mcraw", time = 3)); val r = docs.uri(movies, docs.add(movies, "r.rraw", time = 1))
        docs.root(card, "PhotonTake", 2); frames(card)
        val dng = docs.uri(card, card)
        // (three kinds: their chips all fit the page's width)
        docs.add("primary:C", "c.rraw", time = 0)
        for (id in listOf(movies, card, "primary:C")) RawSources.add(ctx, docs.tree(id))
        show()
        wait { listed.size == 4 }
        assertEquals(listOf(a, dng, r), listed.take(3))
        rule.waitForIdle()
        tap("raw:kind:DNG")
        assertEquals(listOf(dng), listed)
        tap("raw:kind:DNG")
        assertEquals("tapped again: all", 4, listed.size)
        tap("raw:kind:MCRAW"); tap("raw:kind:all")
        assertEquals(4, listed.size)
        tap("raw:kind:DNG")
        // F114: the source with the chosen kind goes – the rest shows, not an empty list
        tap("raw:remove:Raw")
        wait { listed.size == 3 }
        assertEquals(listOf(a, r), listed.take(2))
        tap("raw:remove:Movies")
        wait { listed.size == 1 }
        rule.waitForIdle()
        rule.onNodeWithTag("raw:kind:all").assertDoesNotExist()
        tap("raw:remove:C")
        rule.onNodeWithTag("raw:addFirst").assertExists()
    }

    @Test fun aFolderAddedShowsWhatItHoldsAndIsReadAgain() {
        show()
        tap("raw:addFirst")
        answer(null)
        rule.onNodeWithTag("raw:addFirst").assertExists()
        assertEquals("closed without a folder", emptyList<Uri>(), RawSources.list(ctx))
        tap("raw:addFirst")
        answer(docs.tree(movies))
        assertEquals(listOf(docs.tree(movies)), RawSources.list(ctx))
        wait { rule.onAllNodesWithTag("raw:source:Movies").fetchSemanticsNodes().isNotEmpty() }
        val none = ctx.getString(R.string.raw_none)
        wait { runCatching { rule.onNodeWithText(none).assertExists() }.isSuccess }
        // filmed meanwhile: there once the page reads the sources again
        docs.add(movies, "one.rraw", time = 1)
        rule.runOnIdle { refresh++ }
        wait { there("raw:one.rraw") }
        docs.add(movies, "two.rraw", time = 2)
        rule.onNodeWithTag("raw:refresh").performTouchInput { swipeDown() }
        wait { there("raw:two.rraw") }
        // another source beside it
        docs.add(card, "three.rraw", time = 3)
        tap("raw:add")
        answer(docs.tree(card))
        wait { listed.size == 3 }
        assertEquals(docs.uri(card, "$card/three.rraw"), listed.first())
    }
}
