package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class TimelineIndexTest {
    private fun clip(i: Int) = Clip(i.toLong(), "C$i", ClipKind.VIDEO, 0, i.toFloat(), 1f, 0f, 1f, 0)

    @Test fun disposingAnOldEditorLeavesItsReplacementAttached() {
        val old = EditorState()
        val current = EditorState()
        val grades = GradeState()
        McpBridge.attach(old, AppUi(), null)
        McpBridge.attach(current, AppUi(), null)
        McpBridge.gradeState = grades
        McpBridge.gradesOf = { grades.grades.toMap() }
        McpBridge.detach(old)
        assertSame(grades, McpBridge.gradeState)
        McpBridge.detach(current)
        assertNull(McpBridge.gradeState)
        assertNull(McpBridge.gradesOf)
    }

    @Test fun codecRecoveryIsBoundedAndDoesNotMaskOtherFailures() {
        val retry = se.gendut.klipp.engine.CodecRetry()
        val code = androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED
        assertFalse(retry.take(code, java.io.IOException()))
        assertFalse(retry.take(androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, IllegalStateException()))
        assertTrue(retry.take(code, IllegalStateException()))
        assertFalse(retry.take(code, IllegalStateException()))
        retry.reset()
        assertTrue(retry.take(code, IllegalStateException()))
    }

    @Test fun previewHintOnlySuggestsAnActualReduction() {
        assertEquals(1080, lowerPreviewShort(2160, 0))
        assertEquals(1080, lowerPreviewShort(2160, 1440))
        assertEquals(720, lowerPreviewShort(2160, 1080))
        assertEquals(720, lowerPreviewShort(1080, 0))
        assertNull(lowerPreviewShort(2160, 720))
        assertNull(lowerPreviewShort(540, 1080))
    }

    @Test fun drawingReusesIndexesUntilEdited() {
        val state = EditorState((0 until 500).map(::clip).reversed())
        val cuts = state.bareVideoCuts
        val index = state.clipsById
        assertEquals(499, cuts.size)
        state.playhead = 20f
        state.selected = 20L
        assertSame(index, state.clipsById)
        assertSame(cuts, state.bareVideoCuts)
        state.removing.add(1L)
        assertEquals(497, state.cutPairs().size)
        state.removing.clear()
        state.commit(listOf(clip(1), clip(3)))
        assertFalse(state.hasBareVideoCut())
        assertNull(state.clipsById[2L])
    }

    @Test fun transitionsOnOtherTracksAndFadesDoNotHideEditPoints() {
        val state = EditorState((0..4).map(::clip))
        val t = UiTransition(1L, 0, 0f, 1f)
        state.transitions = listOf(t.copy(cut = 3.019f), t.copy(id = 2L, cut = 0.981f),
            t.copy(id = 3L, track = 1, cut = 2f), t.copy(id = 4L, anchor = 1, cut = 4f))
        assertEquals(listOf(2L,4L), state.bareVideoCuts.map { it.second.id })
        state.transitions = emptyList()
        assertEquals(4, state.bareVideoCuts.size)
    }

    @Test fun previewReplacesOnlyItsOwnTransition() {
        val t = UiTransition(1L, 0, 0f, 1f, to = 4L)
        assertEquals(0f, fadeReach(listOf(t), t.copy(to = 3L), 4L, true), 0f)
        assertEquals(2f, fadeReach(listOf(t), t.copy(end = 2f), 4L, true), 0f)
    }
}
