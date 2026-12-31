package se.gendut.klipp

import androidx.compose.foundation.layout.BoxWithConstraints
import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A project shown on the projects page (decoupled from the engine, so the page can be tested). */
data class ProjectCard(
    val id: String, val name: String, val modified: Long, val duration: Double,
    val width: Int, val height: Int, val fps: Double, val clips: Int, val thumb: File?, val current: Boolean,
)

/** What the projects page needs from the app. */
interface ProjectsBackend {
    val revision: Int
    /** Where the screen reads the backend (list, backup info, versions) off the main thread. Tests read in place: on a
     *  busy CI runner a hop to the shared IO pool sometimes never came back within a minute, and the test waited in vain. */
    val io: kotlinx.coroutines.CoroutineDispatcher get() = Dispatchers.IO
    fun list(): List<ProjectCard>
    fun open(id: String)
    fun create(spec: NewProjectSpec)
    fun rename(id: String, name: String)
    fun duplicate(id: String)
    fun delete(id: String)
    /** What clearing the caches only project [id] uses would free; null when it can't be told. */
    suspend fun cacheUse(id: String): ProjectCacheUse? = null
    /** Clears them (proxies, pre-renders, node caches); the project, its media and other projects' caches stay. */
    fun clearCaches(id: String) {}
    /** Write project [id] as a package (.klipp) to [to]; [withMedia] = with the media files. */
    fun export(id: String, withMedia: Boolean, to: android.net.Uri) {}
    /** The last package with media that couldn't be saved, until it is dismissed (see [PackageFailedDialog]). */
    val packageFailure: PackageFailure? get() = null
    fun dismissPackageFailure() {}
    /** Read a package as a new project. */
    fun import(from: android.net.Uri) {}
    /** Progress (0..1) of an export/import in progress; null = none. */
    val progress: Float? get() = null
    /** What [progress] is of: the operation and its project or file. */
    val progressWhat: String? get() = null
    /** The project's earlier versions (time, clips), newest first. */
    fun versions(id: String): List<Pair<Long, Int>> = emptyList()
    /** Earlier version [stamp] of project [id] as a new project. */
    fun restoreVersion(id: String, stamp: Long) {}
    /** The backup folder's name; null = none chosen (or it can't be reached any more). */
    fun backupFolder(): String? = null
    fun setBackupFolder(tree: android.net.Uri) {}
    /** Back project [id] up, with its media, as a new file in the backup folder. */
    fun backup(id: String, name: String) {}
    /** How project [id] stands with its backups (reads files: called off the main thread). */
    fun backupInfo(id: String): BackupInfo = BackupInfo(null, false, true)
    /** Files a failed export couldn't put back, kept in the app: (key, the name the file had). Reads files: called off
     *  the main thread. */
    fun keptFiles(): List<Pair<String, String>> = emptyList()
    /** Saves kept file [key] to [to] (removed from the app once it is saved whole). */
    fun saveKept(key: String, to: android.net.Uri) {}
    fun dropKept(key: String) {}
}

/** Project [id], called [name], couldn't be saved as a package with its media: [message] says why. */
data class PackageFailure(val id: String, val name: String, val message: String)

/** The caches only one project uses (bytes), and how many of its media files other projects use too ([shared]: kept). */
data class ProjectCacheUse(val proxies: Long, val renders: Long, val nodes: Long, val shared: Int) {
    val total get() = proxies + renders + nodes
}

/** A project's last backup: when (null = never), whether the project changed since, whether all media were in it. */
data class BackupInfo(val time: Long?, val changed: Boolean, val complete: Boolean)

/** One line about a project's backups. */
@Composable
fun backupLabel(b: BackupInfo): String = when {
    b.time == null -> stringResource(R.string.projectsscreen_backup_never)
    b.changed -> stringResource(R.string.projectsscreen_backup_changed, dateLabel(b.time, withTime = true))
    !b.complete -> stringResource(R.string.projectsscreen_backup_incomplete, dateLabel(b.time, withTime = true))
    else -> stringResource(R.string.projectsscreen_backup_at, dateLabel(b.time, withTime = true))
}

/**
 * A new project: name, format (null = like the first clip), frame rate (null = like the first clip),
 * audio sample rate and channels, and the project's default export options.
 */
data class NewProjectSpec(
    val name: String,
    val width: Int?,
    val height: Int?,
    val fps: Double?,
    val sampleRate: Int = 48_000,
    val mono: Boolean = false,
    val export: se.gendut.klipp.engine.ExportSettings = se.gendut.klipp.engine.ExportSettings(),
)

/**
 * Resolution preset (the null preset = like the first clip). [key] is stable (Swedish, used in test tags and
 * for selection); [label] and [hint] are localized when read.
 */
data class Preset(val key: String, @StringRes val labelRes: Int, val w: Int, val h: Int, private val hintText: String, @StringRes val hintRes: Int = 0,
                  /** A label made in code (the cinema formats, sized from the clips) when [labelRes] is 0. */
                  private val labelText: String = "") {
    val label: String get() = if (labelRes != 0) Str.t(labelRes) else labelText
    val hint: String get() = if (hintRes != 0) Str.t(hintRes) else hintText
}

val PRESETS = listOf(
    Preset("Liggande HD", R.string.projectsscreen_preset_landscape_hd, 1920, 1080, "16:9 · 1920×1080"),
    Preset("Liggande 4K", R.string.projectsscreen_preset_landscape_4k, 3840, 2160, "16:9 · 3840×2160"),
    Preset("Liggande 720p", R.string.projectsscreen_preset_landscape_720p, 1280, 720, "16:9 · 1280×720"),
    Preset("Stående", R.string.projectsscreen_preset_vertical, 1080, 1920, "9:16 · Reels, TikTok, Shorts"),
    Preset("Porträtt 4:5", R.string.projectsscreen_preset_portrait, 1080, 1350, "", R.string.projectsscreen_preset_portrait_hint),
    Preset("Kvadrat", R.string.projectsscreen_preset_square, 1080, 1080, "1:1"),
    Preset("Bio 2.39", R.string.projectsscreen_preset_cinema_239, 1920, 804, "2.39:1 · cinemascope"),
    Preset("Liggande 1440p", R.string.projectsscreen_preset_landscape_1440p, 2560, 1440, "16:9 · 2560×1440"),
    Preset("Stående 4K", R.string.projectsscreen_preset_vertical_4k, 2160, 3840, "9:16 · 2160×3840"),
    Preset("DCI 4K", R.string.projectsscreen_preset_dci_4k, 4096, 2160, "", R.string.projectsscreen_preset_dci_4k_hint),
    Preset("Bio 2.39 4K", R.string.projectsscreen_preset_cinema_239_4k, 3840, 1608, "2.39:1 · 3840×1608"),
    Preset("Flat 1.85", R.string.projectsscreen_preset_flat_185, 1998, 1080, "", R.string.projectsscreen_preset_flat_185_hint),
    Preset("Klassisk 4:3", R.string.projectsscreen_preset_classic, 1440, 1080, "4:3 · 1440×1080"),
)
/**
 * The cinema formats, cut from a picture [w]×[h0]: the largest that fits in it at each ratio – the same width for the
 * wide ones, the same height for the taller ones – so they keep the clips' resolution (4096×2560 → 2.39 at 4096×1712).
 * Sides even, the height of a wide one a multiple of 8. [fromSource]: [h0] is the clips' own picture (a MotionCam open
 * gate 4096×3072 – crops of the whole sensor); else the project's frame, taken as at least 16:9 tall (a project already
 * in a wide format doesn't shrink the taller ones).
 */
fun cinemaPresets(w: Int, h0: Int, fromSource: Boolean = false): List<Preset> {
    if (w <= 0 || h0 <= 0) return emptyList()
    val h = if (fromSource) h0 else maxOf(h0, w * 9 / 16)
    val list = listOf(
        "1.43" to "IMAX 70 mm", "1.66" to "European widescreen", "1.85" to "Flat", "1.90" to "DCI / IMAX digital",
        "2.00" to "Univisium", "2.20" to "70 mm Todd-AO", "2.39" to "Scope", "2.76" to "Ultra Panavision 70", "2.71" to "XPan 65:24",
    )
    return list.map { (r, name) ->
        val a = r.toDouble()
        val (cw, ch) = if (a >= w.toDouble() / h) w to ((w / a).toInt() / 8 * 8) else ((h * a).toInt() / 2 * 2) to h
        Preset("cine$r", 0, cw, ch, "$r:1 · ${cw}×$ch", labelText = if (r == "2.71") "XPan $r" else Str.t(R.string.projectsscreen_cinema_format, r, name))
    }
}

val FRAME_RATES = listOf(23.976, 24.0, 25.0, 29.97, 30.0, 48.0, 50.0, 59.94, 60.0, 100.0, 120.0)
val SEQ_SAMPLE_RATES = listOf(44_100, 48_000, 96_000)

/**
 * The rate the project settings start at: the project's own – the list's entry when it is one (29.97 for 30000/1001
 * as stored), else exactly as it is (12, 15, 90 fps). It used to be the list's nearest, so saving a name changed it (B01).
 */
internal fun settingsFps(fps: Double): Double = FRAME_RATES.firstOrNull { kotlin.math.abs(it - fps) < 0.001 } ?: fps

/** 29.97 → "29.97" ("29,97" in Swedish), 25.0 → "25" (decimal separator by locale). */
fun fpsLabel(f: Double): String = "%.3f".format(f).trimEnd('0').trimEnd(',', '.')

private fun durLabel(sec: Double): String {
    // (a project under a second showed "0:00")
    if (sec > 0.0 && sec < 1.0) return "%.1f s".format(sec)
    val s = sec.toInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** "today 12:07", "yesterday 12:07" or "21 Oct" ([withTime]: "21 Oct 12:07") – in the app's locale. */
private fun dateLabel(ms: Long, withTime: Boolean = false): String = dateLabel(ms, System.currentTimeMillis(), withTime)

/** (Calendar days in the phone's time zone: 22:35 the evening before is "yesterday" at 09:40, not "today".) */
internal fun dateLabel(ms: Long, now: Long, withTime: Boolean = false): String {
    val zone = java.time.ZoneId.systemDefault()
    fun day(t: Long) = java.time.Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
    val days = java.time.temporal.ChronoUnit.DAYS.between(day(ms), day(now))
    val locale = java.util.Locale.getDefault()
    val date = java.util.Date(ms)
    fun fmt(skeleton: String) = java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(date)
    return when {
        days < 1 -> Str.t(R.string.projectsscreen_today_at, fmt("jmm"))
        days < 2 -> Str.t(R.string.projectsscreen_yesterday_at, fmt("jmm"))
        else -> fmt(if (withTime) "dMMMjmm" else "dMMM")
    }
}

/**
 * The projects page: the project last opened at the top with Continue, the others as thumbnails under it, New project
 * floating in the corner. Tap a picture = open; the dots (or a long press) = more. The magnifier searches by name.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ProjectsScreen(backend: ProjectsBackend, onSettings: (() -> Unit)? = null, onClose: () -> Unit) {
    val haptics = rememberHaptics()
    // the project list is read from disk – on the IO thread, not in composition (the previous list shows until the new one is ready)
    val projects by produceState(emptyList<ProjectCard>(), backend, backend.revision) {
        value = kotlinx.coroutines.withContext(backend.io) { backend.list() }
    }
    var creating by remember { mutableStateOf(false) }
    // a low window (a phone on its side): New project is a button in the header – floating at the bottom it lay over Continue
    val low = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 560
    var menuFor by remember { mutableStateOf<ProjectCard?>(null) }
    var renaming by remember { mutableStateOf<ProjectCard?>(null) }
    var deleting by remember { mutableStateOf<ProjectCard?>(null) }
    var versionsOf by remember { mutableStateOf<ProjectCard?>(null) }
    var clearingCache by remember { mutableStateOf<ProjectCard?>(null) }
    // several projects selected, to delete them at once (the open one can't be: it is left out)
    var selecting by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var deletingMany by remember { mutableStateOf(false) }
    fun endSelect() { selecting = false; picked = emptySet() }
    val toaster = LocalToaster.current
    // the project and choice waiting for the file picker (kept if the activity is recreated meanwhile)
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    val createDoc = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val p = pendingExport; pendingExport = null
        if (uri != null && p != null) backend.export(p.substringAfter(':'), p.startsWith("m:"), uri)
    }
    // the backup folder is chosen once; the project waiting for it (id:name) is kept across a recreated activity
    var pendingBackup by rememberSaveable { mutableStateOf<String?>(null) }
    val pickFolder = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { tree ->
        val p = pendingBackup; pendingBackup = null
        if (tree != null) {
            backend.setBackupFolder(tree)
            if (p != null) backend.backup(p.substringBefore(':'), p.substringAfter(':'))
        }
    }
    val openDoc = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { backend.import(it) }
    }
    // files a failed export couldn't put back (the user's earlier package): saved elsewhere or removed from here
    val kept by produceState(emptyList<Pair<String, String>>(), backend, backend.revision, se.gendut.klipp.engine.ExportPublish.keptRevision.intValue) {
        value = kotlinx.coroutines.withContext(backend.io) { backend.keptFiles() }
    }
    var pendingKept by rememberSaveable { mutableStateOf<String?>(null) }
    var droppingKept by remember { mutableStateOf<Pair<String, String>?>(null) }
    val saveKeptDoc = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val k = pendingKept; pendingKept = null
        if (uri != null && k != null) backend.saveKept(k, uri)
    }
    // what is typed in the search field; null = not searching
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val hero = projects.firstOrNull { it.current } ?: projects.firstOrNull()
    // the list arrives after the first frame: the hero is then put in above "All projects", and the grid would keep
    // "All projects" at the top (it holds on to the first item it showed) – it starts at the top instead
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    LaunchedEffect(hero?.id) { if (hero != null && query == null && grid.firstVisibleItemIndex <= 1) grid.scrollToItem(0) }
    // the same when choosing several ends (cancelled, or the chosen ones deleted): the open project's card comes back above
    // the first tile, out of view – the open project looked gone from the list (the OnePlus, 2026-12-13)
    LaunchedEffect(selecting) { if (!selecting && query == null) grid.scrollToItem(0) }
    val shown = query?.trim().let { q ->
        when {
            selecting -> projects.filter { !it.current }
            q == null -> projects.filter { it.id != hero?.id }
            q.isEmpty() -> projects
            else -> projects.filter { it.name.contains(q, ignoreCase = true) }
        }
    }
    fun open(p: ProjectCard) { haptics.confirm(); backend.open(p.id); onClose() }
    // the system back leaves the search before it leaves the page
    androidx.activity.compose.BackHandler(query != null) { query = null }
    androidx.activity.compose.BackHandler(selecting) { endSelect() }
    // (the empty pointer input keeps touches on the page's bare parts from reaching the editor under it)
    Box(Modifier.fillMaxSize().background(K.Bg).pointerInput(Unit) {}.testTag("projects")) {
        Column(Modifier.fillMaxSize().safeArea()) {
            Row(
                // (taller with large text: the name was cut)
                Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 20.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val q = query
                if (selecting) {
                    HeaderButton(Ic.Close, stringResource(R.string.projectsscreen_cancel), Color.Transparent, Modifier.testTag("selectClose")) { endSelect() }
                    Text(pluralStringResource(R.plurals.projectsscreen_selected, picked.size, picked.size), color = K.OnSurface, fontSize = 22.sp, lineHeight = 28.sp, fontFamily = Type.Heavy, maxLines = 1, modifier = Modifier.weight(1f))
                    PillButton(stringResource(R.string.projectsscreen_all), { picked = shown.map { it.id }.toSet() }, filled = false)
                    PillButton(stringResource(R.string.projectsscreen_delete), { if (picked.isNotEmpty()) deletingMany = true }, filled = true, enabled = picked.isNotEmpty(),
                        modifier = Modifier.testTag("deleteSelected"))
                } else if (q != null) {
                    SearchField(q, { query = it }, Modifier.weight(1f))
                    HeaderButton(Ic.Close, stringResource(R.string.projectsscreen_search_close), Color.Transparent, Modifier.testTag("searchClose")) { query = null }
                } else {
                    Text("Klipp", color = K.OnSurface, fontSize = 45.sp, lineHeight = 52.sp, fontFamily = Type.Heavy, maxLines = 1, modifier = Modifier.weight(1f))
                    HeaderButton(Ic.Check, stringResource(R.string.projectsscreen_select), Color.Transparent, Modifier.testTag("selectProjects")) { haptics.tick(); selecting = true }
                    HeaderButton(Ic.Search, stringResource(R.string.projectsscreen_search), Color.Transparent, Modifier.testTag("searchProjects")) { query = "" }
                    if (low) HeaderButton(Ic.Plus, stringResource(R.string.projectsscreen_new_project), Color.Transparent, Modifier.testTag("newProject")) { haptics.confirm(); creating = true }
                    if (onSettings != null) HeaderButton(Ic.Gear, stringResource(R.string.app_app_settings), K.SurfaceHigh, Modifier.testTag("appSettings")) { onSettings() }
                }
            }
            backend.progress?.let { f ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).testTag("packProgress")) {
                    // (what is being done and to what – a backup, an export, an import – not just "Copying…", F06)
                    Text(backend.progressWhat?.let { "$it · ${(f * 100).toInt()} %" } ?: stringResource(R.string.projectsscreen_copying, (f * 100).toInt()),
                        color = K.OnSurfaceVar, fontSize = 13.sp)
                    androidx.compose.material3.LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth().padding(top = 6.dp), color = K.Primary, trackColor = K.SurfaceHigh)
                }
            }
            for (k in kept) KeptRow(k.second, video = k.first.startsWith("video"), onSave = { pendingKept = k.first; if (!saveKeptDoc.openPicker(k.second, toaster)) pendingKept = null }, onRemove = { droppingKept = k })
            LazyVerticalGrid(
                GridCells.Adaptive(160.dp), Modifier.weight(1f).testTag("projectGrid"), state = grid,
                // (room for New project under the last row)
                contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 96.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (query == null && !selecting) {
                    hero?.let { h ->
                        item(key = "hero", span = { GridItemSpan(maxLineSpan) }) {
                            val b by produceState<BackupInfo?>(null, h.id, backend.revision) { value = withContext(backend.io) { backend.backupInfo(h.id) } }
                            HeroCard(h, b, onOpen = { open(h) }, onMenu = { haptics.heavy(); menuFor = h })
                        }
                    }
                    item(key = "all", span = { GridItemSpan(maxLineSpan) }) {
                        AllProjectsRow(projects.size) { haptics.tick(); openDoc.openPicker(arrayOf("*/*"), toaster) }
                    }
                }
                items(shown, key = { it.id }) { p ->
                    if (selecting) {
                        val toggle = { haptics.tick(); picked = if (p.id in picked) picked - p.id else picked + p.id }
                        ProjectTile(p, onOpen = toggle, onMenu = toggle, picked = p.id in picked)
                    } else ProjectTile(p, onOpen = { open(p) }, onMenu = { haptics.heavy(); menuFor = p })
                }
                if (query != null && shown.isEmpty()) item(key = "none", span = { GridItemSpan(maxLineSpan) }) {
                    Text(stringResource(R.string.projectsscreen_search_none), color = K.OnSurfaceVar, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp).testTag("searchNone"))
                }
            }
        }
        if (!selecting && !low) NewProjectButton(Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(end = 16.dp, bottom = 28.dp)) {
            haptics.confirm(); creating = true
        }
    }
    if (creating) NewProjectDialog(onDismiss = { creating = false }) { spec ->
        creating = false; backend.create(spec); onClose()
    }
    menuFor?.let { p ->
        AlertDialog(
            onDismissRequest = { menuFor = null },
            title = { Text(p.name) },
            text = { androidx.compose.foundation.layout.Column {
                // (scrolls on a small screen: the backup rows have hints)
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MenuRow(stringResource(R.string.projectsscreen_open)) { menuFor = null; backend.open(p.id); onClose() }
                    MenuRow(stringResource(R.string.projectsscreen_rename)) { menuFor = null; renaming = p }
                    MenuRow(stringResource(R.string.projectsscreen_duplicate)) { menuFor = null; backend.duplicate(p.id) }
                    // start selecting with this project, to delete several (near the top: the menu is taller than the screen)
                    if (!p.current) MenuRow(stringResource(R.string.projectsscreen_select_several)) { menuFor = null; selecting = true; picked = setOf(p.id) }
                    // keeping the project safe: a file of its own (with or without the media) and the versions kept in the app
                    fun export(withMedia: Boolean) {
                        menuFor = null
                        pendingExport = (if (withMedia) "m:" else "p:") + p.id
                        if (!createDoc.openPicker(ProjectPackageName.of(p.name, System.currentTimeMillis()), toaster)) pendingExport = null
                    }
                    // backups: a new file in the chosen folder each time
                    val folder = remember(backend.revision) { backend.backupFolder() }
                    val info by produceState<BackupInfo?>(null, p.id, backend.revision) { value = withContext(backend.io) { backend.backupInfo(p.id) } }
                    if (folder != null) {
                        ExportChoice(stringResource(R.string.projectsscreen_backup_now), stringResource(R.string.projectsscreen_backup_now_hint, folder), "backupNow") {
                            menuFor = null; haptics.confirm(); backend.backup(p.id, p.name)
                        }
                    } else {
                        ExportChoice(stringResource(R.string.projectsscreen_backup_choose), stringResource(R.string.projectsscreen_backup_choose_hint), "backupChoose") {
                            menuFor = null; pendingBackup = p.id + ":" + p.name
                            if (!pickFolder.openPicker(null, toaster)) pendingBackup = null
                        }
                    }
                    info?.let { b ->
                        Text(backupLabel(b), color = if (b.changed || b.time == null || !b.complete) K.OnSurface else K.OnSurfaceVar, fontSize = 12.sp,
                            modifier = Modifier.padding(start = 12.dp, end = 8.dp, bottom = 4.dp).testTag("backupStatus"))
                    }
                    ExportChoice(stringResource(R.string.projectsscreen_backup_with_media), stringResource(R.string.projectsscreen_export_with_media_hint), "exportWithMedia") { export(true) }
                    ExportChoice(stringResource(R.string.projectsscreen_export_file_only), stringResource(R.string.projectsscreen_export_only_hint), "exportProjectOnly") { export(false) }
                    MenuRow(stringResource(R.string.projectsscreen_versions)) { menuFor = null; versionsOf = p }
                    if (folder != null) MenuRow(stringResource(R.string.projectsscreen_backup_change)) { menuFor = null; pendingBackup = null; pickFolder.openPicker(null, toaster) }
                    MenuRow(stringResource(R.string.project_cache_menu), tag = "projectCache") { menuFor = null; clearingCache = p }
                    if (!p.current) MenuRow(stringResource(R.string.projectsscreen_delete), danger = true) { menuFor = null; deleting = p }
                    Text(stringResource(R.string.projectsscreen_safety_note), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 10.dp).testTag("safetyNote"))
                }
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            } },
            confirmButton = { FlatTextButton(onClick = { menuFor = null }) { Text(stringResource(R.string.projectsscreen_close)) } },
            containerColor = K.SurfaceHigh,
        )
    }
    clearingCache?.let { p -> ProjectCacheDialog(p, backend, onDismiss = { clearingCache = null }) { clearingCache = null; haptics.confirm(); backend.clearCaches(p.id) } }
    versionsOf?.let { p ->
        val list by produceState<List<Pair<Long, Int>>?>(null, p.id) { value = withContext(backend.io) { backend.versions(p.id) } }
        AlertDialog(
            onDismissRequest = { versionsOf = null },
            title = { Text(stringResource(R.string.projectsscreen_versions_title, p.name)) },
            text = { androidx.compose.foundation.layout.Column {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.projectsscreen_versions_not_backup), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
                        modifier = Modifier.padding(bottom = 8.dp).testTag("versionsNotBackup"))
                    val l = list
                    when {
                        l == null -> Unit
                        l.isEmpty() -> Text(stringResource(R.string.projectsscreen_versions_none), color = K.OnSurfaceVar, fontSize = 14.sp)
                        else -> {
                            Text(stringResource(R.string.projectsscreen_versions_hint), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
                            for ((stamp, clips) in l) {
                                ExportChoice(dateLabel(stamp, withTime = true), stringResource(R.string.projectsscreen_version_restore_as_new, pluralStringResource(R.plurals.app_n_clips, clips, clips)), "version:$stamp") {
                                    versionsOf = null; haptics.confirm(); backend.restoreVersion(p.id, stamp)
                                }
                            }
                        }
                    }
                }
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            } },
            confirmButton = { FlatTextButton(onClick = { versionsOf = null }) { Text(stringResource(R.string.projectsscreen_close)) } },
            containerColor = K.SurfaceHigh,
        )
    }
    renaming?.let { p ->
        var name by remember(p.id) { mutableStateOf(p.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.projectsscreen_rename)) },
            text = { androidx.compose.foundation.layout.Column { TextInput(stringResource(R.string.projectsscreen_name), name, focus = true) { name = it }
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            } },
            confirmButton = { FlatTextButton(onClick = { renaming = null; backend.rename(p.id, name.ifBlank { p.name }) }) { Text(stringResource(R.string.projectsscreen_save)) } },
            dismissButton = { FlatTextButton(onClick = { renaming = null }) { Text(stringResource(R.string.projectsscreen_cancel)) } },
            containerColor = K.SurfaceHigh,
        )
    }
    if (deletingMany) {
        val n = picked.size
        AlertDialog(
            onDismissRequest = { deletingMany = false },
            title = { Text(pluralStringResource(R.plurals.projectsscreen_delete_many_title, n, n)) },
            text = { Text(stringResource(R.string.projectsscreen_delete_text)) },
            confirmButton = { FlatTextButton(onClick = {
                deletingMany = false
                val gone = picked
                endSelect()
                haptics.heavy()
                for (id in gone) backend.delete(id)
            }, modifier = Modifier.testTag("deleteSelectedOk")) { Text(stringResource(R.string.projectsscreen_delete), color = K.Error) } },
            dismissButton = { FlatTextButton(onClick = { deletingMany = false }) { Text(stringResource(R.string.projectsscreen_cancel)) } },
            containerColor = K.SurfaceHigh,
        )
    }
    droppingKept?.let { k ->
        AlertDialog(
            onDismissRequest = { droppingKept = null },
            title = { Text(stringResource(R.string.projectsscreen_kept_remove_title, k.second)) },
            text = { Text(stringResource(R.string.projectsscreen_kept_remove_text)) },
            confirmButton = { FlatTextButton(onClick = { droppingKept = null; backend.dropKept(k.first) }) { Text(stringResource(R.string.projectsscreen_kept_remove), color = K.Error) } },
            dismissButton = { FlatTextButton(onClick = { droppingKept = null }) { Text(stringResource(R.string.projectsscreen_cancel)) } },
            containerColor = K.SurfaceHigh,
        )
    }
    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.projectsscreen_delete_title, p.name)) },
            text = { androidx.compose.foundation.layout.Column { Text(stringResource(R.string.projectsscreen_delete_text))
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            } },
            confirmButton = { FlatTextButton(onClick = { deleting = null; backend.delete(p.id) }) { Text(stringResource(R.string.projectsscreen_delete), color = K.Error) } },
            dismissButton = { FlatTextButton(onClick = { deleting = null }) { Text(stringResource(R.string.projectsscreen_cancel)) } },
            containerColor = K.SurfaceHigh,
        )
    }
}

/** Asks before the caches only project [p] uses are cleared: what goes and how much, what stays, and what it costs. */
@Composable
private fun ProjectCacheDialog(p: ProjectCard, backend: ProjectsBackend, onDismiss: () -> Unit, onClear: () -> Unit) {
    // (worked out: false until it is; then null = whose the files are can't be told)
    var known by remember(p.id) { mutableStateOf(false) }
    var use by remember(p.id) { mutableStateOf<ProjectCacheUse?>(null) }
    LaunchedEffect(p.id, backend.revision) { use = backend.cacheUse(p.id); known = true }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.project_cache_title, p.name)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val u = use
            Text(
                when {
                    !known -> stringResource(R.string.project_cache_counting)
                    u == null -> stringResource(R.string.project_cache_unknown)
                    else -> stringResource(R.string.project_cache_size, u.total / 1e6, u.proxies / 1e6, u.renders / 1e6, u.nodes / 1e6)
                },
                color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.testTag("projectCache:size"),
            )
            Text(stringResource(R.string.project_cache_text), color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp)
            if (u != null && u.shared > 0) Text(pluralStringResource(R.plurals.project_cache_shared, u.shared, u.shared), color = K.OnSurfaceVar,
                fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.testTag("projectCache:shared"))
            Text(stringResource(R.string.project_cache_kept), color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 18.sp)
            // a message (an action refused, an error) shows in the dialog, not behind it
            MessageHost(inline = true)
        } },
        confirmButton = { FlatTextButton(onClick = onClear, enabled = use != null, modifier = Modifier.testTag("projectCache:clear")) { Text(stringResource(R.string.project_cache_clear)) } },
        dismissButton = { FlatTextButton(onClick = onDismiss, modifier = Modifier.testTag("projectCache:cancel")) { Text(stringResource(R.string.projectsscreen_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/** The package's file name: the project's name (without characters file systems refuse) + .klipp. */
object ProjectPackageName {
    fun of(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "Klipp" } + "." + se.gendut.klipp.engine.ProjectPackage.EXT

    /** With the date and time ("Sommar 2026-11-11 1420.klipp"): each backup gets a name of its own, so none is replaced by mistake. */
    fun of(name: String, at: Long): String =
        of(name).removeSuffix("." + se.gendut.klipp.engine.ProjectPackage.EXT) + " " +
            java.text.SimpleDateFormat("yyyy-MM-dd HHmm", java.util.Locale.ROOT).format(java.util.Date(at)) + "." + se.gendut.klipp.engine.ProjectPackage.EXT
}

@Composable
private fun ExportChoice(title: String, hint: String, tag: String, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(K.SurfaceHighest)
            .combinedClickable(onClick = onClick).padding(14.dp).testTag(tag)
    ) {
        Text(title, color = K.OnSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(hint, color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun MenuRow(label: String, danger: Boolean = false, tag: String? = null, onClick: () -> Unit) {
    Text(
        label, color = if (danger) K.Error else K.OnSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
        modifier = (if (tag != null) Modifier.testTag(tag) else Modifier).fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 14.dp),
    )
}

/** Behind a badge on a picture: dark enough for white text on any frame. */
private val Scrim = Color(0xBF0F1012)

/** A round button in the page's header. */
@Composable
private fun HeaderButton(icon: ImageVector, desc: String, bg: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    Box(
        modifier.size(44.dp).pressPop(src, 0.85f).clip(CircleShape).background(bg)
            .clickable(interactionSource = src, indication = null, role = Role.Button) { haptics.press(); onClick() },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = K.OnSurface, modifier = Modifier.size(22.dp)) }
}

/** The header's search field: it takes the keyboard when it appears. */
@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, modifier: Modifier) {
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    BasicTextField(
        value, onChange, singleLine = true,
        textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain),
        cursorBrush = SolidColor(K.Primary),
        modifier = modifier.focusRequester(requester).testTag("searchField"),
        decorationBox = { inner ->
            Row(
                Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(K.SurfaceHigh).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Ic.Search, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(stringResource(R.string.projectsscreen_search), color = K.Outline, fontSize = 16.sp, maxLines = 1)
                    inner()
                }
            }
        },
    )
}

@Composable
private fun rememberThumb(p: ProjectCard): ImageBitmap? {
    val img by produceState<ImageBitmap?>(null, p.thumb, p.modified) {
        value = p.thumb?.let { f -> withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() }.getOrNull() } }
    }
    return img
}

/** A project's picture: its thumbnail, or a film strip until it has one. Tap = open, long press = more. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProjectPicture(p: ProjectCard, corner: Int, modifier: Modifier, onOpen: () -> Unit, onMenu: () -> Unit, picked: Boolean? = null,
                           badges: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    val img = rememberThumb(p)
    // (while several are chosen a tap chooses, it doesn't open: the name and whether it is chosen, for a screen reader)
    val label = if (picked != null) p.name else stringResource(R.string.projectsscreen_open_named, p.name)
    Box(
        modifier.clip(RoundedCornerShape(corner.dp)).background(K.SurfaceHigh)
            .combinedClickable(role = if (picked != null) Role.Checkbox else Role.Button, onClick = onOpen, onLongClick = onMenu)
            .semantics { contentDescription = label; if (picked != null) selected = picked }
            .testTag("project:${p.id}"),
    ) {
        if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else if (p.thumb == null) Icon(Ic.Film, null, tint = K.Outline, modifier = Modifier.align(Alignment.Center).size(28.dp))
        badges()
    }
}

/** The project last opened: a large picture, its name and facts, and Continue. */
@Composable
private fun HeroCard(p: ProjectCard, backup: BackupInfo?, onOpen: () -> Unit, onMenu: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(K.Surface).padding(8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // a low window (a phone on its side): a lower picture, so Continue isn't under New project at the bottom
        val low = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 560
        ProjectPicture(p, 20, Modifier.fillMaxWidth().height(if (low) 110.dp else 180.dp), onOpen, onMenu) {
            Text(
                stringResource(R.string.projectsscreen_last_opened), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.TopStart).padding(10.dp).clip(RoundedCornerShape(12.dp)).background(Scrim).padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        Row(Modifier.padding(start = 12.dp, end = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(p.name, color = K.OnSurface, fontSize = 22.sp, lineHeight = 28.sp, fontFamily = Type.Heavy, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // the facts shrink a little on a narrow phone before they are cut
                BasicText(
                    factsLabel(p), color = { K.OnSurfaceVar }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontFamily = Type.Plain),
                    autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 13.sp, stepSize = 0.5.sp),
                )
                // the backups, in a word (shown once known; "changed" and "never" stand out a little)
                backup?.let { b ->
                    Text(backupLabel(b), color = if (b.time != null && !b.changed && b.complete) K.OnSurfaceVar else K.OnSurface, fontSize = 12.sp, lineHeight = 16.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("heroBackup"))
                }
            }
            // the page's play: the one filled accent
            val src = remember { MutableInteractionSource() }
            Row(
                Modifier.height(52.dp).pressPop(src, 0.94f).clip(RoundedCornerShape(20.dp)).background(K.Primary)
                    .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onOpen)
                    .padding(start = 16.dp, end = 22.dp).testTag("continue"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Ic.Play, null, tint = K.OnPrimary, modifier = Modifier.size(20.dp))
                Text(stringResource(R.string.projectsscreen_continue), color = K.OnPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            // the same menu as a long press on the picture (back up, versions …), for those who don't know the long press
            Box(
                Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onMenu).testTag("projectMenu:${p.id}"),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.MoreVert, stringResource(R.string.projectsscreen_more_for, p.name), tint = K.OnSurface, modifier = Modifier.size(22.dp)) }
        }
    }
}

/** "1:12 · 1080p 25 · today 09:14": the length, the format and when it was last changed. */
private fun factsLabel(p: ProjectCard): String {
    val format = if (p.width > 0 && p.height > 0) {
        val long = maxOf(p.width, p.height); val short = minOf(p.width, p.height)
        // 16:9 either way up goes by its short side, anything else by its size
        (if (long * 9 == short * 16) "${short}p" else "${p.width}×${p.height}") + (if (p.fps > 0) " ${fpsLabel(p.fps)}" else "")
    } else null
    return listOfNotNull(if (p.duration > 0) durLabel(p.duration) else null, format, dateLabel(p.modified)).joinToString(" · ")
}

/** "All projects · 5" over the grid, with Import at its end. */
/** A file a failed export couldn't put back, kept in the app: save it elsewhere, or remove it. */
@Composable
private fun KeptRow(name: String, video: Boolean, onSave: () -> Unit, onRemove: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).testTag("keptFile")) {
        Text(stringResource(R.string.projectsscreen_kept_title, name), color = K.OnSurface, fontSize = 14.sp)
        Text(stringResource(if (video) R.string.export_video_keep_hint else R.string.projectsscreen_kept_hint), color = K.OnSurfaceVar, fontSize = 13.sp)
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(stringResource(R.string.projectsscreen_save), onSave, Modifier.testTag("keptSave"))
            PillButton(stringResource(R.string.projectsscreen_kept_remove), onRemove, Modifier.testTag("keptRemove"), filled = false)
        }
    }
}

@Composable
private fun AllProjectsRow(count: Int, onImport: () -> Unit) {
    val all = stringResource(R.string.projectsscreen_all_projects)
    val heading = buildAnnotatedString {
        append(all)
        withStyle(SpanStyle(color = K.OnSurfaceVar, fontWeight = FontWeight.Medium)) { append(" · $count") }
    }
    val headStyle = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontFamily = Type.Heavy)
    val importStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    val import = stringResource(R.string.projectsscreen_import)
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    BoxWithConstraints { val wide = constraints.maxWidth; Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        // (the heading comes first: on a narrow phone the button says only "Import" – the heading was pushed down to "All")
        val room = wide - with(androidx.compose.ui.platform.LocalDensity.current) { (12 + 12 + 18 + 6 + 12 + 8).dp.roundToPx() }
        val whole = measurer.measure(heading, headStyle, maxLines = 1).size.width +
            measurer.measure(import, androidx.compose.material3.LocalTextStyle.current.merge(importStyle), maxLines = 1).size.width <= room
        Text(heading, color = K.OnSurface, style = headStyle, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).testTag("allProjects"))
        Row(
            Modifier.height(44.dp).clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onImport)
                .padding(horizontal = 12.dp).testTag("importProject"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Ic.Download, null, tint = K.OnSurface, modifier = Modifier.size(18.dp))
            Text(if (whole) import else stringResource(R.string.projectsscreen_import_short), color = K.OnSurface, style = androidx.compose.material3.LocalTextStyle.current.merge(importStyle), maxLines = 1,
                modifier = if (whole) Modifier else Modifier.semantics { contentDescription = import })
        }
    } }
}

/**
 * A package with media that couldn't be saved: why, that the project itself is still in Klipp, and the way on – the
 * project file alone, with what it lacks. Shown over the app, not only on the projects page (an export goes on after it is
 * closed).
 */
@Composable
fun PackageFailedDialog(backend: ProjectsBackend) {
    // (the project waiting for the file picker, kept if the activity is recreated meanwhile)
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val toaster = LocalToaster.current
    val createDoc = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = pending; pending = null
        if (uri != null && id != null) backend.export(id, false, uri)
    }
    val f = backend.packageFailure ?: return
    AlertDialog(
        onDismissRequest = { backend.dismissPackageFailure() },
        title = { Text(stringResource(R.string.projectsscreen_package_failed_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(f.message, color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.testTag("packageFailed:why"))
            Text(stringResource(R.string.projectsscreen_package_failed_safe, f.name), color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp)
            Text(stringResource(R.string.projectsscreen_package_failed_without), color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 18.sp)
            MessageHost(inline = true)
        } },
        confirmButton = { FlatTextButton(onClick = {
            pending = f.id
            // (no picker to open: the dialog stays, with what it says about the project)
            if (createDoc.openPicker(ProjectPackageName.of(f.name, System.currentTimeMillis()), toaster)) backend.dismissPackageFailure()
            else pending = null
        }, modifier = Modifier.testTag("packageFailed:without")) { Text(stringResource(R.string.projectsscreen_package_failed_save)) } },
        dismissButton = { FlatTextButton(onClick = { backend.dismissPackageFailure() }) { Text(stringResource(R.string.projectsscreen_close)) } },
        containerColor = K.SurfaceHigh,
    )
}

@Composable
private fun ProjectTile(p: ProjectCard, onOpen: () -> Unit, onMenu: () -> Unit, picked: Boolean? = null) {
    Column(Modifier.padding(bottom = 10.dp)) {
        val pic = Modifier.fillMaxWidth().aspectRatio(1.83f).then(if (picked == true) Modifier.border(3.dp, K.Primary, RoundedCornerShape(16.dp)) else Modifier)
        ProjectPicture(p, 16, pic, onOpen, onMenu, picked) {
            // selected for deleting
            if (picked == true) Box(
                Modifier.align(Alignment.Center).size(32.dp).clip(CircleShape).background(K.Primary),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.Check, null, tint = K.OnPrimary, modifier = Modifier.size(20.dp)) }
            if (p.duration > 0) Text(
                durLabel(p.duration), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Scrim).padding(horizontal = 7.dp, vertical = 2.dp),
            )
        }
        // (two lines of large text are taller than the button beside them: the date was cut)
        Row(Modifier.heightIn(min = 44.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).testTag("projectName:${p.id}")) {
                Text(p.name, color = K.OnSurface, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(dateLabel(p.modified), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // (no menu while several are chosen: there the dots only chose the project, under a name that said "More")
            if (picked == null) Box(
                Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onMenu).testTag("projectMenu:${p.id}"),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.MoreVert, stringResource(R.string.projectsscreen_more_for, p.name), tint = K.OnSurface, modifier = Modifier.size(20.dp)) }
        }
    }
}

/** New project, floating over the grid's corner. */
@Composable
private fun NewProjectButton(modifier: Modifier, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Row(
        modifier.pressPop(src, 0.94f).shadow(12.dp, RoundedCornerShape(20.dp)).clip(RoundedCornerShape(20.dp)).background(K.SurfaceHighest)
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .height(56.dp).padding(start = 16.dp, end = 22.dp).testTag("newProject"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Ic.Plus, null, tint = K.OnSurface, modifier = Modifier.size(22.dp))
        Text(stringResource(R.string.projectsscreen_new_project), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** New project: name, format (or "like the first clip") and frame rate. */
@Composable
fun NewProjectDialog(onDismiss: () -> Unit, onCreate: (NewProjectSpec) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var name by remember { mutableStateOf("") }
    var preset by remember { mutableStateOf<Preset?>(null) }
    var custom by remember { mutableStateOf(false) }
    var cw by remember { mutableStateOf("1920") }
    var ch by remember { mutableStateOf("1080") }
    var fps by remember { mutableStateOf<Double?>(null) }
    var sr by remember { mutableStateOf(48_000) }
    var mono by remember { mutableStateOf(false) }
    var export by remember { mutableStateOf(se.gendut.klipp.engine.ExportSettings.load(ctx, null)) }
    var showExport by remember { mutableStateOf(false) }
    // frame rate, sound, other formats and the export's defaults: behind "Advanced" (all kept when it is closed again)
    var advanced by remember { mutableStateOf(false) }
    // custom format: even dimensions between 16 and 8192 (the encoders require even sizes)
    fun dim(t: String) = t.toIntOrNull()?.takeIf { it in 16..8192 }?.let { it / 2 * 2 }
    // "Like the first clip": the frame rate can follow the clip too; otherwise 25 until one is picked
    val autoFps = !custom && preset == null
    val shownFps = if (autoFps) fps else fps ?: 25.0
    val size: Pair<Int, Int>? = if (custom) dim(cw)?.let { w -> dim(ch)?.let { h -> w to h } } else preset?.let { it.w to it.h }
    AlertDialog(
        modifier = Modifier.aboveKeyboard(), properties = TypingDialog,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.projectsscreen_new_project)) },
        text = { androidx.compose.foundation.layout.Column {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                TextInput(stringResource(R.string.projectsscreen_name), name) { name = it }
                // the format in three plain choices; the others are under Advanced
                val portrait = PRESETS.first { it.key == "Stående" }
                val landscape = PRESETS.first { it.key == "Liggande HD" }
                val simple = when {
                    custom -> -1
                    preset == null -> 0
                    preset == portrait -> 1
                    preset == landscape -> 2
                    else -> -1
                }
                SectionLabel(stringResource(R.string.projectsscreen_format))
                ConnectedToggleGroup(
                    listOf(stringResource(R.string.projectsscreen_fmt_auto_short), stringResource(R.string.projectsscreen_fmt_portrait_short), stringResource(R.string.projectsscreen_fmt_landscape_short)),
                    simple, { i -> custom = false; preset = when (i) { 1 -> portrait; 2 -> landscape; else -> null } },
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), tag = { "fmtSimple:$it" },
                )
                Text(
                    when {
                        custom -> stringResource(R.string.projectsscreen_custom_format)
                        preset == null -> stringResource(R.string.projectsscreen_like_first_clip_hint)
                        else -> "${preset!!.label} · ${preset!!.hint}"
                    },
                    color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("fmtHint"),
                )
                PresetRow(stringResource(if (advanced) R.string.projectsscreen_hide_advanced else R.string.projectsscreen_advanced),
                    stringResource(R.string.projectsscreen_advanced_hint), advanced) { advanced = !advanced }
                if (advanced) {
                    FormatPicker(preset, custom, auto = true) { p, c -> preset = p; custom = c }
                    if (custom) {
                        Row {
                            TextInput(stringResource(R.string.projectsscreen_width), cw, Modifier.weight(1f), stacked = true, number = true) { cw = it.filter(Char::isDigit).take(4) }
                            TextInput(stringResource(R.string.projectsscreen_height), ch, Modifier.weight(1f), stacked = true, number = true) { ch = it.filter(Char::isDigit).take(4) }
                        }
                        if (size == null) Text(stringResource(R.string.projectsscreen_size_error), color = K.Error, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp))
                    }
                    FpsPicker(shownFps, auto = autoFps) { fps = it }
                    SampleRatePicker(sr) { sr = it }
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SpringChip(stringResource(R.string.projectsscreen_stereo), !mono, { mono = false })
                        SpringChip(stringResource(R.string.projectsscreen_mono), mono, { mono = true })
                    }
                    SectionLabel(stringResource(R.string.projectsscreen_export))
                    PresetRow(stringResource(if (showExport) R.string.projectsscreen_hide_export_settings else R.string.projectsscreen_export_settings),
                        stringResource(R.string.projectsscreen_export_settings_hint), showExport) { showExport = !showExport }
                    if (showExport) {
                        val (w, h) = size ?: (1920 to 1080)
                        ExportOptions(export.copy(hdr = false), w, h, shownFps ?: 60.0, hdrPossible = false,
                            hdrBlocked = stringResource(R.string.settings_hdr_at_export), projectMono = mono, current = { export.copy(hdr = false) }) { export = it }
                    }
                }
            }
            // a message (an action refused, an error) shows in the dialog, not behind it
            MessageHost(inline = true)
        } },
        confirmButton = {
            AccentButton(
                onClick = {
                    val f = if (size != null) shownFps ?: 25.0 else fps
                    onCreate(NewProjectSpec(name, size?.first, size?.second, f, sr, mono, export))
                },
                enabled = !custom || size != null,
                modifier = Modifier.testTag("create"),
            ) { Text(stringResource(R.string.projectsscreen_create)) }
        },
        dismissButton = { FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.projectsscreen_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/** Format: the presets, "like the first clip" ([auto]) and a custom format. onPick(preset, custom). */
@Composable
fun FormatPicker(selected: Preset?, custom: Boolean, auto: Boolean, cinema: List<Preset> = emptyList(), onPick: (Preset?, Boolean) -> Unit) {
    val all = PRESETS + cinema
    val opts = buildList {
        if (auto) add(Opt("auto", Str.t(R.string.projectsscreen_like_first_clip), Str.t(R.string.projectsscreen_like_first_clip_hint), key = "auto"))
        PRESETS.forEach { add(Opt(it.key, it.label, it.hint, key = it.key)) }
        cinema.forEach { add(Opt(it.key, it.label, it.hint, key = it.key)) }
        add(Opt("custom", Str.t(R.string.projectsscreen_custom_format), Str.t(R.string.projectsscreen_custom_format_hint), key = "custom"))
    }
    val sel = if (custom || (!auto && selected == null)) "custom" else selected?.key ?: "auto"
    DropField(stringResource(R.string.projectsscreen_format), opts, sel, "fmt") { v ->
        when (v) {
            "auto" -> onPick(null, false)
            "custom" -> onPick(null, true)
            else -> onPick(all.first { it.key == v }, false)
        }
    }
}

/** Frame rate; with [auto] also "like the first clip" (null). */
@Composable
fun FpsPicker(selected: Double?, auto: Boolean, current: Double? = null, onPick: (Double?) -> Unit) {
    val opts = buildList {
        if (auto) add(Opt<Double?>(null, Str.t(R.string.projectsscreen_like_first_clip), key = "auto"))
        // the project's own rate when it isn't one of the list's (12, 15, 90 fps …): shown as it is and kept unless another is
        // picked (B01: the nearest of the list was chosen in its place, and saving a name changed the project's rate)
        current?.takeIf { c -> FRAME_RATES.none { kotlin.math.abs(it - c) < 0.001 } }?.let { c ->
            add(Opt<Double?>(c, Str.t(R.string.exportui_fps_value, fpsLabel(c)), Str.t(R.string.projectsscreen_fps_hint_project), key = fpsLabel(c)))
        }
        FRAME_RATES.forEach { add(Opt<Double?>(it, Str.t(R.string.exportui_fps_value, fpsLabel(it)), fpsHint(it), key = fpsLabel(it))) }
    }
    val sel = selected?.let { f -> FRAME_RATES.firstOrNull { kotlin.math.abs(it - f) < 0.001 } } ?: selected
    DropField(stringResource(R.string.projectsscreen_frame_rate), opts, sel, "fps", onPick = onPick)
}

private fun fpsHint(f: Double): String? = when (f) {
    23.976, 24.0 -> Str.t(R.string.projectsscreen_fps_hint_film)
    25.0, 50.0 -> Str.t(R.string.projectsscreen_fps_hint_pal)
    29.97, 59.94 -> Str.t(R.string.projectsscreen_fps_hint_ntsc)
    30.0, 60.0 -> Str.t(R.string.projectsscreen_fps_hint_phones)
    48.0 -> Str.t(R.string.projectsscreen_fps_hint_hfr)
    100.0, 120.0 -> Str.t(R.string.projectsscreen_fps_hint_slowmo)
    else -> null
}

@Composable
fun SampleRatePicker(selected: Int, onPick: (Int) -> Unit) {
    val rates = (SEQ_SAMPLE_RATES + selected).distinct().sorted()
    val hint44 = stringResource(R.string.projectsscreen_sr_hint_44)
    val hint48 = stringResource(R.string.projectsscreen_sr_hint_48)
    val hint96 = stringResource(R.string.projectsscreen_sr_hint_96)
    DropField(stringResource(R.string.projectsscreen_sample_rate), rates.map { r ->
        Opt(r, srLabel(r), when (r) { 44_100 -> hint44; 48_000 -> hint48; 96_000 -> hint96; else -> null }, key = "sr$r")
    }, selected, "sr", onPick = onPick)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PresetRow(label: String, hint: String, on: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (on) K.Primary else Color.Transparent, label = "pr")
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(14.dp)).background(bg)
            .combinedClickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("preset:$label"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(hint, color = if (on) K.OnPrimary.copy(alpha = 0.8f) else K.OnSurfaceVar, fontSize = 11.sp)
        }
        if (on) Icon(Ic.Check, null, tint = K.OnPrimary, modifier = Modifier.size(18.dp))
    }
}


/** Project settings for the open project. */
@Composable
fun ProjectSettingsDialog(
    name: String, width: Int, height: Int, fps: Double, sampleRate: Int,
    onDismiss: () -> Unit,
    /** Extra section at the end (e.g. proxy/cache). */
    extra: @Composable () -> Unit = {},
    /** The largest picture among the clips (their files' size): the cinema formats are cut from it; null = from the frame. */
    source: Pair<Int, Int>? = null,
    /** The project's setting: its clips fill the frame (cropped) or fit inside it (bars) – also clips added later. */
    fill: Boolean = false,
    onApply: (name: String, w: Int, h: Int, fps: Double, sampleRate: Int, fill: Boolean) -> Unit,
) {
    var n by remember { mutableStateOf(name) }
    val cinema = remember(source, width, height) { source?.let { cinemaPresets(it.first, it.second, fromSource = true) } ?: cinemaPresets(width, height) }
    var preset by remember(cinema) { mutableStateOf((PRESETS + cinema).firstOrNull { it.w == width && it.h == height }) }
    var fillSet by remember { mutableStateOf(fill) }
    var w by remember { mutableStateOf(width.toString()) }
    var h by remember { mutableStateOf(height.toString()) }
    // (the project's exact rate: only a rate picked here changes it – B01)
    var f by remember { mutableStateOf<Double?>(settingsFps(fps)) }
    var sr by remember { mutableStateOf(sampleRate) }
    // the project's own size is kept exactly, whatever it is (saving a new name made 9000 to 8192 and 1081 to 1080); a new
    // size is as in New project, on both sides – said when it can't be used (an empty width was saved as the old one, 9 as
    // 16 and 99999 as 8192, without a word)
    val ownSize = w.toIntOrNull() == width && h.toIntOrNull() == height
    fun side(t: String): Int? = t.toIntOrNull()?.takeIf { it in 16..8192 }?.let { it / 2 * 2 }
    val newW = if (ownSize) width else side(w)
    val newH = if (ownSize) height else side(h)
    AlertDialog(
        modifier = Modifier.aboveKeyboard(), properties = TypingDialog,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.projectsscreen_project_settings)) },
        text = { androidx.compose.foundation.layout.Column {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                TextInput(stringResource(R.string.projectsscreen_name), n) { n = it }
                FormatPicker(preset, preset == null, auto = false, cinema = cinema) { p, _ -> preset = p; if (p != null) { w = p.w.toString(); h = p.h.toString() } }
                if (source != null) Text(stringResource(R.string.projectsscreen_cinema_from, source.first, source.second), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
                Row {
                    TextInput(stringResource(R.string.projectsscreen_width), w, Modifier.weight(1f), stacked = true, number = true) { w = it.filter(Char::isDigit).take(5); preset = null }
                    TextInput(stringResource(R.string.projectsscreen_height), h, Modifier.weight(1f), stacked = true, number = true) { h = it.filter(Char::isDigit).take(5); preset = null }
                }
                if (newW == null || newH == null) Text(stringResource(R.string.projectsscreen_size_error), color = K.Error, fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp).testTag("sizeError"))
                // the clips in the frame: a project setting, also for clips added later
                Text(stringResource(R.string.projectsscreen_clips_title), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp, top = 8.dp))
                androidx.compose.foundation.layout.FlowRow(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SpringChip(stringResource(R.string.projectsscreen_clips_fit), !fillSet, { fillSet = false }, Modifier.testTag("fmtFit"))
                    SpringChip(stringResource(R.string.projectsscreen_clips_fill), fillSet, { fillSet = true }, Modifier.testTag("fmtFill"))
                }
                Text(stringResource(R.string.projectsscreen_clips_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
                FpsPicker(f, auto = false, current = fps) { f = it }
                SampleRatePicker(sr) { sr = it }
                Text(
                    stringResource(R.string.projectsscreen_settings_note),
                    color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(8.dp),
                )
                extra()
            }
            // a message (an action refused, an error) shows in the dialog, not behind it
            MessageHost(inline = true)
        } },
        confirmButton = {
            FlatTextButton(onClick = {
                if (newW != null && newH != null) onApply(n.ifBlank { name }, newW, newH, f ?: fps, sr, fillSet)
            }, enabled = newW != null && newH != null, modifier = Modifier.testTag("applySettings")) { Text(stringResource(R.string.projectsscreen_save)) }
        },
        dismissButton = { FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.projectsscreen_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}


@Composable
fun ProxySection(context: android.content.Context) {
    val p = se.gendut.klipp.engine.Proxies
    var size by remember { mutableStateOf(0L) }
    androidx.compose.runtime.LaunchedEffect(p.revision) { size = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { p.size(context) } }
    SectionLabel(stringResource(R.string.projectsscreen_proxy_cache))
    Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        SpringChip(stringResource(if (p.enabled) R.string.projectsscreen_proxy_on else R.string.projectsscreen_proxy_off), p.enabled, { p.switch(!p.enabled) }, Modifier.testTag("proxyToggle"))
        SpringChip(stringResource(R.string.projectsscreen_proxy_clear, size / 1e9), false, { p.clear(context); size = 0 }, Modifier.testTag("proxyClear"))
    }
    val proxyDefault = stringResource(R.string.projectsscreen_proxy_default)
    DropField(stringResource(R.string.projectsscreen_proxy_resolution), p.SIZES.map { Opt(it, if (it == 2160) "4K (2160p)" else "${it}p", if (it == Proxies_SHORT) proxyDefault else null, key = "ps$it") },
        p.shortSide, "proxySize") { p.setFormat(context, short = it) }
    DropField(stringResource(R.string.projectsscreen_proxy_quality), p.QUALITY_LABELS.mapIndexed { i, l -> Opt(i, l, stringResource(R.string.projectsscreen_proxy_quality_hint, p.bitrate(p.shortSide, i, false) / 1e6, p.shortSide), key = "pq$i") },
        p.quality, "proxyQuality") { p.setFormat(context, quality = it) }
    val ten = remember { se.gendut.klipp.engine.VideoPipeline.tenBitProfile(androidx.media3.common.MimeTypes.VIDEO_H265) != null }
    DropField(stringResource(R.string.exportui_bit_depth), listOf(
        Opt(0, stringResource(R.string.exportui_auto), stringResource(R.string.projectsscreen_proxy_bits_auto_hint), key = "pb0"),
        Opt(8, stringResource(R.string.exportui_bits_8), stringResource(R.string.projectsscreen_proxy_bits_8_hint), key = "pb8"),
        Opt(10, stringResource(R.string.exportui_bits_10), if (ten) "HEVC Main10" else stringResource(R.string.exportui_bits_no_ten), enabled = ten, key = "pb10"),
    ), p.bitDepth, "proxyBits") { p.setFormat(context, bits = it) }
    Text(
        stringResource(R.string.projectsscreen_proxy_note) +
            (if (p.progress.isNotEmpty()) " " + pluralStringResource(R.plurals.projectsscreen_proxy_progress, p.progress.size, p.progress.size) else ""),
        color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(8.dp),
    )
}

private const val Proxies_SHORT = se.gendut.klipp.engine.Proxies.SHORT_SIDE
