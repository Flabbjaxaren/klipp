package se.gendut.klipp

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.FacePicture
import se.gendut.klipp.engine.PersonBox
import se.gendut.klipp.engine.PersonDetector
import se.gendut.klipp.engine.PersonFollow
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.Reframe
import se.gendut.klipp.engine.WindowTracker
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Follow a person through a clip (the next step after "Follow face"): the persons in the picture at the playhead are
 * found and shown with a frame each – the one that will be followed marked, the others a tap away – then the chosen
 * one is followed through the clip (see [PersonFollow]: no face needed, a person walking away works) and the clip is
 * zoomed to fill the frame and panned to keep them in it ([Reframe], as "Follow face": position keyframes, one undo
 * step). The frames are a guide in the app only; nothing of them is in the film.
 */
object FollowPerson {
    /**
     * The picture the person is chosen in: the clip's frame at source time [at] and the persons found in it. [epoch],
     * [item] and [file]: the project load, the clip's media item and the item's file it was taken from (a choice made in
     * one project is not followed on the next one's clip with the same number, nor one made before a relink on the new
     * file; null = no file check).
     */
    class Choice(val clip: Long, val at: Double, val picture: ImageBitmap, val boxes: List<PersonBox>, val epoch: Long = -1L,
                 val item: Long = -1L, val file: android.net.Uri? = null)

    var choice by mutableStateOf<Choice?>(null)
        private set
    /** Which of [Choice.boxes] is followed. */
    var chosen by mutableStateOf(0)
    /** Looking for the persons in the picture. */
    var looking by mutableStateOf(false)
        private set
    /** Following through the clip: 0–1; null = not now. */
    var progress by mutableStateOf<Float?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    /** Why the clip can't be followed at all (a freeze frame; it is also the [message]); null when it can. */
    var blocked by mutableStateOf<String?>(null)
        private set
    /** The followed person per clip, from the last time it was followed here: (source time, box) – for the moving frame. */
    val tracks = mutableStateMapOf<Long, List<Pair<Double, PersonBox>>>()

    private val scope = kotlinx.coroutines.MainScope()
    private var job: kotlinx.coroutines.Job? = null
    /** Analysed frames a second: a person moves little in a twelfth of a second, and the pan is smoothed anyway. */
    private const val RATE = 12.0

    /** The clip's source time shown at the playhead [t] (inside the clip: the nearest of its frames). */
    private fun sourceAt(controller: ProjectController, clipId: Long, t: Float): Double? {
        val c = controller.find(clipId)?.first ?: return null
        return c.sourceAt(t.toDouble().coerceIn(c.start, c.start + (c.duration - FRAME).coerceAtLeast(0.0)))
    }

    /** The picture at the playhead and the persons in it (run when the sheet opens, and again from "Look again"). */
    fun look(ctx: Context, controller: ProjectController, clipId: Long, playhead: Float) {
        job?.cancel()
        message = null
        progress = null
        // (a freeze frame: one picture – nothing to follow; see AnalysisGuard.reframeBlocked)
        blocked = null
        controller.find(clipId)?.first?.let { c -> AnalysisGuard.reframeBlocked(c.hold) }?.let { why -> choice = null; looking = false; message = why; blocked = why; return }
        looking = true
        job = scope.launch {
            // (the detector can't be stopped midway: a search called off ends after the next one has begun – the sheet closed
            // and opened again – and must not say that one is over, which showed "no person found" while it looked)
            val self = coroutineContext.job
            try {
                val epoch = controller.projectEpoch
                val c = controller.find(clipId)?.first ?: error(Str.t(R.string.masktrack_file_missing))
                val uri = controller.uriOf(c.item) ?: error(Str.t(R.string.masktrack_file_missing))
                val file = controller.sourceFileOf(c.item)
                val at = sourceAt(controller, clipId, playhead) ?: c.sourceIn
                val pic = Frames.load(ctx, Proxies.videoUri(uri), at, exact = true) ?: error(Str.t(R.string.reframe_no_picture))
                val boxes = withContext(Dispatchers.Default) {
                    PersonDetector(ctx).use { d -> PersonFollow.shown(d.detect(pic.asAndroidBitmap())) }
                }
                // (another project was opened while they were looked for: its clip with this number is another)
                if (controller.projectEpoch != epoch) { choice = null; return@launch }
                choice = Choice(clipId, at, pic, boxes, epoch, c.item, file)
                // the one nearest the middle to begin with
                chosen = boxes.indices.minByOrNull { abs(boxes[it].cx - 0.5f) } ?: 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("FollowPerson", "looking for persons failed", e)
                choice = null
                message = Str.t(R.string.followperson_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                if (job === self || job == null) looking = false
            }
        }
    }

    /** Follow the chosen person through the clip and reframe it. */
    fun follow(ctx: Context, controller: ProjectController) {
        val ch = choice ?: return
        val start = ch.boxes.getOrNull(chosen) ?: return
        // (chosen in another project load, or on a clip that now plays another file: not this clip's person)
        if (ch.epoch != controller.projectEpoch) return
        val c = controller.find(ch.clip)?.first ?: return
        if (c.item != ch.item) return
        // (made a freeze frame since the person was chosen)
        AnalysisGuard.reframeBlocked(c.hold)?.let { why -> message = why; blocked = why; return }
        // (relinked since the person was chosen: the picture and the boxes were another file's)
        val file = controller.sourceFileOf(c.item)
        if (ch.file != null && !AnalysisGuard.sameFile(ch.file, file)) { message = Str.t(R.string.analysis_not_kept); return }
        val uri = controller.uriOf(c.item) ?: return
        val epoch = ch.epoch
        job?.cancel()
        // (a search still going is called off here, and no longer says so itself)
        looking = false
        message = null
        progress = 0f
        job = scope.launch {
            // (this job: a later one replaces it – what it says at its end or late is said only while it is still the job, F108)
            val self = coroutineContext.job
            fun ours() = job === self || job == null
            try {
                val speed = abs(c.speed).coerceAtLeast(0.01)
                val lo = c.sourceIn; val hi = c.sourceIn + c.duration * speed
                val aspect = withContext(Dispatchers.IO) { StabService.aspectOf(ctx, uri) } ?: error(Str.t(R.string.reframe_no_picture))
                val frames = withContext(Dispatchers.Default) { analyse(ctx, Proxies.videoUri(uri), lo, hi) { p -> scope.launch { if (progress != null) progress = p } } }
                // the chosen frame among the analysed ones, with everyone in it: who the others are is known from the start
                val from = PersonFollow.Frame(ch.at, ch.boxes)
                val all = (frames + from).sortedBy { it.t }
                val at = all.indexOfFirst { it === from }
                // (the chosen frame can be the one at the clip's end – a reversed clip's start: followed from, not panned to)
                val track = PersonFollow.follow(all, at, start).filter { Reframe.inClip(it.first, hi) }
                val q = controller.snapshot.sequence ?: return@launch
                val plan = Reframe.plan(PersonFollow.centers(track), aspect, q.width, q.height, c::keyTimeAt)
                    ?: error(Str.t(R.string.followperson_none))
                // (another project was opened, or the clip was moved, retimed or relinked meanwhile: the keyframes would not fit it)
                if (!controller.applyReframe(ch.clip, plan, Str.t(R.string.followperson_title), epoch, expect = c, file = file)) {
                    message = Str.t(R.string.analysis_not_kept)
                    return@launch
                }
                tracks[ch.clip] = track
                // (followed through all of the clip, or lost on the way: said, so the rest can be done by hand)
                val covered = if (hi - lo > 0.1) ((track.last().first - track.first().first) / (hi - lo)).coerceIn(0.0, 1.0) else 1.0
                message = if (covered > 0.9) Str.t(R.string.followperson_done, plan.keys.size)
                    else Str.t(R.string.followperson_done_part, (covered * 100).roundToInt())
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (ours()) message = Str.t(if (left === coroutineContext.job) R.string.analysis_left_project else R.string.masktrack_canceled)
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("FollowPerson", "following failed", e)
                message = Str.t(R.string.followperson_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                if (ours()) progress = null
            }
        }
    }

    /** The persons in every analysed frame of the file from [lo] up to but not at [hi] (source s), the last one included. */
    private suspend fun analyse(ctx: Context, file: android.net.Uri, lo: Double, hi: Double, onProgress: (Float) -> Unit): List<PersonFollow.Frame> {
        val v = WindowTracker.open(ctx, file)
        val out = ArrayList<PersonFollow.Frame>()
        try {
            PersonDetector(ctx).use { d ->
                val sampler = Reframe.Sampler(hi, 1.0 / RATE)
                WindowTracker.decode(v, lo, hi) { t, img ->
                    if (sampler.take(t)) {
                        val p = img.planes[0]
                        val (w, h) = FacePicture.workSize(img.width, img.height, v.rotation)
                        val pic = FacePicture(p.buffer, p.buffer.position(), p.rowStride, p.pixelStride, img.width, img.height, v.rotation, w, h)
                        out += PersonFollow.Frame(t, d.detect(pic), extra = sampler.extra)
                        onProgress(((t - lo) / (hi - lo).coerceAtLeast(1e-3)).toFloat().coerceIn(0f, 1f))
                    }
                }
            }
        } finally {
            v.ex.release()
        }
        return out
    }

    fun cancel() { job?.cancel(); job = null; looking = false; progress = null }

    /** The sheet closed: what was being chosen is let go (the clip's track stays, for the next time). */
    fun close() { cancel(); choice = null; message = null; blocked = null }

    /** The following stopped by [leave] (its message says why). */
    private var left: kotlinx.coroutines.Job? = null

    /**
     * The project is being left: what is being looked for or followed stops, and the choice and the followed persons
     * go – they are of this project's clip numbers, and a Follow pressed in the next project used this one's choice.
     */
    fun leave() {
        val running = job?.isActive == true && progress != null
        if (running) left = job
        close()
        tracks.clear()
    }

    /** For tests and previews: a choice as if it had been looked for. */
    internal fun show(c: Choice?, pick: Int = 0) { choice = c; chosen = pick; looking = false; progress = null; message = null; blocked = null }
}

/** The sheet: the picture with the persons framed, which one is followed, and the button that follows them. */
@Composable
internal fun FollowPersonSheet(state: EditorState, controller: ProjectController, clipId: Long, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(clipId) { state.playing = false; FollowPerson.look(ctx, controller, clipId, state.playhead) }
    // the followed person's frame goes along as the film plays or is scrubbed: the clip's picture at the playhead, a
    // few times a second
    var moving by androidx.compose.runtime.remember { mutableStateOf<Pair<ImageBitmap, PersonBox?>?>(null) }
    val track = FollowPerson.tracks[clipId]
    val step = (state.playhead * 5f).roundToInt()
    LaunchedEffect(clipId, track, step) {
        if (track == null) { moving = null; return@LaunchedEffect }
        val c = controller.find(clipId)?.first ?: return@LaunchedEffect
        val uri = controller.uriOf(c.item) ?: return@LaunchedEffect
        if (state.playhead < c.start - 0.05f || state.playhead > c.start + c.duration + 0.05f) { moving = null; return@LaunchedEffect }
        val at = c.sourceAt(state.playhead.toDouble())
        val got = Frames.loadTimed(ctx, Proxies.videoUri(uri), at, exact = false, lo = c.sourceIn, hi = c.sourceIn + c.duration * abs(c.speed)) ?: return@LaunchedEffect
        moving = got.second to PersonFollow.at(track, got.first)
    }
    val review = FollowPerson.progress == null && !FollowPerson.looking &&
        (FollowPerson.message != null || FollowPerson.choice?.boxes?.isEmpty() == true)
    DockSheet("followPersonSheet", { FollowPerson.close(); onDismiss() }, canClose = { FollowPerson.progress == null },
        low = review, placement = if (review) Placement(state, PanelTask.FOLLOW, clipId = clipId) else null) { close ->
        SheetHeader(stringResource(R.string.followperson_title)) { close() }
        val ch = FollowPerson.choice?.takeIf { it.clip == clipId }
        val shownMoving = moving?.takeIf { FollowPerson.progress == null && track != null && FollowPerson.message != null }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            PersonPicker(
                picture = shownMoving?.first ?: ch?.picture,
                boxes = if (shownMoving != null) listOfNotNull(shownMoving.second) else ch?.boxes.orEmpty(),
                chosen = if (shownMoving != null) 0 else FollowPerson.chosen,
                followed = shownMoving != null,
                looking = FollowPerson.looking, progress = FollowPerson.progress, message = FollowPerson.message,
                onPick = { FollowPerson.chosen = it },
                onFollow = { state.playing = false; FollowPerson.follow(ctx, controller) },
                onCancel = { FollowPerson.cancel() },
                onLookAgain = { state.playing = false; FollowPerson.tracks.remove(clipId); FollowPerson.look(ctx, controller, clipId, state.playhead) },
                // (also when the clip is made a freeze frame with the sheet open)
                blocked = FollowPerson.blocked ?: controller.find(clipId)?.first?.let { AnalysisGuard.reframeBlocked(it.hold) }?.takeIf { FollowPerson.progress == null },
            )
        }
    }
}

/**
 * The picture with a frame around each person: the followed one in the accent with "Followed", the others dashed
 * with "Tap to follow" – a tap on a frame chooses that person. [followed]: the clip has been followed (the one frame
 * shown is where the person is at the playhead). Under it what is going on, and the button. [blocked]: why the clip
 * can't be followed (a freeze frame) – shown alone: "No person found … move the playhead" stood above it.
 */
@Composable
internal fun PersonPicker(
    picture: ImageBitmap?, boxes: List<PersonBox>, chosen: Int, followed: Boolean, looking: Boolean, progress: Float?, message: String?,
    onPick: (Int) -> Unit, onFollow: () -> Unit, onCancel: () -> Unit, onLookAgain: () -> Unit,
    blocked: String? = null,
) {
    val haptics = rememberHaptics()
    val busy = progress != null
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // (refused – a freeze frame: the reason alone, with nothing to look for or follow)
        if (blocked != null) {
            Text(blocked, color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.testTag("followPerson:hint"))
            return@Column
        }
        // what to do, in a line above the picture
        Text(
            when {
                looking -> stringResource(R.string.followperson_looking)
                busy -> stringResource(R.string.followperson_working)
                followed -> stringResource(R.string.followperson_follows)
                boxes.isEmpty() -> stringResource(R.string.followperson_nobody)
                boxes.size == 1 -> stringResource(R.string.followperson_one)
                else -> stringResource(R.string.followperson_choose)
            },
            color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.testTag("followPerson:hint"),
        )
        if (picture != null) BoxWithConstraints(
            Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black).testTag("followPerson:picture"),
            contentAlignment = Alignment.Center,
        ) {
            val density = LocalDensity.current
            // the picture fitted in the box: its place and size in px
            val bw = with(density) { maxWidth.toPx() }; val bh = with(density) { maxHeight.toPx() }
            val k = minOf(bw / picture.width, bh / picture.height)
            val pw = picture.width * k; val ph = picture.height * k
            val px = (bw - pw) / 2; val py = (bh - ph) / 2
            Canvas(Modifier.fillMaxSize()) {
                drawImage(picture, dstOffset = IntOffset(px.roundToInt(), py.roundToInt()), dstSize = IntSize(pw.roundToInt(), ph.roundToInt()))
                boxes.forEachIndexed { i, b ->
                    val o = Offset(px + b.l * pw, py + b.t * ph)
                    val s = Size(b.w * pw, b.h * ph)
                    val r = CornerRadius(6.dp.toPx())
                    if (i == chosen) {
                        drawRoundRect(K.Primary.copy(alpha = 0.16f), o, s, r)
                        drawRoundRect(Color.Black.copy(alpha = 0.5f), o, s, r, style = Stroke(5.dp.toPx()))
                        drawRoundRect(K.Primary, o, s, r, style = Stroke(3.dp.toPx()))
                    } else {
                        drawRoundRect(Color.Black.copy(alpha = 0.5f), o, s, r, style = Stroke(4.dp.toPx()))
                        drawRoundRect(Color.White, o, s, r, style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))))
                    }
                }
            }
            // each frame can be tapped (at least 48 dp, whatever the person's size) and is named for a screen reader
            boxes.forEachIndexed { i, b ->
                val on = i == chosen
                val label = stringResource(if (on) R.string.followperson_person_followed else R.string.followperson_person_tap, i + 1, boxes.size)
                val w = with(density) { (b.w * pw).toDp() }.coerceAtLeast(48.dp); val h = with(density) { (b.h * ph).toDp() }.coerceAtLeast(48.dp)
                Box(
                    Modifier.align(Alignment.TopStart)
                        .offset { IntOffset((px + b.cx * pw - w.toPx() / 2).roundToInt(), (py + b.cy * ph - h.toPx() / 2).roundToInt()) }
                        .size(w, h)
                        .then(if (followed || busy) Modifier else Modifier.clickable(onClickLabel = label, role = Role.Button) { haptics.press(); onPick(i) })
                        .semantics { contentDescription = label; selected = on; role = Role.Button }
                        .testTag("followPerson:box:$i"),
                )
                // the frame's own words, on a chip at its top (inside the picture)
                val chip = if (on) stringResource(R.string.followperson_followed) else stringResource(R.string.followperson_tap)
                Text(
                    chip, color = if (on) K.OnPrimary else Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    modifier = Modifier.align(Alignment.TopStart)
                        .offset { IntOffset((px + b.l * pw).roundToInt().coerceAtLeast(0), (py + b.t * ph - 20.dp.toPx()).roundToInt().coerceAtLeast(0)) }
                        .clip(RoundedCornerShape(6.dp)).background(if (on) K.Primary else Color.Black.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp)
                        .testTag("followPerson:chip:$i"),
                )
            }
        }
        if (progress != null) androidx.compose.material3.LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth(), color = K.Primary)
        message?.let { Text(it, color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.testTag("followPerson:msg")) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                busy -> PillButton(stringResource(R.string.colortools_cancel), onCancel, Modifier.testTag("followPerson:cancel"), icon = Ic.Close, filled = false)
                followed || boxes.isEmpty() -> PillButton(stringResource(R.string.followperson_again), onLookAgain, Modifier.testTag("followPerson:again"), icon = Ic.Person, filled = false, enabled = !looking)
                else -> {
                    PillButton(stringResource(R.string.followperson_go), { haptics.confirm(); onFollow() }, Modifier.testTag("followPerson:go"), icon = Ic.Person, on = true, enabled = !looking)
                    PillButton(stringResource(R.string.followperson_again), onLookAgain, Modifier.testTag("followPerson:again"), filled = false, enabled = !looking)
                }
            }
        }
        Text(stringResource(R.string.followperson_note), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp)
    }
}
