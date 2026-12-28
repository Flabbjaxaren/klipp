package se.gendut.klipp

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import se.gendut.klipp.engine.ProjectController

class MainActivity : ComponentActivity() {
    /** So we can save right away when the app goes to the background (the controller is created in setContent). */
    private var controller: ProjectController? = null

    override fun onDestroy() {
        if (McpBridge.activity === this) McpBridge.activity = null
        super.onDestroy()
    }

    /** Edit point diagnostics (PR 8.7), only from adb – see engine/CutTrace.kt. */
    private fun cutDiagnostics(i: android.content.Intent?) {
        if (i?.hasExtra("klipp_cuttrace") == true || i?.hasExtra("klipp_cutdiag") == true)
            se.gendut.klipp.engine.CutTrace.configure(i.getBooleanExtra("klipp_cuttrace", false), i.getIntExtra("klipp_cutdiag", 0))
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        cutDiagnostics(intent)
    }

    override fun onStart() {
        super.onStart()
        // (the program picture is drawn anew: back from the background its surface can be empty, see AppLife)
        AppLife.starts++
    }

    // the export's end is said on a screen the user sees; ended while none was resumed, it waits as a notice
    // full screen again when the app comes back (the system shows the bars for dialogs and other apps)
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) UiLook.applyBars(this)
    }

    private val keys = HardwareKeys { HardwareKeys.playPause?.invoke() }

    // (an Activity's own method, open to every app: lint takes androidx.core's restriction on its override for it)
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        if (keys.take(event.keyCode, event.action == android.view.KeyEvent.ACTION_DOWN, event.repeatCount > 0, currentFocus?.onCheckIsTextEditor() == true)) true
        else super.dispatchKeyEvent(event)

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) keys.touched()
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        se.gendut.klipp.engine.ExportJobs.watching = true
    }

    override fun onPause() {
        se.gendut.klipp.engine.ExportJobs.watching = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // save changes now – the process may be killed in the background before a delayed save has run
        controller?.saveNow()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // simple or advanced: first, before anything else writes a setting (a phone that used Klipp before stays advanced)
        runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            AppPrefs.initMode(applicationContext, updated = info.lastUpdateTime > info.firstInstallTime,
                hasProjects = java.io.File(filesDir, "projekt").list()?.isNotEmpty() == true)
        }
        se.gendut.klipp.engine.Perf.init(applicationContext)
        se.gendut.klipp.engine.GlStill.init(applicationContext)
        se.gendut.klipp.engine.FrameSnap.init(applicationContext)
        se.gendut.klipp.engine.HoldVideos.init(applicationContext)
        se.gendut.klipp.engine.FrameHook.install()
        BuildConfigShim.version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()
        CrashReport.install(applicationContext)
        // the first start in this process: an export marked as running was cut off with the old process (checked once
        // per process – the activity can come back with saved state after the process was killed)
        se.gendut.klipp.engine.ExportGuard.checkOnce(applicationContext)
        // an export's source copies left by a job the app's process died under (a running job's stay)
        applicationContext.let { c -> Thread({ runCatching { se.gendut.klipp.engine.ExportSources.sweep(c) } }, "export-src-sweep").start() }
        CrashReport.note("start ${BuildConfigShim.version}")
        // video pipeline settings (float, 10-bit surface) before the player
        se.gendut.klipp.engine.VideoPipeline.init(applicationContext)
        se.gendut.klipp.engine.Proxies.init(applicationContext)
        se.gendut.klipp.engine.CoverSizes.init(applicationContext)
        se.gendut.klipp.engine.NodeCache.init(applicationContext)
        // once per phone: may SDR video be sampled as YUV (super-whites kept)?
        se.gendut.klipp.engine.SdrYuvCheck.check(applicationContext)
        Str.init(applicationContext)
        se.gendut.klipp.engine.FrameHolds.init(applicationContext)
        se.gendut.klipp.engine.BlankFrame.init(applicationContext)
        cutDiagnostics(intent)
        se.gendut.klipp.engine.Reversals.init(applicationContext)
        se.gendut.klipp.engine.ProRes.init(applicationContext)
        se.gendut.klipp.engine.AudioRenders.init(applicationContext)
        se.gendut.klipp.engine.RenderCache.init(applicationContext)
        se.gendut.klipp.engine.Fonts.init(applicationContext)
        Type.init(applicationContext)
        se.gendut.klipp.engine.WindowTracker.density = AppPrefs.trackDensity(applicationContext)
        se.gendut.klipp.engine.CameraLog.xiaomiInput = AppPrefs.xiaomiLog(applicationContext)
        se.gendut.klipp.engine.WindowTracker.followSize = AppPrefs.trackFollowSize(applicationContext)
        se.gendut.klipp.engine.WindowTracker.faces = AppPrefs.trackFaces(applicationContext)
        se.gendut.klipp.engine.FaceCompute.init(applicationContext)
        se.gendut.klipp.engine.Spektra.init(applicationContext)
        // theme and haptics from settings (before anything is drawn)
        AppPrefs.apply(applicationContext)
        // the phone's encoders (export options) are read in the background – the export dialog then opens instantly
        Thread({ runCatching { se.gendut.klipp.engine.EncoderCaps.codecs; se.gendut.klipp.engine.EncoderCaps.hdrSupported } }, "encoders").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        val crash = CrashReport.takePending(applicationContext)
        McpBridge.activity = this
        if (AppPrefs.agentBridge(applicationContext)) McpBridge.start()
        // Klipp is dark in every base (KlippTheme is always a dark scheme): light bar icons whatever the system theme,
        // or a light system theme draws dark status icons on the dark app and a light scrim behind three-button navigation
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            KlippTheme {
                val toaster = remember { Toaster() }
                val scope = rememberCoroutineScope()
                val state = remember {
                    EditorState(emptyList()).apply {
                        playhead = 0f
                        markers = emptyList()
                        subtitle = Str.t(R.string.mainactivity_no_media_yet)
                    }
                }
                val controller = remember {
                    runCatching { ProjectController(applicationContext, state, scope) { se.gendut.klipp.engine.SaveFaults.heard(it); toaster.show(it) } }.getOrNull()
                }
                LaunchedEffect(controller) {
                    if (controller == null) toaster.show(Str.t(R.string.mainactivity_engine_failed))
                }
                val ui = remember { AppUi() }
                DisposableEffect(controller) {
                    this@MainActivity.controller = controller
                    McpBridge.attach(state, ui, controller)
                    onDispose {
                        if (this@MainActivity.controller === controller) this@MainActivity.controller = null
                        McpBridge.detach(state)
                        controller?.close()
                    }
                }
                if (controller != null) KlippApp(state, ui, controller = controller, toaster = toaster)
                else KlippApp(ui = ui, toaster = toaster)
                var report by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(crash) }
                report?.let { r ->
                    CrashDialog(r, onCopy = {
                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText(Str.t(R.string.mainactivity_crash_clip_label), r))
                        toaster.show(Str.t(R.string.mainactivity_crash_copied))
                        report = null
                    }, onDismiss = { report = null })
                }
            }
        }
    }
}
