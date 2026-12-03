package se.gendut.klipp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ClipCopy
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.ClipboardInfo
import se.gendut.klipp.engine.CopiedClip
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.PasteWhat
import se.gendut.klipp.engine.TextSnap

/**
 * Copy and paste of timeline clips, and Paste attributes: the engine holds the clips, the app what it keeps per clip
 * beside it (the grade with its key, mask, blend and crop).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ClipCopyTest {
    @get:Rule val rule = createComposeRule()

    private fun clip(id: Long, item: Long, start: Double, dur: Double, srcIn: Double, text: Boolean = false, afx: List<AfxSnap> = emptyList()) =
        ClipSnap(id, item, "c$id", start, dur, srcIn, 1.0, null, text = if (text) TextSnap("T", 60.0, null, null) else null, afx = afx)

    @Test fun aPastedClipAndItsSoundAreToldApart() {
        // a clip (V1) and its linked sound (A1): the same file, time and stretch – only their kind differs
        val copied = listOf(CopiedClip(clip(1, 7, 10.0, 3.0, 2.0), true, 0), CopiedClip(clip(2, 7, 10.0, 3.0, 2.0), false, 0), CopiedClip(clip(3, 8, 11.0, 2.0, 0.0, text = true), true, 2))
        // pasted at 20 s: the copies, and the piece of a clip the paste cut (a new id too)
        val fresh = listOf(CopiedClip(clip(22, 7, 20.0, 3.0, 2.0), false, 0), CopiedClip(clip(21, 7, 20.0, 3.0, 2.0), true, 0),
            CopiedClip(clip(23, 8, 21.0, 2.0, 0.0, text = true), true, 2), CopiedClip(clip(24, 9, 23.0, 4.0, 5.0), true, 0))
        assertEquals(mapOf(21L to 1L, 22L to 2L, 23L to 3L), ClipCopy.originals(copied, fresh, 20.0))
        assertEquals(emptyMap<Long, Long>(), ClipCopy.originals(emptyList(), fresh, 20.0))
    }

    @Test fun twoCopiesOfOneClipOnTwoTracksGoToTheirOwnTracks() {
        // the same stretch of a file copied from V1 and from V2 at the same time: each copy is its own track's
        val copied = listOf(CopiedClip(clip(1, 7, 5.0, 2.0, 1.0), true, 0), CopiedClip(clip(2, 7, 5.0, 2.0, 1.0), true, 1))
        val fresh = listOf(CopiedClip(clip(12, 7, 9.0, 2.0, 1.0), true, 1), CopiedClip(clip(11, 7, 9.0, 2.0, 1.0), true, 0))
        assertEquals(mapOf(12L to 2L, 11L to 1L), ClipCopy.originals(copied, fresh, 9.0))
    }

    @Test fun whatTheClipboardOffers() {
        val fx = listOf(AfxSnap(0, "eq", true, emptyMap()))
        val both = ClipCopy.info(listOf(CopiedClip(clip(1, 7, 10.0, 3.0, 2.0), true, 0), CopiedClip(clip(2, 7, 10.0, 3.0, 2.0, afx = fx), false, 0)))
        assertEquals(ClipboardInfo(2, picture = true, title = false, sound = true, soundFx = true), both)
        assertEquals(PasteWhat(motion = true, opacity = true, color = true, picture = true, volume = true, soundFx = true), both.offers)
        // a title: where it sits and its opacity, no colour; a sound without effects: its volume
        assertEquals(PasteWhat(motion = true, opacity = true), ClipCopy.info(listOf(CopiedClip(clip(3, 8, 1.0, 2.0, 0.0, text = true), true, 2))).offers)
        assertEquals(PasteWhat(volume = true), ClipCopy.info(listOf(CopiedClip(clip(2, 7, 10.0, 3.0, 2.0), false, 1))).offers)
        // the clip the settings are read from: the lowest track's earliest of its kind
        val many = listOf(CopiedClip(clip(5, 7, 8.0, 1.0, 0.0), true, 1), CopiedClip(clip(6, 7, 9.0, 1.0, 0.0), true, 0), CopiedClip(clip(7, 7, 12.0, 1.0, 0.0), true, 0))
        assertEquals(6L, ClipCopy.sourceOf(many, video = true)!!.clip.id)
        assertNull(ClipCopy.sourceOf(many, video = false))
        assertFalse(PasteWhat().any)
    }

    @Test fun theGradesPartsGoWhereTheyAreAskedFor() {
        val src = ClipGrade(listOf(GradeNode(1, sat = 0.2f)), layer = LayerFx(blend = BlendMode.SCREEN))
        val target = ClipGrade(listOf(GradeNode(1, contrast = 1.4f)), layer = LayerFx(blend = BlendMode.MULTIPLY))
        // colour only: the nodes, the receiving clip's own layer kept
        val color = ClipCopy.grade(src, target, PasteWhat(color = true))
        assertEquals(0.2f, color.nodes[0].sat, 0f); assertEquals(BlendMode.MULTIPLY, color.layer!!.blend)
        // picture effects only: the layer, the receiving clip's own nodes kept
        val pic = ClipCopy.grade(src, target, PasteWhat(picture = true))
        assertEquals(1.4f, pic.nodes[0].contrast, 0f); assertEquals(BlendMode.SCREEN, pic.layer!!.blend)
        val both = ClipCopy.grade(src, target, PasteWhat(color = true, picture = true))
        assertEquals(0.2f, both.nodes[0].sat, 0f); assertEquals(BlendMode.SCREEN, both.layer!!.blend)
        assertEquals(target, ClipCopy.grade(src, target, PasteWhat(motion = true, volume = true)))
    }

    // ------------------------------------------------------------------ the dock

    private class Asked { val copies = ArrayList<List<Long>>(); val pastes = ArrayList<Pair<Float, Boolean>>(); val attrs = ArrayList<Pair<List<Long>, PasteWhat>>(); var toSource = 0 }

    private fun open(st: EditorState): Asked {
        val a = Asked()
        st.props = FakeProps()
        st.onCopyToSource = { a.toSource++ }
        st.onCopyClips = { a.copies += it.toList() }
        st.onPasteClips = { at, insert -> a.pastes += at to insert }
        st.onPasteAttributes = { ids, what -> a.attrs += ids.toList() to what }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        return a
    }

    private val picture = ClipboardInfo(1, picture = true, title = false, sound = false, soundFx = false)

    @Test fun aClipsCopyItemHoldsCopyThePastesAndTheSource() {
        val st = EditorState().apply { playhead = 3f; selected = 1L }
        val a = open(st)
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        // nothing copied yet: the pastes are there, dimmed
        rule.onNodeWithTag("copy:attributes").assertIsNotEnabled()
        rule.onNodeWithTag("copy:paste").assertIsNotEnabled()
        rule.onNodeWithTag("copy:insert").assertIsNotEnabled()
        rule.onNodeWithTag("copy:source").assertIsEnabled()
        rule.onNodeWithTag("copy:copy").performClick(); rule.waitForIdle()
        assertEquals(1, a.copies.size); assertTrue(1L in a.copies[0])
        // copied: Paste at the playhead, over or pushed in
        st.clipboard = picture
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("copy:paste").assertIsEnabled().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("copy:insert").performClick(); rule.waitForIdle()
        assertEquals(listOf(3f to false, 3f to true), a.pastes)
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("copy:source").performClick(); rule.waitForIdle()
        assertEquals(1, a.toSource)
    }

    @Test fun pasteIsInTheDockWhenNothingIsSelected() {
        val st = EditorState().apply { playhead = 5f; onAddAction = {} }
        val a = open(st)
        rule.onNodeWithTag("add:paste").assertDoesNotExist()
        st.clipboard = picture
        rule.waitForIdle()
        // six share the dock, each wide enough to press
        val dock = rule.onNodeWithTag("dock").getUnclippedBoundsInRoot()
        for (tag in listOf("add:paste", "add:media", "add:sound", "add:title", "add:captions", "add:voice")) {
            val b = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag inside the dock and wide enough (${b.right - b.left})", b.left >= dock.left && b.right <= dock.right && b.right - b.left >= 40.dp)
        }
        rule.onNodeWithTag("add:paste").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("paste:insert").performClick(); rule.waitForIdle()
        assertEquals(listOf(5f to true), a.pastes)
    }

    @Test fun pasteAttributesAsksWhichAndLeavesOutWhatIsNotCopied() {
        val st = EditorState().apply { playhead = 3f; selected = 1L; clipboard = picture }
        val a = open(st)
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("copy:attributes").performClick(); rule.waitForIdle()
        // a picture was copied: no sound to take
        for (tag in listOf("attr:motion", "attr:opacity", "attr:color", "attr:picture")) rule.onNodeWithTag(tag).assertIsDisplayed()
        rule.onNodeWithTag("attr:volume").assertDoesNotExist(); rule.onNodeWithTag("attr:soundfx").assertDoesNotExist()
        rule.onNodeWithTag("attr:color").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("attr:paste").performClick(); rule.waitForIdle()
        assertEquals(1, a.attrs.size)
        assertTrue(1L in a.attrs[0].first)
        assertEquals(PasteWhat(motion = true, opacity = true, color = false, picture = true), a.attrs[0].second)
        rule.onNodeWithTag("attr:paste").assertDoesNotExist()
    }

    @Test fun aGroupIsCopiedWholeAndItsRowStillHoldsSix() {
        val st = EditorState().apply { playhead = 3f }
        val a = open(st)
        val ids = st.clips.filter { it.kind == ClipKind.VIDEO }.take(2).map { it.id }.toSet()
        rule.runOnUiThread { st.lassoSelect(ids) }
        rule.waitForIdle()
        val dock = rule.onNodeWithTag("dock").getUnclippedBoundsInRoot()
        for (tag in listOf("multi:delete", "multi:ripple", "ctx:copy", "multi:label", "multi:more")) {
            val b = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag inside the dock and wide enough (${b.right - b.left})", b.left >= dock.left && b.right <= dock.right && b.right - b.left >= 40.dp)
        }
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("copy:copy").performClick(); rule.waitForIdle()
        assertTrue(a.copies.single().containsAll(ids))
        // on/off and syncing by the sound moved behind More
        rule.onNodeWithTag("multi:more").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("multi:power").assertIsDisplayed()
        rule.onNodeWithTag("syncAudio").assertIsDisplayed()
    }

    @Test fun theMagneticTimelineKeepsToOpeningInTheSource() {
        val st = EditorState().apply { playhead = 3f; selected = 1L }
        val a = open(st)
        rule.runOnUiThread { st.magnetic = true }
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:copy").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("copy:copy").assertDoesNotExist()
        assertEquals(1, a.toSource)
    }
}
