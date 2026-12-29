package se.gendut.klipp.engine

import kotlinx.coroutines.sync.withLock

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Pre-render (as in other editing programs): the timeline is split into chunks at every edge (clips, transitions,
 * layers) and a chunk is rendered – with all layers, grades, masks and transitions – to a file at preview size with dense
 * keyframes. Playback then plays the file instead of computing the chunk's image ([substitute]): one decoder instead of
 * several, no real-time effects, and every chunk starts on a keyframe (no hitch at the clip switch).
 *
 * Every chunk has a key ([Chunk.hash]) from everything that affects its image; if something in the chunk changes (or
 * before it, so that it moves) the file no longer applies and the chunk plays normally again. The look is not in the
 * files – it is applied to the whole image during playback (and can change freely). Titles and captions are drawn by the
 * app on top.
 *
 * The files live in filesDir/render (same key = same file, even after a restart and across projects); the oldest are
 * deleted when together they exceed [MAX_BYTES].
 */
@OptIn(UnstableApi::class)
object RenderCache {
    /** Increments when a chunk is ready or the files were deleted (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    /** The chunk being rendered now (start, end in s) and how much of it is done (0..1) – the timeline's render bar shows it. */
    var current by mutableStateOf<Pair<Double, Double>?>(null)
        private set
    var currentDone by mutableStateOf(0f)
        private set

    /** A render waits for a clip's proxy (see [proxyPending]): the render chip says so instead of 0 %. */
    /**
     * Why the latest render failed (null: it didn't, or a new one has begun). The monitor says it where stacked layers
     * wait for their render (Android 10–12): otherwise it kept saying they would show once rendered.
     */
    var failure by mutableStateOf<String?>(null)

    /** A failure's reason as the monitor says it: the message without a codec's whole configuration dump, short. */
    fun reasonOf(e: Throwable): String = Reasons.short(ExportAttempts.failureText(e).ifEmpty { e.javaClass.simpleName })

    var waitingForProxy by mutableStateOf(false)
        private set
    /** A render waits for MotionCam develops to finish (it renders the developed files, once): the chip says so. */
    var waitingForDevelop by mutableStateOf(false)
        private set

    /** Diagnostics (test runs): playback builds its composition again, as when a chunk becomes ready – nothing is deleted. */
    fun touch() { revision++ }

    /** The rendering in progress: fraction done (0..1), otherwise null. */
    var progress by mutableStateOf<Float?>(null)
        internal set

    /** Diagnostics (the agent bridge): nothing is rendered – the timeline plays live until it is turned off again. */
    var hold by mutableStateOf(false)

    /** Stopped by the user: no optional rendering ("Render", automatic) until requested again – transitions still render (playback shows them only rendered). */
    var halted by mutableStateOf(false)

    /** Render heavy parts automatically in the background (when nothing is playing or being dragged); saved in the app's settings. */
    var auto by mutableStateOf(false)
        private set

    fun setAuto(context: Context, on: Boolean) {
        auto = on
        if (on) halted = false
        context.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().putBoolean("renderAuto", on).apply()
    }

    /** Which request [renderAll] stands for: rises each time it is asked for, also for the same stretch again. */
    var request by mutableIntStateOf(0)
        private set
    private var requested by mutableStateOf(false)

    /**
     * "Render timeline": all chunks that are not ready get rendered (once; reset when done). Setting it is a new
     * [request] – [renderRange] is set before it.
     */
    var renderAll: Boolean
        get() = requested
        set(v) { if (v) request++; requested = v }

    /**
     * Chunks the live preview did not keep up with (PlaybackMargin: late or dropped frames while playing), by key: rendered
     * ahead like transitions, red on the render bar until then. A change in the chunk gives it a new key – measured anew.
     */
    private val slow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    var slowRevision by mutableIntStateOf(0)
        private set
    fun markSlow(keys: Set<String>) { if (slow.addAll(keys)) slowRevision++ }
    fun isSlow(c: Chunk): Boolean = c.hash in slow

    /** With [renderAll]: only the chunks within this stretch (s) – the selected clips' (the render chip's "Render selection"). */
    var renderRange by mutableStateOf<ClosedFloatingPointRange<Double>?>(null)

    /** Whether request [n] is still the one asked for: not over, not stopped, and no other made since. */
    internal fun isCurrent(n: Int): Boolean = renderAll && request == n

    /**
     * Request [n] is over – unless another one was made meanwhile, be it for the same stretch: a render that ends late
     * must not take away what was asked for after it began. Whether it was still the one asked for.
     */
    internal fun endRequest(n: Int): Boolean {
        if (!isCurrent(n)) return false
        renderAll = false
        renderRange = null
        return true
    }

    /** Rises when a request goes on with a new list although nothing in the timeline changed (see [RequestTrack]). */
    var relisted by mutableIntStateOf(0)
        private set
    internal fun relist() { relisted++ }

    /** The part the latest render was on (its key; null: it hadn't come to one) – after a failure, the one that failed. */
    @Volatile internal var lastPart: String? = null
        private set

    /**
     * Whether a request goes on after a render that didn't finish it (main thread). The needed parts (transitions, stacks)
     * come first: one of them failing ended the request before its own parts were begun, at every press. And a part passed
     * over (its proxy just changed, its picture couldn't be built) left the request waiting for good. Every way on is
     * bounded: a failed part is passed over once, a part left undone is tried once more, and one that was made and is gone
     * again (the cache is full) isn't made a second time.
     */
    internal class RequestTrack {
        private val passed = HashSet<String>()
        private val left = HashSet<String>()
        private val made = HashSet<String>()
        private var on: Int? = null

        /** A new list is made for [request] (null: none): with none, or another one, what is known of the last is forgotten. */
        fun begin(request: Int?) {
            if (request != null && request == on) return
            passed.clear(); left.clear(); made.clear(); on = request
        }

        /** The part [hash] was rendered during this request. */
        fun made(hash: String?) { if (hash != null) made += hash }

        /** The part [hash] failed during this request, and isn't one of those asked for: left until the request is over. */
        fun leaves(hash: String, asked: Boolean): Boolean = !asked && hash in passed

        /** The part [failed] failed: whether the parts [asked] for are still to be tried without it. */
        fun goesOnWithout(failed: String?, asked: Set<String>): Boolean =
            failed != null && asked.isNotEmpty() && failed !in asked && passed.add(failed)

        /**
         * A render ended well but the parts [undone] of those asked for aren't there: whether to try them once more. Not
         * when one of them was left before, or was made already – however many others were made meanwhile.
         */
        fun goesOnUnfinished(undone: Set<String>): Boolean {
            if (undone.any { it in left || it in made }) return false
            left += undone
            return true
        }
    }

    /** The chunks' state for the timeline's render bar: (from, to, ready, needs rendering). */
    var states by mutableStateOf<List<ChunkState>>(emptyList())
        internal set

    data class ChunkState(val a: Double, val b: Double, val ready: Boolean, val heavy: Boolean)

    /** A chunk of the timeline [a]–[b]; [heavy] = anything other than a plain clip without effects (worth rendering). */
    data class Chunk(
        val a: Double, val b: Double, val hash: String, val heavy: Boolean,
        /** A plain part of a clip can play from a longer file of the same clip, if one was rendered: their keys and where in them this part starts (s). */
        val longer: List<Pair<String, Double>> = emptyList(),
        /** The files its clips are rendered from, as its key holds them: each original → the proxy or the original itself (see [sourceOf]). */
        val sources: Map<Uri, Uri> = emptyMap(),
        /** Test builds' prototype: its key is the prototype's (TimeMap) – installed only from a prototype run. */
        val timeMap: Boolean = false,
        /** The files its key names (clips, freeze frames, a reversed clip's original): what tells whose its render is ([clearFor]). */
        val media: Set<Uri> = emptySet(),
    )

    // 25: files written while a node kept the values of a LUT imported again under its name hold the old table under the new key
    // 26: a part begun again (stopped by playback, or failed) was rendered with the first try's used build – its first slot
    // held the frame before the part
    // 27: LUTs read from the wrong tile on some GPUs (Lut.kt, Grade.kt)
    // 28: a dissolve between clips of different shapes (Seg.flat)
    // 29: a qualifier left out what an earlier node had lifted above 1 (Qualifier.hsl)
    private const val VERSION = 29
    /** Chunks shorter than this merge with the neighbor (a frame on its own would just mean more clip switches). */
    private const val MIN_CHUNK = 0.25
    /** The longest piece a stretch of the timeline is rendered in (s), see [chunks]. */
    const val MAX_CHUNK = 4.0
    /** The disk space for the files. */
    private const val MAX_BYTES = 3L * 1024 * 1024 * 1024
    /** The render ids (like the reversed clips': negative, but in a range of their own). */
    private const val ID_BASE = -(1L shl 52)

    @Volatile private var dir: File? = null
    private val files = ConcurrentHashMap<Long, File>()

    fun init(context: Context) {
        if (dir != null) return
        auto = context.getSharedPreferences("klipp", Context.MODE_PRIVATE).getBoolean("renderAuto", false)
        val d = File(context.applicationContext.filesDir, "render").apply { mkdirs() }
        d.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
        d.listFiles()?.filter { it.name.endsWith(".mp4") && it.length() > 0 }?.forEach { f -> files[idOf(f.nameWithoutExtension)] = f }
        loadMadeOf(d)
        dir = d
    }

    // ------------------------------------------------------------------ whose the files are

    /**
     * Per file (its hash): the addresses of the project media it was made from. A file's name says nothing of that, and
     * the folder is shared by all projects; without a note here (a file from before the notes, not played since) whose it
     * is can't be told, and [clearFor] keeps it.
     */
    private val madeOf = ConcurrentHashMap<String, Set<String>>()
    private const val MADE_OF = "sources.json"
    private val noteWriter by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "render-notes").apply { isDaemon = true } } }
    private val noteQueued = java.util.concurrent.atomic.AtomicBoolean()

    private fun loadMadeOf(d: File) {
        runCatching {
            val o = org.json.JSONObject(File(d, MADE_OF).readText())
            for (h in o.keys()) o.optJSONArray(h)?.let { a -> madeOf[h] = (0 until a.length()).mapTo(HashSet()) { a.getString(it) } }
        }
    }

    /** Notes that the file for [hash] is made from [media] (as playback names them; a ProRes intermediate: its original). */
    private fun note(hash: String, media: Collection<Uri>) {
        if (media.isEmpty() || madeOf.containsKey(hash)) return
        madeOf[hash] = media.mapTo(HashSet()) { (ProRes.originalOf(it) ?: it).toString() }
        // (written once for all that are noted meanwhile, never on the caller's – the main – thread)
        if (noteQueued.compareAndSet(false, true)) noteWriter.execute { noteQueued.set(false); saveMadeOf() }
    }

    private fun saveMadeOf() = synchronized(madeOf) {
        val d = dir ?: return@synchronized
        runCatching {
            val o = org.json.JSONObject()
            for ((h, s) in madeOf) if (File(d, "$h.mp4").exists()) o.put(h, org.json.JSONArray(s))
            val tmp = File(d, "$MADE_OF.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(File(d, MADE_OF))) tmp.delete()
        }
        Unit
    }

    /** Held for the moment a rendered chunk is put in place, and while [clearFor] says what must not be any more. */
    private val installLock = Any()
    private var dropSerial = 0
    private val dropped = HashMap<String, Int>()
    private fun droppedSince(media: Collection<Uri>, begun: Int) =
        media.any { (dropped[(ProRes.originalOf(it) ?: it).toString()] ?: 0) > begun }

    /** The rendered files made from any of [sources] (addresses). */
    private fun filesOf(sources: Set<String>): Map<String, File> = madeOf.filterValues { s -> s.any { it in sources } }.keys
        .mapNotNull { h -> fileOf(h)?.takeIf { it.exists() }?.let { h to it } }.toMap()

    /** The size of the files made from any of [sources]. */
    internal fun sizeOf(sources: Set<String>): Long = filesOf(sources).values.sumOf { it.length() }

    /** The open project's render under way stops at once and starts nothing more (the timeline is worked out again after [clearFor]). */
    internal fun stopForClear() {
        wanted = emptySet()
        generation++
        renderAll = false
        renderRange = null
    }

    /**
     * Deletes the files made from any of [sources] – addresses only one project links ([ProjectCaches]): a file's key
     * names every address it was made from, so no other project can ever ask for these. The rest stay, also those whose
     * sources aren't noted. A render under way of them is not put in place when it is done, and no join runs meanwhile
     * (it would copy the pieces into a file of its own). Blocking: off the main thread; [cleared] is told on it after
     * ([clearedFor]). The bytes freed.
     */
    internal fun clearFor(sources: Set<String>): Long = synchronized(joinLock) {
        synchronized(installLock) { dropSerial++; for (s in sources) dropped[s] = dropSerial }
        var freed = 0L
        for ((h, f) in filesOf(sources)) {
            val n = f.length()
            if (!f.delete()) continue
            freed += n
            files.entries.removeIf { it.value == f }
            madeOf.remove(h); formats.remove(h); wholeFiles.remove(h)
        }
        saveMadeOf()
        freed
    }

    /** After [clearFor], on the main thread: the chunks are worked out and playback built again. */
    internal fun clearedFor() { cleared++; revision++ }

    /** Tests: [hash]'s file is made from [media]. */
    internal fun noteForTest(hash: String, media: Collection<Uri>) = note(hash, media)
    /** Tests: the folder in use (set once per process otherwise), and the notes read from it again (a restart). */
    internal var dirForTest: File?
        get() = dir
        set(v) { dir = v }
    internal fun reloadNotesForTest() { saveMadeOf(); madeOf.clear(); loadMadeOf(dir!!) }

    /** A transition's key, by the clips before and after it (its look, see TransitionLooks). */
    fun pairKey(from: Long, to: Long) = "$from>$to"

    /** The file for a render id (playback's uriOf). */
    fun uriOf(id: Long): Uri? = if (id > ID_BASE) null else files[id]?.takeIf { it.exists() }?.let { Uri.fromFile(it) }

    private fun idOf(hash: String): Long = ID_BASE - (hash.take(10).toLong(16) and 0xFF_FFFF_FFFFL)

    /** Whether [item] is a pre-rendered chunk's file (their ids lie below [ID_BASE]'s range, never a project item's). */
    fun isChunk(item: Long): Boolean = item <= ID_BASE

    private fun fileOf(hash: String): File? = dir?.let { File(it, "$hash.mp4") }

    /** Whether the file for [hash] is there and whole ([whole]); [lenUs] = the stretch it holds (null: not known). */
    private fun exists(hash: String, lenUs: Long?) = fileOf(hash)?.let { it.exists() && it.length() > 0 && whole(hash, it, lenUs) } == true

    /** A chunk's length, µs (the stretch its file holds). */
    private fun lenOf(c: Chunk) = Math.round((c.b - c.a) * 1e6)

    /** A run's joined file's length, µs. */
    private fun lenOf(run: List<Chunk>) = Math.round((run.last().b - run.first().a) * 1e6)

    /** Files read once and found whole (by name: a chunk's or join's key never changes its content). */
    private val wholeFiles = ConcurrentHashMap<String, Boolean>()

    /**
     * Whether [f] holds every frame ([wholeVerdict]; [lenUs] the stretch it holds, null when not known): a file that is
     * not is thrown away (and rendered again) – a 5.32 s chunk with its first frame and then nothing until 4.0 s froze
     * playback at every play through it (vivo: the picture stood on the frame, the player waited 4 s for the next and
     * the stall watch nudged it a frame at a time). Read once per file.
     */
    private fun whole(hash: String, f: File, lenUs: Long?): Boolean {
        if (wholeFiles[hash] == true) return true
        val times = runCatching { frameTimes(f) }.getOrNull()
        if (!wholeVerdict(times, lenUs, 0)) {
            // (only "whole" is remembered: the file is gone, and the next one under this key is read again)
            se.gendut.klipp.CrashReport.note("pre-render: ${f.name} not whole (${notWhole(times, lenUs)}) – thrown away")
            files.entries.removeIf { it.value == f }
            f.delete()
            return false
        }
        wholeFiles[hash] = true
        return true
    }

    /** Tests: the frame times of a file put there as a rendered one (it holds no video to read). */
    @Volatile internal var frameTimesForTest: ((File) -> List<Long>)? = null

    /** The video frames' times in [f] (µs, in time order) from its sample table – nothing is decoded. */
    private fun frameTimes(f: File): List<Long> {
        frameTimesForTest?.let { return it(f) }
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(f.path)
            val t = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ex.selectTrack(t)
            val out = ArrayList<Long>()
            while (ex.sampleTime >= 0) { out += ex.sampleTime; if (!ex.advance()) break }
            return out.sorted()
        } finally {
            ex.release()
        }
    }

    /**
     * The longest stretch without a frame in [times] (µs, sorted) when it is a hole, else null: longer than
     * [HOLE_US] and than eight usual frame steps (the median step). A file starting late counts too.
     */
    internal fun holeIn(times: List<Long>): Long? {
        if (times.size < 2) return null
        val steps = times.zipWithNext { a, b -> b - a }
        val usual = steps.sorted()[steps.size / 2].coerceAtLeast(1)
        val worst = maxOf(steps.max(), times.first())
        return worst.takeIf { it > HOLE_US && it > usual * 8 }
    }

    private const val HOLE_US = 500_000L

    /**
     * Whether a pre-rendered file with its frames at [times] (µs, sorted; null: its sample table couldn't be read) is
     * whole: two frames or more, no hole ([holeIn]), and – when the stretch it holds is known ([lenUs]) – a last frame
     * at most two frame steps before its end: [stepUs], or the file's own usual step when that is longer (a slow
     * stretch; 0: the file's own). A table that couldn't be read, a file of one frame (no step to judge a hole by) and
     * one that ended early were all kept as whole (A15-F24).
     */
    internal fun wholeVerdict(times: List<Long>?, lenUs: Long?, stepUs: Long): Boolean {
        if (times == null || times.size < 2 || holeIn(times) != null) return false
        if (lenUs == null) return true
        val usual = times.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        val step = maxOf(stepUs, usual, 1L)
        // (a millisecond for the times' rounding to whole µs: a 30 fps file whose last frame was lost is still whole)
        return times.last() + 2 * step >= lenUs - 1_000
    }

    /** What a file that is not whole lacks, for the log. */
    private fun notWhole(times: List<Long>?, lenUs: Long?): String = when {
        times == null -> "its frames couldn't be read"
        times.size < 2 -> "${times.size} frame(s)"
        else -> holeIn(times)?.let { "no frames for ${it / 1000} ms, ${times.size} frames" }
            ?: "its last frame at ${times.last() / 1000} ms of ${lenUs?.div(1000)} ms"
    }

    fun isReady(c: Chunk): Boolean = exists(c.hash, lenOf(c)) || c.longer.any { exists(it.first, null) }

    /** The longer file this chunk plays from, having none of its own. */
    private fun borrowed(c: Chunk) = if (exists(c.hash, lenOf(c))) null else c.longer.firstOrNull { exists(it.first, null) }

    /**
     * The chunks in [plan] (playback's plan, before substitution). [gradeOf] = the clips' grade, [uriOf] = the files,
     * [fps] = the project frame rate, [short] = the preview's short side (the files' size).
     */
    fun chunks(plan: LayerPlan, gradeOf: (Long) -> ClipGrade?, uriOf: (Long) -> Uri?, fps: Double, short: Int): List<Chunk> =
        chunks(plan, gradeOf, uriOf, fps, short, ::gradeKey)

    /**
     * [chunks] with the grades' keys made by [keyOf] (the tests count them). Each grade is keyed once per call: the key is
     * the whole grade as JSON (a stabilization's or tracked window's path is five numbers a frame) and was made again for
     * every chunk the clip is in and for each of its longer files, on the main thread, at every edit. A grade is never
     * changed in place (an edit puts a new one), so the same object gives the same text all through the call; nothing is
     * kept between calls, so a new LUT under the same name is read at the next one as before.
     */
    internal fun chunks(plan: LayerPlan, gradeOf: (Long) -> ClipGrade?, uriOf: (Long) -> Uri?, fps: Double, short: Int, keyOf: (ClipGrade) -> String): List<Chunk> {
        val keys = java.util.IdentityHashMap<ClipGrade, String>()
        val gradeKeyOf: (ClipGrade) -> String = { g -> keys.getOrPut(g) { keyOf(g) } }
        // each clip's file looked up once: the chunks and their longer files are keyed by the same proxy (one finishing
        // in between must not give one key the old and the next the new)
        val seqShort = minOf(plan.width, plan.height)
        val srcs = HashMap<Uri, Uri>()
        val srcOf: (Uri) -> Uri = { u -> srcs.getOrPut(u) { sourceOf(u, short, seqShort) } }
        val edges = sortedSetOf(plan.origin, plan.total)
        for (l in plan.layers) for (sg in l.segs) { edges += sg.start; edges += sg.end }
        // a transition window is a chunk of its own, also where it lies inside one piece (the transitions that show one
        // picture at a time: zoom, whip, rotate, dips): only it has to be rendered before the transition shows – the rest
        // of the clip keeps its key and its file (a whip into a 98 s clip waited for all 98 s to render)
        for (l in plan.layers) for (sg in l.segs) for (w in sg.windows) {
            if (w.t0 > sg.start + 1e-6 && w.t0 < sg.end - 1e-6) edges += w.t0
            if (w.t1 > sg.start + 1e-6 && w.t1 < sg.end - 1e-6) edges += w.t1
        }
        // on the timeline's grid: an edge between two slots moves up to the next slot, so a chunk holds exactly the slots
        // of [a, b) and begins on one. A chunk beginning between slots (a cut at 6.56 s in a 60 fps timeline made at 25)
        // was rendered on its own grid – the muxer puts a file's first frame at 0 – a frame more than its slots, the
        // last one where the next chunk's first goes (measured on the vivo: 17 frames for 16 slots)
        // a transition window is one chunk: no edge inside it (its pieces are only ever played together, and a join inside
        // it put a keyframe at the cut – the picture there stood one display refresh too long on the vivo, every time,
        // though the frames went out evenly)
        val inside = plan.layers.flatMap { l -> l.segs.flatMap { sg -> sg.windows + listOfNotNull(sg.fx) } }.map { it.t0 to it.t1 }.distinct()
        val slot = { x: Double -> if (fps <= 0.0 || x <= plan.origin + 1e-9) x else minOf(plan.total, Math.ceil(x * fps - 1e-6) / fps) }
        val grid = edges.filter { it >= plan.origin - 1e-9 && it <= plan.total + 1e-9 }
            .filter { x -> inside.none { (t0, t1) -> x > t0 + 1e-6 && x < t1 - 1e-6 } }
            .map(slot).distinct().sorted()
        // a too-short stretch merges with the one after it (the last one with the one before) – but with the one before
        // when it is the end of that one's own clip: V2 ending three frames before a cut on V1 left a stretch that was
        // merged over the cut, and a grade on the clip after the cut made the frames before it again.
        // A transition (dissolves and fades too) going on past the stretch's end keeps it with the one after: its pictures
        // stay in one chunk. One that is over by then is whole in the chunk before (V2 fading out up to three frames before
        // the cut), and one that begins at the stretch's end begins the next chunk. The stretches are asked about in time order, so the transitions and each layer's segments are gone through once
        val moves = plan.layers.flatMap { l -> l.segs.flatMap { sg -> sg.windows.map { it.t0 to it.t1 } + listOfNotNull(sg.fx?.let { it.t0 to it.t1 }, sg.ramp?.let { it.t0 to it.t1 }) } }
            .map { (t0, t1) -> slot(t0) to slot(t1) }.sortedBy { it.first }
        var nextMove = 0
        var movesEnd = Double.NEGATIVE_INFINITY
        val segAt = IntArray(plan.layers.size)
        /** Whether the lowest clip seen at [a] began before it and ends at [b], with no transition on any layer going on across [b]. */
        fun endsItsClip(a: Double, b: Double): Boolean {
            while (nextMove < moves.size && moves[nextMove].first < b - 1e-6) movesEnd = maxOf(movesEnd, moves[nextMove++].second)
            if (movesEnd > b + 1e-6) return false
            for (li in plan.layers.indices.reversed()) {
                val segs = plan.layers[li].segs
                while (segAt[li] < segs.size && segs[segAt[li]].end <= a + 1e-6) segAt[li]++
                val c = segs.getOrNull(segAt[li])?.takeIf { it.start <= a + 1e-6 }?.clip ?: continue
                return slot(c.start) < a - 1e-6 && kotlin.math.abs(slot(c.end) - b) < 1e-6
            }
            return false
        }
        val e = ArrayList<Double>(grid.size)
        for ((k, b) in grid.withIndex()) {
            // (the first edge always stays: there is nothing before it to merge with)
            when {
                e.isEmpty() || b - e.last() >= MIN_CHUNK -> e += b
                k == grid.size - 1 -> { if (e.size > 1) e.removeAt(e.size - 1); e += b }
                e.size > 1 && endsItsClip(e.last(), b) -> e[e.size - 1] = b
                // else the edge is left out: the stretch goes on into the next one
            }
        }
        // a long stretch is rendered in pieces of at most MAX_CHUNK: playback stops the chunk being rendered and it starts
        // over from its beginning afterwards, so a long clip (27 s on the vivo: half a minute undisturbed) was never ready
        // while one kept playing and adjusting – a piece is done in a few seconds and stays. The pieces begin on fixed
        // places of the timeline (multiples of MAX_CHUNK, on a slot), so an edit elsewhere in the clip keeps the others'
        // keys; ready neighbours are joined into one file as always. Never inside a transition window (one chunk, see above)
        val pieces = ArrayList<Double>()
        for (k in 0 until e.size - 1) {
            val a = e[k]; val b = e[k + 1]
            if (b - a <= MAX_CHUNK * 1.5 || inside.any { (t0, t1) -> t0 < b - 1e-6 && t1 > a + 1e-6 }) continue
            var x = (Math.floor(a / MAX_CHUNK + 1e-9) + 1) * MAX_CHUNK
            while (x < b - 1e-6) {
                val at = if (fps > 0.0) Math.ceil(x * fps - 1e-6) / fps else x
                if (at - a >= MAX_CHUNK / 2 && b - at >= MAX_CHUNK / 2) pieces += at
                x += MAX_CHUNK
            }
        }
        if (pieces.isNotEmpty()) { e += pieces; e.sort() }
        val out = ArrayList<Chunk>()
        for (k in 0 until e.size - 1) {
            val a = e[k]; val b = e[k + 1]
            if (b - a <= 1e-6) continue
            val sb = StringBuilder()
            sb.append("v").append(VERSION).append(VideoPipeline.curveTag).append(if (androidx.media3.effect.KlippPrecision.sdrYuv) "y" else "").append('|').append(plan.width).append('x').append(plan.height).append('@').append(fps).append('/').append(short)
                .append('|').append(r(a)).append('-').append(r(b)).append(plan.timeMap.token)
            var heavy = plan.layers.count { l -> l.segs.any { it.end > a + 1e-6 && it.start < b - 1e-6 } } > 1
            val sources = HashMap<Uri, Uri>()
            val media = HashSet<Uri>()
            for ((li, l) in plan.layers.withIndex()) {
                val segs = l.segs.filter { it.end > a + 1e-6 && it.start < b - 1e-6 }
                if (segs.isEmpty()) continue
                // (counted from the bottom: a transition elsewhere adds a layer on top, and must not change this chunk's key)
                sb.append("|L").append(plan.layers.size - 1 - li)
                if (segs.size > 1) heavy = true
                for (sg in segs) {
                    (sg.src as? SegSrc.Media)?.let { uriOf(it.item) }?.let { media += it }
                    (sg.src as? SegSrc.Still)?.let { uriOf(it.item) }?.let { media += it }
                    // (a reversed clip plays a file of Klipp's own: the project links the original it was made from)
                    sg.clip?.let { uriOf(it.layoutItem ?: it.item) }?.let { media += it }
                    sb.append('[').append(r(sg.start)).append(',').append(r(sg.end)).append(',')
                    when (val s = sg.src) {
                        is SegSrc.Media -> {
                            val u = uriOf(s.item)
                            u?.let { sources[it] = srcOf(it) }
                            sb.append("M").append(u).append(u?.let { SourceIds.tag(it) }).append(proxyKey(u, srcOf)).append(refKey(u)).append(',').append(r(s.srcIn)).append(',').append(speedKey(s.speed))
                        }
                        is SegSrc.Still -> { sb.append(stillKey(uriOf(s.item), s.sec, s.pick)); heavy = true }
                    }
                    // ramps and transition windows only where they apply in the chunk (a transition further on does not change this one)
                    sg.ramp?.takeIf { it.t1 > a + 1e-6 && it.t0 < b - 1e-6 }?.let { sb.append(",R").append(it); heavy = true }
                    // (with the version of the transitions' moves: files rendered before they changed are made again)
                    sg.fx?.let { sb.append(",F").append(SegFx.LOOK).append(it); heavy = true }
                    sg.windows.filter { it.t1 > a + 1e-6 && it.t0 < b - 1e-6 }.takeIf { it.isNotEmpty() }?.let { sb.append(",W").append(SegFx.LOOK).append(it); heavy = true }
                    sg.clip?.let { c ->
                        sb.append(",C").append(videoKey(c))
                        if (c.hasMotion(plan.width, plan.height) || c.hasOpacity || kotlin.math.abs(c.speed - 1.0) > 1e-3 || c.reverse) heavy = true
                        gradeOf(c.id)?.let { g ->
                            sb.append(gradeKeyOf(g))
                            if (!g.isNeutral || g.layer != null) heavy = true
                        }
                    }
                    sb.append(']')
                }
            }
            val longer = plan.layers.flatMap { l -> l.segs.filter { it.end > a + 1e-6 && it.start < b - 1e-6 } }.singleOrNull()
                ?.let { longerFiles(it, a, b, plan, gradeOf, gradeKeyOf, uriOf, srcOf, fps, short) }.orEmpty()
            out += Chunk(a, b, sha1(sb.toString()), heavy, longer, sources, plan.timeMap.prototype, media)
        }
        return out
    }

    /**
     * Longer files that hold the chunk [a]–[b], if it is a plain part of a clip: a transition added later moves the chunk's
     * edges, but the part outside it looks the same as before. The keys [chunks] gave the clip without that transition (at
     * the start, at the end or both), each with where the part starts in that file.
     */
    private fun longerFiles(sg: Seg, a: Double, b: Double, plan: LayerPlan, gradeOf: (Long) -> ClipGrade?, gradeKeyOf: (ClipGrade) -> String, uriOf: (Long) -> Uri?, srcOf: (Uri) -> Uri, fps: Double, short: Int): List<Pair<String, Double>> {
        val c = sg.clip ?: return emptyList()
        val s = sg.src as? SegSrc.Media ?: return emptyList()
        if (kotlin.math.abs(s.speed - 1.0) > 1e-3 || c.reverse || c.hold != null || sg.fx != null) return emptyList()
        if (sg.ramp?.let { it.t1 > a + 1e-6 && it.t0 < b - 1e-6 } == true || sg.windows.any { it.t1 > a + 1e-6 && it.t0 < b - 1e-6 }) return emptyList()
        if (a < c.start - 1e-6 || b > c.end + 1e-6) return emptyList()
        fun key(from: Double, to: Double): String {
            val sb = StringBuilder()
            sb.append("v").append(VERSION).append(VideoPipeline.curveTag).append(if (androidx.media3.effect.KlippPrecision.sdrYuv) "y" else "").append('|').append(plan.width).append('x').append(plan.height).append('@').append(fps).append('/').append(short)
                .append('|').append(r(from)).append('-').append(r(to)).append(plan.timeMap.token).append("|L0[").append(r(c.start)).append(',').append(r(c.end)).append(',')
                .append("M").append(uriOf(s.item)).append(uriOf(s.item)?.let { SourceIds.tag(it) }).append(proxyKey(uriOf(s.item), srcOf)).append(refKey(uriOf(s.item))).append(',').append(r(c.sourceIn)).append(',').append(speedKey(s.speed)).append(",C").append(videoKey(c))
            gradeOf(c.id)?.let { g -> sb.append(gradeKeyOf(g)) }
            sb.append(']')
            return sha1(sb.toString())
        }
        return listOf(c.start to c.end, a to c.end, c.start to b)
            .filter { (from, to) -> from < a - 1e-6 || to > b + 1e-6 }
            .map { (from, to) -> key(from, to) to a - from }
    }

    /**
     * A clip's grade in the key: without the nodes' names (renaming a node doesn't change the image), with each LUT's
     * contents, table and domain (a new LUT under the same name must make the chunk again, as in the node cache).
     */
    private fun gradeKey(g: ClipGrade): String {
        // (the chain as it is computed: an OpenDRT a film makes idle is not in the picture, see ClipGrade.afterFilm)
        val sb = StringBuilder(",G").append(g.copy(nodes = g.chain.map { it.copy(label = "") }).toJson())
        for (n in g.nodes) n.lut?.let { name -> LutStore.cacheId(name)?.let { sb.append(",lut").append(it) } }
        return sb.toString()
    }

    /**
     * Chunks are made from the proxy when there is one: a chunk made from the original is made again once the proxy exists
     * (and back) – and so is one made from a proxy in another format. The proxy's file name holds its format (size,
     * quality, bit depth, and headroom: the super-whites a grade can pull down, see Proxies.fileName); a flag alone kept a
     * transition rendered from a 720p Low proxy after the proxies were made again at 1080p High.
     */
    private fun proxyKey(u: Uri?, srcOf: (Uri) -> Uri): String {
        if (u == null) return ""
        val src = srcOf(u)
        return if (src != u) "~p" + src.lastPathSegment else ""
    }

    /**
     * Whether a clip of [c] would now be rendered from another file than its key holds (a proxy finished, or was made
     * again in another format, after the chunks were worked out): rendered now, the new picture went under the old key.
     */
    internal fun sourcesMoved(c: Chunk, short: Int, seqShort: Int): Boolean = c.sources.any { (u, src) -> sourceOf(u, short, seqShort) != src }

    /**
     * The file a part is rendered from: the proxy when there is one – but for files at the timeline's full size
     * ([short] 0, see [VideoPipeline.renderFull]) the original when the proxy is smaller than the timeline (a 4K render
     * from a 1080p proxy would be no sharper than the live picture).
     */
    fun sourceOf(u: Uri, short: Int, seqShort: Int): Uri {
        val p = Proxies.videoUri(u)
        if (p == u || short > 0) return p
        val ps = Proxies.proxyShort(u) ?: return p
        return if (ps < seqShort) u else p
    }

    /** [sourceOf] for a snapshot's clips. */
    private fun sourcesOf(s: Snapshot, uriOf: (Long) -> Uri?, short: Int): (Long) -> Uri? {
        val seqShort = s.sequence?.let { minOf(it.width, it.height) } ?: 0
        return { id -> uriOf(id)?.let { sourceOf(it, short, seqShort) } }
    }

    /** What in the clip affects the image (not the audio: volume, audio effects, name). */
    private fun videoKey(c: ClipSnap): String = listOf(
        c.item, r(c.start), r(c.duration), r(c.sourceIn), c.speed, c.x, c.y, c.scale, c.rotation, c.opacity,
        c.kf.filterKeys { it != KfKeys.LEVEL }, c.reverse, c.hold, c.enabled,
    ).joinToString(";") + if (c.reversedFile) ";rk" else "" // keys backwards on a reversed file (pieces before were forwards)

    private fun r(v: Double) = Math.round(v * 1e5) / 1e5

    /** A speed in a key: parts within 0.1 % of 1 were rendered at 1 before and are made again; every other key is as it was. */
    internal fun speedKey(speed: Double): String =
        if (speed.toFloat() != 1f && speed in 0.999..1.001) "${speed}e" else speed.toString()

    /**
     * A freeze frame in a chunk's key: the file, the source's size, the frame's time – and the version of its picture
     * (FrameHolds.VERSION: a part rendered from an 8-bit picture is made again from the 16-bit one, A15-F23) and what the
     * picture is made with (FrameHolds.colourOf: the chain's decoding and, for an HDR clip, the render's tone mapping – a
     * part rendered from a picture made another way is made again).
     */
    internal fun stillKey(u: Uri?, sec: Double, pick: HoldPick = HoldPick.From): String = "S" + u + (u?.let { SourceIds.tag(it) } ?: "") + refKey(u) + "," + r(sec) + ",p" + pick.tag + ",h" + FrameHolds.VERSION +
        (u?.let { "," + FrameHolds.colourOf(it, hdrModeFor(true)) } ?: "")

    /**
     * The HDR mode a render runs with ([render], [renderRange]): the first tone mapping when the timeline has HDR clips. The
     * freeze frames it reads are made for it ([FrameHolds.await]), and its chunks' keys name them so ([stillKey]).
     */
    internal fun hdrModeFor(anyHdr: Boolean): Int = VideoPipeline.toneMapMode(anyHdr, false)

    /** The source's size (the film's reference, see SourceSizes): a piece rendered before it was known is made again. */
    private fun refKey(u: Uri?): String = ",r" + (SourceSizes.short(u) ?: 0)

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * The plan with the ready chunks substituted: in the chunks' time everything is removed from all layers and the bottom
     * layer plays the file. (Same in the main player and in the app's upper layer, so they agree.)
     */
    fun substitute(plan: LayerPlan, chunks: List<Chunk>): LayerPlan = substituteReady(plan, chunks.filter { isReady(it) })

    /**
     * The transitions between two clips (timeline time) in the tracks the preview draws: they are only ever seen pre-rendered
     * (see [playPlan]). [edges]: also the moves on one edge of a clip above the lowest picture track – the app draws those
     * layers itself, and before Android 13 it has no shader for the mirrored, smeared picture: until its render is ready
     * the layer only moves. (On the lowest track the main player draws them, on every phone.)
     */
    fun transitionWindows(s: Snapshot, edges: Boolean = android.os.Build.VERSION.SDK_INT < 33): List<ClosedFloatingPointRange<Double>> {
        val tracks = s.playable().sequence?.video.orEmpty().filter { it.enabled }
        val lowest = tracks.firstOrNull { t -> t.clips.any { it.text == null } }
        return tracks.flatMap { t ->
            val byId = t.clips.associateBy { it.id }
            t.transitions.filter { x ->
                x.duration > 1e-6 && x.from?.let { byId[it] }?.text == null && x.to?.let { byId[it] }?.text == null &&
                    (x.from != null && x.to != null || edges && t !== lowest && (x.from != null || x.to != null) && TransitionType.of(x.effect).moves)
            }.map { it.start..it.end }
        }
    }

    /**
     * Playback's plan: [cuts] (the timeline with its transitions as plain cuts, LayerPlanner.plan(transitions = false)) with
     * the ready chunks of [chunks] (made from the plan with the transitions) in their place. A transition comes in only
     * whole – all chunks over its window ready – otherwise it stays a cut (half of one rendered and the other half a cut
     * would jump). The main player and the upper layers both play this, so they always agree.
     */
    fun playPlan(cuts: LayerPlan, chunks: List<Chunk>, windows: List<ClosedFloatingPointRange<Double>>, fps: Double = 0.0, ready: (Chunk) -> Boolean = ::isReady,
                 /**
                  * The look over stacked layers without the screen effect (A15-F32, LookPath.RENDERED): upper layers only from
                  * their pre-rendered composite. What would still play live waits for its render (its stretches are rendered
                  * ahead like transitions, see [stackWindows]) – never shown with a look of its own.
                  */
                 stackOnlyRendered: Boolean = false,
                 gradeOf: (Long) -> ClipGrade? = { null },
                 /** The sources' shapes ([CoverSizes]): what an opaque picture covers is left out ([StackCover]). */
                 pictureOf: (Long) -> StackCover.Picture? = { null },
                 /** An item's frame rate, 0 = not known (see [heldStart]). */
                 fpsOf: (Long) -> Double = { 0.0 },
                 /**
                  * What a clip covers only for a while is left out too (a fade, a zoom that comes to rest). Not on a phone
                  * whose upper layers can wait for their render unseen ([stackOnlyRendered]): the picture below stands in
                  * for them there, and it would be gone.
                  */
                 partial: Boolean = LookOrder.rendersNever()): LayerPlan {
        // (the first frames after a piece are pinned by flatten, once the layers are flattened: substituted unpinned)
        val sub = flat(substituteReady(cuts, playable(chunks, windows, ready), fps = 0.0), fps, gradeOf, pictureOf, partial && !stackOnlyRendered, fpsOf)
        if (!stackOnlyRendered || sub.layers.size <= 1) return liveLanes(sub)
        val base = sub.layers.last()
        return sub.copy(layers = listOf(base), blackFades = Ramp.ofSegs(base.segs))
    }

    /**
     * The stretches of [plan] (playback's plan before substitution, transitions as cuts) with an upper layer: on the
     * RENDERED look path they are rendered ahead, always (also when rendering is stopped), as transitions are.
     */
    fun stackWindows(plan: LayerPlan): List<ClosedFloatingPointRange<Double>> = overloadWindows(plan, 0)

    /** [stackWindows] for a snapshot (playback's plan, transitions as cuts). */
    fun stackWindows(s: Snapshot, uriOf: (Long) -> Uri?, cover: (LayerPlan) -> LayerPlan = { it }): List<ClosedFloatingPointRange<Double>> =
        runCatching { CompositionBuilder.previewPlan(s, uriOf, transitions = false)?.let { stackWindows(cover(it)) } }.getOrNull().orEmpty()

    /** On the RENDERED look path: the stretches whose upper layers still wait for their render (the monitor says so). */
    fun waitingStacks(cuts: LayerPlan, chunks: List<Chunk>, windows: List<ClosedFloatingPointRange<Double>>, fps: Double = 0.0, ready: (Chunk) -> Boolean = ::isReady,
                      gradeOf: (Long) -> ClipGrade? = { null }, pictureOf: (Long) -> StackCover.Picture? = { null }): List<ClosedFloatingPointRange<Double>> =
        stackWindows(covered(substituteReady(cuts, playable(chunks, windows, ready)), gradeOf, pictureOf))

    /**
     * [plan] as playback plays it: covered pictures left out ([StackCover], no first frames pinned – for the spans only).
     * What is stacked, overloaded or waiting is counted on this: four full-frame 4K clips on top of each other are one
     * picture, and were rendered ahead as a heavy stack.
     */
    fun covered(plan: LayerPlan, gradeOf: (Long) -> ClipGrade?, pictureOf: (Long) -> StackCover.Picture?): LayerPlan =
        flat(plan, 0.0, gradeOf, pictureOf, LookOrder.rendersNever())

    /**
     * [StackCover.flatten] with the pre-rendered pieces as the full pictures they are. What is covered only for a while
     * ([partial]) is left out only if every upper layer has a player of its own: with more of them, [liveLanes] can leave
     * the covering clip itself out, and the picture under it would be gone too – black.
     */
    private fun flat(plan: LayerPlan, fps: Double, gradeOf: (Long) -> ClipGrade?, pictureOf: (Long) -> StackCover.Picture?, partial: Boolean,
                     fpsOf: (Long) -> Double = { 0.0 }): LayerPlan {
        fun of(partial: Boolean) = StackCover.flatten(plan, fps,
            pictureOf = { item -> if (isChunk(item)) StackCover.Picture(plan.width, plan.height) else pictureOf(item) },
            gradeOf = gradeOf, isChunk = ::isChunk, partial = partial, fpsOf = fpsOf)
        val out = of(partial)
        return if (partial && out.layers.size - 1 > liveUpperLayers) of(false) else out
    }

    /**
     * How many upper video layers (all but the bottom one) live playback carries at once. Each is its own player and
     * hardware decoder (see UpperLayers), and phones have few: three heavy layers already overload one. The count that
     * matters is the layers overlapping at a moment, not the tracks: where more overlap, the span is pre-rendered ahead
     * like a transition ([overloadWindows], always – also when rendering is stopped) and plays from its file; until it is
     * ready the layers above this many are left out there ([liveLanes]), and the render bar shows the span red. To be
     * tuned on the phones.
     */
    const val LIVE_UPPER_LAYERS = 3

    /** [LIVE_UPPER_LAYERS] in use (diagnostics and tests may change it). */
    @Volatile var liveUpperLayers = LIVE_UPPER_LAYERS

    /**
     * The spans of [plan] where more than [live] upper layers (all but the bottom one) have a segment at once, merged.
     * Playback's plan before substitution: these spans must be pre-rendered for the picture to be whole.
     */
    fun overloadWindows(plan: LayerPlan, live: Int = liveUpperLayers): List<ClosedFloatingPointRange<Double>> {
        val uppers = plan.layers.dropLast(1)
        if (uppers.size <= live) return emptyList()
        val out = ArrayList<ClosedFloatingPointRange<Double>>()
        for ((a, b) in overloadSpans(uppers.map { it.segs }, live)) {
            val last = out.lastOrNull()
            if (last != null && kotlin.math.abs(last.endInclusive - a) < 1e-9) out[out.lastIndex] = last.start..b else out += a..b
        }
        return out
    }

    /** [overloadWindows] for a snapshot (playback's plan, transitions as cuts – as the live players see it). */
    fun overloadWindows(s: Snapshot, uriOf: (Long) -> Uri?, cover: (LayerPlan) -> LayerPlan = { it }): List<ClosedFloatingPointRange<Double>> =
        runCatching { CompositionBuilder.previewPlan(s, uriOf, transitions = false)?.let { overloadWindows(cover(it)) } }.getOrNull().orEmpty()

    /** The elementary spans (between segment edges) where more than [live] of [layers] have a segment. */
    private fun overloadSpans(layers: List<List<Seg>>, live: Int): List<Pair<Double, Double>> {
        val edges = layers.flatMap { l -> l.flatMap { listOf(it.start, it.end) } }.distinct().sorted()
        val out = ArrayList<Pair<Double, Double>>()
        for (k in 0 until edges.size - 1) {
            val a = edges[k]; val b = edges[k + 1]
            if (b - a <= 1e-9) continue
            val mid = (a + b) / 2
            if (layers.count { l -> l.any { it.start <= mid && it.end > mid } } > live) out += a to b
        }
        return out
    }

    /**
     * Playback's plan within what the phone carries live ([live] upper layers, see [LIVE_UPPER_LAYERS]). With up to [live]
     * upper layers it is returned as it is. Otherwise: in the spans where more than [live] upper layers still overlap (not
     * pre-rendered yet) the layers above the lowest [live] are left out; then the upper layers are packed into at most
     * [live] lanes – a lane is one player. A segment goes on the lowest lane above every overlapping segment of a lower
     * track, free for its whole time: what is higher on the timeline stays on top, and tracks used at different times
     * share a player. The bottom layer (the main player's) is never touched.
     */
    internal fun liveLanes(plan: LayerPlan, live: Int = liveUpperLayers): LayerPlan {
        val uppers = plan.layers.dropLast(1)
        if (uppers.size <= live || live < 1) return plan
        // bottom-up: the track order decides what may share a moment
        var layers = uppers.reversed().map { it.segs }
        for ((a, b) in overloadSpans(layers, live)) {
            val mid = (a + b) / 2
            val active = layers.indices.filter { i -> layers[i].any { it.start <= mid && it.end > mid } }
            val drop = active.drop(live).toSet()
            layers = layers.mapIndexed { i, segs -> if (i in drop) cutOut(segs, a, b) else segs }
        }
        // first with a second's room between a lane's segments (back to back they would need two players, see Alternate);
        // when that takes more lanes than there are, without it
        val lanes = pack(layers, se.gendut.klipp.Alternate.GAP).takeIf { it.size <= live } ?: pack(layers, 0.0)
        // (more lanes than carried can only come from an odd arrangement: the top ones wait for the render)
        val kept = lanes.take(live).filter { it.isNotEmpty() }
        if (kept.isEmpty()) return plan.copy(layers = listOf(plan.layers.last()))
        val named = kept.mapIndexed { k, segs -> Layer("live ${k + 1}", segs.sortedBy { it.start }) }
        return plan.copy(layers = named.reversed() + plan.layers.last())
    }

    /** [segs] without what lies in [a]–[b] (a segment across an edge keeps its part outside, its source following). */
    private fun cutOut(segs: List<Seg>, a: Double, b: Double): List<Seg> = segs.flatMap { p ->
        if (p.end <= a + 1e-9 || p.start >= b - 1e-9) listOf(p)
        else listOfNotNull(
            if (a - p.start > 1e-6) p.copy(dur = a - p.start) else null,
            if (p.end - b > 1e-6) p.copy(start = b, dur = p.end - b, src = shiftSrc(p.src, b - p.start)) else null,
        )
    }

    /**
     * Segments of [layers] (bottom-up) in lanes (bottom-up): each on the lowest lane above every lane holding an overlapping
     * segment of a lower layer, where nothing lies within [gap] s of it.
     */
    private fun pack(layers: List<List<Seg>>, gap: Double): List<List<Seg>> {
        val lanes = ArrayList<MutableList<Seg>>()
        val placed = ArrayList<Triple<Seg, Int, Int>>() // segment, lane, layer
        fun overlaps(x: Seg, y: Seg, g: Double) = x.start < y.end + g - 1e-9 && y.start < x.end + g - 1e-9
        for ((li, segs) in layers.withIndex()) for (s in segs.sortedBy { it.start }) {
            var lane = placed.filter { it.third < li && overlaps(it.first, s, 0.0) }.maxOfOrNull { it.second + 1 } ?: 0
            while (lane < lanes.size && lanes[lane].any { overlaps(it, s, gap) }) lane++
            if (lane == lanes.size) lanes += ArrayList<Seg>()
            lanes[lane] += s
            placed += Triple(s, lane, li)
        }
        return lanes
    }

    /** The ready chunks playback may use: none of a transition that isn't ready all over. */
    fun playable(chunks: List<Chunk>, windows: List<ClosedFloatingPointRange<Double>>, ready: (Chunk) -> Boolean = ::isReady): List<Chunk> {
        fun over(c: Chunk, w: ClosedFloatingPointRange<Double>) = c.a < w.endInclusive - 1e-6 && c.b > w.start + 1e-6
        val incomplete = windows.filter { w -> chunks.any { c -> over(c, w) && !ready(c) } }
        return chunks.filter { c -> ready(c) && incomplete.none { w -> over(c, w) } }
    }

    private fun substituteReady(plan: LayerPlan, ready: List<Chunk>, fps: Double = 0.0): LayerPlan {
        if (ready.isEmpty() || plan.layers.isEmpty()) return plan
        // adjacent ready chunks merge into one interval (but play as separate files)
        val ranges = ready.map { it.a..it.b }
        // ([upper]: the piece after a rendered one is marked as begun mid-clip – StackCover pins its first frame; the bottom's
        // is told by the piece before it, see liveAfterChunks)
        fun cut(segs: List<Seg>, upper: Boolean): List<Seg> {
            val out = ArrayList<Seg>()
            for (sg in segs) {
                var pieces = listOf(sg)
                for (rg in ranges) {
                    pieces = pieces.flatMap { p ->
                        if (p.end <= rg.start + 1e-9 || p.start >= rg.endInclusive - 1e-9) listOf(p)
                        else listOfNotNull(
                            if (rg.start - p.start > 1e-6) p.copy(dur = rg.start - p.start) else null,
                            if (p.end - rg.endInclusive > 1e-6) p.copy(start = rg.endInclusive, dur = p.end - rg.endInclusive, src = shiftSrc(p.src, rg.endInclusive - p.start), cut = p.cut || upper) else null,
                        )
                    }
                }
                out += pieces
            }
            return out
        }
        val layers = plan.layers.mapIndexed { i, l -> l.copy(segs = cut(l.segs, upper = i < plan.layers.lastIndex)) }.toMutableList()
        val rendered = renderedSegs(ready)
        val bottom = layers.removeAt(layers.lastIndex)
        val base = bottom.copy(segs = liveAfterChunks((bottom.segs + rendered).sortedBy { it.start }, rendered, fps))
        val kept = layers.filter { it.segs.isNotEmpty() } + base
        val fades = if (kept.size == 1) Ramp.ofSegs(base.segs) else emptyList()
        return plan.copy(layers = kept, blackFades = fades, rendered = ranges)
    }

    /**
     * A live clip right after a pre-rendered piece begins a little earlier, inside the piece's last slot: just after
     * the point from which a source frame belongs to the slot at the piece's end (SourceSampler: frames after the slot
     * before, + LEAD) – its in point moves along by the same, so every frame keeps its time, and the piece plays that
     * much less (its last frame lies on the slot before, it stays). Cut at the piece's end, the clip lacked the source
     * frame lying between those two points – the export's frame for that slot: the first slot after a piece showed the
     * next source frame (on the vivo: 4.28 s on the 25p test timeline, 6.317 and 6.333 s on the 60p one, in playback
     * and paused). The rule pins the clip's first frame on the piece's end slot, as the export shows it.
     */
    internal fun liveAfterChunks(segs: List<Seg>, rendered: List<Seg>, fps: Double): List<Seg> {
        if (rendered.isEmpty()) return segs
        return pinAfter(segs, fps) { piece, next -> rendered.any { it === piece } && rendered.none { it === next } }
    }

    /**
     * Where [next], taken up again at slot [k], must begin so its first frame is the one that slot holds – when that is a
     * frame from the slot before (a source slower than the timeline: 25 fps on 30, one slot in six has no frame of its
     * own). Null: the slot has its own frame, or the held one can't be told ([srcFps] 0 = not known, a reversed file) or
     * lies too early to begin at (before the slot before's own frame, which is the picture's that ends). The segment
     * begins just before that frame, after the slot before – so an ordinary segment start: its first frame shows
     * from the next slot on, slot [k].
     */
    internal fun heldStart(next: Seg, k: Long, g: FrameGrid, srcFps: Double): Double? {
        val c = next.clip ?: return null
        val src = next.src as? SegSrc.Media ?: return null
        if (srcFps < 1.0 || src.speed <= 1e-6 || c.reverse || c.reversedFile) return null
        // (the clip's in point is on one of its frames, see FrameSnap: the others lie whole frames from it)
        val step = 1e6 / (srcFps * src.speed)
        val at = c.start * 1e6
        val own = g.timeOf(k - 1) + FrameGrid.LEAD_US + g.tolUs
        val n = Math.ceil((own - at) / step - 1e-6)
        val first = at + n * step
        // (clearly after the slot: a frame that may just as well be the slot's own, by the file's real times, is left to it)
        if (first <= g.timeOf(k) + FrameGrid.LEAD_US + g.tolUs + 1_500) return null
        val from = first - step - HELD_MARGIN_US
        return if (n < 1 || from <= g.timeOf(k - 1) + 2 * FrameGrid.LEAD_US) null else from / 1e6
    }

    /** A phone's frame times waver by a millisecond or two around their rate. */
    private const val HELD_MARGIN_US = 3_000.0

    /**
     * The same rule for a clip taking up again in the middle where the piece before it ends ([take]: whether the pair
     * is one): a clip uncovered when the picture over it ends ([StackCover]) begins inside that picture's last slot, so
     * its first frame is the export's for the slot at the cut – not the next source frame.
     */
    internal fun pinAfter(segs: List<Seg>, fps: Double, srcFps: (Seg) -> Double = { 0.0 }, take: (Seg, Seg) -> Boolean): List<Seg> {
        if (fps <= 0.0) return segs
        val g = FrameGrid(fps)
        val out = segs.toMutableList()
        for (i in 0 until out.size - 1) {
            val piece = out[i]; val next = out[i + 1]
            if (!take(piece, next)) continue
            val src = next.src as? SegSrc.Media ?: continue
            if (kotlin.math.abs(next.start - piece.end) > 1e-6 || src.speed <= 1e-6) continue
            val endUs = Math.round(piece.end * 1e6)
            val k = g.slotAtOrAfter(endUs - FrameGrid.LEAD_US)
            // (after everything that belongs to the slot before: a frame up to half a slot after it does, see FrameGrid.slotOf)
            val held = heldStart(next, k, g, srcFps(next))
            val from = held ?: ((g.timeOf(k - 1) + FrameGrid.LEAD_US + g.tolUs + 2) / 1e6)
            val shift = piece.end - from
            if (shift <= 1e-6 || from <= piece.start + 1e-6 || shift >= next.dur) continue
            // (no material before the file's start: a clip beginning at its first frame keeps its start)
            if (src.srcIn - shift * src.speed < -1e-9) continue
            out[i] = piece.copy(dur = piece.dur - shift)
            out[i + 1] = next.copy(start = from, dur = next.dur + shift, src = src.copy(srcIn = src.srcIn - shift * src.speed), cut = held == null)
        }
        return out
    }

    /** Runs of chunks that sit edge to edge (in time order). */
    /**
     * Ready chunks edge to edge, as runs that can be joined into one file: a run also ends where the next chunk's file
     * is encoded differently ([formatOf]) – a joined file has one format (the first piece's), and a piece encoded
     * otherwise was decoded with it (the vivo's encoder made the timeline's last chunk limited range and the others
     * full range: in the joined file that chunk's blacks were lifted and its whites lowered, only once it was rendered).
     */
    private fun runs(chunks: List<Chunk>): List<List<Chunk>> {
        val out = ArrayList<MutableList<Chunk>>()
        for (c in chunks.sortedBy { it.a }) {
            val last = out.lastOrNull()
            if (last != null && kotlin.math.abs(last.last().b - c.a) < 1e-6 && formatOf(last.last().hash) == formatOf(c.hash)) last += c
            else out += mutableListOf(c)
        }
        return out
    }

    /** A chunk file's encoding (by its hash – a file never changes): what must be equal for its frames to join another's. */
    private val formats = ConcurrentHashMap<String, String>()

    private fun formatOf(hash: String): String {
        formats[hash]?.let { return it }
        val f = fileOf(hash)?.takeIf { it.exists() && it.length() > 0 } ?: return ""
        val k = runCatching { formatKey(f) }.getOrDefault("?" + hash)
        formats[hash] = k
        return k
    }

    /** The video track's codec, size, color description and parameter sets (SPS/PPS: profile, level, range, matrix). */
    private fun formatKey(f: File): String {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(f.path)
            val t = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            val m = ex.getTrackFormat(t)
            fun int(k: String) = if (m.containsKey(k)) m.getInteger(k) else -1
            fun csd(k: String) = m.getByteBuffer(k)?.let { b -> val a = ByteArray(b.remaining()); b.duplicate().get(a); a.joinToString("") { "%02x".format(it) } }.orEmpty()
            return listOf(m.getString(android.media.MediaFormat.KEY_MIME), int(android.media.MediaFormat.KEY_WIDTH), int(android.media.MediaFormat.KEY_HEIGHT),
                int(android.media.MediaFormat.KEY_COLOR_RANGE), int(android.media.MediaFormat.KEY_COLOR_STANDARD), int(android.media.MediaFormat.KEY_COLOR_TRANSFER),
                csd("csd-0"), csd("csd-1"), int(android.media.MediaFormat.KEY_ROTATION)).joinToString("|")
        } finally {
            ex.release()
        }
    }

    private fun joinHash(run: List<Chunk>) = sha1("join|" + run.joinToString(",") { it.hash })

    /**
     * Join ready chunks that sit edge to edge into one file (the frames are copied – no re-encoding; every chunk starts on
     * a keyframe with the same format). The chunks' files remain (a change in one chunk only redoes the join).
     */
    fun joinRuns(chunks: List<Chunk>) = synchronized(joinLock) { joinRunsLocked(chunks) }

    private fun joinRunsLocked(chunks: List<Chunk>) {
        val d = dir ?: return
        for (run in runs(chunks.filter { exists(it.hash, lenOf(it)) })) {
            if (run.size < 2) continue
            val h = joinHash(run)
            val out = File(d, "$h.mp4")
            if (out.exists() && out.length() > 0) continue
            val tmp = File(d, "$h.tmp")
            val ok = runCatching { concat(run.map { File(d, it.hash + ".mp4") to (it.a - run.first().a) }, tmp) }
                .onFailure { se.gendut.klipp.CrashReport.note("pre-render: join: ${it.message}") }.isSuccess
            if (ok && tmp.renameTo(out)) { files[idOf(h)] = out; note(h, run.flatMap { it.media }) } else tmp.delete()
        }
    }

    /**
     * Where a chunk is rendered to: one frame past its end [Chunk.b] when the timeline goes on (cut away after, so the
     * file holds exactly [a, b)). Rendered only to b, the chunk's last item ended the whole render, and the frame the
     * effects sent last – a transition's frame repeated into the slot before the edit point – didn't reach the file:
     * Media3's encoder path loses a final frame sent just before the end of input (seen on the vivo: a 60 fps whip's
     * outgoing chunk without its last slot, a 17 ms hold at the cut in every playback).
     */
    /**
     * How far before a part starting at [a] it is read (s): the frame rate's rule chooses a frame by its time and the
     * frame before it (SourceSampler), and a slot no frame belongs to holds the frame before, so a part starting inside
     * a clip needs the source frames before its start – read there, its first slots get the frames the whole timeline
     * has there (before, the stream began with the part: another source frame on its first slots than in the export).
     * Two and a half source frames of the slowest clip playing at [a] and a slot more; nothing at the timeline's start.
     * The frames before [a] are kept unseen (StartPinPlanner).
     */
    internal fun preRoll(s: Snapshot, a: Double): Double {
        if (a <= 1e-9) return 0.0
        val q = s.sequence ?: return 0.0
        val slot = 1.0 / (s.fps.takeIf { it > 0.0 } ?: 25.0)
        var p = 0.0
        for (t in q.video) for (c in t.clips) {
            if (!c.enabled || c.start > a + 1e-9 || c.start + c.duration <= a + 1e-9) continue
            val f = s.media.firstOrNull { it.id == c.item }?.fps?.takeIf { it > 0.0 }
            val sp = kotlin.math.abs(c.speed).takeIf { it > 1e-6 } ?: 1.0
            p = maxOf(p, if (f == null) PRE_ROLL_UNKNOWN else 2.5 / (f * sp) + slot)
        }
        return minOf(p, PRE_ROLL_MAX, a)
    }

    /**
     * The pre-roll from the clips' real frame times (PreRollRule): reading begins at the frame before the one the whole
     * timeline shows on the part's first slot – after a long gap in a variable-frame-rate file, or with a slow source,
     * well before the part (a fixed pre-roll from the nominal rate missed it: the part's first slots showed the frame
     * after the gap early). The times come from the played file's sample table (no decoding; a gap has no frames, so a
     * long one costs nothing to read through). Bounded: [PRE_ROLL_SYNC_STEPS] steps back from key frame to key frame
     * and [PRE_ROLL_LIMIT] seconds; a clip that can't be read, a reversed one or a freeze frame: [preRoll]'s estimate.
     */
    internal fun preRollFor(context: Context, s0: Snapshot, uriOf: (Long) -> Uri?, a: Double, export: Boolean, short: Int = VideoPipeline.previewShort): Double {
        if (a <= 1e-9) return 0.0
        val src = if (export) uriOf else sourcesOf(s0, uriOf, short)
        // (the clips as the render reads them: their in points on their own frames, see FrameSnap)
        val s = FrameSnap.snapshot(s0, src)
        val q = s.sequence ?: return 0.0
        val fps = s.fps.takeIf { it > 0.0 } ?: return preRoll(s, a)
        val g = FrameGrid(fps)
        val visibleUs = Math.round(a * 1e6)
        val slotEnd = g.timeOf(g.slotAtOrAfter(visibleUs - FrameGrid.LEAD_US)) + FrameGrid.LEAD_US + g.tolUs
        var p = 0.0
        for (t in q.video) for (c in t.clips) {
            if (!c.enabled || c.text != null || c.start > a + 1e-9 || c.start + c.duration <= a + 1e-9) continue
            val sp = c.speed
            val uri = src(c.item)
            if (uri == null || c.reverse || c.hold != null || sp <= 1e-6) { p = maxOf(p, preRoll(s, a)); continue }
            val need = runCatching { readStartTau(context, uri, c, sp, slotEnd, visibleUs, fps) }.getOrNull()
            p = maxOf(p, if (need == null) preRoll(s, a) else a - (need - g.stepUs) / 1e6)
        }
        // (the reading starts on a slot: an upper layer's empty stretch from there gives the compositor's primary frames,
        // one per 1/fps from its start – off the grid, the compositor paired the bottom layer's frames with other times
        // than the whole timeline does: a part from 1.52 s showed the frame before on every slot to the next cut)
        val from = a - p.coerceIn(0.0, minOf(a, PRE_ROLL_LIMIT))
        return (a - Math.floor(from * fps + 1e-6) / fps).coerceIn(0.0, a)
    }

    /** The timeline time (µs) a part showing from [visibleUs] must read clip [c] from, or null when it can't be told. */
    private fun readStartTau(context: Context, uri: Uri, c: ClipSnap, speed: Double, slotEndUs: Long, visibleUs: Long, fps: Double): Long? {
        fun tau(fileUs: Long) = Math.round((c.start + (fileUs / 1e6 - c.sourceIn) / speed) * 1e6)
        val clipStartUs = Math.round(c.start * 1e6)
        val untilFileUs = Math.round((c.sourceIn + ((slotEndUs - clipStartUs) / 1e6) * speed) * 1e6)
        val ex = android.media.MediaExtractor()
        try {
            ex.setSource(context, uri)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
            ex.selectTrack(track)
            val times = java.util.TreeSet<Long>()
            var from = untilFileUs
            repeat(PRE_ROLL_SYNC_STEPS) {
                ex.seekTo(from, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val sync = ex.sampleTime
                if (sync < 0) return null
                // (in decode order: with B-frames a later sample can carry an earlier time – read a little past the end)
                while (ex.sampleTime >= 0 && ex.sampleTime <= untilFileUs + 500_000) { if (ex.sampleTime <= untilFileUs) times += ex.sampleTime; if (!ex.advance()) break }
                // the clip's frames on the timeline (the export reads none before its in point, read 1 ms early)
                val taus = times.map(::tau).filter { it >= clipStartUs - FrameGrid.LEAD_US }
                PreRollRule.startTau(taus, visibleUs, fps)?.let { return it }
                // reached the clip's first frame: the part reads from the clip's start (its first frame is pinned there)
                if (taus.size < times.size || sync <= 0L) return clipStartUs
                if (tau(sync) < visibleUs - Math.round(PRE_ROLL_LIMIT * 1e6)) return null
                from = sync - 1
            }
            return null
        } finally {
            ex.release()
        }
    }

    private const val PRE_ROLL_SYNC_STEPS = 8
    private const val PRE_ROLL_LIMIT = 30.0
    private const val PRE_ROLL_UNKNOWN = 0.25
    private const val PRE_ROLL_MAX = 1.0

    private fun renderEnd(s: Snapshot, c: Chunk): Double {
        val total = s.sequence?.duration ?: return c.b
        val f = s.fps.takeIf { it > 0.0 } ?: return c.b
        return if (c.b + 1.0 / f <= total + 1e-9) c.b + 1.0 / f else c.b
    }

    /** The files (each with its start time, s) one after another in one file – same codec and format (see [runs]). */
    private fun concat(parts: List<Pair<File, Double>>, out: File, limitUs: Long = Long.MAX_VALUE) {
        var muxer: android.media.MediaMuxer? = null
        var track = -1
        val buf = java.nio.ByteBuffer.allocate(8 * 1024 * 1024)
        val info = android.media.MediaCodec.BufferInfo()
        try {
            for ((f, offset) in parts) {
                val ex = android.media.MediaExtractor()
                try {
                    ex.setDataSource(f.path)
                    val t = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                    ex.selectTrack(t)
                    if (muxer == null) {
                        muxer = android.media.MediaMuxer(out.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        val fmt = ex.getTrackFormat(t)
                        track = muxer.addTrack(fmt)
                        // the pieces' rotation: a portrait sequence's pieces are stored landscape with a rotation (as the
                        // encoders prefer) – the muxer doesn't take it from the format, and without it the joined file played
                        // a landscape band with the picture turned (two-clip transitions in a vertical project)
                        if (fmt.containsKey(android.media.MediaFormat.KEY_ROTATION)) fmt.getInteger(android.media.MediaFormat.KEY_ROTATION).let { r ->
                            if (r != 0) muxer.setOrientationHint(((r % 360) + 360) % 360)
                        }
                        muxer.start()
                    }
                    val off = Math.round(offset * 1e6)
                    var count = 0; var firstPts = Long.MAX_VALUE; var lastPts = Long.MIN_VALUE; var maxPts = Long.MIN_VALUE
                    while (true) {
                        buf.clear()
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) break
                        val pts = ex.sampleTime
                        // (a single part cut at its end: frames at or past the limit are left out)
                        if (pts + Math.round(offset * 1e6) >= limitUs) { ex.advance(); continue }
                        if (count == 0) firstPts = pts
                        lastPts = pts; maxPts = maxOf(maxPts, pts); count++
                        info.set(0, n, pts + off, if (ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(track, buf, info)
                        ex.advance()
                    }
                    // (what each piece holds against its place: a frame at or past the next piece's start shows twice)
                    se.gendut.klipp.CrashReport.note("pre-render: join piece at ${"%.3f".format(java.util.Locale.ROOT, offset)} s: $count frames, first ${firstPts} µs, last ${lastPts} µs, max ${maxPts} µs")
                } finally {
                    ex.release()
                }
            }
        } finally {
            muxer?.let { runCatching { it.stop() }; it.release() }
        }
    }

    /**
     * Diagnostics (the agent bridge): the files that exist for [chunks] – each chunk's own ("chunk") and each run's joined
     * one ("join") – with where they begin on the timeline.
     */
    fun diagFiles(chunks: List<Chunk>): List<Triple<String, Double, File>> {
        val out = ArrayList<Triple<String, Double, File>>()
        for (c in chunks.sortedBy { it.a }) fileOf(c.hash)?.takeIf { it.exists() && it.length() > 0 }?.let { out += Triple("chunk", c.a, it) }
        for (run in runs(chunks.filter { exists(it.hash, lenOf(it)) })) {
            if (run.size < 2) continue
            fileOf(joinHash(run))?.takeIf { it.exists() && it.length() > 0 }?.let { out += Triple("join", run.first().a, it) }
        }
        return out
    }

    /**
     * Diagnostics: [a, b] of [s] rendered into [out] as one file, without the cache – with a chunk's settings (preview
     * size, from the proxies) or, with [export], those settings from the originals.
     */
    suspend fun renderRange(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, grades: Map<Long, ClipGrade>, a: Double, b: Double, out: File,
        export: se.gendut.klipp.engine.ExportSettings? = null,
    ): Result<Unit> {
        val short = s.sequence?.let { VideoPipeline.renderShortFor(it.width, it.height) } ?: VideoPipeline.previewShort
        val settings = export ?: renderSettings(s, short)
        val src = if (export != null) uriOf else sourcesOf(s, uriOf, short)
        // the same reading as a chunk's: from before [a] and one frame past [b] when the timeline goes on
        val end = renderEnd(s, Chunk(a, b, "", false))
        val anyHdr = withContext(Dispatchers.IO) { CompositionBuilder.anyHdr(context, s, probe = true, uriOf = uriOf) }
        // (the freeze frames made for this render's tone mapping, as its composition reads them)
        FrameHolds.await(context, FrameHolds.holdsOf(s, uriOf), hdrModeFor(anyHdr))
        Reversals.await(context, s, uriOf)
        FrameSnap.await(context, s, src)
        val built = CompositionBuilder.buildFull(
            s, uriOf, Look.NONE, overlays = false, grades = grades, hdrMode = hdrModeFor(anyHdr),
            videoUriOf = src,
            previewShort = if (export == null) short else 0, range = (a - preRollFor(context, s, uriOf, a, export = export != null, short = short))..end, visibleFrom = a, output = settings,
        ) ?: return Result.failure(IllegalStateException("nothing to render in $a–$b"))
        out.delete()
        // (test builds' prototype: a run made invalid while the file was made leaves no file – checked after the encode)
        fun valid(f: File): Result<Unit>? = built.run?.publishable()?.let { e -> f.delete(); Result.failure(e) }
        if (end <= b) return Exporter.transform(context, built.composition, out, settings, tenBit = false, note = false, oneColor = export == null, outputFps = export?.outputFps(s.fps)) { }
            .let { r -> if (r.isSuccess) valid(out) ?: r else r }
        // as a chunk: one frame past the end, cut away again (see renderEnd)
        val tmp = File(out.path + ".tmp")
        tmp.delete()
        val r = Exporter.transform(context, built.composition, tmp, settings, tenBit = false, note = false, oneColor = export == null, outputFps = export?.outputFps(s.fps)) { }
        if (r.isFailure) { tmp.delete(); return r }
        valid(tmp)?.let { return it }
        return runCatching { concat(listOf(tmp to 0.0), out, limitUs = Math.round((b - a) * 1e6) - 500) }.also { tmp.delete() }
    }

    private fun shiftSrc(src: SegSrc, by: Double): SegSrc = when (src) {
        is SegSrc.Media -> src.copy(srcIn = src.srcIn + by * src.speed)
        is SegSrc.Still -> src
    }

    /**
     * The ready chunks as playback segments: adjacent ones as a joined file when it exists (one item in the player – no
     * switch between the chunks), otherwise one by one.
     */
    private fun renderedSegs(ready: List<Chunk>): List<Seg> {
        val out = ArrayList<Seg>()
        fun add(hash: String, a: Double, b: Double, at: Double = 0.0) {
            val id = idOf(hash)
            fileOf(hash)?.let { files[id] = it; it.setLastModified(System.currentTimeMillis()) }
            out += Seg(a, b - a, SegSrc.Media(id, at, 1.0), null)
        }
        for (run in runs(ready)) {
            val joined = run.size > 1 && run.none { borrowed(it) != null } && exists(joinHash(run), lenOf(run))
            // (each file played is noted with its sources: one from before the notes gets its own here)
            if (joined) {
                val h = joinHash(run)
                if (!madeOf.containsKey(h)) note(h, run.flatMap { it.media })
                add(h, run.first().a, run.last().b)
            } else for (c in run) {
                val (h, at) = borrowed(c) ?: (c.hash to 0.0)
                note(h, c.media)
                add(h, c.a, c.b, at)
            }
        }
        return out
    }

    /** The files the substitution currently uses (playback's key: if they change the player is rebuilt). */
    fun usedFiles(chunks: List<Chunk>, ready: (Chunk) -> Boolean = ::isReady): String = renderedSegs(chunks.filter { ready(it) }).joinToString(",") { it.src.item.toString() }

    /**
     * Render the chunks [todo] (those not already ready), one at a time. [canWork] = whether rendering may run now (not
     * during playback – it would take power from it); otherwise it waits. [onChunk] after every finished chunk.
     */
    /**
     * Runs [block] for as long as [canWork] holds: when it no longer does, the block is cancelled and the answer is null
     * (cancelled from outside it is cancelled as usual). Checked on the caller's thread.
     */
    internal suspend fun <T> whileAllowed(canWork: () -> Boolean, block: suspend () -> T): T? = kotlinx.coroutines.coroutineScope {
        val job = async { block() }
        val watch = launch { while (canWork()) kotlinx.coroutines.delay(100); job.cancel() }
        try {
            job.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            ensureActive()
            null
        } finally {
            watch.cancel()
        }
    }

    /**
     * The chunks the timeline wants rendered now (their keys), and a count that goes up each time that is worked out
     * again. A render under way finishes the chunk it is on if that is still wanted – an edit elsewhere, a zoom or a
     * scroll must not throw away its work – and then leaves the rest to a render with the new timeline.
     */
    @Volatile var wanted: Set<String> = emptySet()
    @Volatile var generation = 0

    suspend fun render(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, grades: Map<Long, ClipGrade>, todo: List<Chunk>,
        canWork: () -> Boolean,
        /** What beside the timeline the chunks were keyed with (the transitions' blur): rendered with the same. */
        side: ProjectSide = ProjectSide.live(),
        onChunk: () -> Unit,
    ): Result<Int> = renderLock.withLock {
        // automatic and in the background: whatever goes wrong fails this render, never the app
        try {
            renderLocked(context, s, uriOf, grades, todo, canWork, onChunk, side)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Whether a video clip within [a, b] (s) has its proxy queued or being made. */
    private fun proxyPending(s: Snapshot, uriOf: (Long) -> Uri?, a: Double, b: Double): Boolean {
        if (Proxies.progress.isEmpty()) return false
        return s.sequence?.video.orEmpty().any { t ->
            t.clips.any { c -> c.start < b && c.start + c.duration > a && uriOf(c.item)?.let { Proxies.isPending(it) } == true }
        }
    }

    /**
     * One render at a time, and never beside a join: two at once wrote the same temporary file – a chunk then failed
     * with "could not save", and two joins of the same run made one file from two muxers (in playback: the frames at
     * the join out of order, the last one before it held).
     */
    private val renderLock = kotlinx.coroutines.sync.Mutex()
    private val joinLock = Any()

    private suspend fun renderLocked(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, grades: Map<Long, ClipGrade>, todo: List<Chunk>,
        canWork: () -> Boolean, onChunk: () -> Unit, side: ProjectSide,
    ): Result<Int> {
        lastPart = null
        val d = dir ?: return Result.failure(IllegalStateException("no directory"))
        val list = todo.filter { !isReady(it) }
        if (list.isEmpty()) return Result.success(0)
        val gen = generation
        val total = list.sumOf { it.b - it.a }.coerceAtLeast(1e-6)
        var done = 0.0
        progress = 0f
        try {
            val anyHdr = withContext(Dispatchers.IO) { CompositionBuilder.anyHdr(context, s, probe = true, uriOf = uriOf) }
            // the freeze frames (made for the renders' tone mapping) and the reversed clips' files must exist (as in the export)
            FrameHolds.await(context, FrameHolds.holdsOf(s, uriOf), hdrModeFor(anyHdr))
            Reversals.await(context, s, uriOf)
            // the clips' first frame times (their in points on their own frames, see FrameSnap)
            val short = s.sequence?.let { VideoPipeline.renderShortFor(it.width, it.height) } ?: VideoPipeline.previewShort
            val src = sourcesOf(s, uriOf, short)
            FrameSnap.await(context, s, src)
            var n = 0
            parts@ for (c in list) {
                while (!canWork()) kotlinx.coroutines.delay(300)
                // the timeline changed: what is left is rendered with the new one
                if (generation != gen) return Result.success(n)
                if (isReady(c)) { done += c.b - c.a; continue }
                lastPart = c.hash
                // MotionCam clips still being developed (quick develops' full ones, a Develop from the RAW settings): the
                // render waits and renders the developed files – a chunk rendered from the old develop was rendered again
                // after the switch
                while (McrawStore.busy) {
                    waitingForDevelop = true
                    if (generation != gen || c.hash !in wanted) { waitingForDevelop = false; return Result.success(n) }
                    kotlinx.coroutines.delay(500)
                }
                waitingForDevelop = false
                // a clip's proxy still being made: wait for it. Rendered from the original meanwhile the chunk decoded the
                // camera file beside the proxy's transcode and the node caches (APV 4K on the vivo: "Codec exception", the
                // decoder's instances taken) – and the chunk's key holds whether a proxy is used, so it was rendered again
                // once the proxy was there.
                while (proxyPending(s, uriOf, c.a - preRollFor(context, s, uriOf, c.a, export = false, short = short), renderEnd(s, c))) {
                    waitingForProxy = true
                    if (generation != gen || c.hash !in wanted) { waitingForProxy = false; return Result.success(n) }
                    kotlinx.coroutines.delay(500)
                }
                waitingForProxy = false
                // (a proxy that finished meanwhile – waited for here or not – gives the chunk another key: worked out again
                // with the next list, which the proxy's revision brings)
                if (sourcesMoved(c, short, s.sequence?.let { minOf(it.width, it.height) } ?: 0)) { done += c.b - c.a; continue }
                val begun = synchronized(installLock) { dropSerial }
                current = c.a to c.b
                currentDone = 0f
                // (a build is for one render: its effects keep count of the frames gone by – StartPinPlanner that the part's
                // first frame is out. Used again after a stop, the frames read before the part were shown: the clip before
                // stood on the part's first slot – paused at the cut and played, never in the export; test 606's trial)
                fun build() = CompositionBuilder.buildFull(
                    s, uriOf, Look.NONE, overlays = false, grades = grades, hdrMode = hdrModeFor(anyHdr),
                    videoUriOf = src, previewShort = short,
                    range = (c.a - preRollFor(context, s, uriOf, c.a, export = false, short = short))..renderEnd(s, c), visibleFrom = c.a, output = renderSettings(s, short),
                    // (the blur the chunk's key was made with: the live one may have moved on – a file under the old key
                    // with the new blur showed the wrong transition once the blur went back)
                    side = side,
                )
                var built = build() ?: run { done += c.b - c.a; continue }
                // (test builds' prototype: a chunk keyed under one decision is never rendered under the other – the decision
                // changed since its key was made, e.g. after an invalid attempt; the next list keys it anew)
                if (!keyMatches(built.run, c)) {
                    se.gendut.klipp.CrashReport.note("pre-render: chunk ${"%.2f".format(java.util.Locale.ROOT, c.a)} s skipped – keyed ${if (c.timeMap) "prototype" else "baseline"}, built ${built.run?.decision?.reason}")
                    done += c.b - c.a; continue
                }
                // (each attempt its own file: a stopped one can be let go of late, and must not write in the next one's)
                var tmp = File(d, "${c.hash}-${System.nanoTime()}.tmp")
                // one more attempt if it failed (the encoder can be busy for a while, e.g. by an export)
                var r: Result<Unit> = Result.failure(IllegalStateException())
                var attempt = 0
                var used = false
                while (attempt <= 1) {
                    tmp.delete()
                    // (its key may no longer be what a build now makes: left for the next list, as above)
                    if (used) built = build()?.takeIf { keyMatches(it.run, c) } ?: run { done += c.b - c.a; continue@parts }
                    used = true
                    tmp = File(d, "${c.hash}-${System.nanoTime()}.tmp")
                    // playback that begins in the middle of the chunk stops it (the render takes decoders and GPU from the
                    // picture), and so does a change that makes the chunk unwanted; otherwise it is rendered again from its
                    // start once playback is over
                    val out = whileAllowed({ canWork() && c.hash in wanted }) {
                        Exporter.transform(context, built.composition, tmp, renderSettings(s, short), tenBit = false, note = false, oneColor = true, calm = attempt > 0) { p ->
                            progress = ((done + (c.b - c.a) * p / 100.0) / total).toFloat().coerceIn(0f, 1f)
                            currentDone = (p / 100f).coerceIn(0f, 1f)
                        }
                    }
                    if (out == null) {
                        tmp.delete()
                        progress = (done / total).toFloat()
                        se.gendut.klipp.CrashReport.note("pre-render: chunk ${"%.2f".format(java.util.Locale.ROOT, c.a)}–${"%.2f".format(java.util.Locale.ROOT, c.b)} s stopped (playing or no longer wanted)")
                        if (c.hash !in wanted || generation != gen) return Result.success(n)
                        while (!canWork()) kotlinx.coroutines.delay(300)
                        continue
                    }
                    r = out
                    // a file that is not whole (see wholeVerdict: a hole, an early end, a frame table that can't be read)
                    // is a failed attempt: rendered once more, never kept
                    if (r.isSuccess) {
                        val times = runCatching { frameTimes(tmp) }.getOrNull()
                        if (!wholeVerdict(times, lenOf(c), Math.round(1e6 / s.fps.coerceAtLeast(1.0)))) {
                            se.gendut.klipp.CrashReport.note("pre-render: chunk ${"%.2f".format(java.util.Locale.ROOT, c.a)}–${"%.2f".format(java.util.Locale.ROOT, c.b)} s came out not whole (${notWhole(times, lenOf(c))}) – rendered again")
                            r = Result.failure(IllegalStateException("frames missing in the chunk"))
                        }
                    }
                    if (r.isSuccess || r.exceptionOrNull() is kotlinx.coroutines.CancellationException || TimeMap.isInvalidAttempt(r.exceptionOrNull()) || outOfSpace(r.exceptionOrNull())) break
                    kotlinx.coroutines.delay(1000)
                    attempt++
                }
                if (r.isFailure) { tmp.delete(); return Result.failure(r.exceptionOrNull()!!) }
                // the frame rendered past the chunk's end (see renderEnd) is cut away again: the chunk holds [a, b)
                if (renderEnd(s, c) > c.b) {
                    val cut = File(d, "${c.hash}.cut")
                    val ok = runCatching { concat(listOf(tmp to 0.0), cut, limitUs = Math.round((c.b - c.a) * 1e6) - 500) }.isSuccess
                    tmp.delete()
                    if (!ok || !cut.renameTo(tmp)) { cut.delete(); return Result.failure(IllegalStateException("could not cut the chunk")) }
                }
                // (test builds' prototype: a run made invalid while the chunk was made is never installed – checked after the
                // encode, before the file takes its key)
                built.run?.publishable()?.let { e -> tmp.delete(); return Result.failure(e) }
                val f = File(d, "${c.hash}.mp4")
                // (null: its project's caches were cleared while it was rendered – not put back)
                val put = synchronized(installLock) {
                    if (droppedSince(c.media, begun)) null
                    else tmp.renameTo(f).also { if (it) { wholeFiles[c.hash] = true; files[idOf(c.hash)] = f; note(c.hash, c.media) } }
                }
                if (put == null) { tmp.delete(); return Result.success(n) }
                if (!put) { tmp.delete(); return Result.failure(IllegalStateException("could not save")) }
                done += c.b - c.a
                n++
                progress = (done / total).toFloat()
                onChunk()
            }
            trim()
            return Result.success(n)
        } finally {
            progress = null
            current = null
            waitingForProxy = false
            waitingForDevelop = false
        }
    }

    /** Test builds' prototype: [run] (a build's, null with it off) made under the decision [c]'s key was made under. */
    internal fun keyMatches(run: TimeMap.Run?, c: Chunk): Boolean = (run?.prototype == true) == c.timeMap

    /** The files' format: preview size (0 = full), the project frame rate, H.264 with dense keyframes. */
    private fun renderSettings(s: Snapshot, short: Int): ExportSettings {
        val q = s.sequence
        val h = if (short > 0 && q != null) minOf(short, minOf(q.width, q.height)) else 0
        val st = ExportSettings(height = h, codec = MimeTypes.VIDEO_H264, keyframeSec = 0.5f, audio = false, hdr = false, bitDepth = 8)
        return if (q == null) st else st.copy(bitrateMbps = (st.videoMbps(q.width, q.height, s.fps) * 1.5).toFloat())
    }

    /** Increments when the files were deleted (the chunks are then recomputed). */
    var cleared by mutableIntStateOf(0)
        private set

    /** Delete all rendered files. */
    fun clear() {
        dir?.listFiles()?.forEach { it.delete() }
        files.clear()
        formats.clear()
        madeOf.clear()
        states = states.map { it.copy(ready = false) }
        renderAll = false
        renderRange = null
        cleared++
        revision++
    }

    /** The files' size (bytes). */
    fun bytes(): Long = dir?.listFiles()?.sumOf { it.length() } ?: 0L

    /** Delete the oldest files when they take too much space. */
    private fun trim() {
        val all = dir?.listFiles()?.filter { it.name.endsWith(".mp4") }?.sortedBy { it.lastModified() } ?: return
        var sum = all.sumOf { it.length() }
        for (f in all) {
            if (sum <= MAX_BYTES) break
            sum -= f.length()
            files.entries.removeIf { it.value == f }
            f.delete()
        }
    }

    internal fun bump() { revision++ }
}
