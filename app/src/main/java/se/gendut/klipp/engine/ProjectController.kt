package se.gendut.klipp.engine

import android.content.Context
import java.io.File
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import se.gendut.klipp.Clip
import se.gendut.klipp.ClipKind
import se.gendut.klipp.EditBackend
import se.gendut.klipp.EditorState
import se.gendut.klipp.KfEdit
import se.gendut.klipp.R
import se.gendut.klipp.toMClip
import se.gendut.klipp.Str
import se.gendut.klipp.TrackDef
import se.gendut.klipp.TrackKind
import se.gendut.klipp.a1Row
import se.gendut.klipp.audioRow
import se.gendut.klipp.trackRows
import se.gendut.klipp.v1Row
import se.gendut.klipp.videoRow
import kotlin.math.abs
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Connects the UI to the FilmCraft engine. The engine owns the project; the UI gets snapshots and
 * animates the differences. Editing media is read through /proc/self/fd.
 */
/** At most one earlier version of a project per this long of editing … */
private const val VERSION_EVERY_MS = 10 * 60_000L
/** … and this many are kept per project. */
private const val VERSIONS_KEPT = 20
private const val MAX_BEAT_MARKERS = 500
private val SCHEMA_BACKUP = Regex(""".* \(schema v\d+ backup\)\.fcproj""")

class ProjectController(
    private val context: Context,
    val state: EditorState,
    private val scope: CoroutineScope,
    private val onMessage: (String) -> Unit,
) : EditBackend, se.gendut.klipp.PropsBackend {
    init {
        // The engine uses TMPDIR (previews) and HOME; Android sets no writable values.
        runCatching {
            android.system.Os.setenv("TMPDIR", context.cacheDir.absolutePath, true)
            android.system.Os.setenv("HOME", context.filesDir.absolutePath, true)
        }
        Reversals.onMessage = onMessage
        AudioStreams.onMessage = onMessage
        // ProRes sources are converted in the background (ProRes): a finished one swaps in as the clip's file
        ProRes.onMessage = onMessage
        ProRes.onChange = { scope.launch { refresh(force = true) } }
    }
    val engine = Engine()
    var snapshot by mutableStateOf(Snapshot.EMPTY)
        private set
    /** Increases on every timeline change – playback rebuilds its composition. */
    var revision by mutableIntStateOf(0)
        private set
    /**
     * Imports, folder searches, reopenings and develops under way: busy while any one of them runs. One shared flag was
     * cleared by whichever ended first – a short folder search ending while a long import still prepared its files said
     * "done" (the alpha.14 review's R06).
     */
    private var busyJobs by androidx.compose.runtime.mutableIntStateOf(0)
    val busy: Boolean get() = busyJobs > 0

    /** The open project's own state: replaced as a whole with every project switch ([clearFor]). */
    internal var projectSession by mutableStateOf(ProjectSession())
        private set
    private val uris get() = projectSession.uris
    private val offline get() = projectSession.offline
    private val relinked get() = projectSession.relinked
    private val crawSources get() = projectSession.crawSources
    private val sameFrames get() = projectSession.sameFrames
    private val analysedGens get() = projectSession.analysedGens
    private val fds get() = projectSession.fds
    private val pastDucking get() = projectSession.pastDucking
    private var wordTimes: CaptionWordTimes
        get() = projectSession.wordTimes
        set(v) { projectSession.wordTimes = v }
    private var pendingSeq: PendingSequence
        get() = projectSession.pendingSeq
        set(v) { projectSession.pendingSeq = v }
    private var openFormat: SequenceFormat?
        get() = projectSession.openFormat
        set(v) { projectSession.openFormat = v }

    fun crawSettings(item: Long): CrawSettings? = crawSources[item]?.settings

    private fun newDevelopedFile(project: String): File {
        val dir = mediaDirOf(project)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create project media folder" }
        return File(dir, "${java.util.UUID.randomUUID()}.mp4")
    }
    private val projectDir = java.io.File(context.filesDir, "projekt").apply { mkdirs() }
    /** [ProjectStore.sweepLeftovers] has run in this process. */
    private var leftoversSwept = false
    /** Delete, copy, restore, open and rename of projects – one at a time ([ProjectStore]). */
    private val store = ProjectStore(projectDir, File(context.filesDir, "media")) { currentId }
    private val prefs = context.getSharedPreferences("klipp", Context.MODE_PRIVATE)
    /** Current project (file name without extension). "aktuellt" = the project from before the projects page existed. */
    var currentId by mutableStateOf(prefs.getString("current", "aktuellt") ?: "aktuellt")
        private set
    /**
     * The project [snapshot] was read in. [currentId] changes as soon as another project is chosen, while the snapshot of
     * the project left stays in place until the new one is read: what is kept for the timeline's clips (the preview's
     * pictures, see LivePreview) goes by this one – clip ids start at 1 in every project.
     */
    var snapshotProject by mutableStateOf(currentId)
        private set
    var currentName by mutableStateOf("")
        private set
    private val projectFile get() = java.io.File(projectDir, "$currentId.fcproj")
    private val mediaFile get() = java.io.File(projectDir, "$currentId.media.json")
    private fun thumbFile(id: String) = java.io.File(projectDir, "$id.jpg")
    /** Increases when the project list has changed (the projects page reloads). */
    var projectsRevision by mutableIntStateOf(0)
        private set
    private var saveJob: kotlinx.coroutines.Job? = null
    /** The projects page's thumbnail, made after a save off the edit lock ([AfterSave]). */
    private val thumbs = AfterSave { work -> scope.launch(Dispatchers.IO) { work() } }
    /** The first clip whose thumbnail couldn't be made ([writeThumb]): not tried again on every autosave. */
    @Volatile private var thumbFailed: String? = null
    /** Extra UI state saved with the project (color, LUT, master volume). */
    var extraSave: () -> JSONObject = { JSONObject() }
    var onExtraRestore: (JSONObject) -> Unit = {}
    /**
     * Another project is about to be opened, or a new one made (before the open one is saved): the app stops the
     * background analyses running for it (see leaveProjectAnalyses).
     */
    var onProjectLeaving: () -> Unit = {}
    /**
     * Which project load is open: another number each time the engine is emptied or a project file is opened (also the
     * same project again, after a failed open). Background work started in one load (a transcript, captions, a
     * reframe) is stored only in the same one – the engine's clip and media numbers start from 1 in every project.
     */
    @Volatile var projectEpoch = 0L
        private set
    /** Load that owns the visible snapshot. Clip numbers can repeat even on reopening the same project. */
    internal var snapshotEpoch by androidx.compose.runtime.mutableLongStateOf(projectEpoch)
        private set
    /**
     * Project switches asked for and not done. The screen takes no touches meanwhile: it still shows the project being left,
     * and an edit made there waited for the switch and then hit the clip with the same number in the one opened.
     */
    var switching by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /** True while a saved project exists and is being opened. */
    var restoring by mutableStateOf(false)
        private set

    /**
     * Engine steps the app made on its own in the background – a develop taking its placeholder's place, a RAW clip
     * developed again: the engine records the linking (and the renaming) as steps. They are not the user's: Undo and
     * Redo pass through them and the buttons don't count them. (Undo took a link back first – "Undone", nothing to see,
     * or a clip's name back to its placeholder's – before it reached what the user had done.)
     */
    private val silentSteps = HashSet<Long>()

    /** Runs [block], whose engine steps are the app's own (see [silentSteps]). The caller holds [editLock]. */
    private suspend fun <T> silently(block: suspend () -> T): T {
        // Unreadable twice: mark nothing. A visible step is better than a lost undo.
        val before = runCatching { engine.snapshot().undoIds.toSet() }
            .recoverCatching { engine.snapshot().undoIds.toSet() }
            .getOrNull() ?: return block()
        try {
            return block()
        } finally {
            runCatching { engine.snapshot() }.recoverCatching { engine.snapshot() }.getOrNull()?.let { snap ->
                silentSteps += snap.undoIds.filter { it !in before }
                // nothing of the user's in the history: it is emptied
                if (snap.undoIds.isNotEmpty() && snap.redoIds.isEmpty() && snap.undoIds.all { it in silentSteps }) {
                    if (engine.tryExec("history.clear", JSONObject()).isSuccess) silentSteps.clear()
                }
            }
        }
    }

    /**
     * The address a media item had in the engine ([oldPath], one of the app's open files) opens [now]'s file from here
     * on: an Undo that passes back through the link step leaves the engine with the old address, and it finds the same
     * file there (not the placeholder, or a develop that has been deleted).
     */
    private fun sameFileAtOldAddress(oldPath: String?, now: ParcelFileDescriptor) {
        val old = oldPath?.let { Regex("^/proc/self/fd/(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: return
        // only a descriptor that is the app's own and still open (a closed one's number may be anything by now)
        if (old == now.fd || fds.none { runCatching { it.fd }.getOrNull() == old }) return
        runCatching { android.system.Os.dup2(now.fileDescriptor, old) }
    }
    // A clip or caption number is local to one project. Capture the displayed project before queuing,
    // then check it under the same lock that replaces the timeline. Earlier edits still run before a switch.
    private fun displayedEpoch(): Long? = projectEpoch.takeIf { snapshotOf == currentId }

    private fun launchProjectEdit(toEnd: Boolean = false, edit: suspend () -> Unit): kotlinx.coroutines.Job {
        val epoch = displayedEpoch()
        return scope.launch {
            if (epoch == null) return@launch
            suspend fun applyIfCurrent() {
                if (epoch == displayedEpoch()) edit()
            }
            if (toEnd) editLock.toTheEnd { applyIfCurrent() } else editLock.withLock { applyIfCurrent() }
        }
    }

    /** Edits one at a time – otherwise other changes land in the middle of an undo group. Not locked re-entrantly. */
    private val editLock = EditLock()
    /** Set if a project couldn't be opened and neither could the previous one – nothing is then saved over the files. */
    private var saveBlocked = false
    /** The project whose content the engine holds: read from its file, saved to it, or made by the user with a name or settings. */
    private var readId: String? = null
    /**
     * The project [snapshot] was read of ([refresh]); null from the moment the engine is emptied for another one until that
     * one is read. Nothing is saved meanwhile: an opening broken off there left the new project's number with the last
     * one's timeline and an empty engine.
     */
    private var snapshotOf: String? = null
    /** The engine's last answer couldn't be read: [snapshot] is older than what a save would write ([saveLocked] reads again). */
    private var snapshotLost = false

    // the open project's side of the MotionCam develops (McrawStore): set while this controller lives
    private val mcrawRelink: (Uri, Uri) -> Unit = { old, new -> relinkMcraw(old, new) }
    private val mcrawHas: (Uri) -> Boolean = { u -> uris.containsValue(u) }
    private val mcrawRemove: (Uri, String) -> Unit = { u, why -> removePlaceholder(u, why) }
    /**
     * Neither the file nor its decoder said where a stream's channels play: when a clip on the timeline plays all of that
     * stream (and no order was chosen), it is said once which order is assumed and where to change it (F15).
     */
    private val unknownLayout: (Uri, Int, Int) -> Unit = { uri, stream, n ->
        val items = uris.filterValues { it == uri }.keys
        val clip = snapshot.sequence?.audio?.flatMap { it.clips }?.firstOrNull { c ->
            (c.layoutItem ?: c.item) in items && c.audioStream == stream && c.sourceChannels.isEmpty()
        }
        if (clip != null && ChannelLayouts.of(uri, stream, n)?.source == ChannelLayout.Source.ASSUMED)
            onMessage(Str.t(R.string.channel_layout_assumed, clip.name, ChannelLayouts.assumed(n).label))
    }

    // (an import done: what it left as placeholders is developed now, not at the project's next change)
    private val mcrawKick: () -> Unit = { runCatching { McrawStore.finishDrafts(context, uris.values.toList()) } }

    init {
        state.backend = this
        state.props = this
        McrawStore.relink = mcrawRelink
        McrawStore.has = mcrawHas
        McrawStore.remove = mcrawRemove
        McrawStore.kick = mcrawKick
        ChannelLayouts.onUnknown = unknownLayout
        SourceIds.onProjectSource = { u -> sourceChanged(u, told = true) }
    }


    /**
     * A MotionCam clip's develop replaced (a placeholder by its develop, a quick develop by its full one, a develop by
     * one at other RAW settings): every media item using [old] now uses [new] – the same clip, same length. One save, no
     * undo step; the old develop is cleaned up once no project uses it (McrawStore.clean).
     */
    private fun relinkMcraw(old: Uri, new: Uri) = scope.launch {
        editLock.withLock {
            var n = 0
            silently {
            for ((id, u) in uris.toList()) {
                if (u != old) continue
                val pfd = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openFileDescriptor(new, "r") }.getOrNull() } ?: continue
                val was = snapshot.media.firstOrNull { it.id == id }?.path
                val ok = engine.tryExec("media.relink", JSONObject().put("item", id)
                    .put("path", FdPath.of(pfd.fd, displayName(new), "video/mp4")).put("force", true)).isSuccess
                if (ok) {
                    sameFileAtOldAddress(was, pfd)
                    fds += pfd; uris[id] = new; offline.remove(id); MediaProbe.forget(new); n++
                    // (a develop of the same source: an analysis running on the old one still fits)
                    sameFrames.replaced(old, new)
                    // a placeholder's media and its clips take the clip's own name (they showed "…_placeholder_…"); a clip
                    // otherwise keeps the name it was put in with
                    if (Placeholder.isPlaceholder(old)) Placeholder.clipName(old)?.let { name ->
                        engine.tryExec("clip.rename", JSONObject().put("item", id).put("name", name))
                        engine.snapshot().sequence?.let { q -> (q.video + q.audio).flatMap { t -> t.clips } }.orEmpty()
                            .filter { it.item == id && it.name.contains(Placeholder.MARK) }
                            .forEach { c -> engine.tryExec("clip.rename", JSONObject().put("clip", c.id).put("name", name)) }
                    }
                } else runCatching { pfd.close() }
            }
            }
            if (n > 0) { refresh(true); saveLocked(); Proxies.request(context, new) }
        }
    }

    /**
     * A RAW placeholder whose video can't be imported ([McrawStore.giveUp]): its media and clips go, as the app's own
     * step, and [why] is said. A refusal keeps them and its address, and says the engine's error instead.
     */
    private fun removePlaceholder(u: Uri, why: String) = scope.launch {
        var removed = false
        editLock.toTheEnd {
            if (u !in uris.values) return@toTheEnd
            if (snapshotLost) {
                refresh()
                if (snapshotLost) return@toTheEnd
            }
            val items = snapshot.media.map { it.id }.filter { uris[it] == u }
            if (items.isEmpty()) return@toTheEnd
            val clips = snapshot.sequence?.let { q ->
                (q.video + q.audio).flatMap { t -> t.clips.filter { it.item in items }.map { it.id } }
            }.orEmpty()
            val result = silently { removeMediaStep(clips, items) }
            result.exceptionOrNull()?.let {
                onMessage(friendly(it.message).ifBlank { Str.t(R.string.projectcontroller_remove_failed) })
                refresh()
                return@toTheEnd
            }
            refresh(true)
            // Undo can pass through this step to reach an older edit. As for deleteMedia,
            // keep the addresses while the engine can still restore the items.
            if (!snapshotLost && snapshot.undoIds.isEmpty()) items.forEach { uris.remove(it); offline.remove(it) }
            saveLocked()
            removed = true
        }
        if (removed) onMessage(why)
    }

    /** Clears [clips] and deletes [items] as one step, or neither. Call it within [toTheEnd]. */
    private suspend fun removeMediaStep(clips: List<Long>, items: List<Long>): Result<JSONObject> =
        undoStep(stepEngine(R.string.projectcontroller_undo_remove_media)) {
            if (clips.isNotEmpty()) {
                engine.tryExec("edit.clear", JSONObject().put("clips", JSONArray(clips)))
                    .exceptionOrNull()?.let { return@undoStep Result.failure(it) }
            }
            engine.tryExec("project.delete", JSONObject().put("items", JSONArray(items)))
        }

    /** Set by the UI: opens the file picker for captions. */
    var captionPicker: (() -> Unit)? = null
    /** Asks where to save a file named as given; the callback gets the place (null: called off). Set by the app. */
    /** Asks where to save a file named as given; the place comes back to [srtPicked] (also after the app was recreated). */
    var captionSaver: ((String) -> Unit)? = null

    /**
     * The file to decode for a media item; negative ids = reversed clips' files ([Reversals]). A ProRes source decodes
     * from its intermediate ([ProRes.playable]) – none until it is converted.
     */
    fun uriOf(item: Long): Uri? = if (item < 0) RenderCache.uriOf(item) ?: AudioRenders.uriOf(item) ?: Reversals.uriOf(item) else uris[item]?.let { ProRes.playable(it) }

    /** The rate the source monitor steps a media item's frames at, and its marks are stored at ([MediaProbe.markRate]). */
    private fun markRate(item: Long): Double? = snapshot.media.firstOrNull { it.id == item }?.let { MediaProbe.markRate(uriOf(item), it) }

    /**
     * [uriOf] as it is now, for work that outlives this controller (the export: its screen may close). The addresses are
     * taken now; a ProRes intermediate is looked up when asked (the export may wait for one, see [proResWaiting]).
     */
    fun frozenUris(): (Long) -> Uri? {
        val m = HashMap(uris)
        return { item -> if (item < 0) RenderCache.uriOf(item) ?: AudioRenders.uriOf(item) ?: Reversals.uriOf(item) else m[item]?.let { ProRes.playable(it) } }
    }

    /**
     * The names of the files [s]'s clips read that couldn't be opened (gone, moved, no permission): the export would
     * leave their clips out – black, or what is under them – and say it was saved.
     */
    fun missingInUse(s: Snapshot = snapshot, audio: Boolean = true, master: Float = 1f): List<String> = run {
        // (what the export leaves out anyway doesn't count)
        val media = s.media.associateBy { it.id }
        clipsExported(s, audio, master).filter { it.item > 0 }
            .flatMap { listOfNotNull(it.item, it.layoutItem) }.distinct()
            // gone at the open (no address now), or a file whose link the engine couldn't make (marked offline there)
            .filter { (uris[it] == null && offline.containsKey(it)) || media[it]?.offline == true }
            .map { item -> media[item]?.name ?: item.toString() }
    }

    /**
     * The names of the videos in [s]'s film whose file says it is 0 s long (a single DNG developed before test 610, also
     * inside a project package): the export left their clips out and said it was saved.
     */
    fun lengthlessInUse(s: Snapshot = snapshot): List<String> {
        val media = s.media.associateBy { it.id }
        return s.sequence?.video.orEmpty().filter { it.enabled }.flatMap { it.clips }.filter { it.enabled && it.text == null && it.item > 0 }
            .map { it.item }.distinct().mapNotNull { media[it] }
            .filter { m -> m.hasVideo && !m.still && m.duration <= 0.0 && uris[m.id]?.takeIf { it.scheme == "file" }?.path?.let { McrawStore.saysNoLength(File(it)) } == true }
            .map { it.name }
    }

    /** The project's own file for an item (the original, also for a ProRes source). */
    fun originalUriOf(item: Long): Uri? = uris[item]

    /**
     * Which file an item plays, for checking that an analysis's result still belongs to it: the project's own file
     * (not a ProRes intermediate, which appears when its conversion is done), a made file's for a made item. A relink
     * keeps the item's number but changes this; a RAW clip's develop replaced by another of the same source (a quick
     * develop by its full one, a develop at other RAW settings) does not ([sameFrames]).
     */
    fun sourceFileOf(item: Long): Uri? = (if (item < 0) uriOf(item) else sameFrames.identity(uris[item]))
        // (with the content's generation, F08: a file replaced at the same address is another file to the analyses)
        ?.let { f -> uris[item]?.let { o -> se.gendut.klipp.AnalysisGuard.stamped(f, SourceIds.gen(o)) } ?: f }

    /** The generation of the content behind media item [item] ([SourceIds]); −1 when the item has no file. */
    fun sourceGenOf(item: Long): Int = uris[item]?.let { SourceIds.gen(it) } ?: -1

    /** A ProRes source's conversion state for the media panel; null = not ProRes. */
    fun proResStatus(item: Long): ProRes.Status? = uris[item]?.let { ProRes.statusOf(it) }

    /** The sequence's ProRes sources whose intermediate isn't ready (the export waits for them). */
    fun proResWaiting(s: Snapshot = snapshot, audio: Boolean = true, master: Float = 1f): List<Uri> = sequenceSources(s, audio, master).filter { ProRes.isProRes(it) == true && ProRes.playable(it) == null }

    /** A sequence's ProRes source that couldn't be converted: its name and the reason (the export refuses). */
    fun proResFailure(s: Snapshot = snapshot, audio: Boolean = true, master: Float = 1f): Pair<String, String>? =
        clipsExported(s, audio, master).map { it.item }.distinct().firstNotNullOfOrNull { item ->
            (proResStatus(item) as? ProRes.Status.Failed)?.let { f -> (snapshot.media.firstOrNull { it.id == item }?.name ?: "") to f.message }
        }

    /**
     * The sequence's APV sources this phone can't decode that have neither a playable copy nor the user's leave to make
     * one: address → name. The export can't read them – it refuses at its start and asks again (it failed at 88 %).
     */
    fun apvUndecided(s: Snapshot = snapshot, audio: Boolean = true, master: Float = 1f): Map<Uri, String> {
        val found = ProRes.apvUndecided(sequenceSources(s, audio, master)).toSet()
        if (found.isEmpty()) return emptyMap()
        return found.associateWith { u -> uris.entries.firstOrNull { it.value == u }?.key?.let { id -> s.media.firstOrNull { it.id == id }?.name } ?: u.lastPathSegment.orEmpty() }
    }

    private fun sequenceSources(s: Snapshot, audio: Boolean, master: Float): List<Uri> =
        clipsExported(s, audio, master).mapNotNull { uris[it.item] }.distinct()

    /**
     * The clips with a file that an export plays: not those on hidden video tracks, sound not played (muted, soloed out,
     * silent) or an export without sound – a file only they use must not stop it.
     */
    private fun clipsExported(s: Snapshot, audio: Boolean, master: Float): List<ClipSnap> = s.sequence?.let { q ->
        val anySolo = q.audio.any { it.solo }
        val heard = q.video.filter { it.enabled } + (if (audio) q.audio.filter { CompositionBuilder.trackPlays(it, anySolo, master) } else emptyList())
        heard.flatMap { it.clips }.filter { it.enabled && it.text == null }
    }.orEmpty()

    /** Looks at newly opened files (on a background thread): ProRes ones get no player until converted. */
    private suspend fun probeProRes(list: Collection<Uri>) {
        if (list.isEmpty()) return
        withContext(kotlinx.coroutines.Dispatchers.IO) { for (u in list) runCatching { ProRes.probe(context, u) } }
    }

    // ------------------------------------------------------------------ missing files

    /** The project's missing files (offline: the file could not be opened when the project was). */
    val missingCount: Int get() = snapshot.media.count { it.offline }

    /**
     * Finds the project's missing files in a folder the user picked ([tree], and its subfolders): each by its file name –
     * the name it was imported with, or the name in the project – and links it again, all in one go. A file is linked
     * only if the engine finds it the file the project was made with ([linkFile]): two subfolders may hold a C0001.MP4
     * each, and the first found was linked as it was, whatever it held – a wrong take, said to be found. A missing file
     * with files of its name but none of them the same is asked about ([relinkDoubts]). Reports how many were found.
     */
    fun relinkFromFolder(tree: Uri) = scope.launch {
        // (the project the search is for: another opened meanwhile has its own media under the same numbers – R02)
        val epoch = projectEpoch
        val missing = snapshot.media.filter { it.offline }
        if (missing.isEmpty()) return@launch
        busyJobs++
        try {
            runCatching { context.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            // the folder's files by name (lower case), subfolders a few levels down, a bounded number of entries
            val search = withContext(kotlinx.coroutines.Dispatchers.IO) { folderFiles(tree) }
            val files = search.walk.files
            fun nameOf(u: Uri?): String? = u?.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            var found = 0
            val doubts = mutableListOf<RelinkDoubt>()
            editLock.withLock {
                if (projectEpoch != epoch) return@launch onMessage(Str.t(R.string.projectcontroller_relink_elsewhere))
                val pending = snapshot.media.filter { it.offline }.mapTo(hashSetOf()) { it.id }
                val linked = mutableListOf<Uri>()
                for (m in missing) {
                    if (m.id !in pending) continue
                    val docs = FolderIndex.candidates(files, listOfNotNull(nameOf(offline[m.id]), m.name), m.fileSize)
                        .map { it to android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
                    if (docs.isEmpty()) continue
                    val match = docs.firstOrNull { (_, doc) -> linkFile(m.id, doc, checked = true) }
                    if (match != null) linked += match.second
                    else doubts += RelinkDoubt(m.id, m.name, m.fileSize, m.duration, docs, epoch)
                }
                found = linked.size
                if (found > 0) {
                    validateSources(full = true, only = linked)
                    refresh()
                    saveLocked()
                }
                // (published under the lock: no project opened between the search's end and its questions)
                relinkDoubts = doubts
            }
            onMessage(Str.t(R.string.projectcontroller_relinked, found, missing.size) + searchLimits(search, found < missing.size))
        } finally {
            busyJobs--
        }
    }

    /**
     * Where a folder search that didn't find everything didn't look – it stopped after so many files, didn't go deeper,
     * couldn't read some folders – with the way out (a smaller folder); "" when it looked everywhere or found all (F04).
     */
    private fun searchLimits(s: FolderSearch, short: Boolean): String {
        if (!short) return ""
        val why = buildList {
            if (s.walk.atLimit) add(Str.t(R.string.projectcontroller_search_at_limit, FolderIndex.LIMIT))
            if (s.walk.tooDeep) add(Str.t(R.string.projectcontroller_search_too_deep, FolderIndex.DEPTH))
            if (s.unreadable > 0) add(Str.p(R.plurals.projectcontroller_search_unreadable, s.unreadable, s.unreadable))
        }
        return if (why.isEmpty()) "" else " – " + Str.t(R.string.projectcontroller_search_partial, why.joinToString(", "))
    }

    /** Missing files the last folder search found only other files of the same name for ([RelinkDoubt]), asked one by one. */
    var relinkDoubts: List<RelinkDoubt>
        get() = projectSession.relinkDoubts
        private set(v) { projectSession.relinkDoubts = v }

    internal fun linkForTest(item: Long, doc: Uri): kotlinx.coroutines.Job {
        relinkDoubts = listOf(RelinkDoubt(item, "", null, 0.0, emptyList(), projectEpoch))
        return relinkAnyway(item, doc)
    }

    /** Links missing file [item] to the file [doc] the user chose among its [relinkDoubts] – as it is, unchecked. */
    fun relinkAnyway(item: Long, doc: Uri) = scope.launch {
        val asked = relinkDoubts.firstOrNull { it.item == item }
        relinkDoubts = relinkDoubts.filter { it.item != item }
        editLock.withLock {
            // (a question from another project's search – its item number is other media here: nothing linked, R02)
            if (asked == null || asked.epoch != projectEpoch) return@withLock
            if (snapshot.media.none { it.id == item && it.offline }) return@withLock
            val before = snapshot.media.firstOrNull { it.id == item }?.duration
            val ok = linkFile(item, doc, checked = false)
            if (ok) {
                validateSources(full = true, only = listOf(doc))
                refresh()
                // another recording, not a converted copy of the same take (that one is as long): what was heard and
                // tracked in the old file isn't in this one. (Stamped as made of an earlier file in the save: stopped
                // before it is dropped, it is at the next opening, see [staleSinceSaved])
                val now = snapshot.media.firstOrNull { it.id == item }?.duration
                // (its length not read: taken for another)
                val other = snapshotLost || before != null && now != null && before > 0.0 && abs(now - before) > 0.5
                if (other) analysedGens[item] = doc.toString() to -1
                saveLocked()
                if (other) sourceChanged(doc, only = item)
            } else {
                val name = withContext(kotlinx.coroutines.Dispatchers.IO) { displayName(doc) }
                onMessage(Str.t(R.string.projectcontroller_relink_failed, name))
            }
        }
    }

    /** The missing file [item] stays missing: no more asking about it. */
    fun dropRelinkDoubt(item: Long) { relinkDoubts = relinkDoubts.filter { it.item != item } }

    /**
     * Links missing media [item] to the file [doc]. [checked]: only if the engine finds it the file the project was made
     * with – its content's fingerprint (recorded at import), length, picture size and rate; not its name or extension,
     * which the app matched and the engine can't see (it reads the file by its descriptor). Unchecked: as it is (the
     * user chose it). Each file is linked alone (the engine would carry a folder change found for one over to the
     * others, which means nothing for descriptors). True when linked.
     */
    private suspend fun linkFile(item: Long, doc: Uri, checked: Boolean): Boolean {
        // Acquire and read provider metadata off the UI thread. Keep ownership here until the engine accepts it,
        // including cancellation while withContext is dispatching its result back to the editor.
        var opened: android.os.ParcelFileDescriptor? = null
        try {
            val path = try {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val fd = context.contentResolver.openFileDescriptor(doc, "r") ?: return@withContext null
                    opened = fd
                    FdPath.of(fd.fd, displayName(doc), context.contentResolver.getType(doc))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return false
            val p = JSONObject().put("item", item).put("path", path)
                .put("force", !checked).put("relinkOthers", false).put("match", JSONObject().put("fileName", false).put("extension", false))
            if (engine.tryExec("media.relink", p).isFailure) return false
            fds += checkNotNull(opened)
            opened = null
            // (known for ProRes, or APV the phone can't decode, before anything plays or exports it)
            ProRes.lookAgain(doc)
            probeProRes(listOf(doc))
            relinked[item] = offline[item] to doc
            uris[item] = doc
            offline.remove(item)
            MediaProbe.forget(doc)
            return true
        } finally {
            runCatching { opened?.close() }
        }
    }

    val missingLibraryKinds get() = offline.values.mapNotNull { se.gendut.klipp.VideoLibrary.collection(it) }.toSet()

    /** Open media at its original address after access has been restored. */
    fun reopenFromLibrary() = scope.launch {
        val epoch = projectEpoch
        val todo = offline.filterValues { it.authority == android.provider.MediaStore.AUTHORITY }
        if (todo.isEmpty()) return@launch
        busyJobs++
        try {
            val linked = mutableListOf<Uri>()
            editLock.withLock {
                if (projectEpoch != epoch) return@launch
                for ((id, u) in todo) {
                    if (offline[id] != u) continue
                    if (linkFile(id, u, checked = false)) linked += u
                }
                if (linked.isNotEmpty()) {
                    validateSources(full = true, only = linked)
                    refresh()
                    saveLocked()
                }
            }
            if (linked.isNotEmpty()) onMessage(Str.t(R.string.projectcontroller_relinked, linked.size, todo.size))
        } finally {
            busyJobs--
        }
    }

    /**
     * The picked folder's files by name ([FolderIndex]: every file of a name, the entries counted one by one – a single
     * big folder stops the walk too – and called off with the search).
     */
    /** A folder search's files, how far it got, and how many folders couldn't be read (F04). */
    private class FolderSearch(val walk: FolderIndex.Walk, val unreadable: Int)

    private suspend fun folderFiles(tree: Uri): FolderSearch {
        val cr = context.contentResolver
        val search = kotlinx.coroutines.currentCoroutineContext()
        val cols = arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE, android.provider.DocumentsContract.Document.COLUMN_SIZE)
        var unreadable = 0
        val walk = FolderIndex.walk(android.provider.DocumentsContract.getTreeDocumentId(tree), alive = { search.ensureActive() }) { folder, each ->
            runCatching {
                cr.query(android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder), cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val dir = c.getString(2) == android.provider.DocumentsContract.Document.MIME_TYPE_DIR
                        if (!each(FolderIndex.Entry(id, name, dir, if (c.isNull(3)) null else c.getLong(3)))) break
                    }
                } ?: run { unreadable++ }
            }.onFailure { unreadable++ }
        }
        return FolderSearch(walk, unreadable)
    }

    // ------------------------------------------------------------------ import

    private data class ImportSource(
        val uri: Uri,
        val fd: ParcelFileDescriptor,
        val name: String,
        val path: String,
        val developed: File?,
        val craw: CrawSource?,
    )

    // file.import has already mutated the project. Retry the read only, never the command.
    private suspend fun readAfterImport(warnings: MutableList<String>): Snapshot? {
        repeat(3) { attempt ->
            try {
                return engine.snapshot()
            } catch (e: EngineException) {
                if (attempt == 2) warnings += Str.t(R.string.projectcontroller_read_project_failed, e.message.orEmpty())
            }
        }
        return null
    }

    /** Claim each open handle once. Older bridges only reported the accepted ids. */
    private suspend fun linkImported(
        result: JSONObject, ids: List<Long>, opened: List<ImportSource>, warnings: MutableList<String>,
    ): Map<Long, Int> {
        val receipt = result.optJSONArray("itemPaths")?.takeIf { it.length() == ids.size }
        val remaining = opened.indices.groupBy { opened[it].path }.mapValues { ArrayDeque(it.value) }
        val linked = mutableMapOf<Long, Int>()
        fun claim(id: Long, path: String?) {
            if (id in linked) return
            val index = remaining[path]?.removeFirstOrNull() ?: return
            val source = opened[index]
            linked[id] = index
            uris[id] = source.uri
            MediaProbe.forget(source.uri)
            if (source.craw != null) crawSources[id] = source.craw else crawSources.remove(id)
        }
        ids.forEachIndexed { index, id ->
            if (receipt != null && !receipt.isNull(index)) claim(id, receipt.getString(index))
        }
        if (linked.size < ids.size) {
            val media = readAfterImport(warnings)?.media?.associate { it.id to it.path }.orEmpty()
            for (id in ids) claim(id, media[id])
            // FilmCraft returns successful items in input order. Never shift a partial batch by one.
            if (ids.size == opened.size && (result.optJSONArray("errors")?.length() ?: 0) == 0) {
                ids.forEachIndexed { index, id -> claim(id, opened[index].path) }
            }
        }
        return linked
    }

    suspend fun hasCraw(files: List<Uri>): Boolean = withContext(Dispatchers.IO) {
        files.any { displayName(it).endsWith(".craw", ignoreCase = true) }
    }

    /**
     * [onDone] gets the media items the files became, in the order they were picked (none when all were refused).
     * [epoch]: the project load they were picked in ([projectEpoch]) – RAW video is developed first, and another project
     * can be open by the time it is handed over.
     */
    fun import(picked: List<Uri>, crawSettings: CrawSettings = CrawSettings(), epoch: Long = projectEpoch, bin: Long? = null, onDone: (List<Long>) -> Unit = {}) = scope.launch {
        // (no early return while busy: an import picked during another one was silently dropped)
        if (picked.isEmpty()) { onDone(emptyList()); return@launch }
        if (epoch != projectEpoch) { onMessage(Str.t(R.string.projectcontroller_import_elsewhere)); onDone(emptyList()); return@launch }
        busyJobs++
        val batch = ImportBatch(currentId)
        try {
            withContext(Dispatchers.IO) { prepareImports(picked, crawSettings, batch) }
            if (batch.opened.isEmpty()) {
                onMessage(nothingOpenedText(batch))
                return@launch
            }
            if (!takeIntoProject(batch, epoch, bin)) return@launch
            onMessage(importSummary(batch))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMessage(Str.t(R.string.projectcontroller_import_failed, e.message.orEmpty()))
        } finally {
            releaseImport(batch)
            busyJobs--
            // (another project opened meanwhile: these items are not in it)
            onDone(if (epoch == projectEpoch) batch.made else emptyList())
        }
    }

    /** What one [import] has gathered so far; [project] is the one it was started in. */
    private class ImportBatch(val project: String) {
        var made = emptyList<Long>()
        val opened = mutableListOf<ImportSource>()
        val developed = mutableListOf<File>()
        val used = HashSet<Int>()
        var protectAll = false
        var preparationFailures = 0
        var firstFailure: String? = null
        // files refused by the import check, and files let in with a word (ImportCheck): said after the import
        var firstRefusal: String? = null
        val warnings = mutableListOf<String>()
        var errors = 0
        var count = 0
        var added = 0
    }

    /** What a picked file is, as far as preparing it goes. */
    private class PickedKind(val craw: CrawSource?, val image: Boolean, val ac3: Boolean)

    /** Open every picked file, converting those that need it. A file that fails is counted, the others go on. */
    private suspend fun prepareImports(picked: List<Uri>, crawSettings: CrawSettings, batch: ImportBatch) {
        for (pickedUri in picked) {
            currentCoroutineContext().ensureActive()
            val name = displayName(pickedUri)
            try {
                prepareImport(pickedUri, name, crawSettings, batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                batch.preparationFailures++
                if (e is ImportRefused) { if (batch.firstRefusal == null) batch.firstRefusal = e.message }
                else if (batch.firstFailure == null) batch.firstFailure = "$name: ${reasonOf(e)}"
            }
        }
    }

    private suspend fun prepareImport(pickedUri: Uri, name: String, crawSettings: CrawSettings, batch: ImportBatch) {
        runCatching { context.contentResolver.takePersistableUriPermission(pickedUri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val kind = checkPicked(pickedUri, name, crawSettings, batch)
        val converted = convertPicked(pickedUri, name, kind, batch)
        // (the sound of an AC-3 stream needs the phone's AC-3 decoder: asked of the file it became)
        if (kind.ac3 && converted != null) checkRemuxedAc3(converted, name)
        batch.opened += openImportSource(pickedUri, name, kind, converted)
    }

    private fun checkPicked(pickedUri: Uri, name: String, crawSettings: CrawSettings, batch: ImportBatch): PickedKind {
        val craw = if (name.endsWith(".craw", ignoreCase = true)) CrawSource(pickedUri, crawSettings) else null
        // developing takes a while (seconds per second of 4K): say so, once per import
        if (craw != null && batch.developed.isEmpty()) onMessage(Str.t(R.string.craw_developing))
        // a picture: upright, at most 4096 px, in a format the engine reads (see Stills)
        val image = craw == null && Stills.isImage(context, pickedUri, name)
        // (Klipp's own files – developed RAW video, placeholders – play as they were made)
        val own = pickedUri.scheme == "file" && pickedUri.path.orEmpty().startsWith(context.filesDir.path + "/")
        // a bare AC-3 stream: put into a Matroska sound file (RawAc3)
        val ac3 = craw == null && !image && !own && RawAc3.isRaw(context, pickedUri)
        // a file the phone can't play, or an MPEG transport stream: refused, said why (ImportCheck)
        if (craw == null && !image && !own && !ac3) when (val v = ImportCheck.check(context, pickedUri, name)) {
            is ImportCheck.Refused -> throw ImportRefused(v.why)
            is ImportCheck.SoundWarning -> batch.warnings += v.why
            ImportCheck.Fine -> {}
        }
        return PickedKind(craw, image, ac3)
    }

    /** The file the app made of the picked one, or null when it is used as it is. */
    private suspend fun convertPicked(pickedUri: Uri, name: String, kind: PickedKind, batch: ImportBatch): File? {
        val project = batch.project
        val developed = batch.developed
        return when {
            kind.craw != null -> {
                val output = newDevelopedFile(project)
                developed += output
                CrawImport.convert(context, pickedUri, output, kind.craw.settings)
                output
            }
            kind.image -> normalizePicture(pickedUri, name, mediaDirOf(project)).also { developed += it }
            kind.ac3 -> File(mediaDirOf(project).also { check(it.isDirectory || it.mkdirs()) { "Cannot create project media folder" } },
                "${java.util.UUID.randomUUID()}.mka").also { developed += it; RawAc3.remux(context, pickedUri, it) }
            else -> null
        }
    }

    private fun checkRemuxedAc3(converted: File, name: String) {
        when (val v = ImportCheck.check(context, Uri.fromFile(converted), name)) {
            is ImportCheck.Refused -> throw ImportRefused(v.why)
            is ImportCheck.SoundWarning -> throw ImportRefused(Str.t(R.string.import_sound_undecodable, name, "AC-3"))
            ImportCheck.Fine -> {}
        }
    }

    private fun openImportSource(pickedUri: Uri, name: String, kind: PickedKind, converted: File?): ImportSource {
        val uri = converted?.let(Uri::fromFile) ?: pickedUri
        val mime = when {
            converted != null && kind.image -> if (converted.name.endsWith(".png")) "image/png" else "image/jpeg"
            converted != null && kind.ac3 -> "audio/x-matroska"
            converted != null -> "video/mp4"
            else -> context.contentResolver.getType(uri)
        }
        val fd = context.contentResolver.openFileDescriptor(uri, "r") ?: error("Cannot open $name")
        return ImportSource(uri, fd, name, FdPath.of(fd.fd, converted?.name ?: name, mime), converted, kind.craw)
    }

    private fun nothingOpenedText(batch: ImportBatch): String =
        batch.firstRefusal?.let { refusalText(it, batch.preparationFailures - 1) }
            ?: batch.firstFailure?.let { Str.t(R.string.projectcontroller_import_failed, it) }
            ?: Str.t(R.string.projectcontroller_files_open_failed)

    /** Hand the opened files to the engine under the edit lock. False: another project is open by now (said). */
    private suspend fun takeIntoProject(batch: ImportBatch, epoch: Long, bin: Long?): Boolean {
        val paths = JSONArray().apply { batch.opened.forEach { put(it.path) } }
        batch.errors = batch.preparationFailures
        editLock.withLock {
            if (currentId != batch.project || epoch != projectEpoch) { onMessage(Str.t(R.string.projectcontroller_import_elsewhere)); return false }
            // Once the engine starts, finish taking ownership even if the picker is cancelled.
            try {
                group(Str.t(R.string.projectcontroller_undo_import)) { importInGroup(batch, paths, bin) }
            } finally {
                if (batch.made.isNotEmpty()) withContext(NonCancellable) { refresh() }
            }
            if (batch.made.isEmpty()) refresh()
            if (batch.added > 0) state.playhead = snapshot.playhead.toFloat()
        }
        return true
    }

    /** The import's engine steps, inside its undo group. */
    private suspend fun importInGroup(batch: ImportBatch, paths: JSONArray, bin: Long?) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) { adoptImported(batch, paths) }
        currentCoroutineContext().ensureActive()
        val snap = readAfterImport(batch.warnings) ?: return
        moveImportedToBin(batch, bin, snap)
        takeImportFormat(snap)
        // with the setting on, the imported clips go straight to the end of the timeline, in name order
        // (a camera's names carry the date and time, so this is the order they were shot in)
        if (se.gendut.klipp.AppPrefs.addOnImport(context)) {
            val names = snap.media.associate { it.id to it.name }
            batch.added = insertAtEnd(batch.made.sortedBy { names[it]?.lowercase() ?: "" })
        }
    }

    /** file.import, and the accepted items tied to their open files. */
    private suspend fun adoptImported(batch: ImportBatch, paths: JSONArray) {
        val result = engine.exec("file.import", JSONObject().put("paths", paths))
        val items = result.optJSONArray("items") ?: JSONArray()
        batch.count = items.length()
        batch.protectAll = batch.count > 0
        batch.made = List(batch.count) { items.getLong(it) }
        batch.errors += result.optJSONArray("errors")?.length() ?: 0
        val linked = linkImported(result, batch.made, batch.opened, batch.warnings)
        batch.used += linked.values
        batch.protectAll = linked.size != batch.count
        if (batch.protectAll) batch.warnings += Str.t(R.string.projectcontroller_files_open_failed)
        for ((id, index) in linked) {
            engine.tryExec("clip.rename", JSONObject().put("item", id).put("name", batch.opened[index].name))
        }
        val sources = batch.used.map { batch.opened[it].uri }
        probeProRes(sources)
        validateSources(full = true, only = sources)
    }

    private suspend fun moveImportedToBin(batch: ImportBatch, bin: Long?, snap: Snapshot) {
        if (batch.made.isEmpty()) return
        val dest = importBin(bin, snap.bins) ?: return
        engine.tryExec("project.moveToBin", JSONObject().put("items", JSONArray(batch.made)).put("bin", dest))
            .onFailure { batch.warnings += Str.t(R.string.projectcontroller_move_failed) }
    }

    /** The sequence the imported media need: a new one, or the first video's format for a provisional one. */
    private suspend fun takeImportFormat(snap: Snapshot) {
        if (snap.sequence == null) {
            val p = formatOfFirstVideo(snap)
            if (p != null) engine.exec("file.newSequence", newSeqParams().put("width", p.width).put("height", p.height).put("fps", p.fps))
            else newProvisionalSequence()
        } else takeFormatOfFirstVideo(snap)
    }

    private fun importSummary(batch: ImportBatch): String {
        val refusal = batch.firstRefusal
        val errors = batch.errors
        val added = batch.added
        val said = when {
            refusal != null -> refusalText(refusal, errors - 1)
            errors > 0 -> Str.p(R.plurals.projectcontroller_files_import_failed, errors, errors)
            batch.warnings.isNotEmpty() -> null
            added > 0 -> Str.p(R.plurals.projectcontroller_clips_added, added, added)
            else -> Str.p(R.plurals.projectcontroller_clips_imported, batch.count, batch.count)
        }
        return listOfNotNull(said, batch.warnings.firstOrNull()).joinToString("\n")
    }

    /** Handles to files the engine accepted stay open (it reads through them); the rest are closed. */
    private fun releaseImport(batch: ImportBatch) {
        val retained = mutableSetOf<File>()
        batch.opened.forEachIndexed { k, source ->
            if (batch.protectAll || k in batch.used) {
                fds += source.fd
                source.developed?.let { retained += it }
            } else {
                runCatching { source.fd.close() }
            }
        }
        batch.developed.filterNot { it in retained }.forEach { it.delete() }
    }

    /**
     * The format a project takes from its first video (not from a picture: a phone photo is 3:4 and has no frame rate).
     * The rate is the one its frames are at, measured from the file: a file can state another (see [MediaProbe.rateOf]).
     */
    private suspend fun formatOfFirstVideo(snap: Snapshot): SequenceFormat? {
        val first = snap.media.firstOrNull { it.hasVideo && !it.still }?.takeIf { it.width > 0 } ?: return null
        val measured = withContext(Dispatchers.IO) { uriOf(first.id)?.let { MediaProbe.probe(context, it)?.fps } }
        // a MotionCam quick develop (or its placeholder) is half size: the project gets the full develop's size
        val k = if (McrawStore.isDraft(context, uris[first.id]) || Placeholder.isDraft(uris[first.id])) 2 else 1
        return SequenceFormat(first.width * k, first.height * k, pendingSeq.fps ?: firstFps(measured ?: first.fps, uriOf(first.id)))
    }

    /**
     * A sequence made before the project has any video – for sound, titles, captions or a picture. Its format is the engine's
     * own and nobody's choice, so the first video still decides it ([takeFormatOfFirstVideo]).
     */
    private suspend fun newProvisionalSequence(): Snapshot {
        engine.exec("file.newSequence", newSeqParams())
        val made = engine.snapshot()
        openFormat = made.sequence?.let { SequenceFormat(it.width, it.height, made.fps) }
        return made
    }

    /** Titles can follow the first video. A placed picture or caption keeps the existing frame. */
    private suspend fun takeFormatOfFirstVideo(snap: Snapshot) {
        val q = snap.sequence ?: return
        if (!formatIsOpen(openFormat, SequenceFormat(q.width, q.height, snap.fps), q.hasFixedFrame())) return
        val f = formatOfFirstVideo(snap) ?: return
        engine.tryExec("sequence.settings", JSONObject().put("width", f.width).put("height", f.height).put("fps", f.fps).put("scaleMotion", false))
            .onSuccess {
                // Import already owns the undo group. Keep its best-effort positioning.
                moveWithFrame(q, f.width, f.height, strict = false)
                titlesWithFrame(q, f.width, f.height, strict = false)
            }
    }

    /**
     * The titles' own places and sizes follow the frame as well: they are kept in frame pixels beside the clip's
     * position. Only a project taking its first video's format did this – a portrait film made square by hand kept its
     * closing title 1,574 px down in a picture 1,080 px high: gone, in the preview and in the export.
     */
    private suspend fun titlesWithFrame(q0: SequenceSnap, width: Int, height: Int, strict: Boolean) {
        if (q0.width <= 0 || q0.height <= 0 || (q0.width == width && q0.height == height)) return
        suspend fun write(id: Long, param: String, value: Any) {
            val result = setParamResult(id, "graphic_text", param, value)
            if (strict) result.getOrThrow() else result.onFailure { onMessage(friendly(it.message)) }
        }
        for (clip in q0.video.flatMap { it.clips }) {
            val old = clip.text ?: continue
            val t = FormatChange.title(old, q0, width, height)
            if (t.size != old.size) write(clip.id, "size", t.size)
            if (t.x != null && t.y != null && (t.x != old.x || t.y != old.y))
                write(clip.id, "position", JSONArray().put(t.x).put(t.y))
        }
    }

    private suspend fun moveWithFrame(q0: SequenceSnap, width: Int, height: Int, strict: Boolean) {
        suspend fun write(command: String, params: JSONObject) {
            val result = engine.tryExec(command, params)
            if (strict) result.getOrThrow()
        }
        for (m in FormatChange.moves(q0, width, height)) {
            if (m.keys.isEmpty()) write("effects.setParam", JSONObject().put("clip", m.clip).put("effect", "motion")
                .put("param", "position").put("value", JSONArray().put(m.x).put(m.y)))
            for ((mt, v) in m.keys) write("effects.setKeyframe", JSONObject().put("clip", m.clip).put("effect", "motion")
                .put("param", "position").put("mediaTime", mt).put("value", JSONArray().put(v[0]).put(v[1])))
        }
    }

    /** A file the import check refused: [message] is said as it is. */
    private class ImportRefused(message: String) : Exception(message)

    /** The first refusal, and how many more files weren't imported. */
    private fun refusalText(first: String, more: Int) = if (more <= 0) first else Str.p(R.plurals.import_more_refused, more, first, more)

    /**
     * A picked picture made the project's own ([Stills.normalize]); one the phone can't decode, or a TIFF Klipp doesn't
     * read, is refused with its name and why – it said "Import failed:" and the decoder's own words.
     */
    private fun normalizePicture(uri: Uri, name: String, dir: File): File = try {
        Stills.normalize(context, uri, dir).first
    } catch (e: TiffDecoder.Unsupported) {
        throw ImportRefused(Str.t(R.string.import_tiff_unsupported, name, e.what))
    } catch (e: android.graphics.ImageDecoder.DecodeException) {
        throw ImportRefused(Str.t(R.string.import_picture_unsupported, name))
    }

    private suspend fun dropDeveloped(old: Uri?, project: String) {
        val file = old?.takeIf { it.scheme == "file" }?.path?.let(::File) ?: return
        if (file.parentFile != mediaDirOf(project) || uris.values.any { it == old }) return
        val open = openRefs()
        withContext(Dispatchers.IO) { if (!MediaRefs.keepsFile(projectDir, old.toString(), open)) file.delete() }
    }

    /** Replaces the editable file for every timeline occurrence of this source. */
    fun redevelopCraw(item: Long, settings: CrawSettings, onRelink: (CrawSettings) -> Unit) = scope.launch {
        val source = crawSources[item] ?: return@launch
        if (busy || settings == source.settings) return@launch
        val project = currentId
        var output: File? = null
        var fd: ParcelFileDescriptor? = null
        var linked = false
        busyJobs++
        state.playing = false
        onMessage(Str.t(R.string.craw_developing))
        try {
            withContext(Dispatchers.IO) {
                val file = newDevelopedFile(project)
                output = file
                CrawImport.convert(context, source.original, file, settings)
                fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            editLock.withLock {
                if (currentId != project || crawSources[item] != source || snapshot.media.none { it.id == item }) return@launch
                val file = requireNotNull(output)
                val pfd = requireNotNull(fd)
                val path = FdPath.of(pfd.fd, file.name, "video/mp4")
                val was = snapshot.media.firstOrNull { it.id == item }?.path
                silently { engine.exec("media.relink", JSONObject().put("item", item).put("path", path).put("force", true)) }
                linked = true
                sameFileAtOldAddress(was, pfd)
                fds += pfd
                val previous = uris[item]
                uris[item] = Uri.fromFile(file)
                previous?.let { sameFrames.replaced(it, Uri.fromFile(file)) }
                offline.remove(item)
                crawSources[item] = source.copy(settings = settings)
                onRelink(source.settings)
                refresh(force = true)
                saveLocked()
                // the editing copy it replaced (a full-size 10-bit file per development) goes, unless something still
                // names it: another item, a copy of the project or one of its kept versions
                dropDeveloped(previous, project)
            }
            onMessage(Str.t(R.string.craw_developed))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMessage(Str.t(R.string.projectcontroller_import_failed, e.message.orEmpty()))
        } finally {
            if (!linked) {
                runCatching { fd?.close() }
                output?.delete()
            }
            busyJobs--
        }
    }

    /**
     * The new sequence's frame rate from the first clip's. Some files report none to the engine (0): then Android's
     * reading of the file, and failing that 30 – the engine refuses a sequence without a frame rate, and the import with it.
     */
    private fun firstFps(engineFps: Double, uri: Uri?): Double {
        fun ok(f: Double?) = f != null && f.isFinite() && f > 0.5 && f <= 1000.0
        if (ok(engineFps)) return normalizeFps(engineFps)
        val probed = uri?.let { u ->
            runCatching {
                val x = android.media.MediaExtractor()
                try {
                    x.setSource(context, u)
                    (0 until x.trackCount).map { x.getTrackFormat(it) }
                        .firstOrNull { it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true && it.containsKey(android.media.MediaFormat.KEY_FRAME_RATE) }
                        ?.let { f -> runCatching { f.getInteger(android.media.MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrElse { f.getFloat(android.media.MediaFormat.KEY_FRAME_RATE).toDouble() } }
                } finally { x.release() }
            }.getOrNull()
        }
        se.gendut.klipp.CrashReport.note("import: the engine read no frame rate ($engineFps), Android read $probed")
        return if (ok(probed)) normalizeFps(probed!!) else 30.0
    }

    private fun normalizeFps(f: Double): Double = standardFps(f)

    private fun displayName(u: Uri): String =
        runCatching {
            context.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: u.lastPathSegment ?: Str.t(R.string.projectcontroller_default_media_name)

    // ------------------------------------------------------------------ source + insert

    suspend fun setMarks(item: Long, inSec: Double?, outSec: Double?, expectedEpoch: Long = snapshotEpoch): Boolean =
        editLock.withLock {
            if (displayedEpoch() != expectedEpoch) return@withLock false
            writeMarksLocked(item, inSec, outSec)
        }

    private suspend fun writeMarksLocked(item: Long, inSec: Double?, outSec: Double?): Boolean {
        val p = JSONObject().put("item", item)
        // (on the frames the source monitor steps and shows, Out ending where its frame ends – see FrameTime.sourceMarkTicks)
        val m = snapshot.media.firstOrNull { it.id == item }
        val (inT, outT) = FrameTime.sourceMarkTicks(inSec, outSec, markRate(item), m?.takeIf { it.hasVideo }?.fps, snapshot.fps)
        p.put("in", inT ?: JSONObject.NULL)
        p.put("out", outT ?: JSONObject.NULL)
        val result = engine.tryExec("project.setMarks", p)
            .onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_set_marks_failed)) }
        refresh()
        return result.isSuccess && !snapshotLost
    }

    // ------------------------------------------------------------------ media panel: bins, names, delete

    /** How many timeline clips use the media item. */
    fun usage(item: Long): Int = snapshot.sequence?.let { q -> (q.video + q.audio).sumOf { t -> t.clips.count { it.item == item } } } ?: 0

    fun newBin(name: String, parent: Long?) = launchProjectEdit {
        val p = JSONObject().put("name", name)
        parent?.let { p.put("parent", it) }
        engine.tryExec("file.newBin", p).onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_new_bin_failed)) }
        refresh()
    }

    fun moveToBin(items: List<Long>, bin: Long?) = launchProjectEdit {
        engine.tryExec("project.moveToBin", JSONObject().put("items", JSONArray(items)).put("bin", bin ?: JSONObject.NULL))
            .onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_move_failed)) }
        refresh()
    }

    fun renameMedia(item: Long, name: String) = launchProjectEdit {
        engine.tryExec("clip.rename", JSONObject().put("item", item).put("name", name)).onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_rename_failed)) }
        refresh()
    }

    fun renameBin(bin: Long, name: String) = launchProjectEdit {
        engine.tryExec("klipp.renameBin", JSONObject().put("bin", bin).put("name", name)).onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_rename_failed)) }
        refresh()
    }

    /**
     * Remove media (and bins with everything in them) from the project. Timeline clips using the media are removed
     * first – otherwise the engine would only mark the media offline. All of it is one undo step. The files on
     * the phone aren't touched.
     */
    fun deleteMedia(items: List<Long>, bins: List<Long>): kotlinx.coroutines.Job {
        val epoch = displayedEpoch()
        val sources = items.toList()
        val folders = bins.toList()
        return scope.launch { editLock.toTheEnd {
            if (epoch == null || epoch != displayedEpoch()) return@toTheEnd
            // An earlier queued insert can have added more clips using these sources.
            if (snapshotLost) {
                refresh()
                if (snapshotLost) return@toTheEnd
            }
            val all = (sources + folders.flatMap(::mediaInBin)).toSet()
            val clips = snapshot.sequence?.let { q ->
                (q.video + q.audio).flatMap { t -> t.clips.filter { it.item in all }.map { it.id } }
            }.orEmpty()
            val removed = removeMediaStep(clips, sources + folders)
            removed.onFailure { onMessage(friendly(it.message).ifBlank { Str.t(R.string.projectcontroller_remove_failed) }) }
            refresh()
            if (removed.isFailure || snapshotLost) return@toTheEnd
            // Keep the address for Undo. Stop only conversions no remaining item uses.
            val live = snapshot.media.mapNotNull { uris[it.id]?.toString() }.toSet()
            for (id in all) uris[id]?.takeIf { it.toString() !in live }?.let { ProRes.cancel(it) }
        } }
    }

    /** All media in the bin and its sub-bins. */
    fun mediaInBin(bin: Long): List<Long> {
        val sub = snapshot.bins.filter { it.parent == bin }.map { it.id }
        return snapshot.media.filter { it.bin == bin }.map { it.id } + sub.flatMap { mediaInBin(it) }
    }

    /**
     * Puts media items at the end of the timeline, in the given order (whole clips, or their marked ranges), and leaves
     * the engine's playhead on the first of them. Runs inside an undo group under the edit lock. Returns how many went in.
     */
    private suspend fun insertAtEnd(ids: List<Long>): Int {
        // magnetic timeline: appended to the storyline (sound-only items connected at the playhead)
        if (state.magnetic) {
            var videos = 0
            var sounds = 0
            val at = state.playhead.toDouble()
            val ok = runMagnetic(Str.t(R.string.projectcontroller_undo_add_to_timeline), { placeAfterAll(ids, at) { sounds++ }.also { videos = it.size } }) { m, placed -> m.append(placed) }
            // (an edit that failed was taken back whole, with the sounds in it)
            return if (!ok && videos > 0) 0 else videos + sounds
        }
        val now = engine.snapshot()
        val fps = now.fps
        val start = now.sequence?.duration ?: 0.0
        var at = start
        var n = 0
        for (id in ids) {
            if (engine.tryExec("source.open", JSONObject().put("item", id)).isFailure) continue
            engine.tryExec("playhead.set", JSONObject().put("time", FrameTime.ticks(at, fps)))
            if (engine.tryExec("source.insert", JSONObject()).isSuccess) n++
            at = engine.snapshot().sequence?.duration ?: at
        }
        engine.tryExec("playhead.set", JSONObject().put("time", FrameTime.ticks(start, fps)))
        return n
    }

    /** The media panel's "Add to timeline" – the selected clips at the end, in the order they were selected. */
    fun appendToTimeline(items: List<Long>) = launchProjectEdit {
        var n = 0
        try {
            group(Str.t(R.string.projectcontroller_undo_add_to_timeline)) {
                if (snapshot.sequence == null) newProvisionalSequence()
                n = insertAtEnd(items)
            }
            refresh()
            if (n > 0) state.playhead = snapshot.playhead.toFloat()
            onMessage(Str.p(R.plurals.projectcontroller_clips_added, n, n))
        } catch (e: Exception) {
            onMessage(e.message ?: Str.t(R.string.projectcontroller_edit_failed))
        }
    }

    /** Insert (or overwrite) the source's marked range at the timeline playhead. */
    fun editFromSource(item: Long, atSec: Double, overwrite: Boolean, onDone: () -> Unit = {}) = launchProjectEdit {
        if (state.magnetic) { magneticFromSource(item, atSec, if (overwrite) SourceEdit.OVERWRITE else SourceEdit.INSERT, onDone); return@launchProjectEdit }
        try {
            group(Str.t(if (overwrite) R.string.projectcontroller_undo_overwrite else R.string.projectcontroller_undo_insert)) {
                if (snapshot.sequence == null) newProvisionalSequence()
                engine.exec("source.open", JSONObject().put("item", item))
                engine.exec("playhead.set", JSONObject().put("time", frameTicks(atSec)))
                engine.exec(if (overwrite) "source.overwrite" else "source.insert")
            }
            refresh()
            state.playhead = snapshot.playhead.toFloat()
            onDone()
        } catch (e: Exception) {
            onMessage(e.message ?: Str.t(R.string.projectcontroller_edit_failed))
        }
    }

    /** How the source's marked part goes onto a magnetic timeline. */
    enum class SourceEdit { INSERT, OVERWRITE, CONNECT, REPLACE }

    /**
     * The source's marked part replaces a storyline clip (magnetic timeline): the selected one, else the one at the
     * timeline playhead [atSec]. It keeps its own length; what follows moves with it.
     */
    fun replaceFromSource(item: Long, atSec: Double, onDone: () -> Unit = {}) = launchProjectEdit {
        magneticFromSource(item, atSec, SourceEdit.REPLACE, onDone)
    }

    /** The source's marked part connected at the timeline playhead (magnetic timeline). */
    fun connectFromSource(item: Long, atSec: Double, onDone: () -> Unit = {}) = launchProjectEdit {
        magneticFromSource(item, atSec, SourceEdit.CONNECT, onDone)
    }

    /**
     * The source's marked part onto the magnetic timeline at [atSec]: inserted into the storyline (a clip there is cut,
     * what follows moves on with its connected clips), over it (overwrite: nothing moves) or connected above it. A
     * sound-only item is always connected. The caller holds [editLock].
     */
    private suspend fun magneticFromSource(item: Long, atSec: Double, how: SourceEdit, onDone: () -> Unit) {
        try {
            val label = Str.t(when (how) {
                SourceEdit.OVERWRITE -> R.string.projectcontroller_undo_overwrite
                SourceEdit.INSERT -> R.string.projectcontroller_undo_insert
                SourceEdit.CONNECT -> R.string.magnetic_undo_connect
                SourceEdit.REPLACE -> R.string.realmode_replace
            })
            val m = engine.snapshot().media.firstOrNull { it.id == item } ?: return
            val ok = when {
                how == SourceEdit.CONNECT || !m.hasVideo -> group(label) {
                    if (engine.snapshot().sequence == null) newProvisionalSequence()
                    placeConnected(item, atSec)
                }
                how == SourceEdit.OVERWRITE -> group(label) {
                    if (engine.snapshot().sequence == null) newProvisionalSequence()
                    val p = JSONObject().put("item", item).put("track", "V1").put("time", frameTicks(atSec)).put("insert", false)
                    if (m.hasAudio) p.put("audioTrack", "A1")
                    engine.tryExec("timeline.place", p).complaint()?.let { onMessage(friendly(it)); false } ?: true
                }
                how == SourceEdit.REPLACE -> {
                    // the clip it replaces, before anything is placed: the selected storyline clip, else the one at the playhead
                    val target = magNow().let { mt -> state.selected?.let { mt.leadOf(it) }?.takeIf { mt.isPrimary(it) } ?: mt.storylineClipAt(atSec.toFloat()) }
                    if (target == null) { onMessage(Str.t(R.string.magnetic_replace_nothing)); false }
                    else runMagnetic(label, { placeAfterAll(listOf(item), atSec) }) { mt, placed -> placed.firstOrNull()?.let { mt.replace(target, it) } }
                }
                else -> {
                    if (engine.snapshot().sequence == null) group(label) { newProvisionalSequence() }
                    runMagnetic(label, { placeAfterAll(listOf(item), atSec) }) { mt, placed -> mt.insert(placed, atSec.toFloat()) }
                }
            }
            refresh()
            if (ok) {
                // the playhead after the new clip (as the engine leaves it after an insert)
                if ((how == SourceEdit.INSERT || how == SourceEdit.OVERWRITE) && m.hasVideo) state.playhead = (atSec + markedLength(m)).toFloat()
                onDone()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMessage(e.message ?: Str.t(R.string.projectcontroller_edit_failed))
        }
    }

    /**
     * Copy a timeline clip to the source: the same media with the clip's In/Out, so it can
     * be placed elsewhere. Returns the media with the new marks.
     */
    suspend fun copyToSource(clipId: Long, expectedEpoch: Long = snapshotEpoch): MediaInfo? = editLock.withLock {
        if (displayedEpoch() != expectedEpoch) return@withLock null
        val c = clipSnap(clipId) ?: return@withLock null
        // (Out on the clip's last frame as the source monitor steps its file – see FrameTime.copyMarks; setMarks stores it)
        val (inT, outT) = FrameTime.copyMarks(c.sourceIn, c.duration, c.speed, markRate(c.item), snapshot.fps)
        if (!writeMarksLocked(c.item, inT, outT)) return@withLock null
        snapshot.media.firstOrNull { it.id == c.item }
    }

    // ------------------------------------------------------------------ copy and paste

    /** What Copy took (empty = nothing to paste): the clips as they were, for finding their copies after a paste. */
    var copied: List<CopiedClip>
        get() = projectSession.copied
        private set(v) { projectSession.copied = v }
    /** Clips were copied: their ids (the app keeps what it holds per clip beside the engine – the grades – as it is now). */
    var onCopied: (List<Long>) -> Unit = {}
    /** A paste made clips: pasted id → the copied clip's id (the app gives each copy its original's grade). */
    var onPasted: (Map<Long, Long>) -> Unit = {}
    /**
     * Paste attributes was carried out in the engine: the app's part – the grade of the copied clip [source] onto the
     * [targets] (video clips, no titles). [step] = the engine's step it belongs to (undone with it); null when the
     * engine changed nothing (the app's part is then a step of its own).
     */
    var onAttributes: (source: Long?, targets: List<Long>, what: PasteWhat, step: Long?) -> Unit = { _, _, _, _ -> }

    private fun placed(q: SequenceSnap, keep: (ClipSnap) -> Boolean): List<CopiedClip> =
        q.video.flatMapIndexed { i, t -> t.clips.filter(keep).map { CopiedClip(it, true, i, t.id) } } +
            q.audio.flatMapIndexed { i, t -> t.clips.filter(keep).map { CopiedClip(it, false, i, t.id) } }

    /**
     * Copy: the clips [ids] with their linked sound, onto the engine's clipboard. They stay copied until something else
     * is, or another project is opened.
     */
    fun copyClips(ids: Collection<Long>): kotlinx.coroutines.Job {
        val want = ids.toSet()
        return launchProjectEdit {
            val q = snapshot.sequence ?: return@launchProjectEdit
            if (want.isEmpty() || state.magnetic) return@launchProjectEdit
            engine.tryExec("timeline.select", JSONObject().put("clips", JSONArray().apply { want.forEach { put(it) } }).put("linked", true))
                .onFailure { onMessage(friendly(it.message)); return@launchProjectEdit }
            val n = engine.tryExec("edit.copy", JSONObject()).getOrElse { onMessage(friendly(it.message)); return@launchProjectEdit }.optInt("copied", -1)
            // what the engine took: the clips and their linked partners (or the clips alone, when its count says so)
            val all = (q.video + q.audio).flatMap { it.clips }
            val links = all.filter { it.id in want }.mapNotNull { it.link }.toSet()
            val withLinked = placed(q) { it.id in want || (it.link != null && it.link in links) }
            val alone = placed(q) { it.id in want }
            copied = if (n == alone.size && n != withLinked.size) alone else withLinked
            if (copied.isEmpty()) { state.clipboard = null; return@launchProjectEdit }
            state.clipboard = ClipCopy.info(copied)
            onCopied(copied.map { it.clip.id })
            val shown = copied.count { it.video }.takeIf { it > 0 } ?: copied.size
            onMessage(Str.p(R.plurals.clipboard_copied, shown, shown))
        }
    }

    /**
     * Paste at [atSec] (the playhead): the copied clips on the tracks they came from, from the playhead on – over what
     * lies there or, [insert], pushed in, with what follows moved later. The playhead stays at the start of what was
     * pasted. The copies get their originals' grades ([onPasted]); a clip the paste cuts keeps its own on both pieces
     * (see SplitTails). One undo step.
     */
    fun pasteClips(atSec: Double, insert: Boolean) = scope.launch { editLock.withLock {
        val q0 = snapshot.sequence ?: return@withLock
        if (copied.isEmpty() || state.magnetic) return@withLock
        val fps = snapshot.fps.takeIf { it > 0.0 } ?: 25.0
        val at = Math.round(atSec.coerceAtLeast(0.0) * fps) / fps
        val before = (q0.video + q0.audio).flatMap { it.clips }.mapTo(HashSet()) { it.id }
        // (the engine pastes by the track's number: tracks deleted under it since the copy, that number is another track –
        // the paste would write over what lies there)
        if (copied.any { c -> (if (c.video) q0.video else q0.audio).getOrNull(c.track)?.let { it.id != c.trackId } == true }) {
            onMessage(Str.t(R.string.clipboard_tracks_changed)); return@withLock
        }
        var failed: String? = null
        val top = undoTop() ?: return@withLock
        // a track the clips came from is gone (deleted since the copy): made again. The engine takes the kind's last track
        // instead, and a paste of a clip from V2 wrote over the film on V1
        val addV = (copied.filter { it.video }.maxOfOrNull { it.track } ?: -1) + 1 - q0.video.size
        val addA = (copied.filter { !it.video }.maxOfOrNull { it.track } ?: -1) + 1 - q0.audio.size
        group(Str.t(if (insert) R.string.projectcontroller_undo_paste_insert else R.string.projectcontroller_undo_paste)) {
            if (addV > 0 || addA > 0) failed = engine.tryExec("sequence.addTracks", JSONObject().put("video", addV.coerceAtLeast(0)).put("audio", addA.coerceAtLeast(0))).complaint()
            if (failed == null) engine.tryExec("playhead.set", JSONObject().put("time", frameTicks(at))).onFailure { failed = it.message }
            if (failed == null) engine.tryExec(if (insert) "edit.pasteInsert" else "edit.paste", JSONObject()).onFailure { failed = it.message }
        }
        // the playhead stays where the paste was made: what was pasted lies from it and on to the right. The engine moves
        // its own playhead to the end of what it pasted; taken over, the pasted clip lay behind the playhead – in the
        // centred view out of sight to its left – as if it had been put in before the playhead. The engine's is put back
        if (failed != null) rollBackTo(top)
        engine.tryExec("playhead.set", JSONObject().put("time", frameTicks(at)))
        refresh()
        if (failed != null) { onMessage(friendly(failed)); return@withLock }
        val q = snapshot.sequence ?: return@withLock
        val map = ClipCopy.originals(copied, placed(q) { it.id !in before }, at)
        if (map.isNotEmpty()) onPasted(map)
    } }

    /**
     * Paste attributes: what [what] names of the copied clip's settings onto the clips [targets] (their linked sound
     * with them). The engine's part – position and size, opacity, volume, sound effects – in one step; the grade's part
     * (colour, picture effects) is the app's ([onAttributes]) and goes with that step. A copied clip's sound effects
     * take the place of the receiving clip's (pasted twice they would otherwise be there twice); a copied clip without
     * any leaves them as they are.
     */
    fun pasteAttributes(targets: Collection<Long>, what: PasteWhat) = pasteToSelection(targets.toList(), what)

    private fun pasteToSelection(targets: List<Long>, what: PasteWhat) = scope.launch { editLock.withLock {
        val q = snapshot.sequence ?: return@withLock
        if (copied.isEmpty() || targets.isEmpty() || !what.any) return@withLock
        val ids = JSONArray().apply { targets.forEach { put(it) } }
        val topBefore = snapshot.undoIds.lastOrNull()
        val engineTop = undoTop() ?: return@withLock
        // (all of it or none: a refused paste after the receiving clips' effects were taken away left them without any,
        // and the grade's part went on all the same – the alpha.14 review's R07)
        var failed: String? = null
        if (what.engine) group(Str.t(R.string.projectcontroller_undo_paste_attributes)) {
            val fx = what.soundFx && ClipCopy.sourceOf(copied, video = false)?.clip?.afx?.isNotEmpty() == true
            fun flags(effects: Boolean, on: Boolean) = JSONObject().put("clips", ids).put("motion", on && what.motion).put("opacity", on && what.opacity)
                .put("timeRemapping", false).put("volume", on && what.volume).put("channelVolume", false).put("panner", false).put("effects", effects)
            if (fx) engine.tryExec("edit.removeAttributes", flags(effects = true, on = false)).onFailure { failed = it.message.orEmpty() }
            if (failed == null) engine.tryExec("edit.pasteAttributes", flags(effects = fx, on = true).put("scaleTimes", true)).onFailure { failed = it.message.orEmpty() }
        }
        if (failed != null) {
            rollBackTo(engineTop)
            refresh()
            onMessage(friendly(failed))
            return@withLock
        }
        refresh()
        val step = snapshot.undoIds.lastOrNull()?.takeIf { it != topBefore }
        // the grade's part: onto the video clips among the targets (not titles: they have no grade)
        val video = q.video.flatMap { it.clips }.filter { it.id in targets && it.text == null }.map { it.id }
        if (what.grade && video.isNotEmpty()) onAttributes(ClipCopy.sourceOf(copied.filter { it.clip.text == null }, video = true)?.clip?.id, video, what, step)
    } }

    // ------------------------------------------------------------------ EditBackend

    /** The engine's name for timeline row [uiTrack] (V1, A2 …: the engine counts each kind from 1, as the rows are named). */
    private fun engineTrack(uiTrack: Int): String = state.tracks.getOrNull(uiTrack)?.name ?: state.tracks.last().name

    override fun addTrack(kind: TrackKind) {
        launchProjectEdit {
            val q = snapshot.sequence ?: return@launchProjectEdit
            // video on top of the others (what is above stays above), audio below them
            val p = if (kind == TrackKind.VIDEO) JSONObject().put("video", 1).put("audio", 0) else JSONObject().put("video", 0).put("audio", 1)
            if (kind == TrackKind.VIDEO && q.video.size >= se.gendut.klipp.MAX_VIDEO_TRACKS) return@launchProjectEdit
            if (kind == TrackKind.AUDIO && q.audio.size >= se.gendut.klipp.MAX_AUDIO_TRACKS) return@launchProjectEdit
            group(Str.t(R.string.projectcontroller_undo_add_track)) {
                engine.tryExec("sequence.addTracks", p).onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    override fun deleteTrack(row: Int) {
        val t = state.tracks.getOrNull(row) ?: return
        launchProjectEdit {
            val q = snapshot.sequence ?: return@launchProjectEdit
            // only an empty track, named by its id (the rows were read from this snapshot)
            val snap = (if (t.kind == TrackKind.VIDEO) q.video else q.audio).firstOrNull { it.id == t.id } ?: return@launchProjectEdit
            if (snap.clips.isNotEmpty() || snap.transitions.isNotEmpty()) return@launchProjectEdit
            val key = if (t.kind == TrackKind.VIDEO) "video" else "audio"
            group(Str.t(R.string.projectcontroller_undo_delete_track)) {
                engine.tryExec("sequence.deleteTracks", JSONObject().put(key, t.id)).onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    /** An engine command under the lock; the timeline is reread before the next edit gets the lock (never stale state). */
    private fun run(id: String, p: JSONObject) = launchProjectEdit {
        engine.tryExec(id, p).onFailure { onMessage(friendly(it.message)) }
        refresh()
    }

    // ------------------------------------------------------------------ frames
    // Clip times in the timeline are Float seconds: at 1:25 the error is ~1 µs. Without rounding, a clip
    // snapped to its neighbor's edge landed a microsecond off – and the engine kept the overlap as a "piece" with almost no
    // length. Everything that moves edges in the timeline is therefore sent in whole frames.

    /** Nearest whole frame to [sec], in ticks. */
    private fun frameTicks(sec: Double): Long = FrameTime.ticks(sec, snapshot.fps)

    /** The edges of every clip but [id] (s, as the engine reported them). */
    private fun edgesBut(all: List<ClipSnap>, id: Long): List<Double> = all.filter { it.id != id }.flatMap { listOf(it.start, it.start + it.duration) }

    /**
     * The tick for an edited edge at [sec]: exactly on another clip's edge when it lies within a millisecond of one
     * (the edge it was snapped to), else on the nearest frame. A clip from a phone often ends between two of the
     * project's frames: a title snapped to its end ended at the next frame, over the first frame of the next clip.
     */
    private fun editTicks(sec: Double, edges: List<Double>): Long {
        val e = edges.minByOrNull { abs(it - sec) }
        return if (e != null && abs(e - sec) < 1e-3) exactTicks(e) else frameTicks(sec)
    }

    /** Where a moved clip of [duration] s starts: its start or its end exactly on another clip's edge when snapped to one. */
    private fun moveTicks(start: Double, duration: Double?, edges: List<Double>): Long {
        val s = edges.minByOrNull { abs(it - start) }
        if (s != null && abs(s - start) < 1e-3) return exactTicks(s)
        if (duration != null) {
            val e = edges.minByOrNull { abs(it - (start + duration)) }
            if (e != null && abs(e - (start + duration)) < 1e-3) return exactTicks(e) - Math.round(duration * TICKS_PER_SECOND)
        }
        return frameTicks(start)
    }

    /** The engine's exact tick for a time it reported itself (seconds as f64 – round-trips exactly). */
    private fun exactTicks(sec: Double): Long = Math.round(sec * TICKS_PER_SECOND)

    private fun clipSnap(id: Long, from: Snapshot = snapshot): ClipSnap? = from.sequence?.let { it.video + it.audio }?.flatMap { it.clips }?.firstOrNull { it.id == id }

    /**
     * A timeline edit as one undo step, then removal of clips shorter than half a frame
     * (leftover overlaps from older versions or rounding – they show up as tiny "clips" and can't be seen).
     */
    private fun runEdit(id: String, p: JSONObject, label: String) = launchProjectEdit {
        group(label) {
            engine.tryExec(id, p).onFailure { onMessage(friendly(it.message)) }
            sweepSlivers()
        }
        refresh()
    }

    /** Read under editLock. A failed read cannot establish which clips were already short. */
    private suspend fun sliverSnapshot(): Snapshot? = try {
        engine.snapshot().takeIf { it.sequence != null }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun Snapshot.sliverIds(): Set<Long> {
        val q = sequence ?: return emptySet()
        val half = 0.5 / (fps.takeIf { it >= 1.0 } ?: 25.0)
        return (q.video + q.audio).asSequence().flatMap { it.clips }.filter { it.duration < half }.map { it.id }.toSet()
    }

    /** Explicit edit.clear targets expand to their linked partners. Never take a longer or protected clip along. */
    private suspend fun sweepSlivers(keep: Set<Long> = emptySet()): Int {
        val s = sliverSnapshot() ?: return 0
        val ids = s.sliverIds() - keep
        if (ids.isEmpty()) return 0
        val safe = if (s.linkedSelection) {
            val q = s.sequence ?: return 0
            val clips = (q.video + q.audio).flatMap { it.clips }
            val blocked = clips.asSequence().filter { it.id !in ids }.mapNotNull { it.link }.toSet()
            clips.filter { it.id in ids && it.link !in blocked }.map { it.id }
        } else ids
        if (safe.isEmpty()) return 0
        engine.tryExec("edit.clear", JSONObject().put("clips", JSONArray(safe)))
        return safe.size
    }

    /** One undo step from several engine calls. The caller holds [editLock]; the group is closed even on cancellation. */
    private suspend inline fun <T> group(label: String, on: Boolean = true, block: () -> T): T {
        if (on) engine.tryExec("klipp.beginGroup", JSONObject())
        try {
            return block()
        } finally {
            if (on) withContext(NonCancellable) { engine.tryExec("klipp.endGroup", JSONObject().put("label", label)) }
        }
    }

    /**
     * Simple mode's ducking switch: the ducking ([on]) or its removal on every sound track in [tracks] as one undo step,
     * with the edit lock held from the group's start to its end. Each track was locked on its own inside a group opened
     * outside the lock: an edit waiting for the lock (a sound tapped in the same sheet, an Undo, the bridge's edits) got
     * in between two tracks and became part of the step – an Undo there undid the first track's ducking – and an
     * autosave there wrote a project with only some tracks ducked. Runs in the controller's scope: tapping a sound
     * closes the sheet, and the sheet's own scope stopped the run halfway. Says how it went, then [done] (main thread).
     */
    fun simpleDucking(tracks: List<Int>, on: Boolean, done: () -> Unit) {
        val target = snapshotProject to snapshotEpoch
        scope.launch {
            try {
                var kept = 0
                val result = duckBatch(target, on) { bases ->
                    var count = 0
                    var warning: Throwable? = null
                    for (t in tracks.distinct()) {
                        val track = if (on) autoDuckLocked(t, -12.0, true, bases) { kept += it }
                            else removeDuckingLocked(t, true, bases)
                        track.onSuccess { count += it }.onFailure { warning = it }
                    }
                    warning?.let { Result.failure(it) } ?: Result.success(count)
                }
                onMessage(result.fold({ se.gendut.klipp.SimpleSounds.duckMessage(on, it, kept) }, { it.message ?: Str.t(R.string.projectcontroller_generic_failed) }))
            } finally {
                done()
            }
        }
    }

    private fun friendly(m: String?): String = when {
        m == null -> Str.t(R.string.projectcontroller_generic_failed)
        syncBlocked(m) -> Str.t(R.string.projectcontroller_sync_lock_blocks_ripple)
        m.contains("locked", true) -> Str.t(R.string.projectcontroller_track_locked)
        else -> m
    }

    override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) {
        val mv = JSONObject().put("clip", clip.id).put("track", engineTrack(track)).put("time", frameTicks(start.toDouble()))
        runEdit("timeline.move", JSONObject().put("moves", JSONArray().put(mv)).put("insert", insert), Str.t(R.string.projectcontroller_undo_move))
    }

    override fun trim(old: Clip, updated: Clip, ripple: Boolean) {
        val c = clipSnap(old.id)
        val plan = TrimPlan.of(c, updated.srcIn - old.srcIn, (updated.length - old.length).toDouble(), snapshot.fps) {
            c?.let { MediaProbe.length(uriOf(it.item), snapshot.media.firstOrNull { m -> m.id == it.item }?.duration) }
        }
        val p = JSONObject().put("clip", old.id).put("mode", if (ripple) "ripple" else "regular")
            .put("edge", if (plan.startEdge) "in" else "out").put("delta", plan.delta)
        // a ripple trim on tracks: the captions after the clip go along, in the same step (the magnetic timeline's own
        // edits move them themselves)
        if (ripple && !state.magnetic && c != null) {
            launchProjectEdit {
                // (the clip as it is now: an edit queued before this one – a second quick trim – has moved its end since
                // the call, and the captions were moved from the end it had before that)
                val now = runCatching { clipSnap(old.id, engine.snapshot()) }.getOrNull() ?: c
                val top = undoTop() ?: return@launchProjectEdit
                var failed: String? = null
                group(Str.t(R.string.projectcontroller_undo_trim)) {
                    failed = engine.tryExec("timeline.trim", p).complaint() ?: rippleCaptions(old.id, now.start, now.start + now.duration, if (plan.startEdge) Ripple.START else Ripple.END)
                    if (failed == null) sweepSlivers()
                }
                failed?.let { rollBackTo(top); onMessage(friendly(it)) }
                refresh()
            }
            return
        }
        runEdit("timeline.trim", p, Str.t(R.string.projectcontroller_undo_trim))
    }

    /**
     * After a ripple edit on tracks that moved the end of clip [id] from [oldEnd] (s): the captions from there on move by
     * as much – they are sync-locked as the engine's ripple delete has them (it moved them, a ripple trim or a speed
     * change didn't, so the captions fell out of step with the speech after the clip). The caller holds [editLock].
     *
     * A clip made shorter: a caption still shown at its new end ends where the next one now begins. What becomes of the
     * clip's own captions ([from]–[oldEnd]) goes by [how] it changed ([Ripple]). Returns the engine's complaint, or null.
     */
    private suspend fun rippleCaptions(id: Long, from: Double, oldEnd: Double, how: Ripple): String? {
        val q = engine.snapshot().sequence ?: return null
        val c = (q.video + q.audio).flatMap { it.clips }.firstOrNull { it.id == id } ?: return null
        val fps = snapshot.fps.takeIf { it > 0.0 } ?: return null
        val a = Math.round(from * fps); val e0 = Math.round(oldEnd * fps); val e1 = Math.round((c.start + c.duration) * fps)
        // (the captions are the film's words: the first tracks' clip, not a picture or a sound laid over it)
        val words = listOfNotNull(q.video.firstOrNull(), q.audio.firstOrNull()).any { t -> t.clips.any { it.id == id } }
        val caps = captionFrames()
        val r = CaptionTimes.ripple(caps, a, e0, e1, how.takeIf { words || it != Ripple.START } ?: Ripple.END)
        return placeCaptions(caps, r.first, r.second)
    }

    /** Clips created by a new edit (the color page forgets an old grade on the same id). */
    var onNewClips: (List<Long>) -> Unit = {}

    /** After a split: (old clip, new clips) – the color page lets the pieces keep their grade. */
    var onSplit: (Long, List<Long>) -> Unit = { _, _ -> }

    override fun split(id: Long, at: Float) {
        launchProjectEdit {
            val t = frameTicks(at.toDouble())
            val cut = engine.tryExec("timeline.razor", JSONObject().put("time", t).put("clip", id))
                .onFailure { onMessage(friendly(it.message)) }
            refreshAfterEdit(razorAt = if (cut.isSuccess) t / TICKS_PER_SECOND.toDouble() else null)
        }
    }

    override fun freezeFrame(id: Long, at: Float, seconds: Float) {
        launchProjectEdit {
            val before = (snapshot.sequence?.let { q -> q.video + q.audio }?.flatMap { it.clips }?.map { it.id } ?: emptyList()).toSet()
            // magnetic: what follows the freeze frame on the storyline moves on with what hangs on it
            val pre = if (state.magnetic) magNow() else null
            // (the storyline's growth: the end of the clip's own track – the sequence's end can be a connected clip's)
            fun trackEnd(q: SequenceSnap?): Double = q?.let { (it.video + it.audio).firstOrNull { t -> t.clips.any { c -> c.id == id } } }
                ?.clips?.maxOfOrNull { it.start + it.duration } ?: 0.0
            val q0 = engine.snapshot().sequence
            val track = q0?.let { (it.video + it.audio).firstOrNull { t -> t.clips.any { c -> c.id == id } }?.id }
            val len0 = trackEnd(q0)
            val top = undoTop() ?: return@launchProjectEdit
            var failed: String? = null
            group(Str.t(R.string.app_freeze), on = pre != null) {
                engine.tryExec("clip.insertFrameHoldSegment", JSONObject().put("clip", id).put("time", frameTicks(at.toDouble())).put("seconds", seconds.toDouble()))
                    .onFailure { onMessage(Str.t(R.string.projectcontroller_freeze_failed, friendly(it.message))) }
                    // the freeze frame is the clip's (its grade and the rest go to it as to a piece of the clip)
                    .onSuccess { r -> r.optLong("clip", -1L).takeIf { it >= 0 }?.let { seg -> pendingTails[seg] = id } }
                if (pre != null && pre.isPrimary(id)) {
                    // the engine also cuts the clips on the other (sync-locked) tracks at the freeze frame: on the magnetic
                    // timeline the connected clips are not cut – the pieces it made go, and the plan puts each back whole
                    val storyTracks = q0?.let { q -> (q.video + q.audio).filter { t -> t.clips.any { it.id in pre.primary } }.map { it.id } }.orEmpty().toSet()
                    val cutOff = engine.snapshot().sequence?.let { q -> (q.video + q.audio).filter { it.id !in storyTracks }.flatMap { it.clips } }.orEmpty()
                        .map { it.id }.filter { it !in before }
                    if (cutOff.isNotEmpty()) failed = engine.tryExec("edit.clear", JSONObject().put("clips", JSONArray(cutOff))).complaint()
                    if (failed != null) return@group
                    val q1 = engine.snapshot().sequence
                    val end1 = q1?.let { (it.video + it.audio).firstOrNull { t -> t.id == track } }?.clips?.maxOfOrNull { it.start + it.duration } ?: len0
                    val grown = end1 - len0
                    followStoryline(pre.openAt(at, grown.toFloat()), pre.primary)?.let { failed = it }
                }
            }
            failed?.let { rollBackTo(top); pendingTails.clear(); onMessage(friendly(it)) }
            // the freeze frame (pendingTails) and the clip's second half get the clip's grade, as a split's pieces do; the
            // pieces the insert cut off the clips on other tracks keep theirs (SplitTails) – every new clip was given the
            // frozen clip's, over the right one
            refresh()
            // (a refresh that found nothing new leaves no entry for a later edit, whose clips may reuse the id)
            pendingTails.clear()
        }
    }

    override fun setReverse(ids: List<Long>, reverse: Boolean) {
        val frozen = ids.toList()
        launchProjectEdit {
            val all = snapshot.sequence?.let { q -> q.video + q.audio }?.flatMap { it.clips }.orEmpty()
            group(Str.t(R.string.projectcontroller_undo_reverse)) {
                // the engine sets the speed at the same time: the clip's own speed is kept (linked audio follows in the engine)
                for (id in frozen) {
                    val c = all.firstOrNull { it.id == id } ?: continue
                    engine.tryExec("clip.speedDuration", JSONObject().put("clips", JSONArray().put(id)).put("speed", kotlin.math.abs(c.speed) * 100.0).put("reverse", reverse))
                        .onFailure { onMessage(friendly(it.message)) }
                }
            }
            refresh()
        }
    }

    override fun setGrouped(ids: List<Long>, grouped: Boolean) {
        editSelection(ids, linked = true, if (grouped) "clip.group" else "clip.ungroup",
            if (grouped) R.string.projectcontroller_undo_group else R.string.projectcontroller_undo_ungroup)
    }

    /** These commands act on the engine selection. Never continue with a previous selection after a failed select. */
    private fun editSelection(ids: List<Long>, linked: Boolean, command: String, label: Int) {
        if (ids.isEmpty()) return
        val selection = JSONObject().put("clips", JSONArray(ids)).put("linked", linked)
        launchProjectEdit {
            group(Str.t(label)) {
                engine.tryExec("timeline.select", selection).onFailure {
                    onMessage(friendly(it.message))
                    return@group
                }
                engine.tryExec(command, JSONObject()).onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    override fun syncByAudio(ids: List<Long>) {
        val selected = ids.toList()
        if (selected.size < 2) return
        launchProjectEdit {
            val before = engine.snapshot().sequence
            val top = undoTop() ?: return@launchProjectEdit
            engine.tryExec("clip.synchronize", JSONObject().put("method", "audio").put("clips", JSONArray().apply { selected.forEach { put(it) } }))
                .onSuccess { r ->
                    fun names(key: String) = r.optJSONArray(key)?.let { a -> (0 until a.length()).joinToString(", ") { "”${a.optString(it)}”" } }.orEmpty()
                    // (sounds without a sure match: the engine left everything where it was)
                    val unsure = names("unreliable")
                    if (unsure.isNotEmpty()) { onMessage(Str.t(R.string.projectcontroller_sync_unsure, unsure)); return@onSuccess }
                    // (nor does it match clips that play backwards, or put one over another clip)
                    val reversed = names("reversed")
                    if (reversed.isNotEmpty()) { onMessage(Str.t(R.string.projectcontroller_sync_reversed, reversed)); return@onSuccess }
                    r.optJSONArray("covers")?.optString(0)?.takeIf { it.isNotEmpty() }?.let { onMessage(Str.t(R.string.projectcontroller_sync_would_cover, it)); return@onSuccess }
                    // (a second look: two parts of one take on the same track – the first was once gone without a word)
                    val hit = SyncDamage.first(before, engine.snapshot().sequence, snapshot.fps)
                    if (hit != null) { rollBackTo(top); onMessage(Str.t(R.string.projectcontroller_sync_would_cover, hit)); return@onSuccess }
                    val n = r.optInt("moved")
                    val done = if (n > 0) Str.p(R.plurals.projectcontroller_synced, n, n) else Str.t(R.string.projectcontroller_sync_nothing)
                    val shorter = names("trimmed")
                    onMessage(if (shorter.isEmpty()) done else done + ". " + Str.t(R.string.projectcontroller_sync_trimmed, shorter)) }
                .onFailure { onMessage(Str.t(R.string.projectcontroller_sync_failed, friendly(it.message))) }
            refresh()
        }
    }

    override fun remove(id: Long, ripple: Boolean) { delete(listOf(id), ripple) }

    /**
     * Delete clips. A ripple that a sync-locked track blocks (the sound of a clip whose picture stays – a file's second
     * audio stream, say – has its picture "in the way") deletes them anyway and leaves the gap: refusing left the clips
     * where they were. Only when something after them on their tracks stays put (a gap that would have closed) is
     * there a word about it – the sound of a picture that stays leaves just silence under the picture.
     */
    private fun delete(ids: List<Long>, ripple: Boolean) = launchProjectEdit {
        deleteLocked(ids, ripple)?.let { onMessage(friendly(it.message)) }
        refresh()
    }

    /** [delete]'s edit, under the caller's lock: what the engine refused, or null. */
    private suspend fun deleteLocked(ids: List<Long>, ripple: Boolean): Throwable? {
        val p = JSONObject().put("clips", JSONArray().apply { ids.forEach { put(it) } })
        if (!ripple) return engine.tryExec("edit.clear", p).exceptionOrNull()
        val e = engine.tryExec("edit.rippleDelete", p).exceptionOrNull() ?: return null
        if (!syncBlocked(e.message)) return e
        val q = snapshot.sequence
        val holeLeft = q != null && (q.video + q.audio).any { t ->
            val gone = t.clips.filter { it.id in ids }
            gone.isNotEmpty() && t.clips.any { c -> c.id !in ids && gone.any { g -> c.start >= g.start + g.duration - 1e-3 } }
        }
        engine.tryExec("edit.clear", p).exceptionOrNull()?.let { return it }
        if (holeLeft) onMessage(Str.t(R.string.projectcontroller_gap_left_sync))
        return null
    }

    /** A readable empty stack is different from a failed read. Never start a
     * multi-step edit without a known point to return to. */
    private data class UndoPoint(val id: Long?)

    private suspend fun undoTop(): UndoPoint? {
        repeat(2) { attempt ->
            try {
                return UndoPoint(engine.snapshot().undoIds.lastOrNull())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt == 1) onMessage(Str.t(R.string.projectcontroller_read_project_failed, e.message.orEmpty()))
            }
        }
        return null
    }

    /** Undo only a step known to have appeared since [top]. */
    private suspend fun rollBackTo(top: UndoPoint?) {
        if (top == null) return
        val now = undoTop() ?: return
        if (now.id == null || now == top) return
        if (engine.tryExec("edit.undo", JSONObject()).isSuccess) engine.tryExec("klipp.clearRedo", JSONObject())
    }

    /**
     * Clips and captions deleted together, as one undo step and all or nothing: a part the engine refuses takes the
     * other back.
     */
    override fun removeWithCaptions(ids: List<Long>, captions: List<Long>, ripple: Boolean) {
        launchProjectEdit {
            val top = undoTop() ?: return@launchProjectEdit
            var failed: Throwable? = null
            group(Str.t(R.string.magnetic_undo_delete)) {
                failed = engine.tryExec("captions.delete", JSONObject().put("captions", JSONArray().apply { captions.forEach { put(it) } })).exceptionOrNull()
                if (failed == null) failed = deleteLocked(ids, ripple)
            }
            failed?.let { rollBackTo(top); onMessage(friendly(it.message)) }
            refresh()
        }
    }

    private fun syncBlocked(m: String?) = m != null && m.contains("sync", true) && m.contains("lock", true)

    override fun moveMany(moves: List<Triple<Clip, Float, Int>>, insert: Boolean) {
        val arr = JSONArray()
        for ((c, start, track) in moves) arr.put(JSONObject().put("clip", c.id).put("track", engineTrack(track)).put("time", frameTicks(start.toDouble())))
        // the list already contains the partners – the engine must not add them again
        runEdit("timeline.move", JSONObject().put("moves", arr).put("insert", insert).put("linked", false), Str.t(R.string.projectcontroller_undo_move))
    }

    override fun moveGroup(moves: List<Triple<Clip, Float, Int>>, insert: Boolean, captions: List<Long>, dt: Float) {
        val f = frames(dt)
        launchProjectEdit {
            // all of the group or none of it: the captions moved even when the engine refused the clips' move (and the
            // clips stayed moved when the captions' was refused) – text out of step with its picture
            val top = undoTop() ?: return@launchProjectEdit
            var failed: Throwable? = null
            group(Str.t(R.string.projectcontroller_undo_move)) {
                val caps = if (insert && moves.isNotEmpty() && captions.isNotEmpty()) captionFrames() else null
                // (where the lead clip was: its start is sent rounded to a frame on its own, so a drag of n and a half
                // frames moved the clips by n and the captions by round(dt · fps) = n + 1 – text a frame from its picture)
                val leadFrom = if (moves.isNotEmpty() && captions.isNotEmpty()) runCatching { clipSnap(moves.first().first.id, engine.snapshot())?.start }.getOrNull() else null
                if (moves.isNotEmpty()) {
                    val arr = JSONArray()
                    for ((c, start, track) in moves) arr.put(JSONObject().put("clip", c.id).put("track", engineTrack(track)).put("time", frameTicks(start.toDouble())))
                    failed = engine.tryExec("timeline.move", JSONObject().put("moves", arr).put("insert", insert).put("linked", false)).exceptionOrNull()
                }
                if (failed == null && caps != null) {
                    // (an insert has moved the captions after it already, the group's own among them: each of those is
                    // put where the group went, not moved once more on top of that)
                    val lead = moves.first().first
                    val by = clipSnap(lead.id, engine.snapshot())?.let { Math.round((it.start - (leadFrom ?: lead.start.toDouble())) * snapshot.fps) } ?: f
                    placeCaptions(captionFrames(), caps.filter { it.id in captions }.associate { it.id to (it.start + by to it.end + by) })?.let { failed = IllegalStateException(it) }
                } else if (failed == null && captions.isNotEmpty()) {
                    val by = leadFrom?.let { from -> clipSnap(moves.first().first.id, engine.snapshot())?.let { Math.round((it.start - from) * snapshot.fps) } } ?: f
                    if (by != 0L) failed = engine.tryExec("captions.move", JSONObject().put("captions", JSONArray().apply { captions.forEach { put(it) } }).put("deltaFrames", by)).exceptionOrNull()
                }
                if (failed == null) sweepSlivers()
            }
            failed?.let { rollBackTo(top); onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun deleteCaptions(ids: List<Long>) {
        if (ids.isEmpty()) return
        launchProjectEdit {
            engine.tryExec("captions.delete", JSONObject().put("captions", JSONArray().apply { ids.forEach { put(it) } })).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun removeMany(ids: List<Long>, ripple: Boolean) { delete(ids, ripple) }

    override fun razorTracks(at: Float, tracks: List<Int>) {
        scope.launch {
            editLock.withLock {
                // The timeline before the cut, the refresh and the pieces' origins all under the lock, as in [split]: read
                // at the call, a second quick cut took the first cut's tails for its own – a tail of the clip cut first
                // was given the grade of the clip cut second – and the first cut's refresh outside the lock could see
                // the second's pieces and hand them the wrong clip's grade.
                val q0 = runCatching { engine.snapshot() }.getOrNull()?.sequence
                val before = (q0?.let { it.video + it.audio }?.flatMap { it.clips }?.map { it.id } ?: emptyList()).toSet()
                val t = frameTicks(at.toDouble())
                val sec = t / TICKS_PER_SECOND.toDouble()
                var cuts = 0
                var err: Throwable? = null
                group(Str.t(R.string.projectcontroller_undo_razor)) {
                    for (tr in tracks) engine.tryExec("timeline.razor", JSONObject().put("time", t).put("track", engineTrack(tr)))
                        .onSuccess { cuts++ }.onFailure { err = it }
                    if (cuts > 0 && q0 != null) relinkTails(q0, before, sec)
                }
                if (cuts == 0) err?.let { onMessage(friendly(it.message)) }
                refreshAfterEdit(razorAt = if (cuts > 0) sec else null)
            }
        }
    }

    /**
     * A razor per track leaves the tails of a linked pair (picture and sound) in separate link groups: the tails that
     * were cut from one link group are linked again, like the heads.
     */
    private suspend fun relinkTails(old: SequenceSnap, before: Set<Long>, at: Double) {
        val now = runCatching { engine.snapshot() }.getOrNull()?.sequence ?: return
        val oldCut = (old.video + old.audio).flatMap { tr -> tr.clips.filter { it.start < at && it.start + it.duration > at }.map { tr.id to it } }
        val tails = (now.video + now.audio).flatMap { tr -> tr.clips.filter { it.id !in before }.map { tr.id to it } }
        val groups = tails.mapNotNull { (track, c) ->
            val from = oldCut.firstOrNull { (t, o) -> t == track && abs(o.start + o.duration - (c.start + c.duration)) < 1e-3 }?.second
            from?.link?.let { it to c.id }
        }.groupBy({ it.first }, { it.second })
        for (ids in groups.values) {
            if (ids.size < 2) continue
            val p = JSONObject().put("clips", JSONArray(ids))
            // (the command toggles: if it unlinked, once more)
            val r = engine.tryExec("clip.link", p).getOrNull() ?: continue
            if (r.has("linked") && !r.optBoolean("linked")) engine.tryExec("clip.link", p)
        }
    }

    override fun slip(clip: Clip, dSrc: Float) {
        run("timeline.slip", JSONObject().put("clip", clip.id).put("delta", frameTicks(dSrc.toDouble())))
    }

    override fun roll(left: Clip, right: Clip, dt: Float) {
        // the cut where it is when the roll's turn comes: read at the call, a second quick roll of a cut off the frame grid
        // used the cut the first roll had already moved onto the grid, and the engine's relative delta left it off the grid
        launchProjectEdit {
            val cut = runCatching { clipSnap(right.id, engine.snapshot()) }.getOrNull()?.start
            val delta = if (cut != null) frameTicks(cut + dt) - exactTicks(cut) else frameTicks(dt.toDouble())
            group(Str.t(R.string.projectcontroller_undo_roll)) {
                engine.tryExec("timeline.roll", JSONObject().put("left", left.id).put("right", right.id).put("delta", delta)).onFailure { onMessage(friendly(it.message)) }
                sweepSlivers()
            }
            refresh()
        }
    }

    override fun setTrackFlag(track: Int, flag: String, on: Boolean) {
        run("timeline.setTrack", JSONObject().put("track", engineTrack(track)).put(flag, on))
    }

    override fun toggleEnabled(ids: List<Long>) {
        // A linked partner may be locked. Toggle only the clips the user named.
        editSelection(ids, linked = false, "clip.enable", R.string.projectcontroller_undo_enable)
    }

    override fun setLabel(ids: List<Long>, label: se.gendut.klipp.ClipLabel?) {
        if (ids.isEmpty()) return
        runEdit("klipp.setLabel", JSONObject().put("clips", JSONArray().apply { ids.forEach { put(it) } }).put("label", label?.engine ?: JSONObject.NULL),
            Str.t(R.string.projectcontroller_undo_label))
    }

    // ------------------------------------------------------------------ magnetic timeline

    override fun magnetic(label: String, plan: (se.gendut.klipp.MagTimeline) -> se.gendut.klipp.MPlan?) {
        launchProjectEdit { runMagnetic(label, { emptyList() }) { m, _ -> plan(m) }; refresh() }
    }

    override fun magnetic(label: String, side: Pair<se.gendut.klipp.MagSide, se.gendut.klipp.MagSide>, plan: (se.gendut.klipp.MagTimeline) -> se.gendut.klipp.MPlan?) {
        launchProjectEdit {
            val top = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
            val done = runMagnetic(label, { emptyList() }) { m, _ -> plan(m) }
            val now = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
            // what this edit pinned, undone and redone with its step – tied before the step is shown (an Undo right after
            // took the move back and left the pin); no step made: only what it pinned goes (another edit's pins stay)
            val pinned = side.second.disconnected - side.first.disconnected
            val unpin = { state.magSide = state.magSide.copy(disconnected = state.magSide.disconnected - pinned); requestSave() }
            val pin = { state.magSide = state.magSide.copy(disconnected = state.magSide.disconnected + pinned); requestSave() }
            if (done && now != null && now != top) state.linkToStep(now, unpin, pin) else unpin()
            refresh()
        }
    }

    /** The transitions between clips of [s] (for the magnetic model: connected clips joined by one move together). */
    private fun transitionsOf(s: Snapshot): List<se.gendut.klipp.UiTransition> = s.sequence?.let { q -> q.video + q.audio }.orEmpty()
        .flatMap { t -> t.transitions.map { x -> se.gendut.klipp.UiTransition(x.id, 0, x.start.toFloat(), x.end.toFloat(), from = x.from, to = x.to) } }

    /**
     * A magnetic edit under the lock, as one undo step: [place] first puts new clips on the timeline (their V1 clips'
     * ids go to [plan]), then the plan is made from the engine's timeline and carried out. A step the engine refuses
     * takes the whole edit back. True if something changed. The caller holds [editLock] and refreshes afterwards.
     */
    private suspend fun runMagnetic(
        label: String,
        place: suspend () -> List<Long>,
        plan: (se.gendut.klipp.MagTimeline, List<Long>) -> se.gendut.klipp.MPlan?,
    ): Boolean {
        val top = undoTop() ?: return false
        var err: String? = null
        var any = false
        group(label) {
            val placed = place()
            any = placed.isNotEmpty()
            val snap = engine.snapshot()
            val rows = rowsOf(snap)
            val mt = se.gendut.klipp.magTimelineOf(toUi(snap, rows), rows, transitionsOf(snap), state.magSide, captionsOf(snap))
            val p = plan(mt, placed)
            if (p != null) {
                any = true
                err = try { carryOut(p) } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: Str.t(R.string.projectcontroller_edit_failed) }
            }
        }
        val failed = err
        if (failed != null) {
            // half an edit is worse than none: back to before it (only if the group made a step)
            rollBackTo(top)
            se.gendut.klipp.CrashReport.note("magnetic edit failed: $failed")
            onMessage(friendly(failed))
            return false
        }
        return any
    }

    /** The captions of [s] (shown and hidden): they hang on the storyline as connected clips do. */
    private fun captionsOf(s: Snapshot): List<se.gendut.klipp.UiCaption> = s.sequence?.let { q ->
        (q.captions + q.hiddenCaptions).map { se.gendut.klipp.UiCaption(it.id, it.start.toFloat(), it.end.toFloat(), it.text, it.track) }
    }.orEmpty()

    /**
     * Transitions between two clips that the edit's steps dropped (one of the clips moved for a moment, or for good)
     * while the clips still meet: put back, at the same place on the cut and as long as before.
     */
    private suspend fun restoreTransitions(before: SequenceSnap) {
        val now = engine.snapshot().sequence ?: return
        val half = 0.5 / snapshot.fps.coerceAtLeast(1.0)
        // (put back where the two clips still meet, but the engine refused it – too little footage past the edit point now)
        var incomplete = false
        var lost = 0
        for ((audio, tracks) in listOf(false to before.video, true to before.audio)) for (t in tracks) for (x in t.transitions) {
            when (restoreTransition(x, t, audio, now, half)) {
                TransitionRestore.LOST -> lost++
                TransitionRestore.INCOMPLETE -> incomplete = true
                TransitionRestore.NOTHING_TO_SAY -> {}
            }
        }
        when {
            incomplete -> onMessage(Str.t(R.string.magnetic_transition_restore_incomplete))
            lost > 0 -> onMessage(Str.t(R.string.magnetic_transition_not_kept))
        }
    }

    /** How one transition of [restoreTransitions] went. */
    private enum class TransitionRestore { NOTHING_TO_SAY, LOST, INCOMPLETE }

    /** [x] of track [t] (as it was before the edit) put back on the cut in [now], if its two clips still meet without one. */
    private suspend fun restoreTransition(x: TransitionSnap, t: TrackSnap, audio: Boolean, now: SequenceSnap, half: Double): TransitionRestore {
        val from = x.from ?: return TransitionRestore.NOTHING_TO_SAY
        val to = x.to ?: return TransitionRestore.NOTHING_TO_SAY
        if (!cutWantsTransition(if (audio) now.audio else now.video, from, to, half)) return TransitionRestore.NOTHING_TO_SAY
        val cutBefore = t.clips.firstOrNull { it.id == to }?.start ?: return TransitionRestore.NOTHING_TO_SAY
        if (!audio) closeSliver(to, true)
        val frames = Math.round(x.duration * snapshot.fps).toInt().coerceAtLeast(1)
        val ok = engine.tryExec(if (audio) "sequence.applyAudioTransition" else "sequence.applyVideoTransition",
            JSONObject().put("clip", to).put("effect", x.effect).put("frames", frames).put("edge", "in").put("reverse", x.reverse)).isSuccess
        if (!ok) { se.gendut.klipp.CrashReport.note("magnetic: transition $from|$to not put back"); return TransitionRestore.LOST }
        return placeRestoredTransition(x, audio, from, to, cutBefore, half)
    }

    /** The two clips are on one track, still meet, and have no transition between them. */
    private fun cutWantsTransition(nowTracks: List<TrackSnap>, from: Long, to: Long, half: Double): Boolean {
        val tr = nowTracks.firstOrNull { nt -> nt.clips.any { it.id == from } && nt.clips.any { it.id == to } } ?: return false
        if (tr.transitions.any { it.from == from && it.to == to }) return false
        val l = tr.clips.first { it.id == from }
        val r = tr.clips.first { it.id == to }
        return !(abs(l.start + l.duration - r.start) > half)
    }

    /** The transition just applied, given the place on the cut and the length [x] had. */
    private suspend fun placeRestoredTransition(
        x: TransitionSnap, audio: Boolean, from: Long, to: Long, cutBefore: Double, half: Double,
    ): TransitionRestore {
        // Closing a sliver can move the cut. Read the transition and both clips from the same revision.
        val restored = engine.snapshot().sequence?.let { if (audio) it.audio else it.video }
            ?.firstOrNull { track -> track.transitions.any { it.from == from && it.to == to } }
        val back = restored?.transitions?.firstOrNull { it.from == from && it.to == to }
        val cutNow = restored?.clips?.firstOrNull { it.id == to }?.start
        if (back == null || cutNow == null) return TransitionRestore.INCOMPLETE
        val start = cutNow + (x.start - cutBefore)
        if (!(abs(back.start - start) > 1e-4 || abs(back.duration - x.duration) > 1e-4)) return TransitionRestore.NOTHING_TO_SAY
        val at = secToTicks(start)
        val length = secToTicks(x.duration)
        val placed = engine.tryExec("sequence.setTransition", JSONObject().put("transition", back.id)
            .put("start", at).put("duration", length)).getOrNull()
        // FilmCraft returns the actual span in ticks. Older bridges only acknowledged the edit.
        val tolerance = secToTicks(half)
        val off = placed == null || abs(placed.optLong("start", at) - at) > tolerance ||
            abs(placed.optLong("duration", length) - length) > tolerance
        return if (off) TransitionRestore.INCOMPLETE else TransitionRestore.NOTHING_TO_SAY
    }

    /** The captions the plan moves or takes away. Returns the engine's complaint, or null. */
    private suspend fun moveCaptions(p: se.gendut.klipp.MPlan): String? {
        if (p.captionsRemoved.isEmpty() && p.captionShift.isEmpty()) return null
        val caps = captionFrames()
        val gone = caps.map { it.id }.filter { it in p.captionsRemoved }
        if (gone.isNotEmpty()) engine.tryExec("captions.delete", JSONObject().put("captions", JSONArray(gone))).complaint()?.let { return it }
        return placeCaptions(caps.filter { it.id !in p.captionsRemoved }, caps.filter { it.id !in p.captionsRemoved }.mapNotNull { c -> p.captionShift[c.id]?.let { d -> frames(d) }?.takeIf { it != 0L }?.let { c.id to (c.start + it to c.end + it) } }.toMap(), p.captionsCut)
    }

    /** The timeline's captions, shown and hidden, in whole frames as the engine has them now – not those on locked tracks. */
    private suspend fun captionFrames(): List<CaptionTimes.Cap> {
        val q = engine.snapshot().sequence ?: return emptyList()
        val fps = snapshot.fps.takeIf { it > 0.0 } ?: return emptyList()
        val locked = q.captionTracks.filter { it.locked }.mapTo(HashSet()) { it.id }
        return (q.captions + q.hiddenCaptions).filter { it.track !in locked }.map { c -> Math.round(c.start * fps).let { s -> CaptionTimes.Cap(c.id, c.track, s, Math.round(c.end * fps).coerceAtLeast(s + 1)) } }
    }

    /**
     * Captions put at the times [want] (frames), the others where they are ([CaptionTimes]; [cut]: those that give way).
     * Returns the engine's complaint, or null – the caller takes the edit back: captions left halfway are out of step with
     * the film, or parked after its end.
     */
    private suspend fun placeCaptions(all: List<CaptionTimes.Cap>, want: Map<Long, Pair<Long, Long>>, cut: Set<Long> = emptySet()): String? {
        if (want.isEmpty()) return null
        val fit = CaptionTimes.fit(all, want, cut) ?: return Str.t(R.string.projectcontroller_captions_no_room)
        if (fit.gone.isNotEmpty()) engine.tryExec("captions.delete", JSONObject().put("captions", JSONArray(fit.gone.toList()))).complaint()?.let { return it }
        // Each caption to its place by its times: the engine's move stops a caption at its neighbour on the track, so
        // captions changing order (one going on past another going back – a clip moved back before the clips after a
        // freeze frame) stayed where they were. First all of them out of the way, past the film's end and every
        // caption, then each to its place: none meets one still to go.
        val fps = Math.round(snapshot.fps).coerceAtLeast(1L)
        var at = maxOf(all.maxOf { it.end }, fit.times.values.maxOfOrNull { it.second } ?: 0L, Math.round((snapshot.sequence?.duration ?: 0.0) * snapshot.fps)) + 100 * fps
        suspend fun put(id: Long, s: Long, e: Long) = engine.tryExec("captions.setTimes", JSONObject().put("caption", id).put("startFrame", s).put("endFrame", e)).complaint()
        for ((id, t) in fit.times) { put(id, at, at + t.second - t.first)?.let { return it }; at += t.second - t.first + fps }
        for ((id, t) in fit.times) put(id, t.first, t.second)?.let { return it }
        return null
    }

    /** The engine's name of the lane ([video], [level]): V1, A2 … */
    private fun laneName(video: Boolean, level: Int) = (if (video) "V" else "A") + (level + 1)

    private fun Result<JSONObject>.complaint(): String? = exceptionOrNull()?.let { it.message ?: Str.t(R.string.projectcontroller_edit_failed) }

    /**
     * Carry out a magnetic plan (inside the edit's undo group): the tracks it needs, the cuts (pieces), what goes, then
     * the shorter edges, one move of everything that changes place and the longer edges (see [se.gendut.klipp.magSteps]).
     * Returns the engine's complaint, or null.
     */
    private suspend fun carryOut(p: se.gendut.klipp.MPlan): String? {
        val q0 = engine.snapshot().sequence ?: return null
        carryOutClips(p, q0)?.let { return it }
        restoreTransitions(q0)
        carryTransitions(p)
        return moveCaptions(p)
    }

    /**
     * The selected transitions that go with the dragged clips (see [se.gendut.klipp.carryTargets]): put on the dragged
     * clips' new cuts, as long as before and at the same place on the cut. One with too little footage there for it is
     * left out and said. The selection then holds them (and those [restoreTransitions] put back) by their new ids.
     */
    private suspend fun carryTransitions(p: se.gendut.klipp.MPlan) {
        if (p.carry.isEmpty()) return
        val q = engine.snapshot().sequence ?: return
        val fps = snapshot.fps.coerceAtLeast(1.0)
        val spans = (q.video + q.audio).flatMap { t -> t.clips.map { se.gendut.klipp.TrackSpan(it.id, t.id, it.start, it.start + it.duration) } }
        val have = (q.video + q.audio).flatMap { it.transitions }.map { it.from to it.to }.toSet()
        val targets = se.gendut.klipp.carryTargets(p.carry, p.dragged, spans, 0.5 / fps)
        var lost = 0
        for ((l, r, x) in targets) {
            if ((l to r) in have) continue
            if (!x.audio) closeSliver(r, true)
            val frames = Math.round(x.duration * fps).toInt().coerceAtLeast(1)
            val ok = engine.tryExec(if (x.audio) "sequence.applyAudioTransition" else "sequence.applyVideoTransition",
                JSONObject().put("clip", r).put("effect", x.effect).put("frames", frames).put("edge", "in").put("reverse", x.reverse)).isSuccess
            if (!ok) { lost++; se.gendut.klipp.CrashReport.note("magnetic: transition not carried to $l|$r"); continue }
            // (kept by the pair of clips; the old pair's stays, for Undo)
            if (!x.audio) TransitionLooks.setBlur(l, r, x.blur)
            val now = engine.snapshot().sequence ?: continue
            val back = (if (x.audio) now.audio else now.video).flatMap { it.transitions }.firstOrNull { it.from == l && it.to == r } ?: continue
            val cut = (now.video + now.audio).flatMap { it.clips }.firstOrNull { it.id == r }?.start ?: continue
            val start = cut + x.offset
            if (abs(back.start - start) > 1e-4 || abs(back.duration - x.duration) > 1e-4) {
                engine.tryExec("sequence.setTransition", JSONObject().put("transition", back.id).put("start", secToTicks(start)).put("duration", secToTicks(x.duration.toDouble())))
            }
        }
        if (lost > 0) onMessage(Str.t(R.string.magnetic_transition_not_carried))
        val wanted = targets.map { it.first to it.second }.toSet() + p.carry.filter { it.from in p.dragged && it.to in p.dragged }.map { it.from to it.to }
        val ids = engine.snapshot().sequence?.let { s -> (s.video + s.audio).flatMap { it.transitions }.filter { (it.from to it.to) in wanted }.map { it.id } }.orEmpty()
        state.multiTransitions = ids.toSet()
    }

    /** The clips' part of [carryOut]. */
    private suspend fun carryOutClips(p: se.gendut.klipp.MPlan, q0: SequenceSnap): String? {
        val addV = (p.videoLanes - q0.video.size).coerceAtLeast(0)
        val addA = (p.audioLanes - q0.audio.size).coerceAtLeast(0)
        if (addV > 0 || addA > 0) engine.tryExec("sequence.addTracks", JSONObject().put("video", addV).put("audio", addA)).complaint()?.let { return it }
        // the pieces: each clip cut from its latest time back (the clip itself keeps the part before each cut)
        val ids = HashMap<Long, Long>()
        if (p.pieces.isNotEmpty()) {
            val q = engine.snapshot().sequence ?: return null
            val tracks = q.video + q.audio
            val before = tracks.flatMap { t -> t.clips.map { it.id } }.toSet()
            fun trackOf(clip: Long) = tracks.firstOrNull { t -> t.clips.any { it.id == clip } }
            for ((from, list) in p.pieces.groupBy { it.from }) {
                val t = trackOf(from) ?: return Str.t(R.string.projectcontroller_edit_failed)
                for (pc in list.sortedByDescending { it.at }) {
                    engine.tryExec("timeline.razor", JSONObject().put("time", frameTicks(pc.at.toDouble())).put("track", t.id)).complaint()?.let { return it }
                }
            }
            // a picture and its sound cut at the same time stay linked
            for (at in p.pieces.map { it.at }.distinct()) relinkTails(q, before, at.toDouble())
            val now = engine.snapshot().sequence ?: return null
            val half = 0.5 / snapshot.fps.coerceAtLeast(1.0)
            for (pc in p.pieces) {
                val tid = trackOf(pc.from)?.id
                val c = (now.video + now.audio).firstOrNull { it.id == tid }?.clips?.firstOrNull { it.id !in before && abs(it.start - pc.at) < half }
                    ?: return Str.t(R.string.projectcontroller_edit_failed)
                ids[pc.id] = c.id
            }
        }
        val existing = engine.snapshot().sequence?.let { q -> (q.video + q.audio).flatMap { t -> t.clips.map { it.id } } }.orEmpty().toSet()
        val gone = p.removed.filter { it in existing }
        if (gone.isNotEmpty()) engine.tryExec("edit.clear", JSONObject().put("clips", JSONArray(gone))).complaint()?.let { return it }
        val snap = engine.snapshot()
        val rows = rowsOf(snap)
        val steps = se.gendut.klipp.magSteps(p, toUi(snap, rows).associate { it.id to it.toMClip(rows) }, ids)
        for (t in steps.shrink) trimEdge(t)?.let { return it }
        if (steps.moves.isNotEmpty()) {
            val arr = JSONArray()
            val all = snap.sequence?.let { q -> (q.video + q.audio).flatMap { it.clips } }.orEmpty()
            for (m in steps.moves) {
                val c = all.firstOrNull { it.id == m.id }
                val at = moveTicks(m.start.toDouble(), c?.duration, edgesBut(all, m.id))
                arr.put(JSONObject().put("clip", m.id).put("track", laneName(m.video, m.level)).put("time", at))
            }
            engine.tryExec("timeline.move", JSONObject().put("moves", arr).put("insert", false).put("linked", false)).complaint()?.let { return it }
        }
        for (t in steps.extend) trimEdge(t)?.let { return it }
        sweepSlivers()
        return null
    }

    /** One edge of one clip (not its linked partners), to whole frames from the engine's exact edge. */
    private suspend fun trimEdge(t: se.gendut.klipp.MagTrim): String? {
        val all = engine.snapshot().sequence?.let { q -> (q.video + q.audio).flatMap { it.clips } }.orEmpty()
        val c = all.firstOrNull { it.id == t.id } ?: return null
        val edge = if (t.inEdge) c.start else c.start + c.duration
        val delta = editTicks(edge + t.delta, edgesBut(all, t.id)) - exactTicks(edge)
        if (delta == 0L) return null
        return engine.tryExec("timeline.trim", JSONObject().put("clip", t.id).put("edge", if (t.inEdge) "in" else "out").put("mode", "regular").put("delta", delta).put("linked", false))
            .complaint()
    }

    /** The marked part of item [m] (or all of it), in seconds. */
    private fun markedLength(m: MediaInfo): Double {
        val frame = 1.0 / (if (m.fps > 1) m.fps else snapshot.fps.coerceAtLeast(1.0))
        val a = m.markIn ?: 0.0
        val b = m.markOut?.let { it + frame } ?: m.duration
        return (b - a).coerceAtLeast(frame)
    }

    /**
     * New media placed after everything (V1 and A1 are free there), to be moved into the storyline by the plan; the
     * sound-only items are connected at [connectAt] instead. Returns the V1 clips placed, in order. Inside a group.
     */
    private suspend fun placeAfterAll(items: List<Long>, connectAt: Double, onSound: () -> Unit = {}): List<Long> {
        val out = ArrayList<Long>()
        for (id in items) {
            val snap = engine.snapshot()
            val q = snap.sequence ?: continue
            val m = snap.media.firstOrNull { it.id == id } ?: continue
            if (!m.hasVideo) { if (placeConnected(id, connectAt)) onSound(); continue }
            val end = (q.video + q.audio).flatMap { it.clips }.maxOfOrNull { it.start + it.duration } ?: 0.0
            val p = JSONObject().put("item", id).put("track", "V1").put("time", frameTicks(end)).put("insert", false)
            if (m.hasAudio) p.put("audioTrack", "A1")
            val r = engine.tryExec("timeline.place", p).getOrNull() ?: continue
            val placed = r.optJSONArray("clips")?.let { a -> (0 until a.length()).map { a.getLong(it) } }.orEmpty()
            val v1 = engine.snapshot().sequence?.video?.firstOrNull()?.clips?.firstOrNull { it.id in placed }?.id ?: continue
            out += v1
        }
        return out
    }

    /** Item [item] as a connected clip at [at]: on the first free track above V1 (its sound below A1), new tracks if need be. */
    private suspend fun placeConnected(item: Long, at: Double): Boolean {
        val snap = engine.snapshot()
        val m = snap.media.firstOrNull { it.id == item } ?: return false
        val q = snap.sequence ?: return false
        val rows = rowsOf(snap)
        val mt = se.gendut.klipp.magTimelineOf(toUi(snap, rows), rows, transitionsOf(snap), state.magSide)
        val len = markedLength(m).toFloat()
        val vl = if (m.hasVideo) mt.connectLevel(true, at.toFloat(), len) { q.video.getOrNull(it)?.locked == true || state.locked(rows.videoRow(it)) } else null
        val al = if (m.hasAudio) mt.connectLevel(false, at.toFloat(), len) { q.audio.getOrNull(it)?.locked == true || state.locked(rows.audioRow(it)) } else null
        if ((m.hasVideo && vl == null) || (m.hasAudio && al == null)) { onMessage(Str.t(R.string.magnetic_no_free_track)); return false }
        val addV = ((vl ?: 0) + 1 - q.video.size).coerceAtLeast(0)
        val addA = ((al ?: 0) + 1 - q.audio.size).coerceAtLeast(0)
        if (addV > 0 || addA > 0) engine.tryExec("sequence.addTracks", JSONObject().put("video", addV).put("audio", addA)).complaint()?.let { onMessage(friendly(it)); return false }
        val p = JSONObject().put("item", item).put("time", frameTicks(at)).put("insert", false)
        if (vl != null) p.put("track", laneName(true, vl)) else p.put("video", false)
        if (al != null) p.put("audioTrack", laneName(false, al)) else p.put("audio", false)
        return engine.tryExec("timeline.place", p).complaint()?.let { onMessage(friendly(it)); false } ?: true
    }

    /**
     * After an undo or a redo: a file linked to a missing item is linked no more, or again. The engine takes the item back;
     * the app kept the new address, saved it, and the next opening linked the undone file once more.
     */
    private suspend fun followLinks() {
        if (relinked.isEmpty()) return
        val media = runCatching { engine.snapshot().media }.getOrNull() ?: return
        for ((item, l) in relinked) {
            val off = media.firstOrNull { it.id == item }?.offline ?: continue
            if (off && uris[item] == l.second) { uris.remove(item); l.first?.let { offline[item] = it } }
            else if (!off && item !in uris) { uris[item] = l.second; offline.remove(item) }
        }
    }

    /** Undo the user's latest step – through the app's own steps above it (see [silentSteps]). */
    override fun undo() = launchProjectEdit {
        while (true) {
            val top = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
            val ok = engine.tryExec("edit.undo", JSONObject()).onFailure { onMessage(friendly(it.message)) }.isSuccess
            if (!ok || top == null || top !in silentSteps) break
        }
        followLinks()
        refresh()
        markAgain()
    }.let { }

    /** Redo the step last undone – and the app's own steps that followed it. */
    override fun redo() = launchProjectEdit {
        var ok = engine.tryExec("edit.redo", JSONObject()).onFailure { onMessage(friendly(it.message)) }.isSuccess
        while (ok) {
            val next = runCatching { engine.snapshot().redoIds.lastOrNull() }.getOrNull() ?: break
            if (next !in silentSteps) break
            ok = engine.tryExec("edit.redo", JSONObject()).isSuccess
        }
        followLinks()
        refresh()
        markAgain()
    }.let { }
    override fun clearRedo() = run("klipp.clearRedo", JSONObject()).let { }

    // ------------------------------------------------------------------ snapshot → UI

    /** An engine command from the agent bridge (McpBridge): run like any edit, then the timeline follows and is saved. */
    suspend fun execExternal(id: String, params: JSONObject): JSONObject {
        val r = editLock.withLock { engine.exec(id, params) }
        refresh()
        scheduleSave()
        return r
    }

    /**
     * Reread the engine's state into the timeline. The same state as before (no change, or an edit that didn't go
     * through) does nothing – no playback rebuild, no save. [force]: do it anyway (e.g. new file lengths).
     */
    /** New clips an edit knows to be pieces of a clip that SplitTails can't tell (a freeze frame: piece → its clip). */
    private val pendingTails = HashMap<Long, Long>()

    suspend fun refresh(force: Boolean = false) = refreshAfterEdit(force, razorAt = null)

    private suspend fun refreshAfterEdit(force: Boolean = false, razorAt: Double?, reportReadFailure: Boolean = true) {
        // A background refresh can yield to a project switch while the engine reads the snapshot.
        val visit = projectEpoch
        val project = currentId
        // (the chosen channel layouts follow the items' files: a relink changes the address they are kept by)
        applyChannelLayouts()
        val snap = readForRefresh(visit, project, reportReadFailure) ?: return
        if (movedOn(visit, project)) return
        takeSnapshotOwner()
        // (nothing changed: an edit that was refused – the timeline still shows the clip as the finger left it, see putBack)
        if (!force && snap == snapshot && revision > 0) { state.putBack++; return }
        val changes = newClipsOf(snap, razorAt)
        val fresh = changes.fresh
        val tails = changes.tails
        snapshot = snap
        if (fresh.isNotEmpty()) onNewClips(fresh)
        for ((old, pieces) in tails.entries.groupBy({ it.value }, { it.key })) onSplit(old, pieces)
        // (the project fills the frame: the new clips' scale is set once this snapshot is in place – at the end, below;
        // a piece of a clip is no new clip: it has the scale its clip had, also where that was set back to fit by hand)
        val toFill = if (ProjectFit.fill) fresh.filter { it !in tails } else emptyList()
        se.gendut.klipp.projectFps = snap.fps.takeIf { it.isFinite() && it >= 1.0 } ?: 25.0
        showTimeline(snap)
        revision++
        scheduleSave()
        refreshMediaCaches(snap)
        // new clips fill the frame as a part of the edit that added them: within it when this is read inside that edit
        // (the usual case), otherwise right after – with the step that added them named, see fillClips
        if (toFill.isNotEmpty()) {
            val step = snap.undoIds.lastOrNull()
            if (editLock.heldHere()) { if (fillClips(toFill, step)) refresh() } else fillNewClips(toFill, step)
        }
    }

    private fun movedOn(visit: Long, project: String) = visit != projectEpoch || project != currentId

    /** The engine's state, or null when it couldn't be read (said, unless the project was left meanwhile). */
    private suspend fun readForRefresh(visit: Long, project: String, reportReadFailure: Boolean): Snapshot? = try {
        engine.snapshot().withCaptionWords(wordTimes)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!movedOn(visit, project)) {
            // keep what's shown – an empty timeline would look like the project had vanished
            snapshotLost = true
            se.gendut.klipp.CrashReport.note("snapshot failed: ${e.message}")
            if (reportReadFailure) onMessage(Str.t(R.string.projectcontroller_read_project_failed, e.message.orEmpty()))
        }
        null
    }

    /** The snapshot about to be taken in is the current project's. */
    private fun takeSnapshotOwner() {
        // (also when it reads the same as the one shown: a copy of a project opened unchanged is another project)
        // (another project: nothing of the last one is selected in it. The clips' ids are each project's own and the same
        // numbers come again – a group selected in one was still selected, as other clips, in the next one opened)
        if (snapshotOf != currentId) {
            state.clearSelection(); state.editingCaption = false
            state.inspecting = false
        }
        snapshotProject = currentId
        snapshotEpoch = projectEpoch
        snapshotOf = currentId
        snapshotLost = false
    }

    /** The clips a new snapshot brings: [fresh] ones, and which of them are pieces of which clip ([tails]: piece → clip). */
    private class ClipChanges(val fresh: List<Long>, val tails: Map<Long, Long>)

    private fun newClipsOf(snap: Snapshot, razorAt: Double?): ClipChanges {
        // new clips from a new edit (not undo/redo): the engine can reuse ids after an undo – a
        // leftover grade on such an id must not follow the new clip (the split's inheritance is set afterwards)
        val fresh = newClips(snapshot, snap, edited = revision > 0 || snap.media.any { it.id in crawSources }, restoring = restoring)
        // the pieces the edit cut off clips that were there (an insert or an overwrite in the middle of a clip, a removed
        // stretch): they keep what the clip had beside the engine – see SplitTails
        val beforeTracks = snapshot.sequence?.let { it.video + it.audio }.orEmpty()
        val afterTracks = snap.sequence?.let { it.video + it.audio }.orEmpty()
        val cutTails = razorTails(beforeTracks, afterTracks, fresh, razorAt)
        val tails = SplitTails.of(beforeTracks, afterTracks, fresh) + cutTails + pendingTails.filterKeys { it in fresh }
        pendingTails.clear()
        return ClipChanges(fresh, tails)
    }

    private fun razorTails(beforeTracks: List<TrackSnap>, afterTracks: List<TrackSnap>, fresh: List<Long>, razorAt: Double?): Map<Long, Long> {
        if (razorAt == null || fresh.isEmpty()) return emptyMap()
        // A linked cut creates one tail per affected track. Use the actual frame, even when
        // the right part of a hold is too short to identify from the source range.
        val ids = fresh.toSet()
        return afterTracks.mapNotNull { track ->
            val tail = track.clips.firstOrNull { it.id in ids && abs(it.start - razorAt) < 1e-6 } ?: return@mapNotNull null
            val old = beforeTracks.firstOrNull { it.id == track.id }?.clips
                ?.firstOrNull { it.start < razorAt && it.end > razorAt } ?: return@mapNotNull null
            tail.id to old.id
        }.toMap()
    }

    private fun subtitleOf(snap: Snapshot): String =
        snap.sequence?.let { q -> "${q.width}×${q.height} · ${"%.2f".format(snap.fps).trimEnd('0').trimEnd('.', ',')}p · ${Str.p(R.plurals.projectcontroller_media_count, snap.media.size, snap.media.size)}" }
            ?: if (snap.media.isEmpty()) Str.t(R.string.mainactivity_no_media_yet) else Str.p(R.plurals.projectcontroller_media_count, snap.media.size, snap.media.size)

    /**
     * An edit or an undo that shortens the film leaves no playhead after its end: it stayed there (a black picture),
     * and was saved with the project.
     */
    private suspend fun keepPlayheadInFilm(snap: Snapshot) {
        val end = snap.sequence?.duration?.takeIf { it >= 0.0 && !state.playing && state.playhead > it + 1e-3 } ?: return
        state.playhead = end.toFloat()
        engine.tryExec("playhead.set", JSONObject().put("time", frameTicks(end)))
    }

    private fun uiTransitionsOf(t: TrackSnap, track: Int) = t.transitions.map { x ->
        val anchor = when { x.from == null -> -1; x.to == null -> 1; else -> 0 }
        val cut = t.clips.firstOrNull { it.id == x.to }?.start ?: ((x.start + x.end) / 2)
        se.gendut.klipp.UiTransition(x.id, track, x.start.toFloat(), x.end.toFloat(), anchor, cut.toFloat(), x.effect, x.reverse, x.from, x.to)
    }

    private fun showTransitions(q: SequenceSnap, rows: List<TrackDef>) {
        // on the rows: video from the top (V1 lowest), audio from A1
        val selectedWas = state.transitions.firstOrNull { it.id == state.selectedTransition }
        state.transitions = q.video.flatMapIndexed { k, t -> uiTransitionsOf(t, rows.videoRow(k)) } + q.audio.flatMapIndexed { k, t -> uiTransitionsOf(t, rows.audioRow(k)) }
        // a selected transition that is gone: if another one is in its place now (a change of type or direction removes
        // it and adds a new one), that one is selected – its card stays open
        if (state.selectedTransition != null && state.transitions.none { it.id == state.selectedTransition }) {
            state.selectedTransition = selectedWas?.let { w -> state.transitions.firstOrNull { it.track == w.track && it.from == w.from && it.to == w.to }?.id }
        }
    }

    /** (their own times, and beside them when the picture has them: Write opens the caption that is seen) */
    private fun uiCaptionOf(c: CaptionSnap, hidden: Boolean, fps: Double) = (c.own ?: c).let { o ->
        se.gendut.klipp.UiCaption(o.id, o.start.toFloat(), o.end.toFloat(), o.text, o.track, hidden,
            shown = if (c.own == null && FrameEdges.onFrames(c, fps)) null else se.gendut.klipp.ShownEdges(c.start, c.end))
    }

    private fun showCaptions(q: SequenceSnap, snap: Snapshot) {
        state.captions = (FrameEdges.of(q, snap.fps).captions.map { uiCaptionOf(it, hidden = false, snap.fps) } +
            FrameEdges.captions(q.hiddenCaptions, snap.fps, q.duration).map { uiCaptionOf(it, hidden = true, snap.fps) })
            .sortedBy { it.start }
        state.hasCaptionLane = q.captionTracks.isNotEmpty()
        state.captionsOn = q.captionTracks.isEmpty() || q.captionTracks.any { it.enabled }
        if (state.selectedCaption != null && state.captions.none { it.id == state.selectedCaption }) { state.selectedCaption = null; state.editingCaption = false }
    }

    private fun showSequence(q: SequenceSnap, snap: Snapshot, rows: List<TrackDef>) {
        state.markers = q.markers.map { it.time.toFloat() }
        q.video.indexOfFirst { it.id == q.videoTarget }.takeIf { it >= 0 }?.let { state.targetVideo = rows.videoRow(it) }
        q.audio.indexOfFirst { it.id == q.audioTarget }.takeIf { it >= 0 }?.let { state.targetAudio = rows.audioRow(it) }
        showTransitions(q, rows)
        showCaptions(q, snap)
        showTracks(q, rows)
    }

    /** The screen's timeline and project line made to show [snap]. */
    private suspend fun showTimeline(snap: Snapshot) {
        // (no sequence yet, e.g. a new project: not the previous project's line)
        state.subtitle = subtitleOf(snap)
        // the rows first (a track added or deleted moves the rows below), then the clips on them
        val rows = rowsOf(snap)
        state.setTrackRows(rows)
        // (the app's own steps aren't counted: Undo isn't lit by them)
        state.applyEngine(toUi(snap, rows), snap.undoIds.filter { it !in silentSteps }, snap.redoIds.filter { it !in silentSteps }, snap.editSerial)
        state.linkedSelection = snap.linkedSelection
        keepPlayheadInFilm(snap)
        val q = snap.sequence
        if (q != null) showSequence(q, snap, rows) else clearSequenceState()
    }

    private fun showTracks(q: SequenceSnap, rows: List<TrackDef>) {
        state.trackStates = rows.map { r ->
            val t = (if (r.kind == TrackKind.VIDEO) q.video else q.audio).firstOrNull { it.id == r.id }
            if (t == null) se.gendut.klipp.TrackState() else se.gendut.klipp.TrackState(t.locked, t.enabled, t.muted, t.solo, t.syncLock, t.afx)
        }
        // what simple mode shows as badges on the clips (keyframes, sound effects, opacity)
        state.clipExtras = (q.video + q.audio).flatMap { it.clips }.associate { c ->
            c.id to se.gendut.klipp.ClipExtras(c.kf.filterValues { it.isNotEmpty() }.keys, c.afx, c.opacity.toFloat())
        }
        state.trackVolKf = q.audio.map { t -> if (t.autoMode == "Off") emptyList() else t.volKf.map { it.first.toFloat() to it.second.toFloat() } }
        state.clipLevels = q.audio.flatMap { it.clips }.associate { c ->
            c.id to se.gendut.klipp.ClipLevel(c.levelDb.toFloat(), c.kf[KfKeys.LEVEL]?.map { se.gendut.klipp.UiKf(it.t.toFloat(), it.mt, it.interp, it.v, it.inInf, it.outInf) }.orEmpty(), c.reverse)
        }
    }

    /** What is read and prepared of the snapshot's media. */
    private fun refreshMediaCaches(snap: Snapshot) {
        // the sources' sizes (the film's reference, see SourceSizes) – before the players are built from this snapshot
        SourceSizes.remember(snap.media.mapNotNull { m -> uriOf(m.id)?.let { it to m } })
        // ProRes sources are converted into files the phone can decode (everything below then reads those)
        runCatching { ProRes.ensure(context, snap.media.filter { !it.offline }.mapNotNull { m -> uris[m.id]?.let { it to m } }) }
        // heavy files (4K, high frame rate, HDR) get proxy files in the background
        runCatching { Proxies.ensure(context, snap.media.mapNotNull { m -> uriOf(m.id)?.let { it to m } }) }
        // MotionCam quick develops get their full develop in the background; the develops' log is the suggested input
        // of a new OpenDRT or film node (CameraLog)
        runCatching { McrawStore.finishDrafts(context, snap.media.mapNotNull { m -> uris[m.id] }) }
        snap.media.mapNotNull { m -> uris[m.id] }.takeIf { it.isNotEmpty() }?.let { u ->
            scope.launch(Dispatchers.IO) { runCatching { McrawStore.rememberLogs(context, u) } }
        }
        scope.launch { runCatching { Perf.prefetchHdr(context, snap.media.filter { it.hasVideo }.mapNotNull { uriOf(it.id) }) } }
        probeMedia(snap)
    }

    /** The timeline's rows for the snapshot's sequence: all its tracks (a new project's 3 + 3 without one). */
    private fun rowsOf(s: Snapshot): List<TrackDef> {
        val q = s.sequence ?: return se.gendut.klipp.DEFAULT_TRACKS
        return trackRows(q.video.size, q.audio.size, q.video.map { it.id }, q.audio.map { it.id })
    }

    /**
     * No sequence (a new project before its first clip): nothing of the previous project's timeline stays – its captions,
     * markers and transitions were still drawn over the empty one (seen on the OnePlus, 2026-11-12).
     */
    private fun clearSequenceState() {
        // (the first sound undone: the next one starts at the beginning, not where the undone one ended)
        if (!state.playing) state.playhead = 0f
        state.markers = emptyList()
        state.transitions = emptyList(); state.selectedTransition = null
        state.captions = emptyList(); state.hasCaptionLane = false; state.captionsOn = true
        state.selectedCaption = null; state.editingCaption = false
        state.setTrackRows(se.gendut.klipp.DEFAULT_TRACKS)
        state.trackStates = List(se.gendut.klipp.DEFAULT_TRACKS.size) { se.gendut.klipp.TrackState() }
        state.trackVolKf = emptyList(); state.clipLevels = emptyMap(); state.clipExtras = emptyMap()
        state.targetVideo = se.gendut.klipp.DEFAULT_TRACKS.v1Row; state.targetAudio = se.gendut.klipp.DEFAULT_TRACKS.a1Row
    }

    /**
     * File lengths according to Media3 (see [MediaProbe]): the original and the proxy. New values → the timeline and player
     * are recomputed with them. If the engine's length differs by more than a frame, it's noted (diagnostics).
     */
    private fun probeMedia(snap: Snapshot) {
        // (files a probe of an earlier refresh is still reading are left to it – see MediaProbe.todo)
        val todo = MediaProbe.todo(snap.media.mapNotNull { m -> uriOf(m.id)?.let { m to it } }, probing, Proxies::videoUri)
        if (todo.isEmpty()) return
        scope.launch {
            var any = false
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                for ((m, u) in todo) {
                    val a = MediaProbe.cached(u) == null
                    val info = MediaProbe.probe(context, u)
                    // its audio streams (a clip of the second, third … plays from a stand-in, see AudioChannels)
                    // (whether its first stream plays in time is checked once a clip of it is on the timeline – AudioStreams.ensure
                    // – or its sound is analysed: the player's reading reads the whole file)
                    if (m.hasAudio && ProRes.audioSlots(u) == null) AudioStreams.probe(context, u)
                    Proxies.videoUri(u).takeIf { it != u }?.let { MediaProbe.probe(context, it) }
                    if (a && info != null) {
                        any = true
                        val frame = 1.0 / (MediaProbe.frameRate(u, m.fps).takeIf { it > 1 } ?: 25.0)
                        if (m.duration > 0 && kotlin.math.abs(info.duration - m.duration) > frame) {
                            se.gendut.klipp.CrashReport.note("length differs: ${m.name} engine %.3f s, Media3 %.3f s".format(m.duration, info.duration))
                        }
                        if ((info.videoStart ?: 0.0) > frame / 2) se.gendut.klipp.CrashReport.note("first frame: ${m.name} %.3f s".format(info.videoStart))
                    }
                }
            }
            if (any) refresh(force = true)
        }.invokeOnCompletion {
            // done, failed or cancelled (also before it started): the files can be probed again
            todo.forEach { (_, u) -> probing.remove(u.toString()) }
        }
    }

    /** Files [probeMedia] is reading now (any thread may end a probe). */
    private val probing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // ------------------------------------------------------------------ save / open

    override fun requestSave() = scheduleSave()

    /**
     * The last save failed (why), null once one succeeds: the work is in memory only until then – shown on the screen as
     * long as it lasts, with a way to try again (the alpha.14 review's F03: said once in a message, then nothing).
     */
    var saveProblem by mutableStateOf<String?>(null)
        private set

    /** "Try again" after a failed save. */
    fun retrySave() = scope.launch { save() }

    /** When the first change not yet saved came (elapsed ms; 0 = none): autosaves wait at most [SavePacing.MAX_WAIT_MS] after it. */
    private var firstPending = 0L

    private fun scheduleSave() {
        if (restoring || saveBlocked) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (firstPending == 0L) firstPending = now
        val wait = SavePacing.delayMs(now, firstPending)
        saveJob?.cancel()
        saveJob = scope.launch {
            kotlinx.coroutines.delay(wait)
            save()
            firstPending = 0L
        }
    }

    /** Save right away (the app is going to the background) instead of waiting for the delay. */
    fun saveNow() {
        if (restoring || saveBlocked) return
        saveJob?.cancel()
        saveJob = scope.launch { save() }
    }

    /** Save (waits until an ongoing edit is done – never half an undo step to disk). */
    suspend fun save() = editLock.withLock { saveLocked() }

    /** Like [save]; the caller holds [editLock]. How it went: a failed save must stop a project switch ([ProjectSwitch]). */
    private suspend fun saveLocked(): SaveOutcome {
        if (restoring || saveBlocked || snapshotOf != currentId) return SaveOutcome.SKIPPED
        // (the media's addresses are saved for the media the snapshot has: by an old one, a file just imported lost its own)
        if (snapshotLost) { refresh(); if (snapshotLost) return SaveOutcome.FAILED }
        val snap = snapshot
        // (nothing in it: only a project that is on disk or was asked for by name is saved so – its first import undone came
        // back at the next opening, and a new project left before its first import was gone with its name and settings.
        // [readId]: never one that is still to be read, whose empty engine would be written over it)
        if (snap.sequence == null && snap.media.isEmpty() && snap.bins.isEmpty() && readId != currentId) return SaveOutcome.SKIPPED
        val capture = captureSave(snap)
        val q = snap.sequence
        // the playhead where it stands: the engine knows only where its own edits left it (after an insert, the inserted
        // clip's end), so a project opened there instead of where it was left
        if (q != null) engine.tryExec("playhead.set", JSONObject().put("time", frameTicks(state.playhead.toDouble().coerceIn(0.0, q.duration.coerceAtLeast(0.0)))))
        return writeProjectPair(capture)
    }

    /** What a save writes, read in one go. */
    private class SaveCapture(
        val snap: Snapshot, val id: String, val projectFile: File, val mediaFile: File, val links: Map<Long, Uri>, val side: JSONObject,
    )

    /** Everything is read before anything waits – a project switch during the save must not mix up the projects. */
    private fun captureSave(snap: Snapshot): SaveCapture {
        val id = currentId
        val pf = projectFile
        val mf = mediaFile
        val links = uris.toMap()
        val arr = savedMediaLinks(snap, links)
        return SaveCapture(snap, id, pf, mf, links, sideContent(snap, arr))
    }

    private fun savedMediaLinks(snap: Snapshot, links: Map<Long, Uri>): JSONArray {
        val arr = JSONArray()
        // (the project's media only: a file removed from it keeps its address for this session's undo, but went on into the
        // saved project – and into a package shared with its media, a private film the user had taken out)
        val inProject = snap.media.mapTo(HashSet()) { it.id }
        for ((item, u) in offline + links) {
            if (item !in inProject) continue
            val link = JSONObject().put("item", item).put("uri", u.toString())
            crawSources[item]?.let { link.put("craw", it.toJson()) }
            // (the content generation this project's transcript and analyses of the item were made of – F08)
            link.put("gen", analysedGen(item, u))
            arr.put(link)
        }
        return arr
    }

    /** The side file's content. */
    private fun sideContent(snap: Snapshot, arr: JSONArray): JSONObject {
        val q = snap.sequence
        val meta = JSONObject().put("name", currentName.ifBlank { defaultName() }).put("modified", System.currentTimeMillis())
            .put("duration", q?.duration ?: 0.0).put("width", q?.width ?: 0).put("height", q?.height ?: 0).put("fps", snap.fps)
            .put("clips", (q?.video?.sumOf { it.clips.size } ?: 0) + (q?.audio?.sumOf { it.clips.size } ?: 0))
        val side = JSONObject().put(ProjectFormat.KEY, ProjectFormat.READER).put("media", arr).put("extra", extraSave()).put("meta", meta)
        if (q != null) q.captionWords.toJson(q.captions + q.hiddenCaptions)?.let { side.put(CaptionWordTimes.KEY, it) }
        // a project without a sequence yet keeps the choices its sequence will be made with
        // (as does one whose sequence was made for sound: its first video decides the format)
        if (q == null || openFormat != null) side.put(PendingSequence.KEY, pendingSeq.toJson())
        openFormat?.let { side.put(SequenceFormat.KEY, it.toJson()) }
        return side
    }

    /**
     * The project file and its side file as one pair (ProjectPair), and both or neither: a save cancelled after the
     * engine wrote the project file (a new save asked for meanwhile) never got to the side file
     * (SaveSteps: a project file is never written over when what it replaces couldn't be kept).
     */
    private suspend fun writeProjectPair(capture: SaveCapture): SaveOutcome {
        val id = capture.id
        val pf = capture.projectFile
        val mf = capture.mediaFile
        val side = capture.side
        return withContext(NonCancellable) {
            val r = SaveSteps.run(
                keepPrevious = { withContext(kotlinx.coroutines.Dispatchers.IO) { ProjectPair.beforeSave(pf, mf) } },
                // (SaveFaults: the test build's storage faults and app deaths at these points; nothing in other builds)
                writeProject = {
                    if (SaveFaults.hit(SaveFaults.At.PROJECT_FILE)) Result.failure<JSONObject>(java.io.IOException("No space left on device (test fault)"))
                    else engine.tryExec("file.save", JSONObject().put("path", pf.absolutePath))
                },
                writeSide = {
                    withContext(kotlinx.coroutines.Dispatchers.IO) {
                        SaveFaults.killIf(SaveFaults.At.KILL_BETWEEN)
                        SaveFaults.failIf(SaveFaults.At.SIDE_FILE)
                        writeAtomic(mf, ProjectPair.stamp(side, pf).toString(), bak = true)
                        runCatching { keepVersion(id, pf, mf) }
                    }
                },
            )
            reportSave(r, id)
            // (from the values read above: the project may be another one by the time it runs)
            if (r.outcome == SaveOutcome.SAVED) updateThumbnail(r.outcome, capture)
            r.outcome
        }
    }

    private fun reportSave(r: SaveSteps.Result, id: String) {
        when (r.stop) {
            SaveSteps.Stop.PREVIOUS -> {
                se.gendut.klipp.CrashReport.note("save stopped: the project file on disk couldn't be kept ($id)")
                onMessage(Str.t(R.string.projectcontroller_save_previous_failed))
                saveProblem = Str.t(R.string.projectcontroller_save_previous_failed)
            }
            SaveSteps.Stop.PROJECT_FILE -> Str.t(R.string.projectcontroller_save_failed, r.detail.orEmpty()).let { onMessage(it); saveProblem = it }
            SaveSteps.Stop.SIDE_FILE -> Str.t(R.string.projectcontroller_save_media_failed, r.detail.orEmpty()).let { onMessage(it); saveProblem = it }
            null -> {
                if (currentId == id) readId = id
                if (currentId == id && prefs.getString("current", null) != id)
                    prefs.edit().putString("current", id).apply()
                projectsRevision++
                saveProblem = null
            }
        }
    }

    private suspend fun updateThumbnail(outcome: SaveOutcome, capture: SaveCapture) {
        val id = capture.id
        val links = capture.links
        val picture = capture.snap.sequence?.thumbnailClip()
        if (picture == null) {
            // A previous save can still be writing the picture. Remove it before a duplicate can read it.
            thumbs.join()
            withContext(Dispatchers.IO) { thumbFile(id).delete() }
            thumbFailed = null
        } else thumbs.saved(outcome) { writeThumb(id, picture, links) }
    }

    /**
     * The media addresses of every project – the open one's and those saved, all their versions – for code that deletes
     * media files the app keeps (a sound pack's sounds, which projects link as they are; ProRes intermediates). Says
     * whether every side file could be read ([MediaRefs.Inventory.complete]): what can't be told is kept.
     */
    suspend fun mediaInUse(): MediaRefs.Inventory {
        val open = openRefs()
        return withContext(Dispatchers.IO) { MediaRefs.collect(projectDir) } + open
    }

    private fun openRefs() = (uris.values + offline.values).mapTo(HashSet()) { it.toString() }

    // (the earlier versions' side files too – a version restored later finds its intermediates)
    private fun projectRefs(): MediaRefs.Inventory = MediaRefs.collect(projectDir) + openRefs()

    /** Writes via a temporary file, so an interrupted write never leaves half a file. [bak]: the previous one becomes .bak. */
    private fun writeAtomic(f: File, text: String, bak: Boolean = false) {
        val tmp = File.createTempFile(f.name, ".tmp", f.parentFile)
        try {
            // to storage before the rename: after a power loss either the old or the new file exists, whole
            java.io.FileOutputStream(tmp).use { o -> o.write(text.toByteArray(Charsets.UTF_8)); o.fd.sync() }
            // (a damaged side file never becomes the backup – see SideFile.rotate)
            if (bak) runCatching { SideFile.rotate(f) }
            // replaces atomically (no moment without a file, as with delete + rename)
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }

    /**
     * The side file (the backup if it's damaged) and a note if something went wrong. Both damaged: they are kept under
     * rescue names first ([SideFile.rescue]) – the next save writes a new side file, and the backup rotation then kept
     * neither.
     */
    private fun readSide(f: File): Pair<JSONObject, String?> {
        val (o, how) = SideFile.read(f)
        requireReadable(o)
        return o to when (how) {
            SideFile.Read.OK, SideFile.Read.ABSENT -> null
            SideFile.Read.BACKUP -> Str.t(R.string.projectcontroller_side_backup_used)
            SideFile.Read.BROKEN -> {
                val kept = SideFile.rescue(f, System.currentTimeMillis())
                se.gendut.klipp.CrashReport.note("side file unreadable: kept ${kept.joinToString { it.name }}")
                Str.t(R.string.projectcontroller_side_broken)
            }
        }
    }

    /**
     * The side file [f] to make something of: a copy, a package, a backup, the same with another name. Throws when it and
     * its backup are damaged. Read as an empty one, a backup without a single film was called complete, and a new name
     * replaced the damaged file – the next opening then said nothing about the lost links. No rescue copy
     * is made here, so the reason doesn't speak of one (as [readSide]'s does).
     */
    private fun wholeSide(f: File): JSONObject {
        val (o, how) = SideFile.read(f)
        if (how == SideFile.Read.BROKEN) throw java.io.IOException(Str.t(R.string.projectcontroller_side_refused))
        requireReadable(o)
        return o
    }

    /** Throws, saying why, for a side file this version must not open or make anything of ([ProjectFormat]). */
    private fun requireReadable(side: JSONObject) {
        when (ProjectFormat.status(side)) {
            ProjectFormat.Status.OK -> Unit
            ProjectFormat.Status.NEWER -> throw java.io.IOException(Str.t(R.string.projectcontroller_format_newer))
            ProjectFormat.Status.INVALID -> throw java.io.IOException(Str.t(R.string.projectcontroller_format_invalid))
        }
    }

    private fun defaultName() = Str.t(R.string.projectcontroller_default_project_name, java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date()))

    /**
     * Small image for the projects page: the first frame of the first video clip. Runs after a save, off the edit lock
     * ([AfterSave]); a first clip whose frame couldn't be had is not decoded again on each autosave (the throttle below
     * goes by the file, and no file was made) – until the first clip, or where it starts, changes.
     */
    private fun writeThumb(id: String, c: ClipSnap, links: Map<Long, Uri>) {
        val uri = links[c.item]?.let { ProRes.playable(it) } ?: return
        val f = thumbFile(id)
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < 60_000) return
        val key = "$id|${c.item}|${c.sourceIn}|$uri"
        if (key == thumbFailed) return
        val made = runCatching {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setSource(context, uri)
                val us = ((c.sourceIn + 0.5) * 1_000_000).toLong()
                val b = (if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
                else r.getFrameAtTime(us)) ?: return@runCatching false
                ThumbFile.write(f, File(projectDir, "$id.fcproj")) { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
            } finally { r.release() }
        }.getOrDefault(false)
        thumbFailed = if (made) null else key
    }

    /**
     * Checks what the project's sources hold ([SourceIds], F08): the cheap signals now, with [full] the whole content
     * hashed in the background – on opening, import and relink (with [only] those); [full] false on return to the app.
     */
    fun validateSources(full: Boolean, only: Collection<Uri>? = null, minAgeMs: Long = 0) {
        val list = (only ?: uris.values).toList()
        if (list.isEmpty()) return
        val c = context.applicationContext
        val whole = only == null
        java.util.concurrent.Executors.newSingleThreadExecutor().let { ex -> ex.execute {
            // (the whole project: first, sources whose content moved on since this project's data was made of them –
            // found while another project was open, or before the app died with this one unsaved)
            if (whole) runCatching { SourceIds.ensureLoaded(c); scope.launch { staleSinceSaved() } }
            runCatching { SourceIds.validate(c, list, full, minAgeMs) }
            ex.shutdown()
        } }
    }

    private fun analysedGen(item: Long, u: Uri): Int = analysedGens[item]?.takeIf { it.first == u.toString() }?.second ?: SourceIds.gen(u)

    /** The sources whose content is another generation than this project's data was made of: handled as changed. */
    private fun staleSinceSaved() {
        for (i in SourceStamps.replaced(uris, analysedGens)) uris[i]?.let { sourceChanged(it, only = i) }
        for (u in SourceStamps.stale(uris.toMap(), analysedGens) { SourceIds.record(it)?.gen }) sourceChanged(u)
    }

    /**
     * Told when sources' content changed: the media items using them (the app drops their clips' stabilization, motion
     * blur and window tracks – analyses of the old file).
     */
    var onSourcesChanged: ((Set<Long>) -> Unit)? = null

    /**
     * A source's content changed under its address ([SourceIds]): its transcript and analyses were of the old file – gone,
     * said; the playback is planned again (the caches key by the generation and make the rest anew).
     */
    private fun sourceChanged(u: Uri, told: Boolean = false, only: Long? = null) {
        // ([told]: by SourceIds, which an export asks whether the change has been dealt with – also when this is cancelled)
        scope.launch {
            // ([only]: this item got the file in place of another; others that use it are what they were)
            val items = uris.filterValues { it == u }.keys.filterTo(HashSet()) { only == null || it == only }
            if (items.isEmpty()) return@launch
            val epoch = projectEpoch
            // (out of the project and every undo and redo step – an Undo never brings back the old file's words)
            editLock.withLock {
                if (epoch == projectEpoch) {
                    engine.tryExec("transcript.forget", JSONObject().put("items", JSONArray().apply { items.forEach { put(it) } }))
                        .onFailure { se.gendut.klipp.CrashReport.note("source changed: forget words: ${it.message}") }
                    transcriptRevision++
                }
            }
            if (epoch != projectEpoch) return@launch
            onSourcesChanged?.invoke(items)
            for (i in items) analysedGens[i] = u.toString() to SourceIds.gen(u)
            val name = snapshot.media.firstOrNull { it.id in items }?.name ?: u.lastPathSegment.orEmpty()
            onMessage(Str.t(R.string.source_changed, name))
            refresh(force = true)
        }.invokeOnCompletion { if (told) SourceIds.handled(u) }
    }

    /** Opens the most recently saved project and relinks media to new file handles. */
    fun restore() = scope.launch {
        // (a controller before this one may still be making its last save: read after it – R01)
        ControllerClose.awaitPending()
        if (!projectFile.exists()) return@launch
        restoring = true
        try {
            editLock.withLock { restoreNow() }
            validateSources(full = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            editLock.withLock { recoverAfterOpenFailure(e, R.string.projectcontroller_restore_last_failed) }
        } finally {
            restoring = false
        }
    }

    /** Opens [projectFile] in the engine (throws if it fails). The caller sets [restoring] and holds [editLock]. */
    private suspend fun restoreNow() {
        projectEpoch++
        captionHistory.saved = null
        titleHistory.saved = null
        snapshotOf = null
        sameFrames.clear()
        val (side, sideNote0) = withContext(kotlinx.coroutines.Dispatchers.IO) { readSide(mediaFile) }
        val sideNote = settlePair(side, sideNote0)
        val loaded = engine.exec("file.open", JSONObject().put("path", projectFile.absolutePath))
        if (loaded.optBoolean("migrated")) keepMigrationOriginal(loaded)
        val missing = relinkMedia(restoreSide(side))
        finishOpenedMedia()
        refresh()
        // (the engine's answer couldn't be read: not opened – what is shown is still the last project's)
        if (snapshotOf != currentId) throw java.io.IOException(Str.t(R.string.projectcontroller_generic_failed))
        state.playhead = snapshot.playhead.toFloat()
        readId = currentId
        sweepAfterOpen()
        onMessage((if (missing == 0) Str.t(R.string.projectcontroller_restored) else Str.p(R.plurals.projectcontroller_restored_missing, missing, missing)) + (sideNote?.let { " ($it)" } ?: ""))
    }

    /**
     * The project file the side file was written for (the app stopped between the two: the earlier pair, whole).
     * Returns what to say about the files, or null.
     */
    private suspend fun settlePair(side: JSONObject, sideNote: String?): String? {
        val settled = withContext(kotlinx.coroutines.Dispatchers.IO) { ProjectPair.settle(projectFile, side, System.currentTimeMillis()) }
        // (not opened as it is: it could be the wrong generation for its side file – the opening fails, said, and nothing
        // is written over; it was taken as a file from elsewhere and opened without a word)
        if (settled == ProjectPair.Settled.FAILED) {
            se.gendut.klipp.CrashReport.note("open: the project's files couldn't be checked or put back ($currentId)")
            throw java.io.IOException(Str.t(R.string.projectcontroller_pair_check_failed))
        }
        if (settled == ProjectPair.Settled.PREVIOUS) se.gendut.klipp.CrashReport.note("open: project file put back to the side file's pair ($currentId)")
        return listOfNotNull(sideNote, Str.t(R.string.projectcontroller_pair_previous).takeIf { settled == ProjectPair.Settled.PREVIOUS }).joinToString("; ").ifEmpty { null }
    }

    /**
     * An older format: both files are kept as they are before a save writes the new one – if they can't be, the
     * project isn't opened.
     */
    private suspend fun keepMigrationOriginal(loaded: JSONObject) {
        val dir = versionDir(currentId)
        val pf = projectFile
        val mf = mediaFile
        try {
            withContext(Dispatchers.IO) { MigrationOriginal.keep(dir, pf, mf, loaded.optInt("schemaVersion")) }
        } catch (e: java.io.IOException) {
            throw java.io.IOException(Str.t(R.string.projectcontroller_original_keep_failed, e.message.orEmpty()), e)
        }
    }

    /** What the side file holds beside the media links, taken in. Returns the links. */
    private fun restoreSide(side: JSONObject): JSONArray {
        currentName = side.optJSONObject("meta")?.optString("name").orEmpty().ifBlank { if (currentId == "aktuellt") Str.t(R.string.projectcontroller_my_project) else defaultName() }
        val m = side.optJSONArray("media") ?: JSONArray()
        restoreMediaNotes(m)
        side.optJSONObject("extra")?.let { runCatching { onExtraRestore(it) } }
        pendingSeq = PendingSequence.fromJson(side.optJSONObject(PendingSequence.KEY))
        openFormat = SequenceFormat.fromJson(side.optJSONObject(SequenceFormat.KEY))
        wordTimes = CaptionWordTimes.fromJson(side.optJSONArray(CaptionWordTimes.KEY))
        return m
    }

    /** The generations analysed and the RAW sources noted with the links. */
    private fun restoreMediaNotes(m: JSONArray) {
        crawSources.clear()
        analysedGens.clear()
        for (i in 0 until m.length()) {
            val entry = m.optJSONObject(i) ?: continue
            if (entry.has("gen") && entry.has("uri")) analysedGens[entry.optLong("item", -1)] = entry.optString("uri") to entry.optInt("gen")
            val source = entry.optJSONObject("craw")?.let(CrawSource::fromJson) ?: continue
            val item = entry.optLong("item", -1)
            if (item >= 0) crawSources[item] = source
        }
    }

    /** A linked file of a project being opened; [pfd] is null when it can't be reached. */
    private class OpenedMedia(val id: Long, val u: Uri, val pfd: ParcelFileDescriptor?, val name: String?, val mime: String?)

    /** The side file's links [m] tied to the engine's media. Returns how many are missing. */
    private suspend fun relinkMedia(m: JSONArray): Int {
        // the media the project has: a file removed from the project keeps its address in the list (undo brings it back
        // during the session), and on every later opening it was linked to nothing, failed and was counted – "Project
        // restored – 1 clip missing" with nothing missing. Only what the project still has is linked.
        val inProjectMedia = runCatching { engine.snapshot().media }.getOrNull()
        val inProject = inProjectMedia?.mapTo(HashSet()) { it.id }
        // files are opened on a background thread (one system call per file – not on the main thread), with the name
        // whose extension the engine needs: a sound file of a kind it reads only whole (MP3, FLAC, AIFF, ADTS AAC) is
        // told by its extension, and a bare /proc/self/fd/N failed to link on every opening
        val opened = withContext(kotlinx.coroutines.Dispatchers.IO) {
            (0 until m.length()).mapNotNull { i -> openLinked(m.optJSONObject(i), inProject, inProjectMedia) }
        }
        val unreachable = ArrayList<Long>()
        for (f in opened) linkOpened(f, unreachable)
        // a file of the project with no link at all (a side file that is damaged, or older than its project file): the
        // engine still has the previous run's address – missing too, rather than whatever that number is now
        inProjectMedia?.filter { mi -> mi.path?.startsWith("/proc/self/fd/") == true && opened.none { it.id == mi.id } }?.forEach { mi ->
            unreachable += mi.id
        }
        // unreachable files: the engine still has the previous run's address (/proc/self/fd/N) – the same number may now
        // be a different file, and then the export would read the wrong video. Marked as missing.
        if (unreachable.isNotEmpty()) {
            engine.tryExec("media.makeOffline", JSONObject().put("items", JSONArray().apply { unreachable.forEach { put(it) } }))
        }
        return unreachable.size
    }

    private fun openLinked(o: JSONObject?, inProject: Set<Long>?, inProjectMedia: List<MediaInfo>?): OpenedMedia? {
        if (o == null) return null
        val id = o.optLong("item", -1L).takeIf { it >= 0 } ?: return null
        if (inProject != null && id !in inProject) return null
        val u = runCatching { Uri.parse(o.getString("uri")) }.getOrNull() ?: return null
        val pfd = runCatching { context.contentResolver.openFileDescriptor(u, "r") }.getOrNull()
        // (the name the file was imported under, as a fall-back: its extension is on the engine's old path)
        val name = if (pfd == null) null else displayName(u).takeIf { it.contains('.') }
            ?: inProjectMedia?.firstOrNull { it.id == id }?.path?.substringAfterLast('/')
        return OpenedMedia(id, u, pfd, name, if (pfd == null) null else runCatching { context.contentResolver.getType(u) }.getOrNull())
    }

    private suspend fun linkOpened(f: OpenedMedia, unreachable: MutableList<Long>) {
        val pfd = f.pfd
        if (pfd == null) { offline[f.id] = f.u; unreachable += f.id; return }
        fds += pfd
        uris[f.id] = f.u
        MediaProbe.forget(f.u)
        engine.tryExec("media.relink", JSONObject().put("item", f.id).put("path", FdPath.of(pfd.fd, f.name, f.mime)).put("force", true).put("relinkOthers", false))
            .onFailure { unreachable += f.id; se.gendut.klipp.CrashReport.note("relink ${f.id}: ${it.message}") }
    }

    /** The opened project tidied before it is read for the screen. */
    private suspend fun finishOpenedMedia() {
        // linking the files is not something to undo: the engine records each one as a step ("Link Media"), so a project
        // just opened had Undo lit, and a tap on it took a file's link back to the previous run's address – "Undone",
        // nothing to see, and that clip read no file or the wrong one
        engine.tryExec("history.clear", JSONObject())
        silentSteps.clear()
        // ProRes sources: known before the players are built (they play from their intermediates)
        probeProRes(uris.values.toList())
        // leftovers (clips shorter than half a frame) from earlier versions are cleaned up
        if (sliverSnapshot()?.sliverIds()?.isNotEmpty() == true) group(Str.t(R.string.projectcontroller_undo_clean_slivers)) { sweepSlivers() }
    }

    private suspend fun sweepAfterOpen() {
        // intermediates of ProRes sources no project uses any more are deleted (big files)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { ProRes.sweep(context, projectRefs()) } }
        // what a process death left in the projects' files (once a run: nothing new is left while the app runs)
        if (!leftoversSwept) {
            leftoversSwept = true
            // (done before the project is handed over: an Undo step of this run may name a flow no saved file does)
            withContext(Dispatchers.IO) { runCatching { MotionFlow.sweep(context, projectDir) } }
            // (the open project's links read once the sweep has the lock: started here inside an open's lock, it waits)
            scope.launch { runCatching { store.sweepLeftovers({ openRefs() }) } }
        }
    }

    // ------------------------------------------------------------------ projects

    data class ProjectInfo(
        val id: String, val name: String, val modified: Long, val duration: Double,
        val width: Int, val height: Int, val fps: Double, val clips: Int, val thumb: java.io.File?,
    )

    /** The copy the engine keeps of a project saved in an older format ("<id> (schema v15 backup).fcproj"): not a project of its own. */
    private fun isSchemaBackup(name: String) = SCHEMA_BACKUP.matches(name)

    /** All saved projects, most recently modified first (including those archived before the projects page). */
    fun listProjects(): List<ProjectInfo> = projectDir.listFiles { f -> f.name.endsWith(".fcproj") && !isSchemaBackup(f.name) &&
        // (a delete a death cut short: being finished by the next sweep – M9, ProjectStore – not listed meanwhile)
        !File(projectDir, f.name.removeSuffix(".fcproj") + ".deleting").exists() }.orEmpty().map { f ->
        val id = f.name.removeSuffix(".fcproj")
        // (from its backup when it is damaged, as an opening reads it: the project was listed by its id, with no length)
        val meta = runCatching { SideFile.read(java.io.File(projectDir, "$id.media.json")).first.optJSONObject("meta") }.getOrNull()
        val name = meta?.optString("name").orEmpty().ifBlank {
            when {
                id == "aktuellt" -> Str.t(R.string.projectcontroller_my_project)
                id.startsWith("arkiv_") -> Str.t(R.string.projectcontroller_archive_name, id.removePrefix("arkiv_").let { st -> runCatching {
                    java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).parse(st)!!)
                }.getOrDefault(st) })
                else -> id
            }
        }
        ProjectInfo(
            id, if (id == currentId && currentName.isNotBlank()) currentName else name, meta?.optLong("modified") ?: f.lastModified(),
            meta?.optDouble("duration", 0.0) ?: 0.0, meta?.optInt("width") ?: 0, meta?.optInt("height") ?: 0,
            meta?.optDouble("fps", 0.0) ?: 0.0, meta?.optInt("clips") ?: 0, thumbFile(id).takeIf { it.exists() },
        )
    }.sortedByDescending { it.modified }

    private fun switchTo(id: String) {
        currentId = id
        prefs.edit().putString("current", id).apply()
    }

    /** Called with the edit lock held and restoring set. Never save a partially restored
     * snapshot over the damaged file. Leave startup pointing at it until the first real save. */
    private suspend fun recoverAfterOpenFailure(cause: Exception, blockedMessage: Int) {
        saveBlocked = true
        val id = store.reserve()
        try {
            clearFor(id, recovery = true)
            currentName = defaultName()
            refresh(force = true)
            check(snapshotProject == id && snapshot.sequence == null && snapshot.media.isEmpty())
            state.playhead = 0f
            saveBlocked = false
            saveProblem = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            se.gendut.klipp.CrashReport.note("project recovery failed: ${e.message}")
            saveProblem = Str.t(blockedMessage, cause.message.orEmpty())
            onMessage(saveProblem.orEmpty())
            return
        } finally {
            store.release(id)
        }
        onMessage(Str.t(R.string.projectcontroller_open_failed, cause.message.orEmpty()) + " · " +
            Str.t(R.string.projectcontroller_new_project, currentName))
    }

    /** Empty engine under a new project id: old addresses and file handles are released. */
    private suspend fun clearFor(id: String, recovery: Boolean = false) {
        state.live = null
        projectEpoch++
        captionHistory.saved = null
        titleHistory.saved = null
        readId = null
        snapshotOf = null
        if (recovery) engine.exec("file.newProject") else engine.tryExec("file.newProject")
        // (its open files are closed only now that the engine is emptied)
        projectSession.close()
        projectSession = ProjectSession()
        state.clipboard = null
        AudioRenders.forgetProject()
        if (recovery) currentId = id else switchTo(id)
        currentName = ""
        runCatching { onExtraRestore(JSONObject()) }
    }

    /** Save the current one and start a new one. Resolution/frame rate null = like the first clip. */
    fun newProject(spec: se.gendut.klipp.NewProjectSpec) =
        newProject(spec.name, spec.width, spec.height, spec.fps, spec.sampleRate, spec.mono, spec.export)

    /** Parameters for a new sequence, with the project's audio choices. */
    private fun newSeqParams(): JSONObject = pendingSeq.params(Str.t(R.string.projectcontroller_default_sequence_name))

    fun newProject(
        name: String = "", width: Int? = null, height: Int? = null, fps: Double? = null,
        sampleRate: Int = 48_000, mono: Boolean = false, export: ExportSettings? = null,
    ): kotlinx.coroutines.Job {
        // (before the switch asks for the lock: the clips go from this project, not from the same numbers in the next)
        state.finishRemovals()
        switching++; return scope.launch { try {
        if (restoring) return@launch
        // (before the save, also before a save that fails: an analysis for this project stops here – its result is
        // never finished into the next one)
        runCatching { onProjectLeaving() }
        saveJob?.cancel()
        editLock.withLock {
        // (what the leaving asked to finish in this project – a voice-over take stopped by the switch – is done first)
        if (!saveBeforeSwitchLocked()) return@launch
        // no saving while the engine switches projects (it would write the wrong content to the wrong file)
        // (its id as every new project's: [ProjectStore.reserve] – the time alone could be one a copy or import just took)
        val nid = store.reserve()
        restoring = true
        try {
            try { clearFor(nid) } finally { store.release(nid) }
            currentName = name.ifBlank { defaultName() }
            pendingSeq = PendingSequence(sampleRate, mono, fps?.takeIf { it.isFinite() && it >= 1.0 })
            if (name.isNotBlank() || pendingSeq != PendingSequence()) readId = nid
            export?.let { ExportSettings.save(context, currentId, it) }
            if (width != null && height != null) {
                engine.tryExec("file.newSequence", newSeqParams().put("width", width).put("height", height).put("fps", fps ?: 25.0))
            }
            saveBlocked = false
            refresh()
            state.playhead = 0f
        } finally {
            restoring = false
        }
        saveLocked()
        }
        onMessage(Str.t(R.string.projectcontroller_new_project, currentName))
    } finally { switching-- } } }

    /** Open a saved project (the current one is saved first). If that fails, the previous one is reopened. */
    fun openProject(id: String): kotlinx.coroutines.Job {
        // (before the switch asks for the lock: the clips go from this project, not from the same numbers in the next)
        state.finishRemovals()
        switching++; return scope.launch {
        // (a delete of this project tapped meanwhile waits for it, then finds it open and leaves it)
        try { store.exclusive {
        if (id == currentId || restoring) return@launch
        if (!File(projectDir, "$id.fcproj").exists()) { onMessage(Str.t(R.string.projectcontroller_project_missing)); return@launch }
        runCatching { onProjectLeaving() }
        saveJob?.cancel()
        editLock.withLock {
        // (what the leaving asked to finish in this project – a voice-over take stopped by the switch – is done first)
        if (!saveBeforeSwitchLocked()) return@launch
        val prev = currentId
        restoring = true
        try {
            clearFor(id)
            try {
                restoreNow()
                validateSources(full = true)
                saveBlocked = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // don't stay in an empty project under the new id – the next change would overwrite it
                clearFor(prev)
                try {
                    if (projectFile.exists()) { restoreNow(); validateSources(full = true) } else refresh()
                    saveBlocked = false
                    onMessage(Str.t(R.string.projectcontroller_open_failed, e.message.orEmpty()))
                } catch (e2: CancellationException) {
                    throw e2
                } catch (e2: Exception) {
                    recoverAfterOpenFailure(e, R.string.projectcontroller_open_failed_blocked)
                }
            }
        } finally {
            restoring = false
        }
        }
        } } finally { switching-- }
        projectsRevision++
        // MotionCam develops no project uses any more go; and a word when Klipp's files pass the user's limit
        withContext(Dispatchers.IO) {
            runCatching { McrawStore.clean(context, projectDir) }
            runCatching { StorageUse.check(context) }.getOrNull()
        }?.let { onMessage(it) }
    } }

    fun renameProject(id: String, name: String) = scope.launch {
        val f = java.io.File(projectDir, "$id.media.json")
        try {
            // (not after a delete: the name alone would be written back as a side file with no project)
            store.exclusive {
                // told under the lock: a project opened meanwhile takes the name as the open one, which its saves keep –
                // its side file written here would be saved over with the name it had
                if (id == currentId) { currentName = name; save(); return@exclusive }
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    if (!java.io.File(projectDir, "$id.fcproj").exists()) throw java.io.FileNotFoundException(Str.t(R.string.projectcontroller_project_missing))
                    val o = wholeSide(f)
                    o.put("meta", (o.optJSONObject("meta") ?: JSONObject()).put("name", name))
                    writeAtomic(f, o.toString(), bak = true)
                }
            }
        } catch (e: java.io.IOException) {
            onMessage(Str.t(R.string.projectcontroller_rename_failed_reason, e.message.orEmpty()))
        }
        projectsRevision++
    }

    /**
     * Project [id]'s two files as one generation to copy ([ProjectPair.forCopy]), the open project saved first – all
     * under [editLock], so no save replaces one of the files between the reads (only these small files are read here;
     * the media are packed after). Null, and said, when the open project's save failed: its newest work is in memory
     * only, and the files may be a half save's. The copies went on after any save – reported done – and read the two
     * files one after the other as they were on disk, unlocked: a new project file beside its predecessor's side file.
     */
    private suspend fun pairForCopy(id: String): ProjectPair.PairCopy? = editLock.withLock {
        if (id == currentId && !ProjectCopy.mayCopy(saveLocked())) {
            onMessage(Str.t(R.string.projectcontroller_copy_save_failed))
            return@withLock null
        }
        withContext(Dispatchers.IO) {
            ProjectPair.forCopy(File(projectDir, "$id.fcproj"), wholeSide(File(projectDir, "$id.media.json"))).also {
                // (copied as it is, as such a project also opens: refusing would leave no way to copy it at all)
                if (it.how == ProjectPair.Settled.UNMATCHED) se.gendut.klipp.CrashReport.note("copy of $id: its project file isn't its side file's, copied as it is")
            }
        }
    }

    /** The files a new project [id] was being made with – none were there before ([ProjectStore.reserve]). */
    private fun removeMade(id: String) {
        for (f in listOf(File(projectDir, "$id.fcproj"), File(projectDir, "$id.media.json"), thumbFile(id))) f.delete()
        projectDir.listFiles { f -> f.name.startsWith("$id.") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    /**
     * Writes a new project's files: its side file and thumbnail first, then its project file – what lists it – whole
     * (via a synced temporary file), so a project is only ever listed with its side file there.
     */
    private fun writeNew(id: String, project: ByteArray, side: JSONObject, thumb: ByteArray?) {
        writeAtomic(File(projectDir, "$id.media.json"), side.toString())
        thumb?.let { runCatching { thumbFile(id).writeBytes(it) } }
        SaveFaults.failIf(SaveFaults.At.NEW_PROJECT_FILE)
        val pf = File(projectDir, "$id.fcproj")
        val tmp = File.createTempFile(pf.name, ".tmp", projectDir)
        try {
            java.io.FileOutputStream(tmp).use { o -> o.write(project); o.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), pf.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }

    fun duplicateProject(id: String) = scope.launch {
        var nid = ""
        try {
            // read and written with no delete in between: the copy links the project's media, which a delete of the
            // project removed when it had looked for links before the copy was written. Made whole or not at all
            // ([ProjectStore.create]): a failed copy is removed before another operation can find it.
            store.create({ nid = store.reserve(); pairForCopy(id) }, { c ->
                withContext(Dispatchers.IO) {
                    val o = c.side
                    val meta = o.optJSONObject("meta") ?: JSONObject()
                    o.put("meta", meta.put("name", Str.t(R.string.projectcontroller_copy_name, meta.optString("name", Str.t(R.string.projectcontroller_project_fallback_name)))).put("modified", System.currentTimeMillis()))
                    writeNew(nid, c.project, o, thumbFile(id).takeIf { it.exists() }?.let { f -> runCatching { f.readBytes() }.getOrNull() })
                }
            }, undo = { removeMade(nid) }) ?: return@launch
            // (the copy exports as the project did – B09)
            ExportSettings.copyOwn(context, id, nid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // (what the copy made is already removed; the app doesn't crash)
            onMessage(Str.t(R.string.projectcontroller_duplicate_failed, reasonOf(e)))
        } finally {
            if (nid.isNotEmpty()) store.release(nid)
        }
        projectsRevision++
    }

    /** Deletes a project (not the open one). The video files on the phone aren't touched. */
    fun deleteProject(id: String) = scope.launch {
        // whether it is open is told under the lock, with the links read and the files removed: a copy, a restored
        // version or an open of it waits, or is waited for ([ProjectStore])
        val deleted = store.delete(id, mayDelete = { id != currentId }, open = { openRefs() }, isSchemaBackup = ::isSchemaBackup,
            // a thumbnail still being made from the project's last save would write its image back after the delete
            before = { thumbs.join() })
        if (!deleted) {
            onMessage(Str.t(when {
                store.isHeld(id) -> R.string.projectcontroller_delete_while_packing
                id == currentId -> R.string.projectcontroller_open_another_first
                else -> R.string.projectcontroller_delete_failed
            }))
            return@launch
        }
        // its own export settings go with it (B09)
        ExportSettings.forget(context, id)
        // the MotionCam develops only this project used
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { McrawStore.clean(context, projectDir) } }
        projectsRevision++
    }

    // ------------------------------------------------------------------ one project's caches (F0664)

    private fun openForCaches() = ProjectCaches.Open(currentId, openRefs())

    /** What clearing project [id]'s own caches would free ([ProjectCaches]); null when it can't be told. Main thread. */
    suspend fun projectCacheUse(id: String): se.gendut.klipp.ProjectCacheUse? =
        if (restoring) null else ProjectCaches.use(context.applicationContext, projectDir, id, ::openForCaches)

    /**
     * Clears the caches only project [id] uses. Under the store's lock and the edit lock, as an open takes them: a
     * project opened (or left) at the same time waits, and then finds the caches' indexes and files agreeing.
     */
    fun clearProjectCaches(id: String) = scope.launch {
        try {
            val freed = store.exclusive {
                editLock.withLock {
                    if (restoring) { onMessage(Str.t(R.string.project_cache_busy)); return@launch }
                    if (id != currentId && !File(projectDir, "$id.fcproj").exists()) {
                        onMessage(Str.t(R.string.projectcontroller_project_missing)); return@launch
                    }
                    ProjectCaches.clear(context.applicationContext, projectDir, id, ::openForCaches)
                }
            }
            onMessage(when {
                freed == null -> Str.t(R.string.project_cache_unknown)
                freed == 0L -> Str.t(R.string.project_cache_nothing)
                else -> Str.t(R.string.project_cache_cleared, freed / 1e6)
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMessage(Str.t(R.string.project_cache_failed, reasonOf(e)))
        }
        projectsRevision++
    }

    // ------------------------------------------------------------------ earlier versions

    /** A saved earlier version of a project: when, and how many clips it had. */
    data class ProjectVersion(val stamp: Long, val clips: Int, val duration: Double)

    private fun versionDir(id: String) = File(File(projectDir, "versions"), id)

    /**
     * A copy of the project as just saved, at most every [VERSION_EVERY_MS] while it is edited; the [VERSIONS_KEPT]
     * newest are kept. They don't touch the project itself – a damaged save or a regretted change can be gone back from.
     */
    private fun keepVersion(id: String, pf: File, mf: File) {
        VersionFiles.keep(versionDir(id), pf, mf, System.currentTimeMillis(), VERSION_EVERY_MS, VERSIONS_KEPT)
    }

    /** The project's earlier versions, newest first. */
    fun versions(id: String): List<ProjectVersion> =
        // (only whole versions – a project file with its side file, see VersionFiles)
        versionDir(id).let { dir -> VersionFiles.stamps(dir).map { stamp -> dir to stamp } }.map { (dir, stamp) ->
            val meta = runCatching { JSONObject(File(dir, "$stamp.media.json").readText()).optJSONObject("meta") }.getOrNull()
            ProjectVersion(stamp, meta?.optInt("clips") ?: 0, meta?.optDouble("duration", 0.0) ?: 0.0)
        }.sortedByDescending { it.stamp }

    /** Earlier version [stamp] of project [id] as a new project beside it (the project itself is left as it is). */
    fun restoreVersion(id: String, stamp: Long) = scope.launch {
        var nid = ""
        var restoredName = ""
        try {
            // read and written with no delete of the project in between (its version links the project's media); made
            // whole or not at all, as a copy is
            store.create({
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    nid = store.reserve()
                    val dir = versionDir(id)
                    File(dir, "$stamp.fcproj").readBytes() to wholeSide(File(dir, "$stamp.media.json"))
                }
            }, { (project, o) ->
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val meta = o.optJSONObject("meta") ?: JSONObject()
                    val time = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(stamp))
                    restoredName = Str.t(R.string.projectcontroller_version_name, meta.optString("name", Str.t(R.string.projectcontroller_project_fallback_name)), time)
                    o.put("meta", meta.put("name", restoredName).put("modified", System.currentTimeMillis()))
                    writeNew(nid, project, o, thumbFile(id).takeIf { it.exists() }?.let { f -> runCatching { f.readBytes() }.getOrNull() })
                }
            }, undo = { removeMade(nid) })
            // (exports as the project does now: versions keep no export settings of their own – B09)
            ExportSettings.copyOwn(context, id, nid)
            onMessage(Str.t(R.string.projectcontroller_version_restored, restoredName))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMessage(Str.t(R.string.projectcontroller_version_failed, reasonOf(e)))
        } finally {
            if (nid.isNotEmpty()) store.release(nid)
        }
        projectsRevision++
    }

    // ------------------------------------------------------------------ project packages (.klipp)

    /** Where an imported project's media files are unpacked. */
    private fun mediaDirOf(id: String) = File(File(context.filesDir, "media"), id)

    /** Progress (0..1) while a project package is written or read; null otherwise. */
    var packageFailure by mutableStateOf<se.gendut.klipp.PackageFailure?>(null)
    var packProgress by mutableStateOf<Float?>(null)
        private set
    /** What [packProgress] is the progress of – the operation and its project or file (F06: only "Copying… N %" was said). */
    var packWhat by mutableStateOf<String?>(null)
        private set

    /** A package operation asked for while another runs: said, not dropped without a word (F06). */
    private fun packBusy(): Boolean {
        if (packProgress == null) return false
        onMessage(Str.t(R.string.projectcontroller_pack_wait, packWhat.orEmpty()))
        return true
    }

    /** The project [id]'s name as listed. */
    private fun nameOfProject(id: String): String = if (id == currentId) currentName else runCatching { listProjects().firstOrNull { it.id == id }?.name }.getOrNull().orEmpty()

    private fun sizeOf(u: Uri): Long = runCatching {
        context.contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    }.getOrNull() ?: runCatching { context.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } }.getOrNull()?.takeIf { it > 0 } ?: 0L

    /** The size the provider lists for [u]; null when it lists none. */
    private fun listedSize(u: Uri): Long? = runCatching {
        context.contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    }.getOrNull()

    /** Where the earlier file a package replaces is copied while the new one is written ([PackagePublish]). */
    private val replaceDir get() = File(context.filesDir, "package-replace")

    /** Removes a file this export (or save) made itself – a document, or a plain file from the bridge. */
    private fun removeOurs(to: Uri) = runCatching {
        if (to.scheme == "file") to.path?.let { File(it).delete() }
        else android.provider.DocumentsContract.deleteDocument(context.contentResolver, to)
    }

    /**
     * [PackagePublish.replace]'s writes to [to]: the new file, then (when it didn't land) the earlier one put back. In
     * the test build [SaveFaults] can fail the first after 64 KB, end the app there, or fail the second.
     */
    private fun replaceOut(to: Uri): () -> java.io.OutputStream? {
        var n = 0
        return {
            if (++n > 1) SaveFaults.failIf(SaveFaults.At.PACKAGE_RESTORE)
            val out = context.contentResolver.openOutputStream(to, "wt")
            if (n == 1) out?.let(SaveFaults::packageOut) else out
        }
    }

    /** Replacing a file failed: [kept] = the earlier one couldn't be put back and is kept in the app. */
    private class ReplaceFailed(val kept: Boolean, cause: Exception) : java.io.IOException(cause)

    private fun reasonOf(e: Throwable?): String = when (e) {
        is PackageTooLarge -> Str.t(R.string.projectcontroller_package_too_large)
        is PackagePublish.EarlierUnreadable -> Str.t(R.string.projectcontroller_package_earlier_unreadable)
        is PackagePublish.NotLanded -> if (outOfSpace(e)) Str.t(R.string.projectcontroller_out_of_space) else Str.t(R.string.projectcontroller_package_write_failed)
        else -> if (outOfSpace(e)) Str.t(R.string.projectcontroller_out_of_space) else e?.message.orEmpty()
    }

    /** Progress callback that only updates the state once per percent (the copy loop calls it per 64 kB). */
    private fun progressOf(size: Long): (Long) -> Unit {
        var last = -1
        return { n -> val pc = if (size > 0) (n * 100 / size).toInt().coerceIn(0, 100) else 0; if (pc != last) { last = pc; packProgress = pc / 100f } }
    }

    /**
     * Writes project [id] as a package to [to] (a document the user chose). [withMedia]: the media files go in too, so
     * the project opens anywhere – otherwise only the links to them (fine on the same phone).
     */
    fun exportProject(id: String, withMedia: Boolean, to: Uri) = scope.launch {
        if (packBusy()) return@launch
        packageFailure = null
        // (with media: a dialog that also offers the project file alone; without, there is nothing less to offer)
        fun failed(msg: String) { if (withMedia) packageFailure = se.gendut.klipp.PackageFailure(id, nameOfProject(id), msg) else onMessage(msg) }
        // (set before the save waits: a second tap meanwhile doesn't start another)
        packWhat = Str.t(R.string.projectcontroller_pack_exporting, nameOfProject(id))
        packProgress = 0f
        // a file that was there before (the user chose to replace it) is never cut off or removed: the package is made
        // and checked beside it first, the earlier file is copied into the app, and when the new one doesn't land whole
        // the earlier one is put back – or, when even that fails, kept in the app to be saved from the projects page.
        // What was there is told by its first byte, not a listed size (a provider may list none, or 0)
        // A half-written file that this export created is no use and goes (a file that was there before is left) – but
        // never a package already read back whole, also when a cancellation lands as the IO work hands back
        // (its files and media stay while they are packed: a delete of it waits for the end – R03)
        var held = false
        try {
            store.hold(id); held = true
            val c = pairForCopy(id) ?: return@launch
            val w = PackagePublish.writeNew(kotlinx.coroutines.Dispatchers.IO,
                { PackagePublish.holdsBytes(listedSize(to)) { context.contentResolver.openInputStream(to) } },
                { replacing -> writePackage(id, c, withMedia, to, replacing) },
                { removeOurs(to) })
            onMessage(resourcesLeftOut(when {
                !withMedia -> Str.t(R.string.projectcontroller_exported)
                w.unreadable.isEmpty() -> Str.p(R.plurals.projectcontroller_exported_media, w.packed.size, w.packed.size)
                else -> Str.p(R.plurals.projectcontroller_exported_missing, w.unreadable.size, w.unreadable.size)
            }, w.missingResources.size))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReplaceFailed) {
            if (e.kept) projectsRevision++
            failed(Str.t(if (e.kept) R.string.projectcontroller_export_failed_earlier_kept else R.string.projectcontroller_export_failed_earlier_unchanged, reasonOf(e.cause)))
        } catch (e: Exception) {
            failed(Str.t(R.string.projectcontroller_export_project_failed, reasonOf(e)))
        } finally {
            if (held) store.unhold(id)
            packProgress = null; packWhat = null
        }
    }

    /**
     * Project [id] as a package in [to], read back and checked before it counts. [replacing]: [to] holds an earlier
     * file – the package is made and checked in the cache first, and replaces the earlier file through
     * [PackagePublish] (a [ReplaceFailed] when it doesn't land). Throws on any failure (the caller decides what to
     * remove). The project's files are [c], read as one generation ([pairForCopy]) – never the files on disk again
     * while the media are packed.
     */
    private fun writePackage(id: String, c: ProjectPair.PairCopy, withMedia: Boolean, to: Uri, replacing: Boolean): ProjectPackage.Written {
        // (a copy: the side file as read stays as the backup's fingerprint has it)
        val side = JSONObject(c.side.toString())
        side.put("exportSettings", ExportSettings.load(context, id).toJson())
        val a = side.optJSONArray("media") ?: JSONArray()
        val links = (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o -> runCatching { o.getLong("item") to Uri.parse(o.getString("uri")) }.getOrNull() } }
        val media = if (!withMedia) emptyList() else links.map { (item, u) -> ProjectPackage.Media(item, displayName(u)) { context.contentResolver.openInputStream(u) } }
        // the imported LUTs and fonts the project uses go in with it, with or without media: they are its look
        val resources = ProjectResources.files(ProjectResources.referenced(c.project, side), File(context.filesDir, "luts"), File(context.filesDir, "fonts"))
        val size = c.project.size.toLong() + resources.sumOf { it.size } + (if (withMedia) links.sumOf { sizeOf(it.second) } else 0L)
        fun pack(o: java.io.OutputStream) =
            ProjectPackage.write(o, c.project, side, thumbFile(id).takeIf { it.exists() }?.readBytes(), media, se.gendut.klipp.BuildConfigShim.version,
                resources = resources, progress = progressOf(size))
        fun check(i: java.io.InputStream) {
            val v = ProjectPackage.verify(i)
            if (!v.ok) throw java.io.IOException(Str.t(R.string.projectcontroller_package_verify_failed, v.problem.orEmpty()))
        }
        if (!replacing) {
            val out = context.contentResolver.openOutputStream(to, "wt") ?: throw java.io.IOException(Str.t(R.string.projectcontroller_package_write_failed))
            val written = out.use { pack(it) }
            // read back what landed in the chosen place: only a whole package counts as saved
            (context.contentResolver.openInputStream(to) ?: throw java.io.IOException(Str.t(R.string.projectcontroller_package_verify_failed, "cannot be read back"))).use { check(it) }
            return written
        }
        val tmp = File(context.cacheDir, "package_${System.currentTimeMillis()}.klipp")
        // (the earlier file's copy is not kept in the cache: the next start's sweep there could remove it before it is saved)
        val dir = replaceDir.apply { mkdirs() }
        PackagePublish.sweepParts(dir)
        val keep = File(dir, "${System.currentTimeMillis()}_${keptName(displayName(to))}")
        try {
            // room for the new package and the copy of the earlier file at once (one volume on a phone)
            val need = size + size / 20 + sizeOf(to) + 50_000_000L
            if (context.cacheDir.usableSpace < need || dir.usableSpace < need) throw java.io.IOException(Str.t(R.string.projectcontroller_package_no_space))
            val r = tmp.outputStream().use { pack(it) }
            tmp.inputStream().use { check(it) }
            // (the read-back must hold the checked package's own bytes: an earlier valid package left in place is not it)
            when (val p = PackagePublish.replace(tmp, keep, { context.contentResolver.openInputStream(to) }, replaceOut(to))) {
                PackagePublish.Result.Published -> Unit
                is PackagePublish.Result.Restored -> throw ReplaceFailed(false, p.cause)
                is PackagePublish.Result.Kept -> throw ReplaceFailed(true, p.cause)
            }
            return r
        } finally {
            tmp.delete()
        }
    }

    /** [msg], and that [n] of the project's imported LUTs and fonts couldn't go into the package (when any). */
    private fun resourcesLeftOut(msg: String, n: Int) = if (n == 0) msg else Str.p(R.plurals.projectcontroller_resources_left_out, n, msg, n)

    /** A file name for a kept copy of an earlier file called [name] (no folders in it, not too long). */
    private fun keptName(name: String): String = name.replace('/', '_').replace('\u0000', '_').take(120).ifBlank { "package.${ProjectPackage.EXT}" }

    /**
     * Earlier files a failed export couldn't put back, kept in the app: (key, the name the file had). Reads files:
     * call off the main thread.
     */
    fun keptPackages(): List<Pair<String, String>> = PackagePublish.kept(replaceDir).map { it.name to it.name.substringAfter('_') }

    private fun keptFile(key: String): File? = File(replaceDir, key).takeIf { key == File(key).name && it.isFile }

    /**
     * Saves kept file [key] to [to] (a document the user chose); the kept copy is removed only once the saved one is
     * read back whole. A file [to] held before is replaced as an export replaces one ([PackagePublish]).
     */
    fun saveKept(key: String, to: Uri) = scope.launch {
        if (packBusy()) return@launch
        packWhat = Str.t(R.string.projectcontroller_pack_saving_kept)
        packProgress = 0f
        try {
            // (a cancellation as the work hands back, after the kept copy is gone, never removes the verified save)
            PackagePublish.saveKept(
                kotlinx.coroutines.Dispatchers.IO,
                find = { keptFile(key) ?: throw java.io.FileNotFoundException(Str.t(R.string.projectcontroller_package_read_failed)) },
                holds = { PackagePublish.holdsBytes(listedSize(to)) { context.contentResolver.openInputStream(to) } },
                replace = { f ->
                    val dir = replaceDir.apply { mkdirs() }
                    PackagePublish.sweepParts(dir)
                    val keep = File(dir, "${System.currentTimeMillis()}_${keptName(displayName(to))}")
                    when (val p = PackagePublish.replace(f, keep, { context.contentResolver.openInputStream(to) }, replaceOut(to))) {
                        PackagePublish.Result.Published -> Unit
                        is PackagePublish.Result.Restored -> throw ReplaceFailed(false, p.cause)
                        is PackagePublish.Result.Kept -> throw ReplaceFailed(true, p.cause)
                    }
                },
                openOut = { context.contentResolver.openOutputStream(to, "wt") ?: throw java.io.IOException(Str.t(R.string.projectcontroller_package_write_failed)) },
                openIn = { context.contentResolver.openInputStream(to) ?: throw java.io.IOException(Str.t(R.string.projectcontroller_package_write_failed)) },
                notWhole = { java.io.IOException(Str.t(R.string.projectcontroller_package_write_failed)) },
                removeNew = { removeOurs(to) },
            )
            onMessage(Str.t(R.string.projectcontroller_kept_saved))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onMessage(Str.t(R.string.projectcontroller_kept_save_failed, reasonOf(if (e is ReplaceFailed) e.cause else e)))
        } finally {
            packProgress = null; packWhat = null
            projectsRevision++
        }
    }

    /** Removes kept file [key] (the user chose to). */
    fun dropKept(key: String) {
        keptFile(key)?.delete()
        projectsRevision++
    }

    /** The project's content as [Backups] fingerprints it, with the imported LUTs and fonts it uses. */
    private fun fingerprintOf(id: String): String {
        val project = File(projectDir, "$id.fcproj").let { f -> if (f.exists()) runCatching { f.readBytes() }.getOrNull() ?: ByteArray(0) else ByteArray(0) }
        // (only looked at: [readSide] keeps rescue copies of a damaged one – more each time the projects page asked)
        val side = runCatching { SideFile.read(File(projectDir, "$id.media.json")).first }.getOrNull()
        return Backups.fingerprint(project, side, Backups.resources(project, side, File(context.filesDir, "luts"), File(context.filesDir, "fonts")))
    }

    /** How project [id] stands with its backups (reads the project's files: call off the main thread). */
    fun backupStatus(id: String): Pair<Backups.Last?, Backups.Status> {
        val last = Backups.last(context, id)
        return last to Backups.status(last, fingerprintOf(id))
    }

    /**
     * Backs project [id] up, with its media, as a new file in the backup folder ([Backups]). The file is checked
     * before the backup counts; a failed one is removed and earlier backups are never touched.
     */
    fun backupProject(id: String, name: String) = scope.launch {
        if (packBusy()) return@launch
        val tree = Backups.folder(context) ?: return@launch
        // (set before the save waits: a second tap meanwhile doesn't start another)
        packWhat = Str.t(R.string.projectcontroller_pack_backing_up, name)
        packProgress = 0f
        var doc: Uri? = null
        // (the backup is recorded as the project's last: from then on it is a backup, kept whatever comes after – F128:
        // a cancellation as the work came back from the IO thread deleted the file the record still named)
        val recorded = java.util.concurrent.atomic.AtomicBoolean(false)
        // (its files and media stay while they are packed: a delete of it waits for the end – R03)
        var held = false
        try {
            store.hold(id); held = true
            val c = pairForCopy(id) ?: return@launch
            val now = System.currentTimeMillis()
            val file = se.gendut.klipp.ProjectPackageName.of(name, now)
            val outer = coroutineContext[kotlinx.coroutines.Job]
            val w = withContext(kotlinx.coroutines.Dispatchers.IO) {
                val d = try {
                    Backups.createIn(context, tree, file)
                } catch (e: SecurityException) {
                    throw FolderLost(e)
                } catch (e: java.io.FileNotFoundException) {
                    throw FolderLost(e)
                } catch (e: IllegalArgumentException) {
                    throw FolderLost(e)
                }
                doc = d
                val w = writePackage(id, c, withMedia = true, to = d, replacing = false)
                // what the backup holds (a project whose last whole pair is in .prev: that one – its status then
                // reads "changed" until a save makes the files whole again), with the LUTs and fonts as packed
                val fp = Backups.fingerprint(c.project, c.side, Backups.resources(c.project, c.side,
                    File(context.filesDir, "luts"), File(context.filesDir, "fonts"), packed = w.resourceSha))
                Backups.record(context, id, Backups.Last(now, file, fp, complete = w.unreadable.isEmpty() && w.missingResources.isEmpty()))
                recorded.set(true)
                // (test build: a cancellation arriving now – the withContext then ends in CancellationException)
                if (SaveFaults.hit(SaveFaults.At.CANCEL_AFTER_BACKUP)) outer?.cancel()
                w
            }
            projectsRevision++
            onMessage(resourcesLeftOut(if (w.unreadable.isEmpty()) Str.t(R.string.projectcontroller_backup_done, Backups.folderName(context, tree))
                else Str.t(R.string.projectcontroller_backup_incomplete, w.unreadable.size), w.missingResources.size))
        } catch (e: CancellationException) {
            if (!recorded.get()) doc?.let { d -> runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, d) } }
            else projectsRevision++
            throw e
        } catch (e: FolderLost) {
            Backups.clearFolder(context)
            projectsRevision++
            onMessage(Str.t(R.string.projectcontroller_backup_folder_lost))
        } catch (e: Exception) {
            // only the new file is removed (not once it is recorded); earlier backups were never opened
            if (!recorded.get()) doc?.let { d -> runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, d) } }
            onMessage(Str.t(R.string.projectcontroller_backup_failed, reasonOf(e)))
        } finally {
            if (held) store.unhold(id)
            packProgress = null; packWhat = null
        }
    }

    private class FolderLost(cause: Throwable) : Exception(cause)

    /** The backup folder's name, or null when none is chosen. */
    fun backupFolderName(): String? = Backups.folder(context)?.let { Backups.folderName(context, it) }

    fun setBackupFolder(tree: Uri) { Backups.setFolder(context, tree); projectsRevision++ }

    /**
     * Reads a package (from [from]) as a new project; its media files are unpacked into the app. A failed or cancelled
     * import removes what it made – a new project id, so nothing that was there before is touched.
     */
    fun importProject(from: Uri) = scope.launch {
        if (packBusy()) return@launch
        // (held until the project is in place: its media folder is made long before its files; taken in the same step
        // as the check above – nothing waits in between, so no second import or export starts meanwhile)
        val nid = store.reserve()
        val dir = mediaDirOf(nid)
        // the package's LUTs and fonts are unpacked here first, and put in place beside the app's own from there
        val resDir = File(context.cacheDir, "import_$nid")
        // the LUT and font files this import put in place
        var installed: ProjectResources.Installed? = null
        // what the import made goes again when it fails – until its project is in place: from then on it stays, also when
        // a cancellation lands as the work hands back, or the message after it fails
        val run = ImportRun()
        run.made { dir.deleteRecursively(); File(projectDir, "$nid.fcproj").delete(); File(projectDir, "$nid.media.json").delete(); thumbFile(nid).delete() }
        // (the name it was imported under, once it is in place)
        var imported: String? = null
        // the package's export settings: the project's own once it is in place
        var export: ExportSettings? = null
        packWhat = Str.t(R.string.projectcontroller_pack_importing, displayName(from))
        packProgress = 0f
        try {
            val name = withContext(kotlinx.coroutines.Dispatchers.IO) {
                val job = coroutineContext[kotlinx.coroutines.Job]
                val size = sizeOf(from)
                // media are stored as they are: unpacked, about the package's size
                if (size > 0 && File(context.filesDir, "media").apply { mkdirs() }.usableSpace < size + (100L shl 20)) throw ProjectPackage.NoSpace()
                val u = (context.contentResolver.openInputStream(from) ?: throw java.io.IOException(Str.t(R.string.projectcontroller_package_read_failed)))
                    .use {
                        val shown = progressOf(size)
                        // (test build: the app dying mid-unpack, as the memory killer can)
                        ProjectPackage.read(it, dir, check = { job?.ensureActive() }, resDir = resDir,
                            progress = { n -> shown(n); if (n >= 1L shl 20) SaveFaults.killIf(SaveFaults.At.KILL_IN_UNPACK) })
                    }
                // (a package from a newer Klipp: refused before anything of it is put in place)
                requireReadable(u.side)
                // the LUTs and fonts, before the project's files: never over a different file of the same name – the
                // project then names the one it got
                val inst = ProjectResources.install(u.resources, File(context.filesDir, "luts"), File(context.filesDir, "fonts"), ProjectResources::valid)
                installed = inst
                run.made { ProjectResources.remove(inst.created) }
                val side = ProjectPackage.relink(u.side, u.media.mapValues { Uri.fromFile(it.value).toString() })
                ProjectResources.renameLuts(side, inst.luts)
                val project = ProjectResources.renameFonts(u.project, inst.fonts)
                export = side.optJSONObject("exportSettings")?.let { ExportSettings.fromJson(it) }
                side.remove("exportSettings")
                val meta = side.optJSONObject("meta") ?: JSONObject()
                // the same name as a project already here (e.g. imported back to the phone it came from): told apart
                val n0 = meta.optString("name").ifBlank { Str.t(R.string.projectcontroller_project_fallback_name) }
                val taken = listProjects().map { it.name }.toSet()
                meta.put("name", if (n0 in taken) Str.t(R.string.projectcontroller_imported_name, n0) else n0)
                side.put("meta", meta.put("modified", System.currentTimeMillis()))
                Triple(meta.getString("name"), u.missing, u.missingResources + inst.failed) to Triple(project, side, u.thumb)
            }.let { (name, made) ->
                val (project, side, thumb) = made
                val inst = installed!!
                // the project put in place under the projects' lock, whole or not at all ([ProjectStore.publish]): the
                // unpacking above ran without it
                store.exclusive {
                    store.publish({
                        withContext(kotlinx.coroutines.Dispatchers.IO) {
                            // (the side file stamped for the project file as written – renamed fonts change its bytes)
                            ProjectPair.writeImported(File(projectDir, "$nid.fcproj"), File(projectDir, "$nid.media.json"), project, side,
                                { f, t -> writeAtomic(f, t); SaveFaults.killIf(SaveFaults.At.KILL_IN_IMPORT) })
                            // (saved with the project, not before it: a failed import left them for its id; and never as
                            // the settings new projects start from – an import isn't a choice of yours)
                            export?.let { e -> run.made { ExportSettings.forget(context, nid) }; ExportSettings.save(context, nid, e, last = false) }
                            thumb?.let { runCatching { thumbFile(nid).writeBytes(it) } }
                            // (only now the stores read them: an import that fails before leaves them as they were)
                            LutStore.installed(inst.luts.values)
                            Fonts.installed(inst.fonts.values)
                            run.inPlace()
                        }
                    }, undo = { removeMade(nid) })
                }
                imported = name.first
                name
            }
            projectsRevision++
            val msg = if (name.second > 0) Str.t(R.string.projectcontroller_imported_incomplete, name.first, name.second) else Str.t(R.string.projectcontroller_imported, name.first)
            onMessage(if (name.third > 0) Str.p(R.plurals.projectcontroller_resources_not_brought, name.third, msg, name.third) else msg)
        } catch (e: CancellationException) {
            run.failed()
            throw e
        } catch (e: Exception) {
            // (failed after the project was put in place: it is there, and listed)
            if (!run.failed()) { projectsRevision++; runCatching { onMessage(Str.t(R.string.projectcontroller_imported, imported.orEmpty())) }; return@launch }
            onMessage(Str.t(R.string.projectcontroller_import_project_failed, when (e) {
                is ProjectPackage.NewerFormat -> Str.t(R.string.projectcontroller_package_newer)
                is ProjectPackage.NotAPackage -> Str.t(R.string.projectcontroller_not_a_package)
                is ProjectPackage.NoSpace -> Str.t(R.string.projectcontroller_import_no_space)
                else -> reasonOf(e)
            }))
        } catch (e: OutOfMemoryError) {
            // (the limits follow the heap, but not what else holds it at the moment: refused like a package too large,
            // and what the import made is removed, instead of the app going down with half a project left)
            if (!run.failed()) { projectsRevision++; return@launch }
            onMessage(Str.t(R.string.projectcontroller_import_project_failed, Str.t(R.string.projectcontroller_package_too_large)))
        } finally {
            runCatching { resDir.deleteRecursively() }
            store.release(nid)
            packProgress = null; packWhat = null
        }
    }

    /** A manual resize and all its dependent writes belong to the same undo step. Called under toTheEnd. */
    private suspend fun formatStep(label: Int, edit: suspend () -> Unit): Boolean {
        var uncertain = false
        return undoStep(stepEngine(label), onRollbackUncertain = { uncertain = true }) {
            runCatching { edit() }
        }.onFailure {
            val message = if (uncertain) R.string.projectcontroller_format_partial else R.string.projectcontroller_change_failed
            onMessage(Str.t(message, friendly(it.message)))
        }.isSuccess
    }

    /** Project settings: resolution, frame rate, audio sample rate. */
    fun setSequenceSettings(width: Int, height: Int, fps: Double, sampleRate: Int?, scaleMotion: Boolean = false, fill: Boolean? = null,
                            /** The project's Fill / Fit before this change, when the change sets it too (see [fitStep]). */
                            fitWas: Boolean? = null) = launchProjectEdit(toEnd = true) {
        val top = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
        val old = snapshot.sequence?.let { it.width to it.height }
        val before = snapshot.sequence?.video.orEmpty().flatMap { it.clips }
        val p = JSONObject().put("width", width).put("height", height).put("fps", fps).put("scaleMotion", scaleMotion)
        sampleRate?.let { p.put("sampleRate", it) }
        val q0 = snapshot.sequence
        // (the clips' sizes for the refit, read before anything is changed)
        val sizes = if (old != null && fill != null) sizesFor(before) else emptyMap()
        // (whether the engine took the change: only then is it confirmed and the clips refitted – a refused change was
        // said, then overwritten by "now W×H at F fps" with the values asked for; the alpha.14 review's B11)
        var ok = false
        if (q0 == null) engine.tryExec("file.newSequence", newSeqParams().put("width", width).put("height", height).put("fps", fps).apply { sampleRate?.let { put("sampleRate", it) } })
            .onFailure { onMessage(Str.t(R.string.projectcontroller_change_failed, friendly(it.message))) }.onSuccess { ok = true }
        else ok = formatStep(R.string.projectcontroller_undo_sequence_settings) {
            engine.exec("sequence.settings", p)
            moveWithFrame(q0, width, height, strict = true)
            titlesWithFrame(q0, width, height, strict = true)
            if (old != null && fill != null) refitClips(before, sizes, old.first, old.second, width, height, fill)
        }
        refresh()
        if (!ok) {
            // (the project's Fill / Fit, set with the change, goes back with it)
            if (fitWas != null && fill != null && fitWas != fill) { ProjectFit.fill = fitWas; requestSave() }
            return@launchProjectEdit
        }
        if (fill != null && fitWas != null) fitStep(top, fitWas, fill)
        // (chosen by hand: a video imported later leaves it – undone, the format is open again)
        openFormat?.let { was ->
            openFormat = null
            val now = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
            if (now != null && now != top) state.alsoToStep(now, { openFormat = was; requestSave() }, { openFormat = null; requestSave() })
        }
        // (what the sequence is now, as the engine has it)
        val q = snapshot.sequence
        onMessage(Str.t(R.string.projectcontroller_sequence_now, q?.width ?: width, q?.height ?: height, "%.3f".format(snapshot.fps).trimEnd('0').trimEnd(',', '.')))
    }

    /**
     * The clips fill the frame (cropped) or fit inside it (bars), the frame unchanged – one undo step, and the project's
     * setting ([was] → [fill]) with it ([fitStep]).
     */
    fun refitToFrame(fill: Boolean, was: Boolean = !fill) = launchProjectEdit(toEnd = true) {
        val top = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
        snapshot.sequence?.let { q ->
            val clips = q.video.flatMap { it.clips }
            val sizes = sizesFor(clips)
            val ok = formatStep(if (fill) R.string.projectsscreen_clips_fill else R.string.projectsscreen_clips_fit) {
                refitClips(clips, sizes, q.width, q.height, q.width, q.height, fill)
            }
            refresh()
            if (!ok) {
                ProjectFit.fill = was
                requestSave()
                return@launchProjectEdit
            }
        }
        fitStep(top, was, fill)
    }

    /**
     * The project's Fill / Fit setting, changed with the clips' scales: undone and redone with the engine step that
     * changed them (the one made since [topBefore]) – or, when no clip's scale changed, as a step of its own. The
     * setting was set and saved apart from the scales, with no step: undo took the clips back to fitted, the project
     * still said Fill, and the next clip put in was filled.
     */
    private suspend fun fitStep(topBefore: Long?, was: Boolean, now: Boolean) {
        if (was == now) return
        val undo = { ProjectFit.fill = was; requestSave() }
        val redo = { ProjectFit.fill = now; requestSave() }
        val top = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
        if (top != null && top != topBefore) state.linkToStep(top, undo, redo)
        else state.recordSide(Str.t(if (now) R.string.projectsscreen_clips_fill else R.string.projectsscreen_clips_fit), undo, redo)
    }

    /**
     * The clips' scale after a new frame [w1]×[h1] (from [w0]×[h0]): a clip's Scale 100 % is its picture fitted into the
     * frame, so [fill] scales a clip that was fitted or filling to fill the new frame (cropped – the cinema crop), else to
     * fit it (bars); a clip whose scale moves has every keyframe scaled alike. A scale set by hand stays as it is
     * (positions are moved by FormatChange). The engine's own "scale motion" isn't used: it scales Scale as if it were in source pixels.
     */
    private suspend fun refitClips(clips: List<ClipSnap>, sizes: Map<Long, Pair<Int, Int>?>, w0: Int, h0: Int, w1: Int, h1: Int, fill: Boolean) {
        for (wr in FormatChange.refitWrites(clips, sizes, w0, h0, w1, h1, fill)) {
            if (wr.keys.isEmpty()) engine.exec("effects.setParam", JSONObject().put("clip", wr.clip).put("effect", "motion").put("param", "scale").put("value", wr.static))
            else for ((mt, v) in wr.keys) engine.exec("effects.setKeyframe", JSONObject().put("clip", wr.clip).put("effect", "motion").put("param", "scale")
                .put("mediaTime", mt).put("value", v))
        }
    }

    /**
     * The picture sizes [refitClips] needs, by item, read off the main thread ([PictureSizes.byItem]) – before the
     * refit's group opens, so a slow or cancelled read leaves no half-made step. (The addresses are looked up here,
     * on the caller's thread, where the item map is kept.)
     */
    private suspend fun sizesFor(clips: List<ClipSnap>): Map<Long, Pair<Int, Int>?> =
        pictureSizes.byItem(clips.filter { it.text == null }.map { it.item }.distinct().associateWith { uriOf(it) }, Dispatchers.IO)

    /**
     * The project fills the frame ([ProjectFit]): new video clips placed as fitted (Scale 100 %) are scaled to fill it,
     * as part of the edit that added them – one undo step with it. [step]: the undo step that added them. The caller
     * holds [editLock]: within the adding edit the scales join its step (or its open group). Reached later instead
     * ([fillNewClips]), they join that step only if it is still the latest – another edit may have got the lock first,
     * and "the latest step" was then that edit's: its undo took the fill off clips it had nothing to do with. Then the
     * fill is a step of its own. True if a scale was set.
     */
    private suspend fun fillClips(ids: List<Long>, step: Long?): Boolean {
        // (asked now, not when the clips were seen: the setting may have been changed since)
        if (!ProjectFit.fill) return false
        val q = snapshot.sequence ?: return false
        val todo = ids.mapNotNull { id -> find(id)?.takeIf { (c, _, audio) -> !audio && c.text == null && !c.kf.containsKey(KfKeys.SCALE) && kotlin.math.abs(c.scale - 100.0) < 0.5 }?.first }
        if (todo.isEmpty()) return false
        val scales = withContext(Dispatchers.IO) {
            todo.mapNotNull { c ->
                val sz = itemPictureSize(c.item) ?: return@mapNotNull null
                val fx = q.width.toDouble() / sz.first; val fy = q.height.toDouble() / sz.second
                (c.id to 100.0 * maxOf(fx, fy) / minOf(fx, fy)).takeIf { it.second > 100.05 }
            }
        }
        if (scales.isEmpty()) return false
        val latest = runCatching { engine.snapshot().undoIds.lastOrNull() }.getOrNull()
        val joins = FillStep.joins(step, latest)
        engine.tryExec("klipp.beginGroup", JSONObject().put("withLast", joins))
        try {
            for ((id, s) in scales) engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", "motion").put("param", "scale").put("value", s))
        } finally {
            withContext(NonCancellable) { engine.tryExec("klipp.endGroup", if (joins) JSONObject() else JSONObject().put("label", Str.t(R.string.projectsscreen_clips_fill))) }
        }
        return true
    }

    /** [fillClips] for clips seen outside an edit's own lock: right after, under the lock. */
    private fun fillNewClips(ids: List<Long>, step: Long?) = scope.launch { editLock.withLock { if (fillClips(ids, step)) refresh() } }

    /** The largest picture among the timeline's video clips (rotation applied), from their files – the cinema formats' base. */
    suspend fun largestSource(): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        snapshot.sequence?.video.orEmpty().flatMap { it.clips }.filter { it.text == null }.map { it.item }.distinct()
            .mapNotNull { itemPictureSize(it) }.maxByOrNull { it.first.toLong() * it.second }
    }

    private fun itemPictureSize(item: Long): Pair<Int, Int>? = pictureSizes.of(uriOf(item))

    /** A video clip's (or still's) picture size as shown – its rotation applied – read from its file; null = unknown or a title. */
    suspend fun clipPictureSize(clipId: Long): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        val item = snapshot.sequence?.video.orEmpty().flatMap { it.clips }.firstOrNull { it.id == clipId && it.text == null }?.item
            ?: return@withContext null
        itemPictureSize(item)
    }
    /** The pictures' sizes by file (PictureSizes: not by item id, which another project or an Undo reuses). */
    private val pictureSizes = PictureSizes(::pictureSize)

    private fun pictureSize(u: Uri): Pair<Int, Int>? {
        val video = runCatching {
            val m = android.media.MediaMetadataRetriever()
            try {
                m.setSource(context, u)
                val w = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                val h = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                val rot = m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (w == null || h == null) null else if (rot % 180 != 0) h to w else w to h
            } finally { m.release() }
        }.getOrNull()
        // a still: its bounds (stills are stored upright on import)
        return (video ?: runCatching {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
            if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
        }.getOrNull())?.takeIf { it.first > 0 && it.second > 0 }
    }

    /** Linked selection on/off (the engine doesn't save it in the project, so it goes in the side file). */
    fun setLinkedSelection(on: Boolean) = launchProjectEdit {
        engine.tryExec("sequence.linkedSelection", JSONObject().put("on", on)).onFailure { onMessage(friendly(it.message)) }
        refresh()
    }

    /**
     * Speed ramp: the clip is split into short pieces with stepwise changing speed along a smooth curve (the engine has one
     * fixed speed per clip – this way the ramp works the same in playback, audio and export), kept together as one
     * compound clip. One undo step.
     */
    fun speedRamp(clipId: Long, ramp: SpeedRamp) = launchProjectEdit { speedRampNow(clipId, ramp) }

    /** What a speed ramp has done: the new clips, whether they were grouped, and the engine's complaint. */
    private class RampRun {
        var grouped = false
        var made = emptyList<Long>()
        var failed: String? = null
    }

    private suspend fun speedRampNow(clipId: Long, ramp: SpeedRamp) {
        val run = RampRun()
        // all of the ramp or none: a piece the engine refused (a title on a sync-locked track in the way) left the clip
        // cut in pieces, some at their new speed and some not
        val top = undoTop() ?: return
        // (magnetic: what follows on the storyline moves on with what hangs on it, as after a speed change)
        val pre = if (state.magnetic) magNow() else null
        group(Str.t(R.string.projectcontroller_undo_speed_ramp)) { rampInGroup(clipId, ramp, pre, run) }
        run.failed?.let { rollBackTo(top); run.made = emptyList(); onMessage(friendly(it)) }
        refresh()
        // the pieces keep the clip's grade, key and the rest – handed on after the timeline is read, not before: the read
        // takes a grade found on a new clip's id for a leftover of an older clip and clears it, so handed on inside the
        // edit every piece but the first came out ungraded
        if (run.made.isNotEmpty()) onSplit(clipId, run.made)
        // (the clip was selected alone: now the ramp is)
        if (run.grouped && state.selected == clipId) state.lassoSelect(setOf(clipId))
    }

    /** The ramp's engine steps, inside its undo group. */
    private suspend fun rampInGroup(clipId: Long, ramp: SpeedRamp, pre: se.gendut.klipp.MagTimeline?, run: RampRun) {
        val q0 = snapshot.sequence ?: return
        val tracks = q0.video + q0.audio
        val tr = tracks.firstOrNull { t -> t.clips.any { it.id == clipId } } ?: return
        val c = tr.clips.first { it.id == clipId }
        val plan = SpeedRamp.plan(ramp, c.start, c.duration, c.speed)
        if (plan.speeds.size < 2) return
        val before = tracks.flatMap { it.clips }.map { it.id }.toSet()
        val q = splitForRamp(q0, tr.id, plan.cuts, run) ?: return
        val all = (q.video + q.audio).flatMap { it.clips }
        val pieces = (q.video + q.audio).first { it.id == tr.id }.clips.filter { it.start >= c.start - 1e-4 && it.start < c.start + c.duration - 1e-4 }.sortedBy { it.start }
        run.made = all.map { it.id }.filter { it !in before }
        if (!applyRampSpeeds(plan, pieces, all, run)) return
        // (on tracks the captions after the clip go along – see rippleCaptions)
        run.failed = rampFollow(clipId, c, pieces, pre)
        if (run.failed != null) return
        // the ramp as one compound clip: a tap on a piece selects them all, and the ramp is moved, copied and deleted
        // as one – its pieces (a dozen and more, a quarter of a second each) were loose clips to keep together by
        // hand, and one left behind or moved alone broke the ramp. A clip that was in a compound clip keeps that one
        if (c.group == null && pieces.size > 1) groupRamp(pieces, run)
    }

    /**
     * Split at every speed change (the clip lying there at that moment – a split creates new ids). The engine's state is
     * read directly (not refresh: no intermediate states to the screen or the save mid-group). Null: the engine refused.
     */
    private suspend fun splitForRamp(q0: SequenceSnap, trackId: Long, cuts: List<Double>, run: RampRun): SequenceSnap? {
        var cur = q0
        for (t in cuts) {
            val at = (cur.video + cur.audio).firstOrNull { it.id == trackId }?.clips?.firstOrNull { t > it.start + 1e-4 && t < it.start + it.duration - 1e-4 } ?: continue
            engine.tryExec("timeline.razor", JSONObject().put("time", frameTicks(t)).put("clip", at.id)).complaint()?.let { run.failed = it; return null }
            cur = engine.snapshot().sequence ?: break
        }
        return cur
    }

    /** Speed per piece (back to front, so ripple doesn't move pieces that haven't got their speed yet). False: refused. */
    private suspend fun applyRampSpeeds(plan: SpeedRamp.Plan, pieces: List<ClipSnap>, all: List<ClipSnap>, run: RampRun): Boolean {
        for ((i, p) in pieces.withIndex().reversed()) {
            val speed = plan.speeds.getOrNull(i) ?: continue
            val ids = JSONArray().put(p.id)
            // linked audio (same link group, same start) gets the same speed
            p.link?.let { l -> all.filter { it.id != p.id && it.link == l && kotlin.math.abs(it.start - p.start) < 1e-3 }.forEach { ids.put(it.id) } }
            engine.tryExec("clip.speedDuration", JSONObject().put("clips", ids).put("speed", speed).put("reverse", p.reverse).put("ripple", true)).complaint()?.let { run.failed = it; return false }
        }
        return true
    }

    /** What comes after the ramped clip [c] follows its new length. Returns the engine's complaint, or null. */
    private suspend fun rampFollow(clipId: Long, c: ClipSnap, pieces: List<ClipSnap>, pre: se.gendut.klipp.MagTimeline?): String? =
        if (pre == null) pieces.lastOrNull()?.let { rippleCaptions(it.id, c.start, c.start + c.duration, Ripple.SPEED) }
        else if (pre.leadOf(clipId) != clipId) null
        else pieces.lastOrNull()?.let { clipSnap(it.id, engine.snapshot()) }?.let { last ->
            followStoryline(pre.trim(clipId, false, (last.start + last.duration - c.start - c.duration).toFloat()), pre.primary)
        }

    private suspend fun groupRamp(pieces: List<ClipSnap>, run: RampRun) {
        engine.tryExec("timeline.select", JSONObject().put("clips", JSONArray().apply { pieces.forEach { put(it.id) } }).put("linked", true))
            .complaint()?.let { run.failed = it; return }
        engine.tryExec("clip.group", JSONObject()).complaint()?.let { run.failed = it; return }
        run.grouped = true
    }

    /** The magnetic model of the engine's timeline as it is now. */
    private suspend fun magNow(): se.gendut.klipp.MagTimeline {
        val snap = engine.snapshot()
        val rows = rowsOf(snap)
        return se.gendut.klipp.magTimelineOf(toUi(snap, rows), rows, transitionsOf(snap), state.magSide, captionsOf(snap))
    }

    /**
     * Magnetic timeline: after an edit the engine made on the storyline itself (a speed change, a freeze frame), the
     * connected clips and captions go where [plan] (made from the timeline before it) puts them – those hanging on the
     * clips after it move on with them. Inside the edit's group.
     */
    private suspend fun followStoryline(plan: se.gendut.klipp.MPlan?, primary: Set<Long>): String? {
        // (no words are gone: a freeze frame or another speed, not a trim – every caption keeps its place in the order)
        val p = plan?.connectedOnly(primary)?.copy(captionsCut = emptySet()) ?: return null
        val err = try { carryOut(p) } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message ?: Str.t(R.string.projectcontroller_edit_failed) }
        if (err != null) se.gendut.klipp.CrashReport.note("magnetic follow failed: $err")
        return err
    }

    fun setSpeed(clipId: Long, percent: Double) = speedEdit(clipId) { percent }

    /**
     * Fit to a length: the speed at which the clip is [seconds] long, to the frame – from the engine's own length and
     * speed (the screen's are rounded: the clip would end a hair off the frame, and what follows it with it). Outside
     * the speeds the app sets, nothing is changed and the user is told.
     */
    fun fitLength(clipId: Long, seconds: Double) = speedEdit(clipId) { c ->
        val fps = snapshot.fps.takeIf { it > 0.0 } ?: 25.0
        val want = (Math.round(seconds * fps) / fps).coerceAtLeast(1.0 / fps)
        val p = c?.let { se.gendut.klipp.SpeedFit.percentFor(it.duration, abs(it.speed), want) }
        if (p == null || !se.gendut.klipp.SpeedFit.allowed(p)) {
            onMessage(Str.t(R.string.speed_range, se.gendut.klipp.SpeedFit.MIN.toInt(), se.gendut.klipp.SpeedFit.MAX.toInt()))
            null
        } else p
    }

    /** A speed for the clip (percent, from [percentOf] – asked inside the edit, of the clip as it is then; null = none). */
    private fun speedEdit(clipId: Long, percentOf: (ClipSnap?) -> Double?) = launchProjectEdit {
        val c = clipSnap(clipId)
        val percent = percentOf(c) ?: return@launchProjectEdit
        // (a clip played in reverse stays reversed: the engine's command sets both, and left out, reverse is off – a
        // reversed clip given another speed played forward again)
        val reverse = c?.reverse ?: false
        if (c != null && state.magnetic) {
            // magnetic: the clip and its linked sound get the speed; what follows on the storyline moves on (or back) with
            // what hangs on it, as a trim of the clip's end by the change in length would move it
            val pre = magNow()
            val all = engine.snapshot().sequence?.let { q -> q.video + q.audio }?.flatMap { it.clips }.orEmpty()
            val ids = JSONArray().put(clipId)
            if (pre.leadOf(clipId) == clipId) c.link?.let { l -> all.filter { it.id != clipId && it.link == l && abs(it.start - c.start) < 1e-3 }.forEach { ids.put(it.id) } }
            val top = undoTop() ?: return@launchProjectEdit
            var failed: String? = null
            group(Str.t(R.string.projectcontroller_undo_speed)) {
                failed = engine.tryExec("clip.speedDuration", JSONObject().put("clips", ids).put("speed", percent).put("reverse", reverse).put("ripple", true)).complaint()
                if (failed != null) return@group
                val now = engine.snapshot().sequence?.let { q -> q.video + q.audio }?.flatMap { it.clips }?.firstOrNull { it.id == clipId }
                if (now != null && pre.leadOf(clipId) == clipId) failed = followStoryline(pre.trim(clipId, false, (now.duration - c.duration).toFloat()), pre.primary)
            }
            failed?.let { rollBackTo(top); onMessage(friendly(it)) }
            refresh()
            return@launchProjectEdit
        }
        // (on tracks the captions after the clip go along – see rippleCaptions)
        val top = undoTop() ?: return@launchProjectEdit
        var failed: String? = null
        group(Str.t(R.string.projectcontroller_undo_speed), on = c != null && !state.magnetic) {
            failed = engine.tryExec("clip.speedDuration", JSONObject().put("clips", JSONArray().put(clipId)).put("speed", percent).put("reverse", reverse).put("ripple", true)).complaint()
            if (failed == null && c != null && !state.magnetic) failed = rippleCaptions(clipId, c.start, c.start + c.duration, Ripple.SPEED)
        }
        failed?.let { rollBackTo(top); onMessage(friendly(it)) }
        refresh()
    }

    // ------------------------------------------------------------------ markers, targets, tracks

    fun addMarker(atSec: Float) = launchProjectEdit {
        engine.tryExec("markers.add", JSONObject().put("target", "program").put("time", frameTicks(atSec.toDouble())))
            .onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_add_marker_failed)) }
        refresh()
    }

    /** Remove the marker at [atSec] (the nearest one, within half a frame). */
    fun removeMarker(atSec: Float) = launchProjectEdit {
        val m = snapshot.sequence?.markers?.minByOrNull { abs(it.time - atSec) }?.takeIf { abs(it.time - atSec) < 0.5 / snapshot.fps }
        if (m != null) {
            engine.tryExec("markers.delete", JSONObject().put("target", "program").put("marker", m.id)).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    /** Remove all the sequence's markers (one undo step). */
    fun clearMarkers() = run("markers.clearAll", JSONObject().put("target", "program"))

    /**
     * Markers on the beat of the clip's sound, within the clip (one undo step). The sound is the one the clip plays: its
     * stream and channels (F129: the file's first stream, all channels mixed, was analysed – a camera file's other
     * microphone, say). The beats are found in source time and placed by the clip as it is when they land: a clip moved or
     * trimmed meanwhile gets them where its sound now plays; one relinked or removed, or another project, gets none (F121).
     */
    fun addBeatMarkers(clipId: Long) = scope.launch {
        val (c, _, _) = find(clipId) ?: return@launch
        val epoch = projectEpoch
        val file = uriOf(c.item) ?: return@launch
        val pick = AudioChannels.played(file, c.layoutItem?.let { uriOf(it) } ?: file, c.audioStream, c.sourceChannels)
        if (pick == null) { onMessage(Str.t(R.string.beats_not_ready)); return@launch }
        val speed = kotlin.math.abs(c.speed).coerceAtLeast(0.01)
        // the beat network over the part of the file the clip uses (the level-rise finder if it can't run – it reads
        // the file's first stream: only for a clip that plays that)
        val a = c.sourceIn; val b = c.sourceIn + c.duration * speed
        val net = runCatching { BeatNet.detect(context, SpeechAudio.decode(context, pick.uri, a, b, BeatNet.RATE, pick.picks, pick.layout)) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        val found = net?.beats?.map { it + a } ?: if (pick.uri == file && pick.picks.isEmpty()) run {
            val peaks = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Peaks.load(context, file) }
            peaks?.let { Beats.detect(it) }.orEmpty()
        } else emptyList()
        editLock.withLock {
            if (!se.gendut.klipp.AnalysisGuard.sameLoad(epoch, projectEpoch)) return@withLock
            val now = find(clipId)?.first
            if (!beatsStillFit(c, file, now, now?.let { uriOf(it.item) })) { onMessage(Str.t(R.string.beats_changed)); return@withLock }
            val times = beatTimes(found, now!!)
            if (times.isEmpty()) { onMessage(Str.t(R.string.beats_none)); return@withLock }
            val tried = times.take(MAX_BEAT_MARKERS)
            var added = 0
            group(Str.t(R.string.beats_undo)) {
                for (t in tried) if (engine.tryExec("markers.add", JSONObject().put("target", "program").put("time", frameTicks(t))).isSuccess) added++
            }
            refresh()
            onMessage(when (added) {
                0 -> Str.t(R.string.projectcontroller_add_marker_failed)
                tried.size -> Str.t(R.string.beats_added, added)
                else -> Str.t(R.string.beats_partial, added, tried.size)
            })
        }
    }

    /** Choose which track the source's video (V) or audio (A) goes on for insert/overwrite. */
    fun setTarget(uiTrack: Int) = launchProjectEdit {
        engine.tryExec("timeline.setTargeting", JSONObject().put("track", engineTrack(uiTrack)).put("targeted", true).put("sourcePatch", true))
            .onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_target_failed)) }
        refresh()
    }

    /** Track volume (dB), mute and solo for audio tracks 0..2 (A1..A3). */
    fun setAudioTrack(index: Int, volumeDb: Double? = null, muted: Boolean? = null, solo: Boolean? = null) = launchProjectEdit {
        val p = JSONObject().put("track", "A${index + 1}")
        volumeDb?.let { p.put("volumeDb", it) }
        muted?.let { p.put("muted", it) }
        solo?.let { p.put("solo", it) }
        engine.tryExec("timeline.setTrack", p).onFailure { onMessage(it.message ?: Str.t(R.string.projectcontroller_track_change_failed)) }
        refresh()
    }

    // ------------------------------------------------------------------ audio: automation, loudness, voice-over

    /** Volume automation: a keyframe on track A(index+1) at [at] (dB), or removed if one is already there. */
    fun toggleTrackKeyframe(index: Int, at: Double, db: Double) = launchProjectEdit {
        val t = snapshot.sequence?.audio?.getOrNull(index) ?: return@launchProjectEdit
        val frame = 1.0 / snapshot.fps.coerceAtLeast(1.0)
        val near = t.volKf.firstOrNull { kotlin.math.abs(it.first - at) < frame / 2 }
        val p = JSONObject().put("strip", "A${index + 1}").put("lane", "volume")
        if (near != null) engine.tryExec("mixer.deleteKeyframe", p.put("time", secToTicks(near.first))).onFailure { onMessage(friendly(it.message)) }
        else engine.tryExec("mixer.setKeyframe", p.put("time", frameTicks(at)).put("value", db.coerceIn(-60.0, 12.0))).onFailure { onMessage(friendly(it.message)) }
        refresh()
    }

    /** Set (or move to) the value at [at] – the fader writes automation when the track has keyframes. */
    fun setTrackKeyframe(index: Int, at: Double, db: Double) = launchProjectEdit {
        engine.tryExec("mixer.setKeyframe", JSONObject().put("strip", "A${index + 1}").put("lane", "volume").put("time", frameTicks(at)).put("value", db.coerceIn(-60.0, 12.0)))
            .onFailure { onMessage(friendly(it.message)) }
        refresh()
    }

    fun clearTrackKeyframes(index: Int) = run("mixer.clearLane", JSONObject().put("strip", "A${index + 1}").put("lane", "volume")).let { }

    // ------------------------------------------------------------------ audio: the tracks' own effects (inserts)

    /** Effect [effect] last on audio track A(index+1) (applies to every clip on it, after the clip's own effects). */
    fun addTrackFx(index: Int, effect: String) = run("mixer.addInsert", JSONObject().put("strip", "A${index + 1}").put("effect", effect)).let { }
    fun removeTrackFx(index: Int, slot: Int) = run("mixer.removeInsert", JSONObject().put("strip", "A${index + 1}").put("slot", slot)).let { }
    fun toggleTrackFx(index: Int, slot: Int) {
        val on = snapshot.sequence?.audio?.getOrNull(index)?.afx?.firstOrNull { it.index == slot }?.on ?: return
        run("mixer.setInsert", JSONObject().put("strip", "A${index + 1}").put("slot", slot).put("enabled", !on))
    }
    /**
     * A live edit belongs to the project that queued it. The preview needs the serial of this edit, or -1
     * when it cannot be confirmed. After a read failure the engine may already have accepted the last edit.
     * Recover its serial before writing again so a rejected edit cannot take credit for the previous one.
     */
    private fun writeParameters(written: ((Long) -> Unit)?, write: suspend () -> Unit) {
        val epoch = displayedEpoch()
        scope.launch {
            var result = -1L
            try {
                editLock.withLock {
                    if (epoch != projectEpoch || snapshotOf != currentId) return@withLock
                    if (snapshotLost) {
                        refresh()
                        if (snapshotLost) return@withLock
                    }
                    val before = snapshot.editSerial
                    write()
                    refresh()
                    if (!snapshotLost && snapshot.editSerial > before) result = snapshot.editSerial
                }
            } finally {
                written?.invoke(result)
            }
        }
    }

    private fun audioParameter(fx: String, param: String, value: Double): Any = when {
        AudioFxCatalog.isToggle(fx, param) -> value > 0.5
        AudioFxCatalog.isChoice(param) -> Math.round(value).toInt()
        else -> value
    }

    /** Parameters of the effect in [slot] on track A(index+1) – one undo step. */
    /** [written]: as [setAudioFxParams]'s. */
    fun setTrackFxParams(index: Int, slot: Int, values: Map<String, Double>, written: ((Long) -> Unit)? = null) {
        if (values.isEmpty()) { written?.invoke(-1); return }
        val params = values.toMap()
        writeParameters(written) {
            val fx = snapshot.sequence?.audio?.getOrNull(index)?.afx?.firstOrNull { it.index == slot }?.id ?: ""
            val p = JSONObject()
            for ((param, value) in params) p.put(param, audioParameter(fx, param, value))
            engine.tryExec("mixer.setInsert", JSONObject().put("strip", "A${index + 1}").put("slot", slot).put("params", p))
                .onFailure { onMessage(friendly(it.message)) }
        }
    }

    /** Loudness measurement of the whole mix (the engine's mix, before master): integrated LUFS, true peak, LRA. */
    /**
     * Automatic ducking (the engine's Essential Sound): the music on audio track [track] is lowered [reduceDb] dB where something is heard on
     * the other tracks (speech, voice-over), with smooth transitions – as volume keyframes on the music clips (their previous
     * volume keyframes are replaced). One undo step. Returns the number of ducked clips.
     */
    /** A clip's level keyframes as (media time, dB) – what a [se.gendut.klipp.DuckMark] compares. */
    private fun levelKeys(c: ClipSnap): List<Pair<Long, Double>> = c.kf[KfKeys.LEVEL].orEmpty().map { it.mt to (it.v.firstOrNull() ?: 0.0) }

    /** Whether [c]'s volume curve is the one the ducking drew (or it has none). */
    private fun duckedOrFlat(c: ClipSnap): Boolean = !c.kf.containsKey(KfKeys.LEVEL) || state.duckMarks[c.id]?.matches(levelKeys(c)) == true

    /** After Undo or Redo: a curve an earlier (or undone) ducking run drew is ducking again, not one drawn by hand. */
    private fun markAgain() {
        if (pastDucking.isEmpty()) return
        val back = snapshot.sequence?.audio.orEmpty().flatMap { it.clips }.filter { it.kf.containsKey(KfKeys.LEVEL) && !duckedOrFlat(it) }
            .mapNotNull { c -> pastDucking.firstOrNull { (id, m) -> id == c.id && m.matches(levelKeys(c)) } }
        if (back.isEmpty()) return
        pastDucking += state.duckMarks.filterKeys { id -> back.any { it.first == id } }.toList()
        state.duckMarks = state.duckMarks + back
    }

    /** After a ducking run: the curves it drew on [bases]' clips (clip → its level before) are marked as ducking. */
    private fun markDucking(bases: Map<Long, Double>) {
        val q = snapshot.sequence ?: return
        pastDucking += state.duckMarks.filterKeys { it in bases }.toList()
        val now = (q.video + q.audio).flatMap { it.clips }.associateBy { it.id }
        state.duckMarks = state.duckMarks.filterKeys { it !in bases } + bases.mapNotNull { (id, base) ->
            now[id]?.takeIf { it.kf.containsKey(KfKeys.LEVEL) }?.let { id to se.gendut.klipp.DuckMark(base, levelKeys(it)) }
        }
    }

    /**
     * One undo step for the whole switch, including the temporary muting during analysis. A track can
     * decline before writing (e.g. a manual curve). A refused engine write aborts the entire step.
     * Publish the ownership of the curves only from the refreshed, committed timeline.
     */
    private suspend fun duckBatch(
        target: Pair<String, Long>, on: Boolean, edit: suspend (MutableMap<Long, Double>) -> Result<Int>,
    ): Result<Int> = editLock.toTheEnd {
        if (target.first != currentId || target.second != projectEpoch)
            return@toTheEnd Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_ducking_elsewhere)))
        // The caller reports the outcome once, including any read failure.
        suspend fun readTimeline() = refreshAfterEdit(razorAt = null, reportReadFailure = false)
        if (snapshotLost) {
            readTimeline()
            if (snapshotLost) return@toTheEnd Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_ducking_unreadable)))
        }
        val label = if (on) R.string.projectcontroller_undo_duck_music else R.string.projectcontroller_undo_remove_ducking
        val bases = HashMap<Long, Double>()
        var uncertain = false
        val committed = undoStep(stepEngine(label), onRollbackUncertain = { uncertain = true }) { Result.success(edit(bases)) }
        val outcome = committed.getOrElse {
            readTimeline()
            val message = if (uncertain) R.string.projectcontroller_ducking_partial else R.string.projectcontroller_ducking_failed
            return@toTheEnd Result.failure(IllegalStateException(Str.t(message, friendly(it.message)), it))
        }
        if (bases.isEmpty()) return@toTheEnd outcome
        readTimeline()
        if (snapshotLost) readTimeline()
        if (snapshotLost) return@toTheEnd Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_ducking_refresh)))
        if (on) markDucking(bases)
        outcome
    }

    /**
     * Lower the music on [track] under the speech. [keepOwnCurves]: a clip with a volume curve that isn't the ducking's
     * (drawn by hand) is left as it is, with a word (simple mode's switch); otherwise every curve is replaced.
     */
    suspend fun autoDuck(track: Int, reduceDb: Double, keepOwnCurves: Boolean = false, onKept: ((Int) -> Unit)? = null): Result<Int> {
        val target = snapshotProject to snapshotEpoch
        // (begun, it is finished – a panel closed meanwhile left the engine ducked and the app not knowing it)
        return withContext(NonCancellable) {
            duckBatch(target, true) { bases -> autoDuckLocked(track, reduceDb, keepOwnCurves, bases, onKept) }
        }
    }

    /** [autoDuck]'s work. The caller holds [editLock]. */
    private suspend fun autoDuckLocked(
        track: Int, reduceDb: Double, keepOwnCurves: Boolean, bases: MutableMap<Long, Double>, onKept: ((Int) -> Unit)?,
    ): Result<Int> {
        val q = snapshot.sequence ?: return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_timeline_empty)))
        val around = SpeechDuck.around(q, track) { keepOwnCurves && !duckedOrFlat(it) }
        val kept = around.kept.size
        // (to [onKept] when the caller says what happened itself – a message here was replaced by its own at once)
        if (kept > 0) onKept?.invoke(kept) ?: onMessage(Str.p(R.plurals.projectcontroller_duck_kept_own, kept, kept))
        if (around.music.isEmpty() && kept > 0) return Result.success(0)
        if (around.music.isEmpty()) return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_no_music, track + 1)))
        if (!around.anyBeside) return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_no_speech)))
        // with a transcript: lowered under the words (SpeechDuck), not under every sound on the other tracks. Every source
        // keeps its words (A15-F27), each with the track and clip it is heard in: the words of the tracks beside the music
        // that play, in clips that are on – never the music track's own (a lyric transcript), and not by time overlap
        val heard = engine.tryExec("transcript.inspect").getOrNull()?.optJSONArray("words")?.let { a -> (0 until a.length()).map { txWordOf(a.getJSONObject(it), it) } }.orEmpty()
        val spoken = SpeechDuck.duckWords(heard.map { SpeechDuck.HeardWord(it.start, it.end, it.track, it.clip, it.reversed) }, q, track)
        if (spoken.size >= 3) return Result.success(duckUnderWords(around, heard, spoken, reduceDb, bases))
        return duckByEngine(around, reduceDb, bases)
    }

    /** Volume keyframes under the [spoken] words and the app's own voices. Returns the number of clips lowered. */
    private suspend fun duckUnderWords(
        around: SpeechDuck.Around, heard: List<TxWord>, spoken: List<Pair<Double, Double>>, reduceDb: Double,
        bases: MutableMap<Long, Double>,
    ): Int {
        // and the voices made in the app that have no transcript: a text read aloud, a recorded voice-over
        val voices = SpeechDuck.voices(
            around.beside.flatMap { t -> t.clips.filter { it.enabled }.map { Triple(it.item, it.start, it.start + it.duration) } },
            heard.mapTo(HashSet()) { it.item },
        ) { item -> uris[item]?.path?.let { p -> p.contains("/files/speech/") || p.contains("/files/voiceover/") } == true }
        val regions = SpeechDuck.regions(spoken + voices)
        var n = 0
        for (c in around.music) if (duckClip(c, regions, reduceDb, bases)) n++
        return n
    }

    /** True when [c] got a ducking curve. */
    private suspend fun duckClip(c: ClipSnap, regions: List<Pair<Double, Double>>, reduceDb: Double, bases: MutableMap<Long, Double>): Boolean {
        val mark = state.duckMarks[c.id]?.takeIf { it.matches(levelKeys(c)) }
        val curve = SpeechDuck.curve(c, mark?.base, regions, reduceDb, snapshot.fps) ?: return false
        // earlier ducking (volume keyframes) is replaced
        if (curve.keys.isEmpty() || c.kf.containsKey(KfKeys.LEVEL)) engine.exec("effects.toggleAnimation", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level"))
        bases[c.id] = curve.base
        if (curve.keys.isEmpty()) {
            engine.exec("effects.setParam", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level").put("value", curve.base))
            return false
        }
        for ((ticks, v) in curve.keys)
            engine.exec("effects.setParam", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level")
                .put("value", v).put("time", ticks).put("keyframe", true))
        return true
    }

    /** No transcript to go by: the engine's ducking, which listens to the sound. */
    private suspend fun duckByEngine(around: SpeechDuck.Around, reduceDb: Double, bases: MutableMap<Long, Double>): Result<Int> {
        val arr = JSONArray().apply { around.music.forEach { put(it.id) } }
        // (the level each had before: the mark's, or its own)
        val marked = around.music.filter { c -> c.kf.containsKey(KfKeys.LEVEL) && state.duckMarks[c.id]?.matches(levelKeys(c)) == true }
        for (c in around.music) bases[c.id] = if (c in marked) state.duckMarks.getValue(c.id).base else c.levelDb
        // the engine listens to every clip that is on, on a muted track too: those are off while it does
        val silent = around.silent
        resetDuckedLevels(marked, bases)
        // the music is typed as music and ducked against all untyped audio (the speech) – the type doesn't change the sound in Klipp
        engine.exec("essentialSound.setType", JSONObject().put("clips", arr).put("type", "music"))
        engine.exec("essentialSound.set", JSONObject().put("clips", arr).put("values", JSONObject()
            .put("ducking.against_untyped", true).put("ducking.reduce_db", reduceDb).put("ducking.fade_s", 0.4)))
        flipClips(silent)
        var primary: Throwable? = null
        try {
            val result = engine.exec("essentialSound.generateDucking", JSONObject().put("clips", arr))
            return Result.success(duckedClipCount(result))
        } catch (e: Throwable) {
            primary = e
            throw e
        } finally {
            restoreFlipped(silent, primary)
        }
    }

    /**
     * From the level before the last ducking: music lowered all the way through has no key left at that level, and
     * the engine lowered it by the amount again at every run.
     */
    private suspend fun resetDuckedLevels(marked: List<ClipSnap>, bases: Map<Long, Double>) {
        for (c in marked) {
            engine.exec("effects.toggleAnimation", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level"))
            // (written as it is: [setParam] goes by the snapshot from before, where the level still had keys)
            engine.exec("effects.setParam", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level").put("value", bases.getValue(c.id)))
        }
    }

    /** Clips off → on, on → off. */
    private suspend fun flipClips(ids: List<Long>) {
        if (ids.isEmpty()) return
        engine.exec("timeline.select", JSONObject().put("clips", JSONArray(ids)).put("linked", false))
        engine.exec("clip.enable", JSONObject())
    }

    /** [flipClips] back; a failure here must not hide [primary], the one already on its way. */
    private suspend fun restoreFlipped(ids: List<Long>, primary: Throwable?) {
        try {
            flipClips(ids)
        } catch (restore: Throwable) {
            if (primary == null) throw restore
            primary.addSuppressed(restore)
        }
    }

    private fun duckedClipCount(result: JSONObject): Int {
        val clips = result.optJSONArray("clips") ?: return 0
        return (0 until clips.length()).count {
            (clips.getJSONObject(it).optJSONArray("regions")?.length() ?: 0) > 0
        }
    }

    /**
     * Remove the ducking (the volume keyframes) from the music on [track]: the clips get their full level back – the level
     * they had before it. [onlyDucking]: only the curves the ducking drew; one drawn by hand stays (simple mode's switch).
     * One undo step.
     */
    suspend fun removeDucking(track: Int, onlyDucking: Boolean = false): Result<Int> {
        val target = snapshotProject to snapshotEpoch
        return withContext(NonCancellable) { duckBatch(target, false) { bases -> removeDuckingLocked(track, onlyDucking, bases) } }
    }

    /** [removeDucking]'s work. The caller holds [editLock]. */
    private suspend fun removeDuckingLocked(track: Int, onlyDucking: Boolean, bases: MutableMap<Long, Double>): Result<Int> {
        val q = snapshot.sequence ?: return Result.success(0)
        val clips = q.audio.getOrNull(track)?.clips?.filter { it.kf.containsKey(KfKeys.LEVEL) && (!onlyDucking || duckedOrFlat(it)) }.orEmpty()
        if (clips.isEmpty()) {
            // (curves are there, but not as the ducking drew them: said, not taken away)
            val own = if (onlyDucking) q.audio.getOrNull(track)?.clips?.count { it.kf.containsKey(KfKeys.LEVEL) } ?: 0 else 0
            return if (own > 0) Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_unduck_own_curves))) else Result.success(0)
        }
        for (c in clips) {
            val base = state.duckMarks[c.id]?.takeIf { it.matches(levelKeys(c)) }?.base ?: c.kf[KfKeys.LEVEL]?.maxOfOrNull { it.v.firstOrNull() ?: 0.0 } ?: c.levelDb
            bases[c.id] = base
            engine.exec("effects.toggleAnimation", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level"))
            // (written as it is: [setParam] went by the snapshot from before, where the level had keys – music ducked
            // all the way through stayed down)
            engine.exec("effects.setParam", JSONObject().put("clip", c.id).put("effect", "volume").put("param", "level").put("value", base))
        }
        return Result.success(clips.size)
    }

    /**
     * Simple mode's *Fade out at the end*: the sound clips [ids] end with the film's picture ([filmEnd], s) – a clip
     * running on past it is shortened to it – and fade out over their last [seconds] (at most half the clip), the
     * engine's audio fade (a transition on the clip's out edge only). [on] false takes those fades away again (the
     * length stays). One undo step. Returns the number of clips changed.
     *
     * Begun, it is finished: the sheet closed meanwhile (its scope runs this) left some sounds shortened without their
     * fade, and the app not knowing it. One still waiting for the lock is dropped with the sheet – and does nothing when
     * another project was opened while it waited, whose clips can have the same numbers.
     */
    suspend fun fadeSoundsAtEnd(ids: List<Long>, filmEnd: Double, on: Boolean, seconds: Double = 2.0): Result<Int> {
        // (null: no project's timeline is shown – the epoch is already that of the one being opened)
        val epoch = displayedEpoch() ?: return Result.success(0)
        return editLock.toTheEnd {
            if (epoch != projectEpoch) Result.success(0) else fadeSoundsAtEndLocked(ids, filmEnd, on, seconds)
        }
    }

    /** [fadeSoundsAtEnd]'s work. The caller holds [editLock]. */
    private suspend fun fadeSoundsAtEndLocked(ids: List<Long>, filmEnd: Double, on: Boolean, seconds: Double): Result<Int> {
        val q = snapshot.sequence ?: return Result.success(0)
        val fps = snapshot.fps.coerceAtLeast(1.0)
        var n = 0
        var err: String? = null
        group(Str.t(if (on) R.string.simple_undo_fade_end else R.string.simple_undo_fade_end_off)) {
            for (id in ids) {
                val t = q.audio.firstOrNull { tr -> tr.clips.any { it.id == id } } ?: continue
                val c = t.clips.first { it.id == id }
                val fades = t.transitions.filter { it.from == id && it.to == null }
                if (fades.isNotEmpty()) engine.tryExec("sequence.removeTransition", JSONObject().put("transitions", JSONArray(fades.map { it.id })))
                if (!on) { if (fades.isNotEmpty()) n++; continue }
                var end = c.start + c.duration
                if (end > filmEnd + 0.5 / fps && filmEnd > c.start + 1.0 / fps) {
                    engine.tryExec("timeline.trim", JSONObject().put("clip", id).put("edge", "out").put("mode", "regular")
                        .put("delta", frameTicks(filmEnd) - exactTicks(end)).put("linked", false)).complaint()?.let { err = it }
                    end = filmEnd
                }
                val frames = Math.round(minOf(seconds, (end - c.start) / 2) * fps).toInt().coerceAtLeast(1)
                engine.tryExec("sequence.applyAudioTransition", JSONObject().put("clip", id).put("effect", "constant_power").put("frames", frames).put("edge", "out"))
                    .onFailure { err = friendly(it.message) }
                n++
            }
        }
        refresh()
        return err?.let { Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_fade_failed, it))) } ?: Result.success(n)
    }

    /**
     * The mix's loudness before the master fader and the normalization (LUFS, true peak, LRA): measured through the
     * continuous mix – what plays and exports (the alpha.14 review's R04: the engine's own export was measured, another
     * render with its own decoding and effect chains) – off the engine's queue, cancellable. A project the old path plays
     * is measured the old way. A result for a project switched away from meanwhile is no result.
     */
    suspend fun measureLoudness(): Result<Triple<Double, Double, Double>> {
        val epoch = projectEpoch
        val r = measureMix(1f, 0f).let { m -> if (m.exceptionOrNull() is MixNotContinuous) measureByEngine() else m }
        if (projectEpoch != epoch) return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_measure_elsewhere)))
        return r
    }

    /** The engine's own export measured (the old path's projects). */
    private suspend fun measureByEngine(): Result<Triple<Double, Double, Double>> {
        if (snapshot.sequence?.audio?.any { it.clips.isNotEmpty() } != true) return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_no_audio)))
        val wav = File(context.cacheDir, "loudness_${System.currentTimeMillis()}.wav")
        return try {
            engine.exec("file.exportMedia", JSONObject().put("path", wav.absolutePath).put("format", "wav").put("wait", true))
            val o = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { JSONObject(Engine.nativeMeasureWav(wav.absolutePath)) }
            if (o.has("error")) Result.failure(IllegalStateException(o.optString("error")))
            else {
                val l = o.optDouble("lufs")
                if (l.isNaN() || l < -70) Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_mix_silent))) else Result.success(Triple(l, o.optDouble("truePeak"), o.optDouble("lra")))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            wav.delete()
        }
    }

    /**
     * The loudness (LUFS, true peak, LRA) of the mix as it plays and exports: rendered through the continuous mix at
     * master gain [master] with the normalization's raise past the peaks [boostDb] and its limiter, as the export renders
     * it (after what the export waits for). [MixNotContinuous] for a project the old path plays.
     */
    suspend fun measureMix(master: Float, boostDb: Float): Result<Triple<Double, Double, Double>> {
        val s = snapshot
        if (s.sequence?.audio?.any { it.clips.isNotEmpty() } != true) return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_no_audio)))
        val uriOf = frozenUris()
        val rate = s.sequence?.sampleRate?.takeIf { it > 0 } ?: 48000
        return try {
            runCatching { Reversals.await(context, s, uriOf) }
            runCatching { AudioStreams.await(context, s, uriOf, master) }
            runCatching { AudioRenders.await(context, s, uriOf) }
            runCatching { FrameSnap.await(context, s, uriOf) }
            var why = ""
            val mix = se.gendut.klipp.engine.mix.ContinuousExport.render(context, s, uriOf, master, rate, note = { why = it; se.gendut.klipp.CrashReport.note(it) }, boostDb = boostDb)
                ?: return Result.failure(MixNotContinuous(why))
            try {
                val f = mix.file ?: return Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_mix_silent)))
                val o = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { JSONObject(Engine.nativeMeasureWav(f.absolutePath)) }
                if (o.has("error")) Result.failure(IllegalStateException(o.optString("error")))
                else {
                    val l = o.optDouble("lufs")
                    if (l.isNaN() || l < -70) Result.failure(IllegalStateException(Str.t(R.string.projectcontroller_mix_silent)))
                    else Result.success(Triple(l, o.optDouble("truePeak"), o.optDouble("lra")))
                }
            } finally {
                se.gendut.klipp.engine.mix.ContinuousExport.discard(mix)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** The project is played and exported the old way (the continuous mix can't: [why]) – the mix can't be measured as it plays. */
    class MixNotContinuous(why: String) : IllegalStateException(why)

    /**
     * Voice-over takes no project has – the app stopped between a recording and its placing (F07): found again, oldest
     * first. None when a project couldn't be read (a take it may hold isn't offered as left), nor one made in the last
     * minute (a recording or placing under way).
     */
    suspend fun leftTakes(): List<File> {
        val inv = mediaInUse()
        if (!inv.complete) return emptyList()
        val now = System.currentTimeMillis()
        return withContext(Dispatchers.IO) {
            File(context.filesDir, "voiceover").listFiles { f -> f.name.endsWith(".m4a") && f.length() > 0 && now - f.lastModified() > 60_000 }.orEmpty()
                .filter { !inv.mayUse(Uri.fromFile(it).toString()) }.sortedBy { it.lastModified() }
        }
    }

    /** Places a recorded file (voice-over) on audio track A(track+1) at [atSec], audio only, overwriting. */
    fun placeRecording(file: File, atSec: Double, track: Int, name: String, lead: Double = 0.0) = placeAudio(file, atSec, track, name,
        Str.t(R.string.projectcontroller_undo_voiceover), { Str.t(R.string.projectcontroller_voiceover_placed, it + 1) },
        { Str.t(R.string.projectcontroller_voiceover_failed, it) }, lead)

    /** Places a sound effect ([seconds] long) at [atSec] on the first free audio track (see SoundFx.freeTrack). */
    fun placeSound(file: File, atSec: Double, seconds: Double, name: String) {
        val audio = snapshot.sequence?.audio.orEmpty()
        val busy = audio.map { t -> t.clips.map { it.start to it.end } }
        // (a free track that isn't locked; every one locked: nothing is imported)
        val track = SoundFx.freeTrack(busy, atSec, seconds, audio.map { it.locked }) ?: run { onMessage(Str.t(R.string.projectcontroller_sound_all_locked)); return }
        placeAudio(file, atSec, track, name, Str.t(R.string.projectcontroller_undo_sound),
            { Str.t(R.string.projectcontroller_sound_placed, it + 1) }, { Str.t(R.string.projectcontroller_sound_failed, it) })
    }

    private fun placeAudio(file: File, atSec: Double, track: Int, name: String, undo: String, placed: (Int) -> String, failed: (String) -> String, lead: Double = 0.0) =
        scope.launch { editLock.withLock { placeAudioLocked(file, atSec, track, name, undo, placed, failed, lead) } }

    /**
     * [placeAudio]'s work; the caller holds [editLock]. [lead]: the first seconds of the file, recorded before the film
     * had started moving – cut off at the clip's start (still in the file), so what was said at a picture is heard at it.
     */
    private suspend fun placeAudioLocked(file: File, atSec: Double, track: Int, name: String, undo: String, placed: (Int) -> String, failed: (String) -> String, lead: Double = 0.0) {
        // a placement the engine refuses takes its import back: an orphan media item and an undo step of the import
        // alone stayed behind, with the file held open (the file itself is never deleted – a voice-over's is the take)
        val top = undoTop() ?: return
        var imported: Long? = null
        var held: ParcelFileDescriptor? = null
        try {
            val u = Uri.fromFile(file)
            val pfd = context.contentResolver.openFileDescriptor(u, "r") ?: error("cannot open the file")
            fds += pfd
            held = pfd
            val placedId = group(undo) {
                val r = engine.exec("file.import", JSONObject().put("paths", JSONArray().put(FdPath.of(pfd.fd, file.name, null))))
                val id = r.optJSONArray("items")?.optLong(0) ?: error("the import produced no clip")
                imported = id
                uris[id] = u
                MediaProbe.forget(u)
                engine.tryExec("clip.rename", JSONObject().put("item", id).put("name", name))
                // (the project's first sound can come before any video: it had no timeline to go on)
                if (engine.snapshot().sequence == null) newProvisionalSequence()
                val cut = lead > 0.01 && engine.snapshot().media.firstOrNull { it.id == id }?.let { it.duration > lead + 0.1 } == true &&
                    engine.tryExec("project.setMarks", JSONObject().put("item", id).put("in", secToTicks(lead)).put("out", JSONObject.NULL)).isSuccess
                // magnetic: connected below the storyline on the first free track (a new one when all are taken) – it
                // never covers other sound; on tracks: on the track asked for
                // (placeConnected has said why it couldn't)
                if (state.magnetic) { if (!placeConnected(id, atSec)) throw IllegalStateException("") }
                else engine.exec("timeline.place", JSONObject().put("item", id).put("track", "A${track + 1}").put("time", frameTicks(atSec)).put("insert", false).put("video", false))
                if (cut) engine.tryExec("project.setMarks", JSONObject().put("item", id).put("in", JSONObject.NULL).put("out", JSONObject.NULL))
                id
            }
            refresh()
            val on = snapshot.sequence?.audio?.indexOfFirst { t -> t.clips.any { it.item == placedId } }?.takeIf { it >= 0 } ?: track
            onMessage(placed(on))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            rollBackTo(top)
            imported?.let { uris.remove(it) }
            held?.let { pfd -> fds.remove(pfd); runCatching { pfd.close() } }
            refresh()
            if (!e.message.isNullOrEmpty() || e !is IllegalStateException) onMessage(failed(e.message.orEmpty()))
        }
    }

    /**
     * A voice-over take stopped because the project is being left (the alpha.14 review's R05): placed in the project it
     * was recorded in, under the lock, before its last save – the switch's own lock came first, and a placement queued
     * for the lock landed in the next project.
     */
    fun placeRecordingBeforeLeaving(file: File, atSec: Double, track: Int, name: String, lead: Double = 0.0) = beforeLeaving {
        placeAudioLocked(file, atSec, track, name, Str.t(R.string.projectcontroller_undo_voiceover),
            { Str.t(R.string.projectcontroller_voiceover_placed, it + 1) }, { Str.t(R.string.projectcontroller_voiceover_failed, it) }, lead)
    }

    /** Work for the project being left, run in it under the lock just before its last save ([saveBeforeSwitchLocked]). */
    private val leaveWork = java.util.concurrent.ConcurrentLinkedQueue<suspend () -> Unit>()

    private fun beforeLeaving(work: suspend () -> Unit) { leaveWork += work }

    /** The work queued for the project being left ([beforeLeaving]); the caller holds [editLock]. */
    private suspend fun saveBeforeSwitchLocked(): Boolean {
        while (true) { val w = leaveWork.poll() ?: break; runCatching { w() } }
        // Capture text still inside the typing delay before saving the outgoing project.
        val flushed = flushTitlesLocked()
        val saved = ProjectSwitch.mayLeave(saveLocked())
        if (!saved) onMessage(Str.t(R.string.projectcontroller_switch_stopped))
        else if (!flushed) onMessage(Str.t(R.string.projectcontroller_switch_stopped_title))
        return saved && flushed
    }

    // ------------------------------------------------------------------ properties, titles, fades, captions

    fun find(id: Long): Triple<ClipSnap, TrackSnap, Boolean>? {
        val q = snapshot.sequence ?: return null
        for (t in q.video) t.clips.firstOrNull { it.id == id }?.let { return Triple(it, t, false) }
        for (t in q.audio) t.clips.firstOrNull { it.id == id }?.let { return Triple(it, t, true) }
        return null
    }

    override fun props(id: Long): se.gendut.klipp.ClipProps? {
        val (c0, t, audio) = find(id) ?: return null
        // the values at the playhead (keyframes evaluated) – reads the playhead, so the panel follows along
        val c = c0.at(state.playhead.toDouble())
        val q = snapshot.sequence ?: return null
        val col = c.text?.color
        return se.gendut.klipp.ClipProps(
            id = c.id, name = c.name, isAudio = audio,
            x = c.x?.toFloat(), y = c.y?.toFloat(), scale = c.scale.toFloat(), rotation = c.rotation.toFloat(),
            opacity = c.opacity.toFloat(), levelDb = c.levelDb.toFloat(),
            title = c.text?.text, textSize = c.text?.size?.toFloat() ?: 100f, titleLook = c.text?.name ?: "",
            textColor = if (col == null) 0xFFFFFF else ((col[0] * 255).toInt().coerceIn(0, 255) shl 16) or ((col[1] * 255).toInt().coerceIn(0, 255) shl 8) or (col[2] * 255).toInt().coerceIn(0, 255),
            fadeIn = t.transitions.firstOrNull { it.to == id }?.duration?.toFloat(),
            fadeOut = t.transitions.firstOrNull { it.from == id }?.duration?.toFloat(),
            seqW = q.width, seqH = q.height,
            kf = c0.kf.mapValues { (_, l) -> l.map { se.gendut.klipp.UiKf(it.t.toFloat(), it.mt, it.interp, it.v, it.inInf, it.outInf) } },
            clipStart = c0.start.toFloat(), clipEnd = c0.end.toFloat(),
            afx = c0.afx, reverse = c0.reverse,
            layout = if (audio) layoutChoice(c0) else null,
        )
    }

    /**
     * The clip's stream of more than two channels, when it plays all of them: its layout as known now (the user's, the
     * file's, else assumed – [ChannelLayouts.revision] makes the panel follow) and the orders to choose from.
     */
    private fun layoutChoice(c: ClipSnap): se.gendut.klipp.LayoutChoice? {
        if (c.sourceChannels.isNotEmpty()) return null
        val item = c.layoutItem ?: c.item
        val file = uris[item] ?: return null
        val n = AudioStreams.cached(file)?.getOrNull(c.audioStream)?.takeIf { it > 2 } ?: return null
        @Suppress("UNUSED_VARIABLE") val r = ChannelLayouts.revision
        val now = ChannelLayouts.of(file, c.audioStream, n) ?: return null
        return se.gendut.klipp.LayoutChoice(item, c.audioStream, now, ChannelLayouts.choices(n))
    }

    override fun setChannelLayout(item: Long, stream: Int, layout: ChannelLayout?) {
        ProjectChannelLayouts.set(item, stream, layout)
        ProjectChannelLayouts.apply { uris[it] }
        requestSave()
    }

    /** The project's chosen channel layouts handed on by the items' current files (after a load, a relink). */
    fun applyChannelLayouts() = ProjectChannelLayouts.apply { uris[it] }

    override fun addAudioFx(id: Long, effect: String) = run("effects.apply", JSONObject().put("clips", JSONArray().put(id)).put("effect", effect)).let { }
    override fun removeAudioFx(id: Long, index: Int) = run("effects.remove", JSONObject().put("clip", id).put("index", index)).let { }
    override fun toggleAudioFx(id: Long, index: Int) = run("effects.toggleEnabled", JSONObject().put("clip", id).put("index", index)).let { }
    override fun setAudioFxParam(id: Long, index: Int, param: String, value: Double) = setAudioFxParams(id, index, mapOf(param to value))


    override fun setAudioFxParams(id: Long, index: Int, values: Map<String, Double>, written: ((Long) -> Unit)?) {
        if (values.isEmpty()) { written?.invoke(-1); return }
        val params = values.toMap()
        writeParameters(written) {
            val fx = find(id)?.first?.afx?.firstOrNull { it.index == index }?.id ?: ""
            group(AudioFxCatalog.label(fx), on = params.size > 1) {
                for ((param, value) in params) {
                    val v = audioParameter(fx, param, value)
                    engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", index).put("param", param).put("value", v))
                        .onFailure { onMessage(friendly(it.message)) }
                }
            }
        }
    }

    /** The playhead within the clip (at most the last frame) – where keyframes land. */
    private fun clampIn(c: ClipSnap, at: Double) = at.coerceIn(c.start, (c.end - 1.0 / snapshot.fps.coerceAtLeast(1.0)).coerceAtLeast(c.start))

    override fun toggleAnimation(id: Long, key: String, at: Float) {
        launchProjectEdit { toggleAnimationLocked(id, key, at); refresh() }
    }

    /** Several of a clip's animations on/off at once (simple mode's badge): one undo step. */
    override fun toggleAnimations(id: Long, keys: List<String>, at: Float) {
        if (keys.isEmpty()) return
        val selected = keys.toList()
        launchProjectEdit {
            group(Str.t(R.string.projectcontroller_undo_animation_off)) { for (k in selected) toggleAnimationLocked(id, k, at) }
            refresh()
        }
    }

    private suspend fun toggleAnimationLocked(id: Long, key: String, at: Float) {
            val (c, _, _) = find(id) ?: return
            val (eff, param) = KfKeys.engine(key)
            val tt = clampIn(c, at.toDouble())
            if (c.kf.containsKey(key)) {
                // off: the value at the playhead stays as a fixed value – the engine keeps the one at its own playhead, so
                // that is set first (one step; it was the value at wherever the engine's playhead had been left, put
                // right by a second step – read from a timeline no longer current)
                engine.tryExec("playhead.set", JSONObject().put("time", frameTicks(tt)))
                engine.tryExec("effects.toggleAnimation", JSONObject().put("clip", id).put("effect", eff).put("param", param)).onFailure { onMessage(friendly(it.message)) }
            } else {
                engine.tryExec("playhead.set", JSONObject().put("time", frameTicks(tt)))
                engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", eff).put("param", param)
                    .put("value", valueOf(key, c)).put("keyframe", true).put("time", frameTicks(tt))).onFailure { onMessage(friendly(it.message)) }
            }
    }

    private fun valueOf(key: String, c: ClipSnap): Any = when (key) {
        KfKeys.POSITION -> JSONArray().put(c.x ?: ((snapshot.sequence?.width ?: 1920) / 2.0)).put(c.y ?: ((snapshot.sequence?.height ?: 1080) / 2.0))
        KfKeys.SCALE -> c.scale
        KfKeys.ROTATION -> c.rotation
        KfKeys.OPACITY -> c.opacity
        else -> c.levelDb
    }

    override fun toggleKeyframe(id: Long, key: String, at: Float) {
        launchProjectEdit {
            val (c, _, _) = find(id) ?: return@launchProjectEdit
            val (eff, param) = KfKeys.engine(key)
            val tt = clampIn(c, at.toDouble())
            val frame = 1.0 / snapshot.fps.coerceAtLeast(1.0)
            // a keyframe at the clip's end (after it was shortened) counts as at its last frame
            // (one at the end and one on the last frame both count as here: the diamond removes both, or one would stay hidden)
            val existing = c.kf[key]?.filter { kotlin.math.abs(clampIn(c, it.t) - tt) < frame / 2 }.orEmpty()
            if (existing.isNotEmpty()) group(Str.t(R.string.keyframeui_remove_keyframe), on = existing.size > 1) {
                for (k in existing) engine.tryExec("effects.deleteKeyframe", JSONObject().put("clip", id).put("effect", eff).put("param", param).put("mediaTime", k.mt))
                    .onFailure { onMessage(friendly(it.message)) }
            } else {
                engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", eff).put("param", param)
                    .put("value", valueOf(key, c.at(tt))).put("keyframe", true).put("time", frameTicks(tt))).onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    /**
     * Zoom in / Zoom out: Scale from the clip's own (its first keyframe, else its fixed value – so a preset applied again
     * doesn't add up) to 115 % of it over the whole clip, linear – a steady push; out is the same backwards. Ordinary
     * keyframes, one undo step.
     */
    override fun applyZoomPreset(id: Long, zoomIn: Boolean) {
        launchProjectEdit {
            val (c, _, _) = find(id) ?: return@launchProjectEdit
            if (c.text != null) return@launchProjectEdit
            val (eff, param) = KfKeys.engine(KfKeys.SCALE)
            // (the clip's own scale: under an earlier zoom, its smaller end – see ZoomPreset.base)
            val s0 = ZoomPreset.base(c.kf[KfKeys.SCALE].orEmpty().mapNotNull { it.v.firstOrNull() }, c.scale)
            val (a, b) = ZoomPreset.keys(s0, zoomIn)
            group(Str.t(if (zoomIn) R.string.properties_preset_zoom_in else R.string.properties_preset_zoom_out)) {
                // the clip's own scale animation goes; then a keyframe at its start and one on its last frame
                if (c.kf.containsKey(KfKeys.SCALE)) engine.tryExec("effects.toggleAnimation", JSONObject().put("clip", id).put("effect", eff).put("param", param))
                engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", eff).put("param", param).put("value", s0))
                for ((t, v) in listOf(c.start to a, clampIn(c, c.end) to b))
                    engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", eff).put("param", param)
                        .put("value", v).put("keyframe", true).put("time", frameTicks(clampIn(c, t)))).onFailure { onMessage(friendly(it.message)) }
                val now = engine.snapshot().sequence?.let { q -> (q.video + q.audio).flatMap { it.clips }.firstOrNull { it.id == id } }
                for (k in now?.kf?.get(KfKeys.SCALE).orEmpty()) engine.tryExec("effects.setInterpolation", JSONObject().put("clip", id).put("effect", eff)
                    .put("param", param).put("mediaTime", k.mt).put("interpolation", "linear"))
            }
            refresh()
        }
    }

    override fun moveKeyframe(id: Long, key: String, mt: Long, to: Float) {
        launchProjectEdit {
            val (c, _, _) = find(id) ?: return@launchProjectEdit
            val (eff, param) = KfKeys.engine(key)
            engine.tryExec("effects.moveKeyframe", JSONObject().put("clip", id).put("effect", eff).put("param", param)
                .put("mediaTime", mt).put("to", c.mediaTicksAt(clampIn(c, to.toDouble())))).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun setInterpolation(id: Long, key: String, mt: Long, interp: String) {
        launchProjectEdit {
            val (eff, param) = KfKeys.engine(key)
            engine.tryExec("effects.setInterpolation", JSONObject().put("clip", id).put("effect", eff).put("param", param)
                .put("mediaTime", mt).put("interpolation", interp)).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun setEase(id: Long, key: String, mt: Long, ease: String) {
        launchProjectEdit {
            group(Str.t(R.string.keyframeui_interp_title)) { easeLocked(id, key, mt, ease) }
            refresh()
        }
    }

    override fun setEases(id: Long, key: String, mts: List<Long>, ease: String) {
        if (mts.isEmpty()) return
        val selected = mts.distinct()
        launchProjectEdit {
            group(Str.t(R.string.keyframeui_interp_title)) { for (mt in selected) easeLocked(id, key, mt, ease) }
            refresh()
        }
    }

    /** Keyframe [mt]'s ease (see setEase), inside the caller's group and lock. */
    private suspend fun easeLocked(id: Long, key: String, mt: Long, ease: String) {
        val (eff, param) = KfKeys.engine(key)
        fun p() = JSONObject().put("clip", id).put("effect", eff).put("param", param).put("mediaTime", mt)
        val interp = when (ease) {
            KfEase.EASY -> "bezier"
            KfEase.IN -> "easeIn"
            KfEase.OUT -> "easeOut"
            KfEase.HOLD -> "hold"
            else -> "linear"
        }
        engine.tryExec("effects.setInterpolation", p().put("interpolation", interp)).onFailure { onMessage(friendly(it.message)) }
        // the classic easy ease: a third of the segment on each eased side
        if (ease != KfEase.LINEAR && ease != KfEase.HOLD) {
            val k = p()
            if (ease != KfEase.OUT) k.put("inInfluence", DEFAULT_INFLUENCE)
            if (ease != KfEase.IN) k.put("outInfluence", DEFAULT_INFLUENCE)
            engine.tryExec("effects.setKeyframe", k).onFailure { onMessage(friendly(it.message)) }
        }
    }

    override fun setInfluence(id: Long, key: String, mt: Long, inInf: Double?, outInf: Double?, interp: String?) {
        if (inInf == null && outInf == null) return
        launchProjectEdit {
            val (eff, param) = KfKeys.engine(key)
            fun base() = JSONObject().put("clip", id).put("effect", eff).put("param", param).put("mediaTime", mt)
            val p = base()
            inInf?.let { p.put("inInfluence", it.coerceIn(0.01, 1.0)) }
            outInf?.let { p.put("outInfluence", it.coerceIn(0.01, 1.0)) }
            group(Str.t(R.string.keyframeui_interp_title), on = interp != null) {
                // a handle on a side without ease: that side eases from now on
                if (interp != null) engine.tryExec("effects.setInterpolation", base().put("interpolation", interp)).onFailure { onMessage(friendly(it.message)) }
                engine.tryExec("effects.setKeyframe", p).onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    override fun setKeyframeValue(id: Long, key: String, mt: Long, v: List<Double>) {
        if (v.isEmpty()) return
        val value = v.toList()
        launchProjectEdit {
            val (eff, param) = KfKeys.engine(key)
            engine.tryExec("effects.setKeyframe", JSONObject().put("clip", id).put("effect", eff).put("param", param)
                .put("mediaTime", mt).put("value", kfValue(key, value))).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    /** A keyframe's value as the engine takes it (position: x, y), kept to what the property can be. */
    private fun kfValue(key: String, v: List<Double>): Any = when (key) {
        KfKeys.POSITION -> JSONArray().apply { v.forEach { put(it) } }
        KfKeys.OPACITY -> v[0].coerceIn(0.0, 100.0)
        KfKeys.LEVEL -> v[0].coerceIn(-60.0, 15.0)
        KfKeys.SCALE -> v[0].coerceAtLeast(0.0)
        else -> v[0]
    }

    /**
     * Several keyframes of one property changed as one undo step (the graph's chosen keyframes, or one keyframe's typed
     * value and time): the values of those that stay first, then the moves (with their values) – the ones moving later
     * in media time from the last, those moving earlier from the first, so none lands on a chosen one still to move.
     */
    override fun editKeyframes(id: Long, key: String, edits: List<KfEdit>) {
        val es = edits.filter { it.v?.isNotEmpty() == true || it.t != null }.distinctBy { it.mt }
            .map { it.copy(v = it.v?.toList()) }
        if (es.isEmpty()) return
        launchProjectEdit {
            val (c, _, _) = find(id) ?: return@launchProjectEdit
            val (eff, param) = KfKeys.engine(key)
            fun p(mt: Long) = JSONObject().put("clip", id).put("effect", eff).put("param", param).put("mediaTime", mt)
            val moves = es.mapNotNull { e -> e.t?.let { t -> e to c.mediaTicksAt(clampIn(c, t.toDouble())) } }.filter { (e, to) -> to != e.mt }
            val moving = moves.map { it.first.mt }.toSet()
            group(Str.t(R.string.keyframeui_edit_keyframes), on = es.size > 1) {
                for (e in es) if (e.mt !in moving) e.v?.takeIf { it.isNotEmpty() }?.let { v ->
                    engine.tryExec("effects.setKeyframe", p(e.mt).put("value", kfValue(key, v))).onFailure { onMessage(friendly(it.message)) }
                }
                val later = moves.filter { (e, to) -> to > e.mt }.sortedByDescending { it.first.mt }
                val earlier = moves.filter { (e, to) -> to < e.mt }.sortedBy { it.first.mt }
                for ((e, to) in later + earlier) {
                    val q = p(e.mt).put("to", to)
                    e.v?.takeIf { it.isNotEmpty() }?.let { q.put("value", kfValue(key, it)) }
                    engine.tryExec("effects.moveKeyframe", q).onFailure { onMessage(friendly(it.message)) }
                }
            }
            refresh()
        }
    }

    override fun deleteKeyframes(id: Long, key: String, mts: List<Long>) {
        if (mts.isEmpty()) return
        val selected = mts.distinct()
        launchProjectEdit {
            val (eff, param) = KfKeys.engine(key)
            group(Str.t(R.string.keyframeui_remove_keyframes), on = selected.size > 1) {
                for (mt in selected) engine.tryExec("effects.deleteKeyframe", JSONObject().put("clip", id).put("effect", eff).put("param", param).put("mediaTime", mt))
                    .onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    // ------------------------------------------------------------------ the volume line on audio clips

    override fun addLevelKey(id: Long, at: Float) {
        launchProjectEdit {
            val (c, _, _) = find(id) ?: return@launchProjectEdit
            val tt = clampIn(c, at.toDouble())
            engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", "volume").put("param", "level")
                .put("value", c.at(tt).levelDb).put("keyframe", true).put("time", frameTicks(tt))).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun moveLevelKey(id: Long, mt: Long, to: Float, db: Double) {
        launchProjectEdit {
            val (c, _, _) = find(id) ?: return@launchProjectEdit
            engine.tryExec("effects.moveKeyframe", JSONObject().put("clip", id).put("effect", "volume").put("param", "level")
                .put("mediaTime", mt).put("to", c.mediaTicksAt(clampIn(c, to.toDouble()))).put("value", db.coerceIn(-60.0, 15.0)))
                .onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun setLevelLine(id: Long, keys: List<Pair<Long, Double>>, db: Double) {
        val selected = keys.toList()
        launchProjectEdit {
            if (selected.isEmpty()) {
                engine.tryExec("effects.setParam", JSONObject().put("clip", id).put("effect", "volume").put("param", "level").put("value", db.coerceIn(-60.0, 15.0)))
                    .onFailure { onMessage(friendly(it.message)) }
            } else group(Str.t(R.string.timeline_undo_volume_line), on = selected.size > 1) {
                for ((mt, v) in selected) engine.tryExec("effects.setKeyframe", JSONObject().put("clip", id).put("effect", "volume").put("param", "level")
                    .put("mediaTime", mt).put("value", v.coerceIn(-60.0, 15.0))).onFailure { onMessage(friendly(it.message)) }
            }
            refresh()
        }
    }

    override fun deleteLevelKey(id: Long, mt: Long) {
        launchProjectEdit {
            engine.tryExec("effects.deleteKeyframe", JSONObject().put("clip", id).put("effect", "volume").put("param", "level").put("mediaTime", mt))
                .onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    private suspend fun setParam(clip: Long, effect: String, param: String, value: Any): Boolean =
        setParamResult(clip, effect, param, value).onFailure { onMessage(friendly(it.message)) }.isSuccess

    private suspend fun setParamResult(clip: Long, effect: String, param: String, value: Any): Result<JSONObject> {
        // animated parameter: the value goes into a keyframe at the playhead (within the clip)
        val p = JSONObject().put("clip", clip).put("effect", effect).put("param", param).put("value", value)
        val c = find(clip)?.first
        val tt = c?.let { clampIn(it, state.playhead.toDouble()) }
        if (c != null && tt != null) p.put("time", frameTicks(tt))
        val key = KEYS.firstOrNull { KfKeys.engine(it) == effect to param }
        // a keyframe past the clip's last frame (at its end, after it was shortened) is the one shown at the playhead
        // there: its value changes – otherwise a second keyframe would appear one frame before it
        val frame = 1.0 / snapshot.fps.coerceAtLeast(1.0)
        // (a keyframe right at the playhead as well: that one is written, as the plain write does)
        val near = if (c != null && tt != null && key != null) c.kf[key]?.filter { kotlin.math.abs(clampIn(c, it.t) - tt) < frame / 2 }.orEmpty() else emptyList()
        val edge = near.takeIf { l -> l.none { kotlin.math.abs(it.t - tt!!) < frame / 2 } }?.firstOrNull()
        if (edge != null) {
            return engine.tryExec("effects.setKeyframe", JSONObject().put("clip", clip).put("effect", effect).put("param", param).put("mediaTime", edge.mt).put("value", value))
        }
        return engine.tryExec("effects.setParam", p)
    }

    override fun setProps(id: Long, x: Float?, y: Float?, scale: Float?, rotation: Float?, opacity: Float?, levelDb: Float?) = setPropsWritten(id, x, y, scale, rotation, opacity, levelDb, null)

    override fun setLevel(id: Long, levelDb: Float, written: ((Long) -> Unit)?) = setPropsWritten(id, null, null, null, null, null, levelDb, written)

    private fun setPropsWritten(id: Long, x: Float?, y: Float?, scale: Float?, rotation: Float?, opacity: Float?, levelDb: Float?, written: ((Long) -> Unit)?) {
        writeParameters(written) {
            val c = find(id)?.first?.at(state.playhead.toDouble()) ?: return@writeParameters
            val q = snapshot.sequence ?: return@writeParameters
            // A move and scale in the viewer remain one undo step.
            val writes = PropWrites.of(c, q.width, q.height, x, y, scale, rotation, opacity, levelDb)
            group(Str.t(R.string.properties_motion), on = writes.size > 1) {
                for (w in writes) setParam(id, w.effect, w.param, w.value)
            }
        }
    }

    /**
     * Auto reframe ([Reframe]): the clip's scale set to fill the frame and its position replaced by the plan's keyframes.
     * One undo step, named [label] (what was followed: Follow person's step was called "Follow face" too).
     *
     * [epoch] and [expect]: the project load ([projectEpoch]) and the clip as they were when the analysis began – the
     * plan lands only there, on the clip still placed and timed as it was ([se.gendut.klipp.AnalysisGuard.sameTiming]):
     * another project's clip with the same number, or a clip moved meanwhile, does not get it. [file]: the item's file
     * the analysis read ([sourceFileOf]) – a clip relinked to another file meanwhile does not get it either.
     * False = nothing changed.
     */
    suspend fun applyReframe(clipId: Long, plan: Reframe.Plan, label: String = Str.t(R.string.reframe_undo),
                             epoch: Long? = null, expect: ClipSnap? = null, file: Uri? = null): Boolean = editLock.withLock {
        if (!se.gendut.klipp.AnalysisGuard.sameLoad(epoch, projectEpoch)) return@withLock false
        val c = find(clipId)?.first ?: return@withLock false
        if (expect != null && !se.gendut.klipp.AnalysisGuard.sameReframeTarget(expect, file, c, sourceFileOf(c.item))) return@withLock false
        group(label) {
            suspend fun cmd(param: String, extra: JSONObject.() -> Unit) =
                engine.tryExec("effects.setParam", JSONObject().put("clip", clipId).put("effect", "motion").put("param", param).apply(extra))
            if (c.kf.containsKey(KfKeys.SCALE)) engine.tryExec("effects.toggleAnimation", JSONObject().put("clip", clipId).put("effect", "motion").put("param", "scale"))
            cmd("scale") { put("value", plan.scale) }
            if (c.kf.containsKey(KfKeys.POSITION)) engine.tryExec("effects.toggleAnimation", JSONObject().put("clip", clipId).put("effect", "motion").put("param", "position"))
            plan.forEachTick({ frameTicks(it) }) { ticks, x, y ->
                cmd("position") { put("value", JSONArray().put(x).put(y)).put("time", ticks).put("keyframe", true) }
            }
        }
        refresh()
        true
    }

    /**
     * The whole motion back to the start: position at the frame's center, scale 100 %, no rotation, opacity 100 % – and
     * their keyframes gone (a value set on an animated property only changed the keyframe at the playhead, so Reset
     * seemed to do nothing on a clip with a zoom preset). One undo step.
     */
    override fun resetMotion(id: Long) {
        launchProjectEdit {
            val c = find(id)?.first ?: return@launchProjectEdit
            val q = snapshot.sequence ?: return@launchProjectEdit
            group(Str.t(R.string.properties_reset)) {
                for (key in listOf(KfKeys.POSITION, KfKeys.SCALE, KfKeys.ROTATION, KfKeys.OPACITY)) {
                    if (!c.kf.containsKey(key)) continue
                    val (eff, param) = KfKeys.engine(key)
                    engine.tryExec("effects.toggleAnimation", JSONObject().put("clip", id).put("effect", eff).put("param", param)).onFailure { onMessage(friendly(it.message)) }
                }
                setParam(id, "motion", "position", JSONArray().put(q.width / 2.0).put(q.height / 2.0))
                setParam(id, "motion", "scale", 100.0)
                setParam(id, "motion", "rotation", 0.0)
                setParam(id, "opacity", "opacity", 100.0)
            }
            refresh()
        }
    }

    override fun deleteKeyframe(id: Long, key: String, mt: Long) {
        launchProjectEdit {
            val (eff, param) = KfKeys.engine(key)
            engine.tryExec("effects.deleteKeyframe", JSONObject().put("clip", id).put("effect", eff).put("param", param).put("mediaTime", mt))
                .onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    /**
     * Closes a sliver at [id]'s edge before a transition goes there ([EdgeTransition.sliver]), so the engine finds both
     * clips: the left one plays on over it, or the right one starts earlier, or – neither has any more footage – the
     * right one moves up, with its sound. Within the caller's group. Nothing done where that would touch another clip.
     */
    private suspend fun closeSliver(id: Long, edgeIn: Boolean) {
        suspend fun now() = engine.snapshot().sequence?.let { q -> q.video.firstOrNull { t -> t.clips.any { it.id == id } }?.let { q to it } }
        val fps = snapshot.fps.coerceAtLeast(1.0)
        for (left in listOf(true, false)) {
            val s = EdgeTransition.sliver(now()?.second ?: return, id, edgeIn, fps) ?: return
            engine.tryExec("timeline.trim", JSONObject().put("clip", if (left) s.left.id else s.right.id).put("edge", if (left) "out" else "in")
                .put("mode", "regular").put("delta", if (left) s.ticks else -s.ticks).put("linked", false))
        }
        val (q, t) = now() ?: return
        val s = EdgeTransition.sliver(t, id, edgeIn, fps) ?: return
        if (t.transitions.any { it.from == s.right.id }) return
        val partners = q.audio.flatMap { a -> a.clips.filter { s.right.link != null && it.link == s.right.link }.map { a to it } }
        if (partners.any { (a, c) -> a.locked || a.transitions.any { it.from == c.id } || a.clips.any { it.id != c.id && it.start < c.start && it.end > c.start - s.ticks.toDouble() / TICKS_PER_SECOND } }) return
        engine.tryExec("timeline.move", JSONObject().put("moves", JSONArray().put(JSONObject().put("clip", s.right.id).put("track", t.id)
            .put("time", exactTicks(s.right.start) - s.ticks))).put("insert", false).put("linked", true))
    }

    override fun setTransition(id: Long, edgeIn: Boolean, seconds: Float?) {
        launchProjectEdit {
            val (_, t, audio) = find(id) ?: return@launchProjectEdit
            val old = t.transitions.filter { if (edgeIn) it.to == id else it.from == id }.map { it.id }
            val frames = seconds?.let { Math.round(it * snapshot.fps).toInt().coerceAtLeast(1) }
            // one engine edit, replacing what is on that edge: one undo step, and nothing half done when it is refused
            EdgeTransition.command(id, edgeIn, frames, audio, old)?.let { (cmd, p) ->
                val sliver = !audio && frames != null && EdgeTransition.sliver(t, id, edgeIn, snapshot.fps.coerceAtLeast(1.0)) != null
                val top = if (sliver) undoTop() ?: return@launchProjectEdit else null
                val r = group(Str.t(R.string.projectcontroller_undo_transition), on = sliver) {
                    if (sliver) closeSliver(id, edgeIn)
                    engine.tryExec(cmd, p)
                }
                r.onFailure {
                    if (sliver) rollBackTo(top)
                    onMessage(if (seconds == null) friendly(it.message) else Str.t(R.string.projectcontroller_fade_failed, friendly(it.message)))
                }
            }
            refresh()
        }
    }

    override fun setFade(id: Long, edgeIn: Boolean, seconds: Float) {
        launchProjectEdit {
            val (_, t, audio) = find(id) ?: return@launchProjectEdit
            val frames = Math.round(seconds * snapshot.fps).toInt().coerceAtLeast(1)
            // the fade already on this edge keeps its type and direction: the handle only sets how long it is
            val was = if (audio) null else t.transitions.firstOrNull { if (edgeIn) it.to == id && it.from == null else it.from == id && it.to == null }
            // (the engine's own command would dissolve into a clip that touches the edge: the bridge places a fade)
            engine.tryExec(
                "klipp.fadeAtCut",
                JSONObject().put("clip", id).put("effect", if (audio) "constant_power" else was?.effect ?: "cross_dissolve").put("frames", frames)
                    .put("edge", if (edgeIn) "in" else "out").put("audio", audio).put("reverse", was?.reverse == true),
            ).onFailure { onMessage(Str.t(R.string.projectcontroller_fade_failed, friendly(it.message))) }
            refresh()
        }
    }

    override fun resizeTransition(transition: Long, seconds: Float) {
        launchProjectEdit {
            val frames = Math.round(seconds * snapshot.fps).toInt().coerceAtLeast(1)
            engine.tryExec("sequence.setTransition", JSONObject().put("transition", transition).put("frames", frames))
                .onFailure { onMessage(Str.t(R.string.projectcontroller_fade_too_long)) }
            refresh()
        }
    }

    override fun setTransitionType(transition: Long, effect: String, reverse: Boolean) {
        launchProjectEdit {
            val q = snapshot.sequence ?: return@launchProjectEdit
            val audio = q.audio.any { t -> t.transitions.any { it.id == transition } }
            if (audio) return@launchProjectEdit
            val x = q.video.flatMap { it.transitions }.firstOrNull { it.id == transition } ?: return@launchProjectEdit
            if (x.effect == effect && x.reverse == reverse) return@launchProjectEdit
            val clip = x.to ?: x.from ?: return@launchProjectEdit
            val frames = Math.round(x.duration * snapshot.fps).toInt().coerceAtLeast(1)
            // the engine doesn't change the effect of a transition: remove and re-add, then the same position and length again
            // place [eff] where the old one was, with the same position and length
            suspend fun place(eff: String, rev: Boolean): Boolean {
                val o = JSONObject().put("clip", clip).put("effect", eff).put("frames", frames).put("edge", if (x.to != null) "in" else "out").put("reverse", rev)
                // (a fade on one side: the engine's own command would dissolve into a clip that touches the edge)
                val r = if (x.from == null || x.to == null) engine.tryExec("klipp.fadeAtCut", o.put("audio", false)) else engine.tryExec("sequence.applyVideoTransition", o)
                if (r.isFailure) return false
                val after = engine.snapshot().sequence?.video?.flatMap { it.transitions }?.firstOrNull { it.from == x.from && it.to == x.to }
                if (after != null && (kotlin.math.abs(after.start - x.start) > 1e-4 || kotlin.math.abs(after.duration - x.duration) > 1e-4)) {
                    engine.tryExec("sequence.setTransition", JSONObject().put("transition", after.id).put("start", secToTicks(x.start)).put("duration", secToTicks(x.duration)))
                }
                return true
            }
            group(Str.t(R.string.projectcontroller_undo_transition)) {
                engine.tryExec("sequence.removeTransition", JSONObject().put("transitions", JSONArray().put(transition))).onFailure { onMessage(friendly(it.message)); return@group }
                // if the new one failed: the old one back (never a vanished transition)
                if (!place(effect, reverse)) {
                    place(x.effect, x.reverse)
                    onMessage(Str.t(R.string.projectcontroller_transition_change_failed))
                }
            }
            refresh()
        }
    }

    override fun addCutTransition(right: Long, effect: String, seconds: Float, onAdded: (Long) -> Unit) {
        launchProjectEdit {
            val (_, t, audio) = find(right) ?: return@launchProjectEdit
            // already a transition at the edit point: select it instead
            t.transitions.firstOrNull { it.to == right }?.let { refresh(); onAdded(it.id); return@launchProjectEdit }
            val frames = Math.round(seconds * snapshot.fps).toInt().coerceAtLeast(1)
            val sliver = !audio && EdgeTransition.sliver(t, right, true, snapshot.fps.coerceAtLeast(1.0)) != null
            val top = if (sliver) undoTop() ?: return@launchProjectEdit else null
            val r = group(Str.t(R.string.projectcontroller_undo_transition), on = sliver) {
                if (sliver) closeSliver(right, true)
                engine.tryExec(
                    if (audio) "sequence.applyAudioTransition" else "sequence.applyVideoTransition",
                    JSONObject().put("clip", right).put("effect", if (audio) "constant_power" else effect).put("frames", frames).put("edge", "in"),
                )
            }
            if (sliver && r.isFailure) rollBackTo(top)
            refresh()
            r.onFailure { onMessage(Str.t(R.string.projectcontroller_transition_failed, friendly(it.message))); return@launchProjectEdit }
            val q = snapshot.sequence ?: return@launchProjectEdit
            (if (audio) q.audio else q.video).flatMap { it.transitions }.firstOrNull { it.to == right }?.let { onAdded(it.id) }
        }
    }

    override fun removeTransition(transition: Long) {
        launchProjectEdit {
            engine.tryExec("sequence.removeTransition", JSONObject().put("transitions", JSONArray().put(transition)))
                .onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun addTitle(text: String, at: Float, look: String, seconds: Double?, onAdded: (Long) -> Unit) {
        launchProjectEdit {
            val clip = group(Str.t(R.string.projectcontroller_undo_title)) {
                val current = if (snapshot.sequence == null) newProvisionalSequence() else snapshot
                val q = current.sequence ?: return@group null
                val l = TitleLook.parse(look)
                val size = titleSize(l.template, q.width.toDouble(), q.height.toDouble())
                // the default length from settings (credits rolls twice as long)
                val seconds = seconds ?: (se.gendut.klipp.AppPrefs.titleSeconds(context).toDouble() * if (l.template == TitleTemplate.ROLL) 2 else 1)
                // the topmost video track (always seen), free for the whole title – or a new track on top; else say why and make nothing
                val fps = current.fps.coerceAtLeast(1.0)
                fun f(sec: Double) = Math.round(sec * fps)
                val rows = state.tracks
                val place = titlePlace(
                    q.video.map { t -> t.clips.map { FrameSpan(f(it.start), f(it.start + it.duration)) } },
                    q.video.mapIndexed { i, t -> t.locked || state.locked(rows.videoRow(i)) },
                    f(at.toDouble()), f(seconds), se.gendut.klipp.MAX_VIDEO_TRACKS,
                )
                if (!place.ok) {
                    val top = q.video.size
                    onMessage(when (place.problem) {
                        TitlePlaceProblem.LOCKED -> Str.t(R.string.projectcontroller_title_top_locked, top, se.gendut.klipp.MAX_VIDEO_TRACKS)
                        else -> Str.t(R.string.projectcontroller_title_top_busy, top, (if (seconds % 1.0 == 0.0) "%.0f" else "%.1f").format(seconds), se.gendut.klipp.MAX_VIDEO_TRACKS)
                    })
                    return@group null
                }
                val p = JSONObject().put("text", text.ifBlank { Str.t(R.string.projectcontroller_default_title) }).put("time", FrameTime.ticks(at.toDouble(), fps))
                    .put("seconds", seconds)
                    .put("size", size.coerceAtLeast(12.0))
                    .put("position", JSONArray().put(q.width / 2.0).put(q.height * 0.82))
                // the track named (the engine refuses it if it isn't free); a new top track is added first – both one undo step
                place.track?.let { p.put("track", it) }
                if (place.create) engine.tryExec("sequence.addTracks", JSONObject().put("video", 1).put("audio", 0)).onFailure { onMessage(friendly(it.message)) }
                val r = engine.tryExec("graphics.newText", p)
                r.onFailure { onMessage(Str.t(R.string.projectcontroller_title_failed, friendly(it.message))) }
                r.getOrNull()?.optLong("clip")?.takeIf { it > 0 }?.also { if (look.isNotEmpty()) setParam(it, "graphic_text", "name", look) }
            }
            refresh()
            clip?.let { state.selected = it; state.inspecting = true; onAdded(it) }
        }
    }

    private class TextTyping(val step: Triple<Any, Long, Long>, val original: String)

    // Titles and captions own separate sessions but obey the same undo rules. The caller holds
    // editLock and has checked snapshotLost before looking up the current text.
    private inner class TextHistory {
        var saved: TextTyping? = null

        suspend fun save(id: Long, text: String, session: Any?, before: String?, write: suspend (Boolean) -> Result<*>): Boolean {
            if (before == text) return true
            val top = snapshot.undoIds.lastOrNull()
            val typing = saved?.takeIf { TypingSteps.replaces(it.step, session, id, top) }
            // Only undo on an explicit return to the original. Joining in place keeps the last
            // successful save even if the engine refuses the new text or cannot redo.
            if (typing != null && text == typing.original) {
                val undo = engine.tryExec("edit.undo", JSONObject())
                    .onSuccess { saved = null }
                    .onFailure { onMessage(friendly(it.message)) }
                refresh()
                return undo.isSuccess
            }
            val result = write(typing != null)
            result.onFailure { onMessage(friendly(it.message)) }
            refresh()
            val step = snapshot.undoIds.lastOrNull()
            saved = when {
                snapshotLost || step == null -> null
                result.isFailure -> typing?.takeIf { step == top }
                session == null || before == null || (typing == null && step == top) -> null
                else -> TextTyping(Triple(session, id, step), typing?.original ?: before)
            }
            return result.isSuccess
        }
    }

    private val titleHistory = TextHistory()
    private val captionHistory = TextHistory()

    private class PendingTitle(val id: Long, val epoch: Long, val text: String)
    private val pendingTitles = LinkedHashMap<Any, PendingTitle>()

    /** Keep drafts by typing session, in edit order. Typing back to the saved value withdraws the draft. */
    internal fun stageTitle(session: Any, id: Long, epoch: Long, text: String?) {
        synchronized(pendingTitles) {
            if (epoch != projectEpoch) return
            pendingTitles.values.removeAll { it.id == id }
            pendingTitles.remove(session)
            if (text != null) pendingTitles[session] = PendingTitle(id, epoch, text)
        }
    }

    internal fun flushTitle(session: Any) {
        val due = synchronized(pendingTitles) { pendingTitles[session] } ?: return
        scope.launch { editLock.withLock { flushTitlesLocked(due) } }
    }

    /** Flush up to this exact edit, or all sessions when leaving. A later keystroke has its own delay. */
    private suspend fun flushTitlesLocked(due: PendingTitle? = null): Boolean {
        val batch = synchronized(pendingTitles) {
            if (due != null && due !in pendingTitles.values) return true
            pendingTitles.toList()
        }
        var ok = true
        for ((session, draft) in batch) {
            if (synchronized(pendingTitles) { pendingTitles[session] === draft }) {
                if (!refreshIfLost()) return false
                val obsolete = draft.epoch != projectEpoch || find(draft.id)?.first?.text == null
                if (obsolete || setTitleLocked(draft.id, draft.text, null, null, null, session)) {
                    synchronized(pendingTitles) { pendingTitles.remove(session, draft) }
                } else ok = false
            }
            if (draft === due) break
        }
        return ok
    }

    /** Two controls can commit before the panel redraws. Apply each change to the last saved look. */
    internal fun editTitleLook(id: Long, change: (TitleLook) -> TitleLook) {
        launchProjectEdit {
            if (snapshotLost) {
                refresh()
                if (snapshotLost) return@launchProjectEdit
            }
            val text = find(id)?.first?.text ?: return@launchProjectEdit
            val look = change(TitleLook.parse(text.name))
            setTitleLocked(id, null, null, null, look.encode(), null)
        }
    }

    override fun setTitle(id: Long, text: String?, size: Float?, color: Int?, look: String?, session: Any?) {
        val epoch = snapshotEpoch
        scope.launch { editLock.withLock {
            if (epoch == projectEpoch) setTitleLocked(id, text, size, color, look, session)
        } }
    }

    private suspend fun setTitleLocked(id: Long, text: String?, size: Float?, color: Int?, look: String?, session: Any?): Boolean {
        if (!refreshIfLost()) return false
        if (text != null) {
            // A non-cancellable scope has a different Job. Keep refresh follow-ups inside this lock.
            val saved = withContext(NonCancellable) {
                val owner = editLock.holder
                editLock.holder = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                try {
                    titleHistory.save(id, text, session, find(id)?.first?.text?.text) { join ->
                        writeTitleText(id, text, join)
                    }
                } finally {
                    editLock.holder = owner
                }
            }
            if (!saved) return false
        }
        if (size == null && color == null && look == null) return true
        if (!refreshIfLost()) return false
        size?.let { setParam(id, "graphic_text", "size", it.coerceIn(1f, se.gendut.klipp.TITLE_SIZE_ENGINE_MAX).toDouble()) }
        color?.let { setParam(id, "graphic_text", "fill_color", "#%06x".format(it and 0xFFFFFF)) }
        look?.let { setParam(id, "graphic_text", "name", it) }
        refresh()
        return true
    }

    private suspend fun writeTitleText(id: Long, text: String, join: Boolean): Result<*> {
        val begin = engine.tryExec("klipp.beginGroup", JSONObject().put("withLast", join))
        if (begin.isFailure) return begin
        val end: Result<*>
        val saved = try {
            val set = engine.tryExec("graphics.setText", JSONObject().put("clip", id).put("text", text))
            if (set.isSuccess) {
                val name = text.lines().firstOrNull()?.trim()?.take(40)?.ifBlank { null }
                    ?: Str.t(R.string.projectcontroller_default_title)
                // A failed rename is reported separately. The text itself was saved.
                engine.tryExec("clip.rename", JSONObject().put("clip", id).put("name", name))
                    .onFailure { onMessage(friendly(it.message)) }
            }
            set
        } finally {
            end = engine.tryExec("klipp.endGroup", JSONObject().put("label", Str.t(R.string.projectcontroller_undo_title_text)))
        }
        return if (saved.isFailure) saved else end
    }

    override fun afterCaptionEdits(done: () -> Unit) {
        scope.launch { editLock.withLock { Unit }; done() }
    }

    /** Under the edit lock, never base the next edit on a read that failed after a write. */
    private suspend fun refreshIfLost(): Boolean {
        if (snapshotLost) refresh()
        return !snapshotLost
    }

    override fun setCaptionText(id: Long, text: String, session: Any?) {
        val epoch = displayedEpoch() ?: return
        scope.launch { editLock.toTheEnd {
            if (epoch != displayedEpoch()) return@toTheEnd
            if (!refreshIfLost()) return@toTheEnd
            val before = captionsShown(id).singleOrNull()?.text
            captionHistory.save(id, text, session, before) { join -> writeCaptionText(id, text, join) }
        } }
    }

    private suspend fun writeCaptionText(id: Long, text: String, join: Boolean): Result<*> {
        val params = JSONObject().put("caption", id).put("text", text)
        if (!join) return engine.tryExec("captions.setText", params)
        val begin = engine.tryExec("klipp.beginGroup", JSONObject().put("withLast", true))
        if (begin.isFailure) return begin
        val end: Result<*>
        val saved = try {
            engine.tryExec("captions.setText", params)
        } finally {
            end = engine.tryExec("klipp.endGroup", JSONObject())
        }
        return if (saved.isFailure) saved else end
    }

    override fun deleteCaption(id: Long) {
        launchProjectEdit {
            engine.tryExec("captions.delete", JSONObject().put("captions", JSONArray().put(id))).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    private fun frames(dt: Float) = Math.round(dt * snapshot.fps)

    override fun moveCaption(id: Long, dt: Float) {
        val f = frames(dt).takeIf { it != 0L } ?: return
        launchProjectEdit {
            engine.tryExec("captions.move", JSONObject().put("captions", JSONArray().put(id)).put("deltaFrames", f)).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    override fun trimCaption(id: Long, inEdge: Boolean, dt: Float) {
        val f = frames(dt).takeIf { it != 0L } ?: return
        launchProjectEdit {
            if (!refreshIfLost()) return@launchProjectEdit
            val before = captionsShown(id)
            engine.tryExec("captions.trim", JSONObject().put("caption", id).put("edge", if (inEdge) "in" else "out").put("deltaFrames", f))
                .onSuccess { carryWords(before, setOf(id)) }
                .onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    /** The captions [ids] as the snapshot has them, on shown and hidden tracks. */
    private fun captionsShown(vararg ids: Long): List<CaptionSnap> =
        snapshot.sequence?.let { q -> (q.captions + q.hiddenCaptions).filter { it.id in ids } }.orEmpty()

    /** The caller holds editLock. Retry only the read so a temporary failure cannot replay the edit. */
    private suspend fun readCaptionSequence(): SequenceSnap? {
        repeat(2) {
            try {
                return engine.snapshot().sequence
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed read is independent of the edit, which has already succeeded.
            }
        }
        se.gendut.klipp.CrashReport.note("captions: could not read word markers after edit")
        return null
    }

    /** An interrupted marker read must not leave the committed edit off the timeline.
     * Import already refreshes in its own finally block. */
    private suspend fun readAfterCaptionEdit(): SequenceSnap? = try {
        readCaptionSequence()
    } catch (e: CancellationException) {
        if (kotlin.coroutines.coroutineContext.isActive) refresh()
        throw e
    }

    /** An edit made the captions [after] of [before]: the words keep the times they are spoken at. Call before [refresh]. */
    private suspend fun carryWords(before: List<CaptionSnap>, after: Set<Long>) {
        if (before.isEmpty() || before.any { wordTimes.starts(it) == null }) return
        val q = readAfterCaptionEdit() ?: return
        wordTimes = wordTimes.carried(before, (q.captions + q.hiddenCaptions).filter { it.id in after })
    }

    override fun addCaption(at: Float, text: String?, track: Long?, seconds: Float?, onAdded: (Long) -> Unit) {
        launchProjectEdit {
            if (!refreshIfLost()) return@launchProjectEdit
            val current = if (snapshot.sequence == null) newProvisionalSequence() else snapshot
            // the given track, else the first visible one (the engine creates one if there is none)
            val track = track?.takeIf { t -> current.sequence?.captionTracks?.any { it.id == t } == true } ?: current.sequence?.captionTracks?.firstOrNull { it.enabled }?.id
            engine.tryExec("captions.add", captionParams(at, text, track, seconds, current.fps))
                .onSuccess { r -> refresh(); onAdded(r.optLong("caption")) }
                .onFailure { onMessage(captionRefusal(it.message)); refresh() }
        }
    }

    /** What captions.add takes for a line at [at], see [addCaption]. */
    private fun captionParams(at: Float, text: String?, track: Long?, seconds: Float?, fps: Double): JSONObject {
        // in whole frames (see "frames" above): the engine floors seconds, so a playhead at a caption's end (5.2 s as
        // the Float 5.1999998) went in a frame early, inside that caption – and the engine refused the line
        val (time, len) = captionAddTiming(at, (seconds ?: se.gendut.klipp.AppPrefs.captionSeconds(context)).toDouble(), fps)
        val p = JSONObject().put("time", time).put("text", text?.takeIf { it.isNotBlank() } ?: Str.t(R.string.projectcontroller_new_caption)).put("durationSeconds", len)
        track?.let { p.put("track", it) }
        return p
    }

    private fun captionRefusal(m: String?) = if (m?.contains("covers") == true) Str.t(R.string.projectcontroller_caption_exists) else friendly(m)

    override fun saveWrittenCaption(slot: se.gendut.klipp.CaptionSlot, text: String, track: Long?, newTrackName: String, done: (Long?, Long?) -> Unit) {
        // the project the line was written in (null while another one is being opened: the epoch is already the new
        // one's, but the timeline shown – and the slot – are still the old one's)
        val epoch = displayedEpoch()
        scope.launch {
            var saved: Pair<Long, Long>? = null
            try {
                editLock.toTheEnd {
                    if (epoch != projectEpoch || !slot.ok || text.isBlank()) { onMessage(Str.t(R.string.capfind_changed)); return@toTheEnd }
                    saved = writeCaptionLocked(slot, text, track, newTrackName)
                    refresh()
                }
            } finally {
                done(saved?.first, saved?.second)
            }
        }
    }

    /** [saveWrittenCaption]'s step: the caption and its track, or null – nothing changed, and why is said. The caller holds [editLock]. */
    private suspend fun writeCaptionLocked(slot: se.gendut.klipp.CaptionSlot, text: String, track: Long?, newTrackName: String): Pair<Long, Long>? {
        // (the engine's own state, not the one shown: it tells whether the track is still there and what to go back to)
        val before = try { engine.snapshot() } catch (e: Exception) { onMessage(friendly(e.message)); return null }
        if (track != null && before.sequence?.captionTracks?.any { it.id == track } != true) { onMessage(Str.t(R.string.capfind_changed)); return null }
        val format = openFormat
        return try {
            group(Str.t(R.string.projectcontroller_new_caption)) {
                val fps = (if (before.sequence == null) newProvisionalSequence() else before).fps
                val on = track ?: engine.exec("captions.newTrack", JSONObject().put("name", newTrackName)).getLong("track")
                engine.exec("captions.add", captionParams(slot.start, text, on, slot.length, fps)).getLong("caption") to on
            }
        } catch (e: Exception) {
            rollBackTo(UndoPoint(before.undoIds.lastOrNull()))
            openFormat = format
            onMessage(captionRefusal(e.message))
            null
        }
    }

    private fun stepEngine(label: Int) = object : UndoStepEngine {
        override suspend fun top(): Result<Long?> = runCatching { engine.snapshot().undoIds.lastOrNull() }
        override suspend fun begin(): Result<*> = engine.tryExec("klipp.beginGroup", JSONObject())
        override suspend fun end(): Result<*> = engine.tryExec("klipp.endGroup", JSONObject().put("label", Str.t(label)))
        override suspend fun undo(): Result<*> = engine.tryExec("edit.undo", JSONObject())
        override suspend fun clearRedo() { engine.tryExec("klipp.clearRedo", JSONObject()) }
    }

    private fun captionEngine(label: Int) = object : CaptionStepEngine, UndoStepEngine by stepEngine(label) {
        // (the engine's answer names the new captions, the right parts – the left one keeps its id)
        override suspend fun split(id: Long, frame: Long): Result<Long?> =
            engine.tryExec("captions.split", JSONObject().put("caption", id).put("frame", frame)).map { r -> r.optJSONArray("captions")?.optLong(0) }
        override suspend fun setText(id: Long, text: String): Result<*> =
            engine.tryExec("captions.setText", JSONObject().put("caption", id).put("text", text))
    }

    override fun splitAtCaptionCaret(expected: se.gendut.klipp.UiCaption, gap: Int, done: (Long?) -> Unit) {
        val epoch = projectEpoch.takeIf { switching == 0 && snapshotOf == currentId }
        scope.launch { editLock.toTheEnd {
            var result: Long? = null
            try {
                if (epoch == null || epoch != projectEpoch || snapshotOf != currentId) return@toTheEnd
                if (!refreshIfLost()) return@toTheEnd
                val before = captionsShown(expected.id)
                val c = before.singleOrNull()
                if (c == null || c.track != expected.track || c.text != expected.text ||
                    c.start.toFloat() != expected.start || c.end.toFloat() != expected.end) {
                    onMessage(Str.t(R.string.capfind_changed))
                    return@toTheEnd
                }
                val cut = se.gendut.klipp.captionCaretCut(c.text, gap, c.start, c.end, snapshot.fps, wordTimes.starts(c))
                if (cut == null) {
                    onMessage(Str.t(R.string.caption_caret_invalid))
                    return@toTheEnd
                }
                val e = captionEngine(R.string.capgesture_undo_split)
                val right = undoStep(e) { splitWithTexts(e, c.id, cut.first, cut.second) }
                    .onSuccess { carryWords(before, setOf(c.id, it)) }
                    .onFailure { onMessage(friendly(it.message)) }.getOrNull()
                refresh()
                result = right
            } finally {
                done(result)
            }
        } }
    }

    override fun splitCaption(id: Long, at: Float) {
        val epoch = displayedEpoch() ?: return
        scope.launch { editLock.toTheEnd {
            if (epoch != displayedEpoch()) return@toTheEnd
            if (!refreshIfLost()) return@toTheEnd
            val before = captionsShown(id)
            val frame = Math.round(at * snapshot.fps)
            val whole = before.firstOrNull()
            // (asked here too: the caption may have gone or changed while this waited for the lock)
            if (whole == null) { onMessage(Str.t(R.string.capfind_changed)); return@toTheEnd }
            if (!se.gendut.klipp.captionCanSplit(whole.text)) { onMessage(Str.t(R.string.capgesture_split_word)); return@toTheEnd }
            // (the engine leaves the whole text in both parts: each gets its own words, in the same undo step)
            val texts = se.gendut.klipp.captionSplitText(whole.text, whole.start, whole.end, frame / snapshot.fps.coerceAtLeast(1.0), wordTimes.starts(whole))
            val e = captionEngine(R.string.capgesture_undo_split)
            undoStep(e) { splitWithTexts(e, id, frame, texts) }
                .onSuccess { right -> carryWords(before, setOf(id, right)) }
                .onFailure { onMessage(friendly(it.message)) }
            refresh()
        } }
    }

    override fun captionSplitTexts(c: se.gendut.klipp.UiCaption, at: Float): Pair<String, String> =
        se.gendut.klipp.captionSplitText(c.text, c.start.toDouble(), c.end.toDouble(), at.toDouble(),
            captionsShown(c.id).firstOrNull { it.text == c.text }?.let { wordTimes.starts(it) })

    override fun mergeCaptions(id: Long, next: Long) {
        launchProjectEdit {
            if (!refreshIfLost()) return@launchProjectEdit
            val before = captionsShown(id, next)
            // (the engine checks that they are neighbors on one track, and changes nothing when they aren't)
            engine.tryExec("captions.merge", JSONObject().put("captions", JSONArray().put(id).put(next)))
                .onSuccess { if (before.size == 2) carryWords(before, setOf(id)) }
                .onFailure { onMessage(if (it.message?.contains("next to each other") == true) Str.t(R.string.capfind_changed) else friendly(it.message)) }
            refresh()
        }
    }

    override fun replaceCaptionTexts(edits: List<se.gendut.klipp.CaptionTextEdit>, done: (Boolean) -> Unit) =
        editCaptionTexts(edits, R.string.capfind_undo_replace, done)

    // (the word times aren't swapped along: the words aren't spoken where their text now stands. Swapped back, or undone,
    // each text is where its times were made for, and has them again)
    override fun swapCaptionTexts(a: se.gendut.klipp.UiCaption, b: se.gendut.klipp.UiCaption, done: (Boolean) -> Unit) =
        editCaptionTexts(se.gendut.klipp.captionSwapEdits(a, b), R.string.capgesture_undo_swap, done)

    /** Several captions' texts as one undo step named [label], all or nothing (see [replaceCaptionTexts]). */
    private fun editCaptionTexts(edits: List<se.gendut.klipp.CaptionTextEdit>, label: Int, done: (Boolean) -> Unit) {
        val epoch = displayedEpoch()
        scope.launch { editLock.toTheEnd {
            var changed = false
            try {
                if (epoch == null || epoch != displayedEpoch()) return@toTheEnd
                // (the texts as the engine has them now, shown and hidden: one saved since the search isn't written over)
                val now = runCatching { engine.snapshot() }.getOrNull()?.sequence?.let { q -> (q.captions + q.hiddenCaptions).associate { it.id to it.text } }.orEmpty()
                if (!se.gendut.klipp.CaptionSearch.current(edits, now)) onMessage(Str.t(R.string.capfind_changed))
                else {
                    val e = captionEngine(label)
                    val r = undoStep(e) { setTexts(e, edits.map { it.id to it.after }) }
                    r.onFailure { onMessage(friendly(it.message)) }
                    changed = r.isSuccess
                }
                refresh()
            } finally {
                done(changed)
            }
        } }
    }

    override fun setCaptionStyle(track: Long, values: Map<String, Any>) {
        val frozen = values.toMap()
        editCaptionStyle(track) { frozen }
    }

    override fun editCaptionStyle(track: Long, change: (CaptionStyle) -> Map<String, Any>) {
        val epoch = displayedEpoch()
        scope.launch { editLock.toTheEnd {
            if (epoch == null || epoch != displayedEpoch()) return@toTheEnd
            if (!refreshIfLost()) return@toTheEnd
            val q = snapshot.sequence ?: return@toTheEnd
            val t = q.captionTracks.firstOrNull { it.id == track } ?: return@toTheEnd
            val values = change(t.style)
            val next = CaptionStyleChange.of(t.name, t.style, q.height > q.width, values) ?: return@toTheEnd
            if (next.name == t.name && next.style.isEmpty()) return@toTheEnd
            // The track name carries Klipp's settings. Never keep half a preset if the other write fails.
            val result = if (next.name != t.name || values.keys.any { it in CaptionStyleChange.KLIPP_KEYS }) {
                undoStep(stepEngine(R.string.projectcontroller_undo_caption_style)) { applyCaptionStyle(t, next) }
            } else applyCaptionStyle(t, next)
            result.onFailure { onMessage(friendly(it.message)) }
            refresh()
        } }
    }

    private suspend fun applyCaptionStyle(t: CaptionTrackSnap, next: CaptionStyleChange): Result<Unit> {
        if (next.name != t.name) {
            engine.tryExec("captions.setTrack", JSONObject().put("track", t.id).put("name", next.name))
                .exceptionOrNull()?.let { return Result.failure(it) }
        }
        if (next.style.isEmpty()) return Result.success(Unit)
        val p = JSONObject().put("track", t.id)
        next.style.forEach { (k, x) -> p.put(k, x) }
        return engine.tryExec("captions.setStyle", p).map { Unit }
    }

    /**
     * Fit the track's placement to a platform's safe area (see [CaptionFit]): the message to show – what was done, or why
     * it couldn't be. One undo step; the text, the times and the look stay.
     */
    override fun fitCaptionsToSafeArea(track: Long, platform: String): String {
        val q = snapshot.sequence ?: return Str.t(R.string.captionfit_empty)
        val t = q.captionTracks.firstOrNull { it.id == track } ?: return Str.t(R.string.captionfit_empty)
        val p = SafeZones.byKey(platform) ?: return Str.t(R.string.captionfit_empty)
        // what is on screen at a time: the whole caption, or its pages when a few words are shown at a time
        val texts = (q.captions + q.hiddenCaptions).filter { it.track == track }.flatMap { c ->
            if (t.style.wordColor != null && t.style.wordCount > 0) CaptionWords.steps(c.text, c.start, c.end, q.wordsFor(c), t.style.wordCount).map { it.text }.distinct() else listOf(c.text)
        }
        val r = CaptionFit.fit(texts, t.style, q.width, q.height, SafeZones.of(p))
        val name = Str.t(p.label)
        return when (r.problem) {
            CaptionFit.Problem.EMPTY -> Str.t(R.string.captionfit_empty)
            CaptionFit.Problem.TOO_TALL -> Str.t(R.string.captionfit_too_tall, name)
            CaptionFit.Problem.TOO_WIDE -> Str.t(R.string.captionfit_too_wide, name)
            null -> {
                val v = r.values.orEmpty()
                val st = t.style
                val changed = v.any { (k, x) ->
                    when (k) {
                        "margin" -> abs((x as Number).toFloat() - st.margin) > 1e-4f
                        "centerY" -> st.centerY == null || abs((x as Number).toFloat() - st.centerY) > 1e-4f
                        else -> true
                    }
                }
                if (!changed) Str.t(R.string.captionfit_already, name)
                else {
                    setCaptionStyle(track, v)
                    val size = (v["size"] as? Number)?.toFloat()
                    if (size != null) Str.t(R.string.captionfit_done_smaller, name, Math.round(st.size), Math.round(size)) else Str.t(R.string.captionfit_done, name)
                }
            }
        }
    }

    /** Show or hide one caption track (in the picture and the export) – the others stay as they are. */
    override fun setCaptionTrackVisible(track: Long, visible: Boolean) {
        launchProjectEdit {
            engine.tryExec("captions.setTrack", JSONObject().put("track", track).put("enabled", visible)).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    /** A caption track's name (Klipp's settings kept after it). */
    override fun renameCaptionTrack(track: Long, name: String) {
        val clean = name.replace(CaptionStyle.WORD_TAG, "").trim()
        if (clean.isEmpty()) return
        launchProjectEdit {
            if (!refreshIfLost()) return@launchProjectEdit
            val t = snapshot.sequence?.captionTracks?.firstOrNull { it.id == track } ?: return@launchProjectEdit
            val tag = t.name.removePrefix(CaptionStyle.shownName(t.name))
            engine.tryExec("captions.setTrack", JSONObject().put("track", track).put("name", clean + tag)).onFailure { onMessage(friendly(it.message)) }
            refresh()
        }
    }

    /** A new, empty caption track named [name]; [onMade] gets its id. */
    override fun newCaptionTrack(name: String, onMade: (Long) -> Unit) {
        createCaptionTrack(name, onMade)
    }

    // The speech panel can close and reopen while a new track is waiting for the edit lock.
    // Keep the reservation through onMade, and let a refused edit release it too.
    private var pendingAutoTrack: kotlinx.coroutines.Job? = null
    internal val creatingAutoTrack get() = pendingAutoTrack?.isCompleted == false

    internal fun newAutoCaptionTrack(name: String, onMade: (Long) -> Unit) {
        if (creatingAutoTrack) return
        pendingAutoTrack = createCaptionTrack(name, onMade)
    }

    private fun createCaptionTrack(name: String, onMade: (Long) -> Unit) = launchProjectEdit {
        if (!refreshIfLost()) return@launchProjectEdit
        if (snapshot.sequence == null) newProvisionalSequence()
        engine.tryExec("captions.newTrack", JSONObject().put("name", name))
            .onSuccess { r -> refresh(); onMade(r.optLong("track")) }
            .onFailure { onMessage(friendly(it.message)); refresh() }
    }

    override fun duplicateCaption(id: Long) {
        val epoch = displayedEpoch() ?: return
        val source = captionsShown(id).singleOrNull() ?: return
        scope.launch { editLock.toTheEnd {
            if (epoch != displayedEpoch()) {
                onMessage(Str.t(R.string.capfind_changed))
                return@toTheEnd
            }
            if (!refreshIfLost()) return@toTheEnd
            val current = state.captions.find { it.id == id }
            if (source != captionsShown(id).singleOrNull() ||
                snapshot.sequence?.captionTracks?.find { it.id == source.track }?.locked != false ||
                current == null || !se.gendut.klipp.canDuplicateCaption(state, current)) {
                onMessage(Str.t(R.string.capfind_changed))
                return@toTheEnd
            }
            val params = captionParams(se.gendut.klipp.captionFree(current.end), source.text, source.track, current.end - current.start, snapshot.fps)
            engine.tryExec("captions.add", params).onSuccess { result ->
                if (wordTimes.starts(source) != null) {
                    val q = readAfterCaptionEdit()
                    val copyId = result.optLong("caption")
                    q?.let { (it.captions + it.hiddenCaptions).find { c -> c.id == copyId } }
                        ?.let { wordTimes = wordTimes.duplicated(source, it) }
                }
            }.onFailure { onMessage(captionRefusal(it.message)) }
            refresh()
        } }
    }

    override fun deleteCaptionTrack(id: Long, expectedName: String, expectedCount: Int) {
        val track = captionTracks.find { it.id == id }
        if (track == null || track.name != expectedName || track.count != expectedCount) {
            onMessage(Str.t(R.string.capfind_changed))
            return
        }
        removeCaptionTracks(setOf(id), onlyEmpty = false)
    }

    override fun deleteCaptionTracks(ids: List<Long>) = removeCaptionTracks(ids.toSet(), onlyEmpty = true)

    private fun removeCaptionTracks(ids: Set<Long>, onlyEmpty: Boolean) {
        if (ids.isEmpty()) return
        val epoch = displayedEpoch() ?: return
        val revision = snapshot.editSerial
        scope.launch { editLock.toTheEnd {
            if (epoch != displayedEpoch()) {
                onMessage(Str.t(R.string.capfind_changed))
                return@toTheEnd
            }
            // An earlier write may have filled a track that still looks empty after a failed read.
            if (!refreshIfLost()) return@toTheEnd
            val tracks = captionTracks
            val targets = snapshot.sequence?.captionTracks.orEmpty().filter { it.id in ids }
            if (revision != snapshot.editSerial || targets.size != ids.size ||
                (onlyEmpty && targets.any { it.count != 0 })) {
                onMessage(Str.t(R.string.capfind_changed))
                return@toTheEnd
            }
            if (targets.any { it.locked }) {
                onMessage(Str.t(R.string.projectcontroller_track_locked))
                return@toTheEnd
            }
            val selected = se.gendut.klipp.captionEditTrack(state, tracks)
            val top = snapshot.undoIds.lastOrNull()
            val removed = undoStep(stepEngine(R.string.projectcontroller_undo_delete_caption_tracks)) {
                for (id in ids) {
                    engine.tryExec("captions.deleteTrack", JSONObject().put("track", id))
                        .exceptionOrNull()?.let { return@undoStep Result.failure<Unit>(it) }
                }
                Result.success(Unit)
            }
            removed.onFailure { onMessage(friendly(it.message)) }
            refresh()
            if (removed.isFailure || snapshotLost) return@toTheEnd
            val step = snapshot.undoIds.lastOrNull()?.takeIf { it != top } ?: return@toTheEnd
            if (onlyEmpty && captionTracks.none { it.id in ids }) {
                onMessage(Str.p(R.plurals.captiontracks_removed, targets.size, targets.size))
            }
            if (selected in ids && captionTracks.none { it.id == selected }) {
                val next = se.gendut.klipp.captionTrackAfterRemoval(tracks.map { it.id }, selected, ids)
                state.captionTrack = next
                state.alsoToStep(step, { state.captionTrack = selected }, { state.captionTrack = next })
            }
        } }
    }

    override fun captionStyle(track: Long) = snapshot.sequence?.captionTracks?.firstOrNull { it.id == track }?.style

    override fun importCaptions() {
        captionPicker?.invoke() ?: onMessage(Str.t(R.string.projectcontroller_picker_not_ready))
    }

    override fun exportCaptionsSrt(track: Long) {
        val seq = snapshot.sequence ?: return onMessage(Str.t(R.string.projectcontroller_captions_srt_none))
        val captions = se.gendut.klipp.CaptionSrt.exportable(seq.captions, seq.hiddenCaptions)
        val n = se.gendut.klipp.CaptionSrt.count(captions, track)
        if (n == 0) return onMessage(Str.t(R.string.projectcontroller_captions_srt_none))
        val text = se.gendut.klipp.CaptionSrt.of(captions, track)
        val trackName = seq.captionTracks.firstOrNull { it.id == track }?.let { CaptionStyle.shownName(it.name) }.orEmpty()
        val name = SrtSave.fileName(currentName.ifBlank { defaultName() }, trackName)
        val saver = captionSaver ?: return onMessage(Str.t(R.string.projectcontroller_picker_not_ready))
        // (kept on disk while the user picks the place: the app can be closed and made again meanwhile, and a callback
        // in memory was gone – the file picked stayed empty, nothing said (the alpha.14 review's B10))
        if (srtPicking) return
        srtPicking = true
        scope.launch {
            try {
                srtLock.withLock {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        DiskPairIo.writeText(pendingSrt, JSONObject().put("text", text).put("n", n).toString())
                    }
                }
                saver(name)
            } catch (e: CancellationException) {
                srtPicking = false
                throw e
            } catch (e: Exception) {
                srtPicking = false
                onMessage(Str.t(R.string.projectcontroller_captions_srt_failed, e.message.orEmpty()))
            }
        }
    }

    private val srtLock = Mutex()
    private var srtPicking = false

    /** The SRT waiting for its place ([exportCaptionsSrt] → [srtPicked]). */
    private val pendingSrt get() = File(context.filesDir, "pending_srt.json")

    /**
     * The place picked for the waiting SRT ([uri], null: none): written there whole or the document just made for it
     * removed, and said – see [SrtSave.picked] (a cancel in the write keeps the SRT waiting).
     */
    fun srtPicked(uri: Uri?) = scope.launch {
        srtPicking = false
        srtLock.withLock {
            SrtSave.picked(pendingSrt, uri, SrtSave.Resolver(context))?.let { onMessage(it) }
        }
    }

    /** Captions are in, from a file or an auto captions run: the track they are on. */
    var onCaptionsImported: ((Long) -> Unit)? = null

    /** Reads SRT/VTT: copied to the app's cache (the engine reads the file by path). */
    fun importCaptionsFrom(uri: Uri) = launchProjectEdit {
        // (a sequence made here for the captions, and the undo stack's top before it: a file the engine can't read took
        // nothing in, and an empty project was left with a new, empty sequence and an undo step for it)
        val priorFormat = openFormat
        var made = false
        val top = if (snapshot.sequence == null) undoTop() ?: return@launchProjectEdit else null
        try {
            val name = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { displayName(uri) }.ifBlank { Str.t(R.string.projectcontroller_captions_file_fallback) }
            val ext = name.substringAfterLast('.', "srt").lowercase().takeIf { it in setOf("srt", "vtt", "scc", "xml", "stl", "mcc", "txt") } ?: "srt"
            val dir = java.io.File(context.cacheDir, "captions").apply { mkdirs() }
            val f = java.io.File(dir, "${System.currentTimeMillis()}.$ext")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
            }
            if (top != null) {
                made = true
                newProvisionalSequence()
            }
            val before = snapshot.sequence?.captionTracks.orEmpty().map { it.id }.toSet()
            val r = engine.exec("captions.import", JSONObject().put("path", f.absolutePath).put("name", name.substringBeforeLast('.')))
            made = false
            refresh()
            snapshot.sequence?.captionTracks?.lastOrNull { it.id !in before }?.let { onCaptionsImported?.invoke(it.id) }
            onMessage(r.optInt("captions").let { n -> Str.p(R.plurals.projectcontroller_captions_imported, n, n) })
        } catch (e: Exception) {
            if (made) withContext(NonCancellable) {
                rollBackTo(top)
                openFormat = priorFormat
                runCatching { refresh() }
            }
            onMessage(Str.t(R.string.projectcontroller_captions_read_failed, e.message.orEmpty()))
        }
    }

    /**
     * Captions from a file the app wrote itself (auto captions), as one undo step: into the caption track [target], whose
     * lines they replace (see [CaptionReplace]), or into a new track called [name]. Returns the track they are on; null:
     * not imported – another project load, an edit since [expectedRevision], or the chosen track is gone, locked or was
     * written on since the run was asked for. Nothing is changed then, and no other track is used instead.
     * [captionWords]: the words the lines were made of (timeline seconds), for marking the spoken word. They are kept for
     * the new captions only ([CaptionWordTimes]) and never become transcript words.
     */
    internal suspend fun importCaptionFile(f: java.io.File, name: String, epoch: Long? = null, target: CaptionReplace.Target? = null,
                                           captionWords: List<SpeechLine> = emptyList(), expectedRevision: Int? = null): Long? = editLock.withLock {
        if (expectedRevision != null && expectedRevision != revision) return@withLock null
        // (made in another project load – auto captions finished after another project was opened: not imported there)
        if (!se.gendut.klipp.AnalysisGuard.sameLoad(epoch, projectEpoch)) return@withLock null
        // (whether the track may be replaced is told by the snapshot: an old one didn't have a line just written)
        if (snapshotLost) { refresh(); if (snapshotLost) throw java.io.IOException(Str.t(R.string.projectcontroller_generic_failed)) }
        val write = state.captionWrite
        if (target != null) {
            if (!CaptionReplace.ready(snapshot.sequence, target)) return@withLock null
            val open = state.selectedCaption.takeIf { state.editingCaption }
            val draft = write.track.takeIf { write.draft != null && (state.editingCaption || write.saving) }
            if (CaptionReplace.busy(target, open, draft, write.unfinished)) throw CaptionReplace.BeingEdited()
            write.importing = target.id
        }
        // (the snapshot read again however it ends: a failed step left it stale)
        try {
            val track = group(Str.t(R.string.projectcontroller_undo_auto_captions)) {
                if (snapshot.sequence == null) newProvisionalSequence()
                CaptionReplace.run(target?.id, f.absolutePath, name) { id, p -> engine.exec(id, p) }
            }
            // the word times, by the ids and frame-snapped times the engine gave the captions – in place before the refresh
            // below shows them. (couldn't be read: the captions are in all the same, marked by the transcript)
            if (captionWords.isNotEmpty()) readCaptionSequence()?.let { q ->
                wordTimes = withContext(Dispatchers.Default) { wordTimes.withTrack(track, q.captions + q.hiddenCaptions, captionWords, inPlace = target != null) }
            }
            track
        } finally {
            try { refresh() } finally { write.importing = null }
        }
    }

    // ------------------------------------------------------------------ text-based editing (the engine's transcript.*)

    /**
     * A word of the sequence transcript: its index in the list (what transcript.extract's from/to take), text and timeline
     * seconds – and where it is heard (A15-F27: every source keeps its words where clips on several tracks play at once):
     * its [clip] and its [index] in the transcript that clip reads (together the word's identity – what a cut names), the
     * media [item], the audio [track] (engine index, 0 = A1) and its [trackId], the [stream] and [channels] the clip plays,
     * and whether the clip plays backwards ([reversed]).
     */
    data class TxWord(
        val i: Int, val text: String, val start: Double, val end: Double,
        val clip: Long = 0, val index: Int = i, val item: Long = 0, val track: Int = 0, val trackId: Long = 0,
        val stream: Int = 0, val channels: List<Int> = emptyList(), val reversed: Boolean = false,
    ) {
        val mid get() = (start + end) / 2
        /** The word picked: its clip and its index there (unique in a sequence). */
        val key get() = clip to index
        /** The source it is heard from: one track's clips of one sound of one media item. */
        val source get() = SourceKey(trackId, item, stream, channels)
        /** The same word heard through another clip at the same time (one file on two tracks, streams reading one transcript). */
        val twinKey get() = TwinKey(item, index, start, end, text)

        companion object {
            /** A word of transcript.inspect's list ([k]: its place there). */
            fun of(o: JSONObject, k: Int) = TxWord(
                o.optInt("i", k), o.optString("text"), o.optLong("start") / TICKS_PER_SECOND.toDouble(), o.optLong("end") / TICKS_PER_SECOND.toDouble(),
                clip = o.optLong("clip"), index = o.optInt("index", k), item = o.optLong("item"), track = o.optInt("track"), trackId = o.optLong("trackId"),
                stream = o.optInt("stream"), channels = o.optJSONArray("channels")?.let { a -> List(a.length()) { a.optInt(it) } }.orEmpty(),
                reversed = o.optBoolean("reversed"),
            )
        }
    }

    data class SourceKey(val trackId: Long, val item: Long, val stream: Int, val channels: List<Int>)
    data class TwinKey(val item: Long, val index: Int, val start: Double, val end: Double, val text: String)

    /** Increases when a transcript changed (the transcript view re-reads the words). */
    var transcriptRevision by mutableIntStateOf(0)
        private set

    /**
     * The sounds the audio tracks' (enabled) clips play – each gets a transcript of its own (a camera file's two
     * microphones on A1 and A2 speak different words).
     */
    fun speechSounds(): List<SpeechSource> = snapshot.sequence?.audio.orEmpty().flatMap { t -> t.clips.filter { it.enabled && it.item > 0 } }.map { SpeechSource.of(it) }.distinct()

    /**
     * The sequence transcript as the view shows it: the shown sources' words in reading order (each source's paragraphs,
     * by time), the paragraphs (index ranges into [words]), and [all] the words of every source – what a cut can take.
     */
    data class TxText(val words: List<TxWord>, val paragraphs: List<IntRange>, val all: List<TxWord> = words, val sources: List<TxSource> = emptyList())

    /** An audio track that has words in the transcript: shown in the view or not (the view's choice, not the project's). */
    data class TxSource(val trackId: Long, val track: Int, val words: Int, val shown: Boolean)

    /** The words of the sequence transcript, every source's (empty without transcripts). */
    suspend fun transcriptWords(): List<TxWord> = editLock.withLock {
        val r = engine.tryExec("transcript.inspect").getOrNull() ?: return@withLock emptyList()
        val a = r.optJSONArray("words") ?: JSONArray()
        (0 until a.length()).map { k -> txWordOf(a.getJSONObject(k), k) }
    }

    /** A word of transcript.inspect's list ([k]: its place there). */
    private fun txWordOf(o: JSONObject, k: Int) = TxWord.of(o, k)

    /** The audio tracks (ids) whose words the transcript view leaves out, for this project load. */
    val hiddenTranscriptTracks: Set<Long> get() = projectSession.hiddenTranscriptTracks

    /** Show or leave out the words of audio track [trackId] in the transcript view (the words stay stored). */
    fun showTranscriptTrack(trackId: Long, shown: Boolean) {
        val now = hiddenTranscriptTracks
        projectSession.hiddenTranscriptTracks = if (shown) now - trackId else now + trackId
    }

    /**
     * Store a transcript of media item [item]'s sound [sound] (its audio stream and channels – what a clip plays; null:
     * the item's one transcript for every clip): words as (text, media start s, media end s). Replaces an earlier one of
     * that sound. [epoch] and [file]: the project load and the item's file the words were heard in – stored only if the
     * item is still that ([mayStoreTranscript]). False = not stored.
     */
    suspend fun setTranscript(item: Long, language: String, words: List<SpeechLine>, epoch: Long? = null, file: Uri? = null, sound: SpeechSource? = null, gen: Int? = null): Boolean = editLock.withLock {
        if (!mayStoreTranscript(item, epoch, file, gen)) return@withLock false
        val arr = JSONArray()
        for (w in words) arr.put(JSONObject().put("text", w.text).put("start", secToTicks(w.start)).put("end", secToTicks(maxOf(w.end, w.start))))
        val tr = JSONObject().put("language", language).put("source", "whisper").put("speakers", JSONArray()).put("words", arr)
        se.gendut.klipp.CrashReport.note("text edit: transcript for item $item stream ${sound?.stream}, ${words.size} words")
        engine.tryExec("transcript.set", soundParams(JSONObject().put("item", item).put("transcript", tr), sound)).onFailure { onMessage(friendly(it.message)) }
        refresh()
        transcriptRevision++
        true
    }

    /** [p] with the sound's stream and channels (as transcript.set / delete / klipp.transcriptOf take them). */
    private fun soundParams(p: JSONObject, sound: SpeechSource?): JSONObject {
        if (sound != null) p.put("stream", sound.stream).put("channels", JSONArray(sound.channels))
        return p
    }

    /**
     * A transcript made in the background is for item [item] of this project load: the same load ([projectEpoch]; the
     * numbers start from 1 in every project) and the same file ([file], null = no check; a number reused after an Undo
     * plays another). The caller holds [editLock] – the switch to another project holds it too.
     */
    private fun mayStoreTranscript(item: Long, epoch: Long?, file: Uri?, gen: Int? = null): Boolean =
        se.gendut.klipp.AnalysisGuard.sameLoad(epoch, projectEpoch) && (file == null || se.gendut.klipp.AnalysisGuard.sameFile(file, uriOf(item))) &&
            // (the file's content replaced while it was heard – the same address, another generation: the old file's words, F08)
            se.gendut.klipp.AnalysisGuard.sameContent(gen, sourceGenOf(item))

    /**
     * One media item's transcript: words with media seconds (empty without a transcript) – of the sound [sound] (a clip's
     * stream and channels, as that clip reads it); null: the one the source view shows (the first stream's, else the
     * item's main transcript).
     */
    suspend fun mediaWords(item: Long, sound: SpeechSource? = null): List<SpeechLine> = editLock.withLock {
        val a = engine.tryExec("klipp.transcriptOf", soundParams(JSONObject().put("item", item), sound)).getOrNull()?.optJSONArray("words") ?: return@withLock emptyList()
        (0 until a.length()).map { k ->
            val o = a.getJSONObject(k)
            SpeechLine(o.optLong("start") / TICKS_PER_SECOND.toDouble(), o.optLong("end") / TICKS_PER_SECOND.toDouble(), o.optString("text"))
        }
    }

    /**
     * Remove a media item's transcript of [sound] (a new run found no speech in it; null: all of the item's).
     * [epoch], [file]: as [setTranscript].
     */
    suspend fun deleteTranscript(item: Long, epoch: Long? = null, file: Uri? = null, sound: SpeechSource? = null, gen: Int? = null): Boolean = editLock.withLock {
        if (!mayStoreTranscript(item, epoch, file, gen)) return@withLock false
        if (engine.tryExec("transcript.delete", soundParams(JSONObject().put("items", JSONArray().put(item)), sound)).isSuccess) { refresh(); transcriptRevision++ }
        true
    }

    /**
     * Remove the picked [words] from the timeline and close the gap – one undo step. The words are named by identity
     * (clip + index), so of several sources speaking at once the one picked sets the range; the range (their earliest
     * start to their latest end, widened to frames) is cut on every unlocked track that is targeted or sync-locked, so
     * every word there whose middle lies in it goes too – what the transcript view's summary says ([se.gendut.klipp.transcriptCut]).
     */
    fun extractWords(words: List<TxWord>): kotlinx.coroutines.Job {
        val selection = words.toList()
        return launchProjectEdit {
            if (selection.isEmpty()) return@launchProjectEdit
            se.gendut.klipp.CrashReport.note("text edit: extract ${selection.size} words")
            val picked = JSONArray().apply { for (w in selection) put(JSONObject().put("clip", w.clip).put("index", w.index)) }
            val before = sliverSnapshot()?.sliverIds()
            group(Str.t(R.string.projectcontroller_undo_delete_text)) {
                engine.tryExec("transcript.extract", JSONObject().put("words", picked))
                    .onFailure { onMessage(friendly(it.message)); return@launchProjectEdit }
                if (before != null) sweepSlivers(before)
            }
            refresh()
            transcriptRevision++
            state.playhead = snapshot.playhead.toFloat()
        }
    }

    /**
     * Remove the pauses between words (longer than [minSec], keeping [keepSec] on each side) – within a take: between
     * words of one clip, or of pieces of the same file lying end to end (the bridge's own command; the engine's takes
     * every stretch without words, and removed the pictures between two interviews with it). [tracks]: the audio tracks
     * (ids) whose takes are looked through (null: all); a pause goes only where no other track's words are spoken.
     */
    fun removePauses(minSec: Double, keepSec: Double, tracks: Collection<Long>? = null) =
        transcriptCut("klipp.removePauses", R.string.projectcontroller_undo_remove_pauses, tracks) { JSONObject().put("minSeconds", minSec).put("keepSeconds", keepSec) }

    /**
     * Remove filler words ("eh", "öh" …) of [tracks] (ids; null: all) – never one another track's words are spoken over
     * (the engine leaves it). The film itself is cut, so only sounds that are no word go ([FILLERS]); "um" too when every
     * transcript in the project is known to be English ([ENGLISH_FILLERS]).
     */
    fun removeFillers(tracks: Collection<Long>? = null) =
        transcriptCut("transcript.removeFillers", R.string.projectcontroller_undo_remove_fillers, tracks) {
            JSONObject().put("fillers", JSONArray(if (onlyEnglishTranscripts()) FILLERS + ENGLISH_FILLERS else FILLERS))
        }

    /**
     * Whether every stored transcript was made as English. One whose language isn't known (heard with the language on
     * automatic: stored as "") counts as another. The caller holds [editLock].
     */
    private suspend fun onlyEnglishTranscripts(): Boolean {
        val made = engine.tryExec("transcript.inspect").getOrNull()?.optJSONArray("items") ?: return false
        return made.length() > 0 && (0 until made.length()).all { made.optJSONObject(it)?.optString("language") == "en" }
    }

    private fun withTracks(p: JSONObject, tracks: Collection<Long>?): JSONObject {
        if (tracks != null) p.put("tracks", JSONArray(tracks.toList()))
        return p
    }

    /** The cut [cmd] as one undo step, and what it removed said; its [params] are worked out with the lock held. */
    private fun transcriptCut(cmd: String, label: Int, tracks: Collection<Long>?, params: suspend () -> JSONObject): kotlinx.coroutines.Job {
        val selection = tracks?.toList()
        return launchProjectEdit {
            val p = withTracks(params(), selection)
            var removed = 0
            var seconds = 0.0
            se.gendut.klipp.CrashReport.note("text edit: $cmd")
            val before = sliverSnapshot()?.sliverIds()
            group(Str.t(label)) {
                engine.tryExec(cmd, p)
                    .onSuccess { removed = it.optInt("removed"); seconds = it.optDouble("seconds", 0.0) }
                    .onFailure { onMessage(friendly(it.message)); return@launchProjectEdit }
                if (removed > 0 && before != null) sweepSlivers(before)
            }
            refresh()
            transcriptRevision++
            onMessage(if (removed == 0) Str.t(R.string.projectcontroller_nothing_removed) else Str.p(R.plurals.projectcontroller_parts_removed, removed, removed, seconds))
        }
    }

    override val portrait: Boolean get() = snapshot.sequence?.let { it.height > it.width } == true

    override val captionsVisible: Boolean get() = snapshot.sequence?.captionTracks?.any { it.enabled } == true
    override val hasCaptionTrack: Boolean get() = snapshot.sequence?.captionTracks?.isNotEmpty() == true
    override val captionTracks: List<se.gendut.klipp.CaptionTrackUi> get() = snapshot.sequence?.captionTracks.orEmpty().map {
        se.gendut.klipp.CaptionTrackUi(it.id, CaptionStyle.shownName(it.name).ifBlank { Str.t(R.string.captionui_track_unnamed) }, it.count, it.enabled)
    }

    override fun setCaptionsVisible(visible: Boolean) {
        val epoch = displayedEpoch() ?: return
        scope.launch { editLock.toTheEnd {
            if (epoch != displayedEpoch() || !refreshIfLost()) return@toTheEnd
            val targets = snapshot.sequence?.captionTracks.orEmpty().filter { it.enabled != visible }
            if (targets.isEmpty()) return@toTheEnd
            val label = if (visible) R.string.timeline_show_captions else R.string.timeline_hide_captions
            undoStep(stepEngine(label)) {
                for (t in targets) {
                    engine.tryExec("captions.setTrack", JSONObject().put("track", t.id).put("enabled", visible))
                        .exceptionOrNull()?.let { return@undoStep Result.failure<Unit>(it) }
                }
                Result.success(Unit)
            }.onFailure { onMessage(friendly(it.message)) }
            refresh()
        } }
    }

    private fun toUi(s: Snapshot, rows: List<TrackDef>): List<Clip> {
        val q = s.sequence ?: return emptyList()
        val out = ArrayList<Clip>()
        val media = s.media.associateBy { it.id }
        q.video.forEachIndexed { k, t ->
            for (c in t.clips) out += c.toUi(rows.videoRow(k), if (c.isTitle) ClipKind.TITLE else ClipKind.VIDEO, media[c.item], rows.lastIndex)
        }
        q.audio.forEachIndexed { k, t ->
            // a sound file of its own (music, a sound, a recorded voice) in the music color; a video's sound in the quiet one
            for (c in t.clips) out += c.toUi(rows.audioRow(k), if (media[c.item]?.hasVideo == false) ClipKind.MUSIC else ClipKind.AUDIO, media[c.item], rows.lastIndex)
        }
        return out
    }

    private fun ClipSnap.toUi(track: Int, kind: ClipKind, m: MediaInfo?, lastRow: Int): Clip {
        // titles can be extended as far as you like
        // the file's length according to Media3 (same as the player) – the one that limits how far the clip can be extended
        // (a picture too: it lasts as long as its clip is made)
        val total = if (isTitle || m?.still == true) (sourceIn + duration + 3600).toFloat() else (MediaProbe.length(uriOf(item), m?.duration) ?: (sourceIn + duration)).toFloat()
        return Clip(
            id = id,
            name = name,
            kind = kind,
            track = track.coerceIn(0, lastRow),
            start = start.toFloat(),
            length = duration.toFloat(),
            srcIn = sourceIn.toFloat(),
            srcLen = total,
            scene = (item % 5).toInt(),
            item = item,
            speed = speed.toFloat(),
            link = link,
            enabled = enabled,
            hold = hold != null,
            reverse = reverse,
            holdAt = hold?.toFloat(),
            group = group,
            label = se.gendut.klipp.ClipLabel.of(label),
            audioStream = audioStream,
            sourceChannels = sourceChannels,
        )
    }

    fun close() {
        // (only this controller's: a new one may have set its own already)
        if (McrawStore.relink === mcrawRelink) McrawStore.relink = null
        if (McrawStore.has === mcrawHas) McrawStore.has = null
        if (McrawStore.remove === mcrawRemove) McrawStore.remove = null
        if (McrawStore.kick === mcrawKick) McrawStore.kick = null
        // a pending save happens before the engine is released – off the main thread, once the edit lock is free (never
        // waited for here: R01, F02 – see ControllerClose)
        val pending = saveJob?.isActive == true
        saveJob?.cancel()
        ControllerClose.close(editLock, if (pending) ({ saveLocked(); Unit }) else null, {
            engine.close()
            projectSession.close()
        })
    }
}

/** Preset speed ramps: the speed (times the clip's) along the clip, u = 0..1. */
enum class SpeedRamp(@androidx.annotation.StringRes private val labelRes: Int, private val f: (Double) -> Double) {
    SLOW_MID(R.string.projectcontroller_ramp_slow_mid, { u -> 1.0 - 0.7 * bump(u) }),
    INTO_SLOW(R.string.projectcontroller_ramp_into_slow, { u -> 1.0 - 0.7 * smooth(0.3, 0.7, u) }),
    FROM_SLOW(R.string.projectcontroller_ramp_from_slow, { u -> 0.3 + 0.7 * smooth(0.3, 0.7, u) }),
    FAST_MID(R.string.projectcontroller_ramp_fast_mid, { u -> 1.0 + 2.0 * bump(u) });

    val label: String get() = Str.t(labelRes)

    fun factor(u: Double) = f(u)

    /** Where the clip is split (timeline seconds) and the speed (%) in each piece. */
    class Plan(val cuts: List<Double>, val speeds: List<Int>)

    companion object {
        private fun smooth(e0: Double, e1: Double, x: Double): Double {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
            return t * t * (3 - 2 * t)
        }
        /** 0 at the ends, 1 in the middle (smooth transitions). */
        private fun bump(u: Double) = smooth(0.15, 0.4, u) * (1 - smooth(0.6, 0.85, u))

        /**
         * The clip ([start], [duration] on the timeline, speed [speed]) in equally long pieces of the source (~¼ s, 6–20
         * pieces); adjacent pieces with the same speed are merged.
         */
        fun plan(r: SpeedRamp, start: Double, duration: Double, speed: Double): Plan {
            val n = ((duration * speed) / 0.25).toInt().coerceIn(6, 20)
            val speeds = (0 until n).map { i -> (speed * 100 * r.factor((i + 0.5) / n)).toInt().coerceIn(5, 1000) }
            val cuts = ArrayList<Double>(); val out = ArrayList<Int>()
            for (i in 0 until n) {
                if (i > 0 && speeds[i] == out.last()) continue
                if (i > 0) cuts += start + duration * i / n
                out += speeds[i]
            }
            return Plan(cuts, out)
        }
    }
}

/**
 * Filler words removed by "Remove filler words", whatever the language (matched whole, case and punctuation ignored).
 * Hesitations only, none that is also a word: the film itself is cut. Left out for that: "er" (Swedish "you/your", Danish
 * and Norwegian "is", German "he", the English ER), "mm" (yes; 5 mm), "mhm" (yes) and "ah" (an exclamation; 5 Ah). "um":
 * see [ENGLISH_FILLERS].
 */
private val FILLERS = listOf("eh", "eeh", "öh", "öhm", "äh", "ähm", "ehm", "hmm", "umm", "uh", "uhm", "erm")

/** Hesitations in English that are words elsewhere: "um" is German "around/at/in order to" and Portuguese "a/one". */
private val ENGLISH_FILLERS = listOf("um")

/** The animatable properties (see KfKeys). */
private val KEYS = listOf(KfKeys.POSITION, KfKeys.SCALE, KfKeys.ROTATION, KfKeys.OPACITY, KfKeys.LEVEL)

/**
 * What the new-project dialog chose for a sequence that is only made at the first import (a project sized like its first
 * clip): the audio's sample rate and Mono/Stereo, and the frame rate (null = the clip's – the sequence took the clip's
 * rate alone, and a project created at 24 fps became 120 with a 120 fps clip). Kept in the side file under [KEY] while
 * the project has no sequence; a side file without it (older projects, every project with a sequence) is the defaults.
 */
data class PendingSequence(val sampleRate: Int = 48_000, val mono: Boolean = false, val fps: Double? = null) {
    fun params(name: String): JSONObject = JSONObject().put("name", name).put("sampleRate", sampleRate)
        .put("mix", if (mono) "Mono" else "Stereo").apply { fps?.let { put("fps", it) } }

    fun toJson(): JSONObject = JSONObject().put("sampleRate", sampleRate).put("mono", mono).apply { fps?.let { put("fps", it) } }

    companion object {
        const val KEY = "newSequence"

        fun fromJson(o: JSONObject?): PendingSequence {
            if (o == null) return PendingSequence()
            val rate = o.optInt("sampleRate", 48_000).takeIf { it in 8_000..192_000 } ?: 48_000
            val fps = o.optDouble("fps", Double.NaN).takeIf { it.isFinite() && it >= 1.0 }
            return PendingSequence(rate, o.optBoolean("mono", false), fps)
        }
    }
}

/** A sequence's frame size and rate. */
data class SequenceFormat(val width: Int, val height: Int, val fps: Double) {
    fun toJson(): JSONObject = JSONObject().put("width", width).put("height", height).put("fps", fps)

    companion object {
        const val KEY = "openFormat"

        fun fromJson(o: JSONObject?): SequenceFormat? {
            val f = SequenceFormat(o?.optInt("width") ?: return null, o.optInt("height"), o.optDouble("fps", 0.0))
            return f.takeIf { it.width > 0 && it.height > 0 && it.fps.isFinite() && it.fps >= 1.0 }
        }
    }
}

internal fun importBin(bin: Long?, bins: List<BinSnap>): Long? = bin?.takeIf { id -> bins.any { it.id == id } }

internal fun SequenceSnap.hasFixedFrame() = video.any { track -> track.clips.any { it.text == null } } ||
    captions.isNotEmpty() || hiddenCaptions.isNotEmpty()

/**
 * Whether the first video may still set the sequence's format: it was made before footage ([open], the format it got
 * then), has that format [now], and only titles or sound have been placed. Once a video has set it the two differ; undone, it is open again.
 */
internal fun formatIsOpen(open: SequenceFormat?, now: SequenceFormat, seen: Boolean): Boolean =
    open != null && !seen && open.width == now.width && open.height == now.height && Math.abs(open.fps - now.fps) < 0.001

/**
 * The path a media file is handed to the engine by: its open handle (`/proc/self/fd/N`, read through it – see the bridge's
 * fds.rs) with the file's extension (`/proc/self/fd/N.mp4`). The engine streams a media file (its index now, the samples
 * when needed) only when the path names a format it imports; without the extension it read the whole file into memory –
 * a 4.6 GB 4K APV clip took the phone's memory and the phone restarted.
 */
object FdPath {
    fun of(fd: Int, name: String?, mime: String?): String {
        val fromName = name?.substringAfterLast('.', "")?.takeIf { name.contains('.') }
        val ext = fromName?.takeIf { e -> e.length in 1..5 && e.all { it.isLetterOrDigit() && it.code < 128 } }
            ?: mime?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }?.takeIf { e -> e.length in 1..5 && e.all { it.isLetterOrDigit() && it.code < 128 } }
        return if (ext != null) "/proc/self/fd/$fd.${ext.lowercase()}" else "/proc/self/fd/$fd"
    }
}

/**
 * The clips of [snap] that a new edit created: not in [prev], and only after an edit in the same project ([edited]: the
 * timeline was read before; [restoring]: a project is being opened – its clips are not new, and their grades must stay:
 * comparing them with the previous project's clips reset the grades of every clip whose id that project didn't have).
 */
internal fun newClips(prev: Snapshot, snap: Snapshot, edited: Boolean, restoring: Boolean): List<Long> {
    if (!edited || restoring || snap.editSerial == prev.editSerial) return emptyList()
    val before = prev.sequence?.let { q -> q.video + q.audio }?.flatMap { it.clips }?.mapTo(HashSet()) { it.id }.orEmpty()
    return snap.sequence?.let { q -> q.video + q.audio }?.flatMap { it.clips }?.map { it.id }?.filter { it !in before }.orEmpty()
}

/**
 * How much source (s) a clip's end trim may take beyond its source out: up to the file's end ([mediaLen], asked only
 * then) for a clip that plays forward, back to the file's start (its source in) for a reversed one, null for no limit.
 * A freeze frame shows its one frame however long it is, and the engine sets it no file limit, so its held time plus its
 * length may pass the file's end – measured against the file, a freeze near the end could not be lengthened at all.
 * Reversed, it keeps its source in as the limit: the engine moves that back as the end goes out (a roll takes no more).
 */
internal fun outEdgeRoom(reverse: Boolean, hold: Boolean, sourceIn: Double, duration: Double, speed: Double, mediaLen: () -> Double?): Double? = when {
    reverse -> sourceIn
    hold -> null
    else -> mediaLen()?.let { len -> len - (sourceIn + duration * speed) }
}

/**
 * Beats found in the sound of clip [was] (from [file]) still belong to clip [now] (F121): the same media item playing the
 * same file, stream and channels. Its place and trim may have changed – the beats are in source time.
 */
internal fun beatsStillFit(was: ClipSnap, file: Uri, now: ClipSnap?, nowFile: Uri?): Boolean =
    now != null && now.item == was.item && nowFile == file && now.layoutItem == was.layoutItem &&
        now.audioStream == was.audioStream && now.sourceChannels == was.sourceChannels

/** Beats at source times [found] as timeline times in clip [c] as it is (none in a reversed clip or a freeze frame). */
internal fun beatTimes(found: List<Double>, c: ClipSnap): List<Double> {
    if (c.reverse || c.hold != null) return emptyList()
    val speed = kotlin.math.abs(c.speed).coerceAtLeast(0.01)
    return found.filter { it >= c.sourceIn && it < c.sourceIn + c.duration * speed }.map { c.start + (it - c.sourceIn) / speed }
}
