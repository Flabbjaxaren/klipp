package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * Any speed for a clip, and the speed that makes it a given length ("fit to duration": a shot that must fill four
 * seconds, a clip that must end on the beat). The dock's steps are 25–400 % in six steps; this is what lies between.
 */
object SpeedFit {
    /** The speeds the app sets (percent): slower than this repeats frames by the dozen, faster drops nearly all. */
    const val MIN = 5.0
    const val MAX = 1000.0

    fun allowed(percent: Double) = percent.isFinite() && percent >= MIN - 1e-9 && percent <= MAX + 1e-9

    /** The speed (percent) at which a clip now [length] seconds long at speed [speed] (1 = normal) is [wanted] seconds long. */
    fun percentFor(length: Double, speed: Double, wanted: Double): Double? =
        if (wanted <= 0.0 || length <= 0.0 || speed <= 0.0) null else 100.0 * length * speed / wanted

    /** How long that clip is at [percent]. */
    fun lengthAt(length: Double, speed: Double, percent: Double): Double = length * speed * 100.0 / percent

    /** A typed speed ("73", "73,5", "73.5 %") → percent; null = not a speed. */
    fun parsePercent(text: String): Double? =
        plainDigits(text).trim().removeSuffix("%").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    /** A speed as shown: whole when it is whole, otherwise with up to two decimals ("73.5"; the locale's decimal sign). */
    fun text(percent: Double, locale: Locale = Locale.getDefault()): String {
        val r = Math.round(percent * 100.0) / 100.0
        if (r == Math.rint(r)) return r.toLong().toString()
        return String.format(locale, "%.2f", r).trimEnd { Character.digit(it, 10) == 0 }
    }

    /** Whether [percent] is one of [steps] (the dock's own steps, percent) – then no custom value is shown. */
    fun isStep(percent: Double, steps: Collection<Int>) = steps.any { kotlin.math.abs(percent - it) < 0.5 }
}

/**
 * A clip's speed typed, or its length: the two fields are one setting seen two ways – the one typed in last decides,
 * the other shows what it gives. The length is read as the app's timecode (digits from the right: "412" = 4 s 12
 * frames; "+12" = 12 frames longer).
 */
class SpeedAsk(val length: Float, speed: Float) {
    private val len0 = length.toDouble()
    private val sp0 = speed.toDouble().coerceAtLeast(1e-6)
    /** The speed field's text, and the length field's (empty = the length the speed gives is shown in its place). */
    var pct by mutableStateOf(SpeedFit.text(sp0 * 100.0))
        private set
    var len by mutableStateOf("")
        private set
    /** The length was typed last: it is what is asked for. */
    var byLength by mutableStateOf(false)
        private set

    /** The speed field as it was before a length was typed: an erased length gives it back. */
    private var typedPct = pct

    fun typeSpeed(text: String) { pct = text; typedPct = text; byLength = false; len = "" }

    fun typeLength(text: String) {
        len = text; byLength = text.isNotBlank()
        // (erased: the speed of its last digit – "4" = four frames – stayed, and was what OK set or refused)
        if (!byLength) pct = typedPct
        // (the speed that length gives, shown in the speed's own field)
        else wanted?.let { w -> SpeedFit.percentFor(len0, sp0, w) }?.let { pct = SpeedFit.text(it) }
    }

    /** The typed length (seconds), when the length is what was typed. */
    val wanted: Double? get() = if (byLength) parseTimecode(len, length)?.toDouble()?.takeIf { it > 0.0 } else null
    /** The speed asked for (percent): typed, or what the typed length takes; null = nothing readable. */
    val percent: Double? get() = if (byLength) wanted?.let { SpeedFit.percentFor(len0, sp0, it) } else SpeedFit.parsePercent(pct)
    val ok: Boolean get() = percent?.let { SpeedFit.allowed(it) } == true
    /** How long the clip gets (seconds); the clip's length now while nothing valid is typed. */
    val result: Double get() = wanted?.takeIf { ok } ?: percent?.takeIf { ok }?.let { SpeedFit.lengthAt(len0, sp0, it) } ?: len0

    /** Hands what was asked for on: a typed speed to [onSpeed] (percent), a typed length to [onLength] (seconds). */
    fun apply(onSpeed: (Double) -> Unit, onLength: (Double) -> Unit) {
        if (!ok) return
        val w = wanted
        if (w != null) onLength(w) else percent?.let(onSpeed)
    }
}

/** The fields of [SpeedDialog] and the line that says what they give. */
@Composable
internal fun SpeedFields(ask: SpeedAsk) {
    Column {
        TextInput(stringResource(R.string.speed_percent), ask.pct, focus = true, number = true, stacked = true, modifier = Modifier.testTag("speed:percent")) { ask.typeSpeed(it) }
        Spacer(Modifier.height(6.dp))
        TextInput(stringResource(R.string.speed_length), ask.len, number = true, stacked = true, placeholder = formatTcAt(ask.result, projectFps, nearest = true),
            modifier = Modifier.testTag("speed:length")) { ask.typeLength(it) }
        Spacer(Modifier.height(8.dp))
        val p = ask.percent
        Text(
            when {
                ask.ok && p != null -> stringResource(R.string.speed_result, SpeedFit.text(p), formatTcAt(ask.result, projectFps, nearest = true))
                p != null -> stringResource(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())
                else -> stringResource(R.string.speed_hint)
            },
            color = if (p != null && !ask.ok) K.Error else K.OnSurfaceVar, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 16.dp).testTag("speed:result"),
        )
    }
}

/** Speed › Custom: [onSpeed] gets a typed speed (percent), [onLength] a typed length (seconds). */
@Composable
internal fun SpeedDialog(length: Float, speed: Float, onDismiss: () -> Unit, onSpeed: (Double) -> Unit, onLength: (Double) -> Unit) {
    val ask = remember { SpeedAsk(length, speed) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.app_speed)) },
        text = {
            Column {
                SpeedFields(ask)
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            }
        },
        confirmButton = {
            FlatTextButton(onClick = { ask.apply(onSpeed, onLength) }, enabled = ask.ok, modifier = Modifier.testTag("speed:apply")) { Text(stringResource(R.string.app_ok)) }
        },
        dismissButton = { FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.app_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}
