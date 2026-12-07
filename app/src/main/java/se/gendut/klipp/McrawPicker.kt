package se.gendut.klipp

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.OpenDrt

/**
 * The develop settings of RAW video (.mcraw, .rraw, DNG folders – the picker's RAW tab, [RawPanel]): the EI chips set
 * where the sensor's clip lands in the log (as on a log camera), Auto measures each file; quick import; the log. [tree]
 * is MotionCam's folder from before the RAW tab, its first source.
 */
object McrawFolder {
    private fun p(c: Context) = c.getSharedPreferences("klipp_mcraw", Context.MODE_PRIVATE)
    fun tree(c: Context): Uri? = p(c).getString("tree", null)?.let(Uri::parse)
    fun setTree(c: Context, u: Uri) { p(c).edit().putString("tree", u.toString()).apply() }
    /** The EI the files are developed at (the sensor's clip log2(EI/25) stops over 18 % grey); 0 = Auto (measured per file, see McrawConvert.autoEi). */
    fun ei(c: Context): Int = p(c).getInt("ei", 0)
    fun setEi(c: Context, ei: Int) { p(c).edit().putInt("ei", ei).apply() }
    /** Import a quick half-size develop first (the full one follows in the background). */
    fun quick(c: Context): Boolean = p(c).getBoolean("quick", true)
    fun setQuick(c: Context, on: Boolean) { p(c).edit().putBoolean("quick", on).apply() }
    /** High quality: the full develop at 1.6 times the bitrate (up to the encoder's top) – cleaner gradients, bigger files. */
    fun high(c: Context): Boolean = p(c).getBoolean("high", false)
    fun setHigh(c: Context, on: Boolean) { p(c).edit().putBoolean("high", on).apply() }
    /** The chips: 0 = Auto. */
    val EIS = listOf(0, 400, 800, 1600, 3200)
    fun eiLabel(v: Int) = if (v <= 0) Str.t(R.string.mcraw_auto) else "$v"
    /** The output the files are developed into (an OpenDrt.Input key; S-Log3 / S-Gamut3.Cine by default). */
    fun out(c: Context): String = p(c).getString("out", null)?.let { k -> OUTS.firstOrNull { it.key == k }?.key } ?: OpenDrt.Input.SLOG3.key
    fun setOut(c: Context, k: String) { p(c).edit().putString("out", k).apply() }
    /** The same settings for an RGB-cell .CRAW take ([se.gendut.klipp.engine.CrawImport]): its log, or DaVinci Intermediate when it can't make that one. */
    fun crawSettings(c: Context) = se.gendut.klipp.engine.CrawSettings(
        log = OpenDrt.Input.of(out(c)).takeIf { it in se.gendut.klipp.engine.CrawSettings.LOGS } ?: OpenDrt.Input.DI,
        ei = ei(c),
        high = high(c),
    )
    /** The logs a develop can go into (every input OpenDRT reads but Rec.709 video). */
    val OUTS get() = OpenDrt.Input.entries.filter { it != OpenDrt.Input.REC709 }

    class File(val uri: Uri, val name: String, val bytes: Long, val time: Long)

    /** The picked folder's .mcraw files, newest first. Blocking: off the main thread. */
    fun list(c: Context): List<File> {
        val tree = tree(c) ?: return emptyList()
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = ArrayList<File>()
        runCatching {
            c.contentResolver.query(kids, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ), null, null, null)?.use { k ->
                while (k.moveToNext()) {
                    val name = k.getString(1) ?: continue
                    if (!name.endsWith(".mcraw", true)) continue
                    out += File(DocumentsContract.buildDocumentUriUsingTree(tree, k.getString(0)), name, k.getLong(2), k.getLong(3))
                }
            }
        }
        return out.sortedByDescending { it.time }
    }
}
