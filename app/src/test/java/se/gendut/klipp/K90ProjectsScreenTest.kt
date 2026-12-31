package se.gendut.klipp

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Project actions go to the requested card, even when saved Compose state is restored during a picker. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv")
class K90ProjectsScreenTest {
    @get:Rule(order = 0) val strings = StrUnset()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val fake = FakeProjects()
    private val log get() = fake.log
    private val copying = mutableStateOf<Pair<Float, String?>?>(null)
    private val created = mutableListOf<NewProjectSpec>()
    private val backend = object : ProjectsBackend by fake {
        override fun create(spec: NewProjectSpec) { created += spec }
        override val progress get() = copying.value?.first
        override val progressWhat get() = copying.value?.second
        override fun export(id: String, withMedia: Boolean, to: Uri) { log += "export $id $withMedia $to" }
        override fun import(from: Uri) { log += "import $from" }
        override fun setBackupFolder(tree: Uri) { log += "folder $tree" }
        override fun backup(id: String, name: String) { log += "backup $id $name" }
        override fun saveKept(key: String, to: Uri) { log += "kept $key $to" }
    }
    private val pending = ArrayDeque<Pair<Int, ActivityResultContract<*, *>>>()
    private val phone = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                pending.addLast(requestCode to contract)
            }
        }
    }
    private val save by lazy { StateRestorationTester(rule) }
    private val document = Uri.parse("content://projects/document/copy.klipp")

    private fun show(failedPackage: Boolean = false) {
        save.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone) {
                KlippTheme {
                    if (failedPackage) PackageFailedDialog(backend)
                    else ProjectsScreen(backend) { log += "closed" }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun tap(tag: String, scroll: Boolean = true) {
        val button = rule.onNodeWithTag(tag, useUnmergedTree = true)
        if (scroll) button.performScrollTo()
        button.performClick()
        rule.waitForIdle()
    }

    private fun choose(text: String, scroll: Boolean = false) {
        val button = rule.onNodeWithText(text)
        if (scroll) button.performScrollTo()
        button.performClick()
        rule.waitForIdle()
    }

    private inline fun <reified C> answer(uri: Uri?, restore: Boolean = false) {
        val (code, contract) = pending.single()
        pending.clear()
        assertTrue(contract.toString(), contract is C)
        if (restore) save.emulateSavedInstanceStateRestore()
        rule.runOnIdle {
            assertTrue(phone.activityResultRegistry.dispatchResult(code,
                if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                uri?.let { Intent().setData(it) }))
        }
        rule.waitForIdle()
        assertTrue(pending.isEmpty())
    }

    @Test fun exportRemembersTheProjectAndMediaChoiceAcrossRestore() {
        fake.items[1] = fake.items[1].copy(id = "film:2")
        show()
        tap("projectMenu:p1")
        tap("exportProjectOnly")
        answer<ActivityResultContracts.CreateDocument>(null)
        assertTrue(log.isEmpty())
        tap("projectMenu:film:2")
        tap("exportWithMedia")
        answer<ActivityResultContracts.CreateDocument>(document, restore = true)
        assertEquals(listOf("export film:2 true $document"), log)
        tap("projectMenu:p1")
        tap("exportProjectOnly")
        answer<ActivityResultContracts.CreateDocument>(document, restore = true)
        assertEquals(listOf("export film:2 true $document", "export p1 false $document"), log)
    }

    @Test fun choosingABackupFolderAfterCancelUsesTheNewProjectAndItsWholeName() {
        fake.items[1] = fake.items[1].copy(name = "Väst: vinter: del 2")
        show()
        tap("projectMenu:p1")
        tap("backupChoose")
        answer<ActivityResultContracts.OpenDocumentTree>(null)
        assertTrue(log.isEmpty())
        tap("projectMenu:p2")
        tap("backupChoose")
        val tree = Uri.parse("content://projects/tree/backup")
        answer<ActivityResultContracts.OpenDocumentTree>(tree, restore = true)
        assertEquals(listOf("folder $tree", "backup p2 Väst: vinter: del 2"), log)
    }

    @Test fun changingFolderDoesNotStartABackup() {
        fake.folder = "Gamla kopior"
        show()
        tap("projectMenu:p2")
        choose("Byt mapp för säkerhetskopior…", scroll = true)
        val tree = Uri.parse("content://projects/tree/new")
        answer<ActivityResultContracts.OpenDocumentTree>(tree)
        assertEquals(listOf("folder $tree"), log)
    }

    @Test fun keptPackageSurvivesCancelAndCanBeSavedAfterRestore() {
        fake.kept = listOf("package:1" to "copy.klipp")
        show()
        tap("keptSave", scroll = false)
        answer<ActivityResultContracts.CreateDocument>(null)
        assertTrue(log.isEmpty())
        tap("keptSave", scroll = false)
        answer<ActivityResultContracts.CreateDocument>(document, restore = true)
        assertEquals(listOf("kept package:1 $document"), log)
    }

    @Test fun importingAfterCancelDeliversOnlyTheChosenDocument() {
        show()
        tap("importProject")
        answer<ActivityResultContracts.OpenDocument>(null)
        assertTrue(log.isEmpty())
        tap("importProject")
        answer<ActivityResultContracts.OpenDocument>(document, restore = true)
        assertEquals(listOf("import $document"), log)
    }

    @Test fun cancellingSelectionKeepsTheChoiceUntilConfirmationAndSkipsTheOpenProject() {
        show()
        tap("selectProjects", scroll = false)
        rule.onNodeWithTag("deleteSelected").assertIsNotEnabled()
        rule.onNodeWithTag("project:p1").assertDoesNotExist()
        choose("Alla")
        tap("deleteSelected", scroll = false)
        choose("Avbryt")
        assertTrue(log.isEmpty())
        tap("project:p2")
        tap("deleteSelected", scroll = false)
        tap("deleteSelectedOk", scroll = false)
        assertEquals(listOf("delete aktuellt"), log)
        rule.onNodeWithTag("selectClose").assertDoesNotExist()
        rule.onNodeWithTag("continue").assertExists()
    }

    @Test fun selectingFromTheMenuAndConfirmingDeletesEachSelectedProjectOnce() {
        show()
        tap("projectMenu:p2")
        choose("Välj flera", scroll = true)
        tap("project:aktuellt")
        tap("deleteSelected", scroll = false)
        assertTrue(log.isEmpty())
        tap("deleteSelectedOk", scroll = false)
        assertEquals(listOf("delete aktuellt", "delete p2"), log.sorted())
    }

    @Test fun renameDiscardsCancelledInputAndKeepsTheOldNameForBlankInput() {
        show()
        fun rename(name: String, action: String) {
            tap("projectMenu:p2")
            choose("Byt namn", scroll = true)
            rule.onNode(hasSetTextAction()).performTextReplacement(name)
            choose(action)
        }
        rename("Släng detta", "Avbryt")
        assertTrue(log.isEmpty())
        rename("   ", "Spara")
        assertEquals(listOf("rename p2 Musikhjälpen teaser"), log)
        rename("Musik 2", "Spara")
        assertEquals(listOf("rename p2 Musikhjälpen teaser", "rename p2 Musik 2"), log)
    }

    @Test fun progressUsesTheCurrentLabelAndDisappearsWhenDone() {
        copying.value = 0.25f to null
        show()
        rule.onNodeWithText("Kopierar… 25 %").assertExists()
        rule.runOnIdle { copying.value = 0.75f to "Importerar Vinter" }
        rule.onNodeWithText("Importerar Vinter · 75 %").assertExists()
        rule.onNodeWithText("Kopierar… 25 %").assertDoesNotExist()
        rule.runOnIdle { copying.value = null }
        rule.onNodeWithTag("packProgress").assertDoesNotExist()
    }

    @Test fun aBackupWithMissingFilesIsNeverReportedAsComplete() {
        fake.info = BackupInfo(1_700_000_000_000L, changed = false, complete = false)
        fake.folder = "Kopior"
        show()
        tap("projectMenu:p2")
        rule.onNodeWithTag("backupStatus").assertTextContains("filer saknades", substring = true)
    }

    @Test fun packageRetryBelongsToTheFailedProjectEvenAfterTheDialogIsGone() {
        fake.failure = PackageFailure("p2", "Vinter", "disk full")
        show(failedPackage = true)
        tap("packageFailed:without", scroll = false)
        assertNull(fake.failure)
        answer<ActivityResultContracts.CreateDocument>(document, restore = true)
        assertEquals(listOf("export p2 false $document"), log)
    }

    @Test fun bothDismissingAndCancellingTheRetryLeaveTheProjectAlone() {
        val failure = PackageFailure("p2", "Vinter", "disk full")
        fake.failure = failure
        show(failedPackage = true)
        choose("Stäng")
        assertNull(fake.failure)
        assertTrue(pending.isEmpty())
        rule.runOnIdle { fake.failure = failure }
        tap("packageFailed:without", scroll = false)
        answer<ActivityResultContracts.CreateDocument>(null)
        assertNull(fake.failure)
        assertTrue(log.isEmpty())
    }

    private fun customFormat() {
        show()
        tap("newProject", scroll = false)
        choose("Avancerat", scroll = true)
        tap("fmt")
        tap("fmt:custom")
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(3)
    }

    private fun dimensions(width: String, height: String) {
        val fields = rule.onAllNodes(hasSetTextAction())
        fields[1].performScrollTo().performTextReplacement(width)
        fields[2].performScrollTo().performTextReplacement(height)
        rule.waitForIdle()
    }

    @Test fun customDimensionsRejectBothOutOfRangeEdgesAndAllowTheBoundaryValues() {
        customFormat()
        for ((w, h) in listOf("15" to "1080", "1920" to "8193", "" to "16", "16" to "")) {
            dimensions(w, h)
            rule.onNodeWithTag("create").assertIsNotEnabled()
            rule.onNodeWithText("Bredd och höjd: 16–8192 bildpunkter").assertExists()
        }
        assertTrue(created.isEmpty())
        dimensions("16", "8192")
        tap("create", scroll = false)
        val spec = created.single()
        assertEquals(16, spec.width)
        assertEquals(8192, spec.height)
        assertEquals(25.0, spec.fps)
        assertEquals(listOf("closed"), log)
    }

    @Test fun customFormatMakesBothSidesEvenAndKeepsRateAndMonoWhenCollapsed() {
        customFormat()
        dimensions("1921", "1081")
        tap("fps")
        tap("fps:50")
        choose("Mono", scroll = true)
        choose("Dölj avancerat", scroll = true)
        tap("create", scroll = false)
        val spec = created.single()
        assertEquals(1920, spec.width)
        assertEquals(1080, spec.height)
        assertEquals(50.0, spec.fps)
        assertTrue(spec.mono)
        assertEquals(listOf("closed"), log)
    }

    @Test fun aShortWindowHasOneNewProjectButtonThatOpensTheDialog() {
        // Exercise the page's short-window threshold. The separate dialog uses the default test window.
        rule.setContent {
            val short = Configuration(LocalConfiguration.current).apply { screenHeightDp = 500 }
            CompositionLocalProvider(LocalConfiguration provides short) {
                KlippTheme { Box(Modifier.height(500.dp)) { ProjectsScreen(backend) { log += "closed" } } }
            }
        }
        rule.onAllNodesWithTag("newProject").assertCountEquals(1)
        rule.onNodeWithTag("newProject").assertIsDisplayed()
        tap("newProject", scroll = false)
        rule.onNodeWithTag("create").assertIsDisplayed()
        choose("Avbryt")
        assertTrue(created.isEmpty() && log.isEmpty())
    }

    @Test fun projectSpecificRateRemainsSelectableAfterSwitchingToAStandardRate() {
        val rate = mutableStateOf(15.0)
        val picked = mutableListOf<Double?>()
        rule.setContent {
            KlippTheme {
                FpsPicker(rate.value, auto = false, current = 15.0) {
                    picked += it
                    rate.value = checkNotNull(it)
                }
            }
        }
        rule.onNodeWithText("15 bilder/s").assertExists()
        assertTrue(picked.isEmpty())
        tap("fps", scroll = false)
        tap("fps:25")
        rule.onNodeWithText("25 bilder/s").assertExists()
        tap("fps", scroll = false)
        tap("fps:15")
        assertEquals(listOf(25.0, 15.0), picked)
    }
}
