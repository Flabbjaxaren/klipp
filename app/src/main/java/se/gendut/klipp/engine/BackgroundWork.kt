package se.gendut.klipp.engine

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The export goes first (plan PR 8, risk 9: decoders and encoders were shared without a policy). While an export runs,
 * the jobs that only make playback lighter – proxies, node cache, pre-rendering – start nothing new; one already running
 * stops and is done again afterwards, and the preview lets go of its decoders (it is reloaded when the export ends).
 *
 * The preview goes before them too when it is short of codecs ([previewFirst], F0928): while a blend mode is being tried
 * out, and after the phone took a codec back from a player. Not at every playback – a proxy stopped begins again from its
 * start, and is what makes heavy files playable. Main thread only.
 */
object BackgroundWork {
    /** An export is running (Compose state: the preview and the pre-rendering follow it). */
    var exporting by mutableStateOf(false)
        private set

    /** The preview needs the phone's codecs for itself (its own players go on). */
    var previewFirst by mutableStateOf(false)
        private set

    /** The jobs that only make playback lighter wait. */
    val held: Boolean get() = exporting || previewFirst

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()
    private var told = false

    /** [l] hears when the jobs must wait (true) and may go on (false). */
    fun listen(l: (Boolean) -> Unit) { listeners += l }

    private fun tell() {
        val on = held
        if (told == on) return
        told = on
        for (l in listeners) runCatching { l(on) }
    }

    fun export(on: Boolean) {
        if (exporting == on) return
        exporting = on
        se.gendut.klipp.CrashReport.note(if (on) "export: background work held, preview released" else "export: background work resumed")
        tell()
    }

    /** A blend mode is being tried out. */
    internal var trying = false
        private set
    private var codecLost = false
    /** Whether the preview plays: a hold after a lost codec lasts at least until it doesn't. */
    internal var busy: () -> Boolean = { false }

    internal fun trying(on: Boolean) {
        if (trying == on) return
        trying = on
        settle()
    }

    /** The blend modes of a photo are on the screen, its layer not made ready yet ([waitFor]). */
    private var opening = false

    /**
     * The jobs wait from now until [ready] returns, at most [limitMs]. For a photo whose blend modes were just opened: its
     * layer is made ready only once a seek under way can be hidden, and that seek waited for the very codecs the proxies
     * let go of first when the layer was made (F0928, 2 s on the S21 Ultra when the panel opened with a seek). By the time
     * [ready] returns the trial itself holds them ([trying]), so nothing starts in between.
     */
    internal suspend fun waitFor(limitMs: Long, ready: suspend () -> Unit) {
        opening = true
        settle()
        try {
            kotlinx.coroutines.withTimeoutOrNull(limitMs) { ready() }
        } finally {
            opening = false
            settle()
        }
    }

    /** The phone took a codec from the preview: the jobs let go of theirs at once, before the preview tries again. */
    internal fun codecLost() {
        codecLost = true
        main.removeCallbacks(lossOver)
        main.postDelayed(lossOver, LOSS_MS)
        settle()
    }

    private val lossOver = object : Runnable {
        override fun run() {
            if (busy()) { main.postDelayed(this, LOSS_MS); return }
            codecLost = false
            settle()
        }
    }

    private fun settle() {
        val on = trying || opening || codecLost
        if (previewFirst == on) return
        previewFirst = on
        se.gendut.klipp.CrashReport.note("preview: background work ${if (on) "held (${if (codecLost) "a codec was taken" else "a blend mode is tried out"})" else "resumed"}")
        tell()
    }

    internal const val LOSS_MS = 10_000L
}
