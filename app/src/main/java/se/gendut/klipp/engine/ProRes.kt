package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * ProRes import. No phone has a ProRes decoder (seen: OnePlus 12 and vivo X300 Ultra have APV only), so a ProRes file
 * is converted once, in the background, into an intermediate the phone decodes in hardware: FFmpeg's ProRes decoder
 * (libklipp_prores.so, tools/ffmpeg) → the phone's HEVC encoder, Main10 at the source's size and frame rate, ~0.87 bits
 * per pixel ([ProResPlan.bitrate]) → a MOV with the camera's audio tracks side by side in one 16-bit PCM track
 * ([ProResPlan.audioPlan]; Media3 plays only one audio track – each clip picks its stream's channels, AudioChannels).
 *
 * The original stays the project's file (saved, relinked, shown by name); everything that decodes – playback, preview,
 * proxies, scrubbing, export – reads the intermediate instead ([playable], via ProjectController.uriOf). Until the
 * intermediate is ready the clip has no file to play (like a missing one: a gap, no thumbnail); the export waits for
 * it ([await]). Intermediates live in files/prores, keyed by the source's address and size and [VERSION] and kept with
 * a mark of the source file itself ([ProResPlan.mark]), reused across
 * projects, and are deleted when no project uses their source any more ([sweep]).
 *
 * APV goes the same way on a phone without an APV decoder (the Galaxy S22 Ultra), but only once the user allows it
 * ([apvAsk] → [acceptApv]; FFmpeg's APV decoder in the same library) – until then the clip has nothing to play and the
 * export refuses at its start.
 */
object ProRes {
    /**
     * Bumped when intermediates come out differently: the old ones are then made anew. 2: every audio channel kept side
     * by side (1 mixed them to stereo – every clip of the file played all of them).
     */
    const val VERSION = 2

    /** A source's state for the media panel. */
    sealed interface Status {
        data object Queued : Status
        data class Working(val percent: Int) : Status
        data object Ready : Status
        data class Failed(val message: String) : Status
    }

    /** Increments when an intermediate is ready or failed (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set
    /** Sources being converted: address → percent (−1 = queued). */
    val progress = mutableStateMapOf<String, Int>()
    /** Sources that couldn't be converted (not retried in this session): address → reason. */
    val failures = mutableStateMapOf<String, String>()
    /** Messages to the user (start, done, errors) – set by the project controller. */
    @Volatile var onMessage: ((String) -> Unit)? = null

    /**
     * The message when a conversion is ready: with the audio streams the intermediate couldn't keep counted (another
     * sample rate than the first PCM stream's, compressed sound beside PCM, a second AAC stream) – their clips play
     * silent, and only a trail note said so (the alpha.15 review's F17).
     */
    internal fun readyMessage(name: String, slots: List<ProResPlan.Slot?>): String {
        val dropped = slots.count { it == null }
        return if (dropped == 0) Str.t(R.string.prores_ready, name) else Str.p(R.plurals.prores_ready_streams_dropped, dropped, name, dropped)
    }
    /** A conversion finished: the project's files changed (the controller refreshes). */
    @Volatile var onChange: (() -> Unit)? = null

    /** A finished intermediate. */
    class Entry(val file: File, val key: String, val note: String, val audio: List<ProResPlan.Slot?> = emptyList(),
                /** The source file's mark when the intermediate was made (empty: made before marks were kept, or unreadable). */
                val mark: String = "")

    private val ready = ConcurrentHashMap<String, Entry>()
    // A replacement and the result of reading the old file must not publish over each other.
    private val sourceLock = Any()
    /** Probed sources: address → ProRes (true) or not. */
    private val known = ConcurrentHashMap<String, Boolean>()
    /**
     * Sources whose file has been looked at in this run ([probe]). An intermediate read from the index at start says the
     * source is ProRes ([known]) – not that the file at the address is still the one it was made from: [known] answered
     * the probe before it got to the file, so a file replaced at the same address went on playing (and exporting) its
     * old intermediate, and the camera's log curve was not read again after a restart.
     */
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val sizes = ConcurrentHashMap<String, Long>()
    /** The ProRes sources' marks as last read from their files ([probe]). */
    private val marks = ConcurrentHashMap<String, String>()
    private val names = ConcurrentHashMap<String, String>()
    /** Sources whose conversion was called off ([cancel]) – the running one stops at its next picture. */
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val probing = ConcurrentHashMap.newKeySet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "prores").apply { isDaemon = true } }
    /** Probing never waits behind a conversion (minutes). */
    private val prober = Executors.newSingleThreadExecutor { r -> Thread(r, "prores-probe").apply { isDaemon = true } }
    /** The index has been read ([init]). */
    @Volatile private var loaded = false

    // ------------------------------------------------------------------ APV on a phone without an APV decoder

    /**
     * APV sources this phone can't decode ([ProResPlan.apvNeedsCopy]): address → true. Until the user allows a copy
     * ([acceptApv]) they have no file to play (a gap, like a missing file – the player isn't given a file it can't decode,
     * and the export refuses at its start instead of failing late, the S22 Ultra's H.264 export at 88 %).
     */
    private val apv = ConcurrentHashMap<String, Boolean>()
    /** APV sources the user allowed a playable copy of (kept across runs, [APV_PREFS]). */
    private val apvAccepted = ConcurrentHashMap.newKeySet<String>()
    /** APV sources the user skipped in this run: not asked again until the export needs them. */
    private val apvSkipped = ConcurrentHashMap.newKeySet<String>()
    /** APV sources to ask about (address → name): the app shows one question for all of them ([acceptApv] / [skipApv]). */
    val apvAsk = mutableStateMapOf<String, String>()
    private const val APV_PREFS = "prores_apv"
    @Volatile private var apvLoaded = false

    /** Tests: whether the phone decodes APV (null = ask the phone). */
    @Volatile internal var apvDecoderForTest: Boolean? = null

    /**
     * Whether the phone has an APV decoder (video/apv). `adb shell setprop debug.klipp.apv_soft 1` (read once per run)
     * makes a phone that has one act as if it hadn't – to try the fallback on the OnePlus or the vivo.
     */
    private val apvDecoder: Boolean by lazy {
        val forced = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
                .invoke(null, "debug.klipp.apv_soft", "") as String
        }.getOrDefault("") == "1"
        if (forced) false else runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { i -> !i.isEncoder && i.supportedTypes.any { it.equals("video/apv", ignoreCase = true) } }
        }.getOrDefault(true)
    }

    fun phoneDecodesApv(): Boolean = apvDecoderForTest ?: apvDecoder

    /** An APV source converted (or to be) the ProRes way – for its messages and card label. */
    fun isApvSource(uri: Uri): Boolean = apv[uri.toString()] == true

    private fun loadApv(c: Context) {
        if (apvLoaded) return
        apvLoaded = true
        runCatching { c.getSharedPreferences(APV_PREFS, Context.MODE_PRIVATE).getStringSet("accepted", null)?.let { apvAccepted += it } }
    }

    private fun saveApv(c: Context) = runCatching {
        c.getSharedPreferences(APV_PREFS, Context.MODE_PRIVATE).edit().putStringSet("accepted", HashSet(apvAccepted)).apply()
    }

    /** The user allowed playable copies of [uris] (APV sources): they are made like ProRes intermediates; the originals stay as they are. */
    fun acceptApv(context: Context, uris: Collection<String>) {
        val c = context.applicationContext
        loadApv(c)
        for (k in uris) {
            apvAccepted += k
            apvSkipped -= k
            apvAsk.remove(k)
            failures.remove(k)
            if (apv[k] == true) known[k] = true
        }
        saveApv(c)
        se.gendut.klipp.CrashReport.note("apv: copies allowed for ${uris.size} file(s)")
        revision++
        // (the refresh queues them – [ensure])
        onChange?.invoke()
    }

    /** The user skipped [uris]: they stay in the project without a file to play; the export asks again. */
    fun skipApv(uris: Collection<String>) {
        for (k in uris) { apvSkipped += k; apvAsk.remove(k) }
        se.gendut.klipp.CrashReport.note("apv: copies skipped for ${uris.size} file(s)")
    }

    /**
     * Of [uris], the APV sources that have neither a copy nor the user's leave to make one (the export can't read them) – or
     * whose copy failed (a full phone, a lost permission): asked again, so it can be tried again once that is put right.
     */
    fun apvUndecided(uris: Collection<Uri>): List<Uri> = uris.filter { u -> u.toString().let { k ->
        apv[k] == true && !ready.containsKey(k) && (k !in apvAccepted || failures.containsKey(k)) } }

    /** Asks again about [uris] (the export needs them), named [names]. */
    fun askApv(uris: Collection<Uri>, names: (Uri) -> String) {
        for (u in uris) { val k = u.toString(); apvSkipped -= k; apvAsk[k] = names(u) }
    }

    /** Puts [k] on the question (from a probe thread: the state changes on the main thread). */
    private fun queueAsk(k: String, name: String) {
        if (k in apvSkipped || k in apvAccepted) return
        main.post { if (k !in apvSkipped && k !in apvAccepted && apv[k] == true && !ready.containsKey(k)) apvAsk[k] = name }
    }

    // A previous probe may still have a question on the main queue or on screen.
    private fun forgetApv(k: String) {
        if (apv.remove(k) == true) main.post { if (apv[k] != true) apvAsk.remove(k) }
    }

    /** [uri] was linked anew: the next [probe] looks into the file, whatever was found at that address before. */
    fun lookAgain(uri: Uri) { seen -= uri.toString() }

    private fun dir(c: Context) = File(c.filesDir, "prores").apply { mkdirs() }
    private fun index(c: Context) = File(dir(c), "index.json")

    /** [uri]'s content changed ([SourceIds], F08): its intermediate is the old file's – gone; it is converted again. */
    fun sourceChanged(c: Context, uri: Uri) {
        val k = uri.toString()
        // (what kind of file it is, is looked at again too: an ordinary video replaced by an APV one was let through to the export)
        val old = synchronized(sourceLock) {
            seen -= k; known.remove(k); forgetApv(k)
            marks.remove(k); sizes.remove(k)
            val failed = failures.remove(k)
            ready.remove(k) ?: if (failed == null) return else null
        }
        if (old != null) {
            old.file.delete()
            save(c.applicationContext)
        }
        main.post { revision++ }
    }

    fun init(context: Context) {
        if (loaded) return
        val c = context.applicationContext
        loaded = true
        runCatching {
            val o = JSONObject(index(c).readText())
            if (o.optInt("version") != VERSION) {
                dir(c).listFiles()?.forEach { it.delete() }
                return@runCatching
            }
            val items = o.getJSONObject("items")
            for (k in items.keys()) {
                val e = items.getJSONObject(k)
                val f = File(dir(c), e.getString("f"))
                if (f.isFile && f.length() > 0) {
                    ready[k] = Entry(f, e.optString("key"), e.optString("note"), slotsOf(e.optJSONArray("audio")), e.optString("mark"))
                    known[k] = true
                }
            }
            // a finished file the index doesn't know (the phone was full when it was to be written): nothing would ever find it
            val kept = ready.values.mapTo(HashSet()) { it.file.name }
            dir(c).listFiles { f -> f.name.endsWith(".mov") && f.name !in kept }?.forEach { it.delete() }
        }
        // leftovers of conversions that were under way when the app ended
        dir(c).listFiles { f -> f.name.endsWith(".tmp.mov") }?.forEach { it.delete() }
    }

    private fun save(c: Context) = synchronized(ready) {
        runCatching {
            val items = JSONObject()
            ready.forEach { (k, e) -> items.put(k, JSONObject().put("f", e.file.name).put("key", e.key).put("note", e.note).put("audio", slotsJson(e.audio)).put("mark", e.mark)) }
            val tmp = File(dir(c), "index.json.tmp")
            tmp.writeText(JSONObject().put("version", VERSION).put("items", items).toString())
            if (!tmp.renameTo(index(c))) error("not renamed")
        }.onFailure { se.gendut.klipp.CrashReport.note("prores: the index couldn't be saved: ${it.message}") }
    }

    // ------------------------------------------------------------------ what plays

    /**
     * The file to decode for [uri]: its intermediate when ready, null while a ProRes source has none (it can't be
     * decoded), otherwise [uri] itself – any other file is untouched.
     */
    fun playable(uri: Uri): Uri? {
        val k = uri.toString()
        ready[k]?.let { return Uri.fromFile(it.file) }
        // (an APV source the phone can't decode: nothing to play until its copy is made)
        return if (known[k] == true || apv[k] == true) null else uri
    }

    /**
     * Where each audio stream of the source is in an intermediate's audio track ([file]: the intermediate, as
     * [playable] gives it); null = [file] is no intermediate.
     */
    fun audioSlots(file: Uri): List<ProResPlan.Slot?>? {
        if (file.scheme != "file") return null
        val path = file.path ?: return null
        return ready.values.firstOrNull { it.file.path == path }?.audio
    }

    /** The source an intermediate ([file], as [playable] gives it) was made from; null = [file] is no intermediate. */
    fun originalOf(file: Uri): Uri? {
        if (file.scheme != "file") return null
        val path = file.path ?: return null
        return ready.entries.firstOrNull { it.value.file.path == path }?.key?.let(Uri::parse)
    }

    private fun slotsJson(l: List<ProResPlan.Slot?>) = org.json.JSONArray().apply { for (x in l) put(if (x == null) JSONObject.NULL else org.json.JSONArray().put(x.first).put(x.count)) }

    private fun slotsOf(a: org.json.JSONArray?): List<ProResPlan.Slot?> =
        if (a == null) emptyList() else (0 until a.length()).map { i -> a.optJSONArray(i)?.let { ProResPlan.Slot(it.optInt(0), it.optInt(1)) } }

    /** Is [uri] a ProRes source (null = not probed yet)? */
    fun isProRes(uri: Uri): Boolean? = known[uri.toString()]

    fun statusOf(uri: Uri): Status? {
        val k = uri.toString()
        // an APV source without the user's leave for a copy: shown as not playable
        if (known[k] != true && apv[k] == true && !ready.containsKey(k)) return Status.Failed(Str.t(R.string.apv_not_copied))
        if (known[k] != true) return null
        failures[k]?.let { return Status.Failed(it) }
        progress[k]?.let { return if (it < 0) Status.Queued else Status.Working(it) }
        return if (ready.containsKey(k)) Status.Ready else Status.Queued
    }

    /**
     * Looks into the file (a few kilobytes of its boxes, see [QtBoxes]): ProRes? and the camera's log curve
     * ([CameraLog]). Blocking – on a background thread; cached.
     */
    fun probe(context: Context, uri: Uri): Boolean {
        val k = uri.toString()
        if (k in seen) known[k]?.let { return it }
        SourceIds.ensureLoaded(context.applicationContext)
        val generation = SourceIds.gen(uri)
        // (a file that can't be opened now – offline – is not remembered: looked at again when it is back; what the index
        // says about it stands meanwhile)
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return known[k] ?: false
        val size = pfd.statSize
        // (the stream owns the descriptor and closes it once – a FileInputStream on pfd.fileDescriptor would close it twice)
        var mark = ""
        var tail: ByteArray? = null
        val r = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins ->
            runCatching { QtBoxes.of(ins.channel) }.getOrNull().also { r ->
                // (a ProRes file's own mark too, from the same open file – three short reads; an APV file the phone can't decode the same)
                if (r != null && (r.video.any { ProResPlan.isProRes(it) } || ProResPlan.apvNeedsCopy(r.video, phoneDecodesApv()))) mark = markOf(ins.channel)
                // (and the file's last bytes: an Insta360 camera names its colour profile there)
                tail = tailOf(ins.channel)
            }
        }
        // the log the camera names: in the file's metadata, an Insta360's trailer, a MotionCam export's name, a GoPro's
        // settings box; a Xiaomi log clip names none – it takes the curve picked in the settings ([CameraLog.of])
        val log = r?.let { CameraLog.detect(it.texts, it.meta) } ?: tail?.let { runCatching { CameraLog.insta(it) }.getOrNull() }
            ?: r?.let { CameraLog.motionCam(RawKind.displayName(context, uri), it.meta) }
        val extra = if (log == null && r != null && r.video.isNotEmpty()) VideoHdr.extra(context, uri) else null
        loadApv(context.applicationContext)
        val apvCopy = r != null && ProResPlan.apvNeedsCopy(r.video, phoneDecodesApv())
        var accepted = false
        var removed: File? = null
        var updated = false
        val pro = synchronized(sourceLock) {
            if (SourceIds.gen(uri) != generation) return false
            sizes[k] = size
            CameraLog.remember(uri, log ?: extra?.gopro)
            if (log == null && extra?.gopro == null && extra?.xiaomiLog == true) CameraLog.rememberXiaomi(uri)
            // Only a copy belonging to this source can imply permission to convert APV.
            // Older keys lack the generation and older entries the file mark.
            val e = ready[k]
            val other = e != null && (
                (size > 0 && e.key != keyOf(uri, size, generation) && e.key != ProResPlan.key(k, size, VERSION)) ||
                    (e.mark.isNotEmpty() && mark.isNotEmpty() && e.mark != mark))
            if (apvCopy) {
                apv[k] = true
                accepted = e != null && !other && apvAccepted.add(k)
            } else forgetApv(k)
            val convert = r != null && (r.video.any { ProResPlan.isProRes(it) } || (apvCopy && k in apvAccepted))
            known[k] = convert
            seen += k
            if (convert) marks[k] = mark else marks.remove(k)
            if (e != null) {
                if (!convert || other) removed = ready.remove(k)?.file
                else if (e.mark.isEmpty() && mark.isNotEmpty()) {
                    ready[k] = Entry(e.file, e.key, e.note, e.audio, mark)
                    updated = true
                }
            }
            convert
        }
        if (accepted) saveApv(context.applicationContext)
        if (apvCopy && !pro) {
            se.gendut.klipp.CrashReport.note("apv: ${uri.lastPathSegment} – no APV decoder on this phone, a playable copy is asked for")
            queueAsk(k, names[k] ?: RawKind.displayName(context, uri))
        }
        removed?.delete()
        if (updated || removed != null) save(context.applicationContext)
        if (pro) {
            se.gendut.klipp.CrashReport.note("prores: ${uri.lastPathSegment} ${r?.video} audio ${r?.audio} log ${CameraLog.of(uri)?.key}")
            ready[k]?.let { CameraLog.alias(uri, Uri.fromFile(it.file)) }
        }
        return pro
    }

    /** The last bytes of an open file ([CameraLog.INSTA_TAIL]); null when it can't be read by position. */
    private fun tailOf(ch: java.nio.channels.FileChannel): ByteArray? = runCatching {
        val size = ch.size()
        val n = minOf(size, CameraLog.INSTA_TAIL.toLong()).toInt()
        val buf = java.nio.ByteBuffer.allocate(n)
        ch.position(size - n)
        while (buf.hasRemaining() && ch.read(buf) >= 0) Unit
        buf.array().copyOf(buf.position())
    }.getOrNull()

    /** [ProResPlan.mark] of an open file; empty when it can't be read by position. */
    private fun markOf(ch: java.nio.channels.FileChannel): String = runCatching {
        ProResPlan.mark(ch.size()) { pos, len ->
            val b = ByteBuffer.allocate(len)
            var p = pos
            while (b.hasRemaining()) { val n = ch.read(b, p); if (n <= 0) break; p += n }
            b.array().copyOf(b.position())
        }
    }.getOrDefault("")

    /** The mark of the file at [uri] as it is now (the conversion's: the file it is about to read). */
    private fun markOf(c: Context, uri: Uri): String = runCatching {
        c.contentResolver.openFileDescriptor(uri, "r")?.let { pfd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { markOf(it.channel) } }
    }.getOrNull().orEmpty()

    /**
     * The project's media: ProRes sources without an intermediate are queued (probing what hasn't been – in the
     * background). Called on every refresh; cheap when nothing is new.
     */
    fun ensure(context: Context, media: List<Pair<Uri, MediaInfo>>) {
        init(context)
        val c = context.applicationContext
        for ((u, m) in media) names[u.toString()] = m.name
        fun waiting(k: String) = !ready.containsKey(k) && !progress.containsKey(k) && !failures.containsKey(k)
        // known ProRes sources: queued at once
        for ((u, _) in media) {
            val k = u.toString()
            if (known[k] != true || !waiting(k)) continue
            progress[k] = -1
            cancelled.remove(k)
            worker.execute { run(c, u) }
        }
        // not probed yet (normally the import and the project's opening probe them): looked at in the background
        val unknown = media.map { it.first }.filter { u -> u.toString().let { k -> !known.containsKey(k) && probing.add(k) } }
        if (unknown.isEmpty()) return
        prober.execute {
            val found = unknown.filter { u -> probe(c, u).also { probing.remove(u.toString()) } }
            if (found.isEmpty()) return@execute
            main.post {
                for (u in found) {
                    val k = u.toString()
                    if (!waiting(k)) continue
                    progress[k] = -1
                    cancelled.remove(k)
                    worker.execute { run(c, u) }
                }
                // a source found to be ProRes only now: its clips stop trying to play the original
                revision++
                onChange?.invoke()
            }
        }
    }

    /** Stops [uri]'s conversion (queued or running): its media item was removed. Done again if it is used again. */
    fun cancel(uri: Uri) {
        val k = uri.toString()
        if (!progress.containsKey(k)) return
        cancelled += k
        progress.remove(k)
    }

    /**
     * The export: waits until every source in [uris] has its intermediate (queuing what isn't, e.g. after a failure in
     * an earlier session). Throws with the reason when one can't be made.
     */
    suspend fun await(context: Context, uris: Collection<Uri>) = withContext(Dispatchers.IO) {
        val c = context.applicationContext
        init(c)
        SourceIds.ensureLoaded(c)
        val generations = uris.associateWith { SourceIds.gen(it) }
        val todo = uris.filter { probe(c, it) }
        while (true) {
            var waiting = false
            for ((u, generation) in generations) {
                check(SourceIds.gen(u) == generation) {
                    Str.t(R.string.playback_source_changed_during, names[u.toString()] ?: u.lastPathSegment.orEmpty())
                }
            }
            for (u in todo) {
                val k = u.toString()
                if (ready.containsKey(k)) continue
                failures[k]?.let { error(Str.t(if (apv[k] == true) R.string.apv_export_failed else R.string.prores_export_failed, names[k] ?: u.lastPathSegment.orEmpty(), it)) }
                waiting = true
                if (!progress.containsKey(k)) {
                    withContext(Dispatchers.Main) { progress[k] = -1 }
                    cancelled.remove(k)
                    worker.execute { run(c, u) }
                }
            }
            if (!waiting) return@withContext
            delay(500)
        }
    }

    /**
     * Deletes the intermediates whose source no project uses any more ([inUse]: every address the projects refer to).
     * Nothing goes when not every project could be read ([MediaRefs.Inventory.complete]).
     */
    fun sweep(context: Context, inUse: MediaRefs.Inventory) {
        val c = context.applicationContext
        init(c)
        if (!inUse.complete) {
            se.gendut.klipp.CrashReport.note("prores: no sweep – ${inUse.unreadable.size} project file(s) couldn't be read")
            return
        }
        var changed = false
        val gone = sweepable(ready.keys.toList(), inUse).toSet()
        for ((k, e) in ready.entries.toList()) {
            if (k !in gone || progress.containsKey(k)) continue
            ready.remove(k)
            e.file.delete()
            changed = true
            se.gendut.klipp.CrashReport.note("prores: intermediate of ${Uri.parse(k).lastPathSegment} deleted (no project uses it)")
        }
        if (changed) save(c)
    }

    /**
     * Of the intermediates' sources [keys], those no project may use: none when the inventory isn't whole, and none
     * named – also by name in a damaged side file – or [converting].
     */
    internal fun sweepable(keys: Collection<String>, inUse: MediaRefs.Inventory, converting: (String) -> Boolean = { false }): List<String> =
        if (!inUse.complete) emptyList() else keys.filter { !inUse.mayUse(it) && !converting(it) }

    fun size(context: Context): Long = dir(context).listFiles()?.filter { it.name.endsWith(".mov") }?.sumOf { it.length() } ?: 0L

    fun describe(): String = if (known.values.none { it }) "" else
        "prores: ${ready.size} ready" + (if (progress.isNotEmpty()) ", ${progress.size} converting" else "") +
            (if (failures.isNotEmpty()) ", ${failures.size} failed" else "") +
            ready.values.mapNotNull { it.note.takeIf { n -> n.isNotEmpty() } }.joinToString("") { " ($it)" } + "\n"

    // ------------------------------------------------------------------ the conversion (worker thread)

    /** An intermediate's key: the source's address, size and generation. */
    internal fun keyOf(uri: Uri, size: Long, gen: Int = SourceIds.gen(uri)) = ProResPlan.key("$uri|g$gen", size, VERSION)

    private fun run(c: Context, uri: Uri) {
        val k = uri.toString()
        if (k in cancelled || ready.containsKey(k)) { main.post { progress.remove(k) }; return }
        val name = names[k] ?: uri.lastPathSegment.orEmpty()
        // (with the source's generation, F08: a conversion of an older file is never kept for the new one)
        SourceIds.ensureLoaded(c)
        val gen = SourceIds.gen(uri)
        if (known[k] != true) {
            main.post { progress.remove(k); onChange?.invoke() }
            return
        }
        val key = keyOf(uri, sizes[k] ?: -1L, gen)
        val out = File(dir(c), "$key.mov")
        val tmp = File(dir(c), "$key.tmp.mov")
        val isApv = apv[k] == true
        main.post { if (progress.containsKey(k)) progress[k] = 0; onMessage?.invoke(Str.t(if (isApv) R.string.apv_converting else R.string.prores_converting, name)) }
        se.gendut.klipp.CrashReport.note("prores: converting ${uri.lastPathSegment}")
        val t0 = android.os.SystemClock.elapsedRealtime()
        try {
            // (the mark of the file as the conversion finds it, not as the probe did some time ago)
            val mark = markOf(c, uri).ifEmpty { marks[k].orEmpty() }
            val (note, slots) = Transcode(c, uri, tmp, { p -> main.post { if (progress.containsKey(k)) progress[k] = p } }, { k in cancelled }).run()
            // (removed from the project while the last of it was written)
            if (k in cancelled) throw Cancelled()
            if (!tmp.renameTo(out)) error("the intermediate file couldn't be saved")
            val entry = Entry(out, key, note, slots, mark)
            val published = synchronized(sourceLock) {
                if (SourceIds.gen(uri) != gen) false else { ready[k] = entry; true }
            }
            if (!published) { out.delete(); error("the file changed while it was converted") }
            save(c)
            CameraLog.alias(uri, Uri.fromFile(out))
            MediaProbe.probe(c, Uri.fromFile(out))
            se.gendut.klipp.CrashReport.note("prores: ${uri.lastPathSegment} ready in ${(android.os.SystemClock.elapsedRealtime() - t0) / 1000} s ($note), ${out.length() / 1_000_000} MB")
            main.post {
                progress.remove(k)
                revision++
                if (SourceIds.gen(uri) == gen && ready[k] === entry) onMessage?.invoke(readyMessage(name, slots))
                onChange?.invoke()
            }
        } catch (e: Throwable) {
            tmp.delete()
            if (e is Cancelled) {
                se.gendut.klipp.CrashReport.note("prores: ${uri.lastPathSegment} called off")
                main.post { progress.remove(k) }
                return
            }
            val m = e.message ?: e.javaClass.simpleName
            se.gendut.klipp.CrashReport.note("prores error: ${uri.lastPathSegment}: $m")
            main.post {
                progress.remove(k)
                val current = synchronized(sourceLock) {
                    if (SourceIds.gen(uri) != gen) false else { failures[k] = m; true }
                }
                revision++
                if (current) onMessage?.invoke(Str.t(if (isApv) R.string.apv_failed else R.string.prores_failed, name, m))
                onChange?.invoke()
            }
        }
    }

    private class Cancelled : Exception("called off")

    /** The encoder accepted the format but failed to deliver complete pictures. */
    internal class EncoderStopped(message: String) : IllegalStateException(message)

    /** Whether [e] is the encoder's own failure – another encoder may do it – and not the file's, the disk's or a stop. */
    internal fun encoderFailed(e: Throwable): Boolean = e is EncoderStopped || e is MediaCodec.CodecException ||
        // (a codec that went into its error state answers every call so)
        (e is IllegalStateException && e.stackTrace.firstOrNull()?.className == "android.media.MediaCodec")

    /** The HEVC encoder chosen for a source: its name, the size, and 10-bit (P010) or 8-bit input. */
    private data class EncoderPick(val name: String, val size: ProResPlan.Size, val tenBit: Boolean, val maxBitrate: Int?, val vbr: Boolean)

    private const val COLOR_FORMAT_P010 = 54 // MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010 (API 33 name)

    /**
     * The phone's HEVC encoders, hardware first: Main10 with P010 input wanted (10 bits kept); 8-bit 4:2:0 only when no
     * encoder takes 10 bits. The size: the source's, or the largest the encoder takes ([ProResPlan.outputSize]).
     */
    private fun pickEncoders(w: Int, h: Int): List<EncoderPick> {
        val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && mime in it.supportedTypes.map { t -> t.lowercase() } }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        val out = ArrayList<EncoderPick>()
        for (tenBit in listOf(true, false)) for (info in all) {
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
            val vc = caps.videoCapabilities ?: continue
            if (tenBit) {
                if (caps.profileLevels.none { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }) continue
                if (COLOR_FORMAT_P010 !in caps.colorFormats) continue
            } else if (MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible !in caps.colorFormats) continue
            val size = ProResPlan.outputSize(w, h) { a, b -> runCatching { vc.isSizeSupported(a, b) }.getOrDefault(false) } ?: continue
            val vbr = runCatching { caps.encoderCapabilities!!.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) }.getOrDefault(false)
            out += EncoderPick(info.name, size, tenBit, runCatching { vc.bitrateRange.upper }.getOrNull(), vbr)
        }
        return out
    }

    private fun profileOf(tenBit: Boolean) = if (tenBit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain

    /** One conversion: FFmpeg decodes, the encoder encodes, FFmpeg muxes. Returns a note for the trace (encoder, size). */
    private class Transcode(val c: Context, val uri: Uri, val out: File, val onProgress: (Int) -> Unit, val cancelled: () -> Boolean) {
        /**
         * The encoders in turn ([pickEncoders]), the next when one fails – at its first pictures or in the middle, not only
         * when it refuses the format: the OnePlus 7 Pro's 10-bit encoder took the format of a 1080p file and then stopped
         * with an error, and the file could not be used though the phone's 8-bit encoder makes it.
         */
        fun run(): Pair<String, List<ProResPlan.Slot?>> {
            var from = 0
            while (true) {
                var used = -1
                try { return attempt(from) { used = it } }
                catch (e: Exception) {
                    if (e is Cancelled || used < 0 || cancelled() || !encoderFailed(e) || used + 1 >= picks) throw e
                    se.gendut.klipp.CrashReport.note("prores: the encoder failed (${causesOf(e)}) – the next one")
                    runCatching { out.delete() }
                    onProgress(0)
                    from = used + 1
                }
            }
        }

        /** How many encoders there were to pick from in the last [attempt]. */
        private var picks = 0

        /** One go with the first encoder from number [from] on that configures; [using] is told which. */
        private fun attempt(from: Int, using: (Int) -> Unit): Pair<String, List<ProResPlan.Slot?>> {
            ProResNative.loadError?.let { throw IllegalStateException(Str.t(R.string.prores_no_decoder), it) }
            val pfd = c.contentResolver.openFileDescriptor(uri, "r") ?: error("the file can't be opened")
            var h = 0L
            var codec: MediaCodec? = null
            val boost = Perf.Boost(c)
            try {
                h = ProResNative.open(pfd.fd)
                val info = JSONObject(ProResNative.info(h))
                val v = info.optJSONObject("video") ?: error("the file has no picture")
                val vcodec = v.optString("codec")
                if (vcodec != "prores" && vcodec != "cfhd" && vcodec != "apv") error("the picture is $vcodec, not ProRes, CineForm or APV")
                // (a library built before tools/ffmpeg/build.sh enabled APV reads the file but has no decoder for it)
                if (vcodec == "apv" && !v.optBoolean("decodable", false)) error(Str.t(R.string.apv_no_decoder))
                val w = v.getInt("width")
                val ht = v.getInt("height")
                val fps = ProResPlan.fps(v.optInt("fpsNum"), v.optInt("fpsDen"))
                val dur = info.optLong("durationUs", -1L)
                val colors = ProResPlan.colors(v.optInt("primaries", 2), v.optInt("transfer", 2), v.optInt("matrix", 2), v.optInt("range", 0))
                val tracks = info.optJSONArray("audio")?.let { a ->
                    (0 until a.length()).map { i -> a.getJSONObject(i).let { t -> ProResPlan.AudioTrack(t.getInt("index"), t.optString("codec"), t.optInt("channels"), t.optInt("rate"), t.optBoolean("decodable")) } }
                }.orEmpty()
                val plan = ProResPlan.audioPlan(tracks)
                // the encoder: the first that configures (a 10-bit one first)
                val picks = pickEncoders(w, ht)
                this.picks = picks.size
                if (picks.isEmpty()) error(Str.t(R.string.prores_no_encoder, w, ht))
                var pick: EncoderPick? = null
                var lastErr: Throwable? = null
                for ((n, p) in picks.withIndex()) {
                    if (n < from) continue
                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, p.size.width, p.size.height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, if (p.tenBit) COLOR_FORMAT_P010 else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                        setInteger(MediaFormat.KEY_BIT_RATE, ProResPlan.bitrate(p.size.width, p.size.height, fps, p.maxBitrate))
                        if (p.vbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        setFloat(MediaFormat.KEY_FRAME_RATE, (if (fps > 0) fps else 30.0).toFloat())
                        // a keyframe every second: seeking in the intermediate decodes at most a second
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        setInteger(MediaFormat.KEY_PROFILE, profileOf(p.tenBit))
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, colors.standard)
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, colors.transfer)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, colors.range)
                        // frames in order (the muxer gets no decoding times from MediaCodec); not real time
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PRIORITY, 1)
                    }
                    val mc = runCatching { MediaCodec.createByCodecName(p.name) }.getOrNull() ?: continue
                    try {
                        mc.configure(EncoderLevel.add(f, mc), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        codec = mc; pick = p; using(n)
                        break
                    } catch (e: Throwable) {
                        lastErr = e
                        runCatching { mc.release() }
                    }
                }
                val enc = codec ?: error("the encoder refused the format (${lastErr?.message ?: "no encoder"})")
                val p = pick!!
                val outW = p.size.width
                val outH = p.size.height
                when (plan) {
                    is ProResPlan.AudioPlan.Keep -> ProResNative.prepare(h, out.absolutePath, Runtime.getRuntime().availableProcessors(), plan.streams.toIntArray(), plan.matrix, plan.channels, -1)
                    is ProResPlan.AudioPlan.Copy -> ProResNative.prepare(h, out.absolutePath, Runtime.getRuntime().availableProcessors(), null, null, 0, plan.stream)
                    ProResPlan.AudioPlan.None -> ProResNative.prepare(h, out.absolutePath, Runtime.getRuntime().availableProcessors(), null, null, 0, -1)
                }
                val note = "${p.name} ${outW}x$outH ${if (p.tenBit) "10" else "8"}-bit" + (if (p.size.scaledFrom(w, ht)) " scaled from ${w}x$ht" else "") +
                    " audio " + when (plan) { is ProResPlan.AudioPlan.Keep -> "${plan.streams.size} tracks → ${plan.channels} ch"; is ProResPlan.AudioPlan.Copy -> "copied"; else -> "none" }
                se.gendut.klipp.CrashReport.note("prores: $note, ${ProResPlan.bitrate(outW, outH, fps, p.maxBitrate) / 1_000_000} Mbit/s")
                enc.start()
                encode(enc, h, outW, outH, if (p.tenBit) 10 else 8, colors, dur)
                ProResNative.finish(h)
                return note to plan.slots
            } finally {
                boost.close()
                codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
                if (h != 0L) ProResNative.close(h)
                runCatching { pfd.close() }
            }
        }

        private fun encode(enc: MediaCodec, h: Long, w: Int, ht: Int, bits: Int, colors: ProResPlan.Colors, dur: Long) {
            val info = MediaCodec.BufferInfo()
            var queued = 0L
            var written = 0L
            var inputDone = false
            var muxing = false
            var lastOut = android.os.SystemClock.elapsedRealtime()
            var lastPct = -1
            val bytes = if (bits == 10) 2 else 1
            while (true) {
                if (cancelled()) throw Cancelled()
                if (!inputDone) {
                    val i = enc.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val cap = enc.getInputBuffer(i)?.capacity() ?: 0
                        val img = runCatching { enc.getInputImage(i) }.getOrNull()
                        val pts = if (img != null && img.planes.size >= 3) {
                            val pl = img.planes
                            ProResNative.readFrame(h, pl[0].buffer, pl[0].rowStride, pl[1].buffer, pl[1].rowStride, pl[1].pixelStride,
                                pl[2].buffer, pl[2].rowStride, pl[2].pixelStride, w, ht, bits)
                        } else {
                            // no Image: the buffer as semi-planar 4:2:0 (P010 / NV12) with the format's stride and slice height
                            val buf = enc.getInputBuffer(i) ?: error("the encoder gave no input buffer")
                            val fmt = enc.inputFormat
                            var stride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) fmt.getInteger(MediaFormat.KEY_STRIDE) else w * bytes
                            // (some encoders state the stride in pixels)
                            if (stride < w * bytes) stride *= bytes
                            val slice = if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(ht) else ht
                            val y = buf.duplicate().apply { clear() }.slice()
                            val u = buf.duplicate().apply { clear(); position(stride * slice) }.slice()
                            val v = buf.duplicate().apply { clear(); position(stride * slice + bytes) }.slice()
                            ProResNative.readFrame(h, y, stride, u, stride, 2 * bytes, v, stride, 2 * bytes, w, ht, bits)
                        }
                        if (pts < 0) {
                            enc.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            enc.queueInputBuffer(i, 0, if (cap > 0) cap else w * ht * 3 / 2 * bytes, pts, 0)
                            queued++
                            if (dur > 0) {
                                val pct = (pts * 100 / dur).toInt().coerceIn(0, 99)
                                if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                            }
                        }
                    }
                }
                // everything the encoder has ready
                while (true) {
                    val o = enc.dequeueOutputBuffer(info, if (inputDone) 10_000 else 0)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (android.os.SystemClock.elapsedRealtime() - lastOut > 30_000) throw EncoderStopped("the encoder stopped giving pictures")
                        break
                    }
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxing) {
                            val f = enc.outputFormat
                            val csd = listOfNotNull(f.getByteBuffer("csd-0"), f.getByteBuffer("csd-1"), f.getByteBuffer("csd-2"))
                            if (csd.isNotEmpty()) {
                                ProResNative.startMux(h, csd.fold(ByteArray(0)) { acc, b -> acc + b.duplicate().let { d -> ByteArray(d.remaining()).also { d.get(it) } } },
                                    w, ht, colors.avPrimaries, colors.avTransfer, colors.avMatrix, colors.avRange)
                                muxing = true
                            }
                        }
                        continue
                    }
                    if (o < 0) continue
                    lastOut = android.os.SystemClock.elapsedRealtime()
                    val buf = enc.getOutputBuffer(o)
                    if (buf != null && info.size > 0) {
                        // The native muxer expects one complete access unit per video sample.
                        if (info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0) throw EncoderStopped("the encoder gave a partial frame")
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            if (!muxing) {
                                val d = buf.duplicate().apply { position(info.offset); limit(info.offset + info.size) }
                                ProResNative.startMux(h, ByteArray(d.remaining()).also { d.get(it) }, w, ht, colors.avPrimaries, colors.avTransfer, colors.avMatrix, colors.avRange)
                                muxing = true
                            }
                        } else {
                            if (!muxing) throw EncoderStopped("the encoder gave no parameter sets")
                            ProResNative.writeVideo(h, buf, info.offset, info.size, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                            written++
                        }
                    }
                    enc.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        // EOS may itself carry the last picture. Count actual inputs, even for variable frame rates.
                        if (!inputDone) throw EncoderStopped("the encoder ended before the source")
                        if (queued == 0L) error("no pictures in the source")
                        if (written != queued) throw EncoderStopped("the encoder gave $written of $queued pictures")
                        onProgress(100)
                        return
                    }
                }
            }
        }
    }

    internal fun putForTest(uri: Uri, file: File?, isProRes: Boolean = true, audio: List<ProResPlan.Slot?> = emptyList()) {
        known[uri.toString()] = isProRes
        seen += uri.toString()
        if (file != null) ready[uri.toString()] = Entry(file, "test", "", audio)
    }

    /** Tests: [uri] as an APV source this phone can't decode, [accepted] or not. */
    internal fun putApvForTest(uri: Uri, accepted: Boolean) {
        val k = uri.toString()
        apv[k] = true
        known[k] = accepted
        seen += k
        apvLoaded = true
        if (accepted) apvAccepted += k else apvAccepted -= k
    }

    internal fun clearForTest() {
        ready.clear(); known.clear(); seen.clear(); sizes.clear(); marks.clear(); progress.clear(); failures.clear(); loaded = false
        apv.clear(); apvAccepted.clear(); apvSkipped.clear(); apvAsk.clear(); apvDecoderForTest = null; apvLoaded = false
    }
}
