package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.ProjectMatte
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.VideoPipeline

private val strField = Str::class.java.getDeclaredField("app").apply { isAccessible = true }

/** The application [Str] was given and keeps for the whole process, in that application's language; null = none. */
private var strApp: Any?
    get() = strField.get(null)
    set(value) = strField.set(null, value)

/** [Str] as in a new process: it reads the test's own application, whatever an earlier test gave to Str.init. */
class StrUnset : ExternalResource() {
    private var had: Any? = null

    override fun before() { had = strApp; strApp = null }
    override fun after() { strApp = had }
}

/**
 * What the app keeps for the whole process, put back after each test (the preferences are new for each one). The export
 * service is never started: [asked] holds the jobs it was asked for.
 */
class K75AppGlobals : ExternalResource() {
    val asked = mutableListOf<Long>()
    private var putBack: () -> Unit = {}
    private var strings: Any? = null

    override fun before() {
        val c = RuntimeEnvironment.getApplication()
        strings = strApp
        Str.init(c)
        val service = ExportJobs.startService
        val watching = ExportJobs.watching
        val accent = K.accent
        val base = K.base
        val seed = K.customSeed
        val haptics = Haptics.enabled
        val wave = WaveDetail.current
        val scale = UiLook.scale
        val immersive = UiLook.immersive
        val high = VideoPipeline.highPrecision
        val short = VideoPipeline.previewShort
        val full = VideoPipeline.renderFull
        val ten = VideoPipeline.displayTenBit
        val tone = VideoPipeline.hdrToneMap
        val log = CameraLog.xiaomiInput
        val face = FaceCompute.mode
        val proxies = Proxies.enabled
        val proxyShort = Proxies.shortSide
        val proxyQuality = Proxies.quality
        val proxyBits = Proxies.bitDepth
        val auto = RenderCache.auto
        val matte = ProjectMatte.value
        putBack = {
            ExportJobs.cancel(ExportJobs.Reason.USER)
            ExportJobs.status?.let { ExportJobs.ack(it.id) }
            ExportJobs.startService = service
            ExportJobs.watching = watching
            ExportGuard.notice = null
            ExportGuard.end(c)
            K.accent = accent
            K.base = base
            K.customSeed = seed
            Haptics.enabled = haptics
            WaveDetail.current = wave
            UiLook.scale = scale
            UiLook.immersive = immersive
            VideoPipeline.setHighPrecision(c, high)
            VideoPipeline.setPreviewShort(c, short)
            VideoPipeline.setRenderFull(c, full)
            VideoPipeline.setDisplayTenBit(c, ten)
            VideoPipeline.setHdrToneMap(c, tone)
            CameraLog.xiaomiInput = log
            FaceCompute.setMode(c, face)
            Proxies.switch(proxies)
            Proxies.setFormat(c, proxyShort, proxyQuality, proxyBits)
            RenderCache.setAuto(c, auto)
            RenderCache.renderAll = false
            RenderCache.renderRange = null
            RenderCache.halted = false
            ProjectMatte.value = matte
        }
        ExportJobs.startService = { _, id, _ -> asked += id }
        ExportJobs.watching = true
        ExportGuard.notice = null
    }

    override fun after() = try { putBack() } finally { strApp = strings }
}

/**
 * Klipp's whole screen in a test: with [film]'s real controller, or the prototype without one. With a controller there is a
 * real player, so [rule] comes from junit4.v2: the older rule runs effects unconfined, on whatever thread woke them, where
 * the phone always brings them back to the main thread (see AppEffectThreadTest).
 */
class K75AppRig(val rule: ComposeContentTestRule, private val activity: () -> ComponentActivity, private val film: ProjectCoverageFixture? = null) {
    val ui = AppUi()
    /** Every message the app showed, in order. */
    val said = mutableListOf<String>()
    private val toaster = Toaster()

    fun show(state: EditorState) {
        rule.setContent {
            KlippTheme {
                KlippApp(state, ui, film?.controller, toaster)
                LaunchedEffect(toaster.key) { toaster.message?.let { said += it } }
            }
        }
        settle()
    }

    /** What the screen asked of the controller is done, and what the controller answered is on the screen. */
    fun settle() {
        rule.waitForIdle()
        if (film != null) {
            film.run {}
            rule.waitForIdle()
            film.run {}
        }
        rule.waitForIdle()
    }

    fun click(tag: String) { rule.onNodeWithTag(tag).performClick(); settle() }

    /** The same for something in a scrolling page or dialog. */
    fun reach(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); settle() }

    /** Option [key] in the drop-down [tag]. */
    fun choose(tag: String, key: String) { reach(tag); reach("$tag:$key") }

    fun shown(tag: String): Boolean = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Waits for something read off the main thread. */
    fun await(tag: String) { rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() } }

    fun back() {
        rule.runOnUiThread { activity().onBackPressedDispatcher.onBackPressed() }
        settle()
    }
}
