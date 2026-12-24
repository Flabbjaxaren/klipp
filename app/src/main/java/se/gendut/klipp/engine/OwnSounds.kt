package se.gendut.klipp.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.UUID
import java.util.zip.ZipException

/**
 * The user's own sounds in the sound library (F0443): a ZIP becomes a pack of its own, single audio files gather in one
 * pack ([LOOSE]). Every sound is copied into the app as a 16-bit WAV, as Klipp's packs are ([SoundFx]), so it is there
 * without the internet and without the file it came from.
 *
 * An import is made in a folder of its own and moved into place when it is whole: a failed or cancelled one leaves
 * nothing behind, and nothing that is there is ever written over. A zip's entry names are only ever shown, cleaned –
 * no path is made from them.
 */
object OwnSounds {
    /** Own packs' folders in [SoundFx.dir]; Klipp's own pack ids never start so. */
    private const val PREFIX = "own-"

    /** The pack of the audio files imported one by one. */
    const val LOOSE = "own-files"

    private const val META = ".pack.json"
    private const val STAGE = ".import-"

    /** The formats taken (every supported Android decodes them), by the file's ending. */
    val FORMATS = setOf("wav", "mp3", "ogg", "oga", "opus", "flac", "m4a", "aac")

    /** Sound in other formats: passed over, and said. */
    private val OTHER_SOUND = setOf("aif", "aiff", "aifc", "wma", "caf", "w64", "rf64", "ape", "wv", "mka", "ac3", "amr", "mid", "midi", "au")

    /** An own pack; [name] is null for the single files' pack ([LOOSE]). */
    data class Pack(val id: String, val name: String?, val created: Long, val sounds: List<SoundFx.Sound>)

    /** What an import may take, counted in the bytes read and written, never in what a zip claims. */
    internal data class Limits(
        val maxEntries: Int = 10_000,
        val maxSounds: Int = 1_000,
        val maxFileBytes: Long = 256L shl 20,
        /** A zip unpacked, all of it. */
        val maxZipBytes: Long = 4L shl 30,
        /** An import's sounds as WAV. */
        val maxDecodedBytes: Long = 4L shl 30,
        /** Space left free on the phone. */
        val reserve: Long = 200L shl 20,
    ) {
        // (a sound pack has no project files: every entry goes by the same limit, whatever its name)
        val zip get() = PackageLimits(maxEntries, 1_024, maxZipBytes, maxZipBytes, maxZipBytes, maxZipBytes, maxZipBytes, maxZipBytes, maxZipBytes)
    }

    enum class Problem { UNREADABLE, TOO_LARGE, NO_SPACE, NO_SOUNDS }

    /** How an import went: [added] sounds, [skipped] sound files that couldn't be used, the last pack added to, and what went wrong. */
    data class Outcome(val added: Int, val skipped: Int, val pack: String?, val problem: Problem?)

    /** Makes a 16-bit WAV with a 44-byte header of a sound file; [room] is called before each write (cancelled, or the phone full: throws). */
    internal fun interface Decoder { fun decode(src: File, out: File, room: () -> Unit) }

    private class NoSpace : IOException("no space")

    /** One import or removal at a time. */
    private val lock = Mutex()

    // ---- the import the sheet starts: it goes on when the sheet is closed

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** 0..1 while an import runs, else null. */
    var progress by mutableStateOf<Float?>(null)
        private set

    /** How the last import went, until it has been seen ([seen]). */
    var outcome by mutableStateOf<Outcome?>(null)
        private set

    /** Imports [uris] (zips and audio files); one import at a time. */
    fun start(context: Context, uris: List<Uri>) {
        if (uris.isEmpty() || job?.isCompleted == false) return
        val app = context.applicationContext
        outcome = null
        progress = 0f
        job = scope.launch {
            try {
                outcome = importAll(app, uris) { progress = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                se.gendut.klipp.CrashReport.note("own sounds: the import failed: ${e.message}")
                outcome = Outcome(0, 0, null, if (outOfSpace(e)) Problem.NO_SPACE else Problem.UNREADABLE)
            } finally {
                progress = null
            }
        }
    }

    fun cancel() { job?.cancel() }

    fun seen() { outcome = null }

    // ---- what is there

    /** The own packs with their sounds, the single files first. Blocking (reads every sound's header). */
    fun packs(context: Context): List<Pack> =
        SoundFx.dir(context).listFiles { f -> f.isDirectory && f.name.startsWith(PREFIX) }.orEmpty().mapNotNull { d ->
            val sounds = SoundFx.sounds(context, d.name).ifEmpty { return@mapNotNull null }
            val meta = meta(d)
            Pack(d.name, if (d.name == LOOSE) null else meta?.optString("name")?.takeIf { it.isNotBlank() } ?: d.name.removePrefix(PREFIX), meta?.optLong("created") ?: 0L, sounds)
        }.sortedWith(compareBy({ it.id != LOOSE }, { it.created }, { it.id }))

    private fun meta(dir: File): JSONObject? = runCatching { JSONObject(File(dir, META).readText()) }.getOrNull()

    /** The sounds of [packs] that match every word of [query]: in their name, their folder's or their pack's. */
    fun find(packs: List<Pack>, query: String): List<SoundFx.Sound> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return packs.flatMap { p ->
            p.sounds.filter { s -> "${s.name} ${s.author.orEmpty()} ${p.name.orEmpty()}".lowercase().let { t -> words.all { it in t } } }
        }
    }

    /**
     * Removes the own pack [id] – all but the sounds a project uses, which stay, listed, under the pack's name. When not
     * every project could be read nothing is removed. [shown]: only these sounds go (those the user saw when saying yes – an
     * import under way may add more to the same pack before this gets its turn); null: all. [inUse] is asked here, after any import before it, on the caller's thread.
     */
    suspend fun remove(context: Context, id: String, shown: Set<File>? = null, inUse: suspend () -> MediaRefs.Inventory): SoundFx.Removal = lock.withLock {
        require(id.startsWith(PREFIX) && '/' !in id) { "not an own pack: $id" }
        val used = inUse()
        if (!used.complete) return@withLock SoundFx.Removal(0, checked = false)
        withContext(Dispatchers.IO) {
            val dir = File(SoundFx.dir(context), id)
            val keep = SoundFx.usedIn(dir, used)
            val new = if (shown == null) emptySet() else dir.listFiles().orEmpty().filter { it.name.endsWith(".wav") && it !in shown }
                .flatMap { listOf(it, File(it.path.removeSuffix(".wav") + ".json")) }.toSet()
            val stay = keep + new
            SoundFx.clearBut(dir, if (stay.isEmpty()) stay else stay + File(dir, META))
            SoundFx.changed()
            SoundFx.Removal(keep.count { it.name.endsWith(".wav") })
        }
    }

    // ---- the import

    /**
     * Imports [uris]. Each zip is added whole or not at all (single sounds in it that can't be decoded are passed over and
     * counted), and so are the single files together; a zip already added stays when a later one fails or the import is cancelled.
     */
    internal suspend fun importAll(
        context: Context, uris: List<Uri>, limits: Limits = Limits(),
        decode: Decoder = Decoder { src, out, room -> decodeOnDevice(context, src, out, room) },
        onProgress: (Float) -> Unit = {},
    ): Outcome = lock.withLock {
        withContext(Dispatchers.IO) {
            val running = currentCoroutineContext()
            val check = { running.ensureActive() }
            val root = SoundFx.dir(context).apply { mkdirs() }
            // (what an import the app died in left)
            root.listFiles { f -> f.name.startsWith(STAGE) }.orEmpty().forEach { it.deleteRecursively() }
            val target = File(root, LOOSE)
            val loose = Stage(root, limits, decode, check, target.list().orEmpty().map { it.substringBeforeLast('.') })
            var added = 0
            var skipped = 0
            var pack: String? = null
            var problem: Problem? = null
            try {
                for ((i, uri) in uris.withIndex()) {
                    check()
                    val step = { part: Float -> onProgress((i + part) / uris.size) }
                    step(0f)
                    val open = { context.contentResolver.openInputStream(uri) ?: throw IOException("the file can't be opened") }
                    try {
                        val name = RawKind.displayName(context, uri)
                        val first = open().use { head(it) }
                        if (isZip(first)) {
                            val r = importZip(root, open, base(name), limits, decode, check, step)
                            added += r.added; skipped += r.skipped
                            if (r.pack != null) pack = r.pack
                            if (r.problem != null) problem = r.problem
                        } else if (!isSound(first) || !open().use { loose.add(it, base(name), null) }) skipped++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        se.gendut.klipp.CrashReport.note("own sounds: ${e.javaClass.simpleName}: ${e.message}")
                        problem = when {
                            e is NoSpace || outOfSpace(e) -> Problem.NO_SPACE
                            e is PackageTooLarge -> Problem.TOO_LARGE
                            else -> Problem.UNREADABLE
                        }
                        if (problem == Problem.NO_SPACE) break
                    }
                }
                if (loose.files.isNotEmpty()) {
                    val n = loose.moveInto(target)
                    added += n; skipped += loose.files.size - n
                    if (n > 0) pack = LOOSE
                }
            } finally {
                loose.discard()
                SoundFx.changed()
            }
            Outcome(added, skipped, pack, problem)
        }
    }

    private fun importZip(root: File, open: () -> InputStream, name: String, limits: Limits, decode: Decoder, check: () -> Unit, step: (Float) -> Unit): Outcome {
        // read through once first: a damaged or far too large zip is refused before anything is decoded
        class Scan(val names: Charset, val sounds: Int, val others: Int)
        fun scan(names: Charset): Scan {
            var sounds = 0
            var others = 0
            PackageZip(open(), limits.zip, check, names).use { z ->
                while (true) {
                    val e = z.next() ?: break
                    val ext = extension(e.name) ?: continue
                    if (ext in FORMATS) sounds++ else if (ext in OTHER_SOUND) others++
                }
            }
            return Scan(names, sounds, others)
        }
        // (names that aren't UTF-8: Windows writes å as an old DOS character without saying so)
        val s = try { scan(Charsets.UTF_8) } catch (e: ZipException) { scan(DOS) } catch (e: IllegalArgumentException) { scan(DOS) }
        if (s.sounds == 0) return Outcome(0, s.others, null, Problem.NO_SOUNDS)
        if (s.sounds > limits.maxSounds) throw PackageTooLarge("more than ${limits.maxSounds} sounds")
        val stage = Stage(root, limits, decode, check)
        try {
            var skipped = s.others
            var done = 0
            PackageZip(open(), limits.zip, check, s.names).use { z ->
                while (true) {
                    val e = z.next() ?: break
                    val ext = extension(e.name) ?: continue
                    if (ext !in FORMATS) continue
                    val path = e.name.replace('\\', '/')
                    val folder = clean(path.substringBeforeLast('/', "").substringAfterLast('/')).takeIf { it.isNotBlank() && !it.equals(name, ignoreCase = true) }
                    if (!stage.add(z.stream(), base(path), folder)) skipped++
                    step(++done / s.sounds.toFloat())
                }
            }
            if (stage.files.isEmpty()) return Outcome(0, skipped, null, Problem.NO_SOUNDS)
            val id = stage.publish(unique(name, packs(root)))
            return Outcome(stage.files.size, skipped, id, null)
        } finally {
            stage.discard()
        }
    }

    /** The names of the packs in [root], lower-case. */
    private fun packs(root: File): Set<String> =
        root.listFiles { f -> f.name.startsWith(PREFIX) }.orEmpty().mapNotNull { meta(it)?.optString("name")?.lowercase() }.toSet()

    /** [name], or "[name] 2", "[name] 3" … when [taken] (lower-case) has it. */
    private fun unique(name: String, taken: Set<String>): String =
        if (name.lowercase() !in taken) name else generateSequence(2) { it + 1 }.map { "$name $it" }.first { it.lowercase() !in taken }

    /** The folder an import is made in. [taken]: file names (without ending) in the folder its sounds are moved into. */
    private class Stage(private val root: File, private val limits: Limits, private val decode: Decoder, private val check: () -> Unit, taken: List<String> = emptyList()) {
        private val dir = File(root, STAGE + UUID.randomUUID())
        private val names = taken.mapTo(HashSet()) { it.lowercase() }
        private var decoded = 0L

        /** The sounds made, by file name without ending. */
        val files = ArrayList<String>()

        private fun room() {
            check()
            if (dir.usableSpace < limits.reserve) throw NoSpace()
        }

        /** Adds the sound file [input]; false when it is no sound that can be used (nothing of it stays). */
        fun add(input: InputStream, label: String, folder: String?): Boolean {
            if (files.size >= limits.maxSounds) throw PackageTooLarge("more than ${limits.maxSounds} sounds")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("the folder can't be made")
            val src = File(dir, "source.tmp")
            try {
                if (!copy(input, src) || !isSound(src.inputStream().use { head(it) })) return false
                val name = unique(SoundFx.safe(label).trim('.', ' ').take(60).trim().ifBlank { "sound" }, names)
                val wav = File(dir, "$name.wav")
                try {
                    decode.decode(src, wav, ::room)
                    if (SoundFx.wavSeconds(wav) <= 0.0) throw IOException("no sound in it")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is NoSpace || outOfSpace(e)) throw NoSpace()
                    wav.delete()
                    // (without its name: the notes can be sent along with a report)
                    se.gendut.klipp.CrashReport.note("own sounds: a sound couldn't be decoded: ${e.message}")
                    return false
                }
                decoded += wav.length()
                if (decoded > limits.maxDecodedBytes) throw PackageTooLarge("the sounds are too large")
                File(dir, "$name.json").writeText(JSONObject().put("name", label).apply { if (folder != null) put("folder", folder) }.toString())
                names += name.lowercase()
                files += name
                return true
            } finally {
                src.delete()
            }
        }

        /** False when [input] is larger than a file may be. */
        private fun copy(input: InputStream, to: File): Boolean {
            val b = ByteArray(1 shl 16)
            var size = 0L
            to.outputStream().use { o ->
                while (size <= limits.maxFileBytes) {
                    val n = input.read(b)
                    if (n < 0) break
                    size += n
                    room()
                    o.write(b, 0, n)
                }
            }
            return size <= limits.maxFileBytes
        }

        /** Makes the folder a pack called [name]; its id. */
        fun publish(name: String): String {
            check()
            File(dir, META).writeText(JSONObject().put("name", name).put("created", System.currentTimeMillis()).toString())
            val id = PREFIX + UUID.randomUUID()
            if (!dir.renameTo(File(root, id))) throw IOException("the pack can't be saved")
            return id
        }

        /** Moves the sounds into [target], over nothing; how many went. */
        fun moveInto(target: File): Int {
            check()
            target.mkdirs()
            return files.count { f ->
                val wav = File(target, "$f.wav")
                val side = File(target, "$f.json")
                // (a rename would replace what is there)
                if (wav.exists() || side.exists() || !File(dir, side.name).renameTo(side)) false
                else File(dir, wav.name).renameTo(wav).also { if (!it) side.delete() }
            }
        }

        fun discard() { dir.deleteRecursively() }
    }

    // ---- names and formats

    private val DOS: Charset = runCatching { Charset.forName("IBM437") }.getOrDefault(Charsets.ISO_8859_1)

    /** The ending of the zip entry [name], lower-case; null for folders, hidden files and what macOS adds. */
    private fun extension(name: String): String? {
        val parts = name.replace('\\', '/').split('/')
        val file = parts.last()
        if (file.isEmpty() || file.startsWith(".") || "__MACOSX" in parts) return null
        return file.substringAfterLast('.', "").lowercase()
    }

    /** The name shown for the file [path]: without folders and ending. */
    private fun base(path: String): String {
        val file = path.replace('\\', '/').substringAfterLast('/')
        return clean(file.substringBeforeLast('.').ifBlank { file }).ifBlank { "Sound" }
    }

    /** Without control and direction characters, on one line and not endless. */
    private fun clean(s: String): String =
        s.replace(Regex("[\\p{Cc}\\p{Cf}]"), "").replace(Regex("\\s+"), " ").trim().take(80).trimEnd { it.isHighSurrogate() || it == ' ' }

    private fun head(input: InputStream): ByteArray {
        val b = ByteArray(12)
        var n = 0
        while (n < b.size) { val r = input.read(b, n, b.size - n); if (r < 0) break; n += r }
        return b.copyOf(n)
    }

    private fun ByteArray.has(at: Int, text: String) = size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

    private fun isZip(b: ByteArray) = b.has(0, "PK\u0003\u0004") || b.has(0, "PK\u0005\u0006")

    /** Whether a file starting with [b] is one of [FORMATS], whatever it is called. */
    private fun isSound(b: ByteArray): Boolean =
        (b.has(0, "RIFF") && b.has(8, "WAVE")) || b.has(0, "OggS") || b.has(0, "fLaC") || b.has(0, "ID3") || b.has(4, "ftyp") ||
            // (an MP3 or AAC frame)
            (b.size > 1 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0)

    // ---- decoding

    /** A sound's WAV at the most: its header's sizes hold it, and an hour and a half of 48 kHz stereo fits. */
    private const val MAX_WAV = 1L shl 30

    /**
     * The first audio track of [src] as 16-bit WAV, more than two channels folded to stereo. Unlike [SoundFx.decodeToWav],
     * which reads Klipp's own pack files, it takes 24-bit and float samples, and gives up on a decoder that stops answering.
     */
    private fun decodeOnDevice(context: Context, src: File, out: File, room: () -> Unit) {
        val ex = AudioExtractor.open(context, Uri.fromFile(src))
        var dec: MediaDecoder? = null
        try {
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw IOException("no audio track")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val raw = if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) PcmSamples.RawPassthrough(fmt) else null
            val codec = MediaDecoder.audio(mime).also { dec = it }
            codec.configure(fmt, null, null, 0)
            codec.start()
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var said: Int? = null
            fun maskOf(f: MediaFormat) = if (f.containsKey(MediaFormat.KEY_CHANNEL_MASK)) f.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0
            // (where the channels play: the decoder's word, else the file's – a 2.1's bass was folded in as a voice)
            val fromFile = maskOf(fmt)
            var mask = 0
            val info = MediaCodec.BufferInfo()
            val feed = CodecInput(codec)
            var inDone = false
            var idle = 0
            var bytes = 0L
            RandomAccessFile(out, "rw").use { file ->
                file.setLength(0)
                file.write(ByteArray(44))
                while (true) {
                    room()
                    if (!inDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(feed.buffer(i), 0)
                            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { val t = ex.sampleTime; raw?.queued(t, n); feed.queue(i, n, t, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { if (++idle >= 500) throw IOException("the decoder stopped"); continue }
                    idle = 0
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        val r = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val c = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        // (one WAV has one format)
                        if (bytes > 0 && (r != rate || c != channels)) throw IOException("the sound's format changes in the middle")
                        rate = r; channels = c
                        mask = maskOf(f)
                        said = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
                    }
                    if (o < 0) continue
                    if (info.size > 0) {
                        if (channels !in 1..8 || rate !in 4_000..384_000) throw IOException("$channels channels at $rate Hz")
                        val b = codec.getOutputBuffer(o) ?: throw IOException("the decoder gave no buffer")
                        b.limit(info.offset + info.size); b.position(info.offset)
                        val how = raw?.encodingOf(info.presentationTimeUs, info.size, channels, said)
                            ?: PcmSamples.Raw(said ?: AudioFormat.ENCODING_PCM_16BIT, ByteOrder.nativeOrder())
                        val pcm = if (channels <= 2 && how.encoding == AudioFormat.ENCODING_PCM_16BIT && how.order == ByteOrder.LITTLE_ENDIAN) ByteArray(info.size).also { b.get(it) }
                        else {
                            val s = PcmSamples.floats(b.order(how.order), info.size, how.encoding)
                            PcmSamples.to16(if (channels > 2) Downmix.toStereo(s, ChannelLayouts.resolve(channels, mask, ChannelLayouts.fromMask(fromFile, channels)), 0, s.size / channels) else s)
                        }
                        bytes += pcm.size
                        if (bytes > MAX_WAV) throw IOException("the sound is too long")
                        file.write(pcm)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                file.seek(0)
                file.write(SoundFx.wavHeader(bytes, rate, minOf(channels, 2)))
            }
        } finally {
            runCatching { dec?.stop() }
            runCatching { dec?.release() }
            ex.release()
        }
    }
}
