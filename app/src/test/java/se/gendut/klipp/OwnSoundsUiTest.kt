package se.gendut.klipp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import android.net.Uri
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextClearance
import se.gendut.klipp.engine.MediaRefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.OwnSounds
import se.gendut.klipp.engine.SoundFx
import java.io.File

/** F0443: own sounds imported earlier are in the sound sheet – found, played and added from there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class OwnSoundsUiTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = RuntimeEnvironment.getApplication()

    private fun count(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size
    private fun waitFor(tag: String) = rule.waitUntil(5_000) { count(tag) > 0 }
    private fun scrollTo(tag: String) { rule.onNodeWithTag("sfx:list").performScrollToNode(hasTestTag(tag)) }

    private fun sound(dir: File, file: String, name: String) {
        File(dir, "$file.wav").writeBytes(SoundFx.wavHeader(9_600, 48_000, 1) + ByteArray(9_600))
        File(dir, "$file.json").writeText(JSONObject().put("name", name).toString())
    }

    @Test fun importIsOfferedWhenThereAreNone() {
        SoundFx.dir(ctx).deleteRecursively()
        rule.setContent { KlippTheme { SoundFxSheet(onDismiss = {}, onAdd = { _, _, _ -> }) } }
        rule.waitForIdle()
        rule.onNodeWithTag("own:import").assertIsDisplayed()
        assertEquals("nothing to search yet", 0, count("own:search"))
    }

    @Test fun anOwnSoundIsFoundAndAdded() {
        val dir = File(SoundFx.dir(ctx).apply { deleteRecursively() }, "own-1").apply { mkdirs() }
        sound(dir, "door", "Dörr"); sound(dir, "bell", "Klocka")
        File(dir, ".pack.json").writeText(JSONObject().put("name", "Huset").put("created", 1).toString())
        var added: Triple<File, String, Double>? = null
        rule.setContent { KlippTheme { SoundFxSheet(onDismiss = {}, onAdd = { f, n, s -> added = Triple(f, n, s) }) } }
        waitFor("ownPack:own-1")
        rule.onNodeWithTag("ownPack:own-1").performClick()
        rule.waitForIdle()
        scrollTo("sfxAdd:Klocka")
        scrollTo("own:search")
        rule.onNodeWithTag("own:search").performTextInput("dörr")
        rule.waitForIdle()
        scrollTo("sfxAdd:Dörr")
        assertEquals("only what matches", 0, count("sfxAdd:Klocka"))
        assertEquals(1, count("sfxPlay:Dörr"))
        rule.onNodeWithTag("sfxAdd:Dörr").performClick()
        rule.runOnIdle {
            assertEquals(File(dir, "door.wav"), added!!.first)
            assertEquals("Dörr", added!!.second)
            assertEquals(0.1, added!!.third, 1e-9)
        }
    }

    @Test fun theMessageSaysWhatWasAddedAndWhatWasnt() {
        val m = ownSoundsMessage(ctx, OwnSounds.Outcome(3, 2, "own-1", OwnSounds.Problem.NO_SPACE)).lines()
        assertEquals(listOf(ctx.resources.getQuantityString(R.plurals.own_sounds_added, 3, 3), ctx.getString(R.string.own_sounds_no_space),
            ctx.resources.getQuantityString(R.plurals.own_sounds_skipped, 2, 2)), m)
        for (p in OwnSounds.Problem.entries) assertTrue(ownSoundsMessage(ctx, OwnSounds.Outcome(0, 0, null, p)).isNotBlank())
    }

    private fun pack(): File {
        val dir = File(SoundFx.dir(ctx), "own-1").apply { check(mkdirs()) }
        sound(dir, "door", "Dörr")
        sound(dir, "bell", "Klocka")
        File(dir, ".pack.json").writeText(JSONObject().put("name", "Huset").put("created", 1).toString())
        return dir
    }

    private fun exists(dir: File, file: String) =
        listOf("wav", "json").map { File(dir, "$file.$it").exists() }

    private fun assertKept(dir: File, vararg files: String) {
        for (f in files) assertEquals(f, listOf(true, true), exists(dir, f))
    }

    private fun gone(dir: File, file: String) = exists(dir, file) == listOf(false, false)

    private fun show(inUse: suspend () -> MediaRefs.Inventory) {
        rule.setContent { KlippTheme { SoundFxSheet(onDismiss = {}, inUse = inUse, onAdd = { _, _, _ -> }) } }
        waitFor("ownPack:own-1")
        rule.onNodeWithTag("ownPack:own-1").performClick()
        rule.waitForIdle()
    }

    private fun askRemove() {
        scrollTo("own:remove:own-1")
        rule.onNodeWithTag("own:remove:own-1").performClick()
        waitFor("own:removeConfirm")
    }

    private fun confirm() {
        rule.onNodeWithTag("own:removeConfirm").performClick()
        rule.waitForIdle()
    }

    @Test fun cancellingRemovalKeepsEverything() {
        val dir = pack()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        show { calls.incrementAndGet(); MediaRefs.Inventory.of(emptySet()) }
        askRemove()
        rule.onNodeWithText(ctx.getString(R.string.app_cancel)).performClick()
        rule.waitForIdle()
        assertEquals(0, count("own:removeConfirm"))
        assertEquals(0, calls.get())
        assertKept(dir, "door", "bell")
    }

    @Test fun removalKeepsASoundInUse() {
        val dir = pack()
        val used = Uri.fromFile(File(dir, "door.wav")).toString()
        show { MediaRefs.Inventory.of(setOf(used)) }
        askRemove()
        confirm()
        rule.waitUntil(5_000) { gone(dir, "bell") }
        assertKept(dir, "door")
        assertTrue(File(dir, ".pack.json").exists())
    }

    @Test fun unknownInventoryRemovesNothing() {
        val dir = pack()
        val used = Uri.fromFile(File(dir, "door.wav")).toString()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        var atRetry: List<Boolean>? = null
        show {
            if (calls.incrementAndGet() == 1) MediaRefs.Inventory.UNKNOWN
            else {
                atRetry = exists(dir, "door") + exists(dir, "bell")
                MediaRefs.Inventory.of(setOf(used))
            }
        }
        askRemove()
        confirm()
        rule.waitUntil(5_000) { calls.get() == 1 }
        assertKept(dir, "door", "bell")

        // The retry takes the same lock, so the first removal must be finished.
        askRemove()
        confirm()
        rule.waitUntil(5_000) { calls.get() == 2 && gone(dir, "bell") }
        rule.runOnIdle { assertEquals(List(4) { true }, atRetry) }
        assertKept(dir, "door")
    }

    @Test fun aSoundAddedWhileAskingIsKept() {
        val dir = pack()
        show { MediaRefs.Inventory.of(emptySet()) }
        askRemove()
        sound(dir, "late", "Sen")
        confirm()
        rule.waitUntil(5_000) { gone(dir, "door") && gone(dir, "bell") }
        assertKept(dir, "late")
        assertTrue(File(dir, ".pack.json").exists())
    }

    @Test fun clearingASearchWithoutMatchesRestoresThePacks() {
        val dir = pack()
        rule.setContent { KlippTheme { SoundFxSheet(onDismiss = {}, onAdd = { _, _, _ -> }) } }
        waitFor("ownPack:own-1")
        scrollTo("own:search")
        rule.onNodeWithTag("own:search").performTextInput("finns inte")
        rule.waitForIdle()
        scrollTo("own:none")
        rule.onNodeWithTag("own:none").assertIsDisplayed()
        assertEquals(0, count("ownPack:own-1"))
        assertEquals(0, count("sfxAdd:Dörr"))
        assertEquals(0, count("sfxAdd:Klocka"))

        scrollTo("own:search")
        rule.onNodeWithTag("own:search").performTextClearance()
        rule.waitForIdle()
        assertEquals(0, count("own:none"))
        scrollTo("ownPack:own-1")
        rule.onNodeWithTag("ownPack:own-1").assertIsDisplayed()
        assertKept(dir, "door", "bell")
    }
}
