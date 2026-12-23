package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsProperties
import com.github.takahirom.roborazzi.captureRoboImage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.onAllNodesWithTag
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.BinSnap
import se.gendut.klipp.engine.importBin
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.Snapshot

/** Fake media panel: the same rules as the engine (bins, move, rename, delete with clips). */
class FakeLibrary : MediaLibrary {
    override var media by mutableStateOf(listOf(
        MediaInfo(1, "intervju.mp4", null, 60.0, true, true, 1920, 1080, 25.0, null, null),
        MediaInfo(2, "hamn.mp4", null, 12.0, true, true, 1080, 1920, 30.0, null, null),
        MediaInfo(3, "drönare.mp4", null, 20.0, true, false, 3840, 2160, 30.0, null, null),
    ))
    override var bins by mutableStateOf(listOf<BinSnap>())
    override val busy = false
    var used = mutableMapOf(1L to 2)
    val log = mutableListOf<String>()
    var appended = emptyList<Long>()
    override fun appendToTimeline(items: List<Long>) { appended = items }
    private var next = 100L
    override fun uriOf(item: Long): Uri? = null
    override fun usage(item: Long) = used[item] ?: 0
    override fun newBin(name: String, parent: Long?) { log += "newBin $name $parent"; bins = bins + BinSnap(next++, name, parent) }
    override fun moveToBin(items: List<Long>, bin: Long?) {
        log += "move $items $bin"
        media = media.map { if (it.id in items) it.copy(bin = bin) else it }
        bins = bins.map { if (it.id in items) it.copy(parent = bin) else it }
    }
    override fun rename(item: Long, name: String) { log += "rename $item $name"; media = media.map { if (it.id == item) it.copy(name = name) else it } }
    override fun renameBin(bin: Long, name: String) { log += "renameBin $bin $name"; bins = bins.map { if (it.id == bin) it.copy(name = name) else it } }
    override fun delete(items: List<Long>, bins: List<Long>) {
        log += "delete $items $bins"
        val gone = items + bins.flatMap { mediaInBin(it) }
        media = media.filter { it.id !in gone }
        this.bins = this.bins.filter { it.id !in bins }
    }
    override var relinkDoubts by mutableStateOf(listOf<se.gendut.klipp.engine.RelinkDoubt>())
    override fun relinkAnyway(item: Long, uri: Uri) { log += "relinkAnyway $item $uri"; relinkDoubts = relinkDoubts.filter { it.item != item } }
    override fun dropRelinkDoubt(item: Long) { log += "drop $item"; relinkDoubts = relinkDoubts.filter { it.item != item } }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class MediaLibraryTest {
    @get:Rule
    val rule = createComposeRule()
    private val dir = "build/shots"

    private fun show(lib: FakeLibrary, opened: MutableList<Long> = mutableListOf()) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { MediaSheet(true, lib, {}, { opened += it.id }, {}) } } }
        rule.waitForIdle()
    }

    private fun idle() = rule.waitForIdle()

    private fun name(text: String) {
        rule.onNodeWithTag("nameField").performTextReplacement(text)
        idle()
        rule.onNodeWithTag("nameOk").performClick()
        idle()
    }

    @Test fun missingFilesAreOfferedAFolderSearch() {
        val lib = FakeLibrary()
        // nothing missing: no row
        show(lib)
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("media:missing"), useUnmergedTree = true).fetchSemanticsNodes().size)
        // two files the project can't open: the row says so and offers the folder search
        lib.media = lib.media.map { if (it.id != 1L) it.copy(offline = true) else it }
        idle()
        rule.onRoot().captureRoboImage("$dir/71_media_saknas.png")
        // (the sheet is clickable: its children's semantics are merged into it – they are looked up unmerged)
        rule.onNodeWithTag("media:missing", useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(androidx.compose.ui.test.hasText("2 filer saknas"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("media:relink", useUnmergedTree = true).assertIsDisplayed()
        // and each missing file's card says so
        assertEquals(2, rule.onAllNodes(androidx.compose.ui.test.hasText("Saknas"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun filterCountsAndImportFollowTheOpenFolder() {
        val lib = FakeLibrary()
        lib.newBin("Music", null)
        lib.media = lib.media + lib.media.first().copy(id = 4, name = "song", hasVideo = false, kind = "audio", bin = 100L)
        var destination: Long? = null
        rule.setContent { KlippTheme { MediaSheet(true, lib, { destination = it }, {}, {}) } }
        idle()
        rule.onNodeWithTag("bin:Music").performClick()
        idle()
        rule.onNode(androidx.compose.ui.test.hasText("Video 0"), useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("mediaImport").performClick()
        assertEquals(100L, destination)
    }

    @Test fun aVanishedImportFolderFallsBackToTheRoot() {
        val bins = listOf(BinSnap(3, "a", null))
        assertEquals(3L, importBin(3L, bins))
        assertEquals(null, importBin(4L, bins))
        assertEquals(null, importBin(null, bins))
    }

    @Test fun arrivalsLeaveTheRenameTargetAlone() {
        val lib = FakeLibrary()
        val fresh = mutableStateOf(listOf(1L))
        rule.setContent { KlippTheme { MediaSheet(true, lib, {}, {}, {}, fresh = fresh.value) } }
        idle()
        rule.onNodeWithTag("mediaRename").performClick()
        idle()
        fresh.value = listOf(1L, 2L)
        idle()
        name("First")
        assertEquals("rename 1 First", lib.log.last())
        rule.onNodeWithTag("mediaAdd", useUnmergedTree = true).performClick()
        idle()
        assertEquals(listOf(2L), lib.appended)
    }

    @Test fun arrivalsInAFolderDoNotJoinAnOpenDeleteConfirmation() {
        val lib = FakeLibrary()
        lib.newBin("Sound", null)
        lib.moveToBin(listOf(1L, 2L), 100L)
        val fresh = mutableStateOf(listOf(1L))
        rule.setContent { KlippTheme { MediaSheet(true, lib, {}, {}, {}, fresh = fresh.value) } }
        idle()
        rule.onNodeWithTag("binUp", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("media:intervju.mp4", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("mediaDelete").performClick()
        idle()
        fresh.value = listOf(1L, 2L)
        idle()
        rule.onNodeWithTag("deleteOk").performClick()
        idle()
        assertEquals("delete [1] []", lib.log.last())
        assertEquals(100L, lib.media.first { it.id == 2L }.bin)
        rule.onNodeWithTag("mediaAdd", useUnmergedTree = true).performClick()
        idle()
        assertEquals(listOf(2L), lib.appended)
    }

    @Test fun arrivalsDoNotJoinAnOpenMoveMenu() {
        val lib = FakeLibrary()
        lib.newBin("Sound", null)
        val fresh = mutableStateOf(listOf(1L))
        rule.setContent { KlippTheme { MediaSheet(true, lib, {}, {}, {}, fresh = fresh.value) } }
        idle()
        rule.onNodeWithTag("mediaMove").performClick()
        idle()
        fresh.value = listOf(1L, 2L)
        idle()
        rule.onNodeWithTag("moveTo:100").performClick()
        idle()
        assertEquals("move [1] 100", lib.log.last())
    }

    /** Several imported files come in selected, with one button that adds them; one taken out stays out when more arrive. */
    @Test fun whatAnImportBroughtInIsSelectedAndAdded() {
        val lib = FakeLibrary()
        val fresh = androidx.compose.runtime.mutableStateOf(emptyList<Long>())
        val open = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { MediaSheet(open.value, lib, {}, {}, { open.value = false }, fresh = fresh.value) } } }
        idle()
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("mediaAdd"), useUnmergedTree = true).fetchSemanticsNodes().size)
        fresh.value = listOf(1L, 2L)
        idle()
        rule.onNode(androidx.compose.ui.test.hasText("Lägg till 2 markerade klipp på tidslinjen"), useUnmergedTree = true).assertIsDisplayed()
        rule.onRoot().captureRoboImage("$dir/import_markerade.png")
        rule.onNodeWithTag("media:${lib.media.first { it.id == 1L }.name}", useUnmergedTree = true).performClick()
        idle()
        fresh.value = listOf(1L, 2L, 3L)
        idle()
        rule.onNodeWithTag("mediaAdd", useUnmergedTree = true).performClick()
        idle()
        assertEquals(listOf(2L, 3L), lib.appended)
        assertEquals(false, open.value)
    }

    /** A missing file the folder had only other files of the same name for: asked, never linked by itself. */
    @Test fun aSameNamedOtherFileIsAskedAbout() {
        val lib = FakeLibrary()
        lib.media = lib.media.map { if (it.id != 1L) it.copy(offline = true) else it }
        val a = se.gendut.klipp.engine.FolderIndex.Found("a", "Dag 1/hamn.mp4", 80_000_000)
        val b = se.gendut.klipp.engine.FolderIndex.Found("b", "Dag 2/hamn.mp4", 120_000_000)
        val c = se.gendut.klipp.engine.FolderIndex.Found("c", "drönare.mp4", null)
        lib.relinkDoubts = listOf(
            se.gendut.klipp.engine.RelinkDoubt(2, "hamn.mp4", 100_000_000, 12.0, listOf(a to Uri.parse("content://t/a"), b to Uri.parse("content://t/b"))),
            se.gendut.klipp.engine.RelinkDoubt(3, "drönare.mp4", null, 20.0, listOf(c to Uri.parse("content://t/c"))),
        )
        show(lib)
        rule.onNodeWithTag("relinkDoubt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(androidx.compose.ui.test.hasText("Mappen har 2 filer som heter ”hamn.mp4”", substring = true), useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(androidx.compose.ui.test.hasText("I projektet: 12,0 s · 100 MB"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNode(androidx.compose.ui.test.hasText("Länka Dag 2/hamn.mp4 · 120 MB"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("relinkDoubt", useUnmergedTree = true).captureRoboImage("$dir/73_media_inte_samma_fil.png")
        // the second of the same name chosen: linked as it is
        rule.onNodeWithTag("relinkDoubt:1", useUnmergedTree = true).performClick(); idle()
        assertEquals("relinkAnyway 2 content://t/b", lib.log.last())
        // then the next file: one of its name – left missing
        rule.onNode(androidx.compose.ui.test.hasText("”drönare.mp4” i mappen är en annan fil", substring = true), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("relinkDoubt:leave", useUnmergedTree = true).performClick(); idle()
        assertEquals("drop 3", lib.log.last())
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasTestTag("relinkDoubt"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun foldersMoveRenameAndOpen() {
        val lib = FakeLibrary()
        val opened = mutableListOf<Long>()
        show(lib, opened)
        // new bin
        rule.onNodeWithTag("newBin").performClick(); idle()
        name("B-roll")
        assertEquals("B-roll", lib.bins.single().name)
        // long-press two clips → select → move to the bin
        rule.onNodeWithTag("media:hamn.mp4").performTouchInput { longClick() }
        rule.onNodeWithTag("media:drönare.mp4").performClick()
        idle()
        rule.onRoot().captureRoboImage("$dir/70_media_markerat.png")
        rule.onNodeWithTag("mediaMove").performClick(); idle()
        rule.onNodeWithTag("moveTo:${lib.bins.single().id}").performClick(); idle()
        assertEquals(setOf(2L, 3L), lib.media.filter { it.bin == lib.bins.single().id }.map { it.id }.toSet())
        // in the bin: the clips show, a tap opens in the source monitor
        rule.onNodeWithTag("bin:B-roll").performClick(); idle()
        rule.onNodeWithTag("media:hamn.mp4").assertIsDisplayed()
        rule.onRoot().captureRoboImage("$dir/71_media_mapp.png")
        rule.onNodeWithTag("media:hamn.mp4").performClick(); idle()
        assertEquals(listOf(2L), opened)
        // rename a clip
        rule.onNodeWithTag("media:drönare.mp4").performTouchInput { longClick() }; idle()
        rule.onNodeWithTag("mediaRename").performClick(); idle()
        name("Drönare hamnen")
        assertTrue(lib.media.any { it.id == 3L && it.name == "Drönare hamnen" })
        // go up and rename the bin
        rule.onNodeWithTag("binUp").performClick(); idle()
        rule.onNodeWithTag("bin:B-roll").performTouchInput { longClick() }; idle()
        rule.onNodeWithTag("mediaRename").performClick(); idle()
        name("Miljöer")
        assertEquals("Miljöer", lib.bins.single().name)
    }

    @Test fun deleteAsksAndMentionsTimelineUse() {
        val lib = FakeLibrary()
        show(lib)
        rule.onNodeWithTag("media:intervju.mp4").performTouchInput { longClick() }; rule.waitForIdle()
        rule.onNodeWithTag("mediaDelete").performClick(); rule.waitForIdle()
        val text = rule.onNodeWithTag("deleteText").fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        assertTrue(text, text.contains("används 2 gånger i tidslinjen"))
        assertTrue(text, text.contains("Filerna på telefonen ligger kvar"))
        rule.onRoot().captureRoboImage("$dir/72_media_ta_bort.png")
        rule.onNodeWithTag("deleteOk").performClick(); rule.waitForIdle()
        assertEquals("delete [1] []", lib.log.last())
        assertTrue(lib.media.none { it.id == 1L })
        // a bin is deleted with its contents
        lib.newBin("Gammalt", null)
        lib.moveToBin(listOf(2L), lib.bins.single().id)
        rule.waitForIdle()
        rule.onNodeWithTag("bin:Gammalt").performTouchInput { longClick() }; rule.waitForIdle()
        rule.onNodeWithTag("mediaDelete").performClick(); rule.waitForIdle()
        val t2 = rule.onNodeWithTag("deleteText").fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        assertTrue(t2, t2.startsWith("1 klipp och 1 mapp"))
        rule.onNodeWithTag("deleteOk").performClick(); rule.waitForIdle()
        assertTrue(lib.media.none { it.id == 2L } && lib.bins.isEmpty())
    }

    /** Text-based editing from the media panel: the files with sound, one opens in the source's text view. */
    @Test fun theTextTabOpensAFileForTextBasedEditing() {
        val lib = FakeLibrary()
        val opened = mutableListOf<Long>()
        val asText = mutableListOf<Long>()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { MediaSheet(true, lib, {}, { opened += it.id }, {}, onOpenText = { asText += it.id }) } } }
        idle()
        rule.onNodeWithTag("mediaTab:1").performClick()
        idle()
        rule.onNodeWithTag("mediaText:1").assertExists()
        rule.onNodeWithTag("mediaText:2").assertExists()
        // the drone shot has no sound: nothing to read
        assertEquals(0, rule.onAllNodesWithTag("mediaText:3").fetchSemanticsNodes().size)
        rule.onNodeWithTag("mediaText:2").performClick()
        idle()
        assertEquals(listOf(2L), asText)
        assertEquals(emptyList<Long>(), opened)
    }

    @Test fun snapshotParsesBins() {
        val s = Snapshot.parse(JSONObject("""{"media":[{"id":1,"name":"a","bin":10},{"id":2,"name":"b","bin":null}],"bins":[{"id":10,"name":"B-roll","parent":null},{"id":11,"name":"Inne","parent":10}]}"""))
        assertEquals(10L, s.media[0].bin)
        assertEquals(null, s.media[1].bin)
        assertEquals(listOf(BinSnap(10, "B-roll", null), BinSnap(11, "Inne", 10)), s.bins)
    }
}
