package se.gendut.klipp

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.layout.layout

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.OwnSounds
import se.gendut.klipp.engine.SoundFx
import java.io.File

/**
 * Sound effects (CC0): packs to download (BigSoundBank, Kenney), and the sounds found on Freesound before its search was
 * removed (2026-11, its API terms don't cover a paid app) – those stay usable. A tap on ▶ plays a sound; "Add" places it
 * at the playhead on the first free audio track ([onAdd]). The user's own packs are imported above them ([OwnSounds]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SoundFxSheet(
    onDismiss: () -> Unit,
    /** As the edit page's Sound: the sheet is titled "Sound" and has text read aloud as a third tab. */
    speech: Boolean = false,
    /** The sheet's title (simple mode: Sounds); null = the sound library. */
    title: String? = null,
    /** Below the list, always in view (simple mode's sound switches). */
    footer: (@Composable () -> Unit)? = null,
    /** The media addresses projects use: a pack's sounds among them are kept when it is removed or added again. */
    inUse: suspend () -> MediaRefs.Inventory = { MediaRefs.Inventory.of(emptySet()) },
    editor: EditorState? = null,
    onAdd: (File, String, Double) -> Unit,
) {
    val ctx = LocalContext.current
    val preview = remember { Preview(ctx) }
    DisposableEffect(Unit) { onDispose { preview.release() } }
    StopWhenHidden { preview.stop() }
    var pending by remember { mutableStateOf<Triple<File, String, Double>?>(null) }
    val item = pending
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val choose: ((File, String, Double) -> Unit)? = if (editor == null) null else { file, label, duration ->
        focus.clearFocus()
        preview.stop()
        pending = Triple(file, label, duration)
    }
    val audio = if (editor != null && item != null) {
        val plan = remember(editor, editor.tracks, editor.clips, editor.trackStates) { AudioPlacement(editor) }
        remember(plan, item) { androidx.compose.runtime.derivedStateOf { plan.suggest(editor.playhead, item.third) } }.value
    } else null
    var open by remember { mutableStateOf(true) }
    DockSheet("sfxDock", onDismiss, low = item != null, onClosing = { open = false; preview.stop() },
        placement = if (item != null && editor != null) Placement(editor, PanelTask.SOUND, audioIndex = audio) else null) { close ->
        var tab by remember { mutableStateOf(0) }
        Box(Modifier.fillMaxWidth().weight(1f).upwardStaysInside().testTag("sfxSheet")) {
        // Keep list position, generated speech and the draft alive while positioning.
        Column(Modifier.fillMaxSize().layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            layout(child.width, child.height) { if (item == null) child.placeRelative(0, 0) }
        }) {
            // (Done closes it: a docked sheet isn't swiped away)
            SheetHeader(title ?: stringResource(R.string.sfx_title)) { close() }
            if (tab < 1) Text(stringResource(R.string.sfx_license_note), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            // (the phone's own music and sound files are imported in Media, with the videos and pictures)
            if (tab < 1) Text(stringResource(R.string.sfx_own_files_in_media), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("sfx:ownFiles"))
            val tabs = listOf(ToolTab(stringResource(R.string.sfx_tab_packs), Ic.Note, "sfxTab:0")) +
                (if (speech) listOf(ToolTab(stringResource(R.string.sfx_tab_speech), Ic.Mic, "sfxTab:1")) else emptyList())
            if (tabs.size > 1) ToolTabs(tabs, tab, { tab = it; preview.stop() }, Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            Column(Modifier.fillMaxWidth().weight(1f)) {
                when (tab) {
                    0 -> PacksTab(preview, inUse, onAdd, choose)
                    else -> TextToSpeechCard(onAdd, choose, preview.playing, { f -> if (f == null) preview.stop() else preview.toggle(f.path, f.toURI().toString()) }, open)
                }
            }
            footer?.invoke()
        }
        if (item != null && editor != null) {
            androidx.activity.compose.BackHandler { preview.stop(); pending = null }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
                PlacementToggle(true) { preview.stop(); pending = null }
                SoundRow(item.second, item.third, preview.playing == item.first.path,
                    { preview.toggle(item.first.path, item.first.toURI().toString()) },
                    { preview.stop(); onAdd(item.first, item.second, item.third) }, canAdd = audio != null)
                Text(if (audio == null) stringResource(R.string.placement_locked)
                    else stringResource(R.string.placement_suggested) + " · A" + (audio + 1),
                    color = if (audio == null) K.Error else K.OnSurface, fontSize = 14.sp)
                Text(stringResource(R.string.placement_at, formatTc(editor.playhead)), color = K.Primary, fontSize = 15.sp)
            }
        }
        MessageHost(Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
        }
    }
}

/**
 * [stop] when the app goes to the background (home, the screen locked, a call), as the film does: a long sound of the
 * user's own played on with nothing on screen to stop it.
 */
@Composable
internal fun StopWhenHidden(stop: () -> Unit) {
    val now by rememberUpdatedState(stop)
    LifecycleStartEffect(Unit) { onStopOrDispose { now() } }
}

/** Plays one sound at a time (a file or a URL). */
private class Preview(ctx: Context) {
    val player: ExoPlayer = ExoPlayer.Builder(ctx).build()
    var playing by mutableStateOf<String?>(null)
        private set

    init {
        player.addListener(object : androidx.media3.common.Player.Listener {
            // (at its end, or unplayable: the button is ▶ again)
            override fun onPlaybackStateChanged(state: Int) { if (state == androidx.media3.common.Player.STATE_ENDED) playing = null }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { playing = null }
        })
    }

    fun toggle(key: String, uri: String) {
        if (playing == key) { stop(); return }
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.play()
        playing = key
    }

    fun stop() { player.stop(); playing = null }
    fun release() = player.release()
}

@Composable
private fun PacksTab(preview: Preview, inUse: suspend () -> MediaRefs.Inventory, onAdd: (File, String, Double) -> Unit, choose: ((File, String, Double) -> Unit)?) {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val rev = SoundFx.revision
    var open by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val installedPacks = remember(rev) { SoundFx.PACKS.filter { SoundFx.installed(ctx, it) }.map { it.id }.toSet() }
    // (above the list, not in it: as the list's first row it appeared scrolled out of view)
    error?.let { e -> Text(e, color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("sfx:error")) }
    // packs that can't be downloaded now (no file on Klipp's own release yet): say why, once, above the list
    if (SoundFx.PACKS.any { it.bundled == null && it.id !in installedPacks })
        Text(stringResource(R.string.sfx_packs_moving), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("sfx:moving"))
    // the user's own sounds (read off the main thread: a pack can hold hundreds)
    val own by produceState(emptyList<OwnSounds.Pack>(), rev) { value = withContext(Dispatchers.IO) { OwnSounds.packs(ctx) } }
    var query by remember { mutableStateOf("") }
    val found = remember(own, query) { OwnSounds.find(own, query) }
    var removing by remember { mutableStateOf<OwnSounds.Pack?>(null) }
    val outcome = OwnSounds.outcome
    LaunchedEffect(outcome) { outcome?.pack?.let { open = it; query = "" } }
    DisposableEffect(Unit) { onDispose { OwnSounds.seen() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> OwnSounds.start(ctx, uris) }
    outcome?.let { o ->
        Text(ownSoundsMessage(ctx, o), color = if (o.problem != null || o.added == 0) K.Error else K.OnSurface, fontSize = 12.sp, lineHeight = 16.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("own:outcome").semantics { liveRegion = LiveRegionMode.Polite })
    }
    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.own_sounds_remove_title, p.name ?: stringResource(R.string.own_sounds_files))) },
            text = { Text(stringResource(R.string.own_sounds_remove_text)) },
            confirmButton = {
                FlatTextButton(onClick = {
                    haptics.heavy(); preview.stop(); removing = null
                    scope.launch {
                        val r = OwnSounds.remove(ctx, p.id, p.sounds.mapTo(HashSet()) { it.file }, inUse)
                        if (!r.checked) toaster?.show(Str.t(R.string.sfx_remove_unchecked))
                        else if (r.kept > 0) toaster?.show(ctx.resources.getQuantityString(R.plurals.sfx_kept_in_use, r.kept, r.kept))
                    }
                }, modifier = Modifier.testTag("own:removeConfirm")) { Text(stringResource(R.string.own_sounds_remove), color = K.Error) }
            },
            dismissButton = { FlatTextButton(onClick = { removing = null }) { Text(stringResource(R.string.app_cancel)) } },
            containerColor = K.SurfaceHigh,
        )
    }
    val ownRow: @Composable (SoundFx.Sound) -> Unit = { s ->
        SoundRow(s.name, s.seconds, preview.playing == s.file.path, { preview.toggle(s.file.path, s.file.toURI().toString()) }, { onAdd(s.file, s.name, s.seconds) },
            place = choose?.let { pick -> { pick(s.file, s.name, s.seconds) } }, subtitle = s.author)
    }
    LazyColumn(Modifier.fillMaxWidth().testTag("sfx:list")) {
        item(key = "own:head") {
            val busy = OwnSounds.progress
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(stringResource(R.string.own_sounds_title), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (busy != null) stringResource(R.string.own_sounds_importing, (busy * 100).toInt()) else stringResource(R.string.own_sounds_formats),
                        color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp)
                }
                if (busy != null) PillButton(stringResource(R.string.app_cancel), { OwnSounds.cancel() }, Modifier.testTag("own:cancel"), filled = false)
                else PillButton(stringResource(R.string.own_sounds_import), {
                    error = null
                    // (some file apps call a zip, or an Ogg file, just that: what a file is, is read from the file)
                    runCatching { picker.launch(arrayOf("audio/*", "application/zip", "application/x-zip-compressed", "application/ogg", "application/octet-stream")) }
                        .onFailure { error = Str.t(R.string.own_sounds_no_picker) }
                }, Modifier.testTag("own:import"))
            }
            if (busy != null) LinearProgressIndicator(progress = { busy }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = K.Primary)
        }
        if (own.isNotEmpty()) item(key = "own:search") {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { Field(query, { query = it }, stringResource(R.string.own_sounds_search), "own:search") }
        }
        if (query.isNotBlank() && own.isNotEmpty()) {
            if (found.isEmpty()) item(key = "own:none") {
                Text(stringResource(R.string.own_sounds_no_match), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("own:none"))
            }
            items(found, key = { it.file.path }) { ownRow(it) }
        } else for (p in own) {
            item(key = p.id) {
                Row(Modifier.fillMaxWidth().clickable { haptics.tick(); open = if (open == p.id) null else p.id }
                    .padding(horizontal = 16.dp, vertical = 8.dp).testTag("ownPack:${p.id}"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name ?: stringResource(R.string.own_sounds_files), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(pluralStringResource(R.plurals.own_sounds_count, p.sounds.size, p.sounds.size), color = K.OnSurfaceVar, fontSize = 12.sp)
                    }
                    Text(if (open == p.id) "▲" else "▼", color = K.OnSurfaceVar, fontSize = 14.sp)
                }
            }
            if (open == p.id) {
                items(p.sounds, key = { it.file.path }) { ownRow(it) }
                item(key = p.id + ":remove") {
                    Text(stringResource(R.string.sfx_remove_pack), color = K.Error, fontSize = 13.sp,
                        modifier = Modifier.clickable { removing = p }.padding(horizontal = 16.dp, vertical = 14.dp).testTag("own:remove:${p.id}"))
                }
            }
        }
        for (pack in SoundFx.PACKS) {
            val installed = pack.id in installedPacks
            val progress = SoundFx.progress[pack.id]
            item(key = pack.id) {
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = installed) { haptics.tick(); open = if (open == pack.id) null else pack.id }
                        .padding(horizontal = 16.dp, vertical = 8.dp).testTag("sfxPack:${pack.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(pack.name, color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(pack.descRes) + " · " + stringResource(R.string.sfx_size_mb, pack.mb) + " · " + pack.source, color = K.OnSurfaceVar, fontSize = 12.sp)
                    }
                    when {
                        progress != null -> Text("${(progress * 100).toInt()} %", color = K.Primary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        installed -> Text(if (open == pack.id) "▲" else "▼", color = K.OnSurfaceVar, fontSize = 14.sp)
                        pack.bundled == null -> Text(stringResource(R.string.sfx_pack_unavailable), color = K.OnSurfaceVar, fontSize = 12.sp,
                            modifier = Modifier.testTag("sfxUnavailable:${pack.id}"))
                        else -> PillButton(stringResource(R.string.sfx_download), {
                            error = null
                            scope.launch {
                                SoundFx.download(ctx, pack, inUse()).onSuccess { open = pack.id }
                                    .onFailure { error = Str.t(R.string.sfx_download_failed, it.message.orEmpty()) }
                            }
                        }, Modifier.testTag("sfxDownload:${pack.id}"))
                    }
                }
                if (progress != null) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = K.Primary)
            }
            if (installed && open == pack.id) {
                val sounds = SoundFx.sounds(ctx, pack.id)
                items(sounds, key = { it.file.path }) { s -> SoundRow(s.name, s.seconds, preview.playing == s.file.path, { preview.toggle(s.file.path, s.file.toURI().toString()) }, { onAdd(s.file, s.name, s.seconds) }, place = choose?.let { pick -> { pick(s.file, s.name, s.seconds) } }) }
                item(key = pack.id + ":remove") {
                    Text(stringResource(R.string.sfx_remove_pack), color = K.Error, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).clickable {
                            haptics.heavy(); preview.stop(); open = null
                            // (the sounds a project uses stay: the project links them)
                            scope.launch {
                                val r = SoundFx.remove(ctx, pack, inUse())
                                if (!r.checked) toaster?.show(Str.t(R.string.sfx_remove_unchecked))
                                else if (r.kept > 0) toaster?.show(ctx.resources.getQuantityString(R.plurals.sfx_kept_in_use, r.kept, r.kept))
                            }
                        })
                }
            }
        }
        // sounds downloaded from Freesound before its search was removed: still listed, still usable
        val earlier = SoundFx.sounds(ctx, SoundFx.FREESOUND)
        if (earlier.isNotEmpty()) {
            item(key = "freesound") {
                Row(Modifier.fillMaxWidth().clickable { haptics.tick(); open = if (open == SoundFx.FREESOUND) null else SoundFx.FREESOUND }
                    .padding(horizontal = 16.dp, vertical = 8.dp).testTag("sfxPack:freesound"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Freesound", color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.sfx_freesound_earlier, earlier.size), color = K.OnSurfaceVar, fontSize = 12.sp)
                    }
                    Text(if (open == SoundFx.FREESOUND) "▲" else "▼", color = K.OnSurfaceVar, fontSize = 14.sp)
                }
            }
            if (open == SoundFx.FREESOUND) items(earlier, key = { it.file.path }) { s ->
                SoundRow(s.name, s.seconds, preview.playing == s.file.path, { preview.toggle(s.file.path, s.file.toURI().toString()) }, { onAdd(s.file, s.name, s.seconds) }, place = choose?.let { pick -> { pick(s.file, s.name, s.seconds) } }, subtitle = s.author)
            }
        }
        item { Spacer(Modifier.height(40.dp)) }
    }
}

/** How an import of own sounds went, in the user's words. */
internal fun ownSoundsMessage(ctx: Context, o: OwnSounds.Outcome): String = listOfNotNull(
    if (o.added > 0) ctx.resources.getQuantityString(R.plurals.own_sounds_added, o.added, o.added) else null,
    when (o.problem) {
        OwnSounds.Problem.UNREADABLE -> ctx.getString(R.string.own_sounds_unreadable)
        OwnSounds.Problem.TOO_LARGE -> ctx.getString(R.string.own_sounds_too_large)
        OwnSounds.Problem.NO_SPACE -> ctx.getString(R.string.own_sounds_no_space)
        OwnSounds.Problem.NO_SOUNDS -> ctx.getString(R.string.own_sounds_none)
        null -> null
    },
    if (o.skipped > 0) ctx.resources.getQuantityString(R.plurals.own_sounds_skipped, o.skipped, o.skipped) else null,
).joinToString("\n")

@Composable
private fun SoundRow(name: String, seconds: Double, playing: Boolean, onPlay: () -> Unit, onAdd: () -> Unit, subtitle: String? = null, busy: Boolean = false, canAdd: Boolean = true, place: (() -> Unit)? = null) {
    val haptics = rememberHaptics()
    val playLabel = stringResource(if (playing) R.string.own_sounds_stop else R.string.own_sounds_play, name)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).background(if (playing) K.Primary else K.SurfaceHigh).clickable(role = Role.Button) { haptics.tick(); onPlay() }
                .semantics { contentDescription = playLabel }.testTag("sfxPlay:$name"),
            contentAlignment = Alignment.Center,
        ) { Text(if (playing) "■" else "▶", color = if (playing) K.OnPrimary else K.OnSurface, fontSize = 13.sp) }
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(name, color = K.OnSurface, fontSize = 14.sp, maxLines = 1)
            Text(listOfNotNull(stringResource(R.string.sfx_seconds, seconds), subtitle?.takeIf { it.isNotBlank() }).joinToString(" · "), color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1)
        }
        if (place != null && !busy) PillButton(stringResource(R.string.placement_place), place, Modifier.testTag("sfxPlace:$name"), filled = false)
        if (busy) Text("…", color = K.Primary, fontSize = 16.sp)
        else PillButton(stringResource(R.string.sfx_add), { haptics.confirm(); onAdd() }, Modifier.testTag("sfxAdd:$name"), filled = false, enabled = canAdd)
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String, tag: String, onDone: (() -> Unit)? = null) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh).padding(horizontal = 14.dp, vertical = 12.dp)) {
        if (value.isEmpty()) Text(hint, color = K.OnSurfaceVar, fontSize = 15.sp)
        BasicTextField(
            value = value, onValueChange = onChange, singleLine = true,
            textStyle = TextStyle(color = K.OnSurface, fontSize = 15.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
            keyboardOptions = KeyboardOptions(imeAction = if (onDone != null) ImeAction.Search else ImeAction.Done),
            keyboardActions = KeyboardActions(onSearch = { onDone?.invoke() }, onDone = { onDone?.invoke() }),
            modifier = Modifier.fillMaxWidth().testTag(tag),
        )
    }
}
