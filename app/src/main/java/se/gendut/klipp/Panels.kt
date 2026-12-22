package se.gendut.klipp

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.annotation.StringRes
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.log10

/** Color correction – values −1..1, Animatable so presets can spring in. */
class ColorGrade {
    val exposure = Animatable(0f)
    val contrast = Animatable(0f)
    val temp = Animatable(0f)
    val tint = Animatable(0f)
    val sat = Animatable(0f)
    val all get() = listOf(exposure, contrast, temp, tint, sat)
    var lutName by mutableStateOf<String?>(null)
    val lutMix = Animatable(1f)
    /** Tetrahedral (high quality) or trilinear interpolation of the LUT. */
    var tetra by mutableStateOf(true)
}

/**
 * The mixer: a strip per audio track (index 0 = A1 … up to MAX_AUDIO_TRACKS; the sequence's tracks are shown) and the
 * master ([MASTER], after them).
 */
class AudioMix {
    companion object {
        /** The master strip's index (after every possible audio track). */
        const val MASTER = MAX_AUDIO_TRACKS
        private const val STRIPS = MASTER + 1
    }
    val gains = List(STRIPS) { Animatable(0.75f) } // 0.75 = 0 dB
    val levels = List(STRIPS) { Animatable(0f) }
    /** The fader is held by a finger right now – automation must not yank it then. */
    val dragging = BooleanArray(STRIPS)
    val mute = mutableStateListOf(*Array(STRIPS) { false })
    val solo = mutableStateListOf(*Array(STRIPS) { false })
    var role by mutableIntStateOf(0)
    /** Called when a strip has finished changing (fader released, mute/solo) – index 0 = A1, 1 = A2 …, [MASTER] = mix. */
    var onCommit: (Int) -> Unit = {}
    /**
     * Called when a track's Mute or Solo changed: the flags alone – the level isn't written with them (the alpha.15
     * review's F03: a track above the fader's top, +2.5 dB, was lowered to it by pressing Mute).
     */
    var onFlags: (Int) -> Unit = {}
    /**
     * Mix normalization (dB), set by the loudness measurement; applied on top of the master fader. The raise that keeps
     * the mix's true peaks under −1 dBTP – what every sound path plays.
     */
    var normDb by mutableFloatStateOf(0f)
    /**
     * The normalization's raise past the peaks (dB, ≥ 0), with a true-peak limiter on the whole mix: what takes a mix
     * whose peaks stood in the way to its target. The continuous mix's alone (a project the old path plays gets [normDb]).
     */
    var normBoostDb by mutableFloatStateOf(0f)
    /** The loudness target chosen (LUFS), kept with the project. */
    var normTarget by mutableFloatStateOf(-14f)
    /** A normalization is on (a raise, a limiter or both). */
    val normalized: Boolean get() = kotlin.math.abs(normDb) > 0.05f || normBoostDb > 0.05f
    /**
     * Fader 0..1 where 0.75 = 0 dB. The master fader ([MASTER]) has a square law (reaches +5 dB). (Where the fader is going:
     * it springs after the finger, and a release must save where it was let go, not where the spring had got to.)
     */
    fun db(i: Int): Double {
        val g = gains[i].targetValue
        if (g < 0.001f) return -60.0
        return (if (i == MASTER) 40.0 else 20.0) * log10((g / 0.75f).toDouble())
    }
}

fun dbToFader(db: Double): Float = if (db <= -59.9) 0f else (0.75 * Math.pow(10.0, db / 20.0)).toFloat().coerceIn(0f, 1f)

enum class TitleStyle(@StringRes val labelRes: Int) {
    SLIDE(R.string.panels_style_slide), BOUNCE(R.string.panels_style_bounce), SCALE(R.string.panels_style_scale);

    val label: String get() = Str.t(labelRes)
}

class TitleState {
    var name by mutableStateOf("Anna Berg")
    var role by mutableStateOf(Str.t(R.string.panels_title_role_default))
    var style by mutableStateOf(TitleStyle.BOUNCE)
    var previewKey by mutableIntStateOf(0)
    var template by mutableIntStateOf(0)
}

fun gainToDb(g: Float, squared: Boolean = false): String {
    if (g <= 0.001f) return "−∞"
    val db = (if (squared) 40f else 20f) * log10(g / 0.75f)
    return (if (db >= 0) "+" else "−") + "%.1f".format(abs(db))
}

@Composable
fun PanelTitle(text: String, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = K.OnSurface, fontSize = 22.sp, lineHeight = 28.sp, fontFamily = Type.Heavy, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        trailing()
    }
}

/**
 * Small "chip" button with a springy press and shape change when selected. What is chosen or switched on has the
 * accent container, like every choice in the app; an action chip is never selected and stays neutral.
 * [tight] = the chips share a row's width between them: less air beside the text.
 */
@Composable
fun SpringChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selectedColor: Color = K.Primary,
    selectedText: Color = K.OnPrimary,
    tight: Boolean = false,
) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val radius by animateDpAsState(if (selected) 22.dp else 10.dp, androidx.compose.animation.core.spring(0.5f, 500f), label = "r")
    val bg by animateColorAsState(if (selected) selectedColor else Color.Transparent, label = "bg")
    Box(
        modifier
            .pressPop(src, 0.9f)
            .height(if (LocalClipSheet.current) 38.dp else 44.dp)
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .border(1.dp, if (selected) bg else K.OutlineVar, RoundedCornerShape(radius))
            .clickable(interactionSource = src, indication = null) {
                haptics.tick()
                onClick()
            }
            .padding(horizontal = if (tight) 4.dp else 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (selected) selectedText else K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/**
 * A slider of the timeline look: the same slider as every other property ([PropSlider]); the value is the look's own
 * (an [Animatable], so a preset can spring in), and the app saves it and makes the undo step once it has rested.
 */
@Composable
private fun LookSlider(
    label: String, tag: String, value: Animatable<Float, *>, scope: CoroutineScope, bipolar: Boolean = true, default: Float = 0f,
    format: (Float) -> String = { v -> (if (v > 0.005f) "+" else if (v < -0.005f) "−" else "") + "%.0f".format(abs(v) * 100) },
) {
    PropSlider(label, value.value, if (bipolar) -1f else 0f, 1f, default, format, tag, onLive = { v -> scope.launch { value.snapTo(v) } }) { v ->
        scope.launch { value.snapTo(v) }
    }
}

@Composable
fun ColorPanel(grade: ColorGrade, onImportLut: (() -> Unit)? = null, scroll: Boolean = true) {
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    var lut by remember { mutableIntStateOf(0) }
    fun preset(vals: List<Float>) {
        haptics.confirm()
        grade.all.forEachIndexed { i, a ->
            scope.launch {
                delay(i * 45L)
                a.animateTo(vals[i], Springs.pop())
            }
        }
    }
    // inside the color page (which already scrolls) the panel must not scroll itself – nested scrolling crashes
    Column(if (scroll) Modifier.fillMaxSize().verticalScroll(rememberScrollState()) else Modifier.fillMaxWidth()) {
        val reset = @Composable { SpringChip(stringResource(R.string.panels_reset), false, { lut = 0; preset(listOf(0f, 0f, 0f, 0f, 0f)) }) }
        if (scroll) PanelTitle(stringResource(R.string.panels_color)) { reset() }
        // inside the color page the top bar names the page: here only what this part is – the timeline's look
        else Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.colortools_look), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            reset()
        }
        androidx.compose.foundation.layout.FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val luts = listOf(R.string.panels_preset_none, R.string.panels_preset_warm, R.string.panels_preset_cool, R.string.panels_preset_film, R.string.panels_preset_bw)
            val vals = listOf(
                listOf(0f, 0f, 0f, 0f, 0f),
                listOf(0.1f, 0.15f, 0.55f, 0.1f, 0.15f),
                listOf(0f, 0.2f, -0.6f, -0.05f, -0.1f),
                listOf(-0.15f, 0.45f, 0.2f, -0.15f, -0.35f),
                listOf(0f, 0.35f, 0f, 0f, -1f),
            )
            luts.forEachIndexed { i, l -> SpringChip(stringResource(l), lut == i, { lut = i; preset(vals[i]) }) }
        }
        Spacer(Modifier.height(8.dp))
        SectionLabel("LUT")
        Row(
            Modifier.sideScroll().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SpringChip(stringResource(R.string.panels_lut_none), grade.lutName == null, { grade.lutName = null })
            for (n in se.gendut.klipp.engine.LutStore.names) {
                SpringChip(Str.name(n), grade.lutName == n, { grade.lutName = n; scope.launch { grade.lutMix.snapTo(0f); grade.lutMix.animateTo(1f, Springs.settle()) } })
            }
            if (onImportLut != null) SpringChip(stringResource(R.string.panels_lut_import), false, onImportLut)
        }
        if (grade.lutName != null) {
            LookSlider(stringResource(R.string.panels_lut_strength), "lookLut", grade.lutMix, scope, bipolar = false, default = 1f, format = { "%.0f %%".format(it * 100) })
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SpringChip(stringResource(R.string.panels_lut_tetra), grade.tetra, { grade.tetra = true })
                SpringChip(stringResource(R.string.panels_lut_trilinear), !grade.tetra, { grade.tetra = false })
                Text(stringResource(if (grade.tetra) R.string.panels_lut_tetra_desc else R.string.panels_lut_trilinear_desc), color = K.OnSurfaceVar, fontSize = 12.sp)
            }
        }
        SectionLabel(stringResource(R.string.panels_tone))
        LookSlider(stringResource(R.string.panels_exposure), "lookExposure", grade.exposure, scope)
        LookSlider(stringResource(R.string.panels_contrast), "lookContrast", grade.contrast, scope)
        SectionLabel(stringResource(R.string.panels_white_balance))
        LookSlider(stringResource(R.string.panels_temperature), "lookTemp", grade.temp, scope)
        LookSlider(stringResource(R.string.panels_tint), "lookTint", grade.tint, scope)
        SectionLabel(stringResource(R.string.panels_creative))
        LookSlider(stringResource(R.string.panels_saturation), "lookSat", grade.sat, scope)
        // (on its own the page ends clear of the bar; inside the color page that page makes the room)
        if (scroll) Spacer(Modifier.height(LocalBarSpace.current + 36.dp))
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = LocalSliderInset.current, top = 12.dp, bottom = 2.dp)
    )
}

/** The mixer's hooks into the project (null in prototype mode). */
class AudioTools(
    /** The audio tracks A1, A2 … (strips, automation, effects). */
    val tracks: () -> List<se.gendut.klipp.engine.TrackSnap>,
    /** Keyframe on/off at the playhead for track i (value = the fader's). */
    val toggleKf: (Int, Double, Double) -> Unit,
    val clearKf: (Int) -> Unit,
    /** Measure the mix loudness (LUFS, true peak, LRA) – the mix before the master fader and the normalization. */
    val measure: suspend () -> Result<Triple<Double, Double, Double>>,
    /**
     * The loudness of the mix as it plays and exports – through the continuous mix, at master gain `master` with the
     * normalization's raise `boostDb` past the peaks and its limiter. Fails (MixNotContinuous) for a project the old path plays.
     */
    val measureMix: (suspend (master: Float, boostDb: Float) -> Result<Triple<Double, Double, Double>>)? = null,
    /**
     * What a loudness measurement depends on besides the master (the project load and its audio: tracks, clips, effects):
     * a measurement taken under another is out of date (the alpha.14 review's B12). Null: never out of date (tests).
     */
    val audioKey: (() -> Any?)? = null,
    val voiceOver: VoiceOverUi,
    /** Automatic ducking: the music on track i is lowered x dB under the speech on the other tracks (number of ducked clips). */
    val duck: suspend (Int, Double) -> Result<Int> = { _, _ -> Result.success(0) },
    /** Remove the ducking on track i. */
    val unduck: suspend (Int) -> Result<Int> = { Result.success(0) },
    /** Place a sound effect (file, name, seconds) at the playhead (SoundFxSheet). */
    val addSound: ((java.io.File, String, Double) -> Unit)? = null,
    /** The effects on track i (0 = A1): the same rack as a clip's. */
    val trackFx: ((Int) -> AfxRackOps)? = null,
)

/**
 * A choice of audio track (A1 …) among [count] (none known: the three a new project has): up to three share the row,
 * more wrap. [tag] = each chip's test tag.
 */
@Composable
internal fun AudioTrackChips(count: Int, selected: Int, onSelect: (Int) -> Unit, label: (Int) -> String = { "A${it + 1}" }, tag: (Int) -> String) {
    val n = if (count <= 0) DEFAULT_AUDIO_TRACKS else count
    if (n <= DEFAULT_AUDIO_TRACKS) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in 0 until n) SpringChip(label(i), selected == i, { onSelect(i) }, Modifier.weight(1f).testTag(tag(i)))
    } else androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in 0 until n) SpringChip(label(i), selected == i, { onSelect(i) }, Modifier.testTag(tag(i)))
    }
}

/**
 * Automatic ducking: pick the music track and how much it is lowered; it is lowered wherever something is heard on the
 * other tracks (speech, voice-over), with smooth transitions. The volume keyframes can be adjusted in the clip's properties.
 */
@Composable
private fun DuckingCard(tools: AudioTools, /** The result has been written last in the card: bring it into view. */ reveal: () -> Unit) {
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    var track by remember { mutableIntStateOf(1) }
    var reduce by remember { mutableStateOf(-12.0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    Column(Modifier.padding(horizontal = 18.dp).fillMaxWidth()) {
        Text(stringResource(R.string.panels_duck_desc), color = K.OnSurfaceVar, fontSize = 12.sp)
        // the choices share the row (a row that scrolled sideways hid its last choice on a narrow phone)
        Text(stringResource(R.string.panels_duck_music_on), color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
        AudioTrackChips(tools.tracks().size, track, { track = it }) { "duck:track:$it" }
        Text(stringResource(R.string.panels_duck_lower), color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (db in listOf(-6.0, -12.0, -18.0)) SpringChip("%.0f dB".format(db).replace('-', '−'), reduce == db, { reduce = db }, Modifier.weight(1f).testTag("duck:db:${db.toInt()}"))
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SpringChip(stringResource(if (busy) R.string.panels_duck_listening else R.string.panels_duck_go), false, {
                if (busy) return@SpringChip
                busy = true; message = null
                scope.launch {
                    tools.duck(track, reduce).onSuccess { n ->
                        haptics.confirm()
                        message = if (n == 0) Str.t(R.string.panels_duck_no_speech, track + 1) else Str.p(R.plurals.panels_duck_done, n, track + 1, n)
                    }.onFailure { message = it.message }
                    busy = false
                    reveal()
                }
            }, Modifier.weight(1f).testTag("duck:go"))
            SpringChip(stringResource(R.string.panels_duck_remove), false, {
                if (busy) return@SpringChip
                busy = true; message = null
                scope.launch {
                    tools.unduck(track).onSuccess { n -> haptics.tick(); message = if (n == 0) Str.t(R.string.panels_duck_none, track + 1) else Str.p(R.plurals.panels_duck_removed, n, n) }
                        .onFailure { message = it.message }
                    busy = false
                    reveal()
                }
            }, Modifier.weight(1f).testTag("duck:remove"))
        }
        message?.let { Text(it, color = K.OnSurface, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp).testTag("duck:msg")) }
    }
}

/** Voice-over: state and actions (recording is handled by the app). */
class VoiceOverUi {
    /** 0 = off, 3..1 = countdown, -1 = recording */
    var phase by mutableIntStateOf(0)
    var track by mutableIntStateOf(1)
    /** How many audio tracks the sequence has (the tracks to record on). */
    var tracks by mutableIntStateOf(DEFAULT_AUDIO_TRACKS)
    var startTime by mutableStateOf(0f)
    var startedAt by mutableStateOf(0L)
    /** How long the take had been recording when the film began to move (s). */
    var lead: Double? = null
    /** When the microphone came on (elapsedRealtime), and [lead] as the playhead stands at [playhead] while it runs. */
    var recordingFrom = 0L
    fun leadAt(playhead: Float): Double =
        if (playhead <= startTime) 0.0 else ((android.os.SystemClock.elapsedRealtime() - recordingFrom) / 1000.0 - (playhead - startTime)).coerceIn(0.0, 5.0)
    var onStart: () -> Unit = {}
    var onStop: () -> Unit = {}
    /**
     * What the chosen track means for the take, before it is recorded (F07): track i locked – the take can't go there –
     * or sound on it after the playhead, which the take would be put over. Null: nothing to say. Asked while the card shows.
     */
    var notice: (track: Int) -> String? = { null }
    /** Track i is locked (recording is refused there). */
    var locked: (track: Int) -> Boolean = { false }
    /** Takes no project has (F07), found when the card shows; placed at the playhead on the chosen track, or deleted. */
    var findLeft: suspend () -> List<java.io.File> = { emptyList() }
    var placeLeft: (java.io.File) -> Unit = {}
    var dropLeft: (java.io.File) -> Unit = {}
}

/**
 * The normalization (dB) that takes the mix from [measured] LUFS to [target], with the master fader [faderDb] kept,
 * but never so that the true peak ([truePeak], before master) goes above −1 dBTP.
 */
fun normalizeDb(measured: Double, truePeak: Double, faderDb: Double, target: Double): Double {
    val want = target - measured - faderDb
    val room = -1.0 - truePeak - faderDb
    return minOf(want, room).coerceIn(-40.0, 40.0)
}

/**
 * The raise past the peaks (dB) that takes the mix to [target] with the limiter on, and what was measured there; null
 * when the mix can't be measured as it plays (the old path). [missing]: what the raise the peaks allow left short. The
 * limiter takes a little of the loudness with the peaks it holds: measured through it, and corrected (at most three
 * measurements, the last one's value kept).
 */
internal suspend fun reachWithLimiter(target: Double, missing: Double, measure: suspend (Double) -> Triple<Double, Double, Double>?): Pair<Double, Triple<Double, Double, Double>>? {
    var boost = missing.coerceIn(0.0, 30.0)
    var last: Triple<Double, Double, Double>? = null
    for (i in 0 until 3) {
        val h = measure(boost) ?: return null
        last = h
        val miss = target - h.first
        if (abs(miss) < 0.15 || i == 2) break
        boost = (boost + miss).coerceIn(0.0, 30.0)
    }
    return last?.let { boost to it }
}

/**
 * What a loudness reading was taken of: the project load, the tracks and clips, and what the measurement depends on beyond
 * them – Mono, the sample rate and the files the clips play (a file relinked or back online, a ProRes intermediate ready).
 * The alpha.15 review's F11: only the load and the tracks were in it.
 */
internal fun loudnessKey(epoch: Long, q: se.gendut.klipp.engine.SequenceSnap?, uriOf: (Long) -> android.net.Uri?): Any? =
    listOf(epoch, q?.audio, q?.mix, q?.sampleRate,
        q?.audio.orEmpty().flatMap { t -> t.clips.map { it.item } }.distinct().sorted().map { it to uriOf(it)?.toString() })

/** Targets for loudness normalization. */
private val LOUDNESS_TARGETS = listOf(-14.0 to R.string.panels_target_youtube, -16.0 to R.string.panels_target_podcast, -23.0 to R.string.panels_target_tv)

/**
 * The sound page's tabs (the page shows them itself, or the app's dock does): what is done to the sound that is
 * already there. New sound (effects, speech, a voice-over) is added from the edit page's dock.
 */
@Composable
internal fun audioTabs(mix: AudioMix, tools: Boolean, effects: Boolean = false, effectsOn: Boolean = false): List<ToolTab> = listOf(
    ToolTab(stringResource(R.string.panels_tab_mixer), Ic.Sliders, "audioTab:mixer"),
) + (if (effects) listOf(ToolTab(stringResource(R.string.panels_tab_effects), Ic.Bolt, "audioTab:effects", effectsOn)) else emptyList()) + listOf(
    ToolTab(stringResource(R.string.panels_tab_loudness), Ic.Waveform, "audioTab:loudness", mix.normalized),
) + if (!tools) emptyList() else listOf(
    ToolTab(stringResource(R.string.panels_tab_ducking), Ic.VolLine, "audioTab:ducking"),
)

/** A mixer strip's height: as tall as the room above the dock lets it be, between these. */
private val MIXER_STRIP_MIN = 216.dp
private val MIXER_STRIP_MAX = 280.dp

@Composable
fun AudioPanel(mix: AudioMix, state: EditorState, tools: AudioTools? = null, dockTabs: Boolean = false) {
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    // what the app's bar covers of the page's bottom (nothing in landscape, where it sits under the picture)
    val bar = LocalBarSpace.current
    // level meters: real levels from playback (peak level in dBFS, −60 … 0 → 0 … 1)
    LaunchedEffect(state.playing) {
        if (!state.playing) {
            mix.levels.forEach { a -> launch { a.animateTo(0f, androidx.compose.animation.core.spring(0.8f, 200f)) } }
            return@LaunchedEffect
        }
        while (isActive && state.playing) {
            for (i in (0 until AudioMix.MASTER) + AudioMix.MASTER) {
                val pk = if (i == AudioMix.MASTER) se.gendut.klipp.engine.Meters.master().let { maxOf(it.first, it.second) } else se.gendut.klipp.engine.Meters.read(i)
                val db = if (pk <= 1e-6f) -60f else (20f * log10(pk)).coerceIn(-60f, 6f)
                val target = ((db + 60f) / 60f).coerceIn(0f, 1.1f)
                val a = mix.levels[i]
                // fast rise, slower fall (like a real peak meter)
                if (target >= a.value) a.snapTo(target) else a.snapTo((a.value - 0.025f).coerceAtLeast(target))
            }
            delay(33)
        }
    }
    val tracks = tools?.tracks?.invoke().orEmpty()
    // automation: the fader shows the track's value at the playhead (read in snapshotFlow, not in composition)
    LaunchedEffect(tracks) {
        snapshotFlow { state.playhead }.collect { ph ->
            tracks.take(AudioMix.MASTER).forEachIndexed { i, t ->
                if (t.hasAutomation && !mix.dragging[i]) mix.gains[i].snapTo(dbToFader(t.volumeAt(ph.toDouble())))
            }
        }
    }
    var measured by remember { mutableStateOf<Triple<Double, Double, Double>?>(null) }
    // (the audio the measurement was taken of: another now – a clip, an effect, a track level changed, another project
    // opened – and the values shown would be the old mix's; only the master is reckoned in, as before)
    var measuredKey by remember { mutableStateOf<Any?>(null) }
    val audioNow = tools?.audioKey?.invoke()
    val stale = measured != null && tools?.audioKey != null && measuredKey != audioNow
    var measuring by remember { mutableStateOf(false) }
    // (the target is the project's: it stays when the tab is opened again)
    val target = mix.normTarget.toDouble()
    // the loudness heard with the limiter on (measured through the mix as it plays), and the values it was measured at
    var heard by remember { mutableStateOf<Pair<Triple<Double, Double, Double>, Triple<Float, Float, Float>>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    // a result is written last in its card: the page goes to its end, where the card stands clear of the dock
    val reveal: () -> Unit = { scope.launch { androidx.compose.runtime.withFrameNanos { }; scroll.animateScrollTo(scroll.maxValue) } }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
    val pageHeight = maxHeight
    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
        // the tab lives in the editor state: in the app the dock at the bottom shows the tabs (dockTabs) and the top
        // bar names the page; on its own the page does both itself
        var tab by state::audioTab
        // (simple mode: the mixer, loudness and ducking – a track's own effects show as a badge on its header)
        val tabs = audioTabs(mix, tools != null, tools?.trackFx != null && !state.simple, tracks.any { t -> t.afx.any { it.on } })
        LaunchedEffect(state.openTab) { tabs.indexOfFirst { it.tag == state.openTab }.takeIf { it >= 0 }?.let { tab = it; state.openTab = null } }
        if (!dockTabs) {
            PanelTitle(stringResource(R.string.panels_audio))
            ToolTabs(tabs, tab.coerceIn(0, tabs.lastIndex), { tab = it }, Modifier.padding(horizontal = 12.dp))
        }
        Spacer(Modifier.height(10.dp))
        when (tabs[tab.coerceIn(0, tabs.lastIndex)].tag) {
            "audioTab:mixer" -> {
                // the strips and the line that says what the faders are share the room above the dock, so the values and M/S
                // under the faders show without scrolling – and the line too: it came after strips that took all of that
                // room, and lay half hidden behind the dock
                val above = if (dockTabs) 10.dp else 122.dp
                val room = (pageHeight - above - (if (bar > 0.dp) bar + 8.dp else 12.dp)).coerceAtLeast(MIXER_STRIP_MIN + 56.dp)
                // a strip per audio track and the mix; more than three tracks: their strips scroll sideways, the mix stays
                val strips = (if (tracks.isEmpty()) DEFAULT_AUDIO_TRACKS else tracks.size).coerceAtMost(AudioMix.MASTER)
                Column(Modifier.fillMaxWidth().heightIn(max = room).testTag("mixer:room")) {
                    Row(Modifier.padding(horizontal = 12.dp).fillMaxWidth().weight(1f, fill = false).heightIn(min = MIXER_STRIP_MIN, max = MIXER_STRIP_MAX), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (strips <= DEFAULT_AUDIO_TRACKS) for (i in 0 until strips) {
                            ChannelStrip("A${i + 1}", i, mix, scope, Modifier.weight(1f).height(MIXER_STRIP_MAX), auto = tracks.getOrNull(i)?.volKf?.size ?: 0)
                        } else Row(Modifier.weight(3f).height(MIXER_STRIP_MAX).horizontalScroll(rememberScrollState()).testTag("mixer:strips"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (i in 0 until strips) ChannelStrip("A${i + 1}", i, mix, scope, Modifier.width(76.dp).fillMaxHeight(), auto = tracks.getOrNull(i)?.volKf?.size ?: 0)
                        }
                        ChannelStrip("Mix", AudioMix.MASTER, mix, scope, Modifier.weight(1f).height(MIXER_STRIP_MAX))
                    }
                    // what each fader is: the tracks' volume and the whole mix; the clip's own volume is on the clip
                    Text(stringResource(R.string.panels_faders_scope), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("mixer:scope"))
                }
                if (tracks.any { it.volKf.isNotEmpty() }) Text(stringResource(R.string.panels_auto_meaning), color = K.OnSurfaceVar, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("mixer:auto"))
                // volume is drawn on each clip in the timeline now (double-tap an audio track); a track that still has
                // the old track automation can have it taken away here
                if (tools != null && tracks.any { it.volKf.isNotEmpty() }) androidx.compose.foundation.layout.FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (i in tracks.indices) if ((tracks.getOrNull(i)?.volKf?.size ?: 0) > 0)
                        SpringChip(stringResource(R.string.panels_clear_track, i + 1), false, { haptics.heavy(); tools.clearKf(i) }, Modifier.testTag("kfClear:A${i + 1}"))
                }
            }
            "audioTab:effects" -> if (tools?.trackFx != null) {
                // the track's own effects: the same rack as a clip's
                var fxTrack by state::audioFxTrack
                if (fxTrack >= tracks.size && tracks.isNotEmpty()) fxTrack = 0
                Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth()) {
                    AudioTrackChips(tracks.size, fxTrack, { haptics.tick(); fxTrack = it }, label = { i ->
                        val n = tracks.getOrNull(i)?.afx?.size ?: 0
                        "A${i + 1}" + if (n > 0) " · $n" else ""
                    }) { "fxTrack:$it" }
                }
                val t = tracks.getOrNull(fxTrack)
                val ops = remember(fxTrack, tools) { tools.trackFx.invoke(fxTrack) }
                PanelCard(Modifier.padding(top = 10.dp)) {
                    AudioFxRack(t?.afx.orEmpty(), ops, stringResource(R.string.audioui_track_effects, "A${fxTrack + 1}"), stringResource(R.string.audioui_track_effects_hint), key = "track$fxTrack")
                }
            }
            "audioTab:loudness" -> PanelCard {
                // loudness: measure the whole mix and normalize master toward a target
                Column(Modifier.padding(horizontal = 18.dp, vertical = 4.dp).fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.panels_integrated_loudness), color = K.OnSurfaceVar, fontSize = 12.sp)
                            // (out of date: nothing shown as if it were the mix now – "measure again" below)
                            val m = measured?.takeIf { !stale }
                            val now = Triple(mix.gains[AudioMix.MASTER].targetValue, mix.normDb, mix.normBoostDb)
                            // with the limiter: what was measured through it (the raise alone would count the peaks it holds)
                            val h = heard?.takeIf { it.second == now && mix.normBoostDb > 0.05f && !stale }?.first
                            // (with the limiter on and no reading through it at these values, the raw reading plus the raise isn't
                            // what plays – the limiter takes some of it: nothing shown, "measure again" – the alpha.15 review's F12)
                            val raw = m?.takeIf { mix.normBoostDb <= 0.05f }
                            val withMaster = h?.first ?: raw?.let { it.first + mix.db(AudioMix.MASTER) + mix.normDb }
                            Text(
                                when { measuring -> stringResource(R.string.panels_measuring_value); withMaster == null -> "– LUFS"; else -> "%.1f LUFS".format(withMaster).replace('-', '−') },
                                color = if (withMaster != null && abs(withMaster - target) <= 1.0) Color(0xFF5BC27A) else K.OnSurface,
                                fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, fontFamily = FontFamily.Monospace,
                                modifier = Modifier.testTag("lufs"),
                            )
                            val peak = h?.second ?: raw?.let { it.second + mix.db(AudioMix.MASTER) + mix.normDb }
                            if (peak != null) Text(stringResource(R.string.panels_peak_lra, peak, (h ?: raw)!!.third).replace('-', '−'), color = K.OnSurfaceVar, fontSize = 11.sp)
                            if (stale || (m != null && h == null && mix.normBoostDb > 0.05f)) Text(stringResource(R.string.panels_measure_stale), color = K.OnSurfaceVar, fontSize = 11.sp, modifier = Modifier.testTag("lufs:stale"))
                        }
                        if (tools != null) SpringChip(stringResource(if (measuring) R.string.panels_measuring else R.string.panels_measure), false, {
                            if (measuring) return@SpringChip
                            measuring = true; message = null
                            scope.launch {
                                val key = tools.audioKey?.invoke()
                                // the master's values the reading is taken at, read once: it is labelled with them (the values
                                // after the wait labelled an older reading as the mix now – the alpha.15 review's F30)
                                val at = Triple(mix.gains[AudioMix.MASTER].targetValue, mix.normDb, mix.normBoostDb)
                                val master = mixMaster(mix)
                                tools.measure().onSuccess { measured = it; measuredKey = key; haptics.confirm() }.onFailure { message = it.message; reveal() }
                                // with the limiter on: what it lets through, measured as it plays
                                if (at.third > 0.05f) tools.measureMix?.invoke(master, at.third)?.onSuccess {
                                    if (tools.audioKey?.invoke() == key) heard = it to at
                                }
                                measuring = false
                            }
                        }, Modifier.testTag("measure"))
                    }
                    Text(stringResource(R.string.panels_target), color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                    // the targets wrap (a row that scrolled sideways cut the last one on a narrow phone)
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((t, label) in LOUDNESS_TARGETS) SpringChip("%.0f · %s".format(t, stringResource(label)).replace('-', '−'), target == t, {
                            mix.normTarget = t.toFloat()
                            // (kept with the project: saved as the master's other values are)
                            mix.onCommit(AudioMix.MASTER)
                        }, Modifier.testTag("target:${t.toInt()}"))
                    }
                    if (tools != null) androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SpringChip(stringResource(R.string.panels_normalize), false, {
                            if (measuring) return@SpringChip
                            measuring = true; message = null
                            scope.launch {
                                val key = tools.audioKey?.invoke()
                                val masterAt = mix.gains[AudioMix.MASTER].targetValue
                                tools.measure().onSuccess { m ->
                                    measured = m
                                    measuredKey = key
                                    val fader = mix.db(AudioMix.MASTER)
                                    // the raise the peaks allow (every sound path plays it), and what is still missing to the target
                                    val n = normalizeDb(m.first, m.second, fader, target)
                                    val missing = target - m.first - fader - n
                                    val withLimiter = if (missing > 0.05) tools.measureMix?.let { mm ->
                                        reachWithLimiter(target, missing) { boost -> mm(mixMaster(mix, n.toFloat()), boost.toFloat()).getOrNull() }
                                    } else null
                                    // the sound or the master changed while it was measured (an edit, another project opened): the
                                    // raise belongs to the sound that was measured – nothing is written (the alpha.15 review's F07:
                                    // it was written, and saved, into whatever was open then)
                                    if (tools.audioKey?.invoke() != key || mix.gains[AudioMix.MASTER].targetValue != masterAt) {
                                        message = Str.t(R.string.panels_normalize_changed)
                                        return@onSuccess
                                    }
                                    mix.normDb = n.toFloat()
                                    mix.normBoostDb = withLimiter?.first?.toFloat() ?: 0f
                                    mix.onCommit(AudioMix.MASTER)
                                    haptics.confirm()
                                    message = if (withLimiter != null) {
                                        val (boost, h) = withLimiter
                                        heard = h to Triple(mix.gains[AudioMix.MASTER].targetValue, mix.normDb, mix.normBoostDb)
                                        // how far over the ceiling the highest peak would have gone: what the limiter takes off it
                                        val held = (m.second + fader + n + boost - se.gendut.klipp.engine.mix.ContinuousPlanner.LIMIT_CEILING_DB).coerceAtLeast(0.0)
                                        // short of the target (the limiter kept taking what was raised): said (the alpha.15 review's F13)
                                        if (abs(h.first - target) > 0.5) Str.t(R.string.panels_normalize_short, h.first, target, held).replace('-', '−')
                                        else Str.t(R.string.panels_normalize_limiter, h.first, held).replace('-', '−')
                                    } else {
                                        heard = null
                                        val final = m.first + fader + n
                                        if (final < target - 0.3) Str.t(R.string.panels_normalize_limited, final).replace('-', '−')
                                        else Str.t(R.string.panels_normalize_done, n, final).replace('-', '−')
                                    }
                                }.onFailure { message = it.message }
                                measuring = false
                                reveal()
                            }
                        }, Modifier.testTag("normalize"))
                        // the normalization stays on the mix until it is taken away (it is not the fader) – with its limiter
                        if (mix.normalized) SpringChip(stringResource(R.string.panels_normalize_remove), false, {
                            mix.normDb = 0f
                            mix.normBoostDb = 0f
                            heard = null
                            mix.onCommit(AudioMix.MASTER)
                            message = null
                        }, Modifier.testTag("normalize:remove"))
                    }
                    message?.let { Text(it, color = K.OnSurface, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp).testTag("loudness:msg")) }
                }
            }
            else -> if (tools != null) PanelCard(title = stringResource(R.string.panels_duck_title)) { DuckingCard(tools, reveal) }
        }
        Spacer(Modifier.height(bar + 36.dp))
    }
    }
}

/** A voice-over: the track it goes on and the record button (with its countdown), then stop. */
@Composable
internal fun VoiceOverCard(vo: VoiceOverUi) {
    val haptics = rememberHaptics()
    // more than three audio tracks: the track choice gets a row of its own (they wrap)
    if (vo.tracks > DEFAULT_AUDIO_TRACKS) Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        AudioTrackChips(vo.tracks, vo.track, { if (vo.phase == 0) vo.track = it }) { "voTrack:$it" }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("klipp", android.content.Context.MODE_PRIVATE) }
    val first = remember { !prefs.getBoolean("voicePlacementUsed", false) }
    LaunchedEffect(vo.phase) {
        if (vo.phase < 0 && first) prefs.edit().putBoolean("voicePlacementUsed", true).apply()
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (vo.tracks <= DEFAULT_AUDIO_TRACKS) for (i in 0 until vo.tracks)
            SpringChip("A${i + 1}", vo.track == i, { if (vo.phase == 0) vo.track = i },
                Modifier.width(44.dp).testTag("voTrack:$i"), tight = true)
        val label = when {
            vo.phase > 0 -> "${vo.phase}  " + stringResource(R.string.app_cancel)
            vo.phase < 0 -> stringResource(R.string.panels_stop)
            else -> stringResource(R.string.panels_record)
        }
        val tag = when { vo.phase > 0 -> "voCancel"; vo.phase < 0 -> "voStop"; else -> "voStart" }
        SpringChip(label, true, {
            if (vo.phase != 0) { haptics.confirm(); vo.onStop() }
            else if (vo.locked(vo.track)) haptics.tick()
            else { haptics.confirm(); vo.onStart() }
        }, Modifier.weight(1f).testTag(tag), selectedColor = if (vo.phase < 0) Color(0xFFAD202D) else Color(0xFFFFAFA7),
            selectedText = if (vo.phase < 0) Color.White else Color(0xFF49090B), tight = true)
    }
    if (first || vo.phase != 0) Text(
        stringResource(if (vo.phase < 0) R.string.panels_recording_hint else R.string.placement_record) + " · A${vo.track + 1}",
        color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
    )
    // (before it records: the track locked, or sound it would be put over – F07)
    if (vo.phase == 0) vo.notice(vo.track)?.let { Text(it, color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("voNotice")) }
    // takes the app recorded but never placed (it stopped in between): offered again – F07
    var left by remember { mutableStateOf<List<java.io.File>>(emptyList()) }
    LaunchedEffect(vo.phase) { if (vo.phase == 0) left = runCatching { vo.findLeft() }.getOrDefault(emptyList()) }
    if (vo.phase == 0 && left.isNotEmpty()) {
        Text(pluralStringResource(R.plurals.panels_left_takes, left.size, left.size), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("voLeft"))
        val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
        for (f in left) key(f.path) {
            var sure by remember { mutableStateOf(false) }
            Row(Modifier.padding(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(java.text.SimpleDateFormat("d MMM HH:mm", locale).format(java.util.Date(f.lastModified())),
                    color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.weight(1f))
                SpringChip(stringResource(R.string.panels_left_place), false, { haptics.confirm(); vo.placeLeft(f); left = left - f }, Modifier.testTag("voLeft:place"))
                SpringChip(stringResource(if (sure) R.string.panels_left_drop_sure else R.string.panels_left_drop), sure, {
                    if (!sure) { haptics.tick(); sure = true } else { haptics.confirm(); vo.dropLeft(f); left = left - f }
                }, Modifier.testTag("voLeft:drop"))
            }
        }
    }
}

/** Text read aloud by the phone's own voice, placed at the playhead. */
@Composable
internal fun TextToSpeechCard(add: (java.io.File, String, Double) -> Unit, choose: ((java.io.File, String, Double) -> Unit)? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val haptics = rememberHaptics()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    androidx.compose.material3.OutlinedTextField(text, { text = it; failed = false }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("ttsText"),
        placeholder = { Text(stringResource(R.string.tts_hint)) }, maxLines = 4)
    if (failed) Text(stringResource(R.string.tts_failed), color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
    fun generate(place: Boolean) {
        if (!busy && text.isNotBlank()) {
            haptics.confirm(); busy = true; failed = false
            val draft = text.trim()
            scope.launch {
                val r = runCatching { se.gendut.klipp.engine.SpeechFile.make(context, draft) }.getOrNull()
                if (r == null) failed = true
                else if (place && choose != null) choose(r.file, draft.take(40), r.seconds)
                else { add(r.file, draft.take(40), r.seconds); if (text.trim() == draft) text = "" }
                busy = false
            }
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp)) {
        PillButton(stringResource(if (busy) R.string.tts_busy else R.string.tts_add), { generate(false) }, Modifier.testTag("ttsAdd"))
        if (choose != null && !busy) PillButton(stringResource(R.string.placement_place), { generate(true) },
            Modifier.padding(start = 6.dp).testTag("ttsPlace"), filled = false)
    }
}

@Composable
private fun ChannelStrip(name: String, i: Int, mix: AudioMix, scope: CoroutineScope, modifier: Modifier, auto: Int = 0) {
    val haptics = rememberHaptics()
    val g = mix.gains[i]
    var atUnity by remember { mutableStateOf(true) }
    val lastTap = remember { longArrayOf(0L) }
    val isMix = i == AudioMix.MASTER
    Column(
        // the mix is set apart by its tone only (the accent is for what is switched on)
        modifier.clip(RoundedCornerShape(20.dp)).background(if (isMix) K.SurfaceHigh else K.Surface).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(name, color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        Text(if (auto > 0) "AUTO" else " ", color = K.Primary, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        val dbText = if (isMix) gainToDb(g.value, squared = true) else gainToDb(g.value)
        // for a screen reader: the strip's name, its level as a range and in dB, and set without dragging – saved as a
        // drag is (the fader was a drawing with a gesture only, A15-F36)
        val faderSemantics = Modifier.semantics {
            contentDescription = name
            stateDescription = dbText
            progressBarRangeInfo = androidx.compose.ui.semantics.ProgressBarRangeInfo(g.value, 0f..1f)
            setProgress { v -> scope.launch { g.snapTo(v.coerceIn(0f, 1f)); mix.onCommit(i) }; true }
        }
        Box(
            Modifier.weight(1f).width(56.dp).testTag("fader:$name").then(faderSemantics).pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val startY = down.position.y
                    val startV = g.value
                    down.consume()
                    mix.dragging[i] = true
                    var moved = false
                    // (a real release: only then is the drag saved – the system taking the gesture away, the pointer lost or
                    // the gesture's coroutine ended, as the panel closes, put the fader back where it was, B03)
                    var released = false
                    try { while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) { released = !ev.isSystemCancel(); break }
                        if (!moved && abs(c.position.y - startY) < viewConfiguration.touchSlop / 2) { c.consume(); continue }
                        moved = true
                        var v = (startV - (c.position.y - startY) / size.height).coerceIn(0f, 1f)
                        if (abs(v - 0.75f) < 0.035f) {
                            if (!atUnity) haptics.tick()
                            atUnity = true
                            v = 0.75f
                            scope.launch { g.animateTo(v, Springs.snap()) }
                        } else {
                            atUnity = false
                            scope.launch { g.animateTo(v, Springs.follow()) }
                        }
                        c.consume()
                    } } finally {
                        mix.dragging[i] = false
                        if (!released && moved) scope.launch { g.snapTo(startV) }
                    }
                    if (!released) return@awaitEachGesture
                    if (!moved) {
                        // a tap changes nothing; a double tap = back to 0 dB
                        if (lastTap[0] == 0L || down.uptimeMillis - lastTap[0] >= viewConfiguration.doubleTapTimeoutMillis) { lastTap[0] = down.uptimeMillis; return@awaitEachGesture }
                        lastTap[0] = 0L
                        haptics.confirm()
                        atUnity = true
                        // saved once it is there (the commit reads the fader)
                        scope.launch { g.animateTo(0.75f, Springs.pop()); mix.onCommit(i) }
                        return@awaitEachGesture
                    }
                    mix.onCommit(i)
                }
            }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val railX = size.width / 2 + 6.dp.toPx()
                val meterX = size.width / 2 - 12.dp.toPx()
                val w6 = 6.dp.toPx()
                drawRoundRect(K.SurfaceHighest, Offset(meterX, 0f), Size(w6, size.height), CornerRadius(w6 / 2))
                val lv = mix.levels[i].value.coerceIn(0f, 1f)
                val mh = size.height * lv
                // green up to −12 dBFS, yellow to −3, red above
                drawRoundRect(
                    when { lv > 0.95f -> K.Error; lv > 0.8f -> Color(0xFFE2C15B); else -> Color(0xFF5BC27A) },
                    Offset(meterX, size.height - mh), Size(w6, mh), CornerRadius(w6 / 2)
                )
                drawRoundRect(K.SurfaceHighest, Offset(railX - w6 / 2, 0f), Size(w6, size.height), CornerRadius(w6 / 2))
                val unityY = size.height * (1f - 0.75f)
                drawLine(K.Outline, Offset(railX - 12.dp.toPx(), unityY), Offset(railX + 12.dp.toPx(), unityY), 1.dp.toPx())
                val capY = size.height * (1f - g.value)
                val capW = 30.dp.toPx()
                val capH = 20.dp.toPx()
                drawRoundRect(K.OnSurface, Offset(railX - capW / 2, capY - capH / 2), Size(capW, capH), CornerRadius(8.dp.toPx()))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(dbText, color = K.OnSurfaceVar, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(6.dp))
        if (!isMix) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ToggleSquare("M", mix.mute[i]) { mix.mute[i] = !mix.mute[i]; mix.onFlags(i) }
                ToggleSquare("S", mix.solo[i]) { mix.solo[i] = !mix.solo[i]; mix.onFlags(i) }
            }
        } else Box(Modifier.height(28.dp), contentAlignment = Alignment.Center) {
            // the normalization on top of the fader (set and removed under Loudness)
            if (abs(mix.normDb) > 0.05f) Text("norm %+.1f".format(mix.normDb).replace('-', '−'), color = K.Primary, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1, modifier = Modifier.testTag("mix:norm"))
        }
    }
}

@Composable
private fun ToggleSquare(label: String, on: Boolean, width: Dp = 28.dp, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "t")
    val radius by animateDpAsState(if (on) 14.dp else 8.dp, androidx.compose.animation.core.spring(0.45f, 600f), label = "tr")
    Box(
        Modifier.pressPop(src, 0.8f)
            .size(width, 28.dp).clip(RoundedCornerShape(radius)).background(bg)
            // (a switch, on or off, for a screen reader – A15-F36)
            .toggleable(value = on, interactionSource = src, indication = null, role = androidx.compose.ui.semantics.Role.Switch) {
                haptics.tick()
                onClick()
            },
        contentAlignment = Alignment.Center
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
}

@Composable
fun TextInput(
    label: String, value: String, modifier: Modifier = Modifier, stacked: Boolean = false,
    /**
     * The field takes the keyboard when it appears, with its text selected (a dialog that changes a name): typing
     * replaces the old name, a tap in it puts the caret there to change a part.
     */
    focus: Boolean = false,
    /** Digits only: the number keyboard. */
    number: Boolean = false,
    /** Shown, dimmed, while the field is empty. */
    placeholder: String? = null,
    onChange: (String) -> Unit,
) {
    // the caret is kept here (the caller owns the text, and may filter what is typed)
    var field by remember { mutableStateOf(TextFieldValue(value, if (focus) TextRange(0, value.length) else TextRange(value.length))) }
    if (field.text != value) field = field.copy(text = value, selection = TextRange(field.selection.end.coerceAtMost(value.length)))
    var focused by remember { mutableStateOf(false) }
    val requester = remember { FocusRequester() }
    if (focus) LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    val shape = RoundedCornerShape(12.dp)
    val input: @Composable (Modifier) -> Unit = { m ->
        BasicTextField(
            value = field,
            onValueChange = { field = it; if (it.text != value) onChange(it.text) },
            singleLine = true,
            textStyle = TextStyle(color = K.OnSurface, fontSize = 15.sp, fontFamily = Type.Plain),
            cursorBrush = SolidColor(K.Primary),
            keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
            modifier = m.focusRequester(requester).onFocusChanged { focused = it.isFocused }
                .clip(shape).background(K.SurfaceHighest).border(1.dp, if (focused) K.Primary else K.OutlineVar, shape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            decorationBox = { inner ->
                Box {
                    if (field.text.isEmpty() && placeholder != null) Text(placeholder, color = K.OnSurfaceVar.copy(alpha = 0.6f), fontSize = 15.sp, maxLines = 1)
                    inner()
                }
            },
        )
    }
    if (stacked) Column(modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth()) {
        Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
        input(Modifier.fillMaxWidth())
    } else Row(modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.width(64.dp))
        input(Modifier.weight(1f))
    }
}
