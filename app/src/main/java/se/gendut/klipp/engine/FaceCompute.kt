package se.gendut.klipp.engine

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import se.gendut.klipp.BuildConfig
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Where face following's Face Landmarker ([FaceLandmarks], Klipp's own MediaPipe build) runs: on the GPU first – the
 * default, "Automatic" – and on the CPU when the GPU can't be used, or always when the setting says "CPU –
 * compatibility". Person detection ([PersonDetector]) stays on the CPU: its GPU path gave wrong results in tests (no
 * persons found; the cause is not investigated).
 *
 * A GPU failure – the landmarker can't be made on the GPU, or a call on it fails – is remembered for this app version on
 * this system build: no more GPU tries there until the app or the system is updated or the setting is changed. The
 * analysis it happened in is run again from the start on the CPU ([WindowTracker.track]); what the GPU had found is
 * dropped, so a result never mixes the two. "No face found" is a result, not a failure; a cancelled analysis ends, and
 * isn't run again.
 *
 * MediaPipe makes its own GL context for the GPU (on its own thread, never the preview's or the export's); one face
 * analysis at a time uses it ([gpuSlot]) – one started meanwhile runs on the CPU.
 */
object FaceCompute {
    private const val TAG = "FaceCompute"
    private const val KEY_MODE = "faceCompute"
    private const val KEY_FAILED = "faceGpuFailed"

    enum class Mode(val key: String) { AUTO("auto"), CPU("cpu") }
    enum class Path { GPU, CPU, YUNET }

    /** A failure of the GPU path (making the landmarker, or a call on it). */
    class GpuFailure(val stage: String, cause: Throwable) : RuntimeException("GPU $stage: ${cause.message ?: cause.javaClass.simpleName}", cause)

    var mode by mutableStateOf(Mode.AUTO)
        private set
    /** Why face analysis stays on the CPU on this phone (a GPU failure in this app version and system build), or null. */
    var gpuFailure by mutableStateOf<String?>(null)
        private set
    /** The last face analysis: the settings' diagnostics and the test bridge. */
    var last by mutableStateOf<Report?>(null)
        private set
    /** GPU failures that sent an analysis to the CPU in this run of the app – the editor tells each one, briefly. */
    var fallbacks by mutableIntStateOf(0)
        private set

    internal val gpuSlot = Semaphore(1)

    /** This app version on this system build: a remembered GPU failure holds only for it. */
    private fun stamp() = "${BuildConfig.VERSION_CODE}|${Build.FINGERPRINT}"

    private fun prefs(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)

    fun init(c: Context) {
        val p = prefs(c)
        mode = if (p.getString(KEY_MODE, null) == Mode.CPU.key) Mode.CPU else Mode.AUTO
        gpuFailure = p.getString(KEY_FAILED, null)?.let { s ->
            val stamp = stamp()
            if (s.startsWith("$stamp|")) s.removePrefix("$stamp|") else { p.edit().remove(KEY_FAILED).apply(); null }
        }
    }

    /** The setting; changing it also forgets a GPU failure (Automatic tries the GPU again). */
    fun setMode(c: Context, m: Mode) {
        mode = m
        gpuFailure = null
        prefs(c).edit().putString(KEY_MODE, m.key).remove(KEY_FAILED).apply()
    }

    /** Whether the next face analysis tries the GPU first. */
    fun gpuFirst(): Boolean = mode == Mode.AUTO && gpuFailure == null

    /**
     * A failure's reason, short, for the settings line and the report: the stage and the error's core (MediaPipe's
     * messages name whole graph nodes – the core is what follows "failed: ["). The whole error goes to the log.
     */
    internal fun reason(e: GpuFailure): String {
        val m = (e.cause?.message ?: e.cause?.javaClass?.simpleName ?: "").replace(Regex("\\s+"), " ").trim()
        val core = m.indexOf("failed: [").takeIf { it >= 0 }?.let { m.substring(it + 8) } ?: m
        val s = "GPU ${e.stage}: $core"
        return if (s.length > 120) s.take(119) + "…" else s
    }

    internal fun gpuFailed(c: Context, e: GpuFailure) {
        val why = reason(e)
        Log.w(TAG, "face analysis: GPU failed, running it again on the CPU", e)
        gpuFailure = why
        prefs(c).edit().putString(KEY_FAILED, "${stamp()}|$why").apply()
        Handler(Looper.getMainLooper()).post { fallbacks++ }
    }

    /** What one face analysis used and cost. Times in ms. */
    class Report(
        val path: Path,
        /** The GPU failure that sent this analysis to the CPU, or null. */
        val fellBack: String?,
        /** Making the landmarkers (all of them, both directions). */
        val initMs: Double,
        val landmarkers: Int,
        /** Landmarker calls (one per frame, plus the search tiles) and their time. */
        val calls: Int,
        val callMs: Double,
        val frames: Int,
        /** Frames where the followed face was found. */
        val found: Int,
        /** The whole analysis (decoding, following, a GPU attempt before a fallback). */
        val ms: Double,
        /** done | cancelled | failed */
        val outcome: String,
    ) {
        fun summary(): String = "$path" + (fellBack?.let { " (GPU failed: $it)" } ?: "")
    }

    /** One run's counters (forward and backward add to them from their own threads). */
    class Run(val path: Path) {
        val initNs = AtomicLong()
        val landmarkers = AtomicInteger()
        val calls = AtomicInteger()
        val callNs = AtomicLong()
        val frames = AtomicInteger()
        val found = AtomicInteger()
    }

    /**
     * One face analysis, [follow]ed on the GPU first: on a [GpuFailure] the GPU is remembered as failed, [onRestart] says
     * the samples so far are void, and the analysis runs again from the start on the CPU. Cancelled meanwhile, it ends –
     * no CPU run. Any other failure is the analysis's own and is thrown as it is. Each run is told in [last].
     */
    internal suspend fun <T> gpuFirst(c: Context, onRestart: () -> Unit, follow: suspend (gpu: Boolean, stats: Run) -> T): T {
        val t0 = System.nanoTime()
        fun outcome(e: Throwable) = if (e is CancellationException) "cancelled" else "failed"
        var fellBack: String? = null
        if (gpuFirst() && gpuSlot.tryAcquire()) {
            val stats = Run(Path.GPU)
            try {
                return follow(true, stats).also { report(stats, null, t0, "done") }
            } catch (e: GpuFailure) {
                try {
                    currentCoroutineContext().ensureActive()
                } catch (ce: CancellationException) {
                    report(stats, null, t0, "cancelled"); throw ce
                }
                gpuFailed(c, e)
                fellBack = reason(e)
                onRestart()
            } catch (e: Throwable) {
                report(stats, null, t0, outcome(e))
                throw e
            } finally {
                gpuSlot.release()
            }
        }
        // the CPU: by the setting, after a GPU failure (from the start, nothing of the GPU run kept), or the GPU busy
        val stats = Run(Path.CPU)
        try {
            return follow(false, stats).also { report(stats, fellBack, t0, "done") }
        } catch (e: Throwable) {
            report(stats, fellBack, t0, outcome(e))
            throw e
        }
    }

    internal fun report(run: Run, fellBack: String?, t0: Long, outcome: String) {
        val r = Report(run.path, fellBack, run.initNs.get() / 1e6, run.landmarkers.get(), run.calls.get(), run.callNs.get() / 1e6,
            run.frames.get(), run.found.get(), (System.nanoTime() - t0) / 1e6, outcome)
        last = r
        // (local diagnostics only: one line per face analysis)
        Log.i(TAG, "face analysis $outcome on ${r.summary()}: ${r.frames} frames (face in ${r.found}), ${r.landmarkers} landmarkers " +
            "made in ${r.initMs.toInt()} ms, ${r.calls} calls ${r.callMs.toInt()} ms, ${r.ms.toInt()} ms in all")
    }

    /** For the bug report: the setting and what the last analysis used. */
    fun summary(): String = "Face analysis: ${mode.key}" + (gpuFailure?.let { ", GPU off here ($it)" } ?: "") +
        (last?.let { ", last ${it.summary()}" } ?: "")

    /**
     * Test builds only (TEST_HOOKS – the release build has no way to set it): a GPU fault to inject, "init" (making a
     * GPU landmarker fails) or "run:N" (the Nth GPU call of an analysis fails).
     */
    @Volatile var fault: String? = null

    /** Test builds only: the analysed frames (forward, counted from 0) whose luma WindowTracker dumps. */
    @Volatile var dump: Set<Int> = emptySet()

    /** Test builds only: log each followed frame (FaceTrace). */
    @Volatile var trace = false

    internal fun injected(gpu: Boolean, stage: String, call: Int): Boolean {
        if (!BuildConfig.TEST_HOOKS || !gpu) return false
        val f = fault ?: return false
        return f == stage || (stage == "run" && f.startsWith("run:") && f.substringAfter(':').toIntOrNull() == call)
    }
}
