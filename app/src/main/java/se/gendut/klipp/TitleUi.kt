package se.gendut.klipp

import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.Placement
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TitleAnim
import se.gendut.klipp.engine.TitleArt
import se.gendut.klipp.engine.inArt
import androidx.compose.ui.graphics.asAndroidBitmap
import se.gendut.klipp.engine.TitleLook
import se.gendut.klipp.engine.TitlePlate
import se.gendut.klipp.engine.TitleShadow
import se.gendut.klipp.engine.TitleTemplate
import se.gendut.klipp.engine.placementOf
import kotlin.math.roundToInt

/**
 * Draws an image placed the way Media3 places an overlay: the point (ovX, ovY) in the image lands on
 * (bgX, bgY) in the frame, scaled and rotated around it. [frameW]×[frameH] = the program frame's size in pixels;
 * the image is drawn at the same scale.
 */
fun DrawScope.drawPlaced(img: ImageBitmap, p0: Placement, frameW: Int, frameH: Int, blendMode: androidx.compose.ui.graphics.BlendMode = androidx.compose.ui.graphics.BlendMode.SrcOver) {
    if (p0.alpha < 0.003f) return
    // a title drawn larger than the frame (its text goes past it): placed by that region
    val p = p0.inArt(se.gendut.klipp.engine.TitleArt.regionOf(img.asAndroidBitmap()))
    val k = size.width / frameW
    val ow = img.width * k
    val oh = img.height * k
    val bx = (p.bgX + 1f) / 2f * size.width
    val by = (1f - p.bgY) / 2f * size.height
    val ox = (p.ovX + 1f) / 2f * ow
    val oy = (1f - p.ovY) / 2f * oh
    translate(bx, by) {
        // Media3 rotates counterclockwise, Compose clockwise
        rotate(-p.rotation, Offset.Zero) {
            scale(p.scale, p.scale, Offset.Zero) {
                translate(-ox, -oy) {
                    drawImage(img, dstSize = IntSize(ow.roundToInt().coerceAtLeast(1), oh.roundToInt().coerceAtLeast(1)), dstOffset = IntOffset.Zero, alpha = p.alpha.coerceIn(0f, 1f), blendMode = blendMode)
                }
            }
        }
    }
}

/** Draws a pinned title's image [bmp] through [m] (its pixels → frame pixels, see pinArtOf) into a [frameW]-wide frame. */
fun DrawScope.drawPinned(bmp: android.graphics.Bitmap, m: android.graphics.Matrix, frameW: Int, alpha: Float) {
    if (alpha < 0.003f) return
    val total = android.graphics.Matrix(m).apply { postScale(size.width / frameW, size.width / frameW) }
    val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt() }
    drawContext.canvas.nativeCanvas.drawBitmap(bmp, total, paint)
}

/** A small mock picture behind the title preview (sky, mountains, sun – as in the design mockup). */
private fun DrawScope.scene() {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(Color(0xFF2B3A55), Color(0xFF8C6A5C))))
    drawCircle(Color(0xFFFFC98A), h * 0.12f, Offset(w * 0.76f, h * 0.3f))
    val m = Path().apply {
        moveTo(0f, h * 0.72f); lineTo(w * 0.22f, h * 0.5f); lineTo(w * 0.38f, h * 0.63f); lineTo(w * 0.6f, h * 0.38f)
        lineTo(w * 0.82f, h * 0.6f); lineTo(w, h * 0.47f); lineTo(w, h); lineTo(0f, h); close()
    }
    drawPath(m, Color(0xFF233046))
}

fun sampleText(t: TitleTemplate): String = when (t) {
    TitleTemplate.LOWER_THIRD -> Str.t(R.string.titleui_sample_lower_third)
    TitleTemplate.CHAPTER -> Str.t(R.string.titleui_sample_chapter)
    TitleTemplate.ROLL -> Str.t(R.string.titleui_sample_roll)
    TitleTemplate.FREE -> Str.t(R.string.titleui_title)
}

fun sizeFor(t: TitleTemplate, h: Int): Double = h * when (t) {
    TitleTemplate.LOWER_THIRD -> 0.062; TitleTemplate.CHAPTER -> 0.085; TitleTemplate.ROLL -> 0.05; TitleTemplate.FREE -> 0.09
}

/** The engine's largest title size (its graphic_text `size` range is 1–2000). */
const val TITLE_SIZE_ENGINE_MAX = 2000f

/**
 * The size slider's top: as tall as the picture (at least 400 px, the old top) – a word can fill the frame – but no
 * more than the engine takes (a 4K frame: 2000 of 2160 px).
 */
fun titleSizeMax(seqH: Int): Float = seqH.toFloat().coerceIn(400f, TITLE_SIZE_ENGINE_MAX)

/** The title as it enters the frame – plays in a loop. */
@Composable
fun TitlePreview(look: TitleLook, text: String, modifier: Modifier = Modifier, color: Int = 0xFFFFFF, playing: Boolean = true, replayKey: Any? = null) {
    val fw = 640
    val fh = 360
    val snap = remember(look, text, color) {
        TextSnap(text.ifBlank { sampleText(look.template) }, sizeFor(look.template, fh), null, null,
            listOf(((color shr 16) and 255) / 255f, ((color shr 8) and 255) / 255f, (color and 255) / 255f, 1f), look.encode())
    }
    val img = remember(snap) { runCatching { TitleArt.drawRegion(snap, fw, fh).asImageBitmap() }.getOrNull() }
    val dur = if (look.template == TitleTemplate.ROLL) 6.0 else 3.0
    var t by remember { mutableFloatStateOf(if (playing) 0f else 1.2f) }
    // the loop only plays while the box is visible on screen (not when the panel is scrolled away or on the
    // neighboring page) and no speech recognition is running – otherwise it redraws every frame for nothing
    var onScreen by remember { mutableStateOf(true) }
    val busy = se.gendut.klipp.engine.AutoCaptions.running
    val animate = playing && onScreen && !busy
    LaunchedEffect(animate, look, replayKey) {
        if (!animate) { t = 1.2f; return@LaunchedEffect }
        t = 0f
        var last = -1L
        while (true) {
            withFrameNanos { now ->
                if (last > 0) t += (now - last) / 1e9f
                last = now
            }
            if (t > dur + 0.5f) { t = 0f; delay(200) }
        }
    }
    val view = androidx.compose.ui.platform.LocalView.current
    Canvas(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)).onGloballyPositioned { c ->
        val r = c.boundsInWindow()
        val vis = r.width > 0f && r.height > 0f && r.bottom > 0f && r.top < view.height && r.right > 0f && r.left < view.width
        if (vis != onScreen) onScreen = vis
    }) {
        scene()
        // the time is read in the draw phase: the box is redrawn every frame without recomposing anything
        val now = t
        val tt = now.toDouble().coerceAtMost(dur - 0.001)
        if (img != null && now <= dur) drawPlaced(img, placementOf(OverlayItem(0.0, dur, Overlay.Title(snap)), tt, fw, fh), fw, fh)
    }
}

private val TitleTemplate.desc: Int get() = when (this) {
    TitleTemplate.LOWER_THIRD -> R.string.titleui_tpl_desc_lower_third
    TitleTemplate.CHAPTER -> R.string.titleui_tpl_desc_chapter
    TitleTemplate.ROLL -> R.string.titleui_tpl_desc_roll
    TitleTemplate.FREE -> R.string.titleui_tpl_desc_free
}

/**
 * The look a new title gets: free text has no shadow (stored explicitly – a title saved without one keeps the template's
 * own shadow, so titles already made don't change). No plate or outline either: free text's own are off.
 */
internal fun newTitleLook(t: TitleTemplate, anim: TitleAnim): TitleLook =
    TitleLook(t, anim, shadow = if (t == TitleTemplate.FREE) se.gendut.klipp.engine.TitleShadow.OFF else null)

/** A template as a tile: a still of it and its name; selected = the accent. */
@Composable
private fun TemplateRow(t: TitleTemplate, anim: TitleAnim, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (selected) K.Primary else K.Surface, label = "tb")
    Column(
        modifier.pressPop(src, 0.97f)
            .clip(RoundedCornerShape(16.dp)).background(bg)
            .clickable(interactionSource = src, indication = null, onClick = onClick)
            .padding(6.dp)
            .testTag("mall:${t.key}"),
    ) {
        // a still – only the big preview above plays
        TitlePreview(newTitleLook(t, anim), "", Modifier.fillMaxWidth(), playing = false)
        Text(t.label, color = if (selected) K.OnPrimary else K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
        Text(stringResource(t.desc), color = if (selected) K.OnPrimary.copy(alpha = 0.8f) else K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1, modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
    }
}

/** The two visible fields edit only their own lines. The renderer also uses the rest,
 * for instance when changing from free text to a lower third. */
private fun List<String>.withLine(i: Int, text: String): List<String> =
    if (i == 1 && text.isEmpty() && size <= 2) take(1)
    else List(maxOf(size, i + 1)) { if (it == i) text else getOrElse(it) { "" } }

/** Text fields for the title's lines, by template. */
@Composable
private fun TitleFields(template: TitleTemplate, lines: List<String>, placeholders: List<String> = emptyList(), onChange: (List<String>) -> Unit) {
    fun at(i: Int) = lines.getOrElse(i) { "" }
    fun ph(i: Int) = placeholders.getOrNull(i)
    when (template) {
        TitleTemplate.LOWER_THIRD, TitleTemplate.CHAPTER -> {
            val name = template == TitleTemplate.LOWER_THIRD
            TextInput(stringResource(if (name) R.string.titleui_field_name else R.string.titleui_field_heading), at(0), Modifier.testTag("titleField:0"), placeholder = ph(0)) { onChange(lines.withLine(0, it)) }
            TextInput(stringResource(if (name) R.string.titleui_field_role else R.string.titleui_field_sub), at(1), Modifier.testTag("titleField:1"), placeholder = ph(1)) { onChange(lines.withLine(1, it)) }
        }
        TitleTemplate.ROLL, TitleTemplate.FREE -> {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth()) {
                Text(stringResource(if (template == TitleTemplate.ROLL) R.string.titleui_field_lines else R.string.titleui_field_text), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.width(64.dp).padding(top = 12.dp))
                BasicTextField(
                    value = lines.joinToString("\n"),
                    onValueChange = { onChange(it.split('\n')) },
                    textStyle = TextStyle(color = K.OnSurface, fontSize = 15.sp, fontFamily = Type.Plain),
                    cursorBrush = SolidColor(K.Primary),
                    modifier = Modifier.weight(1f).height(if (template == TitleTemplate.ROLL) 140.dp else 72.dp)
                        .clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh).padding(horizontal = 14.dp, vertical = 12.dp).testTag("titleField:0"),
                    decorationBox = { inner ->
                        Box {
                            if (lines.joinToString("").isEmpty() && placeholders.isNotEmpty()) Text(placeholders.joinToString("\n"), color = K.OnSurfaceVar.copy(alpha = 0.6f), fontSize = 15.sp)
                            inner()
                        }
                    },
                )
            }
            if (template == TitleTemplate.ROLL) Text(
                stringResource(R.string.titleui_roll_hint),
                color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }
}

@Composable
private fun AnimChips(template: TitleTemplate, anim: TitleAnim, onPick: (TitleAnim) -> Unit) {
    if (template == TitleTemplate.ROLL) return
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (a in TitleAnim.entries) {
            SpringChip(a.label, anim == a, { onPick(a) }, Modifier.testTag("anim:${a.key}"))
        }
    }
}

/** What a title being made shows: what was typed, else the template's example. */
internal fun TitleDraft.shownText(): String = lines.joinToString("\n").trim('\n').ifBlank { sampleText(template) }

/**
 * A new title (Add › Title), in the order it is made: the text first, then how it looks, then how it comes in – with a
 * preview on top that shows what is typed. Changing the look keeps the text. The add button is below, always in view
 * ([TitleAddButton]).
 */
@Composable
internal fun TitleNew(state: EditorState, timing: Boolean = false) {
    val haptics = rememberHaptics()
    val d = state.titleDraft
    var replay by remember { mutableStateOf(0) }
    if (!timing) Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        TitlePreview(newTitleLook(d.template, d.anim), d.shownText(), Modifier.fillMaxWidth(), replayKey = replay)
    }
    SectionLabel(stringResource(R.string.titleui_step_text))
    TitleFields(d.template, d.lines, placeholders = sampleText(d.template).split('\n')) { d.lines = it }
    SectionLabel(stringResource(R.string.titleui_step_look))
    // (free text first: it is what a new title starts as)
    for (pair in TitleTemplate.entries.sortedBy { it != TitleTemplate.FREE }.chunked(2)) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (t in pair) TemplateRow(t, d.anim, d.template == t, Modifier.weight(1f)) {
            // (the text stays: only the look changes)
            haptics.confirm(); d.template = t; replay++
        }
    }
    if (d.template != TitleTemplate.ROLL) {
        SectionLabel(stringResource(R.string.titleui_step_entrance))
        AnimChips(d.template, d.anim) { d.anim = it; replay++; haptics.tick() }
    }
}

/** A touch started on the previous film must not be handed to the new film's buttons. */
@Composable
private fun TitleProjectScope(state: EditorState, backend: PropsBackend?, content: @Composable (() -> Boolean) -> Unit) {
    val controller = backend as? se.gendut.klipp.engine.ProjectController
    val epoch = controller?.snapshotEpoch
    key(controller, epoch) {
        content {
            controller == null || (state.props === controller && controller.projectEpoch == epoch && controller.switching == 0)
        }
    }
}

@Composable
internal fun TitleAddAction(state: EditorState, backend: PropsBackend, simple: Boolean, onDone: () -> Unit,
    button: @Composable (() -> Unit) -> Unit,
) {
    TitleProjectScope(state, backend) { current ->
        val haptics = rememberHaptics()
        val panel = androidx.compose.runtime.rememberCoroutineScope()
        button add@{
            if (!current()) return@add
            haptics.confirm()
            val d = state.titleDraft
            val lines = d.lines
            val at = state.playhead
            val length = if (simple) d.simpleLength else null
            val span = length?.span(state, at)
            val text = if (simple) lines.joinToString("\n").trim('\n').ifBlank { Str.t(R.string.titleui_title) } else d.shownText()
            fun draftLook() = if (simple) d.simpleStyle.look else newTitleLook(d.template, d.anim)
            val look = draftLook()
            backend.addTitle(text, span?.first ?: at, look.encode(), span?.second) {
                // The engine can finish after the next draft has already been started.
                if (panel.isActive && current() && d.lines == lines && look == draftLook() &&
                    (length == null || length == d.simpleLength)) {
                    d.lines = emptyList()
                    onDone()
                }
            }
        }
    }
}

/** Add the title being made at the playhead – below the sheet's content, always in view. */
@Composable
internal fun TitleAddButton(state: EditorState, backend: PropsBackend, onEdit: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(K.Surface).padding(horizontal = 16.dp, vertical = 8.dp)) {
        TitleAddAction(state, backend, simple = false, onDone = onEdit) { add ->
            AddAtPlayhead(state, Modifier.fillMaxWidth().testTag("title:add"), onClick = add)
        }
    }
}

/** The titles already on the timeline: a row opens the title's properties. */
@Composable
internal fun TitlesOnTimeline(state: EditorState, onEdit: () -> Unit) {
    TitleProjectScope(state, state.props) { current ->
        val haptics = rememberHaptics()
        val titles = state.clips.filter { it.kind == ClipKind.TITLE }.sortedBy { it.start }
        for (t in titles) key(t.id) {
            ListRow(formatTc(t.start), t.name, "title:row:${t.id}") {
                if (!current()) return@ListRow
                val title = state.clipsById[t.id]?.takeIf { it.kind == ClipKind.TITLE } ?: return@ListRow
                haptics.tick()
                state.playing = false
                state.playhead = title.start
                state.selected = title.id
                state.inspectGroup = 0
                state.inspecting = true
                onEdit()
            }
        }
    }
}

/** The title sheet's two tabs: a new title, and (when there are any) the titles on the timeline. */
@Composable
internal fun TitleTabs(state: EditorState, tab: Int, onTab: (Int) -> Unit) {
    val n = state.clips.count { it.kind == ClipKind.TITLE }
    if (n == 0) return
    ToolTabs(listOf(
        ToolTab(stringResource(R.string.titleui_tab_new), Ic.Plus, "titleTab:new"),
        ToolTab(stringResource(R.string.titleui_tab_on_timeline, n), Ic.Layers, "titleTab:list"),
    ), tab, onTab, Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
}

/** Add › Title's content in one column (the sheet itself puts the tabs on top and the button at the bottom). */
@Composable
internal fun TitlesTab(state: EditorState, backend: PropsBackend, onEdit: () -> Unit) {
    var tab by remember { mutableStateOf(0) }
    TitleTabs(state, tab) { tab = it }
    if (tab == 0 || state.clips.none { it.kind == ClipKind.TITLE }) {
        TitleNew(state)
        TitleAddButton(state, backend, onEdit)
    } else TitlesOnTimeline(state, onEdit)
}

/** The captions sheet's parts: those in the project, written by hand, made from the speech, the style, and caption files (in and out). */
enum class CaptionsPart { EXISTING, WRITE, SPEECH, STYLE, FILE }

@Composable
internal fun CaptionTabs(state: EditorState, part: CaptionsPart, onPart: (CaptionsPart) -> Unit) {
    ToolTabs(listOf(
        ToolTab(stringResource(R.string.titleui_caps_existing, state.captions.size), Ic.Subs, "capsPart:existing"),
        ToolTab(stringResource(R.string.titleui_caps_write), Ic.Pencil, "capsPart:write"),
        ToolTab(stringResource(R.string.titleui_caps_from_speech), Ic.Mic, "capsPart:speech"),
        ToolTab(stringResource(R.string.captionstyle_title), Ic.Text, "capsPart:style"),
        ToolTab(stringResource(R.string.titleui_caps_file), Ic.File, "capsPart:file"),
    ), part.ordinal, { onPart(CaptionsPart.entries[it]) }, Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
}

/** The first part shown: the captions in the project when there are any, else making them from the speech. */
internal fun firstCaptionsPart(state: EditorState) = if (state.captions.isNotEmpty()) CaptionsPart.EXISTING else CaptionsPart.SPEECH

/** One part of the captions sheet. */
@Composable
internal fun CaptionsPartContent(state: EditorState, backend: PropsBackend, part: CaptionsPart, onPart: (CaptionsPart) -> Unit, onEdit: () -> Unit) {
    when (part) {
        CaptionsPart.SPEECH -> {
            (backend as? se.gendut.klipp.engine.ProjectController)?.let { controller ->
                key(controller, controller.snapshotEpoch) { AutoCaptionsCard(state, controller) }
            }
                ?: Text(stringResource(R.string.titleui_caps_speech_needs_project), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            CaptionReviewRow(state, backend, CaptionsPart.SPEECH, onEdit)
            // made: the captions are shown (the generation ends with them on the timeline) – also when they replaced as
            // many or fewer, which the report of a new run tells. Compared once the run is over: the captions can be on
            // the timeline a moment before it is
            val n = state.captions.size
            val running = se.gendut.klipp.engine.AutoCaptions.running
            val report = se.gendut.klipp.engine.AutoCaptions.report
            var before by remember { mutableStateOf(n) }
            var seen by remember { mutableStateOf(report, androidx.compose.runtime.referentialEqualityPolicy()) }
            LaunchedEffect(n, running, report) {
                if (running) return@LaunchedEffect
                if (n > before || (n > 0 && report != null && report !== seen)) onPart(CaptionsPart.EXISTING)
                before = n
                seen = report
            }
        }
        CaptionsPart.WRITE -> CaptionsWrite(state, backend)
        CaptionsPart.EXISTING -> {
            CaptionReviewRow(state, backend, CaptionsPart.EXISTING, onEdit)
            CaptionsExisting(state, backend, onPart, onEdit) { onPart(CaptionsPart.STYLE) }
        }
        CaptionsPart.STYLE -> CaptionsStylePart(state, backend, onPart)
        CaptionsPart.FILE -> CaptionsFile(state, backend, onPart)
    }
}

/** The captions sheet's content in one column (the sheet itself puts the tabs on top and the add button at the bottom). */
@Composable
internal fun CaptionsTab(state: EditorState, backend: PropsBackend, onEdit: () -> Unit) {
    var part by remember { mutableStateOf(firstCaptionsPart(state)) }
    CaptionTabs(state, part) { part = it }
    CaptionsPartContent(state, backend, part, { part = it }, onEdit)
    if (part == CaptionsPart.WRITE) CaptionWriteButton(state, backend)
}

/**
 * Write captions by hand: type a line, add it at the playhead – the playhead then goes to its end, so the next line
 * follows on.
 */
@Composable
internal fun CaptionsWrite(state: EditorState, backend: PropsBackend) {
    val haptics = rememberHaptics()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    BasicTextField(
        value = state.captionDraft, onValueChange = { state.captionDraft = it },
        textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().height(96.dp).clip(RoundedCornerShape(14.dp))
            .background(K.SurfaceHigh).padding(14.dp).testTag("captionWriteText"),
        decorationBox = { inner ->
            Box {
                if (state.captionDraft.isEmpty()) Text(stringResource(R.string.titleui_caps_write_placeholder), color = K.OnSurfaceVar.copy(alpha = 0.6f), fontSize = 16.sp)
                inner()
            }
        },
    )
    Text(stringResource(R.string.titleui_caps_write_hint, shortSeconds(AppPrefs.captionSeconds(ctx).toDouble())), color = K.OnSurfaceVar, fontSize = 13.sp,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    // which track the line goes to – always said (a new one is made, with a name of its own, when there is none)
    val tracks = backend.captionTracks
    CaptionTrackPicker(state, backend, tracks, captionEditTrack(state, tracks), stringResource(R.string.captiontracks_target))
}

/** Add the line being written at the playhead – below the sheet's content, always in view. */
@Composable
internal fun CaptionWriteButton(state: EditorState, backend: PropsBackend) {
    val haptics = rememberHaptics()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val tracks = backend.captionTracks
    val target = captionEditTrack(state, tracks)
    // where the line goes: at the playhead, as long as set, shortened to end where the next caption on the track starts
    val places = captionPlaces(state.captions, target, state.playhead, AppPrefs.captionSeconds(ctx))
    val slot = places.here
    val save = { at: CaptionSlot ->
        haptics.confirm()
        // the next line follows on: the playhead to this one's end, the field empty again
        saveCaptionLine(state, backend, at, target) { id, _ -> state.captions.firstOrNull { it.id == id }?.let { state.playhead = it.end } }
    }
    Column(Modifier.fillMaxWidth().background(K.Surface).padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(
            when (slot.problem) {
                null -> stringResource(R.string.titleui_caps_write_slot, formatTc(slot.start), formatTc(slot.end))
                CaptionSlotProblem.INSIDE_CAPTION -> stringResource(R.string.titleui_caps_write_inside)
                CaptionSlotProblem.NO_ROOM -> stringResource(R.string.titleui_caps_write_no_room)
            },
            color = if (slot.ok) K.OnSurfaceVar else K.Error, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp).testTag("captionWriteSlot"),
        )
        // no room at the playhead: the free places right before and after what is in the way
        if (!slot.ok && state.captionDraft.isNotBlank()) PlaceChoices(places, save)
        AddAtPlayhead(state, Modifier.fillMaxWidth().testTag("captionWriteAdd"), enabled = state.captionDraft.isNotBlank() && slot.ok) { save(slot) }
    }
}

/** Its own recomposition scope: only the button follows the playhead, not the whole panel. */
@Composable
private fun AddAtPlayhead(state: EditorState, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    BigButton(stringResource(R.string.titleui_add_at, formatTc(state.playhead)), onClick, color = K.Primary, textColor = K.OnPrimary, modifier = modifier, enabled = enabled)
}

/** The title's part of Properties: template, animation, text, size and color – changes show in the picture immediately. */
@Composable
fun TitleSection(state: EditorState, p: ClipProps, backend: PropsBackend, tab: Int) {
    val controller = backend as? se.gendut.klipp.engine.ProjectController
    val epoch = controller?.snapshotEpoch
    key(backend, epoch, p.id) { TitleContent(state, p, backend, tab, controller, epoch) }
}

@Composable
private fun TitleContent(
    state: EditorState, p: ClipProps, backend: PropsBackend, tab: Int,
    controller: se.gendut.klipp.engine.ProjectController?, epoch: Long?,
) {
    fun same() = controller?.projectEpoch == epoch
    fun editable() = same() && (controller?.switching ?: 0) == 0
    val look = TitleLook.parse(p.titleLook)
    fun preview(change: (ClipProps) -> ClipProps) {
        if (editable()) state.setLive(change(state.live?.takeIf { it.id == p.id } ?: p))
    }
    val live: (TitleLook) -> Unit = { l -> preview { it.copy(titleLook = l.encode()) } }
    val commit: ((TitleLook) -> TitleLook) -> Unit = { change ->
        if (editable()) {
            if (controller != null) controller.editTitleLook(p.id, change)
            else backend.setTitle(p.id, look = change(look).encode())
            state.endLiveSoon()
        }
    }
    var lines by remember(p.id) { mutableStateOf((p.title ?: "").split('\n')) }
    // text that has been typed but not yet sent to the engine
    val pending = remember(p.id) { mutableStateOf<String?>(null) }
    // (the typing on this title in this panel: its saves make one undo step together)
    val typing = remember { Any() }
    fun flush(text: String) {
        if (controller != null) controller.flushTitle(typing)
        else backend.setTitle(p.id, text = text, session = typing)
        pending.value = null
    }
    // undo etc. from outside: follow the engine's text when nothing of our own is pending
    LaunchedEffect(p.id, p.title) {
        if (pending.value == null && lines.joinToString("\n") != (p.title ?: "")) lines = (p.title ?: "").split('\n')
    }
    // live in the picture while typing; the engine gets the text once typing pauses for a moment
    LaunchedEffect(pending.value) {
        val text = pending.value ?: return@LaunchedEffect
        delay(600)
        flush(text)
        if (same()) state.endLiveSoon()
    }
    DisposableEffect(typing) {
        onDispose {
            pending.value?.let { flush(it) }
            if (same() && state.live?.id == p.id) state.live = null
        }
    }
    when (tab) {
        0 -> {
            PanelCard(Modifier.padding(top = 10.dp)) {
            TitleFields(look.template, lines) {
                if (!editable()) return@TitleFields
                lines = it
                val text = it.joinToString("\n")
                pending.value = if (text == p.title) null else text
                if (epoch != null) controller?.stageTitle(typing, p.id, epoch, pending.value)
                preview { it.copy(title = text) }
                if (pending.value == null) state.endLiveSoon()
            }
            }
        }
        1 -> {
            PanelCard(Modifier.padding(top = 10.dp)) {
            SectionLabel(stringResource(R.string.titleui_template))
            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (t in TitleTemplate.entries) SpringChip(t.label, look.template == t, { commit { it.copy(template = t) } })
            }
            }
            // the text's look: size, color, its own opacity, font, weight, spacing
            PanelCard(Modifier.padding(top = 10.dp)) {
            PropSlider(
                stringResource(R.string.titleui_size), p.textSize, 8f, titleSizeMax(p.seqH),
                // (reset: the size a new title gets – by the shorter side, or it ran off both sides of a portrait frame)
                se.gendut.klipp.engine.titleSize(look.template, p.seqW.toDouble(), p.seqH.toDouble()).roundToInt().toFloat(), { "%.0f px".format(it) }, "size", curve = 2f,
                onLive = { v -> preview { it.copy(textSize = v) } },
            ) { if (editable()) { backend.setTitle(p.id, size = it); state.endLiveSoon() } }
            SectionLabel(stringResource(R.string.titleui_text_color))
            ColorPicker(p.textColor and 0xFFFFFF, "titleColor",
                onLive = { c -> preview { it.copy(textColor = c) } },
            ) { c -> if (editable()) { backend.setTitle(p.id, color = c); state.endLiveSoon() } }
            // (simple mode: the template, size, color and font – the rest of the look stays as the template or advanced mode made it)
            if (state.simple) { TitleFontRow(look.font) { value -> commit { it.copy(font = value) } }; return@PanelCard }
            TitleTypography(look, live, commit)
            }
            if (state.simple) return
            if (look.template != TitleTemplate.ROLL) PanelCard(Modifier.padding(top = 10.dp)) { TitlePlateSection(look, live, commit) }
            PanelCard(Modifier.padding(top = 10.dp)) {
            Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionLabel(stringResource(R.string.captionui_outline)) }
                SpringChip(stringResource(if (look.stroke > 0f) R.string.titleui_on else R.string.titleui_off), look.stroke > 0f,
                    { commit { it.copy(stroke = if (it.stroke > 0f) 0f else 0.04f) } }, Modifier.testTag("title:stroke"))
            }
            if (look.stroke > 0f) {
                PropSlider(stringResource(R.string.titleui_width), look.stroke * 100f, 0.5f, 20f, 4f, { "%.1f".format(it) }, "titleStroke", lane = false,
                    onLive = { live(look.copy(stroke = it / 100f)) }) { value -> commit { it.copy(stroke = value / 100f) } }
                ColorPicker(look.strokeColor, "titleStrokeColor", onLive = { live(look.copy(strokeColor = it)) }) { value -> commit { it.copy(strokeColor = value) } }
            }
            }
            PanelCard(Modifier.padding(top = 10.dp)) { TitleShadowSection(look, live, commit) }
        }
        3 -> PanelCard(Modifier.padding(top = 10.dp)) {
            SectionLabel(stringResource(R.string.titleui_entrance))
            AnimChips(look.template, look.anim) { anim -> commit { it.copy(anim = anim) } }
            if (look.template == TitleTemplate.ROLL) Text(stringResource(R.string.titleui_roll_no_anim), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        }
        // (simple mode places the title by hand only: following and pinning are advanced mode's – a badge when set)
        2 -> if (!state.simple) LocalGradeState.current?.let { gs -> PanelCard(Modifier.padding(top = 10.dp)) { FollowSection(state, p, gs) }; PanelCard(Modifier.padding(top = 10.dp)) { PinSection(state, p, gs) } }
        else -> {}
    }
}

@Composable
private fun TitleTypography(look: TitleLook, live: (TitleLook) -> Unit, commit: ((TitleLook) -> TitleLook) -> Unit) {
    PropSlider(stringResource(R.string.titleui_text_opacity), look.opacity * 100f, 0f, 100f, 100f, { "%.0f %%".format(it) }, "titleOpacity", lane = false,
        onLive = { live(look.copy(opacity = it / 100f)) }) { value -> commit { it.copy(opacity = value / 100f) } }
    TitleFontRow(look.font) { value -> commit { it.copy(font = value) } }
    // bold, italic, all capitals
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SpringChip(stringResource(R.string.titleui_bold), look.bold, { commit { it.copy(bold = !it.bold) } }, Modifier.testTag("title:bold"))
        SpringChip(stringResource(R.string.titleui_italic), look.italic, { commit { it.copy(italic = !it.italic) } }, Modifier.testTag("title:italic"))
        SpringChip(stringResource(R.string.titleui_caps), look.caps, { commit { it.copy(caps = !it.caps) } }, Modifier.testTag("title:caps"))
    }
    PropSlider(stringResource(R.string.titleui_tracking), look.tracking * 100f, -10f, 60f, 0f, { "%.0f".format(it) }, "titleTracking", lane = false,
        onLive = { live(look.copy(tracking = it / 100f)) }) { value -> commit { it.copy(tracking = value / 100f) } }
    PropSlider(stringResource(R.string.titleui_leading), look.leading * 100f, 50f, 300f, 100f, { "%.0f %%".format(it) }, "titleLeading", lane = false,
        onLive = { live(look.copy(leading = it / 100f)) }) { value -> commit { it.copy(leading = value / 100f) } }
    if (look.template == TitleTemplate.FREE) Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((k, l) in listOf("l" to stringResource(R.string.captionui_left), "c" to stringResource(R.string.captionui_center), "r" to stringResource(R.string.captionui_right)))
            SpringChip(l, look.align == k, { commit { it.copy(align = k) } }, Modifier.testTag("title:align:$k"))
    }
}

/** The plate behind the text: on/off, color, opacity, corners, padding and the accent. */
@Composable
private fun TitlePlateSection(look: TitleLook, live: (TitleLook) -> Unit, commit: ((TitleLook) -> TitleLook) -> Unit) {
    val pl = look.plateOrDefault
    fun l(n: TitlePlate) = live(look.copy(plate = n))
    fun savePlate(change: (TitlePlate) -> TitlePlate) = commit { it.copy(plate = change(it.plateOrDefault)) }
    Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SectionLabel(stringResource(R.string.titleui_plate)) }
        SpringChip(stringResource(if (pl.on) R.string.titleui_on else R.string.titleui_off), pl.on, { savePlate { it.copy(on = !it.on) } }, Modifier.testTag("title:plate"))
    }
    if (pl.on) {
        PropSlider(stringResource(R.string.titleui_opacity), pl.opacity * 100f, 0f, 100f, TitlePlate.default(look.template).opacity * 100f, { "%.0f %%".format(it) }, "plateOpacity", lane = false,
            onLive = { l(pl.copy(opacity = it / 100f)) }) { value -> savePlate { it.copy(opacity = value / 100f) } }
        if (look.template != TitleTemplate.CHAPTER) {
            PropSlider(stringResource(R.string.titleui_corners), pl.radius * 100f, 0f, 100f, 16f, { "%.0f".format(it) }, "plateRadius", lane = false,
                onLive = { l(pl.copy(radius = it / 100f)) }) { value -> savePlate { it.copy(radius = value / 100f) } }
            PropSlider(stringResource(R.string.titleui_padding), pl.padding * 100f, 0f, 150f, 38f, { "%.0f".format(it) }, "platePadding", lane = false,
                onLive = { l(pl.copy(padding = it / 100f)) }) { value -> savePlate { it.copy(padding = value / 100f) } }
        }
        SectionLabel(stringResource(R.string.titleui_plate_color))
        ColorPicker(pl.color, "plateColor", onLive = { l(pl.copy(color = it)) }) { value -> savePlate { it.copy(color = value) } }
    }
    if (look.template == TitleTemplate.LOWER_THIRD || look.template == TitleTemplate.CHAPTER) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SectionLabel(stringResource(R.string.titleui_accent)) }
            SpringChip(stringResource(if (pl.accentOn) R.string.titleui_on else R.string.titleui_off), pl.accentOn, { savePlate { it.copy(accentOn = !it.accentOn) } }, Modifier.testTag("title:accent"))
        }
        if (pl.accentOn) ColorPicker(pl.accent, "accentColor", onLive = { l(pl.copy(accent = it)) }) { value -> savePlate { it.copy(accent = value) } }
    }
}

/** The drop shadow: on/off, color, opacity, angle, distance, softness and size – live in the picture while dragging. */
@Composable
private fun TitleShadowSection(look: TitleLook, live: (TitleLook) -> Unit, commit: ((TitleLook) -> TitleLook) -> Unit) {
    val sh = look.shadowOrDefault
    fun previewShadow(n: TitleShadow) = live(look.copy(shadow = n))
    fun saveShadow(change: (TitleShadow) -> TitleShadow) = commit { it.copy(shadow = change(it.shadowOrDefault)) }
    Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SectionLabel(stringResource(R.string.titleui_shadow)) }
        SpringChip(stringResource(if (sh.on) R.string.titleui_on else R.string.titleui_off), sh.on,
            { saveShadow { if (it.on) TitleShadow.OFF else TitleShadow() } },
            Modifier.testTag("title:shadow"))
    }
    if (!sh.on) return
    val d = TitleShadow()
    PropSlider(stringResource(R.string.titleui_opacity), sh.opacity * 100f, 0f, 100f, d.opacity * 100f, { "%.0f %%".format(it) }, "shOpacity", lane = false,
        onLive = { previewShadow(sh.copy(opacity = it / 100f)) }) { value -> saveShadow { it.copy(opacity = value / 100f) } }
    PropSlider(stringResource(R.string.titleui_angle), sh.angle, -180f, 180f, d.angle, { "%.0f°".format(it) }, "shAngle", lane = false,
        onLive = { previewShadow(sh.copy(angle = it)) }) { value -> saveShadow { it.copy(angle = value) } }
    PropSlider(stringResource(R.string.titleui_distance), sh.distance * 100f, 0f, 50f, d.distance * 100f, { "%.1f".format(it) }, "shDistance", lane = false,
        onLive = { previewShadow(sh.copy(distance = it / 100f)) }) { value -> saveShadow { it.copy(distance = value / 100f) } }
    PropSlider(stringResource(R.string.titleui_softness), sh.blur * 100f, 0f, 50f, d.blur * 100f, { "%.1f".format(it) }, "shBlur", lane = false,
        onLive = { previewShadow(sh.copy(blur = it / 100f)) }) { value -> saveShadow { it.copy(blur = value / 100f) } }
    PropSlider(stringResource(R.string.titleui_spread), sh.spread * 100f, 0f, 20f, 0f, { "%.1f".format(it) }, "shSpread", lane = false,
        onLive = { previewShadow(sh.copy(spread = it / 100f)) }) { value -> saveShadow { it.copy(spread = value / 100f) } }
    SectionLabel(stringResource(R.string.titleui_shadow_color))
    ColorPicker(sh.color, "shadowColor", onLive = { previewShadow(sh.copy(color = it)) }) { value -> saveShadow { it.copy(color = value) } }
}

@Composable
fun ListRow(time: String, text: String, tag: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).then(if (tag != null) Modifier.testTag(tag) else Modifier).padding(horizontal = 6.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(time, color = K.OnSurfaceVar, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 96.dp).padding(end = 10.dp))
        Text(text, color = K.OnSurface, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun CaptionAudioPicker(tracks: List<se.gendut.klipp.engine.TrackSnap>, track: Int, choose: (Int) -> Unit) {
    // which audio track the speech is on (the camera's sound, usually A1 – music or effects elsewhere don't become text)
    SectionLabel(stringResource(R.string.titleui_speech_from_track))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((i, t) in tracks.withIndex()) ToggleChip(if (t.clips.isEmpty()) stringResource(R.string.titleui_track_empty, i + 1) else "A${i + 1}", track == i, { choose(i) }, Modifier.testTag("asr:track$i"))
    }
}

@Composable
private fun CaptionDownload(
    model: se.gendut.klipp.engine.SpeechModel, partial: Boolean, haptics: Haptics, selected: () -> se.gendut.klipp.engine.SpeechModel,
) {
    val ac = se.gendut.klipp.engine.AutoCaptions
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val panel = androidx.compose.runtime.rememberCoroutineScope()
    PillButton(stringResource(if (partial) R.string.autocaps_model_resume else R.string.titleui_download_model, model.bytes / 1_000_000), {
        if (!panel.isActive || selected() != model || ac.running) return@PillButton
        haptics.confirm()
        ac.download(ctx, model)
    }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("asr:download"), icon = Ic.Download, filled = false)
}

/**
 * Auto captions: speech recognition on the phone (whisper.cpp, KB-Whisper for Swedish). Pick a language and an
 * audio track; the model is downloaded the first time. The result is a regular caption track that can be corrected: the
 * chosen one is filled (asked first when it has captions), or a new one is made when there is none.
 */
@Composable
private fun AutoCaptionsCard(state: EditorState, controller: se.gendut.klipp.engine.ProjectController) {
    val haptics = rememberHaptics()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val ac = se.gendut.klipp.engine.AutoCaptions
    var choice by remember { mutableStateOf(AutoCaptionChoice.load(ctx)) }
    val tracks = controller.snapshot.sequence?.audio.orEmpty()
    // the first audio track with clips (usually the camera audio on A1)
    var track by remember(tracks.size) { mutableStateOf(tracks.indexOfFirst { it.clips.isNotEmpty() }.coerceAtLeast(0)) }
    PanelCard(Modifier.padding(vertical = 6.dp), title = stringResource(R.string.titleui_auto_captions_title)) {
        Text(
            stringResource(R.string.titleui_auto_captions_info),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
        )
        val model = choice.model
        var deleted by remember { mutableStateOf(0) }
        val ready = remember(model, ac.modelRevision, ac.running, deleted) { se.gendut.klipp.engine.SpeechModels.ready(ctx, model) }
        val partial = remember(model, ac.modelRevision, ac.running, deleted) { hasPartial(ctx, model) }
        if (tracks.size > 1) CaptionAudioPicker(tracks, track) { track = it }
        val autoName = stringResource(R.string.transcribe_track_name)
        val captionTracks = controller.captionTracks
        val target = autoCaptionTarget(state, captionTracks)
        CaptionTrackPicker(state, controller, captionTracks, target, stringResource(R.string.captiontracks_target), madeName = autoName)
        AutoCaptionOptions(choice, ready, { choice = it; it.save(ctx) }) { CaptionModelFile(model, ready, partial) { deleted++ } }
        val p = ac.progress
        // the progress and the result are the last things in the sheet, and can lie below its edge (a model's note or a
        // third track row pushes the button to the bottom): they are scrolled into view – a run that had finished looked
        // as if nothing had happened
        val runShown = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
        val resultShown = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
        androidx.compose.runtime.LaunchedEffect(p != null, ac.message) {
            androidx.compose.runtime.withFrameNanos { }
            runCatching { if (p != null) runShown.bringIntoView() else if (ac.message != null) resultShown.bringIntoView() }
        }
        if (p != null) {
            Text(ac.phase, color = K.OnSurface, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
            androidx.compose.material3.LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp), color = K.Primary)
            SpeechCancelButton(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("asr:cancel").bringIntoViewRequester(runShown), haptics)
        } else if (!ready) key(model) {
            CaptionDownload(model, partial, haptics) { choice.model }
        } else key(model) {
            // a run replaces the lines on the track (edits included): asked before, about the track the run then gets
            var ask by remember { mutableStateOf<AutoReplace?>(null) }
            val panel = androidx.compose.runtime.rememberCoroutineScope()
            val epoch = controller.snapshotEpoch
            val project = state.captionWrite.project
            fun canStart() = controller.projectEpoch == epoch && controller.snapshotEpoch == epoch &&
                controller.switching == 0 && state.captionWrite.project == project && !ac.running
            fun acceptsTap() = panel.isActive && choice.model == model && !controller.creatingAutoTrack && canStart()
            fun start(on: Long?, options: AutoCaptionChoice = choice, audio: Int = track) {
                if (canStart()) ac.start(ctx, controller, options.model, options.language, audio, options.profile, target = on)
            }
            PillButton(stringResource(R.string.titleui_generate_captions), {
                if (ask != null || !acceptsTap()) return@PillButton
                haptics.confirm()
                // (as the tracks are at the tap)
                val on = autoCaptionTarget(state, controller.captionTracks)
                val replace = AutoReplace.of(state, controller.captionTracks, on)
                if (replace != null) ask = replace else start(on)
            }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("asr:start"), icon = Ic.Subs, on = true)
            ask?.let { asked ->
                val newName = newCaptionTrackName(captionTracks) { Str.t(R.string.captiontracks_new_name, it) }
                AutoReplaceDialog(asked, { if (ask === asked) ask = null },
                    onNew = if (state.simple) ({
                        if (ask === asked && acceptsTap()) {
                            ask = null
                            // The user can change audio or close this panel before the new track arrives.
                            val options = choice
                            val audio = track
                            controller.newAutoCaptionTrack(newName) { start(it, options, audio) }
                        }
                    }) else null,
                ) {
                    if (ask === asked && acceptsTap() && autoReplaceStands(state, controller.captionTracks, asked) { ask = it }) {
                        ask = null
                        start(asked.track)
                    }
                }
            }
        }
        ac.message?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp).testTag("asr:msg").bringIntoViewRequester(resultShown)) }
    }
}

/** The visible video used for both pinning and drawing a title's tracking window. */
internal fun EditorState.topVideoAt(at: Float): Clip? = clips.asSequence().filter {
    it.kind == ClipKind.VIDEO && it.enabled && trackStates.getOrNull(it.track)?.enabled != false &&
        at >= it.start && at < it.end
}.minByOrNull { it.track }

/**
 * The title follows a tracked object: draw a box around it in the picture and it is tracked right here (a tracked
 * window on the clip under the title, which grades nothing), or pick a window already tracked in Color. The title stays
 * where you put it when it starts and then moves with the object.
 */
@Composable
private fun FollowSection(state: EditorState, p: ClipProps, gs: GradeState) {
    val haptics = rememberHaptics()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    fun titleNow() = state.clipsById[p.id]?.takeIf { it.kind == ClipKind.TITLE }
    val title = titleNow() ?: return
    fun available(video: Clip, text: Clip) = video.kind == ClipKind.VIDEO && video.start < text.end && video.end > text.start
    // tracked windows on video clips that lie under the title at some point
    val options = state.clips.filter { available(it, title) }.flatMap { c ->
        gs.grades[c.id]?.nodes.orEmpty().filter { it.win.on && it.win.track != null }.map { n ->
            Triple(se.gendut.klipp.engine.Follow(c.id, n.id), n.win.track,
                (if (n.label.isNotBlank()) "${c.name} · ${Str.name(n.label)}" else Str.t(R.string.titleui_follow_node, c.name, n.id)))
        }
    }
    val cur = gs.follows[p.id]
    val shownSession = gs.session
    // More than one action can arrive before the next composition.
    fun currentTitle() = gs.session == shownSession && titleNow() != null
    // only a plain window, named or tracked at most, can go; a node with anything else set stays
    fun removable(f: se.gendut.klipp.engine.Follow) = gs.grades[f.clip]?.nodes?.firstOrNull { it.id == f.node }
        ?.let { it == se.gendut.klipp.engine.GradeNode(it.id, it.label, win = it.win) } == true
    fun removeTrack(f: se.gendut.klipp.engine.Follow) {
        gs.follows.filter { it.value.clip == f.clip && it.value.node == f.node }.keys.toList().forEach { gs.setFollow(it, null) }
        val g = gs.of(f.clip)
        gs.set(f.clip, g.copy(nodes = g.nodes.filterNot { it.id == f.node }.ifEmpty { listOf(se.gendut.klipp.engine.GradeNode(1)) }))
    }
    SectionLabel(stringResource(R.string.titleui_follow_object))
    val busy = TrackService.target?.let { (c, n) -> cur?.clip == c && cur.node == n } == true
    // the clip the box is drawn on: the topmost visible video under the title at the playhead (inside the title)
    val shownAt = title.titleTime(state.playhead)
    val shownUnder = state.topVideoAt(shownAt)
    fun sameTitle() = titleNow()?.takeIf { it.start == title.start && it.length == title.length }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (busy) {
            PillButton(stringResource(R.string.titleui_cancel), TrackService.cancelAction(), Modifier.testTag("follow:cancel"), icon = Ic.Close, filled = false)
        } else {
            PillButton(stringResource(if (state.boxPick != null) R.string.titleui_follow_drawing else R.string.titleui_follow_draw), {
                // The tap may arrive after an edit or a project change. Playback alone may
                // have advanced, in which case arm the box on the frame we are stopping on.
                if (gs.session != shownSession || sameTitle() == null || state.topVideoAt(shownAt) != shownUnder) return@PillButton
                val at = title.titleTime(state.playhead)
                val under = if (at == shownAt) shownUnder else state.topVideoAt(at)
                haptics.tick()
                val c = under?.let { gs.clipInfo?.invoke(it.id) }
                if (c == null || c.uri == null) { TrackService.message = Str.t(R.string.titleui_follow_no_clip); return@PillButton }
                state.playing = false
                state.playhead = at
                val session = gs.session
                state.boxPick = pick@{ fx, fy, frx, fry ->
                    // Drawing can outlive the frame, the title or even the project it was for.
                    // Check before removing a previous track or writing any grade.
                    if (session != gs.session || playheadSec(state.playhead) != playheadSec(at)) return@pick
                    val now = sameTitle() ?: return@pick
                    if (state.topVideoAt(at) != under || gs.clipInfo?.invoke(c.id) != c) return@pick
                    haptics.confirm()
                    // drawn on the finished picture: back through the clip's own zoom/move to what the tracker sees
                    val (cx, cy, rx, ry) = se.gendut.klipp.engine.TitleFollow.toClip(c.id, at.toDouble(), fx, fy, frx, fry)?.toList()
                        ?: listOf(fx, fy, frx, fry)
                    // tracking anew replaces this title's old track, unless another title is on it
                    val old = gs.follows[p.id]?.takeIf { f ->
                        removable(f) && gs.follows.none { (otherTitle, other) ->
                            otherTitle != p.id && other.clip == f.clip && other.node == f.node
                        }
                    }
                    if (old != null) removeTrack(old)
                    val g = gs.of(c.id)
                    val id = (g.nodes.maxOfOrNull { it.id } ?: 0) + 1 + (old?.node ?: 0)
                    val node = se.gendut.klipp.engine.GradeNode(id, Str.t(R.string.titleui_follow_node_label, now.name),
                        win = se.gendut.klipp.engine.Window(shape = 2, cx = cx, cy = cy, rx = rx, ry = ry, soft = 0f))
                    gs.set(c.id, g.copy(nodes = g.nodes + node))
                    gs.setFollow(p.id, se.gendut.klipp.engine.Follow(c.id, id))
                    TrackService.start(ctx, gs, c, id, at, follow = { t -> state.playing = false; state.playhead = t })
                }
            }, Modifier.testTag("follow:draw"), icon = Ic.Target, on = state.boxPick != null)
        }
    }
    if (!busy && state.boxPick == null) TrackDensityRow()
    TrackService.progress?.takeIf { busy }?.let { pr ->
        androidx.compose.material3.LinearProgressIndicator(progress = { pr }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), color = K.Primary)
    }
    TrackService.message?.takeIf { !busy }?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("follow:msg")) }
    if (options.isEmpty() && cur == null) {
        Text(stringResource(R.string.titleui_follow_hint),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        return
    }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleChip(stringResource(R.string.titleui_follow_none), cur == null, { if (currentTitle()) { haptics.tick(); gs.setFollow(p.id, null) } }, Modifier.testTag("follow:none"))
        // the same window keeps the scale/turn choices when picked again
        for ((f, shownTrack, label) in options) {
            val on = cur?.clip == f.clip && cur.node == f.node
            fun stillOffered(): Boolean {
                // Both clips can move before the next composition. A delete also affects other titles.
                if (gs.session != shownSession || shownTrack == null) return false
                val video = state.clipsById[f.clip] ?: return false
                if (!available(video, titleNow() ?: return false)) return false
                return gs.grades[f.clip]?.nodes?.any { it.id == f.node && it.win.on && it.win.track === shownTrack } == true
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ToggleChip(label, on, {
                    if (stillOffered()) {
                        haptics.tick()
                        val latest = gs.follows[p.id]
                        gs.setFollow(p.id, f.copy(scale = latest?.scale == true, rotate = latest?.rotate == true))
                    }
                }, Modifier.testTag("follow:${f.clip}:${f.node}"))
                if (removable(f)) Box(Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).clickable { if (stillOffered() && removable(f)) { haptics.confirm(); removeTrack(f) } }.testTag("follow:delete:${f.clip}:${f.node}"), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.Icon(Ic.Delete, stringResource(R.string.titleui_follow_delete), tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
    // the title also grows/shrinks and turns as the object does
    if (cur != null) Row(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleChip(stringResource(R.string.titleui_follow_scale), cur.scale, { if (currentTitle()) gs.follows[p.id]?.let { haptics.tick(); gs.setFollow(p.id, it.copy(scale = !it.scale)) } }, Modifier.testTag("follow:scale"))
        ToggleChip(stringResource(R.string.titleui_follow_rotate), cur.rotate, { if (currentTitle()) gs.follows[p.id]?.let { haptics.tick(); gs.setFollow(p.id, it.copy(rotate = !it.rotate)) } }, Modifier.testTag("follow:rotate"))
    }
}

/** Seconds as short as they can be said: "2", but "1,5" – a length of a second and a half was called two. */
internal fun shortSeconds(sec: Double): String =
    if (Math.abs(sec - Math.round(sec)) < 0.05) "%.0f".format(sec) else "%.1f".format(sec)
