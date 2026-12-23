package se.gendut.klipp

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.OpenDrt

/**
 * The RAW settings of a MotionCam clip, on the Color page (the first chip of the node chain, as the CRAW development). The clip on the
 * timeline is a develop of its .mcraw (see [McrawStore]); the EI it was developed at and its output (log curve and
 * gamut) can be changed at any time: the .mcraw is developed again in the background and the clip switches to the new
 * develop when it is done (same length, the grade stays), with its OpenDRT and film nodes reading the new log.
 */
@Composable
internal fun McrawRawButton(gs: GradeState, clips: List<ColorClip>, current: ColorClip) {
    val ctx = LocalContext.current
    val info by produceState<McrawStore.Info?>(null, current.uri, McrawStore.revision) {
        value = withContext(Dispatchers.IO) { McrawStore.infoOf(ctx, current.uri) }
    }
    val i = info ?: return
    // (a single picture developed before it got a length: made again with the same settings, the export asks for it)
    val lengthless by produceState(false, current.uri, McrawStore.revision) {
        value = withContext(Dispatchers.IO) { current.uri?.takeIf { it.scheme == "file" }?.path?.let { McrawStore.saysNoLength(java.io.File(it)) } == true }
    }
    var open by remember(i) { mutableStateOf(false) }
    val toaster = LocalToaster.current
    val working = McrawStore.working
    // the first chip of the node chain; while a develop runs it spins, and a tap says how far it has come
    RawChip(stringResource(R.string.mcraw_settings), busy = working != null, { if (working != null) toaster?.show(working) else open = true }, Modifier.testTag("raw:open"))
    if (!open) return
    // 0 = Auto
    var ei by remember(i) { mutableIntStateOf(if (i.auto) 0 else i.ei) }
    var out by remember(i) { mutableStateOf(i.out) }
    var high by remember(i) { mutableStateOf(i.high) }
    val changed = (if (ei == 0) !i.auto else ei != i.ei || i.auto) || out != i.out || high != i.high
    val autoWas = stringResource(R.string.mcraw_auto_was, i.ei)
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.mcraw_settings)) },
        text = {
            Column {
                Text(stringResource(R.string.mcraw_settings_info, i.name, if (i.auto) autoWas else "${i.ei}", OpenDrt.Input.of(i.out).label),
                    color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                // a develop made without its source's sound says so for as long as it is used (A15-F19)
                i.soundLost?.let { l ->
                    Text(soundLostLine(l), color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp).testTag("raw:nosound"))
                }
                Text(stringResource(R.string.mcraw_develop_at_ei), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 4.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (v in McrawFolder.EIS) ToggleChip(if (v == 0 && i.auto) autoWas else McrawFolder.eiLabel(v), ei == v, { ei = v }, Modifier.testTag("raw:ei$v"))
                }
                DropField(stringResource(R.string.mcraw_output), McrawFolder.OUTS.map { Opt(it.key, it.label, key = it.key) }, out, "raw:out") { out = it }
                DropField(stringResource(R.string.craw_develop_quality), listOf(
                    Opt(false, stringResource(R.string.craw_quality_standard), key = "standard"),
                    Opt(true, stringResource(R.string.craw_quality_high), key = "high"),
                ), high, "raw:quality") { high = it }
            }
        },
        confirmButton = {
            PillButton(stringResource(R.string.mcraw_develop), {
                open = false
                val old = current.uri ?: return@PillButton
                val ids = clips.filter { it.uri == old }.map { it.id }.ifEmpty { listOf(current.id) }
                val newEi = ei; val newOut = out
                // (the project's grades as they are now: the develop lands only in them – another project opened
                // meanwhile has clips of the same numbers)
                val session = gs.session
                McrawStore.redevelop(ctx, old, i, newEi, newOut, high, stillHere = { gs.session == session }) { r, here ->
                    if (r.uri == null) { toaster?.show(Str.t(R.string.mcraw_not_developed, i.name, r.summary.lineSequence().firstOrNull().orEmpty())); return@redevelop }
                    if (!here) { toaster?.show(Str.t(R.string.mcraw_developed_elsewhere, i.name)); return@redevelop }
                    // (without its source's sound: said instead of a plain "developed")
                    toaster?.show(developedNote(i.name, r) ?: Str.t(R.string.mcraw_developed, McrawFolder.eiLabel(newEi), OpenDrt.Input.of(newOut).label))
                    // the clips' OpenDRT and film nodes read the develop's new log (no undo step: the relink has none)
                    if (newOut != i.out) gs.setAll(ids.associateWith { followDevelop(gs.of(it), i.out, newOut) }, record = false)
                }
            }, Modifier.testTag("raw:develop"), enabled = (changed || lengthless) && working == null)
        },
        dismissButton = { PillButton(stringResource(android.R.string.cancel), { open = false }, filled = false) },
    )
}

/** The RAW settings' line for a develop made without its source's sound ([McrawStore.Info.soundLost]). */
internal fun soundLostLine(l: se.gendut.klipp.engine.McrawConvert.SoundLoss): String =
    Str.t(R.string.mcraw_no_sound_info, McrawStore.soundLostText(l))

/** A clip's grade with the OpenDRT and film nodes that read the develop's log [from] reading [to] instead. */
internal fun followDevelop(g: ClipGrade, from: String, to: String): ClipGrade = g.copy(nodes = g.nodes.map { n ->
    var m = n
    n.drt?.takeIf { it.input == from }?.let { m = m.copy(drt = it.copy(input = to)) }
    n.film?.takeIf { it.input == from }?.let { m = m.copy(film = it.copy(input = to)) }
    m
})
