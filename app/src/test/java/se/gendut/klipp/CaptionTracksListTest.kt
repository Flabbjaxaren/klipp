package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The caption tracks as rows: one open at a time, the eye apart from choosing, deleting asked about first. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionTracksListTest {
    @get:Rule val rule = createComposeRule()

    /** Deletes a track as the engine would, when it still is what was asked about. */
    private class Backend(val st: EditorState, val fake: FakeProps = FakeProps()) : PropsBackend by fake {
        var list by mutableStateOf(listOf(CaptionTrackUi(10, "Svenska", 2, true), CaptionTrackUi(11, "Engelska", 1, false), CaptionTrackUi(12, "Nytt", 0, true)))
        val deleted = ArrayList<Triple<Long, String, Int>>()
        override val captionTracks get() = list
        override fun deleteCaptionTrack(id: Long, expectedName: String, expectedCount: Int) {
            deleted += Triple(id, expectedName, expectedCount)
            list = list.filter { it.id != id }
            st.captions = st.captions.filter { it.track != id }
        }
    }

    private fun backend() = EditorState(emptyList()).let { st ->
        st.captions = listOf(UiCaption(1, 1f, 3f, "Hej", track = 10), UiCaption(2, 4f, 5f, "Hopp", track = 10), UiCaption(3, 1f, 3f, "Hello", track = 11, hidden = true))
        Backend(st).also { st.props = it }
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { content() } } }
        rule.waitForIdle()
    }
    private fun project(be: Backend) = show { Column(Modifier.verticalScroll(rememberScrollState())) { CaptionsExisting(be.st, be, {}, {}, {}) } }
    /** (menus and dialogs have nothing to scroll) */
    private fun tap(tag: String) { rule.onNodeWithTag(tag).let { n -> runCatching { n.performScrollTo() }; n.performClick() }; rule.waitForIdle() }
    private fun gone(tag: String) = rule.onNodeWithTag(tag).assertDoesNotExist()

    @Test fun theChosenTrackIsOpenAndOnlyThatOne() {
        val be = backend()
        project(be)
        rule.onNodeWithTag("capTrack:10").assertIsSelected()
        rule.onNodeWithTag("caption:row:1").assertExists()
        gone("caption:row:3")
        tap("capTrack:11")
        assertEquals(11L, be.st.captionTrack)
        rule.onNodeWithTag("capTrack:10").assertIsNotSelected()
        gone("caption:row:1")
        rule.onNodeWithTag("caption:row:3").assertExists()
        rule.onNodeWithText(Str.t(R.string.captiontracks_hidden_hint)).assertExists()
        rule.onNodeWithText(Str.t(R.string.titleui_captions_hint)).assertDoesNotExist()
        // tapped shut: still the chosen one
        tap("capTrack:11")
        gone("caption:row:3")
        assertEquals(11L, be.st.captionTrack)
        tap("capTrack:12")
        rule.onNodeWithTag("capTrackEmpty").assertExists()
        assertTrue("choosing shows or hides nothing", be.fake.log.isEmpty())
    }

    @Test fun theEyeShowsTheTrackWithoutChoosingOrOpeningIt() {
        val be = backend()
        project(be)
        tap("capTrackEye:11")
        assertEquals(listOf("trackvisible 11 true"), be.fake.log)
        assertEquals(10L, be.st.captionTrack)
        rule.onNodeWithTag("caption:row:1").assertExists()
        gone("caption:row:3")
    }

    @Test fun deletingSaysTheNameAndTheLinesAndPassesThemOn() {
        val be = backend()
        project(be)
        tap("capTrackMore:10")
        tap("capTrackDelete")
        rule.onNodeWithText(Str.t(R.string.captiontracks_delete_title, "Svenska")).assertExists()
        rule.onNodeWithTag("capTrackDeleteBody").assertTextEquals(Str.p(R.plurals.captiontracks_delete_body, 2, 2))
        tap("capTrackDeleteCancel")
        assertTrue(be.deleted.isEmpty())
        tap("capTrackMore:10")
        tap("capTrackDelete")
        tap("capTrackDeleteConfirm")
        assertEquals(listOf(Triple(10L, "Svenska", 2)), be.deleted)
        gone("capTrack:10")
        gone("capTrackDeleteConfirm")
    }

    @Test fun theLastTrackDeletedLeavesTheWaysToMakeCaptions() {
        val be = backend().apply { list = list.take(1) }
        project(be)
        tap("capTrackMore:10"); tap("capTrackDelete"); tap("capTrackDeleteConfirm")
        rule.onNodeWithText(Str.t(R.string.titleui_caps_none)).assertExists()
        tap("capTrackNew")
        assertEquals("newtrack Undertexter 1", be.fake.log.single())
    }

    @Test fun theTracksDialogChoosesInWriteAndKeepsATrackWithUnsavedText() {
        val be = backend()
        val notices = ArrayList<String>()
        be.st.onNotice = { notices += it }
        openCaptionWrite(be.st, 1, keyboard = false)
        show { CaptionTracksDialog(be.st, be) {} }
        rule.onNodeWithTag("capTrack:10").assertIsSelected()
        be.st.captionWrite.unfinished = 1
        tap("capTrackMore:10")
        tap("capTrackDelete")
        gone("capTrackDeleteConfirm")
        assertEquals(listOf(Str.t(R.string.caption_write_finish)), notices)
        be.st.captionWrite.unfinished = null
        tap("capTrack:11")
        assertEquals(3L, be.st.selectedCaption)
        rule.onNodeWithTag("capTrack:11").assertIsSelected()
    }

    @Test fun simpleModeHasTheVisibleTracksLinesAndNoTracksToManage() {
        val be = backend().apply { st.simple = true }
        project(be)
        rule.onNodeWithTag("caption:row:1").assertExists()
        rule.onNodeWithTag("capOtherTracks").assertExists()
        for (t in listOf("capTrack:10", "capTrackEye:10", "capTrackMore:10", "capTrackNew", "capRemoveEmpty")) gone(t)
    }
}
