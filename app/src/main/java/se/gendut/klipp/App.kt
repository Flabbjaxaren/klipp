package se.gendut.klipp

import se.gendut.klipp.engine.HlgRoute.Limit as HlgLimit

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.collectLatest
import se.gendut.klipp.engine.playable
import se.gendut.klipp.engine.seenVideo
import se.gendut.klipp.engine.visibleVideo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.hideFromAccessibility
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.roundToInt

var DEBUG_GESTURES = false
// (the text features have their homes in Edit: Add › Title, Add › Captions, and the transcript view)
internal val MODES = listOf(R.string.app_mode_edit, R.string.app_mode_color, R.string.app_mode_audio)
internal val MODE_ICONS = listOf(Ic.Edit, Ic.Color_, Ic.Audio)
/** The program monitor is never smaller than this in portrait. */
private val MIN_MONITOR_H = 120.dp
private val EDIT_DOCK_SPACE = 84.dp
internal val LocalMonitorDivider = androidx.compose.runtime.compositionLocalOf { false }

internal fun monitorKey(project: String?, aspect: Float): String {
    val shape = "%.3f".format(java.util.Locale.ROOT, aspect)
    return if (project == null) shape else "project:$project:$shape"
}

// A change of transport layout moves the divider by a whole toolbar. Choose once
// from the window and sequence geometry, never from the user's current drag position.
internal data class PreviewLimits(val max: androidx.compose.ui.unit.Dp, val beside: Boolean)

internal fun previewLimits(
    width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp,
    available: androidx.compose.ui.unit.Dp, transport: androidx.compose.ui.unit.Dp,
    aspect: Float, inspecting: Boolean, canUseSides: Boolean, hasPicture: Boolean,
): PreviewLimits {
    val inner = width - 16.dp
    val extra = transport + EDIT_ROW_H
    val maxByWidth = if (hasPicture) inner / aspect + 4.dp else height
    // Keep the header, tabs, scrubber and first controls accessible. Both transport
    // arrangements consume the same total space (the picture takes over both rows).
    val panelLimit = if (inspecting) available - extra - 28.dp - 258.dp else height
    val ceiling = minOf(height * 0.55f, maxByWidth, panelLimit).coerceAtLeast(MIN_MONITOR_H)
    val railLimit = (inner - SIDE_TRANSPORT_MIN * 2) / aspect + 4.dp - extra
    val beside = inspecting && canUseSides && aspect < 1f &&
        railLimit >= minOf(ceiling, defaultPreviewHeight(width, height, aspect))
    return PreviewLimits(if (beside) minOf(railLimit, ceiling) else ceiling, beside)
}

internal fun maxEditorSplit(usableWidth: androidx.compose.ui.unit.Dp, minimum: Float): Float =
    (1f - SHEET_OVER_TIMELINE_MIN / (usableWidth - 14.dp).coerceAtLeast(1.dp)).coerceIn(minimum, 0.75f)

// Keep room for controls below tall pictures. Manual resizing is bounded by the usable area.
internal fun defaultPreviewHeight(width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp, aspect: Float) =
    minOf(width / aspect, height * 0.30f).coerceAtLeast(MIN_MONITOR_H)


/**
 * Short messages (what happened, why something can't be done). A message shows once, in the topmost window that has a
 * [MessageHost] – the editor, or the sheet or dialog open over it – so it is seen where the user is, never behind a
 * sheet, and that window stays open with what has been typed in it. It doesn't show twice (the same text again while it
 * shows, or a second window) and never late (a window opened after it, or the editor once the sheet over it closes).
 */
class Toaster {
    var message by mutableStateOf<String?>(null)
    var key by mutableIntStateOf(0)
    /** The hosts and their layers (the editor 0, a sheet 1, a dialog 2); the topmost is the highest layer's latest. */
    internal val hosts = androidx.compose.runtime.mutableStateListOf<Pair<Any, Int>>()
    internal fun top(): Any? = hosts.withIndex().maxWithOrNull(compareBy({ it.value.second }, { it.index }))?.value?.first
    /** The host the current message shows in, and the last message that has had its turn (shown, or cut short). */
    internal var shownIn: Any? = null
    internal var done = 0
    fun show(m: String) {
        if (m == message && done != key) return
        message = m; shownIn = null; key++
    }
    companion object {
        /** How long a message shows: longer ones longer, to be read. */
        fun duration(m: String?) = (1600L + 40L * (m?.length ?: 0)).coerceAtMost(5000L)
    }
}

/** The messages for the windows over the editor (sheets, dialogs): see [MessageHost]. */
val LocalToaster = androidx.compose.runtime.staticCompositionLocalOf<Toaster?> { null }

/**
 * Where messages show in this window: over its top ([inline] false), or as a line in its content (dialogs). Only the
 * topmost window's host shows a message, and only one that came while it was open.
 */
@Composable
fun MessageHost(modifier: Modifier = Modifier, inline: Boolean = false, toaster: Toaster? = LocalToaster.current, layer: Int = if (inline) 2 else 1) {
    toaster ?: return
    val id = remember { Any() }
    val since = remember(toaster) { toaster.key }
    androidx.compose.runtime.DisposableEffect(toaster) {
        val entry = id to layer
        toaster.hosts.add(entry)
        onDispose { toaster.hosts.remove(entry); if (toaster.shownIn === id) toaster.done = toaster.key }
    }
    val top = toaster.top() === id
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toaster.key, top) {
        val k = toaster.key
        val mine = toaster.shownIn === id
        if (!top) { if (mine) toaster.done = k; text = null; return@LaunchedEffect }
        if (k <= since || toaster.done == k || (toaster.shownIn != null && !mine)) { text = null; return@LaunchedEffect }
        toaster.shownIn = id
        text = toaster.message
        delay(Toaster.duration(text))
        text = null
        toaster.done = k
    }
    val live = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }.testTag("message")
    if (inline) {
        text?.let { Text(it, color = K.Error, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = modifier.then(live).padding(vertical = 6.dp)) }
        return
    }
    var last by remember { mutableStateOf("") }
    text?.let { last = it }
    AnimatedVisibility(
        text != null,
        enter = slideInVertically(spring(0.5f, 500f)) { -it * 2 } + fadeIn(),
        exit = slideOutVertically { -it * 2 } + fadeOut(),
        modifier = modifier
    ) {
        Text(
            last,
            color = K.OnMark,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            modifier = live.padding(horizontal = 16.dp).clip(RoundedCornerShape(20.dp)).background(K.Mark).padding(horizontal = 18.dp, vertical = 10.dp)
        )
    }
}

/** The project visit and destination folder chosen before a picker can leave the app. */
private data class ImportTarget(val epoch: Long, val bin: Long?)

/** UI state the tests can read. */
class AppUi {
    val page = Animatable(0f)
}

/**
 * The pages' column in landscape: its own width and foot, open upwards (the loupe over a trimmed edge and the captions'
 * panel reach up over it – how far is the drawing's own clip, see Pages).
 */
private object PagesColumn : androidx.compose.ui.graphics.Shape {
    private const val OPEN_UP = 10_000f

    override fun createOutline(
        size: androidx.compose.ui.geometry.Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density,
    ): androidx.compose.ui.graphics.Outline =
        androidx.compose.ui.graphics.Outline.Rectangle(androidx.compose.ui.geometry.Rect(0f, -OPEN_UP, size.width, size.height))
}

/**
 * The screen stays on while an export is starting or running, then the view's earlier value is back. A window matter
 * only: no wake lock. After utalpt/klipp 38f0acec (thanks, utalpt).
 */
@Composable
internal fun KeepScreenOnWhileExporting(job: se.gendut.klipp.engine.ExportJobs.Status?) {
    val view = androidx.compose.ui.platform.LocalView.current
    val active = job?.active == true
    androidx.compose.runtime.DisposableEffect(view, active) {
        val before = view.keepScreenOn
        if (active) view.keepScreenOn = true
        onDispose { if (active) view.keepScreenOn = before }
    }
}

@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
fun KlippApp(
    state: EditorState = remember { EditorState() },
    ui: AppUi = remember { AppUi() },
    controller: se.gendut.klipp.engine.ProjectController? = null,
    toaster: Toaster = remember { Toaster() },
) {
    // the sheets and dialogs show messages in their own window (MessageHost), not behind themselves
    CompositionLocalProvider(LocalToaster provides toaster) { KlippAppContent(state, ui, controller, toaster) }
    // long-press help (one card for the whole app)
    HelpHost()
}

@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
private fun KlippAppContent(
    state: EditorState,
    ui: AppUi,
    controller: se.gendut.klipp.engine.ProjectController?,
    toaster: Toaster,
) {
    val grade = remember { ColorGrade() }
    val mix = remember { AudioMix() }
    val gs = remember { GradeState() }
    // the color page's dock: the selected tool's main control lies there, beside undo and redo
    val colorDock = remember { ColorDock() }
    /** The look values that last became an undo step (or were loaded). */
    val lookMark = remember { arrayOfNulls<LookValues>(1) }
    /** The master fader and the normalization that last became an undo step (or were loaded). */
    val masterMark = remember { arrayOfNulls<MasterValues>(1) }
    // color changes are undone in the same history as the timeline (undo used to skip past them and undo the
    // latest timeline change – e.g. that the clip was added, so it disappeared)
    androidx.compose.runtime.DisposableEffect(gs, state) {
        gs.history = { label, undo, redo -> state.recordSide(label, undo, redo) }
        // compound clips are graded together (the video clips in the group)
        gs.siblings = { id -> state.clips.firstOrNull { it.id == id }?.let { c -> state.groupMembers(c).filter { it.kind == ClipKind.VIDEO }.map { it.id } }.orEmpty() }
        gs.clipInfo = { id ->
            controller?.snapshot?.sequence?.video?.firstNotNullOfOrNull { t -> t.clips.firstOrNull { it.id == id } }
                ?.let { c -> ColorClip(c.id, c.name, c.start.toFloat(), c.end.toFloat(), controller.uriOf(c.item), c.sourceIn, 0, c.speed, c.hold, c.reverse, item = c.item, gen = controller.sourceGenOf(c.item)) }
        }
        onDispose { gs.history = null; gs.siblings = null; gs.clipInfo = null }
    }
    // color tools in the program view only when the color mode is the visible one (the adjacent page stays composed)
    LaunchedEffect(gs) {
        snapshotFlow { ui.page.value.roundToInt() == 1 }.collect { on ->
            gs.active = on
            if (!on) gs.pick = null
        }
    }
    val title = remember { TitleState() }
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val page = ui.page
    var tool by remember { mutableStateOf(Tool.SELECT) }
    // (the editor's edits read it: Position mode overwrites and leaves gap clips)
    LaunchedEffect(tool, state.magnetic) { state.positionMode = state.magnetic && tool == Tool.POSITION }
    // face analysis hit a GPU failure and runs again on the CPU (FaceCompute): said briefly, once each time
    val faceFallbacks = se.gendut.klipp.engine.FaceCompute.fallbacks
    LaunchedEffect(faceFallbacks) { if (faceFallbacks > 0) toaster.show(Str.t(R.string.face_gpu_fallback)) }
    var fingers by remember { mutableIntStateOf(0) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val playback = remember(controller) {
        controller?.let { c ->
            se.gendut.klipp.engine.ProgramPlayback(context).apply {
                mixToken = { c.snapshotProject?.let { "$it#${c.projectEpoch}" } }
            }
        }
    }
    val sourcePlayback = remember(controller) { controller?.let { se.gendut.klipp.engine.SourcePlayback(context) } }
    androidx.compose.runtime.DisposableEffect(controller) { onDispose { playback?.release(); sourcePlayback?.release() } }
    var mediaOpen by remember { mutableStateOf(false) }
    /** The edit page's add sheet that is open (sound, a voice-over, a title, captions), or null. */
    var addSheet by remember { mutableStateOf<AddAction?>(null) }
    // the clip whose "Follow person" sheet is open
    var followPersonFor by remember { mutableStateOf<Long?>(null) }
    var sourceMedia by remember(controller, controller?.snapshotEpoch) { mutableStateOf<se.gendut.klipp.engine.MediaInfo?>(null) }
    // a ProRes / CineForm item opens in the source once converted (before that it has no file to show); a message says so
    fun openableSource(m: se.gendut.klipp.engine.MediaInfo): Boolean {
        if (controller == null || controller.uriOf(m.id) != null) return true
        // an APV file this phone can't decode, without a copy: the question again
        controller.originalUriOf(m.id)?.let { u -> if (se.gendut.klipp.engine.ProRes.apvUndecided(listOf(u)).isNotEmpty()) { se.gendut.klipp.engine.ProRes.askApv(listOf(u)) { m.name }; return false } }
        // (one that failed was said to be on its way still)
        val st = controller.proResStatus(m.id)
        toaster.show(if (st is se.gendut.klipp.engine.ProRes.Status.Failed) Str.t(R.string.prores_failed, m.name, st.message) else Str.t(R.string.app_source_still_converting, m.name))
        return false
    }
    /** The export job (it belongs to the export service, not to this screen: a new screen finds it running). */
    val exportJob = se.gendut.klipp.engine.ExportJobs.status
    KeepScreenOnWhileExporting(exportJob)
    var confirmNew by remember { mutableStateOf(false) }
    var showProjects by remember { mutableStateOf(false) }
    var showSettings by remember(controller, controller?.snapshotEpoch) { mutableStateOf(false) }
    var showAppSettings by remember { mutableStateOf(false) }
    /** The picture in full screen (double tap on it); tap there = play/pause, double tap or back = out again. */
    var fullscreen by remember { mutableStateOf(false) }
    // a keyboard's space bar (see HardwareKeys)
    androidx.compose.runtime.SideEffect {
        HardwareKeys.playPause = if (showProjects || showSettings || showAppSettings || mediaOpen || sourceMedia != null) null else ({
            if (!state.playing && state.playhead >= state.projectEnd - 0.05f) state.playhead = 0f
            state.playing = !state.playing
        })
    }
    // (the picture shown now stands in for the new surface until it has drawn)
    val monitorCover = remember { SurfaceCover() }
    var fullJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun showFull(on: Boolean) {
        if (fullJob?.isActive == true) return
        val epoch = controller?.snapshotEpoch
        fullJob = scope.launch {
            try {
                val sequence = controller?.snapshot?.playable()?.sequence
                val at = state.monitorTime()
                val canCopy = if (aloneInPicture(sequence, at)) playback?.canCopyFrame else playback?.canCopyMonitor
                val current = monitorCover.handOver(sequence, at, epoch, canCopy = canCopy == true) {
                    controller?.snapshotEpoch == epoch && controller?.projectEpoch == epoch
                }
                if (on && current) fullscreen = true
            } finally {
                if (!on) fullscreen = false
            }
        }
    }
    // messages from the timeline (locked track …)
    androidx.compose.runtime.DisposableEffect(state, toaster) { state.onNotice = { toaster.show(it) }; onDispose { state.onNotice = null } }
    // the "playhead locked in the center by default" setting
    LaunchedEffect(state) {
        if (AppPrefs.centerDefault(context)) state.centerPlayhead = true
        // snapping is on from the start; the setting can only turn it off
        if (!AppPrefs.magnetDefault(context)) state.magnet = false
        // the experimental features (simple mode and the magnetic timeline; off unless turned on)
        state.experimental = AppPrefs.experimental(context)
        // the magnetic timeline (off unless turned on)
        state.magnetic = AppPrefs.magneticTimeline(context)
        // simple or advanced (app-wide; simple always edits on the magnetic timeline – the setting above stays the advanced mode's)
        state.simple = AppPrefs.simpleMode(context)
    }
    androidx.compose.runtime.DisposableEffect(state) {
        state.onModeChange = { AppPrefs.setSimpleMode(context, it) }
        onDispose { state.onModeChange = null }
    }
    /** A fresh install's first start: simple or advanced (asked once, see AppPrefs.initMode). */
    var askMode by remember { mutableStateOf(AppPrefs.askMode(context)) }
    // release the source decoder only when the source is actually closed (not when the phone rotates)
    LaunchedEffect(sourceMedia) { if (sourceMedia == null) sourcePlayback?.close() }
    // (with "add imported clips to the timeline" the clips are on the timeline already – the media panel stays shut)
    // picked RAW video (.mcraw, .rraw, .CRAW, a folder of DNGs) is developed into a log clip first, at the RAW tab's
    // settings (importMcraw: a placeholder at once, its develop in its place when ready); the progress shows in a strip
    // that takes no touches
    var mcrawProgress by remember(controller, controller?.snapshotEpoch) { mutableStateOf<String?>(null) }
    /** The latest import, and the media items it has brought in so far: selected in the media panel. */
    var importRun by remember(controller, controller?.snapshotEpoch) { mutableIntStateOf(0) }
    var freshMedia by remember(controller, controller?.snapshotEpoch) { mutableStateOf<List<Long>>(emptyList()) }
    /** One file is on its way in, and then the media item it became: opened in the source monitor. */
    var importingOne by remember(controller, controller?.snapshotEpoch) { mutableStateOf(false) }
    var openFresh by remember(controller, controller?.snapshotEpoch) { mutableStateOf<se.gendut.klipp.engine.MediaInfo?>(null) }
    /** A file still being converted (ProRes): opened once it can be, if that is soon and the media panel still waits. */
    var openWhenReady by remember(controller, controller?.snapshotEpoch) { mutableStateOf<Long?>(null) }
    /** The files picked in import [run], for the project load [epoch] they were picked in. */
    fun importPicked(uris: List<android.net.Uri>, run: Int, epoch: Long, bin: Long?, raw: se.gendut.klipp.engine.CrawSettings = se.gendut.klipp.engine.CrawSettings()) {
        val c = controller ?: return
        if (uris.isEmpty()) return
        val straightOn = AppPrefs.addOnImport(context)
        // one file opens by itself, with its in and out points; several are shown in the media panel (in the folder they
        // were picked from), selected and ready to be added (with "add imported clips to the timeline" they are there already, and nothing opens)
        val one = !straightOn && uris.size == 1
        // (what is shown belongs to the latest import: an earlier one that took longer to look through goes in quietly)
        if (run == importRun && epoch == c.projectEpoch) {
            freshMedia = emptyList()
            openWhenReady = null
            importingOne = one
            if (one) mediaOpen = false else if (!straightOn) mediaOpen = true
        }
        fun arrived(ids: List<Long>) {
            if (run != importRun) return
            importingOne = false
            if (straightOn || ids.isEmpty() || c.projectEpoch != epoch) return
            if (!one) { if (mediaOpen) freshMedia = freshMedia + ids.filter { it !in freshMedia }; return }
            // (onto the editor as it was left: not over something opened while the file was read)
            if (state.playing || state.scrubbing || state.inspecting || fullscreen || addSheet != null || mediaOpen || showSettings || showProjects) return
            openFresh = c.snapshot.media.firstOrNull { it.id == ids.first() }
        }
        scope.launch {
            var handed = false
            try { importMcraw(context, uris, onEach = { handed = true; c.import(it, raw, epoch, bin) { ids -> arrived(ids) } }) { mcrawProgress = it } }
            finally { mcrawProgress = null; if (!handed && run == importRun) importingOne = false }
        }
    }
    /**
     * Picked files (the system picker or Klipp's own) go in; with RAW video among them – any format – its develop is
     * asked first (log, EI, quality, quick import: RawImportDialog), the same for all (an RGB-cell .CRAW, developed on the
     * CPU, gets the same EI and quality and the nearest log it can make).
     */
    val importEpoch = controller?.snapshotEpoch
    var pendingRawImport by remember(controller, importEpoch) { mutableStateOf<Pair<List<android.net.Uri>, ImportTarget>?>(null) }
    var pickTarget by remember(controller, importEpoch) { mutableStateOf<ImportTarget?>(null) }
    // Activity results use the latest callback. Take the original destination once, never the current project.
    var filesTarget by remember(controller) { mutableStateOf<ImportTarget?>(null) }
    fun stillOpen(target: ImportTarget?): Boolean {
        if (target != null && controller != null && target.epoch == controller.projectEpoch &&
            target.epoch == controller.snapshotEpoch && controller.switching == 0) return true
        toaster.show(Str.t(R.string.projectcontroller_import_elsewhere))
        return false
    }
    fun pick(uris: List<android.net.Uri>, target: ImportTarget?) {
        if (uris.isEmpty() || !stillOpen(target) || target == null) return
        val run = ++importRun
        // (what an earlier import still showed or waited to open is no longer asked for)
        importingOne = false
        openWhenReady = null
        scope.launch {
            val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { uris.count { se.gendut.klipp.engine.RawKind.of(context, it) != null } }
            if (!stillOpen(target)) return@launch
            if (raw > 0) {
                if (run == importRun) pendingRawImport = uris to target
            } else importPicked(uris, run, target.epoch, target.bin)
        }
    }
    val picker = rememberVideoPicker { uris ->
        val target = filesTarget
        filesTarget = null
        pick(uris, target)
    }
    pendingRawImport?.let { (files, target) ->
        RawImportDialog(files.size, onClose = { pendingRawImport = null }) {
            if (stillOpen(target)) importPicked(files, ++importRun, target.epoch, target.bin, McrawFolder.crawSettings(context))
        }
    }
    // Klipp's own picker also closes when its project is replaced.
    var videoPicker by remember(controller, importEpoch) { mutableStateOf(false) }
    fun openImport(bin: Long? = null) {
        if (importEpoch == null) return
        pickTarget = ImportTarget(importEpoch, bin)
        videoPicker = true
    }
    // an imported LUT goes into the timeline look, or into a node if the import was started from there
    var lutTarget by remember { mutableStateOf<((String) -> Unit)?>(null) }
    // several .cube files and .zip packs at once (a zip's folders become groups)
    val lutPicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = lutTarget
        lutTarget = null
        if (uris.isNotEmpty()) scope.launch {
            runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.LutStore.importAll(context, uris) } }
                .onSuccess { r ->
                    val first = r.names.firstOrNull()
                    if (first == null) { toaster.show(Str.t(R.string.app_lut_read_failed, "")); return@onSuccess }
                    if (target != null) target(first) else grade.lutName = first
                    haptics.confirm()
                    toaster.show(if (r.names.size == 1 && r.failed == 0) Str.t(R.string.app_lut_imported, first)
                        else Str.t(R.string.app_luts_imported, r.names.size, r.failed))
                }
                .onFailure { toaster.show(Str.t(R.string.app_lut_read_failed, it.message ?: "")) }
        }
    }
    fun pickLut(target: ((String) -> Unit)?) {
        lutTarget = target
        if (!lutPicker.openPicker(arrayOf("*/*"), toaster)) lutTarget = null
    }
    // The launcher survives project changes and delivers to the latest callback.
    // Keep its original owner until the result (including cancel) has been consumed.
    var captionRequest by remember {
        mutableStateOf<Pair<se.gendut.klipp.engine.ProjectController, ImportTarget>?>(null)
    }
    val captionPicker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        val request = captionRequest
        captionRequest = null
        val target = request?.takeIf { it.first === controller }?.second
        if (uri != null && stillOpen(target)) controller?.importCaptionsFrom(uri)
    }
    androidx.compose.runtime.DisposableEffect(controller, importEpoch, toaster) {
        val pickFile: () -> Unit = pickFile@{
            if (controller == null || importEpoch == null || captionRequest != null) return@pickFile
            val target = ImportTarget(importEpoch, null)
            if (!stillOpen(target)) return@pickFile
            captionRequest = controller to target
            val types = arrayOf("application/x-subrip", "text/vtt", "text/*", "application/octet-stream", "*/*")
            if (!captionPicker.openPicker(types, toaster)) captionRequest = null
        }
        controller?.captionPicker = pickFile
        onDispose { if (controller?.captionPicker === pickFile) controller.captionPicker = null }
    }
    // (the agent bridge's render diagnostics read the grades as the pre-render does)
    LaunchedEffect(gs) { McpBridge.gradesOf = { HashMap(gs.grades) }; McpBridge.gradeState = gs }
    // (the test build's bridge sets the timeline look's LUT as the Look panel does)
    if (BuildConfig.TEST_HOOKS) LaunchedEffect(grade) { McpBridge.timelineLook = grade }
    if (BuildConfig.TEST_HOOKS) LaunchedEffect(playback) { McpBridge.playbackRef = playback }
    // (a file, or the automatic captions, which can take minutes: Write opened meanwhile keeps the track it is on)
    LaunchedEffect(controller) { controller?.onCaptionsImported = { id -> if (!state.captionWriteShown) state.captionTrack = id; state.captionImports++ } }
    // (a caption track saved as .srt: the place the user picks goes to the controller, which keeps the file waiting on
    // disk – also when the app was made again while the picker was open, B10)
    val srtSaver = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        controller?.srtPicked(uri)
    }
    // (no picker to open: as one closed without a place – the controller waits for its answer before it saves again)
    LaunchedEffect(controller) { controller?.captionSaver = { name -> if (!srtSaver.openPicker(name, toaster)) controller?.srtPicked(null) } }
    // nothing selected: properties close; a clip is selected: the caption is deselected (one selection at a time)
    LaunchedEffect(state.selected) { if (state.selected == null) state.inspecting = false else state.selectedCaption = null }
    // no caption selected: its editor closes – unless Write is on a gap or a new line (see CaptionWriteUi.kt)
    CaptionWriteKeeper(state, controller?.snapshotProject)
    var exportAsk by remember { mutableStateOf(false) }
    val notifyPermission = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {}
    // an export that ended while no screen watched (cut off with the process, ended with the app left or closed): a
    // dialog that stays until read (a toast would be gone, or pushed aside by "Project restored") – saved only if its
    // file is whole in Movies
    fun sendFile(uri: android.net.Uri, mime: String, share: Boolean) {
        val intent = if (share) android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType(mime).putExtra(android.content.Intent.EXTRA_STREAM, uri)
        else android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, mime)
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching {
            context.startActivity(android.content.Intent.createChooser(intent, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toaster.show(Str.t(R.string.sound_open_failed)) }
    }
    se.gendut.klipp.engine.ExportGuard.notice?.let { n ->
        val tag = when { n.saved -> "exportSavedLate"; n.failure != null -> "exportFailedLate"; else -> "exportInterrupted" }
        val close = { se.gendut.klipp.engine.ExportGuard.dismiss(context) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = close,
            title = { Text(stringResource(when { n.saved -> R.string.app_export_saved_late_title; n.failure != null -> R.string.app_export_failed_title; else -> R.string.app_export_interrupted_title })) },
            text = { androidx.compose.foundation.layout.Column { Text(if (n.failure != null) stringResource(R.string.app_export_failed, se.gendut.klipp.engine.Reasons.short(n.failure)) else if (n.saved) stringResource(R.string.app_export_saved_late, n.name, n.place ?: se.gendut.klipp.engine.ExportPlace.label(context)) + (n.detail?.let { "\n$it" } ?: "") else stringResource(R.string.app_export_interrupted, n.name))
                if (n.saved && n.fileUri != null && n.fileMime != null) {
                    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(top = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(stringResource(R.string.sound_share), { sendFile(n.fileUri, n.fileMime, true) }, Modifier.testTag("exp:shareFile"), icon = Ic.Share, on = true)
                        PillButton(stringResource(R.string.projectsscreen_open), { sendFile(n.fileUri, n.fileMime, false) }, Modifier.testTag("exp:openFile"), icon = Ic.Play)
                    }
                }
                MessageHost(inline = true)
            } },
            confirmButton = {
                FlatTextButton(onClick = close, modifier = Modifier.testTag(tag + "Ok")) {
                    Text(stringResource(R.string.app_ok))
                }
            },
            containerColor = K.SurfaceHigh,
            modifier = Modifier.testTag(tag),
        )
    }
    fun export() {
        val c = controller ?: run { toaster.show(Str.t(R.string.app_export_needs_clips)); return }
        // the export's notification (progress while the app is left): asked for once, the export runs without it too
        if (android.os.Build.VERSION.SDK_INT >= 33 && !AppPrefs.notifyAsked(context) &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            AppPrefs.setNotifyAsked(context)
            notifyPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!se.gendut.klipp.engine.CompositionBuilder.exportHasContent(c.snapshot) && c.snapshot.sequence?.audio?.any { it.clips.isNotEmpty() } != true) { toaster.show(Str.t(R.string.app_timeline_empty)); return }
        state.playing = false
        exportAsk = true
    }
    /** The last export asked for (its settings and name): "Try again" when the foreground was refused. */
    var lastExportAsk by remember { mutableStateOf<Pair<se.gendut.klipp.engine.ExportSettings, String>?>(null) }
    /** Simple mode's Save and share: the next export that is saved opens the share sheet. */
    var shareNext by remember { mutableStateOf(false) }
    fun runExport(settings: se.gendut.klipp.engine.ExportSettings, name: String) {
        val c = controller ?: return
        // (also asked here: "Try again" after a refused start comes straight here, with the timeline as it is now)
        if (!settings.soundOnly && !se.gendut.klipp.engine.CompositionBuilder.exportHasContent(c.snapshot)) { toaster.show(Str.t(R.string.app_timeline_empty)); return }
        if (!settings.soundOnly) {
            val drafts = c.snapshot.media.count { m -> c.uriOf(m.id).let { se.gendut.klipp.engine.McrawStore.isDraft(context, it) || se.gendut.klipp.engine.Placeholder.isPlaceholder(it) } }
            if (drafts > 0) { toaster.show(Str.p(R.plurals.mcraw_export_wait, drafts, drafts)); return }
        }
        // (Sound only is remembered when it was a choice: a project that has no picture yet can export nothing else)
        val picture = se.gendut.klipp.engine.CompositionBuilder.exportHasContent(c.snapshot)
        se.gendut.klipp.engine.ExportSettings.save(context, c.currentId, if (picture) settings else settings.copy(soundOnly = false))
        lastExportAsk = settings to name
        // color-graded clips always become SDR (grading is done in SDR) – except HLG made from the grades' OpenDRT
        val inUse = gradesInUse(c.snapshot, gs.grades)
        val graded = inUse.any { !it.isNeutral } || !lookOf(grade).isNeutral
        val st = (if (graded) settings.copy(hdr = false) else settings).let { if (it.hlg && !hlgReadyOf(inUse, lookOf(grade))) it.copy(hlg = false) else it }
        // a ProRes clip that couldn't be converted can't be exported (nothing decodes it): said, nothing started
        val snap = if (st.soundOnly) se.gendut.klipp.engine.soundExportSnapshot(c.snapshot, mixMaster(mix)) else c.snapshot
        // APV the phone can't decode, without a playable copy: nothing started (it failed late, at 88 %) – asked again
        val sound = st.audio || st.soundOnly
        c.apvUndecided(snap, sound, mixMaster(mix)).takeIf { it.isNotEmpty() }?.let { m ->
            se.gendut.klipp.engine.ProRes.askApv(m.keys) { m[it].orEmpty() }
            toaster.show(Str.t(R.string.app_export_apv_needs_copy, m.values.joinToString(", ")))
            return
        }
        c.proResFailure(snap, sound, mixMaster(mix))?.let { (n, why) -> toaster.show(Str.t(R.string.app_export_prores_failed, n, why)); return }
        // a file the film needs is missing: said, nothing made (it came out with black where the clip was, "saved")
        c.missingInUse(snap, audio = sound, master = mixMaster(mix)).takeIf { it.isNotEmpty() }?.let { toaster.show(Str.t(R.string.app_export_missing_media, it.joinToString(", "))); return }
        // a developed single picture without a length: its clip would be missing from the film, "saved"
        if (!st.soundOnly) c.lengthlessInUse(snap).takeIf { it.isNotEmpty() }?.let { toaster.show(Str.t(R.string.app_export_lengthless, it.joinToString(", "))); return }
        // everything the export reads, taken now: the job outlives this screen (and its controller)
        val uris = c.frozenUris()
        // ProRes clips still being converted: the export waits for them first
        val proRes = c.proResWaiting(snap, sound, mixMaster(mix))
        val look = lookOf(grade)
        val master = mixMaster(mix)
        val boost = mix.normBoostDb
        val grades = HashMap(gs.grades)
        // the matte, the transitions' blur and what titles follow, as they are now: the export is built later and reads
        // them for every frame, perhaps with another project open (see CompositionBuilder.buildFull)
        val side = se.gendut.klipp.engine.ProjectSide.frozen()
        state.playing = false
        // run by the export service once it is in the foreground (refused: the dialog below, nothing made)
        se.gendut.klipp.engine.ExportJobs.start(context, name, st.soundFormat.mime.takeIf { st.soundOnly }) { ctx, onProgress ->
            if (proRes.isNotEmpty()) try { se.gendut.klipp.engine.ProRes.await(ctx, proRes) }
                catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e } catch (e: Exception) { return@start Result.failure(e) }
            se.gendut.klipp.engine.Exporter.export(ctx, snap, uris, name, look, master, grades, st, side, boost, onProgress)
        }
    }
    // while an export runs the preview lets go of its decoders (a screen that comes back during one too); after it,
    // the picture back at the playhead
    val exportRunning = exportJob?.active == true
    var previewHeld by remember { mutableStateOf(false) }
    LaunchedEffect(exportRunning) {
        if (exportRunning) {
            state.playing = false
            playback?.let { p -> runCatching { p.player.stop() } }
            previewHeld = true
        } else if (previewHeld) {
            previewHeld = false
            playback?.let { p -> runCatching { p.reload(state.playhead.toDouble()) } }
        }
    }
    // the export's end, said on this screen (it was watching; otherwise ExportGuard.notice above)
    LaunchedEffect(exportJob) {
        val j = exportJob ?: return@LaunchedEffect
        when (j.phase) {
            se.gendut.klipp.engine.ExportJobs.Phase.SAVED -> {
                haptics.confirm()
                // a sound file and, outside simple mode (which has a button of its own for it), a film: with Open and Share
                if (!shareNext && (j.soundMime != null || (!state.simple && j.uri != null))) {
                    se.gendut.klipp.engine.ExportGuard.keep(context, se.gendut.klipp.engine.ExportGuard.Notice(
                        j.name, true, place = j.place, detail = j.message, fileUri = j.uri, fileMime = j.soundMime ?: se.gendut.klipp.engine.ExportGuard.FILM_MIME))
                } else toaster.show(Str.t(R.string.app_export_saved, j.place ?: se.gendut.klipp.engine.ExportPlace.labelOf(context, j.uri)) + (j.message?.let { " · $it" } ?: ""))
                // simple mode's Save and share: the phone's share sheet for the file
                if (shareNext && j.soundMime != null && j.uri != null) sendFile(j.uri, j.soundMime, true)
                else if (shareNext) j.uri?.let { u -> runCatching {
                    context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
                        .setType("video/*").putExtra(android.content.Intent.EXTRA_STREAM, u).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                } }
                shareNext = false
            }
            se.gendut.klipp.engine.ExportJobs.Phase.FAILED -> toaster.show(Str.t(R.string.app_export_failed, se.gendut.klipp.engine.Reasons.short(j.message ?: "")))
            se.gendut.klipp.engine.ExportJobs.Phase.CANCELLED -> toaster.show(Str.t(if (j.reason == se.gendut.klipp.engine.ExportJobs.Reason.TIMEOUT) R.string.app_export_time_limit else R.string.app_export_cancelled))
            else -> return@LaunchedEffect
        }
        se.gendut.klipp.engine.ExportJobs.ack(j.id)
    }
    // the foreground refused: not started, nothing made – said, with Try again
    if (exportJob?.phase == se.gendut.klipp.engine.ExportJobs.Phase.DENIED) {
        val close = { se.gendut.klipp.engine.ExportJobs.ack(exportJob.id) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.app_export_denied_title)) },
            text = { androidx.compose.foundation.layout.Column { Text(stringResource(R.string.app_export_denied))
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            } },
            confirmButton = {
                FlatTextButton(onClick = { close(); lastExportAsk?.let { (st, n) -> runExport(st, n) } }, modifier = Modifier.testTag("exportDeniedRetry")) {
                    Text(stringResource(R.string.app_try_again))
                }
            },
            dismissButton = {
                FlatTextButton(onClick = close, modifier = Modifier.testTag("exportDeniedClose")) { Text(stringResource(R.string.app_cancel)) }
            },
            containerColor = K.SurfaceHigh,
            modifier = Modifier.testTag("exportDenied"),
        )
    }
    // Back while an export runs: the app goes to the background instead of being closed (the export would go on
    // either way – it isn't this screen's – but the user comes back to the same screen)
    androidx.activity.compose.BackHandler(enabled = exportRunning) {
        (context as? android.app.Activity)?.moveTaskToBack(true)
    }
    if (exportAsk && controller != null) {
        val q = controller.snapshot.sequence
        val inUse = gradesInUse(controller.snapshot, gs.grades)
        val graded = inUse.any { !it.isNeutral } || !lookOf(grade).isNeutral
        // the clips' HDR facts, worked out off the main thread by the export's own probes (every file read, as the export
        // reads it) – once for this project state, these grades and the floating-point setting, and again when an HDR
        // answer arrives; one worked out for an older state is never used (its key differs), and until this state's is
        // there Export can't be pressed (review of 519: the dialog kept what it computed before the probes were done)
        val snap = controller.snapshot
        val gradesNow = gs.grades.toMap()
        val hdrKey = listOf(controller.revision, se.gendut.klipp.engine.Perf.hdrAnswers, gradesNow, androidx.media3.effect.KlippPrecision.highPrecision)
        val factsNow by androidx.compose.runtime.produceState<ExportHdrFacts?>(null, hdrKey) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { exportHdrFacts(context, snap, gradesNow, hdrKey) { controller.uriOf(it) } }.getOrNull()
            }
        }
        val facts = factsNow?.takeIf { it.key == hdrKey }
        val anyHdr = facts?.anyHdr == true
        val stills = facts?.stills == true
        val sdrVideo = facts?.sdrVideo.orEmpty()
        // keeping HDR keeps the first HDR clip's transfer: PQ can't be Dolby Vision 8.4 (HLG underneath)
        // (what HLG makes of the clips: HDR clips without a film go in as HDR, graded or not – see hlgInputs)
        val hlgIn = facts?.hlgIn ?: HlgInputs(inUse, false)
        val hdrPq = facts?.hdrPq == true
        // 10-bit sources (Auto bit depth follows them) – read from the files, off the main thread
        val anyTen by androidx.compose.runtime.produceState<Boolean?>(null, controller.revision) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { se.gendut.klipp.engine.CompositionBuilder.anyTenBit(context, controller.snapshot) { controller.uriOf(it) } }.getOrNull()
            }
        }
        // (the dialog is outside the editor's own simple-mode scope: given it here, or it showed advanced mode's form)
        CompositionLocalProvider(LocalSimple provides state.simple) {
        ExportDialog(
            initial = remember { se.gendut.klipp.engine.ExportSettings.load(context, controller.currentId) },
            hasVideo = se.gendut.klipp.engine.CompositionBuilder.exportHasContent(controller.snapshot),
            projectRate = q?.sampleRate?.takeIf { it > 0 } ?: 48000,
            hasSound = se.gendut.klipp.engine.CompositionBuilder.hasSound(controller.snapshot, mixMaster(mix)),
            defaultName = remember { "Klipp_" + java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.ROOT).format(java.util.Date()) },
            seqW = q?.width ?: 1920, seqH = q?.height ?: 1080, projectFps = controller.snapshot.fps, seconds = q?.duration ?: 0.0,
            hdrPossible = anyHdr && se.gendut.klipp.engine.EncoderCaps.hdrSupported,
            // grading is done in SDR (8 bits, gamma) – in an HDR signal it would look wrong; a freeze frame or picture is an
            // SDR image (an HDR clip's freeze frame tone-mapped) and is never passed off as HDR (A15-F23)
            hdrBlocked = when {
                graded -> stringResource(R.string.app_hdr_blocked)
                stills -> stringResource(R.string.app_hdr_blocked_stills)
                // SDR video can't go into an HDR export (Media3 refuses it): named, so it can be found
                sdrVideo.isNotEmpty() -> stringResource(R.string.app_hdr_blocked_sdr_video, se.gendut.klipp.engine.ExportPlan.clipList(sdrVideo))
                else -> null
            },
            hdrStills = !graded && stills,
            hdrSdrVideo = if (graded || stills) emptyList() else sdrVideo,
            canMatchShots = sdrVideo.isNotEmpty(),
            hdrPq = hdrPq,
            hlgAffected = hlgIn.affected,
            wideInputs = facts?.wideInputs,
            filmInputs = facts?.filmInputs, bothInputs = facts?.bothInputs,
            hdrChecking = facts == null,
            hdrUnknown = facts?.unknown.orEmpty(),
            anyTenBit = anyTen,
            hlgReady = hlgReadyOf(inUse, lookOf(grade)),
            hlgWhyNot = hlgWhyNot(inUse, lookOf(grade)),
            hlgSdrNote = hlgIn.note(),
            // (a Mono project exports one channel – said in the options, see CompositionBuilder)
            projectMono = q?.mono == true,
            onDismiss = { exportAsk = false },
            onShare = { st, name -> exportAsk = false; shareNext = true; runExport(st, name) },
        ) { st, name -> exportAsk = false; shareNext = false; runExport(st, name) }
        }
    }
    // on the color page playback goes round in the clip being graded, never on through the timeline; so too while a
    // video clip's own panel (its picture) is open
    if (controller != null && playback != null) PlaybackSync(controller, playback, state, grades = gs,
        loopRange = {
            val clip = when {
                gs.active -> currentColorClip(colorClipsOf(controller), state)
                state.inspecting -> colorClipsOf(controller).firstOrNull { it.id == state.selected }
                else -> null
            }
            clip?.let { it.start.toDouble()..it.end.toDouble() }
        },
        loopKey = { Triple(gs.active, state.inspecting, state.selected) }) { toaster.show(it) }
    // voice-over: countdown, recording while the timeline plays muted, then the file is placed on the track
    val voice = remember { VoiceOverUi() }
    val recorder = remember(context) { VoiceOverRecorder(context) }
    androidx.compose.runtime.DisposableEffect(recorder) { onDispose { recorder.stopQuietly() } }
    var voiceStart by remember { mutableStateOf(0.0) }
    // the countdown and start, cancellable (Stop during the countdown, the sheet closed, the project left – R05)
    val voiceJob = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    // A permission request belongs to a single visit to this sheet, project and track.
    var micTrack by remember(controller, addSheet, importEpoch) { mutableStateOf<Int?>(null) }
    fun canRecord(track: Int): Boolean =
        addSheet == AddAction.VOICE && controller != null && playback != null && voice.phase == 0 &&
            controller.switching == 0 && controller.projectEpoch == importEpoch && controller.snapshotEpoch == importEpoch &&
            voice.track == track && controller.snapshot.sequence?.audio?.getOrNull(track)?.locked == false
    fun startVoice() {
        if (!canRecord(voice.track) || playback == null) return
        voice.phase = 3 // immediately, so a double tap doesn't start two recordings
        voiceJob[0] = scope.launch {
            state.playing = false
            voiceStart = state.playhead.toDouble()
            voice.startTime = state.playhead
            for (n in 3 downTo 1) { voice.phase = n; haptics.tick(); kotlinx.coroutines.delay(700) }
            val ok = runCatching { recorder.start() }
            if (ok.isFailure) { voice.phase = 0; toaster.show(Str.t(R.string.app_mic_failed, ok.exceptionOrNull()?.message ?: "")); return@launch }
            voice.phase = -1
            voice.startedAt = System.currentTimeMillis()
            playback.recordingMute = true
            voice.recordingFrom = android.os.SystemClock.elapsedRealtime()
            voice.lead = null
            state.playing = true
            // the microphone is on before the film moves (its start takes a moment, longer the heavier the film): how much,
            // told once the playhead is well under way
            androidx.compose.runtime.snapshotFlow { voice.phase != -1 || state.playhead - voice.startTime > 0.25f }.first { it }
            if (voice.phase == -1) voice.lead = voice.leadAt(state.playhead)
        }
    }
    /**
     * Stops the voice-over: during the countdown it is called off (nothing recorded); while recording the take is placed –
     * [leaving]: the project is being left, and the take goes into it before the switch (not into the next one).
     */
    fun stopVoice(leaving: Boolean = false) {
        if (voice.phase in 1..3) { voiceJob[0]?.cancel(); voiceJob[0] = null; voice.phase = 0; return }
        if (voice.phase != -1) return
        // (a take stopped before that: told now)
        val lead = voice.lead ?: voice.leadAt(state.playhead)
        state.playing = false
        playback?.recordingMute = false
        voice.phase = 0
        val f = recorder.stop()
        if (f == null) { toaster.show(Str.t(R.string.app_nothing_recorded)); return }
        val name = Str.t(R.string.app_voiceover_name, java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date()))
        if (leaving) controller?.placeRecordingBeforeLeaving(f, voiceStart, voice.track, name, lead)
        else controller?.placeRecording(f, voiceStart, voice.track, name, lead)
    }
    // Dispose the launcher with the sheet. A missing reply cannot block the next visit,
    // and a late reply cannot be mistaken for the answer to a new question.
    val micPermission = if (addSheet == AddAction.VOICE) androidx.compose.runtime.key(controller, importEpoch) {
        androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            val track = micTrack
            micTrack = null
            if (track != null && canRecord(track)) {
                if (granted) startVoice() else toaster.show(Str.t(R.string.app_mic_permission))
            }
        }
    } else null
    // after composition (not as a side effect within it)
    androidx.compose.runtime.SideEffect {
        voice.onStart = {
            if (micPermission != null && micTrack == null && canRecord(voice.track)) {
                if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) startVoice()
                else {
                    micTrack = voice.track
                    micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        voice.onStop = { stopVoice() }
        voice.locked = { i -> controller?.snapshot?.sequence?.audio?.getOrNull(i)?.locked == true }
        voice.findLeft = { controller?.leftTakes().orEmpty() }
        voice.placeLeft = { f ->
            controller?.placeRecording(f, state.playhead.toDouble(), voice.track,
                Str.t(R.string.app_voiceover_name, java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(f.lastModified()))))
        }
        voice.dropLeft = { f -> f.delete() }
        voice.notice = { i ->
            val t = controller?.snapshot?.sequence?.audio?.getOrNull(i)
            when {
                t == null -> null
                t.locked -> Str.t(R.string.app_voice_track_locked, i + 1)
                // (the magnetic timeline puts a take below the storyline where it is free: nothing is put over)
                !state.magnetic && t.clips.any { it.end > state.playhead + 0.01 } -> Str.t(R.string.app_voice_over_sound, i + 1)
                else -> null
            }
        }
    }
    // recording stops if playback stops (end of the timeline, pause)
    LaunchedEffect(state.playing) { if (!state.playing && voice.phase == -1) stopVoice() }
    // the timeline's sound and other apps': theirs gives way while the film plays, a call or an alarm stops the film
    val focus = remember(context) { se.gendut.klipp.engine.PlaybackFocus(context) { state.playing = false } }
    LaunchedEffect(state.playing) { if (state.playing) focus.take() else focus.leave() }
    androidx.compose.runtime.DisposableEffect(focus) { onDispose { focus.leave() } }
    // the app goes to the background (home, the screen locked, a call): a countdown is called off and a recording stops
    // with its take placed – it went on with the app unseen, its microphone cut off by the system (R05)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e != androidx.lifecycle.Lifecycle.Event.ON_STOP) return@LifecycleEventObserver
            if (voice.phase != 0) stopVoice()
            // the film and the source monitor stop too: they played on, heard with nothing on screen – and unwatched, since
            // the loop that stops at the end runs with the screen's frames
            // (now, not when the screen next follows [state]: with nothing shown it doesn't, and a start still waiting for
            // its first frame would come after all)
            state.playing = false
            playback?.pause(playheadSec(state.playhead))
            focus.leave()
            sourcePlayback?.player?.pause()
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val audioTools = remember(controller) {
        controller?.let { c ->
            // (F68: a track's dragged effect values being saved – named as the live controls name them)
            fun trackSaving(i: Int, slot: Int, m: Map<String, Double>): ((Long) -> Unit)? =
                c.snapshot.sequence?.audio?.getOrNull(i)?.let { t -> state.onFxSaving?.invoke(se.gendut.klipp.engine.FxRegistry.trackKey(t.id), slot, m) }
            AudioTools(
                tracks = { c.snapshot.sequence?.audio?.take(MAX_AUDIO_TRACKS).orEmpty() },
                toggleKf = { i, at, db -> c.toggleTrackKeyframe(i, at, db) },
                clearKf = { i -> c.clearTrackKeyframes(i) },
                measure = { c.measureLoudness() },
                measureMix = { master, boost -> c.measureMix(master, boost) },
                audioKey = { loudnessKey(c.projectEpoch, c.snapshot.sequence, c::uriOf) },
                voiceOver = voice,
                duck = { t, db -> c.autoDuck(t, db) },
                unduck = { t -> c.removeDucking(t, onlyDucking = true) },
                addSound = { file, name, secs -> state.playing = false; c.placeSound(file, state.playhead.toDouble(), secs, name) },
                trackFx = { i ->
                    AfxRackOps(
                        add = { c.addTrackFx(i, it) },
                        toggle = { c.toggleTrackFx(i, it) },
                        remove = { c.removeTrackFx(i, it) },
                        setParam = { s, k, v -> c.setTrackFxParams(i, s, mapOf(k to v), trackSaving(i, s, mapOf(k to v))) },
                        setParams = { s, m -> c.setTrackFxParams(i, s, m, trackSaving(i, s, m)) },
                        // heard directly in the playing chains, as a clip's
                        live = { s, k, v -> c.snapshot.sequence?.audio?.getOrNull(i)?.let { t -> state.onFxLive?.invoke(se.gendut.klipp.engine.FxRegistry.trackKey(t.id), s, k, v) } },
                        cancel = { s, k, v -> c.snapshot.sequence?.audio?.getOrNull(i)?.let { t -> state.onFxCancel?.invoke(se.gendut.klipp.engine.FxRegistry.trackKey(t.id), s, k, v) } },
                        max = 5,
                        // a rendered effect on the track is worked out into each of its clips: the card shows how far
                        status = { e -> if (e.on && e.id in se.gendut.klipp.engine.AudioRenders.RENDERED) c.snapshot.sequence?.audio?.getOrNull(i)?.let { se.gendut.klipp.engine.AudioRenders.statusOfTrack(it) } else null },
                    )
                },
            )
        }
    }
    // (simple mode's track badges turn the track's effects on or off, or remove them, with the same operations)
    androidx.compose.runtime.SideEffect { state.trackFxOps = audioTools?.trackFx }
    // color mode: grades to playback (after a short pause, so drags don't rebuild every time)
    if (playback != null) LaunchedEffect(playback) {
        var lastFollows: Map<Long, se.gendut.klipp.engine.Follow>? = null
        var lastPins: Map<Long, se.gendut.klipp.engine.CornerPin>? = null
        // (a clip's first blend mode is one press, not a drag, and shows only once the players have changed: at once)
        androidx.compose.runtime.snapshotFlow { gs.revision }.debounce { _ ->
            if (PictureSwitch.firstBlend(state.blendOpen, playback.grades, gs.grades, playback.apart)) 0L else 200L
        }.collect {
            val g = HashMap(gs.grades)
            if (g != playback.grades) {
                playback.grades = g
                playback.refresh(state.playhead.toDouble())?.let { toaster.show(Str.t(R.string.app_playback_rebuild_failed, it)) }
                controller?.requestSave()
            }
            val f = HashMap(gs.follows)
            if (f != lastFollows) { if (lastFollows != null) controller?.requestSave(); lastFollows = f }
            // corner pins are saved with the grades too
            val p = gs.savedPins()
            if (p != lastPins) { if (lastPins != null) controller?.requestSave(); lastPins = p }
        }
    }
    // a blend mode being tried out plays live, whatever is pre-rendered (BlendRoutes): once the choice has rested the ready
    // file is taken in – never while playing or scrubbing
    if (playback != null) LaunchedEffect(playback) {
        androidx.compose.runtime.snapshotFlow { gs.revision to playback.blendsPrepared }.debounce(se.gendut.klipp.engine.BlendRoutes.REST_MS + 500).collectLatest {
            // (until it has rested: the background work waits as long, see BackgroundWork)
            while (playback.blendTried) {
                androidx.compose.runtime.snapshotFlow { !state.playing && !state.scrubbing }.first { it }
                playback.refresh(state.playhead.toDouble())
                // (a photo made ready rests much later: no refreshing meanwhile – a press or a closed panel begins this anew)
                if (playback.blendTried) kotlinx.coroutines.delay(playback.blendRestsIn.coerceAtLeast(500))
            }
        }
    }
    // the blend modes of a photo are on the screen: its layer is made ready before the first press (F0928, BlendRoutes) –
    // only while paused, and when the old picture can stand in for the change (asked again for each new plan)
    if (playback != null) LaunchedEffect(playback) {
        androidx.compose.runtime.snapshotFlow { state.blendOpen to playback.shownPlan }.collectLatest { (id, _) ->
            // (closed for a moment only – another tab and back – changes nothing)
            if (id == null) { if (!playback.blendReady) return@collectLatest; kotlinx.coroutines.delay(1000) }
            androidx.compose.runtime.snapshotFlow { !state.playing }.first { it }
            // (canHideChange: not in a drag, but already while a seek onto the photo waits for its frame behind its still)
            while (state.playing || playback.wantsPlayback || !playback.canHideChange()) kotlinx.coroutines.delay(50)
            playback.prepareBlend(id, state.playhead.toDouble())
        }
    }
    // and the proxies let go of their codecs as soon as they are opened, not first when the layer is made: the seek that
    // must land (or be hidden) before that waited for them (F0928). Its own effect: a new plan doesn't let them go on
    if (playback != null) LaunchedEffect(playback) {
        androidx.compose.runtime.snapshotFlow { state.blendOpen }.collectLatest { id ->
            if (id == null) return@collectLatest
            androidx.compose.runtime.snapshotFlow { state.playing to playback.shownPlan }.first { (playing, _) -> !playing && playback.blendPreparable(id) }
            se.gendut.klipp.engine.BackgroundWork.waitFor(se.gendut.klipp.engine.BlendRoutes.READY_MS) {
                androidx.compose.runtime.snapshotFlow { playback.planApart }.first { id in it }
            }
        }
    }
    // a transition's motion blur (kept by the app, not the engine): to playback and saved, once the finger rests
    if (playback != null) LaunchedEffect(playback) {
        var last: Map<String, Float>? = null
        androidx.compose.runtime.snapshotFlow { se.gendut.klipp.engine.TransitionLooks.blur.toMap() }.debounce(250).collect { b ->
            if (last != null && b != last) { playback.refresh(state.playhead.toDouble()); controller?.requestSave() }
            last = b
        }
    }
    // node cache: clips with a cached node render in the background a while after changes; a finished file → the player is rebuilt
    LaunchedEffect(controller) {
        if (controller == null) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { gs.revision to controller.revision }.debounce(1500).collect {
            runCatching { se.gendut.klipp.engine.NodeCache.sync(context, controller.snapshot, HashMap(gs.grades), controller::uriOf) }
                .onFailure { se.gendut.klipp.CrashReport.note("node cache: ${it.message}") }
        }
    }
    if (playback != null) LaunchedEffect(playback) {
        // freeze frames and reversed files: the picture is wrong until they exist (a gap, forwards) – swapped in at once
        // (F68, test builds: the preview's continuous mix, once its order is ready or refused)
        androidx.compose.runtime.snapshotFlow { listOf(se.gendut.klipp.engine.FrameHolds.revision, se.gendut.klipp.engine.Reversals.revision, se.gendut.klipp.engine.FrameSnap.revision, se.gendut.klipp.engine.HoldVideos.revision, se.gendut.klipp.engine.AudioStreams.revision, se.gendut.klipp.engine.mix.ContinuousPreview.revision) }.collect {
            playback.refresh(state.playhead.toDouble())
        }
    }
    if (playback != null) LaunchedEffect(playback) {
        // the node cache and pre-rendered chunks only make playback lighter, and rendered sound effects play live until
        // their files are ready: swapped in when playback stops (a new composition in the middle of playback was a seek
        // and a stall)
        androidx.compose.runtime.snapshotFlow { Triple(se.gendut.klipp.engine.NodeCache.revision, se.gendut.klipp.engine.RenderCache.revision, se.gendut.klipp.engine.AudioRenders.revision) }.collect {
            androidx.compose.runtime.snapshotFlow { state.playing }.first { !it }
            playback.refresh(state.playhead.toDouble())
        }
    }
    // pre-rendering: chunks are recomputed a while after each change; pre-rendered transitions (and the whole timeline when
    // requested) render in the background – only while playback is stopped, and a finished chunk is swapped in only when paused.
    // The render runs beside the recomputing: a change lets the chunk under way finish if it is still wanted
    LaunchedEffect(controller) {
        if (controller == null) return@LaunchedEffect
        var rendering: kotlinx.coroutines.Job? = null
        // (the render belongs to this effect, not to one round of recomputing: closing the project ends it)
        val renderScope = this
        val track = se.gendut.klipp.engine.RenderCache.RequestTrack()
        androidx.compose.runtime.snapshotFlow {
            // (not the render's own revision: a finished chunk would then cancel rendering of the next)
            listOf(controller.revision, gs.revision, se.gendut.klipp.engine.TransitionLooks.blur.toMap(), se.gendut.klipp.engine.RenderCache.renderAll, se.gendut.klipp.engine.RenderCache.renderRange, se.gendut.klipp.engine.RenderCache.request, se.gendut.klipp.engine.RenderCache.slowRevision,
                se.gendut.klipp.engine.RenderCache.cleared, se.gendut.klipp.engine.RenderCache.halted, se.gendut.klipp.engine.RenderCache.auto,
                se.gendut.klipp.engine.VideoPipeline.previewShort, se.gendut.klipp.engine.VideoPipeline.renderFull, se.gendut.klipp.engine.FrameSnap.revision, se.gendut.klipp.engine.RenderCache.hold,
                // a proxy finished (or was made again in another format): the chunks from it have other keys and are rendered again
                se.gendut.klipp.engine.Proxies.revision,
                // a source's shape known: what is covered (StackCover) is no stack to render
                se.gendut.klipp.engine.CoverSizes.revision,
                // a source's size known: it is in the chunks' keys (rendered under the old key, playback would not find the file)
                se.gendut.klipp.engine.SourceSizes.revision,
                // a request goes on without a part that failed, or tries the parts passed over again
                se.gendut.klipp.engine.RenderCache.relisted,
                // the look over stacked layers without the screen effect: the stacked parts are needed rendered (A15-F32)
                se.gendut.klipp.engine.LookOrder.rendersStack(playback?.look))
        }.debounce(1200).collectLatest {
            val snap = controller.snapshot
            val grades = HashMap(gs.grades)
            // (the transitions' blur as the chunks are keyed: rendered with that, not with what it is by then)
            val side = se.gendut.klipp.engine.ProjectSide.frozen()
            val planned = runCatching {
                se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, controller::uriOf, blur = side.blurOf)
                    ?.let { p -> se.gendut.klipp.engine.RenderCache.chunks(p, { id -> grades[id] }, controller::uriOf, snap.fps, se.gendut.klipp.engine.VideoPipeline.renderShortFor(p.width, p.height)) }
            }
            val chunks = planned.getOrNull().orEmpty()
            se.gendut.klipp.engine.RenderCache.states = chunks.map { se.gendut.klipp.engine.RenderCache.ChunkState(it.a, it.b, se.gendut.klipp.engine.RenderCache.isReady(it), it.heavy || se.gendut.klipp.engine.RenderCache.isSlow(it)) }
            // every transition between two clips: playback shows it only pre-rendered (a cut until then, see
            // RenderCache.playPlan) – they come first, the one nearest the playhead first; so do the spans where more video
            // layers overlap than live playback carries (RenderCache.LIVE_UPPER_LAYERS: until rendered, the top ones are left out)
            // and, when the look can't be drawn over the whole stack on the screen (LookPath.RENDERED, A15-F32), every stretch
            // with an upper layer: shown only from its render (until then without the upper layers, said on the monitor)
            // (stacks counted as playback plays them: what an opaque full-frame clip covers is no layer – StackCover)
            val cover = { p: se.gendut.klipp.engine.LayerPlan -> se.gendut.klipp.engine.RenderCache.covered(p, { id -> grades[id] }, { item -> se.gendut.klipp.engine.CoverSizes.of(controller.uriOf(item)) }) }
            val windows = se.gendut.klipp.engine.RenderCache.transitionWindows(snap) + se.gendut.klipp.engine.RenderCache.overloadWindows(snap, controller::uriOf, cover) +
                (if (se.gendut.klipp.engine.LookOrder.rendersStack(playback?.look)) se.gendut.klipp.engine.RenderCache.stackWindows(snap, controller::uriOf, cover) else emptyList())
            val all = se.gendut.klipp.engine.RenderCache.renderAll
            val range = se.gendut.klipp.engine.RenderCache.renderRange
            val request = se.gendut.klipp.engine.RenderCache.request
            track.begin(if (all) request else null)
            fun asked(c: se.gendut.klipp.engine.RenderCache.Chunk) = all && (range == null || (c.a < range.endInclusive - 1e-6 && c.b > range.start + 1e-6))
            // (what was asked for is made, or said to have failed – with the details in the log; a newer request is left alone)
            fun rendered() { if (se.gendut.klipp.engine.RenderCache.endRequest(request)) toaster.show(Str.t(if (range != null) R.string.app_selection_rendered else R.string.app_timeline_rendered)) }
            fun giveUp(why: Int, details: String) {
                if (!se.gendut.klipp.engine.RenderCache.endRequest(request)) return
                se.gendut.klipp.CrashReport.note("pre-render: request ended – $details")
                val text = Str.t(why)
                se.gendut.klipp.engine.RenderCache.failure = text
                toaster.show(Str.t(R.string.app_render_failed, text))
            }
            val wantedParts = chunks.filter { asked(it) }
            if (all && wantedParts.isEmpty()) {
                val e = planned.exceptionOrNull()
                if (e != null) {
                    android.util.Log.w("Klipp", "pre-render: no plan", e)
                    giveUp(R.string.app_render_no_plan, "the plan failed: ${se.gendut.klipp.engine.causesOf(e)}")
                } else giveUp(R.string.app_render_nothing, "nothing to render in ${range ?: "the timeline"}: ${if (planned.getOrNull() == null) "no plan" else "${chunks.size} parts"}")
            }
            val auto = se.gendut.klipp.engine.RenderCache.auto
            val head = state.playhead.toDouble()
            fun inTransition(c: se.gendut.klipp.engine.RenderCache.Chunk) = windows.any { w -> c.a < w.endInclusive - 1e-6 && c.b > w.start + 1e-6 }
            fun distance(c: se.gendut.klipp.engine.RenderCache.Chunk) = if (head < c.a) c.a - head else if (head > c.b) head - c.b else 0.0
            // (stopping with the render chip stops only the optional rendering – the transitions are needed for playback)
            val optional = !se.gendut.klipp.engine.RenderCache.halted
            val todo = chunks.filter { c ->
                !se.gendut.klipp.engine.RenderCache.hold && !track.leaves(c.hash, asked(c)) &&
                    !se.gendut.klipp.engine.RenderCache.isReady(c) && (inTransition(c) || (optional && (asked(c) || (auto && c.heavy) || se.gendut.klipp.engine.RenderCache.isSlow(c))))
            }.sortedWith(compareBy({ !inTransition(it) && !se.gendut.klipp.engine.RenderCache.isSlow(it) }, { distance(it) }))
            se.gendut.klipp.engine.RenderCache.wanted = todo.map { it.hash }.toSet()
            val gen = ++se.gendut.klipp.engine.RenderCache.generation
            // the render under way: its chunk finishes (or stops, if no longer wanted), then the new list takes over
            rendering?.join()
            if (todo.isEmpty()) {
                if (all) {
                    val undone = wantedParts.count { !se.gendut.klipp.engine.RenderCache.isReady(it) }
                    // (with an empty list parts are left only when rendering is held, see todo)
                    if (undone == 0) rendered() else giveUp(R.string.app_render_held, "$undone parts left, rendering is held")
                }
                // finished chunks not yet joined (e.g. after a change in the middle of a rendered stretch)
                val before = se.gendut.klipp.engine.RenderCache.usedFiles(chunks)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.RenderCache.joinRuns(chunks) }
                if (se.gendut.klipp.engine.RenderCache.usedFiles(chunks) != before) {
                    androidx.compose.runtime.snapshotFlow { state.playing }.first { !it }
                    se.gendut.klipp.engine.RenderCache.bump()
                }
                return@collectLatest
            }
            // not while playing (rendering takes decoders and power from the picture); scrubbing, zooming and editing go on beside it
            rendering = renderScope.launch {
                se.gendut.klipp.engine.RenderCache.failure = null
                val r = se.gendut.klipp.engine.RenderCache.render(context, snap, controller::uriOf, grades, todo, canWork = { !state.playing && !se.gendut.klipp.engine.BackgroundWork.held }, side = side) {
                    if (se.gendut.klipp.engine.RenderCache.isCurrent(request)) track.made(se.gendut.klipp.engine.RenderCache.lastPart)
                    se.gendut.klipp.engine.RenderCache.states = chunks.map { se.gendut.klipp.engine.RenderCache.ChunkState(it.a, it.b, se.gendut.klipp.engine.RenderCache.isReady(it), it.heavy || se.gendut.klipp.engine.RenderCache.isSlow(it)) }
                    // into playback only once it's stopped (a rebuild during playback stutters)
                    scope.launch { androidx.compose.runtime.snapshotFlow { state.playing }.first { !it }; se.gendut.klipp.engine.RenderCache.bump() }
                }
                r.onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    se.gendut.klipp.CrashReport.note("pre-render failed: ${se.gendut.klipp.engine.causesOf(e)}")
                    android.util.Log.w("Klipp", "pre-render failed", e)
                    // (only this render's own request: one made while needed parts were rendered is still to be done. A needed
                    // part that failed doesn't take the parts asked for with it – a full disk stops them all. With a newer list
                    // waiting, that one tries again and answers for the request)
                    if (all && se.gendut.klipp.engine.RenderCache.isCurrent(request) && se.gendut.klipp.engine.RenderCache.generation == gen) {
                        val own = todo.filter { asked(it) }.mapTo(HashSet()) { it.hash }
                        if (!se.gendut.klipp.engine.outOfSpace(e) && track.goesOnWithout(se.gendut.klipp.engine.RenderCache.lastPart, own)) se.gendut.klipp.engine.RenderCache.relist()
                        else se.gendut.klipp.engine.RenderCache.endRequest(request)
                    }
                    se.gendut.klipp.engine.RenderCache.failure = se.gendut.klipp.engine.RenderCache.reasonOf(e)
                    // (without the codec's whole configuration: that is in the log)
                    toaster.show(Str.t(R.string.app_render_failed, se.gendut.klipp.engine.RenderCache.reasonOf(e)))
                }
                if (r.isSuccess) {
                    // consecutive finished chunks are joined (one item in the player), into playback when paused
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.RenderCache.joinRuns(chunks) }
                    scope.launch { androidx.compose.runtime.snapshotFlow { state.playing }.first { !it }; se.gendut.klipp.engine.RenderCache.bump() }
                }
                // (a render that left the rest to a newer timeline has not finished it)
                if (r.isSuccess && all && se.gendut.klipp.engine.RenderCache.isCurrent(request) && se.gendut.klipp.engine.RenderCache.generation == gen) {
                    val undone = wantedParts.filterNot { se.gendut.klipp.engine.RenderCache.isReady(it) }.mapTo(HashSet()) { it.hash }
                    if (undone.isEmpty()) rendered()
                    else {
                        // parts were passed over (or trimmed away) and no newer list took over: once more, then said – not left
                        // waiting for good
                        if (track.goesOnUnfinished(undone)) se.gendut.klipp.engine.RenderCache.relist()
                        else giveUp(R.string.app_render_incomplete, "${undone.size} of ${wantedParts.size} parts left, ${r.getOrDefault(0)} made in the last try")
                    }
                }
            }
            rendering.join()
        }
    }
    // titles that follow tracked windows: tracking data and timeline to the title layer (playback, export)
    LaunchedEffect(controller) {
        if (controller == null) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { listOf(gs.revision, controller.revision, gs.follows.size, gs.pins.size) }.collect {
            se.gendut.klipp.engine.TitleFollow.publish(HashMap(gs.follows), HashMap(gs.grades), controller.snapshot, HashMap(gs.pins))
        }
    }
    // back in the app: the sources checked again (a file replaced meanwhile – F08): size and time at once, the content
    // in the background – a file replaced with the same size and time is found too (at most every ten minutes a file)
    LaunchedEffect(controller, AppLife.starts) { if (AppLife.starts > 1) controller?.validateSources(full = true, minAgeMs = 10 * 60_000L) }
    LaunchedEffect(controller) {
        if (controller == null) return@LaunchedEffect
        se.gendut.klipp.engine.LutStore.init(context)
        controller.extraSave = { gradeToJson(grade, mix).put("linkedSelection", state.linkedSelection).put("grades", gs.toJson())
            .put("transitionBlur", se.gendut.klipp.engine.TransitionLooks.toJson())
            .put("safeZone", org.json.JSONObject().put("platform", state.safeZone ?: "").put("alpha", state.safeZoneAlpha.toDouble()))
            .put("matte", se.gendut.klipp.engine.ProjectMatte.toJson())
            .put("fit", se.gendut.klipp.engine.ProjectFit.toJson())
            .put("magnetic", state.magSide.toJson())
            .put("duckMarks", DuckMark.toJson(state.duckMarks))
            .put("channelLayouts", se.gendut.klipp.engine.ProjectChannelLayouts.toJson()) }
        // the pieces get the clip's grade as part of the split (undone with it) – no separate color step
        // a source's content changed under its address (F08): its clips' stabilization, motion blur and window tracks
        // were made of the old file – dropped (the windows stay where they are, as for another clip)
        controller.onSourcesChanged = { items ->
            val clips = controller.snapshot.sequence?.let { q -> (q.video + q.audio).flatMap { it.clips } }.orEmpty().filter { it.item in items || it.layoutItem in items }
            // (the analyses go, the person's settings stay – and no undo step brings the analyses back)
            gs.sourceReplaced(clips.map { it.id })
        }
        controller.onSplit = { old, fresh ->
            gs.grades[old]?.let { g -> gs.setAll(fresh.associateWith { g }, record = false) }
            gs.handOn(old, fresh)
            se.gendut.klipp.engine.TransitionLooks.handOn(old, fresh)
            // the pieces of a disconnected clip stay disconnected (part of the cut, no step of its own)
            if (old in state.magSide.disconnected) state.magSide = state.magSide.copy(disconnected = state.magSide.disconnected + fresh)
        }
        // copy and paste: a copy gets the grade its original had when it was copied (with the key, mask, blend and crop –
        // they are the grade's); Paste attributes puts the parts asked for on the receiving clips, undone with the
        // engine's step of the same paste (or as a step of its own when the engine had nothing to change)
        var copiedGrades = emptyMap<Long, se.gendut.klipp.engine.ClipGrade>()
        controller.onCopied = { ids -> copiedGrades = ids.mapNotNull { id -> gs.grades[id]?.let { id to it } }.toMap() }
        controller.onPasted = { made ->
            val grades = made.mapNotNull { (new, old) -> copiedGrades[old]?.let { new to it } }.toMap()
            if (grades.isNotEmpty()) gs.setAll(grades, record = false)
        }
        controller.onAttributes = { source, targets, what, step ->
            val src = source?.let { copiedGrades[it] } ?: se.gendut.klipp.engine.ClipGrade()
            val before = targets.associateWith { gs.grades[it] ?: se.gendut.klipp.engine.ClipGrade() }
            val after = before.mapValues { (_, g) -> se.gendut.klipp.engine.ClipCopy.grade(src, g, what) }
            if (after != before) {
                gs.setAll(after, record = false)
                val undo = { gs.setAll(before, record = false) }
                val redo = { gs.setAll(after, record = false) }
                if (step != null) state.linkToStep(step, undo, redo) else state.recordSide(Str.t(R.string.projectcontroller_undo_paste_attributes), undo, redo)
            }
        }
        controller.onNewClips = { ids ->
            val added = ids.toSet()
            val changes = ids.filter { gs.grades.containsKey(it) }.associateWith { se.gendut.klipp.engine.ClipGrade() }.toMutableMap()
            controller.snapshot.sequence?.video.orEmpty().forEach { track ->
                for (clip in track.clips) {
                    if (clip.id !in added) continue
                    // a RAW develop (CRAW or MotionCam) is log: it starts with an OpenDRT node from its own log
                    val log = controller.crawSettings(clip.item)?.log
                        ?: se.gendut.klipp.engine.McrawStore.logOf(context, controller.uriOf(clip.item)) ?: continue
                    changes[clip.id] = se.gendut.klipp.engine.ClipGrade(nodes = listOf(
                        se.gendut.klipp.engine.GradeNode(1, drt = se.gendut.klipp.engine.Drt(input = log.key)),
                    ))
                }
            }
            gs.setAll(changes, record = false)
            gs.forgetFor(ids)
            // (the engine can reuse an id after an undo: a new clip is not disconnected because an old one was)
            val s = state.magSide
            if (ids.any { it in s.disconnected || it in s.points }) state.magSide = MagSide(s.disconnected - ids.toSet(), s.points - ids.toSet())
            // music and sound added in simple mode stay where they are put in the film, not on the clip under them
            // (part of the add – no step of its own; see SimpleStripModel.pinInTime)
            if (state.simple) controller.snapshot.sequence?.let { q ->
                val videoLinks = q.video.flatMap { it.clips }.mapNotNull { it.link }.toSet()
                val free = q.audio.flatMap { it.clips }.filter { it.id in added && (it.link == null || it.link !in videoLinks) }.map { it.id }
                if (free.isNotEmpty()) state.magSide = state.magSide.copy(disconnected = state.magSide.disconnected + free)
            }
        }
        // (another project is about to be opened: the analyses running for this one stop – see leaveProjectAnalyses)
        controller.onProjectLeaving = { leaveProjectAnalyses(); playback?.mixPreview?.leave(); stopVoice(leaving = true) }
        controller.onExtraRestore = { o ->
            state.boxPick = null
            state.pinEdit = null
            gs.load(o.optJSONObject("grades"))
            state.magSide = MagSide.fromJson(o.optJSONObject("magnetic"))
            state.duckMarks = DuckMark.fromJson(o.optJSONObject("duckMarks"))
            se.gendut.klipp.engine.ProjectChannelLayouts.load(o.optJSONObject("channelLayouts"))
            controller.applyChannelLayouts()
            se.gendut.klipp.engine.RenderCache.renderAll = false
            se.gendut.klipp.engine.RenderCache.renderRange = null
            se.gendut.klipp.engine.RenderCache.halted = false
            se.gendut.klipp.engine.TransitionLooks.load(o.optJSONObject("transitionBlur"))
            se.gendut.klipp.engine.ProjectMatte.load(o.optJSONObject("matte"))
            se.gendut.klipp.engine.ProjectFit.load(o)
            o.optJSONObject("safeZone").let { z ->
                state.safeZone = se.gendut.klipp.engine.SafeZones.byKey(z?.optString("platform"))?.key
                state.safeZoneAlpha = (z?.projectFloat("alpha", 0.45f) ?: 0.45f).coerceIn(0.1f, 0.9f)
            }
            state.clearSideHistory()
            // playback gets the look, grades and master right away – otherwise it is rebuilt just after start
            playback?.grades = HashMap(gs.grades)
            playback?.look = lookFromJson(o)
            playback?.master = masterFromJson(o)
            playback?.masterBoostDb = boostFromJson(o)
            // (loading is not a change: the loaded look becomes the baseline for undo)
            scope.launch { gradeFromJson(o, grade, mix); lookMark[0] = LookValues.of(grade); masterMark[0] = MasterValues.of(mix) }
            if (!o.optBoolean("linkedSelection", true)) controller.setLinkedSelection(false)
        }
        playback?.onLutFallback = {
            grade.tetra = false
            lookMark[0] = LookValues.of(grade) // (the app's own switch, no undo step)
            toaster.show(Str.t(R.string.app_lut_fallback))
        }
        state.onTargetTrack = { controller.setTarget(it) }
        state.onAddMarker = { controller.addMarker(it); toaster.show(Str.t(R.string.app_marker_at, formatTc(it))) }
        state.onRemoveMarker = { controller.removeMarker(it); toaster.show(Str.t(R.string.app_marker_removed)) }
        state.onClearMarkers = { controller.clearMarkers(); toaster.show(Str.t(R.string.app_markers_removed)) }
        state.onSpeed = { id, p -> CrashReport.note("speed $p % on clip $id"); controller.setSpeed(id, p) }
        state.onFitLength = { id, s -> CrashReport.note("length $s s by speed on clip $id"); controller.fitLength(id, s) }
        state.onCopyClips = { ids -> CrashReport.note("copy ${ids.size} clips"); controller.copyClips(ids) }
        state.onPasteClips = { at, insert -> CrashReport.note("paste at $at insert=$insert"); controller.pasteClips(at.toDouble(), insert) }
        state.onPasteAttributes = { ids, what -> CrashReport.note("paste attributes on ${ids.size} clips: $what"); controller.pasteAttributes(ids, what) }
        state.onBeatMarkers = { controller.addBeatMarkers(it) }
        state.onReframe = { id -> AutoReframe.start(context, controller, id) { m -> toaster.show(m) } }
        state.onFollowPerson = { id -> state.inspecting = false; addSheet = null; followPersonFor = id }
        state.onSpeedRamp = { id, r -> CrashReport.note("speed ramp ${r.name} on clip $id"); controller.speedRamp(id, r) }
        state.onLinkedSelection = { controller.setLinkedSelection(it) }
        state.onCaptionsVisible = { controller.setCaptionsVisible(it) }
        state.uriOfItem = controller::uriOf
        // audio effect controls are heard directly (playback chains), without a rebuild
        state.onFxLive = { clip, i, param, v -> playback?.fx?.live(clip, i, param, v); playback?.mixPreview?.liveParam(clip, i, param, v) }
        // (a drag called off: the old path's chains get the saved value back, the continuous mix's override is reverted)
        state.onFxCancel = { clip, i, param, v -> playback?.fx?.live(clip, i, param, v); playback?.mixPreview?.liveParam(clip, i, param, null) }
        // (F68: a save names the dragged changes it saves – the continuous mix commits them with the plan holding them)
        state.onFxSaving = { clip, i, values -> playback?.mixPreview?.saving(clip, i, values) }
        state.onLevelSaving = { clip, db -> playback?.mixPreview?.levelSaving(clip, db) }
        // the master (fader and normalization) lives in the app, not the engine: to playback and saved – and an undo step
        // of its own, in the same history as the timeline (it used to be left out: undo took the latest cut instead)
        fun applyMaster() { playback?.master = mixMaster(mix); playback?.masterBoostDb = mix.normBoostDb; playback?.refresh(state.playhead.toDouble()); controller.requestSave() }
        fun restoreMaster(v: MasterValues) { masterMark[0] = v; mix.normDb = v.norm; mix.normBoostDb = v.boost; scope.launch { mix.gains[AudioMix.MASTER].snapTo(v.fader); applyMaster() } }
        masterMark[0] = MasterValues.of(mix)
        // Mute/Solo: the flags alone (F03)
        mix.onFlags = { i -> if (i != AudioMix.MASTER) controller.setAudioTrack(i, null, mix.mute[i], mix.solo[i]) }
        mix.onCommit = { i ->
            if (i == AudioMix.MASTER) {
                applyMaster()
                val now = MasterValues.of(mix)
                val before = masterMark[0] ?: now
                if (now != before) {
                    masterMark[0] = now
                    state.recordSide("Master", { restoreMaster(before) }, { restoreMaster(now) })
                }
            } else {
                val t = controller.snapshot.sequence?.audio?.getOrNull(i)
                if (t != null && t.hasAutomation) {
                    // the track has automation: the fader writes a keyframe at the playhead (if it moved)
                    controller.setAudioTrack(i, null, mix.mute[i], mix.solo[i])
                    val at = state.playhead.toDouble()
                    if (kotlin.math.abs(t.volumeAt(at) - mix.db(i)) > 0.05) controller.setTrackKeyframe(i, at, mix.db(i))
                } else controller.setAudioTrack(i, mix.db(i), mix.mute[i], mix.solo[i])
            }
        }
        controller.restore()
    }
    // the mixer shows the engine's track settings (after restore, undo etc.)
    LaunchedEffect(controller?.revision) {
        val q = controller?.snapshot?.sequence ?: return@LaunchedEffect
        // the voice-over can go on any audio track the sequence has
        voice.tracks = q.audio.size.coerceIn(1, MAX_AUDIO_TRACKS)
        if (voice.track >= voice.tracks) voice.track = 0
        q.audio.take(MAX_AUDIO_TRACKS).forEachIndexed { i, t ->
            mix.mute[i] = t.muted
            mix.solo[i] = t.solo
            // with automation the playhead drives the fader (see AudioPanel)
            if (t.hasAutomation) return@forEachIndexed
            val f = dbToFader(t.volumeDb)
            if (kotlin.math.abs(mix.gains[i].value - f) > 0.002f) mix.gains[i].animateTo(f, Springs.settle())
        }
    }
    // timeline look: a change that has rested a while becomes an undo step (undo restores the values without a new step)
    LaunchedEffect(grade, state) {
        lookMark[0] = LookValues.of(grade)
        // (an undo/redo's values are put back a moment later: until then what is shown is no change of its own)
        val applying = intArrayOf(0)
        val put = { v: LookValues -> lookMark[0] = v; applying[0]++; scope.launch { try { v.applyTo(grade) } finally { applying[0]-- } }; Unit }
        val settle = { now: LookValues ->
            val before = lookMark[0] ?: now
            if (now != before && applying[0] == 0) {
                lookMark[0] = now
                state.recordSide("Look", { put(before) }, { put(now) })
            }
            state.pendingChange = false
        }
        // (Undo right after a change: the change first becomes its step, and is what Undo takes back)
        state.settlePending = { settle(LookValues.of(grade)) }
        try {
            kotlinx.coroutines.coroutineScope {
                launch { androidx.compose.runtime.snapshotFlow { LookValues.of(grade) }.collect { state.pendingChange = it != lookMark[0] && applying[0] == 0 } }
                androidx.compose.runtime.snapshotFlow { LookValues.of(grade) }.debounce(500).collect { settle(it) }
            }
        } finally { state.settlePending = null; state.pendingChange = false }
    }
    // the color panel drives the real video
    if (playback != null) LaunchedEffect(playback) {
        // while dragging, the program monitor shows the look directly (LivePreview); the player is rebuilt when the control rests
        androidx.compose.runtime.snapshotFlow { lookOf(grade) }
            .debounce(250)
            .collect { look ->
                if (look != playback.look) { playback.look = look; playback.refresh(state.playhead.toDouble()); controller?.requestSave() }
            }
    }
    androidx.compose.runtime.DisposableEffect(state, controller, controller?.snapshotEpoch) {
        val visit = controller?.snapshotEpoch
        if (controller != null && visit != null) state.onCopyToSource = { id ->
            scope.launch {
                controller.copyToSource(id, visit)?.let {
                    if (controller.projectEpoch != visit) return@launch
                    state.playing = false
                    playback?.player?.pause()
                    state.selected = null
                    sourceMedia = it
                    page.animateTo(0f, Springs.page())
                    toaster.show(Str.t(R.string.app_copied_to_source))
                }
            }
        }
        onDispose { state.onCopyToSource = null }
    }

    fun goTo(i: Int) {
        val target = i.coerceIn(0, MODES.lastIndex)
        if (target != page.targetValue.roundToInt()) haptics.press()
        scope.launch { page.animateTo(target.toFloat(), Springs.page()) }
    }
    /** A file in the source monitor (its picture, its text, in and out points), over the edit page. */
    fun openSource(m: se.gendut.klipp.engine.MediaInfo, text: Boolean = false) {
        // (one still being converted can't be shown yet: said, and its card in the media panel shows how far it is)
        if (!openableSource(m)) { mediaOpen = true; openWhenReady = m.id; return }
        openWhenReady = null
        if (text) state.sourceInText = true
        state.playing = false
        playback?.player?.pause()
        sourceMedia = m
        mediaOpen = false
        goTo(0)
    }
    LaunchedEffect(mediaOpen) { if (!mediaOpen) { freshMedia = emptyList(); openWhenReady = null } }
    LaunchedEffect(openWhenReady, controller) {
        val id = openWhenReady ?: return@LaunchedEffect
        val c = controller ?: return@LaunchedEffect
        val epoch = c.projectEpoch
        // (a long conversion opens nothing by itself: by then something else is being done)
        kotlinx.coroutines.withTimeoutOrNull(20_000) { androidx.compose.runtime.snapshotFlow { c.revision; c.uriOf(id) != null }.first { it } }
        val m = c.snapshot.media.firstOrNull { it.id == id }
        openWhenReady = null
        if (mediaOpen && m != null && c.projectEpoch == epoch && c.uriOf(id) != null) openSource(m)
    }
    LaunchedEffect(openFresh) { openFresh?.let { openSource(it); openFresh = null } }
    // (a badge's "Open in advanced mode" goes to the page of the tool it opens)
    androidx.compose.runtime.DisposableEffect(state) { state.onShowPage = { goTo(it) }; onDispose { state.onShowPage = null } }
    // the edit page's row for an empty selection: what is added. Each opens its sheet over the edit page (it used to
    // jump to the sound or text page, each time to a different tab); without a project the text page is the prototype's
    androidx.compose.runtime.DisposableEffect(state, controller, importEpoch) {
        state.onAddAction = { what ->
            when (what) {
                AddAction.MEDIA -> if (controller != null) { if (controller.snapshot.media.isEmpty()) openImport() else mediaOpen = true } else state.addClipAtPlayhead()
                AddAction.SOUND, AddAction.VOICE -> if (audioTools != null) addSheet = what else toaster.show(Str.t(R.string.app_prototype_mode))
                AddAction.TITLE, AddAction.CAPTIONS -> if (state.props != null) addSheet = what else toaster.show(Str.t(R.string.app_prototype_mode))
                // simple mode's Filter: the simple colour page (the same writers as advanced colour) in a sheet over the editor
                AddAction.FILTER -> if (controller != null) addSheet = what else toaster.show(Str.t(R.string.app_prototype_mode))
                // simple mode's Format: the project's settings (size and orientation), as the ⋯ menu's Project settings
                AddAction.FORMAT -> if (controller != null) showSettings = true else toaster.show(Str.t(R.string.app_prototype_mode))
            }
        }
        onDispose { state.onAddAction = null }
    }
    // the system back closes what is open, innermost first and one layer per press, and only then leaves the app
    // (see Back.kt); the projects and settings pages have their own (they are composed later and win while shown)
    EditorBack(state, of = { state.backState(mediaOpen, sourceMedia != null, gs.grid, page.targetValue.roundToInt(), exportRunning) }) { l ->
        when (l) {
            BackLayer.MEDIA -> mediaOpen = false
            BackLayer.SOURCE -> sourceMedia = null
            BackLayer.PROPERTIES -> state.inspecting = false
            BackLayer.COLOR_GRID -> gs.grid = false
            BackLayer.PAGE -> goTo(0)
            else -> {}
        }
    }
    fun undo() { if (state.undo()) { haptics.confirm(); toaster.show(Str.t(R.string.app_undone)) } }
    fun redo() { if (state.redo()) { haptics.confirm(); toaster.show(Str.t(R.string.app_redone)) } }
    // (the clip sheet's head has them where the floating bar steps aside for it)
    state.undoRedo = { u -> if (u) undo() else redo() }

    // Playback
    LaunchedEffect(state.playing) {
        if (!state.playing || controller != null) return@LaunchedEffect
        var last = -1L
        while (isActive && state.playing) {
            withFrameNanos { now ->
                if (state.playing && last > 0) state.playhead += (now - last) / 1_000_000_000f
                last = now
            }
            if (state.finishCaptionPreview(state.playhead.toDouble())) break
            if (state.playhead >= state.projectEnd) { state.playhead = state.projectEnd; state.playing = false }
        }
    }

    // typing in a panel over the timeline: the rows above it step aside (see EditorState.typingInPanel). Everything the
    // keyboard decides goes through Write's motion: nothing else here looks at the keyboard's insets
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    val imeSeen = rememberUpdatedState(WindowInsets.isImeVisible)
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    val imeGoal = WindowInsets.imeAnimationTarget
    val imeNow = WindowInsets.ime
    val pageInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val insetDensity = LocalDensity.current
    val insetView = androidx.compose.ui.platform.LocalView.current
    val motion = state.writeMotion
    val windowShape = androidx.compose.ui.platform.LocalConfiguration.current.let { Triple(it.orientation, it.screenWidthDp, it.screenHeightDp) }
    FollowKeyboard(motion, windowShape, remember(imeNow, imeGoal, pageInsets, insetDensity, insetView) {
        KeyboardInsets(
            now = { imeNow.getBottom(insetDensity) },
            goal = { imeGoal.getBottom(insetDensity) },
            seen = { imeSeen.value },
            // (seen without taking room. One on its way out can be seen too, but the system no longer calls it visible)
            floating = {
                imeSeen.value && imeGoal.getBottom(insetDensity) == 0 && androidx.core.view.ViewCompat.getRootWindowInsets(insetView)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            },
            under = { pageInsets.getBottom(insetDensity) },
        )
    })
    val timelineLook = remember(grade) { { lookOf(grade) } }
    CompositionLocalProvider(LocalGradeState provides gs,
        LocalTimelineLook provides timelineLook,
        LocalSafeZone provides se.gendut.klipp.engine.SafeZones.byKey(state.safeZone),
        LocalSimple provides state.simple) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(K.Bg)
            // A tap with two fingers = undo, anywhere in the editor. (Three fingers are the phone's own on many phones –
            // it takes them before they have moved – so nothing in Klipp is on them, and they reach nothing here.)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val t0 = first.uptimeMillis
                    // Count contacts, not just concurrent fingers: replacing one isn't a tap.
                    var downs = 1
                    var secondDown = first.position
                    var moved = false
                    var cancelled = false
                    var endTime = t0
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        if (ev.isSystemCancel()) cancelled = true
                        val changes = ev.changes
                        var pressed = 0
                        var step = 0f
                        var travel = 0f
                        for (i in changes.indices) {
                            val c = changes[i]
                            endTime = maxOf(endTime, c.uptimeMillis)
                            if (c.pressed) pressed++
                            if (c.pressed && !c.previousPressed) {
                                downs++
                                secondDown = c.position
                            }
                            if (!moved && downs <= 2) {
                                val origin = if (c.id == first.id) first.position else secondDown
                                travel += (c.position - origin).getDistance()
                                step += abs(c.position.x - c.previousPosition.x) + abs(c.position.y - c.previousPosition.y)
                            }
                        }
                        // Preserve the quick motion veto. Slow drags and pinches can cross touch slop
                        // without ever moving two pixels in one event, even before finger two lands.
                        if (travel > minOf(viewConfiguration.touchSlop, 8.dp.toPx()) || (downs == 2 && step > 2f)) moved = true
                        if (downs >= 3) for (i in changes.indices) changes[i].consume()
                        fingers = if (moved || downs > 2) 0 else pressed
                        if (pressed == 0) break
                    }
                    val dur = endTime - t0
                    if (DEBUG_GESTURES) println("GEST downs=$downs cancelled=$cancelled moved=$moved dur=$dur")
                    if (!cancelled && downs == 2 && !moved && dur < 300) undo()
                }
            }
    ) {
        val landscape = maxWidth > maxHeight
        val windowW = maxWidth
        val windowH = maxHeight
        val hasSequence by remember(controller) { derivedStateOf { controller?.snapshot?.sequence != null } }
        // A switching project keeps the previous snapshot until its new sequence is available.
        val monitorProject = controller?.snapshotProject
        val picShape by remember(controller) { derivedStateOf {
            val q = controller?.snapshot?.sequence
            if (q != null && q.width > 0 && q.height > 0) q.width.toFloat() / q.height else 16f / 9f
        } }
        val shapeKey = monitorKey(monitorProject, picShape)
        val defaultMonitorH = defaultPreviewHeight(maxWidth, maxHeight, picShape)
        val onEdit by remember { derivedStateOf { page.value.roundToInt() == 0 } }
        val inspectingClip = state.inspecting && state.selected != null && onEdit && sourceMedia == null
        var rowWidth by remember(maxWidth) { mutableStateOf(maxWidth) }
        // landscape: the picture's share of the width (the rest is the timeline; the dock under the picture follows it)
        // – never so narrow that the transport and the dock don't fit beside each other's controls (360 dp)
        var splitSet by remember(monitorProject) { androidx.compose.runtime.mutableFloatStateOf(AppPrefs.landscapeSplit(context, monitorProject)) }
        val minSplit = (360.dp / maxWidth).coerceIn(0.3f, AppPrefs.LANDSCAPE_SPLIT)
        val splitAsSet = splitSet.coerceIn(minSplit, 0.75f)
        // a sheet over the timeline (the caption style, see DockSheet): its column is kept wide enough for the sheet –
        // a picture column set wider gives way while it shows, and comes back
        val splitRoom by androidx.compose.animation.core.animateFloatAsState(
            if (state.sheetOverTimeline || inspectingClip) maxEditorSplit(rowWidth, minSplit) else 0.75f,
            panelMove(), label = "splitRoom")
        val split = minOf(splitAsSet, splitRoom)
        // the height the user dragged to for this shape (kept), else the default for the window as it is now – a default
        // remembered once was the landscape one when the app started on its side, and the portrait picture was then twice
        // as tall
        var userMonitorH by remember(shapeKey) { mutableStateOf(AppPrefs.monitorHeightFor(context, shapeKey).takeIf { it > 0f }?.dp) }
        // the color page keeps a height of its own (a smaller picture leaves room for the wheels and the nodes); until it
        // is dragged there it follows the other pages, and a double tap there makes it follow them again
        val colorKey = "color_$shapeKey"
        var colorMonitorH by remember(shapeKey) { mutableStateOf(AppPrefs.monitorHeightFor(context, colorKey).takeIf { it > 0f }?.dp) }
        val onColor by remember { derivedStateOf { page.value.roundToInt() == 1 } }
        // the clip sheet's way, which the bar at the bottom goes along too – also as a finger lets go of the sheet
        val clipPull = remember { PanelPull() }
        val clipWay = panelWay(state.inspecting && state.selected != null, clipPull)
        var draggingMonitor by remember(shapeKey, landscape) { mutableStateOf(false) }
        val monitorTop = remember { mutableStateOf(0.dp) }
        val transportH = remember { mutableStateOf(50.dp) }
        val sheetBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        // (set here, before anything below reads it: set after the composition, a phone just turned was laid out once with
        // the keyboard's room taken from the page)
        val motionPage = onEdit && !landscape && !fullscreen
        if (motion.page != motionPage) motion.page = motionPage
        // Leave room for the whole Write panel, even with a custom preview height. The dock
        // overlays the bottom of the strip, where a swipe can pan without touching a caption.
        val writing = onEdit && state.captionWriteShown && !landscape
        // (the bars' room as it is without the keyboard: some phones make their bar higher with it)
        val writeFoot = if (motion.on) motion.under(windowShape, pageInsets.getBottom(density)) else null
        val writeMonitorMax = if (!writing) maxHeight else
            (windowH - monitorTop.value - (writeFoot?.let { with(density) { it.toDp() } } ?: sheetBottom) - transportH.value - EDIT_ROW_H - EDIT_DOCK_SPACE - writePanelMin(state.simple).dp - 8.dp).coerceAtLeast(MIN_MONITOR_H)
        // the picture changes height when the page is passed (smoothly), follows the finger at once while dragged
        // (while a caption is typed it is smaller: that follows the keyboard, see WriteMotion)
        val monitorTarget = if (state.graphExpanded && onEdit && state.inspecting) MIN_MONITOR_H
            else if (writing) minOf(userMonitorH ?: defaultMonitorH, maxHeight * 0.26f, writeMonitorMax)
            else (if (onColor) colorMonitorH else null) ?: userMonitorH ?: defaultMonitorH
        // (one move with whatever panel it makes room for, up and down: see PanelMotion)
        // (Write pulled down goes on out quicker, and the picture with it)
        val writePulled by remember(state) { derivedStateOf { state.captionWritePulledOut } }
        val monitorAnim = androidx.compose.animation.core.animateDpAsState(monitorTarget,
            if (draggingMonitor) androidx.compose.animation.core.snap() else if (writePulled) writePulledMove() else panelMove(), label = "monitorH")
        // a sheet pinned to its content's height (the caption style, see DockSheet): the picture fits itself into the room
        // above it – what the sheet changes shows there, and a portrait picture's lower part was under the sheet. Its
        // height as set stays; it comes back as the sheet goes
        // (where the picture starts and how high the transport is are measured, and read only while a sheet is pinned:
        // read always, every move of the picture composed the whole editor once more: monitorTop and transportH above)
        val roomBelowTop by rememberUpdatedState(maxHeight - sheetBottom - 8.dp)
        val sheetRoom by remember { derivedStateOf { (state.pinnedSheet ?: state.panelReserve)?.let { (roomBelowTop - monitorTop.value - it.dp).coerceAtLeast(MIN_MONITOR_H) } } }
        val lastSheetRoom = remember { arrayOf(maxHeight) }
        sheetRoom?.let { lastSheetRoom[0] = it }
        val sheetFit by androidx.compose.animation.core.animateFloatAsState(if (sheetRoom != null) 1f else 0f, panelMove(), label = "sheetFit")
        // the picture's scrub speed while it is dragged (shown as a badge on the picture)
        var monitorTier by remember { mutableIntStateOf(0) }
        /** The clips the color page grades: the video clips of all video tracks, in timeline order. */
        @Composable
        fun colorClips(): List<ColorClip> {
            val q = controller?.snapshot?.sequence
            val revision = controller?.revision
            return remember(q, revision) { controller?.let { colorClipsOf(it) }.orEmpty() }
        }

        @Composable
        fun MonitorArea(mod: Modifier) {
            val grading = gs.active && controller != null && playback != null
            val pictured = controller != null && hasPicture(controller)
            val clips = if (grading) colorClips() else emptyList()
            val clipsNow = rememberUpdatedState(clips)
            // touch on the picture: scrub, frame steps, double tap = full screen (not while the picture's own tools are
            // in use). On the color page the scrub stays inside the clip being graded, and gives way to the dropper, the
            // compare line and the window's handles
            val pictureTouch = Modifier.monitorTouch(
                state,
                enabled = !state.inspecting && sourceMedia == null && (!gs.active || grading && gs.pick == null && gs.compare == null && gs.windowEdit == null),
                haptics = haptics,
                onTier = { monitorTier = it }, onDoubleTap = { state.playing = false; showFull(true) },
                within = if (grading) ({ currentColorClip(clipsNow.value, state)?.let { it.start..(it.end - 1f / FPS).coerceAtLeast(it.start) } }) else null,
                pictureZoom = controller != null && playback != null && !grading && pictureZoomable(state, gs) && hasPicture(controller),
                // hold to compare: the clip being graded without its grade while a finger is held on the picture
                onHold = if (grading) ({ on ->
                    if (on) currentColorClip(clipsNow.value, state)?.let { gs.holdOriginal(it.id) } else gs.releaseOriginal()
                }) else null,
            )
            // the picture a little in from the screen's edges, with square corners (rounded ones looked like a crop)
            Box(mod.padding(start = 8.dp, end = 8.dp, top = 4.dp).clipToBounds().background(Color.Black).then(pictureTouch).testTag("monitorArea"), contentAlignment = Alignment.Center) {
                if (controller != null && playback != null) ProgramMonitor(controller, playback, state, gs, lookOf(grade), Modifier.fillMaxSize(), onFullscreen = { state.playing = false; showFull(true) }, cover = monitorCover) { if (controller.snapshot.media.isEmpty()) openImport() else mediaOpen = true }
                else Monitor(state, grade, title)
                ScrubSpeedBadge(monitorTier, Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
                // the color page's tools over the picture: compare, scopes, full screen
                // (over a picture only: in the empty monitor they lay on its import button)
                if (grading) {
                    if (pictured) Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (monitorCover.taking) 0f else 1f }) { ColorViewerTools(state, gs, clips, lookOf(grade), onFullscreen = { state.playing = false; showFull(true) }) }
                }
                // the program's audio level (what is heard, after the master)
                else if (controller != null) ProgramMeter(state.playing, Modifier.align(Alignment.CenterEnd).padding(end = 6.dp, top = 10.dp, bottom = 10.dp).width(16.dp).fillMaxHeight().graphicsLayer { alpha = if (monitorCover.taking) 0f else 1f })
                // the platforms' safe zones over the picture (edit page, a portrait sequence only; kept in the project)
                if (!grading && controller != null && playback != null && hasPicture(controller) && controller.portrait) {
                    val q = controller.snapshot.sequence
                    SafeZoneButton(state, vertical = q != null && q.height * 9 == q.width * 16, onChanged = { controller.requestSave() },
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 28.dp).graphicsLayer { alpha = if (monitorCover.taking) 0f else 1f })
                }
            }
        }

        /** The top area: the source when one is open, otherwise the program monitor and the transport. */
        @Composable
        fun TopArea(
            fill: Boolean, monitorMod: Modifier, transportMod: Modifier = Modifier,
            /** The transport beside the picture, [side] wide, shown as far as [sideShown] (0..1): see SideTransport. */
            side: androidx.compose.ui.unit.Dp = 0.dp, sideShown: () -> Float = { 0f },
        ) {
            val src = sourceMedia?.let { controller?.snapshotEpoch to it }
            AnimatedContent(
                targetState = src,
                transitionSpec = {
                    (slideInVertically(spring(0.8f, 380f)) { -it / 3 } + fadeIn()) togetherWith (slideOutVertically(spring(1f, 500f)) { -it / 3 } + fadeOut())
                },
                contentKey = { it?.let { (epoch, media) -> epoch to media.id } },
                label = "topArea",
                modifier = if (fill) Modifier.fillMaxHeight() else Modifier,
            ) { entry ->
                // AnimatedContent keeps the outgoing panel alive until the slide ends.
                if (entry != null && entry.first != controller?.snapshotEpoch) return@AnimatedContent
                val media = entry?.second
                val srcUri = media?.let { controller?.uriOf(it.id) }
                if (media != null && controller != null && sourcePlayback != null && srcUri != null) {
                    // On return from fullscreen or rotation, start with the latest persisted in/out points.
                    val visit = controller.snapshotEpoch
                    val initialMedia = remember(visit, media.id) { controller.snapshot.media.firstOrNull { it.id == media.id } ?: media }
                    SourcePanel(
                        initialMedia, srcUri, sourcePlayback, state,
                        onFullscreen = { sourcePlayback.player.pause(); fullscreen = true },
                        setMarks = { a, b -> controller.setMarks(media.id, a, b, visit) },
                        edit = { ow, done -> if (controller.projectEpoch == visit) controller.editFromSource(media.id, state.playhead.toDouble(), ow, done) },
                        onClose = { if (controller.projectEpoch == visit) sourceMedia = null },
                        connect = if (state.magnetic) ({ done -> if (controller.projectEpoch == visit) controller.connectFromSource(media.id, state.playhead.toDouble(), done) }) else null,
                        replace = if (state.magnetic) ({ done -> if (controller.projectEpoch == visit) controller.replaceFromSource(media.id, state.playhead.toDouble(), done) }) else null,
                        fill = fill,
                        text = remember(controller, media.id) {
                            object : SourceText {
                                override val revision get() = controller.transcriptRevision
                                override suspend fun words() = controller.mediaWords(media.id)
                                override fun transcribe(context: android.content.Context, pick: SpeechPick) =
                                    se.gendut.klipp.engine.AutoCaptions.transcriptOf(context, controller, pick.model, pick.language, listOf(media.id))
                            }
                        },
                    )
                } else Column(if (fill) Modifier.fillMaxHeight() else Modifier) {
                    Box(monitorMod) {
                        MonitorArea(Modifier.fillMaxSize())
                        // (in the black beside the picture: the monitor's own padding, as MonitorArea has it)
                        if (side > 0.dp && sideShown() > 0f) SideTransport(state, side,
                            Modifier.matchParentSize().padding(start = 8.dp, end = 8.dp, top = 4.dp).graphicsLayer { alpha = sideShown() })
                    }
                    // (a caption being typed keeps the playback in reach; sideways there is no height for it)
                    if (!state.typingInPanel || (state.editingCaption && !landscape)) Transport(state, transportMod)
                }
            }
        }

        /** The mode pages (edit, color, audio, text) side by side; the page position is read in drawing during a swipe. */
        @Composable
        fun Pages(mod: Modifier) {
            // which modes are visible and which is on top only change when a page is passed – the page position
            // during the swipe is read in graphicsLayer (drawing), so the whole screen isn't recomposed every frame
            val visiblePages by remember { derivedStateOf { MODES.indices.filter { abs(it - page.value) < 1.1f } } }
            val frontPage by remember { derivedStateOf { page.value.roundToInt() } }
            // clipped: the pages beside the shown one stay composed one page width away – in landscape, where the pages
            // have the right side only, the one before lay over the picture and the top bar on the left
            // (not upwards: the loupe over a trimmed edge reaches up over the transport – see EdgeLoupe.kt)
            // (that clip is for the drawing only. In landscape the touches are kept to the column as well: the page beside
            // the shown one, out of sight, lay over the top bar and took its taps – Sound added a marker)
            BoxWithConstraints(mod.then(if (landscape) Modifier.graphicsLayer { shape = PagesColumn; clip = true } else Modifier).drawWithContent {
                // (nor the captions' panel, on its way down to Write from a taller sheet: see CaptionPanel.kt)
                clipRect(top = minOf(-LOUPE_H.toPx(), state.captionPanel.edge())) { this@drawWithContent.drawContent() }
            }) {
                val pageW = constraints.maxWidth.toFloat()
                for (i in MODES.indices) {
                    // key: each page keeps its state when an adjacent page enters or leaves during a swipe
                    // (without it the color page's state moved to the edit page – the tool jumped to Wheels)
                    if (i in visiblePages) androidx.compose.runtime.key(i) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .zIndex(if (i == frontPage) 1f else 0f)
                                .graphicsLayer {
                                    val d = i - page.value
                                    translationX = d * pageW
                                    val sc = 1f - 0.06f * abs(d).coerceAtMost(1f)
                                    scaleX = sc; scaleY = sc
                                    shape = RoundedCornerShape((28f * abs(d).coerceAtMost(1f)).dp)
                                    clip = abs(d) > 0.001f
                                }
                                // (on its way in or out nothing in it is pressed: only the page in front is)
                                .then(if (i == frontPage) Modifier else Modifier.untouched())
                                .background(K.Bg)
                        ) {
                            // the bar (72 dp and the 12 dp under it) lies over the page's bottom in portrait – not in
                            // landscape, where it is under the picture, nor over the source viewer, which hides it
                            val bar = if (landscape || (i == 0 && sourceMedia != null)) 0.dp else EDIT_DOCK_SPACE
                            CompositionLocalProvider(LocalBarSpace provides bar) {
                                when (i) {
                                    0 -> EditPage(
                                        state, tool, { tool = it }, toaster, tips = controller != null && !landscape, overlays = sourceMedia == null,
                                        onSettings = if (controller != null) ({ showSettings = true }) else null, onAppSettings = { showAppSettings = true },
                                        transcript = controller?.let { c -> { m: Modifier -> TranscriptView(c, state, m) } },
                                        clipPull = clipPull, clipWay = clipWay,
                                    )
                                    1 -> if (controller != null) {
                                        // simple mode: the look, four adjustments and log footage – on the same nodes
                                        if (state.simple) SimpleColorPage(state, gs, colorClips(), timelineLook = !lookOf(grade).isNeutral,
                                            onImportLut = { cb -> pickLut(cb) })
                                        else CompositionLocalProvider(LocalColorDock provides colorDock) { ColorPage(state, gs, colorClips(), lookOf(grade),
                                            onImportLut = { cb -> pickLut(cb) },
                                            rawControls = { clip ->
                                                val raw = controller.crawSettings(clip.item)
                                                if (raw != null) CrawDevelopButton(raw, controller.busy) { settings ->
                                                    controller.redevelopCraw(clip.item, settings) { before ->
                                                        updateCrawGrades(gs, controller.snapshot.sequence, clip.item, before, settings)
                                                    }
                                                }
                                                // a MotionCam clip's develop: EI and output, developed again from the .mcraw
                                                else McrawRawButton(gs, colorClips(), clip)
                                            },
                                        ) {
                                            ColorPanel(grade, { pickLut(null) }, scroll = false)
                                        } }
                                    } else ColorPanel(grade, null)
                                    else -> { controller?.revision; AudioPanel(mix, state, audioTools, dockTabs = true) }
                                }
                            }
                        }
                    }
                }
            }
        }

        val topBar: @Composable () -> Unit = {
            if (!(motion.on && motion.rowsGone)) Box(Modifier.stepAside({ motion.fraction() }) { motion.barPx = it }) { TopBar(
                { page.value }, { goTo(it) },
                onProjects = { if (controller != null) showProjects = true else toaster.show(Str.t(R.string.app_prototype_mode)) },
                onExport = ::export,
                // simple mode: the project's name and length instead of the workspaces, and Save video in words
                simple = if (!state.simple) null else (controller?.currentName ?: "") to
                    "${SimpleStripModel.clock(state.projectEnd)} · ${pluralStringResource(R.plurals.simple_clip_count, SimpleStripModel.storyline(state).size, SimpleStripModel.storyline(state).size)}",
            ) }
        }

        if (fullscreen) {
            FullViewer(state, controller, playback, sourcePlayback, sourceMedia, grade, title, gs, monitorCover) { showFull(false) }
        } else {
        if (landscape) {
            // landscape: picture (and source) on the left, the modes with the timeline on the right; the split between
            // them can be dragged (the grip between them; double tap = back to 46 %)
            val rowPx = with(density) { (rowWidth - 14.dp).coerceAtLeast(1.dp).toPx() }
            val compactSource = maxHeight < 500.dp && sourceMedia?.let { controller?.uriOf(it.id) } != null && sourcePlayback != null
            Row(Modifier.fillMaxSize().safeArea().onSizeChanged {
                rowWidth = with(density) { it.width.toDp() }
            }) {
                Column(Modifier.weight(split).fillMaxHeight()) {
                    // The source has its own back button. Keep the workspace bar out of the picture on short screens.
                    if (!compactSource) topBar()
                    Column(Modifier.weight(1f)) { TopArea(fill = true, monitorMod = Modifier.fillMaxWidth().weight(1f)) }
                    // room for the floating toolbar under the picture (the timeline keeps the whole right side)
                    if (sourceMedia == null) Spacer(Modifier.height(92.dp))
                }
                androidx.compose.runtime.key(monitorProject) { SplitHandle(
                    onDrag = { dx -> splitSet = (minOf(splitSet, splitRoom) + dx / rowPx).coerceIn(minSplit, splitRoom) },
                    onEnd = { AppPrefs.setLandscapeSplit(context, splitSet, monitorProject) },
                    onReset = { haptics.tick(); splitSet = AppPrefs.LANDSCAPE_SPLIT; AppPrefs.setLandscapeSplit(context, splitSet, monitorProject) },
                ) }
                // (where the timeline's column starts: a sheet that lies over it starts there)
                // (the clip sheet lies over the timeline here: the edit page's row of tools steps aside, the sheet goes up to the top)
                val rowGone by besideClipSheet(state.inspecting && state.selected != null, onEdit && sourceMedia == null, clipWay)
                // (read here, in composition: a read inside SideEffect isn't followed, and the row stayed)
                val gone = rowGone
                androidx.compose.runtime.SideEffect { state.sideTransport = gone }
                Box(Modifier.weight(1f - split).fillMaxHeight().onGloballyPositioned { c ->
                    c.positionInRoot().x.let { x -> if (abs(x - (state.timelineLeftPx ?: -9f)) > 0.5f) state.timelineLeftPx = x }
                }) {
                    Pages(Modifier.fillMaxSize())
                }
            }
        } else {
        Column(Modifier.fillMaxSize().safeArea(foot = writeFoot)) {
            topBar()
            val limits = previewLimits(windowW, windowH, windowH - monitorTop.value - sheetBottom,
                transportH.value, picShape, inspectingClip, !state.simple && controller != null,
                hasSequence && sourceMedia == null)
            val maxMonitorH = if (writing) minOf(limits.max, writeMonitorMax) else limits.max
            // (with Write open the way there is read in layout only: the editor isn't composed again for each frame)
            val setH = (if (writing) monitorTarget else monitorAnim.value).coerceIn(MIN_MONITOR_H, limits.max)
            val typeH = minOf(userMonitorH ?: defaultMonitorH, (windowH * 0.17f).coerceAtLeast(MIN_MONITOR_H)).coerceIn(MIN_MONITOR_H, limits.max)
            androidx.compose.runtime.SideEffect {
                // (Write closed: the picture is still on its way to the height it has without Write)
                motion.picture = with(density) { WritePicture(setH.toPx(), monitorTarget.coerceIn(MIN_MONITOR_H, limits.max).toPx(), typeH.toPx()) }
                motion.animated = { with(density) { monitorAnim.value.coerceIn(MIN_MONITOR_H, limits.max).toPx() } }
            }
            // the caption style's sheet beside the ruler: from where the picture ends, not from where it is on its way
            val styleRoom by rememberUpdatedState(windowH - sheetBottom)
            val styleSet by rememberUpdatedState(monitorTarget.coerceIn(MIN_MONITOR_H, limits.max))
            val styleFit = remember { derivedStateOf { stylePlace(styleRoom - monitorTop.value, styleSet, transportH.value, MIN_MONITOR_H) } }
            androidx.compose.runtime.DisposableEffect(state) {
                state.stylePlace = { styleFit.value }
                onDispose { state.stylePlace = null }
            }
            // (fitted above a pinned sheet: towards the room there, as far as the sheet has come)
            // Keep the fitted height through the exit as well, including the space for playback.
            val fitRoom = lastSheetRoom[0]
            val lastFit = remember { arrayOf(fitRoom) }
            if (sheetRoom != null) lastFit[0] = if (state.panelReserve != null && fitRoom >= MIN_MONITOR_H + transportH.value)
                fitRoom - transportH.value else if (state.pinnedSheet != null) minOf(fitRoom, styleFit.value.picture) else fitRoom
            val fitHeight = lastFit[0]
            // (another height while the sheet is up – another part of it: the picture goes there with the sheet's edge, it
            // leapt there at once. As the sheet comes it is the end from the start, and the finger is followed as it is)
            val fitNow by animateDpAsState(fitHeight, if (sheetFit > 0f && !draggingMonitor) panelMove() else androidx.compose.animation.core.snap(), label = "fitHeight")
            val shownH = if (sheetFit > 0f) androidx.compose.ui.unit.lerp(setH, minOf(setH, fitNow), sheetFit) else setH
            // the transport when the sheet lies over it (a tall picture): not shown, not touched – a strip of its play button
            // showed between the picture and the sheet
            val room = sheetRoom
            // the clip sheet in a portrait project (advanced mode): the transport moves into the black beside the tall
            // picture and the edit page's row of tools goes, the picture growing into their room – the sheet stays where
            // it was. Only where the columns beside the picture have the room
            val grownH = shownH + transportH.value + EDIT_ROW_H
            val side = sideRoom(windowW - 16.dp, grownH - 4.dp, picShape)
            val sideWanted = limits.beside && !state.typingInPanel && room == null
            // (along the sheet's own way; typing, a pinned sheet and another page move it on their own)
            val sideF by besideClipSheet(state.inspecting && state.selected != null, sideWanted, clipWay)
            val gone = sideF
            androidx.compose.runtime.SideEffect { state.sideTransport = gone }
            val transportUnder = room != null && minOf(setH, fitHeight) + transportH.value > room + 8.dp + 1.dp
            val transportShown by androidx.compose.animation.core.animateFloatAsState(if (transportUnder) 0f else 1f, androidx.compose.animation.core.tween(160), label = "transportShown")
            val pictureH = shownH + (transportH.value + EDIT_ROW_H) * sideF
            TopArea(fill = false, side = side, sideShown = { sideF }, monitorMod = Modifier.fillMaxWidth()
                .layout { m, c ->
                    val p = m.measure(Constraints.fixed(c.maxWidth, c.constrainHeight((pictureH.toPx().roundToInt() + motion.monitorShift()).coerceAtLeast(0))))
                    layout(p.width, p.height) { p.place(0, 0) }
                }
                // (where it starts under the whole top bar, also while the bar steps aside)
                .onGloballyPositioned { c -> with(density) { (c.positionInRoot().y + motion.barPx - steppedHeight(motion.barPx, motion.fraction())).toDp() }.let { if (abs(it.value - monitorTop.value.value) > 0.5f) monitorTop.value = it } },
                // (collapsed from outside: its own height is still measured whole)
                transportMod = Modifier.collapseBy { sideF }.onSizeChanged { with(density) { it.height.toDp() }.let { h -> if (abs(h.value - transportH.value.value) > 0.5f) transportH.value = h } }
                    .graphicsLayer { alpha = transportShown }
                    .then(if (transportUnder) Modifier.pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
                    }.semantics { hideFromAccessibility() } else Modifier))
            val showDivider = sourceMedia == null && (if (motion.on) !motion.rowsGone else !state.typingInPanel) && !state.graphExpanded
            // (away for another reason than the keyboard, it is no part of Write's move)
            if (!showDivider && !motion.rowsGone) androidx.compose.runtime.SideEffect { motion.dividerPx = 0 }
            // (what the grip takes for the clip sheet is no part of Write's move: the pages don't know of it, see UnderGrip)
            val gripRest = with(density) { gripPx(0f) }
            if (showDivider) androidx.compose.runtime.key(shapeKey, onColor) { Box(Modifier.gripRoom { motion.fraction() }.stepAside({ motion.fraction() }) { motion.dividerPx = gripRest }) { MonitorHandle(
                sheet = { clipSheetThere(clipWay.value, page.value) },
                onDrag = { dy ->
                    draggingMonitor = true
                    fun next(h: androidx.compose.ui.unit.Dp) = (h.coerceIn(MIN_MONITOR_H, maxMonitorH) + with(density) { dy.toDp() }).coerceIn(MIN_MONITOR_H, maxMonitorH)
                    if (onColor) colorMonitorH = next(colorMonitorH ?: userMonitorH ?: defaultMonitorH)
                    else userMonitorH = next(userMonitorH ?: defaultMonitorH)
                },
                onEnd = {
                    draggingMonitor = false
                    if (onColor) colorMonitorH?.let { AppPrefs.setMonitorHeightFor(context, colorKey, it.value) }
                    else AppPrefs.setMonitorHeightFor(context, shapeKey, (userMonitorH ?: defaultMonitorH).value)
                },
                onReset = {
                    haptics.tick()
                    if (onColor) { colorMonitorH = null; AppPrefs.setMonitorHeightFor(context, colorKey, 0f) }
                    else { userMonitorH = null; AppPrefs.setMonitorHeightFor(context, shapeKey, 0f) }
                },
            ) } }
            CompositionLocalProvider(LocalMonitorDivider provides showDivider) {
                UnderGrip(Modifier.weight(1f).fillMaxWidth().testTag("pages"), more = {
                    if (!showDivider) 0 else motion.fraction().let { f ->
                        steppedHeight(gripPx(clipSheetThere(clipWay.value, page.value)), f) - steppedHeight(gripPx(0f), f)
                    }
                }) { Pages(Modifier.fillMaxSize()) }
            }
        }
        }

        // At the bottom: undo/redo and the dock (the actions for what is selected, or the page's tabs), with what is
        // selected named above. Hidden on the edit page while the source is open – the timeline is needed then.
        // In landscape it sits under the picture on the left.
        // hidden only while the source is shown: a source with no file yet (a ProRes clip still converting) leaves the
        // program monitor in view, and the bar with it
        val sourceShown = sourceMedia?.let { m -> controller?.let { c -> c.revision; c.uriOf(m.id) } } != null
        // (in portrait the clip sheet has undo and redo in its head: the bar steps aside for it, the sheet gets its room)
        val barButForClip by remember(sourceShown, landscape) { derivedStateOf {
            val tab = page.value.roundToInt()
            // The portrait gallery has its own controls down to the bottom
            // of the screen. The floating undo buttons covered Grab still.
            val gridOpen = tab == 1 && !state.simple && gs.grid && gs.active
            (!sourceShown || tab != 0) && (landscape || !gridOpen)
        } }
        val bottomBar by remember(sourceShown, landscape) { derivedStateOf {
            barButForClip && (landscape || !(state.inspecting && state.selected != null && page.value.roundToInt() == 0))
        } }
        // (it steps aside along the clip sheet's own way, for anything else on its own)
        val barOwnWay = panelWay(barButForClip)
        val barWay = remember(landscape, barOwnWay, clipWay) { derivedStateOf {
            if (landscape) barOwnWay.value else barBesidePanel(barOwnWay.value, clipWay.value, page.value)
        } }
        PanelSlide(
            bottomBar,
            way = barWay,
            fade = true,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(if (landscape) split else 1f),
        ) {
        Column(
            // (on Write's foot while its keyboard comes and goes: the phone's own bar can change height after it)
            Modifier.barFoot(motion, writeFoot, WindowInsets.navigationBars, EDIT_DOCK_SPACE)
                .padding(start = 8.dp, end = 8.dp, bottom = 12.dp).fillMaxWidth(),
        ) {
            // (in landscape the chip floats over the timeline instead: under the picture there is room for the dock
            // only, and the chip lay over the transport's frame buttons)
            if (!landscape) SelectionChip(state, { page.value }, withRow = true)
            // on the color page, while a node's tools show: undo and redo beside the tools' rail (which goes down to the
            // page's bottom), in line with the tool's main control
            val inTools by remember { derivedStateOf { page.value.roundToInt() == 1 && gs.active && !state.simple && colorDock.tools } }
            // (the room beside the rail and the pill's shape are one move)
            val toolsWay = panelWay(inTools)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(ToolRailWidth * toolsWay.value))
                UndoRedo(state, ::undo, ::redo, inPanel = inTools, way = toolsWay)
                Spacer(Modifier.width(8.dp))
                Dock(state, { page.value }, audioTabs(mix, audioTools != null, audioTools?.trackFx != null && !state.simple,
                    controller?.let { c -> c.revision; c.snapshot.sequence?.audio?.any { t -> t.afx.any { it.on } } } == true), Modifier.weight(1f),
                    colorDock = colorDock.takeIf { gs.active && !state.simple }, withRow = !landscape)
            }
        }
        }

        // (a Box: the chip keeps its own width, its cross right after the text)
        if (landscape && bottomBar) Box(
            Modifier.align(Alignment.BottomEnd).fillMaxWidth(1f - split).windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 8.dp, bottom = 12.dp),
        ) { SelectionChip(state, { page.value }) }

        // the color page's scope, floating over the whole screen (move it, size it by its corner; advanced mode)
        // (with the picture's tools: it is chosen and turned off there)
        if (!fullscreen && gs.active && controller != null && playback != null && !state.simple && gs.scopeKind > 0 && hasPicture(controller)) {
            val sc = colorClips().let { currentColorClip(it, state) }
            if (sc != null) Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (monitorCover.taking) 0f else 1f }) {
                FloatingScope(gs.pictureBounds, ScopePlace.aspectOf(gs.scopeKind)) { m -> Scopes(sc, state, gs, gs.scopeKind, lookOf(grade), m) }
            }
        }

        // Finger indicator for multi-finger gestures
        AnimatedVisibility(
            // (two only: three do nothing)
            visible = fingers == 2,
            enter = scaleIn(spring(0.4f, 500f)) + fadeIn(),
            exit = scaleOut() + fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Row(
                Modifier.clip(RoundedCornerShape(28.dp)).background(K.SurfaceHighest.copy(alpha = 0.85f)).padding(horizontal = 18.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(2) { Box(Modifier.size(14.dp).clip(RoundedCornerShape(7.dp)).background(K.Primary)) }
                Spacer(Modifier.width(4.dp))
                Text(
                    stringResource(R.string.app_gesture_two),
                    color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                )
            }
        }

        // a caption or a clip opened in its editor (tapped in the timeline while a sheet is open): the sheet makes way
        LaunchedEffect(state.inspecting, state.editingCaption) { if (state.inspecting || state.editingCaption) addSheet = null }
        followPersonFor?.let { id -> controller?.let { c -> FollowPersonSheet(state, c, id) { followPersonFor = null } } }
        CompositionLocalProvider(LocalPlacementHost provides onEdit) {
            when (addSheet) {
                AddAction.SOUND -> audioTools?.addSound?.let { add ->
                    // simple mode: Sounds, with the mockup's two switches under the list (ducking, a fade at the film's end)
                    val footer: (@Composable () -> Unit)? = if (state.simple) ({
                        // (simple mode's switch: only the ducking's own curves – one drawn by hand stays)
                        SimpleSoundSwitches(state, { ts, on, done -> controller?.simpleDucking(ts, on, done) ?: done() },
                            { ids, end, on -> controller?.fadeSoundsAtEnd(ids, end, on) ?: Result.success(0) })
                    }) else null
                    SoundFxSheet(onDismiss = { addSheet = null }, editor = state, speech = true, title = if (state.simple) stringResource(R.string.simple_sounds) else null, footer = footer,
                        inUse = { controller?.mediaInUse() ?: se.gendut.klipp.engine.MediaRefs.Inventory.UNKNOWN }) { file, name, secs -> add(file, name, secs); addSheet = null }
                }
                AddAction.VOICE -> VoiceSheet(voice, state) { addSheet = null }
                AddAction.TITLE -> TitleSheet(state) { addSheet = null }
                AddAction.CAPTIONS -> CaptionsSheet(state) { addSheet = null }
                AddAction.FILTER -> DockSheet("simpleFilter", { addSheet = null }, low = true,
                    placement = Placement(state, PanelTask.FILTER), overTimeline = true, timelineLeft = state.timelineLeftPx) { close ->
                    SheetHeader(stringResource(R.string.simple_filter)) { close() }
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        SimpleColorPage(state, gs, colorClips(), timelineLook = !lookOf(grade).isNeutral,
                            onImportLut = { cb -> pickLut(cb) })
                    }
                }
                else -> {}
            }
        }

        if (controller != null && sourcePlayback != null) {
            MediaSheet(mediaOpen, remember(controller) { controllerLibrary(controller) }, ::openImport, onOpen = { openSource(it) },
                onClose = { mediaOpen = false }, onOpenText = { openSource(it, text = true) }, fresh = freshMedia)
            ExportOverlay(exportJob?.takeIf { it.active }?.percent, mixing = exportJob?.takeIf { it.active }?.mixing, checking = exportJob?.takeIf { it.active }?.checking, film = exportJob?.takeIf { it.active }?.film) { se.gendut.klipp.engine.ExportJobs.cancel(se.gendut.klipp.engine.ExportJobs.Reason.USER) }
        }

        } // end of the editor (not full screen)

        if (confirmNew) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { confirmNew = false },
                title = { Text(stringResource(R.string.app_new_project_title)) },
                text = { androidx.compose.foundation.layout.Column { Text(stringResource(R.string.app_new_project_text))
                    // a message (an action refused, an error) shows in the dialog, not behind it
                    MessageHost(inline = true)
                } },
                confirmButton = { FlatTextButton(onClick = { confirmNew = false; controller?.newProject() }) { Text(stringResource(R.string.app_new_project)) } },
                dismissButton = { FlatTextButton(onClick = { confirmNew = false }) { Text(stringResource(R.string.app_cancel)) } },
                containerColor = K.SurfaceHigh,
            )
        }

        // APV files this phone has no decoder for (imported, or in an opened project or package): a playable copy made
        // on the phone (HEVC, 10-bit where the encoder takes it; the original stays as it is) – or skipped
        val apvAsk = se.gendut.klipp.engine.ProRes.apvAsk
        if (apvAsk.isNotEmpty() && controller != null) {
            val keys = apvAsk.keys.toList()
            val skip = { se.gendut.klipp.engine.ProRes.skipApv(keys) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = skip,
                title = { Text(stringResource(R.string.apv_ask_title)) },
                text = { androidx.compose.foundation.layout.Column {
                    Text(androidx.compose.ui.res.pluralStringResource(R.plurals.apv_ask_text, keys.size, apvAsk.values.joinToString(", "), keys.size))
                    MessageHost(inline = true)
                } },
                confirmButton = { FlatTextButton(onClick = { se.gendut.klipp.engine.ProRes.acceptApv(context, keys) }, modifier = Modifier.testTag("apvCopy")) { Text(stringResource(R.string.apv_ask_copy)) } },
                dismissButton = { FlatTextButton(onClick = skip, modifier = Modifier.testTag("apvSkip")) { Text(stringResource(R.string.apv_ask_skip)) } },
                containerColor = K.SurfaceHigh,
            )
        }

        // another project is being opened: no touches on the one still shown (see ProjectController.switching)
        if (controller != null && controller.switching > 0) Box(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        })

        // the projects page slides in over everything
        if (controller != null) {
            PanelSlide(showProjects, share = 0.25f, fade = true) {
                val backend = remember(controller) { controllerProjects(controller) }
                // the system back closes the page (it left the app)
                androidx.activity.compose.BackHandler { showProjects = false }
                ProjectsScreen(backend, onSettings = { showAppSettings = true }) { showProjects = false }
            }
            PackageFailedDialog(remember(controller) { controllerProjects(controller) })
            if (showSettings) {
                val opened = controller.snapshotEpoch
                val q = controller.snapshot.sequence
                // the matte, applied with Save
                var matte by remember { mutableStateOf(se.gendut.klipp.engine.ProjectMatte.value) }
                // the clips' largest picture, for the cinema formats (read from the files, off the main thread)
                val source by androidx.compose.runtime.produceState<Pair<Int, Int>?>(null, controller.revision) { value = controller.largestSource() }
                ProjectSettingsDialog(
                    controller.currentName, q?.width ?: 1920, q?.height ?: 1080, controller.snapshot.fps, q?.sampleRate ?: 48000,
                    onDismiss = { showSettings = false },
                    source = source,
                    fill = se.gendut.klipp.engine.ProjectFit.fill,
                    extra = {
                        MatteSection(matte, state.playhead) { matte = it }
                        PresetRow(stringResource(R.string.app_render_timeline), stringResource(R.string.app_render_timeline_hint), false) {
                            showSettings = false; se.gendut.klipp.engine.RenderCache.halted = false; se.gendut.klipp.engine.RenderCache.renderRange = null; se.gendut.klipp.engine.RenderCache.renderAll = true
                        }
                        // (rendering automatically and deleting renders apply to every project: they are in the app's settings)
                        PresetRow(stringResource(R.string.app_app_settings), stringResource(R.string.app_render_defaults_hint), false) { showSettings = false; showAppSettings = true }
                    },
                ) { n, w, h, f, sr, fill ->
                    // A dialog lives above the switch blocker. Reject late clicks before changing even the side file.
                    if (controller.switching != 0 || controller.projectEpoch != opened || controller.snapshotEpoch != opened) return@ProjectSettingsDialog
                    showSettings = false
                    // (the matte is a step to undo, like the look it is part of: it was set and saved with none)
                    val matteWas = se.gendut.klipp.engine.ProjectMatte.value
                    if (matte != matteWas) {
                        val matteNow = matte
                        se.gendut.klipp.engine.ProjectMatte.value = matteNow; controller.requestSave()
                        state.recordSide(Str.t(R.string.matte_title), { se.gendut.klipp.engine.ProjectMatte.value = matteWas; controller.requestSave() },
                            { se.gendut.klipp.engine.ProjectMatte.value = matteNow; controller.requestSave() })
                    }
                    if (n != controller.currentName) controller.renameProject(controller.currentId, n)
                    // the clips follow the project's Fill / Fit: on a new frame, or when the setting changes (a setting kept for clips added
                    // later too)
                    // (the setting itself is undone and redone with the step that changes the clips' scales, see fitStep)
                    val fitWas = se.gendut.klipp.engine.ProjectFit.fill
                    val fitChanged = fill != fitWas
                    if (fitChanged) { se.gendut.klipp.engine.ProjectFit.fill = fill; controller.requestSave() }
                    if (q == null || w != q.width || h != q.height || kotlin.math.abs(f - controller.snapshot.fps) > 0.001 || sr != q.sampleRate)
                        controller.setSequenceSettings(w, h, f, sr, fill = fill, fitWas = fitWas.takeIf { fitChanged })
                    else if (fitChanged) controller.refitToFrame(fill, fitWas)
                }
            }
        }

        // settings slide in over everything (even without an engine)
        PanelSlide(showAppSettings, share = 0.25f, fade = true) {
            androidx.activity.compose.BackHandler { showAppSettings = false }
            SettingsScreen(
                onClose = { showAppSettings = false },
                simple = state.simple,
                onMode = { on -> state.switchMode(on); toaster.show(Str.t(if (on) R.string.simple_mode_on else R.string.simple_mode_off)) },
                onCenterDefault = { state.centerPlayhead = it },
                onMagnetDefault = { state.magnet = it },
                onMagnetic = { state.magnetic = it; state.selectedGap = null; if (!it && tool == Tool.POSITION) tool = Tool.SELECT },
                experimental = state.experimental,
                // on: the choices made before come back; off: advanced mode on tracks (the choices are kept)
                onExperimental = { on ->
                    state.experimental = on
                    state.switchMode(AppPrefs.simpleMode(context), keep = false)
                    state.magnetic = AppPrefs.magneticTimeline(context)
                    state.selectedGap = null
                    if (!state.magnetic && tool == Tool.POSITION) tool = Tool.SELECT
                },
            )
        }

        PanelSlide(videoPicker, share = 0.25f, fade = true) {
            androidx.activity.compose.BackHandler { videoPicker = false }
            VideoPickerScreen(
                onImport = { uris ->
                    videoPicker = false
                    pick(uris, pickTarget)
                },
                onFilesApp = {
                    filesTarget = pickTarget
                    if (picker.openPicker(videoRequest(), toaster)) videoPicker = false else filesTarget = null
                },
                onClose = { videoPicker = false },
            )
        }

        // a fresh install's first start: which mode (over everything; skipped = advanced)
        if (askMode) ModeChooser(
            onPick = { on, magnetic ->
                AppPrefs.setSimpleMode(context, on); state.switchMode(on)
                magnetic?.let { AppPrefs.setMagneticTimeline(context, it); state.magnetic = it }
                askMode = false; haptics.confirm()
            },
            onSkip = { AppPrefs.skipModeAsk(context); askMode = false },
        )

        // the MotionCam develops' progress: a strip that doesn't block – it takes no touches, and the clips already in can
        // be edited (a develop from the RAW settings, and quick develops' full ones, show here too)
        (mcrawProgress ?: se.gendut.klipp.engine.McrawStore.working?.let { stringResource(R.string.mcraw_status, it) })?.let { text ->
            ProgressStrip(text, "mcraw:progress")
        }
        // one file on its way in: said when it takes a moment (a big picture, a check that reads far into the file)
        var slowImport by remember { mutableStateOf(false) }
        LaunchedEffect(importingOne) { slowImport = false; if (importingOne) { kotlinx.coroutines.delay(400); slowImport = true } }
        if (slowImport && mcrawProgress == null) ProgressStrip(stringResource(R.string.medialibrary_importing), "import:progress")
        // a save that failed: the work is in memory only – said for as long as it lasts, with Try again (F03)
        controller?.saveProblem?.let { why ->
            SaveProblemBanner(why, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 96.dp, start = 12.dp, end = 12.dp)) {
                controller.retrySave()
            }
        }
        MessageHost(Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 70.dp), toaster = toaster, layer = 0)
    }
    }
}

/** What goes on in the background, at the top of the screen: it takes no touches. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.ProgressStrip(text: String, tag: String) {
    Text(text, color = K.OnSurface, fontSize = 13.sp, maxLines = 2,
        modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 80.dp, start = 16.dp, end = 16.dp)
            .clip(RoundedCornerShape(12.dp)).background(K.SurfaceHigh.copy(alpha = 0.92f)).padding(horizontal = 14.dp, vertical = 8.dp)
            .testTag(tag))
}

/** Unsaved work ([why] the last save failed), with Try again – shown until a save succeeds. */
@Composable
internal fun SaveProblemBanner(why: String, modifier: Modifier = Modifier, onRetry: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(14.dp)).background(K.SurfaceHighest).border(1.dp, K.Error, RoundedCornerShape(14.dp)).padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp).testTag("saveProblem"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.app_unsaved_changes), color = K.Error, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(why, color = K.OnSurface, fontSize = 12.sp, maxLines = 2)
        }
        FlatTextButton(onClick = onRetry, modifier = Modifier.testTag("saveProblem:retry")) { Text(stringResource(R.string.realmode_mix_retry), color = K.OnSurface) }
    }
}

@Composable
fun RoundIcon(
    icon: ImageVector, desc: String, enabled: Boolean = true, tint: Color = K.OnSurface, modifier: Modifier = Modifier,
    /** The key click on a press; off where the action gives its own (it may end in a refusal instead). */
    haptic: Boolean = true,
    /** The long-press help's tag (see [HelpTexts]); null = none. */
    helpTag: String? = null,
    label: String? = null,
    onClick: () -> Unit,
) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val alpha by animateFloatAsState(if (enabled) 1f else 0.35f, label = "a")
    Box(
        modifier.size(48.dp).pressPop(src, 0.8f).graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(24.dp))
            .combinedClickable(enabled = enabled, interactionSource = src, indication = null, onLongClick = longHelp(desc, HelpTexts.of(helpTag))) {
                if (haptic) haptics.press()
                onClick()
            }
            // (a button that can't be pressed now still says what it is for)
            .then(if (enabled) Modifier else Modifier.helpOnLongPress(desc, HelpTexts.of(helpTag))),
        contentAlignment = Alignment.Center
    ) {
        if (label == null) Icon(icon, desc, tint = tint, modifier = Modifier.size(24.dp))
        else Box(Modifier.size(44.dp, 38.dp).background(K.SurfaceHighest, RoundedCornerShape(16.dp))
            .semantics { contentDescription = desc }, contentAlignment = Alignment.Center) {
            Text(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

/** Go to a typed time. */
@Composable
internal fun TimecodeDialog(now: Float, onDismiss: () -> Unit, onGo: (Float) -> Unit) {
    var text by remember { mutableStateOf("") }
    val parsed = parseTimecode(text, now)
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.app_go_to_time)) },
        text = { androidx.compose.foundation.layout.Column {
            Column {
                androidx.compose.material3.OutlinedTextField(
                    text, { text = it }, singleLine = true, placeholder = { Text(formatTc(now), fontFamily = FontFamily.Monospace) },
                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = Type.Mono, fontSize = 18.sp),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number, imeAction = androidx.compose.ui.text.input.ImeAction.Go),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { parsed?.let(onGo) }),
                    modifier = Modifier.focusRequester(focus).testTag("timecodeField"),
                )
                Spacer(Modifier.height(6.dp))
                Text(if (text.isNotBlank() && parsed != null) "→ " + formatTc(parsed) else stringResource(R.string.app_timecode_hint), color = K.OnSurfaceVar, fontSize = 12.sp)
            }
            // a message (an action refused, an error) shows in the dialog, not behind it
            MessageHost(inline = true)
        } },
        confirmButton = { FlatTextButton(onClick = { parsed?.let(onGo) }, enabled = parsed != null) { Text(stringResource(R.string.app_go)) } },
        dismissButton = { FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.app_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * Pre-render chip at the timeline: "Render" when there are heavy parts that aren't rendered (then everything plays from
 * finished files, without lag); during rendering, the progress – tap to cancel. It also says what is being prepared in
 * the background – proxies, node caches, freeze frames as video, sound put in time – and that a render waits for a proxy: after an import
 * of camera files that takes minutes, and the picture plays heavier until it is done.
 */
@Composable
internal fun RenderChip(modifier: Modifier, selection: ClosedFloatingPointRange<Double>? = null) {
    val haptics = rememberHaptics()
    val rc = se.gendut.klipp.engine.RenderCache
    val p = rc.progress
    val todo = rc.states.any { it.heavy && !it.ready }
    // clips selected with heavy parts under them: the chip renders just those ("Render selection")
    val selTodo = selection != null && rc.states.any { it.heavy && !it.ready && it.a < selection.endInclusive - 1e-6 && it.b > selection.start + 1e-6 }
    // background preparation: each file's progress (−1 = queued) averaged
    val prep = se.gendut.klipp.engine.Proxies.progress.values.toList() + se.gendut.klipp.engine.NodeCache.progress.values.toList() +
        se.gendut.klipp.engine.ProRes.progress.values.toList() + se.gendut.klipp.engine.AudioStreams.progress.values.toList() +
        List(se.gendut.klipp.engine.HoldVideos.busy) { -1 }
    val prepPct = if (prep.isEmpty()) 0 else prep.sumOf { it.coerceAtLeast(0) } / prep.size
    val preparing = prep.isNotEmpty()
    AnimatedVisibility(p != null || todo || preparing, modifier = modifier, enter = fadeIn() + scaleIn(initialScale = 0.8f), exit = fadeOut() + scaleOut(targetScale = 0.8f)) {
        val actionable = p != null || todo || rc.renderAll
        Row(
            // (as high as the ruler's row lets it be: it lies in that row, see Shell)
            Modifier.height(24.dp).clip(RoundedCornerShape(12.dp)).background(K.SurfaceHighest)
                .then(if (!actionable) Modifier else Modifier.clickable {
                    haptics.confirm()
                    if (p != null || rc.renderAll) { rc.renderAll = false; rc.renderRange = null; rc.halted = true }
                    else { rc.halted = false; rc.renderRange = if (selTodo) selection else null; rc.renderAll = true }
                })
                .padding(horizontal = 9.dp).testTag("renderChip"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Ic.Bolt, null, tint = if (p != null) K.Primary else K.OnSurface, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(3.dp))
            FixedRowText(11f, 15f) { size -> Text(
                when {
                    rc.waitingForDevelop -> stringResource(R.string.mcraw_waiting_develops)
                    rc.waitingForProxy -> stringResource(R.string.app_waiting_proxies)
                    p != null -> stringResource(R.string.app_rendering_progress, (p * 100).toInt())
                    rc.renderAll -> stringResource(R.string.app_waiting)
                    selTodo -> stringResource(R.string.app_render_selection)
                    todo -> stringResource(R.string.app_render)
                    else -> pluralStringResource(R.plurals.app_preparing, prep.size, prep.size, prepPct)
                },
                color = K.OnSurface, fontSize = size, fontWeight = FontWeight.Bold, maxLines = 1,
            ) }
        }
    }
}

/**
 * The color labels in a row (plus none): the current one ringed, and kept in view where the row scrolls. Each is
 * pressed over 44 dp, though the dot is smaller.
 */
@Composable
internal fun LabelPicker(current: ClipLabel?, onPick: (ClipLabel?) -> Unit) {
    val none = stringResource(R.string.app_label_none)
    Box(
        Modifier.inViewWhen(current == null).size(44.dp).clip(CircleShape)
            // (a dot has no text: its name and whether it is the chosen one are said)
            .clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { onPick(null) }
            .semantics { contentDescription = none; selected = current == null }.testTag("label:none"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(34.dp).border(if (current == null) 2.5.dp else 1.5.dp, if (current == null) K.OnSurface else K.Outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(18.dp, 2.dp).graphicsLayer { rotationZ = -45f }.background(K.Outline)) }
    }
    for (l in ClipLabel.entries) {
        val name = stringResource(l.title)
        Box(
            Modifier.inViewWhen(l == current).size(44.dp).clip(CircleShape)
                .clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { onPick(l) }
                .semantics { contentDescription = name; selected = l == current }.testTag("label:${l.name}"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(34.dp)
                    .then(if (l == current) Modifier.border(2.5.dp, K.OnSurface, CircleShape).padding(5.dp) else Modifier.padding(3.dp))
                    .clip(CircleShape).background(l.color)
            )
        }
    }
}


/** The least width of the timeline's column while a sheet lies over it (a phone held sideways): the sheet's rows need it. */
internal val SHEET_OVER_TIMELINE_MIN = 340.dp
/** The grip between the picture and the timeline in landscape: drag sideways; double tap = back to the default. */
@Composable
private fun SplitHandle(onDrag: (Float) -> Unit, onEnd: () -> Unit, onReset: () -> Unit) {
    // (the gestures stay while the handle does: they call the latest lambdas, which know the row's width now)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    val reset by rememberUpdatedState(onReset)
    val label = stringResource(R.string.app_split_handle)
    Box(
        Modifier.width(14.dp).fillMaxHeight()
            .pointerInput(Unit) { detectHorizontalDragGestures(onDragEnd = { end() }) { ch, dx -> ch.consume(); drag(dx) } }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { reset() }) }
            .semantics { contentDescription = label }
            .testTag("splitHandle"),
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(4.dp, 40.dp).clip(RoundedCornerShape(2.dp)).background(K.OutlineVar)) }
}

/** The grip's height (px), the clip sheet having come [sheet] (0..1) of its way: 14 dp without it, 28 dp over it. */
internal fun androidx.compose.ui.unit.Density.gripPx(sheet: Float): Int = between(14.dp.roundToPx(), 28.dp.roundToPx(), sheet)

/**
 * The grip's room in the editor's column: always the low grip's, stepped aside as far as [gone]. What the grip is higher
 * than that with the clip sheet reaches down below its room, seen and touched there, where [UnderGrip] makes way for it.
 * Outside [stepAside], whose clip is then the whole grip's.
 */
internal fun Modifier.gripRoom(gone: () -> Float): Modifier = layout { m, c ->
    val p = m.measure(c)
    layout(p.width, steppedHeight(gripPx(0f), gone())) { p.place(0, 0) }
}

/**
 * What lies under the grip: always as high as with the low grip, which is all the room the grip takes ([gripRoom]). While
 * the grip is [more] px higher than that, [content] is only placed lower, its foot out of sight under the page's – measured
 * with every frame of the clip sheet's way, the timeline and the sheet took longer than a frame. What must be seen whole
 * over the foot leaves that room: [aboveGripFoot]. [more] is read as it is placed, never as it is measured: read there, the
 * pages were measured for the new grip in the old room, and then once more. (A box of its own: the pages compose anew each
 * time they are themselves laid out.)
 */
@Composable
internal fun UnderGrip(modifier: Modifier, more: androidx.compose.ui.unit.Density.() -> Int, content: @Composable () -> Unit) {
    Box(
        modifier
            // (cut at the foot alone: the loupe and the captions' panel reach up over the page, see Pages)
            .drawWithContent { clipRect(top = -FAR_UP) { this@drawWithContent.drawContent() } }
            .layout { m, c ->
                val p = m.measure(c)
                layout(p.width, p.height) { p.place(0, more()) }
            },
        propagateMinConstraints = true,
    ) { content() }
}
/** Higher (px) than any window. */
private const val FAR_UP = 100_000f

/** The clip sheet's content in [UnderGrip]: it ends where the page is seen to end with the high grip, from the first frame. */
internal fun Modifier.aboveGripFoot(): Modifier = layout { m, c ->
    val h = (c.maxHeight - (gripPx(1f) - gripPx(0f))).coerceAtLeast(0)
    val p = m.measure(c.copy(minHeight = h, maxHeight = h))
    layout(p.width, c.maxHeight) { p.place(0, 0) }
}

/**
 * The grip under the transport: drag to make the picture taller or shorter; double tap = back to the project's shape.
 * [sheet]: how far (0..1) the clip sheet has come, where the grip is higher. Read in layout only: what lies under the grip
 * moves with the sheet, and nothing is composed for it, nor measured (see [UnderGrip]).
 */
@Composable
internal fun MonitorHandle(sheet: () -> Float, onDrag: (Float) -> Unit, onEnd: () -> Unit, onReset: () -> Unit) {
    // (the gestures stay while the handle does: they call the latest lambdas – the shape the height is kept for changes
    // with the project)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    val reset by rememberUpdatedState(onReset)
    Box(
        Modifier.fillMaxWidth()
            .layout { m, c ->
                val h = c.constrainHeight(gripPx(sheet()))
                val p = m.measure(c.copy(minHeight = h, maxHeight = h))
                layout(p.width, h) { p.place(0, 0) }
            }
            .pointerInput(Unit) { detectVerticalDragGestures(onDragEnd = { end() }, onDragCancel = { end() }) { ch, dy -> ch.consume(); drag(dy) } }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { reset() }) }
            .testTag("monitorHandle"),
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(40.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(K.OutlineVar)) }
}


/** The master fader (0..1, where it is going) and the normalization (dB, and its raise past the peaks with the limiter) as values (for the undo history). */
data class MasterValues(val fader: Float, val norm: Float, val boost: Float = 0f) {
    companion object {
        fun of(m: AudioMix) = MasterValues(m.gains[AudioMix.MASTER].targetValue, m.normDb, m.normBoostDb)
    }
}

/** The timeline look as values (for the undo history). */
data class LookValues(val exposure: Float, val contrast: Float, val temp: Float, val tint: Float, val sat: Float, val lut: String?, val lutMix: Float, val tetra: Boolean) {
    suspend fun applyTo(g: ColorGrade) {
        g.exposure.snapTo(exposure); g.contrast.snapTo(contrast); g.temp.snapTo(temp); g.tint.snapTo(tint); g.sat.snapTo(sat)
        g.lutName = lut; g.lutMix.snapTo(lutMix); g.tetra = tetra
    }

    companion object {
        fun of(g: ColorGrade) = LookValues(g.exposure.value, g.contrast.value, g.temp.value, g.tint.value, g.sat.value, g.lutName, g.lutMix.value, g.tetra)
    }
}

/**
 * The grades of the clips the export renders (the sequence's enabled video clips). The project also keeps the grades of
 * deleted clips (for undo) and of its other sequences – those must not decide what the export can be: one of them
 * without OpenDRT kept HLG greyed out for good, and one with any grade blocked keeping HDR.
 */
/**
 * What the HLG export makes of the seen clips (see hlgInputs). [sdr]: the grades of those that don't go in as HDR – SDR
 * clips, those whose grade ends in OpenDRT and HDR clips tone mapped to SDR before their grade; [hdrIn]: some HDR clip
 * keeps its HDR range (HlgRoute.keepsHdr); [toneMapped]: HDR clips tone mapped to SDR before their grade
 * (HlgRoute.TONE_MAPPED), [eightBit]: because the chain is 8-bit (floating point off) rather than for their nodes.
 */
/** What the export dialog shows about the clips' HDR (see exportHdrFacts); [key]: the state it was worked out for. */
data class ExportHdrFacts(
    val key: Any, val anyHdr: Boolean, val stills: Boolean, val sdrVideo: List<String>, val hlgIn: HlgInputs, val hdrPq: Boolean,
    /** Seen clips whose HDR can't be told (the export stops on them, see CompositionBuilder.hdrUnknownNames). */
    val unknown: List<String>,
    val wideInputs: HlgInputs? = null,
    val filmInputs: HlgInputs? = null, val bothInputs: HlgInputs? = null,
)

/**
 * Blocking (probes every file, as the export does). The clips' HDR facts for the export dialog – by the export's own
 * functions, so the dialog and the export decide alike.
 */
fun exportHdrFacts(
    context: android.content.Context, s: se.gendut.klipp.engine.Snapshot, grades: Map<Long, se.gendut.klipp.engine.ClipGrade>, key: Any,
    uriOf: (Long) -> android.net.Uri?,
): ExportHdrFacts {
    val cb = se.gendut.klipp.engine.CompositionBuilder
    val anyHdr = cb.anyHdr(context, s, probe = true, uriOf = uriOf)
    val unknown = cb.hdrUnknownNames(context, s, uriOf)
    val stills = anyHdr && cb.anyStills(s, uriOf)
    val sdrVideo = if (!anyHdr) emptyList() else cb.sdrVideoNames(context, s, probe = true, uriOf = uriOf)
    val hlgIn = if (!anyHdr) HlgInputs(gradesInUse(s, grades), false) else hlgInputs(context, s, grades, uriOf)
    val hdrPq = anyHdr && se.gendut.klipp.engine.HdrKeep.keepsPq(context, s, uriOf)
    // Resolve both choices off the UI thread, using the same cached source probes.
    val wideInputs = if (hlgIn.affected.any { it.reason == HlgLimit.HSL || it.reason == HlgLimit.LUT })
        hlgInputs(context, s, grades, uriOf, wideGrade = true).takeIf { it.toneMapped < hlgIn.toneMapped }
    else null
    // A LUT can be the first restriction even when a film follows it.
    val filmInputs = if (hlgIn.toneMapped > 0 && hlgIn.sdr.any { g -> g.chain.any { !it.isNeutral && it.film != null } })
        hlgInputs(context, s, grades, uriOf, wideFilm = true).takeIf { it.toneMapped < hlgIn.toneMapped }
    else null
    val bothInputs = if (wideInputs != null && filmInputs != null)
        hlgInputs(context, s, grades, uriOf, wideGrade = true, wideFilm = true)
    else null
    // Log is chosen on the first print of an SDR-tagged video. The native
    // HDR switches do not change this path, even in a mixed timeline.
    val hasLog = s.visibleVideo().sequence?.video.orEmpty().any { track ->
        track.clips.any clip@{ c ->
            if (!c.enabled || c.text != null) return@clip false
            val grade = grades[c.id] ?: return@clip false
            val print = grade.chain.firstOrNull { !it.isNeutral && it.film?.effectsOnly == false }?.film
                ?: return@clip false
            if (print.input == se.gendut.klipp.engine.OpenDrt.Input.REC709.key || grade.hlgReady) return@clip false
            val uri = uriOf(c.item) ?: return@clip false
            !se.gendut.klipp.engine.Stills.isStillFile(uri) && se.gendut.klipp.engine.Perf.cachedHdr(uri) == false
        }
    }
    val logStatus = when {
        !hasLog -> null
        !androidx.media3.effect.KlippPrecision.highPrecision -> R.string.hlg_log_depth
        se.gendut.klipp.engine.FilmGl.knownColorOnlyFallback -> R.string.hlg_log_fallback
        else -> R.string.hlg_log_active
    }
    fun HlgInputs.withLog() = if (logStatus == null) this else copy(logStatus = logStatus)
    return ExportHdrFacts(key, anyHdr, stills, sdrVideo, hlgIn.withLog(), hdrPq, unknown,
        wideInputs?.withLog(), filmInputs?.withLog(), bothInputs?.withLog())
}

/** A timeline occurrence, since two edits of one file can have different grades. */
data class HlgAffected(val id: Long, val name: String, val start: Double, val reason: HlgLimit)

data class HlgInputs(
    val sdr: List<se.gendut.klipp.engine.ClipGrade>, val hdrIn: Boolean,
    val affected: List<HlgAffected> = emptyList(),
    val logStatus: Int? = null,
) {
    val toneMapped = affected.count { it.reason != HlgLimit.BEFORE_DRT }
    val hdrBeforeDrt = toneMapped < affected.size
    val eightBit = affected.any { it.reason == HlgLimit.DEPTH }

    fun note(): String? {
        // A Log print has its own status. Keep warnings for other
        // grades, including when a native HDR shot is also present.
        val otherGrades = if (logStatus == null) sdr else sdr.filterNot { g ->
            val print = g.chain.firstOrNull { !it.isNeutral && it.film?.effectsOnly == false }?.film
            !g.hlgReady && print != null && print.input != se.gendut.klipp.engine.OpenDrt.Input.REC709.key
        }
        val filmNote = hlgSdrNote(otherGrades, hdrIn || logStatus == R.string.hlg_log_active)
            .takeUnless { logStatus != null && otherGrades.none { g -> g.chain.any { !it.isNeutral } } }
        val notes = listOfNotNull(filmNote, hlgToneMappedNote(this),
            if (hdrBeforeDrt) Str.t(R.string.app_hlg_hdr_before_drt) else null)
            .joinToString(" ") { if (it.endsWith(".")) it else "$it." }.ifBlank { null }
        return listOfNotNull(logStatus?.let { Str.t(it) }, notes).joinToString("\n").ifBlank { null }
    }
}

/**
 * Blocking (probes, cached). What the HLG export makes of the enabled video clips on seen tracks – by the same rule the
 * render goes by (HlgRoute: an HDR clip ungraded goes in as its signal, graded on SDR values made from it and back where
 * the chain keeps what is above SDR white, otherwise tone mapped to SDR before its grade). See hlgSdrNote, hlgToneMappedNote.
 */
fun hlgInputs(context: android.content.Context, s: se.gendut.klipp.engine.Snapshot, grades: Map<Long, se.gendut.klipp.engine.ClipGrade>, uriOf: (Long) -> android.net.Uri?, wideGrade: Boolean = false, wideFilm: Boolean = false): HlgInputs {
    val clips = s.sequence?.seenVideo().orEmpty().flatMap { it.clips }.filter { it.enabled }
    val hdr = HashMap<android.net.Uri, Boolean>()
    // (the same answer the render and the receipt use: Perf.isHdr – see there)
    fun isHdr(item: Long) = uriOf(item)?.let { u -> hdr.getOrPut(u) { runCatching { se.gendut.klipp.engine.Perf.isHdr(context, u) == true }.getOrDefault(false) } } == true
    val float = androidx.media3.effect.KlippPrecision.highPrecision
    var hdrIn = false
    val affected = mutableListOf<HlgAffected>()
    val sdr = clips.mapNotNull { c ->
        val g = grades[c.id]
        val route = se.gendut.klipp.engine.HlgRoute.of(g, float, wideGrade, wideFilm)
        val hdrClip = c.text == null && isHdr(c.item)
        if (hdrClip && !route.keepsHdr) {
            val reason = when {
                route == se.gendut.klipp.engine.HlgRoute.OWN -> HlgLimit.BEFORE_DRT
                !float -> HlgLimit.DEPTH
                else -> checkNotNull(se.gendut.klipp.engine.HlgRoute.firstLimit(checkNotNull(g), wideGrade, wideFilm))
            }
            affected += HlgAffected(c.id, c.name, c.start, reason)
        }
        val asHdr = hdrClip && route.keepsHdr
        if (asHdr) hdrIn = true
        if (asHdr) null else g
    }
    return HlgInputs(sdr, hdrIn, affected.sortedBy { it.start })
}

/**
 * The HLG note's part for HDR clips tone mapped to SDR before their grade (null: none) – planned, said before the export
 * as the receipt says it after: the file is still HLG.
 */
fun hlgToneMappedNote(n: HlgInputs): String? {
    if (n.toneMapped <= 0) return null
    val why = Str.t(if (n.eightBit) R.string.app_hlg_tm_8bit else R.string.app_hlg_tm_nodes)
    return Str.p(R.plurals.app_hlg_tone_mapped, n.toneMapped, n.toneMapped, why)
}

fun gradesInUse(s: se.gendut.klipp.engine.Snapshot, grades: Map<Long, se.gendut.klipp.engine.ClipGrade>): List<se.gendut.klipp.engine.ClipGrade> =
    s.sequence?.seenVideo().orEmpty().flatMap { it.clips }.filter { it.enabled }.mapNotNull { grades[it.id] }

/**
 * HLG can be made: the phone has an HDR encoder and the timeline has no look (it would work on the HLG code values).
 * OpenDRT can render HLG directly. HlgRoute handles HDR video, SdrHlg.Video expands SDR video,
 * and titles and captions use BT.2408 reference white.
 */
fun hlgReadyOf(grades: Collection<se.gendut.klipp.engine.ClipGrade>, look: se.gendut.klipp.engine.Look): Boolean =
    hlgWhyNot(grades, look) == null

/** Why HLG can't be made (null = it can) – shown under the export's color choices. */
@Suppress("UNUSED_PARAMETER")
fun hlgWhyNot(grades: Collection<se.gendut.klipp.engine.ClipGrade>, look: se.gendut.klipp.engine.Look): String? {
    if (!se.gendut.klipp.engine.EncoderCaps.hlgSupported) return Str.t(R.string.app_hlg_no_encoder)
    if (!look.isNeutral) return Str.t(R.string.app_hlg_look)
    return null
}

/**
 * What an HLG export makes of the grades (null = every graded clip is rendered in HLG by its OpenDRT): no clip ends in
 * OpenDRT and no HDR clip goes in as HDR (all of it is SDR in an HLG file), or how many graded clips are converted from
 * SDR and why, for one of them. [grades]: those of the clips that don't go in as HDR (see hlgInputs); [hdrIn]: some
 * HDR clip goes in as HDR without OpenDRT – ungraded, or graded on SDR values made from its signal and back.
 */
fun hlgSdrNote(grades: Collection<se.gendut.klipp.engine.ClipGrade>, hdrIn: Boolean = false): String? {
    val graded = grades.filter { g -> g.chain.any { !it.isNeutral } }
    val bad = graded.filter { !it.hlgReady }
    if (bad.isNotEmpty() && bad.all { g ->
            g.chain.any { !it.isNeutral && it.film?.effectsOnly == false &&
                (!hdrIn || it.film.input == se.gendut.klipp.engine.OpenDrt.Input.REC709.key) }
        }) return Str.t(R.string.app_hlg_film_print)
    if (graded.none { it.hlgReady } && !hdrIn) return Str.t(R.string.app_hlg_none_graded)
    if (bad.isEmpty()) return null
    val g = bad.first()
    val last = g.chain.last { !it.isNeutral }
    val why = when {
        last.drt == null -> Str.t(R.string.app_hlg_no_drt, last.label.ifBlank { Str.t(R.string.app_hlg_node_n, g.chain.indexOf(last) + 1) })
        last.film != null -> Str.t(R.string.app_hlg_film)
        last.hasKey -> Str.t(R.string.app_hlg_key)
        else -> Str.t(R.string.app_hlg_mix)
    }
    return Str.p(R.plurals.app_hlg_bad, bad.size, bad.size, why)
}

fun lookOf(g: ColorGrade) = se.gendut.klipp.engine.Look(
    g.exposure.value, g.contrast.value, g.temp.value, g.tint.value, g.sat.value,
    // (the store's revision read too: a file imported under the look's name changes no value here, and the player's look,
    // the monitor and the screen's LUT cache – which compare the table they hold – went on with the old one)
    lut = g.lutName?.let { se.gendut.klipp.engine.LutStore.revision; se.gendut.klipp.engine.LutStore.get(it) }, lutMix = g.lutMix.value, tetra = g.tetra,
)

fun gradeToJson(g: ColorGrade, m: AudioMix): org.json.JSONObject = org.json.JSONObject()
    .put("exposure", g.exposure.value.toDouble()).put("contrast", g.contrast.value.toDouble())
    .put("temp", g.temp.value.toDouble()).put("tint", g.tint.value.toDouble()).put("sat", g.sat.value.toDouble())
    .put("lut", g.lutName ?: org.json.JSONObject.NULL).put("lutMix", g.lutMix.value.toDouble()).put("tetra", g.tetra)
    .put("master", m.gains[AudioMix.MASTER].targetValue.toDouble()).put("norm", m.normDb.toDouble())
    .put("normBoost", m.normBoostDb.toDouble()).put("normTarget", m.normTarget.toDouble())

// A JSON number may fit in Double but overflow the Float used for playback and editing.
private fun org.json.JSONObject.projectFloat(key: String, default: Float): Float =
    optDouble(key, default.toDouble()).toFloat().let { if (it.isFinite()) it else default }

// normalizeDb writes only this range. An outlier could overflow the gain at playback.
private fun org.json.JSONObject.projectNorm(): Float =
    projectFloat("norm", 0f).takeIf { it in -40f..40f } ?: 0f

suspend fun gradeFromJson(o: org.json.JSONObject, g: ColorGrade, m: AudioMix) {
    g.exposure.snapTo(o.projectFloat("exposure", 0.0f)); g.contrast.snapTo(o.projectFloat("contrast", 0.0f))
    g.temp.snapTo(o.projectFloat("temp", 0.0f)); g.tint.snapTo(o.projectFloat("tint", 0.0f))
    g.sat.snapTo(o.projectFloat("sat", 0.0f))
    // a LUT that isn't here (deleted, or a project from another phone) keeps its name: it renders without it, and the
    // next save doesn't erase it from the project – it is there again once the LUT is
    g.lutName = if (o.isNull("lut")) null else o.optString("lut").ifBlank { null }
    g.lutMix.snapTo(o.projectFloat("lutMix", 1.0f)); g.tetra = o.optBoolean("tetra", true)
    m.gains[AudioMix.MASTER].snapTo(o.projectFloat("master", 0.75f))
    m.normDb = o.projectNorm()
    m.normBoostDb = boostFromJson(o)
    m.normTarget = o.optDouble("normTarget", -14.0).toFloat().let { if (it.isNaN() || it > 0f || it < -40f) -14f else it }
}

/** The normalization's raise past the peaks (dB, with the mix's limiter) as saved; 0 when none (or not a number). */
fun boostFromJson(o: org.json.JSONObject): Float = o.projectFloat("normBoost", 0f).coerceIn(0f, 30f)

/** Master: the fader's gain (where it is going – it springs after the finger) × the normalization (dB, from the loudness measurement). */
fun mixMaster(m: AudioMix): Float = mixMaster(m, m.normDb)

/** The master with the normalization [norm] (dB) in place of the mix's own (a normalization being worked out). */
fun mixMaster(m: AudioMix, norm: Float): Float = masterOf(m.gains[AudioMix.MASTER].targetValue) * Math.pow(10.0, norm / 20.0).toFloat()
private fun masterOf(v: Float): Float = if (v < 0.001f) 0f else (v / 0.75f).let { it * it }.coerceIn(0f, 4f)

/** The same look and master that [gradeFromJson] + [lookOf] give – directly, so the first playback is built with them. */
fun lookFromJson(o: org.json.JSONObject): se.gendut.klipp.engine.Look {
    val lutName = if (o.isNull("lut")) null else o.optString("lut").takeIf { se.gendut.klipp.engine.LutStore.get(it) != null }
    return se.gendut.klipp.engine.Look(
        o.projectFloat("exposure", 0.0f), o.projectFloat("contrast", 0.0f), o.projectFloat("temp", 0.0f),
        o.projectFloat("tint", 0.0f), o.projectFloat("sat", 0.0f),
        lut = lutName?.let { se.gendut.klipp.engine.LutStore.get(it) }, lutMix = o.projectFloat("lutMix", 1.0f), tetra = o.optBoolean("tetra", true),
    )
}
fun masterFromJson(o: org.json.JSONObject): Float =
    masterOf(o.projectFloat("master", 0.75f)) * Math.pow(10.0, o.projectNorm() / 20.0).toFloat()

/**
 * Full screen: just the video – the source if it's open, otherwise the timeline. Tap = play/pause, double tap or back =
 * [onExit].
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun FullViewer(
    state: EditorState,
    controller: se.gendut.klipp.engine.ProjectController?,
    playback: se.gendut.klipp.engine.ProgramPlayback?,
    source: se.gendut.klipp.engine.SourcePlayback?,
    sourceMedia: se.gendut.klipp.engine.MediaInfo?,
    grade: ColorGrade,
    title: TitleState,
    gs: GradeState? = null,
    cover: SurfaceCover? = null,
    onExit: () -> Unit,
) {
    androidx.activity.compose.BackHandler { onExit() }
    val haptics = rememberHaptics()
    var overlay by remember { mutableIntStateOf(1) }
    var srcPlaying by remember { mutableStateOf(false) }
    LaunchedEffect(overlay) { delay(2200); overlay = 0 }
    val overlayA by animateFloatAsState(if (overlay > 0) 1f else 0f, spring(1f, 300f), label = "ov")
    val isSource = sourceMedia != null && source != null
    androidx.compose.runtime.DisposableEffect(source, isSource) {
        val player = if (isSource) source.player else null
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_ENDED) srcPlaying = false
            }
            // (paused by itself: headphones pulled out, a call, the app in the background)
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { if (!playWhenReady) srcPlaying = false }
        }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener); player?.pause() }
    }
    val playing = if (isSource) srcPlaying else state.playing
    val q = controller?.snapshot?.sequence
    val aspect = when {
        isSource -> sourceAspect(sourceMedia.width, sourceMedia.height)
        q != null -> sourceAspect(q.width, q.height)
        else -> 16f / 9f
    }
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(Unit) {
        val activity = view.context as? android.app.Activity
        val window = activity?.window
        val ctl = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) }
        ctl?.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        // the screen turns with the picture: landscape for a landscape project, portrait for a portrait one (either way up)
        val before = activity?.requestedOrientation
        val wasLandscape = view.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        fullscreenOrientation(aspect)?.let { activity?.requestedOrientation = it }
        onDispose {
            // back to the app's own setting (full screen keeps the bars hidden)
            if (UiLook.immersive) UiLook.applyBars(activity) else ctl?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            if (activity != null && before != null && activity.requestedOrientation != before) {
                // back the way the editor was: the sensor alone wouldn't turn a phone lying flat back. A moment later the
                // earlier setting (usually: follow the sensor) applies again.
                activity.requestedOrientation = if (wasLandscape) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                view.postDelayed({ activity.requestedOrientation = before }, 1500)
            }
        }
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black).testTag("fullViewer")
            .pointerInput(isSource) {
                detectTapGestures(
                    onDoubleTap = { haptics.confirm(); if (isSource) source.player.pause() else state.playing = false; onExit() },
                    onTap = {
                        haptics.confirm()
                        if (isSource) {
                            srcPlaying = !srcPlaying
                            if (srcPlaying) {
                                if (source.player.playbackState == androidx.media3.common.Player.STATE_ENDED) source.player.seekTo(0)
                                source.player.play()
                            } else source.player.pause()
                        } else {
                            if (!state.playing && state.playhead >= state.projectEnd - 0.05f) state.playhead = 0f
                            state.playing = !state.playing
                        }
                        overlay++
                    },
                )
            },
        contentAlignment = Alignment.Center
    ) {
        // fitted inside the screen (the whole picture, bars where the shapes differ), clipped to the frame like the monitor:
        // a scaled or moved layer must not show outside the program image
        Box(Modifier.fillMaxSize().wrapContentSize().aspectRatio(aspect).clipToBounds()) {
            when {
                isSource -> FitPlayerSurface(source.player, Modifier.fillMaxSize())
                controller != null && playback != null -> {
                    val lookPath = rememberLookPath(controller, playback, state, gs)
                    androidx.compose.runtime.SideEffect { cover?.fixedTexture = lookPath == se.gendut.klipp.engine.LookPath.SCREEN }
                    ProgramStack(controller, playback, state, gs, (cover?.nextBlendFor(controller.snapshotEpoch) ?: blendTexture(playback.planGrades, playback.planApart)) || lookPath == se.gendut.klipp.engine.LookPath.SCREEN, lookPath, cover = cover, previewLook = lookOf(grade), fullscreen = true)
                    LaunchedEffect(Unit) { playback.onSurfaceAttached(state.monitorTime()) }
                }
                else -> Monitor(state, grade, title, Modifier.fillMaxSize())
            }
        }
        if (overlayA > 0.01f && cover?.taking != true) {
            Box(
                Modifier.size(88.dp).graphicsLayer { alpha = overlayA; scaleX = 0.8f + 0.2f * overlayA; scaleY = 0.8f + 0.2f * overlayA }
                    .clip(RoundedCornerShape(44.dp)).background(Color(0x99000000)),
                contentAlignment = Alignment.Center
            ) { Icon(if (playing) Ic.Pause else Ic.Play, null, tint = Color.White, modifier = Modifier.size(40.dp)) }
            Text(
                if (isSource) sourceMedia.name else formatTc(state.playhead),
                color = Color.White, fontSize = 14.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp).graphicsLayer { alpha = overlayA }
                    .clip(RoundedCornerShape(10.dp)).background(Color(0x99000000)).padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }
    }
}

/** The screen orientation for full screen: follows the picture's shape; a square picture keeps the current one (null). */
fun fullscreenOrientation(aspect: Float): Int? = when {
    aspect > 1.01f -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    aspect < 0.99f -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    else -> null
}

/** The projects page's connection to the engine. */
private fun controllerProjects(c: se.gendut.klipp.engine.ProjectController) = object : ProjectsBackend {
    override val revision: Int get() = c.projectsRevision
    override fun list() = c.listProjects().map {
        ProjectCard(it.id, it.name, it.modified, it.duration, it.width, it.height, it.fps, it.clips, it.thumb, it.id == c.currentId)
    }
    override fun open(id: String) { c.openProject(id) }
    override fun create(spec: NewProjectSpec) { c.newProject(spec) }
    override fun rename(id: String, name: String) { c.renameProject(id, name) }
    override fun duplicate(id: String) { c.duplicateProject(id) }
    override fun delete(id: String) { c.deleteProject(id) }
    override suspend fun cacheUse(id: String) = c.projectCacheUse(id)
    override fun clearCaches(id: String) { c.clearProjectCaches(id) }
    override fun export(id: String, withMedia: Boolean, to: android.net.Uri) { c.exportProject(id, withMedia, to) }
    override val packageFailure: PackageFailure? get() = c.packageFailure
    override fun dismissPackageFailure() { c.packageFailure = null }
    override fun import(from: android.net.Uri) { c.importProject(from) }
    override val progress: Float? get() = c.packProgress
    override val progressWhat: String? get() = c.packWhat
    override fun versions(id: String) = c.versions(id).map { it.stamp to it.clips }
    override fun restoreVersion(id: String, stamp: Long) { c.restoreVersion(id, stamp) }
    override fun backupFolder() = c.backupFolderName()
    override fun setBackupFolder(tree: android.net.Uri) { c.setBackupFolder(tree) }
    override fun backup(id: String, name: String) { c.backupProject(id, name) }
    override fun backupInfo(id: String): BackupInfo {
        val (last, status) = c.backupStatus(id)
        return BackupInfo(last?.time, status == se.gendut.klipp.engine.Backups.Status.CHANGED, last?.complete ?: true)
    }
    override fun keptFiles() = c.keptPackages()
    override fun saveKept(key: String, to: android.net.Uri) { c.saveKept(key, to) }
    override fun dropKept(key: String) { c.dropKept(key) }
}
