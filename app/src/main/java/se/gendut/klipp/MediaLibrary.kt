package se.gendut.klipp

import android.net.Uri
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.BinSnap
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.MediaKindFilter

/** The Media panel's data and actions (the engine in the app, a fake in tests). */
interface MediaLibrary {
    val media: List<MediaInfo>
    val bins: List<BinSnap>
    val busy: Boolean
    fun uriOf(item: Long): Uri?
    /** Number of timeline clips that use the media. */
    fun usage(item: Long): Int
    fun newBin(name: String, parent: Long?)
    fun moveToBin(items: List<Long>, bin: Long?)
    fun rename(item: Long, name: String)
    fun renameBin(bin: Long, name: String)
    /** Remove media and folders (with their contents) from the project – and the timeline clips that use them. */
    fun delete(items: List<Long>, bins: List<Long>)
    /** Finds the missing files in a folder (and its subfolders) by name and links them again. */
    fun relinkFromFolder(tree: Uri) {}
    /** Missing files the folder had only other files of the same name for: asked one by one. */
    val relinkDoubts: List<se.gendut.klipp.engine.RelinkDoubt> get() = emptyList()
    /** Links a missing file to the file the user chose among its doubt's – as it is. */
    fun relinkAnyway(item: Long, uri: Uri) {}
    /** A doubted missing file stays missing. */
    fun dropRelinkDoubt(item: Long) {}
    /** The clips at the end of the timeline, in this order. */
    fun appendToTimeline(items: List<Long>) {}
    /** Request access only to the collections used by offline media. */
    val missingLibraryKinds: Set<VideoLibrary.Kind> get() = emptySet()
    /** Opens those files again (after the permission was given). */
    fun reopenFromLibrary() {}
    /** A ProRes file's conversion (null = not ProRes): shown on its card. */
    fun proRes(item: Long): se.gendut.klipp.engine.ProRes.Status? = null
    /** An APV file this phone has no decoder for (converted the ProRes way when allowed): its card says APV. */
    fun isApv(item: Long): Boolean = false

    /** All media in a folder and its subfolders. */
    fun mediaInBin(bin: Long): List<Long> {
        val sub = bins.filter { it.parent == bin }.map { it.id }
        return media.filter { it.bin == bin }.map { it.id } + sub.flatMap { mediaInBin(it) }
    }
}

/** A rename or a new folder: dialog with a text field. */
private data class NameAsk(val title: String, val initial: String, val done: (String) -> Unit)

/**
 * The Media panel: folders (bins) as in other editing programs, tap = open in the Source monitor, hold = select (multiple).
 * Selected items can be moved to a folder, renamed or removed from the project. If the media is used in the
 * timeline the panel asks first – those clips are removed too. The files on the phone are never touched.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaSheet(
    visible: Boolean, lib: MediaLibrary, onImport: (Long?) -> Unit, onOpen: (MediaInfo) -> Unit, onClose: () -> Unit,
    /** Text-based editing: the file opens in the source monitor's text view (null = no such tab). */
    onOpenText: ((MediaInfo) -> Unit)? = null,
    /** What an import just brought in, in order: shown and selected, ready to be added to the timeline. */
    fresh: List<Long> = emptyList(),
) {
    val haptics = rememberHaptics()
    // the library, or text-based editing (pick a file, then its text)
    var tab by remember { mutableStateOf(0) }
    var folder by remember { mutableStateOf<Long?>(null) }
    var picked by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pickedBins by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var ask by remember { mutableStateOf<NameAsk?>(null) }
    // An import can keep arriving while a menu or confirmation is up.
    data class Pick(val items: List<Long>, val bins: List<Long>)
    fun selection() = Pick(picked.toList(), pickedBins.toList())
    fun deselect(target: Pick) {
        picked = picked - target.items.toSet()
        pickedBins = pickedBins - target.bins.toSet()
    }
    var confirmDelete by remember { mutableStateOf<Pick?>(null) }
    var moveMenu by remember { mutableStateOf<Pick?>(null) }
    val ctx0 = androidx.compose.ui.platform.LocalContext.current
    // what is shown: every kind, or only videos, pictures or sound; as cards or as a list with columns (kept)
    var filter by remember { mutableStateOf(MediaKindFilter.ALL) }
    var listView by remember { mutableStateOf(AppPrefs.mediaListView(ctx0)) }
    var sort by remember { mutableStateOf(MediaSort(MediaColumn.NAME, true)) }
    // the folder may have disappeared (undo, deleted)
    if (folder != null && lib.bins.none { it.id == folder }) folder = null
    val selecting = picked.isNotEmpty() || pickedBins.isNotEmpty()
    fun clearPick() { picked = emptySet(); pickedBins = emptySet() }
    // closing the sheet closes what was open in it – the name card too (it lies outside the sheet's animation)
    LaunchedEffect(visible) { if (!visible) { clearPick(); ask = null; confirmDelete = null; moveMenu = null } }
    // (the items of one import can come in turns – RAW video as it is developed: the new ones join those selected, and one
    // the user took out stays out)
    val freshSeen = remember { mutableSetOf<Long>() }
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val choosing = confirmDelete != null || moveMenu != null || ask != null
    LaunchedEffect(visible, fresh, choosing) {
        if (!visible || fresh.isEmpty()) { freshSeen.clear(); return@LaunchedEffect }
        // Leave the selection and its folder alone until the open action is finished.
        if (choosing) return@LaunchedEffect
        val new = fresh.filter { it !in freshSeen }
        if (new.isEmpty()) return@LaunchedEffect
        // (the snapshot that has them: the sheet can be told a moment before the list is read again)
        androidx.compose.runtime.snapshotFlow { lib.media.mapTo(HashSet()) { it.id }.containsAll(new) }.first { it }
        if (freshSeen.isEmpty()) { pickedBins = emptySet(); picked = emptySet(); filter = MediaKindFilter.ALL; tab = 0 }
        val first = lib.media.firstOrNull { it.id == new.first() } ?: return@LaunchedEffect
        folder = first.bin
        freshSeen += new
        picked = picked + new
        val at = lib.media.filter { it.bin == folder }.indexOfFirst { it.id == new.first() }
        if (at >= 0) gridState.animateScrollToItem(lib.bins.count { it.parent == folder } + at)
    }
    // back: the name card, then the selection, then up out of a folder (as the arrow beside its path), before the sheet
    // itself (the app's handler, see Back.kt)
    val inFolderView = folder != null && (tab == 0 || onOpenText == null)
    androidx.activity.compose.BackHandler(enabled = visible && (ask != null || selecting || inFolderView)) {
        when {
            ask != null -> ask = null
            selecting -> clearPick()
            else -> folder = lib.bins.firstOrNull { it.id == folder }?.parent
        }
    }

    // (the dimming and the sheet: one way, also from where a finger lets go of the sheet)
    val pull = remember { PanelPull() }
    val way = panelWay(visible, pull)
    PanelSlide(visible, way = way, share = 0f, fade = true) {
        Box(
            Modifier.fillMaxSize().background(Color(0x99000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onClose() }
        )
    }
    PanelSlide(visible, pull = pull, way = way) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Column(
                // (pulled down it closes, as a tap beside it)
                Modifier.fillMaxWidth().fillMaxHeight(0.72f).pullDownToClose(pull = pull) { haptics.tick(); onClose() }
                    .clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)).background(K.Surface)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    .padding(top = 10.dp)
                    .testTag("mediaSheet")
            ) {
                Box(Modifier.align(Alignment.CenterHorizontally).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(K.OutlineVar))
                // files the project can't open any more (moved, renamed folder, another phone): found in a folder all at once
                val missing = lib.media.count { it.offline }
                val pickFolder = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { tree ->
                    if (tree != null) lib.relinkFromFolder(tree)
                }
                val toaster = LocalToaster.current
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val kinds = if (missing > 0) lib.missingLibraryKinds else emptySet()
                var permissionRevision by remember { mutableIntStateOf(0) }
                val askMedia = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
                    permissionRevision++
                }
                androidx.lifecycle.compose.LifecycleResumeEffect(visible) {
                    if (visible) permissionRevision++
                    onPauseOrDispose {}
                }
                val denied = remember(kinds, permissionRevision) { kinds.filterNot { VideoLibrary.hasAccess(ctx, it) }.toSet() }
                val requestable = remember(kinds, permissionRevision) {
                    denied + kinds.filter { VideoLibrary.isPartial(ctx, it) }
                }
                LaunchedEffect(visible, kinds, permissionRevision) {
                    if (visible && kinds.size > denied.size) lib.reopenFromLibrary()
                }
                if (missing > 0 && !selecting) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("media:missing"), verticalAlignment = Alignment.CenterVertically) {
                        Text(pluralStringResource(R.plurals.medialibrary_missing, missing, missing), color = K.Error, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (requestable.isNotEmpty()) {
                            PillButton(stringResource(R.string.medialibrary_allow_media), { haptics.confirm(); askMedia.launch(VideoLibrary.permissionsFor(requestable)) }, Modifier.testTag("media:allowVideos"), filled = true)
                            RoundIcon(Ic.Folder, stringResource(R.string.medialibrary_find_in_folder), modifier = Modifier.testTag("media:relink")) { pickFolder.openPicker(null, toaster) }
                        } else PillButton(stringResource(R.string.medialibrary_find_in_folder), { haptics.confirm(); pickFolder.openPicker(null, toaster) }, Modifier.testTag("media:relink"), icon = Ic.Folder, filled = false)
                    }
                }
                if (selecting) {
                    // selection mode: actions in the header
                    val actions: @Composable () -> Unit = {
                        Box {
                            SpringChip(stringResource(R.string.medialibrary_move), false, { moveMenu = selection() }, Modifier.testTag("mediaMove"))
                            androidx.compose.material3.DropdownMenu(moveMenu != null, { moveMenu = null }, containerColor = K.SurfaceHighest) {
                                @Composable
                                fun dest(label: String, bin: Long?) = androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(label, color = K.OnSurface) },
                                    onClick = {
                                        val targets = moveMenu ?: return@DropdownMenuItem
                                        moveMenu = null; haptics.confirm()
                                        // a folder can't be moved into itself
                                        lib.moveToBin(targets.items + targets.bins.filter { it != bin }, bin)
                                        deselect(targets)
                                    },
                                    modifier = Modifier.testTag("moveTo:${bin ?: "root"}"),
                                )
                                dest(stringResource(R.string.medialibrary_top_level), null)
                                for (b in lib.bins.sortedBy { it.name.lowercase() }) if (b.id !in moveMenu?.bins.orEmpty()) dest(binPath(lib.bins, b.id), b.id)
                            }
                        }
                        val renameTitle = stringResource(R.string.medialibrary_rename)
                        val renameBinTitle = stringResource(R.string.medialibrary_rename_folder)
                        if (picked.size + pickedBins.size == 1) SpringChip(renameTitle, false, {
                            val target = selection()
                            val m = target.items.singleOrNull()?.let { id -> lib.media.firstOrNull { it.id == id } }
                            val b = target.bins.singleOrNull()?.let { id -> lib.bins.firstOrNull { it.id == id } }
                            ask = when {
                                m != null -> NameAsk(renameTitle, m.name) { lib.rename(m.id, it); deselect(target) }
                                b != null -> NameAsk(renameBinTitle, b.name) { lib.renameBin(b.id, it); deselect(target) }
                                else -> null
                            }
                        }, Modifier.testTag("mediaRename"))
                        SpringChip(stringResource(R.string.medialibrary_delete), false, { confirmDelete = selection() }, Modifier.testTag("mediaDelete"))
                    }
                    val title: @Composable (Modifier) -> Unit = { m ->
                        RoundIcon(Ic.Close, stringResource(R.string.medialibrary_deselect)) { clearPick() }
                        Text(pluralStringResource(R.plurals.medialibrary_selected_count, picked.size + pickedBins.size, picked.size + pickedBins.size), color = K.OnSurface, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = m)
                    }
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp)) {
                        val gap = Arrangement.spacedBy(6.dp)
                        // (a narrow phone or large text: the actions on a line of their own – Delete was squeezed at the edge)
                        if (maxWidth / androidx.compose.ui.platform.LocalDensity.current.fontScale < 324.dp) Column(verticalArrangement = gap) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = gap, verticalAlignment = Alignment.CenterVertically) { title(Modifier.weight(1f)) }
                            androidx.compose.foundation.layout.FlowRow(Modifier.padding(horizontal = 8.dp), horizontalArrangement = gap, verticalArrangement = gap) { actions() }
                        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = gap, verticalAlignment = Alignment.CenterVertically) {
                            title(Modifier.weight(1f)); actions()
                        }
                    }
                    // the selected clips onto the timeline, in the order they were selected (a Set keeps it)
                    if (picked.isNotEmpty() && pickedBins.isEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                        PillButton(pluralStringResource(R.plurals.medialibrary_add_selected, picked.size, picked.size), {
                            haptics.confirm(); lib.appendToTimeline(picked.toList()); clearPick(); onClose()
                        }, on = true, modifier = Modifier.fillMaxWidth().testTag("mediaAdd"))
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.medialibrary_title), color = K.OnSurface, fontSize = 28.sp, lineHeight = 36.sp, fontFamily = Type.Heavy, modifier = Modifier.weight(1f))
                        val newFolder = stringResource(R.string.medialibrary_new_folder)
                        val newFolderName = stringResource(R.string.medialibrary_new_folder_name)
                        RoundIcon(Ic.Plus, newFolder, modifier = Modifier.testTag("newBin")) {
                            ask = NameAsk(newFolder, newFolderName) { lib.newBin(it, folder) }
                        }
                        RoundIcon(if (listView) Ic.Grid else Ic.ListView, stringResource(if (listView) R.string.medialibrary_view_grid else R.string.medialibrary_view_list),
                            modifier = Modifier.testTag("mediaView")) {
                            listView = !listView; AppPrefs.setMediaListView(ctx0, listView)
                        }
                        BigButton(stringResource(if (lib.busy) R.string.medialibrary_importing else R.string.medialibrary_import), { onImport(folder) }, modifier = Modifier.testTag("mediaImport"))
                    }
                }
                if (onOpenText != null && !selecting) ToolTabs(listOf(
                    ToolTab(stringResource(R.string.medialibrary_tab_library), Ic.Media, "mediaTab:0"),
                    ToolTab(stringResource(R.string.medialibrary_tab_text), Ic.Transcript, "mediaTab:1"),
                ), tab, { tab = it }, Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp))
                if (tab == 1 && onOpenText != null && !selecting) {
                    TextEditingFiles(lib, onOpenText)
                    return@Column
                }
                // where we are: Media › B-roll › Drone
                if (folder != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        RoundIcon(Ic.Back, stringResource(R.string.medialibrary_up), modifier = Modifier.testTag("binUp")) { folder = lib.bins.firstOrNull { it.id == folder }?.parent }
                        val chain = generateSequence(lib.bins.firstOrNull { it.id == folder }) { b -> b.parent?.let { p -> lib.bins.firstOrNull { it.id == p } } }.toList().reversed()
                        // (up stays in place; a long path scrolls under a fade, the folder we are in kept in view)
                        Row(Modifier.weight(1f).sideScroll(), verticalAlignment = Alignment.CenterVertically) {
                            SpringChip(stringResource(R.string.medialibrary_title), false, { folder = null })
                            for (b in chain) {
                                Text("›", color = K.Outline, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 2.dp))
                                SpringChip(b.name, b.id == folder, { folder = b.id }, Modifier.inViewWhen(b.id == folder))
                            }
                        }
                    }
                }
                val inFolder = lib.media.filter { it.bin == folder }
                // videos, pictures or sound only (folders stay: what they hold is found in them)
                if (lib.media.isNotEmpty()) Row(
                    Modifier.fillMaxWidth().sideScroll().padding(horizontal = 12.dp).padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (f in MediaKindFilter.entries) {
                        val n = if (f == MediaKindFilter.ALL) inFolder.size else inFolder.count { it.panelKind == f }
                        val label = stringResource(when (f) {
                            MediaKindFilter.ALL -> R.string.medialibrary_filter_all
                            MediaKindFilter.VIDEO -> R.string.medialibrary_filter_video
                            MediaKindFilter.IMAGES -> R.string.medialibrary_filter_images
                            MediaKindFilter.AUDIO -> R.string.medialibrary_filter_audio
                        })
                        ToggleChip("$label $n", filter == f, { haptics.tick(); filter = f }, Modifier.testTag("mediaFilter:${f.name}"))
                    }
                }
                val bins = lib.bins.filter { it.parent == folder }.sortedBy { it.name.lowercase() }
                val media = inFolder.filter { filter == MediaKindFilter.ALL || it.panelKind == filter }
                if (bins.isEmpty() && media.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(
                                if (inFolder.isNotEmpty()) R.string.medialibrary_filter_none
                                else if (folder != null) R.string.medialibrary_folder_empty
                                else if (lib.media.isEmpty()) R.string.medialibrary_empty else R.string.medialibrary_nothing_here
                            ),
                            color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.padding(24.dp),
                        )
                    }
                } else if (listView) {
                    MediaTable(
                        lib, bins, sortMedia(media, sort, { m -> se.gendut.klipp.engine.MediaProbe.shownRate(lib.uriOf(m.id), m) }) { lib.usage(it) }, sort, { sort = it },
                        picked, pickedBins,
                        onBin = { b ->
                            val on = b.id in pickedBins
                            if (selecting) { pickedBins = if (on) pickedBins - b.id else pickedBins + b.id; haptics.tick() } else folder = b.id
                        },
                        onBinLong = { b -> haptics.heavy(); pickedBins = pickedBins + b.id },
                        onMedia = { m ->
                            val on = m.id in picked
                            if (selecting) { picked = if (on) picked - m.id else picked + m.id; haptics.tick() } else onOpen(m)
                        },
                        onMediaLong = { m -> haptics.heavy(); picked = picked + m.id },
                    )
                } else {
                    LazyVerticalGrid(
                        GridCells.Fixed(2),
                        Modifier.fillMaxSize().padding(horizontal = 12.dp).testTag("mediaGrid"),
                        state = gridState,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(bins, key = { "b${it.id}" }) { b ->
                            val on = b.id in pickedBins
                            FolderCard(b, lib.bins.count { it.parent == b.id } + lib.media.count { it.bin == b.id }, on,
                                onClick = {
                                    if (selecting) { pickedBins = if (on) pickedBins - b.id else pickedBins + b.id; haptics.tick() }
                                    else folder = b.id
                                },
                                onLongClick = { haptics.heavy(); pickedBins = pickedBins + b.id },
                            )
                        }
                        items(media, key = { it.id }) { m ->
                            val on = m.id in picked
                            MediaCard(m, lib.uriOf(m.id), lib.usage(m.id), on, proRes = lib.proRes(m.id), apv = lib.isApv(m.id),
                                onClick = {
                                    if (selecting) { picked = if (on) picked - m.id else picked + m.id; haptics.tick() } else onOpen(m)
                                },
                                onLongClick = { haptics.heavy(); picked = picked + m.id },
                                order = if (on) picked.indexOf(m.id) + 1 else 0,
                            )
                        }
                        item(span = { GridItemSpan(2) }) {
                            Text(
                                stringResource(R.string.medialibrary_footer_hint),
                                color = K.Outline, fontSize = 11.sp, modifier = Modifier.padding(vertical = 12.dp),
                            )
                        }
                        item(span = { GridItemSpan(2) }) { Spacer(Modifier.height(60.dp)) }
                    }
                }
            }
        }
    }

    // name (new folder, rename): a card in the same window (not a dialog), the keyboard pushes it up
    ask?.let { a ->
        // the field takes the keyboard at once with the name selected (as the other name dialogs): typing replaces a
        // suggested name or the one being changed, a tap in it puts the caret there
        var field by remember(a) {
            mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(a.initial, androidx.compose.ui.text.TextRange(0, a.initial.length)))
        }
        val text = field.text
        val requester = remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(a) { runCatching { requester.requestFocus() } }
        val focus = androidx.compose.ui.platform.LocalFocusManager.current
        fun close() { focus.clearFocus(); ask = null }
        Box(
            Modifier.fillMaxSize().background(Color(0x99000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { close() }
                .imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.padding(24.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(K.SurfaceHigh)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    .padding(20.dp)
            ) {
                Text(a.title, color = K.OnSurface, fontSize = 22.sp, lineHeight = 28.sp, fontFamily = Type.Heavy)
                Spacer(Modifier.height(14.dp))
                androidx.compose.foundation.text.BasicTextField(
                    value = field, onValueChange = { field = it }, singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(K.Primary),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(K.Surface).padding(horizontal = 14.dp, vertical = 12.dp)
                        .focusRequester(requester).testTag("nameField"),
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    FlatTextButton({ close() }) { Text(stringResource(R.string.medialibrary_cancel)) }
                    FlatTextButton({ val t = text.trim(); if (t.isNotEmpty()) a.done(t); close() }, Modifier.testTag("nameOk")) { Text(stringResource(R.string.medialibrary_ok)) }
                }
            }
        }
    }

    confirmDelete?.let { target ->
        val (items, binList) = target
        val all = (items + binList.flatMap { lib.mediaInBin(it) }).toSet()
        val used = all.sumOf { lib.usage(it) }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = K.SurfaceHigh,
            title = { Text(stringResource(R.string.medialibrary_delete_title), color = K.OnSurface) },
            text = { androidx.compose.foundation.layout.Column {
                val clipsText = pluralStringResource(R.plurals.medialibrary_clip_count, all.size, all.size)
                val foldersText = pluralStringResource(R.plurals.medialibrary_folder_count, binList.size, binList.size)
                val summary = if (binList.isNotEmpty()) stringResource(R.string.medialibrary_delete_summary_with_folders, clipsText, foldersText)
                    else stringResource(R.string.medialibrary_delete_summary, clipsText)
                val usedText = if (used > 0) pluralStringResource(
                    if (all.size == 1) R.plurals.medialibrary_delete_used_it else R.plurals.medialibrary_delete_used_they, used, used,
                ) else null
                Text(
                    listOfNotNull(summary, usedText, stringResource(R.string.medialibrary_delete_tail)).joinToString(" "),
                    color = K.OnSurfaceVar, modifier = Modifier.testTag("deleteText"),
                )
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            } },
            confirmButton = {
                FlatTextButton({ haptics.heavy(); lib.delete(items, binList); confirmDelete = null; deselect(target) }, Modifier.testTag("deleteOk")) { Text(stringResource(R.string.medialibrary_delete), color = K.Error) }
            },
            dismissButton = { FlatTextButton({ confirmDelete = null }) { Text(stringResource(R.string.medialibrary_cancel)) } },
        )
    }

    // a missing file the folder had only other files of the same name for: link one anyway, or leave it missing
    lib.relinkDoubts.firstOrNull()?.takeIf { visible }?.let { d ->
        val ctx = androidx.compose.ui.platform.LocalContext.current
        fun size(b: Long?) = b?.let { android.text.format.Formatter.formatShortFileSize(ctx, it) }
        AlertDialog(
            onDismissRequest = { lib.dropRelinkDoubt(d.item) },
            containerColor = K.SurfaceHigh,
            title = { Text(stringResource(R.string.medialibrary_relink_doubt_title), color = K.OnSurface) },
            text = {
                androidx.compose.foundation.layout.Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()).testTag("relinkDoubt"),
                ) {
                    Text(pluralStringResource(R.plurals.medialibrary_relink_doubt_text, d.files.size, d.files.size, d.name), color = K.OnSurfaceVar)
                    val facts = listOfNotNull(stringResource(R.string.sfx_seconds, d.duration).takeIf { d.duration > 0 }, size(d.size)).joinToString(" · ")
                    if (facts.isNotEmpty()) Text(stringResource(R.string.medialibrary_relink_doubt_project, facts), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    d.files.forEachIndexed { i, (f, uri) ->
                        FlatTextButton({ haptics.confirm(); lib.relinkAnyway(d.item, uri) }, Modifier.fillMaxWidth().testTag("relinkDoubt:$i")) {
                            Text(listOfNotNull(stringResource(R.string.medialibrary_relink_doubt_link, f.path), size(f.size)).joinToString(" · "),
                                color = K.Primary, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = {
                FlatTextButton({ lib.dropRelinkDoubt(d.item) }, Modifier.testTag("relinkDoubt:leave")) { Text(stringResource(R.string.medialibrary_relink_doubt_leave)) }
            },
        )
    }
}

/** The folder's full path, for the move menu ("B-roll / Drone"). */
private fun binPath(bins: List<BinSnap>, id: Long): String =
    generateSequence(bins.firstOrNull { it.id == id }) { b -> b.parent?.let { p -> bins.firstOrNull { it.id == p } } }.toList().reversed().joinToString(" / ") { it.name }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderCard(b: BinSnap, count: Int, picked: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(18.dp)).background(K.SurfaceHigh)
            .then(if (picked) Modifier.border(3.dp, K.Primary, RoundedCornerShape(18.dp)) else Modifier)
            .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onLongClick = onLongClick, onClick = onClick)
            .semantics { if (picked) selected = true }
            .testTag("bin:${b.name}")
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
            androidx.compose.material3.Icon(Ic.Folder, null, tint = K.OnSurfaceVar, modifier = Modifier.size(40.dp))
            Text(
                "$count", color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xAA000000)).padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Text(b.name, color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(10.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaCard(m: MediaInfo, uri: Uri?, used: Int, picked: Boolean, proRes: se.gendut.klipp.engine.ProRes.Status? = null, apv: Boolean = false, onClick: () -> Unit, onLongClick: () -> Unit, order: Int = 0) {
    val src = remember { MutableInteractionSource() }
    Column(
        Modifier.pressPop(src, 0.93f)
            .clip(RoundedCornerShape(18.dp)).background(K.SurfaceHigh)
            .then(if (picked) Modifier.border(3.dp, K.Primary, RoundedCornerShape(18.dp)) else Modifier)
            .combinedClickable(
                interactionSource = src, indication = null,
                onLongClick = onLongClick,
            ) {
                onClick()
            }
            .semantics { if (picked) selected = true }
            .testTag("media:${m.name}")
    ) {
        Box {
            // (a sound has no picture: a note; a picture has no length: its kind instead)
            if (m.panelKind == MediaKindFilter.AUDIO) Box(Modifier.fillMaxWidth().aspectRatio(1f).background(K.SurfaceHighest), contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(Ic.Note, null, tint = K.OnSurfaceVar, modifier = Modifier.size(32.dp))
            } else Thumb(uri, Modifier.fillMaxWidth().aspectRatio(1f))
            Text(
                if (m.still) stringResource(R.string.medialibrary_kind_picture) else durText(m.duration), color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xAA000000)).padding(horizontal = 6.dp, vertical = 2.dp)
            )
            // has a transcript: can be picked by text in the source monitor
            if (m.words > 0) Box(
                Modifier.align(Alignment.BottomStart).padding(6.dp).size(22.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xAA000000)),
                contentAlignment = Alignment.Center,
            ) { androidx.compose.material3.Icon(Ic.Transcript, stringResource(R.string.medialibrary_has_text), tint = Color.White, modifier = Modifier.size(15.dp)) }
            if (m.markIn != null || m.markOut != null) {
                Box(Modifier.align(Alignment.TopStart).padding(6.dp).size(10.dp).clip(RoundedCornerShape(5.dp)).background(K.Primary))
            }
            // a ProRes file is converted before it can play (engine/ProRes.kt): its progress, or that it failed
            if (proRes != null && proRes != se.gendut.klipp.engine.ProRes.Status.Ready) {
                val failed = proRes is se.gendut.klipp.engine.ProRes.Status.Failed
                // (an APV file on a phone without an APV decoder goes the same way, named APV)
                Text(
                    when (proRes) {
                        is se.gendut.klipp.engine.ProRes.Status.Working -> stringResource(if (apv) R.string.medialibrary_apv_converting else R.string.medialibrary_prores_converting, proRes.percent)
                        is se.gendut.klipp.engine.ProRes.Status.Failed -> stringResource(if (apv) R.string.medialibrary_apv_failed else R.string.medialibrary_prores_failed)
                        else -> stringResource(if (apv) R.string.medialibrary_apv_queued else R.string.medialibrary_prores_queued)
                    },
                    color = if (failed) K.OnPrimary else Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopStart).padding(start = if (m.markIn != null || m.markOut != null) 20.dp else 6.dp, top = 6.dp)
                        .clip(RoundedCornerShape(6.dp)).background(if (failed) K.Error else Color(0xAA000000)).padding(horizontal = 6.dp, vertical = 2.dp)
                        .testTag("prores:${m.name}"),
                )
            }
            // the file can't be opened (see the missing files' row above): said on the card, where the timeline badge goes
            if (m.offline) Text(
                stringResource(R.string.medialibrary_missing_badge), color = K.OnPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(K.Error).padding(horizontal = 6.dp, vertical = 2.dp)
            )
            // used in the timeline
            else if (used > 0) Text(
                stringResource(R.string.medialibrary_in_timeline), color = K.OnPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(K.Primary).padding(horizontal = 6.dp, vertical = 2.dp)
            )
            if (picked) Box(
                Modifier.align(Alignment.Center).size(30.dp).clip(RoundedCornerShape(15.dp)).background(K.Primary),
                contentAlignment = Alignment.Center,
            ) {
                // the place in the selection (the order "Add to the timeline" uses) instead of a tick
                if (order > 0) Text("$order", color = K.OnPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                else androidx.compose.material3.Icon(Ic.Check, null, tint = K.OnPrimary, modifier = Modifier.size(18.dp))
            }
        }
        Text(m.name, color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.padding(10.dp))
    }
}

/** The Media panel backed by the engine. */
fun controllerLibrary(c: se.gendut.klipp.engine.ProjectController) = object : MediaLibrary {
    override val media get() = c.snapshot.media
    override val bins get() = c.snapshot.bins
    override val busy get() = c.busy
    override fun uriOf(item: Long) = c.uriOf(item)
    override fun usage(item: Long) = c.usage(item)
    override fun newBin(name: String, parent: Long?) { c.newBin(name, parent) }
    override fun moveToBin(items: List<Long>, bin: Long?) { c.moveToBin(items, bin) }
    override fun appendToTimeline(items: List<Long>) { c.appendToTimeline(items) }
    override fun rename(item: Long, name: String) { c.renameMedia(item, name) }
    override fun renameBin(bin: Long, name: String) { c.renameBin(bin, name) }
    override fun delete(items: List<Long>, bins: List<Long>) { c.deleteMedia(items, bins) }
    override fun relinkFromFolder(tree: Uri) { c.relinkFromFolder(tree) }
    override val relinkDoubts get() = c.relinkDoubts
    override fun relinkAnyway(item: Long, uri: Uri) { c.relinkAnyway(item, uri) }
    override fun dropRelinkDoubt(item: Long) { c.dropRelinkDoubt(item) }
    override val missingLibraryKinds get() = c.missingLibraryKinds
    override fun reopenFromLibrary() { c.reopenFromLibrary() }
    override fun proRes(item: Long) = c.proResStatus(item)
    override fun isApv(item: Long) = c.originalUriOf(item)?.let { se.gendut.klipp.engine.ProRes.isApvSource(it) } == true
}

/**
 * Text-based editing, from the media panel: the files with sound. One opens in the source monitor's text view –
 * transcribed once (the transcript is kept with the file), sentences marked there go onto the timeline at the
 * playhead, and the playhead then stands after them, so the next ones follow on.
 */
@Composable
private fun TextEditingFiles(lib: MediaLibrary, onOpen: (MediaInfo) -> Unit) {
    val haptics = rememberHaptics()
    // (files with something to read: not the sound effects, a second or shorter)
    val files = lib.media.filter { it.hasAudio && !it.offline && it.duration >= 2.0 }
    Text(stringResource(R.string.medialibrary_text_hint), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    if (files.isEmpty()) {
        Text(stringResource(R.string.medialibrary_text_none), color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.padding(24.dp))
        return
    }
    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().testTag("mediaTextFiles")) {
        items(files.size, key = { files[it].id }) { i ->
            val m = files[i]
            Row(
                Modifier.fillMaxWidth().clickable { haptics.tick(); onOpen(m) }.padding(horizontal = 16.dp, vertical = 12.dp).testTag("mediaText:${m.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.material3.Icon(if (m.hasVideo) Ic.Film else Ic.Audio, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp))
                Text(m.name, color = K.OnSurface, fontSize = 15.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
                Text(durText(m.duration), color = K.OnSurfaceVar, fontSize = 12.sp)
            }
        }
        item { Spacer(Modifier.height(60.dp)) }
    }
}

/** The list view's columns (after the name, which stays in place while the others scroll sideways). */
enum class MediaColumn(val width: Int) { NAME(0), KIND(70), LENGTH(64), SIZE(96), FPS(64), CODEC(92), AUDIO(108), FORMAT(64), FILE(76), USED(84) }

/** The list's order: by [column], up or down. */
data class MediaSort(val column: MediaColumn, val ascending: Boolean)

/** [media] in the order of [sort] (the name breaks ties; [usage] = timeline clips using an item). */
fun sortMedia(media: List<MediaInfo>, sort: MediaSort, rate: (MediaInfo) -> Double? = { it.fps }, usage: (Long) -> Int): List<MediaInfo> {
    val byName = compareBy<MediaInfo> { it.name.lowercase() }
    val key: Comparator<MediaInfo> = when (sort.column) {
        MediaColumn.NAME -> byName
        MediaColumn.KIND -> compareBy<MediaInfo> { it.panelKind.ordinal }.then(byName)
        MediaColumn.LENGTH -> compareBy<MediaInfo> { if (it.still) -1.0 else it.duration }.then(byName)
        MediaColumn.SIZE -> compareBy<MediaInfo> { it.width.toLong() * it.height }.then(byName)
        MediaColumn.FPS -> compareBy<MediaInfo> { if (it.hasVideo && !it.still) rate(it) ?: 0.0 else 0.0 }.then(byName)
        MediaColumn.CODEC -> compareBy<MediaInfo> { (it.codec ?: it.audioCodec ?: "").lowercase() }.then(byName)
        MediaColumn.AUDIO -> compareBy<MediaInfo> { it.sampleRate.toLong() * 100 + it.channels }.then(byName)
        MediaColumn.FORMAT -> compareBy<MediaInfo> { (it.container ?: "").lowercase() }.then(byName)
        MediaColumn.FILE -> compareBy<MediaInfo> { it.fileSize ?: 0L }.then(byName)
        MediaColumn.USED -> compareBy<MediaInfo> { usage(it.id) }.then(byName)
    }
    return media.sortedWith(if (sort.ascending) key else key.reversed())
}

/** A file size as people read it: "820 kB", "12,4 MB", "1,3 GB" (the locale's decimal sign). */
fun fileSizeText(bytes: Long?): String {
    if (bytes == null || bytes <= 0) return "–"
    val kb = bytes / 1000.0
    return when {
        kb < 1000 -> "%.0f kB".format(kb)
        kb < 1_000_000 -> "%.1f MB".format(kb / 1000)
        else -> "%.1f GB".format(kb / 1_000_000)
    }
}

/** A frame rate without needless decimals: 25, 29,97, 59,94. */
private fun fpsText(f: Double): String = if (kotlin.math.abs(f - Math.round(f)) < 0.005) "${Math.round(f)}" else "%.2f".format(f)

/**
 * The media panel as a list: a row per folder and file, the name (with a small picture) in place on the left and the
 * columns – kind, length, size, frame rate, codec, sound, format, file size, use in the timeline – scrolling sideways
 * together under one header. A tap on a column's name sorts by it, again the other way round.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaTable(
    lib: MediaLibrary, bins: List<BinSnap>, media: List<MediaInfo>, sort: MediaSort, onSort: (MediaSort) -> Unit,
    picked: Set<Long>, pickedBins: Set<Long>,
    onBin: (BinSnap) -> Unit, onBinLong: (BinSnap) -> Unit, onMedia: (MediaInfo) -> Unit, onMediaLong: (MediaInfo) -> Unit,
) {
    val haptics = rememberHaptics()
    // one sideways scroll for the header and every row: the columns stay under their names
    val side = androidx.compose.foundation.rememberScrollState()
    val nameW = 168.dp
    val cols = MediaColumn.entries.drop(1)
    @Composable
    fun label(c: MediaColumn) = stringResource(when (c) {
        MediaColumn.NAME -> R.string.medialibrary_col_name
        MediaColumn.KIND -> R.string.medialibrary_col_kind
        MediaColumn.LENGTH -> R.string.medialibrary_col_length
        MediaColumn.SIZE -> R.string.medialibrary_col_size
        MediaColumn.FPS -> R.string.medialibrary_col_fps
        MediaColumn.CODEC -> R.string.medialibrary_col_codec
        MediaColumn.AUDIO -> R.string.medialibrary_col_audio
        MediaColumn.FORMAT -> R.string.medialibrary_col_format
        MediaColumn.FILE -> R.string.medialibrary_col_file
        MediaColumn.USED -> R.string.medialibrary_col_used
    })
    @Composable
    fun head(c: MediaColumn, modifier: Modifier) {
        val on = sort.column == c
        Row(
            modifier.clickable { haptics.tick(); onSort(if (on) sort.copy(ascending = !sort.ascending) else MediaSort(c, true)) }
                .padding(horizontal = 6.dp, vertical = 8.dp).testTag("mediaCol:${c.name}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label(c), color = if (on) K.Primary else K.OnSurfaceVar, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false))
            if (on) Text(if (sort.ascending) " ↑" else " ↓", color = K.Primary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
    val picture = stringResource(R.string.medialibrary_kind_picture)
    val video = stringResource(R.string.medialibrary_kind_video)
    val sound = stringResource(R.string.medialibrary_kind_audio)
    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp).testTag("mediaList")) {
        stickyHeader {
            Row(Modifier.fillMaxWidth().background(K.Surface), verticalAlignment = Alignment.CenterVertically) {
                head(MediaColumn.NAME, Modifier.width(nameW))
                Row(Modifier.weight(1f).horizontalScroll(side)) { for (c in cols) head(c, Modifier.width(c.width.dp)) }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(K.OutlineVar))
        }
        items(bins.size, key = { "b${bins[it].id}" }) { i ->
            val b = bins[i]
            val on = b.id in pickedBins
            Row(
                Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp)).background(if (on) K.Primary.copy(alpha = 0.18f) else Color.Transparent)
                    .combinedClickable(onClick = { onBin(b) }, onLongClick = { onBinLong(b) }).semantics { if (on) selected = true }.testTag("binRow:${b.name}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.width(nameW).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp, 26.dp).clip(RoundedCornerShape(6.dp)).background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
                        androidx.compose.material3.Icon(Ic.Folder, null, tint = K.OnSurfaceVar, modifier = Modifier.size(16.dp))
                    }
                    Text(b.name, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp))
                }
                val n = lib.bins.count { it.parent == b.id } + lib.media.count { it.bin == b.id }
                Row(Modifier.weight(1f).horizontalScroll(side)) {
                    Text(pluralStringResource(R.plurals.medialibrary_items, n, n), color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1,
                        modifier = Modifier.width(MediaColumn.KIND.width.dp + MediaColumn.LENGTH.width.dp).padding(horizontal = 6.dp))
                }
            }
        }
        items(media.size, key = { media[it].id }) { i ->
            val m = media[i]
            val on = m.id in picked
            val used = lib.usage(m.id)
            Row(
                Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp)).background(if (on) K.Primary.copy(alpha = 0.18f) else Color.Transparent)
                    .combinedClickable(onClick = { onMedia(m) }, onLongClick = { onMediaLong(m) }).semantics { if (on) selected = true }.testTag("mediaRow:${m.name}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.width(nameW).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp, 26.dp).clip(RoundedCornerShape(6.dp))) {
                        if (m.panelKind == MediaKindFilter.AUDIO) Box(Modifier.fillMaxSize().background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
                            androidx.compose.material3.Icon(Ic.Note, null, tint = K.OnSurfaceVar, modifier = Modifier.size(15.dp))
                        } else Thumb(lib.uriOf(m.id), Modifier.fillMaxSize())
                    }
                    Text(m.name, color = if (m.offline) K.Error else K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                        modifier = Modifier.padding(start = 8.dp))
                }
                Row(Modifier.weight(1f).horizontalScroll(side), verticalAlignment = Alignment.CenterVertically) {
                    @Composable
                    fun cell(c: MediaColumn, text: String, strong: Boolean = false) = Text(
                        text, color = if (strong) K.Primary else K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (strong) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.width(c.width.dp).padding(horizontal = 6.dp),
                    )
                    val isVideo = m.hasVideo && !m.still
                    cell(MediaColumn.KIND, when (m.panelKind) { MediaKindFilter.IMAGES -> picture; MediaKindFilter.AUDIO -> sound; else -> video })
                    cell(MediaColumn.LENGTH, if (m.still) "–" else durText(m.duration))
                    cell(MediaColumn.SIZE, if (m.hasVideo && m.width > 0) "${m.width}×${m.height}" else "–")
                    cell(MediaColumn.FPS, if (isVideo) se.gendut.klipp.engine.MediaProbe.shownRate(lib.uriOf(m.id), m)?.let(::fpsText) ?: "–" else "–")
                    cell(MediaColumn.CODEC, (if (m.hasVideo) m.codec else m.audioCodec)?.substringBefore(" (") ?: "–")
                    cell(MediaColumn.AUDIO, if (m.hasAudio && m.sampleRate > 0) "${"%.1f".format(m.sampleRate / 1000.0)} kHz · ${m.channels} ch" else "–")
                    cell(MediaColumn.FORMAT, m.container?.uppercase() ?: "–")
                    cell(MediaColumn.FILE, fileSizeText(m.fileSize))
                    cell(MediaColumn.USED, if (used > 0) pluralStringResource(R.plurals.medialibrary_used_clips, used, used) else "–", strong = used > 0)
                }
            }
        }
        item { Text(stringResource(R.string.medialibrary_footer_hint), color = K.Outline, fontSize = 11.sp, modifier = Modifier.padding(12.dp)) }
        item { Spacer(Modifier.height(60.dp)) }
    }
}
