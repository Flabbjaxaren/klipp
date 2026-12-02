package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Long-press help: a long press on a control shows what it does; a tap or a drag works as before. Clickable controls
 * take it as their own long click ([longHelp] in a combinedClickable), labels through [helpOnLongPress]. The text is
 * looked up by the control's tag ([HelpTexts]) and shows in [HelpHost] (one, at the app's root).
 */
object Help {
    var shown by mutableStateOf<Pair<String, String>?>(null)
}

/** A long press on a label (a text, a slider's name) shows [text]; nothing when there is none. */
fun Modifier.helpOnLongPress(title: String, text: String?): Modifier =
    if (text == null) this else this.pointerInput(title, text) { detectTapGestures(onLongPress = { Help.shown = title to text }) }

/** For a control's own combinedClickable: the long click that shows the help, or null when there is none. */
fun longHelp(title: String, text: String?): (() -> Unit)? = text?.let { t -> { Help.shown = title to t } }

/** The help card: over a light dim (the screen stays readable behind it), the control's name and what it does. A tap closes it. */
@Composable
fun HelpHost() {
    val h = Help.shown ?: return
    androidx.compose.ui.window.Dialog(onDismissRequest = { Help.shown = null }) {
        val view = LocalView.current
        SideEffect { (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.setDimAmount(0.25f) }
        val shape = RoundedCornerShape(24.dp)
        Column(
            Modifier.widthIn(max = 360.dp).clip(shape).background(K.SurfaceHigh.copy(alpha = 0.92f)).border(1.dp, K.OutlineVar.copy(alpha = 0.6f), shape)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { Help.shown = null }
                .padding(horizontal = 20.dp, vertical = 18.dp).testTag("helpCard"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(K.PrimaryContainer), contentAlignment = Alignment.Center) {
                    Text("?", color = K.PrimarySoft, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Text(h.first, color = K.OnSurface, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(h.second, color = K.OnSurfaceVar, fontSize = 14.sp, lineHeight = 21.sp)
            Text(stringResource(R.string.help_tap_to_close), color = K.Outline, fontSize = 11.sp, modifier = Modifier.align(Alignment.End))
        }
    }
}
