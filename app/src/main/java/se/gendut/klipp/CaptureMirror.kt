package se.gendut.klipp

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.positionInWindow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What lies over the monitor (the selection's outline and handles, safe zones, the color page's windows) shown in a
 * window of its own while the monitor's picture is copied from the app's window. The copy must not hold it (it would
 * stand in the picture under the live one, a ghost when it moves), so it is hidden in the app's window for the copy –
 * and the yellow outline went for 70 ms at the first blend mode pressed on a selected graphic (F0928, E-6, vivo). A
 * window copy reads the app's window alone: the mirror window over it is seen, never copied.
 */
internal object CaptureMirror {
    /** The mirror must have been on the screen this many frames and ms before the overlay below it goes (and after it is back). */
    const val SHOWN_FRAMES = 3
    const val SHOWN_MS = 34L
    /** At most this long to put the mirror up; then the overlay is hidden without one, as before. */
    const val OPEN_MS = 250L
    /** The mirror may lie this many pixels off; further off it is moved, and given up after [MOVES] moves. */
    const val SLACK_PX = 1
    const val MOVES = 2

    /**
     * Hides the overlay ([hide]) for [take] – only once the mirror from [open] is up (null: none could be shown, hidden
     * all the same) – and takes the mirror down ([close]) only after the overlay is back, cancelled or not.
     */
    suspend fun <M : Any, T> veiled(open: suspend () -> M?, hide: (Boolean) -> Unit, close: suspend (M) -> Unit, take: suspend () -> T): T {
        val mirror = try { open() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        hide(true)
        try {
            return take()
        } finally {
            hide(false)
            if (mirror != null) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try { close(mirror) } catch (_: Exception) { }
            }
        }
    }

    /** Counts frames until something has stood on the screen long enough ([SHOWN_FRAMES] and [SHOWN_MS]). */
    class Shown {
        private var frames = 0
        private var since = 0L
        /** [ready]: whether it is drawn now; false starts the count over. */
        fun done(nowMs: Long, ready: Boolean): Boolean {
            if (!ready) { frames = 0; return false }
            if (frames++ == 0) since = nowMs
            return frames > SHOWN_FRAMES && nowMs - since >= SHOWN_MS
        }
    }

    /** How far the mirror at [got] must move to lie at [want] (screen pixels); zero within [SLACK_PX]. */
    fun correction(want: Pair<Int, Int>, got: Pair<Int, Int>): Pair<Int, Int> {
        val dx = want.first - got.first
        val dy = want.second - got.second
        return if (abs(dx) <= SLACK_PX && abs(dy) <= SLACK_PX) 0 to 0 else dx to dy
    }

    private suspend fun stand(ready: () -> Boolean) {
        val shown = Shown()
        while (!shown.done(android.os.SystemClock.elapsedRealtime(), ready())) androidx.compose.runtime.withFrameNanos { }
    }

    class Window internal constructor(private val wm: android.view.WindowManager, private val view: android.view.View) {
        /** After the app's window shows the overlay again: until then the mirror is all of it that is seen. */
        suspend fun close() {
            try { kotlinx.coroutines.withTimeoutOrNull(OPEN_MS) { stand { true } } }
            finally { runCatching { wm.removeViewImmediate(view) } }
        }
    }

    /**
     * The overlay as [layer] last recorded it, at [at], in a window over [activity]'s that takes no touch – drawn and
     * where it belongs, or null (nothing shown).
     */
    suspend fun open(activity: android.app.Activity, layer: androidx.compose.ui.graphics.layer.GraphicsLayer,
                     at: androidx.compose.ui.layout.LayoutCoordinates): Window? {
        val root = activity.window?.decorView ?: return null
        val token = root.applicationWindowToken ?: return null
        val wm = activity.windowManager
        var view: android.view.View? = null
        try {
            return kotlinx.coroutines.withTimeoutOrNull(OPEN_MS) {
                if (!at.isAttached || layer.size.width <= 0 || layer.size.height <= 0) return@withTimeoutOrNull null
                val image = layer.toImageBitmap().asAndroidBitmap()
                if (!at.isAttached) return@withTimeoutOrNull null
                val p = at.positionInWindow()
                val inWindow = p.x.roundToInt() to p.y.roundToInt()
                var drawn = false
                val v = object : android.view.View(activity) {
                    override fun onDraw(canvas: android.graphics.Canvas) { canvas.drawBitmap(image, 0f, 0f, null); drawn = true }
                }
                val lp = android.view.WindowManager.LayoutParams(
                    image.width, image.height, android.view.WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    android.graphics.PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    x = inWindow.first
                    y = inWindow.second
                    this.token = token
                    windowAnimations = 0
                    title = "Klipp overlay mirror"
                    if (android.os.Build.VERSION.SDK_INT >= 28)
                        layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    if (android.os.Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
                }
                view = v
                wm.addView(v, lp)
                // (where a panel's x and y count from differs by version and inset mode: checked on the screen, moved if off)
                val rootAt = IntArray(2).also { root.getLocationOnScreen(it) }
                val want = rootAt[0] + inWindow.first to rootAt[1] + inWindow.second
                var moves = 0
                while (true) {
                    stand { drawn && v.isAttachedToWindow }
                    val got = IntArray(2).also { v.getLocationOnScreen(it) }
                    val (dx, dy) = correction(want, got[0] to got[1])
                    if (dx == 0 && dy == 0) break
                    if (moves++ >= MOVES) return@withTimeoutOrNull null
                    lp.x += dx
                    lp.y += dy
                    drawn = false
                    wm.updateViewLayout(v, lp)
                    v.invalidate()
                }
                Window(wm, v)
            }.also { if (it == null) view?.let { v -> runCatching { wm.removeViewImmediate(v) } } }
        } catch (e: kotlinx.coroutines.CancellationException) {
            view?.let { v -> runCatching { wm.removeViewImmediate(v) } }
            throw e
        } catch (_: Exception) {
            view?.let { v -> runCatching { wm.removeViewImmediate(v) } }
            return null
        }
    }
}
