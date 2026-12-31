package se.gendut.klipp

import kotlinx.coroutines.sync.withLock
import androidx.compose.foundation.lazy.items

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Brush
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.Affine
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import se.gendut.klipp.engine.QtMeta.setSource

// ------------------------------------------------------------------ node LUT

/** LUT in the selected node (this clip only). The LUT is applied after the node's other adjustments. */
@Composable
fun NodeLutEditor(n: GradeNode, onLive: (GradeNode) -> Unit, onCommit: (GradeNode) -> Unit, onImport: (((String) -> Unit) -> Unit)?, preview: LutPreview? = null,
                  logHint: se.gendut.klipp.engine.OpenDrt.Input? = null,
                  /** The node's OpenDRT does nothing: a whole film renders the picture before it (ClipGrade.afterFilm). */
                  drtIgnored: Boolean = false,
                  /** The open part: 0 the LUT, 1 the display transform (OpenDRT). */
                  part: Int = 0, setPart: (Int) -> Unit = {}) {
    // the LUT is read (and OpenDRT baked, 33³ points) on a background thread before the node is committed – never on the main thread
    val bake = rememberCoroutineScope()
    val pending = androidx.compose.runtime.remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    val commitNow = onCommit
    @Suppress("NAME_SHADOWING")
    val onCommit: (GradeNode) -> Unit = { nn ->
        // latest only: two quick taps must never be committed in the wrong order
        pending[0]?.cancel()
        pending[0] = bake.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { nn.params() }
            commitNow(nn)
        }
    }
    val haptics = rememberHaptics()
    val names = listOf(stringResource(R.string.colorpage_tool_lut), stringResource(R.string.colorpage_lut_tab_display))
    Column {
        ToolHeader(names, part, setPart, tag = { "lut:part:$it" }, marked = { if (it == 0) n.lut != null else n.drt != null }) {
            HeaderIcon(Ic.Reset, stringResource(R.string.colorpage_reset_part, names[part]), "lut:reset") {
                val reset = if (part == 0) n.copy(lut = null, lutMix = 1f) else n.copy(drt = null)
                if (reset != n) { haptics.heavy(); onCommit(reset) }
            }
        }
        if (part == 0) {
            // the LUTs as a grid of preview cards in groups, several imported or deleted at once (LutBrowser): it scrolls
            // under the header, in the height the tool has
            val view = LocalToolViewport.current
            LutBrowser(
                selected = n.lut,
                onPick = { name -> onCommit(lutPicked(n, name)) },
                preview = preview,
                onImport = onImport?.let { imp -> { imp { name -> onCommit(n.copy(lut = name, lutMix = 1f)) } } },
                gridHeight = if (view != androidx.compose.ui.unit.Dp.Unspecified) (view - 52.dp).coerceAtLeast(160.dp) else 320.dp,
                below = {
                    if (n.lut != null && n.lut !in LutStore.names) Text(stringResource(R.string.colortools_lut_missing, n.lut.orEmpty()), color = K.Error, fontSize = 12.sp)
                    Text(stringResource(R.string.colortools_lut_intro), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp))
                },
            )
            // the LUT's strength: the main control, in the dock
            if (n.lut != null) ToolFooter {
                PropSlider(stringResource(R.string.colortools_lut_strength), n.lutMix, 0f, 1f, 1f, { "%.0f %%".format(it * 100) }, "nodeLutMix", lane = false,
                    // with OpenDRT the LUT is baked together with the transform – it is rebuilt when the finger lifts
                    onLive = { if (n.drt == null) onLive(n.copy(lutMix = it)) }) { onCommit(n.copy(lutMix = it)) }
            }
        } else DrtEditor(n, onCommit, logHint, drtIgnored)
    }
}

/**
 * OpenDRT (Jed Smith, GPLv3) as a node effect: log footage → display image with a filmic tone curve and
 * color rendering. Applied after the node's adjustments and LUT – put it in the last node for an "output transform".
 */
@Composable
private fun DrtEditor(n: GradeNode, onCommit: (GradeNode) -> Unit, logHint: se.gendut.klipp.engine.OpenDrt.Input? = null, ignored: Boolean = false) {
    val d = n.drt
    SectionTitle(stringResource(R.string.colortools_drt_title))
    Text(
        stringResource(R.string.colortools_drt_intro),
        color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 4.dp),
    )
    // on, but left out: a whole film before it (or in this node) already renders the picture for the display
    if (ignored && d != null) Text(
        stringResource(R.string.colortools_drt_after_film),
        color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 4.dp).testTag("drt:ignored"),
    )
    Row(Modifier.padding(horizontal = 0.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleChip(stringResource(R.string.colortools_off), d == null, { onCommit(n.copy(drt = null)) }, Modifier.testTag("drt:off"))
        // (turned on: from the log curve the camera says it recorded in, when it says one – CameraLog)
        ToggleChip(stringResource(R.string.colortools_on), d != null, { if (d == null) onCommit(n.copy(drt = SimpleGrade.drtFor(logHint?.key))) }, Modifier.testTag("drt:on"))
    }
    LogSuggestion(logHint, d?.input) { k -> d?.let { onCommit(n.copy(drt = it.copy(input = k))) } }
    if (d == null) return
    fun set(nd: se.gendut.klipp.engine.Drt) = onCommit(n.copy(drt = nd))
    SubLabel(stringResource(R.string.colortools_shot_in))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (inp in se.gendut.klipp.engine.OpenDrt.Input.entries) ToggleChip(inp.label, d.input == inp.key, { set(d.copy(input = inp.key)) }, Modifier.testTag("drtIn:${inp.key}"))
    }
    SubLabel(stringResource(R.string.colortools_look))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        se.gendut.klipp.engine.OpenDrt.LOOKS.forEachIndexed { i, l -> ToggleChip(l, d.look == i, { set(d.copy(look = i)) }, Modifier.testTag("drtLook:$i")) }
    }
    SubLabel(stringResource(R.string.colortools_tonescale))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        se.gendut.klipp.engine.OpenDrt.TONESCALES.forEachIndexed { i, l -> ToggleChip(l, d.tonescale == i, { set(d.copy(tonescale = i)) }, Modifier.testTag("drtTs:$i")) }
    }
    SubLabel(stringResource(R.string.colortools_creative_white))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        se.gendut.klipp.engine.OpenDrt.WHITES.forEachIndexed { i, l -> ToggleChip(l, d.cwp == i, { set(d.copy(cwp = i)) }, Modifier.testTag("drtCwp:$i")) }
    }
    if (d.cwp != 0) PropSlider(stringResource(R.string.colortools_white_limit), d.cwpLimit, 0f, 1f, 0.25f, { "%.2f".format(it) }, "drtCwpLm", lane = false) { set(d.copy(cwpLimit = it)) }
    PropSlider(stringResource(R.string.colortools_mid_grey_nits), d.grey, 3f, 25f, 10f, { "%.1f".format(it) }, "drtGrey", lane = false) { set(d.copy(grey = it)) }
    SubLabel(stringResource(R.string.colortools_display))
    ConnectedToggleGroup(se.gendut.klipp.engine.OpenDrt.DISPLAYS, d.display, { set(d.copy(display = it)) }, Modifier.padding(horizontal = 0.dp, vertical = 4.dp))
}

/**
 * Film (spektrafilm by Andrea Volpato et al., GPL-3.0; film profiles CC BY-SA 4.0): light exposes a negative,
 * which is developed and printed on paper (or the slide film is scanned) – spectrally, with the real film and paper
 * data. Last in the node, baked together with the node's LUT and OpenDRT.
 */
/** The film panel's commits outlive the panel (see [FilmEditor]). */
private object FilmBake {
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
    val pending = arrayOfNulls<kotlinx.coroutines.Job>(1)
}

@Composable
fun FilmEditor(n: GradeNode, onCommit: (GradeNode) -> Unit, onLive: ((GradeNode) -> Unit)? = null, logHint: se.gendut.klipp.engine.OpenDrt.Input? = null,
               /** The cards' pictures: the frame through a film ([detail]: its brightest part, for the format and filters). */
               preview: FilmPreview? = null, detail: FilmPreview? = null,
               /** A held card: the node with that film (null on release) – the picture shows it without changing the grade. */
               onHold: ((GradeNode?) -> Unit)? = null) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    se.gendut.klipp.engine.Spektra.init(ctx)
    // baking (36,000 points through the whole chain) on a background thread; only the latest is committed. Not tied
    // to the panel: leaving the film tool (or the node) while it bakes must not lose the change – the player already
    // shows it (onLive)
    val bake = FilmBake.scope
    val pending = FilmBake.pending
    var baking by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    // a held card: its film is made ready (setup and baked table) off the GL thread first, then shown – the player
    // making it itself while drawing took longer than the hold
    val holdScope = androidx.compose.runtime.rememberCoroutineScope()
    val holdJob = androidx.compose.runtime.remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    var warming by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    fun commit(nn: GradeNode) {
        // the player shows the change while the finger is still on the slider (the commit waits for it to settle)
        onLive?.invoke(nn)
        pending[0]?.cancel()
        baking = true
        pending[0] = bake.launch {
            withContext(Dispatchers.Default) { nn.params() }
            onCommit(nn)
            baking = false
        }
    }
    val f = n.film
    Column {
        // spektrafilm's defaults for this film (what "changed" in a part is measured against)
        val d = f?.let { se.gendut.klipp.engine.Film(film = it.film, print = it.print, input = it.input, display = it.display) }
        val positive = f != null && se.gendut.klipp.engine.Spektra.index.films.firstOrNull { it.id == f.film }?.type == "positive"
        val fx = f?.effectsOnly == true
        // the parts in the order of the chain: stock → camera → negative → halation → grain → print → scan
        val parts = if (f == null || d == null) emptyList() else listOfNotNull(
            Triple("stock", stringResource(R.string.colortools_film_tab_stock), false),
            Triple("camera", stringResource(R.string.colortools_camera),
                f.format != d.format || f.lensBlur != d.lensBlur || f.diffusion != d.diffusion || f.diffusionStrength != d.diffusionStrength),
            if (fx) null else Triple("negative", stringResource(if (positive) R.string.colortools_section_film else R.string.colortools_section_negative),
                f.gamma != d.gamma || f.couplers != d.couplers),
            Triple("halation", stringResource(R.string.colortools_halation),
                f.halation != d.halation || f.halationSize != d.halationSize || f.scatter != d.scatter || f.scatterSize != d.scatterSize ||
                    f.boostEv != d.boostEv || f.protectEv != d.protectEv || f.boostRange != d.boostRange),
            Triple("grain", stringResource(R.string.colortools_grain),
                f.grain != d.grain || f.grainLayers != d.grainLayers || f.grainSize != d.grainSize || f.grainBlur != d.grainBlur ||
                    f.grainAmount != d.grainAmount || f.grainClouds != d.grainClouds || f.grainColor != d.grainColor),
            if (positive) null else Triple("print", stringResource(R.string.colortools_section_print),
                (!fx && (f.labComp != d.labComp || f.printExposure != d.printExposure || f.yShift != d.yShift || f.mShift != d.mShift || f.printGamma != d.printGamma)) ||
                    f.glare != d.glare || f.glarePercent != d.glarePercent || f.glareRoughness != d.glareRoughness ||
                    f.enlargerDiffusion != d.enlargerDiffusion || f.enlargerDiffusionStrength != d.enlargerDiffusionStrength),
            Triple("scanner", stringResource(R.string.colortools_scanner), f.scanBlur != d.scanBlur || f.sharpen != d.sharpen),
        )
        val tab = filmTab.takeIf { k -> parts.any { it.first == k } } ?: "stock"
        val at = parts.indexOfFirst { it.first == tab }.coerceAtLeast(0)
        ToolHeader(parts.map { it.second }, at, { filmTab = parts[it].first }, tag = { "filmsec:${parts[it].first}" },
            marked = { parts[it].third }, markTag = { "filmsec:${parts[it].first}:changed" }) {
            // off keeps the film's settings in the node; on brings them back (it began from the default film again)
            HeaderSwitch(f != null, stringResource(R.string.colortools_film_switch), if (f == null) "film:on" else "film:off") {
                if (f != null) commit(n.copy(film = null, filmOff = f))
                else commit(n.copy(film = n.filmOff ?: se.gendut.klipp.engine.Film().let { x -> if (logHint != null) x.copy(input = logHint.key) else x }, filmOff = null))
            }
        }
        // working (a change being baked, a held card made ready): a thin line under the header, in room that is always
        // there – a line of text coming and going moved every control under it, the slider out from under the finger
        val computing = stringResource(R.string.colortools_computing)
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (baking || warming) Box(Modifier.matchParentSize().clip(RoundedCornerShape(1.dp)).background(K.Primary.copy(alpha = 0.7f))
                .then(Modifier.semantics { this.contentDescription = computing }).testTag("film:baking"))
        }
        if (f == null) Text(
            stringResource(R.string.colortools_film_intro),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 4.dp),
        )
        if (f == null || tab == "stock") LogSuggestion(logHint, f?.input) { k -> f?.let { commit(n.copy(film = it.copy(input = k))) } }
        if (f != null && d != null) {
            val idx = se.gendut.klipp.engine.Spektra.index
            fun set(nf: se.gendut.klipp.engine.Film) = commit(n.copy(film = nf))
            // while a slider is dragged: straight to the paused player (nothing is committed until release)
            fun live(nf: se.gendut.klipp.engine.Film) = onLive?.invoke(n.copy(film = nf))
            fun kind(s: se.gendut.klipp.engine.Spektra.StockInfo) = when {
                s.type == "positive" -> Str.t(R.string.colortools_kind_slide)
                s.use == "cine" -> Str.t(R.string.colortools_kind_cine_negative)
                else -> Str.t(R.string.colortools_kind_negative)
            }
            fun dec(v: Float, d: Int) = "%.${d}f".format(v)
            val off = stringResource(R.string.colortools_off_value)
            // ---- like spektrafilm's Simulation panel: profiles, input, exposure, enlarger
            fun withFilm(info: se.gendut.klipp.engine.Spektra.StockInfo) =
                // changing film: the film's own paper (slide film: no printing)
                f.copy(film = info.id, print = if (info.type == "positive") null else (info.targetPrint ?: f.print ?: "kodak_portra_endura"))
            fun hold(nf: se.gendut.klipp.engine.Film?) {
                holdJob[0]?.cancel()
                if (nf == null) { warming = false; if (onHold != null) onHold(null) else onLive?.invoke(n); return }
                warming = true
                holdJob[0] = holdScope.launch {
                    withContext(Dispatchers.Default) {
                        runCatching { se.gendut.klipp.engine.FilmFx.setup(nf); se.gendut.klipp.engine.Spektra.composite(null, 0f, nf) }
                    }
                    warming = false
                    if (onHold != null) onHold(n.copy(film = nf)) else live(nf)
                }
            }
            if (tab == "stock") {
            // ---- the basics: what is simulated, what comes in, what goes out
            // the whole film, or only its effects on the image's own colors
            PillGroup(listOf(stringResource(R.string.colortools_film_mode_full), stringResource(R.string.colortools_film_mode_effects)),
                if (f.effectsOnly) 1 else 0, { set(f.copy(effectsOnly = it == 1)) }, Modifier.padding(vertical = 4.dp).testTag("film:mode"))
            if (f.effectsOnly) {
                hint(stringResource(R.string.colortools_film_mode_effects_hint))
                SubLabel(stringResource(R.string.colortools_film_effects_from))
            }
            // the films as cards with the frame through each (as the LUT grid: three across), each kind's name over its
            // first card – negative / slide / cine; hold one to see it on the big picture
            val filmCards = idx.films.groupBy { kind(it) }.flatMap { (g, l) -> l.mapIndexed { i, s -> FilmCardItem(s.id, s.name, null, withFilm(s), if (i == 0) g else null) } }
            FilmBrowser(filmCards, f.film, preview, { c -> set(c.film) }, ::hold, "film:stock", Modifier.padding(top = 4.dp), across = 3)
            if (fx) {
                // effects only: no paper, exposure or display – the stock only decides the grain and the halation
                hint(stringResource(R.string.colortools_film_effects_from_hint))
            } else if (positive) {
                Text(stringResource(R.string.colortools_slide_scanned), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 2.dp))
            } else {
                val target = idx.films.firstOrNull { it.id == f.film }?.targetPrint
                val cinePrint = stringResource(R.string.colortools_print_cine)
                val photoPaper = stringResource(R.string.colortools_print_photo_paper)
                val filmsOwn = stringResource(R.string.colortools_print_films_own)
                // the paper on one row: the film's own unless another is chosen from the list
                val paper = f.print ?: target ?: "kodak_portra_endura"
                DropRow(
                    stringResource(R.string.colortools_print_paper),
                    se.gendut.klipp.engine.Spektra.printsFor(f.film).map {
                        se.gendut.klipp.Opt(it.id, it.name, listOfNotNull(if (it.support == "film") cinePrint else photoPaper, if (it.id == target) filmsOwn else null).joinToString(" · "), key = it.id)
                    },
                    paper, "film:print", value = if (paper == target) filmsOwn.replaceFirstChar { it.uppercase() } else null,
                ) { set(f.copy(print = it)) }
            }
            se.gendut.klipp.DropField(stringResource(R.string.colortools_input_colorspace), se.gendut.klipp.engine.OpenDrt.Input.entries.map { se.gendut.klipp.Opt(it.key, it.label, key = it.key) }, f.input, "film:input") { set(f.copy(input = it)) }
            // (effects only: the image keeps its encoding – no display to choose)
            if (!f.effectsOnly) {
                SubLabel(stringResource(R.string.colortools_display))
                ConnectedToggleGroup(listOf(stringResource(R.string.colortools_display_phone_web), stringResource(R.string.colortools_display_tv)), f.display, { set(f.copy(display = it)) }, Modifier.padding(horizontal = 0.dp, vertical = 4.dp))
            }
            // spektrafilm's defaults for the film, paper, input and display chosen (the rest back to how spektrafilm has it)
            PillButton(stringResource(R.string.colortools_spektrafilm_defaults), {
                commit(n.copy(film = se.gendut.klipp.engine.Film(film = f.film, print = f.print, input = f.input, display = f.display, effectsOnly = f.effectsOnly)))
            }, Modifier.padding(top = 8.dp, bottom = 2.dp).testTag("film:defaults"), icon = Ic.Reset, filled = false)
            hint(stringResource(R.string.colortools_spektrafilm_defaults_hint))
            Text(
                stringResource(R.string.colortools_spektrafilm_parity),
                color = K.OnSurfaceVar, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 4.dp),
            )
            Text(
                stringResource(R.string.colortools_spektrafilm_credit),
                color = K.Outline, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 6.dp),
            )
            }

            // ---- the rest in the order of the chain, one part at a time: camera → negative → halation → grain → print → scan
            if (tab == "camera") {
                // the formats as cards too – the brightest part of the frame, where the halation's width shows
                SubLabel(stringResource(R.string.colortools_film_format))
                val nearestFormat = FILM_FORMATS.minByOrNull { kotlin.math.abs(it.first - f.format) }!!.first
                val formatCards = FILM_FORMATS.map { (mm, name) ->
                    FilmCardItem("f$mm", name, stringResource(R.string.colortools_film_format_width, if (mm % 1f == 0f) "%.0f".format(mm) else "%.1f".format(mm)), f.copy(format = mm), null)
                }
                FilmBrowser(formatCards, "f$nearestFormat", detail ?: preview, { c -> set(c.film) }, ::hold, "film:format", across = 3)
                hint(stringResource(R.string.colortools_film_format_hint))
                PropSlider(stringResource(R.string.colortools_lens_blur), f.lensBlur, 0f, 60f, 0f, { "%.0f µm".format(it) }, "filmLens", lane = false, onLive = { live(f.copy(lensBlur = it.roundToInt().toFloat())) }) { set(f.copy(lensBlur = it.roundToInt().toFloat())) }
                // the filters as cards too – the brightest part of the frame, where they show
                SubLabel(stringResource(R.string.colortools_diffusion_camera))
                val diffCards = listOf(FilmCardItem("none", stringResource(R.string.colortools_none_filter), null, f.copy(diffusion = null), null)) +
                    se.gendut.klipp.engine.FilmFx.FAMILIES.map { FilmCardItem(it.key, it.label, null, f.copy(diffusion = it.key), null) }
                FilmBrowser(diffCards, f.diffusion ?: "none", detail ?: preview, { c -> set(c.film) }, ::hold, "film:diffusion", across = 3)
                if (f.diffusion != null) {
                    SubLabel(stringResource(R.string.colortools_filter_strength))
                    val strengths = se.gendut.klipp.engine.FilmFx.STRENGTHS
                    val nearest = strengths.minByOrNull { kotlin.math.abs(it - f.diffusionStrength) }!!
                    FilmBrowser(strengths.map { v -> FilmCardItem("s$v", strengthLabel(v), null, f.copy(diffusionStrength = v), null) }, "s$nearest", detail ?: preview, { c -> set(c.film) }, ::hold, "film:diffStrength", across = 3)
                }
            }

            if (!fx && tab == "negative") {
                PropSlider(stringResource(R.string.colortools_film_gamma), f.gamma, 0.5f, 1.5f, 1f, { dec(it, 2) }, "filmGamma", lane = false, onLive = { live(f.copy(gamma = (it * 100).roundToInt() / 100f)) }) { set(f.copy(gamma = (it * 100).roundToInt() / 100f)) }
                PropSlider(stringResource(R.string.colortools_dir_amount), f.couplers, 0f, 1f, 1f, { "%.0f %%".format(it * 100) }, "filmDir", lane = false, onLive = { live(f.copy(couplers = (it * 100).roundToInt() / 100f)) }) { set(f.copy(couplers = (it * 100).roundToInt() / 100f)) }
            }

            if (tab == "halation") {
                PropSlider(stringResource(R.string.colortools_halation_amount), f.halation, 0f, se.gendut.klipp.engine.Film.HALATION_MAX, 1f, { if (it < 0.05f) off else "${dec(it, 1)}×" }, "filmHal", lane = false, onLive = { live(f.copy(halation = (it * 10).roundToInt() / 10f)) }) { set(f.copy(halation = (it * 10).roundToInt() / 10f)) }
                PropSlider(stringResource(R.string.colortools_halation_size), f.halationSize, 0.25f, se.gendut.klipp.engine.Film.HALATION_SIZE_MAX, 1f, { "${dec(it, 2)}×" }, "filmHalSize", lane = false, onLive = { live(f.copy(halationSize = (it * 20).roundToInt() / 20f)) }) { set(f.copy(halationSize = (it * 20).roundToInt() / 20f)) }
                PropSlider(stringResource(R.string.colortools_scatter_amount), f.scatter, 0f, 2f, 1f, { "${dec(it, 2)}×" }, "filmScatter", lane = false, onLive = { live(f.copy(scatter = (it * 20).roundToInt() / 20f)) }) { set(f.copy(scatter = (it * 20).roundToInt() / 20f)) }
                PropSlider(stringResource(R.string.colortools_scatter_size), f.scatterSize, 0.25f, 4f, 1f, { "${dec(it, 2)}×" }, "filmScatterSize", lane = false, onLive = { live(f.copy(scatterSize = (it * 20).roundToInt() / 20f)) }) { set(f.copy(scatterSize = (it * 20).roundToInt() / 20f)) }
                PropSlider(stringResource(R.string.colortools_boost), f.boostEv, 0f, 12f, 0f, { if (it < 0.05f) off else "+${dec(it, 1)} EV" }, "filmBoost", lane = false, onLive = { live(f.copy(boostEv = (it * 10).roundToInt() / 10f)) }) { set(f.copy(boostEv = (it * 10).roundToInt() / 10f)) }
                if (f.boostEv > 0f) {
                    PropSlider(stringResource(R.string.colortools_protect), f.protectEv, 0f, 8f, 4f, { "${dec(it, 1)} EV" }, "filmProtect", lane = false, onLive = { live(f.copy(protectEv = (it * 10).roundToInt() / 10f)) }) { set(f.copy(protectEv = (it * 10).roundToInt() / 10f)) }
                    PropSlider(stringResource(R.string.colortools_boost_range), f.boostRange, 0f, 1f, 0.3f, { dec(it, 2) }, "filmBoostRange", lane = false, onLive = { live(f.copy(boostRange = (it * 100).roundToInt() / 100f)) }) { set(f.copy(boostRange = (it * 100).roundToInt() / 100f)) }
                }
                hint(stringResource(R.string.colortools_boost_hint))
            }

            // all of the grain in one place: spektrafilm's controls first, then Klipp's additions
            if (tab == "grain") {
                Row(Modifier.padding(horizontal = 0.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleChip(stringResource(R.string.colortools_grain), f.grain, { set(f.copy(grain = !f.grain)) }, Modifier.testTag("film:grain"))
                    if (f.grain) ToggleChip(stringResource(R.string.colortools_sublayers), f.grainLayers, { set(f.copy(grainLayers = !f.grainLayers)) }, Modifier.testTag("film:grainLayers"))
                }
                if (f.grain) {
                    PropSlider(stringResource(R.string.colortools_grain_area), f.grainSize * 0.2f, 0.05f, 0.8f, 0.2f, { dec(it, 2) }, "filmGrain", lane = false, onLive = { live(f.copy(grainSize = ((it / 0.2f) * 20).roundToInt() / 20f)) }) { set(f.copy(grainSize = ((it / 0.2f) * 20).roundToInt() / 20f)) }
                    PropSlider(stringResource(R.string.colortools_grain_blur), f.grainBlur, 0f, 3f, 0.65f, { dec(it, 2) }, "filmGrainBlur", lane = false, onLive = { live(f.copy(grainBlur = (it * 100).roundToInt() / 100f)) }) { set(f.copy(grainBlur = (it * 100).roundToInt() / 100f)) }
                    hint(stringResource(R.string.colortools_grain_hint))
                    PropSlider(stringResource(R.string.colortools_grain_amount), f.grainAmount, 0f, 8f, 1f, { if (it < 0.01f) off else "${dec(it, 1)}×" }, "filmGrainAmount", lane = false, onLive = { live(f.copy(grainAmount = (it * 10).roundToInt() / 10f)) }) { set(f.copy(grainAmount = (it * 10).roundToInt() / 10f)) }
                    PropSlider(stringResource(R.string.colortools_color_clouds), f.grainClouds, 0f, 3f, 0f, { if (it < 0.01f) off else "${dec(it, 1)}×" }, "filmClouds", lane = false, onLive = { live(f.copy(grainClouds = (it * 10).roundToInt() / 10f)) }) { set(f.copy(grainClouds = (it * 10).roundToInt() / 10f)) }
                    PropSlider(stringResource(R.string.colortools_grain_color), f.grainColor, 0f, 1f, 1f, { "%.0f %%".format(it * 100) }, "filmGrainColor", lane = false, onLive = { live(f.copy(grainColor = (it * 20).roundToInt() / 20f)) }) { set(f.copy(grainColor = (it * 20).roundToInt() / 20f)) }
                    hint(stringResource(R.string.colortools_extras_hint))
                }
            }

            if (!positive) {
                if (tab == "print") {
                    // effects only: of the print only its effects (the enlarger's diffusion filter, glare)
                    if (!fx) Row(Modifier.padding(horizontal = 0.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        ToggleChip(stringResource(R.string.colortools_print_auto_comp), f.labComp, { set(f.copy(labComp = !f.labComp)) }, Modifier.testTag("film:lab"))
                    }
                    if (!fx) {
                        hint(
                            if (f.labComp) stringResource(R.string.colortools_print_auto_comp_on_hint)
                            else stringResource(R.string.colortools_print_auto_comp_off_hint),
                        )
                        val stops = kotlin.math.log2(f.printExposure.coerceAtLeast(0.01f))
                        PropSlider(stringResource(R.string.colortools_print_exposure), stops, -2f, 2f, 0f, { "${dec(2f.pow(it), 2)}× (${"%+.2f".format(it)} EV)" }, "filmPrint", lane = false,
                            onLive = { live(f.copy(printExposure = 2f.pow((it * 20).roundToInt() / 20f))) }) {
                            set(f.copy(printExposure = 2f.pow((it * 20).roundToInt() / 20f)))
                        }
                    }
                    SubLabel(stringResource(R.string.colortools_enlarger))
                    if (!fx) {
                        PropSlider(stringResource(R.string.colortools_enlarger_y), f.yShift, -100f, 100f, 0f, { "%+.0f".format(it) }, "filmY", lane = false, onLive = { live(f.copy(yShift = it.roundToInt().toFloat())) }) { set(f.copy(yShift = it.roundToInt().toFloat())) }
                        PropSlider(stringResource(R.string.colortools_enlarger_m), f.mShift, -100f, 100f, 0f, { "%+.0f".format(it) }, "filmM", lane = false, onLive = { live(f.copy(mShift = it.roundToInt().toFloat())) }) { set(f.copy(mShift = it.roundToInt().toFloat())) }
                    }
                    se.gendut.klipp.DropField(stringResource(R.string.colortools_diffusion_enlarger),
                        listOf(se.gendut.klipp.Opt<String?>(null, stringResource(R.string.colortools_none_filter), key = "none")) + se.gendut.klipp.engine.FilmFx.FAMILIES.map { se.gendut.klipp.Opt<String?>(it.key, it.label, it.hint, key = it.key) },
                        f.enlargerDiffusion, "film:enlargerDiffusion") { set(f.copy(enlargerDiffusion = it)) }
                    if (f.enlargerDiffusion != null) {
                        se.gendut.klipp.DropField(stringResource(R.string.colortools_filter_strength), se.gendut.klipp.engine.FilmFx.STRENGTHS.map { v -> se.gendut.klipp.Opt(v, strengthLabel(v), key = "e$v") },
                            se.gendut.klipp.engine.FilmFx.STRENGTHS.minByOrNull { kotlin.math.abs(it - f.enlargerDiffusionStrength) }!!, "film:enlargerStrength") { set(f.copy(enlargerDiffusionStrength = it)) }
                    }
                    if (!fx) {
                        SubLabel(stringResource(R.string.colortools_chemistry))
                        PropSlider(stringResource(R.string.colortools_paper_gamma), f.printGamma, 0.5f, 2f, 1f, { dec(it, 2) }, "filmPrintGamma", lane = false, onLive = { live(f.copy(printGamma = (it * 100).roundToInt() / 100f)) }) { set(f.copy(printGamma = (it * 100).roundToInt() / 100f)) }
                        hint(stringResource(R.string.colortools_paper_gamma_hint))
                    }
                    SubLabel(stringResource(R.string.colortools_glare))
                    Row(Modifier.padding(horizontal = 0.dp, vertical = 4.dp)) {
                        ToggleChip(stringResource(R.string.colortools_glare_in_paper), f.glare, { set(f.copy(glare = !f.glare)) }, Modifier.testTag("film:glare"))
                    }
                    if (f.glare) {
                        PropSlider(stringResource(R.string.colortools_glare_amount), f.glarePercent, 0f, 1f, 0.03f, { dec(it, 2) }, "filmGlare", lane = false, onLive = { live(f.copy(glarePercent = (it * 100).roundToInt() / 100f)) }) { set(f.copy(glarePercent = (it * 100).roundToInt() / 100f)) }
                        PropSlider(stringResource(R.string.colortools_glare_roughness), f.glareRoughness, 0f, 1f, 0.7f, { dec(it, 2) }, "filmGlareRough", lane = false, onLive = { live(f.copy(glareRoughness = (it * 100).roundToInt() / 100f)) }) { set(f.copy(glareRoughness = (it * 100).roundToInt() / 100f)) }
                    }
                }
            }

            if (tab == "scanner") {
                PropSlider(stringResource(R.string.colortools_scan_blur), f.scanBlur, 0f, 3f, 0f, { dec(it, 2) }, "filmScanBlur", lane = false, onLive = { live(f.copy(scanBlur = (it * 20).roundToInt() / 20f)) }) { set(f.copy(scanBlur = (it * 20).roundToInt() / 20f)) }
                PropSlider(stringResource(R.string.colortools_scan_sharpen), f.sharpen, 0f, 2f, 0.7f, { dec(it, 2) }, "filmSharp", lane = false, onLive = { live(f.copy(sharpen = (it * 20).roundToInt() / 20f)) }) { set(f.copy(sharpen = (it * 20).roundToInt() / 20f)) }
            }

            // the exposure: the main control, in the dock (the whole film only – effects keep the image's own exposure)
            if (!fx) ToolFooter {
                PropSlider(stringResource(R.string.colortools_exposure), f.ev, -3f, 3f, 0f, { "%+.1f EV".format(it) }, "filmEv", lane = false, onLive = { live(f.copy(ev = (it * 10).roundToInt() / 10f)) }) { set(f.copy(ev = (it * 10).roundToInt() / 10f)) }
            }
        }
    }
}

/** The film editor's open part (kept while switching nodes and clips). */
private var filmTab by androidx.compose.runtime.mutableStateOf("stock")

/** Film formats (longest side in mm) and names. A getter so the names follow the app language. */
private val FILM_FORMATS get() = listOf(
    5.8f to "Super 8",
    12.5f to "Super 16",
    24.9f to Str.t(R.string.colortools_format_super35),
    35f to Str.t(R.string.colortools_format_35mm),
    52.5f to "65 mm",
    70f to Str.t(R.string.colortools_format_medium),
)

/**
 * The log curve the camera's metadata names ([se.gendut.klipp.engine.CameraLog]): said under the on/off switch, and
 * offered as one tap when the node's input is something else ([current] null = the node is off: only said – turning
 * it on starts from it).
 */
@Composable
private fun LogSuggestion(log: se.gendut.klipp.engine.OpenDrt.Input?, current: String?, onUse: (String) -> Unit) {
    if (log == null) return
    hint(stringResource(R.string.colortools_log_detected, log.label))
    if (current != null && current != log.key) Row(Modifier.padding(horizontal = 0.dp, vertical = 2.dp)) {
        ToggleChip(stringResource(R.string.colortools_log_use, log.label), false, { onUse(log.key) }, Modifier.testTag("logHint:use"))
    }
}

@Composable
private fun hint(text: String) = Text(text, color = K.OnSurfaceVar, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 2.dp))

private fun strengthLabel(v: Float) = when (v) { 0.125f -> "1/8"; 0.25f -> "1/4"; 0.5f -> "1/2"; 1f -> "1"; 2f -> "2"; else -> v.toString() }

@Composable
private fun SectionTitle(text: String) = Text(text, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = Modifier.padding(start = 0.dp, top = 14.dp, bottom = 2.dp))

@Composable
private fun SubLabel(text: String) = Text(text, color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, modifier = Modifier.padding(start = 0.dp, top = 8.dp))

// ------------------------------------------------------------------ qualifier

@Composable
fun QualifierEditor(clip: Long, n: GradeNode, gs: GradeState, onLive: (GradeNode) -> Unit, onCommit: (GradeNode) -> Unit, onPick: () -> Unit) {
    val haptics = rememberHaptics()
    val q = n.qual
    fun set(f: Qualifier, live: Boolean = false) { val nn = n.copy(qual = f); if (live) onLive(nn) else onCommit(nn) }
    val keyShown = gs.showKey == (clip to n.id)
    Column(Modifier.padding(horizontal = 0.dp)) {
        // the switches in the header: on, the key in the picture, inverted
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).sideScroll(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                HeaderToggle(stringResource(R.string.colortools_on), q.on, "qual:on") { set(q.copy(on = !q.on)) }
                HeaderToggle(stringResource(R.string.colortools_show_key), keyShown, "qual:key") { gs.showKey = if (keyShown) null else clip to n.id }
                HeaderToggle(stringResource(R.string.colortools_invert), q.invert, "qual:inv") { set(q.copy(invert = !q.invert, on = true)) }
            }
            HeaderIcon(Ic.Reset, stringResource(R.string.colorpage_reset_part, stringResource(R.string.colorpage_tool_qualifier)), "qual:reset") {
                if (q != Qualifier()) { haptics.heavy(); set(Qualifier()) }
            }
        }
        if (!q.on) {
            Text(stringResource(R.string.colortools_qual_intro), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp))
        } else CompositionLocalProvider(LocalSliderInset provides 0.dp) {
            val all = stringResource(R.string.colortools_hue_all)
            fun pct(v: Float) = "%.0f".format(v * 100)
            HueRangeBar(stringResource(R.string.colortools_hue),
                if (q.hueWidth >= 359.5f) all else stringResource(R.string.colorpage_qual_hue_readout, "%.0f°".format(q.hue), "%.0f°".format(q.hueWidth / 2f)),
                q.hue, q.hueWidth, "qHueRange",
                onLive = { h, w -> set(q.copy(hue = h, hueWidth = w), true) }) { h, w -> set(q.copy(hue = h, hueWidth = w)) }
            RangeBar(stringResource(R.string.colorpage_qual_saturation), "${pct(q.satLo)} – ${pct(q.satHi)}", q.satLo, q.satHi, "qSat",
                Brush.horizontalGradient(listOf(Color(0xFF6E7076), Color(0xFF3D7BFF))),
                onLive = { lo, hi -> set(q.copy(satLo = lo, satHi = hi), true) }) { lo, hi -> set(q.copy(satLo = lo, satHi = hi)) }
            RangeBar(stringResource(R.string.colorpage_qual_luma), "${pct(q.lumLo)} – ${pct(q.lumHi)}", q.lumLo, q.lumHi, "qLum",
                Brush.horizontalGradient(listOf(Color.Black, Color.White)),
                onLive = { lo, hi -> set(q.copy(lumLo = lo, lumHi = hi), true) }) { lo, hi -> set(q.copy(lumLo = lo, lumHi = hi)) }
            PropSlider(stringResource(R.string.colortools_softness), q.soft, 0f, 0.5f, 0.1f, { "%.0f".format(it * 200) }, "qSoft", lane = false, onLive = { set(q.copy(soft = it), true) }) { set(q.copy(soft = it)) }
        }
        // the dropper: the main control, in the dock
        ToolFooter {
            FooterButton(if (gs.pick != null) stringResource(R.string.colortools_tap_image) else stringResource(R.string.colortools_pick_with_dropper), Ic.Dropper, "qual:pick", on = gs.pick != null, onClick = onPick)
        }
    }
}

// ------------------------------------------------------------------ window

/**
 * Window tracking (keeps running if you switch tabs). One job at a time; the result lands in the node
 * the tracking was started for, even if another clip has been selected meanwhile.
 */
object TrackService {
    var progress by androidx.compose.runtime.mutableStateOf<Float?>(null)
        private set
    /** (clip, node) being tracked right now. */
    var target by androidx.compose.runtime.mutableStateOf<Pair<Long, Int>?>(null)
        private set
    var message by androidx.compose.runtime.mutableStateOf<String?>(null)
    /** The tracking so far (while it runs) – the window is drawn along it. */
    var partial by androidx.compose.runtime.mutableStateOf<se.gendut.klipp.engine.WindowTrack?>(null)
        private set
    /** The window the ongoing tracking starts from (the tracking is relative to it). */
    var partialBase by androidx.compose.runtime.mutableStateOf<se.gendut.klipp.engine.Window?>(null)
        private set
    /** Point clouds per (clip, node): the latest tracking (and the ongoing one). Memory only. */
    val clouds = androidx.compose.runtime.mutableStateMapOf<Pair<Long, Int>, se.gendut.klipp.engine.TrackCloud>()
    private val scope = kotlinx.coroutines.MainScope()
    private var job by androidx.compose.runtime.mutableStateOf<kotlinx.coroutines.Job?>(null)

    internal fun ownerOf(key: Pair<Long, Int>) = if (target == key) job else null

    /** A delayed tap must never cancel a replacement track, even for the same clip and node. */
    internal fun cancelAction(): () -> Unit {
        val shown = job
        return { if (job === shown) shown?.cancel() }
    }

    /**
     * Track the node's window from the frame at [playhead]. [follow] moves the playhead (timeline seconds)
     * to the frame being tracked right now, so you see the window and the points follow along.
     */
    /**
     * @param continueFrom track only forward from the playhead and keep the tracking before it (after a manual
     * correction: the window where it is now becomes the starting point)
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun start(ctx: Context, gs: GradeState, c: ColorClip, nodeId: Int, playhead: Float, follow: ((Float) -> Unit)? = null, continueFrom: Boolean = false) {
        val uri = c.uri ?: run { message = Str.t(R.string.colortools_clip_file_missing); return }
        val node = gs.shown(c.id)?.nodes?.firstOrNull { it.id == nodeId } ?: return
        if (!node.win.on) return
        val old = node.win.track.takeIf { continueFrom }
        cancel()
        val lo = c.srcIn
        val hi = c.srcIn + (c.end - c.start) * kotlin.math.abs(c.speed)
        val ref = c.srcAt(playhead).coerceIn(lo, hi)
        // the window where it shows now (a previous tracking baked in) becomes the reference for the new one
        val base = node.win.at(ref)
        val key = c.id to nodeId
        target = key
        partial = null
        partialBase = base
        progress = 0f
        message = null
        clouds.remove(key)
        val samples = java.util.concurrent.ConcurrentLinkedQueue<se.gendut.klipp.engine.WindowTracker.Sample>()
        // latest frame forward and backward respectively (written by the tracking threads)
        val fwd = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        val bwd = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        // (the clip's own inverse of srcAt – F107: a forward-only formula put a reversed clip's frames at the mirrored time)
        fun toTimeline(src: Double) = c.timelineAt(src)
        // (the project's grades the window is in: the track lands only there, on this clip – see GradeState.stillSame)
        val session = gs.session
        // Even cancellation before the first dispatch must run the cleanup.
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            // (this job: a later one replaces it – what it says at its end or late is said only while it is still the job, F108)
            val self = coroutineContext.job
            fun ours() = job === self
            var previewCloud: se.gendut.klipp.engine.TrackCloud? = null
            // progress in the image: a few times per second
            val ticker = launch {
                var lastF: Double? = null
                var stall = 0
                while (true) {
                    kotlinx.coroutines.delay(200)
                    val list = samples.toList()
                    if (list.isEmpty()) continue
                    val sorted = list.sortedBy { it.t }
                    partial = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { se.gendut.klipp.engine.WindowTracker.merge(sorted) }.getOrNull() }
                    clouds[key] = se.gendut.klipp.engine.TrackCloud(sorted).also { previewCloud = it }
                    // forward first (what you usually look at), then backward
                    // (forward counts as done once it has stalled a couple of times)
                    val f = fwd.get(); val b = bwd.get()
                    stall = if (f == lastF) stall + 1 else 0
                    lastF = f
                    if (gs.stillSame(session, c)) (if (f != null && stall < 2) f else b ?: f)?.let { t -> follow?.invoke(toTimeline(t)) }
                }
            }
            try {
                coroutineContext.ensureActive()
                val t0 = System.nanoTime()
                val fresh = se.gendut.klipp.engine.WindowTracker.track(ctx, uri, ref, lo, hi, base, { p -> scope.launch { if (ours() && self.isActive) progress = p } },
                    onSample = { smp ->
                        samples += smp
                        if (smp.t >= ref) fwd.set(smp.t) else bwd.set(smp.t)
                    }, onRestart = { samples.clear(); fwd.set(null); bwd.set(null) }, forwardOnly = old != null)
                // continue from here: the tracking before the playhead stays, the rest is replaced (aligned where they meet)
                val track = old?.replaceFrom(fresh) ?: fresh
                ticker.cancel()
                coroutineContext.ensureActive()
                // (another project's clip with the same number, or another clip under it after an Undo: not this one's track)
                if (!gs.stillSame(session, c)) { message = Str.t(R.string.analysis_not_kept); return@launch }
                val cur = gs.shown(c.id)?.nodes?.firstOrNull { it.id == nodeId } ?: return@launch
                val sm = cur.win.track?.smooth ?: 0.3f
                gs.commitNode(c.id, cur.copy(win = if (old != null) cur.win.copy(track = track.withSmooth(sm))
                    else base.copy(soft = cur.win.soft, invert = cur.win.invert, shape = cur.win.shape, track = track.withSmooth(sm))))
                clouds[key] = se.gendut.klipp.engine.TrackCloud(samples.toList())
                follow?.invoke(playhead)
                val secs = (System.nanoTime() - t0) / 1e9
                message = Str.t(R.string.colortools_tracked, track.end - track.t0, secs) +
                    (if (track.weak > 0) " · " + Str.p(R.plurals.colortools_uncertain_frames, track.weak, track.weak) else "")
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (ours()) message = Str.t(if (left === coroutineContext.job) R.string.analysis_left_project else R.string.colortools_tracking_cancelled)
                throw e
            } catch (e: Throwable) {
                if (ours()) message = Str.t(R.string.colortools_tracking_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                ticker.cancel()
                // A replacement may already have published points for the same node.
                if (previewCloud != null && clouds[key] === previewCloud) clouds.remove(key)
                if (ours()) { job = null; progress = null; target = null; partial = null; partialBase = null }
            }
        }
    }

    fun cancel() { job?.cancel() }

    /** The tracking stopped by [leave] (its message says why). */
    private var left: kotlinx.coroutines.Job? = null

    /**
     * The project is being left: a tracking running for it stops, and its points and message go (they are keyed by
     * clip and node numbers, which the next project has too).
     */
    fun leave() {
        message = null
        clouds.clear()
        job?.let { left = it; it.cancel() }
        partial = null
        partialBase = null
    }
}

/** The node as a vignette: a soft inverted ellipse filling the picture; the gain goes down outside it (unless already set). */
fun vignette(n: GradeNode): GradeNode = n.copy(
    win = Window(shape = 1, cx = 0.5f, cy = 0.5f, rx = 0.6f, ry = 0.6f, soft = 1f, invert = true),
    gain = if (n.gain.master == 0f) n.gain.copy(master = -0.4f) else n.gain,
)

@Composable
fun WindowEditor(clip: Long, n: GradeNode, gs: GradeState, onLive: (GradeNode) -> Unit, onCommit: (GradeNode) -> Unit,
                 colorClip: ColorClip? = null, playhead: () -> Float = { 0f }, seek: ((Float) -> Unit)? = null,
                 /** The open part: 0 the shape, 1 the effect in it, 2 the tracking. */
                 part: Int = 0, setPart: (Int) -> Unit = {}) {
    val haptics = rememberHaptics()
    val w = n.win
    val ctx = androidx.compose.ui.platform.LocalContext.current
    fun set(f: Window, live: Boolean = false) { val nn = n.copy(win = f); if (live) onLive(nn) else onCommit(nn) }
    val keyShown = gs.showKey == (clip to n.id)
    // effect in the window: blur or pixelate (e.g. hiding a tracked face or sign)
    val fx = when { n.pixelate > 0f -> 2; n.blur > 0f -> 1; else -> 0 }
    val key = clip to n.id
    val owner = TrackService.ownerOf(key)
    val session = gs.session
    val busy = TrackService.target == key
    val progress = TrackService.progress
    val faces = se.gendut.klipp.engine.WindowTracker.faces
    val names = listOf(stringResource(R.string.colorpage_window_tab_shape), stringResource(R.string.colorpage_window_tab_effect), stringResource(R.string.colorpage_window_tab_tracking))
    Column {
        ToolHeader(names, part, setPart, tag = { "win:part:$it" },
            marked = { when (it) { 0 -> w.on; 1 -> w.on && fx != 0; else -> w.track != null } }) {
            HeaderIcon(Ic.Reset, stringResource(R.string.colorpage_reset_part, stringResource(R.string.colorpage_tool_window)), "win:reset") {
                // the whole window: shape, its effect and its tracking (one undo step)
                val reset = n.copy(win = Window(), blur = 0f, pixelate = 0f)
                if (reset != n && gs.session == session && TrackService.ownerOf(key) === owner) {
                    haptics.heavy()
                    owner?.cancel()
                    TrackService.clouds.remove(key)
                    gs.correctTrack = false
                    onCommit(reset)
                }
            }
        }
        when (part) {
            0 -> {
                PillGroup(listOf(stringResource(R.string.colortools_off), stringResource(R.string.colortools_circle), stringResource(R.string.colortools_rectangle)), w.shape, { set(w.copy(shape = it)) },
                    Modifier.padding(vertical = 4.dp), tag = { "win:$it" })
                androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (w.on) {
                        ToggleChip(stringResource(R.string.colortools_invert), w.invert, { set(w.copy(invert = !w.invert)) }, Modifier.testTag("win:inv"), helpTag = "win:inv")
                        ToggleChip(stringResource(R.string.colortools_show_key), keyShown, { gs.showKey = if (keyShown) null else clip to n.id }, Modifier.testTag("win:key"), helpTag = "win:key")
                    }
                    // a vignette: a soft inverted ellipse the size of the picture, with the gain lowered outside it – then shaped
                    // with the window's sliders and darkened/lightened with the node's gain
                    ToggleChip(stringResource(R.string.colortools_vignette), false, { onCommit(vignette(n)) }, Modifier.testTag("win:vignette"), helpTag = "win:vignette")
                }
                if (!w.on) {
                    winHint(stringResource(R.string.colortools_window_intro))
                    winHint(stringResource(R.string.colortools_vignette_hint))
                } else {
                    PropSlider(stringResource(R.string.colortools_softness), w.soft * 100, 0f, 100f, 30f, { "%.0f".format(it) }, "wSoft", lane = false, onLive = { set(w.copy(soft = it / 100), true) }) { set(w.copy(soft = it / 100)) }
                    PropSlider(stringResource(R.string.colortools_rotation), w.angle, -180f, 180f, 0f, { "%.0f°".format(it) }, "wAngle", lane = false, onLive = { set(w.copy(angle = it), true) }) { set(w.copy(angle = it)) }
                    // position and size: folded into one row (the window is mostly moved and sized in the picture)
                    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                    FoldRow(stringResource(R.string.colorpage_window_position_size),
                        "%.0f · %.0f · %.0f × %.0f".format(w.cx * 100, w.cy * 100, w.rx * 100, w.ry * 100), open, "win:posSize", card = false) { haptics.tick(); open = !open }
                    if (open) {
                        PropSlider(stringResource(R.string.colortools_center_x), w.cx * 100, 0f, 100f, 50f, { "%.0f".format(it) }, "wX", lane = false, onLive = { set(w.copy(cx = it / 100), true) }) { set(w.copy(cx = it / 100)) }
                        PropSlider(stringResource(R.string.colortools_center_y), w.cy * 100, 0f, 100f, 50f, { "%.0f".format(it) }, "wY", lane = false, onLive = { set(w.copy(cy = it / 100), true) }) { set(w.copy(cy = it / 100)) }
                        PropSlider(stringResource(R.string.colortools_width), w.rx * 100, 1f, 100f, 30f, { "%.0f".format(it) }, "wRx", lane = false, onLive = { set(w.copy(rx = it / 100), true) }) { set(w.copy(rx = it / 100)) }
                        PropSlider(stringResource(R.string.colortools_height), w.ry * 100, 1f, 100f, 30f, { "%.0f".format(it) }, "wRy", lane = false, onLive = { set(w.copy(ry = it / 100), true) }) { set(w.copy(ry = it / 100)) }
                    }
                }
            }
            1 -> if (!w.on) winHint(stringResource(R.string.colorpage_window_need_shape)) else {
                PillGroup(listOf(stringResource(R.string.colortools_none), stringResource(R.string.colortools_blur), stringResource(R.string.colortools_pixelate)), fx, { i ->
                    onCommit(when (i) { 1 -> n.copy(blur = n.blur.takeIf { it > 0f } ?: n.pixelate.takeIf { it > 0f } ?: 0.5f, pixelate = 0f)
                        2 -> n.copy(pixelate = n.pixelate.takeIf { it > 0f } ?: n.blur.takeIf { it > 0f } ?: 0.5f, blur = 0f)
                        else -> n.copy(blur = 0f, pixelate = 0f) })
                }, Modifier.padding(vertical = 4.dp), tag = { "wfx:$it" })
                if (fx == 1) PropSlider(stringResource(R.string.colortools_strength), n.blur * 100, 1f, 100f, 50f, { "%.0f".format(it) }, "wBlur", lane = false, onLive = { onLive(n.copy(blur = it / 100)) }) { onCommit(n.copy(blur = it / 100)) }
                if (fx == 2) PropSlider(stringResource(R.string.colortools_cell_size), n.pixelate * 100, 1f, 100f, 50f, { "%.0f".format(it) }, "wPix", lane = false, onLive = { onLive(n.copy(pixelate = it / 100)) }) { onCommit(n.copy(pixelate = it / 100)) }
            }
            else -> if (!w.on) winHint(stringResource(R.string.colorpage_window_need_shape)) else {
                // tracking: the window follows the object through the clip (from the frame at the playhead, in both directions)
                var settingsTick by remember { mutableStateOf(0) }
                if (w.track == null) {
                    if (!busy) {
                        Spacer(Modifier.height(8.dp))
                        TrackDensityRow(onChange = { settingsTick++ }, rows = true)
                        winHint(stringResource(R.string.colorpage_track_hint))
                    }
                } else {
                    // tracked: the settings folded into one row (they apply to the next tracking)
                    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                    settingsTick
                    val summary = listOfNotNull(
                        stringResource(if (faces) R.string.colortools_follow_face else R.string.colortools_follow_object),
                        if (faces) null else stringResource(when (se.gendut.klipp.engine.WindowTracker.DENSITIES.indexOfFirst { kotlin.math.abs(it - se.gendut.klipp.engine.WindowTracker.density) < 0.01f }) {
                            1 -> R.string.colortools_points_dense; 2 -> R.string.colortools_points_very_dense; else -> R.string.colortools_points_normal }),
                        stringResource(if (se.gendut.klipp.engine.WindowTracker.followSize) R.string.colortools_size_follow else R.string.colortools_size_keep),
                    ).joinToString(" · ")
                    if (!busy) {
                        FoldRow(stringResource(R.string.colorpage_track_settings), summary, open, "win:trackSettings") { haptics.tick(); open = !open }
                        if (open) TrackDensityRow(onChange = { settingsTick++ }, rows = true)
                        // fix a track that drifted: drag the window into place where it went wrong, then continue tracking from there
                        // (one row, sideways when the two don't fit)
                        Row(Modifier.fillMaxWidth().sideScroll().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            ToggleChip(stringResource(R.string.colortools_correct_from_here), gs.correctTrack, { gs.correctTrack = !gs.correctTrack }, Modifier.testTag("win:correct"))
                            ToggleChip(stringResource(R.string.colortools_continue_from_here), false, {
                                gs.correctTrack = false
                                colorClip?.let { TrackService.start(ctx, gs, it, n.id, playhead(), seek, continueFrom = true) }
                            }, Modifier.testTag("win:continue"))
                        }
                        if (gs.correctTrack) winHint(stringResource(R.string.colortools_correct_hint))
                    }
                }
                if (busy && progress != null) {
                    androidx.compose.material3.LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().padding(horizontal = 0.dp, vertical = 4.dp), color = K.Primary)
                    Text(stringResource(R.string.colortools_tracking_progress, progress * 100), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 0.dp))
                }
                TrackService.message?.takeIf { !busy }?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 0.dp, vertical = 2.dp).testTag("win:trackMsg")) }
                w.track?.let { t ->
                    PropSlider(stringResource(R.string.colortools_smoothing), t.smooth * 100, 0f, 100f, 30f, { "%.0f".format(it) }, "wSmooth", lane = false,
                        onLive = { set(w.copy(track = t.withSmooth(it / 100)), true) }) { set(w.copy(track = t.withSmooth(it / 100))) }
                    if (!busy) Row(
                        Modifier.padding(vertical = 4.dp).height(44.dp).clip(RoundedCornerShape(22.dp))
                            .clickable(role = androidx.compose.ui.semantics.Role.Button) { haptics.heavy(); TrackService.clouds.remove(clip to n.id); gs.correctTrack = false; set(w.copy(track = null)) }
                            .padding(end = 10.dp).testTag("win:trackClear"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Icon(Ic.Delete, null, tint = K.Error, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.colortools_remove_tracking), color = K.Error, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        // the main control in the dock: track (again) – on the tracking part the step it is there for; cancel while it runs
        if (w.on) ToolFooter {
            if (busy) FooterButton(stringResource(R.string.colortools_cancel), Ic.Close, "win:trackCancel", onClick = TrackService.cancelAction())
            else FooterButton(
                if (w.track != null) stringResource(R.string.colortools_retrack) else stringResource(if (faces) R.string.colortools_track_face else R.string.colortools_track_object),
                if (faces) Ic.Face else Ic.Target, "win:track", primary = part == 2 && w.track == null,
            ) { colorClip?.let { TrackService.start(ctx, gs, it, n.id, playhead(), seek) } }
        }
    }
}

@Composable
private fun winHint(text: String) = Text(text, color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))

/**
 * On top of the program image on the color page: the window you drag/pinch, the dropper (tap = pick a color) and
 * the comparison with a still (split screen, drag the line).
 */
@Composable
fun GradeOverlay(gs: GradeState, modifier: Modifier = Modifier, srcOf: (Long) -> Double? = { null }) {
    val scope = rememberCoroutineScope()
    if (!gs.active) return
    val cmp = gs.compare
    if (cmp != null) {
        val original = cmp.id == Still.ORIGINAL
        val stored by produceState<ImageBitmap?>(null, cmp.id) { value = if (original) null else withContext(Dispatchers.IO) { StillStore.image(cmp) } }
        val img = if (original) gs.compareImage else stored
        Box(
            modifier.fillMaxSize().clipToBounds().testTag("compare")
                .pointerInput(cmp.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        gs.wipe = (down.position.x / size.width).coerceIn(0f, 1f)
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) break
                            gs.wipe = (ch.position.x / size.width).coerceIn(0f, 1f)
                            ch.consume()
                        }
                    }
                }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val i = img ?: return@Canvas
                val x = size.width * gs.wipe
                clipRect(right = x) {
                    val f = min(size.width / i.width, size.height / i.height)
                    val iw = (i.width * f).roundToInt(); val ih = (i.height * f).roundToInt()
                    drawRect(Color.Black, size = Size(x, size.height))
                    drawImage(i, dstOffset = IntOffset(((size.width - iw) / 2).roundToInt(), ((size.height - ih) / 2).roundToInt()), dstSize = IntSize(iw, ih))
                }
                drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
                drawCircle(Color.White, 10.dp.toPx(), Offset(x, size.height / 2))
            }
            Text(stringResource(if (original) R.string.colortools_original else R.string.colortools_still), color = Color.White, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0x99000000)).padding(horizontal = 6.dp, vertical = 2.dp))
            Text(stringResource(R.string.colortools_now), color = Color.White, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0x99000000)).padding(horizontal = 6.dp, vertical = 2.dp))
        }
    }
    val pick = gs.pick
    if (pick != null) {
        Box(
            modifier.fillMaxSize().border(2.dp, K.Primary).testTag("pickOverlay").pointerInput(pick) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val x = (down.position.x / size.width).coerceIn(0f, 1f)
                    val y = (down.position.y / size.height).coerceIn(0f, 1f)
                    gs.pick = null
                    pick(x, y)
                }
            }
        ) {
            Text(gs.pickHint, color = Color.White, fontSize = 12.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xAA000000)).padding(horizontal = 8.dp, vertical = 4.dp))
        }
        return
    }
    val we = gs.windowEdit ?: return
    val node = gs.shown(we.first)?.nodes?.firstOrNull { it.id == we.second } ?: return
    if (!node.win.on) return
    // tracked window: drawn where it is at the playhead (drags move the base position); during tracking
    // along what has been tracked so far, with the points the tracker follows
    val src = srcOf(we.first)
    val partial = TrackService.partial?.takeIf { TrackService.target == we }
    val pBase = TrackService.partialBase
    val win = (if (partial != null && pBase != null) node.win.copy(cx = pBase.cx, cy = pBase.cy, rx = pBase.rx, ry = pBase.ry, track = partial) else node.win).at(src)
    val cloud = src?.let { t -> TrackService.clouds[we]?.at(t) }
    // the clip's picture shape: a clip of another shape than the sequence lies fitted inside the frame (bars), and the
    // window is placed in its picture – drawn and grabbed there (touches anywhere in the frame still count)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val clipUri = gs.clipInfo?.invoke(we.first)?.uri
    val aspect by produceState<Float?>(null, clipUri) { value = clipUri?.let { u -> withContext(Dispatchers.IO) { StabService.aspectOf(ctx, u) } } }
    Box(
        modifier.fillMaxSize().testTag("windowOverlay").pointerInput(we) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var cur = gs.shown(we.first)?.nodes?.firstOrNull { it.id == we.second } ?: return@awaitEachGesture
                var changed = false
                var released = false
                // a handle: the width, the height or the rotation (the window as shown – its tracking included – mapped
                // back from the stabilized picture); otherwise the whole window as before
                val (w, h) = se.gendut.klipp.engine.fitIn(aspect, size.width, size.height)
                val o = Offset((size.width - w) / 2f, (size.height - h) / 2f)
                val srcT = srcOf(we.first)
                val stabA = srcT?.let { t -> gs.grades[we.first]?.stab?.let { st -> runCatching { st.transform(t, w, h) }.getOrNull() } }
                    ?.takeIf { it.a.isFinite() && it.d.isFinite() && kotlin.math.abs(it.a * it.d - it.b * it.c) > 1e-6f }
                fun unstab(p: Offset): Offset {
                    val a = stabA ?: return p
                    val inv = Affine(a.a, a.b, a.c, a.d, 0f, 0f).inverse()
                    val x = p.x - w / 2 - a.tx; val y = p.y - h / 2 - a.ty
                    return Offset(inv.a * x + inv.b * y + w / 2, inv.c * x + inv.d * y + h / 2)
                }
                val shownWin = cur.win.at(srcT)
                val handle = windowHandleAt(shownWin, unstab(down.position - o), w, h, 36.dp.toPx(), WINDOW_TURN_REACH.dp.toPx())
                if (handle != null) {
                    down.consume()
                    val base = cur.win
                    try { while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) { released = !ev.isSystemCancel(); break }
                        cur = cur.copy(win = windowByHandle(base, shownWin, handle, unstab(ch.position - o), w, h))
                        gs.liveNode(we.first, cur)
                        changed = true
                        ch.consume()
                    } } finally {
                        // (the system took the drag, or the window tool closed under the finger: the saved window again)
                        if (changed && !released) gs.dropLive()
                    }
                    if (changed && released) { gs.commitNode(we.first, cur); scope.launch { gs.endLive() } }
                    return@awaitEachGesture
                }
                try { while (true) {
                    val ev = awaitPointerEvent()
                    if (ev.changes.none { it.pressed }) { released = !ev.isSystemCancel(); break }
                    // stabilized clip: the window is drawn in the moved/rotated/zoomed image – the drag is mapped
                    // back to source image coordinates so the window follows the finger
                    val pan = srcOf(we.first)?.let { t -> gs.grades[we.first]?.stab?.let { st ->
                        runCatching { st.transform(t, w, h).inverse() }.getOrNull()
                            ?.takeIf { it.a.isFinite() && it.d.isFinite() }
                            ?.let { inv -> val v = ev.calculatePan(); Offset(inv.a * v.x + inv.b * v.y, inv.c * v.x + inv.d * v.y) }
                    } } ?: ev.calculatePan()
                    val zoom = ev.calculateZoom()
                    val turn = ev.calculateRotation()
                    if (pan != Offset.Zero || zoom != 1f || turn != 0f) {
                        val w0 = cur.win
                        val t = w0.track
                        val src = srcOf(we.first)
                        cur = cur.copy(win = if (gs.correctTrack && t != null && src != null) {
                            // correct the tracking: move the window from this frame onward
                            w0.copy(track = t.shiftFrom(src, pan.x / w, pan.y / h))
                        } else w0.copy(
                            cx = (w0.cx + pan.x / w).coerceIn(-0.5f, 1.5f),
                            cy = (w0.cy + pan.y / h).coerceIn(-0.5f, 1.5f),
                            rx = (w0.rx * zoom).coerceIn(0.01f, 1.5f),
                            ry = (w0.ry * zoom).coerceIn(0.01f, 1.5f),
                            angle = normAngle(w0.angle + turn),
                        ))
                        gs.liveNode(we.first, cur)
                        changed = true
                    }
                    ev.changes.forEach { if (it.positionChanged()) it.consume() }
                } } finally {
                    if (changed && !released) gs.dropLive()
                }
                if (changed && released) { gs.commitNode(we.first, cur); scope.launch { gs.endLive() } }
            }
        }
    ) {
        // stabilized clip: the window and points move with the image
        val stab = src?.let { t -> gs.grades[we.first]?.stab?.let { st -> { w: Float, h: Float -> st.transform(t, w, h) } } }
        Canvas(Modifier.fillMaxSize()) {
          val (pw, ph) = se.gendut.klipp.engine.fitIn(aspect, size.width.toInt(), size.height.toInt())
          translate((size.width - pw) / 2f, (size.height - ph) / 2f) {
          if (stab != null) {
              val a = stab(pw, ph)
              drawContext.canvas.nativeCanvas.concat(android.graphics.Matrix().apply {
                  // around the image center
                  setValues(floatArrayOf(a.a, a.b, a.tx + pw / 2 - a.a * pw / 2 - a.b * ph / 2,
                      a.c, a.d, a.ty + ph / 2 - a.c * pw / 2 - a.d * ph / 2, 0f, 0f, 1f))
              })
          }
          val c = Offset(win.cx * pw, win.cy * ph)
          // rotated window: drawn rotated around its center (the points below are drawn without rotation)
          rotate(win.angle, c) {
            val sz = Size(win.rx * 2 * pw, win.ry * 2 * ph)
            val tl = Offset(c.x - sz.width / 2, c.y - sz.height / 2)
            val st = Stroke(2.dp.toPx())
            val inner = (1f - win.soft * 0.5f).coerceAtLeast(0.02f)
            val outer = 1f + win.soft * 0.5f
            if (win.shape == 2) {
                drawRect(Color.White, tl, sz, style = st)
                drawRect(Color(0x88FFFFFF), Offset(c.x - sz.width * inner / 2, c.y - sz.height * inner / 2), Size(sz.width * inner, sz.height * inner), style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
                drawRect(Color(0x88FFFFFF), Offset(c.x - sz.width * outer / 2, c.y - sz.height * outer / 2), Size(sz.width * outer, sz.height * outer), style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
            } else {
                drawOval(Color.White, tl, sz, style = st)
                drawOval(Color(0x88FFFFFF), Offset(c.x - sz.width * inner / 2, c.y - sz.height * inner / 2), Size(sz.width * inner, sz.height * inner), style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
                drawOval(Color(0x88FFFFFF), Offset(c.x - sz.width * outer / 2, c.y - sz.height * outer / 2), Size(sz.width * outer, sz.height * outer), style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
            }
            drawCircle(Color.White, 5.dp.toPx(), c)
            // direction marker: shows the rotation
            if (win.angle != 0f) drawLine(Color.White, c, Offset(c.x, c.y - sz.height / 2), 1.5.dp.toPx())
            // handles: width (left, right), height (top, bottom) and the rotation above the window
            val turn = Offset(c.x, c.y - sz.height / 2 - WINDOW_TURN_REACH.dp.toPx())
            drawLine(Color(0xAAFFFFFF), Offset(c.x, c.y - sz.height / 2), turn, 1.5.dp.toPx())
            for (hp in listOf(Offset(c.x - sz.width / 2, c.y), Offset(c.x + sz.width / 2, c.y), Offset(c.x, c.y - sz.height / 2), Offset(c.x, c.y + sz.height / 2), turn)) {
                drawCircle(Color.Black.copy(alpha = 0.5f), 8.dp.toPx(), hp)
                drawCircle(if (hp == turn) K.PrimarySoft else Color.White, 6.5.dp.toPx(), hp)
            }
          }
            // point cloud: a small plus sign per point (yellow when tracking is uncertain), with a dark outline
            cloud?.pts?.let { p ->
                val col = if (cloud.q < 0.35f) Color(0xFFFFC857) else Color(0xFF7DFFB0)
                val a = 3.5.dp.toPx()
                val w1 = 1.5.dp.toPx()
                for (i in 0 until p.size / 2) {
                    val x = p[2 * i] * pw; val y = p[2 * i + 1] * ph
                    drawLine(Color(0xAA000000), Offset(x - a - 1, y), Offset(x + a + 1, y), w1 + 2f)
                    drawLine(Color(0xAA000000), Offset(x, y - a - 1), Offset(x, y + a + 1), w1 + 2f)
                    drawLine(col, Offset(x - a, y), Offset(x + a, y), w1)
                    drawLine(col, Offset(x, y - a), Offset(x, y + a), w1)
                }
            }
          }
        }
    }
}

/** How far above a color window its rotation handle sits (dp). */
internal const val WINDOW_TURN_REACH = 30f

/** A color window's handle: its width (left/right edge), its height (top/bottom edge) or its rotation. */
internal enum class WindowHandle { WIDTH, HEIGHT, TURN }

/**
 * The handle of window [win] (as shown, in a picture [w] × [h] px) under [p], within [reach] px; the rotation handle
 * lies [turnReach] px above the window's top edge, all turned with the window.
 */
internal fun windowHandleAt(win: Window, p: Offset, w: Float, h: Float, reach: Float, turnReach: Float): WindowHandle? {
    val c = Offset(win.cx * w, win.cy * h)
    val a = Math.toRadians(win.angle.toDouble()); val cs = kotlin.math.cos(a).toFloat(); val sn = kotlin.math.sin(a).toFloat()
    fun at(lx: Float, ly: Float) = Offset(c.x + lx * cs - ly * sn, c.y + lx * sn + ly * cs)
    val rx = win.rx * w; val ry = win.ry * h
    val all = listOf(at(-rx, 0f) to WindowHandle.WIDTH, at(rx, 0f) to WindowHandle.WIDTH, at(0f, -ry) to WindowHandle.HEIGHT,
        at(0f, ry) to WindowHandle.HEIGHT, at(0f, -ry - turnReach) to WindowHandle.TURN)
    // (the window's center nearer than any handle: the whole window, as before – a small window's middle lies within reach)
    val toCenter = (c - p).getDistance()
    return all.minByOrNull { (it.first - p).getDistance() }?.takeIf { (it.first - p).getDistance().let { d -> d <= reach && d < toCenter } }?.second
}

/**
 * Window [base] (its own values; [shown] = as drawn at the playhead, its tracking applied) with [handle] dragged to [p]:
 * the size or angle shown follows the finger, stored as the base value (the tracking's scale and rotation stay on top).
 */
internal fun windowByHandle(base: Window, shown: Window, handle: WindowHandle, p: Offset, w: Float, h: Float): Window {
    val c = Offset(shown.cx * w, shown.cy * h)
    val a = Math.toRadians(shown.angle.toDouble()); val cs = kotlin.math.cos(a).toFloat(); val sn = kotlin.math.sin(a).toFloat()
    val dx = p.x - c.x; val dy = p.y - c.y
    // in the window's own axes
    val lx = dx * cs + dy * sn; val ly = -dx * sn + dy * cs
    val scale = if (base.rx > 1e-6f) shown.rx / base.rx else 1f
    return when (handle) {
        WindowHandle.WIDTH -> base.copy(rx = (kotlin.math.abs(lx) / w / scale.coerceAtLeast(1e-3f)).coerceIn(0.01f, 1.5f))
        WindowHandle.HEIGHT -> base.copy(ry = (kotlin.math.abs(ly) / h / scale.coerceAtLeast(1e-3f)).coerceIn(0.01f, 1.5f))
        WindowHandle.TURN -> {
            // clockwise from straight up, as the window's angle
            val shownAngle = Math.toDegrees(kotlin.math.atan2(dx.toDouble(), -dy.toDouble())).toFloat()
            base.copy(angle = normAngle(base.angle + (shownAngle - shown.angle)))
        }
    }
}

// ------------------------------------------------------------------ stills gallery

/** A saved still: the graded image and the grade that produced it. */
data class Still(val id: String, val label: String, val time: Long, val grade: ClipGrade) {
    companion object {
        /** Not a still in the gallery: the clip itself without its grade ([GradeState.compareImage]). */
        const val ORIGINAL = "original"
    }
}

/** The gallery, saved in the app's files (shared by all projects). */
object StillStore {
    val stills = mutableStateListOf<Still>()
    private var dir: File? = null

    private val writes = kotlinx.coroutines.sync.Mutex()

    suspend fun init(context: Context) = writes.withLock {
        if (dir == null) {
            val d = File(context.filesDir, "stills")
            val loaded = withContext(Dispatchers.IO) { load(d) }
            dir = d
            stills.addAll(loaded)
        }
    }

    /** For tests: a separate folder. */
    fun initAt(d: File) { val loaded = load(d); dir = d; stills.clear(); stills.addAll(loaded) }

    private fun load(d: File): List<Still> {
        if (!d.isDirectory && !d.mkdirs()) throw java.io.IOException("Gallery unavailable")
        val file = File(d, "index.json")
        if (!file.exists()) return emptyList()
        // A broken index must not be overwritten as if it were an empty gallery.
        val a = JSONArray(file.readText())
        val seen = HashSet<String>()
        return buildList {
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank() || File(id).name != id || !File(d, "$id.jpg").isFile) continue
                val grade = runCatching { ClipGrade.fromJson(o.optJSONObject("grade")) }.getOrNull() ?: continue
                if (seen.add(id)) add(Still(id, o.optString("label"), o.optLong("time"), grade))
            }
        }
    }

    private fun save(d: File, entries: List<Still>) {
        val a = JSONArray()
        entries.forEach { a.put(JSONObject().put("id", it.id).put("label", it.label).put("time", it.time).put("grade", it.grade.toJson())) }
        se.gendut.klipp.engine.DiskPairIo.writeText(File(d, "index.json"), a.toString())
    }

    /** Serialize the index and publish to Compose only after the atomic write. */
    suspend fun add(img: Bitmap, label: String, grade: ClipGrade): Still = writes.withLock {
        val d = checkNotNull(dir)
        val s = Still("still_" + java.util.UUID.randomUUID(), label, System.currentTimeMillis(), grade)
        val next = listOf(s) + stills.toList()
        withContext(kotlinx.coroutines.NonCancellable) {
            withContext(Dispatchers.IO) {
                val file = File(d, s.id + ".jpg")
                try {
                    file.outputStream().use {
                        if (!img.compress(Bitmap.CompressFormat.JPEG, 90, it)) throw java.io.IOException("JPEG encoding failed")
                        it.fd.sync()
                    }
                    save(d, next)
                } catch (failure: Throwable) {
                    file.delete()
                    throw failure
                }
            }
            stills.add(0, s)
        }
        s
    }

    suspend fun delete(s: Still) = writes.withLock {
        val d = checkNotNull(dir)
        if (stills.none { it.id == s.id }) return@withLock
        val next = stills.filterNot { it.id == s.id }
        withContext(kotlinx.coroutines.NonCancellable) {
            withContext(Dispatchers.IO) {
                save(d, next)
                File(d, s.id + ".jpg").delete()
            }
            stills.removeAll { it.id == s.id }
            Unit
        }
    }

    fun image(s: Still, thumbnail: Boolean = false): ImageBitmap? = runCatching {
        val path = File(dir, s.id + ".jpg").absolutePath
        val options = BitmapFactory.Options()
        if (thumbnail) {
            options.inJustDecodeBounds = true
            BitmapFactory.decodeFile(path, options)
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 480) options.inSampleSize *= 2
        }
        BitmapFactory.decodeFile(path, options)?.asImageBitmap()
    }.getOrNull()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StillsRow(gs: GradeState, onGrab: () -> Unit, onMenu: (Still) -> Unit) {
    androidx.compose.foundation.lazy.LazyRow(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = "grab") {
            Column(
                Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp)).background(K.SurfaceHigh).combinedClickable(onClick = onGrab).testTag("grabStill"),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                androidx.compose.material3.Icon(Ic.Still, null, tint = K.OnSurface, modifier = Modifier.size(20.dp))
                Text(stringResource(R.string.colortools_grab_still), color = K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        items(StillStore.stills, key = { it.id }) { s ->
            val img by produceState<ImageBitmap?>(null, s.id) { value = withContext(Dispatchers.IO) { StillStore.image(s, thumbnail = true) } }
            val on = gs.compare?.id == s.id
            Box(
                Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(if (on) 20.dp else 16.dp)).background(K.SurfaceHighest)
                    .border(if (on) 3.dp else 0.dp, if (on) K.Primary else Color.Transparent, RoundedCornerShape(if (on) 20.dp else 16.dp))
                    .combinedClickable(onClick = { gs.compare = if (on) null else s }, onLongClick = { onMenu(s) })
                    .testTag("still:${s.id}"),
            ) {
                img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (on) Text(stringResource(R.string.colortools_compare), color = Color.White, fontSize = 9.sp, modifier = Modifier.align(Alignment.BottomStart).background(Color(0x99000000)).padding(horizontal = 4.dp))
            }
        }
    }
}

// ------------------------------------------------------------------ program image (for scopes)

/**
 * Grabs the program image as actually displayed (the player's video surface, with grade and look from the GPU) via PixelCopy.
 * null if no video surface is found or the copy fails.
 */
suspend fun captureProgram(root: android.view.View, width: Int = 256): Bitmap? {
    val sv = findSurfaceView(root) ?: return null
    if (sv.width <= 0 || sv.height <= 0 || !sv.holder.surface.isValid) return null
    val h = (width.toFloat() * sv.height / sv.width).roundToInt().coerceAtLeast(1)
    val bmp = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
    return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        runCatching {
            android.view.PixelCopy.request(sv, bmp, { r -> if (cont.isActive) cont.resumeWith(Result.success(if (r == android.view.PixelCopy.SUCCESS) bmp else null)) },
                android.os.Handler(android.os.Looper.getMainLooper()))
        }.onFailure { if (cont.isActive) cont.resumeWith(Result.success(null)) }
    }
}

private fun findSurfaceView(v: android.view.View): android.view.SurfaceView? {
    if (v is android.view.SurfaceView && v.isShown) return v
    if (v is android.view.ViewGroup) for (i in 0 until v.childCount) findSurfaceView(v.getChildAt(i))?.let { return it }
    return null
}

/** Angle in degrees within −180..180. */
internal fun normAngle(a: Float): Float {
    var x = a % 360f
    if (x > 180f) x -= 360f
    if (x < -180f) x += 360f
    return x
}

/**
 * Clip stabilization (on the color page): the whole image's motion is tracked from the clip's
 * start to end with the same tracker as the windows, then the path is smoothed during playback.
 */
object StabService {
    var progress by androidx.compose.runtime.mutableStateOf<Float?>(null)
        private set
    var target by androidx.compose.runtime.mutableStateOf<Long?>(null)
        private set
    var message by androidx.compose.runtime.mutableStateOf<String?>(null)
    /** The work running (or last run) analyzes for motion blur, not for stabilization: its card shows the meter and the message. */
    var forBlur by androidx.compose.runtime.mutableStateOf(false)
        private set
    private val scope = kotlinx.coroutines.MainScope()
    private var job: kotlinx.coroutines.Job? = null

    /** [blurOnly]: only the camera's movement is analyzed, for motion blur. */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun start(ctx: Context, gs: GradeState, c: ColorClip, strength: Float, mode: Int = 0, maxZoom: Float = 1.2f, blurOnly: Boolean = false) {
        val uri = c.uri ?: run { message = Str.t(R.string.colortools_clip_file_missing); return }
        cancel()
        val lo = c.srcIn
        val hi = c.srcIn + (c.end - c.start) * kotlin.math.abs(c.speed)
        target = c.id
        progress = 0f
        message = null
        forBlur = blurOnly
        // (the project's grades the clip is in: the result lands only there, on this clip – see GradeState.publish)
        val session = gs.session
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            // (this job: a later one replaces it – what it says at its end or late is said only while it is still the job, F108)
            val self = coroutineContext.job
            fun ours() = job === self
            try {
                self.ensureActive()
                val t0 = System.nanoTime()
                // whole-image motion frame by frame (new points in every frame, across the whole image)
                if (blurOnly) {
                    // motion blur: the camera path and the motion of every part of the picture, from the same frames
                    val id = se.gendut.klipp.engine.MotionFlow.newId()
                    val (path, w) = se.gendut.klipp.engine.WindowTracker.cameraPath(ctx, uri, lo, hi,
                        flow = { rot -> se.gendut.klipp.engine.MotionFlow.Writer(se.gendut.klipp.engine.MotionFlow.file(ctx, id), rot) }) { p -> scope.launch { if (ours() && self.isActive) progress = p } }
                    val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { w?.close() == true }
                    val kept = gs.publish(session, c) { g -> g.copy(mblur = se.gendut.klipp.engine.MotionBlur(path.withSmooth(0f), g.mblur?.shutter ?: 180f, if (saved) id else null)) }
                    if (!kept) {
                        message = Str.t(R.string.analysis_not_kept)
                        if (saved) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.MotionFlow.file(ctx, id).delete() }
                    }
                    return@launch
                }
                val path = se.gendut.klipp.engine.WindowTracker.cameraPath(ctx, uri, lo, hi) { p -> scope.launch { if (ours() && self.isActive) progress = p } }.first
                val st = se.gendut.klipp.engine.Stabilization(path.withSmooth(0f), strength, mode, maxZoom)
                // the path is solved (and the zoom computed) here, not when the first frame is drawn
                val aspect = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { aspectOf(ctx, uri) } ?: (16f / 9f)
                val z = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { st.zoom(aspect) }
                // (another project's clip with the same number, or another clip under it after an Undo: not this one's path)
                if (!gs.publish(session, c) { it.copy(stab = st) }) { message = Str.t(R.string.analysis_not_kept); return@launch }
                message = Str.t(R.string.colortools_stabilized, path.end - path.t0, (System.nanoTime() - t0) / 1e9, (z - 1f) * 100f) +
                    (if (z >= st.maxZoom - 0.001f && st.maxZoom > 1f) " " + Str.t(R.string.colortools_stab_zoom_cap) else "")
            } catch (e: Throwable) {
                val stopped = e is kotlinx.coroutines.CancellationException || !self.isActive
                if (ours()) message = if (stopped) Str.t(if (left === self) R.string.analysis_left_project
                        else if (blurOnly) R.string.colortools_motion_blur_cancelled else R.string.colortools_stab_cancelled)
                    else Str.t(if (blurOnly) R.string.colortools_motion_blur_failed else R.string.colortools_stab_failed, e.message ?: e.javaClass.simpleName)
                if (e is kotlinx.coroutines.CancellationException) throw e
            } finally {
                if (left === self) left = null
                if (ours()) { progress = null; target = null; job = null }
            }
        }
    }

    fun cancel() { job?.cancel() }

    /** The analysis stopped by [leave] (its message says why). */
    private var left: kotlinx.coroutines.Job? = null

    /** The project is being left: an analysis running for it stops, and the last one's message goes. */
    fun leave() {
        message = null
        job?.let { left = it; it.cancel() }
    }

    /** Image aspect in display orientation (width/height). */
    internal fun aspectOf(ctx: Context, uri: android.net.Uri): Float? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setSource(ctx, uri)
            val w = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toFloat()
            val h = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toFloat()
            val rot = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w == null || h == null || w <= 0f || h <= 0f) null else if (rot % 180 != 0) h / w else w / h
        } finally { r.release() }
    }.getOrNull()
}

/** Stabilize the clip, strength, remove; and the motion blur card ([blurOnly]: only that, [stabOnly]: only the stabilization). */
@Composable
fun StabilizeCard(gs: GradeState, clip: ColorClip, blurOnly: Boolean = false, stabOnly: Boolean = !blurOnly) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val haptics = rememberHaptics()
    val st = gs.of(clip.id).stab
    val busy = StabService.target == clip.id
    // (which card the running analysis belongs to: its meter and its message are shown there)
    val stabBusy = busy && !StabService.forBlur
    val blurBusy = busy && StabService.forBlur
    if (!blurOnly) PanelCard(Modifier.padding(top = 12.dp), title = stringResource(R.string.colortools_stabilization)) {
        if (st == null && !stabBusy) {
            Text(stringResource(R.string.colortools_stab_intro),
                color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))
        }
        // (the file replaced since the analysis: the settings are here, the path isn't – F08)
        if (st?.needsAnalysis == true && !stabBusy) {
            Text(stringResource(R.string.colortools_analysis_source_replaced), color = K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp).testTag("stab:again"))
        }
        val p = StabService.progress
        if (stabBusy && p != null) {
            androidx.compose.material3.LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp), color = K.Primary)
            PillButton(stringResource(R.string.colortools_cancel), { StabService.cancel() }, Modifier.padding(horizontal = 14.dp, vertical = 4.dp).testTag("stab:cancel"), icon = Ic.Close, filled = false)
        } else if (!busy) {
            androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(if (st == null) stringResource(R.string.colortools_stabilize_clip) else stringResource(R.string.colortools_restabilize), { haptics.confirm(); StabService.start(ctx, gs, clip, st?.strength ?: 0.6f, st?.mode ?: 0, st?.maxZoom ?: 1.2f) },
                    Modifier.testTag("stab:start"), icon = Ic.Target)
                if (st != null) PillButton(stringResource(R.string.colortools_remove), { haptics.tick(); gs.set(clip.id, gs.of(clip.id).copy(stab = null)) }, Modifier.testTag("stab:clear"), icon = Ic.Delete, filled = false)
            }
        }
        if (st != null && !busy) {
            // the new path is solved on a background thread (with the video's aspect) before it is committed – not at the first
            // frame on the main or graphics thread; only the latest change is committed
            val solve = rememberCoroutineScope()
            val job = androidx.compose.runtime.remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
            fun apply(ns: se.gendut.klipp.engine.Stabilization) {
                job[0]?.cancel()
                job[0] = solve.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        val a = clip.uri?.let { StabService.aspectOf(ctx, it) } ?: (16f / 9f)
                        ns.zoom(a)
                    }
                    gs.set(clip.id, gs.of(clip.id).copy(stab = ns))
                }
            }
            ConnectedToggleGroup(listOf(stringResource(R.string.colortools_smooth_camera), stringResource(R.string.colortools_tripod)), st.mode, { haptics.tick(); apply(st.withMode(it)) },
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp), tag = { "stab:mode$it" })
            PropSlider(if (st.mode == 1) stringResource(R.string.colortools_softness_at_cap) else stringResource(R.string.colortools_strength), st.strength * 100, 0f, 100f, 60f, { "%.0f".format(it) }, "stabStrength", lane = false,
                onLive = {}) { apply(st.withStrength(it / 100)) }
            PropSlider(stringResource(R.string.colortools_max_zoom), (st.maxZoom - 1f) * 100, 0f, 40f, 20f, { "%.0f %%".format(it) }, "stabZoom", lane = false,
                onLive = {}) { apply(st.withMaxZoom(1f + it / 100)) }
        }
        StabService.message?.takeIf { !busy && !StabService.forBlur }?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp).testTag("stab:msg")) }
    }
    val mb = gs.of(clip.id).mblur
    if (!stabOnly) PanelCard(Modifier.padding(top = 12.dp), title = stringResource(R.string.colortools_motion_blur)) {
        // the analysis running: how far it has come, and a way out
        val p = StabService.progress
        if (blurBusy && p != null) {
            Text(stringResource(R.string.colortools_motion_blur_analyzing, (p * 100).toInt().coerceIn(0, 100)), color = K.OnSurface, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 18.dp).padding(top = 6.dp).testTag("mblur:progress"))
            androidx.compose.material3.LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp), color = K.Primary)
            PillButton(stringResource(R.string.colortools_cancel), { StabService.cancel() }, Modifier.padding(horizontal = 14.dp, vertical = 4.dp).testTag("mblur:cancel"), icon = Ic.Close, filled = false)
        }
        if (mb == null) {
            Text(stringResource(R.string.colortools_motion_blur_intro),
                color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))
            if (!busy) PillButton(stringResource(R.string.colortools_motion_blur_add), {
                haptics.tick()
                // (also for a stabilized clip, whose camera path is known: the blur follows every part of the picture)
                StabService.start(ctx, gs, clip, 0f, blurOnly = true)
            }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("mblur:add"), icon = Ic.Target)
        } else {
            // made before the blur followed every part of the picture (or its analysis is not on this phone): offered again
            val flowHere = remember(mb.flow) { mb.flow?.let { se.gendut.klipp.engine.MotionFlow.file(ctx, it).isFile } == true }
            if (!flowHere && !busy) {
                Text(stringResource(if (mb.needsAnalysis) R.string.colortools_analysis_source_replaced else R.string.colortools_motion_blur_camera_only), color = K.OnSurfaceVar, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp).testTag(if (mb.needsAnalysis) "mblur:again" else "mblur:cameraOnly"))
                PillButton(stringResource(R.string.colortools_motion_blur_analyze), { haptics.tick(); StabService.start(ctx, gs, clip, 0f, blurOnly = true) },
                    Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("mblur:analyze"), icon = Ic.Target, filled = false)
            }
            PropSlider(stringResource(R.string.colortools_shutter_angle), mb.shutter, se.gendut.klipp.engine.MotionBlur.MIN_SHUTTER, se.gendut.klipp.engine.MotionBlur.MAX_SHUTTER, 180f, { "%.0f°".format(it) }, "mblurShutter", lane = false,
                onLive = {}) { gs.set(clip.id, gs.of(clip.id).copy(mblur = mb.withShutter(it))) }
            if (!blurBusy) PillButton(stringResource(R.string.colortools_remove), { haptics.tick(); gs.set(clip.id, gs.of(clip.id).copy(mblur = null)) },
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("mblur:remove"))
        }
        StabService.message?.takeIf { !busy && StabService.forBlur }?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp).testTag("mblur:msg")) }
    }
}


/** How many points the tracker follows: normal, dense, very dense (saved; used by every tracking in the app). */
@Composable
fun TrackDensityRow(
    /** Offer Follow: Object / Face (corner pins follow surfaces: points only). */ follow: Boolean = true, onChange: () -> Unit = {},
    /** Each setting on one line, its name at the left and its choices at the right (the color page's window tool). */
    rows: Boolean = false,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // what to follow: points on any object, or a face (found anew in every frame – keeps up with a turning head)
    val faces = follow && se.gendut.klipp.engine.WindowTracker.faces
    if (rows) {
        var dens by remember { mutableStateOf(se.gendut.klipp.engine.WindowTracker.density) }
        var size by remember { mutableStateOf(se.gendut.klipp.engine.WindowTracker.followSize) }
        val all = se.gendut.klipp.engine.WindowTracker.DENSITIES
        if (follow) OptionRow(stringResource(R.string.colortools_track_follow)) {
            PillGroup(listOf(stringResource(R.string.colortools_follow_object), stringResource(R.string.colortools_follow_face)),
                if (faces) 1 else 0, { i -> AppPrefs.setTrackFaces(ctx, i == 1); onChange() }, tag = { "trackFollow:$it" }, compact = true)
        }
        if (faces) Text(stringResource(R.string.colortools_follow_face_hint), color = K.Outline, fontSize = 11.sp)
        if (!faces) OptionRow(stringResource(R.string.colortools_track_points_short)) {
            PillGroup(listOf(stringResource(R.string.colortools_points_normal), stringResource(R.string.colortools_points_dense), stringResource(R.string.colortools_points_very_dense)),
                all.indexOfFirst { kotlin.math.abs(it - dens) < 0.01f }.coerceAtLeast(0), { i -> dens = all[i]; AppPrefs.setTrackDensity(ctx, all[i]); onChange() }, tag = { "trackPts:$it" }, compact = true)
        }
        OptionRow(stringResource(R.string.colortools_track_size)) {
            PillGroup(listOf(stringResource(R.string.colortools_size_follow), stringResource(R.string.colortools_size_keep)),
                if (size) 0 else 1, { i -> size = i == 0; AppPrefs.setTrackFollowSize(ctx, i == 0); onChange() }, tag = { "trackSize:$it" }, compact = true)
        }
        return
    }
    if (follow) Text(stringResource(R.string.colortools_track_follow), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 16.dp, top = 8.dp))
    if (follow) ConnectedToggleGroup(listOf(stringResource(R.string.colortools_follow_object), stringResource(R.string.colortools_follow_face)),
        if (faces) 1 else 0, { i -> AppPrefs.setTrackFaces(ctx, i == 1); onChange() },
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), tag = { "trackFollow:$it" }, icons = listOf(Ic.Target, Ic.Face))
    if (faces) Text(stringResource(R.string.colortools_follow_face_hint), color = K.Outline, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 18.dp))
    var d by remember { mutableStateOf(se.gendut.klipp.engine.WindowTracker.density) }
    val ds = se.gendut.klipp.engine.WindowTracker.DENSITIES
    if (!faces) Text(stringResource(R.string.colortools_track_points), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 16.dp, top = 8.dp))
    if (!faces) ConnectedToggleGroup(listOf(stringResource(R.string.colortools_points_normal), stringResource(R.string.colortools_points_dense), stringResource(R.string.colortools_points_very_dense)),
        ds.indexOfFirst { kotlin.math.abs(it - d) < 0.01f }.coerceAtLeast(0), { i -> d = ds[i]; AppPrefs.setTrackDensity(ctx, ds[i]); onChange() },
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), tag = { "trackPts:$it" })
    // size: follow the object's size, or keep it (a turning head reads as shrinking to a point tracker)
    var follow by remember { mutableStateOf(se.gendut.klipp.engine.WindowTracker.followSize) }
    Text(stringResource(R.string.colortools_track_size), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
    ConnectedToggleGroup(listOf(stringResource(R.string.colortools_size_follow), stringResource(R.string.colortools_size_keep)),
        if (follow) 0 else 1, { i -> follow = i == 0; AppPrefs.setTrackFollowSize(ctx, i == 0); onChange() },
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), tag = { "trackSize:$it" })
}
