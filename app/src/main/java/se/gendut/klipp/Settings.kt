package se.gendut.klipp

import androidx.compose.ui.graphics.graphicsLayer
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlin.math.roundToInt
import se.gendut.klipp.engine.FaceCompute
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.ExportSettings

/** App-wide settings (apply to all projects). Stored in "klipp". */
object AppPrefs {
    private fun p(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)

    /** Tracking point cloud density (see WindowTracker.density). */
    fun trackDensity(c: Context): Float = p(c).getFloat("trackDensity", 1f)
    fun setTrackDensity(c: Context, d: Float) { p(c).edit().putFloat("trackDensity", d).apply(); se.gendut.klipp.engine.WindowTracker.density = d }
    fun trackFollowSize(c: Context): Boolean = p(c).getBoolean("trackFollowSize", true)
    fun setTrackFollowSize(c: Context, on: Boolean) { p(c).edit().putBoolean("trackFollowSize", on).apply(); se.gendut.klipp.engine.WindowTracker.followSize = on }
    /** Track faces instead of points (see WindowTracker.faces). */
    fun trackFaces(c: Context): Boolean = p(c).getBoolean("trackFaces", false)
    fun setTrackFaces(c: Context, on: Boolean) { p(c).edit().putBoolean("trackFaces", on).apply(); se.gendut.klipp.engine.WindowTracker.faces = on }

    /** Playhead locked in the center when the app starts. */
    fun centerDefault(c: Context): Boolean = p(c).getBoolean("centerPlayhead", false)
    fun setCenterDefault(c: Context, on: Boolean) { p(c).edit().putBoolean("centerPlayhead", on).apply() }

    /**
     * Experimental features (Settings → Experimental, off by default): simple mode and the magnetic timeline. Off, the
     * app is advanced mode on tracks whatever was chosen – the choices are kept, and come back when it is turned on.
     */
    fun experimental(c: Context): Boolean = p(c).getBoolean("experimental", false)
    /** (Turned on: the first start's question is not put now – the Experimental page has the same choices.) */
    fun setExperimental(c: Context, on: Boolean) { p(c).edit().putBoolean("experimental", on).remove("askMode").apply() }

    /** The magnetic timeline (see Magnetic.kt), an experimental feature; off = track-based editing as always. */
    fun magneticTimeline(c: Context): Boolean = experimental(c) && p(c).getBoolean("magneticTimeline", false)
    fun setMagneticTimeline(c: Context, on: Boolean) { p(c).edit().putBoolean("magneticTimeline", on).apply() }

    /**
     * Simple mode (see Simple.kt), app-wide and experimental; stored as "appMode" = "simple" / "advanced" – missing =
     * advanced.
     */
    fun simpleMode(c: Context): Boolean = experimental(c) && p(c).getString("appMode", null) == "simple"
    /** The mode chosen (Settings, the ⋯ menu or the first start's question, which is then answered). */
    fun setSimpleMode(c: Context, on: Boolean) { p(c).edit().putString("appMode", if (on) "simple" else "advanced").remove("askMode").apply() }
    /** Simple mode's first tip (tap, hold, pinch) has been seen and closed. */
    fun simpleTipSeen(c: Context): Boolean = p(c).getBoolean("simpleTipSeen", false)
    fun setSimpleTipSeen(c: Context) { p(c).edit().putBoolean("simpleTipSeen", true).apply() }

    /** The first start's question (simple or advanced) is waiting for an answer – only with the experimental features on. */
    fun askMode(c: Context): Boolean = experimental(c) && p(c).getBoolean("askMode", false)
    /** The question skipped: advanced, as for everyone who used the app before the modes. */
    fun skipModeAsk(c: Context) = setSimpleMode(c, false)

    /**
     * At start, once: a phone that has used Klipp before (an update, projects or settings of its own) stays in advanced
     * mode – nothing changes for it; a fresh install is asked once which mode it wants (see [askMode]).
     * [updated]: the app was installed earlier and updated; [hasProjects]: there are saved projects.
     */
    fun initMode(c: Context, updated: Boolean, hasProjects: Boolean) {
        val pr = p(c)
        if (pr.contains("appMode") || pr.contains("askMode")) return
        // (the experimental switch alone is no sign of an earlier install)
        if (updated || hasProjects || pr.all.keys.any { it != "experimental" }) pr.edit().putString("appMode", "advanced").apply()
        else pr.edit().putBoolean("askMode", true).apply()
    }

    /** Magnetic snapping on when the app starts. */
    fun magnetDefault(c: Context): Boolean = p(c).getBoolean("magnet", true)
    fun setMagnetDefault(c: Context, on: Boolean) { p(c).edit().putBoolean("magnet", on).apply() }

    /** Vibration on taps. */
    /** The agent bridge (McpBridge): off unless turned on. */
    fun agentBridge(c: Context): Boolean = p(c).getBoolean("agentBridge", false)
    fun setAgentBridge(c: Context, on: Boolean) { p(c).edit().putBoolean("agentBridge", on).apply(); if (on) McpBridge.start() else McpBridge.stop() }

    fun haptics(c: Context): Boolean = p(c).getBoolean("haptics", true)
    fun setHaptics(c: Context, on: Boolean) { p(c).edit().putBoolean("haptics", on).apply(); Haptics.enabled = on }

    /** Length of new titles in seconds (credits get double). */
    fun titleSeconds(c: Context): Float = p(c).getFloat("titleSec", 5f).coerceIn(1f, 60f)
    fun setTitleSeconds(c: Context, s: Float) { p(c).edit().putFloat("titleSec", s).apply() }

    /** Length of new captions in seconds. */
    fun captionSeconds(c: Context): Float = p(c).getFloat("captionSec", 2f).coerceIn(0.5f, 20f)
    fun setCaptionSeconds(c: Context, s: Float) { p(c).edit().putFloat("captionSec", s).apply() }

    /** The picture's share of the width in landscape (the rest is the timeline). */
    const val LANDSCAPE_SPLIT = 0.46f
    private fun splitKey(project: String?) = if (project == null) "landscapeSplit" else "split:$project"
    fun landscapeSplit(c: Context, project: String? = null): Float =
        p(c).getFloat(splitKey(project), LANDSCAPE_SPLIT).coerceIn(0.3f, 0.75f)
    fun setLandscapeSplit(c: Context, f: Float, project: String? = null) {
        val edit = p(c).edit()
        if (f == LANDSCAPE_SPLIT) edit.remove(splitKey(project)) else edit.putFloat(splitKey(project), f)
        edit.apply()
    }

    /**
     * The program monitor's height in portrait (dp) per picture shape (key: width/height, 3 decimals); 0 = fit the
     * shape. A height set before it was kept per shape (one for every project) is taken as the 16:9 one.
     */
    fun monitorHeightFor(c: Context, shape: String): Float =
        p(c).getFloat("monitorH_$shape", if (shape == "1.778") p(c).getFloat("monitorHeightDp", 0f) else 0f)
    fun setMonitorHeightFor(c: Context, shape: String, dp: Float) {
        val e = p(c).edit().putFloat("monitorH_$shape", dp)
        if (shape == "1.778") e.remove("monitorHeightDp")
        e.apply()
    }

    /** Tips already shown (first-run hints), by key. */
    fun tipSeen(c: Context, key: String): Boolean = p(c).getBoolean("tip_$key", false)
    fun setTipSeen(c: Context, key: String) { p(c).edit().putBoolean("tip_$key", true).apply() }
    /** All tips unread again (Settings → Help). */
    fun resetTips(c: Context) {
        val e = p(c).edit()
        for (k in p(c).all.keys) if (k.startsWith("tip_")) e.remove(k)
        e.apply()
        TipsState.revision++
    }
    /** The notification permission (export progress) was asked for once. */
    fun notifyAsked(c: Context): Boolean = p(c).getBoolean("notify_asked", false)
    fun setNotifyAsked(c: Context) { p(c).edit().putBoolean("notify_asked", true).apply() }

    fun accent(c: Context): Accent = runCatching { Accent.valueOf(p(c).getString("accent", null) ?: "") }.getOrDefault(Accent.LIME)
    fun setAccent(c: Context, a: Accent) { p(c).edit().putString("accent", a.name).apply(); K.accent = a }

    /** The seed color of the custom accent (ARGB). */
    fun customSeed(c: Context): Int = p(c).getInt("accentSeed", 0xFFD5F15E.toInt()) or (0xFF shl 24)
    fun setCustomSeed(c: Context, argb: Int) { p(c).edit().putInt("accentSeed", argb).apply(); K.customSeed = argb or (0xFF shl 24) }

    fun base(c: Context): Base = runCatching { Base.valueOf(p(c).getString("base", null) ?: "") }.getOrDefault(Base.DARK)
    fun setBase(c: Context, b: Base) { p(c).edit().putString("base", b.name).apply(); K.base = b }

    /** Imported clips go straight to the end of the timeline (no source/Insert step). Off: they wait in the media panel. */
    fun addOnImport(c: Context): Boolean = p(c).getBoolean("addOnImport", false)

    /**
     * The curve a Xiaomi log clip is read in ([se.gendut.klipp.engine.CameraLog.xiaomiInput]): the file says it is log,
     * not which curve – S-Log3 for George Kiarie's camera mod (the default), Mi-Log for Xiaomi's own camera app.
     */
    fun xiaomiLog(c: Context): se.gendut.klipp.engine.OpenDrt.Input =
        se.gendut.klipp.engine.OpenDrt.Input.entries.firstOrNull { it.key == p(c).getString("xiaomiLog", null) } ?: se.gendut.klipp.engine.OpenDrt.Input.SLOG3
    fun setXiaomiLog(c: Context, i: se.gendut.klipp.engine.OpenDrt.Input) {
        p(c).edit().putString("xiaomiLog", i.key).apply(); se.gendut.klipp.engine.CameraLog.xiaomiInput = i
    }
    fun setAddOnImport(c: Context, on: Boolean) { p(c).edit().putBoolean("addOnImport", on).apply() }

    /** The media panel as a list with columns (instead of the grid of cards). */
    fun mediaListView(c: Context): Boolean = p(c).getBoolean("mediaListView", false)
    fun setMediaListView(c: Context, on: Boolean) { p(c).edit().putBoolean("mediaListView", on).apply() }

    /** How fine the timeline draws waveforms. */
    fun waveDetail(c: Context): WaveDetail = runCatching { WaveDetail.valueOf(p(c).getString("waveDetail", null) ?: "") }.getOrDefault(WaveDetail.NORMAL)
    fun setWaveDetail(c: Context, d: WaveDetail) { p(c).edit().putString("waveDetail", d.name).apply(); WaveDetail.current = d }

    /** Interface size (1 = Klipp's own) and full screen (see [UiLook]). */
    fun uiScale(c: Context): Float = p(c).getFloat("uiScale", 1f).let { v -> UiLook.SCALES.minBy { kotlin.math.abs(it - v) } }
    fun setUiScale(c: Context, f: Float) { p(c).edit().putFloat("uiScale", f).apply(); UiLook.scale = f }
    fun immersive(c: Context): Boolean = p(c).getBoolean("immersive", false)
    fun setImmersive(c: Context, on: Boolean, activity: android.app.Activity?) { p(c).edit().putBoolean("immersive", on).apply(); UiLook.immersive = on; UiLook.applyBars(activity) }

    /** Loads what applies to the whole app (theme, haptics, waveforms) – when the app starts. */
    fun apply(c: Context) {
        UiLook.scale = uiScale(c)
        UiLook.immersive = immersive(c)
        K.customSeed = customSeed(c)
        K.accent = accent(c)
        K.base = base(c)
        Haptics.enabled = haptics(c)
        WaveDetail.current = waveDetail(c)
    }
}

private val TITLE_SECONDS = listOf(2f, 3f, 4f, 5f, 8f, 10f)
private val CAPTION_SECONDS = listOf(1f, 1.5f, 2f, 3f, 4f, 5f)

/** "2 s", "1.5 s" (decimal separator by locale). */
private fun secLabel(s: Float) = (if (s % 1f == 0f) s.toInt().toString() else "%.1f".format(s)) + " s"

/**
 * Settings: appearance (accent color, background), the timeline (playhead, snapping, haptics, default lengths),
 * playback (proxy), export defaults and about the app.
 *
 * @param onCenterDefault the playhead's default mode changed (also applies right away)
 * @param onMagnetDefault the snapping default changed (also applies right away)
 * @param onMagnetic the magnetic timeline turned on or off (applies right away)
 * @param simple simple mode (see Simple.kt): the first page offers what simple mode uses – appearance, the timeline's
 *   default lengths, help and about – and the timeline page leaves out what simple mode decides itself (snapping, the
 *   magnetic timeline) or doesn't show (the playhead mode, waveform detail); [onMode] switches it (on the Experimental
 *   page)
 * @param experimental the experimental features (simple mode and the magnetic timeline) are on: the Experimental page
 *   offers them; [onExperimental] turns them on or off (off: advanced mode on tracks, the choices kept for later)
 */
@Composable
fun SettingsScreen(onClose: () -> Unit, onCenterDefault: (Boolean) -> Unit = {}, onMagnetDefault: (Boolean) -> Unit = {}, onMagnetic: (Boolean) -> Unit = {},
                   simple: Boolean = false, onMode: ((Boolean) -> Unit)? = null,
                   experimental: Boolean = AppPrefs.experimental(LocalContext.current), onExperimental: (Boolean) -> Unit = {}) {
    val ctx = LocalContext.current
    val haptics = rememberHaptics()
    // (the empty parts take the touches too: the editor lies under the page)
    Column(Modifier.fillMaxSize().background(K.Bg).pointerInput(Unit) {}.safeArea().testTag("settings")) {
        var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1) }
        val pageTitles = listOf(stringResource(R.string.settings_group_appearance), stringResource(R.string.settings_group_timeline), stringResource(R.string.settings_group_pipeline), stringResource(R.string.settings_group_playback), stringResource(R.string.settings_group_export), stringResource(R.string.settings_group_developer), stringResource(R.string.settings_group_help), stringResource(R.string.settings_group_about), stringResource(R.string.settings_group_experimental), stringResource(R.string.guide_title))
        val about = remember { AboutNav() }
        if (page >= 0) androidx.activity.compose.BackHandler { page = -1 }
        // (taller with large text: the title was cut)
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Ic.Back, stringResource(R.string.settings_back)) { if (page == 7 && about.pop()) Unit else if (page >= 0) page = -1 else onClose() }
            Text((if (page == 7) aboutTitle(about) else null) ?: pageTitles.getOrNull(page) ?: stringResource(R.string.settings_title), color = K.OnSurface, fontSize = 28.sp, lineHeight = 36.sp, fontFamily = Type.Heavy, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        // a new page (or About's next step) starts at its top, not where the previous one was scrolled to
        val scroll = remember(page, about.stack.size) { androidx.compose.foundation.ScrollState(0) }
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(bottom = 40.dp)) {
            when (page) {
                -1 -> {
                    PanelCard(Modifier.padding(top = 8.dp)) {
                    CategoryRow(stringResource(R.string.settings_group_appearance), stringResource(R.string.settings_cat_appearance), Ic.Eye, "set:cat:appearance") { page = 0 }
                    CategoryRow(stringResource(R.string.settings_group_timeline), stringResource(if (simple) R.string.simple_settings_timeline else R.string.settings_cat_timeline), Ic.Trim, "set:cat:timeline") { page = 1 }
                    // (the picture pipeline, playback files, export defaults and the developer's tools: advanced mode's)
                    if (!simple) {
                        CategoryRow(stringResource(R.string.settings_group_pipeline), stringResource(R.string.settings_cat_pipeline), Ic.Film, "set:cat:pipeline") { page = 2 }
                        CategoryRow(stringResource(R.string.settings_group_playback), stringResource(R.string.settings_cat_playback), Ic.Folder, "set:cat:playback") { page = 3 }
                        CategoryRow(stringResource(R.string.settings_group_export), stringResource(R.string.settings_cat_export), Ic.Download, "set:cat:export") { page = 4 }
                        CategoryRow(stringResource(R.string.settings_group_developer), stringResource(R.string.settings_cat_developer), Ic.Gear, "set:cat:developer") { page = 5 }
                    }
                    CategoryRow(stringResource(R.string.settings_group_help), stringResource(R.string.settings_cat_help), Ic.Bulb, "set:cat:help") { page = 6 }
                    CategoryRow(stringResource(R.string.guide_title), stringResource(R.string.guide_cat), Ic.Wheels, "set:cat:grading") { page = 9 }
                    CategoryRow(stringResource(R.string.settings_group_about), stringResource(R.string.settings_cat_about), Ic.Transcript, "set:cat:about") { page = 7 }
                    }
                    // simple mode and the magnetic timeline: still being built (in both modes – simple mode is left here)
                    PanelCard(Modifier.padding(top = 8.dp)) {
                    CategoryRow(stringResource(R.string.settings_group_experimental), stringResource(R.string.settings_cat_experimental), Ic.Bolt, "set:cat:experimental") { page = 8 }
                    }
                }
                0 -> PanelCard(Modifier.padding(top = 8.dp)) {
            Text(stringResource(R.string.settings_accent_color), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
            // (five to a row: all ten show on a phone)
            androidx.compose.foundation.layout.FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), maxItemsInEachRow = 5,
            ) {
                for (a in Accent.entries) {
                    val on = K.accent == a
                    Column(Modifier.width(52.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.size(44.dp).clip(CircleShape).background(Color(a.primary))
                                .border(if (on) 3.dp else 1.dp, if (on) K.OnSurface else K.OutlineVar, CircleShape)
                                .clickable(role = Role.RadioButton) { haptics.tick(); AppPrefs.setAccent(ctx, a) }
                                .semantics { contentDescription = a.label; selected = on }
                                .testTag("accent:${a.name}"),
                            contentAlignment = Alignment.Center,
                        ) { if (on) Icon(Ic.Check, null, tint = Color(a.onPrimary), modifier = Modifier.size(20.dp)) }
                        Text(a.label, color = if (on) K.OnSurface else K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1, softWrap = false,
                            // (a long name in large text reaches a little past its circle, whole)
                            modifier = Modifier.padding(top = 4.dp).wrapContentWidth(unbounded = true))
                    }
                }
            }
            if (K.accent == Accent.CUSTOM) HueStrip(Tones.hct(K.customSeed)[0].toFloat()) { hue, done ->
                // the seed is the hue at its most colorful light tone: the roles then take the tones they need from it
                val seed = TonalPalette(hue.toDouble(), 120.0).let { it.tone(it.vividTone(80, 90)) }
                if (done) AppPrefs.setCustomSeed(ctx, seed) else K.customSeed = seed
            }
            AccentTones()
            DropField(stringResource(R.string.settings_background), Base.entries.map { Opt(it, it.label, it.hint, key = it.name) }, K.base, "base") { AppPrefs.setBase(ctx, it) }
            val sizeNames = listOf(stringResource(R.string.settings_ui_size_normal), stringResource(R.string.settings_ui_size_compact), stringResource(R.string.settings_ui_size_small))
            DropField(stringResource(R.string.settings_ui_size), UiLook.SCALES.mapIndexed { i, f -> Opt(f, sizeNames[i], "${(f * 100).toInt()} %", key = "ui$i") },
                UiLook.scale, "set:uiScale") { AppPrefs.setUiScale(ctx, it) }
            SwitchRow(stringResource(R.string.settings_fullscreen), stringResource(R.string.settings_fullscreen_hint), UiLook.immersive, "set:immersive") {
                AppPrefs.setImmersive(ctx, it, ctx as? android.app.Activity)
            }

                }
                1 -> PanelCard(Modifier.padding(top = 8.dp)) {
            // (simple mode snaps and edits on the magnetic timeline always – these stay the advanced mode's choices)
            if (!simple) {
            var center by remember { mutableStateOf(AppPrefs.centerDefault(ctx)) }
            SwitchRow(stringResource(R.string.settings_center_playhead), stringResource(R.string.settings_center_playhead_hint), center, "set:center") {
                center = it; AppPrefs.setCenterDefault(ctx, it); onCenterDefault(it)
            }
            var magnet by remember { mutableStateOf(AppPrefs.magnetDefault(ctx)) }
            SwitchRow(stringResource(R.string.settings_magnet), stringResource(R.string.settings_magnet_hint), magnet, "set:magnet") {
                magnet = it; AppPrefs.setMagnetDefault(ctx, it); onMagnetDefault(it)
            }
            }
            var addImport by remember { mutableStateOf(AppPrefs.addOnImport(ctx)) }
            SwitchRow(stringResource(R.string.settings_add_on_import), stringResource(R.string.settings_add_on_import_hint), addImport, "set:addOnImport") {
                addImport = it; AppPrefs.setAddOnImport(ctx, it)
            }
            var vib by remember { mutableStateOf(AppPrefs.haptics(ctx)) }
            SwitchRow(stringResource(R.string.settings_haptics), stringResource(R.string.settings_haptics_hint), vib, "set:haptics") {
                vib = it; AppPrefs.setHaptics(ctx, it); haptics.confirm()
            }
            var titleSec by remember { mutableStateOf(AppPrefs.titleSeconds(ctx)) }
            val titleDefaultHint = stringResource(R.string.settings_title_length_default)
            val defaultHint = stringResource(R.string.settings_default)
            DropField(stringResource(R.string.settings_title_length), TITLE_SECONDS.map { Opt(it, secLabel(it), if (it == 5f) titleDefaultHint else null, key = "t$it") },
                titleSec, "set:titleSec") { titleSec = it; AppPrefs.setTitleSeconds(ctx, it) }
            var capSec by remember { mutableStateOf(AppPrefs.captionSeconds(ctx)) }
            DropField(stringResource(R.string.settings_caption_length), CAPTION_SECONDS.map { Opt(it, secLabel(it), if (it == 2f) defaultHint else null, key = "c$it") },
                capSec, "set:capSec") { capSec = it; AppPrefs.setCaptionSeconds(ctx, it) }
            if (!simple) DropField(stringResource(R.string.settings_wave_detail), listOf(
                Opt(WaveDetail.NORMAL, stringResource(R.string.settings_wave_normal), stringResource(R.string.settings_wave_normal_hint), key = "waveNormal"),
                Opt(WaveDetail.DETAILED, stringResource(R.string.settings_wave_detailed), stringResource(R.string.settings_wave_detailed_hint), key = "waveDetailed"),
                Opt(WaveDetail.MAX, stringResource(R.string.settings_wave_max), stringResource(R.string.settings_wave_max_hint), key = "waveMax"),
            ), WaveDetail.current, "set:waveDetail") { AppPrefs.setWaveDetail(ctx, it) }

                }
                2 -> PanelCard(Modifier.padding(top = 8.dp)) {
            val vp = se.gendut.klipp.engine.VideoPipeline
            SwitchRow(stringResource(R.string.settings_float_pipeline), stringResource(R.string.settings_float_pipeline_hint), vp.highPrecision, "set:16f") { vp.setHighPrecision(ctx, it) }
            val full = stringResource(R.string.settings_preview_full)
            val fullHint = stringResource(R.string.settings_preview_full_hint)
            val hint720 = stringResource(R.string.settings_preview_720_hint)
            val hint1080 = stringResource(R.string.settings_preview_1080_hint)
            val hintOther = stringResource(R.string.settings_preview_other_hint)
            DropField(stringResource(R.string.settings_preview_resolution), vp.PREVIEW_SIZES.map { v ->
                Opt(v, if (v == 0) full else "${v}p", when (v) {
                    0 -> fullHint
                    720 -> hint720
                    1080 -> hint1080
                    else -> hintOther
                }, key = "pv$v")
            }, vp.previewShort, "set:previewShort") { vp.setPreviewShort(ctx, it) }
            Text(stringResource(R.string.settings_preview_note),
                color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            DropField(stringResource(R.string.settings_render_resolution), listOf(
                Opt(false, stringResource(R.string.settings_render_as_preview), stringResource(R.string.settings_default), key = "rfPreview"),
                Opt(true, stringResource(R.string.settings_render_full), stringResource(R.string.settings_render_full_hint), key = "rfFull"),
            ), vp.renderFull, "set:renderFull") { vp.setRenderFull(ctx, it) }
            SwitchRow(stringResource(R.string.settings_ten_bit_display), stringResource(R.string.settings_ten_bit_display_hint),
                vp.displayTenBit, "set:10display") { vp.setDisplayTenBit(ctx, it) }
            DropField(stringResource(R.string.settings_hdr_to_sdr), listOf(
                Opt(0, "OpenGL", stringResource(R.string.settings_tonemap_gl_hint), key = "tmGl"),
                Opt(1, stringResource(R.string.settings_tonemap_codec), stringResource(R.string.settings_tonemap_codec_hint), enabled = android.os.Build.VERSION.SDK_INT >= 33, key = "tmCodec"),
            ), vp.hdrToneMap, "set:toneMap") { vp.setHdrToneMap(ctx, it) }
            // the curve Xiaomi log clips are read in (the file doesn't say whether the camera mod recorded it)
            var xLog by remember { mutableStateOf(AppPrefs.xiaomiLog(ctx)) }
            DropField(stringResource(R.string.settings_xiaomi_log), listOf(
                Opt(se.gendut.klipp.engine.OpenDrt.Input.SLOG3, se.gendut.klipp.engine.OpenDrt.Input.SLOG3.label, stringResource(R.string.settings_xiaomi_log_mod), key = "xlogSlog3"),
                Opt(se.gendut.klipp.engine.OpenDrt.Input.MILOG, se.gendut.klipp.engine.OpenDrt.Input.MILOG.label, stringResource(R.string.settings_xiaomi_log_stock), key = "xlogMilog"),
            ), xLog, "set:xiaomiLog") { xLog = it; AppPrefs.setXiaomiLog(ctx, it) }
            Text(stringResource(R.string.settings_ten_bit_note), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            FaceComputeRows(ctx)

                }
                3 -> PanelCard(Modifier.padding(top = 8.dp)) {
            StorageSummary(ctx)
            ProxySection(ctx)
            var cacheSize by remember { mutableStateOf(0L) }
            androidx.compose.runtime.LaunchedEffect(se.gendut.klipp.engine.NodeCache.revision) {
                cacheSize = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.NodeCache.size(ctx) }
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_node_cache), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.settings_node_cache_hint, cacheSize / 1e9),
                        color = K.OnSurfaceVar, fontSize = 12.sp)
                }
                FlatTextButton(onClick = { se.gendut.klipp.engine.NodeCache.clear(ctx); cacheSize = 0 }, modifier = Modifier.testTag("set:clearNodeCache")) { Text(stringResource(R.string.settings_clear)) }
            }
            var renderAuto by remember { mutableStateOf(se.gendut.klipp.engine.RenderCache.auto) }
            SwitchRow(stringResource(R.string.settings_render_auto), stringResource(R.string.app_render_auto_hint), renderAuto, "set:renderAuto") {
                renderAuto = it; se.gendut.klipp.engine.RenderCache.setAuto(ctx, it)
            }
            var renderSize by remember { mutableStateOf(0L) }
            androidx.compose.runtime.LaunchedEffect(se.gendut.klipp.engine.RenderCache.revision) {
                renderSize = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.RenderCache.bytes() }
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_delete_renders_all), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.app_megabytes, renderSize / 1e6), color = K.OnSurfaceVar, fontSize = 12.sp)
                }
                FlatTextButton(onClick = { se.gendut.klipp.engine.RenderCache.clear(); renderSize = 0 }, modifier = Modifier.testTag("set:clearRenders")) { Text(stringResource(R.string.settings_clear)) }
            }
            McrawStorageRow(ctx)

                }
                4 -> PanelCard(Modifier.padding(top = 8.dp)) {
            Text(stringResource(R.string.settings_export_note), color = K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            var exp by remember { mutableStateOf(ExportSettings.load(ctx, null)) }
            ExportOptions(exp.copy(hdr = false), 1920, 1080, 60.0, hdrPossible = false,
                hdrBlocked = stringResource(R.string.settings_hdr_at_export), current = { exp.copy(hdr = false) }) { exp = it; ExportSettings.save(ctx, null, it) }

                }
                5 -> PanelCard(Modifier.padding(top = 8.dp)) {
            var bridge by remember { mutableStateOf(AppPrefs.agentBridge(ctx)) }
            SwitchRow(stringResource(R.string.settings_agent_bridge), stringResource(R.string.settings_agent_bridge_hint), bridge, "set:agentBridge") {
                bridge = it; AppPrefs.setAgentBridge(ctx, it); haptics.confirm()
            }

            Text(
                stringResource(R.string.settings_about, BuildConfigShim.version),
                color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
                }
                6 -> PanelCard(Modifier.padding(top = 8.dp)) {
            // every gesture, and the button that does the same where there is one: nothing needs more than one finger
            SectionLabel(stringResource(R.string.settings_help_gestures))
            for ((key, text) in TIPS) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag("help:$key")) {
                    Text(stringResource(text), color = K.OnSurface, fontSize = 14.sp, lineHeight = 19.sp)
                    TIP_BUTTONS[key]?.let { Text(stringResource(it), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 2.dp)) }
                }
            }
            var reset by remember { mutableStateOf(false) }
            PillButton(stringResource(R.string.settings_help_show_tips), {
                AppPrefs.resetTips(ctx); haptics.confirm(); reset = true
            }, Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("set:showTips"))
            if (reset) Text(stringResource(R.string.settings_help_tips_back), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp).testTag("set:tipsBack"))
                }
                9 -> PanelCard(Modifier.padding(top = 8.dp)) { GradingGuide() }
                8 -> PanelCard(Modifier.padding(top = 8.dp)) {
            // simple mode and the magnetic timeline: off, the app is advanced mode on tracks (the choices kept for later)
            var on by remember { mutableStateOf(experimental) }
            SwitchRow(stringResource(R.string.experimental_switch), stringResource(R.string.experimental_switch_hint), on, "set:experimental") {
                on = it; AppPrefs.setExperimental(ctx, it); onExperimental(it)
            }
            if (on) {
                if (onMode != null) ModeRow(simple, onMode)
                // (simple mode edits on the magnetic timeline always: this is the advanced mode's choice)
                if (!simple) {
                    var magnetic by remember { mutableStateOf(AppPrefs.magneticTimeline(ctx)) }
                    SwitchRow(stringResource(R.string.magnetic_setting), stringResource(R.string.magnetic_setting_hint), magnetic, "set:magnetic") {
                        magnetic = it; AppPrefs.setMagneticTimeline(ctx, it); onMagnetic(it)
                    }
                }
            }
                }
                7 -> AboutPage(about)
            }
        }
    }
}

/** A row on the settings' first page: an icon, the category and what is in it. */
@Composable
private fun CategoryRow(title: String, hint: String, icon: androidx.compose.ui.graphics.vector.ImageVector, tag: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = title, onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp).testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(K.SurfaceHigh), contentAlignment = Alignment.Center) { Icon(icon, null, tint = K.OnSurface, modifier = Modifier.size(20.dp)) }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(hint, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 2)
        }
        Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = -90f })
    }
}

@Composable
internal fun SwitchRow(title: String, hint: String, on: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(
        // (one switch for a screen reader – name, hint and state together: the inner one was a second stop, without a name)
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 10.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(hint, color = K.OnSurfaceVar, fontSize = 12.sp)
        }
        Spacer(Modifier.size(12.dp))
        Switch(on, null, Modifier.minimumInteractiveComponentSize(), colors = SwitchDefaults.colors(checkedThumbColor = K.OnPrimary, checkedTrackColor = K.Primary))
    }
}

/** The hue of the custom accent: drag along the strip. [onHue] gets the hue and whether the finger has lifted. */
@Composable
private fun HueStrip(hue: Float, onHue: (Float, Boolean) -> Unit) {
    val set by androidx.compose.runtime.rememberUpdatedState(onHue)
    val colors = remember { (0..12).map { Color(Tones.color(it * 30.0, 120.0, 80.0)) } }
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).height(44.dp).testTag("accent:hue")
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    var h = (down.position.x / size.width).coerceIn(0f, 1f) * 360f
                    set(h, false)
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        h = (c.position.x / size.width).coerceIn(0f, 1f) * 360f
                        set(h, false)
                        c.consume()
                    }
                    set(h, true)
                }
            },
    ) {
        androidx.compose.foundation.Canvas(Modifier.matchParentSize()) {
            val th = 16.dp.toPx()
            val top = (size.height - th) / 2
            drawRoundRect(androidx.compose.ui.graphics.Brush.horizontalGradient(colors), androidx.compose.ui.geometry.Offset(0f, top), androidx.compose.ui.geometry.Size(size.width, th), androidx.compose.ui.geometry.CornerRadius(th / 2))
            val x = (hue / 360f).coerceIn(0f, 1f) * size.width
            val gap = 5.dp.toPx()
            drawRect(K.Surface, androidx.compose.ui.geometry.Offset(x - gap, top), androidx.compose.ui.geometry.Size(gap * 2, th))
            drawRoundRect(K.OnSurface, androidx.compose.ui.geometry.Offset(x - 2.dp.toPx(), (size.height - 36.dp.toPx()) / 2), androidx.compose.ui.geometry.Size(4.dp.toPx(), 36.dp.toPx()), androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()))
        }
    }
}

/** What the chosen accent becomes in the interface: the filled buttons, and what is selected or on. */
@Composable
private fun AccentTones() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("accent:tones"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable fun tone(label: String, bg: Color, fg: Color, shape: androidx.compose.ui.graphics.Shape) = Box(
            Modifier.weight(1f).height(44.dp).clip(shape).background(bg), contentAlignment = Alignment.Center,
        ) { Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
        tone(stringResource(R.string.theme_tone_button), K.Primary, K.OnPrimary, RoundedCornerShape(topStart = 22.dp, bottomStart = 22.dp, topEnd = 8.dp, bottomEnd = 8.dp))
        tone(stringResource(R.string.theme_tone_selected), K.Primary, K.OnPrimary, RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp, topEnd = 22.dp, bottomEnd = 22.dp))
    }
}


/**
 * What Klipp's own files take on the phone and what is left: proxies, node caches, pre-rendered pieces, freeze frames
 * (images and their videos), reversed clips and ProRes clips' intermediates (counted as "other") – all made again when needed – with a warning when space runs low (a
 * proxy or a render that can't be written stops).
 */
@Composable
private fun StorageSummary(ctx: android.content.Context) {
    var use by remember { mutableStateOf<se.gendut.klipp.engine.StorageUse.Use?>(null) }
    androidx.compose.runtime.LaunchedEffect(se.gendut.klipp.engine.Proxies.revision, se.gendut.klipp.engine.NodeCache.revision,
        se.gendut.klipp.engine.RenderCache.revision, se.gendut.klipp.engine.HoldVideos.revision, se.gendut.klipp.engine.McrawStore.revision) {
        // (the MotionCam develops count in the total; their own row below says how much)
        use = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.StorageUse.use(ctx) }
    }
    val u = use ?: return
    val gb = { b: Long -> b / 1e9 }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("set:storage")) {
        Text(stringResource(R.string.settings_storage_summary, gb(u.total), gb(u.free)),
            color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.settings_storage_parts, gb(u.proxies), gb(u.cache), gb(u.renders), gb(u.other)),
            color = K.OnSurfaceVar, fontSize = 12.sp)
        // (the user's own – projects and their media, voice-overs, speech, LUTs, fonts: counted, never cleared – B13)
        Text(stringResource(R.string.settings_storage_kept, gb(u.kept)), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("set:storageKept"))
        if (u.free < LOW_SPACE) Text(stringResource(R.string.settings_storage_low), color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp))
    }
    // the warning's limit: said when a project is opened
    var lim by remember { mutableStateOf(se.gendut.klipp.engine.StorageUse.limitGb(ctx)) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(stringResource(R.string.settings_storage_warn), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.settings_storage_warn_hint), color = K.OnSurfaceVar, fontSize = 12.sp)
        // (onto a second line where they don't fit: the last one read "50" without its GB)
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (v in se.gendut.klipp.engine.StorageUse.LIMITS_GB)
                ToggleChip(if (v == 0) stringResource(R.string.properties_off) else "$v GB", lim == v, { lim = v; se.gendut.klipp.engine.StorageUse.setLimitGb(ctx, v) }, Modifier.testTag("set:warnGb$v"))
        }
    }
}

private const val LOW_SPACE = 2_000_000_000L

/** The MotionCam RAW develops (engine/McrawStore): their size and Clear – made again only by importing the .mcraw again. */
@Composable
private fun McrawStorageRow(ctx: android.content.Context) {
    var size by remember { mutableStateOf(0L) }
    androidx.compose.runtime.LaunchedEffect(se.gendut.klipp.engine.McrawStore.revision) {
        size = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.McrawStore.bytes(ctx) }
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.mcraw_storage), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.mcraw_storage_hint, size / 1e9), color = K.OnSurfaceVar, fontSize = 12.sp)
        }
        FlatTextButton(onClick = { ask = true }, modifier = Modifier.testTag("set:clearMcraw")) { Text(stringResource(R.string.settings_clear)) }
    }
    // (asked first: the develops projects use go too – their clips are offline until the .mcraw is imported again)
    if (ask) androidx.compose.material3.AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text(stringResource(R.string.mcraw_clear_title)) },
        text = { Text(stringResource(R.string.mcraw_clear_text)) },
        confirmButton = {
            FlatTextButton(onClick = {
                ask = false
                scope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.McrawStore.clearAll(ctx) }; size = 0 }
            }, modifier = Modifier.testTag("set:clearMcraw:yes")) { Text(stringResource(R.string.settings_clear)) }
        },
        dismissButton = { FlatTextButton(onClick = { ask = false }) { Text(stringResource(R.string.app_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * Where face analysis runs (engine/FaceCompute.kt): Automatic – the GPU first, the CPU if it fails – or the CPU; and
 * what the last face analysis used, and why the GPU is off on this phone if it failed.
 */
@Composable
private fun FaceComputeRows(ctx: android.content.Context) {
    val fc = FaceCompute
    DropField(stringResource(R.string.settings_face_compute), listOf(
        Opt(FaceCompute.Mode.AUTO, stringResource(R.string.settings_face_auto), stringResource(R.string.settings_face_auto_hint), key = "faceAuto"),
        Opt(FaceCompute.Mode.CPU, stringResource(R.string.settings_face_cpu), stringResource(R.string.settings_face_cpu_hint), key = "faceCpu"),
    ), fc.mode, "set:faceCompute") { fc.setMode(ctx, it) }
    val failure = fc.gpuFailure
    val last = fc.last
    val lines = listOfNotNull(
        stringResource(R.string.settings_face_note),
        if (fc.mode == FaceCompute.Mode.AUTO && failure != null) stringResource(R.string.settings_face_gpu_off, failure) else null,
        last?.takeIf { it.outcome == "done" && it.frames > 0 }?.let { r ->
            val path = when {
                r.path == FaceCompute.Path.GPU -> stringResource(R.string.settings_face_path_gpu)
                r.path == FaceCompute.Path.YUNET -> stringResource(R.string.settings_face_path_yunet)
                r.fellBack != null -> stringResource(R.string.settings_face_path_cpu_fallback)
                else -> stringResource(R.string.settings_face_path_cpu)
            }
            stringResource(R.string.settings_face_last, path, r.frames, if (r.calls > 0) (r.callMs / r.frames).roundToInt() else 0)
        },
    )
    Text(lines.joinToString("\n"), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("set:faceInfo"))
    if (fc.mode == FaceCompute.Mode.AUTO && failure != null)
        FlatTextButton(onClick = { fc.setMode(ctx, FaceCompute.Mode.AUTO) }, modifier = Modifier.padding(start = 8.dp).testTag("set:faceRetry")) {
            Text(stringResource(R.string.settings_face_retry))
        }
}
