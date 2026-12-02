package se.gendut.klipp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.Matte
import se.gendut.klipp.engine.ProjectMatte

/** The matte's black bars over this whole canvas (the frame), at timeline time [t]. */
fun DrawScope.drawMatte(m: Matte?, t: Double) {
    if (m == null || size.width <= 0f || size.height <= 0f) return
    val (kx, ky) = m.keep(t, size.width / size.height)
    val bw = size.width * (1f - kx) / 2f
    val bh = size.height * (1f - ky) / 2f
    if (bh > 0.01f) {
        drawRect(Color.Black, Offset.Zero, Size(size.width, bh))
        drawRect(Color.Black, Offset(0f, size.height - bh), Size(size.width, bh))
    }
    if (bw > 0.01f) {
        drawRect(Color.Black, Offset.Zero, Size(bw, size.height))
        drawRect(Color.Black, Offset(size.width - bw, 0f), Size(bw, size.height))
    }
}

/** The project's matte over the program picture (under the titles), at the playhead. */
@Composable
fun MatteOverlay(state: EditorState, modifier: Modifier = Modifier) {
    val m = ProjectMatte.value ?: return
    Canvas(modifier.fillMaxSize().testTag("matteOverlay")) { drawMatte(m, (state.pictureAt ?: state.playhead).toDouble()) }
}

/**
 * Project settings › Matte – black bars of a cinema shape over the whole picture (the frame keeps its size), and a
 * reveal at the playhead: the bars open to the whole frame, or close in. [draft] is applied with the dialog's Save.
 */
@Composable
fun MatteSection(draft: Matte?, playhead: Float, onChange: (Matte?) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).testTag("matteSection")) {
        Text(stringResource(R.string.matte_title), color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.matte_hint), color = K.OnSurfaceVar, fontSize = 12.sp)
        FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SpringChip(stringResource(R.string.properties_off), draft == null, { onChange(null) }, Modifier.testTag("matte:off"))
            for (a in ProjectMatte.ASPECTS) {
                SpringChip(ProjectMatte.label(a), draft != null && kotlin.math.abs(draft.aspect - a) < 0.005f,
                    { onChange((draft ?: Matte(a)).copy(aspect = a)) }, Modifier.testTag("matte:${ProjectMatte.label(a)}"))
            }
        }
        if (draft != null) {
            Text(stringResource(R.string.matte_reveal), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SpringChip(stringResource(R.string.matte_reveal_none), draft.reveal == Matte.NONE, { onChange(draft.copy(reveal = Matte.NONE)) }, Modifier.testTag("matte:none"))
                SpringChip(stringResource(R.string.matte_reveal_open), draft.reveal == Matte.OPEN, { onChange(draft.copy(reveal = Matte.OPEN, at = playhead.toDouble())) }, Modifier.testTag("matte:open"))
                SpringChip(stringResource(R.string.matte_reveal_close), draft.reveal == Matte.CLOSE, { onChange(draft.copy(reveal = Matte.CLOSE, at = playhead.toDouble())) }, Modifier.testTag("matte:close"))
            }
            if (draft.reveal != Matte.NONE) {
                FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (d in listOf(1.0, 2.0, 3.0, 5.0)) {
                        SpringChip(stringResource(R.string.matte_seconds, d.toInt()), kotlin.math.abs(draft.dur - d) < 0.01, { onChange(draft.copy(dur = d)) }, Modifier.testTag("matte:dur$d"))
                    }
                }
                Text(stringResource(R.string.matte_reveal_when, formatTc(draft.at.toFloat()), draft.dur.toInt()), color = K.OnSurfaceVar, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}
