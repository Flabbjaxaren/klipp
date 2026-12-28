package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** First-run tips about the touch gestures, in this order (the key is saved when the tip has been read). */
internal val TIPS = listOf(
    "knife" to R.string.tip_knife,
    "edge" to R.string.tip_edge,
    "scrub" to R.string.tip_scrub,
    "undo" to R.string.tip_undo,
    "picture" to R.string.tip_picture,
    "text" to R.string.tip_text,
)

/**
 * Simple mode's tips: the same gestures where the strip has them, its own words where it differs (the handles and the
 * ruler; no loupe or slow scrubbing) and no transcript tip (simple mode has none). Read keys are shared with advanced.
 */
internal val SIMPLE_TIPS = listOf(
    "knife" to R.string.tip_knife,
    "edge" to R.string.tip_edge_simple,
    "scrub" to R.string.tip_scrub_simple,
    "undo" to R.string.tip_undo,
    "picture" to R.string.tip_picture,
)

/** The same gestures with the button that does the same (0 = there is none, the gesture is the only way). */
internal val TIP_BUTTONS = mapOf(
    "knife" to R.string.tip_knife_button,
    "undo" to R.string.tip_undo_button,
)

/** Changes when the tips are reset in Settings, so the tip card starts over at once. */
internal object TipsState {
    var revision by androidx.compose.runtime.mutableIntStateOf(0)
}

/** The tip's text size (sp). */
internal const val TIP_SIZE = 13f

/** The least the tip's text shrinks to: as large on the screen as at the ordinary text size, never larger than [TIP_SIZE] sp. */
internal fun tipFloor(density: Density): TextUnit = if (density.fontScale > 1f) with(density) { TIP_SIZE.dp.toSp() } else TIP_SIZE.sp

/** Shown once, ahead of the others, when two clips first meet without a transition: where the + adds one. */
internal val TRANSITION_TIP = "transition" to R.string.tip_transition

/**
 * One tip at a time over the timeline: "Next" shows the next one, × hides them all for good. [cutReady]: two video
 * clips meet somewhere without a transition (a + is on the edit point) – the transition tip comes first, once.
 */
@Composable
fun TipCard(visible: Boolean, modifier: Modifier = Modifier, simple: Boolean = false, cutReady: Boolean = false) {
    val ctx = LocalContext.current
    val tips = (if (cutReady) listOf(TRANSITION_TIP) else emptyList()) + if (simple) SIMPLE_TIPS else TIPS
    var current by remember(TipsState.revision, simple, cutReady) { mutableStateOf(tips.indexOfFirst { !AppPrefs.tipSeen(ctx, it.first) }) }
    AnimatedVisibility(
        visible && current >= 0, modifier = modifier,
        enter = slideInVertically(spring(0.7f, 400f)) { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut(),
    ) {
        val (key, text) = tips[current.coerceIn(0, tips.lastIndex)]
        Row(
            // (the tag before the padding: its bounds are the card's, not those of what is in it)
            Modifier.shadow(8.dp, RoundedCornerShape(22.dp)).clip(RoundedCornerShape(22.dp)).background(K.SurfaceHighest).testTag("tip:$key")
                .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Ic.Bulb, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            TipText(stringResource(text), Modifier.weight(1f))
            FlatTextButton(onClick = {
                AppPrefs.setTipSeen(ctx, key)
                current = tips.indexOfFirst { !AppPrefs.tipSeen(ctx, it.first) }
            }) { Text(stringResource(if (current < tips.lastIndex) R.string.tip_next else R.string.tip_done), fontWeight = FontWeight.Bold) }
            RoundIcon(Ic.Close, stringResource(R.string.tip_hide_all), modifier = Modifier.size(40.dp)) {
                (TIPS + TRANSITION_TIP).forEach { AppPrefs.setTipSeen(ctx, it.first) }
                current = -1
            }
        }
    }
}

/**
 * The tip's words in the room the card has. With larger text on a low screen (320×640 dp at 2×) the card had less room
 * than the words wanted and cut them halfway through a line. They shrink to the room now, no smaller than they are at the
 * ordinary text size; a tip that doesn't fit even so stays at that size and is scrolled in the card – never cut.
 * (The lines' height follows the size: the style's is in sp, and stayed as high as at the largest size.)
 */
@Composable
private fun TipText(text: String, modifier: Modifier) {
    val density = LocalDensity.current
    val floor = tipFloor(density)
    val lines = if (density.fontScale > 1f) 1.3.em else TextUnit.Unspecified
    BoxWithConstraints(modifier) {
        val room = maxHeight
        var scrolls by remember(text, room, floor) { mutableStateOf(false) }
        if (scrolls) Box(Modifier.heightIn(max = room).verticalScroll(rememberScrollState())) {
            androidx.compose.material3.Text(text, color = K.OnSurface, fontFamily = Type.Plain, fontSize = floor, lineHeight = lines,
                modifier = Modifier.testTag("tipText"))
        } else androidx.compose.material3.Text(text, color = K.OnSurface, fontFamily = Type.Plain, lineHeight = lines,
            autoSize = TextAutoSize.StepBased(minFontSize = floor, maxFontSize = TIP_SIZE.sp, stepSize = 0.5.sp),
            onTextLayout = { if (it.hasVisualOverflow && it.layoutInput.style.fontSize.value <= floor.value + 0.01f) scrolls = true },
            modifier = Modifier.heightIn(max = room).testTag("tipText"))
    }
}
