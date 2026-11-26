package se.gendut.klipp

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.BinSnap
import se.gendut.klipp.engine.MediaInfo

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
    /** The clips at the end of the timeline, in this order. */
    fun appendToTimeline(items: List<Long>) {}
    /** Some missing files came from Klipp's video picker: they need the videos read permission back, not a folder. */
    val missingFromLibrary: Boolean get() = false
    /** Opens those files again (after the permission was given). */
    fun reopenFromLibrary() {}
    /** A ProRes file's conversion (null = not ProRes): shown on its card. */
    fun proRes(item: Long): se.gendut.klipp.engine.ProRes.Status? = null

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
    visible: Boolean, lib: MediaLibrary, onImport: () -> Unit, onOpen: (MediaInfo) -> Unit, onClose: () -> Unit,
    /** Text-based editing: the file opens in the source monitor's text view (null = no such tab). */
    onOpenText: ((MediaInfo) -> Unit)? = null,
) {
    val haptics = rememberHaptics()
    // the library, or text-based editing (pick a file, then its text)
    var tab by remember { mutableStateOf(0) }
    var folder by remember { mutableStateOf<Long?>(null) }
    var picked by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pickedBins by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var ask by remember { mutableStateOf<NameAsk?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var moveMenu by remember { mutableStateOf(false) }
    // the folder may have disappeared (undo, deleted)
    if (folder != null && lib.bins.none { it.id == folder }) folder = null
    val selecting = picked.isNotEmpty() || pickedBins.isNotEmpty()
    fun clearPick() { picked = emptySet(); pickedBins = emptySet() }
    // closing the sheet closes what was open in it – the name card too (it lies outside the sheet's animation)
    LaunchedEffect(visible) { if (!visible) { clearPick(); ask = null; confirmDelete = false; moveMenu = false } }
    // back: the name card, then the selection, before the sheet itself (the app's handler, see Back.kt)
    androidx.activity.compose.BackHandler(enabled = visible && (ask != null || selecting)) { if (ask != null) ask = null else clearPick() }

    AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
        Box(
            Modifier.fillMaxSize().background(Color(0x99000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onClose() }
        )
    }
    AnimatedVisibility(
        visible,
        enter = slideInVertically(spring(0.75f, 380f)) { it },
        exit = slideOutVertically(spring(1f, 500f)) { it },
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Column(
                // (pulled down it closes, as a tap beside it)
                Modifier.fillMaxWidth().fillMaxHeight(0.72f).pullDownToClose { haptics.tick(); onClose() }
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
                // files from Klipp's video picker went missing because the videos permission is gone (denied, withdrawn
                // in the phone's settings): they come back by themselves once it is there – asked for here
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val fromLibrary = missing > 0 && lib.missingFromLibrary
                val askVideos = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
                    if (VideoLibrary.hasAccess(ctx)) lib.reopenFromLibrary()
                }
                // (given in the phone's settings meanwhile: picked up when the panel opens)
                LaunchedEffect(visible, fromLibrary) { if (visible && fromLibrary && VideoLibrary.hasAccess(ctx)) lib.reopenFromLibrary() }
                if (missing > 0 && !selecting) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("media:missing"), verticalAlignment = Alignment.CenterVertically) {
                        Text(pluralStringResource(R.plurals.medialibrary_missing, missing, missing), color = K.Error, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (fromLibrary && !VideoLibrary.hasAccess(ctx))
                            PillButton(stringResource(R.string.medialibrary_allow_videos), { haptics.confirm(); askVideos.launch(VideoLibrary.permissions()) }, Modifier.testTag("media:allowVideos"), filled = true)
                        else PillButton(stringResource(R.string.medialibrary_find_in_folder), { haptics.confirm(); pickFolder.launch(null) }, Modifier.testTag("media:relink"), icon = Ic.Folder, filled = false)
                    }
                }
                if (selecting) {
                    // selection mode: actions in the header
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        RoundIcon(Ic.Close, stringResource(R.string.medialibrary_deselect)) { clearPick() }
                        Text(stringResource(R.string.medialibrary_selected_count, picked.size + pickedBins.size), color = K.OnSurface, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Box {
                            SpringChip(stringResource(R.string.medialibrary_move), false, { moveMenu = true }, Modifier.testTag("mediaMove"))
                            androidx.compose.material3.DropdownMenu(moveMenu, { moveMenu = false }, containerColor = K.SurfaceHighest) {
                                @Composable
                                fun dest(label: String, bin: Long?) = androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(label, color = K.OnSurface) },
                                    onClick = {
                                        moveMenu = false; haptics.confirm()
                                        // a folder can't be moved into itself
                                        lib.moveToBin(picked.toList() + pickedBins.filter { it != bin }, bin)
                                        clearPick()
                                    },
                                    modifier = Modifier.testTag("moveTo:${bin ?: "root"}"),
                                )
                                dest(stringResource(R.string.medialibrary_top_level), null)
                                for (b in lib.bins.sortedBy { it.name.lowercase() }) if (b.id !in pickedBins) dest(binPath(lib.bins, b.id), b.id)
                            }
                        }
                        val renameTitle = stringResource(R.string.medialibrary_rename)
                        val renameBinTitle = stringResource(R.string.medialibrary_rename_folder)
                        if (picked.size + pickedBins.size == 1) SpringChip(renameTitle, false, {
                            val m = picked.firstOrNull()?.let { id -> lib.media.firstOrNull { it.id == id } }
                            val b = pickedBins.firstOrNull()?.let { id -> lib.bins.firstOrNull { it.id == id } }
                            ask = when {
                                m != null -> NameAsk(renameTitle, m.name) { lib.rename(m.id, it) }
                                b != null -> NameAsk(renameBinTitle, b.name) { lib.renameBin(b.id, it) }
                                else -> null
                            }
                        }, Modifier.testTag("mediaRename"))
                        SpringChip(stringResource(R.string.medialibrary_delete), false, { confirmDelete = true }, Modifier.testTag("mediaDelete"))
                    }
                    // the selected clips onto the timeline, in the order they were selected (a Set keeps it)
                    if (picked.isNotEmpty() && pickedBins.isEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                        PillButton(stringResource(R.string.medialibrary_add_to_timeline, picked.size), {
                            haptics.confirm(); lib.appendToTimeline(picked.toList()); clearPick(); onClose()
                        }, filled = true, modifier = Modifier.fillMaxWidth().testTag("mediaAdd"))
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.medialibrary_title), color = K.OnSurface, fontSize = 28.sp, lineHeight = 36.sp, fontFamily = Type.Heavy, modifier = Modifier.weight(1f))
                        val newFolder = stringResource(R.string.medialibrary_new_folder)
                        val newFolderName = stringResource(R.string.medialibrary_new_folder_name)
                        RoundIcon(Ic.Plus, newFolder, modifier = Modifier.testTag("newBin")) {
                            ask = NameAsk(newFolder, newFolderName) { lib.newBin(it, folder) }
                        }
                        BigButton(stringResource(if (lib.busy) R.string.medialibrary_importing else R.string.medialibrary_import), onImport)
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
                val bins = lib.bins.filter { it.parent == folder }.sortedBy { it.name.lowercase() }
                val media = lib.media.filter { it.bin == folder }
                if (bins.isEmpty() && media.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(
                                if (folder != null) R.string.medialibrary_folder_empty
                                else if (lib.media.isEmpty()) R.string.medialibrary_empty else R.string.medialibrary_nothing_here
                            ),
                            color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.padding(24.dp),
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        GridCells.Fixed(2),
                        Modifier.fillMaxSize().padding(horizontal = 12.dp).testTag("mediaGrid"),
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
                            MediaCard(m, lib.uriOf(m.id), lib.usage(m.id), on, proRes = lib.proRes(m.id),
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
        var text by remember(a) { mutableStateOf(a.initial) }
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
                    value = text, onValueChange = { text = it }, singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(K.Primary),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(K.Surface).padding(horizontal = 14.dp, vertical = 12.dp).testTag("nameField"),
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    FlatTextButton({ close() }) { Text(stringResource(R.string.medialibrary_cancel)) }
                    FlatTextButton({ val t = text.trim(); if (t.isNotEmpty()) a.done(t); close(); clearPick() }, Modifier.testTag("nameOk")) { Text(stringResource(R.string.medialibrary_ok)) }
                }
            }
        }
    }

    if (confirmDelete) {
        val items = picked.toList()
        val binList = pickedBins.toList()
        val all = (items + binList.flatMap { lib.mediaInBin(it) }).toSet()
        val used = all.sumOf { lib.usage(it) }
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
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
                FlatTextButton({ haptics.heavy(); lib.delete(items, binList); confirmDelete = false; clearPick() }, Modifier.testTag("deleteOk")) { Text(stringResource(R.string.medialibrary_delete), color = K.Error) }
            },
            dismissButton = { FlatTextButton({ confirmDelete = false }) { Text(stringResource(R.string.medialibrary_cancel)) } },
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
private fun MediaCard(m: MediaInfo, uri: Uri?, used: Int, picked: Boolean, proRes: se.gendut.klipp.engine.ProRes.Status? = null, onClick: () -> Unit, onLongClick: () -> Unit, order: Int = 0) {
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
            .testTag("media:${m.name}")
    ) {
        Box {
            Thumb(uri, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
            Text(
                durText(m.duration), color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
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
                Text(
                    when (proRes) {
                        is se.gendut.klipp.engine.ProRes.Status.Working -> stringResource(R.string.medialibrary_prores_converting, proRes.percent)
                        is se.gendut.klipp.engine.ProRes.Status.Failed -> stringResource(R.string.medialibrary_prores_failed)
                        else -> stringResource(R.string.medialibrary_prores_queued)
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
        Text(m.name, color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(10.dp))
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
    override val missingFromLibrary get() = c.missingFromLibrary
    override fun reopenFromLibrary() { c.reopenFromLibrary() }
    override fun proRes(item: Long) = c.proResStatus(item)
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
                Text(m.name, color = K.OnSurface, fontSize = 15.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
                Text(durText(m.duration), color = K.OnSurfaceVar, fontSize = 12.sp)
            }
        }
        item { Spacer(Modifier.height(60.dp)) }
    }
}
