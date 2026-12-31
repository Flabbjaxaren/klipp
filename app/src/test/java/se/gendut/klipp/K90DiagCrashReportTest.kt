package se.gendut.klipp

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivityManager
import java.io.File
import java.io.IOException
import java.io.InputStream

/** The trace Android kept with an exit. */
@Implements(value = ApplicationExitInfo::class, minSdk = 30)
class K90DiagExitTrace : org.robolectric.shadows.ShadowApplicationExitInfo() {
    var source: () -> InputStream? = { null }
    @Implementation override fun getTraceInputStream(): InputStream? = source()
}

/** Each test is a process of its own: CrashReport's once-per-process state is new, and put back afterwards. */
class K90DiagProcess : ExternalResource() {
    private fun hidden(name: String) = CrashReport::class.java.getDeclaredField(name).apply { isAccessible = true }
    private val fields = listOf("installed", "pendingTaken", "app").map { hidden(it) }
    @Suppress("UNCHECKED_CAST") private val trail = hidden("trail").get(CrashReport) as ArrayDeque<String>
    private val values = fields.map { it.get(CrashReport) }
    private val events = CrashReport.trail()
    private val handler = Thread.getDefaultUncaughtExceptionHandler()
    private val version = BuildConfigShim.version

    fun drain() {
        val writer = hidden("writer").get(CrashReport) as java.util.concurrent.ExecutorService
        writer.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun set(to: List<Any?>, notes: List<String>) {
        drain()
        fields.forEachIndexed { i, f -> f.set(CrashReport, to[i]) }
        synchronized(trail) { trail.clear(); trail.addAll(notes) }
    }
    fun restart() = set(listOf(false, false, null), emptyList())
    override fun before() { restart(); BuildConfigShim.version = "0.24.0" }
    override fun after() { set(values, events); Thread.setDefaultUncaughtExceptionHandler(handler); BuildConfigShim.version = version }
}

/** Crash reports from the crash in one process to the text shown in the next. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90DiagExitTrace::class])
class K90DiagCrashReportTest {
    @get:Rule val process = K90DiagProcess()
    private val app = RuntimeEnvironment.getApplication()
    private val report = File(app.filesDir, "senaste_krasch.txt")
    private val trail = File(app.filesDir, "spar.txt")
    private val previousTrail = File(app.filesDir, "spar_forra.txt")

    private fun exit(reason: Int, version: String? = "Klipp 0.22.9", description: String? = null, trace: () -> InputStream? = { null }) {
        val info = ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder().setReason(reason).setTimestamp(1_700_000_000_000)
            .setDescription(description).setProcessStateSummary(version?.toByteArray()).build()
        Shadow.extract<K90DiagExitTrace>(info).source = trace
        shadowOf(app.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(info)
    }

    /** The trail is written on a thread of its own: waits until [f] holds all of it. */
    private fun awaitTrail(f: File) {
        val text = CrashReport.trail().joinToString("\n")
        process.drain()
        assertEquals(text, f.readText())
    }

    @Test fun aCrashIsReportedInTheNextProcessWithWhatLedToIt() {
        trail.writeText("the run before")
        val passedOn = ArrayList<Pair<Thread, Throwable>>()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> passedOn.add(t to e) }
        CrashReport.note("before install: nowhere to write it")
        CrashReport.install(app)
        assertEquals("the run before", previousTrail.readText())
        assertFalse(trail.exists())
        val ours = Thread.getDefaultUncaughtExceptionHandler()!!
        CrashReport.install(app)
        assertSame("installed once", ours, Thread.getDefaultUncaughtExceptionHandler())

        CrashReport.note("opened Beach")
        val thread = Thread("decoder")
        val error = IllegalStateException("bad frame")
        ours.uncaughtException(thread, error)
        assertEquals("Android's own handler still ends the app", listOf<Pair<Thread, Throwable>>(thread to error), passedOn)

        process.restart()
        val text = CrashReport.takePending(app)!!
        assertTrue(text, text.startsWith("Klipp 0.24.0 · Android ${Build.VERSION.RELEASE} (API 35) · ${Build.MANUFACTURER} ${Build.MODEL} · "))
        assertTrue(text, text.contains("Thread: decoder\n\njava.lang.IllegalStateException: bad frame\n\tat "))
        assertTrue(text, text.substringAfter("Recent events:\n").matches(Regex("\\d\\d:\\d\\d:\\d\\d\\.\\d{3}  opened Beach")))
        assertFalse("shown once", report.exists())
        assertNull(CrashReport.takePending(app))
    }

    @Test fun aReportThatCannotBeWrittenOrReadStopsNothing() {
        report.mkdir()
        Thread.setDefaultUncaughtExceptionHandler(null)
        CrashReport.install(app)
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread("a"), IOException("no handler before ours"))
        assertTrue(report.isDirectory)
        // thrown away, and there is no exit in Android's history either
        assertNull(CrashReport.takePending(app))
        assertFalse(report.exists())
    }

    @Test fun theTrailKeepsTheLastFortyEventsInBothFiles() {
        CrashReport.install(app)
        repeat(45) { CrashReport.note("event $it") }
        assertEquals((5..44).map { "event $it" }, CrashReport.trail().map { it.substringAfter("  ") })
        awaitTrail(trail)
        awaitTrail(File(app.getExternalFilesDir(null), "spar.txt"))
    }

    @Test fun withoutExternalStorageOrExitHistoryTheTrailIsStillKept() {
        val bare = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == ACTIVITY_SERVICE) null else super.getSystemService(name)
            override fun getExternalFilesDir(type: String?): File? = null
        }
        CrashReport.install(bare)
        for (event in listOf("first", "second")) { CrashReport.note(event); awaitTrail(trail) }
        assertNull(CrashReport.takePending(bare))
    }

    @Test fun aFreezeShowsTheMainThreadBeforeTheRestOfALongTrace() {
        report.writeText(" \n")
        previousTrail.writeText("scrubbing")
        val oom = "exception_class: \"java.lang.OutOfMemoryError\"\n"
        val trace = oom + oom + "exception_class: \"java.io.IOException\"\n" + "x".repeat(7_000) +
            "\n\n\"main\" prio=5\n  at android.os.Looper.loop\n\n\"Binder\" prio=5\n"
        exit(ApplicationExitInfo.REASON_ANR, description = "Input dispatching timed out") { trace.byteInputStream() }
        val text = CrashReport.takePending(app)!!
        assertTrue(text, text.startsWith("Klipp 0.22.9 · Android "))
        val at = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(1_700_000_000_000))
        assertEquals("$at\nType: app not responding\nInput dispatching timed out\n\n" +
            "Earlier crashes in the log: java.lang.OutOfMemoryError, java.io.IOException\n" +
            "Main thread:\n\"main\" prio=5\n  at android.os.Looper.loop\n\n" + trace.take(6_000) +
            "\n\nRecent events before the crash:\nscrubbing", text.substringAfter('\n'))
        assertFalse("the blank report is gone", report.exists())
        process.restart()
        assertNull("the same exit isn't told again", CrashReport.takePending(app))
    }

    @Test fun aNativeCrashIsDecoded() {
        val trace = k90DiagTombstone { int(6, 5); signal("SIGSEGV", "SEGV_MAPERR"); thread(5, "export") { frame(0x1a, "libx.so", "render") } }
        exit(ApplicationExitInfo.REASON_CRASH_NATIVE) { trace.inputStream() }
        val text = CrashReport.takePending(app)!!
        assertTrue(text, text.contains("Type: native crash\n\n\nSignal: SIGSEGV (SEGV_MAPERR)\n\nCrashing thread:\nThread \"export\" (5)\n  #00 pc 1a  libx.so  render\n"))
        assertTrue(text, text.endsWith("(no trail – the crash happened in a version without a trail)"))
    }

    @Test fun aNativeCrashThatIsNoTombstoneIsShownAsText() {
        exit(ApplicationExitInfo.REASON_CRASH_NATIVE, version = null) { "\n\"main\" cut off".byteInputStream() }
        val text = CrashReport.takePending(app)!!
        assertTrue(text, text.startsWith("Klipp unknown version (before 0.15.3) · Android "))
        assertTrue(text, text.contains("Main thread:\n\"main\" cut off\n\n\n\"main\" cut off\n\n(no trail"))
    }

    @Test fun aCrashWhoseTraceCannotBeReadIsStillTold() {
        exit(ApplicationExitInfo.REASON_CRASH, description = "crash") { throw IOException("gone") }
        assertTrue(CrashReport.takePending(app)!!.contains("Type: crash\ncrash\n\n\n\n(no trail"))
    }

    @Test fun aCrashWithoutATraceIsStillTold() {
        exit(ApplicationExitInfo.REASON_CRASH)
        assertTrue(CrashReport.takePending(app)!!.contains("Type: crash\n\n\n\n\n(no trail"))
    }

    @Test fun anAppTheUserClosedDidNotCrash() {
        exit(ApplicationExitInfo.REASON_USER_REQUESTED)
        assertNull(CrashReport.takePending(app))
    }
}

/** Android 10 has no exit history: only the app's own report, without the chip's name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class K90DiagCrashReportAndroid10Test {
    @get:Rule val process = K90DiagProcess()

    @Test fun theAppsOwnReportIsAllThereIs() {
        val app = RuntimeEnvironment.getApplication()
        assertNull(CrashReport.takePending(app))
        process.restart()
        Thread.setDefaultUncaughtExceptionHandler(null)
        CrashReport.install(app)
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread("main"), IllegalStateException("old phone"))
        val lines = CrashReport.takePending(app)!!.lines()
        assertEquals("Klipp 0.24.0 · Android ${Build.VERSION.RELEASE} (API 29) · ${Build.MANUFACTURER} ${Build.MODEL}", lines[0])
        assertTrue("java.lang.IllegalStateException: old phone" in lines)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-xxhdpi")
class K90DiagCrashDialogTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theReportIsCutCopiedAndClosed() {
        val done = ArrayList<String>()
        var text by mutableStateOf("Type: crash " + "x".repeat(4_000) + "TAIL")
        var copy by mutableStateOf<() -> Unit>({ done.add("copy") })
        var close by mutableStateOf<() -> Unit>({ done.add("close") })
        var parent by mutableIntStateOf(0)
        rule.setContent { KlippTheme { if (parent >= 0) CrashDialog(text, copy, close) } }
        rule.onNodeWithText("Klipp closed unexpectedly last time").assertIsDisplayed()
        rule.onNodeWithText("Type: crash", substring = true).assertIsDisplayed()
        rule.onNodeWithText("TAIL", substring = true).assertDoesNotExist()
        rule.runOnIdle { parent++ }
        rule.onNodeWithText("Copy report").performClick()
        rule.runOnIdle { text = "Type: native crash"; copy = { done.add("copy 2") } }
        rule.onNodeWithText("Type: native crash", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Copy report").performClick()
        rule.runOnIdle { close = { done.add("close 2") } }
        rule.onNodeWithText("Close").performClick()
        rule.runOnIdle { assertEquals(listOf("copy", "copy 2", "close 2"), done) }
    }
}
