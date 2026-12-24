package se.gendut.klipp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The phone's videos with previews, for the import. The system's own pickers show no thumbnail for 10-bit
 * log video (they can't make one) and, in the files app, list leftover ".pending" files first; this one draws the
 * previews with Klipp's own thumbnail decoder (as the media panel does), newest first, by folder, with the file names. Picked
 * clips come back in the order they were picked. "Files app" opens the system picker for anything else. The
 * RAW tab lists the RAW video of folders of its own ([RawPanel]), developed into log clips on import.
 */
object VideoLibrary {
    /** What the picker lists: the phone's videos, pictures or sound files (each with its own read permission). */
    enum class Kind { VIDEO, IMAGES, AUDIO }

    data class Video(
        val uri: Uri, val name: String, val durationMs: Long, val width: Int, val height: Int,
        /** Newest first: when it was taken (ms), else when the file changed. */
        val time: Long, val folder: String,
        val kind: Kind = Kind.VIDEO,
        /** The file's size (bytes; 0 = unknown), for sorting. */
        val bytes: Long = 0,
    )

    /** The read permission(s) to ask for: the kind's (Android 13+, with "select some" on 14+), or storage before that. */
    fun permissions(kind: Kind = Kind.VIDEO): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 && kind == Kind.AUDIO -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
        Build.VERSION.SDK_INT >= 34 -> arrayOf(own(kind), Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(own(kind))
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun own(kind: Kind) = when (kind) {
        Kind.VIDEO -> Manifest.permission.READ_MEDIA_VIDEO
        Kind.IMAGES -> Manifest.permission.READ_MEDIA_IMAGES
        Kind.AUDIO -> Manifest.permission.READ_MEDIA_AUDIO
    }

    /** Classify only actual MediaStore collections, including removable volumes. */
    fun collection(uri: Uri): Kind? {
        if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY) return null
        return when (uri.pathSegments.getOrNull(1)) {
            "video" -> Kind.VIDEO
            "images" -> Kind.IMAGES
            "audio" -> Kind.AUDIO
            else -> null
        }
    }

    fun permissionsFor(kinds: Set<Kind>): Array<String> =
        kinds.flatMap { permissions(it).asList() }.distinct().toTypedArray()

    /** Full access, or (Android 14+) access to the files the user chose. */
    fun hasAccess(c: Context, kind: Kind = Kind.VIDEO): Boolean = permissions(kind).any { ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED }

    /** Android 14+ "select some": only the files the user chose are visible (asking again lets them choose more). */
    fun isPartial(c: Context, kind: Kind = Kind.VIDEO): Boolean = Build.VERSION.SDK_INT >= 34 && kind != Kind.AUDIO &&
        ContextCompat.checkSelfPermission(c, own(kind)) != PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(c, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED

    // MediaStore reports encoded dimensions. Decoded thumbnails already include this turn.
    internal fun swapsAxes(rotation: Int) = rotation % 180 == 90 || rotation % 180 == -90

    fun query(c: Context, kind: Kind = Kind.VIDEO): List<Video> {
        val out = ArrayList<Video>()
        val table = when (kind) {
            Kind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            Kind.IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            Kind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        // (the same columns in the three tables; a picture has no duration, a sound no size)
        val cols = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            if (kind == Kind.IMAGES) MediaStore.MediaColumns._ID else MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
        )
        runCatching {
            val cursor = if (kind == Kind.VIDEO) {
                try {
                    c.contentResolver.query(table, cols + MediaStore.MediaColumns.ORIENTATION, null, null, null)
                } catch (_: IllegalArgumentException) {
                    // Older providers may reject the additional column.
                    c.contentResolver.query(table, cols, null, null, null)
                }
            } else c.contentResolver.query(table, cols, null, null, null)
            cursor?.use { k ->
                val rotation = k.getColumnIndex(MediaStore.MediaColumns.ORIENTATION)
                while (k.moveToNext()) {
                    val name = k.getString(1) ?: continue
                    // leftovers of unfinished recordings and hidden files
                    if (name.startsWith(".")) continue
                    val turned = rotation >= 0 && swapsAxes(k.getInt(rotation))
                    val taken = k.getLong(5)
                    out += Video(
                        android.content.ContentUris.withAppendedId(table, k.getLong(0)),
                        name, if (kind == Kind.IMAGES) 0L else k.getLong(2),
                        k.getInt(if (turned) 4 else 3), k.getInt(if (turned) 3 else 4),
                        if (taken > 0) taken else k.getLong(6) * 1000, k.getString(7) ?: "", kind, k.getLong(8),
                    )
                }
            }
        }
        return out.sortedByDescending { it.time }
    }
}

/** The cards' tags are read two files at a time (a long list doesn't swamp the storage). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val TAGS_IO = Dispatchers.IO.limitedParallelism(2)

/** How the picker's cards are sorted, kept between visits. */
enum class PickSort(@androidx.annotation.StringRes val label: Int) {
    NEWEST(R.string.videopicker_sort_newest), OLDEST(R.string.videopicker_sort_oldest), NAME(R.string.videopicker_sort_name),
    LONGEST(R.string.videopicker_sort_longest), LARGEST(R.string.videopicker_sort_largest);

    fun apply(l: List<VideoLibrary.Video>): List<VideoLibrary.Video> = when (this) {
        NEWEST -> l.sortedByDescending { it.time }
        OLDEST -> l.sortedBy { it.time }
        NAME -> l.sortedBy { it.name.lowercase() }
        LONGEST -> l.sortedByDescending { it.durationMs }
        LARGEST -> l.sortedByDescending { it.bytes }
    }

    companion object {
        private fun p(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)
        fun load(c: Context) = runCatching { valueOf(p(c).getString("pickSort", null) ?: "") }.getOrDefault(NEWEST)
        fun save(c: Context, s: PickSort) { p(c).edit().putString("pickSort", s.name).apply() }
    }
}

@Composable
private fun PickSortButton(sort: PickSort, onChange: (PickSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        PillButton(stringResource(sort.label), { open = true }, icon = Ic.ChevronDown, filled = false, modifier = Modifier.padding(end = 6.dp).testTag("videoPicker:sort"))
        androidx.compose.material3.DropdownMenu(open, { open = false }, containerColor = K.SurfaceHighest) {
            PickSort.entries.forEach { s ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(stringResource(s.label), color = if (s == sort) K.Primary else K.OnSurface, fontSize = 14.sp, fontWeight = if (s == sort) FontWeight.Bold else FontWeight.Normal) },
                    onClick = { open = false; onChange(s) },
                    modifier = Modifier.testTag("videoPicker:sort:${s.name}"),
                )
            }
        }
    }
}

@Composable
fun VideoPickerScreen(onImport: (List<Uri>) -> Unit, onFilesApp: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val haptics = rememberHaptics()
    // videos, pictures or sound: each its own list and permission
    var kind by remember { mutableStateOf(VideoLibrary.Kind.VIDEO) }
    var access by remember { mutableStateOf(VideoLibrary.hasAccess(ctx, kind)) }
    var partial by remember { mutableStateOf(VideoLibrary.isPartial(ctx, kind)) }
    var reload by remember { mutableIntStateOf(0) }
    // when the Allow access button asked (0 = the request on opening): an answer within a moment came without a dialog
    val tapped = remember { longArrayOf(0L) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        access = VideoLibrary.hasAccess(ctx, kind); partial = VideoLibrary.isPartial(ctx, kind); reload++
        // refused for good (or "Allow none" in the selection), the system no longer shows its dialog: the app's settings
        if (!access && tapped[0] > 0 && android.os.SystemClock.elapsedRealtime() - tapped[0] < 500) openAppSettings(ctx)
        tapped[0] = 0L
    }
    // asked once on opening; after a refusal the page offers it again (or the files app)
    LaunchedEffect(kind) {
        access = VideoLibrary.hasAccess(ctx, kind); partial = VideoLibrary.isPartial(ctx, kind)
        if (!access) ask.launch(VideoLibrary.permissions(kind))
    }
    // back in the app (from the phone's settings, where Allow access may send and the chosen videos can be changed, or
    // from the camera with a new clip): access and the list are read anew
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        access = VideoLibrary.hasAccess(ctx, kind); partial = VideoLibrary.isPartial(ctx, kind); reload++
        onPauseOrDispose {}
    }
    // pulled down: read again
    var refreshing by remember { mutableStateOf(false) }
    val listed = remember { arrayOf<VideoLibrary.Kind?>(null) }
    val videos by produceState<List<VideoLibrary.Video>?>(null, access, reload, kind) {
        // (another kind empties the page while it loads; reading the same list again keeps it in view)
        if (listed[0] != kind) value = null
        value = if (access) withContext(Dispatchers.IO) { VideoLibrary.query(ctx, kind) } else emptyList()
        listed[0] = kind
        refreshing = false
    }
    var sort by remember { mutableStateOf(PickSort.load(ctx)) }
    val all = stringResource(R.string.videopicker_all)
    var folder by remember { mutableStateOf<String?>(null) }
    // picked, in the order they were picked
    var picked by remember { mutableStateOf<List<Uri>>(emptyList()) }
    // the RAW tab (RAW video from folders of its own, no media access needed) and the clips it shows
    var raw by remember { mutableStateOf(false) }
    var rawShown by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var specsOf by remember { mutableStateOf<Uri?>(null) }
    specsOf?.let { u -> ClipSpecsDialog(u) { specsOf = null } }

    // (the empty pointer input keeps touches on the page's bare parts from reaching the editor under it)
    Column(Modifier.fillMaxSize().background(K.Bg).pointerInput(Unit) {}.safeArea().testTag("videoPicker")) {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Ic.Close, stringResource(R.string.videopicker_close)) { onClose() }
            Text(stringResource(R.string.videopicker_title), color = K.OnSurface, fontSize = 28.sp, lineHeight = 36.sp, fontFamily = Type.Heavy, maxLines = 1, modifier = Modifier.weight(1f))
            // the last picked clip's details (ⓘ)
            picked.lastOrNull()?.let { u -> RoundIcon(Ic.Info, stringResource(R.string.clipspecs_title), modifier = Modifier.testTag("videoPicker:info")) { specsOf = u } }
            PickSortButton(sort) { sort = it; PickSort.save(ctx, it) }
            // the files app as a folder icon (with the sort pill, the title and close a pill with a name made the row tight;
            // a long press says what it opens)
            RoundIcon(Ic.Folder, stringResource(R.string.videopicker_files_app), modifier = Modifier.testTag("videoPicker:files"), helpTag = "videoPicker:files") { onFilesApp() }
        }
        // what to list: videos, RAW video, pictures or sound (picked files of every kind stay picked across the tabs)
        val tabKinds = listOf(VideoLibrary.Kind.VIDEO, null, VideoLibrary.Kind.IMAGES, VideoLibrary.Kind.AUDIO)
        ToolTabs(listOf(
            ToolTab(stringResource(R.string.videopicker_kind_video), Ic.Film, "videoPicker:kind:0"),
            ToolTab(stringResource(R.string.videopicker_kind_raw), Ic.Grid, "videoPicker:raw"),
            ToolTab(stringResource(R.string.videopicker_kind_images), Ic.Still, "videoPicker:kind:1"),
            ToolTab(stringResource(R.string.videopicker_kind_audio), Ic.Note, "videoPicker:kind:2"),
        ), if (raw) 1 else tabKinds.indexOf(kind), { i ->
            val k = tabKinds[i]
            if ((k == null) != raw || (k != null && k != kind)) { haptics.tick(); raw = k == null; if (k != null) kind = k; folder = null }
        }, Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp))
        // with "select some" (Android 14+) only the chosen videos are listed; asking again opens the system's
        // selection, where more can be chosen
        if (!raw && access && partial) Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (kind == VideoLibrary.Kind.IMAGES) R.string.videopicker_partial_images else R.string.videopicker_partial), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.weight(1f))
            PillButton(stringResource(if (kind == VideoLibrary.Kind.IMAGES) R.string.videopicker_choose_images else R.string.videopicker_choose), { ask.launch(VideoLibrary.permissions(kind)) }, filled = false,
                modifier = Modifier.padding(start = 8.dp).testTag("videoPicker:choose"))
        }
        val list = videos
        // folders, the most used first (Camera usually); "All" = every video, newest first
        val folders = remember(list) {
            list.orEmpty().groupingBy { it.folder }.eachCount().entries.sortedByDescending { it.value }.map { it.key }.filter { it.isNotEmpty() }
        }
        // A selected folder may disappear after Android changes the allowed selection.
        LaunchedEffect(list, folder) {
            if (list != null && folder != null && folder !in folders) folder = null
        }
        if (!raw && (list != null || !access)) {
            LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { ToggleChip(all, folder == null, { folder = null }) }
                items(folders) { f -> ToggleChip(f, folder == f, { folder = f }) }
            }
            Spacer(Modifier.height(8.dp))
        }
        // the cards shown (in the chosen order), which Select all takes
        val shown = remember(list, folder, sort) {
            val filtered = if (folder == null) list.orEmpty() else list.orEmpty().filter { it.folder == folder }
            // VideoLibrary.query already returns newest first.
            if (sort == PickSort.NEWEST) filtered else sort.apply(filtered)
        }
        val selectable = if (raw) rawShown else if (!access) emptyList() else remember(shown) { shown.map { it.uri } }
        val order = remember(picked) { picked.withIndex().associate { it.value to it.index + 1 } }
        when {
            raw -> RawPanel(picked, sort, reload, { rawShown = it }) { u -> haptics.tick(); picked = if (u in picked) picked - u else picked + u }
            !access -> Column(Modifier.fillMaxWidth().weight(1f).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(when (kind) {
                    VideoLibrary.Kind.VIDEO -> R.string.videopicker_access
                    VideoLibrary.Kind.IMAGES -> R.string.videopicker_access_images
                    VideoLibrary.Kind.AUDIO -> R.string.videopicker_access_audio
                }), color = K.OnSurfaceVar, fontSize = 15.sp)
                PillButton(stringResource(R.string.videopicker_allow), {
                    // asks again; when the system answers at once without a dialog, the app's settings open (above)
                    tapped[0] = android.os.SystemClock.elapsedRealtime(); ask.launch(VideoLibrary.permissions(kind))
                }, filled = true)
            }
            list == null -> Box(Modifier.fillMaxWidth().weight(1f))
            else -> {
                @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
                androidx.compose.material3.pulltorefresh.PullToRefreshBox(refreshing, { refreshing = true; reload++ }, Modifier.fillMaxWidth().weight(1f).testTag("videoPicker:refresh")) {
                    // (an empty list is pulled down too: the text fills the page and scrolls, which the pull needs)
                    if (list.isEmpty()) Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
                        Text(stringResource(when {
                            partial && kind == VideoLibrary.Kind.IMAGES -> R.string.videopicker_none_chosen_images
                            partial -> R.string.videopicker_none_chosen
                            kind == VideoLibrary.Kind.IMAGES -> R.string.videopicker_none_images
                            kind == VideoLibrary.Kind.AUDIO -> R.string.videopicker_none_audio
                            else -> R.string.videopicker_none
                        }), color = K.OnSurfaceVar, fontSize = 15.sp)
                    } else {
                        // a new sort or folder starts at the top
                        val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
                        LaunchedEffect(sort, folder) { grid.scrollToItem(0) }
                        LazyVerticalGrid(
                            GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), state = grid,
                            contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(shown, key = { it.uri.toString() }) { v ->
                                val n = order[v.uri] ?: 0
                                VideoCard(v, n) {
                                    haptics.tick()
                                    picked = if (n > 0) picked - v.uri else picked + v.uri
                                }
                            }
                        }
                    }
                }
            }
        }
        // Select all adds every card shown that isn't picked yet – newest first shown, they go in oldest first (the order
        // they were shot); any other sort, in the order shown
        val canSelectMore = selectable.any { it !in order }
        if (picked.isNotEmpty() || canSelectMore) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (picked.isNotEmpty()) {
                PillButton(stringResource(R.string.videopicker_clear), { picked = emptyList() }, filled = false)
                Spacer(Modifier.size(10.dp))
            }
            if (canSelectMore) {
                PillButton(stringResource(R.string.videopicker_select_all), { haptics.tick()
                    val cards = if (sort == PickSort.NEWEST) selectable.asReversed() else selectable
                    picked = picked + cards.filterNot { it in order } }, filled = false,
                    modifier = Modifier.testTag("videoPicker:selectAll"))
                Spacer(Modifier.size(10.dp))
            }
            if (picked.isNotEmpty()) PillButton(stringResource(R.string.videopicker_import, picked.size), { haptics.confirm(); onImport(picked) }, filled = true, on = true,
                modifier = Modifier.weight(1f).testTag("videoPicker:import"))
        }
    }
}

@Composable
private fun VideoCard(v: VideoLibrary.Video, order: Int, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    // a video MediaStore knows no length of (a file Android's reader gives up on as it is – Blackmagic Camera's empty
    // metadata fields, #21): its length and size read from the file, through QtMeta
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val read by androidx.compose.runtime.produceState<Triple<Long, Int, Int>?>(null, v.uri, v.kind, v.durationMs) {
        if (v.kind != VideoLibrary.Kind.VIDEO || v.durationMs > 0) return@produceState
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val m = android.media.MediaMetadataRetriever()
            try {
                with(se.gendut.klipp.engine.QtMeta) { m.setSource(ctx, v.uri) }
                fun num(k: Int) = m.extractMetadata(k)?.toLongOrNull() ?: 0L
                val turned = VideoLibrary.swapsAxes(num(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt())
                val w = num(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
                val h = num(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
                Triple(num(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION), if (turned) h else w, if (turned) w else h)
            } catch (e: Exception) { null } finally { runCatching { m.release() } }
        }
    }
    val durationMs = read?.first?.takeIf { it > 0 } ?: v.durationMs
    val tags by androidx.compose.runtime.produceState(if (v.kind == VideoLibrary.Kind.VIDEO) PickTags.cached(v.uri) else null, v.uri, v.kind) {
        if (value == null && v.kind == VideoLibrary.Kind.VIDEO) value = kotlinx.coroutines.withContext(TAGS_IO) { runCatching { PickTags.of(ctx, v.uri) }.getOrNull() }
    }
    val width = if (v.width > 0) v.width else read?.second ?: 0
    val height = if (v.height > 0) v.height else read?.third ?: 0
    Column(
        Modifier.clip(shape).background(K.SurfaceHigh)
            .then(if (order > 0) Modifier.border(3.dp, K.Primary, shape) else Modifier)
            .clickable(onClick = onClick).testTag("video:${v.name}")
    ) {
        Box {
            // (a sound has no picture: a note instead)
            if (v.kind == VideoLibrary.Kind.AUDIO) Box(Modifier.fillMaxWidth().aspectRatio(1f).background(K.SurfaceHighest), contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(Ic.Note, null, tint = K.OnSurfaceVar, modifier = Modifier.size(32.dp))
            } else Thumb(v.uri, Modifier.fillMaxWidth().aspectRatio(1f))
            // what the file says it is: the log its camera names, HDR, the bit depth and the codec
            if (v.kind == VideoLibrary.Kind.VIDEO) PickTags.Row(tags, Modifier.align(Alignment.TopStart))
            if (v.kind != VideoLibrary.Kind.IMAGES) Text(
                durText(durationMs / 1000.0), color = K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(K.Bg.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp),
            )
            if (order > 0) Box(
                Modifier.align(Alignment.Center).size(30.dp).clip(RoundedCornerShape(15.dp)).background(K.Primary),
                contentAlignment = Alignment.Center,
            ) { Text("$order", color = K.OnPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
        }
        Text(v.name, color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp))
        val meta = listOfNotNull(
            if (width > 0 && height > 0) "${width}×${height}" else null,
            android.text.format.DateFormat.format("d MMM HH:mm", v.time).toString(),
        ).joinToString(" · ")
        Text(meta, color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 8.dp))
    }
}

private fun openAppSettings(c: Context) {
    runCatching {
        c.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", c.packageName, null))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
