package se.gendut.klipp

import android.content.ActivityNotFoundException
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ExportSettings
import java.io.File

/** A phone whose file pickers are [missing]; with them back, what they were opened for is in [opened]. */
private class PickerPhone : ActivityResultRegistryOwner {
    var missing: RuntimeException? = ActivityNotFoundException("No Activity found to handle Intent")
    val opened = mutableListOf<Any?>()

    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            // (permission questions are the system's own: they need no app)
            if (contract is ActivityResultContracts.RequestPermission || contract is ActivityResultContracts.RequestMultiplePermissions) return
            missing?.let { throw it }
            opened += input
        }
    }
}

private val noPicker get() = Str.t(R.string.own_sounds_no_picker)

/** No app for the phone's file or folder picker (a restricted profile, the files app off): said, and nothing left waiting. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// (default size: text fields in dialogs hang on larger screens in Robolectric)
@Config(sdk = [35])
class SystemPickerTest {
    @get:Rule val rule = createComposeRule()

    private val phone = PickerPhone()
    private val toaster = Toaster()

    @Before fun strings() = Str.init(RuntimeEnvironment.getApplication())

    private fun show(content: @Composable () -> Unit) {
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone, LocalToaster provides toaster) { KlippTheme { Box { content() } } }
        }
        rule.waitForIdle()
    }

    private fun tap(tag: String, scroll: Boolean = true) {
        rule.onNodeWithTag(tag, useUnmergedTree = true).let { if (scroll) it.performScrollTo() else it }.performClick()
        rule.waitForIdle()
    }

    /** [step] opens no picker and says so – once more each time it is tried. */
    private fun refused(step: () -> Unit) {
        toaster.message = null
        val had = toaster.key
        step()
        assertEquals(noPicker, toaster.message)
        assertEquals(had + 1, toaster.key)
        assertTrue(phone.opened.isEmpty())
    }

    private class Launcher(val thrown: RuntimeException?) : ActivityResultLauncher<String>() {
        override val contract: ActivityResultContract<String, *> = ActivityResultContracts.CreateDocument("text/plain")
        override fun launch(input: String, options: ActivityOptionsCompat?) { thrown?.let { throw it } }
        override fun unregister() {}
    }

    @Test fun onlyAPickerThatCantBeOpenedIsSaid() {
        assertTrue(Launcher(null).openPicker("a", toaster))
        assertNull(toaster.message)
        assertFalse(Launcher(ActivityNotFoundException()).openPicker("a", toaster))
        assertEquals(noPicker, toaster.message)
        toaster.message = null
        assertFalse(Launcher(SecurityException("not exported")).openPicker("a", toaster))
        assertEquals(noPicker, toaster.message)
        assertFalse("nowhere to say it", Launcher(ActivityNotFoundException()).openPicker("a", null))
        // (a fault of Klipp's own isn't hidden as a missing app)
        assertThrows(IllegalStateException::class.java) { Launcher(IllegalStateException("unregistered")).openPicker("a", toaster) }
    }

    @Test fun projectsImportExportAndBackupWithoutAPicker() {
        val fake = FakeProjects()
        show { ProjectsScreen(fake) {} }
        refused { tap("importProject") }
        for (choice in listOf("exportWithMedia", "exportProjectOnly", "backupChoose")) refused {
            tap("projectMenu:p2")
            tap(choice)
        }
        assertTrue(fake.log.toString(), fake.log.isEmpty())
        // the picker is back: the project asked for now is the one that is saved
        phone.missing = null
        tap("projectMenu:p2")
        tap("exportProjectOnly")
        assertEquals(1, phone.opened.size)
    }

    @Test fun aKeptFileStaysWithoutAPicker() {
        val fake = FakeProjects().apply { kept = listOf("package:1" to "old.klipp") }
        show { ProjectsScreen(fake) {} }
        refused { tap("keptSave", scroll = false) }
        rule.onNodeWithTag("keptFile", useUnmergedTree = true).assertExists()
    }

    @Test fun aFailedPackagesDialogStaysAndSaysIt() {
        val fake = FakeProjects().apply { failure = PackageFailure("p1", "Sommar", "the reason") }
        show { PackageFailedDialog(fake) }
        refused { tap("packageFailed:without", scroll = false) }
        assertNotNull("what it says about the project is still there to read", fake.failure)
        rule.onNodeWithText("the reason").assertExists()
        rule.onNode(hasTestTag("message") and hasText(noPicker), useUnmergedTree = true).assertExists()
        phone.missing = null
        tap("packageFailed:without", scroll = false)
        assertEquals(1, phone.opened.size)
        assertNull(fake.failure)
    }

    @Test fun missingMediasFolderSearchWithoutAPicker() {
        val lib = FakeLibrary().apply { media = media.map { it.copy(offline = true) } }
        show { MediaSheet(true, lib, {}, {}, {}) }
        refused { tap("media:relink", scroll = false) }
    }

    @Test fun aTitlesFontImportWithoutAPicker() {
        var picked: String? = null
        show { Column(Modifier.verticalScroll(rememberScrollState())) { TitleFontRow("Serif") { picked = it } } }
        tap("font:all")
        refused { tap("font:import") }
        assertNull(picked)
    }

    /** It was swallowed: the button did nothing. */
    @Test fun theExportFolderButtonSaysIt() {
        show { ExportDialog(ExportSettings(), "film", 1920, 1080, 25.0, 8.0, false, null, onDismiss = {}) { _, _ -> } }
        refused { tap("exp:placeChange") }
        rule.onNodeWithTag("exp:place", useUnmergedTree = true).assertExists()
    }
}

/** The same in the whole app, over the real controller: caption files in and out. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class SystemPickerAppTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val phone = PickerPhone()
    private val toaster = Toaster()
    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    private fun open() {
        film.openFilm()
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone) { KlippTheme { KlippApp(film.state, app.ui, film.controller, toaster) } }
        }
        app.settle()
        film.messages.clear()
        toaster.message = null
    }

    @Test fun captionImportWithoutAPickerIsSaid() {
        open()
        val tracks = film.seq.captionTracks.map { it.id }
        film.run { importCaptions() }
        assertEquals(noPicker, toaster.message)
        assertEquals(tracks, film.seq.captionTracks.map { it.id })
    }

    /** The controller waits for one place at a time: without a picker no answer comes, and the next save must still work. */
    @Test fun captionsCanBeSavedOnceThePickerIsBack() {
        open()
        val waiting = File(film.context.filesDir, "pending_srt.json")
        film.run { exportCaptionsSrt(40) }
        assertEquals(noPicker, toaster.message)
        assertTrue("no second, technical message: ${film.messages}", film.messages.isEmpty())
        assertFalse("nothing is left waiting", waiting.exists())
        phone.missing = null
        film.run { exportCaptionsSrt(40) }
        assertEquals(1, phone.opened.size)
        assertTrue(phone.opened.single().toString().endsWith(".srt"))
        assertTrue("kept for the place", waiting.exists())
    }
}
