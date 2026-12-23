package se.gendut.klipp.engine

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * Diagnostics for edit points in playback (plan PR 8.7). Off unless the app is started with the intent extras below –
 * not a user setting:
 *
 *   adb shell am start -n <package>/se.gendut.klipp.MainActivity --ez klipp_cuttrace true --ei klipp_cutdiag 0|1|2|3
 *
 * Every event goes to logcat (tag `KlippCut`) and to a buffer the agent bridge reads (tool `cut_trace`), with [System.nanoTime] – the same monotonic clock as
 * `adb logcat -v monotonic` – so events from the main player, the edit point layer and the video chain line up.
 * What a line tells: `pos` = a player's reported position, `tex` = a frame reached a layer's TextureView (its
 * SurfaceTexture time), `gl` = the video chain handed a frame to its surface (not yet that it was on the screen), `vis` =
 * whether the app shows the layer. What was actually on the screen is measured separately (screen recording of
 * frame-coded clips, tools/framecode).
 */
object CutTrace {
    var on by androidx.compose.runtime.mutableStateOf(false)
        private set

    /**
     * 0 = normal; 1 = no edit point layer (the main player alone); 2 = the edit point layer plays but never takes over;
     * 3 = normal, and the edit point layer shows a red mark (where it is seen).
     * (Compose state: a change takes the edit point layer away or brings it back at once.)
     */
    var mode by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /**
     * Diagnostics: clips with motion blur get the edit point layer too – normally they are left to the main player (the
     * layer's clock gave them the wrong frame's values, plan risk 6; fixed and measured for stabilization, not yet for
     * motion blur).
     */
    var stabHandoff by androidx.compose.runtime.mutableStateOf(false)

    fun configure(trace: Boolean, diagMode: Int) {
        on = trace
        mode = diagMode.coerceIn(0, 3)
        // (the frames go through the one frame hook, which logs them while the trace runs – see FrameHook)
        FrameHook.install()
        androidx.media3.effect.KlippPrecision.compositeTrace = if (trace) androidx.media3.effect.KlippPrecision.CompositeTrace { line -> log("comp", line) } else null
        androidx.media3.exoplayer.KlippPeriodTrace.listener =
            if (trace) androidx.media3.exoplayer.KlippPeriodTrace.Listener { line -> log("comp", line) } else null
        log("config", "trace=$trace mode=$mode")
    }

    // the lines kept in the app too (the phone may throttle an app's logcat output): read with the bridge's cut_trace
    private val lines = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val count = java.util.concurrent.atomic.AtomicInteger()

    /** Diagnostics (test runs): the paused landing as before test 588 – layer seeks, layer wait, held surface. */
    @Volatile var before588 = false
    @Volatile var playerScrub = "auto"
    /** Test runs: the frame grabber's stills get stronger colours, as on phones that convert them (StillColor). */
    @Volatile var grabberColors = false

    /** Diagnostics: only these kinds, without turning the trace on (it changes the frame path's timing). */
    @Volatile var only: Set<String> = emptySet()

    fun log(kind: String, msg: String) {
        if (!on && kind !in only) return
        val line = "${System.nanoTime()} $kind $msg"
        Log.i("KlippCut", line)
        lines.add(line)
        if (count.incrementAndGet() > 200_000) { lines.poll(); count.decrementAndGet() }
    }

    /** The lines since the last call (and forgets them). */
    fun drain(): String {
        val sb = StringBuilder()
        while (true) { val l = lines.poll() ?: break; count.decrementAndGet(); sb.append(l).append('\n') }
        return sb.toString()
    }
}
