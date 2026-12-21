package se.gendut.klipp

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PreviewSizeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun projectsDoNotInheritEachOthersSizesOrGlobalPreferences() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tall = 9f / 16
        val a = monitorKey("A", tall)
        val b = monitorKey("B", tall)
        AppPrefs.setMonitorHeightFor(ctx, monitorKey(null, tall), 390f)
        AppPrefs.setLandscapeSplit(ctx, 0.72f)
        assertEquals(0f, AppPrefs.monitorHeightFor(ctx, a), 0f)
        AppPrefs.setMonitorHeightFor(ctx, a, 249f)
        AppPrefs.setLandscapeSplit(ctx, 0.61f, "A")
        assertEquals(0f, AppPrefs.monitorHeightFor(ctx, b), 0f)
        assertEquals(0f, AppPrefs.monitorHeightFor(ctx, monitorKey("A", 16f / 9)), 0f)
        assertEquals(0.46f, AppPrefs.landscapeSplit(ctx, "B"), 0f)
        AppPrefs.setMonitorHeightFor(ctx, b, 300f)
        assertEquals(249f, AppPrefs.monitorHeightFor(ctx, monitorKey("A", tall)), 0f)
        assertEquals(0.61f, AppPrefs.landscapeSplit(ctx, "A"), 0f)
        AppPrefs.setLandscapeSplit(ctx, AppPrefs.LANDSCAPE_SPLIT, "A")
        assertEquals(0.46f, AppPrefs.landscapeSplit(ctx, "A"), 0f)
        assertEquals(300f, AppPrefs.monitorHeightFor(ctx, b), 0f)
    }

    @Test fun defaultsFitWideFootageAndReserveControlsForTallFootage() {
        assertEquals(231.19f, defaultPreviewHeight(411.dp, 891.dp, 16f / 9).value, 0.01f)
        assertEquals(267.3f, defaultPreviewHeight(411.dp, 891.dp, 9f / 16).value, 0.01f)
    }

    @Test fun pictureDividerResizesAndDoubleTapRestores() {
        val st = EditorState().apply { props = FakeProps(); selected = 1L; inspecting = true; inspectGroup = GROUP_PICTURE }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        fun height() = rule.onNodeWithTag("monitorArea").fetchSemanticsNode().boundsInRoot.height
        val handle = rule.onNodeWithTag("monitorHandle")
        handle.assertHeightIsEqualTo(28.dp)
        val before = height()
        handle.performTouchInput { swipe(center, center.copy(y = center.y + 180f), 500) }
        rule.waitForIdle()
        assertTrue(height() > before + 50f)
        handle.performTouchInput { doubleClick() }
        rule.waitForIdle()
        assertEquals(before, height(), 2f)
        rule.onNodeWithTag("properties").assertIsDisplayed()
    }

    @Test fun onePlusPortraitKeepsTransportBesideEveryAllowedHeight() {
        val limits = previewLimits(360.dp, 792.dp, 672.dp, 50.dp, 9f / 16, true, true, true)
        assertTrue(limits.beside)
        assertTrue(limits.max > 240.dp)
        for (h in 120..limits.max.value.toInt()) {
            val picture = h.dp + 50.dp + EDIT_ROW_H
            assertTrue(sideRoom(344.dp, picture - 4.dp, 9f / 16) >= SIDE_TRANSPORT_MIN)
            assertTrue(672.dp - picture - 28.dp >= 258.dp)
        }
    }

    @Test fun widePictureStopsAtFullWidth() {
        val limits = previewLimits(360.dp, 792.dp, 672.dp, 50.dp, 16f / 9, true, true, true)
        assertFalse(limits.beside)
        assertEquals(197.5f, limits.max.value, 0.01f)
    }

    @Test fun narrowerMarginsKeepPlaybackBelowThroughout() {
        val limits = previewLimits(360.dp, 792.dp, 672.dp, 50.dp, 0.9f, true, true, true)
        assertFalse(limits.beside)
        assertTrue(limits.max >= 120.dp)
        assertFalse(previewLimits(360.dp, 792.dp, 672.dp, 50.dp, 0.56f, true, false, true).beside)
    }

    @Test fun landscapeReservesTheToolColumnWithinSafeArea() {
        for (w in listOf(720, 744, 800, 900, 1200)) {
            val split = maxEditorSplit(w.dp, 0.46f)
            assertTrue(split in 0.46f..0.75f)
            assertTrue((w - 14) * (1f - split) >= 339.99f)
        }
        assertEquals(0.46f, maxEditorSplit(600.dp, 0.46f), 0f)
    }
}
