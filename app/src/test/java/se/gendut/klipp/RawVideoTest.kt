package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.DngSeq
import se.gendut.klipp.engine.RawKind

/** RAW video: which files are which kind, the order of a DNG folder's frames, the RAW tab's sort and its first view. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv")
class RawVideoTest {
    @get:Rule val rule = createComposeRule()

    @Test fun eachRawFileIsKnownByItsName() {
        assertEquals(RawKind.MCRAW, RawKind.ofName("261025_205451_VIDEO_24mm.mcraw"))
        assertEquals(RawKind.RRAW, RawKind.ofName("RAWR_0001.RRAW"))
        assertEquals(RawKind.CRAW, RawKind.ofName("take.CRAW"))
        // a folder of DNGs has no extension: found by its contents, not its name; other files are no RAW video
        assertNull(RawKind.ofName("RAW_20261203_0001"))
        assertNull(RawKind.ofName("clip.mp4"))
        assertNull(RawKind.ofName("frame.dng"))
    }

    @Test fun aDroppedDngFrameRepeatsTheOneBeforeIt() {
        // the files listed in any order; frame 3 was dropped: frame 2 is shown twice, so the clip keeps its length
        val names = listOf("RAW_00004.dng", "RAW_00001.dng", "RAW_00002.dng")
        assertEquals(listOf(1, 2, 2, 0), DngSeq.frameOrder(names))
        // a gap of more than a second's worth is another take: nothing is repeated over it
        assertEquals(listOf(0, 1), DngSeq.frameOrder(listOf("A_0001.dng", "A_0100.dng")))
        // names without numbers go by name
        assertEquals(listOf(1, 0), DngSeq.frameOrder(listOf("b.dng", "a.dng")))
    }

    @Test fun theRawTabSortsItsClips() {
        fun f(name: String, time: Long, bytes: Long) = RawSources.File(Uri.parse("content://raw/$name"), name, bytes, time, RawKind.MCRAW)
        val l = listOf(f("b.mcraw", 2, 500), f("A.rraw", 3, 900), f("c", 1, 100))
        fun names(s: PickSort) = RawSources.sorted(l, s).map { it.name }
        assertEquals(listOf("A.rraw", "b.mcraw", "c"), names(PickSort.NEWEST))
        assertEquals(listOf("c", "b.mcraw", "A.rraw"), names(PickSort.OLDEST))
        assertEquals(listOf("A.rraw", "b.mcraw", "c"), names(PickSort.NAME))
        assertEquals(listOf("A.rraw", "b.mcraw", "c"), names(PickSort.LARGEST))
    }

    @Test fun aCrawTakeOnTheCpuGetsTheRawTabsSettings() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        // no settings dialog of its own: the RAW tab's EI, and its log when the CPU develop makes that one
        McrawFolder.setEi(ctx, 1600); McrawFolder.setOut(ctx, se.gendut.klipp.engine.OpenDrt.Input.SLOG3.key)
        assertEquals(se.gendut.klipp.engine.CrawSettings(se.gendut.klipp.engine.OpenDrt.Input.SLOG3, 1600), McrawFolder.crawSettings(ctx))
        // a log it can't make: DaVinci Intermediate
        McrawFolder.setOut(ctx, se.gendut.klipp.engine.OpenDrt.Input.LOGC3.key)
        assertEquals(se.gendut.klipp.engine.OpenDrt.Input.DI, McrawFolder.crawSettings(ctx).log)
    }

    @Test fun withoutSourcesTheRawTabSaysWhatToAdd() {
        rule.setContent { Column { RawPanel(emptyList(), PickSort.NEWEST, 0, {}) {} } }
        rule.onNodeWithTag("raw:addFirst").assertIsDisplayed()
        rule.onNodeWithText("Lägg till mapparna din RAW-video spelas in i", substring = true).assertIsDisplayed()
    }
}
