package se.gendut.klipp

import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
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
import se.gendut.klipp.engine.DngSeq
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.RawKind
import se.gendut.klipp.engine.RawLib

/**
 * The video picker's RAW tab: every RAW video Klipp imports – MotionCam's .mcraw, Rawr's .rraw, Cinematic RAW Studio's
 * .CRAW and folders of DNGs – from any number of folders ("sources"), added and removed here; each folder is read
 * through its own grant (the files aren't media). Each card says which kind it is. .mcraw, .rraw and DNG folders are
 * developed at the settings above the cards (EI, quick import, the log); a .CRAW asks its own on import.
 */
object RawSources {
    private fun p(c: Context) = c.getSharedPreferences("klipp_raw", Context.MODE_PRIVATE)

    /** The folders, in the order added; the first time, MotionCam's folder from before the RAW tab. */
    fun list(c: Context): List<Uri> {
        val s = p(c).getString("sources", null)
        if (s != null) return s.lines().filter { it.isNotBlank() }.map(Uri::parse)
        val seed = listOfNotNull(McrawFolder.tree(c))
        save(c, seed)
        return seed
    }

    private fun save(c: Context, l: List<Uri>) { p(c).edit().putString("sources", l.joinToString("\n")).apply() }

    fun add(c: Context, u: Uri) {
        runCatching { c.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val l = list(c)
        if (u !in l) save(c, l + u)
    }

    fun remove(c: Context, u: Uri) {
        save(c, list(c) - u)
        // its grant goes too (a clip developed from it keeps its develop; developing it again needs the folder back)
        runCatching { c.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** A source's name as shown: the folder's own (Documents/MotionCam → "MotionCam"). */
    fun label(u: Uri): String = runCatching { DocumentsContract.getTreeDocumentId(u) }.getOrNull()
        ?.substringAfterLast(':')?.substringAfterLast('/')?.ifEmpty { null } ?: "Storage"

    class File(val uri: Uri, val name: String, val bytes: Long, val time: Long, val kind: RawKind)

    /** Every RAW clip in every source, newest first; a source that is itself a folder of DNGs is one clip. Blocking. */
    fun files(c: Context): List<File> {
        val out = LinkedHashMap<String, File>()
        for (tree in list(c)) runCatching {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            DngSeq.contents(c, root)?.let { dng ->
                val (name, time) = runCatching {
                    c.contentResolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null }
                }.getOrNull() ?: ("DNG" to 0L)
                out[root.toString()] = File(root, name, dng.bytes, time, RawKind.DNG)
                return@runCatching
            }
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            c.contentResolver.query(kids, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ), null, null, null)?.use { k ->
                while (k.moveToNext()) {
                    val name = k.getString(1) ?: continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, k.getString(0))
                    if (k.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        // (a camera app's hidden frame folder is read through the clip folder around it)
                        if (name.equals(".dng", ignoreCase = true)) continue
                        val dng = DngSeq.contents(c, uri) ?: continue
                        out[uri.toString()] = File(uri, name, dng.bytes, k.getLong(3), RawKind.DNG)
                        continue
                    }
                    val kind = RawKind.ofName(name) ?: continue
                    out[uri.toString()] = File(uri, name, k.getLong(2), k.getLong(3), kind)
                }
            }
        }
        return out.values.sortedByDescending { it.time }
    }

    fun sorted(l: List<File>, sort: PickSort): List<File> = when (sort) {
        PickSort.NEWEST -> l.sortedByDescending { it.time }
        PickSort.OLDEST -> l.sortedBy { it.time }
        PickSort.NAME -> l.sortedBy { it.name.lowercase() }
        PickSort.LARGEST -> l.sortedByDescending { it.bytes }
        // (a clip's length is known once its card's preview is made)
        PickSort.LONGEST -> l.sortedByDescending { RawThumbs.cache[it.uri.toString()]?.seconds ?: 0.0 }
    }
}

/** A kind's badge colour (dark text on it). */
private fun RawKind.color(): Color = when (this) {
    RawKind.RRAW -> Color(0xFFFF8A76)
    RawKind.MCRAW -> Color(0xFF74B2FF)
    RawKind.CRAW -> Color(0xFFB79CFF)
    RawKind.DNG -> K.Teal
}

/** Previews and lengths, made once per clip (decoding one frame) and kept while the app runs. */
internal object RawThumbs {
    val cache = mutableStateMapOf<String, Mcraw.Thumb>()
}

/**
 * The RAW tab: the sources, the develop settings, the kinds and the clips. [onToggle]: a clip tapped; [onList]: the
 * clips shown, in order (for Select all); [refresh]: read the sources again.
 */
@Composable
fun ColumnScope.RawPanel(picked: List<Uri>, sort: PickSort, refresh: Int, onList: (List<Uri>) -> Unit, onToggle: (Uri) -> Unit) {
    val ctx = LocalContext.current
    var sources by remember { mutableStateOf(RawSources.list(ctx)) }
    var reload by remember { mutableIntStateOf(0) }
    val addSource = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) { RawSources.add(ctx, u); sources = RawSources.list(ctx); reload++ }
    }
    val startAt = remember { Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments") }
    val addLabel = stringResource(R.string.raw_add_source)
    val removeLabel = stringResource(R.string.raw_remove_source)
    // the sources: × removes one, + adds a folder
    LazyRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        items(sources, key = { it.toString() }) { s ->
            Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(K.SurfaceHigh).padding(start = 12.dp, end = 4.dp).testTag("raw:source:${RawSources.label(s)}"),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Ic.Folder, null, tint = K.OnSurfaceVar, modifier = Modifier.size(14.dp))
                Text(RawSources.label(s), color = K.OnSurface, fontSize = 13.sp, maxLines = 1, modifier = Modifier.padding(start = 6.dp, end = 2.dp))
                Box(Modifier.size(28.dp).clip(RoundedCornerShape(14.dp)).clickable { RawSources.remove(ctx, s); sources = RawSources.list(ctx); reload++ }
                    .testTag("raw:remove:${RawSources.label(s)}"), contentAlignment = Alignment.Center) {
                    Icon(Ic.Close, removeLabel, tint = K.OnSurfaceVar, modifier = Modifier.size(14.dp))
                }
            }
        }
        item { ToggleChip(addLabel, false, { addSource.launch(startAt) }, Modifier.testTag("raw:add"), icon = Ic.Plus) }
    }
    if (sources.isEmpty()) {
        Column(Modifier.fillMaxWidth().weight(1f).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.raw_sources_hint), color = K.OnSurfaceVar, fontSize = 15.sp)
            PillButton(addLabel, { addSource.launch(startAt) }, filled = true, icon = Ic.Plus, modifier = Modifier.testTag("raw:addFirst"))
        }
        return
    }
    val files by produceState<List<RawSources.File>?>(null, sources, reload, refresh) { value = withContext(Dispatchers.IO) { RawSources.files(ctx) } }
    val all = files
    // which kinds: all, or one of those present
    var only by remember { mutableStateOf<RawKind?>(null) }
    val kinds = all.orEmpty().map { it.kind }.distinct().sortedBy { it.ordinal }
    val list = all?.filter { only == null || it.kind == only }?.let { RawSources.sorted(it, sort) }
    LaunchedEffect(list) { onList(list.orEmpty().map { it.uri }) }
    if (kinds.size > 1) LazyRow(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        item { ToggleChip(stringResource(R.string.raw_all_kinds), only == null, { only = null }, Modifier.testTag("raw:kind:all")) }
        items(kinds) { k -> ToggleChip(k.badge, only == k, { only = if (only == k) null else k }, Modifier.testTag("raw:kind:${k.badge}")) }
    }
    // the develop of .mcraw, .rraw and DNG folders (a .CRAW asks its own on import)
    if (all.orEmpty().any { it.kind != RawKind.CRAW }) RawDevelopSettings()
    when {
        all == null -> Box(Modifier.fillMaxWidth().weight(1f))
        list.isNullOrEmpty() -> Box(Modifier.fillMaxWidth().weight(1f).padding(24.dp)) { Text(stringResource(R.string.raw_none), color = K.OnSurfaceVar, fontSize = 15.sp) }
        else -> {
            var refreshing by remember { mutableStateOf(false) }
            LaunchedEffect(all) { refreshing = false }
            @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
            androidx.compose.material3.pulltorefresh.PullToRefreshBox(refreshing, { refreshing = true; reload++ }, Modifier.fillMaxWidth().weight(1f).testTag("raw:refresh")) {
                LazyVerticalGrid(
                    GridCells.Adaptive(150.dp), Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(list, key = { it.uri.toString() }) { f -> RawCard(f, picked.indexOf(f.uri) + 1) { onToggle(f.uri) } }
                }
            }
        }
    }
}

/** EI, quick import and the log the develops go into – the settings of .mcraw, .rraw and DNG folders alike. */
@Composable
private fun RawDevelopSettings() {
    val ctx = LocalContext.current
    var ei by remember { mutableIntStateOf(McrawFolder.ei(ctx)) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.mcraw_develop_at_ei), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(McrawFolder.EIS) { v -> ToggleChip(McrawFolder.eiLabel(v), ei == v, { ei = v; McrawFolder.setEi(ctx, v) }, Modifier.testTag("mcraw:ei$v")) }
        }
    }
    var quick by remember { mutableStateOf(McrawFolder.quick(ctx)) }
    var outKey by remember { mutableStateOf(McrawFolder.out(ctx)) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleChip(stringResource(R.string.mcraw_quick), quick, { quick = !quick; McrawFolder.setQuick(ctx, quick) }, Modifier.testTag("mcraw:quick"))
        Box(Modifier.weight(1f)) {
            DropField(stringResource(R.string.mcraw_develop_into), McrawFolder.OUTS.map { Opt(it.key, it.label, key = it.key) }, outKey, "mcraw:out") {
                outKey = it; McrawFolder.setOut(ctx, it)
            }
        }
    }
}

@Composable
private fun RawCard(f: RawSources.File, order: Int, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val key = f.uri.toString()
    val thumb = RawThumbs.cache[key]
    LaunchedEffect(key) {
        // (a .CRAW has no preview here: it is developed by its own import)
        if (RawThumbs.cache[key] == null) withContext(Dispatchers.IO) { RawLib.of(ctx, f.uri)?.thumb(ctx, f.uri)?.let { RawThumbs.cache[key] = it } }
    }
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.clip(shape).background(K.SurfaceHigh)
            .then(if (order > 0) Modifier.border(3.dp, K.Primary, shape) else Modifier)
            .clickable(onClick = onClick).testTag("raw:${f.name}")
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(K.Bg)) {
            // turned as the clip was shot
            val shown = remember(thumb) {
                thumb?.bitmap?.let { b ->
                    if (thumb.rotation == 0) b
                    else android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(thumb.rotation.toFloat()) }, true)
                }
            }
            shown?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentScale = ContentScale.Crop) }
            thumb?.let {
                Text(
                    durText(it.seconds), color = K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(K.Bg.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            Text(f.kind.badge, color = K.OnMark, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(f.kind.color()).padding(horizontal = 6.dp, vertical = 2.dp)
                    .testTag("raw:badge:${f.kind.badge}"))
            if (order > 0) Box(
                Modifier.align(Alignment.Center).size(30.dp).clip(RoundedCornerShape(15.dp)).background(K.Primary),
                contentAlignment = Alignment.Center,
            ) { Text("$order", color = K.OnPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
        }
        Text(f.name, color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp))
        val meta = listOfNotNull(
            thumb?.let { if (it.rotation % 180 != 0) "${it.height}×${it.width} · ${"%.0f".format(it.fps)} fps" else "${it.width}×${it.height} · ${"%.0f".format(it.fps)} fps" },
            if (f.bytes >= 1e9) "%.1f GB".format(f.bytes / 1e9) else "%.0f MB".format(f.bytes / 1e6),
            if (f.time > 0) android.text.format.DateFormat.format("d MMM HH:mm", f.time).toString() else null,
        ).joinToString(" · ")
        Text(meta, color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 8.dp))
    }
}
