package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.EncoderInfo
import se.gendut.klipp.engine.ExportPlan
import se.gendut.klipp.engine.ExportPlan.Kind
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.Support

/** The export plan: what is made from the chosen settings, what is refused and what is only a warning. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ExportPlanTest {
    @get:Rule val rule = createComposeRule()

    private val H264 = MimeTypes.VIDEO_H264
    private val HEVC = MimeTypes.VIDEO_H265
    private val AV1 = MimeTypes.VIDEO_AV1

    /** A phone: the largest short side per codec, which codecs make 10-bit, HDR, and what it can't tell. */
    private class Fake(
        val maxShort: Map<String, Int>,
        val ten: Set<String> = emptySet(),
        override val hdr: Support = Support.NO,
        val unknown: Set<String> = emptySet(),
        val maxFps: Double = 240.0,
        override val dolbyVision: Support = Support.NO,
        /** PQ kept (null: as [hdr]) – a phone may encode HLG but not PQ. */
        val pq: Support? = null,
    ) : EncoderInfo {
        override fun keeps(pq: Boolean): Support = if (pq) this.pq ?: hdr else hdr
        override val codecs: List<String> get() = maxShort.keys.toList()
        override fun size(mime: String, w: Int, h: Int): Support = when {
            mime in unknown -> Support.UNKNOWN
            minOf(w, h) <= (maxShort[mime] ?: 0) -> Support.YES
            else -> Support.NO
        }
        override fun rate(mime: String, w: Int, h: Int, fps: Double) = if (fps <= maxFps) Support.YES else Support.NO
        override fun supportsMain10Size(mime: String, w: Int, h: Int) =
            tenBit(mime) == Support.YES && size(mime, w, h) == Support.YES
        override fun tenBit(mime: String) = if (mime in ten) Support.YES else Support.NO
    }

    private fun plan(s: ExportSettings, caps: EncoderInfo, anyHdr: Boolean = false, anyTen: Boolean? = false, graded: Boolean = false) =
        ExportPlan.resolve(s, 3840, 2160, 30.0, anyHdr, anyTen, graded, caps)

    /**
     * Keeping HDR is checked for the transfer the file keeps (review of 519): a phone with HLG but no PQ encoder keeps an
     * HLG export and says a PQ one becomes SDR – before, "either" passed and Media3 tone mapped the PQ one unasked.
     */
    @Test fun keepingHdrIsCheckedForTheTransferKept() {
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), ten = setOf(HEVC), hdr = Support.YES, pq = Support.NO)
        val s = ExportSettings(hdr = true, codec = HEVC)
        val hlg = ExportPlan.resolve(s, 3840, 2160, 30.0, true, true, false, caps, hdrPq = false)
        assertTrue(hlg.hdr)
        val pq = ExportPlan.resolve(s, 3840, 2160, 30.0, true, true, false, caps, hdrPq = true)
        assertFalse(pq.hdr)
        assertTrue(pq.warnings.any { it.kind == Kind.HDR_TO_SDR })
        // the HLG export from OpenDRT goes by the HLG encoder
        val noHlg = Fake(mapOf(H264 to 2160, HEVC to 2160), ten = setOf(HEVC), hdr = Support.NO, pq = Support.YES)
        assertFalse(ExportPlan.resolve(ExportSettings(hlg = true), 3840, 2160, 30.0, false, false, false, noHlg, hlgReady = true).hlg)
        assertTrue(ExportPlan.resolve(ExportSettings(hlg = true), 3840, 2160, 30.0, false, false, false, caps, hlgReady = true).hlg)
    }

    @Test fun anOrdinaryExportHasNothingToSay() {
        val p = plan(ExportSettings(height = 1080), Fake(mapOf(H264 to 2160, HEVC to 2160)))
        assertTrue(p.ok)
        assertTrue(p.warnings.isEmpty())
        assertEquals(H264, p.effective.codec)
        assertEquals(1920 to 1080, p.width to p.height)
    }

    @Test fun aSizeOnlyAnotherCodecCanMakeIsAWarningThatSwapsTheCodec() {
        val p = plan(ExportSettings(), Fake(mapOf(H264 to 1080, HEVC to 2160)))
        assertTrue(p.ok)
        assertEquals(HEVC, p.effective.codec)
        val w = p.warnings.single { it.kind == Kind.SIZE_OTHER_CODEC }
        assertEquals(HEVC, w.fix?.codec)
    }

    @Test fun aSizeNoCodecCanMakeIsRefused() {
        val p = plan(ExportSettings(), Fake(mapOf(H264 to 1080, HEVC to 1080)))
        assertFalse(p.ok)
        assertEquals(Kind.SIZE_NONE, p.errors.single().kind)
    }

    @Test fun cantTellIsNeverANo() {
        val p = plan(ExportSettings(), Fake(mapOf(H264 to 0), unknown = setOf(H264)))
        assertTrue(p.ok)
        assertEquals(Kind.SIZE_UNKNOWN, p.warnings.single().kind)
        assertEquals(H264, p.effective.codec)
        // a no for the chosen codec, can't tell for another: that one is tried
        val q = plan(ExportSettings(), Fake(mapOf(H264 to 1080, AV1 to 0), unknown = setOf(AV1)))
        assertTrue(q.ok)
        assertEquals(AV1, q.effective.codec)
    }

    @Test fun upscalingIsOnlyAWarning() {
        val p = ExportPlan.resolve(ExportSettings(height = 2160), 1920, 1080, 30.0, false, false, false, Fake(mapOf(H264 to 2160)))
        assertTrue(p.ok)
        assertEquals(Kind.UPSCALED, p.warnings.single().kind)
    }

    @Test fun tenBitIsMadeInHevcOrAv1OrNotAtAll() {
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160, AV1 to 2160), ten = setOf(AV1))
        val p = plan(ExportSettings(bitDepth = 10, height = 1080), caps)
        assertTrue(p.tenBit)
        assertEquals(AV1, p.effective.codec)
        // Auto follows the sources (not known yet: 8-bit in the plan)
        assertFalse(plan(ExportSettings(bitDepth = 0, height = 1080), caps, anyTen = null).tenBit)
        val auto = plan(ExportSettings(bitDepth = 0, height = 1080), caps, anyTen = true)
        assertTrue(auto.tenBit)
        assertEquals(AV1, auto.effective.codec)
        // no Main10 anywhere: 8-bit, said so
        val none = plan(ExportSettings(bitDepth = 10, height = 1080), Fake(mapOf(H264 to 2160, HEVC to 2160)))
        assertFalse(none.tenBit)
        assertEquals(H264, none.effective.codec)
        assertEquals(Kind.TEN_BIT_NONE, none.warnings.single().kind)
    }

    /** The default is SDR in H.264 with 8 bits whatever the sources are; HDR and HLG chosen on top are made as before. */
    @Test fun theDefaultStaysEightBitH264WithTenBitSources() {
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160, AV1 to 2160), ten = setOf(HEVC, AV1), hdr = Support.YES)
        for (hdrSource in listOf(false, true)) {
            val p = plan(ExportSettings(), caps, anyHdr = hdrSource, anyTen = true)
            assertEquals(H264, p.effective.codec)
            assertEquals(8, p.effective.bitDepth)
            assertFalse(p.tenBit || p.hdr || p.hlg)
            assertTrue(p.errors.isEmpty() && p.warnings.isEmpty())
        }
        assertEquals(se.gendut.klipp.engine.ExportPreset.COMPATIBLE, se.gendut.klipp.engine.ExportPreset.of(ExportSettings(), 1920, 1080, 30.0, caps))
        assertTrue(plan(ExportSettings(hdr = true), caps, anyHdr = true, anyTen = true).hdr)
        val hlg = ExportPlan.resolve(ExportSettings(hlg = true), 3840, 2160, 30.0, false, true, false, caps, hlgReady = true)
        assertTrue(hlg.hlg && hlg.tenBit)
        assertEquals(HEVC, hlg.effective.codec)
    }

    @Test fun hdrIsKeptOnlyWhenItCanBe() {
        val s = ExportSettings(hdr = true, height = 1080)
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), hdr = Support.YES)
        val p = plan(s, caps, anyHdr = true)
        assertTrue(p.hdr)
        assertEquals(HEVC, p.effective.codec)
        assertFalse("SDR sources", plan(s, caps, anyHdr = false).hdr)
        assertEquals(Kind.HDR_GRADED, plan(s, caps, anyHdr = true, graded = true).warnings.single().kind)
        assertEquals(Kind.HDR_TO_SDR, plan(s, Fake(mapOf(H264 to 2160)), anyHdr = true).warnings.single().kind)
    }

    /**
     * A15-F23: a freeze frame (an HDR clip's is tone-mapped to SDR) or a picture is never passed off as HDR – an HDR
     * export with one is made SDR and says why (Media3 refused the SDR picture in an HDR file mid-export).
     */
    @Test fun hdrWithAFreezeFrameOrAPictureIsMadeSdrAndSaysWhy() {
        val s = ExportSettings(hdr = true, height = 1080)
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), hdr = Support.YES)
        val p = ExportPlan.resolve(s, 3840, 2160, 30.0, true, false, false, caps, stills = true)
        assertFalse(p.hdr)
        assertEquals(Kind.HDR_STILLS, p.warnings.single().kind)
        assertTrue(ExportPlan.resolve(s, 3840, 2160, 30.0, true, false, false, caps, stills = false).hdr)
    }

    /**
     * SDR video in a timeline with HDR: Media3 can't take it into an HDR export (it stopped with "Video frame processing
     * error") – the export is SDR and says which clips (three named, then "…").
     */
    @Test fun hdrWithSdrVideoIsMadeSdrAndNamesTheClips() {
        val s = ExportSettings(hdr = true, height = 1080)
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), hdr = Support.YES)
        val p = ExportPlan.resolve(s, 3840, 2160, 30.0, true, false, false, caps, sdrVideo = listOf("a.mp4", "b.mp4"))
        assertFalse(p.hdr)
        assertEquals(Kind.HDR_SDR_VIDEO, p.warnings.single().kind)
        assertEquals("a.mp4, b.mp4", p.warnings.single().names)
        assertEquals("a, b, c, …", ExportPlan.clipList(listOf("a", "b", "c", "d")))
        assertTrue(ExportPlan.resolve(s, 3840, 2160, 30.0, true, false, false, caps, sdrVideo = emptyList()).hdr)
        // the options: HDR · keep can't be chosen, the clips are named, and the plan says the same
        var st by androidx.compose.runtime.mutableStateOf(s)
        val why = t(R.string.app_hdr_blocked_sdr_video, "a.mp4")
        rule.setContent { KlippTheme { ExportOptions(st, 1920, 1080, 30.0, hdrPossible = true, hdrBlocked = why, caps = caps, hdrSdrVideo = listOf("a.mp4")) { st = it } } }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:issue:HDR_SDR_VIDEO").assertExists()
        rule.onNodeWithTag("exp:issue:HDR_GRADED").assertDoesNotExist()
        rule.onNodeWithTag("expTab:2").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:hdr").assertIsNotEnabled()
        rule.onNodeWithTag("exp:sdr").assertIsSelected()
        rule.onAllNodesWithText(why).fetchSemanticsNodes().let { assertTrue("named: ${it.size}", it.isNotEmpty()) }
    }

    @Test fun hlgFromOpenDrtOnlyWhenTheGradeEndsInIt() {
        val s = ExportSettings(hlg = true, height = 1080, codec = H264)
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), hdr = Support.YES)
        val p = ExportPlan.resolve(s, 3840, 2160, 30.0, false, false, graded = true, caps = caps, hlgReady = true)
        assertTrue(p.hlg)
        assertTrue(p.tenBit)
        assertFalse(p.hdr)
        assertEquals(HEVC, p.effective.codec)
        assertTrue(p.warnings.isEmpty())
        // not every grade ends in OpenDRT, or no HDR encoder: SDR, with a warning
        val no = ExportPlan.resolve(s, 3840, 2160, 30.0, false, false, graded = true, caps = caps, hlgReady = false)
        assertFalse(no.hlg)
        assertFalse(no.effective.hlg)
        assertEquals(Kind.HLG_NOT_READY, no.warnings.first().kind)
        assertFalse(ExportPlan.resolve(s, 3840, 2160, 30.0, false, false, true, Fake(mapOf(H264 to 2160)), hlgReady = true).hlg)
    }

    /** F127: an imported 12 fps in a 30 fps project is listed (and so shown chosen), not shown as "Project". */
    @Test fun aSavedRateNotInTheListIsListed() {
        assertEquals(listOf(12.0, 23.976, 24.0, 25.0, 29.97), exportFpsChoices(30.0, 12.0))
        assertEquals(listOf(23.976, 24.0, 25.0, 29.97), exportFpsChoices(30.0, 24.0))
        assertEquals("above the project: never made, not listed", listOf(23.976, 24.0, 25.0, 29.97), exportFpsChoices(30.0, 48.0))
        assertEquals(listOf(23.976, 24.0, 25.0, 29.97), exportFpsChoices(30.0, 0.0))
    }

    /** F98: simple mode's Good goes straight through the preset – a saved HLG choice made it an HDR file. */
    @Test fun theEightBitPresetsAndGoodMakeSdrWhateverHlgWasSaved() {
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), hdr = Support.YES)
        val saved = ExportSettings(hlg = true, dolby = true, codec = HEVC, height = 1080)
        for (s in listOf(
            se.gendut.klipp.engine.ExportPreset.COMPATIBLE.apply(saved, 3840, 2160, 30.0, caps),
            se.gendut.klipp.engine.ExportPreset.SMALLER.apply(saved, 3840, 2160, 30.0, caps),
            SimpleQuality.GOOD.apply(saved, 3840, 2160, 30.0, caps),
        )) {
            assertFalse(s.hlg)
            val p = ExportPlan.resolve(s, 3840, 2160, 30.0, false, false, graded = true, caps = caps, hlgReady = true)
            assertFalse(p.hlg)
            assertFalse(p.hdr)
            assertFalse(p.tenBit)
        }
        // Best keeps it (10-bit HEVC), and HLG turned on over Good is custom, not Good
        assertTrue(SimpleQuality.BEST.apply(saved, 3840, 2160, 30.0, caps).hlg)
        val good = SimpleQuality.GOOD.apply(saved, 3840, 2160, 30.0, caps)
        val on = good.copy(hlg = true, codec = HEVC)
        assertEquals(null, SimpleQuality.of(on, se.gendut.klipp.engine.ExportPreset.of(on, 3840, 2160, 30.0, caps)))
        assertEquals(SimpleQuality.GOOD, SimpleQuality.of(good, se.gendut.klipp.engine.ExportPreset.of(good, 3840, 2160, 30.0, caps)))
    }

    @Test fun dolbyVisionIsNotOfferedForAnExportThatKeepsPq() {
        val DV = MimeTypes.VIDEO_DOLBY_VISION
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160, DV to 2160), hdr = Support.YES, dolbyVision = Support.YES)
        // the export keeps the first HDR clip's transfer; Dolby Vision 8.4 is HLG underneath, and the phone's encoder made
        // a plain HDR10 file from PQ while the dialog said Dolby Vision: it is HEVC, and said
        val pq = ExportPlan.resolve(ExportSettings(hdr = true, dolby = true, height = 1080), 3840, 2160, 30.0, true, false, false, caps, hdrPq = true)
        assertTrue(pq.hdr)
        assertFalse(pq.effective.dolby)
        assertEquals(HEVC, pq.effective.codec)
        assertEquals(Kind.DV_PQ, pq.warnings.single().kind)
        // HLG made from the grade is HLG whatever the clips are: Dolby Vision as before
        val hlg = ExportPlan.resolve(ExportSettings(hlg = true, dolby = true, height = 1080), 3840, 2160, 30.0, true, false, graded = true, caps = caps, hlgReady = true, hdrPq = true)
        assertTrue(hlg.effective.dolby)
        assertEquals(DV, hlg.effective.codec)
        // PQ kept without Dolby Vision asked for: nothing to say
        assertTrue(ExportPlan.resolve(ExportSettings(hdr = true, height = 1080), 3840, 2160, 30.0, true, false, false, caps, hdrPq = true).warnings.isEmpty())
    }

    @Test fun hdrChecksResolutionAndRateForBothOutputPaths() {
        val dv = MimeTypes.VIDEO_DOLBY_VISION
        val caps = Fake(mapOf(HEVC to 2160, dv to 1080), hdr = Support.YES,
            dolbyVision = Support.YES, maxFps = 30.0)
        for (keep in listOf(false, true)) {
            val s = ExportSettings(hlg = !keep, hdr = keep, dolby = true, height = 2160)
            val p = ExportPlan.resolve(s, 3840, 2160, 60.0, true, true, false, caps, hlgReady = true)
            assertTrue(p.errors.isEmpty())
            assertEquals(keep, p.hdr)
            assertEquals(!keep, p.hlg)
            assertFalse(p.effective.dolby)
            assertEquals(HEVC, p.effective.codec)
            assertEquals(setOf(Kind.DV_NONE, Kind.RATE_UNLISTED), p.warnings.map { it.kind }.toSet())
        }
    }

    @Test fun dolbyVisionIsEitherHdrFileOnAPhoneWithTheEncoder() {
        val DV = MimeTypes.VIDEO_DOLBY_VISION
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160, DV to 2160), hdr = Support.YES, dolbyVision = Support.YES)
        // HLG from the grade, as Dolby Vision 8.4: the same 10-bit HLG, the Dolby Vision encoder
        val hlg = ExportPlan.resolve(ExportSettings(hlg = true, dolby = true, height = 1080), 3840, 2160, 30.0, false, false, graded = true, caps = caps, hlgReady = true)
        assertTrue(hlg.hlg)
        assertTrue(hlg.tenBit)
        assertTrue(hlg.effective.dolby)
        assertEquals(DV, hlg.effective.codec)
        assertTrue(hlg.warnings.isEmpty())
        // the clips' own HDR, as Dolby Vision
        val keep = plan(ExportSettings(hdr = true, dolby = true, height = 1080), caps, anyHdr = true)
        assertTrue(keep.hdr)
        assertEquals(DV, keep.effective.codec)
        // no Dolby Vision encoder: the same HDR file in HEVC, and it is said
        val none = plan(ExportSettings(hdr = true, dolby = true, height = 1080), Fake(mapOf(H264 to 2160, HEVC to 2160), hdr = Support.YES), anyHdr = true)
        assertTrue(none.hdr)
        assertFalse(none.effective.dolby)
        assertEquals(HEVC, none.effective.codec)
        assertEquals(Kind.DV_NONE, none.warnings.single().kind)
        // an SDR file is never Dolby Vision, whatever was saved
        val sdr = plan(ExportSettings(dolby = true, height = 1080, codec = H264), caps)
        assertFalse(sdr.effective.dolby)
        assertEquals(H264, sdr.effective.codec)
        assertTrue(sdr.warnings.isEmpty())
        // the setting is kept with the project's export settings
        assertTrue(ExportSettings.fromJson(ExportSettings(dolby = true).toJson()).dolby)
    }

    @Test fun aRateTheEncoderDoesNotListIsAWarning() {
        val p = ExportPlan.resolve(ExportSettings(height = 1080), 1920, 1080, 120.0, false, false, false, Fake(mapOf(H264 to 2160), maxFps = 60.0))
        assertTrue(p.ok)
        assertEquals(Kind.RATE_UNLISTED, p.warnings.single().kind)
    }

    @Test fun theBitDepthHintFollowsTheCodec() {
        assertNull(ExportPlan.tenBitCodec(H264, Fake(mapOf(H264 to 2160))))
        assertEquals(HEVC, ExportPlan.tenBitCodec(H264, Fake(mapOf(H264 to 2160, HEVC to 2160), ten = setOf(HEVC))))
        assertEquals(AV1, ExportPlan.tenBitCodec(AV1, Fake(mapOf(AV1 to 2160, HEVC to 2160), ten = setOf(HEVC, AV1))))
    }

    private fun t(id: Int, vararg a: Any) = RuntimeEnvironment.getApplication().getString(id, *a)

    /**
     * The options show the plan's errors and warnings and offer the way out. (The dialog itself, which only adds the
     * name field and Export enabled = plan.ok, never goes idle under Robolectric – a text field in a dialog window.)
     */
    @Test fun theOptionsShowWhatCantBeMadeAndOfferAWayOut() {
        var caps by androidx.compose.runtime.mutableStateOf<EncoderInfo>(Fake(mapOf(H264 to 1080, HEVC to 1080)))
        var s by androidx.compose.runtime.mutableStateOf(ExportSettings())
        rule.setContent { KlippTheme { ExportOptions(s, 3840, 2160, 30.0, false, null, anyTenBit = false, caps = caps) { s = it } } }
        rule.waitForIdle()
        // 4K: no encoder can – said in red
        rule.onNodeWithTag("exp:issue:SIZE_NONE").assertExists()
        rule.onNodeWithText(t(R.string.exportplan_size_none, 3840, 2160)).assertExists()
        // a phone whose HEVC can: a warning with "Use HEVC"
        caps = Fake(mapOf(H264 to 1080, HEVC to 2160))
        rule.waitForIdle()
        rule.onNodeWithTag("exp:issue:SIZE_NONE").assertDoesNotExist()
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertExists()
        rule.onNodeWithText(t(R.string.exportplan_fix, "HEVC")).performClick()
        rule.waitForIdle()
        assertEquals(HEVC, s.codec)
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertDoesNotExist()
    }

    @Test fun changingTheCodecUpdatesTheBitDepthAtOnce() {
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), ten = setOf(HEVC))
        var s by androidx.compose.runtime.mutableStateOf(ExportSettings(codec = HEVC, height = 1080))
        rule.setContent { KlippTheme { ExportOptions(s, 1920, 1080, 30.0, false, null, caps = caps) { s = it } } }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:bits").performClick()
        rule.onNodeWithText(t(R.string.exportui_bits_main10)).assertExists()
        rule.onNodeWithTag("exp:bits:b0").performClick()
        // H.264: the hint says HEVC is used (it was remembered for good before)
        s = s.copy(codec = H264)
        rule.waitForIdle()
        rule.onNodeWithTag("exp:bits").performClick()
        rule.onNodeWithText(t(R.string.exportui_bits_h264_hevc)).assertExists()
    }

    @Test fun bitratePresetsUseThirtyOnlyWhenTheProjectRateIsMissing() {
        val caps = Fake(mapOf(H264 to 1080))
        val s = ExportSettings(fps = 0.0)
        for (preset in listOf(se.gendut.klipp.engine.ExportPreset.SMALLER, se.gendut.klipp.engine.ExportPreset.QUALITY)) {
            fun at(fps: Double) = preset.apply(s, 1920, 1080, fps, caps)
            val fallback = at(0.0)
            assertEquals(at(30.0), fallback)
            assertTrue(fallback.bitrateMbps > 0f)
            assertTrue(at(60.0).bitrateMbps > fallback.bitrateMbps)
        }
    }

    @Test fun presetsSetOnlyTheirChoicesAndAnyOtherChoiceIsCustom() {
        val caps = Fake(mapOf(H264 to 2160, HEVC to 2160), ten = setOf(HEVC))
        val mine = ExportSettings(height = 720, fps = 25.0, sampleRate = 44_100, mono = true)
        for (p in listOf(se.gendut.klipp.engine.ExportPreset.COMPATIBLE, se.gendut.klipp.engine.ExportPreset.SMALLER, se.gendut.klipp.engine.ExportPreset.QUALITY)) {
            val x = p.apply(mine, 1920, 1080, 30.0, caps)
            assertEquals("$p is recognised", p, se.gendut.klipp.engine.ExportPreset.of(x, 1920, 1080, 30.0, caps))
            // the resolution, frame rate and audio format are the user's
            assertEquals(720, x.height); assertEquals(25.0, x.fps, 0.0); assertEquals(44_100, x.sampleRate); assertTrue(x.mono)
            // one choice changed by hand: custom
            assertEquals(se.gendut.klipp.engine.ExportPreset.CUSTOM, se.gendut.klipp.engine.ExportPreset.of(x.copy(cbr = true), 1920, 1080, 30.0, caps))
        }
        val compatible = se.gendut.klipp.engine.ExportPreset.COMPATIBLE.apply(mine, 1920, 1080, 30.0, caps)
        assertEquals(H264, compatible.codec); assertEquals(8, compatible.bitDepth)
        // a smaller file is smaller by the estimate (HEVC, the low level), high quality larger
        val sec = 60.0
        fun mb(p: se.gendut.klipp.engine.ExportPreset) = p.apply(mine, 1920, 1080, 30.0, caps).estimateMb(1920, 1080, 30.0, sec)
        assertTrue(mb(se.gendut.klipp.engine.ExportPreset.SMALLER) < mb(se.gendut.klipp.engine.ExportPreset.COMPATIBLE))
        assertTrue(mb(se.gendut.klipp.engine.ExportPreset.QUALITY) > mb(se.gendut.klipp.engine.ExportPreset.SMALLER))
        // high quality is the top level: larger than the compatible file even in HEVC
        assertTrue(mb(se.gendut.klipp.engine.ExportPreset.QUALITY) > mb(se.gendut.klipp.engine.ExportPreset.COMPATIBLE))
        // no HEVC on the phone: H.264 for all of them
        assertEquals(H264, se.gendut.klipp.engine.ExportPreset.SMALLER.apply(mine, 1920, 1080, 30.0, Fake(mapOf(H264 to 2160))).codec)
    }

    @Test fun matchingIsOnlyOnWhereSomeoneTurnedItOn() {
        val e = se.gendut.klipp.engine.ExportSettings()
        org.junit.Assert.assertFalse(e.matchShots); org.junit.Assert.assertFalse(se.gendut.klipp.engine.ExportSettings.fromJson(null).matchShots)
        // saved while it was on by default
        org.junit.Assert.assertFalse(se.gendut.klipp.engine.ExportSettings.fromJson(org.json.JSONObject("""{"hlg":true,"matchShots":true}""")).matchShots)
        for (on in listOf(true, false)) org.junit.Assert.assertEquals(on, se.gendut.klipp.engine.ExportSettings.fromJson(org.json.JSONObject(e.copy(matchShots = on).toJson().toString())).matchShots)
    }

    /** What changes the picture is a project's own choice: a new project never starts with another's. */
    @Test fun aNewProjectInheritsNoPictureChanges() {
        val c = org.robolectric.RuntimeEnvironment.getApplication()
        val a = se.gendut.klipp.engine.ExportSettings(height = 720, matchShots = true, wideGrade = true)
        se.gendut.klipp.engine.ExportSettings.save(c, "a", a)
        assertEquals(a, se.gendut.klipp.engine.ExportSettings.load(c, "a"))
        assertEquals(a.copy(matchShots = false, wideGrade = false), se.gendut.klipp.engine.ExportSettings.load(c, "b"))
        // saved by 580 and 581
        c.getSharedPreferences("export", 0).edit().putString("last", a.toJson().toString()).commit()
        assertEquals(false, se.gendut.klipp.engine.ExportSettings.load(c, "b").matchShots)
    }

    private fun phone(av1Ten: Boolean = true, unknown: Set<String> = emptySet()) = Fake(
        mapOf(HEVC to 1080, AV1 to 2160, H264 to 2160),
        ten = if (av1Ten) setOf(HEVC, AV1) else setOf(HEVC), unknown = unknown)

    private fun assertSwap(depth: Int, anyTen: Boolean) {
        val s = ExportSettings(codec = HEVC, bitDepth = depth)
        val p = plan(s, phone(), anyTen = anyTen)
        assertTrue(p.errors.isEmpty())
        assertEquals(AV1, p.effective.codec)
        assertEquals(depth, p.effective.bitDepth)
        assertEquals(depth != 8, p.tenBit)
        assertEquals(s.copy(codec = AV1),
            p.warnings.single { it.kind == Kind.SIZE_OTHER_CODEC }.fix)
    }

    @Test fun oversizedAv1CanMoveToHevcMain10WithoutChangingOtherChoices() {
        val caps = Fake(mapOf(AV1 to 1080, H264 to 2160, HEVC to 2160), ten = setOf(AV1, HEVC))
        val s = ExportSettings(codec = AV1, bitDepth = 10, audioKbps = 320)
        val result = plan(s, caps)
        assertTrue(result.errors.isEmpty())
        assertTrue(result.tenBit)
        assertEquals(HEVC, result.effective.codec)
        val fix = result.warnings.single { it.kind == Kind.SIZE_OTHER_CODEC }.fix
        assertEquals(s.copy(codec = HEVC), fix)
        assertTrue(plan(fix!!, caps).warnings.none { it.kind == Kind.SIZE_OTHER_CODEC })
    }

    @Test fun tenBitMovesToTheCodecThatSupportsTheSize() = assertSwap(10, false)
    @Test fun autoTenBitUsesTheFullResolution() = assertSwap(0, true)
    @Test fun eightBitStillSwaps() = assertSwap(8, true)

    private fun assertNoSwap(caps: EncoderInfo) {
        val p = plan(ExportSettings(codec = HEVC, bitDepth = 10), caps)
        assertTrue(p.tenBit)
        assertEquals(HEVC, p.effective.codec)
        assertTrue(p.errors.any { it.kind == Kind.SIZE_NONE })
    }

    @Test fun neverLowersBitDepth() = assertNoSwap(phone(av1Ten = false))
    @Test fun unconfirmedSizeIsNotUsed() = assertNoSwap(phone(unknown = setOf(AV1)))

    @Test fun hdrUnknownSizeIsUnchanged() {
        val caps = Fake(mapOf(HEVC to 1080, AV1 to 2160), ten = setOf(HEVC, AV1),
            hdr = Support.YES, unknown = setOf(HEVC))
        val p = plan(ExportSettings(codec = HEVC, hdr = true), caps, anyHdr = true)
        assertTrue(p.hdr)
        assertEquals(HEVC, p.effective.codec)
        assertTrue(p.warnings.any { it.kind == Kind.SIZE_UNKNOWN })
        assertTrue(p.warnings.none { it.kind == Kind.SIZE_OTHER_CODEC })
    }

    @Test fun theCodecFixPicksAv1AndKeepsTenBits() {
        val av1 = MimeTypes.VIDEO_AV1
        val caps = Fake(mapOf(H264 to 1080, HEVC to 1080, av1 to 2160), ten = setOf(HEVC, av1))
        var s by androidx.compose.runtime.mutableStateOf(ExportSettings(codec = HEVC, bitDepth = 10))
        rule.setContent { KlippTheme { ExportOptions(s, 3840, 2160, 30.0, false, null, caps = caps) { s = it } } }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertExists()
        rule.onNodeWithText(t(R.string.exportplan_fix, "AV1")).performClick()
        rule.waitForIdle()
        assertEquals(av1, s.codec)
        assertEquals(10, s.bitDepth)
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertDoesNotExist()
    }

    @Test fun separateMain10AndSizeSupportIsInsufficient() {
        val split = object : EncoderInfo by phone() {
            override fun supportsMain10Size(mime: String, w: Int, h: Int) = false
        }
        assertNoSwap(split)
    }

    @Test fun keepPreferredMain10UnlessTheSizeIsRefused() {
        for (unknown in listOf(emptySet(), setOf(HEVC))) {
            val caps = Fake(mapOf(HEVC to 2160, AV1 to 2160), ten = setOf(HEVC, AV1), unknown = unknown)
            val p = plan(ExportSettings(codec = HEVC, bitDepth = 10), caps)
            assertTrue(p.errors.isEmpty())
            assertTrue(p.tenBit)
            assertEquals(HEVC, p.effective.codec)
            assertEquals(unknown.isNotEmpty(), p.warnings.any { it.kind == Kind.SIZE_UNKNOWN })
        }
    }

    @Test fun hdrCannotUseAnSdrMain10Alternative() {
        val caps = Fake(mapOf(HEVC to 1080, AV1 to 2160), ten = setOf(HEVC, AV1), hdr = Support.YES)
        val p = plan(ExportSettings(codec = HEVC, hdr = true, bitDepth = 10), caps, anyHdr = true)
        assertTrue(p.hdr)
        assertEquals(HEVC, p.effective.codec)
        assertTrue(p.errors.any { it.kind == Kind.SIZE_NONE })
        assertTrue(p.warnings.none { it.kind == Kind.SIZE_OTHER_CODEC })
    }
}
