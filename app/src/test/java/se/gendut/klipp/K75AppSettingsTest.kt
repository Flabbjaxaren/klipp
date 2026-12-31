package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.media3.common.MimeTypes
import se.gendut.klipp.engine.ExportSettings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.StorageUse
import se.gendut.klipp.engine.VideoPipeline

/** The app's settings, opened in the app: each choice takes effect and is there at the next start. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class K75AppSettingsTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val state = EditorState()
    private val app by lazy { K75AppRig(rule, { rule.activity }) }

    private fun page(name: String) {
        app.show(state)
        app.click("appSettings")
        app.click("set:cat:$name")
    }


    @Test fun startupAppliesStoredPreferencesAndSurvivesRemovedOptions() {
        val prefs = ctx.getSharedPreferences("klipp", 0)
        prefs.edit().remove("base").remove("accent").remove("waveDetail").apply()
        AppPrefs.apply(ctx)
        assertEquals(Base.DARK, K.base)
        assertEquals(Accent.LIME, K.accent)
        assertEquals(WaveDetail.NORMAL, WaveDetail.current)
        val scale = UiLook.SCALES.last()
        prefs.edit().putString("base", "GRAPHITE").putString("accent", "CYAN").putString("waveDetail", "MAX")
            .putFloat("uiScale", scale).putBoolean("immersive", true).putBoolean("haptics", false)
            .putInt("accentSeed", 0x00123456).apply()
        AppPrefs.apply(ctx)
        assertEquals(Base.GRAPHITE, K.base)
        assertEquals(Accent.CYAN, K.accent)
        assertEquals(WaveDetail.MAX, WaveDetail.current)
        assertEquals(0xFF123456.toInt(), K.customSeed)
        assertEquals(scale, UiLook.scale, 0f)
        assertTrue(UiLook.immersive)
        assertFalse(Haptics.enabled)
        prefs.edit().putString("base", "gone").putString("accent", "gone").putString("waveDetail", "gone").apply()
        AppPrefs.apply(ctx)
        assertEquals(Base.DARK, K.base)
        assertEquals(Accent.LIME, K.accent)
        assertEquals(WaveDetail.NORMAL, WaveDetail.current)
        assertEquals(scale, UiLook.scale, 0f)
    }

    @Test fun trackerPreferencesAreReadIndependentlyOfTransientWindowSettings() {
        val tracker = se.gendut.klipp.engine.WindowTracker
        val oldDensity = tracker.density
        val oldFaces = tracker.faces
        val oldSize = tracker.followSize
        try {
            assertEquals(1f, AppPrefs.trackDensity(ctx), 0f)
            assertFalse(AppPrefs.trackFaces(ctx))
            assertTrue(AppPrefs.trackFollowSize(ctx))
            AppPrefs.setTrackDensity(ctx, 1.5f)
            AppPrefs.setTrackFaces(ctx, true)
            AppPrefs.setTrackFollowSize(ctx, false)
            assertEquals(1.5f, tracker.density, 0f)
            assertTrue(tracker.faces)
            assertFalse(tracker.followSize)
            tracker.faces = false
            tracker.followSize = true
            tracker.density = 1f
            assertEquals(1.5f, AppPrefs.trackDensity(ctx), 0f)
            assertTrue(AppPrefs.trackFaces(ctx))
            assertFalse(AppPrefs.trackFollowSize(ctx))
        } finally {
            tracker.density = oldDensity
            tracker.faces = oldFaces
            tracker.followSize = oldSize
        }
    }

    private fun faceSettings(block: () -> Unit) {
        val prefs = ctx.getSharedPreferences("klipp", 0)
        val mode = prefs.getString("faceCompute", null)
        val failure = prefs.getString("faceGpuFailed", null)
        val last = org.robolectric.util.ReflectionHelpers.getStaticField<androidx.compose.runtime.MutableState<FaceCompute.Report?>>(
            FaceCompute::class.java, "last\$delegate")
        val previous = last.value
        try {
            FaceCompute.setMode(ctx, FaceCompute.Mode.AUTO)
            last.value = null
            page("pipeline")
            block()
        } finally {
            last.value = previous
            prefs.edit().putString("faceCompute", mode).putString("faceGpuFailed", failure).apply()
            FaceCompute.init(ctx)
        }
    }

    @Test fun faceDiagnosticsGiveTimePerFrameAndNeverReuseAnEarlierSuccess() = faceSettings {
        val info = rule.onNodeWithTag("set:faceInfo")
        fun report(path: FaceCompute.Path, outcome: String = "done", frames: Int = 4, calls: Int = 8, fallback: String? = null) {
            val stats = FaceCompute.Run(path)
            stats.frames.set(frames)
            stats.calls.set(calls)
            if (calls > 0) stats.callNs.set(18_000_000L)
            rule.runOnIdle { FaceCompute.report(stats, fallback, System.nanoTime(), outcome) }
            app.settle()
        }
        fun check(path: Int, ms: Int) {
            info.assertTextContains(ctx.getString(R.string.settings_face_last, ctx.getString(path), 4, ms), substring = true)
        }
        report(FaceCompute.Path.GPU)
        check(R.string.settings_face_path_gpu, 5)
        report(FaceCompute.Path.CPU, fallback = "delegate")
        check(R.string.settings_face_path_cpu_fallback, 5)
        report(FaceCompute.Path.YUNET, calls = 0)
        check(R.string.settings_face_path_yunet, 0)
        report(FaceCompute.Path.CPU)
        check(R.string.settings_face_path_cpu, 5)
        report(FaceCompute.Path.CPU, outcome = "cancelled")
        info.assertTextEquals(ctx.getString(R.string.settings_face_note))
        report(FaceCompute.Path.GPU)
        check(R.string.settings_face_path_gpu, 5)
        report(FaceCompute.Path.GPU, frames = 0, calls = 0)
        info.assertTextEquals(ctx.getString(R.string.settings_face_note))
    }

    @Test fun retryClearsRememberedGpuFailureAndEnablesAutomaticAnalysis() = faceSettings {
        rule.runOnIdle {
            FaceCompute.gpuFailed(ctx, FaceCompute.GpuFailure("run", IllegalStateException("gpu unavailable")))
            FaceCompute.init(ctx)
        }
        app.settle()
        assertFalse(FaceCompute.gpuFirst())
        val why = checkNotNull(FaceCompute.gpuFailure)
        rule.onNodeWithTag("set:faceInfo").assertTextContains(ctx.getString(R.string.settings_face_gpu_off, why), substring = true)
        app.reach("set:faceRetry")
        FaceCompute.init(ctx)
        assertTrue(FaceCompute.gpuFirst())
        assertFalse(app.shown("set:faceRetry"))
        app.choose("set:faceCompute", "faceCpu")
        FaceCompute.init(ctx)
        assertEquals(FaceCompute.Mode.CPU, FaceCompute.mode)
        assertFalse(FaceCompute.gpuFirst())
        assertFalse(app.shown("set:faceRetry"))
    }

    @Test fun guideTabsReplaceTheirSectionsInSettings() {
        page("grading")
        val titles = listOf(R.string.guide_step1_title, R.string.guide_film1_title, R.string.guide_lut1_title, R.string.guide_tip1_title)
        for ((index, count) in listOf(5, 2, 2, 3).withIndex()) {
            if (index != 0) app.reach("guide:tab$index")
            rule.onAllNodesWithTag("guide:item").assertCountEquals(count)
            rule.onNodeWithText(ctx.getString(titles[index])).assertExists()
            if (index > 0) rule.onNodeWithText(ctx.getString(titles[index - 1])).assertDoesNotExist()
        }
    }

    @Test fun draggingTheHueSavesTheReleasedPosition() {
        page("appearance")
        app.reach("accent:CUSTOM")
        val hue = rule.onNodeWithTag("accent:hue").performScrollTo()
        hue.performTouchInput { click(percentOffset(0.75f, 0.5f)) }
        app.settle()
        val atEnd = AppPrefs.customSeed(ctx)
        hue.performTouchInput { click(percentOffset(0.1f, 0.5f)) }
        app.settle()
        assertNotEquals(atEnd, AppPrefs.customSeed(ctx))
        hue.performTouchInput {
            down(percentOffset(0.1f, 0.5f))
            moveTo(percentOffset(0.75f, 0.5f))
            up()
        }
        app.settle()
        assertEquals(atEnd, AppPrefs.customSeed(ctx))
        assertEquals(atEnd, K.customSeed)
    }

    @Test fun timelineDefaultsApplyAtOnceAndAreKept() {
        page("timeline")
        app.reach("set:center")
        assertTrue(state.centerPlayhead)
        assertTrue(AppPrefs.centerDefault(ctx))
        app.reach("set:magnet")
        assertFalse(state.magnet)
        assertFalse(AppPrefs.magnetDefault(ctx))
        app.reach("set:addOnImport")
        assertTrue(AppPrefs.addOnImport(ctx))
        app.choose("set:capSec", "c1.5")
        assertEquals(1.5f, AppPrefs.captionSeconds(ctx), 0f)
        app.choose("set:waveDetail", "waveMax")
        assertEquals(WaveDetail.MAX, WaveDetail.current)
        assertEquals(WaveDetail.MAX, AppPrefs.waveDetail(ctx))
        app.reach("set:magnet")
        assertTrue(state.magnet)
    }

    @Test fun theStoredDefaultsAreReadWhenTheEditorOpens() {
        AppPrefs.setCenterDefault(ctx, true)
        AppPrefs.setMagnetDefault(ctx, false)
        app.show(state)
        assertTrue(state.centerPlayhead)
        assertFalse(state.magnet)
        assertFalse(state.experimental)
    }

    @Test fun anAccentOfOnesOwnFollowsTheStrip() {
        page("appearance")
        assertFalse("the strip belongs to the custom accent", app.shown("accent:hue"))
        app.reach("accent:CUSTOM")
        assertEquals(Accent.CUSTOM, AppPrefs.accent(ctx))
        val before = AppPrefs.customSeed(ctx)
        rule.onNodeWithTag("accent:hue").performScrollTo().performTouchInput { click(percentOffset(0.6f, 0.5f)) }
        app.settle()
        assertNotEquals(before, AppPrefs.customSeed(ctx))
        assertEquals(AppPrefs.customSeed(ctx), K.customSeed)
        app.reach("accent:CYAN")
        assertFalse(app.shown("accent:hue"))
        app.choose("set:uiScale", "ui1")
        assertEquals(UiLook.SCALES[1], UiLook.scale, 0f)
        assertEquals(UiLook.SCALES[1], AppPrefs.uiScale(ctx), 0f)
        app.reach("set:immersive")
        assertTrue(UiLook.immersive)
        assertTrue(AppPrefs.immersive(ctx))
    }

    @Test fun thePicturePipelinesChoices() {
        page("pipeline")
        val high = VideoPipeline.highPrecision
        app.reach("set:16f")
        assertEquals(!high, VideoPipeline.highPrecision)
        app.choose("set:previewShort", "pv720")
        assertEquals(720, VideoPipeline.previewShort)
        app.choose("set:renderFull", "rfFull")
        assertTrue(VideoPipeline.renderFull)
        val ten = VideoPipeline.displayTenBit
        app.reach("set:10display")
        assertEquals(!ten, VideoPipeline.displayTenBit)
        app.choose("set:toneMap", "tmCodec")
        assertEquals(1, VideoPipeline.hdrToneMap)
        app.choose("set:xiaomiLog", "xlogMilog")
        assertEquals(OpenDrt.Input.MILOG, CameraLog.xiaomiInput)
        assertEquals(OpenDrt.Input.MILOG, AppPrefs.xiaomiLog(ctx))
        app.choose("set:faceCompute", "faceCpu")
        assertEquals(FaceCompute.Mode.CPU, FaceCompute.mode)
        assertFalse("nothing to retry on the CPU", app.shown("set:faceRetry"))
    }

    @Test fun playbackFilesAndTheirLimits() {
        page("playback")
        rule.waitUntil(5000) { app.shown("set:storage") }
        app.reach("set:warnGb50")
        assertEquals(50, StorageUse.limitGb(ctx))
        app.reach("set:warnGb0")
        assertEquals(0, StorageUse.limitGb(ctx))
        val auto = RenderCache.auto
        app.reach("set:renderAuto")
        assertEquals(!auto, RenderCache.auto)
        val on = Proxies.enabled
        app.reach("proxyToggle")
        assertEquals(!on, Proxies.enabled)
        app.choose("proxySize", "ps720")
        assertEquals(720, Proxies.shortSide)
        app.choose("proxyQuality", "pq2")
        assertEquals(2, Proxies.quality)
        app.choose("proxyBits", "pb8")
        assertEquals(8, Proxies.bitDepth)
        // the RAW develops: asked first
        app.reach("set:clearMcraw")
        assertTrue(app.shown("set:clearMcraw:yes"))
        rule.onNodeWithText(Str.t(R.string.app_cancel)).performClick()
        app.settle()
        assertFalse(app.shown("set:clearMcraw:yes"))
    }

    @Test fun experimentalFeaturesComeAndGoWithTheirSwitch() {
        page("experimental")
        assertFalse(app.shown("set:magnetic"))
        app.reach("set:experimental")
        assertTrue(state.experimental)
        app.reach("set:magnetic")
        assertTrue(state.magnetic)
        app.reach("mode:simple")
        assertTrue(state.simple)
        assertEquals(Str.t(R.string.simple_mode_on), app.said.last())
        assertFalse("simple mode is always magnetic", app.shown("set:magnetic"))
        // off: advanced mode on tracks, the choices kept for later
        app.reach("set:experimental")
        assertFalse(state.simple)
        assertFalse(state.magnetic)
        assertFalse(AppPrefs.simpleMode(ctx))
        app.reach("set:experimental")
        assertTrue("the choice came back", state.simple)
        app.reach("mode:advanced")
        assertFalse(state.simple)
        assertTrue(state.magnetic)
        assertEquals(Str.t(R.string.simple_mode_off), app.said.last())
    }

    @Test fun simpleModesSettingsLeaveOutTheAdvancedPages() {
        AppPrefs.setExperimental(ctx, true)
        AppPrefs.setSimpleMode(ctx, true)
        rule.setContent { KlippTheme { SettingsScreen(onClose = {}, simple = true) } }
        app.settle()
        for (cat in listOf("pipeline", "playback", "export", "developer")) assertFalse(cat, app.shown("set:cat:$cat"))
        app.click("set:cat:timeline")
        assertFalse(app.shown("set:magnet"))
        assertFalse(app.shown("set:waveDetail"))
        rule.onNodeWithTag("set:addOnImport").assertIsDisplayed()
    }

    @Test fun tipsAreUnreadAgain() {
        AppPrefs.setTipSeen(ctx, TIPS.first().first)
        page("help")
        assertFalse(app.shown("set:tipsBack"))
        app.reach("set:showTips")
        assertFalse(AppPrefs.tipSeen(ctx, TIPS.first().first))
        assertTrue(app.shown("set:tipsBack"))
    }

    private fun seed(): ExportSettings {
        ExportSettings.save(ctx, null, ExportSettings().copy(codec = MimeTypes.VIDEO_H264,
            hdr = false, hlg = false, cbr = false, highProfile = true))
        return ExportSettings.load(ctx, null)
    }

    private fun press(vararg tags: String) {
        val actions = tags.map { tag ->
            checkNotNull(rule.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        }
        rule.runOnUiThread { actions.forEach { check(it()) } }
        rule.waitForIdle()
    }

    @Test fun exportDefaultsKeepBothChoicesAndRevert() {
        val base = seed()
        page("export")
        app.reach("expTab:1")
        press("exp:cbr", "exp:baseline")
        assertEquals(base.copy(cbr = true, highProfile = false), ExportSettings.load(ctx, null))
        press("exp:vbr", "exp:high")
        assertEquals(base, ExportSettings.load(ctx, null))
    }
}
