package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.widget.Toast
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadow.api.Shadow
import se.gendut.klipp.engine.CaptionStyle
import java.io.File

/** The caption's row in the dock, its text field, the tracks' lists and pickers, and the style's edge cases. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K90FontToast::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90CaptionTracksAndStyleTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private val notices = ArrayList<String>()

    private class Backend(val fake: FakeProps, val styled: Boolean = true) : PropsBackend by fake {
        override fun splitCaption(id: Long, at: Float) { fake.log += "split $id" }
        override fun mergeCaptions(id: Long, next: Long) { fake.log += "merge $id $next" }
        override fun captionStyle(track: Long): CaptionStyle? = if (styled) fake.captionStyle(track) else null
    }
    private val fake = FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", 2, true)) }
    private val a = UiCaption(1, 0f, 2f, "Hej du", 10)
    private val b = UiCaption(2, 3f, 4f, "Ensam", 10)
    private fun state(vararg captions: UiCaption = arrayOf(a, b), backend: PropsBackend = Backend(fake)) = EditorState(emptyList()).apply {
        this.captions = captions.toList(); props = backend; onNotice = { notices += it }
    }
    private fun said() = notices.toList().also { notices.clear() }
    private fun cancel() { rule.onNodeWithText(Str.t(R.string.titleui_cancel)).performClick(); ui.settle() }

    // ---------------------------------------------------------------- the dock's row

    @Test fun theDocksRowDoesWhatItCanAndSaysWhyNot() {
        val s = state()
        ui.show { Box(Modifier.fillMaxWidth().height(64.dp)) { CaptionDock(s) } }
        for (t in listOf("Ta bort", "Redigera", "Dela", "Slå ihop")) ui.tap("cap:$t")
        assertEquals("nothing selected", emptyList<String>() to emptyList<String>(), fake.log.toList() to said())
        assertFalse(s.captionWriteShown)
        ui.change { s.selectedCaption = 1; s.playhead = 0f }
        ui.tap("cap:Dela")
        assertEquals(listOf(Str.t(R.string.captionui_playhead_inside)), said())
        ui.change { s.playhead = 1f }
        ui.tap("cap:Dela")
        ui.tap("cap:Slå ihop")
        assertEquals(listOf("split 1", "merge 1 2"), fake.log.toList())
        ui.change { s.selectedCaption = 2; s.playhead = 3.5f }
        ui.tap("cap:Dela")
        ui.tap("cap:Slå ihop")
        assertEquals(listOf(Str.t(R.string.capgesture_split_word), Str.t(R.string.capmerge_none)), said())
        ui.tap("cap:Ta bort")
        assertEquals("deletecaption 2", fake.log.last())
        assertNull(s.selectedCaption)
        ui.change { s.selectedCaption = 1 }
        ui.tap("cap:Redigera")
        assertTrue(s.captionWriteShown)
        assertEquals(3, fake.log.size)
    }

    @Test fun newInTheDockBeginsALineAtThePlayhead() {
        val s = state()
        ui.show { Box(Modifier.fillMaxWidth().height(64.dp)) { CaptionDock(s) } }
        ui.change { s.playhead = 2.4f }
        ui.tap("cap:Ny")
        assertEquals(2.4f, s.captionWrite.draft!!.start, 1e-4f)
        assertEquals(10L, s.captionWrite.track)
        assertEquals("nothing is in the project before its text is", emptyList<String>(), fake.log.toList())
    }

    // ---------------------------------------------------------------- the text field

    private var line by mutableStateOf(a)
    private var shown by mutableStateOf(true)
    private val typing = CaptionTyping()
    private fun field() = ui.show { if (shown) CaptionTextField(line, fake, typing = typing) }
    private fun type(text: String) { rule.onNodeWithTag("captionText").performTextReplacement(text); rule.waitForIdle() }

    @Test fun whatIsTypedIsSavedAsTheFieldGoes() {
        field()
        type("Hej då")
        assertEquals(emptyList<String>(), fake.log.toList())
        ui.change { shown = false }
        assertEquals(listOf("captiontext 1 Hej då"), fake.log.toList())
        assertNull("nothing left to ask for", typing.current())
    }

    @Test fun anEmptiedTextIsNotSavedAndComesBack() {
        field()
        type("  ")
        assertTrue(ui.has("captionBlank"))
        ui.pause()
        ui.change { typing.flush() }
        rule.onNodeWithTag("captionText").assertTextEquals("Hej du")
        assertFalse(ui.has("captionBlank"))
        assertEquals(emptyList<String>(), fake.log.toList())
    }

    @Test fun aTextDroppedIsNeverSaved() {
        field()
        type("Hej då")
        ui.change { typing.drop() }
        ui.pause()
        ui.change { shown = false }
        assertEquals(emptyList<String>(), fake.log.toList())
    }

    /** (the backend here keeps nothing: every save is refused) */
    @Test fun aRefusedTextStaysUntilTheProjectHasAnother() {
        field()
        type("Hej då")
        ui.pause()
        assertEquals(listOf("captiontext 1 Hej då"), fake.log.toList())
        rule.onNodeWithTag("captionText").assertTextEquals("Hej då")
        ui.change { line = a.copy(text = "Från projektet") }
        rule.onNodeWithTag("captionText").assertTextEquals("Från projektet")
    }

    @Test fun theCountTakesRoomBesideTheTextOnlyWhileItIsTyped() {
        var beside = -1f
        fun second(typed: Boolean, shown: Boolean, large: Boolean) = WriteCount(CaptionPosition(2, 3, null, null), typed, shown, large) { 1f }
        var count by mutableStateOf<WriteCount?>(null)
        ui.show { WriteCounted(count) { beside = it.value; Text("fältet") } }
        assertEquals(0f, beside, 0f)
        assertFalse(ui.has("captionPosition"))
        ui.change { count = second(typed = true, shown = true, large = false) }
        assertTrue("$beside", beside > 8f)
        rule.onNodeWithTag("captionPosition").assertTextEquals(Str.t(R.string.caption_write_position, 2, 3))
        ui.change { count = second(typed = true, shown = true, large = true) }
        assertEquals("large text: a line of its own", 0f, beside, 0f)
        assertTrue(ui.has("captionPosition"))
        ui.change { count = second(typed = false, shown = false, large = false) }
        assertEquals(0f, beside, 0f)
        assertFalse(ui.has("captionPosition"))
    }

    // ---------------------------------------------------------------- the style

    @Test fun aStyleWithValuesOutsideTheChoicesIsStillShown() {
        fake.styles[10L] = CaptionStyle().copy(align = "justify", wordCount = 14, color = 0x00FFFFFF)
        var tab by mutableStateOf(CaptionStyleTab.PLACE)
        ui.show { CaptionStyleContent(fake, 10, tab) }
        rule.onNodeWithTag("capAlign:center").assertIsSelected()
        ui.change { tab = CaptionStyleTab.WORDS }
        rule.onNodeWithTag("capWords:10").assertIsSelected()
        rule.onNodeWithTag("capWords:9").assertIsNotSelected()
        ui.change { tab = CaptionStyleTab.COLOR }
        rule.onNodeWithTag("capTextColor:ffffff").assertIsNotSelected()
        rule.onNodeWithTag("capTextColor:own").assertIsSelected()
        ui.tap("capTextColor:own")
        assertTrue(ui.has("capTextColor:pick"))
        cancel()
        assertFalse(ui.has("capTextColor:pick"))
        assertEquals("cancelled: nothing is set", emptyList<String>(), fake.log.toList())
    }

    @Test fun aTrackWithoutAStyleHasTheStandardOne() {
        ui.show { CaptionStyleContent(Backend(fake, styled = false), 10, CaptionStyleTab.STYLES) }
        rule.onNodeWithTag("capPreset:standard").assertIsSelected()
        assertFalse(ui.has("capPreset:own"))
    }

    /** The phone's file picker, answered at once with [answer] (null: left without choosing). */
    private class Phone : ActivityResultRegistryOwner {
        var answer: Uri? = null
        var opened = 0
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                opened++
                @Suppress("UNCHECKED_CAST")
                dispatchResult(requestCode, answer as O)
            }
        }
    }

    @Test fun aFileThatIsNoFontIsSaidAndNotChosen() {
        K90FontToast.shown = null
        val phone = Phone()
        val picked = ArrayList<String>()
        ui.show { CompositionLocalProvider(LocalActivityResultRegistryOwner provides phone) { TitleFontRow("Serif") { picked += it } } }
        assertFalse("folded", ui.has("font:import"))
        ui.tap("font:all")
        ui.tap("font:import")
        assertEquals("left without choosing", 1, phone.opened)
        assertNull(K90FontToast.shown)
        phone.answer = Uri.fromFile(File(f.context.cacheDir, "brev.ttf").apply { writeText("inget typsnitt") })
        ui.tap("font:import")
        rule.waitUntil(5_000) { K90FontToast.shown != null }
        assertTrue(K90FontToast.shown!!.isNotBlank())
        assertEquals(emptyList<String>(), picked)
        ui.tap("font:Mono")
        assertEquals(listOf("Mono"), picked)
    }

    // ---------------------------------------------------------------- choosing a track

    @Test fun choosingATrackNeverLeavesATextThatIsNotSaved() {
        val other = UiCaption(3, 0f, 2f, "Another", 11)
        val s = state(a, b, other)
        openCaptionWrite(s, 1, keyboard = false)
        s.playhead = 1f
        s.captionWrite.unfinished = 1L
        selectCaptionTrack(s, 10)
        assertEquals("its own track", emptyList<String>(), said())
        selectCaptionTrack(s, 11)
        assertEquals(listOf(Str.t(R.string.caption_write_finish)), said())
        assertEquals(10L to 1L, s.captionTrack to s.selectedCaption)
        s.captionWrite.unfinished = null
        s.captionWrite.saving = true
        selectCaptionTrack(s, 11)
        assertEquals("a line is being saved", 10L to 1L, s.captionTrack to s.selectedCaption)
        s.captionWrite.saving = false
        selectCaptionTrack(s, 11)
        assertEquals("the caption at the playhead there", 11L to 3L, s.captionTrack to s.selectedCaption)
    }

    @Test fun aNewLineKeepsItsPlaceOnATrackWithRoom() {
        val s = state()
        startCaptionDraft(s, CaptionSlot(2.2f, 0.8f, null), 10)
        s.captionDraft = "Ny rad"
        val draft = s.captionWrite.draft
        selectCaptionTrack(s, 10)
        assertEquals(draft, s.captionWrite.draft)
        selectCaptionTrack(s, 11)
        assertEquals(11L, s.captionWrite.track)
        assertEquals(2.2f, s.captionWrite.draft!!.start, 1e-4f)
        assertEquals("Ny rad", s.captionDraft)
        assertEquals("not moved: nothing to say", emptyList<String>(), said())
    }

    @Test fun aTrackIsNotDeletedUnderALineBeingWritten() {
        val s = state()
        s.captionWrite.saving = true
        assertTrue("Write is closed", captionTrackDeletable(s))
        s.captionWrite.saving = false
        openCaptionWrite(s, 1, keyboard = false)
        assertTrue(captionTrackDeletable(s))
        s.captionWrite.unfinished = 1L
        assertFalse(captionTrackDeletable(s))
        s.captionWrite.unfinished = null
        startCaptionDraft(s, CaptionSlot(2.2f, 0.8f, null), 10)
        assertFalse(captionTrackDeletable(s))
        assertEquals(List(2) { Str.t(R.string.caption_write_finish) }, said())
    }

    @Test fun thePickerWithoutTracksNamesTheOneToBeMade() {
        fake.tracks = emptyList()
        val s = state()
        ui.show { CaptionTrackPicker(s, fake, fake.tracks, null, madeName = "Automatiska") }
        rule.onNodeWithTag("capTrackPicker").assertTextEquals(Str.t(R.string.captiontracks_target_new, "Automatiska"))
        assertFalse(ui.has("capTrackRename"))
        ui.tap("capTrackPicker")
        assertFalse("nothing to manage", ui.has("capTrackManage"))
        ui.press("capTrackNew")
        assertEquals(listOf("newtrack " + Str.t(R.string.captiontracks_new_name, 1)), fake.log.toList())
        assertEquals(fake.nextTrack, s.captionTrack)
        ui.change { s.simple = true }
        assertFalse("simple mode has no picker", ui.has("capTrackPicker"))
    }

    @Test fun anEmptyTracksDeletionSaysItIsEmpty() {
        var deleted = 0
        ui.show { DeleteCaptionTrackDialog(CaptionTrackUi(12, "Tomt", 0, true), {}) { deleted++ } }
        rule.onNodeWithTag("capTrackDeleteBody").assertTextEquals(Str.t(R.string.captiontracks_delete_empty_body))
        ui.press("capTrackDeleteConfirm")
        assertEquals(1, deleted)
    }

    // ---------------------------------------------------------------- the list

    private val parts = ArrayList<CaptionsPart>()
    private var edits = 0
    private fun list(s: EditorState, backend: PropsBackend = Backend(fake)) = ui.show { CaptionsExisting(s, backend, { parts += it }, { edits++ }) {} }

    @Test fun withoutTracksTheListOffersEveryWayToFillIt() {
        fake.tracks = emptyList()
        val s = state()
        list(s)
        for (t in listOf(R.string.titleui_caps_from_speech, R.string.titleui_caps_write, R.string.titleui_caps_file_import)) rule.onNodeWithText(Str.t(t)).performClick()
        assertEquals(listOf(CaptionsPart.SPEECH, CaptionsPart.WRITE, CaptionsPart.FILE), parts)
        assertTrue(ui.has("capTrackNew"))
        ui.change { s.simple = true }
        assertFalse(ui.has("capTrackNew"))
    }

    @Test fun simpleModesEmptyTrackHasNoSearch() {
        fake.tracks = listOf(CaptionTrackUi(12, "Tomt", 0, true))
        list(state().apply { simple = true })
        assertTrue(ui.has("capTrackEmpty") && ui.has("capStyle"))
        assertFalse(ui.has("capFind") || ui.has("capOtherTracks"))
    }

    @Test fun aHiddenTracksLinesAreListedAndItIsSaid() {
        fake.tracks = listOf(CaptionTrackUi(10, "Tal", 2, false))
        list(state(), Backend(fake, styled = false))
        rule.onNodeWithText(Str.t(R.string.captiontracks_hidden_hint)).assertExists()
        assertTrue(ui.has("caption:row:1") && ui.has("caption:row:2"))
        assertFalse("no style, no row for it", ui.has("capStyle"))
        ui.tap("capTrackEye:10")
        assertEquals("trackvisible 10 true", fake.log.last())
    }

    @Test fun aLineNotSavedShowsInsteadOfTheOneTapped() {
        val s = state()
        s.captionDraft = "Osparad"
        s.playhead = 2.4f
        list(s)
        ui.tap("caption:row:2")
        assertEquals(listOf(Str.t(R.string.caption_write_unsaved_first)), said())
        assertNull(s.selectedCaption)
        assertNotNull(s.captionWrite.draft)
        assertEquals("the playhead is not moved to the one tapped", 2.4f, s.playhead, 1e-4f)
        assertEquals("Osparad", s.captionDraft)
        assertEquals(1, edits)
    }
}

/** Renaming a track. (The default screen: a field that takes the focus in a dialog hangs Robolectric on larger ones, see SystemPickerTest.) */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90CaptionRenameTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private val w get() = f.state.captionWrite
    private val name get() = f.controller.captionTracks.single().name
    private fun type(text: String) { rule.onNodeWithTag("capTrackName").performTextReplacement(text); rule.waitForIdle() }

    @Test fun aRenameBelongsToItsProjectAndItsTrack() {
        f.openFilm()
        ui.show { CaptionRenameHost(f.state, f.controller, fromList = true) }
        val project = w.project
        ui.change { w.rename = CaptionRename("ett annat projekt", 40, "Captions", fromList = true) }
        assertNull(w.rename)
        ui.change { w.rename = CaptionRename(project, 99, "Borta", fromList = true) }
        assertNull("the track is gone", w.rename)
        ui.change { w.rename = CaptionRename(project, 40, "Captions", fromList = false) }
        assertNotNull("Write's own", w.rename)
        assertFalse(ui.has("capTrackName"))
        ui.change { w.rename = CaptionRename(project, 40, "Captions", fromList = true) }
        type("   ")
        ui.press("capTrackNameSave")
        assertTrue("a blank name isn't taken", ui.has("capTrackName"))
        type("  Svenska ")
        ui.press("capTrackNameSave")
        assertEquals("Svenska", name)
        assertNull(w.rename)
        assertFalse(ui.has("capTrackName"))
    }

    @Test fun aRowWithoutLinesRenamesByItself() {
        f.openFilm()
        ui.show { CaptionTrackRow(f.state, f.controller, f.controller.captionTracks.single(), chosen = false, expanded = null) {} }
        ui.tap("capTrackMore:40")
        ui.press("capTrackRename")
        assertNull("not through Write's", w.rename)
        type("Engelska")
        rule.onNodeWithText(Str.t(R.string.titleui_cancel)).performClick()
        ui.settle()
        assertEquals("Captions", name)
        ui.tap("capTrackMore:40")
        ui.press("capTrackRename")
        type("Engelska")
        ui.press("capTrackNameSave")
        assertEquals("Engelska", name)
        assertFalse(ui.has("capTrackName"))
    }
}

// Compose's test dispatcher has no Android looper for the actual toast window.
@Implements(Toast::class)
class K90FontToast {
    private lateinit var text: String
    @Implementation fun show() { shown = text }
    companion object {
        @Volatile var shown: String? = null
        @JvmStatic @Implementation fun makeText(context: android.content.Context, text: CharSequence, duration: Int): Toast =
            Shadow.newInstanceOf(Toast::class.java).also { Shadow.extract<K90FontToast>(it).text = text.toString() }
    }
}
