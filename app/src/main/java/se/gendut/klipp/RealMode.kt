package se.gendut.klipp

import se.gendut.klipp.engine.playable
import androidx.media3.ui.compose.modifiers.resizeWithContentScale

import androidx.compose.foundation.gestures.detectTapGestures
import android.content.Context
import androidx.compose.ui.unit.IntSize
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import se.gendut.klipp.engine.BufferingWatch
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.PlayerSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.SourcePlayback
import kotlin.math.abs
import se.gendut.klipp.engine.QtMeta.setSource

// ------------------------------------------------------------------ thumbnails

object Thumbs {
    // at most 160 thumbnails (240 px ≈ 130 kB each) – least recently used are dropped
    private val cache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 160
    }
    // a dedicated thread and one reused decoder per file: previously a new decoder was started for every
    // thumbnail, many at once, and 4K frames were decoded at full size (33 MB each) – memory ran out
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "thumbs").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
        .asCoroutineDispatcher()
    private val retrievers = object : LinkedHashMap<Uri, MediaMetadataRetriever>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, MediaMetadataRetriever>?): Boolean {
            if (size > 2) { runCatching { eldest?.value?.release() }; return true }
            return false
        }
    }

    /** Tests: the pictures come from here instead of the files. */
    @Volatile internal var testSource: ((Uri, Double) -> ImageBitmap?)? = null

    /** [exact]: the frame at [atSec] itself (a freeze frame), not the nearest one that is quick to read. */
    suspend fun load(context: Context, uri0: Uri, atSec: Double = 1.0, exact: Boolean = false): ImageBitmap? {
        testSource?.let { return it(uri0, atSec) }
        // the proxy when there is one (1080p, dense keyframes) – much cheaper than the 4K original
        val uri = se.gendut.klipp.engine.Proxies.videoUri(uri0)
        // (a picture is the same at every time: one entry)
        val picture = se.gendut.klipp.engine.Stills.isStillFile(uri0)
        val key = if (picture) "$uri0@still" else if (exact) "$uri0@${(atSec * 1_000_000).toLong()}us" else "$uri0@${"%.1f".format(java.util.Locale.ROOT, atSec)}"
        synchronized(cache) { cache[key] }?.let { return it }
        val img = withContext(worker) {
            synchronized(cache) { cache[key] }?.let { return@withContext it }
            // a picture: the picture itself, small (the retriever reads only videos)
            if (picture || se.gendut.klipp.engine.Stills.isImage(context, uri0)) return@withContext se.gendut.klipp.engine.Stills.thumbnail(context, uri0, 240)?.asImageBitmap()
            runCatching {
                val r = retrievers.getOrPut(uri) {
                    // if setDataSource fails the retriever is released right away (otherwise it leaks)
                    MediaMetadataRetriever().also { m -> try { m.setSource(context, uri) } catch (e: Exception) { m.release(); throw e } }
                }
                val us = (atSec * 1_000_000).toLong()
                val near = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                // scaled down directly in the decoder (no full-resolution image in the app's memory)
                val f = if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, near, 240, 240)
                else r.getFrameAtTime(us, near)?.let { b -> Bitmap.createScaledBitmap(b, 240, (240f * b.height / b.width).toInt().coerceAtLeast(1), true).also { if (it !== b) b.recycle() } }
                se.gendut.klipp.engine.Headroom.fix(uri, f)?.asImageBitmap()
            }.getOrNull()
        } ?: return null
        synchronized(cache) { cache[key] = img }
        return img
    }
}

/**
 * A scrub whose frame the player didn't show (twice): how long the sharp still waits before the player is tried again –
 * rebuilt after the first, sought again after the others; past the last, it waits for the frame, play or a new place.
 */
private val HOLD_RETRY_MS = longArrayOf(500L, 1500L, 3000L, 6000L).toList()
/** The longest a scrub's still waits for the layers above (a pick gives up after 2 s, its plain seek's frame then). */
private const val LAYERS_WAIT_MS = 4000L

@Composable
fun Thumb(uri: Uri?, modifier: Modifier) {
    val ctx = LocalContext.current
    val img by androidx.compose.runtime.key(uri) {
        produceState<ImageBitmap?>(null) { value = uri?.let { Thumbs.load(ctx, it) } }
    }
    Box(modifier.background(K.SurfaceHighest)) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

fun durText(sec: Double): String {
    // (a clip under a second showed "0:00")
    if (sec > 0.0 && sec < 1.0) return "%.1f s".format(sec)
    val s = sec.toInt()
    return "%d:%02d".format(s / 60, s % 60)
}

// ------------------------------------------------------------------ program monitor

/**
 * The app's visits to the foreground. Back from the background the program picture can be empty while the player stands
 * still: on the color page the picture is a texture view, and Android frees its image when the app is stopped – the
 * player has nothing new to draw, so the monitor stayed black until the playhead moved.
 */
object AppLife {
    var starts by androidx.compose.runtime.mutableIntStateOf(0)
}

/**
 * The paused frame drawn anew for a surface that is new or has got another size ([buffer]): with the monitor itself (opened,
 * full screen), another [format], or a texture's. Not when the monitor is made larger or smaller: the surface keeps its
 * size and its frame then, and a frame drawn again could only be seen as a blink.
 */
@Composable
private fun RedrawForSurface(playback: ProgramPlayback, state: EditorState, format: IntSize, buffer: IntSize?) {
    val drawnFor = remember { arrayOfNulls<IntSize>(1) }
    LaunchedEffect(playback, format, buffer) {
        val fresh = drawnFor[0] != format
        drawnFor[0] = format
        // the surface's new size reaches the player's video pipeline a moment later (its own thread): once soon, and
        // again when it has surely arrived
        kotlinx.coroutines.delay(150)
        if (!state.playing) playback.redraw()
        // (a texture for the surface or back: the player is loaded again for it, see ProgramMonitor)
        if (!fresh) return@LaunchedEffect
        kotlinx.coroutines.delay(350)
        if (!state.playing) playback.redraw()
        // a paused pick under way (a project just opened, its frame being chosen): the frame it ends with can still be
        // drawn for the old size – once it is done, a frame is drawn again (on the vivo the picture stayed a narrow strip
        // of the old monitor's shape after a portrait project, until the playhead moved)
        kotlinx.coroutines.withTimeoutOrNull(4000) { snapshotFlow { playback.picking }.first { !it } }
        kotlinx.coroutines.delay(250)
        if (!state.playing) playback.redraw()
    }
}

@OptIn(UnstableApi::class)
/**
 * Whether two fingers zoom the program picture: on the color page, while a title's corners are placed, and on the edit
 * page – except while the selected clip's own handles take the picture (properties open: one finger moves the clip, two
 * scale and rotate it).
 */
fun pictureZoomable(state: EditorState, gs: GradeState?): Boolean = gs?.active == true || state.pinEdit != null || !state.inspecting

/** The sequence has something to show (disabled clips aren't shown): otherwise the monitor shows the import prompt. */
fun hasPicture(controller: ProjectController): Boolean =
    controller.snapshot.playable().sequence.let { q -> q?.video?.any { it.clips.isNotEmpty() } == true || q?.captions?.isNotEmpty() == true }

/**
 * Around the program picture: a neutral grey (not black – a 9:16 picture's dark edges ran into black bars) and a thin
 * line just outside the picture's edge. Drawn by the app over its own view only – never in the render or the export.
 */
internal val MONITOR_SURROUND = Color(0xFF1E1E1E)

/** The thin line just outside the picture (before its clip, so it lies around the picture, not on it; follows the zoom). */
internal fun Modifier.pictureFrame(): Modifier = drawBehind {
    val w = 1.dp.toPx()
    drawRect(Color.White.copy(alpha = 0.28f), topLeft = androidx.compose.ui.geometry.Offset(-w, -w),
        size = Size(size.width + 2 * w, size.height + 2 * w), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
}

@Composable
fun ProgramMonitor(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState? = null,
    look: se.gendut.klipp.engine.Look = playback.look,
    /** The monitor's box (the picture is fitted inside it); 16:9 of the width by default. */
    modifier: Modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
    /** Double tap on the picture at 100 % (where the picture can be zoomed, see [pictureZoomable]). */
    onFullscreen: (() -> Unit)? = null,
    /** Shared with full screen, so its picture stands in while the one opens and the other closes. */
    cover: SurfaceCover = remember { SurfaceCover() },
    onImport: () -> Unit,
) {
    // disabled clips aren't shown (gap)
    val q = controller.snapshot.playable().sequence
    val hasClips = hasPicture(controller)
    val aspect = if (q != null && q.width > 0 && q.height > 0) q.width.toFloat() / q.height else 16f / 9f
    // pinch to look closer (see MonitorZoom, [pictureZoomable]); back to 100 % when switching between the edit and the
    // color page, when the clip's own handles take the picture, or when the format changes
    val zoomable = pictureZoomable(state, gs) && hasClips
    val zoom = remember { MonitorZoom() }
    LaunchedEffect(zoomable, aspect) { if (!zoomable) zoom.reset() }
    LaunchedEffect(gs?.active == true) { zoom.reset() }
    val scope = rememberCoroutineScope()
    Box(
        // (with a picture: a neutral grey surround, so the picture's own black edges stand apart from it – see pictureFrame)
        modifier.background(if (hasClips) MONITOR_SURROUND else Color.Black)
            .then(if (zoomable) Modifier.clipToBounds().onSizeChanged { zoom.monitor = Size(it.width.toFloat(), it.height.toFloat()) }
                .zoomGestures(zoom, onDoubleTapOut = { scope.launch { zoom.animateOut() } }, onFullscreen = onFullscreen) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        if (hasClips) ProgramPictureContent(controller, playback, state, gs, look, zoom, aspect, q, cover)
        else EmptyTimelineMonitor(controller, q, onImport)
    }
}

/** The monitor with a picture: the picture itself and what the app says on top of it. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun androidx.compose.foundation.layout.BoxScope.ProgramPictureContent(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState?,
    look: se.gendut.klipp.engine.Look, zoom: MonitorZoom, aspect: Float, q: se.gendut.klipp.engine.SequenceSnap?, cover: SurfaceCover,
) {
    // the image in the sequence's format, centered (vertical video gets black bars)
    // clipped to the frame: nothing (scaled/moved layer, still) is drawn outside the program image
    Box(
        Modifier.fillMaxSize().wrapContentSize().aspectRatio(aspect, matchHeightConstraintsFirst = aspect < 16f / 9f)
            .onSizeChanged { zoom.image = Size(it.width.toFloat(), it.height.toFloat()) }.zoomed(zoom).pictureFrame().clipToBounds()
    ) {
        MonitorSurface(controller, playback, state, gs, look, zoom, cover)
        MonitorOverlayLayer(controller, state, gs, q, cover)
    }
    // the video surface is re-attached when the source panel closes – reload so the image comes back
    LaunchedEffect(Unit) { playback.onSurfaceAttached(state.monitorTime()) }
    ScopeCapture(playback, state, gs)
    // the preview's sound failed (a planning error, a decoder or an effect failing as it played): it is silent – said
    // on the picture with a way to try again, whatever else shows (the "Program" chip showed it only while proxies
    // were being made – the alpha.14 review's B06)
    val mixShown = se.gendut.klipp.engine.mix.ContinuousPreview.shown
    if (mixShown.startsWith("failed")) MixFailedBanner(mixShown, Modifier.align(Alignment.BottomCenter).padding(10.dp).graphicsLayer { alpha = if (cover.taking) 0f else 1f }) {
        playback.mixPreview.retry()
        playback.refresh(state.monitorTime())
    }
    MonitorDiagnostics(controller, playback, state, gs, cover)
}

/** The program surface and its layers, changing between a SurfaceView and a TextureView behind a stand-in. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun MonitorSurface(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState?,
    look: se.gendut.klipp.engine.Look, zoom: MonitorZoom, cover: SurfaceCover,
) {
    // the composition always outputs the sequence format (each clip is fitted in Playback), the box has the same shape.
    // Zoomed: a TextureView – a SurfaceView's image can't be scaled or clipped with the layout.
    // (placing corners: a TextureView too, so the magnifier sees the picture – it can't read a SurfaceView)
    val lookPath = rememberLookPath(controller, playback, state, gs)
    val fixedTexture = zoom.zoomed || state.pinEdit != null || lookPath == se.gendut.klipp.engine.LookPath.SCREEN
    androidx.compose.runtime.SideEffect { cover.fixedTexture = fixedTexture }
    val wantTexture = fixedTexture || (cover.nextBlendFor(controller.snapshotEpoch) ?: blendTexture(playback.planGrades, playback.planApart))
    // the surface is changed once the picture it shows now has been taken: it stands in for the new one until
    // that has drawn (the new surface was black for half a second when zooming in or out)
    var texture by remember { mutableStateOf(wantTexture) }
    // (shared with full screen: a monitor that goes in the middle of a change takes its picture with it)
    DisposableEffect(cover) { onDispose { cover.image = null } }
    val epoch = controller.snapshotEpoch
    val change = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val loaded = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(wantTexture, epoch) {
        if (wantTexture == texture) return@LaunchedEffect
        if (!standInForSurface(controller, playback, state, cover, texture, epoch)) return@LaunchedEffect
        texture = wantTexture
        change.intValue++
    }
    ProgramStack(controller, playback, state, gs, texture, lookPath, cover = cover, previewLook = look, between = {
        SurfaceReload(controller, playback, state, cover, epoch, change, loaded)
    })
}

/** Takes the picture of the surface about to be replaced; false: the project changed meanwhile, so leave it. */
private suspend fun standInForSurface(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, cover: SurfaceCover, texture: Boolean, epoch: Long,
): Boolean {
    val copy = if (cover.nextBlendFor(epoch) == null && !state.playing && playback.canCopyFrame)
        cover.take(texture, state.monitorTime(), epoch) else null
    kotlinx.coroutines.currentCoroutineContext().ensureActive()
    if (controller.snapshotEpoch != epoch || controller.projectEpoch != epoch) return false
    // A second switch can interrupt the first reload before its first frame.
    cover.image = copy ?: cover.image?.takeIf {
        it.epoch == epoch && !state.playing && cover.nextBlendFor(epoch) == null && !it.outdated(state)
    }
    return true
}

/** Reloads into the new surface, and shows the stand-in over the main player until it has drawn. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SurfaceReload(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, cover: SurfaceCover, epoch: Long,
    change: androidx.compose.runtime.MutableIntState, loaded: androidx.compose.runtime.MutableIntState,
) {
    // A → B → A still creates a fresh surface, even if the first reload was cancelled.
    val requested = change.intValue
    LaunchedEffect(requested, epoch) {
        if (requested == loaded.intValue) return@LaunchedEffect
        val held = cover.image
        try {
            if (cover.nextBlendFor(epoch) == null &&
                !reloadBehindStandIn(controller, playback, state, cover, epoch, held, loaded, requested)) return@LaunchedEffect
            loaded.intValue = requested
        } finally {
            if (requested == change.intValue && cover.image === held) cover.image = null
        }
    }
    cover.image?.takeIf { it.epoch == epoch }?.let { StandInImage(it.image, "surfaceCover") }
}

/** False: the project changed while waiting. */
private suspend fun reloadBehindStandIn(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, cover: SurfaceCover, epoch: Long,
    held: StandingPicture?, loaded: androidx.compose.runtime.MutableIntState, requested: Int,
): Boolean {
    repeat(10) { held?.outdated(state); kotlinx.coroutines.delay(15) }
    if (controller.snapshotEpoch != epoch || controller.projectEpoch != epoch) return false
    if (!state.playing && cover.nextBlendFor(epoch) == null) {
        playback.reload(state.monitorTime())
        loaded.intValue = requested
        kotlinx.coroutines.withTimeoutOrNull(3000) {
            while (held?.outdated(state) == false && (!playback.frameShown || playback.picking)) kotlinx.coroutines.delay(16)
        }
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
    }
    return true
}

/** What lies over the picture in the monitor: safe zones, caption placement and the handles. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun MonitorOverlayLayer(
    controller: ProjectController, state: EditorState, gs: GradeState?, q: se.gendut.klipp.engine.SequenceSnap?, cover: SurfaceCover,
) {
    // (recorded as drawn: while the picture is copied it is shown from a window of its own, see CaptureMirror)
    val overLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val overShown = overlayShown(state, gs, q)
    androidx.compose.runtime.SideEffect { cover.overlay = overLayer; cover.overlayShown = overShown }
    DisposableEffect(cover, overLayer) { onDispose { if (cover.overlay === overLayer) { cover.overlay = null; cover.overlayAt = null; cover.overlayShown = false } } }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (cover.taking) 0f else 1f }
        .onGloballyPositioned { cover.overlayAt = it }
        .drawWithContent {
            overLayer.record { this@drawWithContent.drawContent() }
            drawLayer(overLayer)
        }) {
        // a platform's safe zones (edit page): drawn over the picture here only, never in the render or the export
        if (gs?.active != true && q != null && q.height > q.width) se.gendut.klipp.engine.SafeZones.byKey(state.safeZone)?.let {
            SafeZoneOverlay(it, state.safeZoneAlpha, vertical = q != null && q.height * 9 == q.width * 16)
        }
        // the caption style's Placement part: the caption under the playhead is moved by dragging it in the picture
        if (gs?.active != true && !state.inspecting) state.captionPlacing?.let { CaptionPlaceOverlay(controller, state, it) }
        MonitorHandles(state, gs)
        // color page: windows to drag, eyedropper, comparison with a still
        // the window is drawn for the same source time as the visible image (the still while scrubbing, otherwise the playhead)
        if (gs != null) GradeOverlay(gs, srcOf = { id ->
            gs.stillTimes[id] ?: controller.snapshot.playable().sequence?.video?.firstNotNullOfOrNull { tr -> tr.clips.firstOrNull { it.id == id } }
                ?.let { c -> c.sourceAt(state.overlayTime()) }
        })
    }
}

private fun overlayShown(state: EditorState, gs: GradeState?, q: se.gendut.klipp.engine.SequenceSnap?): Boolean =
    (gs?.active != true && q != null && q.height > q.width && se.gendut.klipp.engine.SafeZones.byKey(state.safeZone) != null) ||
        (gs?.active != true && !state.inspecting && state.captionPlacing != null) || state.boxPick != null || state.inspecting || gs != null

/** The one set of handles that takes the picture. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun MonitorHandles(state: EditorState, gs: GradeState?) {
    if (state.boxPick != null) BoxPickOverlay(state)
    else if (gs != null && state.pinEdit != null && state.pinEdit == state.selected && state.inspecting) PinOverlay(state, gs)
    else if (gs != null && state.cropEdit != null && state.cropEdit == state.selected && state.inspecting) CropOverlay(state, gs)
    else if (gs != null && state.maskEdit != null && state.maskEdit == state.selected && state.inspecting) MaskOverlay(state, gs)
    else if (state.inspecting) MotionOverlay(state)
}

/** The program image as displayed, for the color page's scopes during playback. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun ScopeCapture(playback: ProgramPlayback, state: EditorState, gs: GradeState?) {
    val rootView = androidx.compose.ui.platform.LocalView.current
    if (gs != null) androidx.compose.runtime.DisposableEffect(gs, rootView) {
        gs.capture = { captureProgram(rootView) }
        gs.redraw = { if (!state.playing) playback.redraw() }
        onDispose { gs.capture = null; gs.redraw = null }
    }
}

/**
 * Long-press "Program" = diagnostics (which path playback takes, the layers, timings). Not on the color page:
 * its own labels lie in that corner (which side is the still when comparing, the scopes).
 */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun androidx.compose.foundation.layout.BoxScope.MonitorDiagnostics(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState?, cover: SurfaceCover,
) {
    var diag by remember { mutableStateOf(false) }
    // the chip shows only while proxies are being made (their progress) – "Program" alone, and the continuous
    // mix's state beside it, were in the way on the picture (the user); the mix's reason and error stay in the
    // diagnostics, which the chip opens while it shows
    val proxies = se.gendut.klipp.engine.Proxies.progress.values
    if (gs?.active != true && (proxies.isNotEmpty() || diag)) Column(Modifier.align(Alignment.TopStart).padding(10.dp).graphicsLayer { alpha = if (cover.taking) 0f else 1f }) {
        Text(
            stringResource(R.string.realmode_program) +
                proxies.let { v -> if (v.isEmpty()) "" else " · " + stringResource(R.string.realmode_proxy_status, v.firstOrNull { it >= 0 }?.let { "$it %" } ?: stringResource(R.string.realmode_proxy_queued)) + (if (v.size > 1) " (${v.size})" else "") },
            color = K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x99000000))
                .pointerInput(Unit) { detectTapGestures(onLongPress = { diag = !diag }, onTap = { if (diag) diag = false }) }
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .testTag("programChip")
        )
        if (diag) DiagnosticsText(controller, playback, state)
    }
}

@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun DiagnosticsText(controller: ProjectController, playback: ProgramPlayback, state: EditorState) {
    var text by remember { mutableStateOf("") }
    // the passes' timings are only measured while diagnostics are shown (measuring waits for the GPU)
    androidx.compose.runtime.DisposableEffect(Unit) {
        se.gendut.klipp.engine.PassTimes.enabled = true
        onDispose { se.gendut.klipp.engine.PassTimes.enabled = false }
    }
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) {
            // the clip under the playhead: file, codec, decoder and proxy (read on a background thread)
            val clipInfo = clipDiagnostics(ctx, controller, state)
            // what is seen at the playhead: from a pre-rendered file, or live – how many layers, whose files
            val here = playheadDiagnostics(controller, playback, state)
            text = playback.diagnostics() + here + "continuous sound: ${se.gendut.klipp.engine.mix.ContinuousPreview.lastState}\n" + clipInfo + se.gendut.klipp.engine.Proxies.describe() + se.gendut.klipp.engine.ProRes.describe() + se.gendut.klipp.engine.FrameHolds.describe() + SyncStats.describe()
            kotlinx.coroutines.delay(250)
        }
    }
    Text(
        text, color = Color.White, fontSize = 10.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, lineHeight = 12.sp,
        modifier = Modifier.padding(top = 4.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xCC000000)).verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(8.dp)
    )
}

private suspend fun clipDiagnostics(ctx: Context, controller: ProjectController, state: EditorState): String {
    val t = state.monitorTime()
    val c = controller.snapshot.playable().sequence?.video?.firstNotNullOfOrNull { tr -> tr.clips.firstOrNull { it.text == null && t >= it.start && t < it.end } }
    val u = c?.let { controller.uriOf(it.item) }
    return if (c == null || u == null) "" else {
        val k = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.Perf.codec(ctx, u) }
        val bits = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.VideoPipeline.bitDepth(ctx, u) }
        "clip: ${c.name}\n" + (k?.let { "file: ${it.mime}, ${it.width}×${it.height}, $bits-bit, ${it.bitrate?.let { b -> "${b / 1_000_000} Mbit/s" } ?: "? Mbit/s"}\ndecoder: ${it.decoder ?: "?"}\n" } ?: "file: could not be read\n") +
            "proxy for clip: ${se.gendut.klipp.engine.Proxies.statusOf(u)}\n"
    }
}

private fun playheadDiagnostics(controller: ProjectController, playback: ProgramPlayback, state: EditorState): String {
    val t = state.monitorTime()
    val q = controller.snapshot.playable().sequence
    val layers = q?.video?.filter { it.enabled }?.mapNotNull { tr -> tr.clips.firstOrNull { it.text == null && t >= it.start && t < it.end }?.let { tr.name to it } }.orEmpty()
    val rendered = playback.renderedRanges.any { t >= it.start && t < it.endInclusive }
    return "at the playhead: " + (if (rendered) "pre-rendered file" else "live, ${layers.size} video layer(s)") +
        layers.joinToString("") { (n, c) -> controller.uriOf(c.item)?.let { u -> "\n  $n: " + if (se.gendut.klipp.engine.Proxies.videoUri(u) != u) "proxy" else "original" } ?: "" } + "\n"
}

/** No picture on the timeline: say why, over the button that gives one. */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun EmptyTimelineMonitor(controller: ProjectController, q: se.gendut.klipp.engine.SequenceSnap?, onImport: () -> Unit) {
    // (only sound on the timeline isn't an empty one)
    val sound = q?.audio?.any { it.clips.isNotEmpty() } == true
    EmptyMonitor(
        stringResource(if (sound) R.string.realmode_sound_only else if (controller.snapshot.media.isEmpty()) R.string.realmode_no_media else R.string.realmode_timeline_empty),
        stringResource(if (controller.snapshot.media.isEmpty()) R.string.realmode_import_video else R.string.realmode_open_media),
        onImport,
    )
}

/**
 * What stands instead of a picture: why there is none ([message]) over the button that gives one. In a monitor too low for
 * both (a small phone on its side, large text) the button has the room alone – under the message it was cut, or out of
 * reach – and a screen reader hears the message as the button's state.
 */
@Composable
private fun EmptyMonitor(message: String, button: String, onClick: () -> Unit) {
    BoxWithConstraints {
        val gap = 12.dp
        val size = 14.sp
        // measured as [Text] sets it, on as many lines as it takes here
        val base = androidx.compose.material3.LocalTextStyle.current
        val style = base.merge(androidx.compose.ui.text.TextStyle(fontSize = size, fontFamily = Type.resolve(size, null, null, Int.MAX_VALUE, base.fontFamily).family))
        val messageH = androidx.compose.ui.text.rememberTextMeasurer()
            .measure(message, style, constraints = androidx.compose.ui.unit.Constraints(maxWidth = constraints.maxWidth)).size.height
        val both = with(androidx.compose.ui.platform.LocalDensity.current) { messageH + gap.roundToPx() + BIG_BUTTON_H.roundToPx() } <= constraints.maxHeight
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (both) {
                Text(message, color = K.OnSurfaceVar, fontSize = size)
                Spacer(Modifier.height(gap))
            }
            BigButton(button, onClick, modifier = if (both) Modifier else Modifier.semantics { stateDescription = message }, shrinkLabel = true)
        }
    }
}

private val BIG_BUTTON_H = 52.dp
private const val BIG_BUTTON_TEXT = 15f

/**
 * [shrinkLabel]: with larger text a label too long for its room (a narrow monitor) shrinks to it instead of being cut, no
 * smaller on the screen than at the ordinary text size. At that size, and below, nothing is changed.
 */
@Composable
fun BigButton(label: String, onClick: () -> Unit, color: Color = K.SurfaceHighest, textColor: Color = K.OnSurface, modifier: Modifier = Modifier, enabled: Boolean = true, shrinkLabel: Boolean = false) {
    val src = remember { MutableInteractionSource() }
    // (an accent button that can't be pressed yet is not filled with the accent: the accent's quiet tone, as before)
    val quiet = !enabled && color == K.Primary
    Box(
        modifier.pressPop(src, 0.9f)
            .height(BIG_BUTTON_H).clip(RoundedCornerShape(26.dp)).background(if (quiet) K.PrimaryContainer else color)
            .clickable(enabled = enabled, interactionSource = src, indication = null, role = androidx.compose.ui.semantics.Role.Button) {
                onClick()
            }
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        val ink = if (enabled) textColor else (if (quiet) K.PrimarySoft else textColor).copy(alpha = 0.45f)
        val density = androidx.compose.ui.platform.LocalDensity.current
        if (shrinkLabel && density.fontScale > 1f) {
            // (on whole half steps, so the full size is one of those tried)
            val least = (kotlin.math.ceil(with(density) { BIG_BUTTON_TEXT.dp.toSp() }.value * 2f) / 2f).coerceAtMost(BIG_BUTTON_TEXT)
            // (the line's height follows the size: the style's is in sp, and would stay as high as at the full size)
            androidx.compose.material3.Text(
                label, color = ink, fontFamily = Type.Plain, fontWeight = FontWeight.Bold, lineHeight = 1.3.em, maxLines = 1, softWrap = false,
                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = least.sp, maxFontSize = BIG_BUTTON_TEXT.sp, stepSize = 0.5.sp),
            )
        } else Text(label, color = ink, fontSize = BIG_BUTTON_TEXT.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** Syncs playback with the timeline: playhead, play/pause and reloading after edits. */
/** The files whose pictures can be seen somewhere on [snap]'s timeline (as [se.gendut.klipp.engine.StackCover] leaves them out). */
internal fun scrubFiles(snap: se.gendut.klipp.engine.Snapshot, uriOf: (Long) -> android.net.Uri?,
                        gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?): List<android.net.Uri> {
    val plan = runCatching {
        se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, uriOf, transitions = false)?.let { p ->
            se.gendut.klipp.engine.RenderCache.covered(p, gradeOf) { se.gendut.klipp.engine.CoverSizes.of(uriOf(it)) }
        }
    }.getOrNull()
    val tracks = snap.playable().sequence?.video.orEmpty().filter { it.enabled }
    // (a clip in a transition covers nothing while it lasts: what is under it is drawn. The plan has transitions as cuts)
    val windows = tracks.flatMap { it.transitions }
    val clips = tracks.flatMap { it.clips }.filter { c ->
        // (no plan: every clip's file, as before there was one)
        c.text == null && (plan == null || windows.any { it.start < c.start + c.duration && it.end > c.start })
    }
    val items = plan?.layers.orEmpty().flatMap { l -> l.segs.map { it.src.item } } + clips.map { it.item }
    return items.distinct().mapNotNull(uriOf).distinct()
}

@OptIn(FlowPreview::class)
@Composable
fun PlaybackSync(
    controller: ProjectController, playback: ProgramPlayback, state: EditorState,
    /**
     * The stretch of the timeline playback goes round in, or null: the whole timeline (the color page: the clip being
     * graded – a grade is judged over its clip, not by playing on into the next one). Asked at the start, and again when
     * [loopKey] changes (another clip chosen, the page turned).
     */
    loopRange: () -> ClosedFloatingPointRange<Double>? = { null },
    loopKey: () -> Any? = { null },
    grades: GradeState? = null,
    onError: (String) -> Unit,
) {
    // always the latest callback (not the one from the first composition)
    val onErrorNow by androidx.compose.runtime.rememberUpdatedState(onError)
    LaunchedEffect(playback) {
        playback.onError = { onErrorNow(it); state.playing = false }
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(playback, controller, controller.revision, controller.snapshotEpoch, controller.snapshotProject) {
        if (controller.snapshotEpoch != controller.projectEpoch || controller.snapshotProject != controller.currentId) return@LaunchedEffect
        playback.update(controller.snapshot, controller::uriOf, state.monitorTime())?.let { onError(Str.t(R.string.realmode_playback_error, it)) }
    }
    // the scrub frames are built in the background (once per file) for the pictures that can be seen: a clip covered all
    // along by an opaque one above it is never shown (StackCover) – its 4K file isn't decoded for nothing
    // (told from the timeline itself, not from the plan being played: a clip that is pre-rendered all through isn't in that,
    // and scrubbing still draws it from its own file; a reversed clip's is its reversed file)
    LaunchedEffect(playback.shownPlan, controller.revision, se.gendut.klipp.engine.CoverSizes.revision, se.gendut.klipp.engine.Reversals.revision) {
        val snap = controller.snapshot
        val grades = playback.planGrades
        val files = withContext(kotlinx.coroutines.Dispatchers.Default) { scrubFiles(snap, controller::uriOf) { grades?.get(it) } }
        files.forEach { se.gendut.klipp.engine.ScrubFrames.ensure(ctx, it) }
    }
    // a proxy became ready (or was turned on/off): switch files while playback is stopped
    // (or a source's size became known: the film's reference and the preview's downscale, see SourceSizes)
    // a LUT imported (also under a name in use) or deleted: the passes take its values again ([ProgramPlayback.update]
    // publishes them; a paused frame is drawn again) – playing or not
    val lutRevision = se.gendut.klipp.engine.LutStore.revision
    val lutSeen = remember { intArrayOf(lutRevision) }
    LaunchedEffect(lutRevision) {
        if (lutRevision != lutSeen[0]) { lutSeen[0] = lutRevision; playback.refresh(state.monitorTime()) }
    }
    LaunchedEffect(se.gendut.klipp.engine.Proxies.revision, se.gendut.klipp.engine.Perf.hdrRevision, se.gendut.klipp.engine.VideoPipeline.previewShort, se.gendut.klipp.engine.VideoPipeline.renderFull, se.gendut.klipp.engine.SourceSizes.revision, se.gendut.klipp.engine.CoverSizes.revision, state.playing) {
        snapshotFlow { !state.playing && !state.scrubbing }.first { it }
        playback.refresh(state.monitorTime())
    }
    // the playhead set when playback paused (see there) – the scrub watch leaves it alone
    val pauseSnap = remember { androidx.compose.runtime.mutableFloatStateOf(-1f) }
    // the playhead playback wrote last: a pause snaps only if nothing else moved it meanwhile (scrub, step, seek)
    val loopHead = remember { floatArrayOf(-1f) }
    // A natural caption stop pauses before seeking back. Pausing again at the seek
    // destination would make the mixer reuse a session from the end of the line.
    val captionReturn = remember(playback) { CaptionReturn() }
    LaunchedEffect(state.playing, state.captionPreview) {
        // the display refresh rate follows the project frame rate during playback (smooth playback, see DisplayRate)
        (ctx as? android.app.Activity)?.let { se.gendut.klipp.engine.DisplayRate.apply(it, if (state.playing) controller.snapshot.fps else null) }
        // scrub frames aren't built during playback (the decoder is needed for the picture)
        se.gendut.klipp.engine.ScrubFrames.paused = state.playing
        val run = PlaybackRun(controller, playback, state, loopRange, loopKey, loopHead, pauseSnap, captionReturn, onError)
        if (state.playing) run.play() else run.pause()
    }
    val meters = remember(playback) { mutableMapOf<String, ScrubDrive.Meter>() }
    // One frame loop for the drag, independent of the debounce for the exact pick.
    LaunchedEffect(controller.snapshotProject, playback, grades) {
        ScrubWatch(this, controller, playback, state, grades, loopHead, pauseSnap, meters).watch()
    }
    // A renderer can be stuck before its first frame even with seconds of
    // media buffered. Repeated forward seeks used to skip through the project.
    LaunchedEffect(playback, state.playing) {
        if (state.playing) StallWatch(playback, state) { onErrorNow(it) }.run()
    }
    // a short summary of each playback run in the trail (frames out, late, per layer shown/dropped) – measured on phones
    LaunchedEffect(playback) {
        snapshotFlow { state.playing }.collect { on ->
            if (on) SyncStats.start() else summarizePlaybackRun(controller, onError)
        }
    }
    LiveLevelSync(controller, playback, state)
    ProjectSwitchSync(controller, playback)
}

/** One run of the play/pause effect: the playhead follows the player, or the pause is put on a frame. */
private class PlaybackRun(
    private val controller: ProjectController, private val playback: ProgramPlayback, private val state: EditorState,
    private val loopRange: () -> ClosedFloatingPointRange<Double>?, private val loopKey: () -> Any?,
    private val loopHead: FloatArray, private val pauseSnap: androidx.compose.runtime.MutableFloatState,
    private val captionReturn: CaptionReturn, private val onError: (String) -> Unit,
) {
    private enum class Frame { NEXT, STOP, LEAVE }

    private var fps0 = 25.0
    private var key: Any? = null
    private var preview: CaptionPreview? = null
    private var range: ClosedFloatingPointRange<Double>? = null
    private var idleFrames = 0

    suspend fun play() {
        captionReturn.starting()
        runCatching { if (playback.player.isScrubbingModeEnabled) playback.player.isScrubbingModeEnabled = false }
        fps0 = controller.snapshot.fps.takeIf { it > 0.0 } ?: 25.0
        key = loopKey()
        // (a voice-over is one take from where it began: a loop would start the film over under it)
        preview = state.captionPreview
        range = readLoop()
        // (outside the stretch, or on its last frame: from its start)
        range?.let { r -> if (state.playhead < r.start || state.playhead >= r.endInclusive - 1.0 / fps0) state.playhead = r.start.toFloat() }
        loopHead[0] = state.playhead
        pauseSnap.floatValue = -1f
        if (playback.recordingMute && state.playhead >= filmEnd() - 0.5 / fps0) { recordOn(state.playhead); return }
        val err = playback.start(playheadSec(state.playhead))
        if (err != null) { onError(err); state.playing = false; return }
        // (F68: the playhead where playback left it – moved by nothing else – is where the sound paused)
        if (follow()) playback.pause(state.playhead.takeIf { it == loopHead[0] }?.toDouble())
    }

    private fun readLoop() = loopRange().takeIf { preview == null && !playback.recordingMute }.also {
        playback.loopBoundaryUs = monitorLoopBoundary(preview?.end ?: it?.endInclusive, fps0)
    }

    // a voice-over goes on past the film's end, or without any film: the playhead then follows the clock alone,
    // until the recording is stopped
    private suspend fun recordOn(from: Float) {
        val since = System.nanoTime()
        while (state.playing) {
            withFrameNanos { }
            if (!state.playing) break
            state.playhead = from + (System.nanoTime() - since) / 1e9f
            loopHead[0] = state.playhead
        }
    }

    private fun filmEnd() = controller.snapshot.sequence?.duration?.takeIf { it > 0.0 } ?: 0.0

    /** False: left without pausing (a caption listen ended, which pauses itself). */
    private suspend fun follow(): Boolean {
        while (state.playing) {
            withFrameNanos { }
            when (followFrame()) {
                Frame.NEXT -> Unit
                Frame.STOP -> break
                Frame.LEAVE -> return false
            }
        }
        return true
    }

    private suspend fun followFrame(): Frame {
        // (stopped and the playhead moved while the frame was waited for – a caption tapped, a word in the transcript,
        // a clip on the color page: the position written below went over the new place, and the playhead sprang back)
        if (!state.playing) return Frame.STOP
        val p: Player = playback.player
        val pos = playback.positionSec
        playback.hint(pos)
        // (never past the film's end: played to the end the player's position ran on a little (a sound or an
        // upper layer's hidden tail is longer) – the playhead stood after the end and the picture went black)
        val end = controller.snapshot.sequence?.duration?.takeIf { it > 0.0 }
        if (finishedCaptionListen(p, pos, end)) return Frame.LEAVE
        if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) { state.playhead = (if (end != null) minOf(pos, end) else pos).toFloat(); loopHead[0] = state.playhead }
        // going round in a stretch: another clip chosen (or the page turned) asks anew; at the stretch's end – half
        // a frame early, so the next clip's first frame never shows – back to its start, still playing
        val k = loopKey()
        if (k != key) { key = k; range = readLoop() }
        if (wentRound(p, pos)) return Frame.NEXT
        if (!followPlayerState(p, pos, end)) return Frame.STOP
        if (p.playbackState != Player.STATE_IDLE) idleFrames = 0
        return Frame.NEXT
    }

    // A caption listen takes precedence over both the clip loop and the film loop.
    // While a seek prepares the player can still report its previous position.
    private fun finishedCaptionListen(p: Player, pos: Double, end: Double?): Boolean {
        if (preview != null && (p.isPlaying || p.playbackState == Player.STATE_ENDED) &&
            state.captionPreview === preview && state.finishCaptionPreview(pos, p.playbackState == Player.STATE_ENDED || (end != null && pos >= end))) {
            // The loop gate holds the last frame before its limit. Release it and
            // seek explicitly, as on a manual pause, before the next effect runs.
            captionReturn.finish(pos, { playback.pause(it) }) {
                playback.loopBoundaryUs = Long.MAX_VALUE
                pauseSnap.floatValue = state.playhead
                playback.seek(playheadSec(state.playhead, fps0), moves = true)
            }
            return true
        }
        return false
    }

    private fun wentRound(p: Player, pos: Double): Boolean {
        val r = range
        // (the start's pre-roll reached its time: from here the loop's own rules)
        playback.preRollTo?.let { if (pos >= it) playback.preRollTo = null }
        if (r != null && p.playbackState != Player.STATE_IDLE &&
            (se.gendut.klipp.engine.CutSeek.loopJumpsBack(pos, r.start, 0.5 / fps0, playback.preRollTo) || pos >= r.endInclusive - 0.5 / fps0)) {
            state.playhead = r.start.toFloat(); loopHead[0] = state.playhead
            if (p.playbackState == Player.STATE_ENDED) playback.start(r.start) else playback.seek(r.start)
            return true
        }
        return false
    }

    /** False: stop following (the recording went on by itself and was stopped). */
    private suspend fun followPlayerState(p: Player, pos: Double, end: Double?): Boolean {
        when {
            // at the end: stop, or with Loop on from the start again
            // Audio padding and hidden layer tails can run past the
            // sequence. Ignore stale positions while preparing a seek.
            p.playbackState == Player.STATE_ENDED ||
                (p.isPlaying && end != null && pos >= end) -> return reachedEnd()
            // the player paused itself (e.g. headphones unplugged) – not while its start waits for the first frame
            !p.playWhenReady -> if (!playback.startPending) state.playing = false
            // after a reload the player is idle for a moment before it starts buffering – that is not a
            // stop (a real error stops via onError). Stopping here used to leave just one frame.
            p.playbackState == Player.STATE_IDLE -> if (++idleFrames > 120) state.playing = false
        }
        return true
    }

    private suspend fun reachedEnd(): Boolean {
        if (state.loop && !playback.recordingMute && state.projectEnd > 0f) {
            state.playhead = 0f; loopHead[0] = 0f
            playback.start(0.0)?.let { e -> onError(e); state.playing = false }
        } else if (playback.recordingMute) {
            playback.pause(null)
            recordOn(state.playhead)
            return false
        } else state.playing = false
        return true
    }

    fun pause() {
        playback.loopBoundaryUs = Long.MAX_VALUE
        // (the effect that played is cancelled when playing turns off – the pause is handled here)
        val wasPlaying = playback.wantsPlayback
        if (captionReturn.alreadyPaused(wasPlaying)) return
        // (F68: the playhead where playback left it – moved by nothing else – is where the sound paused)
        playback.pause(state.playhead.takeIf { it == loopHead[0] }?.toDouble())
        if (wasPlaying && playback.hasContent && state.playhead == loopHead[0]) snapToFrame()
    }

    // the picture where the playhead stands: when paused, the player had already released frames up to 1–3 ahead
    // of the position the loop last read (measured with frame-coded clips: 14 of 15 pauses showed a later frame
    // than the playhead, so an edit after a pause landed elsewhere than what was seen). The playhead goes to the
    // nearest frame and the paused player is sought there – a paused seek shows exactly that frame
    private fun snapToFrame() {
        val fps = controller.snapshot.fps.takeIf { it > 0.0 } ?: 25.0
        val end = controller.snapshot.sequence?.duration?.takeIf { it > 0.0 } ?: Double.MAX_VALUE
        val snapped = playheadSec((Math.round(minOf(playback.positionSec, end) * fps) / fps).toFloat(), fps)
        pauseSnap.floatValue = snapped.toFloat()
        state.playhead = snapped.toFloat()
        playback.seek(snapped, moves = false)
    }
}

/** The stills' surfaces that swap together with the main player's frame of one drag seek. */
private class SurfacePairing(private val state: EditorState) {
    private var swap: ScrubSwap? = null

    fun release() {
        swap?.cancel()
        if (swap != null) androidx.media3.effect.KlippPrecision.scrubSwap = null
        swap = null
    }

    fun pair(sec: Double, target: Long, fps: Double) {
        val frames = se.gendut.klipp.engine.MainFrames
        release()
        if (state.dragSurfaces.isNotEmpty()) {
            val surfaces = state.dragSurfaces.values.mapNotNull { it(sec) }.toMutableList()
            if (surfaces.isNotEmpty()) {
                val origin = frames.originUs
                surfaces.add { ns -> frames.released.ptsAt(ns)?.let { Math.round((it + origin) * fps / 1e6) } == target }
                val gate = ScrubSwap(surfaces)
                swap = gate
                val issued = System.nanoTime()
                androidx.media3.effect.KlippPrecision.scrubSwap = androidx.media3.effect.KlippPrecision.ScrubSwap { ns ->
                    if (ns >= issued) gate.beforeSwap(ns)
                }
            }
        }
    }
}

/** Follows the playhead while paused: drags the picture while it moves, and lands it on the exact frame afterwards. */
private class ScrubWatch(
    private val scope: kotlinx.coroutines.CoroutineScope, private val controller: ProjectController, private val playback: ProgramPlayback,
    private val state: EditorState, private val grades: GradeState?, private val loopHead: FloatArray,
    private val pauseSnap: androidx.compose.runtime.MutableFloatState, private val meters: MutableMap<String, ScrubDrive.Meter>,
) {
    private var dragging: kotlinx.coroutines.Job? = null
    private val surfaces = SurfacePairing(state)
    private var settle: kotlinx.coroutines.Job? = null
    private var fallbackTimer: kotlinx.coroutines.Job? = null

    suspend fun watch() {
        val cursor = ScrubLanding.Cursor(state.playhead)
        try {
            snapshotFlow {
                // End immediately on play or live edit. The loop already tracks every playback write.
                if (state.playing) null else state.playhead to (state.live != null || grades?.live != null || grades?.shownKey != null || state.trimView != null)
            }.collect { sample ->
                if (sample == null) {
                    settle?.cancel()
                    settle = null
                    cursor.playing()
                    endScrub()
                } else moved(cursor, sample.first, sample.second)
            }
        } finally { settle?.cancel(); endScrub() }
    }

    private fun moved(cursor: ScrubLanding.Cursor, ph: Float, live: Boolean) {
        val action = cursor.sample(ph, loopHead[0], pauseSnap.floatValue, live, projectFps)
        pauseSnap.floatValue = -1f
        when (action) {
            ScrubLanding.Action.END -> {
                settle?.cancel()
                settle = null
                endScrub()
                return
            }
            ScrubLanding.Action.IGNORE -> {
                if (!state.scrubbing && !state.holdStill) state.pictureAt = null
                return
            }
            ScrubLanding.Action.START -> Unit
        }
        if (se.gendut.klipp.BuildConfig.TEST_HOOKS && se.gendut.klipp.engine.CutTrace.on) se.gendut.klipp.engine.CutTrace.log("scrub", "ph=$ph")
        state.landing = null
        state.scrubbing = true
        startDrive()
        state.holdStill = false
        settle?.cancel()
        settle = scope.launch { land(ph) }
    }

    private fun stopDrive() {
        surfaces.release()
        playback.awaitsDrag = false
        if (dragging != null) playback.endDrag()
        dragging?.cancel()
        dragging = null
        state.dragTarget = null
        state.stillHeld = false
    }

    private fun startDrive() {
        if (dragging != null) return
        se.gendut.klipp.engine.Proxies.scrub(true)
        val key = playback.scrubKey
        val trace = se.gendut.klipp.engine.CutTrace
        val fps = controller.snapshot.fps
        val policy = if (playback.hasContent) trace.playerScrub else "off"
        val meter = key?.let { meters.getOrPut(it) { ScrubDrive.Meter() } } ?: ScrubDrive.Meter()
        val drive = ScrubDrive(fps, policy, meter)
        // the slots where a clip begins or ends, on any video track: over one of them the picture is another
        val edges = state.clips.filter { it.kind == ClipKind.VIDEO && it.enabled }
            .flatMap { listOf(Math.round(it.start.toDouble() * fps), Math.round(it.end.toDouble() * fps)) }.distinct().sorted().toLongArray()
        state.hidePlayer = state.previewCovers
        state.playerScrub = drive.mode == ScrubDrive.Mode.PLAYER
        val frames = DragFrames(playback, state, grades, surfaces, drive, fps, edges)
        dragging = scope.launch { frames.run() }
    }

    private fun endScrub() {
        stopDrive()
        se.gendut.klipp.engine.Proxies.scrub(false)
        state.playerScrub = false
        state.hidePlayer = false
        fallbackTimer?.cancel()
        state.landing = null
        state.scrubbing = false
        state.holdStill = false
        state.pictureAt = null
        state.stillAt = null
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.land(ph: Float) {
        // Known gestures end on lift. Programmatic moves and flings
        // have no up event, so wait for quiet on the slot grid.
        kotlinx.coroutines.delay(ScrubDrive.quietMs(state.playerScrub, state.scrubFinger))
        if (state.scrubFinger) snapshotFlow { state.scrubFinger }.first { !it }
        // this seek's frame on the screen – not any frame, not READY, not a timer (ScrubHandoff): the still
        // stays until then. Its own request id: an earlier seek's frame or pick never ends this wait
        val place = playheadSec(ph)
        if (state.playing || state.live != null || grades?.live != null || state.monitorTime() != place) return
        val slot = Math.round(place * controller.snapshot.fps)
        val log = LandingLog(place, slot, android.os.SystemClock.uptimeMillis())
        stopDrive()
        state.landing = place
        if (!state.previewCovers) surfaces.pair(place, slot, controller.snapshot.fps)
        log.event("seek")
        // One timer for the entire landing, independent of the player's retry deadlines.
        fallbackTimer = launch { fallBack(place, log) }
        HandoffWait(playback, state, ph, place, log) { endScrub() }.run()
    }

    private suspend fun fallBack(place: Double, log: LandingLog) {
        kotlinx.coroutines.delay(ScrubLanding.fallbackDelayMs(android.os.SystemClock.uptimeMillis() - log.start))
        if (state.landing == place && !state.playing && state.live == null && state.monitorTime() == place) {
            log.event("fallback")
            state.holdStill = true
            state.scrubbing = false
            // A failed decoder may wait indefinitely. A ready proxy can rescue it.
            se.gendut.klipp.engine.Proxies.scrub(false)
        }
    }
}

private class LandingLog(private val place: Double, private val slot: Long, val start: Long) {
    fun event(event: String) {
        val trace = se.gendut.klipp.engine.CutTrace
        if (trace.on) trace.log("land", "place=$place slot=$slot $event ms=${android.os.SystemClock.uptimeMillis() - start}")
    }
}

/** The frame-by-frame work of one drag: which picture is shown, and what to ask the player for. */
private class DragFrames(
    private val playback: ProgramPlayback, private val state: EditorState, private val grades: GradeState?,
    private val surfaces: SurfacePairing, private val drive: ScrubDrive, private val fps: Double, private val edges: LongArray,
) {
    private val trace = se.gendut.klipp.engine.CutTrace
    private var lastMode: ScrubDrive.Mode? = null
    private var shown: Long? = null // A still’s pictureAt is never a player receipt.
    private var stamp = Long.MIN_VALUE
    // (from Android 13 the stills draw these moves as the player does; the plan changes when a render is ready)
    private var plan: se.gendut.klipp.engine.LayerPlan? = null
    private var splits = emptySet<Long>()
    private var early = false // (traced: when the released frame alone would have uncovered the player)
    private var layered = false
    private var together = false

    private fun same(a: Long, b: Long): Boolean {
        val i = edges.binarySearch(minOf(a, b) + 1).let { if (it < 0) -it - 1 else it }
        return i == edges.size || edges[i] > maxOf(a, b)
    }

    // (a frame just before an edge is the clip before's, though it rounds to the slot after)
    private fun slotOf(us: Long): Long = Math.round(us * fps / 1e6).let { k -> if (edges.binarySearch(k) >= 0 && us < Math.round(k * 1e6 / fps) - 1) k - 1 else k }

    suspend fun run() {
        while (state.scrubbing && !state.playing && state.live == null && grades?.live == null) {
            step()
            withFrameNanos { }
        }
        state.stillHeld = false
    }

    private fun step() {
        val now = android.os.SystemClock.uptimeMillis()
        val target = Math.round(state.playhead * fps)
        readSplits()
        readReleased(target)
        val sent = state.dragTarget
        val previous = sent?.let { Math.round(it * fps) }
        readLayers(sent, previous)
        val mode = drive.sample(now, state.playhead.toDouble(), shown, !layered || together,
            // (only a picture in sight: behind the still it may take its time)
            otherScene = !state.hidePlayer && shown?.let { !same(it, target) } == true,
            beforeSplit = target in splits)
        if (mode != lastMode) changeMode(mode)
        var held = false
        if (state.playerScrub) {
            if (state.hidePlayer) held = tryReveal(now, target) else early = false
            playback.awaitsDrag = state.hidePlayer
            if (drive.issue(now, target, previous, layered, together)) seekTo(target)
        } else {
            surfaces.release()
            state.dragTarget = null
            early = false
            playback.awaitsDrag = false
        }
        state.stillHeld = held
        showPicture()
    }

    private fun readSplits() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && plan !== playback.shownPlan) {
            val next = playback.shownPlan
            plan = next
            splits = ScrubDrive.splitSlots(next, fps)
        }
    }

    private fun readReleased(target: Long) {
        val frames = se.gendut.klipp.engine.MainFrames
        val frame = frames.released.latest(System.nanoTime())
        if (frame != null && frame.second != stamp) {
            stamp = frame.second
            shown = Math.round((frame.first + frames.originUs) * fps / 1e6)
            if (!state.previewCovers) trace.log("drag", "target=$target shown=$shown")
        }
    }

    private fun readLayers(sent: Double?, previous: Long?) {
        layered = false
        together = previous != null && previous == shown
        if (sent != null) for (receipt in state.dragLayers.values) {
            val ready = receipt(sent) ?: continue
            layered = true
            if (!ready) together = false
        }
    }

    private fun changeMode(mode: ScrubDrive.Mode) {
        trace.log("mode", "$mode reason=${drive.reason} speed=${drive.speed} lag=${drive.lag} rate=${drive.rate}")
        lastMode = mode
        state.playerScrub = mode == ScrubDrive.Mode.PLAYER
        state.hidePlayer = state.previewCovers
    }

    /** With the player hidden behind the still: uncovers it when its frame is right; true: the still is held. */
    private fun tryReveal(now: Long, target: Long): Boolean {
        // Single-player coalescing can already have a newer request in flight.
        val ready = together || shown != null && state.dragLayers.isEmpty()
        val seen = playback.dragDrawn.latest(System.nanoTime() - se.gendut.klipp.engine.ScrubHandoff.MARGIN_NS)?.let { slotOf(it) }
        // (the still's own frame: the still follows the finger, and pictureAt is then its place, not its frame)
        val still = state.stillAt?.let { slotOf(Math.round(it * 1e6)) } ?: state.pictureAt?.let { Math.round(it * fps) }
        if (trace.on && ready && !early && (drive.lag <= 1 || still != null && drive.lag < kotlin.math.abs(target - still))) {
            early = true
            trace.log("drag", "target=$target shown=$shown still=$still seen=$seen released only")
        }
        if (ScrubDrive.reveals(ready, seen, target, still, ::same, drive.onward)) {
            trace.log("drag", "target=$target seen=$seen still=$still reveal")
            state.hidePlayer = false
        }
        // (never a still of another clip than the one the finger is on)
        return state.hidePlayer && still != null && same(still, target) && drive.holds(now, seen, still)
    }

    private fun seekTo(target: Long) {
        val sec = target / fps
        state.dragTarget = sec
        surfaces.pair(sec, target, fps)
        if (trace.on) trace.log("dragseek", "slot=$target")
        playback.dragSeek(sec)
        state.dragSeeks.values.forEach { it(sec) }
    }

    private fun showPicture() {
        val picture = shown
        if (picture != null && (state.playerScrub && !state.hidePlayer || !state.previewCovers))
            state.pictureAt = (picture / fps).toFloat()
    }
}

/** Waits for the landing seek's own frame, and lets the still go when it is on the screen. */
private class HandoffWait(
    private val playback: ProgramPlayback, private val state: EditorState, private val ph: Float, private val place: Double,
    private val log: LandingLog, private val endScrub: () -> Unit,
) {
    private var id = 0
    private var soughtAgain = false
    // tries while the still is held (KEEP_STILL): the player rebuilt, then sought again at growing gaps
    private var holdTries = 0

    suspend fun run() {
        id = playback.scrubSeek(place)
        while (true) {
            val v = snapshotFlow { playback.handoffView }.first { it.request != id || it.phase.final }
            // (another seek took over – its own wait follows)
            if (v.request != id) {
                endScrub()
                return
            }
            when (se.gendut.klipp.engine.ScrubHandoff.Policy.next(v.phase, soughtAgain)) {
                se.gendut.klipp.engine.ScrubHandoff.Policy.Action.DROP_STILL -> {
                    dropStill(v)
                    return
                }
                se.gendut.klipp.engine.ScrubHandoff.Policy.Action.SEEK_AGAIN -> {
                    soughtAgain = true
                    id = playback.scrubSeek(playheadSec(ph))
                }
                se.gendut.klipp.engine.ScrubHandoff.Policy.Action.KEEP_STILL -> keepStill()
                se.gendut.klipp.engine.ScrubHandoff.Policy.Action.END -> {
                    endScrub()
                    return
                }
            }
        }
    }

    private suspend fun dropStill(v: se.gendut.klipp.engine.ScrubHandoff.View) {
        // (the player's own picture in sight: it is this place's – the titles with it)
        if (!state.previewCovers) state.pictureAt = ph
        // not before the frame's own release time and a margin (see ScrubHandoff.dropAt)
        val waitMs = (v.dropAtNs - System.nanoTime()) / 1_000_000
        if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
        // nor before every layer above has this place's frame: the main player's frame alone let
        // a layer's frame from before the scrub show for 2 s (the vivo, 4K APV over 4K APV)
        if (!se.gendut.klipp.engine.CutTrace.before588) waitForLayers()
        log.event("drop")
        endScrub()
    }

    private fun waitingLayers() = state.layerAtTarget.filterValues { !it() }.keys

    private suspend fun waitForLayers() {
        val pending = waitingLayers()
        if (pending.isNotEmpty()) {
            log.event("waiting=$pending")
            // Texture timestamps are not snapshot state. Poll only during the bounded handoff.
            if (kotlinx.coroutines.withTimeoutOrNull(LAYERS_WAIT_MS) {
                    while (state.layerAtTarget.values.any { !it() }) withFrameNanos { }
                } == null) {
                log.event("timeout=${waitingLayers()}")
                se.gendut.klipp.CrashReport.note("scrub at $place s: layers ${waitingLayers()} without their frame – the still leaves anyway")
            }
        }
    }

    // the still is this place's own frame and stays – sharp now (the quick small one of the scrub
    // stayed for good: "it never lands", the vivo with 4K APV) – while the player is tried again:
    // rebuilt first (a paused player stuck after the seek), then sought again at growing gaps
    private suspend fun keepStill() {
        se.gendut.klipp.CrashReport.note("scrub at %.3f s: no frame of the player's twice – a sharp still, try %d".format(java.util.Locale.ROOT, ph, holdTries + 1))
        // (the titles stay where they are until the still or the player's frame is shown – LivePreview
        // puts them at the still's place once it covers)
        log.event("hold")
        val gap = HOLD_RETRY_MS.getOrNull(holdTries)
        // (a frame on its way – released, its picture being finished – is waited for, not cut off)
        val wake: (se.gendut.klipp.engine.ScrubHandoff.View) -> Boolean = {
            it.request != id || it.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.CONFIRMED ||
                it.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.CANCELLED || it.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.RELEASED
        }
        val came = if (gap == null) snapshotFlow { playback.handoffView }.first { wake(it) }
            else kotlinx.coroutines.withTimeoutOrNull(gap) { snapshotFlow { playback.handoffView }.first { wake(it) } }
        // (the view may have moved on before the flow delivered it: a frame on its way is not cut off)
        if (came == null && frameOnItsWay()) {
            awaitFinal()
        } else if (came == null) {
            tryPlayerAgain()
        } else if (came.request == id && came.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.RELEASED) {
            awaitFinal()
        }
    }

    private fun frameOnItsWay(): Boolean =
        playback.handoffView.let { it.request == id && (it.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.RELEASED || it.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.CONFIRMED) }

    private suspend fun awaitFinal() {
        snapshotFlow { playback.handoffView }.first { it.request != id || it.phase.final }
    }

    // the first: a new player at the place – its own paused pick is this request's
    // (a frame of it, late, still confirms); then a seek of its own each time
    private fun tryPlayerAgain() {
        if (holdTries == 0) {
            playback.renew(playheadSec(ph))
            // (a rebuild that sought plainly called the wait off: a seek of the scrub's own then)
            if (playback.handoffView.let { it.request == id && it.phase == se.gendut.klipp.engine.ScrubHandoff.Phase.CANCELLED }) id = playback.scrubSeek(playheadSec(ph))
        } else id = playback.scrubSeek(playheadSec(ph))
        holdTries++
    }
}

/** Watches one run of playback for a player that stands still. */
private class StallWatch(
    private val playback: ProgramPlayback, private val state: EditorState, private val onError: (String) -> Unit,
) {
    private val watch = BufferingWatch()
    private val pressed = android.os.SystemClock.uptimeMillis()
    private var started = false
    private var last = playback.player.currentPosition

    suspend fun run() {
        while (state.playing) {
            kotlinx.coroutines.delay(if (started) 100L else 50L)
            if (!state.playing) break
            poll()
        }
    }

    private fun poll() {
        val p: Player = playback.player
        val now = p.currentPosition
        val time = android.os.SystemClock.uptimeMillis()
        if (!started && p.isPlaying && now != last) {
            started = true
            CrashReport.note("start: moving after ${time - pressed} ms")
        }
        last = now
        val blocked = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady &&
            p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            !se.gendut.klipp.engine.mix.MixPreview.anyWaiting &&
            (started || time - pressed >= 1500L)
        // Wall time, independent of display refresh. A suppressed
        // player or a pending start is allowed to stand still.
        val ready = p.playbackState == Player.STATE_READY && p.isPlaying &&
            !playback.startPending && !se.gendut.klipp.engine.mix.MixPreview.anyWaiting
        val action = watch.poll(time, now, p.isPlaying, blocked, ready, p.bufferedPosition, playback.seeksAsked, if (blocked) playback.decoderWork() else -1L)
        if (watch.stable) playback.onStableProgress()
        act(action, p, now)
    }

    private fun act(action: BufferingWatch.Action, p: Player, now: Long) {
        when (action) {
            BufferingWatch.Action.WAIT -> Unit
            BufferingWatch.Action.NUDGE, BufferingWatch.Action.REBUILD -> {
                val on = action == BufferingWatch.Action.NUDGE && playback.nudgeOn()
                if (!on) watch.rebuilt()
                CrashReport.note("stall: ${if (on) "a frame on" else "rebuild"} at $now ms (buffered ${p.bufferedPosition}); loads: ${se.gendut.klipp.engine.Perf.asksLine()}")
                if (!on) playback.recoverBuffering()?.let { message ->
                    state.playing = false
                    onError(Str.t(R.string.realmode_playback_error, message))
                }
            }
            BufferingWatch.Action.STOP -> {
                CrashReport.note("stall: stopped after retry at $now ms")
                state.playing = false
                onError(Str.t(R.string.playback_stalled))
            }
        }
    }
}

private fun summarizePlaybackRun(controller: ProjectController, onError: (String) -> Unit) {
    SyncStats.summary()?.let { CrashReport.note(it + " (GPU priority ${androidx.media3.effect.KlippPriority.granted ?: "–"})") }
    // Suggest a lower setting only after sustained late frames.
    // Keep the user's playback quality and the export untouched.
    val seq = controller.snapshot.sequence
    if (!SyncStats.previewHintGiven && seq != null && SyncStats.fellBehind(controller.snapshot.fps)) {
        val suggested = lowerPreviewShort(minOf(seq.width, seq.height), se.gendut.klipp.engine.VideoPipeline.previewShort)
        if (suggested != null) {
            SyncStats.previewHintGiven = true
            onError(Str.t(R.string.preview_full_falls_behind, suggested.toString()))
        }
    }
}

// the volume slider is audible while dragging – on that clip alone, raising too (see LiveLevel)
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun LiveLevelSync(controller: ProjectController, playback: ProgramPlayback, state: EditorState) {
    LaunchedEffect(playback) {
        // (and the volume line in the timeline: its change at the playhead)
        snapshotFlow { Triple(state.live, state.liveLevelDelta, state.liveLevelClip) }.collect { (live, line, lineClip) ->
            val committed = live?.takeIf { it.isAudio }?.let { controller.props(it.id)?.levelDb }
            val project = controller.currentId
            when {
                line != null && lineClip != null -> se.gendut.klipp.engine.LiveLevel.set(project, lineClip, line)
                live != null && committed != null -> se.gendut.klipp.engine.LiveLevel.set(project, live.id, live.levelDb - committed)
                else -> se.gendut.klipp.engine.LiveLevel.clear()
            }
            // (F68: the continuous mix hears the same drag through its live controls)
            when {
                line != null && lineClip != null -> playback.mixPreview.liveLevel(lineClip, line)
                live != null && committed != null -> playback.mixPreview.liveLevel(live.id, (live.levelDb - committed).toFloat())
                else -> playback.mixPreview.liveLevel(null, null)
            }
        }
    }
}

@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun ProjectSwitchSync(controller: ProjectController, playback: ProgramPlayback) {
    // another project: its clips' ids are its own – no drag of the one before is heard on them, and a scrub of the one
    // before waits for no frame
    LaunchedEffect(playback, controller.currentId) {
        se.gendut.klipp.engine.LiveLevel.clear()
        playback.project = controller.currentId
        playback.cancelHandoff()
    }
    // the preview closed in the middle of a drag or a scrub: nothing stays dragged, nothing waits
    androidx.compose.runtime.DisposableEffect(playback) { onDispose { se.gendut.klipp.engine.LiveLevel.clear(); playback.cancelHandoff() } }
}

// ------------------------------------------------------------------ media panel

// The files app (Storage Access Framework) instead of the photo picker – the photo picker hides the files' names (a
// clip came in as "1000012345.mp4"); here a clip keeps its name (VID_20261121_165645.mp4) and can be picked from any
// folder. The read permission is kept across restarts as before (takePersistableUriPermission in import). It opens in
// the camera's folder (DCIM/Camera), not wherever the files app was last.
@Composable
fun rememberVideoPicker(onPicked: (List<Uri>) -> Unit) =
    rememberLauncherForActivityResult(OpenVideos()) { onPicked(it) }

private class OpenVideos : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: android.content.Context, input: Array<String>): android.content.Intent =
        super.createIntent(context, input).apply {
            if (android.os.Build.VERSION.SDK_INT >= 26) putExtra(
                android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADCIM%2FCamera"),
            )
        }
}

// Video, pictures and sound, and files the provider has no type for: that is how .CRAW comes (application/octet-stream)
// – "*/*" showed every document, subtitles and packages among the videos
fun videoRequest() = arrayOf("video/*", "image/*", "audio/*", "application/octet-stream")

// ------------------------------------------------------------------ source monitor

internal fun sourceRestart(markIn: Double?, duration: Double, frame: Double): Double =
    markIn?.takeIf { it >= 0.0 && it < duration - frame } ?: 0.0

internal fun sourceAspect(width: Int, height: Int): Float =
    if (width > 0 && height > 0) width.toFloat() / height else 16f / 9f

/**
 * The Source monitor takes the Program monitor's place at the top; the timeline stays visible below so you
 * see where the media lands and can move the playhead there before inserting.
 */
@OptIn(UnstableApi::class)
@Composable
fun SourcePanel(
    m: MediaInfo,
    uri: Uri,
    source: SourcePlayback,
    state: EditorState,
    setMarks: suspend (Double?, Double?) -> Boolean,
    edit: (overwrite: Boolean, onDone: () -> Unit) -> Unit,
    onClose: () -> Unit,
    /** The magnetic timeline: connect the marked part above the storyline at the playhead (null = no Connect button). */
    connect: ((onDone: () -> Unit) -> Unit)? = null,
    /** The magnetic timeline: replace the selected storyline clip (or the one at the playhead) with the source. */
    replace: ((onDone: () -> Unit) -> Unit)? = null,
    /** Fill the given height (landscape column): the picture takes what the controls leave. */
    fill: Boolean = false,
    /** The clip's transcript: the Text view picks sentences as in/out (null = no text view). */
    text: SourceText? = null,
    onFullscreen: (() -> Unit)? = null,
) {
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    // the same clip already loaded (e.g. after the phone was rotated) → continue where we were
    val posState = remember(m) { mutableStateOf(if (source.currentItem == m.id) source.positionSec else (m.markIn ?: 0.0)) }
    // (the rate the frames are at, measured from the file when probed – see MediaProbe.rateOf; the marks are stored on
    // the same frames, see MediaProbe.markRate)
    val fps = se.gendut.klipp.engine.MediaProbe.markRate(uri, m) ?: m.fps
    val frame = 1.0 / (if (fps > 1) fps else 25.0)
    val markInState = remember(m) { mutableStateOf(m.markIn) }
    // (the stored Out is one of the engine's frames short of the clip's end: shown as the start of this monitor's last
    // frame – again when a probe changes the rate – see FrameTime.shownMarkOut)
    val markOutState = remember(m, fps) { mutableStateOf(m.markOut?.let { se.gendut.klipp.engine.FrameTime.shownMarkOut(it, fps, m.fps.takeIf { m.hasVideo }) }) }
    val playingState = remember(m) { mutableStateOf(false) }
    // the Text view instead of the picture, and its marked sentences
    val textModeState = remember(m) { mutableStateOf(text != null && state.sourceInText) }
    LaunchedEffect(m) { state.sourceInText = false }
    // (with the words they were marked in: a transcript changed while the picture was shown names other sentences)
    val sentencesState = remember(m) { mutableStateOf<SentenceMarks?>(null) }
    val ui = remember(posState, markInState, markOutState, playingState, textModeState, sentencesState) {
        SourceUi(posState, markInState, markOutState, playingState, textModeState, sentencesState)
    }
    SourcePlaybackEffects(m, uri, source, state, ui, frame)
    val actions = SourceActions(m, source, ui, scope, haptics, setMarks, edit, onClose, connect, replace)

    // Portrait shares the space below the app bar with the timeline. Leave room for its tools, ruler and tracks.
    val panel = if (fill) Modifier.fillMaxHeight() else Modifier.layout { measurable, c ->
        val reserve = if (c.hasBoundedHeight) minOf(200.dp.roundToPx(), c.maxHeight / 3) else 0
        val child = measurable.measure(c.copy(maxHeight = (c.maxHeight - reserve).coerceAtLeast(c.minHeight)))
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }
    Column(Modifier.fillMaxWidth().then(panel).background(K.Bg)) {
        SourceHeader(m, fps, ui, text, haptics, onClose)
        SourceViewport(m, uri, source, ui, actions, haptics, frame, fill, text, onFullscreen)
        // Scrub bar with in/out (not for a picture: it has no time – its clip gets the default length, then trimmed)
        if (!m.still) ScrubBar(
            duration = m.duration, pos = ui.pos, markIn = ui.markIn, markOut = ui.markOut,
            onScrub = { ui.playing = false; actions.seek(it) },
            onMoveIn = { ui.markIn = it; ui.sentencesMarked = null }, onMoveOut = { ui.markOut = it; ui.sentencesMarked = null },
            onMarksDone = { actions.pushMarks() },
        )
        val len = ((ui.markOut ?: m.duration) - (ui.markIn ?: 0.0)).coerceAtLeast(0.0) + if (ui.markOut != null) frame else 0.0
        // Transport + insert/overwrite in one row
        if (!m.still) SourceTransport(ui, actions, haptics, frame, len, fps)
        // where Insert and Overwrite put the source: the target tracks (their names lit on the timeline) – said here, by
        // the buttons, before the edit: a piece of music overwrote the camera's sound on A1 for whoever had not found
        // that a tap on a track's name chooses the target (the magnetic timeline's edits go to the storyline instead)
        if (connect == null) SourceTargetHint(m, state)
        SourceEditButtons(m, actions, canConnect = connect != null, canReplace = replace != null)
    }
}

/** The source monitor's own state, shared by its parts. */
@androidx.compose.runtime.Stable
private class SourceUi(
    posState: androidx.compose.runtime.MutableState<Double>, markInState: androidx.compose.runtime.MutableState<Double?>,
    markOutState: androidx.compose.runtime.MutableState<Double?>, playingState: androidx.compose.runtime.MutableState<Boolean>,
    textModeState: androidx.compose.runtime.MutableState<Boolean>, sentencesState: androidx.compose.runtime.MutableState<SentenceMarks?>,
) {
    var pos by posState
    var markIn by markInState
    var markOut by markOutState
    var playing by playingState
    var textMode by textModeState
    var sentencesMarked by sentencesState
}

private class SourceActions(
    private val m: MediaInfo, private val source: SourcePlayback, private val ui: SourceUi,
    private val scope: kotlinx.coroutines.CoroutineScope, private val haptics: Haptics,
    private val setMarks: suspend (Double?, Double?) -> Boolean,
    private val edit: (overwrite: Boolean, onDone: () -> Unit) -> Unit,
    private val onClose: () -> Unit,
    private val connect: ((onDone: () -> Unit) -> Unit)?,
    private val replace: ((onDone: () -> Unit) -> Unit)?,
) {
    fun seek(t: Double) { ui.pos = t.coerceIn(0.0, m.duration); source.seek(ui.pos) }
    fun pushMarks() { scope.launch { setMarks(ui.markIn, ui.markOut) } }
    fun doEdit(overwrite: Boolean, connecting: Boolean = false, replacing: Boolean = false) {
        ui.playing = false
        haptics.confirm()
        scope.launch {
            if (!setMarks(ui.markIn, ui.markOut)) return@launch
            // picking by text: stay in the source for the next sentences (the timeline playhead moved past the new clip)
            val done = { if (ui.textMode) ui.sentencesMarked = null else onClose() }
            val c = connect
            val r = replace
            if (replacing && r != null) r(done) else if (connecting && c != null) c(done) else edit(overwrite, done)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SourcePlaybackEffects(m: MediaInfo, uri: Uri, source: SourcePlayback, state: EditorState, ui: SourceUi, frame: Double) {
    // (a picture has nothing to play: shown as an image, the player let go)
    // (the file too: a RAW clip's placeholder gives way to its develop while it is open here)
    LaunchedEffect(m, uri) { state.playing = false; if (m.still) source.close() else source.open(m.id, uri, ui.pos) }
    LaunchedEffect(ui.playing) {
        if (ui.playing) {
            // ExoPlayer stays ended on play() until it is explicitly repositioned.
            if (source.player.playbackState == Player.STATE_ENDED || (m.duration > 0 && ui.pos >= m.duration)) {
                ui.pos = sourceRestart(ui.markIn, m.duration, frame)
                source.seek(ui.pos)
            }
            source.player.play()
            while (ui.playing) {
                withFrameNanos { }
                ui.pos = source.positionSec
                // (the player paused itself too: headphones pulled out, a call, the app in the background)
                if (source.player.playbackState == Player.STATE_ENDED || !source.player.playWhenReady) ui.playing = false
            }
        } else source.player.pause()
    }
}

@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SourceHeader(m: MediaInfo, fps: Double, ui: SourceUi, text: SourceText?, haptics: Haptics, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundIcon(Ic.Back, stringResource(R.string.realmode_close_source)) { ui.playing = false; onClose() }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.realmode_source_title, m.name), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            // (a sound file has no picture size or frame rate: it read "0×0 · 25,00 fps")
            Text(when {
                m.still -> "${m.width}×${m.height} · ${stringResource(R.string.realmode_source_picture)}"
                !m.hasVideo -> "${stringResource(R.string.medialibrary_kind_audio)} · ${durText(m.duration)}"
                else -> "${m.width}×${m.height} · ${"%.2f".format(fps)} fps · ${durText(m.duration)}"
            }, color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1)
        }
        Text(
            // (in the clip's own frame rate: at the project's, a frame step in a 30 fps clip often showed the same number)
            formatTcAt(ui.pos, fps), color = K.OnSurface, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(end = 4.dp)
        )
        if (text != null && !m.still) {
            val bg by androidx.compose.animation.animateColorAsState(if (ui.textMode) K.Primary else Color.Transparent, label = "tx")
            Box(
                Modifier.padding(end = 6.dp).size(40.dp).clip(RoundedCornerShape(20.dp)).background(bg)
                    .clickable(onClickLabel = stringResource(if (ui.textMode) R.string.source_show_picture else R.string.source_show_text)) { haptics.tick(); ui.textMode = !ui.textMode }
                    .testTag("source:text"),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.Transcript, stringResource(R.string.source_text), tint = if (ui.textMode) K.OnPrimary else K.OnSurface, modifier = Modifier.size(20.dp)) }
        }
    }
}

/** The source's image (or the clip as text). */
@OptIn(UnstableApi::class)
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun androidx.compose.foundation.layout.ColumnScope.SourceViewport(
    m: MediaInfo, uri: Uri, source: SourcePlayback, ui: SourceUi, actions: SourceActions, haptics: Haptics, frame: Double,
    fill: Boolean, text: SourceText?, onFullscreen: (() -> Unit)?,
) {
    // Measure the buttons and scrub bar first. Fit the source inside the remaining height.
    val area = Modifier.fillMaxWidth().weight(1f, fill = fill).then(when {
        fill -> Modifier
        ui.textMode -> Modifier.height(300.dp)
        else -> Modifier.layout { measurable, c ->
            val height = (c.maxWidth / sourceAspect(m.width, m.height)).toInt().coerceIn(c.minHeight, c.maxHeight)
            val child = measurable.measure(c.copy(minHeight = height, maxHeight = height))
            layout(child.width, child.height) { child.placeRelative(0, 0) }
        }
    })
    val expand = if (onFullscreen != null && m.hasVideo && !m.still && !ui.textMode)
        Modifier.pointerInput(m.id) {
            detectTapGestures(onDoubleTap = { haptics.confirm(); ui.playing = false; onFullscreen() })
        } else Modifier
    Box(area.background(Color.Black).then(expand).testTag("source:picture")) {
        if (m.still) StillPreview(uri, Modifier.fillMaxSize())
        // (not under the text: it would take the touches beside the sentences)
        else if (soundSource(m)) { if (!ui.textMode) SourceWave(uri, m.duration, { ui.pos }, ui.markIn, ui.markOut, { ui.playing = false; actions.seek(it) }, Modifier.fillMaxSize()) }
        else FitPlayerSurface(source.player, Modifier.fillMaxSize())
        if (ui.textMode && text != null) SourceTextView(
            m.id, m.duration, frame, text, ui.pos, Modifier.fillMaxSize(),
            selection = ui.sentencesMarked, onSelect = { ui.sentencesMarked = it },
            onMarks = { a, b -> ui.markIn = a; ui.markOut = b; actions.pushMarks() },
            onSeek = { ui.playing = false; actions.seek(it) },
        )
    }
}

@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SourceTransport(ui: SourceUi, actions: SourceActions, haptics: Haptics, frame: Double, len: Double, fps: Double) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RoundIcon(Ic.MarkIn, stringResource(R.string.realmode_mark_in), haptic = false, label = stringResource(R.string.placement_in)) {
            ui.markIn = ui.pos
            val out = ui.markOut
            if (out != null && out < ui.pos) ui.markOut = null
            haptics.confirm(); actions.pushMarks()
        }
        RoundIcon(Ic.Prev, stringResource(R.string.realmode_previous_frame)) { ui.playing = false; actions.seek(ui.pos - frame) }
        val bg = K.Primary
        Box(
            Modifier.size(56.dp, 44.dp).clip(RoundedCornerShape(if (ui.playing) 22.dp else 14.dp)).background(bg)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { haptics.confirm(); ui.playing = !ui.playing },
            contentAlignment = Alignment.Center
        ) { Icon(if (ui.playing) Ic.Pause else Ic.Play, stringResource(if (ui.playing) R.string.realmode_pause else R.string.realmode_play), tint = K.OnPrimary, modifier = Modifier.size(24.dp)) }
        RoundIcon(Ic.Next, stringResource(R.string.realmode_next_frame)) { ui.playing = false; actions.seek(ui.pos + frame) }
        RoundIcon(Ic.MarkOut, stringResource(R.string.realmode_mark_out), haptic = false, label = stringResource(R.string.placement_out)) {
            ui.markOut = ui.pos
            val mark = ui.markIn
            if (mark != null && mark > ui.pos) ui.markIn = null
            haptics.confirm(); actions.pushMarks()
        }
        Spacer(Modifier.weight(1f))
        Text(sourceLengthTc(len, fps), color = K.OnSurfaceVar, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SourceTargetHint(m: MediaInfo, state: EditorState) {
    sourceTargets(m, state)?.let { to ->
        Text(stringResource(R.string.realmode_edit_target, to), color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("source:target"))
    }
}

@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SourceEditButtons(m: MediaInfo, actions: SourceActions, canConnect: Boolean, canReplace: Boolean) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        if (canConnect && soundSource(m)) {
            EditButton(stringResource(R.string.magnetic_connect), Ic.LiftUp, K.Primary, K.OnPrimary,
                RoundedCornerShape(24.dp), Modifier.weight(1f).testTag("source:connect")) { actions.doEdit(false, connecting = true) }
        } else {
            // the magnetic timeline: connect above the storyline first (as its edits go: connect, insert, overwrite)
            if (canConnect) EditButton(stringResource(R.string.magnetic_connect), Ic.LiftUp, K.SurfaceHighest, K.OnSurface, RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp, topEnd = 6.dp, bottomEnd = 6.dp), Modifier.weight(1f).testTag("source:connect"), compact = true) { actions.doEdit(false, connecting = true) }
            EditButton(stringResource(R.string.realmode_insert), Ic.Split, K.SurfaceHighest, K.OnSurface, RoundedCornerShape(topStart = if (canConnect) 6.dp else 24.dp, bottomStart = if (canConnect) 6.dp else 24.dp, topEnd = 6.dp, bottomEnd = 6.dp), Modifier.weight(1f), compact = canConnect) { actions.doEdit(false) }
            EditButton(stringResource(R.string.realmode_overwrite), Ic.Overwrite, K.SurfaceHigh, K.OnSurface, RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = if (canReplace) 6.dp else 24.dp, bottomEnd = if (canReplace) 6.dp else 24.dp), Modifier.weight(1f), compact = canConnect) { actions.doEdit(true) }
            if (canReplace) EditButton(stringResource(R.string.realmode_replace), Ic.Copy, K.SurfaceHigh, K.OnSurface, RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 24.dp, bottomEnd = 24.dp), Modifier.weight(1f).testTag("source:replace"), compact = true) { actions.doEdit(false, replacing = true) }
        }
    }
}

internal fun soundSource(m: MediaInfo) = !m.hasVideo && !m.still

/**
 * The tracks an edit from the source goes to, by name ("V1 + A3"): the target video track for its picture, the target
 * audio track for its sound – one of them for a file with only that. Null when the tracks aren't known.
 */
internal fun sourceTargets(m: MediaInfo, state: EditorState): String? {
    val v = state.tracks.getOrNull(state.targetVideo)?.takeIf { it.kind == TrackKind.VIDEO && (m.hasVideo || m.still) }?.name
    val a = state.tracks.getOrNull(state.targetAudio)?.takeIf { it.kind == TrackKind.AUDIO && m.hasAudio && !m.still }?.name
    return listOfNotNull(v, a).takeIf { it.isNotEmpty() }?.joinToString(" + ")
}

/** A picture in the source monitor: the whole picture, fitted. */
@Composable
private fun StillPreview(uri: Uri, modifier: Modifier) {
    val ctx = LocalContext.current
    val img by produceState<ImageBitmap?>(null, uri) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.Stills.thumbnail(ctx, uri, 1600)?.asImageBitmap() }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

@Composable
private fun EditButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, bg: Color, fg: Color, shape: RoundedCornerShape, modifier: Modifier, compact: Boolean = false, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Row(
        modifier.pressPop(src, 0.92f)
            .height(48.dp).clip(shape).background(bg)
            .clickable(interactionSource = src, indication = null) {
                onClick()
            }
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // (three buttons share the row on the magnetic timeline: smaller)
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 18.dp else 22.dp))
        Spacer(Modifier.width(if (compact) 5.dp else 8.dp))
        // (four of them share the row when a clip is selected on the magnetic timeline: the name shrinks to its room
        // before it is cut)
        val top = if (compact) 13.sp else 16.sp
        androidx.compose.foundation.text.BasicText(
            label, color = { fg }, maxLines = 1, softWrap = false,
            style = androidx.compose.ui.text.TextStyle(
                fontSize = top, fontWeight = FontWeight.Bold, fontFamily = Type.Plain,
            ),
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = top, stepSize = 0.5.sp),
        )
    }
}

/**
 * Scrub bar. Drag anywhere to scrub. The in and out points have large tabs below the track that can be
 * grabbed (32 dp each way). Dragging the finger down away from the bar halves the speed step by step
 * (½, ¼, ⅛ …, see [ScrubTiers]) – for precise points.
 */
@Composable
fun ScrubBar(
    duration: Double,
    pos: Double,
    markIn: Double?,
    markOut: Double?,
    onScrub: (Double) -> Unit,
    onMoveIn: (Double) -> Unit,
    onMoveOut: (Double) -> Unit,
    onMarksDone: () -> Unit,
) {
    val haptics = rememberHaptics()
    // The gesture must NOT restart when the points change mid-drag (the bug in 0.4) – read current values here.
    val curIn = androidx.compose.runtime.rememberUpdatedState(markIn)
    val curOut = androidx.compose.runtime.rememberUpdatedState(markOut)
    val curPos = androidx.compose.runtime.rememberUpdatedState(pos)
    val curDur = androidx.compose.runtime.rememberUpdatedState(duration)
    val scrub = androidx.compose.runtime.rememberUpdatedState(onScrub)
    val moveIn = androidx.compose.runtime.rememberUpdatedState(onMoveIn)
    val moveOut = androidx.compose.runtime.rememberUpdatedState(onMoveOut)
    val done = androidx.compose.runtime.rememberUpdatedState(onMarksDone)
    val dragging = remember { mutableStateOf(0) } // 0 = scrub, 1 = in, 2 = out
    val tier = remember { mutableStateOf(0) }
    val grow = animateFloatAsState(if (dragging.value != 0) 1f else 0f, spring(0.4f, 600f), label = "g")
    val input = remember { ScrubBarInput(curIn, curOut, curPos, curDur, scrub, moveIn, moveOut, done, dragging, tier, haptics) }
    Box(
        Modifier.fillMaxWidth().height(84.dp).padding(horizontal = 20.dp)
            .testTag("scrub")
            .pointerInput(Unit) { awaitEachGesture { scrubGesture(input) } }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val h = 14.dp.toPx()
            val top = 22.dp.toPx() - h / 2
            val w = size.width
            drawRoundRect(K.SurfaceHighest, Offset(0f, top), Size(w, h), CornerRadius(h / 2))
            val a = markIn ?: 0.0
            val b = markOut ?: duration
            if (markIn != null || markOut != null) {
                drawRoundRect(K.PrimaryContainer, Offset(scrubX(a, duration, w), top), Size((scrubX(b, duration, w) - scrubX(a, duration, w)).coerceAtLeast(2f), h), CornerRadius(h / 2))
            }
            markIn?.let { drawMarkHandle(scrubX(it, duration, w), top, h, dragging.value == 1, grow, left = true) }
            markOut?.let { drawMarkHandle(scrubX(it, duration, w), top, h, dragging.value == 2, grow, left = false) }
            val px = scrubX(pos, duration, w)
            drawRoundRect(K.OnSurface, Offset(px - 1.5.dp.toPx(), 0f), Size(3.dp.toPx(), top + h + 4.dp.toPx()), CornerRadius(2.dp.toPx()))
            drawCircle(K.OnSurface, 6.dp.toPx(), Offset(px, 4.dp.toPx()))
        }
        ScrubSpeedBadge(tier.value, Modifier.align(Alignment.TopCenter))
    }
}

private fun scrubX(t: Double, duration: Double, width: Float): Float = (t / duration * width).toFloat()

/** In/out: a bar through the track + a large tab below. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMarkHandle(
    cx: Float, top: Float, h: Float, active: Boolean, grow: androidx.compose.runtime.State<Float>, left: Boolean,
) {
    val g = if (active) grow.value else 0f
    val bw = (4f + 2f * g).dp.toPx()
    drawRoundRect(K.Primary, Offset(cx - bw / 2, top - 6.dp.toPx()), Size(bw, h + 12.dp.toPx()), CornerRadius(bw / 2))
    val tw = (26f + 6f * g).dp.toPx()
    val th = (30f + 4f * g).dp.toPx()
    val tx = if (left) cx - tw + bw / 2 else cx - bw / 2
    drawRoundRect(
        if (active) K.PrimarySoft else K.Primary,
        Offset(tx, top + h + 6.dp.toPx()), Size(tw, th),
        CornerRadius(10.dp.toPx())
    )
    // grip lines
    val gx = tx + tw / 2
    for (i in -1..1) drawLine(K.OnPrimary, Offset(gx + i * 4.dp.toPx(), top + h + 14.dp.toPx()), Offset(gx + i * 4.dp.toPx(), top + h + 28.dp.toPx()), 1.5.dp.toPx())
}

/** The scrub bar's current values and callbacks, as the running gesture reads them. */
private class ScrubBarInput(
    val curIn: androidx.compose.runtime.State<Double?>, val curOut: androidx.compose.runtime.State<Double?>,
    val curPos: androidx.compose.runtime.State<Double>, val curDur: androidx.compose.runtime.State<Double>,
    val scrub: androidx.compose.runtime.State<(Double) -> Unit>, val moveIn: androidx.compose.runtime.State<(Double) -> Unit>,
    val moveOut: androidx.compose.runtime.State<(Double) -> Unit>, val done: androidx.compose.runtime.State<() -> Unit>,
    val dragging: androidx.compose.runtime.MutableState<Int>, val tier: androidx.compose.runtime.MutableState<Int>, val haptics: Haptics,
) {
    /** What a finger down at [x] takes: 0 = scrub, 1 = in, 2 = out. */
    fun grabbed(x: Float, width: Float, dur: Double, grab: Float): Int {
        val dIn = curIn.value?.let { abs(x - scrubX(it, dur, width)) } ?: Float.MAX_VALUE
        val dOut = curOut.value?.let { abs(x - scrubX(it, dur, width)) } ?: Float.MAX_VALUE
        return when {
            dIn <= grab && dIn <= dOut -> 1
            dOut <= grab -> 2
            else -> 0
        }
    }

    fun move(tt: Double) {
        when (dragging.value) {
            0 -> scrub.value(tt)
            1 -> moveIn.value(curOut.value?.let { minOf(tt, it) } ?: tt)
            else -> moveOut.value(curIn.value?.let { maxOf(tt, it) } ?: tt)
        }
    }
}

private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.scrubGesture(input: ScrubBarInput) {
    val haptics = input.haptics
    val down = awaitFirstDown()
    val w = size.width.toFloat()
    val dur = input.curDur.value
    input.dragging.value = input.grabbed(down.position.x, w, dur, 32.dp.toPx())
    val anchorT = when (input.dragging.value) { 1 -> input.curIn.value!!; 2 -> input.curOut.value!!; else -> (down.position.x / w * dur).coerceIn(0.0, dur) }
    // finer the further down the finger goes (re-anchored at each step so nothing jumps)
    val tiers = ScrubTiers(32.dp.toPx(), 48.dp.toPx())
    tiers.start(down.position.x, down.position.y, anchorT)
    // (a finger held still wanders: see FingerLeash)
    val leash = FingerLeash.of(this)
    leash.start(down.position.x, down.uptimeMillis)
    if (input.dragging.value == 0) input.scrub.value(anchorT) else haptics.tick()
    var snapped = false
    down.consume()
    while (true) {
        val ev = awaitPointerEvent()
        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
        if (!c.pressed) break
        var tt = tiers.at(if (input.dragging.value == 0) leash.at(c.position.x, c.uptimeMillis) else c.position.x, c.position.y, dur / w).coerceIn(0.0, dur)
        if (tiers.changed) { input.tier.value = tiers.tier; haptics.tick() }
        if (input.dragging.value != 0 && abs(scrubX(tt, dur, w) - scrubX(input.curPos.value, dur, w)) < 10.dp.toPx()) {
            if (!snapped) haptics.tick(); snapped = true; tt = input.curPos.value
        } else snapped = false
        input.move(tt)
        c.consume()
    }
    if (input.dragging.value != 0) { haptics.confirm(); input.done.value() }
    input.dragging.value = 0
    input.tier.value = 0
}

// ------------------------------------------------------------------ export

@Composable
fun ExportOverlay(progress: Int?, modifier: Modifier = Modifier, mixing: Int? = null, checking: Int? = null, film: Int? = null, onCancel: () -> Unit = {}) {
    AnimatedVisibility(progress != null, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        Box(Modifier.fillMaxSize().background(Color(0xCC000000)).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }, contentAlignment = Alignment.Center) {
            Column(
                Modifier.padding(32.dp).clip(RoundedCornerShape(28.dp)).background(K.Surface).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(stringResource(R.string.realmode_exporting), color = K.OnSurface, fontSize = 22.sp, lineHeight = 28.sp, fontFamily = Type.Heavy)
                Spacer(Modifier.height(16.dp))
                // (F68: the sound mixed first – its own progress, said as such)
                val p by animateFloatAsState((film ?: checking ?: mixing ?: progress ?: 0) / 100f, spring(1f, 200f), label = "ep")
                WavyProgress(p, Modifier.width(240.dp).height(20.dp))
                Spacer(Modifier.height(10.dp))
                Text(
                    when {
                        // (F08: the sources read in full first – the export never mixes an old and a new file)
                        film != null -> stringResource(R.string.realmode_export_film, film)
                        checking != null -> stringResource(R.string.realmode_export_checking, checking)
                        mixing != null -> stringResource(R.string.realmode_export_mixing, mixing)
                        else -> "${progress ?: 0} %"
                    },
                    color = K.OnSurfaceVar, fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("exportProgress"),
                )
                Spacer(Modifier.height(8.dp))
                // stops the export itself (it runs on whether this screen stays or not)
                FlatTextButton(onClick = onCancel, modifier = Modifier.testTag("exportCancel")) { Text(stringResource(R.string.app_cancel)) }
            }
        }
    }
}

/**
 * The preview's continuous mix as said beside "Program" (test builds, the switch on): preparing; continuous; the old
 * path (a project it can't play – a decision made before it plays); failed (an error: no sound, never the old path
 * instead). Null: off.
 */
@Composable
internal fun mixStatusLabel(): String? {
    val s = se.gendut.klipp.engine.mix.ContinuousPreview.shown
    return when {
        s == "off" -> null
        s == "preparing" -> stringResource(R.string.realmode_mix_preparing)
        s.startsWith("old path") -> stringResource(R.string.realmode_mix_old_path)
        s.startsWith("failed") -> stringResource(R.string.realmode_mix_failed)
        else -> stringResource(R.string.realmode_mix_continuous)
    }
}

/**
 * The preview's sound failed ([state]: "failed: <error>"): no sound, said – with "Try again" ([onRetry]) and the error
 * itself behind "Details".
 */
@Composable
internal fun MixFailedBanner(state: String, modifier: Modifier = Modifier, onRetry: () -> Unit) {
    var details by remember { mutableStateOf(false) }
    Column(
        modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xE6202020)).padding(horizontal = 12.dp, vertical = 8.dp).testTag("mixFailed"),
    ) {
        Text(stringResource(R.string.realmode_mix_failed_banner), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        if (details) Text(state.removePrefix("failed: "), color = K.OnSurfaceVar, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp).testTag("mixFailed:details"))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FlatTextButton(onClick = onRetry, modifier = Modifier.testTag("mixFailed:retry")) { Text(stringResource(R.string.realmode_mix_retry)) }
            if (!details) FlatTextButton(onClick = { details = true }, modifier = Modifier.testTag("mixFailed:more")) { Text(stringResource(R.string.realmode_mix_details)) }
        }
    }
}

@Composable
fun WavyProgress(p: Float, modifier: Modifier) {
    var phase by remember { mutableStateOf(0f) }
    LaunchedEffect(Unit) { while (true) { withFrameNanos { phase = (it / 1e9f * 6f) % (2 * Math.PI.toFloat()) } } }
    Canvas(modifier) {
        val mid = size.height / 2
        val end = size.width * p
        val path = androidx.compose.ui.graphics.Path()
        var x = 0f
        path.moveTo(0f, mid)
        while (x <= end) {
            path.lineTo(x, mid + kotlin.math.sin(x / 10.dp.toPx() + phase) * 4.dp.toPx())
            x += 2f
        }
        drawPath(path, K.Primary, style = androidx.compose.ui.graphics.drawscope.Stroke(5.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
        if (end < size.width - 8.dp.toPx())
            drawLine(K.PrimaryContainer, Offset(end + 8.dp.toPx(), mid), Offset(size.width, mid), 5.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
    }
}


/**
 * The player surface with the image's own aspect ratio (black bars if needed) – never stretched to the box.
 * The size comes from the player (after rotation), so vertical phone video stays vertical.
 */
/** Some clip has a blend mode (the program image is then drawn in a TextureView, see [ProgramSurface]). */
internal fun usesBlendModes(grades: Map<Long, se.gendut.klipp.engine.ClipGrade>): Boolean =
    grades.values.any { it.layer?.blend?.let { b -> b != se.gendut.klipp.engine.BlendMode.NORMAL } == true }

/**
 * Whether the program image is drawn in a TextureView for its blend modes: also while a clip that had one is kept a layer of
 * its own ([se.gendut.klipp.engine.BlendRoutes]) – back in Normal, the surface stays too.
 */
internal fun blendTexture(grades: Map<Long, se.gendut.klipp.engine.ClipGrade>, apart: Set<Long>): Boolean =
    apart.isNotEmpty() || usesBlendModes(grades)

/**
 * The program image. Usually a SurfaceView (fastest, HDR); with [texture] a TextureView – it is then drawn in the same
 * image as the upper layers, so they can blend with it (blend modes: multiply, screen …). Layers over a SurfaceView
 * can only be placed on top.
 */
/**
 * Where the timeline's look is applied in the preview (A15-F32, see [se.gendut.klipp.engine.LookOrder]): always in the
 * export's order – after the layers are composed. Android 13+ with the GPU path draws it as one screen effect over the
 * whole stack when something is stacked (an upper layer or a dissolve); elsewhere the main player applies it once and the
 * stacked parts play only from their render. The main player is rebuilt with or without its look when this changes.
 */
@Composable
fun rememberLookPath(controller: se.gendut.klipp.engine.ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState?): se.gendut.klipp.engine.LookPath {
    val own = rememberPreviewPlan(controller, state, playback.planGrades::get, playback.planGrades)
    // (the plan the main player plays when there is one: the layers that are really there – StackCover – decide)
    val plan = playback.shownPlan ?: own
    val path = se.gendut.klipp.engine.LookOrder.current(playback.look.isNeutral, stacked = plan?.needsCompositor == true)
    val onScreen = path == se.gendut.klipp.engine.LookPath.SCREEN
    LaunchedEffect(path) {
        se.gendut.klipp.engine.LookOrder.shown = path
        if (playback.lookPath != path) {
            android.util.Log.i("KlippLook", "look path: $path (${se.gendut.klipp.engine.LookOrder.describe(path)}), API ${android.os.Build.VERSION.SDK_INT}")
            playback.lookPath = path
        }
        if (playback.lookOnScreen != onScreen) { playback.lookOnScreen = onScreen; playback.refresh(state.monitorTime()) }
    }
    return path
}

/**
 * The program picture: the main player, then the upper layers (V2/V3, dissolves), then titles and captions. The
 * timeline's look always comes after the layers' composition, as in the export ([path], see [rememberLookPath]): with
 * [se.gendut.klipp.engine.LookPath.SCREEN] one effect over the main player and the upper layers together, titles and the
 * matte outside it (drawn after the look there); otherwise the main player's own look over what it plays, the upper layers
 * without one – on [se.gendut.klipp.engine.LookPath.RENDERED] only from their pre-rendered composite. [between]: drawn
 * over the main player, below the upper layers.
 */
@Composable
fun ProgramStack(
    controller: se.gendut.klipp.engine.ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState?,
    texture: Boolean, path: se.gendut.klipp.engine.LookPath, between: @Composable () -> Unit = {},
    /** Gets the program surface's views, for its picture while the surface changes (see [SurfaceCover]). */
    cover: SurfaceCover? = null,
    previewLook: se.gendut.klipp.engine.Look = playback.look,
    fullscreen: Boolean = false,
) {
    val sequence = controller.snapshot.playable().sequence
    val noVideo by remember(sequence, state) {
        derivedStateOf {
            sequence == null || !hasPreviewVideo(sequence, state.monitorTime())
        }
    }
    val screen = path == se.gendut.klipp.engine.LookPath.SCREEN
    LookStack(path, playback.look) {
        RedrawOnResume(playback, state)
        val standIn = cover ?: remember { SurfaceCover() }
        // (never the monitor's size: a paused surface in sight isn't given another one – see [editorBufferSize])
        val buffer = rememberProgramBuffer(controller, full = texture || fullscreen)
        ProgramSurface(playback.player, texture, Modifier.fillMaxSize(), buffer, standIn, playback)
        RedrawForSurface(playback, state, IntSize(sequence?.width ?: 0, sequence?.height ?: 0), buffer)
        SurfaceHandOver(controller, playback, state, standIn, texture, fullscreen, buffer)
        between()
        // The surface can retain its previous frame when entering a gap.
        if (noVideo) Box(Modifier.fillMaxSize().background(Color.Black).testTag("noVideo"))
        ProgramUpperLayers(controller, playback, state, gs, path, fullscreen)
    }
    // (the matte outside the look, as in the export: its bars stay black)
    if (screen) { MatteOverlay(state); ProgramTitles(controller, state, playback.planGrades::get, playback.planGrades) }
    // Same cut, scrub, grade and surface-reload handling in the editor and full screen.
    LivePreview(controller, state, gs = gs, look = previewLook,
        // Play can be pressed before the new decoder has produced a frame.
        // Keep the composed still until the surface can take over.
        force = !playback.frameShown || previewLook != playback.look,
        playerShowing = playback.frameShown, surfaceHeld = playback.surfaceHeld, screenLook = screen,
        surfaceWaits = playback.surfaceWaits && playback.surfaceHeld)
    PastEndCover(controller, state, gs)
    if (cover != null) WholePictureCover(controller, playback, state, cover)
}

/** Back from the background: the standing picture is drawn anew (see AppLife). */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun RedrawOnResume(playback: ProgramPlayback, state: EditorState) {
    val starts = AppLife.starts
    LaunchedEffect(starts) {
        if (starts <= 1) return@LaunchedEffect
        kotlinx.coroutines.delay(250)
        if (!state.playing) playback.redraw()
        kotlinx.coroutines.delay(600)
        if (!state.playing && !playback.frameShown) playback.reload(state.monitorTime())
    }
}

/**
 * When full screen opens or closes the picture shown before stands in for the new surface (see SurfaceCover.handOver)
 * until the player has drawn on that.
 */
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun SurfaceHandOver(
    controller: se.gendut.klipp.engine.ProjectController, playback: ProgramPlayback, state: EditorState, standIn: SurfaceCover,
    texture: Boolean, fullscreen: Boolean, buffer: IntSize?,
) {
    val visit = controller.snapshotEpoch
    val standing = standIn.standing
    val surfaceCopy = standIn.image
    androidx.compose.runtime.SideEffect {
        if (standing != null && standing.epoch != visit && standIn.standing === standing) standIn.standing = null
        if (surfaceCopy != null && surfaceCopy.epoch != visit && standIn.image === surfaceCopy) standIn.image = null
    }
    LaunchedEffect(texture, fullscreen, buffer, visit, standing) {
        if (standing == null || standing.epoch != visit) return@LaunchedEffect
        HandOverWait(controller, playback, state, standIn, standing, visit, buffer).run()
    }
    standing?.takeIf { it.epoch == visit && !it.whole }?.let { StandInImage(it.image, "surfaceStandIn") }
}

private class HandOverWait(
    private val controller: se.gendut.klipp.engine.ProjectController, private val playback: ProgramPlayback,
    private val state: EditorState, private val standIn: SurfaceCover, private val standing: StandingPicture,
    private val visit: Long, private val buffer: IntSize?,
) {
    private val before = se.gendut.klipp.engine.FrameHook.drawn?.count ?: 0

    private fun late() = standIn.standing !== standing || controller.projectEpoch != visit || standing.outdated(state)
    private fun drawn() = late() || se.gendut.klipp.engine.FrameHook.drawn?.let { it.count > before && (buffer == null || it.width == buffer.width && it.height == buffer.height) } == true

    suspend fun run() {
        kotlinx.coroutines.withTimeoutOrNull(2500) {
            var wait = 600L
            while (!drawn()) {
                val asked = android.os.SystemClock.elapsedRealtime()
                while (!drawn() && android.os.SystemClock.elapsedRealtime() - asked < wait) kotlinx.coroutines.delay(16)
                if (!drawn() && !state.playing) playback.redraw()
                wait = 500
            }
            awaitWholePicture()
        }
        if (standIn.standing === standing) standIn.standing = null
    }

    private suspend fun awaitWholePicture() {
        val whole = standing.whole
        while (!late() && (!playback.frameShown || playback.picking ||
            (whole && (state.layersPicking.isNotEmpty() || state.layersReady.values.any { !it() })))) kotlinx.coroutines.delay(16)
        // (queued is not yet on the screen: a heavy film takes the GPU a while)
        val shown = android.os.SystemClock.elapsedRealtime() + if (state.playing) 0 else 150
        while (!late() && android.os.SystemClock.elapsedRealtime() < shown) kotlinx.coroutines.delay(16)
    }
}

// V2/V3, cross dissolves (and titles and captions, unless the look is drawn over the picture: see UpperLayers) –
// never with a look of their own
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun ProgramUpperLayers(
    controller: se.gendut.klipp.engine.ProjectController, playback: ProgramPlayback, state: EditorState, gs: GradeState?,
    path: se.gendut.klipp.engine.LookPath, fullscreen: Boolean,
) {
    val screen = path == se.gendut.klipp.engine.LookPath.SCREEN
    UpperLayers(controller, state, playback.player, playback = playback, gradeOf = { gs?.grades?.get(it) },
        look = se.gendut.klipp.engine.LookOrder.layerLook(path, playback.look),
        handoffLook = se.gendut.klipp.engine.LookOrder.handoffLook(path, playback.look),
        gradesKey = gs?.revision, titles = !screen, stackOnlyRendered = se.gendut.klipp.engine.LookOrder.stackOnlyRendered(path),
        // (their surfaces too have one size in the editor, also while the main one is a texture)
        buffer = rememberProgramBuffer(controller, full = fullscreen))
}

// past the film's end: black at once, over the still too – while the finger dragged there the film's last frame stood
// (the places are held to it, see LivePreview), and gave way to black a second after it was lifted (the user, filmed)
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun PastEndCover(controller: se.gendut.klipp.engine.ProjectController, state: EditorState, gs: GradeState?) {
    val pastEnd by remember(controller, state) {
        derivedStateOf { state.live == null && state.trimView == null && pastFilm(controller.snapshot.sequence?.duration, state.monitorTime(), controller.snapshot.fps) }
    }
    if (pastEnd && gs?.live == null) Box(Modifier.fillMaxSize().background(Color.Black).testTag("pastEnd"))
}

// the whole picture as it was shown – every layer, the look and the titles – over all of it, until all have drawn
@Composable
@androidx.compose.runtime.NonRestartableComposable
private fun WholePictureCover(
    controller: se.gendut.klipp.engine.ProjectController, playback: ProgramPlayback, state: EditorState, cover: SurfaceCover,
) {
    Box(Modifier.fillMaxSize().onGloballyPositioned { cover.at = it })
    PictureChange(controller, playback, state, cover)
    cover.standing?.takeIf { it.epoch == controller.snapshotEpoch && it.whole }?.let { StandInImage(it.image, "wholeStandIn") }
}

/**
 * The stack the look goes over: with [se.gendut.klipp.engine.LookPath.SCREEN] the look as one screen effect over
 * [content] (Android 13+); its test tag says the path ([se.gendut.klipp.engine.LookOrder.tag]).
 */
@Composable
fun LookStack(path: se.gendut.klipp.engine.LookPath, look: se.gendut.klipp.engine.Look, content: @Composable () -> Unit) {
    val effect = if (path == se.gendut.klipp.engine.LookPath.SCREEN && android.os.Build.VERSION.SDK_INT >= 33)
        remember(look) { se.gendut.klipp.engine.GpuGrade.lookRenderEffect(look).asComposeRenderEffect() } else null
    Box(Modifier.fillMaxSize().graphicsLayer { renderEffect = effect }.testTag(se.gendut.klipp.engine.LookOrder.tag(path))) { content() }
}

/** A lower preview setting must actually reduce the rendered frame size. Zero means full. */
internal fun lowerPreviewShort(source: Int, setting: Int): Int? {
    val short = if (setting == 0) source else minOf(source, setting)
    return when {
        short > 1080 -> 1080
        short > 720 -> 720
        else -> null
    }
}

/**
 * The program surface's full size (px), in full screen and zoomed: the largest the picture can be shown on this screen
 * (either way round), at most the sequence's own. Null: unknown (the view's own size then).
 */
internal fun programBufferSize(seqW: Int, seqH: Int, winW: Int, winH: Int): androidx.compose.ui.unit.IntSize? {
    if (seqW <= 0 || seqH <= 0 || winW <= 0 || winH <= 0) return null
    val long = maxOf(winW, winH).toFloat()
    val short = minOf(winW, winH).toFloat()
    val k = minOf(1f, maxOf(minOf(long / seqW, short / seqH), minOf(short / seqW, long / seqH)))
    // (even sizes: a video surface of odd size is refused by some phones' composers)
    fun even(v: Float) = (kotlin.math.round(v).toInt() and 1.inv()).coerceAtLeast(2)
    return androidx.compose.ui.unit.IntSize(even(seqW * k), even(seqH * k))
}

/** As many pixels as 1280×720 has (see [editorBufferSize]). */
private const val EDITOR_PIXELS = 1280 * 720

/**
 * The size (px) of the editor's program surface: the sequence's own, at most [EDITOR_PIXELS] in its shape. It goes by the
 * format alone, never by the monitor or the window: a paused surface given another size shows the frame it holds cropped
 * or in a corner until the player has drawn again, so it isn't given one – the system scales the picture to the view.
 *
 * Not the full size: a full-size surface behind a small monitor can make the UI wait for the renderer. This is about a
 * phone's width of a landscape picture, and more than the monitor shows of an upright one unless it is at its largest.
 */
internal fun editorBufferSize(seqW: Int, seqH: Int): IntSize? {
    if (seqW <= 0 || seqH <= 0) return null
    val k = minOf(1.0, kotlin.math.sqrt(EDITOR_PIXELS / (seqW.toDouble() * seqH)))
    fun even(v: Double) = (Math.round(v).toInt() and 1.inv()).coerceAtLeast(2)
    return IntSize(even(seqW * k), even(seqH * k))
}

/**
 * The size a program surface has for as long as it stands, from before it is measured: the editor's ([editorBufferSize]),
 * or with [full] (full screen; a texture, which can be zoomed) the largest this screen has use for, as it was when the
 * surface came – a window made larger or smaller meanwhile (split screen) changes nothing.
 */
@Composable
internal fun rememberProgramBuffer(controller: se.gendut.klipp.engine.ProjectController, full: Boolean): IntSize? {
    val q = controller.snapshot.playable().sequence
    val win = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    val w = q?.width ?: 0
    val h = q?.height ?: 0
    // (kept in a plain array: a size not known yet – no window – is asked for again)
    val held = remember(w, h, full) { arrayOfNulls<IntSize>(1) }
    return held[0] ?: (if (full) programBufferSize(w, h, win.width, win.height) else editorBufferSize(w, h)).also { held[0] = it }
}

/** Keep the old stack intact through capture, including when only the monitor surface changes. */
@Composable
private fun PictureChange(controller: se.gendut.klipp.engine.ProjectController, playback: ProgramPlayback,
                          state: EditorState, cover: SurfaceCover) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val epoch = controller.snapshotEpoch
    val crop = remember(cover, epoch) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val picture = remember(cover, epoch) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    DisposableEffect(playback, cover, controller, state, epoch) {
        val changer = PictureChanger(context, controller, playback, state, cover, scope, epoch, picture, crop)
        val intercept: (se.gendut.klipp.engine.LayerPlan, Boolean) -> Boolean = { next, reload -> changer.intercept(next, reload) }
        playback.beforePictureChange = intercept
        val free = { changer.free() }
        playback.canHideChange = free
        onDispose {
            if (playback.beforePictureChange === intercept) playback.beforePictureChange = null
            if (playback.canHideChange === free) playback.canHideChange = { false }
            changer.dispose()
        }
    }
    picture.value?.let { PictureStandIn(it, crop.value) }
}

/** One monitor visit's picture changes: holds a copy of the old picture until the new one has drawn. */
private class PictureChanger(
    private val context: Context, private val controller: se.gendut.klipp.engine.ProjectController,
    val playback: ProgramPlayback, val state: EditorState, val cover: SurfaceCover,
    private val scope: kotlinx.coroutines.CoroutineScope, val epoch: Long,
    private val picture: androidx.compose.runtime.MutableState<ImageBitmap?>,
    private val crop: androidx.compose.runtime.MutableState<androidx.compose.ui.geometry.Rect?>,
) {
    val owner = Any()
    private var disposed = false
    var pending = false
    var force = false
    private var committing = false
    private var job: kotlinx.coroutines.Job? = null

    private fun sameVisit() = controller.projectEpoch == epoch && controller.snapshotEpoch == epoch
    fun current() = !disposed && sameVisit()

    fun commit() {
        if (!pending) return
        pending = false
        if (!sameVisit()) {
            force = false
            return
        }
        committing = true
        try {
            // Replan at the current playhead. A newer edit may have arrived during PixelCopy.
            playback.resumePictureChange(state.monitorTime(), force)
        } finally {
            force = false
            committing = false
        }
    }

    fun dispose() {
        disposed = true
        job?.cancel()
        cover.releaseBlend(owner)
        commit()
    }

    private fun dragging() = state.scrubbing || state.landing != null || state.dragTarget != null
    private fun restsAt(place: Double) = PictureSwitch.rests(state.scrubbing, state.landing, state.dragTarget, state.scrubFinger, place)
    private fun samePhoto(from: Double, grades: Map<Long, se.gendut.klipp.engine.ClipGrade> = playback.grades) = PictureSwitch.samePhoto(playback.shownPlan, from, state.monitorTime(),
        { se.gendut.klipp.engine.Stills.isStillFile(controller.uriOf(it)) },
        { se.gendut.klipp.engine.CoverSizes.of(controller.uriOf(it)) }, { grades[it] })

    /** Every part of the plan's upper layers that shows at [t] has its picture, as [ready] tells of the players. */
    fun layersDrawn(plan: se.gendut.klipp.engine.LayerPlan, parts: List<se.gendut.klipp.engine.Layer>, t: Double, ready: Map<String, () -> Boolean>): Boolean {
        for (part in parts) {
            val seg = part.at(t) ?: continue
            if (seg.alpha(t) <= 0f) continue
            val file = PictureOverlays.fileOf(controller, seg)
            if (file != null) {
                if (PictureOverlays.get(context, file, plan.width / 2, plan.height / 2) == null) return false
            } else {
                if (ready[part.name]?.invoke() != true) return false
                if (state.playing && playback.visibleLayers[part.name]?.invoke() != true) return false
            }
        }
        return true
    }

    // Paused on a photo that fills the frame but isn't on the monitor yet (just imported): what is there is another
    // picture, never to stand in for it. (By the grades of the plan that plays – a blend mode just pressed is not in it.)
    private fun photoMissing(): Boolean {
        if (state.playing) return false
        val plan = playback.shownPlan ?: return false
        val at = state.monitorTime()
        if (!samePhoto(at, playback.planGrades)) return false
        val still = if (state.previewCovers) samePhoto(state.pictureAt?.let { playheadSec(it) } ?: at, playback.planGrades) else null
        return !PictureSwitch.photoShown(plan, at, still, playback.compositionDrawn) {
            layersDrawn(plan, plan.layers.dropLast(1).flatMap { Alternate.split(it) }, at, state.layersReady)
        }
    }

    // A seek has landed on a photo that fills the frame, and its still covers the monitor: that is the picture to stand
    // in for a change of players, so the change needn't wait for the seek's own frame (2 s on the S21 Ultra with proxies
    // being made, F0928) – the rebuild's frame answers the seek too (ScrubHandoff.pickStarted). Never over a still of
    // another picture, nor with the player's old one in sight.
    private fun behindStill() = !state.playing && state.landing != null && restsAt(state.monitorTime()) && state.previewCovers &&
        samePhoto(state.pictureAt?.let { playheadSec(it) } ?: state.monitorTime())

    private suspend fun switch() {
        val place = state.monitorTime()
        val playing = state.playing
        // (a seek inside the photo that fills the frame shows the same picture: the old one stays until its layer has drawn)
        val moved: () -> Boolean = { !current() || (!restsAt(place) || (!playing && !state.playing && state.monitorTime() != place)) && !samePhoto(place) }
        val start = android.os.SystemClock.elapsedRealtime()
        fun elapsed() = android.os.SystemClock.elapsedRealtime() - start
        val trace = se.gendut.klipp.engine.CutTrace
        var result = "capture failed"
        if (trace.on) trace.log("pictureSwitch", "begin at=$place playing=$playing")
        try {
            result = changeBehindStandIn(moved)
        } finally {
            commit()
            if (trace.on) trace.log("pictureSwitch", "${if (moved()) "moved" else result} ms=${elapsed()}")
            cover.releaseBlend(owner)
            picture.value = null
            crop.value = null
        }
    }

    /** How the change ended, for the trace. */
    private suspend fun changeBehindStandIn(moved: () -> Boolean): String {
        // (a copy can be slow while the GPU is busy: the old composition still plays whole, so wait for it rather
        // than change without a stand-in)
        // (the photo not on the monitor yet: no stand-in, but still one change of surface and players together)
        val trace = se.gendut.klipp.engine.CutTrace
        val missing = photoMissing()
        if (missing) { if (trace.on) trace.log("pictureSwitch", "photo not shown yet: no stand-in") }
        else picture.value = PictureSwitch.capture(moved) {
            cover.grabWhole(cover.textureView?.isAvailable == true) { if (current()) crop.value = it }
        }?.takeIf { current() }
        if ((picture.value == null && !missing) || moved()) return "capture failed"
        val swap = PictureSwap(this, moved)
        // (the stand-in on the screen before anything changes under it)
        if (picture.value != null) kotlinx.coroutines.withTimeoutOrNull(250) { repeat(2) { withFrameNanos { } } }
        if (!current()) return "capture failed"
        val end = PictureSwitch.settle({ pending }, moved, apply = { swap.apply() }, shown = { swap.shown() })
        return end.name.lowercase(java.util.Locale.ROOT)
    }

    fun intercept(next: se.gendut.klipp.engine.LayerPlan, reload: Boolean): Boolean {
        if (committing || !current() || !playback.sameProjectAsShown) return false
        if (!pending && !worthHiding(next)) return false
        pending = true
        force = force || reload
        if (job?.isActive != true) job = scope.launch { switch() }
        return true
    }

    private fun worthHiding(next: se.gendut.klipp.engine.LayerPlan): Boolean {
        if (job?.isActive != true && !playback.canCopyFrame) return false
        if ((dragging() && !behindStill()) || cover.standing != null || cover.image != null) return false
        val old = playback.planGrades
        val new = playback.grades
        val surface = !cover.fixedTexture && blendTexture(old, playback.planApart) != blendTexture(new, playback.apart)
        // (a clip that is a layer of its own before and after: its blend mode is changed in one drawing, nothing to hide)
        val needed = PictureSwitch.needed(playback.shownPlan, next, state.monitorTime(), surface) { id ->
            PictureSwitch.routeChanged(old[id]?.layer, new[id]?.layer, apart = id in playback.planApart && id in playback.apart)
        }
        if (!needed) return false
        // (nothing right to hold on to, and the surface stays: the new plan at once – waiting for its players here
        // only held up the photo's own layer, which is made ready next)
        return surface || job?.isActive == true || !photoMissing()
    }

    fun free(): Boolean = current() && playback.sameProjectAsShown && !pending && job?.isActive != true && cover.standing == null && cover.image == null && (!dragging() || behindStill()) && !photoMissing()
}

/** One change under the stand-in: the new surface and plan applied, then waited for until they have drawn. */
private class PictureSwap(private val changer: PictureChanger, private val moved: () -> Boolean) {
    private val playback = changer.playback
    private val state = changer.state
    private val cover = changer.cover
    private val hook = se.gendut.klipp.engine.FrameHook
    private var generation = playback.pictureGeneration
    private var before = hook.drawn?.count ?: 0L
    // the surface the player was last prepared for
    private var prepared = hook.monitor
    private var parts = emptyList<se.gendut.klipp.engine.Layer>()
    private var plan: se.gendut.klipp.engine.LayerPlan? = null

    private fun layersReady(): Boolean {
        val current = playback.shownPlan ?: return false
        if (plan !== current) {
            plan = current
            parts = current.layers.dropLast(1).flatMap { Alternate.split(it) }
        }
        val t = state.monitorTime()
        val ready = if (state.playing) state.layersReady else state.layerAtTarget
        if (!state.playing && state.layersPicking.isNotEmpty()) return false
        return changer.layersDrawn(current, parts, t, ready)
    }

    suspend fun apply() {
        // Attach the new surface before prepare, so the first frame goes to it.
        while (changer.current() && cover.nextBlendFor(changer.epoch) != blendTexture(playback.grades, playback.apart)) requestSurface()
        if (!changer.current()) return
        before = hook.drawn?.count ?: 0L
        generation = playback.pictureGeneration
        prepared = hook.monitor
        changer.commit()
    }

    private suspend fun requestSurface() {
        val blend = blendTexture(playback.grades, playback.apart)
        val old = cover.nextBlendFor(changer.epoch) ?: blendTexture(playback.planGrades, playback.planApart)
        cover.requestBlend(changer.owner, changer.epoch, blend)
        if (blend != old && !cover.fixedTexture) {
            changer.force = true
            val previous = hook.monitor
            kotlinx.coroutines.withTimeoutOrNull(1000) {
                while (!moved() && hook.monitor.let { it == null || it === previous || !it.isValid })
                    withFrameNanos { }
                withFrameNanos { }
            }
        }
    }

    suspend fun shown(): Boolean {
        val gate = PictureSwitch.Gate()
        var done = false
        while (!done && !changer.pending && !moved()) {
            withFrameNanos { }
            if (!changer.current()) break
            // (a surface that came after the prepare holds no picture while paused, and Difference over black
            // looks like Normal: prepared again for it)
            val monitor = hook.monitor
            if (PictureSwitch.lateSurface(prepared, monitor, monitor?.isValid == true)) {
                val trace = se.gendut.klipp.engine.CutTrace
                if (trace.on) trace.log("pictureSwitch", "late surface")
                changer.force = true
                changer.pending = true
                break
            }
            done = drawnThrough(gate)
        }
        return done
    }

    private fun drawnThrough(gate: PictureSwitch.Gate): Boolean {
        // (while playing: a frame of the old composition still on its way was counted as the new one's, and the
        // old picture let go 0.7 s before the player ran again – V1 alone meanwhile. Only frames after that count)
        val runs = playback.runsAgain
        if (!runs) before = hook.drawn?.count ?: 0L
        val drawn = generation == playback.pictureGeneration || (hook.drawn?.count ?: 0L) > before
        val main = runs && playback.pictureReady(drawn) && !changer.pending
        return gate.done(android.os.SystemClock.elapsedRealtime(), main, main && layersReady())
    }
}

/**
 * [image] standing in for the monitor's picture: all of it, or the [part] of it a zoomed monitor showed – as fractions of
 * the picture, so it lies right also when the monitor changes size meanwhile.
 */
@Composable
internal fun PictureStandIn(image: ImageBitmap, part: androidx.compose.ui.geometry.Rect?) {
    Canvas(Modifier.fillMaxSize().background(Color.Black).testTag("pictureSwitch")) {
        if (part == null) { drawImage(image, dstSize = IntSize(size.width.toInt(), size.height.toInt())); return@Canvas }
        // (whole pixels, outwards; a hundredth for the rounding of the fractions)
        fun from(v: Float) = kotlin.math.floor(v + 0.01f).toInt()
        fun to(v: Float) = kotlin.math.ceil(v - 0.01f).toInt()
        val x = from(part.left * size.width)
        val y = from(part.top * size.height)
        drawImage(image, dstOffset = androidx.compose.ui.unit.IntOffset(x, y),
            dstSize = IntSize((to(part.right * size.width) - x).coerceAtLeast(1), (to(part.bottom * size.height) - y).coerceAtLeast(1)))
    }
}

/**
 * A copy of the program surface standing in for another one (full screen, zooming), over the whole monitor. Black behind
 * it: where the film has nothing (beside a clip that doesn't fill the frame) the player's pixels are transparent. The
 * surface itself ignores that and shows black, but a copy of it keeps it, and what changes underneath was seen there.
 */
@Composable
internal fun StandInImage(image: ImageBitmap, tag: String) {
    Image(image, null, Modifier.fillMaxSize().background(Color.Black).testTag(tag), contentScale = ContentScale.FillBounds)
}

/** A picture standing in for a surface, taken with the playhead at [place]. */
class StandingPicture(
    val image: androidx.compose.ui.graphics.ImageBitmap, private val place: Double,
    /** Everything the monitor showed (all layers, look, titles) – drawn over all of it; false: the main player's picture alone. */
    val whole: Boolean = false,
    internal val epoch: Long? = null,
) {
    private val leave = LeaveTime()
    internal fun outdated(state: EditorState): Boolean =
        leave.reached(state.playing || state.scrubbing || state.monitorTime() != place, android.os.SystemClock.elapsedRealtime())
}

/**
 * Play, a scrub or another place: a standing picture is an old one and gives way within 300 ms, drawn or not – counted
 * from the first of them, however often the surface changes meanwhile.
 */
internal class LeaveTime {
    private var by = Long.MAX_VALUE
    fun reached(moved: Boolean, now: Long): Boolean {
        if (moved && by == Long.MAX_VALUE) by = now + 300
        return now >= by
    }
}

/** At most one video clip shows: the main player's own picture is the whole one (a clip above it would be missing from it). */
internal fun aloneInPicture(q: se.gendut.klipp.engine.SequenceSnap?, at: Double): Boolean =
    q != null && q.video.filter { it.enabled }.sumOf { tr -> tr.clips.count { it.enabled && it.text == null && it.start <= at + 1e-6 && at + 1e-6 < it.end } } <= 1

/**
 * The program surface's picture standing in for it while the surface is changed (a SurfaceView for a TextureView and
 * back: zooming in and out, a blend mode, placing corners): the new surface is black until the player has been reloaded
 * into it and has drawn – half a second on the OnePlus. [image] is drawn over the surface until then.
 */
class SurfaceCover {
    internal var fixedTexture = false
    // A cancelled monitor may finish after another has requested its surface.
    private class BlendTarget(val owner: Any, val epoch: Long, val texture: Boolean)
    private var target by mutableStateOf<BlendTarget?>(null)
    internal fun nextBlendFor(epoch: Long) = target?.takeIf { it.epoch == epoch }?.texture
    internal fun requestBlend(owner: Any, epoch: Long, texture: Boolean) {
        target = BlendTarget(owner, epoch, texture)
    }
    internal fun releaseBlend(owner: Any) {
        if (target?.owner === owner) target = null
    }

    var image by mutableStateOf<StandingPicture?>(null)
    /** The same for a surface that is replaced by full screen's (and back). */
    var standing by mutableStateOf<StandingPicture?>(null)

    /** Before full screen opens or closes: the picture now stands in for the new surface until that has drawn. */
    suspend fun handOver(q: se.gendut.klipp.engine.SequenceSnap?, at: Double, epoch: Long? = null,
                         canCopy: Boolean = true, current: () -> Boolean = { true }): Boolean {
        image = null
        standing = null
        if (!current()) return false
        if (!canCopy) return true
        val texture = textureView?.isAvailable == true
        val copy = if (aloneInPicture(q, at)) take(texture, at, epoch)
            else grabWhole(texture)?.let { StandingPicture(it, at, whole = true, epoch = epoch) }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (!current()) return false
        standing = copy
        return true
    }

    /** Where the picture lies in the window (set by the stack that shows it). */
    internal var at: androidx.compose.ui.layout.LayoutCoordinates? = null

    /** The picture is being taken as the window shows it: what lies over it (handles, the sound meter) stays out of it. */
    var taking by mutableStateOf(false)
        private set

    /**
     * The whole picture as the monitor shows it now: the main player's surface, and over it what the window draws there –
     * the upper layers' surfaces with their opacity and blend modes, the look, titles and captions. (The window is see-
     * through where a SurfaceView lies behind it.) With several layers there was no stand-in: full screen opened over
     * black and the layers came one by one. Null: none, zoomed or partly outside, or it couldn't be read.
     */
    internal suspend fun grabWhole(texture: Boolean, crop: ((androidx.compose.ui.geometry.Rect) -> Unit)? = null): androidx.compose.ui.graphics.ImageBitmap? {
        val monitorOnly = crop != null
        val view = (if (texture) textureView else surfaceView) ?: return null
        val activity = generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }
            .firstNotNullOfOrNull { it as? android.app.Activity } ?: return null
        val window = activity.window ?: return null
        // (a change of players on the monitor: what lies over it stays in sight in a window of its own – F0928/E-6. Full
        // screen's hand-over hides it as before: the monitor's overlay goes with the monitor there)
        val layer = overlay
        val layerAt = overlayAt
        return CaptureMirror.veiled(
            open = { if (monitorOnly && overlayShown && layer != null && layerAt != null) CaptureMirror.open(activity, layer, layerAt) else null },
            hide = { taking = it },
            close = { it.close() },
        ) { copyWhole(texture, crop, window) }
    }

    /** What lies over the picture in the app's window, as last drawn ([grabWhole] shows it elsewhere while copying). */
    internal var overlay: androidx.compose.ui.graphics.layer.GraphicsLayer? = null
    internal var overlayAt: androidx.compose.ui.layout.LayoutCoordinates? = null
    /** Whether anything is drawn there now (no mirror for nothing). */
    internal var overlayShown = false

    private suspend fun copyWhole(texture: Boolean, crop: ((androidx.compose.ui.geometry.Rect) -> Unit)?, window: android.view.Window): androidx.compose.ui.graphics.ImageBitmap? {
        val monitorOnly = crop != null
        return try {
            repeat(3) { androidx.compose.runtime.withFrameNanos { } }
            val c = at?.takeIf { it.isAttached } ?: return null
            val p = c.positionInWindow()
            val b = c.boundsInWindow()
            val r = if (texture && crop != null) {
                // A zoomed monitor shows just this part of the stack (in fractions of it, see [PictureStandIn]).
                val a = c.windowToLocal(b.topLeft)
                val z = c.windowToLocal(b.bottomRight)
                val sw = c.size.width.coerceAtLeast(1).toFloat()
                val sh = c.size.height.coerceAtLeast(1).toFloat()
                crop(androidx.compose.ui.geometry.Rect(a.x / sw, a.y / sh, z.x / sw, z.y / sh))
                android.graphics.Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
            } else {
                if (kotlin.math.abs(b.width - c.size.width) > 2f || kotlin.math.abs(b.height - c.size.height) > 2f) return null
                android.graphics.Rect(p.x.toInt(), p.y.toInt(), p.x.toInt() + c.size.width, p.y.toInt() + c.size.height)
            }
            if (r.width() <= 0 || r.height() <= 0) return null
            // Never copy the decoder buffer at source resolution for an edit.
            val scale = if (monitorOnly) minOf(1.0, 1600.0 / maxOf(r.width(), r.height())) else 1.0
            val w = maxOf(1, (r.width() * scale).toInt())
            val h = maxOf(1, (r.height() * scale).toInt())
            // (a change of players waits for a slow copy, see PictureSwitch.capture)
            val copyMs = if (monitorOnly) PictureSwitch.COPY_MS else 150L
            var main = if (texture || monitorOnly) null else grab(false) ?: return null
            val over = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val ok = kotlinx.coroutines.withTimeoutOrNull(copyMs) {
                kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    android.view.PixelCopy.request(window, r, over, { res -> if (cont.isActive) cont.resumeWith(Result.success(res == android.view.PixelCopy.SUCCESS)) },
                        android.os.Handler(android.os.Looper.getMainLooper()))
                }
            }
            // The window alone is the whole picture where it hides the surface (a still over it, a layer filling the frame).
            // The surface isn't asked then: just imported it has no frame yet, and every copy of it failed.
            if (ok == true && monitorOnly && !texture && !PictureSwitch.opaque(w, h) { x, y -> over.getPixel(x, y) ushr 24 })
                main = grab(false, IntSize(w, h), copyMs) ?: return null
            if (ok != true) null else if (main == null) over.asImageBitmap()
            else if (monitorOnly) main.also { android.graphics.Canvas(it.asAndroidBitmap()).drawBitmap(over, 0f, 0f, null) }
            else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
                val canvas = android.graphics.Canvas(out)
                canvas.drawBitmap(main.asAndroidBitmap(), null, android.graphics.Rect(0, 0, out.width, out.height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                canvas.drawBitmap(over, 0f, 0f, null)
            }.asImageBitmap()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
    }

    /** [grab], as the standing picture of the place [at]. */
    suspend fun take(texture: Boolean, at: Double, epoch: Long? = null): StandingPicture? =
        grab(texture)?.let { StandingPicture(it, at, epoch = epoch) }

    internal var surfaceView: android.view.SurfaceView? = null
    internal var textureView: android.view.TextureView? = null

    /** The picture the program surface shows now (null: none, or it couldn't be read). */
    suspend fun grab(texture: Boolean, size: IntSize? = null, copyMs: Long = 150): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
        if (texture) textureView?.takeIf { it.isAvailable }?.let { tv ->
            val st = tv.surfaceTexture
            // (the surface's own size, not the view's: sharp when zoomed)
            val b = bufferOf(tv) ?: android.util.Size(tv.width, tv.height)
            if (st == null || b.width <= 0 || b.height <= 0) null else tv.getBitmap(b.width, b.height)
        } else surfaceView?.takeIf { it.isShown && it.holder.surface.isValid }?.let { sv ->
            val f = sv.holder.surfaceFrame
            if (f.width() <= 0 || f.height() <= 0) return@let null
            val bmp = Bitmap.createBitmap(size?.width ?: f.width(), size?.height ?: f.height(), Bitmap.Config.ARGB_8888)
            kotlinx.coroutines.withTimeoutOrNull(copyMs) {
                kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    android.view.PixelCopy.request(sv, bmp, { r -> if (cont.isActive) cont.resumeWith(Result.success(r == android.view.PixelCopy.SUCCESS)) },
                        android.os.Handler(android.os.Looper.getMainLooper()))
                }
            }?.takeIf { it }?.let { bmp }
        }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()?.asImageBitmap()

    private fun bufferOf(tv: android.view.TextureView): android.util.Size? = tv.tag as? android.util.Size
}

@OptIn(UnstableApi::class)
@Composable
fun ProgramSurface(
    player: Player, texture: Boolean, modifier: Modifier = Modifier,
    /** The surface's own size (see [rememberProgramBuffer]); null: the view's. */
    buffer: androidx.compose.ui.unit.IntSize? = null,
    cover: SurfaceCover? = null,
    playback: ProgramPlayback? = null,
) {
    val comp = player as? androidx.media3.transformer.CompositionPlayer
    if (!texture || comp == null) {
        if (buffer == null) {
            // (this surface's frames aren't followed: never taken for one holding the player's frame)
            if (playback != null) DisposableEffect(playback, player) {
                val owner = Any()
                playback.monitorAttached(owner, tracked = false)
                onDispose { playback.monitorDetached(owner) }
            }
            PlayerSurface(player, modifier)
        } else FixedSizeSurface(player, buffer, cover, modifier, playback)
        return
    }
    val current = androidx.compose.runtime.rememberUpdatedState(comp)
    val wanted = androidx.compose.runtime.rememberUpdatedState(buffer)
    var surface by remember { mutableStateOf<Pair<android.view.Surface, androidx.media3.common.util.Size>?>(null) }
    // the size the player draws at: the fixed one, or the view's
    fun sizeOf(st: android.graphics.SurfaceTexture, tv: android.view.TextureView, w: Int, h: Int): androidx.media3.common.util.Size {
        val b = wanted.value ?: return androidx.media3.common.util.Size(w, h).also { tv.tag = null }
        // (a TextureView sets its buffer to its own size whenever it changes size: set again)
        st.setDefaultBufferSize(b.width, b.height)
        tv.tag = android.util.Size(b.width, b.height)
        return androidx.media3.common.util.Size(b.width, b.height)
    }
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { c ->
            android.view.TextureView(c).apply {
                cover?.textureView = this
                val tv = this
                surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                        surface = android.view.Surface(st) to sizeOf(st, tv, w, h)
                    }
                    override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                        val sz = sizeOf(st, tv, w, h)
                        // (a fixed size stays: the frame is scaled with the view, nothing to draw again)
                        if (surface?.second != sz) surface = surface?.first?.let { it to sz }
                    }
                    override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                        // the player releases the surface before it is destroyed
                        surface?.first?.let { s -> playback?.monitorDetached(s); runCatching { current.value.clearVideoSurface(s) }; s.release() }
                        surface = null
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
                }
            }
        },
        // (a TextureView can't keep a buffer of another size than its own through a resize: it is given the buffer's size)
        modifier = modifier.heldSize(buffer),
        onRelease = { if (cover?.textureView === it) cover.textureView = null },
    )
    // a new fixed size (another format): the surface gets it
    LaunchedEffect(buffer) {
        val tv = cover?.textureView
        val s = surface ?: return@LaunchedEffect
        val st = tv?.surfaceTexture ?: return@LaunchedEffect
        val sz = sizeOf(st, tv, tv.width, tv.height)
        if (s.second != sz) surface = s.first to sz
    }
    MonitorLoop(playback, surface?.first)
    DisposableEffect(comp, surface, playback) {
        val s = surface
        if (s != null) { comp.setVideoSurface(s.first, s.second); playback?.monitorAttached(s.first) }
        onDispose {
            if (s != null) {
                playback?.monitorDetached(s.first)
                if (surface?.first !== s.first) runCatching { comp.clearVideoSurface(s.first) }
            }
        }
    }
}

/**
 * Laid out at [size] whatever room it is given, and scaled to that room: a TextureView whose own size – and with it its
 * buffer – never follows the monitor's. (Null: as large as its room.)
 */
internal fun Modifier.heldSize(size: IntSize?): Modifier = if (size == null) this else layout { m, c ->
    val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(size.width, size.height))
    val w = c.maxWidth
    val h = c.maxHeight
    layout(w, h) {
        p.placeWithLayer(0, 0) {
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
            scaleX = w.toFloat() / size.width
            scaleY = h.toFloat() / size.height
        }
    }
}

/**
 * The program player's SurfaceView with a fixed size of its own ([buffer], see [rememberProgramBuffer]) from the moment it
 * is made: the system scales it to the view. It gets another size with another format only. Otherwise as Media3's own
 * PlayerSurface (its API 34 resize workaround included; a player is taken off the view only when another one comes).
 */
@OptIn(UnstableApi::class)
@Composable
private fun FixedSizeSurface(player: Player, buffer: androidx.compose.ui.unit.IntSize, cover: SurfaceCover?, modifier: Modifier, playback: ProgramPlayback?) {
    var view by remember { mutableStateOf<ProgramSurfaceView?>(null) }
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { c -> ProgramSurfaceView(c).also { it.holder.setFixedSize(buffer.width, buffer.height); cover?.surfaceView = it } },
        modifier = modifier,
        update = { v ->
            val f = v.holder.surfaceFrame
            if (f.width() != buffer.width || f.height() != buffer.height) v.holder.setFixedSize(buffer.width, buffer.height)
            view = v
        },
        onRelease = { if (cover?.surfaceView === it) cover.surfaceView = null },
    )
    val scope = rememberCoroutineScope()
    view?.let { v ->
        MonitorLoop(playback, v.holder.surface)
        DisposableEffect(v, player) {
            // (Media3's: on API 34 a resized SurfaceView showed a wrong frame without a sync group, fixed on 35)
            val l = object : Player.Listener {
                override fun onSurfaceSizeChanged(width: Int, height: Int) {
                    if (android.os.Build.VERSION.SDK_INT != 34 || android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) return
                    scope.launch { v.syncResize() }
                }
            }
            player.addListener(l)
            onDispose { player.removeListener(l) }
        }
        // a surface made again (the app away and back) holds nothing until the player draws on it
        DisposableEffect(v, playback) {
            val cb = object : android.view.SurfaceHolder.Callback {
                override fun surfaceCreated(holder: android.view.SurfaceHolder) { playback?.monitorAttached(v) }
                override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: android.view.SurfaceHolder) { playback?.monitorDetached(v) }
            }
            v.holder.addCallback(cb)
            onDispose { v.holder.removeCallback(cb); playback?.monitorDetached(v) }
        }
        LaunchedEffect(v, player) {
            v.attached?.let { prev ->
                if (prev !== player && prev.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)) prev.clearVideoSurfaceView(v)
            }
            if (player.isCommandAvailable(Player.COMMAND_SET_VIDEO_SURFACE)) {
                player.setVideoSurfaceView(v)
                v.attached = player
                if (v.holder.surface.isValid) playback?.monitorAttached(v)
            }
        }
    }
}

// Frame timestamps can differ from their nominal slot by rounding. Split
// halfway between the final slot of the clip and the next clip's first slot.
internal fun monitorLoopBoundary(end: Double?, fps: Double): Long =
    if (end == null) Long.MAX_VALUE else Math.round((Math.round(end * fps) - 0.5) * 1e6 / fps)

@Composable
private fun MonitorLoop(playback: ProgramPlayback?, surface: android.view.Surface?) {
    if (playback == null || surface == null) return
    DisposableEffect(playback, surface) {
        val hook = androidx.media3.effect.KlippPrecision.MonitorHold { output, pts ->
            output === surface && playback.holdMonitorFrame(pts)
        }
        se.gendut.klipp.engine.FrameHook.monitor = surface
        androidx.media3.effect.KlippPrecision.monitorHold = hook
        onDispose {
            if (androidx.media3.effect.KlippPrecision.monitorHold === hook) {
                androidx.media3.effect.KlippPrecision.monitorHold = null
                se.gendut.klipp.engine.FrameHook.monitor = null
            }
        }
    }
}

private class ProgramSurfaceView(c: Context) : android.view.SurfaceView(c) {
    /** The player drawing into it. */
    var attached: Player? = null
    var sync: android.window.SurfaceSyncGroup? = null
    override fun dispatchDraw(canvas: android.graphics.Canvas) {
        super.dispatchDraw(canvas)
        if (android.os.Build.VERSION.SDK_INT == 34) { sync?.markSyncReady(); sync = null }
    }

    @androidx.annotation.RequiresApi(34)
    fun syncResize() {
        val root = rootSurfaceControl ?: return
        sync = android.window.SurfaceSyncGroup("klipp-program").apply { add(root) {} }
        invalidate()
        root.applyTransactionOnDraw(android.view.SurfaceControl.Transaction())
    }
}

@OptIn(UnstableApi::class)
@Composable
fun FitPlayerSurface(player: Player, modifier: Modifier = Modifier) {
    val ps = androidx.media3.ui.compose.state.rememberPresentationState(player)
    Box(modifier, contentAlignment = Alignment.Center) {
        PlayerSurface(player, Modifier.resizeWithContentScale(androidx.compose.ui.layout.ContentScale.Fit, ps.videoSizeDp))
    }
}

