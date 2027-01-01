package se.gendut.klipp

import se.gendut.klipp.engine.fpsOf
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.OverlayRenderer
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.HoldVideos
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.placementOf
import se.gendut.klipp.engine.at
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * The program image's upper layers in the preview. Media3's CompositionPlayer can't (yet) show several
 * video sequences, so each upper layer (V2, V3, cross dissolves) is played by its own silent ExoPlayer in a
 * TextureView that the app positions, scales, rotates and fades according to the timeline. Titles and captions
 * are drawn on top. Export does the same thing for real with Media3's compositor.
 */
@Composable
fun UpperLayers(
    controller: ProjectController, state: EditorState, main: Player? = null, modifier: Modifier = Modifier,
    gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade? = { null },
    look: se.gendut.klipp.engine.Look = se.gendut.klipp.engine.Look.NONE,
    /** Changes when the clips' grades change (pre-rendered chunks may then have become invalid). */
    gradesKey: Any? = null,
    /** Titles and captions too (false: drawn by [ProgramTitles], outside the look drawn over the whole picture). */
    titles: Boolean = true,
    /** The edit point layer's look: the bottom layer's next clip, so the main player's (see LookOrder.handoffLook). */
    handoffLook: se.gendut.klipp.engine.Look = look,
    /**
     * Upper layers only from their pre-rendered composite (LookPath.RENDERED, A15-F32): where one isn't rendered yet the
     * upper layers are left out and the monitor says so.
     */
    stackOnlyRendered: Boolean = false,
    playback: se.gendut.klipp.engine.ProgramPlayback? = null,
    /** The whole picture's size on the layers' surfaces, whatever size the monitor has (null: the monitor's). */
    buffer: IntSize? = null,
) {
    // which player shows a clip: as the main player's composition was planned; how it looks: the newest grades
    val planGrades = playback?.planGrades
    val planned = rememberPreviewPlanAndWait(controller, state, if (planGrades != null) planGrades::get else gradeOf, planGrades ?: gradesKey, stackOnlyRendered)
    // the main player's own plan when there is one: the very plan it plays (StackCover's choices made once, for both)
    val shown = playback?.shownPlan
    val shownHere = remember(shown, stackOnlyRendered) { if (shown != null && stackOnlyRendered && shown.layers.size > 1) shown.copy(layers = listOf(shown.layers.last())) else shown }
    val plan = (shownHere ?: planned.first) ?: return
    val repeated = remember(plan) { se.gendut.klipp.engine.Occlusion.repeatedIds(plan.layers) }
    val covered = remember(controller, controller.revision, controller.snapshotEpoch, plan) {
        CoveredCuts(plan) { item ->
            controller.uriOf(item)?.let { !se.gendut.klipp.engine.Stills.isStillFile(it) } == true
        }
    }
    if (playback != null && state.playing && !covered.empty) {
        DisposableEffect(playback, covered) {
            playback.coveredCuts = covered
            onDispose {
                if (playback.coveredCuts === covered) playback.coveredCuts = null
                covered.resetBackdrop()
            }
        }
    }
    // diagnostics (CutTrace): the main player's reported position at every display frame while playing
    if (TRACE.on && main != null) LaunchedEffect(main) {
        while (true) {
            withFrameNanos { }
            if (state.playing) TRACE.log("mainpos", "pos=${main.currentPosition} playing=${main.isPlaying} state=${main.playbackState}")
        }
    }
    Box(modifier.fillMaxSize().testTag("upperLayers")) {
        // the bottom layer is played by the main player; the others from the bottom up
        val uppers = plan.layers.dropLast(1).reversed()
        // edit points in the main player's layer: the next clip is already decoded in its own player and covers
        // the switch (see Handoff) – directly above the main player, below the other layers
        // clips with motion blur stay in the main player (not yet measured in the edit point layer; diagnostics:
        // CutTrace.stabHandoff). Stabilized clips are covered since the layer's clock was fixed (plan risk 6, measured with
        // a shaking frame-coded clip: the background stands within 2 px through the layer's second, as in the main player)
        val stabilized = plan.layers.lastOrNull()?.segs.orEmpty().mapNotNull { it.clip?.id }.filter { id -> gradeOf(id)?.mblur != null }
        // (nor clips with a key, a mask or a crop: the main player's picture has them over black already, and their soft
        // edges laid over it once more came out too bright)
        val seeThrough = plan.layers.lastOrNull()?.segs.orEmpty().mapNotNull { it.clip?.id }.filter { id -> gradeOf(id)?.layer?.hasAlpha == true }
        if (TRACE.on) for (l in plan.layers) TRACE.log("plan", "layer=${l.name} " + l.segs.joinToString(" ") { sg -> "%.2f+%.2f:%d%s%s".format(java.util.Locale.ROOT, sg.start, sg.dur, sg.src.item, if (sg.hasFx) "fx" else "", if (sg.ramp != null) "ramp" else "") })
        val oneRenderer = se.gendut.klipp.engine.LiveCuts.oneRenderer
        // Equal cuts can refer to new files after relinking. HDR may also be discovered after the plan was made.
        val handoff = remember(
            plan, controller, controller.revision, controller.snapshotEpoch, se.gendut.klipp.engine.Perf.hdrRevision,
            se.gendut.klipp.engine.Proxies.revision, stabilized, seeThrough, se.gendut.klipp.engine.CutTrace.stabHandoff,
            oneRenderer, se.gendut.klipp.engine.HoldVideos.revision,
        ) {
            plan.layers.lastOrNull()?.let { base ->
                Handoff.layer(base, oneRenderer, gapPlayed = { p, n ->
                    se.gendut.klipp.engine.LiveCuts.gapAsVideo(n.start - (p?.end ?: 0.0), p?.let { controller.uriOf(it.src.item) }, controller.uriOf(n.src.item))
                }, stillPlayed = { sg ->
                    (sg.src as? se.gendut.klipp.engine.SegSrc.Still)?.let { st -> se.gendut.klipp.engine.HoldVideos.playable(controller.uriOf(st.item), st.sec, st.pick, sg.dur) } == true
                }) { s ->
                    val u = controller.uriOf(s.src.item) ?: return@layer false
                    if (s.clip?.id in seeThrough) return@layer false
                    // (diagnostics: CutTrace.stabHandoff lets clips with motion blur in, to measure them first)
                    if (s.clip?.id in stabilized && !se.gendut.klipp.engine.CutTrace.stabHandoff) return@layer false
                    // originals without a proxy: HDR is tone mapped differently in the two players, and a heavy codec (APV,
                    // ProRes …) would be decoded twice at once – 4K APV at 1.9 Gbit/s is ~115 MB per player for its half
                    // second of buffer; with the edit point layer on top the app ran out of memory (OnePlus, 512 MB heap)
                    val original = se.gendut.klipp.engine.Proxies.videoUri(u) == u
                    !(original && (se.gendut.klipp.engine.Perf.cachedHdr(u) == true || se.gendut.klipp.engine.Perf.heavy(se.gendut.klipp.engine.Perf.cachedCodec(u))))
                }
            }
        }
        // (diagnostics mode 1: the main player alone, see CutTrace)
        if (handoff != null && se.gendut.klipp.engine.CutTrace.mode != 1) key("klippbyten") { LayerVideo(handoff, plan, controller, state, main, gradeOf, handoffLook, handoff = true, buffer = buffer) }
        // back-to-back segments (a dissolve's two halves, clips next to each other in an upper track): two players
        // taking turns, see Alternate
        for (layer in uppers) {
            for (part in Alternate.split(layer)) key(part.name) {
            // Keep the retry budget outside the player. A broken GL graph must
            // not be reused, even if prepare() would accept the old player.
            val faults = remember { LayerFault() }
            val generation = remember { mutableIntStateOf(0) }
            androidx.compose.runtime.SideEffect { faults.playing(state.playing) }
            LaunchedEffect(part.segs, gradesKey) { faults.reset() }
            key(generation.intValue) {
                LayerVideo(part, plan, controller, state, main, gradeOf, look, repeated = repeated,
                    planName = layer.name, covered = covered, playback = playback, faults = faults,
                    restart = { generation.intValue++ }, buffer = buffer)
            }
            }
            // (its pictures with transparency – a logo – under the tracks above: drawn last, a logo on V2 lay over V3's film
            // in the preview and under it in the export; with a look over the whole picture it lay outside it too)
            if (PictureOverlays.any(controller, layer)) key("pictures:${layer.name}") { PictureLayers(listOf(layer), plan, state, controller, planGrades, playback?.planApart.orEmpty(), gradeOf) }
        }
        // the project's matte over the pictures, under the titles and captions (as the export draws it)
        if (titles) MatteOverlay(state)
        if (titles && plan.overlays.isNotEmpty()) OverlayText(plan, state, controller)
        if (stackOnlyRendered && planned.second.isNotEmpty()) StackWaitNote(planned.second, state)
    }
}

/**
 * Said on the monitor while the playhead is in a stretch whose upper layers wait for their render (LookPath.RENDERED):
 * the picture there is the bottom layer alone until then – the look goes over the composed layers, as in the export,
 * and is never put on each layer instead.
 */
@Composable
internal fun StackWaitNote(waiting: List<ClosedFloatingPointRange<Double>>, state: EditorState) {
    val show by remember(waiting) {
        androidx.compose.runtime.derivedStateOf { val t = state.monitorTime(); waiting.any { t >= it.start - 1e-6 && t < it.endInclusive - 1e-6 } }
    }
    if (!show) return
    // (the render failed: said – the layers won't show here until something changes and it is tried again)
    val failed = se.gendut.klipp.engine.RenderCache.failure
    Box(Modifier.fillMaxSize().testTag(if (failed != null) "stackFailed" else "stackWait"), contentAlignment = Alignment.TopCenter) {
        androidx.compose.material3.Text(
            if (failed != null) androidx.compose.ui.res.stringResource(R.string.upperlayers_render_failed, failed)
            else androidx.compose.ui.res.stringResource(R.string.upperlayers_wait_render),
            color = androidx.compose.ui.graphics.Color.White, fontSize = 11.sp,
            modifier = Modifier.padding(6.dp)
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.65f), androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/**
 * The same plan as the main player's (CompositionBuilder): same lengths and same layers – layers without a playable
 * file don't count, otherwise the two could disagree on which layer is the bottom (and a layer would be decoded twice).
 * (Reversed clips play from their reversed files once those are ready – then a new plan.) Pre-rendered chunks are
 * swapped in as in the main player (there the layers draw nothing – the file already has it all).
 */
@Composable
fun rememberPreviewPlan(controller: ProjectController, state: EditorState, gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?, gradesKey: Any?): LayerPlan? =
    rememberPreviewPlanAndWait(controller, state, gradeOf, gradesKey, false).first

/**
 * [rememberPreviewPlan], with [stackOnlyRendered] (LookPath.RENDERED, A15-F32) its upper layers only from their render;
 * second: the stretches whose upper layers still wait for it.
 */
@Composable
fun rememberPreviewPlanAndWait(
    controller: ProjectController, state: EditorState, gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?, gradesKey: Any?, stackOnlyRendered: Boolean,
): Pair<LayerPlan?, List<ClosedFloatingPointRange<Double>>> {
    val snap = controller.snapshot
    // a finished proxy gives the chunks rendered from it other keys: taken in once playback has stopped, when the main
    // player takes it in too (RealMode refreshes on the proxies only while paused) – during playback the two would
    // disagree on which chunks play from their files, and the layers would reload mid-play
    var proxyRev by remember { mutableIntStateOf(se.gendut.klipp.engine.Proxies.revision) }
    LaunchedEffect(Unit) {
        snapshotFlow { se.gendut.klipp.engine.Proxies.revision to (state.playing || state.scrubbing) }
            .collect { (r, busy) -> if (!busy) proxyRev = r }
    }
    // the transitions' motion blur: a drag of its slider plans once, when it rests (as the main player's rebuild waits).
    // Whatever else has it planned meanwhile, it ends with the amounts that then apply (compared with those it was made with)
    var blurRev by remember { mutableIntStateOf(0) }
    val made = remember(controller.revision, snap, se.gendut.klipp.engine.Reversals.revision, se.gendut.klipp.engine.RenderCache.revision, se.gendut.klipp.engine.FrameSnap.revision, proxyRev, gradesKey, stackOnlyRendered, se.gendut.klipp.engine.CoverSizes.revision, blurRev) {
        val blur = se.gendut.klipp.engine.TransitionLooks.blur.toMap()
        val p: Pair<LayerPlan?, List<ClosedFloatingPointRange<Double>>> = runCatching {
            se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, controller::uriOf)?.let { p ->
                val chunks = se.gendut.klipp.engine.RenderCache.chunks(p, gradeOf, controller::uriOf, snap.fps, se.gendut.klipp.engine.VideoPipeline.renderShortFor(p.width, p.height))
                // (as CompositionBuilder.playPlan: the timeline with its transitions as cuts, the ready chunks in their place)
                val cuts = se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, controller::uriOf, transitions = false) ?: return@let null
                val windows = se.gendut.klipp.engine.RenderCache.transitionWindows(snap)
                val pictureOf = { item: Long -> se.gendut.klipp.engine.CoverSizes.of(controller.uriOf(item)) }
                se.gendut.klipp.engine.RenderCache.playPlan(cuts, chunks, windows, snap.fps, stackOnlyRendered = stackOnlyRendered, gradeOf = gradeOf,
                    pictureOf = pictureOf, fpsOf = snap::fpsOf) to
                    (if (stackOnlyRendered) se.gendut.klipp.engine.RenderCache.waitingStacks(cuts, chunks, windows, snap.fps, gradeOf = gradeOf, pictureOf = pictureOf) else emptyList())
            }
        }.getOrNull() ?: (null to emptyList())
        blur to p
    }
    val madeWith by androidx.compose.runtime.rememberUpdatedState(made.first)
    LaunchedEffect(Unit) {
        snapshotFlow { se.gendut.klipp.engine.TransitionLooks.blur.toMap() }.collectLatest { now ->
            kotlinx.coroutines.delay(PLAN_BLUR_MS)
            if (now != madeWith) blurRev++
        }
    }
    return made.second
}

/** How long the motion blur's slider has to rest before the preview is planned with its value. */
private const val PLAN_BLUR_MS = 250L

/** Titles and captions alone, over the picture (when the look is drawn over the picture: they are not in it, as in the export). */
@Composable
fun ProgramTitles(controller: ProjectController, state: EditorState, gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?, gradesKey: Any?) {
    val plan = rememberPreviewPlan(controller, state, gradeOf, gradesKey) ?: return
    if (plan.overlays.isNotEmpty()) Box(Modifier.fillMaxSize().testTag("programTitles")) {
        OverlayText(plan, state, controller)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun LayerVideo(
    layer: Layer, plan: LayerPlan, controller: ProjectController, state: EditorState, main: Player?,
    gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?, look: se.gendut.klipp.engine.Look,
    /** The handoff layer: shown only during playback; when paused the player waits ready at the next edit point. */
    handoff: Boolean = false,
    /** The plan's layer this one plays (or part of it, see Alternate). */
    planName: String = layer.name,
    repeated: Set<Long> = emptySet(),
    faults: LayerFault? = null,
    restart: (() -> Unit)? = null,
    covered: CoveredCuts? = null,
    playback: se.gendut.klipp.engine.ProgramPlayback? = null,
    buffer: IntSize? = null,
) {
    val ctx = LocalContext.current
    // (how early each frame may go out: up to the layer's threshold, but never far earlier than the frame before it)
    val ramp = remember { EarlyRamp(if (handoff) HANDOFF_EARLY_US else LAYER_EARLY_US) }
    // Only fast layer playback needs more frequent scheduler wakeups.
    val fast = !handoff && controller.snapshot.fps >= 48
    androidx.compose.runtime.SideEffect { ramp.highRate = fast }
    val player = remember {
        // a TextureView shows a frame as soon as it arrives (a SurfaceView waits for the frame's time): released up to
        // 50 ms early (Media3's default) the layer's frames were seen about one frame before the main player's at 30 fps
        // (measured with frame-coded clips) – here at most LAYER_EARLY_US before their time
        val renderers = LayerRenderersFactory(ctx, ramp)
        ExoPlayer.Builder(ctx, renderers).setLoadControl(se.gendut.klipp.engine.Perf.editingLoadControl()).build().apply {
            volume = 0f // audio comes from the main player
            // the audio track isn't decoded at all in the layer players (saves power, and speed adjustments come for free)
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true).build()
            setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    // which frame the layer's TextureView holds: the video chain's frames by the time they are released at
    // (SurfaceTexture.timestamp), see the edit point layer's start below
    val released = remember(player) { ReleasedFrames(ramp).also { player.setVideoFrameMetadataListener(it) } }
    val clock = remember { LayerClock() }
    // whether the layer's frames go through the timeline grid (LayerGridEffect): then they are shown at slot times
    val gridOn = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    // paused: the layer's frame for the playhead's slot (as the main player's, see PausedPick) – chosen in the grid's
    // select stage, the results read by the sync loop below
    val pickResult = remember { java.util.concurrent.atomic.AtomicReference<Pair<se.gendut.klipp.engine.PausedPick.Result, Long>?>(null) }
    val pick = remember(player) { se.gendut.klipp.engine.PausedPick { r -> pickResult.set(r to System.nanoTime()) }.also { p -> p.trace = { TRACE.log("pick", "layer $it") } } }
    // a pick stands the player before the slot on purpose: a repaint (new effects, a changed grade) picks again instead of
    // stepping a millisecond from there (that showed the first frame after the pick's position – measured on the vivo)
    val pickActive = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val repick = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    suspend fun repaintLayer() { if (pickActive.get()) repick.intValue++ else repaint(player) }
    // a picture (Stills) plays as the short video made from it (HoldVideos): the layer's player reads videos only. From
    // its start – the video lasts the segment and a little more, whatever part of the picture's clip this is
    fun pictureOf(sg: Seg): java.io.File? = controller.uriOf(sg.src.item)?.takeIf { se.gendut.klipp.engine.Stills.isStillFile(it) }?.path?.let { java.io.File(it) }
    // A picture still being prepared must not take other clips out of the player. Keep only playable
    // segments in its index space, and wait for a missing picture only during its own visible interval.
    var recheck by remember { mutableIntStateOf(0) }
    val shortSide = se.gendut.klipp.engine.VideoPipeline.previewShort
    val (segs, pending) = remember(
        layer, controller, controller.revision, controller.snapshotEpoch, recheck, shortSide,
        HoldVideos.revision, HoldVideos.failureRevision,
    ) {
        val playable = ArrayList<Seg>()
        val waiting = ArrayList<Pair<Seg, java.io.File>>()
        for (sg in layer.segs) {
            if (controller.uriOf(sg.src.item) == null || PictureOverlays.fileOf(controller, sg) != null) continue
            val picture = pictureOf(sg)
            if (picture == null) playable += sg
            else if (HoldVideos.file(picture, sg.dur) != null) playable += sg.copy(src = SegSrc.Media(sg.src.item, 0.0, 1.0))
            else if (HoldVideos.canPrepare(picture, sg.dur)) waiting += sg to picture
        }
        playable to waiting
    }
    LaunchedEffect(pending, shortSide, controller.snapshotEpoch, controller.restoring, controller.currentId) {
        if (!controller.restoring && controller.snapshotProject == controller.currentId) {
            for ((sg, file) in pending) if (pictureOf(sg) == file) HoldVideos.ensure(file, sg.dur)
        }
    }
    // the edit point layer starts each segment a little early, unseen (see HANDOFF_PREROLL_S): source ms before the
    // segment's start, per segment (0 = none)
    // (an upper layer's item begins a millisecond before its in point, as the main player's do (VIDEO_LEAD_US): a camera
    // file's frame for the in point can lie a few µs before it – APV 2.999978 s for 3.000 – and an item starting exactly
    // there never showed it: paused on an upper clip's first slot the layer showed its second frame, or none at all)
    val preMs = remember(segs, plan) { segs.indices.map { k -> if (handoff) handoffPreroll(segs, k, plan) else layerLeadMs(segs[k]) } }
    fun preS(k: Int): Double = if (Preroll.off) 0.0 else (segs[k].src as? SegSrc.Media)?.takeIf { it.speed > 0 }?.let { preMs[k] / 1000.0 / it.speed } ?: 0.0
    // where the player waits for segment k: the pre-roll's start, or the segment's own start without pre-roll
    fun waitMs(k: Int): Long = if (Preroll.off) preMs[k] else 0L
    var videoSize by remember { mutableStateOf(VideoSize.UNKNOWN) }
    // The texture keeps its size when the monitor gets another (see buffer), but not when the
    // file's own shape becomes known or the next clip has another, also while a paused frame
    // is held. Re-pick the same slot at the settled size, so Play cannot briefly
    // display the old buffer cropped to a different viewport.
    var resize by remember(player) { mutableIntStateOf(0) }
    // (a layer without a pick too – at the timeline's own rate: a paused player given a surface of another size draws the
    // next frames it holds on it, and stood a third of a second on after full screen, measured on the vivo)
    val resizing = remember(player) { booleanArrayOf(false) }
    LaunchedEffect(player, resize) {
        if (resize > 0) {
            kotlinx.coroutines.delay(100)
            if (!state.playing) { if (pickActive.get()) repick.intValue++ else { repaint(player); kotlinx.coroutines.delay(150) } }
            resizing[0] = false
        }
    }
    // the segment (index in the player) whose frame has actually been drawn on the layer's surface – until then the layer
    // isn't shown at all, so a dissolve never blends in an empty (black) surface while the decoder starts
    var drawnIndex by remember { mutableIntStateOf(-1) }
    var view by remember { mutableStateOf<android.view.TextureView?>(null) }
    val paused = remember(player) { LayerLanding() }
    val receipt = remember(player) { LayerPicture() }
    var confirmed by remember(player) { mutableIntStateOf(-1) }
    val repeatedIds by androidx.compose.runtime.rememberUpdatedState(repeated)
    val currentCuts by androidx.compose.runtime.rememberUpdatedState(covered)
    fun invalidatePicture() {
        paused.seek(view?.surfaceTexture?.timestamp ?: 0L)
        receipt.reset(view?.surfaceTexture?.timestamp ?: 0L)
        released.clear()
        confirmed = -1
    }
    DisposableEffect(player) {
        val l = object : Player.Listener {
            private var sized = false
            // ready: the renderer has begun (where the player stood then) – seeks from here keep its times
            override fun onPlaybackStateChanged(playbackState: Int) {
                // (by the player's state now: a late event from an earlier prepare is no word on this one)
                if (playbackState == Player.STATE_READY && player.playbackState == Player.STATE_READY) clock.unsure = false
            }
            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                if (width <= 0 || height <= 0) return
                if (sized && !state.playing && !handoff) { resize++; resizing[0] = true }
                sized = true
            }
            override fun onVideoSizeChanged(v: VideoSize) { videoSize = v }
            // (a layer player that fails shows nothing – in the trail, with the file)
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                drawnIndex = -1
                invalidatePicture()
                // (the phone took the codec: the background jobs let go of theirs before the layer tries again)
                val at = android.os.SystemClock.uptimeMillis()
                if (se.gendut.klipp.engine.CodecLoss.seen(error.errorCode, se.gendut.klipp.engine.CodecLoss.errorsOf(error), at)) {
                    se.gendut.klipp.engine.BackgroundWork.codecLost()
                    faults?.codecLost(player.currentMediaItemIndex, at)
                }
                if (!handoff) {
                    repick.intValue++ // wake the paused sync loop, even outside the segment
                }
                val causes = generateSequence<Throwable>(error) { it.cause }.take(8).joinToString(" > ") {
                    "${it.javaClass.simpleName}@${it.stackTrace.firstOrNull()}"
                }
                CrashReport.note("layer ${layer.name} causes: $causes")
                se.gendut.klipp.CrashReport.note("layer ${layer.name}: ${error.errorCodeName} ${error.message} (${error.cause?.javaClass?.simpleName}: ${error.cause?.message}) item ${player.currentMediaItemIndex} ${player.currentMediaItem?.localConfiguration?.uri?.lastPathSegment}")
            }
            override fun onRenderedFirstFrame() {
                // (a late word from the items just taken away, see LayerFiles: nothing is to be shown)
                if (player.mediaItemCount == 0) return
                drawnIndex = player.currentMediaItemIndex
                paused.first(drawnIndex)
                receipt.first(drawnIndex)
                if (player.playerError == null) faults?.rendered(drawnIndex, android.os.SystemClock.uptimeMillis())
                TRACE.log("firstFrame", "layer=${layer.name} idx=${player.currentMediaItemIndex} pos=${player.currentPosition}")
            }
            // if it plays, it draws (safety net in case a first-frame event never arrives)
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) drawnIndex = player.currentMediaItemIndex
                TRACE.log("isPlaying", "layer=${layer.name} $isPlaying idx=${player.currentMediaItemIndex} pos=${player.currentPosition}")
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // played on into the next segment: its frame follows right away (pre-buffered); a seek waits for its frame
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) invalidatePicture()
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) drawnIndex = player.currentMediaItemIndex else drawnIndex = -1
                TRACE.log("itemTransition", "layer=${layer.name} reason=$reason idx=${player.currentMediaItemIndex} pos=${player.currentPosition}")
            }
        }
        // the player may already have its picture (a layer player is kept across rebuilds): its size is only reported
        // when it changes, so it is read here – left unknown, the layer counted as covering the whole frame
        player.videoSize.takeIf { it.width > 0 && it.height > 0 }?.let { videoSize = it }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }
    // the size of the picture segment [sg] shows, for what it covers (see coverBox): the player's own when it reports one –
    // with video effects set it doesn't, the effects fit the picture into the surface themselves – otherwise its file's
    // (a picture's, or a video's display size), read once in the background; unknown = covers nothing
    fun shownSize(sg: Seg): VideoSize = videoSize.takeIf { it.width > 0 && it.height > 0 }
        ?: controller.uriOf(sg.src.item)?.let { se.gendut.klipp.engine.Occlusion.Sizes.of(ctx, it) }?.let { (w, h) -> VideoSize(w, h) }
        ?: VideoSize.UNKNOWN
    // the image from the proxy when there is one (swapped when a proxy is ready – once playback has stopped: reloading
    // the layer's items while it plays made it seek and wait mid-play)
    var proxyRev by remember { mutableIntStateOf(se.gendut.klipp.engine.Proxies.revision) }
    LaunchedEffect(Unit) {
        snapshotFlow { se.gendut.klipp.engine.Proxies.revision to (state.playing || state.scrubbing) }
            .collect { (r, busy) -> if (!busy) proxyRev = r }
    }
    // each item's start in its file (ms): where its frames' times are counted from (see LayerClock.baseUs)
    val clipStartMs = remember(segs, preMs) { segs.indices.map { k -> clipStartMs(segs[k], preMs[k]) } }
    // an export lets the layer's decoder go; afterwards the player is prepared again (the sync loop seeks as needed)
    val exporting = se.gendut.klipp.engine.BackgroundWork.exporting
    LaunchedEffect(player, exporting) {
        if (exporting) { player.playWhenReady = false; player.stop() }
        else if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
            if (restart != null && player.playerError != null) {
                restart()
                return@LaunchedEffect
            }
            val k = player.currentMediaItemIndex
            player.prepare()
            clock.baseUs = clipStartMs.getOrNull(k)?.let { (it + player.currentPosition) * 1000 } ?: Long.MIN_VALUE
            clock.unsure = true
        }
    }
    /** The segment at the playhead (−1: none). */
    var active by remember { mutableIntStateOf(-1) }
    // the segment whose effects (grade, LUT) are loaded in the player: the active one, or in a gap the one the player
    // is already waiting on – so the LUT is there from the first frame instead of a few frames in
    var cue by remember { mutableIntStateOf(-1) }
    // the segments the player's items were last set for (the same again: only a file changed – a proxy, a picture's video)
    val itemsFor = remember(player) { arrayOfNulls<LayerItems>(1) }
    // the player was stopped to let go of its decoder (LayerRest): woken by a seek, wherever it stands
    val resting = remember(player) { booleanArrayOf(false) }
    // the project this composition's segments are from
    val segsProject = controller.snapshotProject
    val epoch = controller.snapshotEpoch
    val restoring = controller.restoring
    val openProject = controller.currentId
    fun filesNow() = if (controller.restoring) null else LayerFiles.of(segs, segsProject, controller.currentId, controller::uriOf)
    // (the addresses are no Compose state: looked up again after each edit – a file linked again, or an undone link)
    val sources = remember(controller, controller.revision, epoch, segs, segsProject, openProject, restoring) { filesNow() }
    LaunchedEffect(segs, proxyRev, preMs, HoldVideos.revision, shortSide, segsProject, openProject, restoring, epoch, sources) {
        // every segment's file before the player is touched: during a project switch the addresses are gone (or already the
        // next project's) while the old segments are still composed, and an item without an address crashed the app
        fun clearItems() {
            invalidatePicture()
            player.stop()
            player.clearMediaItems()
            drawnIndex = -1
            itemsFor[0] = null
        }
        val files = filesNow()
        if (files.isNullOrEmpty() || controller.snapshotEpoch != epoch) {
            clearItems()
            // (a switch that fails brings the same segments back: the end of the restoring starts this effect again)
            return@LaunchedEffect
        }
        // (the pictures' videos first: made in the background, the list is built once they are all there)
        val stills = files.map { u -> u.takeIf { se.gendut.klipp.engine.Stills.isStillFile(it) }?.path?.let { java.io.File(it) } }
        val videos = stills.mapIndexed { k, f -> f?.let { se.gendut.klipp.engine.HoldVideos.file(it, segs[k].dur) } }
        val waiting = stills.indices.filter { stills[it] != null && videos[it] == null }
        if (waiting.isNotEmpty()) {
            clearItems()
            recheck++ // disappeared between planning and installation: partition again and request it
            return@LaunchedEffect
        }
        if (restart != null && player.playerError != null) {
            restart()
            return@LaunchedEffect
        }
        invalidatePicture()
        val was = itemsFor[0]?.takeIf { it.project == segsProject && it.epoch == epoch }
        // the same segments from another file (a proxy finished): the same picture – the last frame stays on the surface
        // until the new one, the player where it stood (it was hidden: the layer below blinked through for 60 ms, the vivo)
        val same = was != null && was.segs == segs && was.preMs == preMs && player.mediaItemCount == segs.size
        // (nor when only other segments changed – a render further on taken in, or no longer valid for the blend mode just
        // chosen: a photo was gone for up to 0.3 s at each press, the clip below bare)
        val at = player.currentMediaItemIndex
        val candidate = if (same) at.takeIf { it in segs.indices }
            else if (was != null && drawnIndex == at && active == at && player.mediaItemCount == was.segs.size)
                LayerKeep.index(was.segs, was.preMs, at, segs, preMs) else null
        // Compare the sources before proxy substitution. A relink can change the picture without moving any cut.
        val keepAt = candidate?.takeIf { was?.files?.getOrNull(at) == files[it] }
        val keepMs = player.currentPosition
        player.stop()
        player.setMediaItems(segs.mapIndexed { k, seg ->
            // freeze frame: just the frame (the player stays paused on it for the whole segment, see below)
            val s = seg.src as? SegSrc.Media ?: (seg.src as SegSrc.Still).let { st -> SegSrc.Media(st.item, st.sec, 0.0) }
            MediaItem.Builder().setUri(videos[k]?.let { android.net.Uri.fromFile(it) } ?: se.gendut.klipp.engine.Proxies.videoUri(files[k]))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        // start ≥ 0 and end after start (camera files can have a negative start time, see Playback.clipped)
                        .setStartPositionMs(clipStartMs[k])
                        .setEndPositionMs(((s.srcIn + (if (s.speed == 0.0) 0.1 else (seg.dur + (if (handoff) HANDOFF_ITEM_TAIL_S else UPPER_ITEM_TAIL_S)) * kotlin.math.abs(s.speed))) * 1000).roundToLong().coerceAtLeast((s.srcIn * 1000).roundToLong().coerceAtLeast(0L) + 1))
                        .build()
                ).build()
        }, keepAt ?: 0, if (keepAt != null) keepMs else 0L)
        if (keepAt == null) drawnIndex = -1 else if (!same) { if (cue == at) cue = keepAt; drawnIndex = keepAt; active = keepAt }
        itemsFor[0] = LayerItems(segs, preMs, files, segsProject, epoch)
        resting[0] = false
        player.prepare()
        clock.baseUs = clipStartMs.getOrNull(keepAt ?: 0)?.let { (it + if (keepAt != null) keepMs else 0L) * 1000 } ?: Long.MIN_VALUE
        // (where the renderer begins is known once the player is ready – a seek before then starts it again, see seekLayer)
        clock.unsure = true
        TRACE.log("base", "layer=${layer.name} items set base=${clock.baseUs} kept=$keepAt")
        // a paused layer sleeps until the playhead moves: woken, it picks this place's frame again from the new items
        repick.intValue++
    }
    // the layer's view (its latest frame time, for the playback summary)
    // the edit point layer stays after a pause until the main player's frame is graded again (see HandBack)
    var holding by remember { mutableStateOf(false) }
    // playing a segment's pre-roll (unseen, see preMs)
    var preRolling by remember { mutableStateOf(false) }
    /** Whether [seekLayer] to item [idx] starts the player afresh (a restart always gives frames, also where it stands). */
    fun restarts(idx: Int): Boolean = idx != player.currentMediaItemIndex || player.playbackState == Player.STATE_IDLE ||
        (clock.unsure && !se.gendut.klipp.engine.CutTrace.before588)
    /**
     * A seek in the layer's player. Its frames' times are counted from where its renderer began (Media3: the first stream
     * after a reset), and a seek to another item doesn't reset it – the times then depended on what had played before
     * (measured: −54.7 s at an edit point), so stabilization, tracked windows, masks and the edit point layer's
     * transitions got the wrong frame's values (plan risk 6). To another item: a fresh start, from a known point.
     */
    fun seekLayer(idx: Int, ms: Long) {
        // (the layer has been left without that segment – its clip is drawn by the main player now, a blend mode back to
        // Normal – while a paused pick still held the player: the app went down. There is nothing to show, the player rests)
        if (idx !in segs.indices) { invalidatePicture(); player.stop(); return }
        resting[0] = false
        paused.seek(view?.surfaceTexture?.timestamp ?: 0L)
        // Preserve the visible texture across a same-item sync correction.
        if (idx != player.currentMediaItemIndex || player.playbackState == Player.STATE_IDLE ||
            active != idx || preRolling) invalidatePicture()
        // (also before the player is ready after a prepare: the renderer may begin where this seek lands rather than where the
        // prepare stood – measured on the vivo: the items set again while paused (a finished render), sought at once to
        // 9.3 s, and every frame's time came out 9.3 s early; the paused pick never found its frame and gave up after 2 s,
        // the frame from before the scrub showing meanwhile)
        if (restarts(idx)) {
            player.stop(); player.seekTo(idx, ms); player.prepare()
            clock.baseUs = clipStartMs(segs[idx], preMs[idx]).let { (it + ms) * 1000 }
            clock.unsure = true
            TRACE.log("base", "layer=${layer.name} restart idx=$idx ms=$ms base=${clock.baseUs}")
        } else player.seekTo(idx, ms)
    }
    // the loop below outlives a plan: an edit on another track or a new frame size leaves this layer's segments as they
    // are, and a restart would drop the HandBack and the recovery mid-play. It reads the newest plan once per frame
    val syncPlan = remember(plan, planName, handoff) { SyncPlan(plan, planName, handoff) }
    val latestPlan by androidx.compose.runtime.rememberUpdatedState(syncPlan)
    // Follow the main player. Both play at normal speed from the same starting point, so they don't drift apart
    // (no time stretch). The layer only starts once the main player's position actually begins to advance –
    // otherwise it ends up ahead by the main player's startup delay. The drift is measured continuously (diagnostics view)
    // and only a real hiccup (> 200 ms, e.g. a decoder that got stuck) is corrected with a seek.
    // proxyRev: when a proxy is swapped in the segments are reloaded (the player then starts from the beginning) – sync
    // restarts and seeks to the playhead right away, even when it is standing still
    LaunchedEffect(segs, main, proxyRev, preMs, epoch, sources) {
        if (TRACE.on) TRACE.log("segs", "layer=${layer.name} starts=${segs.map { "%.2f".format(java.util.Locale.ROOT, it.start) }} pre=$preMs prerollOff=${Preroll.off}")
        var dragAt: Double? = null
        var lastSeek = 0L
        val recovery = LayerRecovery()
        // the paused pick (see the pick above): which segment and slot it is for, its attempts and seeks
        var pickKey = Long.MIN_VALUE; var pickGen = 0; var pickAttempt = 0; var pickSeeks = 0; var pickAt = 0L
        var pickDone = false; var pickSlotUs = 0L; var pickFromStart = false; var seenRepick = repick.intValue
        // the frame the pick found (timeline µs, as LayerClock gives it; MIN_VALUE = none)
        var pickFoundUs = Long.MIN_VALUE
        // Surface baseline for this pick. A recognized release after Found
        // can already be on the texture when this loop polls the result.
        var pickStamp = 0L; var pickDoneAt = 0L
        val pickName = layer.name
        // started from the frame shown (see below): it stands there, not on the playhead, until it runs
        var fromShownHeld = false
        // … that far behind the playhead (ms): the rate follower begins with it when the layer runs
        var startLateMs = 0.0
        var lastMainMs = -1L
        val stats = SyncStats.forLayer(layer.name)
        // the layer's clock on the main player's while playing (not the edit point layer's: it goes by its own at the cut)
        val rate = LayerSync.Rate()
        // (frames released since this time (ns) and for this segment count for it)
        var rateFromNs = 0L; var rateSeg = -1
        val hand = HandBack(se.gendut.klipp.engine.Occlusion::mainFrames, se.gendut.klipp.engine.Occlusion::filmedFrames, se.gendut.klipp.engine.Occlusion::showMain, TRACE::log)
        var seenSeg = -1
        var seenTexture = 0L
        val clocks = segs.map { sg -> (sg.src as? SegSrc.Media)?.let { LayerClock.SegTime(sg.start, it.srcIn, it.speed, sg.end, sg.cut) } }
        // when the current pre-roll began (uptime ms; 0 = none)
        var prerollAt = 0L
        // since when playback runs (frame time ms; 0 = paused)
        var playingSince = 0L
        // paused and done seeking: sleep until playback starts or the playhead moves (no needless frame loop)
        suspend fun idle() {
            val ph = state.playhead
            val target = state.dragTarget
            val landing = state.landing
            val rp = repick.intValue
            snapshotFlow { state.playing || state.playhead != ph || state.dragTarget != target || state.landing != landing || repick.intValue != rp }.first { it }
            lastMainMs = -1L
        }
        fun seekDrag(t: Double, i: Int, now: Long, fpsP: Double) {
            val seg = segs[i]
            if (dragAt != t) {
                dragAt = t
                val held = pick.active && !pick.dragging
                pick.drag()
                pickKey = Long.MIN_VALUE
                pickActive.set(false)
                state.layersPicking.remove(pickName)
                if (player.playWhenReady) player.pause()
                val grid = se.gendut.klipp.engine.FrameGrid(fpsP)
                val k = Math.round(t * fpsP)
                val from = maxOf(seg.start, grid.dragStartUs(k) / 1e6)
                val ms = LayerSync.pausedMs(from, seg, preMs[i])
                val same = player.currentMediaItemIndex == i && player.currentPosition == ms
                if (held && same) seekLayer(i, ms + 1)
                if (!player.isScrubbingModeEnabled) player.isScrubbingModeEnabled = true
                if (held || resting[0] || !same) seekLayer(i, ms)
                paused.plain(i, k, drag = true)
                lastSeek = now
            }
        }
        // Run from the driver's tick even if our own frame loop already ran or is asleep.
        val dispatch: (Double) -> Unit = send@{ t ->
            if (itemsFor[0] == null || player.playerError != null || state.playing || state.live != null) return@send
            val i = segs.indices.indexOfFirst { previewContains(t, segs[it].start - preS(it), segs[it].end) }
            val seg = segs.getOrNull(i) ?: return@send
            val media = seg.src as? SegSrc.Media ?: return@send
            cue = i
            clock.srcIn = media.srcIn - preMs[i] / 1000.0
            clock.posSec = LayerSync.targetMs(t, seg, preMs[i]) / 1000.0
            clock.item = seg.src.item
            clock.seg = clocks[i]
            seekDrag(t, i, android.os.SystemClock.uptimeMillis(), controller.snapshot.fps)
        }
        if (!handoff) state.dragSeeks[pickName] = dispatch
        // (marks left by the edit point layer are lifted right away when it stops, not after they lapse)
        try { while (true) {
            val now = withFrameNanos { it } / 1_000_000
            if (itemsFor[0] == null) continue
            val planned = latestPlan
            if (state.playing) paused.clear()
            // a step from a standing picture, no still over it: the main player is sought once the playhead has rested
            // (PlaybackSync) – the layer with it, not ahead of it (it changed up to 0.1 s before the clip under it, measured)
            val drag = state.dragTarget.takeIf { !handoff && !state.playing && state.live == null }
            if (drag == null) {
                dragAt = null
                // A pick may need several seeks before it emits anything.
                if (!state.playing && !handoff && state.scrubbing && state.landing == null) continue
                if (player.isScrubbingModeEnabled) player.isScrubbingModeEnabled = false
            }
            val mainMs = main?.currentPosition
            val advancing = mainMs != null && lastMainMs >= 0 && mainMs != lastMainMs && main.isPlaying
            lastMainMs = mainMs ?: -1L
            // (by the playhead until the main player has been told to play: as playback begins it may still stand where its
            // paused pick left it, before the slot – the layer then took itself for outside its segment, measured)
            // (paused at the timeline's very end – "go to end", played to the end – the main player shows the last frame
            // (Playback.inside): so does the layer, or a clip ending there with the timeline vanished and the one under it showed)
            val t = if (mainMs != null && state.playing && main.playWhenReady) LayerSync.timelineSec(mainMs, controller.snapshot.fps)
                else (drag ?: se.gendut.klipp.playheadSec(state.playhead)).let { p -> lastFrameAt(controller.snapshot)?.let { minOf(p, it) } ?: p }
            var i = if (handoff && !state.playing) -1 else segs.indices.indexOfFirst { k -> previewContains(t, segs[k].start - preS(k), segs[k].end) }
            // A failed player is IDLE even if its position equals the cue. A
            // position-only sync then leaves an entire layer missing indefinitely.
            // Reopen at the actual timeline position, or prime the next item.
            if (faults != null && restart != null && player.playerError != null) {
                // (a failed layer has no frame to wait for)
                state.layersPicking.remove(pickName)
                val idx = if (i >= 0) i else segs.indexOfFirst { it.start > t }
                if (!se.gendut.klipp.engine.BackgroundWork.exporting && idx in 0 until player.mediaItemCount) {
                    val sg = segs[idx]
                    cue = idx
                    val visible = i >= 0 && t >= sg.start && state.playing
                    if (!state.playing && faults.settling(now)) continue
                    faults.playing(state.playing)
                    if (faults.awaitsCodec(now)) continue
                    when (faults.poll(idx, visible, now)) {
                        LayerFault.Action.RETRY -> {
                            CrashReport.note("layer ${layer.name}: recreate failed player for item $idx")
                            restart()
                            return@LaunchedEffect
                        }
                        LayerFault.Action.STOP -> {
                            state.playing = false
                            playback?.onError(Str.t(R.string.playback_decoder_failed))
                        }
                        LayerFault.Action.WAIT -> if (!state.playing) idle()
                    }
                } else if (!state.playing) idle()
                continue
            }
            if (handoff && !state.playing && hand.paused(now)) {
                // paused during the handover: the main player draws its frame again (a seek one millisecond away, as
                // Playback.redraw), now with its film; the layer stays meanwhile
                main?.let { m -> val pos = m.currentPosition; m.seekTo(if (pos < 1) pos + 1 else pos - 1) }
            }
            val held = hand.held
            if (held >= 0) {
                holding = hand.holds(now, state.playing)
                if (holding) {
                    preRolling = false; active = held
                    if (player.playWhenReady) player.pause()
                    continue
                }
            }
            // the edit point layer stands down once the main player has the new clip going (it computed the same
            // picture in the main chain for a whole second before – twice the GPU work at every cut)
            // (outside its segments – and when paused – it starts over: a segment played again gets the layer again)
            if (handoff && i < 0) hand.leave()
            if (handoff && i >= 0) {
                // the main player plays on time (a decoder that has just started can still drop frames as late for a
                // while: they showed as a stutter right after the layer stood down)
                val calm = android.os.SystemClock.uptimeMillis() - androidx.media3.effect.KlippPrecision.lastLateAt >= HANDOFF_CALM_MS
                // … and no other layer is just starting (a dissolve's second half begins at the edit point – the main
                // player's film coming back then made three pictures to compute at once while that one got going)
                val starting = planned.uppers.any { l -> l.segs.any { it.start > t - HANDOFF_STARTING_S && it.start <= t + 0.05 } }
                if (!hand.plays(i, segs[i].clip?.id, t - segs[i].start, now, calm, starting)) i = -1
            }
            // (in a segment's pre-roll the layer plays unseen)
            preRolling = i >= 0 && Math.round(t * 1e6) < Math.round(segs[i].start * 1e6)
            // the edit point layer goes by its own player's clock at the edit point: it plays in step from the pre-roll on,
            // while the main player's reported position stands still exactly while its decoder switches at the cut – going
            // by that, the layer was seen only after the main player had held its last frame (~80 ms) and skipped the next
            // clip's first one (measured with CutTrace, a mark on the layer and frame-coded clips)
            if (handoff && preRolling && state.playing && player.isPlaying && player.currentMediaItemIndex == i) {
                // seen as soon as its view holds the segment's first frame (the item begins preMs before the segment) –
                // the player's reported position comes ~20 ms after the frame; it starts the layer if the frame's
                // time can't be told
                // … the frame that covers the edit point, that is: with the clip's frames off the main player's grid (a
                // pre-rendered piece at the project rate, then 4K 120 fps at 25 %: a frame every 33 ms that began 0–33 ms
                // after the cut) waiting for one that begins at the cut held the main player's last frame for 80–100 ms
                // On the timeline grid the segment's first frame is shown at its slot and every pre-roll frame before it
                // (LayerGrid): seen from that slot on – the time a frame is shown at, mapped back by the clock
                val shownPts = view?.surfaceTexture?.timestamp?.let { released.ptsAt(it) }
                val segUs = Math.round(segs[i].start * 1e6)
                val atCut = if (gridOn.get()) shownPts?.let { clock.timelineUs(it) }?.let { it >= se.gendut.klipp.engine.FrameGrid(controller.snapshot.fps).earliestUs(segUs) - 500 }
                    else shownPts?.let { clock.itemUs(it, clipStartMs[i]) }?.let { EditPointFrame.covers(it, released.stepUs(), preMs[i] * 1000) }
                val shown = shownPts?.let { clock.itemUs(it, clipStartMs[i]) }
                if (atCut == true || player.currentPosition >= preMs[i]) {
                    preRolling = false
                    TRACE.log("handStart", "seg=$i t=$t shown=$shown pos=${player.currentPosition}")
                }
            }
            // the main player fell behind while a pre-roll ran (a heavier picture, a slower phone): it stops right away
            // and isn't used again this session – the layer then starts on the frame itself, as before
            // (not when playback itself just started – the main player's own start can be late)
            if (state.playing) { if (playingSince == 0L) playingSince = now } else playingSince = 0L
            if (preRolling && handoff && now - playingSince >= PREROLL_ARMED_MS) {
                if (prerollAt == 0L) prerollAt = android.os.SystemClock.uptimeMillis()
                else if (androidx.media3.effect.KlippPrecision.lastLateAt >= prerollAt && !Preroll.off) {
                    Preroll.off = true
                    se.gendut.klipp.CrashReport.note("edit point pre-roll off: the video chain was late while it ran")
                }
                if (Preroll.off) { preRolling = false; i = -1 }
            } else prerollAt = 0L
            if (handoff) SyncStats.handoff(i >= 0 && !preRolling)
            // frames reaching the screen while the layer is seen (playback summary)
            if (i >= 0 && state.playing && !preRolling) {
                val ts = view?.surfaceTexture?.timestamp ?: 0L
                if (i != seenSeg) {
                    seenSeg = i
                    stats.visible(ts, now)
                } else {
                    stats.frame(ts, now)
                    if (!handoff && ts != seenTexture && drawnIndex == i && player.isPlaying &&
                        now - lastSeek > 250 && controller.snapshot.fps <= (view?.display?.refreshRate ?: 60f) + 0.5 &&
                        released.skippedBetween(seenTexture, ts)) {
                        se.gendut.klipp.engine.PlaybackMargin.onLayerGap(Math.round(t * 1e6))
                    }
                }
                seenTexture = ts
            } else seenSeg = -1
            if (i != active || !state.playing || preRolling) recovery.reset()
            active = i
            if (TRACE.on && (state.playing || handoff)) {
                val vis = i >= 0 && drawnIndex == i && !preRolling && (!handoff || state.playing || holding) && !(handoff && se.gendut.klipp.engine.CutTrace.mode == 2)
                TRACE.log("loop", "layer=${layer.name} t=${"%.4f".format(t)} main=$mainMs i=$i drawn=$drawnIndex pre=$preRolling vis=$vis " +
                    "idx=${player.currentMediaItemIndex} pos=${player.currentPosition} pwr=${player.playWhenReady} playing=${player.isPlaying} " +
                    "state=${player.playbackState} tex=${view?.surfaceTexture?.timestamp ?: 0L} ready=${hand.readyAt} down=${hand.down}")
            }
            // the edit point layer covering the whole frame, opaque, while playing: the main player's picture of the same
            // clip isn't seen – its film is skipped until the layer begins to stand down (and not in the last LEAD of the
            // layer's segment), see Occlusion.hideMain
            if (handoff && se.gendut.klipp.engine.CutTrace.mode != 2 && i >= 0 && !preRolling && hand.readyAt == 0L && state.playing && drawnIndex == i && player.isPlaying) {
                val sg = segs[i]
                val ahead = t + se.gendut.klipp.engine.Occlusion.LEAD_S
                val shown = shownSize(sg)
                if (se.gendut.klipp.engine.Occlusion.stable(sg, t, ahead) && coverBox(sg, t, planned.plan, shown, gradeOf)?.contains(planned.canvas) == true) {
                    planned.mainLayer?.at(t)?.clip?.id?.let { c -> se.gendut.klipp.engine.Occlusion.hideMain(c); hand.covers(c) }
                }
            }
            // covering the whole frame, opaque, while playing: the clips below aren't seen – their film is skipped
            // (marked until LEAD before this one ends, so they are graded again before they show)
            if (i >= 0 && !preRolling && planned.below.isNotEmpty() && state.playing && drawnIndex == i && player.isPlaying) {
                val sg = segs[i]
                val ahead = t + se.gendut.klipp.engine.Occlusion.LEAD_S
                val shown = shownSize(sg)
                // (not one whose blend mode is being tried out: the clip below can be seen at the next press, film and all)
                val cover = if (sg.clip?.id?.let { it in playback?.planApart.orEmpty() } != true &&
                    se.gendut.klipp.engine.Occlusion.stable(sg, t, ahead)) coverBox(sg, t, planned.plan, shown, gradeOf) else null
                if (cover != null) {
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    for (l in planned.below) {
                        val bs = l.at(t) ?: continue
                        val id = bs.clip?.id ?: continue
                        val size = controller.uriOf(bs.src.item)?.let { se.gendut.klipp.engine.Occlusion.Sizes.of(ctx, it) } ?: continue
                        val inside = se.gendut.klipp.engine.Occlusion.stableBelow(bs, t, ahead, cover.contains(planned.canvas), repeatedIds) &&
                            clipBox(bs, t, planned.plan, size)?.let { cover.contains(it) } == true
                        if (TRACE.on) TRACE.log("cover", "layer=${layer.name} t=${"%.3f".format(t)} shown=${shown.width}x${shown.height} video=${videoSize.width}x${videoSize.height} " +
                            "cover=$cover below=${bs.clip?.id} size=$size box=${clipBox(bs, t, planned.plan, size)} inside=$inside")
                        if (inside) se.gendut.klipp.engine.Occlusion.hide(id, nowMs)
                    }
                }
            }
            if (i < 0) {
                dragAt = null
                if (player.playWhenReady) player.pause()
                rate.reset(); rateFromNs = 0L
                // a pick from an earlier pause in a segment is over: the player now waits on its next segment (below).
                // Left standing, its end – a seek – came as that segment began while playing, over the prepared frame
                // HOLD in LayerGridEffect stopped requesting input. Clearing the
                // pick alone won't wake it up, even if its position is already
                // the perfect cue point. Resume input with a real seek/flush.
                val held = pick.active
                state.layersPicking.remove(pickName)
                if (held || pickKey != Long.MIN_VALUE) {
                    pick.clear(); pickKey = Long.MIN_VALUE; pickActive.set(false); pickFoundUs = Long.MIN_VALUE
                    fromShownHeld = false
                }
                // prepare the next segment right away (paused on its first frame) – the file is opened and the decoder started
                // in good time, even the first time and with heavy originals (4K, HEVC) that take a while to get going
                val next = segs.indexOfFirst { it.start > t }
                // (not while codecs are short and it is far off, or there is none: see LayerRest)
                if (!handoff && LayerRest.rests(se.gendut.klipp.engine.BackgroundWork.previewFirst, segs.getOrNull(next)?.let { it.start - t })) {
                    if (player.playbackState != Player.STATE_IDLE) {
                        player.stop()
                        invalidatePicture()
                        drawnIndex = -1
                        resting[0] = true
                        TRACE.log("rest", "layer=${layer.name} t=$t next=$next")
                    }
                    if (!state.playing) idle()
                    continue
                }
                // (also when it is in that segment but not at its start: a layer with a single segment, or one played
                // before, still stood where it stopped – and had to seek from a keyframe as the segment began)
                val cueIndex = if (next < 0 && held) player.currentMediaItemIndex else next
                val cueMs = if (next < 0) player.currentPosition else waitMs(next)
                val prep = if (resting[0] && next >= 0) LayerSync.Prepare.SEEK
                    else LayerSync.prepare(held, player.currentMediaItemIndex, player.currentPosition, cueIndex, cueMs)
                val sought = prep != LayerSync.Prepare.READY
                if (sought) {
                    if (prep == LayerSync.Prepare.FLUSH) seekLayer(cueIndex, cueMs + 1)
                    seekLayer(cueIndex, cueMs)
                    lastSeek = now
                    TRACE.log("seek", "layer=${layer.name} wait idx=$cueIndex ms=$cueMs t=$t")
                }
                if (next >= 0) {
                    cue = next
                    // the clock for the segment waited on (risk 6): its effects are already loaded (cue), and the frame it
                    // waits on – and the first ones after it starts – read their source time from the clock (stabilization,
                    // tracked windows, animated masks). Before, the previous segment's values stayed until it became active
                    val ns = segs[next]
                    clock.srcIn = (ns.src as? SegSrc.Media)?.let { it.srcIn - preMs[next] / 1000.0 } ?: (ns.src as? SegSrc.Still)?.sec ?: 0.0
                    clock.posSec = waitMs(next) / 1000.0; clock.item = ns.src.item
                    clock.seg = clocks[next]
                }
                if (!state.playing && !sought) idle()
                continue
            }
            val seg = segs[i]
            cue = i
            val media = seg.src as? SegSrc.Media
            // freeze frame: stays on the frame (the segment's start) the whole time
            val speed = media?.speed?.toFloat() ?: 1f
            // (… times the rate that keeps it on the main player's clock while playing, see LayerSync.Rate)
            val want = speed * rate.factor.toFloat()
            if (abs(player.playbackParameters.speed - want) > (if (rate.factor == 1.0) 0f else 0.002f * speed)) player.setPlaybackSpeed(want)
            // (the item starts at the segment's source time, less its pre-roll; inside the segment this is Seg.sourceAt – the
            // same mapping as the export – but it must hold before the segment's start too: during the edit point layer's
            // pre-roll t is before it. Taking the segment's start there instead (Seg.sourceAt is null outside) made the
            // target jump by the whole pre-roll – a sync seek with lead just before the cut put the layer two frames ahead,
            // measured with CutTrace and frame-coded clips: at the cut a frame was skipped)
            val target = if (media == null) 0L else LayerSync.targetMs(t, seg, preMs[i])
            clock.srcIn = media?.let { it.srcIn - preMs[i] / 1000.0 } ?: (seg.src as SegSrc.Still).sec; clock.posSec = target / 1000.0; clock.item = seg.src.item
            clock.seg = clocks[i]
            // (let go of its decoder: it may stand on the very place wanted, and no seek would start it)
            if (resting[0] && drag == null) { seekLayer(i, target.coerceAtLeast(0L)); lastSeek = now; continue }
            // Observe the actual TextureView on the existing frame loop.
            // isPlaying and item transitions alone do not prove a new picture.
            if (!preRolling && !handoff && playback != null && media != null &&
                player.currentMediaItemIndex == i) {
                val end = currentCuts?.endFor(seg)
                if (end != null && confirmed != i && drawnIndex == i) {
                    val stamp = view?.surfaceTexture?.timestamp ?: 0L
                    val pts = released.ptsAt(stamp)
                    val inItem = pts != null && receipt.inRange(clock.itemUs(pts, clipStartMs[i]),
                        released.stepUs(), preMs[i], target)
                    if (receipt.matches(i, stamp, inItem, pts != null)) confirmed = i
                }
                val visible = state.playing && main?.isPlaying == true &&
                    !se.gendut.klipp.engine.BackgroundWork.exporting
                val coveredNow = visible && end != null && Math.round(t * 1e6) < end
                val missing = coveredNow && confirmed != i
                when (recovery.poll(now, missing, coveredNow && player.playerError != null)) {
                    LayerRecovery.Action.WAIT -> Unit
                    LayerRecovery.Action.RETRY -> {
                        CrashReport.note("layer ${layer.name}: retry item $i (missing=$missing)")
                        drawnIndex = -1
                        invalidatePicture()
                        player.stop()
                        seekLayer(i, target)
                        lastSeek = now
                        continue
                    }
                    LayerRecovery.Action.STOP -> {
                        state.playing = false
                        playback.onError(Str.t(R.string.playback_decoder_failed))
                        continue
                    }
                }
            }
            // (once going it keeps going while the main player plays: its reported position often stands still for a few
            // display frames although it plays on – the layer was paused, and often sought, at each of those)
            val run = media != null && state.playing && (main == null || advancing || player.playWhenReady && main.isPlaying)
            // paused on a layer drawn through the grid: the slot's frame as the export has it, not the first frame at the
            // position (Media3 shows that one – the next slot's frame, measured on the vivo). The playhead stays; the layer
            // is sought before the slot and its grid shows only the slot's frame; the sync below stays out of it meanwhile
            val fpsP = controller.snapshot.fps
            if (drag != null && media != null) {
                seekDrag(t, i, now, fpsP)
                continue
            }
            if (!state.playing && media != null && gridOn.get() && fpsP > 0.0 && !handoff && t >= seg.start - 1e-6) {
                val g = se.gendut.klipp.engine.FrameGrid(fpsP)
                val k = Math.round(t * fpsP)
                val firstSlot = k == Math.round(seg.start * fpsP)
                val key = i * 1_000_000_000L + k
                val itemStart = seg.start - preS(i)
                // (a seek to where the player stands is ignored – no flush, no frames: first a millisecond away)
                fun pickSeek(r: se.gendut.klipp.engine.PausedPick.Request, ms: Long) {
                    // (a restart is never ignored: once, straight there. Its flushes can't be counted – two restarts in a row
                    // gave one, and the pick waited for the other until it gave up (F0928) – the player tells when it is done)
                    val restart = restarts(i)
                    val same = !restart && player.currentPosition == ms
                    val request = r.copy(flushes = if (same) 2 else 1, restart = restart)
                    pick.request(request)
                    if (same) seekLayer(i, ms + 1)
                    seekLayer(i, ms); lastSeek = now
                    // (delivered on the playback thread, in order after the restart's stop, seek and prepare)
                    if (restart) player.createMessage { _, _ -> pick.restarted(request) }.send()
                }
                fun fallback(why: String) {
                    pick.clear(); pickDone = true; pickDoneAt = now; pickStamp = view?.surfaceTexture?.timestamp ?: 0L
                    TRACE.log("pick", "layer=${layer.name} fallback $why")
                    se.gendut.klipp.CrashReport.note("layer ${layer.name} paused at %.3f s: %s – sought plainly".format(java.util.Locale.ROOT, t, why))
                    // (paused: down to the slot's frame, as the sync below does it – see LayerSync.pausedMs)
                    seekLayer(i, LayerSync.pausedMs(g.timeOf(k) / 1e6, seg, preMs[i])); lastSeek = now
                }
                fun attempt(): Boolean {
                    val backs = se.gendut.klipp.engine.PausedSeek.backs(fpsP)
                    val slotSec = g.timeOf(k) / 1e6
                    // the attempts' starts before the slot, never before the layer's item (its pre-roll included), the
                    // item's start once and within reach
                    val starts = backs.map { slotSec - it }.filter { it > itemStart + 1e-6 } +
                        listOfNotNull(itemStart.takeIf { slotSec - it <= se.gendut.klipp.engine.PausedSeek.MAX_BACK_S })
                    val from = starts.getOrNull(pickAttempt) ?: return false
                    pickFromStart = from <= itemStart + 1e-6
                    pickSeek(se.gendut.klipp.engine.PausedPick.Request(pickGen, pickSlotUs, pickFromStart, firstSlot = firstSlot, stepUs = g.stepUs), LayerSync.targetMs(from, seg, preMs[i]).coerceAtLeast(0)); pickSeeks++
                    return true
                }
                if (repick.intValue != seenRepick) { seenRepick = repick.intValue; pickKey = Long.MIN_VALUE }
                if (key != pickKey) {
                    pickActive.set(true)
                    pickKey = key; pickGen++; pickAttempt = 0; pickSeeks = 0; pickDone = false; pickSlotUs = g.timeOf(k); pickAt = now
                    pickDoneAt = 0L
                    // (a layer that can't be seen here keeps no still waiting)
                    if (seg.alpha(t) > 0f) state.layersPicking[pickName] = key else state.layersPicking.remove(pickName)
                    pickFoundUs = Long.MIN_VALUE
                    pickResult.set(null)
                    if (player.playWhenReady) player.playWhenReady = false
                    if (!attempt()) fallback("no attempt")
                } else if (!pickDone) {
                    val result = pickResult.getAndSet(null)
                    val r = result?.first
                    when {
                        r != null && r.gen != pickGen -> {}
                        r is se.gendut.klipp.engine.PausedPick.Result.Found -> {
                            pickDone = true
                            pickDoneAt = now
                            pickFoundUs = r.frameUs
                            // The texture may already have arrived by this UI tick. The grid
                            // posted Found before its output was released to the surface.
                            val stamp = view?.surfaceTexture?.timestamp ?: 0L
                            pickStamp = PickShown.baseline(stamp, result!!.second, released.ptsAt(stamp) != null)
                        }
                        r is se.gendut.klipp.engine.PausedPick.Result.Exact -> {
                            val ms = LayerSync.frameMs(r.frameUs, seg, preMs[i])
                            if (++pickSeeks > 6) fallback("too many seeks") else {
                                pickSeek(se.gendut.klipp.engine.PausedPick.Request(pickGen, pickSlotUs, pickFromStart, exactUs = r.frameUs, firstSlot = firstSlot, stepUs = g.stepUs), ms.coerceAtLeast(0))
                            }
                        }
                        r is se.gendut.klipp.engine.PausedPick.Result.Earlier -> { pickAttempt++; if (pickSeeks > 6 || !attempt()) fallback("no attempt left") }
                        now - pickAt > 2000 -> fallback("no frame in time")
                    }
                }
                if (pickDone && state.layersPicking.containsKey(pickName)) {
                    // done once the frame is on the surface (a new frame there; the same picture again – a slot sharing
                    // its source frame – keeps the stamp: a short wait), or a plain seek's frame has had time to come
                    if (PickShown.done(view?.surfaceTexture?.timestamp ?: 0L, pickStamp, pickFoundUs != Long.MIN_VALUE, now - pickDoneAt))
                        state.layersPicking.remove(pickName)
                    else continue
                }
                if (pickDone) {
                    paused.picked(i, k)
                    idle()
                }
                continue
            } else if (pickKey != Long.MIN_VALUE || pick.dragging) {
                state.layersPicking.remove(pickName)
                // left the paused pick (playing, or a still): the layer stood before the slot – back to the playhead.
                // Played from there: to the frame it shows instead. A paused player shows the first frame after a seek at
                // once – from the playhead that is the next slot's (or a later one's), and it stood there while the main
                // player still showed the playhead's slot through its start (~150 ms, measured on the OnePlus). From the
                // frame shown, the layer's clock begins that much behind: the rate follower takes it back (LayerSync.Rate)
                // (only the pick for the playhead's slot: play pressed there. By the playhead – the main player may still
                // stand where its own pick left it, before the slot, as playback begins: measured 2.679 s for 2.80 s)
                val ph = se.gendut.klipp.playheadSec(state.playhead)
                val fromShown = state.playing && pickDone && pickFoundUs != Long.MIN_VALUE && media != null && fpsP > 0.0 &&
                    pickKey == i * 1_000_000_000L + Math.round(ph * fpsP) && LayerSync.startsFromShown(pickFoundUs, pickSlotUs)
                TRACE.log("pick", "layer=${layer.name} leave playing=${state.playing} found=$pickFoundUs slot=$pickSlotUs t=$t fromShown=$fromShown")
                pick.clear(); pickKey = Long.MIN_VALUE; pickActive.set(false)
                if (media != null) {
                    // (paused – a drag just over: down to the slot's frame, see LayerSync.pausedMs; rounded to the nearest
                    // millisecond the seek passed it, and the layer stood on the next one)
                    val ms = if (fromShown) LayerSync.frameMs(pickFoundUs, seg, preMs[i])
                        else if (!state.playing) LayerSync.pausedMs(if (fpsP > 0.0) Math.round(t * fpsP) / fpsP else t, seg, preMs[i]) else target
                    // (the pick may have left it on that very millisecond: a seek there is ignored – no flush, and the grid
                    // holds the frames after the pick's – first a millisecond away)
                    if (player.currentMediaItemIndex == i && player.currentPosition == ms) seekLayer(i, ms + 1)
                    seekLayer(i, ms); lastSeek = now
                }
                fromShownHeld = fromShown
                rate.reset(); rateFromNs = 0L
                if (fromShown) startLateMs = (pickSlotUs - pickFoundUs) / 1000.0
            }
            if (run && fromShownHeld) { rate.start(startLateMs); rateFromNs = System.nanoTime(); rateSeg = i }
            if (run || !state.playing) fromShownHeld = false
            val wantMs = if (!run && media != null) LayerSync.pausedMs(if (fpsP > 0.0) Math.round(t * fpsP) / fpsP else t, seg, preMs[i]) else target
            val d = if (fromShownHeld) LayerSync.Decision(null) else LayerSync.decide(
                curIndex = player.currentMediaItemIndex, curMs = player.currentPosition, wantIndex = i,
                wantMs = wantMs,
                running = run, ready = player.playbackState == Player.STATE_READY, msSinceSeek = now - lastSeek,
            )
            // A plain paused seek shows the first sample at or after its position. Moving forward
            // within that interval can leave both the stamp and first-frame count unchanged.
            val sameSample = if (!state.playing && !handoff && d.seekMs != null &&
                player.currentMediaItemIndex == i && drawnIndex == i && player.playbackState == Player.STATE_READY) {
                val stamp = view?.surfaceTexture?.timestamp ?: 0L
                val pts = released.ptsAt(stamp)
                pts != null && paused.repeats(i, stamp, player.currentPosition, wantMs, clock.itemUs(pts, clipStartMs[i]))
            } else false
            val standsDown = d.seekMs != null && handoff && hand.insteadOfSeek(now)
            if (!standsDown) d.seekMs?.let { seekLayer(i, it); lastSeek = now; stats.seeks++; TRACE.log("seek", "layer=${layer.name} sync idx=$i ms=$it t=$t cur=${player.currentMediaItemIndex}/${player.currentPosition} state=${player.playbackState} drawn=$drawnIndex err=${player.playerError?.errorCodeName}") }
            if (!state.playing && !handoff && player.currentMediaItemIndex == i &&
                (d.seekMs != null || abs(player.currentPosition - wantMs) <= LayerLanding.TOLERANCE_MS))
                paused.plain(i, Math.round(t * fpsP), sameSample)
            if (player.playWhenReady != run) player.playWhenReady = run
            if (run && player.isPlaying && d.seekMs == null) stats.record(player.currentPosition - target)
            if (!handoff && run && player.isPlaying && main?.isPlaying == true && d.seekMs == null && lastSeek != now && fpsP > 0.0) {
                if (rateFromNs == 0L || i != rateSeg) { rateFromNs = System.nanoTime(); rateSeg = i }
                // both players' newest frames since then: how much later the layer shows its slot than the main player
                val m = se.gendut.klipp.engine.MainFrames.released.latest()
                val l = released.latest()
                val lTl = l?.let { clock.timelineUs(it.first) }
                if (m != null && l != null && lTl != null && m.second > rateFromNs && l.second > rateFromNs) {
                    val g = se.gendut.klipp.engine.FrameGrid(fpsP)
                    val slotL = g.timeOf(Math.round(lTl * fpsP / 1e6))
                    val slotM = g.timeOf(Math.round((m.first + se.gendut.klipp.engine.MainFrames.originUs) * fpsP / 1e6))
                    val late = ((l.second - slotL * 1000) - (m.second - slotM * 1000)) / 1e6
                    val f = rate.factor
                    rate.sample(late, 1000.0 / (view?.display?.refreshRate ?: 60f).toDouble())
                    if (TRACE.on) TRACE.log("late", "layer=${layer.name} ms=${"%.1f".format(java.util.Locale.ROOT, late)}")
                    if (TRACE.on && rate.factor != f) TRACE.log("rate", "layer=${layer.name} factor=${"%.4f".format(java.util.Locale.ROOT, rate.factor)} late=${"%.1f".format(java.util.Locale.ROOT, rate.lateMs)} sample=${"%.1f".format(java.util.Locale.ROOT, late)}")
                }
            } else if (!run || lastSeek == now) { rate.reset(); rateFromNs = 0L }
            if (!state.playing && d.seekMs == null && player.playbackState != Player.STATE_BUFFERING) idle()
        } } finally {
            if (state.dragSeeks[pickName] === dispatch) state.dragSeeks.remove(pickName)
            hand.release()
            state.layersPicking.remove(pickName)
        }
    }
    // whether this layer's surface has a picture where the playhead stands (full screen's stand-in waits for it: a new
    // surface and a new player – the layers came one after another over black)
    if (!handoff) DisposableEffect(layer, player, segs, pending) {
        fun waitingAt(t: Double) = pending.any { (sg, _) -> previewContains(t, sg.start, sg.end) && sg.alpha(t) > 0f }
        val ready = check@{
            val t = se.gendut.klipp.playheadSec(state.playhead).let { p -> lastFrameAt(controller.snapshot)?.let { minOf(p, it) } ?: p }
            if (waitingAt(t)) return@check false
            val i = segs.indices.indexOfFirst { k -> previewContains(t, segs[k].start, segs[k].end) }
            i < 0 || segs[i].alpha(t) <= 0f || (!resizing[0] && drawnIndex == i && (view?.surfaceTexture?.timestamp ?: 0L) != 0L)
        }
        // Register at composition, before the next display tick can start a pick or a plain seek.
        val atTarget = check@{
            val t = (state.dragTarget ?: state.monitorTime()).let { p -> lastFrameAt(controller.snapshot)?.let { minOf(p, it) } ?: p }
            if (waitingAt(t)) return@check false
            val i = segs.indices.indexOfFirst { k -> previewContains(t, segs[k].start, segs[k].end) }
            i < 0 || segs[i].alpha(t) <= 0f || (!resizing[0] && drawnIndex == i &&
                player.currentMediaItemIndex == i && player.playbackState != Player.STATE_BUFFERING &&
                paused.shown(i, Math.round(t * controller.snapshot.fps), view?.surfaceTexture?.timestamp ?: 0L))
        }
        val atDrag: (Double) -> Boolean? = check@{ t ->
            if (waitingAt(t)) return@check false
            val i = segs.indexOfFirst { previewContains(t, it.start, it.end) }
            if (i < 0 || segs[i].alpha(t) <= 0f) return@check null
            val stamp = view?.surfaceTexture?.timestamp ?: 0L
            val fps = controller.snapshot.fps
            val slot = Math.round(t * fps)
            if (resizing[0] || drawnIndex != i || player.currentMediaItemIndex != i ||
                player.playbackState != Player.STATE_READY || !paused.shown(i, slot, stamp, drag = segs[i].src is SegSrc.Media))
                return@check false
            // A late texture from the seek before a timeout must not open the next gate.
            val pts = released.ptsAt(stamp)?.let { clock.timelineUs(it) }
            pts == null || Math.round(pts * fps / 1e6) == slot
        }
        // Layer film receives file PTS relative to this renderer's own start.
        val filmUs: (Long, Double) -> Long? = { id, at ->
            val base = clock.baseUs
            if (base == Long.MIN_VALUE) null else segs.firstOrNull { it.clip?.id == id && previewContains(at, it.start, it.end) }
                ?.sourceAt(at)?.let { Math.round(it * 1e6) - base }
        }
        val surface: (Double) -> ((Long) -> Boolean)? = surface@{ t ->
            val seg = segs.firstOrNull { previewContains(t, it.start, it.end) } ?: return@surface null
            if (seg.alpha(t) <= 0f || seg.src !is SegSrc.Media) return@surface null
            val fps = controller.snapshot.fps
            val slot = Math.round(t * fps)
            return@surface { stamp -> released.ptsAt(stamp)?.let { clock.timelineUs(it) }?.let { Math.round(it * fps / 1e6) } == slot }
        }
        state.dragSurfaces[layer.name] = surface
        state.layerFilmUs[layer.name] = filmUs
        state.dragLayers[layer.name] = atDrag
        state.layerAtTarget[layer.name] = atTarget
        state.layersReady[layer.name] = ready
        // A pre-rolled texture or a cut still waiting for its receipt is drawn transparent.
        val visible = {
            val i = active
            val seg = segs.getOrNull(i)
            seg != null && !preRolling && drawnIndex == i && player.currentMediaItemIndex == i &&
                receipt.fresh(view?.surfaceTexture?.timestamp ?: 0L) &&
                (confirmed == i || Math.round(state.monitorTime() * 1e6) >= (currentCuts?.endFor(seg) ?: 0L))
        }
        playback?.visibleLayers?.set(layer.name, visible)
        onDispose {
            playback?.visibleLayers?.remove(layer.name, visible)
            if (state.dragSurfaces[layer.name] === surface) state.dragSurfaces.remove(layer.name)
            if (state.layerFilmUs[layer.name] === filmUs) state.layerFilmUs.remove(layer.name)
            if (state.dragLayers[layer.name] === atDrag) state.dragLayers.remove(layer.name)
            if (state.layerAtTarget[layer.name] === atTarget) state.layerAtTarget.remove(layer.name)
            if (state.layersReady[layer.name] === ready) state.layersReady.remove(layer.name)
        }
    }
    val seg = segs.getOrNull(active)
    val c = seg?.clip
    // the clip's grade and the timeline look in the layer's player (the active or prepared segment, see cue)
    val gc = segs.getOrNull(cue)?.clip
    // Do not restart the old layer's effects during the grade debounce.
    val grade = gc?.let {
        val live = gradeOf(it.id)
        val planned = playback?.planGrades?.get(it.id)
        if (playback != null && PictureSwitch.routeChanged(planned?.layer, live?.layer)) planned else live
    }
    // the effects are only replaced when the nodes (or the look) change – the values are read live from LiveGrades
    // (as the main player's key: nodes, tracking and stabilization – but not the blend mode, which is drawn below)
    val structure = PictureSwitch.effectStructure(grade)
    // as in the main player: 4K material is brought down to the preview size before the grade and the film (same
    // picture as there; at the original's size the film took several times as long – the edit point layer fell
    // hundreds of milliseconds behind with diffusion and halation on originals)
    // (the source sizes' revision: a size that comes late rebuilds the layer – see SourceSizes)
    val sizesRev = se.gendut.klipp.engine.SourceSizes.revision
    val filmRef = gc?.let { se.gendut.klipp.engine.CompositionBuilder.filmRefOf(controller.uriOf(it.item)) } ?: 0
    val scaleShort = segs.getOrNull(cue)?.let { sg -> controller.uriOf(sg.src.item) }?.let { u ->
        val short = if (se.gendut.klipp.engine.Proxies.videoUri(u) != u) se.gendut.klipp.engine.Proxies.proxyShort(u)
            else se.gendut.klipp.engine.SourceSizes.short(u)
        val pv = se.gendut.klipp.engine.VideoPipeline.previewShort
        if (pv <= 0) null else se.gendut.klipp.engine.CompositionBuilder.previewSize(plan.width, plan.height, pv)
            .let { (pw, ph) -> se.gendut.klipp.engine.CompositionBuilder.previewShortSide(short, pw, ph) }
    }
    // the grid where the layer's frames can fall off it (FrameGrid.onGrid: speed, rate, a start or in point between
    // frames); with effects always (they are drawn anyway). Otherwise the decoder draws straight onto the view, no GL pass
    val projectFps = controller.snapshot.fps
    val offGrid = remember(segs, projectFps, sources) {
        projectFps > 0.0 && segs.any { sg ->
            val m = sg.src as? SegSrc.Media ?: return@any false
            val f = se.gendut.klipp.engine.MediaProbe.frameRate(controller.uriOf(m.item), controller.snapshot.media.firstOrNull { it.id == m.item }?.fps ?: 0.0)
            !se.gendut.klipp.engine.FrameGrid.onGrid(sg.start, m.srcIn, m.speed, f, projectFps)
        }
    }
    val layerName = layer.name
    // segments played from a file stored with headroom (a proxy, see Headroom): the values back – per frame, the player
    // plays all the layer's segments with one effect list
    val headroomSegs = remember(segs, proxyRev, sources) {
        segs.map { sg -> sg.start to se.gendut.klipp.engine.Headroom.isHeadroom(controller.uriOf(sg.src.item)?.let { se.gendut.klipp.engine.Proxies.videoUri(it) }) }
    }
    val headroomRef = remember { java.util.concurrent.atomic.AtomicReference<Pair<List<Pair<Double, Boolean>>, Int>>(emptyList<Pair<Double, Boolean>>() to -1) }
    headroomRef.set(headroomSegs to active)
    val anyHeadroom = headroomSegs.any { it.second }
    LaunchedEffect(gc?.id, structure, look, scaleShort, projectFps, offGrid, anyHeadroom, filmRef, sizesRev) {
        if (gc != null && grade != null) se.gendut.klipp.engine.LiveGrades.publish(mapOf(gc.id to grade))
        // tracked windows: the frame's source time (see LayerClock)
        // always (live): a window tracked afterwards follows along without the effects being rebuilt
        val src: ((Long) -> Double?)? = if (grade != null) { pts -> clock.source(pts) } else null
        // green screen first (the source's colors), the mask last: the layer below shows through (the player's surface is transparent)
        val layer = grade?.layer?.takeIf { it.hasAlpha }
        val keyFx = gc?.let { cl -> layer?.key?.let { se.gendut.klipp.engine.LayerFxEffect(layer, cl.id, se.gendut.klipp.engine.LayerFxEffect.KEY, se.gendut.klipp.engine.LayerFxEffect.STRAIGHT) } }
        val maskFx = gc?.let { cl -> layer?.let { se.gendut.klipp.engine.LayerFxEffect(it, cl.id, se.gendut.klipp.engine.LayerFxEffect.MASK, se.gendut.klipp.engine.LayerFxEffect.PREMULTIPLIED, src) } }
        val headroomFx = if (!anyHeadroom) null else se.gendut.klipp.engine.Headroom.DynamicDecode { _ ->
            val (list, act) = headroomRef.get()
            // the segment the layer's clock is in (a freeze frame has none: the active one)
            val st = clock.seg?.startSec
            (if (st != null) list.minByOrNull { kotlin.math.abs(it.first - st) } else list.getOrNull(act))?.second ?: false
        }
        val fx = listOfNotNull(headroomFx, keyFx) + gc?.let { grade?.effects(it.id, clock = src, filmRef = filmRef) }.orEmpty() + se.gendut.klipp.engine.CompositionBuilder.videoEffects(look) + listOfNotNull(maskFx)
        // (no effects: none – the downscale alone would add a pass the plain picture doesn't need)
        val down = scaleShort?.takeIf { fx.isNotEmpty() }?.let { androidx.media3.effect.Presentation.createForShortSide(it) }
        // on the timeline's frame grid, as the main player and the export (see LayerGridEffect): a slowed 120 fps clip gave
        // 30 frames a second here – off the grid next to the main player's (after a pre-rendered whip the first frame was
        // nearly the file's last one, a visible pause). The choice first (the effects read the frames' own times), the
        // move to the slot last
        val gridFps = projectFps.takeIf { it > 0.0 && (offGrid || fx.isNotEmpty()) }
        val grid = gridFps?.let { f ->
            se.gendut.klipp.engine.LayerGridEffect(f, clock::timelineUs, { clock.seg?.let { Math.round(it.startSec * 1e6) } },
                { clock.seg?.endSec?.takeIf { it < 1e9 }?.let { Math.round(it * 1e6) } ?: Long.MAX_VALUE }, { clock.seg?.speed ?: 1.0 },
                { line: String -> TRACE.log("grid", "layer=$layerName $line") }, { TRACE.on }, { clock.seg?.cut == true }, pick)
        }
        gridOn.set(grid != null)
        faults?.effectsChanged(android.os.SystemClock.uptimeMillis())
        if (player.playerError != null) repick.intValue++
        runCatching { player.setVideoEffects(listOfNotNull(grid?.select, down) + fx + listOfNotNull(grid?.present)) }
        repaintLayer()
    }
    // (and when a LUT's file changes – imported under a name in use: the layer's passes take its values again, and a
    // paused layer is drawn again as the main player's frame is)
    // (not for a blend mode: the layer's own frame is the same, and a seek at every press left it without one)
    val painted = se.gendut.klipp.engine.BlendRoutes.withoutBlend(grade)
    LaunchedEffect(painted, se.gendut.klipp.engine.LutStore.revision) {
        if (gc == null || grade == null) return@LaunchedEffect
        se.gendut.klipp.engine.LiveGrades.publish(mapOf(gc.id to grade))
        repaintLayer()
    }
    val density = LocalDensity.current
    // (held in a wrapper: a value typed RuntimeShader – an Android 13 class – was type-checked even when null, and Android 10
    // looks the class up before the null check: the layer crashed the app as soon as two video tracks overlapped)
    val blurShader = remember { if (android.os.Build.VERSION.SDK_INT >= 33) lazyOf(TransitionBlurApi33()) else null }
    // A SurfaceView and a TextureView can land on different refreshes. At
    // a cut onto an upper layer, draw its empty background in the same UI
    // frame as its texture. A scaled or translucent shot still gets black
    // behind it, and real video underneath remains visible once it starts.
    val backdropUntil = seg?.let { covered?.endFor(it) }
    fun awaitingTexture() = backdropUntil != null && state.playing && confirmed != active &&
        Math.round(state.monitorTime() * 1e6) < backdropUntil
    val background = if (backdropUntil == null) Modifier else Modifier.drawBehind {
        if (state.playing && !awaitingTexture() && drawnIndex == active && !preRolling &&
            Math.round(state.monitorTime() * 1e6) < backdropUntil) {
            drawRect(androidx.compose.ui.graphics.Color.Black)
            // Let the UI submit this frame before allowing synthetic black
            // onto the independent main surface. Never reveal the old V1
            // through a shrinking V2 when the next lower picture starts.
            view?.let { texture ->
                covered?.scheduleBackdrop(backdropUntil)?.let { texture.postOnAnimation(it) }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().then(background)) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        val s = boxW / plan.width
        // the video fitted to the sequence frame (like Presentation in the export)
        val vw = if (videoSize.width > 0) videoSize.width * videoSize.pixelWidthHeightRatio else plan.width.toFloat()
        val vh = if (videoSize.height > 0) videoSize.height.toFloat() else plan.height.toFloat()
        val f = min(boxW / vw, boxH / vh)
        val w = with(density) { (vw * f).toDp() }
        val h = with(density) { (vh * f).toDp() }
        // (a fade's geometry is the sequence frame's, as in the export: the layer is then as large as the frame, so a mirrored
        // picture reaches out over the bars beside a portrait clip – the clip's own place and size are the same either way)
        val framed = !handoff && seg?.fx != null
        Box(
            Modifier.align(Alignment.Center).then(if (framed) Modifier.fillMaxSize() else Modifier.size(w, h))
                .graphicsLayer {
                    // read in the layer's draw phase: follows the keyframes frame by frame without recomposition
                    val frameTime = (state.dragTarget ?: state.monitorTime()).let { t ->
                        if (state.playing) t else lastFrameAt(controller.snapshot)?.let { minOf(t, it) } ?: t
                    }
                    val c = c?.at(frameTime)
                    this.alpha = if (seg == null || awaitingTexture() || drawnIndex != active || preRolling || (handoff && !state.playing && !holding) ||
                        (handoff && se.gendut.klipp.engine.CutTrace.mode == 2)) 0f else seg.alpha(frameTime)
                    // the blend mode (the program image is then drawn in a TextureView, see ProgramSurface): like the compositor's in the export
                    // (read here, in the draw phase: a press on a layer of its own is only a new drawing, see drawnBlend)
                    val bm = seg?.clip?.let { cl ->
                        if (playback == null) gradeOf(cl.id)?.layer?.blend
                        else PictureSwitch.drawnBlend(playback.planGrades[cl.id]?.layer, gradeOf(cl.id)?.layer, cl.id in playback.planApart)
                    }?.let(::composeBlend)
                    blendMode = bm ?: androidx.compose.ui.graphics.BlendMode.SrcOver
                    compositingStrategy = if (bm != null) androidx.compose.ui.graphics.CompositingStrategy.Offscreen else androidx.compose.ui.graphics.CompositingStrategy.Auto
                    if (c != null) {
                        translationX = (((c.x ?: (plan.width / 2.0)) - plan.width / 2.0) * s).toFloat()
                        translationY = (((c.y ?: (plan.height / 2.0)) - plan.height / 2.0) * s).toFloat()
                        val k = (c.scale / 100.0).toFloat()
                        scaleX = k; scaleY = k
                        rotationZ = c.rotation.toFloat()
                    }
                    // a fade's geometry, if any (transitions between two clips come pre-rendered – see RenderCache.playPlan)
                    drawGeom(if (handoff) null else seg?.geomAt(frameTime), blurShader, boxW, boxH)
                }
        ) {
            // a dedicated non-opaque TextureView: without a frame (yet) the layer below shows, never black
            androidx.compose.ui.viewinterop.AndroidView(
                factory = { c -> android.view.TextureView(c).apply { isOpaque = false; player.setVideoTextureView(this); view = this } },
                // (one size however large the monitor is: resized with it, a paused player drew the next frame it held on
                // the texture until its own had been picked again)
                modifier = Modifier.align(Alignment.Center).size(w, h).heldSize(buffer?.let { fittedIn(it, vw, vh) }),
                onRelease = { v -> player.clearVideoTextureView(v) },
            )
            // diagnostics mode 3 (CutTrace): the edit point layer marks itself, so a screen recording shows when it is seen
            if (handoff && se.gendut.klipp.engine.CutTrace.mode == 3) Box(Modifier.align(Alignment.TopStart).size(androidx.compose.ui.unit.Dp(24f)).then(androidx.compose.ui.Modifier.drawBehind { drawRect(androidx.compose.ui.graphics.Color.Red) }))
        }
    }
}

/** The size (whole px) of a [w]×[h] picture fitted inside [frame]. */
internal fun fittedIn(frame: IntSize, w: Float, h: Float): IntSize {
    val f = min(frame.width / w, frame.height / h)
    return IntSize(Math.round(w * f).coerceAtLeast(1), Math.round(h * f).coerceAtLeast(1))
}

/**
 * The layer players' renderers: frames handed out at most [LAYER_EARLY_US] early (see the player), and a video chain
 * whose output is always SDR – HDR tone mapped with OpenGL, as the export does. Media3 otherwise takes the output's
 * colors from the first file: a layer that began with an HDR original could then not take an SDR file (its proxy, or an
 * SDR clip after it) – "SDR to HDR" isn't a conversion it has, the player failed and the layer stayed empty.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class LayerRenderersFactory(context: android.content.Context, private val ramp: EarlyRamp) : androidx.media3.exoplayer.DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: android.content.Context, extensionRendererMode: Int, mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
        enableDecoderFallback: Boolean, eventHandler: android.os.Handler, eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long, out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
    ) {
        out.add(LayerVideoRenderer(
            androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(codecAdapterFactory)
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
                .setEarlySchedulingThresholdUs(ramp.maxUs),
            ramp,
        ))
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class LayerVideoRenderer(b: androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder, private val ramp: EarlyRamp) : androidx.media3.exoplayer.video.MediaCodecVideoRenderer(b) {
    override fun createPlaybackVideoGraphWrapper(
        context: android.content.Context, videoFrameReleaseControl: androidx.media3.exoplayer.video.VideoFrameReleaseControl,
    ): androidx.media3.exoplayer.video.PlaybackVideoGraphWrapper {
        ramp.control = videoFrameReleaseControl
        if (ramp.maxUs == LAYER_EARLY_US) videoFrameReleaseControl.useTextureClock()
        return super.createPlaybackVideoGraphWrapper(context, videoFrameReleaseControl).also { it.setRequestOpenGlToneMapping(true) }
    }

    // two effect changes in a row on a paused layer: the second waited for ever for the first, on the thread whose seek
    // would have let it through, and the layer was gone (see third_party/media3-effect/KLIPP.md)
    override fun klippVideoGraphFactory(): androidx.media3.common.VideoGraph.Factory =
        androidx.media3.effect.SingleInputVideoGraph.Factory(
            androidx.media3.effect.DefaultVideoFrameProcessor.Factory.Builder().setKlippReplaceWaitingStream(true).build())

    override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long, registered: Boolean): Long {
        val delay = super.getDurationToProgressUs(positionUs, elapsedRealtimeUs, registered)
        return if (ramp.highRate && state == androidx.media3.exoplayer.Renderer.STATE_STARTED) minOf(delay, 3000L) else delay
    }

    override fun onStarted() { ramp.start(); super.onStarted() }
}

/**
 * How early a layer player hands out each frame. A TextureView shows a frame the moment it arrives, so two frames handed
 * out together show only the second: at a start the player holds its frames until its position moves, and then every
 * frame inside the threshold (up to [maxUs], longer than a frame at 25 or 30 fps) went out at once – V2 skipped its
 * first frame after the paused one in 4 of 6 starts (101 and 102 released 2–3 ms apart; measured with frame-coded
 * clips). Each frame may now go out at most [slackUs] earlier, against its own time, than the frame before it did: the
 * frames after a start come one frame time apart, and within a few frames the threshold is back at [maxUs] (unchanged
 * in steady playback).
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class EarlyRamp(val maxUs: Long) {
    @Volatile var highRate = false
    @Volatile var control: androidx.media3.exoplayer.video.VideoFrameReleaseControl? = null
    private var lastReleaseNs = 0L

    /** The player starts: the first frame may go out as early as ever. Playback thread. */
    fun start() { lastReleaseNs = 0L; control?.setEarlySchedulingThresholdUs(maxUs) }

    /** A frame goes out now ([nowNs]) to be shown at [releaseNs]: the threshold for the next one. Playback thread. */
    fun released(releaseNs: Long, nowNs: Long) {
        val c = control ?: return
        val gapUs = if (lastReleaseNs > 0) (releaseNs - lastReleaseNs) / 1000 else 0L
        lastReleaseNs = releaseNs
        c.setEarlySchedulingThresholdUs(next((releaseNs - nowNs) / 1000, gapUs, maxUs))
    }

    companion object {
        /** Without a known frame time (the first frame): this much (µs). */
        const val SLACK_US = 8_000L

        /** The slack: 40 % of the frame time (a frame stays on screen at least 60 % of it). */
        fun slackUs(gapUs: Long): Long = if (gapUs in 1..100_000) gapUs * 2 / 5 else SLACK_US

        /** The next frame's threshold: this frame's earliness plus the slack, at most [maxUs]. */
        fun next(earlyUs: Long, gapUs: Long, maxUs: Long): Long = minOf(maxUs, maxOf(0L, earlyUs) + slackUs(gapUs))
    }
}

/**
 * How early (µs) a layer player hands a frame to its TextureView at most (Media3's default: 50 000). The edit point layer
 * starts from its own frame at the cut: 35 ms put it within 2 ms of the main player (measured against the frame line).
 * An upper layer follows the main player's reported position: it was 0–2 frames behind the main picture (V1 against V2
 * read from the same screen frames) – it hands its frames out earlier.
 */
private const val HANDOFF_EARLY_US = 35_000L
/** A position changes synchronously on seek. Its picture can be several display ticks behind. */
internal class LayerLanding {
    companion object { const val TOLERANCE_MS = 15L }
    private var item = -1
    private var slot = Long.MIN_VALUE
    private var before = 0L
    private var firstItem = -1
    private var pending = false
    private var moving = false

    fun clear() { item = -1; pending = false }
    fun seek(stamp: Long) {
        item = -1
        before = stamp
        firstItem = -1
        pending = true
    }
    fun first(index: Int) { firstItem = index }
    fun picked(index: Int, k: Long) {
        pending = false
        plain(index, k)
    }
    // A neighbouring slot within the seek tolerance needs no new frame, but cannot
    // discharge a seek still in flight. A repeated source frame can keep its timestamp.
    fun plain(index: Int, k: Long, repeated: Boolean = false, drag: Boolean = false) {
        moving = drag
        item = index
        slot = k
        if (repeated) pending = false
    }
    fun repeats(index: Int, stamp: Long, currentMs: Long, targetMs: Long, displayedUs: Long): Boolean =
        shown(index, slot, stamp) && currentMs <= targetMs && targetMs * 1000 <= displayedUs
    fun shown(index: Int, k: Long, stamp: Long, drag: Boolean = false): Boolean =
        moving == drag && item == index && slot == k && stamp != 0L && (!pending || firstItem == index || stamp != before)
}

/** When a paused layer's pick counts as shown (see EditorState.layersPicking). */
internal object PickShown {
    fun baseline(stamp: Long, foundNs: Long, knownRelease: Boolean) =
        if (knownRelease && stamp >= foundNs) 0L else stamp

    /** A pick's frame found: at most this long to reach the surface (a slot repeating its picture keeps its stamp). */
    const val FOUND_MS = 400L
    /** After a pick gave up and sought plainly: this long for that seek's frame. */
    const val FALLBACK_MS = 1500L
    /** [stamp]: the surface's frame now, [stampAtStart] when the pick was seen done; [found]: it found the slot's frame. */
    fun done(stamp: Long, stampAtStart: Long, found: Boolean, msSinceDone: Long): Boolean =
        (stamp != 0L && stamp != stampAtStart) || msSinceDone >= (if (found) FOUND_MS else FALLBACK_MS)
}
private const val LAYER_EARLY_US = 65_000L
/** A layer player waiting for its next segment stands at most this far (ms) into it. */
private const val PREPARED_MS = 20L
/** A layer whose segment began less than this long ago (s) is still getting going. */
private const val HANDOFF_STARTING_S = 0.3
/**
 * The edit point layer starts playing this long (s) before the edit point, unseen, from the material before the new
 * clip's start – a player started from paused on the frame itself showed its next frames one or two late. Only where
 * no other layer plays then (a dissolve already has two pictures going at that point) and where the file has material.
 */
private const val HANDOFF_PREROLL_S = 0.25
/**
 * The edit point layer's items run this much (s) past their segment: a player that reached an item's end went on to the
 * next one while the layer still showed, and one frame of the next edit point's clip flashed.
 */
private const val HANDOFF_ITEM_TAIL_S = 0.5

private val TRACE = se.gendut.klipp.engine.CutTrace

/**
 * An upper layer's items run this much (s) past their segment, hidden (the layer isn't shown after the segment's end),
 * as the export's upper layers do (UPPER_TAIL): an item ending exactly at the segment's end lost its last frame – paused
 * there, the layer showed the frame before (measured on the vivo with frame-coded clips).
 */
private const val UPPER_ITEM_TAIL_S = 0.2

/** What a layer's sync loop reads from one plan. */
private class SyncPlan(val plan: LayerPlan, planName: String, handoff: Boolean) {
    /** The main player's layer (the one the edit point layer covers). */
    val mainLayer = plan.layers.lastOrNull()
    /** The layers above it (the edit point layer waits while one of them is just starting). */
    val uppers = if (handoff) plan.layers.dropLast(1) else emptyList()
    val canvas = se.gendut.klipp.engine.Occlusion.Box(0.0, 0.0, plan.width.toDouble(), plan.height.toDouble())
    /** The layers below this one (their clips are hidden while this one covers the frame, see Occlusion). */
    val below = plan.layers.indexOfFirst { it.name == planName }.let { k -> if (k < 0 || handoff) emptyList() else plan.layers.drop(k + 1) }
}

/** Turned off for the session when the main player was late during a pre-roll (see HANDOFF_PREROLL_S). */
internal object Preroll { @Volatile var off = false }
/** Playback has run this long (ms) before late frames during a pre-roll count against it. */
private const val PREROLL_ARMED_MS = 1000L

/** Source milliseconds of pre-roll for the edit point layer's segment [k] (see [HANDOFF_PREROLL_S]). */
/** The millisecond an upper layer's item begins before its in point (none at the file's very start, nor for a still). */
internal fun layerLeadMs(s: Seg): Long {
    val m = s.src as? SegSrc.Media ?: return 0L
    return if (m.speed > 0.0 && (m.srcIn * 1000).roundToLong() >= 1L) 1L else 0L
}

private fun handoffPreroll(segs: List<Seg>, k: Int, plan: LayerPlan): Long {
    val sg = segs[k]
    val m = sg.src as? SegSrc.Media ?: return 0L
    if (m.speed <= 0.0) return 0L
    val busy = plan.layers.dropLast(1).any { l -> l.segs.any { it.end > sg.start - HANDOFF_PREROLL_S && it.start < sg.start + 0.05 } }
    if (busy) return 0L
    // not into the previous segment of this player (it has to stop and seek between them), not before the timeline's start
    val prevGap = segs.getOrNull(k - 1)?.let { sg.start - it.end - 0.05 } ?: Double.MAX_VALUE
    val sec = minOf(HANDOFF_PREROLL_S, prevGap, sg.start).coerceAtLeast(0.0)
    return minOf((sec * m.speed * 1000).toLong(), (m.srcIn * 1000).toLong()).coerceAtLeast(0L)
}

/** No late frame in the video chain for this long (ms) before the edit point layer stands down. */
private const val HANDOFF_CALM_MS = 250L

/** Segment [sg]'s box at [t] if it is an opaque rectangle there (see Occlusion.opaque); null otherwise. */
private fun coverBox(sg: Seg, t: Double, plan: LayerPlan, video: VideoSize, gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?): se.gendut.klipp.engine.Occlusion.Box? {
    // a size not known (yet): nothing is covered – taken as the whole frame, a picture or a clip that left the clip
    // below partly in view had that clip's film skipped, and it was seen without it
    if (video.width <= 0 || video.height <= 0) return null
    val vw = video.width * video.pixelWidthHeightRatio.toDouble()
    val vh = video.height.toDouble()
    val c = sg.clip?.at(t)
    val lfx = sg.clip?.let { gradeOf(it.id)?.layer }
    if (!se.gendut.klipp.engine.Occlusion.opaque(c?.rotation ?: 0.0, sg.alpha(t),
            plainBlend = lfx == null || lfx.blend == se.gendut.klipp.engine.BlendMode.NORMAL, noAlphaFx = lfx?.hasAlpha != true,
            geomIdentity = sg.geomAt(t)?.identity ?: true)) return null
    return se.gendut.klipp.engine.Occlusion.box(plan.width.toDouble(), plan.height.toDouble(), vw, vh,
        (c?.scale ?: 100.0) / 100.0, (c?.x ?: plan.width / 2.0) - plan.width / 2.0, (c?.y ?: plan.height / 2.0) - plan.height / 2.0, 0.0)
}

/** Where segment [bs] (a video of display [size]) is drawn at [t] – its bounding box; null during a transition's geometry. */
private fun clipBox(bs: Seg, t: Double, plan: LayerPlan, size: Pair<Int, Int>): se.gendut.klipp.engine.Occlusion.Box? {
    if (bs.geomAt(t)?.identity == false) return null
    val c = bs.clip?.at(t)
    return se.gendut.klipp.engine.Occlusion.box(plan.width.toDouble(), plan.height.toDouble(), size.first.toDouble(), size.second.toDouble(),
        (c?.scale ?: 100.0) / 100.0, (c?.x ?: plan.width / 2.0) - plan.width / 2.0, (c?.y ?: plan.height / 2.0) - plan.height / 2.0, c?.rotation ?: 0.0)
}

/** A clip's blend mode as Compose's (null = normal). */
internal fun composeBlend(b: se.gendut.klipp.engine.BlendMode): androidx.compose.ui.graphics.BlendMode? = when (b) {
    se.gendut.klipp.engine.BlendMode.NORMAL -> null
    se.gendut.klipp.engine.BlendMode.MULTIPLY -> androidx.compose.ui.graphics.BlendMode.Multiply
    se.gendut.klipp.engine.BlendMode.SCREEN -> androidx.compose.ui.graphics.BlendMode.Screen
    se.gendut.klipp.engine.BlendMode.OVERLAY -> androidx.compose.ui.graphics.BlendMode.Overlay
    se.gendut.klipp.engine.BlendMode.SOFT_LIGHT -> androidx.compose.ui.graphics.BlendMode.Softlight
    se.gendut.klipp.engine.BlendMode.ADD -> androidx.compose.ui.graphics.BlendMode.Plus
    se.gendut.klipp.engine.BlendMode.DARKEN -> androidx.compose.ui.graphics.BlendMode.Darken
    se.gendut.klipp.engine.BlendMode.LIGHTEN -> androidx.compose.ui.graphics.BlendMode.Lighten
    se.gendut.klipp.engine.BlendMode.DIFFERENCE -> androidx.compose.ui.graphics.BlendMode.Difference
}

/** The pictures with transparency of [layers] (the lowest first), in step with the playhead (see [PictureOverlays]). */
@Composable
private fun PictureLayers(layers: List<Layer>, plan: LayerPlan, state: EditorState, controller: ProjectController, planned: Map<Long, se.gendut.klipp.engine.ClipGrade>?,
                          apart: Set<Long>, gradeOf: (Long) -> se.gendut.klipp.engine.ClipGrade?) {
    val hw = plan.width / 2
    val hh = plan.height / 2
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // a picture's blend mode, as the export's compositor (the program image is then in a TextureView: usesBlendModes)
    val grades = planned ?: LocalGradeState.current?.grades
    Canvas(Modifier.fillMaxSize()) {
        // (the time as [OverlayText] reads it, in the draw phase)
        val t = state.overlayTime().let { p -> lastFrameAt(controller.snapshot)?.let { minOf(p, it) } ?: p }
        // pictures with transparency in the tracks above the storyline (a logo), the lowest first: fitted in the frame,
        // then the clip's motion and opacity – a layer's player shows video, without transparency (the export
        // composes them itself, as it does the titles)
        PictureOverlays.revision
        for (l in layers) for (sg in l.segs) {
            if (sg.fx != null || !previewContains(t, sg.start, sg.end)) continue // (a fade with a geometry: see FadingPicture)
            val f = PictureOverlays.fileOf(controller, sg) ?: continue
            val img = PictureOverlays.get(ctx, f, hw, hh) ?: continue
            val c = sg.clip?.at(t)
            val mx = if (c?.x != null) (c.x / plan.width * 2 - 1).toFloat() else 0f
            val my = if (c?.y != null) (1 - c.y / plan.height * 2).toFloat() else 0f
            val k = ((c?.scale ?: 100.0) / 100.0).toFloat()
            val bm = sg.clip?.let { cl -> PictureSwitch.drawnBlend(grades?.get(cl.id)?.layer, gradeOf(cl.id)?.layer, cl.id in apart) }
                ?.let(::composeBlend) ?: androidx.compose.ui.graphics.BlendMode.SrcOver
            drawPlaced(img, se.gendut.klipp.engine.Placement(0f, 0f, mx, my, k, -(c?.rotation ?: 0.0).toFloat(), sg.alpha(t)), hw, hh, bm)
        }
    }
    // (segments of one layer never overlap: drawn after the others they still have their place in the stack)
    for (l in layers) for (sg in l.segs) if (sg.fx != null) key(sg.clip?.id, sg.start) {
        FadingPicture(sg, plan, state, controller) {
            sg.clip?.let { cl -> PictureSwitch.drawnBlend(grades?.get(cl.id)?.layer, gradeOf(cl.id)?.layer, cl.id in apart) }?.let(::composeBlend)
        }
    }
}

/** A picture with transparency during a fade in or out that moves or tints it ([Seg.fx]) – drawn as a layer's video is. */
@Composable
private fun FadingPicture(sg: Seg, plan: LayerPlan, state: EditorState, controller: ProjectController, blendOf: () -> androidx.compose.ui.graphics.BlendMode?) {
    val ctx = LocalContext.current
    val file = PictureOverlays.fileOf(controller, sg) ?: return
    // Still images may have hundreds of edges. Only allocate a shader when this edge is shown.
    val shader = remember { if (android.os.Build.VERSION.SDK_INT >= 33) lazy(LazyThreadSafetyMode.NONE) { TransitionBlurApi33() } else null }
    fun time() = state.overlayTime().let { p -> lastFrameAt(controller.snapshot)?.let { minOf(p, it) } ?: p }
    Canvas(
        Modifier.fillMaxSize().graphicsLayer {
            val t = time()
            val shown = previewContains(t, sg.start, sg.end)
            alpha = if (shown) sg.alpha(t) else 0f
            if (!shown) return@graphicsLayer
            val bm = blendOf()
            blendMode = bm ?: androidx.compose.ui.graphics.BlendMode.SrcOver
            compositingStrategy = if (bm != null) androidx.compose.ui.graphics.CompositingStrategy.Offscreen else androidx.compose.ui.graphics.CompositingStrategy.Auto
            sg.clip?.at(t)?.let { c ->
                translationX = (((c.x ?: (plan.width / 2.0)) / plan.width - 0.5) * size.width).toFloat()
                translationY = (((c.y ?: (plan.height / 2.0)) / plan.height - 0.5) * size.height).toFloat()
                scaleX = (c.scale / 100.0).toFloat(); scaleY = scaleX
                rotationZ = c.rotation.toFloat()
            }
            drawGeom(sg.geomAt(t), shader, size.width, size.height)
        }
    ) {
        PictureOverlays.revision
        if (!previewContains(time(), sg.start, sg.end)) return@Canvas
        val img = PictureOverlays.get(ctx, file, plan.width / 2, plan.height / 2) ?: return@Canvas
        drawImage(img, dstSize = IntSize(Math.round(size.width), Math.round(size.height)))
    }
}

/** Titles and captions drawn by the app, in step with the playhead. */
@Composable
private fun OverlayText(plan: LayerPlan, state: EditorState, controller: ProjectController) {
    val hw = plan.width / 2
    val hh = plan.height / 2
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Canvas(Modifier.fillMaxSize()) {
        // read in the draw phase: during playback only the drawing is redone, nothing is recomposed every frame
        // (at – or past – the timeline's very end: its last frame's titles and captions, as the picture under them – lastFrameAt)
        // (while scrubbing with the picture behind: the picture's time – a title never over another clip's picture)
        val t = state.overlayTime().let { p -> lastFrameAt(controller.snapshot)?.let { minOf(p, it) } ?: p }
        // titles that follow a tracked object are redrawn when the tracking or the link changes
        se.gendut.klipp.engine.TitleFollow.revision
        for (captions in OVERLAY_KINDS) {
            // the playhead is a Float: a frame's time can come out a hair before the title's start – the same margin as the clips.
            // Titles: every one that shows (two during a dissolve), in start order. Captions: one per lane – a caption's
            // word steps follow on each other (the latest), captions of several tracks at the same time each show
            val shown = plan.overlays.filter { (it.overlay is Overlay.Caption) == captions && it.shows(t, OverlayItem.MARGIN) }
            for (item in if (captions) se.gendut.klipp.engine.overlayLanes(shown).mapNotNull { it.lastOrNull() } else shown) {
                val half = when (val o = item.overlay) {
                    is Overlay.Title -> Overlay.Title(o.t.copy(size = o.t.size / 2, x = o.t.x?.div(2), y = o.t.y?.div(2)))
                    is Overlay.Caption -> o
                }
                val img = OverlayBitmaps.get(half, hw, hh)
                // pinned: drawn at the preview's half size, as the other titles (the export draws at full size)
                val pin = se.gendut.klipp.engine.pinArtOf(item.copy(overlay = half), t, hw, hh)
                if (pin != null) drawPinned(pin.first, pin.second, hw, placementOf(item, t, plan.width, plan.height).alpha)
                else drawPlaced(img, placementOf(item, t, plan.width, plan.height), hw, hh)
            }
        }
    }
}

private val OVERLAY_KINDS = listOf(false, true)

/**
 * Titles and captions at half resolution, per content and size – kept between edits (previously all were
 * redrawn after every change in the timeline, even when the title wasn't touched).
 */
private object OverlayBitmaps {
    private val cache = object : LinkedHashMap<Triple<Overlay, Int, Int>, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<Overlay, Int, Int>, ImageBitmap>?) = size > 12
    }
    fun get(o: Overlay, w: Int, h: Int): ImageBitmap {
        val k = Triple(o, w, h)
        return cache[k] ?: OverlayRenderer.draw(o, w, h).asImageBitmap().also { cache[k] = it }
    }
}

/**
 * Hiccup-free edit points: Media3's CompositionPlayer can't pre-warm the next clip's decoder (ExoPlayer can,
 * but not the composition player), so at an edit point a new decoder starts while the image freezes or goes
 * black for a moment – worst the first time and with heavy originals. As in other editors (A/B roll, a pre-warmed
 * second decoder), the start of the next clip is therefore already decoded and paused on its first frame in a
 * separate player, which takes over the image for the first [SEC] seconds after the switch while the main player
 * gets going underneath. Preview only – export is not affected. Since the main player keeps one video renderer across
 * the items (LiveCuts) a cut from clip to clip is on time there: the layer is left for a clip after an empty stretch or a
 * freeze frame (see [Handoff.layer]).
 */
/** Whether the edit point layer's frame covers the edit point (pure logic, testable). */
internal object EditPointFrame {
    /**
     * A frame beginning at [shownUs] (item time) and lasting [stepUs] is on screen at the edit point [cutUs] once it begins
     * at it or ends after it (half a millisecond of rounding either way). Without a known step: from the cut on.
     */
    fun covers(shownUs: Long, stepUs: Long?, cutUs: Long): Boolean =
        shownUs >= cutUs - 1000 || (stepUs != null && shownUs + stepUs > cutUs + 500)
}

internal object Handoff {
    const val SEC = 1.0

    /**
     * The layer with segments [edit, edit + SEC] from the main layer [base]; null if there are no edit points. With
     * [oneRenderer] (the main player's one video renderer across the items, see LiveCuts) a cut straight from a clip or a
     * pre-rendered piece is on time in the main player – the layer, a second 4K decoder and grade, only cost the vivo
     * frames there (82–166 ms holds); it covers only a clip after a freeze frame or an empty stretch that the image renderer
     * plays (the video renderer starts again after them) – not one played as video ([gapPlayed]).
     */
    fun layer(
        base: Layer, oneRenderer: Boolean = false,
        /** With [oneRenderer]: whether the empty stretch between [prev] (null: the timeline's start) and [next] is played as video (LiveCuts.gapAsVideo) – then the cut after it is on time too. */
        gapPlayed: (prev: Seg?, next: Seg) -> Boolean = { _, _ -> false },
        /** With [oneRenderer]: whether a freeze frame is played as video (HoldVideos) – then the cut after it is on time too. */
        stillPlayed: (Seg) -> Boolean = { false },
        usable: (Seg) -> Boolean,
    ): Layer? {
        val out = ArrayList<Seg>()
        for ((i, s) in base.segs.withIndex()) {
            val prev = base.segs.getOrNull(i - 1)
            if (oneRenderer && prev != null && (prev.src is SegSrc.Media || (prev.src is SegSrc.Still && stillPlayed(prev))) &&
                kotlin.math.abs(prev.end - s.start) < 1e-3) continue
            if (oneRenderer && s.start > (prev?.end ?: 0.0) + 1e-3 && gapPlayed(prev, s)) continue
            // the start of the timeline (no edit point), fades (the opacity or tint follows the fade in the main player) and
            // transparent clips (would be doubled on top of the main player's image) are skipped. Transitions between two
            // clips never reach here: playback shows them pre-rendered, as a file of their own (see RenderCache.playPlan)
            if (s.start <= 1e-6 || s.ramp != null || s.hasFx || s.src !is SegSrc.Media || s.dur <= 1e-6) continue
            // a pre-rendered piece: the layer's hand-back waits on the main player's frames of a clip, so it covered the
            // whole piece and the main picture showed through stale when it ended (a whip at 25 %: the frame before the
            // whip for 150 ms after it)
            if (se.gendut.klipp.engine.RenderCache.isChunk(s.src.item)) continue
            val c = s.clip
            if (c != null && ((c.at(s.start).opacity) < 99.95 || (c.at(minOf(s.end, s.start + SEC)).opacity) < 99.95)) continue
            if (!usable(s)) continue
            // (a clip taken up mid-way keeps that: its first frame isn't pinned to the cut, see Seg.cut)
            out += Seg(s.start, minOf(SEC, s.dur), s.src, s.clip, null, cut = s.cut)
        }
        return if (out.isEmpty()) null else Layer("klippbyten", out)
    }
}

/**
 * A layer whose segments follow each other closely is played by two players taking turns (every other segment): the
 * idle one waits paused on its next segment's first frame. With one player the switch happened while playing – the
 * player was still in the previous segment when the timeline reached the next, so it sought there and decoded from
 * the nearest keyframe; a dissolve lost about half its frames at the edit point. Preview only.
 */
internal object Alternate {
    /** Segments closer than this (s) get the other player. */
    const val GAP = 1.0

    fun split(layer: Layer): List<Layer> {
        val s = layer.segs
        if ((1 until s.size).none { s[it].start - s[it - 1].end < GAP }) return listOf(layer)
        return listOf(layer.copy(segs = s.filterIndexed { i, _ -> i % 2 == 0 }), Layer(layer.name + " B", s.filterIndexed { i, _ -> i % 2 == 1 }))
    }
}

/**
 * A layer's player waits ready on its next segment however far off it is, and after its last one it stays as it stopped –
 * with its decoder. While the preview is short of codecs (BackgroundWork.previewFirst) one with nothing near lets go of it.
 */
internal object LayerRest {
    /** Time enough (s) to open a heavy file and start its decoder. */
    const val NEAR_S = 5.0
    /** [untilNext]: how far off the next segment begins (s), null: there is none. */
    fun rests(short: Boolean, untilNext: Double?): Boolean = short && (untilNext == null || untilNext > NEAR_S)
}

/** A layer's list of segments set anew: whether the picture on its surface is still the right one. */
internal object LayerKeep {
    /**
     * Where the segment on the surface – number [at] of [old] – is in [new]: the same clip and file from the same place in
     * both the timeline and the source (it may end elsewhere), or null.
     */
    fun index(old: List<Seg>, oldPre: List<Long>, at: Int, new: List<Seg>, newPre: List<Long>): Int? {
        val a = old.getOrNull(at) ?: return null
        val k = new.indexOfFirst { it.clip != null && it.clip?.id == a.clip?.id && it.start == a.start && it.src.item == a.src.item }
        if (k < 0 || newPre.getOrNull(k) != oldPre.getOrNull(at)) return null
        val b = new[k]
        return k.takeIf { a.clip == b.clip && a.sourceAt(a.start) == b.sourceAt(b.start) }
    }
}

private class LayerItems(
    val segs: List<Seg>, val preMs: List<Long>, val files: List<android.net.Uri>, val project: String, val epoch: Long,
)

/** The files a layer's player is given: all of its segments' or none (an item without an address crashes Media3). */
internal object LayerFiles {
    /**
     * Each segment's address in [segs]' order, or null while one is missing or the segments' [project] isn't the [open]
     * one: item ids start at 1 in every project, so the next project's file would answer for the old segment.
     */
    fun of(segs: List<Seg>, project: String, open: String, uriOf: (Long) -> android.net.Uri?): List<android.net.Uri>? {
        if (project != open) return null
        return segs.map { uriOf(it.src.item) ?: return null }
    }
}

/** Failed players cannot be restarted by adjusting drift. Limit attempts per
 * item, including while paused. A first frame alone cannot rearm a rapid loop. */
internal class LayerFault {
    enum class Action { WAIT, RETRY, STOP }
    private val attempted = HashSet<Int>()
    private val recovered = HashMap<Int, Long>()
    private var settleUntil = 0L
    /** The tries an item has had after the phone took its codec, and until when the next one waits. */
    private val losses = HashMap<Int, se.gendut.klipp.engine.CodecLoss.Retry>()
    private var codecAt = 0L
    fun reset() { attempted.clear(); recovered.clear(); settleUntil = 0L; losses.clear(); codecAt = 0L }
    /** The codec was taken from [item]: not the file's fault – new tries of its own, a moment later, then as any failure. */
    fun codecLost(item: Int, now: Long) {
        val wait = losses.getOrPut(item) { se.gendut.klipp.engine.CodecLoss.Retry() }.next() ?: return
        attempted.remove(item)
        recovered.remove(item)
        codecAt = now + wait
    }
    fun awaitsCodec(now: Long) = now < codecAt
    private var playing = false
    fun playing(on: Boolean) {
        if (on && !playing) reset()
        playing = on
    }
    fun effectsChanged(now: Long) { settleUntil = now + 400L }
    fun settling(now: Long) = now < settleUntil
    fun rendered(item: Int, now: Long) { if (item in attempted && item !in recovered) recovered[item] = now }
    fun poll(item: Int, visible: Boolean, now: Long): Action {
        val first = recovered[item]
        if (attempted.add(item) || first != null && now - first >= 2000L) {
            recovered.remove(item)
            return Action.RETRY
        }
        return if (visible) Action.STOP else Action.WAIT
    }
}

/** Missing texture at a cut where the upper layer is the only picture. */
internal class LayerRecovery {
    enum class Action { WAIT, RETRY, STOP }
    private var since: Long? = null
    private var retried = false
    fun reset() { since = null; retried = false }
    fun poll(now: Long, missing: Boolean, failed: Boolean): Action {
        if (!missing) since = null
        if (!failed) {
            if (!missing) return Action.WAIT
            val start = since ?: now.also { since = it }
            if (now - start < 1500L) return Action.WAIT
        }
        since = null
        if (retried) return Action.STOP
        retried = true
        return Action.RETRY
    }
}

/** Evidence for the first visible texture after a layer seek or item swap. */
internal class LayerPicture {
    private var oldStamp = 0L
    private var firstItem = -1
    fun reset(stamp: Long) { oldStamp = stamp; firstItem = -1 }
    fun first(index: Int) { firstItem = index }
    fun fresh(stamp: Long) = stamp > 0L && stamp != oldStamp

    fun inRange(itemUs: Long, stepUs: Long?, preMs: Long, targetMs: Long): Boolean =
        EditPointFrame.covers(itemUs, stepUs, preMs * 1000) &&
            itemUs <= targetMs * 1000 + maxOf(50_000L, stepUs ?: 0L)

    // Some devices do not expose the metadata release time as a texture
    // timestamp. Require a rendered-first-frame callback there as well.
    fun matches(index: Int, stamp: Long, inItem: Boolean, mapped: Boolean): Boolean =
        fresh(stamp) && (if (mapped) inItem else firstItem == index)
}

/**
 * Only synthetic base gaps beginning at a direct cut to an upper video.
 * Keep the original plan intact (the base can resume under that same clip).
 * Times are absolute timeline microseconds, as in MainFrames. Never extend
 * the backdrop across the start of another lower picture.
 */
internal class CoveredCuts(plan: LayerPlan, video: (Long) -> Boolean = { true }) {
    private val ends = HashMap<Seg, Long>()
    private val ranges: LongArray
    val empty get() = ranges.isEmpty()

    init {
        val points = ArrayList<Long>()
        val base = plan.layers.lastOrNull()?.segs.orEmpty()
        val upper = plan.layers.dropLast(1).asReversed()
        if (upper.isNotEmpty()) for ((index, outgoing) in base.withIndex()) {
            val at = outgoing.end
            var end = base.getOrNull(index + 1)?.start ?: plan.total
            if (end - at <= se.gendut.klipp.engine.LiveCuts.VIDEO_GAP_EPSILON_S) continue
            for (layer in upper) {
                val incoming = layer.at(at)
                if (incoming == null) {
                    val next = layer.segs.binarySearchBy(at) { it.start }
                    if (next < 0) layer.segs.getOrNull(-next - 1)?.let { end = minOf(end, it.start) }
                    continue
                }
                if (incoming.src is SegSrc.Media && Math.round(incoming.start * 1e6) == Math.round(at * 1e6)
                    && video(incoming.src.item)) {
                    val a = Math.round(at * 1e6)
                    val b = Math.round(minOf(incoming.end, end) * 1e6)
                    if (b > a) {
                        ends[incoming] = b
                        points.add(a)
                        points.add(b)
                    }
                }
                break
            }
        }
        ranges = points.toLongArray()
    }

    fun endFor(segment: Seg): Long? = ends[segment]
    // One callback per cut. A loop or seek invalidates pending callbacks.
    // Only the submitted end is read on the monitor's GL thread.
    private var generation = 0L
    private var scheduled = Long.MIN_VALUE
    @Volatile private var submitted = Long.MIN_VALUE

    fun resetBackdrop() {
        generation++
        scheduled = Long.MIN_VALUE
        submitted = Long.MIN_VALUE
    }

    fun scheduleBackdrop(end: Long): Runnable? {
        if (scheduled == end) return null
        scheduled = end
        val run = generation
        return Runnable { if (run == generation && scheduled == end) submitted = end }
    }

    private fun gapEnd(timeUs: Long): Long {
        val index = ranges.binarySearch(timeUs)
        val next = if (index >= 0) index + 1 else -index - 1
        return if (next % 2 == 1) ranges[next] else Long.MIN_VALUE
    }

    fun contains(timeUs: Long): Boolean = gapEnd(timeUs) != Long.MIN_VALUE

    fun shouldHold(timeUs: Long): Boolean {
        val end = gapEnd(timeUs)
        return end != Long.MIN_VALUE && submitted != end
    }
}

/** How a layer's player is kept in step with the timeline (pure logic, testable). No time stretch. */
object LayerSync {
    // The player reports whole milliseconds. Recover a project frame only when
    // it maps back to that exact tick, including the stationary tick at Play.
    // Otherwise a start at 181/30 reads as 6.033, hiding the paused V2 frame.
    internal fun timelineSec(ms: Long, fps: Double): Double {
        val seconds = ms / 1000.0
        val frame = Math.round(seconds * fps) / fps
        return if (Math.round(frame * 1000) == ms) frame else seconds
    }

    internal enum class Prepare { READY, SEEK, FLUSH }

    internal fun prepare(held: Boolean, current: Int, position: Long, next: Int, target: Long): Prepare = when {
        next < 0 -> Prepare.READY
        current != next -> Prepare.SEEK
        held && position == target -> Prepare.FLUSH
        held || abs(position - target) > PREPARED_MS -> Prepare.SEEK
        else -> Prepare.READY
    }

    data class Decision(val seekMs: Long?)

    /**
     * Where in the layer's item (ms) timeline time [t] is, for segment [seg] whose item begins [preMs] before it (the
     * pre-roll): also before the segment's start (then less than [preMs]). Inside the segment it equals
     * (Seg.sourceAt(t) − srcIn) · 1000 + preMs.
     */
    fun targetMs(t: Double, seg: Seg, preMs: Long): Long {
        val m = seg.src as? SegSrc.Media ?: return 0L
        return ((t - seg.start) * m.speed * 1000).roundToLong() + preMs
    }

    /**
     * [targetMs] for a paused layer: rounded down. A paused seek shows the first frame at or after the position (Media3),
     * and the slot's own frame may lie a fraction of a millisecond before the rounded slot time – a 30 fps clip on a 30
     * fps timeline at slot 269 (8.9667 s, its frame at 2966.67 ms in the item): sought to 2967 the layer showed the next
     * frame (3.0 s) beside the main player's right one (test 589, OnePlus, frame-coded clips). Down to the millisecond
     * it shows the slot's frame (the one before lies a whole frame earlier).
     */
    fun pausedMs(t: Double, seg: Seg, preMs: Long): Long {
        val m = seg.src as? SegSrc.Media ?: return 0L
        // (before the segment – the edit point layer's pre-roll: as playing, never before the item)
        if (t < seg.start) return targetMs(t, seg, preMs).coerceAtLeast(0L)
        // in the file's milliseconds, less where the item begins (rounded there, see clipStartMs): a piece taken up mid-clip
        // has an in point between milliseconds, and the item's 0 isn't its in point less the pre-roll exactly
        val src = m.srcIn + (t - seg.start) * m.speed
        return (Math.floor(src * 1000 + 1e-6).toLong() - clipStartMs(seg, preMs)).coerceAtLeast(0L)
    }

    /**
     * Just before the frame at timeline time [frameUs] (as LayerClock gives it: with the read-ahead) in segment [seg]'s
     * item (ms; the item begins [preMs] before the segment): a seek there shows that frame first.
     */
    fun frameMs(frameUs: Long, seg: Seg, preMs: Long): Long {
        val sp = (seg.src as? SegSrc.Media)?.speed?.coerceAtLeast(1e-6) ?: return 0L
        return (Math.floor(((frameUs / 1e6 - se.gendut.klipp.engine.FrameGrid.LEAD_US / 1e6 / sp) - seg.start) * sp * 1000).toLong() + preMs - 1).coerceAtLeast(0)
    }

    /**
     * Playback after a paused pick starts the layer from the frame shown ([frameUs]) for slot [slotUs] – unless it lies
     * further from the slot than half a seek's threshold (a long-held frame: the layer would start that far behind; it
     * starts from the playhead then).
     */
    fun startsFromShown(frameUs: Long, slotUs: Long): Boolean = abs(slotUs - frameUs) < SEEK_MS * 1000L / 2

    /** Above this much during playback it counts as a hiccup and is corrected with a seek (ms). */
    const val SEEK_MS = 200
    /** A seek during playback takes roughly this long – seek this far ahead (ms). */
    const val SEEK_LEAD_MS = 120

    /**
     * @param running both the main player and the layer are playing
     */
    fun decide(curIndex: Int, curMs: Long, wantIndex: Int, wantMs: Long, running: Boolean, ready: Boolean, msSinceSeek: Long): Decision {
        if (curIndex != wantIndex) return Decision(if (!running || msSinceSeek > 250) wantMs + if (running) SEEK_LEAD_MS else 0 else null)
        val drift = curMs - wantMs // + = the layer is ahead
        // still (or about to start): exact frame
        if (!running) return Decision(if (abs(drift) > LayerLanding.TOLERANCE_MS && (ready || msSinceSeek > 300)) wantMs else null)
        if (!ready) return Decision(null)
        if (abs(drift) > SEEK_MS && msSinceSeek > 1000) return Decision(wantMs + SEEK_LEAD_MS)
        return Decision(null)
    }

    /**
     * The layer's frames shown on the same screen refresh as the main player's for the same slot. The main player's clock
     * runs ahead of the wall clock for its first 300–400 ms (measured on the OnePlus: 20–40 ms gained, then steady), the
     * layer's (no audio) doesn't: it began in step and stayed that far behind – its frames shown 22–33 ms after the main
     * player's for the same slot, all along (below a seek's threshold). Measured where it shows: each player's newest
     * frame, the time it is shown at less its timeline time (constant while a player keeps its pace – frames held or
     * dropped, or a stall at a cut, don't change it). The players' reported positions don't tell it: the main player's
     * lies 13 ms before to 4 ms after its pictures, differently from run to run. The layer plays a little faster or slower
     * (it has no sound) until the median of the last [WINDOW] samples is within half a screen refresh – shown times are
     * whole refreshes, it can't be told closer.
     */
    class Rate {
        private val d = DoubleArray(WINDOW)
        private val ordered = DoubleArray(WINDOW)
        private var n = 0
        private var k = 0
        /** The factor on the segment's speed. */
        var factor = 1.0
            private set
        /** The latest median (ms, + = the layer's frames shown late), for diagnostics. */
        var lateMs = 0.0
            private set

        fun reset() { n = 0; k = 0; factor = 1.0 }

        /** Starts [lateMs] behind (known before any frame shows it: started from a frame before the playhead). */
        fun start(lateMs: Double) { reset(); factor = (1.0 + lateMs / TAU_MS).coerceIn(1.0 - MAX, 1.0 + MAX) }

        /** One sample: how much later (ms) the layer shows a slot than the main player does; [refreshMs] = the screen's. */
        fun sample(late: Double, refreshMs: Double): Double {
            d[k] = late; k = (k + 1) % WINDOW; if (n < WINDOW) n++
            if (n < MIN_SAMPLES) return factor
            d.copyInto(ordered, endIndex = n)
            java.util.Arrays.sort(ordered, 0, n)
            val med = ordered[n / 2]
            lateMs = med
            factor = if (abs(med) <= refreshMs / 2) 1.0 else (1.0 + med / TAU_MS).coerceIn(1.0 - MAX, 1.0 + MAX)
            return factor
        }

        companion object {
            /** Samples (one per display frame) in the median … */
            const val WINDOW = 15
            /** … from this many on. */
            const val MIN_SAMPLES = 5
            /** A difference is taken back over about this long (ms) … */
            const val TAU_MS = 300.0
            /** … at most this much faster or slower (the main player's clock runs about this much fast through its start). */
            const val MAX = 0.10
        }
    }
}

/** Measured drift per layer during playback (shown in the diagnostics view). */
object SyncStats {
    class Layer(val name: String) {
        @Volatile var drift = 0L
        @Volatile var maxDrift = 0L
        @Volatile var samples = 0L
        @Volatile var sumAbs = 0L
        @Volatile var seeks = 0
        /**
         * New frames on the layer's view while it was seen during this run, and the longest wait for one (ms). (Not the
         * decoder's counts: with effects, frames the chain didn't take in time never show up as dropped there.)
         */
        @Volatile var frames = 0L
        @Volatile var maxGap = 0L
        private var lastTs = 0L
        private var lastAt = 0L
        /** The layer becomes visible (a segment starts): waits are counted from here. */
        fun visible(ts: Long, now: Long) { lastTs = ts; lastAt = now }
        /** Each display frame while visible: [ts] = the view's latest frame time. */
        fun frame(ts: Long, now: Long) {
            if (ts == lastTs) return
            frames++; if (lastAt > 0) maxGap = maxOf(maxGap, now - lastAt)
            lastTs = ts; lastAt = now
        }
        fun record(d: Long) {
            drift = d; samples++; sumAbs += abs(d)
            if (abs(d) > abs(maxDrift)) maxDrift = d
        }
    }
    private val layers = java.util.concurrent.ConcurrentHashMap<String, Layer>()
    fun forLayer(name: String): Layer = layers.getOrPut(name) { Layer(name) }
    fun reset() = layers.clear()

    /** When the edit point layer covered the picture during this run (uptime ms; end 0 = still covering). */
    private val covered = java.util.concurrent.ConcurrentLinkedDeque<LongArray>()
    fun handoff(on: Boolean) {
        val now = android.os.SystemClock.uptimeMillis()
        val last = covered.peekLast()
        if (on && (last == null || last[1] != 0L)) covered.addLast(longArrayOf(now, 0L))
        else if (!on && last != null && last[1] == 0L) last[1] = now
        while (covered.size > 64) covered.pollFirst()
    }

    private var markShown = 0L
    private var markLate = 0L
    private var markAt = 0L
    private var markSkipped = 0L
    private var markUptime = 0L

    /** Playback starts: the counters now (see [summary]). Main thread. */
    fun start() {
        for (l in layers.values) { l.frames = 0; l.maxGap = 0 }
        markShown = androidx.media3.effect.KlippPrecision.framesShown; markLate = androidx.media3.effect.KlippPrecision.framesLate
        markAt = System.nanoTime()
        markSkipped = se.gendut.klipp.engine.Occlusion.skipped
        markUptime = android.os.SystemClock.uptimeMillis()
        covered.clear()
    }

    /**
     * Playback stopped: what happened since [start] – the video chains' frames out and too late (the main player and
     * the layers' effect chains), and per layer the frames it showed and its longest wait for one (at 25 fps on a
     * 60–120 Hz screen up to about 55 ms is the normal rhythm). Null for very short runs.
     */
    fun summary(): String? {
        val sec = (System.nanoTime() - markAt) / 1e9
        if (markAt == 0L || sec < 1.5) return null
        val shown = androidx.media3.effect.KlippPrecision.framesShown - markShown
        val late = androidx.media3.effect.KlippPrecision.framesLate - markLate
        val per = layers.entries.sortedBy { it.key }.mapNotNull { (k, l) ->
            if (l.frames == 0L) null else "$k ${l.frames} frames, longest wait ${l.maxGap} ms"
        }
        val skipped = se.gendut.klipp.engine.Occlusion.skipped - markSkipped
        // late frames the edit point layer didn't cover: these were seen as a stutter
        val spans = covered.toList()
        val seen = androidx.media3.effect.KlippPrecision.lateTimes.count { at -> at >= markUptime && spans.none { at >= it[0] && (it[1] == 0L || at <= it[1]) } }
        return "played %.1f s: chain %.1f fps, %d late (%d not covered)".format(sec, shown / sec, late, seen) + (if (skipped > 0) ", film skipped under a layer ×$skipped" else "") + if (per.isEmpty()) "" else "; " + per.joinToString("; ")
    }
    /**
     * The run since [start] fell clearly behind: at least 2 s, the main chain at under 80 % of [fps] and ten frames or
     * more dropped as late (the preview's resolution hint, see PlaybackSync).
     */
    fun fellBehind(fps: Double): Boolean {
        val sec = (System.nanoTime() - markAt) / 1e9
        if (markAt == 0L || sec < 2.0 || fps <= 0.0) return false
        val shown = androidx.media3.effect.KlippPrecision.framesShown - markShown
        val late = androidx.media3.effect.KlippPrecision.framesLate - markLate
        return shown / sec < 0.8 * fps && late >= 10
    }

    /** The hint was given in this session (once is enough). */
    @Volatile var previewHintGiven = false

    fun describe(): String = buildString {
        for (l in layers.values) {
            val avg = if (l.samples > 0) l.sumAbs / l.samples else 0
            append("${l.name}: drift ${l.drift} ms (avg ±$avg, max ${l.maxDrift}), corrections ${l.seeks}\n")
        }
    }
}

/**
 * If the layer's player is standing still: decode the frame again so changed effect values show. A seek to exactly
 * the same position is ignored, hence 1 ms ahead (same frame); a short pause so an effect change has arrived.
 */
private suspend fun repaint(player: ExoPlayer) {
    kotlinx.coroutines.delay(100)
    if (!player.playWhenReady && player.playbackState != Player.STATE_IDLE) {
        val pos = player.currentPosition
        player.seekTo(se.gendut.klipp.engine.Repaint.next(player, pos))
    }
}


/**
 * The layer player's frame time → source time (seconds in the clip's file), for tracked windows. The player's
 * timestamps count either in the file's time or from the segment's start (the clipping); the interpretation closest
 * to the player's last known position is chosen.
 */
/** Where a layer's item for segment [s] begins in its file (ms): the segment's source time less its pre-roll [preMs]. */
internal fun clipStartMs(s: Seg, preMs: Long): Long {
    val m = s.src as? SegSrc.Media ?: (s.src as SegSrc.Still).let { st -> SegSrc.Media(st.item, st.sec, 0.0) }
    return ((m.srcIn * 1000).roundToLong() - preMs).coerceAtLeast(0L)
}

/** The last frames a layer player released: their presentation time (µs, the item's) by release time (ns). */
internal class ReleasedFrames(private val ramp: EarlyRamp? = null, private val kind: String = "released") : androidx.media3.exoplayer.video.VideoFrameMetadataListener {
    private val pts = LongArray(16)
    private val at = LongArray(16)
    @Volatile private var n = 0

    @Synchronized override fun onVideoFrameAboutToBeRendered(presentationTimeUs: Long, releaseTimeNs: Long, format: androidx.media3.common.Format, mediaFormat: android.media.MediaFormat?) {
        if (releaseTimeNs == androidx.media3.common.C.TIME_UNSET) return
        val k = n % 16; pts[k] = presentationTimeUs; at[k] = releaseTimeNs; n++
        ramp?.released(releaseTimeNs, System.nanoTime())
        if (TRACE.on) TRACE.log(kind, "pts=$presentationTimeUs at=$releaseTimeNs")
    }

    @Synchronized fun clear() { n = 0 }

    // Only count two known timestamps with another release between them.
    @Synchronized fun skippedBetween(previous: Long, current: Long) = skippedRelease(at, n, previous, current)

    /** The newest frame released: its presentation time (µs) and the time it is to be shown at (ns); null = none yet. */
    @Synchronized fun latest(byNs: Long = Long.MAX_VALUE): Pair<Long, Long>? {
        for (k in 1..minOf(n, 16)) {
            val j = (n - k) % 16
            if (at[j] <= byNs) return pts[j] to at[j]
        }
        return null
    }

    /** The time between the last two frames released (µs; null = not known yet). */
    @Synchronized fun stepUs(): Long? {
        if (n < 2) return null
        val d = pts[(n - 1) % 16] - pts[(n - 2) % 16]
        return d.takeIf { it in 1..200_000 }
    }

    /** The presentation time of the frame released for [releaseNs] (a SurfaceTexture's timestamp); null = not among the last ones. */
    @Synchronized fun ptsAt(releaseNs: Long): Long? {
        if (releaseNs == 0L) return null
        // newest first: two frames released for the same refresh – the view holds the later one
        for (k in 1..minOf(n, 16)) { val j = (n - k) % 16; if (at[j] == releaseNs) return pts[j] }
        return null
    }
}

private class LayerClock {
    /** The segment being played (or waited on): where it begins on the timeline, its source time there and its speed. */
    class SegTime(val startSec: Double, val srcSec: Double, val speed: Double, val endSec: Double = Double.MAX_VALUE, val cut: Boolean = false)
    /** One reference, so the chain's thread reads one segment's values together (null: a still, or nothing yet). */
    @Volatile var seg: SegTime? = null

    /** A frame's time on the timeline (µs), from its time in the file; null when no media segment is set. */
    fun timelineUs(pts: Long): Long? = seg?.takeIf { it.speed > 0.0 }?.let { g ->
        // (in the main player's and the export's time base: they read a clip 1 ms of its file early, so each of its frames
        // comes 1 ms / speed after its own timeline time – without it, a frame on a slot's edge fell on another slot here
        // than there: 120 fps at 25 % on 25p, the edit point layer skipped every fifth source frame the export shows)
        Math.round((g.startSec + (fileSec(pts) - g.srcSec) / g.speed) * 1e6 + se.gendut.klipp.engine.FrameGrid.LEAD_US / g.speed)
    }

    @Volatile var srcIn = 0.0
    @Volatile var posSec = 0.0
    /** The file being played (a reversed file: the original's time is computed, see Reversals.originalTime). */
    @Volatile var item = 0L
    /**
     * Where (µs, in the file) the player's renderer began: a frame's time + this = its time in the file (set at each fresh
     * start, see seekLayer; MIN_VALUE = not known).
     */
    @Volatile var baseUs = Long.MIN_VALUE
    /** Prepared, not ready yet: [baseUs] holds only if the renderer begins where the prepare stood (see seekLayer). */
    @Volatile var unsure = false

    /**
     * A frame's time in the file (s). From [baseUs]; if that doesn't fit the position (more than [SLACK_S] away – e.g. the
     * player went on into the next item by itself), the timestamp read as the item's own time or the file's, whichever
     * lies nearer the position.
     */
    fun fileSec(pts: Long): Double {
        // (read once: it changes at a cut, on another thread)
        val srcIn = srcIn
        val now = srcIn + posSec
        val b = baseUs
        if (b != Long.MIN_VALUE) { val f = (pts + b) / 1e6; if (abs(f - now) <= SLACK_S) return f }
        val p = pts / 1e6
        return if (abs(p - now) <= abs(srcIn + p - now)) p else srcIn + p
    }

    /** A frame's time in the current item (µs from [clipStartMs]). */
    fun itemUs(pts: Long, clipStartMs: Long): Long = Math.round(fileSec(pts) * 1e6) - clipStartMs * 1000

    fun source(pts: Long): Double = fileSec(pts).also { if (TRACE.on) TRACE.log("clock", "pts=$pts file=${"%.4f".format(java.util.Locale.ROOT, it)} base=$baseUs pos=$posSec") }
        .let { se.gendut.klipp.engine.Reversals.originalTime(item, it) }

    companion object { const val SLACK_S = 1.5 }
}


/**
 * The transition's mask in the layer's box (the video's box, centered in the sequence frame [frameW]×[frameH]): the
 * visible area, in sequence coordinates (left of / right of a line, inside / outside a circle).
 */
private class TransitionMaskShape(private val m: se.gendut.klipp.engine.Mask, private val frameW: Float, private val frameH: Float) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(size: androidx.compose.ui.geometry.Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density): androidx.compose.ui.graphics.Outline {
        // the sequence frame in the box's coordinates (the box can be narrower/shorter than the frame)
        val ox = (size.width - frameW) / 2f; val oy = (size.height - frameH) / 2f
        val all = androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height)
        val p = androidx.compose.ui.graphics.Path()
        when (m.kind) {
            se.gendut.klipp.engine.Mask.LEFT_OF -> p.addRect(androidx.compose.ui.geometry.Rect(0f, 0f, (ox + m.v * frameW).coerceIn(0f, size.width), size.height))
            se.gendut.klipp.engine.Mask.RIGHT_OF -> p.addRect(androidx.compose.ui.geometry.Rect((ox + m.v * frameW).coerceIn(0f, size.width), 0f, size.width, size.height))
            se.gendut.klipp.engine.Mask.CIRCLE_IN, se.gendut.klipp.engine.Mask.CIRCLE_OUT -> {
                val r = m.v * kotlin.math.hypot(frameW / 2f, frameH / 2f)
                val circle = androidx.compose.ui.graphics.Path().apply { addOval(androidx.compose.ui.geometry.Rect(androidx.compose.ui.geometry.Offset(ox + frameW / 2f, oy + frameH / 2f), r)) }
                if (m.kind == se.gendut.klipp.engine.Mask.CIRCLE_IN) p.addPath(circle)
                else p.op(androidx.compose.ui.graphics.Path().apply { addRect(all) }, circle, androidx.compose.ui.graphics.PathOperation.Difference)
            }
            else -> p.addRect(all)
        }
        return androidx.compose.ui.graphics.Outline.Generic(p)
    }
}

/**
 * The clip's own frame ([frameW]×[frameH], centered in the layer) as it lies in the layer moved by [g]: the layer is clipped
 * in its own coordinates, so the move is taken back from the frame's corners.
 */
internal class MovedFrameShape(private val g: se.gendut.klipp.engine.Geom, private val frameW: Float, private val frameH: Float) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(size: androidx.compose.ui.geometry.Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density): androidx.compose.ui.graphics.Outline {
        val cos = kotlin.math.cos(g.turn); val sin = kotlin.math.sin(g.turn)
        fun corner(sx: Float, sy: Float): androidx.compose.ui.geometry.Offset {
            val x = (sx - g.dx) * frameW; val y = (sy - g.dy) * frameH
            return androidx.compose.ui.geometry.Offset(size.width / 2f + (x * cos + y * sin) / g.scale, size.height / 2f + (y * cos - x * sin) / g.scale)
        }
        val a = corner(-0.5f, -0.5f); val c = corner(0.5f, 0.5f)
        if (g.turn == 0f) return androidx.compose.ui.graphics.Outline.Rectangle(androidx.compose.ui.geometry.Rect(a, c))
        val b = corner(0.5f, -0.5f); val d = corner(-0.5f, 0.5f)
        return androidx.compose.ui.graphics.Outline.Generic(androidx.compose.ui.graphics.Path().apply {
            moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); lineTo(d.x, d.y); close()
        })
    }
}

/**
 * A fade's geometry on a layer the app draws: the same steps, constants and samples as the export's TransitionFxEffect
 * (FRAGMENT_BLUR) – change both together. The layer is the sequence frame; the clip's place, opacity and blend mode come
 * after it (the same graphics layer's). The content comes premultiplied, the steps are the export's on straight colors.
 */
internal const val TRANSITION_FX = """
uniform shader content;
uniform float2 uSize;
uniform float2 uOffset;
uniform float uScale;
uniform float uTint;
uniform float uTintWhite;
uniform float uFilm;
uniform float uBlurX;
uniform float uBlurY;
uniform float uBlurZoom;
uniform float uBlurTurn;
uniform float uBlurSoft;
uniform float uMirror;
uniform float uSoft;
uniform float uTurn;
uniform float uLeak;
uniform float uDrift;
float2 turned(float2 p, float a) {
  float2 aspect = float2(uSize.x / uSize.y, 1.0);
  float2 v = (p - float2(0.5)) * aspect;
  float c = cos(a); float s = sin(a);
  return float2(c * v.x - s * v.y, s * v.x + c * v.y) / aspect + float2(0.5);
}
float2 tap(float2 p) { return uMirror > 0.5 ? abs(mod(p + float2(1.0), float2(2.0)) - float2(1.0)) : clamp(p, float2(0.0), float2(1.0)); }
// the picture at p (0..1, y up as in the export's shader), straight
float4 picture(float2 p) {
  float4 c = float4(content.eval(clamp(float2(p.x, 1.0 - p.y) * uSize, float2(0.5), uSize - float2(0.5))));
  return c.a > 0.0 ? float4(c.rgb / c.a, c.a) : float4(0.0);
}
float hash(float2 p) { return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453); }
float noise(float2 p) {
  float2 i = floor(p); float2 f = fract(p); f = f * f * (float2(3.0) - 2.0 * f);
  return mix(mix(hash(i), hash(i + float2(1.0, 0.0)), f.x), mix(hash(i + float2(0.0, 1.0)), hash(i + float2(1.0, 1.0)), f.x), f.y);
}
float clouds(float2 p) {
  float v = 0.0; float a = 0.5;
  for (int i = 0; i < 4; i++) { v += a * noise(p); p = p * 2.03 + float2(1.7, 9.2); a *= 0.5; }
  return v / 0.9375;
}
half4 main(float2 p0) {
  float2 o = float2(p0.x / uSize.x, 1.0 - p0.y / uSize.y);
  // (nothing outside the frame: a mirrored picture ends at it, as the export's texture does)
  if (o.x < 0.0 || o.x > 1.0 || o.y < 0.0 || o.y > 1.0) return half4(0.0);
  float2 src = (o - float2(0.5) - float2(uOffset.x, -uOffset.y)) / uScale + float2(0.5);
  if (uTurn != 0.0) src = turned(src, uTurn);
  float4 c = picture(tap(src));
  float a = c.a;
  if (uMirror > 0.5) {
    if (uSoft > 0.0 && uOffset.x != 0.0) a *= smoothstep(-uSoft * 0.5, uSoft * 0.5, uOffset.x < 0.0 ? 1.0 - src.x : src.x);
  } else if (src.x < 0.0 || src.x > 1.0 || src.y < 0.0 || src.y > 1.0) a = 0.0;
  float3 color = c.rgb;
  if (uBlurX > 0.0 || uBlurY > 0.0 || uBlurZoom > 0.0 || uBlurTurn > 0.0) {
    color = float3(0.0);
    float a0 = -0.5 * uBlurTurn; float da = uBlurTurn / 31.0;
    float2 r = float2(cos(a0), sin(a0)); float2 dr = float2(cos(da), sin(da));
    float2 aspect = float2(uSize.x / uSize.y, 1.0);
    // each pixel's taps start a little apart: a soft streak instead of 32 faint copies
    float j = fract(52.9829189 * fract(dot(p0, float2(0.06711056, 0.00583715))));
    float reach = uBlurSoft > 0.5 ? 1.7320508 : 1.0;
    float wsum = 0.0;
    for (int i = 0; i < 32; i++) {
      float f = (float(i) + j) / 32.0 - 0.5;
      float w = uBlurSoft > 0.5 ? exp(-18.0 * f * f) : 1.0;
      float g = f * reach;
      float2 v = (src + float2(uBlurX, uBlurY) * g + (src - float2(0.5)) * uBlurZoom * g - float2(0.5)) * aspect;
      color += w * picture(tap(float2(r.x * v.x - r.y * v.y, r.y * v.x + r.x * v.y) / aspect + float2(0.5))).rgb;
      wsum += w;
      r = float2(r.x * dr.x - r.y * dr.y, r.y * dr.x + r.x * dr.y);
    }
    color /= wsum;
  }
  float3 rgb = mix(color, float3(uTintWhite), uTint);
  if (uFilm > 0.0) {
    float l = dot(color, float3(0.2126, 0.7152, 0.0722));
    float3 f = mix(color, float3(l) * float3(0.90, 0.97, 1.10), 0.85 * uFilm);
    rgb = f * pow(max(1.0 - uTint, 0.0), mix(2.2, 1.0, clamp(l, 0.0, 1.0)));
  }
  if (uLeak > 0.0) {
    float cloud = clouds(float2(o.x * uSize.x / uSize.y, o.y) * 1.75 + float2(-1.45 * uDrift, 0.52 * uDrift));
    float glow = smoothstep(1.2 - 1.6 * uLeak, 1.2, o.x + 0.25 * (1.0 - o.y) + (cloud - 0.5) * 0.7);
    float3 warm = mix(float3(1.0, 0.44, 0.13), float3(1.0, 0.36, 0.7), smoothstep(0.35, 0.75, cloud + 0.3 * o.y));
    warm = mix(warm, float3(1.0, 0.85, 0.45), smoothstep(0.6, 0.85, cloud) * glow);
    float3 leak = warm * glow * (0.6 + 0.8 * cloud) * uLeak * 1.4;
    rgb = float3(1.0) - (float3(1.0) - rgb) * (float3(1.0) - clamp(leak, float3(0.0), float3(1.0)));
    rgb = mix(rgb, float3(1.0), uLeak * uLeak * uLeak * uLeak * 0.9);
  }
  return half4(float4(clamp(rgb, float3(0.0), float3(1.0)) * a, a));
}
"""

/**
 * A fade's geometry [g] on a layer the app draws ([w]×[h] = the sequence frame in it), after the clip's own place is set: with
 * [shader] (Android 13 and later) the export's picture. Without it only the move, scale and turn – no mirrored edges, smear,
 * tint or leak – until the stretch's render is ready (RenderCache.transitionWindows).
 */
private fun androidx.compose.ui.graphics.GraphicsLayerScope.drawGeom(g: se.gendut.klipp.engine.Geom?, shader: Lazy<TransitionBlurApi33>?, w: Float, h: Float) {
    clip = false
    if (g == null || g.identity) return
    val m = g.mask
    if (m != null) { shape = TransitionMaskShape(m, w, h); clip = true }
    if (shader != null && android.os.Build.VERSION.SDK_INT >= 33) {
        if (size.width >= 1f && size.height >= 1f) renderEffect = shader.value.effect(size.width, size.height, g)
        return
    }
    // (nothing outside the clip's own frame, as in the export: a small picture-in-picture slid out over the film beside it)
    if (m == null) { shape = MovedFrameShape(g, w, h); clip = true }
    // (the picture moves in the clip's own frame: turned and scaled with it)
    val turn = Math.toRadians(rotationZ.toDouble())
    val x = g.dx * w * scaleX; val y = g.dy * h * scaleY
    translationX += (x * kotlin.math.cos(turn) - y * kotlin.math.sin(turn)).toFloat()
    translationY += (x * kotlin.math.sin(turn) + y * kotlin.math.cos(turn)).toFloat()
    scaleX *= g.scale; scaleY *= g.scale
    rotationZ += Math.toDegrees(g.turn.toDouble()).toFloat()
}

/** The transition blur's shader, made only on Android 13 and later (no RuntimeShader in code older phones run). */
@androidx.annotation.RequiresApi(33)
internal class TransitionBlurApi33 {
    private val s = android.graphics.RuntimeShader(TRANSITION_FX)

    fun effect(w: Float, h: Float, g: se.gendut.klipp.engine.Geom): androidx.compose.ui.graphics.RenderEffect {
        s.setFloatUniform("uSize", w, h)
        s.setFloatUniform("uOffset", g.dx, g.dy)
        s.setFloatUniform("uScale", g.scale)
        s.setFloatUniform("uTint", g.tint)
        s.setFloatUniform("uTintWhite", if (g.tintWhite) 1f else 0f)
        s.setFloatUniform("uFilm", g.film)
        s.setFloatUniform("uBlurX", g.blurX)
        s.setFloatUniform("uBlurY", g.blurY)
        s.setFloatUniform("uBlurZoom", g.blurZoom)
        s.setFloatUniform("uBlurTurn", g.blurTurn)
        s.setFloatUniform("uBlurSoft", if (g.softBlur) 1f else 0f)
        s.setFloatUniform("uMirror", if (g.mirror) 1f else 0f)
        s.setFloatUniform("uSoft", g.soft)
        s.setFloatUniform("uTurn", g.turn)
        s.setFloatUniform("uLeak", g.leak)
        s.setFloatUniform("uDrift", g.drift)
        return android.graphics.RenderEffect.createRuntimeShaderEffect(s, "content").asComposeRenderEffect()
    }
}

/** The time of the timeline's last frame (its end less a frame), where the main player stands when paused at the end; null if empty. */
internal fun lastFrameAt(s: se.gendut.klipp.engine.Snapshot): Double? {
    val end = s.sequence?.duration ?: return null  // (as Playback: playable() keeps the duration)
    if (end <= 0.0) return null
    return (end - 1.0 / s.fps.coerceAtLeast(1.0)).coerceAtLeast(0.0)
}


/**
 * Pictures with transparency (a PNG – Stills keeps transparency only there) in the tracks above the storyline, for the
 * preview: the picture fitted into a transparent frame at the preview's half size, made in the background once.
 */
object PictureOverlays {
    var revision by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /** The pictures made, the one used longest ago first, each with when it was last asked for. */
    private val cache = object : LinkedHashMap<String, Made>(16, 0.75f, true) {}
    private class Made(val image: androidx.compose.ui.graphics.ImageBitmap, var usedAt: Long) { val bytes get() = image.width.toLong() * image.height * 4 }
    /** Past this, those not drawn since the last one came go (never one on screen: it would be made again, over and over). */
    private const val MAX_BYTES = 64L * 1024 * 1024
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "picture-overlays").apply { isDaemon = true } }
    private val loading = HashSet<String>()

    private const val RETRY_MS = 5_000L
    private const val MAX_FAILED = 128
    /** Key to when it last failed. Guarded by cache. */
    private val failed = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > MAX_FAILED
    }

    /** [sg]'s picture file if it is a picture with transparency, else null. */
    fun fileOf(controller: ProjectController, sg: Seg): java.io.File? =
        controller.uriOf(sg.src.item)?.takeIf { se.gendut.klipp.engine.Stills.isStillFile(it) && it.lastPathSegment.orEmpty().endsWith(".png", ignoreCase = true) }
            ?.path?.let { java.io.File(it) }

    /** Whether [plan] has such a picture above the storyline. */
    fun any(controller: ProjectController, plan: LayerPlan): Boolean = plan.layers.dropLast(1).any { any(controller, it) }
    fun any(controller: ProjectController, layer: Layer): Boolean = layer.segs.any { fileOf(controller, it) != null }

    /** The pictures not drawn since [at] let go, the longest unused first, until the rest fit. */
    private fun trim(at: Long) = synchronized(cache) {
        var bytes = cache.values.sumOf { it.bytes }
        val i = cache.values.iterator()
        while (bytes > MAX_BYTES && i.hasNext()) { val m = i.next(); if (m.usedAt < at) { bytes -= m.bytes; i.remove() } }
    }

    /** The picture fitted into a [w]×[h] frame; null until it is made (the preview is redrawn then). */
    fun get(ctx: android.content.Context, f: java.io.File, w: Int, h: Int): androidx.compose.ui.graphics.ImageBitmap? {
        val key = "${f.path}@${w}x$h"
        synchronized(cache) {
            cache[key]?.let { it.usedAt = android.os.SystemClock.uptimeMillis(); return it.image }
            val missed = failed[key]
            if (missed != null && android.os.SystemClock.uptimeMillis() - missed < RETRY_MS) return null
            if (!loading.add(key)) return null
        }
        val app = ctx.applicationContext
        worker.execute {
            val bmp = runCatching {
                val src = se.gendut.klipp.engine.Stills.thumbnail(app, android.net.Uri.fromFile(f), maxOf(w, h)) ?: return@runCatching null
                val out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                val k = minOf(w.toFloat() / src.width, h.toFloat() / src.height)
                val dw = src.width * k
                val dh = src.height * k
                android.graphics.Canvas(out).drawBitmap(src, null, android.graphics.RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                src.recycle()
                out.asImageBitmap()
            }.getOrNull()
            val redraw = synchronized(cache) {
                loading.remove(key)
                val now = android.os.SystemClock.uptimeMillis()
                if (bmp != null) {
                    failed.remove(key)
                    cache[key] = Made(bmp, now)
                    true
                } else failed.put(key, now) == null // only the first miss redraws
            }
            if (redraw) android.os.Handler(android.os.Looper.getMainLooper()).let { main ->
                main.post {
                    val at = android.os.SystemClock.uptimeMillis()
                    revision++
                    main.postDelayed({ trim(at) }, 500)
                }
            }
        }
        return null
    }
}

internal fun skippedRelease(at: LongArray, n: Int, previous: Long, current: Long): Boolean {
    if (previous <= 0 || current <= previous) return false
    var found = false
    var between = false
    for (k in 1..minOf(n, at.size)) {
        val stamp = at[(n - k) % at.size]
        if (stamp == current) found = true
        else if (found) {
            if (stamp == previous) return between
            if (stamp !in previous..current) return false
            between = true
        }
    }
    return false
}
