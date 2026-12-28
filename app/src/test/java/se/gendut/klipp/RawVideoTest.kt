package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

    /** F116: a develop narrower than 1280 (a 1920 source's half-size quick develop, a small source) gets its size. */
    @Test fun developsBelow1280HaveSizes() {
        val half = se.gendut.klipp.engine.McrawConvert.sizeCandidates(960, 540)
        assertEquals(Triple(960, 540, true), half.first())
        assertEquals(Triple(3840, 2160, true), se.gendut.klipp.engine.McrawConvert.sizeCandidates(3840, 2160).first())
        // narrower each time, down to 320 (or the size itself when smaller), never a side of 0
        val small = se.gendut.klipp.engine.McrawConvert.sizeCandidates(1000, 750)
        assertEquals(listOf(1000, 992, 744, 736, 488, 480), small.map { it.first })
        assertEquals(Triple(240, 180, true), se.gendut.klipp.engine.McrawConvert.sizeCandidates(240, 180).first())
        assertEquals(true, se.gendut.klipp.engine.McrawConvert.sizeCandidates(240, 180).all { it.first > 0 && it.second > 0 })
    }

    /** F114: a kind chosen whose files went (or whose chips went: one kind left) filters nothing. */
    @Test fun aKindThatIsGoneFiltersNothing() {
        assertEquals(RawKind.DNG, rawKindShown(RawKind.DNG, listOf(RawKind.MCRAW, RawKind.DNG)))
        assertNull(rawKindShown(RawKind.DNG, listOf(RawKind.MCRAW, RawKind.CRAW)))
        assertNull(rawKindShown(RawKind.DNG, listOf(RawKind.DNG)))
        assertNull(rawKindShown(null, listOf(RawKind.MCRAW, RawKind.DNG)))
    }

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
        assertEquals(listOf(1, 2, 2, 0), DngSeq.frameOrder(names, 30.0))
        // a gap of more than a second's worth is another take: nothing is repeated over it
        assertEquals(listOf(0, 1), DngSeq.frameOrder(listOf("A_0001.dng", "A_0100.dng"), 30.0))
        // names without numbers go by name
        assertEquals(listOf(1, 0), DngSeq.frameOrder(listOf("b.dng", "a.dng"), 30.0))
    }

    /**
     * A15-F18: a recorder that dropped sound blocks – the blocks after the gap stay at their own times, silence in the
     * gap (joined end to end, the sound ran early from there on); a few ms off is no gap, an overlap is cut.
     */
    @Test fun rawSoundBlocksKeepTheirTimes() {
        val rate = 48_000
        val ch = 2
        fun block(v: Int, frames: Int) = ShortArray(frames * ch) { v.toShort() }
        fun place(vararg b: Pair<Long, ShortArray>) = se.gendut.klipp.engine.RawSound.place(
            b.flatMap { it.second.toList() }.toShortArray(), b.flatMap { listOf(it.first, it.second.size.toLong()) }.toLongArray(), rate, ch)
        // 10 ms blocks at 0 and 10 ms, the one at 20 ms dropped, then 30 ms and 42 ms (2 ms off: follows straight on)
        val t0 = 5_000_000_000L
        val out = place(t0 to block(1, 480), t0 + 10_000_000 to block(2, 480), t0 + 30_000_000 to block(3, 480), t0 + 42_000_000 to block(4, 480))
        fun at(o: ShortArray, ms: Int) = o[ms * 48 * ch].toInt()
        assertEquals(2400 * ch, out.size)
        assertEquals(listOf(1, 2, 0, 3, 4), listOf(5, 15, 25, 35, 45).map { at(out, it) })
        // an overlap of 7 ms: those frames of the later block are cut, the rest follows
        val over = place(t0 to block(1, 480), t0 + 3_000_000 to block(2, 480))
        assertEquals(624 * ch, over.size)
        assertEquals(2, at(over, 12))
        // blocks without times (an old MotionCam file: -1): joined as they come
        assertEquals(960 * ch, place(-1L to block(1, 480), -1L to block(2, 480)).size)
    }

    /** A15-F22: "a second's worth" at the take's own rate – a fixed 60 frames was half a second at 120 fps, 2.5 s at 24. */
    @Test fun aDngGapIsFilledUpToASecondAtTheTakesRate() {
        fun take(vararg runs: IntRange) = runs.flatMap { r -> r.map { "RAW_" + it.toString().padStart(5, '0') + ".dng" } }
        // 70 frames dropped at 120 fps (0.6 s): repeated, the clip keeps its length
        val fast = DngSeq.frameOrder(take(1..10, 81..90), 120.0)
        assertEquals(90, fast.size)
        assertEquals(9, fast[79])
        // 50 frames missing at 24 fps (2 s): another take, nothing repeated over it
        assertEquals(20, DngSeq.frameOrder(take(1..10, 61..70), 24.0).size)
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

    @Test fun theRawImportDialogAsksTheDevelopAndKeepsIt() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        McrawFolder.setHigh(ctx, false)
        var imported = 0
        rule.setContent { RawImportDialog(2, onClose = {}) { imported++ } }
        rule.onNodeWithText("2 RAW-klipp framkallas", substring = true).assertIsDisplayed()
        // the same four choices for every RAW format
        for (tag in listOf("rawImport:log", "rawImport:ei", "rawImport:quality", "rawImport:quick")) rule.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("rawImport:quality").performScrollTo().performClick()
        rule.onNodeWithText("Hög", substring = true).performClick()
        rule.onNodeWithTag("rawImport:go").performClick()
        assertEquals(1, imported)
        // kept for the next import (and the CPU develop of an RGB-cell CRAW)
        assertEquals(true, McrawFolder.high(ctx))
        assertEquals(true, McrawFolder.crawSettings(ctx).high)
    }

    @Test fun aHighQualityDevelopIsAFileOfItsOwnButItsQuickDevelopIsNot() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val src = Uri.parse("content://raw/take.mcraw")
        val std = se.gendut.klipp.engine.McrawStore.fileFor(ctx, src, "take.mcraw", 800)
        val hq = se.gendut.klipp.engine.McrawStore.fileFor(ctx, src, "take.mcraw", 800, high = true)
        assert(std.name != hq.name && hq.name.contains("_hq"))
        assertEquals(se.gendut.klipp.engine.McrawStore.fileFor(ctx, src, "take.mcraw", 800, draft = true).name,
            se.gendut.klipp.engine.McrawStore.fileFor(ctx, src, "take.mcraw", 800, draft = true, high = true).name)
    }

    @Test fun withoutSourcesTheRawTabSaysWhatToAdd() {
        rule.setContent { Column { RawPanel(emptyList(), PickSort.NEWEST, 0, {}) {} } }
        rule.onNodeWithTag("raw:addFirst").assertIsDisplayed()
        rule.onNodeWithText("Lägg till mapparna din RAW-video spelas in i", substring = true).assertIsDisplayed()
    }

    /** A phone without a folder picker: the page says so (the tap took the app down). */
    @Test fun withoutAFolderPickerTheRawTabSaysSo() {
        val none = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I,
                                             options: androidx.core.app.ActivityOptionsCompat?) { throw android.content.ActivityNotFoundException() }
            }
        }
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides none) {
                Column { RawPanel(emptyList(), PickSort.NEWEST, 0, {}) {} }
            }
        }
        rule.onNodeWithTag("raw:noPicker").assertDoesNotExist()
        rule.onNodeWithTag("raw:addFirst").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("raw:noPicker").assertIsDisplayed()
    }
}
