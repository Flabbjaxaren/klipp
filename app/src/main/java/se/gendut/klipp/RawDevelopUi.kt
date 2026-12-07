package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import se.gendut.klipp.engine.CrawSettings

/**
 * How picked RAW video is developed, asked when it is imported – the same for every RAW format (.mcraw, .rraw, .CRAW,
 * a folder of DNGs): the log curve and gamut, the EI (where the sensor's clip lands in the log; Auto measures each
 * clip), the quality and quick import. It opens with the last choices and keeps them; [onImport] once confirmed.
 */
@Composable
internal fun RawImportDialog(count: Int, onClose: () -> Unit, onImport: () -> Unit) {
    val ctx = LocalContext.current
    var out by remember { mutableStateOf(McrawFolder.out(ctx)) }
    var ei by remember { mutableIntStateOf(McrawFolder.ei(ctx)) }
    var high by remember { mutableStateOf(McrawFolder.high(ctx)) }
    var quick by remember { mutableStateOf(McrawFolder.quick(ctx)) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.raw_import_title)) },
        text = {
            // (scrolls on a low screen, the keyboard up or the phone turned)
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                Text(Str.p(R.plurals.raw_import_what, count, count), color = K.OnSurfaceVar, modifier = Modifier.padding(bottom = 8.dp))
                DropField(stringResource(R.string.craw_develop_log), McrawFolder.OUTS.map { Opt(it.key, it.label, key = it.key) }, out, "rawImport:log") { out = it }
                DropField(stringResource(R.string.craw_develop_ei), CrawSettings.EXPOSURE_INDICES.map { Opt(it, McrawFolder.eiLabel(it), key = "ei$it") },
                    ei, "rawImport:ei") { ei = it }
                DropField(stringResource(R.string.craw_develop_quality), listOf(
                    Opt(false, stringResource(R.string.craw_quality_standard), key = "standard"),
                    Opt(true, stringResource(R.string.craw_quality_high), key = "high"),
                ), high, "rawImport:quality") { high = it }
                DropField(stringResource(R.string.mcraw_quick), listOf(
                    Opt(true, stringResource(R.string.raw_import_quick_on), stringResource(R.string.raw_import_quick_on_hint), key = "quick"),
                    Opt(false, stringResource(R.string.raw_import_quick_off), key = "full"),
                ), quick, "rawImport:quick") { quick = it }
            }
        },
        confirmButton = {
            PillButton(stringResource(R.string.craw_develop_import), {
                McrawFolder.setOut(ctx, out); McrawFolder.setEi(ctx, ei); McrawFolder.setHigh(ctx, high); McrawFolder.setQuick(ctx, quick)
                onClose()
                onImport()
            }, Modifier.testTag("rawImport:go"))
        },
        dismissButton = { PillButton(stringResource(android.R.string.cancel), onClose, filled = false) },
        containerColor = K.SurfaceHigh,
    )
}
