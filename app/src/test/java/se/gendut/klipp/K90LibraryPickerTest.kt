package se.gendut.klipp

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.core.app.ActivityOptionsCompat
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.util.DataSource
import java.time.Duration

/** The phone's media tables, "video", "images" and "audio". The files themselves can't be opened. */
class K90LibraryMedia : ContentProvider() {
    data class Row(
        val id: Long, val name: String?, val taken: Long, val folder: String? = "Camera", val ms: Long = 5000, val w: Int = 1920, val h: Int = 1080,
        val turn: Int = 0, val modified: Long = 0, val bytes: Long = 1000,
    )

    companion object {
        val tables = java.util.concurrent.ConcurrentHashMap<String, List<Row>>()
        /** An older provider: refuses to be asked how a video is turned. */
        @Volatile var knowsTurn = true
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val cols = projection ?: arrayOf(MediaStore.MediaColumns._ID)
        if (!knowsTurn && MediaStore.MediaColumns.ORIENTATION in cols) throw IllegalArgumentException("Invalid column orientation")
        return MatrixCursor(cols).apply {
            for (r in tables[uri.pathSegments.getOrNull(1) ?: ""].orEmpty()) addRow(cols.map<String, Any?> { c ->
                when (c) {
                    MediaStore.MediaColumns._ID -> r.id
                    MediaStore.MediaColumns.DISPLAY_NAME -> r.name
                    MediaStore.MediaColumns.DURATION -> r.ms
                    MediaStore.MediaColumns.WIDTH -> r.w
                    MediaStore.MediaColumns.HEIGHT -> r.h
                    MediaStore.MediaColumns.DATE_TAKEN -> r.taken
                    MediaStore.MediaColumns.DATE_MODIFIED -> r.modified
                    MediaStore.MediaColumns.BUCKET_DISPLAY_NAME -> r.folder
                    MediaStore.MediaColumns.SIZE -> r.bytes
                    MediaStore.MediaColumns.ORIENTATION -> r.turn
                    else -> null
                }
            })
        }
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

/** The system's permission dialog and folder picker: what they were asked, and [answer] given at once (or later, by [reply]). */
class K90LibrarySystem : ActivityResultRegistryOwner {
    val asked = mutableListOf<List<String>>()
    /** What the dialog does before it answers; null = it stays open. */
    var answer: (() -> Unit)? = null
    var tree: Uri? = null
    var trees = 0
    private var open = 0

    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            if (contract is ActivityResultContracts.RequestMultiplePermissions) {
                asked += (input as Array<*>).map { it as String }
                open = requestCode
                answer?.let { it(); reply() }
            } else if (contract is ActivityResultContracts.OpenDocumentTree) {
                trees++
                dispatchResult<Uri?>(requestCode, tree)
            }
        }
    }

    fun reply() { activityResultRegistry.dispatchResult<Map<String, Boolean>>(open, emptyMap()) }
}

/** The import page: reading the phone's media, permissions, folders, order, picking, and what a card says. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90LibraryPickerTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val system = K90LibrarySystem()
    private var imported: List<Uri>? = null
    private var files = 0
    private var closed = 0

    @Before fun media() {
        Str.init(ctx)
        K90LibraryMedia.tables.clear()
        K90LibraryMedia.knowsTurn = true
        Thumbs.testSource = { _, _ -> null }
        Robolectric.setupContentProvider(K90LibraryMedia::class.java, MediaStore.AUTHORITY)
    }
    @After fun thumbs() { Thumbs.testSource = null }

    private fun grant(vararg p: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*p)
    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)
    private fun video(id: Long): Uri = Uri.parse("content://media/external/video/media/$id")

    private fun show() {
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides system) {
                KlippTheme { VideoPickerScreen({ imported = it }, { files++ }, { closed++ }) }
            }
        }
        rule.waitForIdle()
    }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun tapText(text: String) { rule.onNodeWithText(text).performClick(); rule.waitForIdle() }
    private fun shown(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun waitForTag(tag: String) = rule.waitUntil(5000) { shown(tag) }
    private fun waitForText(text: String) = rule.waitUntil(5000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun waitOnCard(name: String, text: String) = rule.waitUntil(5000) {
        rule.onAllNodes(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("video:$name")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun threeVideos() {
        grant(Manifest.permission.READ_MEDIA_VIDEO)
        K90LibraryMedia.tables["video"] = listOf(
            K90LibraryMedia.Row(1, "b_old.mp4", 1000, "Trip"), K90LibraryMedia.Row(2, "c_mid.mp4", 2000), K90LibraryMedia.Row(3, "a_new.mp4", 3000),
        )
    }

    // ---------------------------------------------------------------- the phone's tables

    @Test fun rowsAreReadAsTheyAreShown() {
        K90LibraryMedia.tables["video"] = listOf(
            K90LibraryMedia.Row(1, "upright.mp4", 1000, turn = 90), K90LibraryMedia.Row(2, "flipped.mp4", 9000, turn = 180),
            // no time of its own: when the file changed (s)
            K90LibraryMedia.Row(3, "copied.mp4", 0, folder = null, modified = 5),
            K90LibraryMedia.Row(4, ".pending-1-x.mp4", 9999), K90LibraryMedia.Row(5, null, 9999),
        )
        val l = VideoLibrary.query(ctx)
        assertEquals("newest first, no leftovers", listOf("flipped.mp4", "copied.mp4", "upright.mp4"), l.map { it.name })
        assertEquals(listOf(1920 to 1080, 1920 to 1080, 1080 to 1920), l.map { it.width to it.height })
        assertEquals(5000L, l[1].time)
        assertEquals("", l[1].folder)
        assertEquals(video(1), l[2].uri)
        // a provider that doesn't know the column: the videos still come, as they are stored
        K90LibraryMedia.knowsTurn = false
        assertEquals(1920 to 1080, VideoLibrary.query(ctx).single { it.name == "upright.mp4" }.let { it.width to it.height })
    }

    @Test fun picturesHaveNoLengthAndOtherTablesNoTurn() {
        K90LibraryMedia.knowsTurn = false
        K90LibraryMedia.tables["images"] = listOf(K90LibraryMedia.Row(77, "p.jpg", 1, ms = 0))
        K90LibraryMedia.tables["audio"] = listOf(K90LibraryMedia.Row(8, "s.m4a", 1, ms = 4000))
        val p = VideoLibrary.query(ctx, VideoLibrary.Kind.IMAGES).single()
        assertEquals(0L, p.durationMs)
        assertEquals(VideoLibrary.Kind.IMAGES, p.kind)
        assertEquals(4000L, VideoLibrary.query(ctx, VideoLibrary.Kind.AUDIO).single().durationMs)
    }

    @Test fun onlyMediaStoresOwnTablesAreCollections() {
        for (u in listOf("file:///external/video/1", "content://other/external/video/1", "content://media/external/downloads/1", "content://media/external"))
            assertNull(u, VideoLibrary.collection(Uri.parse(u)))
        assertEquals(listOf(true, true, true, false, false), listOf(90, 270, -90, 0, 180).map(VideoLibrary::swapsAxes))
    }

    @Test fun someChosenFilesArePartialAccess() {
        assertFalse(VideoLibrary.hasAccess(ctx) || VideoLibrary.isPartial(ctx))
        grant(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertTrue(VideoLibrary.hasAccess(ctx) && VideoLibrary.isPartial(ctx))
        assertFalse("sound can't be chosen so", VideoLibrary.hasAccess(ctx, VideoLibrary.Kind.AUDIO) || VideoLibrary.isPartial(ctx, VideoLibrary.Kind.AUDIO))
        grant(Manifest.permission.READ_MEDIA_VIDEO)
        assertFalse(VideoLibrary.isPartial(ctx))
        assertTrue(VideoLibrary.isPartial(ctx, VideoLibrary.Kind.IMAGES))
    }

    @Test @Config(sdk = [33]) fun android13AsksForTheKindAlone() {
        assertArrayEquals(arrayOf(Manifest.permission.READ_MEDIA_VIDEO), VideoLibrary.permissions())
        assertArrayEquals(arrayOf(Manifest.permission.READ_MEDIA_IMAGES), VideoLibrary.permissions(VideoLibrary.Kind.IMAGES))
        assertArrayEquals(arrayOf(Manifest.permission.READ_MEDIA_AUDIO), VideoLibrary.permissions(VideoLibrary.Kind.AUDIO))
        assertFalse(VideoLibrary.isPartial(ctx))
    }

    // ---------------------------------------------------------------- access

    @Test fun aRefusalWithoutADialogOpensTheAppsSettings() {
        fun settings() = generateSequence { shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity }.toList().filter { it.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS }
        system.answer = {}
        show()
        assertEquals("asked once on opening", listOf(VideoLibrary.permissions().toList()), system.asked)
        assertTrue("that refusal is left at that", settings().isEmpty())
        tapText(s(R.string.videopicker_allow))
        assertEquals("package:${ctx.packageName}", settings().single().dataString)
        // a dialog the user took time to answer was a real one
        system.answer = null
        tapText(s(R.string.videopicker_allow))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        rule.runOnUiThread { system.reply() }
        rule.waitForIdle()
        assertTrue(settings().isEmpty())
        rule.onNodeWithText(s(R.string.videopicker_access)).assertExists()
    }

    @Test fun anAllowedKindIsListedAndTheOthersAskForThemselves() {
        K90LibraryMedia.tables["video"] = listOf(K90LibraryMedia.Row(1, "one.mp4", 1000))
        system.answer = { if (system.asked.size == 1) grant(Manifest.permission.READ_MEDIA_VIDEO) }
        show()
        waitForTag("video:one.mp4")
        tap("videoPicker:kind:1")
        rule.onNodeWithText(s(R.string.videopicker_access_images)).assertExists()
        rule.onNodeWithTag("videoPicker:selectAll").assertDoesNotExist()
        assertEquals(VideoLibrary.permissions(VideoLibrary.Kind.IMAGES).toList(), system.asked.last())
        // RAW video comes from folders of its own: no access asked for
        val had = system.asked.size
        tap("videoPicker:raw")
        rule.onNodeWithTag("raw:addFirst").assertExists()
        assertEquals(had, system.asked.size)
        tap("videoPicker:kind:0")
        waitForTag("video:one.mp4")
    }

    @Test fun withSomeChosenMoreCanBeChosen() {
        grant(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        show()
        waitForText(s(R.string.videopicker_none_chosen))
        rule.onNodeWithText(s(R.string.videopicker_partial)).assertExists()
        assertTrue(system.asked.isEmpty())
        system.answer = { K90LibraryMedia.tables["video"] = listOf(K90LibraryMedia.Row(1, "chosen.mp4", 1000)) }
        tap("videoPicker:choose")
        waitForTag("video:chosen.mp4")
        tap("videoPicker:kind:1")
        waitForText(s(R.string.videopicker_none_chosen_images))
        rule.onNodeWithText(s(R.string.videopicker_partial_images)).assertExists()
        rule.onNodeWithText(s(R.string.videopicker_choose_images)).assertExists()
    }

    @Test fun anEmptyPhoneSaysWhatItHasNoneOf() {
        grant(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_IMAGES)
        show()
        waitForText(s(R.string.videopicker_none))
        tap("videoPicker:kind:1")
        waitForText(s(R.string.videopicker_none_images))
        rule.onNodeWithTag("videoPicker:choose").assertDoesNotExist()
    }

    // ---------------------------------------------------------------- picking

    @Test fun selectAllAddsTheRestInTheOrderTheyWereShot() {
        threeVideos()
        show()
        waitForTag("video:c_mid.mp4")
        tap("video:c_mid.mp4")
        // (its place in the order, on the card)
        rule.onNode(hasText("1") and hasAnyAncestor(hasTestTag("video:c_mid.mp4")), useUnmergedTree = true).assertExists()
        tap("videoPicker:selectAll")
        rule.onNodeWithTag("videoPicker:selectAll").assertDoesNotExist()
        tap("videoPicker:import")
        assertEquals(listOf(video(2), video(1), video(3)), imported)
        // one taken out: the others keep their order
        tap("video:c_mid.mp4")
        tap("videoPicker:import")
        assertEquals(listOf(video(1), video(3)), imported)
        tapText(s(R.string.videopicker_clear))
        rule.onNodeWithTag("videoPicker:import").assertDoesNotExist()
        rule.onNodeWithTag("videoPicker:info").assertDoesNotExist()
    }

    @Test fun anotherOrderIsKeptAndSelectAllFollowsIt() {
        threeVideos()
        show()
        waitForTag("video:c_mid.mp4")
        tap("videoPicker:sort")
        tap("videoPicker:sort:NAME")
        assertEquals(PickSort.NAME, PickSort.load(ctx))
        tap("videoPicker:selectAll")
        tap("videoPicker:import")
        assertEquals(listOf(video(3), video(1), video(2)), imported)
        // a stored order of another version
        ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().putString("pickSort", "BY_MOOD").apply()
        assertEquals(PickSort.NEWEST, PickSort.load(ctx))
    }

    @Test fun aFolderIsShownAloneUntilItIsGone() {
        threeVideos()
        show()
        waitForTag("video:b_old.mp4")
        tapText("Trip")
        assertTrue(shown("video:b_old.mp4") && !shown("video:a_new.mp4"))
        // the tab we are on already changes nothing
        tap("videoPicker:kind:0")
        assertFalse(shown("video:a_new.mp4"))
        tap("videoPicker:selectAll")
        tapText(s(R.string.videopicker_all))
        assertTrue(shown("video:a_new.mp4"))
        tap("videoPicker:import")
        assertEquals("only the folder's", listOf(video(1)), imported)
        tapText("Trip")
        K90LibraryMedia.tables["video"] = listOf(K90LibraryMedia.Row(3, "a_new.mp4", 3000))
        rule.onNodeWithTag("videoPicker:refresh").performTouchInput { swipeDown() }
        waitForTag("video:a_new.mp4")
        assertFalse(shown("video:b_old.mp4"))
    }

    @Test fun picksStayAcrossTheTabs() {
        threeVideos()
        grant(Manifest.permission.READ_MEDIA_IMAGES)
        K90LibraryMedia.tables["images"] = listOf(K90LibraryMedia.Row(9, "photo.jpg", 1000, ms = 0))
        show()
        waitForTag("video:a_new.mp4")
        tap("video:a_new.mp4")
        tap("videoPicker:kind:1")
        waitForTag("video:photo.jpg")
        rule.onAllNodes(hasText("0:00") and hasAnyAncestor(hasTestTag("video:photo.jpg")), useUnmergedTree = true).fetchSemanticsNodes().let { assertTrue("a picture has no length", it.isEmpty()) }
        tap("video:photo.jpg")
        tap("videoPicker:import")
        assertEquals(listOf(video(3), Uri.parse("content://media/external/images/media/9")), imported)
    }

    @Test fun theHeadersButtons() {
        threeVideos()
        show()
        waitForTag("video:a_new.mp4")
        tap("video:a_new.mp4")
        tap("videoPicker:info")
        waitForTag("clipSpecs")
        tap("clipSpecs:close")
        assertFalse(shown("clipSpecs"))
        tap("videoPicker:files")
        rule.onNodeWithContentDescription(s(R.string.videopicker_close)).performClick()
        assertEquals(1 to 1, files to closed)
    }

    /** A file MediaStore knows nothing of (#21): its length and size are read from the file, turned as it is shown. */
    @Test fun aLengthMediaStoreLacksIsReadFromTheFile() {
        grant(Manifest.permission.READ_MEDIA_VIDEO)
        fun row(id: Long, name: String) = K90LibraryMedia.Row(id, name, id * 1000, ms = 0, w = 0, h = 0)
        K90LibraryMedia.tables["video"] = listOf(row(901, "turned.mov"), row(902, "level.mov"), row(903, "broken.mov"))
        fun says(id: Long, turn: String?, ms: String) {
            val of = DataSource.toDataSource(ctx, video(id))
            for ((k, v) in listOf(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION to turn, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH to "1920",
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT to "1080", MediaMetadataRetriever.METADATA_KEY_DURATION to ms)) if (v != null) ShadowMediaMetadataRetriever.addMetadata(of, k, v)
        }
        says(901, "90", "65000")
        says(902, null, "7000")
        show()
        waitForTag("video:turned.mov")
        waitOnCard("turned.mov", "1080×1920")
        waitOnCard("turned.mov", "1:05")
        waitOnCard("level.mov", "1920×1080")
        waitOnCard("level.mov", "0:07")
        waitOnCard("broken.mov", "0:00")
        assertTrue(rule.onAllNodes(hasText("×", substring = true) and hasAnyAncestor(hasTestTag("video:broken.mov")), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
}
