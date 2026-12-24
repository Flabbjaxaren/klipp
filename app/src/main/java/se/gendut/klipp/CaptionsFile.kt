package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The captions sheet's File tab: a caption file in (it becomes a track of its own, and the captions are shown once they
 * are there) and a caption track out, as an .srt file saved where the user picks.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptionsFile(state: EditorState, backend: PropsBackend, onPart: (CaptionsPart) -> Unit) {
    val haptics = rememberHaptics()
    val tracks = backend.captionTracks
    // imported: on to the new track's captions
    val imports = remember { state.captionImports }
    LaunchedEffect(state.captionImports) { if (state.captionImports != imports) onPart(CaptionsPart.EXISTING) }
    val track = captionEditTrack(state, tracks)
    val chosen = tracks.firstOrNull { it.id == track }
    val count = chosen?.count ?: 0
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FileRow(Ic.Download, stringResource(R.string.titleui_caps_file_import), stringResource(R.string.titleui_caps_file_import_hint), true, true, "capsImport") {
            haptics.press(); backend.importCaptions()
        }
        FileRow(Ic.Export, stringResource(R.string.titleui_caps_file_save),
            if (chosen != null && count > 0) pluralStringResource(R.plurals.titleui_caps_file_lines, count, count, chosen.name) else stringResource(R.string.titleui_caps_file_save_none),
            false, count > 0, "capsExportSrt") { haptics.press(); track?.let { backend.exportCaptionsSrt(it) } }
        // (several tracks: which one is saved. Simple mode has the visible one – see captionEditTrack)
        if (tracks.size > 1 && !state.simple) {
            Text(stringResource(R.string.titleui_caps_file_track), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in tracks) SpringChip(t.name, t.id == track, { state.captionTrack = t.id }, Modifier.testTag("capsFileTrack:${t.id}"))
            }
        }
        if (count > 0) Text(stringResource(R.string.titleui_caps_file_note), color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

/** A wide button: an icon, what it does, and a line about it. [main]: in the accent. */
@Composable
private fun FileRow(icon: ImageVector, title: String, sub: String, main: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val fg = if (!enabled) K.Outline else if (main) K.OnPrimary else K.OnSurface
    Row(
        Modifier.fillMaxWidth().pressPop(src, 0.97f).heightIn(min = 68.dp).clip(RoundedCornerShape(18.dp)).background(if (main) K.Primary else K.SurfaceHigh)
            .clickable(enabled = enabled, interactionSource = src, indication = null, role = Role.Button, onClick = onClick).testTag(tag)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text(sub, color = if (main || !enabled) fg else K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 17.sp)
        }
    }
}
