package se.gendut.klipp

import android.net.Uri
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import org.robolectric.shadows.ShadowBuild
import androidx.compose.ui.semantics.SemanticsActions
import se.gendut.klipp.engine.ExportPlace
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
import org.junit.Assert.assertFalse
import se.gendut.klipp.engine.Lame
import se.gendut.klipp.engine.SoundFormat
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

    private var out: ExportSettings? = null

    private fun open(tab: Int, initial: ExportSettings = ExportSettings(), hasSound: Boolean = true) {
        rule.setContent {
            KlippTheme { ExportDialog(initial, "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = false, caps = hlgPhone, hasSound = hasSound, onDismiss = {}) { s, _ -> out = s } }
        }
        tap("expTab:$tab")
    }
    private fun tap(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performClick()
        rule.waitForIdle()
    }
    private fun pick(field: String, key: String) {
        tap(field)
        tap("$field:$key")
    }
    private fun export(): ExportSettings {
        out = null
        rule.onNodeWithTag("exp:go").assertIsEnabled().performClick()
        rule.waitForIdle()
        return checkNotNull(out)
    }
    private fun slider(shown: Boolean) {
        val node = rule.onNodeWithTag("prop:expBitrate")
        if (shown) node.assertExists() else node.assertDoesNotExist()
    }

    @Test fun customUsesTheSelectedLevelUntilAutoOrAnotherLevelIsChosen() {
        open(1)
        pick("exp:q", "q0")
        val low = export().bitrateMbps
        slider(false)
        pick("exp:q", "custom")
        slider(true)
        assertEquals(low, export().bitrateMbps, 0.001f)
        pick("exp:q", "q${ExportPresets.LABELS.lastIndex}")
        slider(false)
        val high = export().bitrateMbps
        assertTrue(high > low && low > 0f)
        pick("exp:q", "custom")
        slider(true)
        assertEquals(high, export().bitrateMbps, 0.001f)
        pick("exp:q", "auto")
        slider(false)
        assertEquals(0f, export().bitrateMbps, 0f)
        // Custom from Auto starts at the standard rate.
        pick("exp:q", "custom")
        slider(true)
        val custom = export().bitrateMbps
        pick("exp:q", "q${ExportPresets.STANDARD}")
        slider(false)
        assertEquals(custom, export().bitrateMbps, 0.001f)
    }


    @Test fun fractionalRateAndBitDepthCanReturnToProjectAndAuto() {
        open(0)
        pick("exp:fps", "fps23.976")
        pick("exp:bits", "b0")
        assertEquals(23.976, export().fps, 0.0001)
        assertEquals(0, export().bitDepth)
        pick("exp:fps", "fps0")
        pick("exp:bits", "b8")
        assertEquals(0.0, export().fps, 0.0)
        assertEquals(8, export().bitDepth)
        pick("exp:bits", "b0")
        assertEquals(0, export().bitDepth)
    }

    @Test fun keyframeIntervalCanBeFractionalOrAutomatic() {
        open(1)
        for (interval in listOf(0.5f, 5f, 0f)) {
            pick("exp:key", "k$interval")
            assertEquals(interval, export().keyframeSec, 0f)
        }
    }

    @Test fun disablingAndRestoringSoundKeepsTheUsersSettings() {
        open(3)
        tap("exp:audio")
        pick("exp:akbps", "a96")
        pick("exp:sr", "sr44100")
        tap("exp:mono")
        val chosen = export()
        assertEquals(true, chosen.audio)
        assertEquals(96, chosen.audioKbps)
        assertEquals(44_100, chosen.sampleRate)
        assertEquals(true, chosen.mono)

        tap("exp:noaudio")
        rule.onNodeWithTag("exp:akbps").assertDoesNotExist()
        rule.onNodeWithTag("exp:sr").assertDoesNotExist()
        assertEquals(false, export().audio)

        tap("exp:audio")
        assertEquals(chosen, export())

        pick("exp:akbps", "a320")
        pick("exp:sr", "sr48000")
        tap("exp:stereo")
        val changed = export()
        assertEquals(320, changed.audioKbps)
        assertEquals(48_000, changed.sampleRate)
        assertEquals(false, changed.mono)
        pick("exp:sr", "sr0")
        assertEquals(0, export().sampleRate)
    }

    private fun blocked() {
        rule.onNodeWithTag("exp:go").assertIsNotEnabled()
    }

    @Test fun aacBitrateSurvivesWavAndVideo() {
        open(0)
        tap("exp:soundOnly")
        tap("exp:m4a")
        pick("exp:akbps", "a256")
        blocked()
        tap("exp:wav")
        val wav = export()
        assertTrue(wav.soundOnly)
        assertEquals(SoundFormat.WAV, wav.soundFormat)
        assertEquals(256, wav.audioKbps)
        tap("exp:video")
        val video = export()
        assertFalse(video.soundOnly)
        assertEquals(256, video.audioKbps)
    }

    @Test fun oldMp3CanChangeToWavWithDateMonoAndRate() {
        assertFalse(Lame.available)
        open(0, ExportSettings(soundFormat = SoundFormat.MP3))
        tap("exp:dateNow")
        tap("exp:soundOnly")
        rule.onNodeWithTag("exp:mp3").assertIsNotEnabled()
        blocked()
        tap("exp:wav")
        tap("exp:mono")
        pick("exp:sr", "sr44100")
        val result = export()
        assertTrue(result.soundOnly)
        assertEquals(SoundFormat.WAV, result.soundFormat)
        assertTrue(result.exportDate)
        assertTrue(result.mono)
        assertEquals(44100, result.sampleRate)
        tap("exp:stereo")
        tap("exp:video")
        tap("exp:dateFirst")
        val video = export()
        assertFalse(video.mono)
        assertFalse(video.exportDate)
    }

    @Test fun silentProjectBlocksSoundButAllowsVideo() {
        open(0, hasSound = false)
        tap("exp:soundOnly")
        blocked()
        tap("exp:video")
        assertFalse(export().soundOnly)
    }

    private fun capsWith(dv: Support) = object : EncoderInfo {
        override val codecs get() = listOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265)
        override fun size(mime: String, w: Int, h: Int) = Support.YES
        override fun rate(mime: String, w: Int, h: Int, fps: Double) = Support.YES
        override fun tenBit(mime: String) = Support.YES
        override val hdr = Support.YES
        override val dolbyVision get() = dv
    }

    private fun showDialog(
        caps: EncoderInfo,
        settings: ExportSettings,
        pq: Boolean = false,
        hdrPossible: Boolean = true,
        onGo: (ExportSettings) -> Unit = {},
    ) {
        rule.setContent {
            KlippTheme {
                ExportDialog(settings, "film", 1920, 1080, 30.0, 10.0, hdrPossible = hdrPossible, hdrBlocked = null,
                    anyTenBit = true, caps = caps, hlgReady = true, hdrPq = pq, onDismiss = {}) { s, _ -> onGo(s) }
            }
        }
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun hdrSettings(dolby: Boolean = false) =
        ExportSettings(hdr = true, codec = MimeTypes.VIDEO_H265, bitDepth = 0, dolby = dolby)

    private fun noteShown(res: Int) =
        rule.onAllNodesWithText(Str.t(res)).fetchSemanticsNodes().isNotEmpty()

    /** HLG with Dolby Vision supported by the injected caps: the choice is offered and can be toggled on and off. */
    @Test fun dolbyVisionCanBeToggledOnAndOffForHlg() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.YES), hdrSettings()) { started = it }
        rule.onNodeWithTag("exp:hevcHdr").assertIsSelected()
        rule.onNodeWithTag("exp:dv").assertIsEnabled().assertIsNotSelected()
        assertFalse(noteShown(R.string.exportui_note_dv))

        rule.onNodeWithTag("exp:dv").performScrollTo().assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:dv").assertIsSelected()
        rule.onNodeWithTag("exp:hevcHdr").assertIsNotSelected()
        assertTrue(noteShown(R.string.exportui_note_dv))

        rule.onNodeWithTag("exp:hevcHdr").performScrollTo().assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:hevcHdr").assertIsSelected()
        rule.onNodeWithTag("exp:dv").assertIsNotSelected()
        assertFalse(noteShown(R.string.exportui_note_dv))

        rule.onNodeWithTag("exp:dv").performScrollTo().assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.dolby)
        assertEquals(true, started?.hdr)
    }

    /** Keeping HDR with HLG and Dolby Vision off: the HEVC HDR choice stays selected and export says dolby = false. */
    @Test fun keepingHdrWithHlgWithoutDolbyVisionExportsPlainHdr() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.YES), hdrSettings()) { started = it }
        rule.onNodeWithTag("exp:hdr").assertIsEnabled().assertIsSelected()
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.hdr)
        assertEquals(false, started?.dolby)
    }

    /** PQ: Dolby Vision is blocked and the reason is said; the desired choice is not changed by merely looking. */
    @Test fun dolbyVisionIsBlockedWithAWarningForPq() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.YES), hdrSettings(), pq = true) { started = it }
        rule.onNodeWithTag("exp:hevcHdr").assertIsSelected()
        rule.onNodeWithTag("exp:dv").assertIsNotEnabled().assertIsNotSelected()
        assertTrue(noteShown(R.string.exportplan_dv_pq))
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(false, started?.dolby)
    }

    /** SDR clip: no HDR format choices at all, even though the phone supports Dolby Vision. */
    @Test fun sdrOffersNoHdrFormatChoices() {
        showDialog(capsWith(Support.YES), ExportSettings(hdr = false, codec = MimeTypes.VIDEO_H265, bitDepth = 0), hdrPossible = false)
        rule.onNodeWithTag("exp:dv").assertDoesNotExist()
        rule.onNodeWithTag("exp:hevcHdr").assertDoesNotExist()
        assertFalse(noteShown(R.string.exportui_note_dv))
    }

    /** The phone has no Dolby Vision: the choice is not offered, and HDR as such is unaffected. */
    @Test fun missingDolbyVisionHidesTheChoice() {
        showDialog(capsWith(Support.NO), hdrSettings())
        rule.onNodeWithTag("exp:dv").assertDoesNotExist()
        rule.onNodeWithTag("exp:hevcHdr").assertDoesNotExist()
        rule.onNodeWithTag("exp:hdr").assertIsEnabled().assertIsSelected()
    }

    /** Unknown support is not YES: the UI hides the choice exactly as the plan does. */
    @Test fun unknownDolbyVisionSupportHidesTheChoice() {
        showDialog(capsWith(Support.UNKNOWN), hdrSettings())
        rule.onNodeWithTag("exp:dv").assertDoesNotExist()
        rule.onNodeWithTag("exp:hevcHdr").assertDoesNotExist()
    }

    /** A saved Dolby Vision choice on HLG is shown as selected and exported as asked. */
    @Test fun savedDolbyVisionIsSelectedAndExported() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.YES), hdrSettings(dolby = true)) { started = it }
        rule.onNodeWithTag("exp:dv").assertIsEnabled().assertIsSelected()
        rule.onNodeWithTag("exp:hevcHdr").assertIsNotSelected()
        assertTrue(noteShown(R.string.exportui_note_dv))
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.dolby)
    }

    /** Saved Dolby Vision on a PQ clip: shown as not made (plan.effective), but onExport gets the *desired* s.dolby. */
    @Test fun savedDolbyVisionOnPqIsNotEffectiveButStaysDesiredInOnExport() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.YES), hdrSettings(dolby = true), pq = true) { started = it }
        rule.onNodeWithTag("exp:dv").assertIsNotEnabled().assertIsNotSelected()
        rule.onNodeWithTag("exp:hevcHdr").assertIsSelected()
        assertTrue(noteShown(R.string.exportplan_dv_pq))
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.dolby)
    }

    /** Saved Dolby Vision on a phone without it: nothing offered, the export callback still carries the desired s. */
    @Test fun savedDolbyVisionWithoutSupportIsHiddenButDesiredInOnExport() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.NO), hdrSettings(dolby = true)) { started = it }
        rule.onNodeWithTag("exp:dv").assertDoesNotExist()
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.dolby)
    }

    @Test fun makingHlgInsteadOfKeepingPqUnlocksDolbyVision() {
        var started: ExportSettings? = null
        showDialog(capsWith(Support.YES), hdrSettings(), pq = true) { started = it }
        rule.onNodeWithTag("exp:dv").assertIsNotEnabled()
        rule.onNodeWithTag("exp:hlg").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("exp:dv").assertIsEnabled().performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("exp:dv").assertIsSelected()
        assertFalse(noteShown(R.string.exportplan_dv_pq))
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.hlg)
        assertEquals(false, started?.hdr)
        assertEquals(true, started?.dolby)
    }

    private fun showHlg(
        vararg clips: HlgAffected,
        checking: Boolean = false,
        unknown: List<String> = emptyList(),
        simple: Boolean = false,
        settings: ExportSettings = ExportSettings(hlg = true),
        onStart: (ExportSettings) -> Unit = {},
    ) {
        rule.setContent {
            CompositionLocalProvider(LocalSimple provides simple) {
                KlippTheme { ExportDialog(settings, "film", 1080, 1920, 25.0, 90.0, true, null,
                    caps = Phone(mapOf(MimeTypes.VIDEO_H265 to 2160), true), hlgReady = true,
                    hlgAffected = clips.toList(), canMatchShots = true,
                    wideInputs = HlgInputs(emptyList(), true, clips.toList()),
                    filmInputs = HlgInputs(emptyList(), true, clips.toList()),
                    bothInputs = HlgInputs(emptyList(), true, clips.toList()),
                    hdrChecking = checking, hdrUnknown = unknown,
                    onDismiss = {}) { s, _ -> onStart(s) } }
            }
        }
    }

    private fun assertReason(limit: se.gendut.klipp.engine.HlgRoute.Limit, start: Double, time: String, res: Int) {
        showHlg(HlgAffected(1, "A.mp4", start, limit))
        rule.onNodeWithTag("exp:affected").performScrollTo().performClick()
        rule.onNodeWithText("$time · A.mp4").assertExists()
        rule.onNodeWithText(Str.t(res)).assertExists()
        rule.onNodeWithTag("exp:affected:1").assertExists()
    }

    @Test fun affectedReasonBeforeDrtShowsRenderText() =
        assertReason(se.gendut.klipp.engine.HlgRoute.Limit.BEFORE_DRT, 0.0, "00:00:00.000", R.string.hlg_reason_render)

    @Test fun affectedReasonDepthShowsTimeOverOneHour() =
        assertReason(se.gendut.klipp.engine.HlgRoute.Limit.DEPTH, 3661.5, "01:01:01.500", R.string.hlg_reason_depth)

    @Test fun affectedReasonFilmRoundsUpIntoNextMinute() =
        assertReason(se.gendut.klipp.engine.HlgRoute.Limit.FILM, 59.9996, "00:01:00.000", R.string.hlg_reason_film)

    @Test fun affectedReasonHslClampsNegativeTimeToZero() =
        assertReason(se.gendut.klipp.engine.HlgRoute.Limit.HSL, -3.0, "00:00:00.000", R.string.hlg_reason_hsl)

    @Test fun affectedReasonDrtRoundsDown() =
        assertReason(se.gendut.klipp.engine.HlgRoute.Limit.DRT, 2.0004, "00:00:02.000", R.string.hlg_reason_drt)

    @Test fun openAffectedListClosesWhenListChangesAndShowsNewOneNextTime() {
        val a = HlgAffected(1, "A.mp4", 1.0, se.gendut.klipp.engine.HlgRoute.Limit.LUT)
        val b = HlgAffected(2, "B.mp4", 2.0, se.gendut.klipp.engine.HlgRoute.Limit.DRT)
        val state = mutableStateOf(listOf(a))
        rule.setContent {
            KlippTheme { ExportDialog(ExportSettings(hlg = true), "film", 1080, 1920, 25.0, 90.0, true, null,
                caps = Phone(mapOf(MimeTypes.VIDEO_H265 to 2160), true), hlgReady = true,
                hlgAffected = state.value, onDismiss = {}) { _, _ -> } }
        }
        rule.onNodeWithTag("exp:affected").performScrollTo().performClick()
        rule.onNodeWithTag("exp:affected:1").assertExists()
        rule.runOnIdle { state.value = listOf(b) }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:affectedClose").assertDoesNotExist()
        rule.onNodeWithTag("exp:affected").performScrollTo().performClick()
        rule.onNodeWithTag("exp:affected:2").assertExists()
        rule.onNodeWithTag("exp:affected:1").assertDoesNotExist()
        rule.onNodeWithText("00:00:02.000 · B.mp4").assertExists()
    }

    @Test fun affectedListIsBlockedWhileHdrIsChecking() {
        showHlg(HlgAffected(1, "A.mp4", 1.0, se.gendut.klipp.engine.HlgRoute.Limit.LUT), checking = true)
        rule.onNodeWithTag("exp:hdrChecking").assertExists()
        rule.onNodeWithTag("exp:affected").assertDoesNotExist()
        rule.onNodeWithTag("exp:go").assertIsNotEnabled()
    }

    @Test fun affectedListIsBlockedWhenHdrIsUnknown() {
        showHlg(HlgAffected(1, "A.mp4", 1.0, se.gendut.klipp.engine.HlgRoute.Limit.LUT), unknown = listOf("X.mp4"))
        rule.onNodeWithTag("exp:hdrUnknown").assertExists()
        rule.onNodeWithTag("exp:affected").assertDoesNotExist()
        rule.onNodeWithTag("exp:go").assertIsNotEnabled()
    }

    @Test fun matchShotsTogglesBothWaysAndLeavesWideSettingsAlone() {
        var started: ExportSettings? = null
        showHlg(settings = ExportSettings(hlg = true, wideGrade = true, wideFilm = true), onStart = { started = it })
        rule.onNodeWithTag("expTab:2").performScrollTo().performClick()
        rule.onNodeWithTag("exp:matchShots").performScrollTo().assertIsOff().performClick().assertIsOn()
        rule.onNodeWithTag("exp:matchShots").performClick().assertIsOff()
        rule.onNodeWithTag("exp:matchShots").performClick().assertIsOn()
        rule.onNodeWithTag("exp:wideGrade").assertIsOn()
        rule.onNodeWithTag("exp:wideFilm").assertIsOn()
        rule.onNodeWithTag("exp:go").performClick()
        assertEquals(true, started?.matchShots)
        assertEquals(true, started?.wideGrade)
        assertEquals(true, started?.wideFilm)
    }

    @Test fun matchShotsAlsoWorksInSimpleMode() {
        var started: ExportSettings? = null
        showHlg(simple = true, onStart = { started = it })
        rule.onNodeWithTag("exp:matchShots").performScrollTo().performClick().assertIsOn()
        rule.onNodeWithTag("exp:matchShots").performClick().assertIsOff()
        rule.onNodeWithTag("exp:matchShots").performClick()
        rule.onNodeWithTag("exp:go").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(true, started?.matchShots)
        assertEquals(false, started?.wideGrade)
        assertEquals(false, started?.wideFilm)
    }

    @Test fun simpleCodecFixCannotUndoANewerSourceChoice() = codecFixAfterCopy(true)
    @Test fun advancedCodecFixCannotUndoANewerSourceChoice() = codecFixAfterCopy(false)

    private fun codecFixAfterCopy(simple: Boolean) {
        val initial = ExportSettings(copySources = false)
        val phone = Phone(mapOf(MimeTypes.VIDEO_H264 to 1080, MimeTypes.VIDEO_H265 to 2160))
        val exports = mutableListOf<ExportSettings>()
        rule.setContent {
            CompositionLocalProvider(LocalSimple provides simple) {
                KlippTheme {
                    ExportDialog(initial, "film", 3840, 2160, 30.0, 12.0, false, null,
                        caps = phone, onDismiss = {}) { s, _ -> exports += s }
                }
            }
        }
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertExists()
        rule.onNodeWithTag("exp:fix").assertIsEnabled()
        sameFrame("exp:srcCopy", "exp:fix")
        rule.onNodeWithTag("exp:srcDirectNote").assertDoesNotExist()
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertExists()
        rule.onNodeWithTag("exp:fix").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag("exp:issue:SIZE_OTHER_CODEC").assertDoesNotExist()
        val go = rule.onNodeWithTag("exp:go")
        if (simple) go.performScrollTo()
        go.assertIsEnabled().assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf(initial.copy(copySources = true, codec = MimeTypes.VIDEO_H265)), exports)
    }

    @Test fun twoFastHlgTapsRestoreTheOriginalQuality() {
        val good = SimpleQuality.GOOD.apply(ExportSettings(), 1920, 1080, 30.0, hlgPhone)
        var exported: ExportSettings? = null
        simpleDialog(good, 1920, 1080, hlgReady = true) { exported = it }
        rule.onNodeWithTag("exp:simpleHlg").assertIsOff()
        sameFrame("exp:simpleHlg", "exp:simpleHlg")
        rule.onNodeWithTag("exp:simpleHlg").assertIsOff()
        rule.onNodeWithTag("exp:quality:GOOD").assertIsSelected()
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(good, exported)
    }

    @Test fun shortWindowCanShareAndSaveOnlyTheRevalidatedHlgPlan() {
        val shared = mutableListOf<Pair<ExportSettings, String>>()
        val saved = mutableListOf<Pair<ExportSettings, String>>()
        rule.setContent {
            val configuration = android.content.res.Configuration(androidx.compose.ui.platform.LocalConfiguration.current)
            configuration.screenHeightDp = 500
            CompositionLocalProvider(LocalSimple provides true, androidx.compose.ui.platform.LocalConfiguration provides configuration) {
                KlippTheme {
                    ExportDialog(ExportSettings(), "film", 1920, 1080, 30.0, 12.0, false, null,
                        caps = hlgPhone, hlgReady = true, onDismiss = {},
                        onShare = { s, name -> shared += s to name }) { s, name -> saved += s to name }
                }
            }
        }
        rule.onNodeWithTag("exp:simpleHlg").performScrollTo().assertIsDisplayed().assertIsOff()
        rule.onNodeWithTag("exp:share").assertIsEnabled()
        sameFrame("exp:simpleHlg", "exp:share")
        assertTrue(shared.isEmpty())
        rule.onNodeWithTag("exp:simpleHlg").assertIsOn()
        rule.onNodeWithTag("exp:share").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        val expected = listOf(ExportSettings(hlg = true, codec = MimeTypes.VIDEO_H265) to "film")
        assertEquals(expected, shared)
        assertTrue(saved.isEmpty())
        rule.onNodeWithTag("exp:go").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(expected, saved)
        assertEquals(expected, shared)
    }

    private fun sameFrame(vararg tags: String) {

        val actions = tags.map {
            rule.onNodeWithTag(it).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        }
        rule.runOnUiThread { actions.forEach { check(it()) } }
        rule.waitForIdle()
    }
    private fun wideTab() { rule.onNodeWithTag("expTab:2").performScrollTo().performClick() }
    private fun go() { rule.onNodeWithTag("exp:go").performClick(); rule.waitForIdle() }

    @Test fun wideGradeThenWideFilmSameFrameKeepsBoth() {
        var got: ExportSettings? = null
        showHlg(onStart = { got = it }); wideTab()
        sameFrame("exp:wideGrade", "exp:wideFilm")
        rule.onNodeWithTag("exp:wideGrade").assertIsOn()
        rule.onNodeWithTag("exp:wideFilm").assertIsOn()
        go()
        assertEquals(true, got?.wideGrade); assertEquals(true, got?.wideFilm)
    }

    @Test fun allThreeInOneFrameKeepAllInReverseOrder() {
        var got: ExportSettings? = null
        showHlg(onStart = { got = it }); wideTab()
        sameFrame("exp:wideFilm", "exp:wideGrade", "exp:matchShots")
        go()
        assertEquals(true, got?.wideFilm); assertEquals(true, got?.wideGrade); assertEquals(true, got?.matchShots)
    }

    @Test fun matchShotsThenWideGradeSameFrameKeepsPresetWideFilm() {
        var got: ExportSettings? = null
        showHlg(settings = ExportSettings(hlg = true, wideFilm = true), onStart = { got = it }); wideTab()
        sameFrame("exp:matchShots", "exp:wideGrade")
        go()
        assertEquals(true, got?.matchShots); assertEquals(true, got?.wideGrade); assertEquals(true, got?.wideFilm)
    }

    @Test fun sameSwitchTwiceInOneFrameEndsOff() {
        showHlg(); wideTab()
        sameFrame("exp:matchShots", "exp:matchShots")
        rule.onNodeWithTag("exp:matchShots").assertIsOff()
    }

    @Test fun copySourcesThenMatchShotsSameFrameKeepsBoth() {
        var got: ExportSettings? = null
        showHlg(simple = true, settings = ExportSettings(hlg = true, copySources = false), onStart = { got = it })
        sameFrame("exp:srcCopy", "exp:matchShots")
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        assertEquals(true, got?.copySources); assertEquals(true, got?.matchShots)
    }

    @Test fun matchShotsThenCopySourcesSameFrameKeepsBoth() {
        var got: ExportSettings? = null
        showHlg(simple = true, settings = ExportSettings(hlg = true, copySources = false), onStart = { got = it })
        sameFrame("exp:matchShots", "exp:srcCopy")
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        assertEquals(true, got?.copySources); assertEquals(true, got?.matchShots)
    }

    @Test fun normalSequentialTapsBehaveAsBefore() {
        var got: ExportSettings? = null
        showHlg(onStart = { got = it }); wideTab()
        rule.onNodeWithTag("exp:matchShots").performScrollTo().performClick()
        rule.onNodeWithTag("exp:wideGrade").performScrollTo().performClick()
        rule.onNodeWithTag("exp:matchShots").performClick().assertIsOff()
        go()
        assertEquals(false, got?.matchShots); assertEquals(true, got?.wideGrade)
    }

    @Test fun copySourcesThenMonoSameFrameInSoundOnly() {
        var got: ExportSettings? = null
        showHlg(simple = true, settings = ExportSettings(soundOnly = true, copySources = false), onStart = { got = it })
        sameFrame("exp:srcCopy", "exp:mono")
        rule.onNodeWithTag("exp:go").performScrollTo().performClick()
        assertEquals(true, got?.copySources); assertEquals(true, got?.mono)
    }

    @Test fun changingToSoundOnlyCannotStartTheOldVideoPlan() {
        open(0, hasSound = false)
        sameFrame("exp:soundOnly", "exp:go")
        assertNull(out)
        rule.onNodeWithTag("exp:go").assertIsNotEnabled()
    }

    @Test fun rapidDateAndAudioChangesKeepBothChoices() {
        open(3, initial = ExportSettings(exportDate = false, audio = true))
        sameFrame("exp:dateNow", "exp:noaudio")
        val saved = export()
        assertTrue(saved.exportDate)
        assertFalse(saved.audio)
    }

    @Test fun simpleSaveWaitsForTheNewPlan() = switchBeforeExport("exp:go")
    @Test fun simpleShareWaitsForTheNewPlan() = switchBeforeExport("exp:share")

    private fun switchBeforeExport(tag: String) {
        var started: ExportSettings? = null
        rule.setContent {
            CompositionLocalProvider(LocalSimple provides true) {
                KlippTheme {
                    ExportDialog(ExportSettings(), "film", 1920, 1080, 30.0, 10.0, false, null,
                        caps = hlgPhone, hasSound = false, onDismiss = {},
                        onShare = { s, _ -> started = s }) { s, _ -> started = s }
                }
            }
        }
        rule.onNodeWithTag(tag).assertIsEnabled()
        sameFrame("exp:soundOnly", tag)
        assertNull(started)
        rule.onNodeWithTag(tag).assertIsNotEnabled()
    }

    private val externalDocs = "com.android.externalstorage.documents"
    private val rw = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val appCtx get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

    /** Records launches (start URI) and answers like the system picker through dispatchResult. */
    private class Picker : ActivityResultRegistryOwner {
        val inputs = mutableListOf<Uri?>()
        var code = -1
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                code = requestCode
                inputs += input as? Uri
            }
        }
        fun answer(uri: Uri?): Boolean = activityResultRegistry.dispatchResult(
            code, if (uri != null) android.app.Activity.RESULT_OK else android.app.Activity.RESULT_CANCELED,
            uri?.let { android.content.Intent().setData(it) })
    }

    private fun tree(doc: String) = android.provider.DocumentsContract.buildTreeDocumentUri(externalDocs, doc)

    /** A local fixture grant, always released (and the saved folder cleared) afterwards. */
    private fun withFolder(vararg uris: Uri, body: () -> Unit) {
        try {
            body()
        } finally {
            uris.forEach { runCatching { appCtx.contentResolver.releasePersistableUriPermission(it, rw) } }
            ExportPlace.choose(appCtx, null)
        }
    }

    private fun showPlace(p: Picker, sound: Boolean = false, simple: Boolean = false) = rule.setContent {
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides p, LocalSimple provides simple) {
            KlippTheme { ExportDialog(ExportSettings(soundOnly = sound), "film", 1920, 1080, 30.0, 10.0, false, null, anyTenBit = false, caps = hlgPhone, onDismiss = {}) { _, _ -> } }
        }
    }

    private fun placeText(): String = rule.onNodeWithTag("exp:placeName").fetchSemanticsNode()
        .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("")

    private fun awaitPlace(expected: String) {
        rule.waitUntil(5_000) { placeText() == expected }
        assertEquals(expected, placeText())
    }

    private fun answer(p: Picker, uri: Uri?) {
        rule.runOnUiThread { assertTrue(p.answer(uri)) }
        rule.waitForIdle()
    }

    private fun hasWrite(uri: Uri) = appCtx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }

    @Test fun pickingSdCardShowsItsLabelAndKeepsWriteGrant() {
        val sd = tree("1A2B-3C4D:Film")
        withFolder(sd) {
            val p = Picker(); showPlace(p)
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, sd)
            awaitPlace("1A2B-3C4D/Film")
            assertEquals(sd, ExportPlace.usable(appCtx))
            assertTrue(hasWrite(sd))
            rule.onNodeWithTag("exp:placeReset").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun pickingPrimaryFolderShowsItsOwnLabel() {
        val primary = tree("primary:Movies/Klipp")
        withFolder(primary) {
            val p = Picker(); showPlace(p)
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, primary)
            awaitPlace("Movies/Klipp")
            assertEquals(primary, ExportPlace.usable(appCtx))
            assertTrue(hasWrite(primary))
        }
    }

    @Test fun cancelWithoutEarlierFolderChangesNothing() {
        withFolder {
            val p = Picker(); showPlace(p)
            val before = placeText()
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, null)
            assertEquals(before, placeText())
            assertNull(ExportPlace.load(appCtx))
            rule.onAllNodes(hasTestTag("exp:placeReset")).assertCountEquals(0)
        }
    }

    @Test fun cancelWithEarlierFolderKeepsItAndItsGrant() {
        val sd = tree("1A2B-3C4D:Film")
        withFolder(sd) {
            ExportPlace.choose(appCtx, sd)
            val p = Picker(); showPlace(p)
            awaitPlace("1A2B-3C4D/Film")
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, null)
            assertEquals("1A2B-3C4D/Film", placeText())
            assertEquals(sd, ExportPlace.usable(appCtx))
            assertTrue(hasWrite(sd))
        }
    }

    @Test fun changingStartsThePickerAtTheCurrentFolder() {
        val sd = tree("1A2B-3C4D:Film"); val primary = tree("primary:Movies")
        withFolder(sd, primary) {
            val p = Picker(); showPlace(p)
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, sd)
            awaitPlace("1A2B-3C4D/Film")
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, primary)
            assertEquals(listOf<Uri?>(null, sd), p.inputs)
            assertEquals(primary, ExportPlace.usable(appCtx))
            assertTrue(hasWrite(primary))
            assertTrue(hasWrite(sd))
        }
    }

    @Test fun resetRestoresTheFilmPlaceAndLabel() {
        val sd = tree("1A2B-3C4D:Film")
        withFolder(sd) {
            ExportPlace.choose(appCtx, sd)
            showPlace(Picker())
            rule.onNodeWithText(Str.t(R.string.exportui_place_reset)).performScrollTo().performClick()
            awaitPlace(ExportPlace.label(appCtx))
            assertNull(ExportPlace.load(appCtx))
            rule.onAllNodes(hasTestTag("exp:placeReset")).assertCountEquals(0)
        }
    }

    @Test fun resetRestoresTheSoundPlaceAndLabel() {
        val sd = tree("1A2B-3C4D:Film")
        withFolder(sd) {
            ExportPlace.choose(appCtx, sd)
            showPlace(Picker(), sound = true)
            rule.onNodeWithText(Str.t(R.string.sound_reset)).performScrollTo().performClick()
            awaitPlace(Str.t(R.string.sound_place))
            assertNull(ExportPlace.load(appCtx))
        }
    }

    @Test fun simpleModeStillOffersThePlaceAndPicker() {
        val sd = tree("1A2B-3C4D:Film")
        withFolder(sd) {
            val p = Picker(); showPlace(p, simple = true)
            rule.onNodeWithText(Str.t(R.string.simple_save_video)).assertExists()
            rule.onNodeWithTag("exp:placeChange").performScrollTo().performClick()
            answer(p, sd)
            awaitPlace("1A2B-3C4D/Film")
        }
    }

    private fun pressText(id: Int) {
        rule.onNodeWithText(appCtx.getString(id)).performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun dialog(onCreate: (NewProjectSpec) -> Unit) {
        rule.setContent { KlippTheme { NewProjectDialog(onDismiss = {}, onCreate = onCreate) } }
        pressText(R.string.projectsscreen_advanced)
        pressText(R.string.projectsscreen_export_settings)
        tap("expTab:1")
    }

    @Test fun newProjectKeepsBothChoicesInReverseOrder() {
        val base = ExportSettings.load(appCtx, null)
        assertFalse(base.cbr)
        assertTrue(base.highProfile)
        var spec: NewProjectSpec? = null
        dialog { spec = it }
        sameFrame("exp:baseline", "exp:cbr", "create")
        assertEquals(base.copy(cbr = true, highProfile = false), spec!!.export)
        assertEquals(base, ExportSettings.load(appCtx, null))
    }

    @Test fun newProjectChoicesCanBeReverted() {
        val base = ExportSettings.load(appCtx, null)
        assertFalse(base.cbr)
        assertTrue(base.highProfile)
        var spec: NewProjectSpec? = null
        dialog { spec = it }
        sameFrame("exp:cbr", "exp:baseline")
        rule.onNodeWithTag("exp:cbr").assertIsSelected()
        rule.onNodeWithTag("exp:baseline").assertIsSelected()
        sameFrame("exp:high", "exp:vbr", "create")
        assertEquals(base, spec!!.export)
    }

    @Test fun warningUsesTheCodecActuallyEncodingTheUpscaledFile() {
        val caps = object : EncoderInfo by Phone(mapOf(MimeTypes.VIDEO_H264 to 720, MimeTypes.VIDEO_H265 to 2160)) {
            override fun rate(mime: String, w: Int, h: Int, fps: Double) =
                if (mime == MimeTypes.VIDEO_H265 && fps > 30) Support.NO else Support.YES
        }
        val s = ExportSettings(height = 1080, fps = 60.0, bitDepth = 10)
        rule.setContent {
            KlippTheme { ExportDialog(s, "film", 1280, 720, 59.94, 10.0, false, null,
                caps = caps, onDismiss = {}) { _, _ -> } }
        }
        rule.onNodeWithText(Str.t(R.string.exportui_note_upscaled)).assertExists()
        rule.onNodeWithText(Str.t(R.string.exportplan_ten_none)).assertExists()
        rule.onNodeWithText(Str.t(R.string.exportplan_rate_unlisted, "HEVC", fpsLabel(59.94))).assertExists()
        rule.onNodeWithText(Str.t(R.string.exportplan_rate_unlisted, "H.264", fpsLabel(59.94))).assertDoesNotExist()
        rule.onNodeWithTag("exp:summary").assertTextContains("HEVC", substring = true)
            .assertTextContains("SDR Rec.709 · 8-bit", substring = true)
        rule.onNodeWithTag("exp:go").assertIsEnabled()
    }

    private fun blockedHdr(stills: Boolean, simple: Boolean) {
        var started = false
        rule.setContent {
            KlippTheme { CompositionLocalProvider(LocalSimple provides simple) {
                ExportDialog(hdrSettings(), "film", 1920, 1080, 30.0, 10.0, true, "blocked",
                    hdrStills = stills, anyTenBit = false, caps = hlgPhone, onDismiss = {}) { _, _ -> started = true }
            } }
        }
        val reason = if (stills) R.string.app_hdr_blocked_stills else R.string.app_hdr_blocked
        val wrong = if (stills) R.string.app_hdr_blocked else R.string.app_hdr_blocked_stills
        assertTrue(noteShown(reason))
        assertFalse(noteShown(wrong))
        rule.onNodeWithTag("exp:summary").assertTextContains("SDR Rec.709 · 8-bit", substring = true)
        if (simple) tap("exp:go") else go()
        assertTrue(started)
    }

    @Test fun warningSeparatesAStillFromAGradeInSimpleMode() = blockedHdr(stills = true, simple = true)
    @Test fun warningSeparatesAGradeFromAStillInAdvancedMode() = blockedHdr(stills = false, simple = false)

    @Test @Config(sdk = [30, 35]) fun warningForTheSdEncoderFollowsDeviceRateAndSize() {
        val manufacturer = android.os.Build.MANUFACTURER
        val model = android.os.Build.MODEL
        try {
            ShadowBuild.setManufacturer("OnePlus")
            ShadowBuild.setModel("GM1913")
            var settings by mutableStateOf(ExportSettings(height = 480, fps = 30.0))
            rule.setContent { KlippTheme {
                ExportOptions(settings, 1080, 1920, 60.0, false, null, caps = hlgPhone) { settings = it }
            } }
            rule.onNodeWithTag("expTab:1").performClick()
            val note = Str.t(R.string.exportui_profile_sd_note, Str.t(R.string.exportui_profile_encoder))
            fun checkNote(expected: Boolean) {
                rule.waitForIdle()
                rule.onNodeWithTag("exp:high").assertExists()
                rule.onAllNodesWithText(note).assertCountEquals(if (expected) 1 else 0)
            }
            val affected = android.os.Build.VERSION.SDK_INT == 30
            checkNote(affected)
            rule.runOnIdle { settings = settings.copy(fps = 60.0) }
            checkNote(false)
            rule.runOnIdle { settings = settings.copy(fps = 25.0, height = 720) }
            checkNote(false)
            rule.runOnIdle { settings = settings.copy(height = 480) }
            checkNote(affected)
            rule.runOnIdle { ShadowBuild.setModel("GM1911"); settings = settings.copy(fps = 24.0) }
            checkNote(false)
        } finally {
            ShadowBuild.setManufacturer(manufacturer)
            ShadowBuild.setModel(model)
        }
    }

    @Test fun warningFileNameFallbackAndSanitizingReachBothSaveAndShare() {
        val calls = mutableListOf<String>()
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalSimple provides true) {
            ExportDialog(ExportSettings(), "Original", 1920, 1080, 25.0, 8.0, false, null, hasVideo = false,
                caps = hlgPhone, onDismiss = {}, onShare = { s, name -> assertTrue(s.soundOnly); calls += "share $name" }
            ) { s, name -> assertTrue(s.soundOnly); calls += "save $name" }
        } } }
        val field = rule.onNode(hasSetTextAction())
        field.performScrollTo().performTextReplacement("    ")
        tap("exp:go")
        tap("exp:share")
        field.performScrollTo().performTextReplacement("A/B:C?" + "x".repeat(90))
        tap("exp:go")
        tap("exp:share")
        val clean = "A_B_C_" + "x".repeat(74)
        assertEquals(listOf("save Original", "share Original", "save $clean", "share $clean"), calls)
    }
}
