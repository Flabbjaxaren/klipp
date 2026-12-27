package se.gendut.klipp

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.SoundFx
import java.io.File

/** The sound library's sheet: installed packs, removing them, own packs, earlier downloads and choosing a place. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75SoundSheetTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = RuntimeEnvironment.getApplication()
    private val pack = SoundFx.PACKS.first { it.id == "bsb-whoosh" }
    private val toaster = Toaster()
    private val added = ArrayList<Triple<File, String, Double>>()

    @Before fun empty() { SoundFx.dir(ctx).deleteRecursively() }
    @After fun clean() { SoundFx.dir(ctx).deleteRecursively(); SoundFx.progress.clear() }

    private fun sound(folder: String, file: String, name: String, author: String? = null): File {
        val dir = File(SoundFx.dir(ctx), folder).apply { mkdirs() }
        File(dir, "$file.json").writeText(JSONObject().put("name", name).put("user", author ?: "").toString())
        return File(dir, "$file.wav").apply { writeBytes(SoundFx.wavHeader(9_600, 48_000, 1) + ByteArray(9_600)) }
    }

    private fun installed(): Pair<File, File> {
        val files = sound(pack.id, "swish", "Svisch") to sound(pack.id, "blade", "Klinga")
        File(SoundFx.dir(ctx), "${pack.id}/.done").writeText("test")
        return files
    }

    private fun show(inUse: MediaRefs.Inventory = MediaRefs.Inventory.of(emptySet()), editor: EditorState? = null, title: String? = null, footer: (@Composable () -> Unit)? = null) {
        rule.setContent {
            KlippTheme {
                CompositionLocalProvider(LocalToaster provides toaster) {
                    SoundFxSheet(onDismiss = {}, title = title, footer = footer, inUse = { inUse }, editor = editor, onAdd = { f, n, s -> added += Triple(f, n, s) })
                }
            }
        }
        rule.waitForIdle()
    }

    private fun count(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size
    private fun waitFor(what: String, done: () -> Boolean) = rule.waitUntil(what, 20_000) { done() }
    private fun list() = rule.onNodeWithTag("sfx:list")
    private fun tap(tag: String) { list().performScrollToNode(hasTestTag(tag)); rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun tapRemove() {
        val text = ctx.getString(R.string.sfx_remove_pack)
        list().performScrollToNode(hasText(text))
        rule.onNodeWithText(text).performClick()
        rule.waitForIdle()
    }

    /** The node shown now: the list stays composed, but not placed, while a place is chosen. */
    private fun shown(tag: String): SemanticsNodeInteraction {
        val all = rule.onAllNodesWithTag(tag)
        return all[all.fetchSemanticsNodes().indexOfFirst { it.layoutInfo.isPlaced }]
    }

    @Test fun anInstalledPackOpensAddsAndCloses() {
        val (swish, _) = installed()
        show()
        assertEquals("installed: nothing to install", 0, count("sfxDownload:${pack.id}"))
        assertEquals("closed", 0, count("sfxAdd:Svisch"))
        tap("sfxPack:${pack.id}")
        tap("sfxAdd:Svisch")
        assertEquals(listOf(Triple(swish, "Svisch", 0.1)), added)
        assertEquals("no place to choose without a timeline", 0, count("sfxPlace:Svisch"))
        tap("sfxPack:${pack.id}")
        assertEquals(0, count("sfxAdd:Svisch"))
    }

    @Test fun removingAPackKeepsWhatAProjectUses() {
        val (swish, blade) = installed()
        show(MediaRefs.Inventory.of(setOf(Uri.fromFile(swish).toString())))
        tap("sfxPack:${pack.id}")
        tapRemove()
        waitFor("the message") { toaster.message != null }
        assertEquals(ctx.resources.getQuantityString(R.plurals.sfx_kept_in_use, 1, 1), toaster.message)
        assertTrue(swish.exists() && !blade.exists())
        list().performScrollToNode(hasTestTag("sfxDownload:${pack.id}"))
        rule.onNodeWithTag("sfxDownload:${pack.id}").assertIsDisplayed()
    }

    @Test fun aPackStaysWhenNotEveryProjectCouldBeRead() {
        val (swish, blade) = installed()
        show(MediaRefs.Inventory.UNKNOWN)
        tap("sfxPack:${pack.id}")
        tapRemove()
        waitFor("the message") { toaster.message != null }
        assertEquals(Str.t(R.string.sfx_remove_unchecked), toaster.message)
        assertTrue(swish.exists() && blade.exists() && SoundFx.installed(ctx, pack))
    }

    @Test fun anUnusedPackGoesWithoutAWord() {
        val (swish, blade) = installed()
        show()
        tap("sfxPack:${pack.id}")
        tapRemove()
        waitFor("the pack gone") { !SoundFx.installed(ctx, pack) }
        rule.waitForIdle()
        assertFalse(swish.exists() || blade.exists())
        assertNull(toaster.message)
        assertEquals(0, count("sfxAdd:Svisch"))
    }

    @Test fun aPackThatCantBeInstalledSaysWhy() {
        // (no decoder here reads the pack's sounds)
        show()
        tap("sfxDownload:${pack.id}")
        waitFor("the error") { count("sfx:error") > 0 }
        rule.onNodeWithTag("sfx:error").assertTextEquals(Str.t(R.string.sfx_download_failed, "no sounds in the pack"))
        assertFalse(SoundFx.installed(ctx, pack))
        list().performScrollToNode(hasTestTag("sfxDownload:${pack.id}"))
        rule.onNodeWithTag("sfxDownload:${pack.id}").assertIsDisplayed()
    }

    @Test fun aSearchWithoutAMatchSaysSo() {
        sound("own-1", "door", "Dörr")
        show()
        waitFor("the own pack") { count("ownPack:own-1") > 0 }
        rule.onNodeWithTag("own:search").performTextInput("xylofon")
        rule.waitForIdle()
        rule.onNodeWithTag("own:none").assertIsDisplayed()
        assertEquals("the packs make way for the answer", 0, count("ownPack:own-1"))
    }

    @Test fun anOwnPackIsRemovedOnlyAfterAYes() {
        val door = sound("own-1", "door", "Dörr")
        show()
        waitFor("the own pack") { count("ownPack:own-1") > 0 }
        tap("ownPack:own-1")
        tap("own:remove:own-1")
        rule.onNodeWithTag("own:removeConfirm").assertIsDisplayed()
        rule.onNodeWithText(ctx.getString(R.string.app_cancel)).performClick()
        rule.waitForIdle()
        assertEquals(0, count("own:removeConfirm"))
        assertTrue(door.exists())
        tap("own:remove:own-1")
        rule.onNodeWithTag("own:removeConfirm").performClick()
        waitFor("the pack gone") { count("ownPack:own-1") == 0 }
        assertFalse(door.exists())
        assertNull(toaster.message)
    }

    @Test fun anOwnPackAProjectUsesStaysAndSaysSo() {
        val door = sound("own-1", "door", "Dörr")
        show(MediaRefs.Inventory.of(setOf(Uri.fromFile(door).toString())))
        waitFor("the own pack") { count("ownPack:own-1") > 0 }
        tap("ownPack:own-1")
        tap("own:remove:own-1")
        rule.onNodeWithTag("own:removeConfirm").performClick()
        waitFor("the message") { toaster.message != null }
        assertEquals(ctx.resources.getQuantityString(R.plurals.sfx_kept_in_use, 1, 1), toaster.message)
        assertTrue(door.exists())
    }

    @Test fun soundsDownloadedEarlierAreStillThereWithTheirMaker() {
        val rain = sound(SoundFx.FREESOUND, "rain", "Regn", author = "kim")
        show()
        tap("sfxPack:freesound")
        tap("sfxAdd:Regn")
        assertEquals(rain, added.single().first)
        assertEquals(1, rule.onAllNodesWithText(ctx.getString(R.string.sfx_seconds, 0.1) + " · kim", useUnmergedTree = true).fetchSemanticsNodes().size)
        tap("sfxPack:freesound")
        assertEquals(0, count("sfxAdd:Regn"))
    }

    @Test fun aPlaceIsChosenBeforeASoundIsAdded() {
        val (swish, _) = installed()
        show(editor = EditorState(emptyList()))
        tap("sfxPack:${pack.id}")
        tap("sfxPlace:Svisch")
        rule.onNodeWithText(ctx.getString(R.string.placement_suggested) + " · A2").assertIsDisplayed()
        assertEquals("nothing is added yet", 0, added.size)
        shown("sfxAdd:Svisch").performClick()
        rule.waitForIdle()
        assertEquals(swish, added.single().first)
        rule.onNodeWithTag("choosePlacement").performClick()
        rule.waitForIdle()
        assertEquals("back in the list", 0, count("choosePlacement"))
        rule.onNodeWithTag("sfxPlace:Svisch").assertIsDisplayed()
    }

    @Test fun withEveryTrackLockedNoSoundCanBeAdded() {
        installed()
        val editor = EditorState(emptyList())
        editor.trackStates = editor.trackStates.map { it.copy(locked = true) }
        show(editor = editor)
        tap("sfxPack:${pack.id}")
        tap("sfxPlace:Svisch")
        rule.onNodeWithText(ctx.getString(R.string.placement_locked)).assertIsDisplayed()
        shown("sfxAdd:Svisch").assertIsNotEnabled()
        rule.runOnIdle { editor.trackStates = editor.trackStates.mapIndexed { i, t -> t.copy(locked = i != editor.tracks.audioRow(2)) } }
        rule.waitForIdle()
        rule.onNodeWithText(ctx.getString(R.string.placement_suggested) + " · A3").assertIsDisplayed()
    }

    @Test fun simpleModesTitleAndSwitchesAreShown() {
        show(title = "Ljud i filmen", footer = { Text("Under listan") })
        rule.onNodeWithText("Ljud i filmen").assertIsDisplayed()
        rule.onNodeWithText("Under listan").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText(ctx.getString(R.string.sfx_title)).fetchSemanticsNodes().size)
        assertEquals("one tab: no tabs", 0, count("sfxTab:0"))
    }
}
