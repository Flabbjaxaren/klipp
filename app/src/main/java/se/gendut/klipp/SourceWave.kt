package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.PeakLevels
import se.gendut.klipp.engine.Peaks

/** The height (0..1) of a waveform bar for peak [m]: in dB, −48 … 0, so quiet speech shows too (as the timeline's). */
internal fun waveHeight(m: Float): Float =
    if (m <= 0.002f) 0f else ((20f * kotlin.math.log10(m) + 48f) / 48f).coerceIn(0.03f, 1f)

/**
 * A sound in the source monitor, where a video has its picture (it was a black box): the whole file's waveform, straight
 * above the scrub bar and on its time scale, the part between the in and out points lit. Tapped or dragged on, it scrubs
 * as the bar does.
 */
@Composable
internal fun SourceWave(uri: Uri, duration: Double, pos: () -> Double, markIn: Double?, markOut: Double?, onSeek: (Double) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val peaks: PeakLevels? by produceState(Peaks.cachedLevels(uri), uri) {
        // (another file under the same item, relinked: not the old one's)
        value = Peaks.cachedLevels(uri)
        if (value == null) value = withContext(Dispatchers.IO) { Peaks.loadLevels(ctx, uri) }
    }
    val seek by rememberUpdatedState(onSeek)
    val dur by rememberUpdatedState(duration)
    Box(modifier.padding(horizontal = 20.dp).pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            fun t(x: Float) = (x / size.width * dur).coerceIn(0.0, dur)
            // (a finger held still wanders: see FingerLeash)
            val leash = FingerLeash.of(this)
            leash.start(down.position.x, down.uptimeMillis)
            seek(t(down.position.x)); down.consume()
            while (true) {
                val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!c.pressed) break
                seek(t(leash.at(c.position.x, c.uptimeMillis)))
                c.consume()
            }
        }
    }) {
        Canvas(Modifier.fillMaxSize().padding(vertical = 16.dp).testTag(if (peaks != null) "source:wave" else "source:wavePending")) {
            val mid = size.height / 2
            val p = peaks
            if (p == null || duration <= 0.0) {
                drawLine(K.OutlineVar, Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx())
                return@Canvas
            }
            val a = markIn ?: 0.0
            val b = markOut ?: duration
            fun x(t: Double) = (t / duration * size.width).toFloat()
            if (markIn != null || markOut != null) drawRect(K.Primary.copy(alpha = 0.10f), Offset(x(a), -16.dp.toPx()), Size((x(b) - x(a)).coerceAtLeast(0f), size.height + 32.dp.toPx()))
            val step = 3.dp.toPx()
            val dt = duration * step / size.width
            var k = 0
            while (k * step < size.width) {
                val t0 = k * dt
                val h = (waveHeight(p.peak(t0, t0 + dt)) * mid).coerceAtLeast(0.5.dp.toPx())
                val cx = (k + 0.5f) * step
                drawLine(if (t0 + dt / 2 in a..b) K.OnSurface else K.OutlineVar, Offset(cx, mid - h), Offset(cx, mid + h), 2.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
                k++
            }
            val at = x(pos().coerceIn(0.0, duration))
            drawLine(K.Mark, Offset(at, -16.dp.toPx()), Offset(at, size.height + 16.dp.toPx()), 2.dp.toPx())
        }
    }
}
