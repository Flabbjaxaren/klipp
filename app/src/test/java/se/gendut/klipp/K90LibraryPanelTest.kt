package se.gendut.klipp

import android.Manifest
import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.BinSnap
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.ProRes

/** [FakeLibrary] with conversions, files the phone's media tables lost, and a folder search. */
class K90Library(val fake: FakeLibrary = FakeLibrary()) : MediaLibrary by fake {
    val conversions = mutableStateMapOf<Long, ProRes.Status>()
    var apv by mutableStateOf(emptySet<Long>())
    var kinds by mutableStateOf(emptySet<VideoLibrary.Kind>())
    override val missingLibraryKinds get() = kinds
    override fun proRes(item: Long) = conversions[item]
    override fun isApv(item: Long) = item in apv
    override fun reopenFromLibrary() { fake.log += "reopen" }
    override fun relinkFromFolder(tree: Uri) { fake.log += "search $tree" }
}

/** The media panel: list and cards, filters, folders, names, missing files, and what an import brings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90LibraryPanelTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val system = K90LibrarySystem()
    private val lib = K90Library()
    private val opened = mutableListOf<Long>()
    private var open by mutableStateOf(true)
    private var fresh by mutableStateOf(emptyList<Long>())

    @Before fun strings() { Str.init(ctx); Thumbs.testSource = { _, _ -> null } }
    @After fun thumbs() { Thumbs.testSource = null }

    private fun show(of: MediaLibrary = lib, text: ((MediaInfo) -> Unit)? = null) {
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides system) {
                KlippTheme { MediaSheet(open, of, {}, { opened += it.id }, { open = false }, onOpenText = text, fresh = fresh) }
            }
        }
        rule.waitForIdle()
    }

    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)
    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)
    private fun tap(tag: String) { node(tag).performClick(); rule.waitForIdle() }
    private fun hold(tag: String) { node(tag).performTouchInput { longClick() }; rule.waitForIdle() }
    private fun tapText(text: String) { rule.onNode(hasText(text), useUnmergedTree = true).performClick(); rule.waitForIdle() }
    private fun says(text: String) = rule.onNode(hasText(text), useUnmergedTree = true).assertExists()
    private fun has(tag: String) = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun name(text: String) { node("nameField").performTextReplacement(text); tap("nameOk") }
    /** The texts of a row or card, in the order they stand. */
    private fun texts(tag: String): List<String> = rule.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()
        .flatMap { n -> n.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text } }

    private val clip = MediaInfo(1, "clip.mov", null, 60.0, true, true, 1920, 1080, 29.97, null, null, codec = "hevc (Main 10)", container = "mov",
        fileSize = 12_400_000, audioCodec = "aac", sampleRate = 48000, channels = 2)
    private val photo = MediaInfo(2, "photo.jpg", null, 5.0, true, false, 4000, 3000, 25.0, null, null, kind = "still")
    private val song = MediaInfo(3, "song.m4a", null, 180.0, false, true, 0, 0, 0.0, null, null, audioCodec = "alac", sampleRate = 44100, channels = 1, container = "m4a")
    private val odd = MediaInfo(4, "odd.mp4", null, 2.0, true, false, 0, 0, 10_000.0, null, null, offline = true)

    // ---------------------------------------------------------------- the list

    @Test fun theListTellsWhatEachFileIs() {
        lib.fake.media = listOf(clip, photo, song, odd)
        lib.fake.newBin("Resa", null)
        lib.fake.media += clip.copy(id = 5, name = "inside.mov", bin = 100L)
        lib.fake.bins += BinSnap(101, "Dag 1", 100L)
        show()
        tap("mediaView")
        assertTrue("kept for the next visit", AppPrefs.mediaListView(ctx))
        val none = "–"
        assertEquals(listOf("clip.mov", s(R.string.medialibrary_kind_video), "1:00", "1920×1080", "%.2f".format(29.97), "hevc",
            "%.1f kHz · 2 ch".format(48.0), "MOV", "%.1f MB".format(12.4), "2 klipp"), texts("mediaRow:clip.mov"))
        assertEquals(listOf("photo.jpg", s(R.string.medialibrary_kind_picture), none, "4000×3000", none, none, none, none, none, none), texts("mediaRow:photo.jpg"))
        assertEquals(listOf("song.m4a", s(R.string.medialibrary_kind_audio), "3:00", none, none, "alac", "%.1f kHz · 1 ch".format(44.1), "M4A", none, none), texts("mediaRow:song.m4a"))
        // no size, and a rate no camera has: not shown as facts
        assertEquals(listOf("odd.mp4", s(R.string.medialibrary_kind_video), "0:02", none, none, none, none, none, none, none), texts("mediaRow:odd.mp4"))
        assertEquals("a folder and a file in it", listOf("Resa", "2 objekt"), texts("binRow:Resa"))
        tap("mediaView")
        assertFalse(AppPrefs.mediaListView(ctx))
        assertTrue(has("mediaGrid"))
    }

    @Test fun aColumnsNameSortsAndTurnsTheOrder() {
        AppPrefs.setMediaListView(ctx, true)
        lib.fake.media = listOf(clip, photo, song)
        show()
        fun order() = listOf("clip.mov", "photo.jpg", "song.m4a").sortedBy { node("mediaRow:$it").getUnclippedBoundsInRoot().top.value }
        assertEquals(listOf("clip.mov", "photo.jpg", "song.m4a"), order())
        tap("mediaCol:LENGTH")
        assertEquals(listOf("photo.jpg", "clip.mov", "song.m4a"), order())
        assertEquals(listOf(s(R.string.medialibrary_col_length), " ↑"), texts("mediaCol:LENGTH"))
        tap("mediaCol:LENGTH")
        assertEquals(listOf("song.m4a", "clip.mov", "photo.jpg"), order())
        assertEquals(listOf(s(R.string.medialibrary_col_length), " ↓"), texts("mediaCol:LENGTH"))
        assertEquals(listOf(s(R.string.medialibrary_col_name)), texts("mediaCol:NAME"))
    }

    @Test fun rowsOpenAndAreSelected() {
        AppPrefs.setMediaListView(ctx, true)
        lib.fake.media = listOf(clip, photo)
        lib.fake.newBin("Resa", null)
        show()
        tap("mediaRow:clip.mov")
        assertEquals(listOf(1L), opened)
        hold("mediaRow:clip.mov")
        tap("mediaRow:photo.jpg")
        node("mediaRow:photo.jpg").assertIsSelected()
        tap("mediaRow:clip.mov")
        assertEquals("while selecting nothing opens", listOf(1L), opened)
        tap("binRow:Resa")
        node("binRow:Resa").assertIsSelected()
        assertFalse("a folder isn't added to the timeline", has("mediaAdd"))
        tap("binRow:Resa")
        tap("mediaAdd")
        assertEquals(listOf(2L), lib.fake.appended)
        assertFalse(open)
        open = true
        rule.waitForIdle()
        hold("binRow:Resa")
        tap("binRow:Resa")
        tap("binRow:Resa")
        says(s(R.string.medialibrary_folder_empty))
    }

    @Test fun everyColumnOrdersByItsOwnValue() {
        val all = listOf(clip, photo, song, odd.copy(fps = 50.0))
        fun ids(c: MediaColumn, up: Boolean = true) = sortMedia(all, MediaSort(c, up)) { 0 }.map { it.id }
        // (equal ones by name: clip, odd, photo, song)
        assertEquals(listOf(1L, 4L, 2L, 3L), ids(MediaColumn.KIND))
        assertEquals(listOf(4L, 3L, 1L, 2L), ids(MediaColumn.SIZE))
        assertEquals("a picture and a sound have no rate", listOf(2L, 3L, 1L, 4L), ids(MediaColumn.FPS))
        assertEquals("a rate that isn't known", listOf(1L, 4L, 2L, 3L), sortMedia(all, MediaSort(MediaColumn.FPS, true), { null }) { 0 }.map { it.id })
        assertEquals("the sound's when there is no picture", listOf(4L, 2L, 3L, 1L), ids(MediaColumn.CODEC))
        assertEquals(listOf(1L, 3L, 2L, 4L), ids(MediaColumn.AUDIO, up = false))
        assertEquals(listOf(4L, 2L, 3L, 1L), ids(MediaColumn.FORMAT))
        assertEquals(listOf("–", "–"), listOf(0L, -5L).map(::fileSizeText))
    }

    // ---------------------------------------------------------------- cards

    @Test fun aCardFollowsItsFilesConversion() {
        lib.fake.media = listOf(clip.copy(markIn = 1.0, words = 12), song, photo)
        show()
        val badge = "prores:clip.mov"
        assertFalse(has(badge))
        assertTrue("the picture's kind instead of a length", s(R.string.medialibrary_kind_picture) in texts("media:photo.jpg"))
        rule.onNode(hasContentDescription(s(R.string.medialibrary_has_text)) and hasAnyAncestor(hasTestTag("media:clip.mov")), useUnmergedTree = true).assertExists()
        fun becomes(status: ProRes.Status, proRes: String, apv: String) {
            lib.conversions[1L] = status
            lib.apv = emptySet(); rule.waitForIdle()
            node(badge).assertTextEquals(proRes)
            lib.apv = setOf(1L); rule.waitForIdle()
            node(badge).assertTextEquals(apv)
        }
        becomes(ProRes.Status.Queued, s(R.string.medialibrary_prores_queued), s(R.string.medialibrary_apv_queued))
        becomes(ProRes.Status.Working(40), s(R.string.medialibrary_prores_converting, 40), s(R.string.medialibrary_apv_converting, 40))
        becomes(ProRes.Status.Failed("no room"), s(R.string.medialibrary_prores_failed), s(R.string.medialibrary_apv_failed))
        lib.fake.media = lib.fake.media.map { it.copy(markIn = null, markOut = if (it.id == 1L) 3.0 else null) }
        rule.waitForIdle()
        node(badge).assertExists()
        lib.conversions[1L] = ProRes.Status.Ready
        rule.waitForIdle()
        assertFalse("ready: an ordinary file", has(badge))
    }

    @Test fun aFilterShowsOneKindAndAnImportEndsIt() {
        lib.fake.media = listOf(clip, photo)
        show()
        tap("mediaFilter:IMAGES")
        assertTrue(has("media:photo.jpg") && !has("media:clip.mov"))
        tap("mediaFilter:AUDIO")
        says(s(R.string.medialibrary_filter_none))
        // told of the new file a moment before the panel has it, in a folder of its own
        lib.fake.newBin("Ljud 1", null)
        fresh = listOf(3L)
        rule.waitForIdle()
        assertFalse(has("mediaAdd"))
        lib.fake.media += song.copy(bin = 100L)
        rule.waitForIdle()
        node("media:song.m4a").assertIsSelected()
        assertFalse("its folder is open", has("media:clip.mov"))
        tap("mediaAdd")
        assertEquals(listOf(3L), lib.fake.appended)
    }

    @Test fun anEmptyPanelSaysWhy() {
        lib.fake.media = emptyList()
        show()
        says(s(R.string.medialibrary_empty))
        assertFalse(has("mediaFilter:ALL"))
        // everything lies in a folder that is no longer listed: not "import something"
        lib.fake.media = listOf(clip.copy(bin = 55L))
        rule.waitForIdle()
        says(s(R.string.medialibrary_nothing_here))
    }

    // ---------------------------------------------------------------- folders and names

    @Test fun foldersInFolders() {
        lib.fake.newBin("Resa", null)
        show()
        tap("bin:Resa")
        tap("newBin")
        name("  Dag 1  ")
        assertEquals("newBin Dag 1 100", lib.fake.log.last())
        tap("bin:Dag 1")
        // up the path by its names
        tapText("Resa")
        assertTrue(has("bin:Dag 1"))
        hold("bin:Dag 1")
        tap("mediaMove")
        assertFalse("not into itself", has("moveTo:101"))
        tap("moveTo:root")
        assertEquals("move [101] null", lib.fake.log.last())
        assertFalse("nothing is selected any more", has("mediaMove"))
        // a folder deleted while it is open: back at the top
        lib.fake.bins = lib.fake.bins.filter { it.id != 100L }
        rule.waitForIdle()
        assertTrue(has("bin:Dag 1") && has("media:hamn.mp4") && !has("binUp"))
    }

    @Test fun theMoveMenuNamesWholePaths() {
        lib.fake.bins = listOf(BinSnap(100, "Resa", null), BinSnap(101, "Dag 1", 100))
        show()
        hold("media:hamn.mp4")
        tap("mediaMove")
        assertEquals(listOf("Resa / Dag 1"), texts("moveTo:101"))
        tap("moveTo:101")
        assertEquals("move [2] 101", lib.fake.log.last())
    }

    @Test fun aBlankOrCancelledNameChangesNothing() {
        show()
        hold("media:hamn.mp4")
        tap("mediaRename")
        name("   ")
        assertFalse(has("nameField"))
        tap("mediaRename")
        node("nameField").performTextReplacement("Hamnen")
        tapText(s(R.string.medialibrary_cancel))
        assertFalse(has("nameField"))
        assertTrue(lib.fake.log.toString(), lib.fake.log.isEmpty())
        node("media:hamn.mp4").assertIsSelected()
        // two selected have no name in common
        tap("media:intervju.mp4")
        assertFalse(has("mediaRename"))
    }

    @Test fun severalUsedFilesAreDeletedTogetherOrNotAtAll() {
        lib.fake.used = mutableMapOf(1L to 2, 2L to 1)
        show()
        hold("media:hamn.mp4")
        tap("media:intervju.mp4")
        tap("mediaDelete")
        val said = node("deleteText").fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }
        assertTrue(said, "De används 3 gånger" in said)
        tapText(s(R.string.medialibrary_cancel))
        assertTrue(lib.fake.log.isEmpty())
        // the sheet closed: nothing stays selected for the next time
        open = false
        rule.waitForIdle()
        open = true
        rule.waitForIdle()
        assertFalse(has("mediaDelete"))
        assertFalse(SemanticsProperties.Selected in node("media:hamn.mp4").fetchSemanticsNode().config)
    }

    // ---------------------------------------------------------------- text and missing files

    @Test fun theTextTabWithoutAnythingToRead() {
        // a sound effect, a file that is gone and a silent one
        lib.fake.media = listOf(song.copy(duration = 1.0), clip.copy(offline = true), photo)
        val read = mutableListOf<Long>()
        show(text = { read += it.id })
        tap("mediaTab:1")
        says(s(R.string.medialibrary_text_none))
        lib.fake.media = listOf(song)
        rule.waitForIdle()
        tap("mediaText:3")
        assertEquals(listOf(3L), read)
        tap("mediaTab:0")
        assertTrue(has("media:song.m4a"))
    }

    @Test fun accessIsAskedForTheKindsThatLackIt() {
        lib.fake.media = lib.fake.media.map { it.copy(offline = true) }
        lib.kinds = setOf(VideoLibrary.Kind.VIDEO, VideoLibrary.Kind.AUDIO)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
        show()
        assertTrue("what can be read is opened at once", lib.fake.log.isNotEmpty() && lib.fake.log.all { it == "reopen" })
        lib.fake.log.clear()
        // only some videos allowed: that opens them, and more can still be asked for
        system.answer = { shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) }
        tap("media:allowVideos")
        assertEquals(listOf(VideoLibrary.permissions().toList()), system.asked)
        assertEquals(listOf("reopen"), lib.fake.log)
        assertTrue(has("media:allowVideos"))
        system.answer = { shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO) }
        tap("media:allowVideos")
        assertFalse(has("media:allowVideos"))
        assertTrue("the folder search is still there", has("media:relink"))
    }

    @Test fun theChosenFolderIsSearched() {
        lib.fake.media = lib.fake.media.map { it.copy(offline = true) }
        show()
        tap("media:relink")
        assertEquals(1, system.trees)
        assertTrue("backed out of the picker", lib.fake.log.isEmpty())
        system.tree = Uri.parse("content://docs/tree/films")
        tap("media:relink")
        assertEquals(listOf("search content://docs/tree/films"), lib.fake.log)
    }

    /** A library that offers no more than it must (no relinking, no conversions): the panel is whole all the same. */
    @Test fun aPlainLibraryIsEnough() {
        val plain = object : MediaLibrary {
            override val media = listOf(clip.copy(bin = 7L), song.copy(bin = 8L), photo.copy(offline = true))
            override val bins = listOf(BinSnap(7, "A", null), BinSnap(8, "B", 7L))
            override val busy = true
            override fun uriOf(item: Long): Uri? = null
            override fun usage(item: Long) = 0
            override fun newBin(name: String, parent: Long?) {}
            override fun moveToBin(items: List<Long>, bin: Long?) {}
            override fun rename(item: Long, name: String) {}
            override fun renameBin(bin: Long, name: String) {}
            override fun delete(items: List<Long>, bins: List<Long>) {}
        }
        assertEquals("subfolders too", listOf(1L, 3L), plain.mediaInBin(7))
        system.tree = Uri.parse("content://docs/tree/films")
        show(plain)
        says(s(R.string.medialibrary_importing))
        tap("media:relink")
        assertEquals(1, system.trees)
        assertTrue("the file is still missing", has("media:missing"))
        assertFalse(has("prores:photo.jpg"))
        hold("media:photo.jpg")
        tap("mediaAdd")
        assertFalse(open)
    }
}

/** The panel's library over the real controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90LibraryControllerTest {
    @get:Rule val film = ProjectCoverageFixture()

    @Test fun thePanelsActionsReachTheProject() {
        film.openFilm()
        val lib = controllerLibrary(film.controller)
        assertEquals(listOf("beach.mp4", "forest.mp4"), lib.media.map { it.name })
        assertEquals("picture and sound", 2, lib.usage(1))
        film.run { lib.newBin("Dag 1", null) }
        val bin = lib.bins.single().id
        film.run { lib.moveToBin(listOf(1), bin); lib.renameBin(bin, "Dag 2"); lib.rename(1, "Stranden") }
        assertEquals("Dag 2", lib.bins.single().name)
        assertEquals("Stranden" to bin, lib.media.first { it.id == 1L }.let { it.name to it.bin })
        assertEquals(listOf(1L), lib.mediaInBin(bin))
        film.run { lib.appendToTimeline(listOf(2)) }
        assertEquals(4, lib.usage(2))
        film.run { lib.delete(emptyList(), listOf(bin)) }
        assertEquals(listOf(2L), lib.media.map { it.id })
        assertTrue(lib.bins.isEmpty())
        assertEquals("its clips went with it", 0, lib.usage(1))
        assertFalse(lib.busy)
    }

    @Test fun withNothingMissingNothingIsLinked() {
        film.openFilm()
        val lib = controllerLibrary(film.controller)
        val before = film.seq
        val steps = film.steps
        film.run {
            lib.relinkFromFolder(Uri.parse("content://docs/tree/films"))
            lib.relinkAnyway(1, Uri.parse("content://docs/document/other"))
            lib.dropRelinkDoubt(1)
            lib.reopenFromLibrary()
        }
        assertEquals(before, film.seq)
        assertEquals(steps, film.steps)
        assertTrue(film.messages.toString(), film.messages.isEmpty())
        assertTrue(lib.relinkDoubts.isEmpty() && lib.missingLibraryKinds.isEmpty())
        assertNull("a file without an address", lib.uriOf(99))
        assertNull(lib.proRes(99))
        assertFalse(lib.isApv(99))
    }
}
