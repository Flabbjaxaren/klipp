package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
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
}
