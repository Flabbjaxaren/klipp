package se.gendut.klipp

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.foundation.verticalScroll
import androidx.core.app.ActivityOptionsCompat
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.EncoderInfo
import se.gendut.klipp.engine.ExportPreset
import se.gendut.klipp.engine.ExportPresets
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.Support

/** The export dialog: Export can't be pressed for what can't be made. (Default size: text fields in dialogs hang on larger Robolectric screens.) */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ExportDialogTest {
    @get:Rule val rule = createComposeRule()

    private class Phone(val maxShort: Map<String, Int>, hdrOk: Boolean = false) : EncoderInfo {
        override val codecs get() = maxShort.keys.toList()
        override fun size(mime: String, w: Int, h: Int) = if (minOf(w, h) <= (maxShort[mime] ?: 0)) Support.YES else Support.NO
        override fun rate(mime: String, w: Int, h: Int, fps: Double) = Support.YES
        override fun tenBit(mime: String) = Support.NO
        override val hdr = if (hdrOk) Support.YES else Support.NO
    }

    @Test fun baraLjudUtanVideo() {
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme {
                ExportDialog(ExportSettings(audio = false), "Musik", 1920, 1080, 25.0, 8.0, false, null,
                    caps = Phone(emptyMap()), hasVideo = false, hdrChecking = true, projectMono = true,
                    onDismiss = {}) { s, _ -> started = s }
            }
        }
        rule.onNodeWithTag("exp:soundOnly").assertIsSelected()
        rule.onNodeWithTag("exp:video").assertIsNotEnabled()
        rule.onNodeWithTag("exp:wav").assertIsSelected()
        rule.onNodeWithTag("exp:hdrChecking").assertDoesNotExist()
        rule.onNodeWithTag("exp:dateNow").assertDoesNotExist()
        rule.onNodeWithTag("exp:stereo").assertIsNotEnabled()
        rule.onNodeWithTag("exp:go").assertIsEnabled().performClick()
        assertEquals(true, started?.soundOnly)
    }

    @Test fun exportCantBeStartedForWhatCantBeMade() {
        var caps by mutableStateOf<EncoderInfo>(Phone(mapOf(MimeTypes.VIDEO_H264 to 1080, MimeTypes.VIDEO_H265 to 1080)))
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(), "film", 3840, 2160, 30.0, 10.0, false, null, anyTenBit = false, caps = caps, onDismiss = {}) { s, _ -> started = s } }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:go").assertIsNotEnabled().performClick()
        assertNull(started)
        // HEVC can: Export works, and the summary says HEVC (what is made), not the chosen H.264
        caps = Phone(mapOf(MimeTypes.VIDEO_H264 to 1080, MimeTypes.VIDEO_H265 to 2160))
        rule.waitForIdle()
        rule.onNodeWithTag("exp:summary").assertTextContains("HEVC", substring = true)
        rule.onNodeWithTag("exp:go").assertIsEnabled().performClick()
        assertEquals(MimeTypes.VIDEO_H264, started?.codec)
    }

    /**
     * Until the clips' HDR facts are worked out, Export can't be pressed and the dialog says it is checking; clips whose
     * HDR can't be told are named and Export stays off (review of 519: the dialog kept facts from before the probes).
     */
    @Test fun exportWaitsForTheClipsHdrFacts() {
        var checking by mutableStateOf(true)
        var unknown by mutableStateOf(emptyList<String>())
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(), "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = false,
                caps = Phone(mapOf(MimeTypes.VIDEO_H264 to 2160)), hdrChecking = checking, hdrUnknown = unknown, onDismiss = {}) { s, _ -> started = s } }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:hdrChecking").assertExists()
        rule.onNodeWithTag("exp:go").assertIsNotEnabled().performClick()
        assertNull(started)
        unknown = listOf("A001.mov")
        checking = false
        rule.waitForIdle()
        rule.onNodeWithTag("exp:hdrUnknown").assertTextContains("A001.mov", substring = true)
        rule.onNodeWithTag("exp:go").assertIsNotEnabled()
        unknown = emptyList()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:go").assertIsEnabled().performClick()
        assertEquals(MimeTypes.VIDEO_H264, started?.codec)
    }

    /** Simple mode's Save video: Good or Best, and the two big buttons – to the gallery, or saved and shared. */
    @Test fun simpleSaveVideoSavesOrShares() {
        var started: ExportSettings? = null
        var shared: ExportSettings? = null
        rule.setContent {
            KlippTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalSimple provides true) {
                    ExportDialog(ExportSettings(), "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = false,
                        caps = Phone(mapOf(MimeTypes.VIDEO_H264 to 2160, MimeTypes.VIDEO_H265 to 2160)), onDismiss = {}, onShare = { s, _ -> shared = s }) { s, _ -> started = s }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:quality:GOOD").performScrollTo().performClick()
        rule.onNodeWithTag("exp:share").performScrollTo().assertIsEnabled().assertIsDisplayed().performClick()
        rule.waitForIdle()
        // a Full HD project: Good is its own size, nothing blown up
        assertEquals(0, shared?.height)
        rule.onNodeWithTag("exp:quality:BEST").performScrollTo().performClick()
        // reading the sources in place is offered once an export had no room for its copies
        rule.onNodeWithTag("exp:srcDirect").assertDoesNotExist()
        rule.runOnIdle { se.gendut.klipp.engine.ExportSources.setNoRoomForTest(true) }
        rule.onNodeWithTag("exp:srcDirect").performScrollTo().performClick()
        rule.runOnIdle { se.gendut.klipp.engine.ExportSources.setNoRoomForTest(false) }
        rule.onNodeWithTag("exp:srcDirectNote").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(false, started?.copySources)
        assertEquals(se.gendut.klipp.engine.ExportPreset.QUALITY, se.gendut.klipp.engine.ExportPreset.of(started!!, 1920, 1080, 30.0, Phone(mapOf(MimeTypes.VIDEO_H264 to 2160, MimeTypes.VIDEO_H265 to 2160))))
    }

    private val hlgPhone = Phone(mapOf(MimeTypes.VIDEO_H264 to 2160, MimeTypes.VIDEO_H265 to 2160), hdrOk = true)

    private fun simpleDialog(initial: ExportSettings, w: Int, h: Int, hlgReady: Boolean = false, onExport: (ExportSettings) -> Unit) {
        rule.setContent {
            KlippTheme {
                CompositionLocalProvider(LocalSimple provides true) {
                    ExportDialog(initial, "film", w, h, 30.0, 10.0, false, null, anyTenBit = false, caps = hlgPhone, hlgReady = hlgReady,
                        onDismiss = {}) { s, _ -> onExport(s) }
                }
            }
        }
        rule.waitForIdle()
    }

    /** Simple mode's HLG row is one switch with a state, and off again gives back what was chosen before it. */
    @Test fun theSimpleHlgRowIsOneSwitchAndOffGivesGoodBack() {
        val good = SimpleQuality.GOOD.apply(ExportSettings(), 1920, 1080, 30.0, hlgPhone)
        var started: ExportSettings? = null
        simpleDialog(good, 1920, 1080, hlgReady = true) { started = it }
        rule.onNodeWithTag("exp:quality:GOOD").performScrollTo().assertIsSelected()
        rule.onNodeWithTag("exp:simpleHlg").performScrollTo().assertIsOff()
        rule.onAllNodes(isToggleable() and hasAnyAncestor(hasTestTag("exp:simpleHlg"))).assertCountEquals(0)
        rule.onNodeWithTag("exp:simpleHlg").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:simpleHlg").assertIsOn()
        rule.onNodeWithTag("exp:summary").assertTextContains("HLG", substring = true)
        rule.onNodeWithTag("exp:simpleHlg").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:simpleHlg").assertIsOff()
        rule.onNodeWithTag("exp:quality:GOOD").performScrollTo().assertIsSelected()
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        assertEquals(good, started)
        // (Best is HEVC with or without HLG: it stays Best)
        val best = SimpleQuality.BEST.apply(ExportSettings(), 1920, 1080, 30.0, hlgPhone)
        assertEquals(best, SimpleQuality.withoutHlg(best.copy(hlg = true), 1920, 1080, 30.0, hlgPhone))
    }

    /** Simple mode opened on the defaults: Good is chosen at once, and the file is H.264 in 8 bits. */
    @Test fun simpleModeStartsAtGoodWithTheDefaults() {
        var started: ExportSettings? = null
        simpleDialog(ExportSettings(), 1920, 1080) { started = it }
        rule.onNodeWithTag("exp:quality:GOOD").performScrollTo().assertIsSelected()
        rule.onNodeWithTag("exp:summary").assertTextContains("SDR Rec.709 · 8-bit", substring = true)
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        assertEquals(MimeTypes.VIDEO_H264, started?.codec)
        assertEquals(8, started?.bitDepth)
    }

    /** Best compatibility at a 4K project's own size makes a 4K file: Good, which says Full HD, isn't shown as chosen. */
    @Test fun goodIsChosenOnlyWhenItsSizeIsTheOneMade() {
        var started: ExportSettings? = null
        simpleDialog(ExportPreset.COMPATIBLE.apply(ExportSettings(), 3840, 2160, 30.0, hlgPhone), 3840, 2160) { started = it }
        rule.onNodeWithTag("exp:summary").assertTextContains("3840×2160", substring = true)
        rule.onNodeWithTag("exp:quality:GOOD").performScrollTo().assertIsNotSelected().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:quality:GOOD").assertIsSelected()
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        assertEquals(1080, started?.height)
    }

    /** Custom bitrate, then a preset with Auto: the quality follows the settings (Custom and its slider stayed). */
    @Test fun aPresetTakesCustomBitrateAway() {
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(), "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = false, caps = hlgPhone, onDismiss = {}) { _, _ -> } }
        }
        rule.onNodeWithTag("expTab:1").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("prop:expBitrate").assertDoesNotExist()
        rule.onNodeWithTag("exp:q").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:q:custom").performScrollTo().performClick()
        rule.waitForIdle()
        // (it starts at a level's own bitrate, and is Custom all the same)
        rule.onNodeWithTag("prop:expBitrate").assertExists()
        rule.onNodeWithTag("exp:preset").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:preset:COMPATIBLE").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("prop:expBitrate").assertDoesNotExist()
    }

    /** H.264 with 10-bit sources is made as HEVC: Auto's bitrate is HEVC's, the one the file gets. */
    @Test fun autoSaysTheBitrateOfTheCodecThatIsMade() {
        val tenBit = object : EncoderInfo {
            override val codecs get() = listOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265)
            override fun size(mime: String, w: Int, h: Int) = Support.YES
            override fun rate(mime: String, w: Int, h: Int, fps: Double) = Support.YES
            override fun tenBit(mime: String) = if (mime == MimeTypes.VIDEO_H265) Support.YES else Support.NO
            override val hdr = Support.NO
        }
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(bitDepth = 0), "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = true, caps = tenBit, onDismiss = {}) { _, _ -> } }
        }
        rule.onNodeWithTag("exp:summary").assertTextContains("HEVC", substring = true)
        rule.onNodeWithTag("expTab:1").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:q").performScrollTo().performClick()
        rule.waitForIdle()
        fun shown(codec: String) = rule.onAllNodesWithText(
            Str.t(R.string.exportui_quality_auto_hint, mbpsLabel(ExportPresets.mbps(ExportPresets.STANDARD, 1920, 1080, 30.0, codec))), substring = true).fetchSemanticsNodes().size
        assertTrue("HEVC's", shown(MimeTypes.VIDEO_H265) > 0)
        assertEquals("H.264's", 0, shown(MimeTypes.VIDEO_H264))
    }

    /** A phone without a folder picker: Change says so (it did nothing). */
    @Test fun aMissingFolderPickerIsSaid() {
        val none = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    throw android.content.ActivityNotFoundException()
                }
            }
        }
        val toaster = Toaster()
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides none, LocalToaster provides toaster) {
                KlippTheme { ExportDialog(ExportSettings(), "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = false, caps = hlgPhone, onDismiss = {}) { _, _ -> } }
            }
        }
        rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(Str.t(R.string.own_sounds_no_picker), toaster.message) }
    }

    /** The colour chips show what will be made: a saved HDR or HLG choice that can't apply to this project shows SDR. */
    private fun colourChips(saved: ExportSettings, other: String) {
        rule.setContent {
            KlippTheme { ExportDialog(saved, "film", 1920, 1080, 30.0, 10.0, hdrPossible = false, hdrBlocked = null, anyTenBit = false,
                caps = Phone(mapOf(MimeTypes.VIDEO_H264 to 2160, MimeTypes.VIDEO_H265 to 2160)), hlgReady = false, onDismiss = {}) { _, _ -> } }
        }
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:sdr").assertIsSelected()
        rule.onNodeWithTag(other).assertIsNotSelected()
    }

    @Test fun savedHdrWithoutHdrClipsShowsSdr() = colourChips(ExportSettings(hdr = true), "exp:hdr")

    /**
     * Review of 520: HDR · keep is offered only when the phone encodes the transfer the export keeps – a phone with an
     * HLG encoder and no PQ one offered it for PQ clips, and the plan then made SDR. The button itself, and why.
     */
    @Test fun keepingHdrIsOfferedOnlyForATransferThePhoneEncodes() {
        val hlgOnly = object : EncoderInfo {
            override val codecs get() = listOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265)
            override fun size(mime: String, w: Int, h: Int) = Support.YES
            override fun rate(mime: String, w: Int, h: Int, fps: Double) = Support.YES
            override fun tenBit(mime: String) = Support.YES
            override val hdr = Support.YES
            override fun keeps(pq: Boolean) = if (pq) Support.NO else Support.YES
        }
        var pq by mutableStateOf(true)
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(hdr = true, codec = MimeTypes.VIDEO_H265, bitDepth = 0), "film", 1920, 1080, 30.0, 10.0, hdrPossible = true, hdrBlocked = null,
                anyTenBit = true, caps = hlgOnly, hdrPq = pq, onDismiss = {}) { s, _ -> started = s } }
        }
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.waitForIdle()
        // PQ clips: not offered, said why, and what is made is SDR
        rule.onNodeWithTag("exp:hdr").assertIsNotEnabled().assertIsNotSelected()
        rule.onNodeWithTag("exp:sdr").assertIsSelected()
        rule.onNodeWithText(Str.t(R.string.exportui_note_hdr_no_pq)).assertExists()
        rule.onNodeWithTag("exp:summary").assertTextContains("SDR Rec.709 · 10-bit", substring = true)
        // HLG clips: offered (the saved choice applies)
        pq = false
        rule.waitForIdle()
        rule.onNodeWithTag("exp:hdr").assertIsEnabled().assertIsSelected()
        rule.onNodeWithTag("exp:summary").assertTextContains("HDR HLG · 10-bit", substring = true)
        rule.onNodeWithText(Str.t(R.string.exportui_note_hdr_no_pq)).assertDoesNotExist()
        rule.onNodeWithText(Str.t(R.string.exportui_note_hdr_no_hlg)).assertDoesNotExist()
        rule.onNodeWithTag("exp:go").assertIsEnabled().performClick()
        assertEquals(true, started?.hdr)
    }
    @Test fun wideHlgSwitchUpdatesTheWarningAndExportSettings() {
        val clip = HlgAffected(17, "Camera.mp4", 62.125, se.gendut.klipp.engine.HlgRoute.Limit.HSL)
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(hlg = true), "film", 1080, 1920, 25.0, 90.0, true, null,
                caps = Phone(mapOf(MimeTypes.VIDEO_H265 to 2160), true), hlgReady = true,
                hlgAffected = listOf(clip), wideInputs = HlgInputs(emptyList(), true),
                onDismiss = {}) { s, _ -> started = s } }
        }
        rule.onNodeWithTag("exp:affected").assertExists()
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.onNodeWithTag("exp:wideGrade").performScrollTo().performClick()
        rule.onNodeWithTag("exp:affected").assertDoesNotExist()
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.wideGrade)
    }

    @Test fun filmAndCurveSwitchesUpdateTheirOwnWarnings() {
        val curve = HlgAffected(17, "Camera.mp4", 2.0, se.gendut.klipp.engine.HlgRoute.Limit.HSL)
        val film = HlgAffected(18, "Film.mp4", 5.0, se.gendut.klipp.engine.HlgRoute.Limit.FILM)
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(hlg = true), "film", 1080, 1920, 25.0, 90.0, true, null,
                caps = Phone(mapOf(MimeTypes.VIDEO_H265 to 2160), true), hlgReady = true,
                hlgAffected = listOf(curve, film), wideInputs = HlgInputs(emptyList(), true, listOf(film)),
                filmInputs = HlgInputs(emptyList(), true, listOf(curve)), bothInputs = HlgInputs(emptyList(), true),
                onDismiss = {}) { s, _ -> started = s } }
        }
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.onNodeWithTag("exp:wideFilm").performScrollTo().performClick()
        rule.onNodeWithTag("exp:affected").performScrollTo().performClick()
        rule.onNodeWithTag("exp:affected:17").assertExists()
        rule.onNodeWithTag("exp:affected:18").assertDoesNotExist()
        rule.onNodeWithTag("exp:affectedClose").performClick()
        rule.onNodeWithTag("exp:wideGrade").performScrollTo().performClick()
        rule.onNodeWithTag("exp:affected").assertDoesNotExist()
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.wideFilm)
        assertEquals(true, started?.wideGrade)
    }

    @Test fun limitedHighlightsAreNamedOnlyForAnActiveHlgExport() {
        val affected = HlgAffected(17, "Camera.mp4", 62.125, se.gendut.klipp.engine.HlgRoute.Limit.LUT)
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(hlg = true), "film", 1080, 1920, 25.0, 90.0, true, null,
                caps = Phone(mapOf(MimeTypes.VIDEO_H265 to 2160), true), hlgReady = true, hdrPq = true,
                hlgAffected = listOf(affected), onDismiss = {}) { _, _ -> } }
        }
        rule.onNodeWithTag("exp:summary").assertTextContains("HDR HLG", substring = true)
        rule.onNodeWithTag("exp:affected").performScrollTo().performClick()
        rule.onNodeWithText("00:01:02.125 · Camera.mp4").assertExists()
        rule.onNodeWithText(Str.t(R.string.hlg_reason_lut)).assertExists()
        rule.onNodeWithTag("exp:affectedClose").performClick()
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.onNodeWithTag("exp:hdr").performScrollTo().performClick()
        rule.onNodeWithTag("exp:summary").assertTextContains("HDR10 (PQ)", substring = true)
        rule.onNodeWithTag("exp:affected").assertDoesNotExist()
        rule.onNodeWithTag("exp:sdr").performScrollTo().performClick()
        rule.onNodeWithTag("exp:summary").assertTextContains("SDR Rec.709", substring = true)
    }

    @Test fun savedHlgThatCantBeMadeShowsSdr() = colourChips(ExportSettings(hlg = true), "exp:hlg")

    /** A saved HLG choice: Best compatibility makes an 8-bit H.264 SDR file, not HEVC HLG; with HLG on it isn't offered as chosen. */
    @Test fun bestCompatibilityTurnsHlgOff() {
        var started: ExportSettings? = null
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(hlg = true, codec = MimeTypes.VIDEO_H265), "film", 1080, 1920, 25.0, 10.0, hdrPossible = false, hdrBlocked = null,
                anyTenBit = false, caps = Phone(mapOf(MimeTypes.VIDEO_H264 to 2160, MimeTypes.VIDEO_H265 to 2160), hdrOk = true), hlgReady = true, onDismiss = {}) { s, _ -> started = s } }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:summary").assertTextContains("HLG", substring = true)
        rule.onNodeWithTag("exp:preset").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:preset:COMPATIBLE").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:summary").assertTextContains("H.264", substring = true)
        val text = rule.onNodeWithTag("exp:summary").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString()
        org.junit.Assert.assertFalse(text, "HLG" in text)
    }

    /** A Mono project exports one channel: Mono shows as chosen, Stereo can't be picked, and the options say why. */
    @Test fun aMonoProjectShowsMonoLocked() {
        var s by mutableStateOf(ExportSettings())
        rule.setContent {
            KlippTheme {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    ExportOptions(s, 1920, 1080, 30.0, hdrPossible = false, hdrBlocked = null, projectMono = true) { s = it }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("expTab:3").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("exp:mono").performScrollTo().assertIsSelected()
        rule.onNodeWithTag("exp:stereo").assertIsNotSelected().assertIsNotEnabled()
        rule.onNodeWithTag("exp:projectMono").assertTextContains(Str.t(R.string.exportui_project_mono))
        // (the settings are left as they are: their Mono still means "also downmix a Stereo project")
        assertEquals(false, s.mono)
    }
}
