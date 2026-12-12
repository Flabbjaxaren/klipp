package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.inspector.MediaExtractorCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * On-device speech recognition: whisper.cpp (src/main/cpp) with NEON/dotprod on the Snapdragon's big cores.
 * No audio leaves the phone; the network is only used to download the model once.
 */
object Whisper {
    // (not loaded on a CPU without the instructions it is built for: SIGILL there, see CpuFeatures)
    private val loaded by lazy {
        if (!CpuFeatures.speech) { se.gendut.klipp.CrashReport.note("speech: this CPU lacks dotprod/fp16/atomics – unavailable"); return@lazy false }
        runCatching { System.loadLibrary("klipp_whisper") }.isSuccess
    }
    val available: Boolean get() = loaded

    /** Called from whisper.cpp with the percentage (0–100) of what is currently being transcribed. */
    fun interface Listener { fun onProgress(percent: Int) }

    /** [dtwHeads]: the model's alignment heads for DTW word times ([SpeechModel.dtw]), null = whisper's own times. */
    @JvmStatic external fun nativeInit(modelPath: String, dtwHeads: String?): Long
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeAbort(handle: Long)
    @JvmStatic external fun nativeTranscribe(
        handle: Long, pcm: FloatArray, language: String, threads: Int, maxLen: Int, prompt: String?, vadModel: String?,
        dtwStartMs: Int, dtwEndMs: Int, dtwStartCharMs: Int, dtwEndCharMs: Int, dtwRaw: Boolean, listener: Listener?,
    ): ByteArray?

    /**
     * Measuring a model's word-edge offsets (the developer bridge's speech_raw): word transcripts come out with each
     * word's raw DTW times and token lengths instead of its edges (see words_by_dtw in whisper_jni.cpp) – never a
     * transcript to use. Off unless turned on for a measurement; not kept between runs of the app.
     */
    @Volatile @JvmStatic var rawDtw = false
}

/**
 * Word times by DTW for a model: its alignment heads ("base", "small", "medium") and how far a word starts before
 * the DTW time of its first token / ends after that of its last: [startMs] and [endMs], and [startCharMs] and
 * [endCharMs] more for each character of that token (a token's DTW time lies inside its own sound: further from its
 * start the longer it is) – see words_by_dtw in whisper_jni.cpp.
 */
data class SpeechDtw(val heads: String, val startMs: Int, val endMs: Int, val startCharMs: Int = 0, val endCharMs: Int = 0)

/**
 * The speech models: KBLab's KB-Whisper (National Library of Sweden, trained on Swedish – clearly best for Swedish) and
 * OpenAI's Whisper (multilingual, and English-only variants). [language] = the model's fixed language, "" = any.
 * [tier]: 0 fast, 1 balanced, 2 best. The file name is the enum name (downloaded models keep their names).
 * [url] is pinned to a repository revision (Hugging Face /resolve/<commit>/), [sha256] is the file's hash there: a
 * download is kept only if it matches (models already on a phone are kept as they are – they were checked by size).
 * Licenses: KB-Whisper Apache-2.0, Whisper (OpenAI, ggml conversion) MIT – THIRD_PARTY.md.
 * [dtw]: word times for transcripts by DTW, with each model's offsets measured on speech with known word edges and
 * checked on separate recordings: KB-Whisper on Swedish (word edges a median ~40 ms off instead of ~180 ms); the
 * English-only models on English in several voices (whisper's own times were 150–700 ms off in the median and put the
 * last word before a pause a second or more late, so a text edit cut beside the word); the multilingual ones on
 * English, German and Spanish together. An offset has a part per character of the token at the word's edge: with one
 * offset whatever the token, a word's start came out about 300 ms before its first token's time in English (mostly one
 * token a word) and 200 ms in German and Spanish (words split into shorter tokens) – the mean of the three left each
 * 50–100 ms off; by the token's length the three share one line, and a word's start is a median 20–55 ms off in all of
 * them (was 55–110).
 */
enum class SpeechModel(val title: String, val url: String, val sha256: String, val bytes: Long, val language: String, val tier: Int, val dtw: SpeechDtw? = null) {
    SV_FAST("KB-Whisper base", "https://huggingface.co/KBLab/kb-whisper-base/resolve/1499d2d2f0c7ed545bd6f2eec85287cf8d8c8b38/ggml-model-q5_0.bin", "aead29b356bca8840e72a8dc2286e2d69e6702639751a1e60cb3c8eacefec546", 55_295_450, "sv", 0, SpeechDtw("base", 105, -10, 53, 41)),
    SV_BEST("KB-Whisper small", "https://huggingface.co/KBLab/kb-whisper-small/resolve/3564d61a42fc210ceaa55a22a96dd64478959c78/ggml-model-q5_0.bin", "6768836a51abc902e420c613153e6d418c90ea2774e913274d02ab23170225b7", 175_209_680, "sv", 1, SpeechDtw("small", 165, 5, 31, 40)),
    SV_LARGE("KB-Whisper medium", "https://huggingface.co/KBLab/kb-whisper-medium/resolve/0abe10b9d7f75d0902656e5c06c5c4d549604dc5/ggml-model-q5_0.bin", "7f8762e0ade9e0073674c0d5acae942a0b1ea98add9baa008ee89c94eaba43d0", 539_212_484, "sv", 2, SpeechDtw("medium", 175, -55, 70, 0)),
    MULTI_BASE("Whisper base", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-base-q5_1.bin", "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", 59_707_625, "", 0, SpeechDtw("base", 70, 105, 51, 0)),
    MULTI("Whisper small", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin", "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", 190_085_487, "", 1, SpeechDtw("small", 105, 40, 33, 25)),
    MULTI_TURBO("Whisper large-v3-turbo", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-large-v3-turbo-q5_0.bin", "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2", 574_041_195, "", 2, SpeechDtw("large-v3-turbo", 105, 50, 36, 20)),
    EN_BASE("Whisper base.en", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-base.en-q5_1.bin", "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f", 59_721_011, "en", 0, SpeechDtw("base.en", 60, 150, 26, 22)),
    EN_SMALL("Whisper small.en", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small.en-q5_1.bin", "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30", 190_098_681, "en", 1, SpeechDtw("small.en", 130, 30, 41, 15));

    /** "KB-Whisper small · 175 MB". */
    val detail: String get() = "$title · ${bytes / 1_000_000} MB"
    val fileName get() = "${name.lowercase()}.bin"
}

/**
 * What to listen for: a language ("auto" = whisper detects it, per 30 s window) and a quality tier. The model follows
 * from both – KB-Whisper for Swedish, the English-only models for English (best: large-v3-turbo), multilingual Whisper
 * for everything else. Saved in the app's preferences; the default language is the phone's, when Whisper knows it.
 */
object SpeechChoice {
    /** Languages offered first (Whisper's codes); any of Whisper's others can be set too. */
    val LANGUAGES = listOf("auto", "en", "sv", "da", "no", "fi", "de", "nl", "fr", "es", "it", "pt", "pl", "cs", "ru", "uk", "tr", "ar", "fa", "hi", "ja", "ko", "zh")

    fun model(language: String, tier: Int): SpeechModel {
        val t = tier.coerceIn(0, 2)
        return when (language) {
            "sv" -> listOf(SpeechModel.SV_FAST, SpeechModel.SV_BEST, SpeechModel.SV_LARGE)[t]
            "en" -> listOf(SpeechModel.EN_BASE, SpeechModel.EN_SMALL, SpeechModel.MULTI_TURBO)[t]
            else -> listOf(SpeechModel.MULTI_BASE, SpeechModel.MULTI, SpeechModel.MULTI_TURBO)[t]
        }
    }

    /** The language whisper is told: the model's own (KB, .en) or the chosen one. */
    fun whisperLanguage(model: SpeechModel, language: String): String = model.language.ifEmpty { language }

    /** The phone's language when Whisper has it ("nb"/"nn" are Norwegian, "no"), otherwise automatic. */
    fun defaultLanguage(): String {
        val l = java.util.Locale.getDefault().language.let { if (it == "nb" || it == "nn") "no" else it }
        return if (l in LANGUAGES) l else "auto"
    }

    fun language(c: Context): String = c.getSharedPreferences("klipp", Context.MODE_PRIVATE).getString("speechLang", null) ?: defaultLanguage()
    fun tier(c: Context): Int = c.getSharedPreferences("klipp", Context.MODE_PRIVATE).getInt("speechTier", 1)
    fun save(c: Context, language: String, tier: Int) {
        c.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().putString("speechLang", language).putInt("speechTier", tier).apply()
    }

    /** The language's name in the app's language ("Svenska", "English" …). */
    fun label(language: String): String =
        if (language == "auto") Str.t(R.string.transcribe_language_auto)
        else java.util.Locale.forLanguageTag(language).getDisplayLanguage(java.util.Locale.getDefault()).replaceFirstChar { it.titlecase() }
}

object SpeechModels {
    private fun dir(c: Context) = File(c.filesDir, "speech").apply { mkdirs() }

    /**
     * The voice activity model (Silero VAD, MIT, 885 kB), shipped in the app's assets and copied out once – whisper.cpp
     * needs a file path. Null if it can't be copied (then speech recognition runs without VAD).
     */
    fun vad(c: Context): String? = runCatching {
        val f = File(dir(c), VAD_FILE)
        if (f.length() != VAD_BYTES) {
            val tmp = File(dir(c), "$VAD_FILE.part")
            c.assets.open(VAD_FILE).use { i -> tmp.outputStream().use { i.copyTo(it) } }
            if (tmp.length() != VAD_BYTES || !tmp.renameTo(f)) error("vad copy")
        }
        f.absolutePath
    }.getOrNull()

    private const val VAD_FILE = "silero-vad-v6.2.0.bin"
    private const val VAD_BYTES = 885_098L
    fun file(c: Context, m: SpeechModel) = File(dir(c), m.fileName)
    fun ready(c: Context, m: SpeechModel) = file(c, m).let { it.isFile && it.length() == m.bytes }

    /** Downloads the model (resumes an interrupted download; a whole one is checked and saved – [Download]). [onProgress] 0..1. */
    suspend fun download(c: Context, m: SpeechModel, onProgress: (Float) -> Unit) {
        if (ready(c, m)) return
        Download(m.url, m.sha256, m.bytes, file(c, m)).run { have -> onProgress((have.toDouble() / m.bytes).toFloat().coerceIn(0f, 1f)) }
    }

    /** The file's SHA-256 as lowercase hex. */
    fun sha256(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val buf = ByteArray(1 shl 16)
            var n: Int
            while (i.read(buf).also { n = it } >= 0) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun delete(c: Context, m: SpeechModel) { file(c, m).delete(); File(file(c, m).path + ".part").delete() }
}

/** Audio from a file as 16 kHz mono (what whisper wants). Same extractors and time base as playback; placed by time ([TimePlacer]). */
object SpeechAudio {
    const val RATE = 16_000

    /**
     * [from]–[to] seconds in the file. The decoder is the hardware/system one; mixed down to mono (the channels [picks]
     * of the file's first audio stream – a clip's own, AudioChannels.Pick; empty: all) and resampled to [target] Hz.
     */
    suspend fun decode(context: Context, uri: Uri, from: Double, to: Double, target: Int = RATE, picks: List<Int> = emptyList(),
                       layout: ChannelLayout? = null): FloatArray = withContext(Dispatchers.Default) {
        val ex = MediaExtractorCompat(androidx.media3.extractor.DefaultExtractorsFactory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try {
            ex.setDataSource(uri, 0)
            // (no sound: no speech – nothing to wait for)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return@withContext FloatArray(0)
            // the file's timing verdict (cancellable): it decides the time base; one that can't be had stops here
            val byTime = byTime(context, uri)
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            val out = FloatArrayBuilder(((to - from).coerceAtLeast(0.0) * target).toInt() + target)
            try {
                codec.configure(fmt, null, null, 0)
                codec.start()
                ex.seekTo((from * 1e6).toLong().coerceAtLeast(0), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                var rate = runCatching { fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(48_000)
                var channels = runCatching { fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2)
                var mask = runCatching { fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK) }.getOrDefault(0)
                // (the decoder's output encoding: 16-bit unless it says otherwise – F103: 24- and 32-bit were read as 16)
                var encoding = runCatching { fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull() ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                if (PcmSamples.bytesPer(encoding) == null) encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
                val rs = Resampler(target)
                // by its times where the player plays it by them (a file whose timing is off plays from its stand-in); a
                // file in time – or whose timing is uncertain, as the preview plays it – by its sample count, and is
                // read so. The verdict is waited for (never guessed from a missing one): [byTime]
                val placer = TimePlacer(from, to, byTime = byTime)
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!inputDone) {
                        val i = codec.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            val buf = codec.getInputBuffer(i)!!
                            val n = ex.readSampleData(buf, 0)
                            val st = ex.sampleTime
                            if (n < 0 || st > ((to + 0.1) * 1e6).toLong()) {
                                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(i, 0, n, st, 0)
                                ex.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = runCatching { f.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(rate)
                        channels = runCatching { f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(channels)
                        mask = runCatching { f.getInteger(MediaFormat.KEY_CHANNEL_MASK) }.getOrDefault(0)
                        encoding = runCatching { f.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull() ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                    } else if (o >= 0) {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0) {
                            val b = codec.getOutputBuffer(o)!!.order(java.nio.ByteOrder.nativeOrder())
                            b.position(info.offset); b.limit(info.offset + info.size)
                            val per = PcmSamples.bytesPer(encoding) ?: throw java.io.IOException("PCM encoding $encoding isn't supported")
                            val usable = info.size / (channels * per) * channels * per
                            // (more than two channels: folded by where they play – the user's layout, the decoder's mask, the file's)
                            val lay = when { picks.size > 2 -> layout; picks.isEmpty() && channels > 2 -> ChannelLayouts.resolve(channels, mask, layout); else -> null }
                            val mono = PcmSamples.mono(PcmSamples.floats(b, usable, encoding), channels, picks, lay)
                            placer.block(info.presentationTimeUs / 1e6, rate, mono) { v -> rs.push(v, rate, out) }
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (eos) break
                    }
                }
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
            out.toArray()
        } finally {
            ex.release()
        }
    }

    /**
     * Puts the decoded blocks of [from]–[to] where their times say (F92; [byTime], for a file the player plays from its
     * time-placed stand-in – one in time plays by its sample count, and is read one block after another), as the
     * stand-in does (PcmBlocks): a
     * block that starts later than what was pushed so far is preceded by silence – the stream's late start, a gap in it –
     * and one that starts earlier has its frames already covered dropped (an overlap). Within [PcmBlocks.SLACK_US] after
     * the first block it follows straight on (times rounded to the ms). The samples used to be pushed one after another,
     * so every word after a gap – or in a stream that starts late – was placed that much too early (captions, text-based
     * cuts and beat markers on such a file missed the sound the player now plays in time).
     */
    internal class TimePlacer(private val from: Double, private val to: Double, private val byTime: Boolean = true) {
        /** Samples pushed so far, at the blocks' rate: the time reached is [from] + pushed / rate. */
        private var pushed = 0L
        private var following = false

        /** Block [mono] (one value per frame) whose first frame is at [t0] seconds, [rate] frames a second. */
        fun block(t0: Double, rate: Int, mono: FloatArray, push: (Float) -> Unit) {
            // the first frame not before [from]
            val k0 = maxOf(0, Math.ceil((from - t0) * rate - 1e-9).toInt())
            if (k0 >= mono.size || t0 + k0.toDouble() / rate >= to) return
            val dev = if (byTime) Math.round((t0 + k0.toDouble() / rate - from) * rate) - pushed else 0L
            val slack = if (following) maxOf(1L, rate * PcmBlocks.SLACK_US / 1_000_000L) else 1L
            var skip = 0L
            if (dev > slack) { repeat(dev.toInt()) { push(0f) }; pushed += dev } else if (dev < -slack) skip = -dev
            for (k in (k0 + skip).toInt() until mono.size) {
                if (t0 + k.toDouble() / rate >= to) break
                push(mono[k]); pushed++
            }
            following = true
        }
    }

    /**
     * Whether [uri]'s sound is read by its times (the player plays it from its time-placed stand-in) or block after
     * block (as the player plays a file in time, or one whose timing is uncertain): the verdict is waited for,
     * cancellably – a verdict not there yet used to mean "by count", the wrong time base for a file found off its time
     * a moment later. A file that can't be checked throws (its sound can't be read either).
     */
    internal suspend fun byTime(context: Context, uri: Uri): Boolean = when (AudioStreams.awaitTiming(context, uri)) {
        AudioStreams.Timing.IRREGULAR -> true
        AudioStreams.Timing.FAILED -> throw java.io.IOException(Str.t(R.string.audio_timing_unreadable))
        else -> false
    }

    /** Resampling (to 16 kHz for speech): the mean over each output sample's interval (low-pass and decimation in one). */
    private class Resampler(private val target: Int) {
        private var acc = 0f
        private var n = 0
        private var pos = 0.0
        fun push(v: Float, rate: Int, out: FloatArrayBuilder) {
            acc += v; n++
            pos += target.toDouble() / rate
            while (pos >= 1.0) {
                out.add(if (n > 0) acc / n else v)
                acc = 0f; n = 0
                pos -= 1.0
            }
        }
    }

    class FloatArrayBuilder(cap: Int) {
        private var a = FloatArray(cap.coerceAtLeast(1024))
        var size = 0; private set
        fun add(v: Float) {
            if (size == a.size) a = a.copyOf(a.size * 2)
            a[size++] = v
        }
        fun toArray() = a.copyOf(size)
    }
}

/** One line in the result: timeline seconds and the text. */
data class SpeechLine(val start: Double, val end: Double, val text: String)

/**
 * A sound of a media item that a transcript is made of and stored for: the item, the audio [stream] and the [channels]
 * of it that a clip plays (empty = the stream as clips play it by default) – as the engine tells transcripts apart
 * (A15-F27): two clips of one camera file that play its two microphones speak their own words.
 */
data class SpeechSource(val item: Long, val stream: Int = 0, val channels: List<Int> = emptyList()) {
    companion object {
        /** The sound clip [c] plays. */
        fun of(c: ClipSnap) = SpeechSource(c.item, c.audioStream, c.sourceChannels)
    }
}

/** From whisper to captions (pure logic, testable). */
object SpeechText {
    /** Known "hallucinations" in silence (Whisper learned them from subtitled films) and pure sound annotations. */
    private val junk = Regex("(?i)(textning\\.nu|svensktextning|undertext(er|ning)? (av|från)|www\\.|^\\W*$|^[\\[(][^\\])]*[\\])]$)")

    /** JSON from whisper (ms within the chunk) → lines on the timeline. [map] maps source seconds → the timeline. */
    fun parse(json: String, srcOffset: Double, map: (Double) -> Double): List<SpeechLine> {
        val a = JSONArray(json)
        val out = ArrayList<SpeechLine>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val text = o.optString("text").trim().replace(Regex("\\s+"), " ")
            if (text.isEmpty() || junk.containsMatchIn(text)) continue
            val s = map(srcOffset + o.optLong("t0") / 1000.0)
            val e = map(srcOffset + o.optLong("t1") / 1000.0)
            if (e - s < 0.05) continue
            out += SpeechLine(s, e, text)
        }
        return out
    }

    /** Word segments from whisper (max_len 1) → words with media seconds; hallucinated junk and empty tokens dropped. */
    fun words(json: String, srcOffset: Double): List<SpeechLine> {
        val a = JSONArray(json)
        val out = ArrayList<SpeechLine>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val text = o.optString("text").trim()
            if (text.isEmpty()) continue
            val s = srcOffset + o.optLong("t0") / 1000.0
            val e = srcOffset + o.optLong("t1") / 1000.0
            // punctuation on its own belongs to the word before it
            if (text.none { it.isLetterOrDigit() }) { if (out.isNotEmpty()) out[out.lastIndex] = out.last().let { it.copy(text = it.text + text, end = maxOf(it.end, e)) }; continue }
            if (junk.containsMatchIn(text)) continue
            out += SpeechLine(s, maxOf(e, s), text)
        }
        return out
    }

    /**
     * How auto captions are laid out and timed – Swedish subtitling practice (the subtitlers' guidelines, "Riktlinjer för
     * undertextning i Sverige", 2020): see [group] and [tidy].
     */
    data class Plan(
        /** Blocks of one or two lines, [lineChars] each (TV practice); false: one line of [lineChars] (the social style). */
        val twoLines: Boolean = false,
        /** The longest line, in characters. */
        val lineChars: Int = 42,
        /** The longest a block's speech may run, in seconds. */
        val maxLen: Double = 6.0,
        /** The project's frame rate: the gap between blocks and the gaps too short to leave are counted in frames. */
        val fps: Double = 25.0,
        /** Picture changes (timeline seconds; the timeline's end too): a block leaves with the picture, not just before or after it. */
        val cuts: List<Double> = emptyList(),
        /** Where one clip's sound gives way to the next one's (timeline seconds): a sentence may end there unmarked. */
        val joins: List<Double> = emptyList(),
        /** The spoken language ("sv", "en" …; "" not known): Swedish writes the numbers 2–12 as words. */
        val language: String = "",
    ) {
        companion object {
            /** TV practice: two lines of 37 characters (26 in a portrait picture), up to 7 s of speech a block. */
            fun tv(fps: Double, cuts: List<Double>, joins: List<Double>, portrait: Boolean) =
                Plan(twoLines = true, lineChars = if (portrait) 26 else 37, maxLen = 7.0, fps = fps, cuts = cuts, joins = joins)
            /** One line of 42 characters a block (a portrait picture wraps it in two, the upper line the shorter). */
            fun oneLine(fps: Double, cuts: List<Double>, joins: List<Double>) = Plan(fps = fps, cuts = cuts, joins = joins)
        }
    }

    /** The shortest a block is ever on screen: the next one comes in later rather than flash this one by. */
    private const val MIN_SHOWN = 0.7
    /** The shortest a block is on screen when there is room – 1.5–2 s in the guidelines. */
    private const val MIN_READ = 1.5
    /** Reading speed: a full line of 42 characters 3 s, two full lines 5–6 s. */
    private const val READ_CPS = 14.0
    /** The longest a block stays beyond its speech (7–8 s in the guidelines). */
    private const val MAX_SHOWN = 7.0
    /** How long a block stays after its speech has ended ("a few frames – or up to a couple of seconds"). */
    private const val LINGER = 0.4
    /** A block whose speech begins this soon after a picture change comes in with the picture. */
    private const val SNAP_IN = 0.5

    /**
     * Blocks on screen ([lines]: their speech, in timeline seconds; a block may be two lines): sorted, 2–4 frames apart,
     * on screen long enough to be read – at least 1.5 s and 14 characters a second when there is room, a moment after
     * the speech, at most 7 s beyond it, and never under 0.7 s (the next block comes in that much later, unless that
     * would leave it less than its own 0.7 s). A gap shorter than 20 frames – to the next block or to a picture change
     * – is closed: it reads as flicker. A block leaves with the picture when the picture changes just after it or
     * while it lingers, and comes in with the picture when its speech begins just after the change.
     */
    fun tidy(lines: List<SpeechLine>, plan: Plan = Plan()): List<SpeechLine> {
        val frame = 1.0 / plan.fps.coerceIn(10.0, 120.0)
        val gap = 3 * frame
        val short = 20 * frame
        val cuts = plan.cuts.filter { it > 0.0 }.sorted()
        val s = lines.sortedBy { it.start }.toMutableList()
        // speech that begins just after a picture change: the block comes in with the picture (the one before has left)
        for (i in s.indices) {
            val l = s[i]
            val c = cuts.lastOrNull { it <= l.start && l.start - it <= SNAP_IN } ?: continue
            if ((s.getOrNull(i - 1)?.end ?: Double.NEGATIVE_INFINITY) <= c - gap) s[i] = l.copy(start = c)
        }
        for (i in s.indices) {
            val l = s[i]
            val spoken = l.end
            val after = s.getOrNull(i + 1)
            var next = after?.start ?: Double.MAX_VALUE
            if (after != null && next - gap - l.start < MIN_SHOWN) {
                val later = minOf(l.start + MIN_SHOWN + gap, after.end - MIN_SHOWN)
                if (later > next) { next = later; s[i + 1] = after.copy(start = later) }
            }
            // (the next block too close for a gap: this one ends where it begins rather than not at all)
            val limit = if (next - gap > l.start + 0.05) next - gap else next
            val read = maxOf(MIN_READ, l.text.count { it != '\n' } / READ_CPS)
            var end = maxOf(spoken + LINGER, l.start + read).coerceAtMost(maxOf(spoken, l.start + MAX_SHOWN))
            // the picture changes while it lingers after the speech: it leaves with the picture
            cuts.firstOrNull { it >= spoken && it < end && it - l.start >= MIN_SHOWN }?.let { end = it }
            val cutSoon = cuts.firstOrNull { it >= end && it - end < short && it <= limit }
            end = when {
                // the picture changes just after it: it stays until then
                cutSoon != null -> cutSoon
                // a short gap to the next block closes
                limit - end < short -> limit
                else -> end
            }
            end = minOf(end, limit)
            if (end - l.start < MIN_SHOWN) end = minOf(l.start + MIN_SHOWN, limit)
            s[i] = l.copy(end = end)
        }
        return s.filter { it.end - it.start >= 0.05 }
    }

    private val fillers = setOf("eh", "ehm", "öh", "öhm", "äh", "ähm", "hm", "hmm", "mm", "mmm", "uh", "um", "uhm")
    private fun bare(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
    /** Abbreviations whose full stop doesn't end the sentence. */
    private val abbreviations = setOf("t.ex.", "bl.a.", "m.m.", "osv.", "o.s.v.", "etc.", "dvs.", "d.v.s.", "ca.", "s.k.", "f.d.", "p.g.a.",
        "pga.", "inkl.", "exkl.", "jfr.", "resp.", "kl.", "nr.", "st.", "e.g.", "i.e.", "mr.", "mrs.", "ms.", "dr.", "vs.", "approx.")
    private fun endsSentence(s: String) = s.isNotEmpty() && s.last() in ".?!…" && s.lowercase().trimStart('(', '"', '\'', '–', '-') !in abbreviations

    /**
     * Words for captions: sounds like "eh" and a word said twice in a row are left out (only from the captions – the
     * transcript and the audio keep them). A filler that ended a sentence hands its full stop to the word before it, and
     * one that began a sentence hands its capital to the word after it ("Um, today we …" → "Today we …").
     */
    fun clean(words: List<SpeechLine>): List<SpeechLine> {
        val out = ArrayList<SpeechLine>()
        var capital = false
        for (word in words.sortedBy { it.start }) {
            val prev = out.lastOrNull()
            if (bare(word.text) in fillers) {
                if (prev != null && endsSentence(word.text) && !endsSentence(prev.text)) out[out.lastIndex] = prev.copy(text = prev.text.trimEnd(',') + word.text.last())
                else if (!endsSentence(word.text) && (prev == null || endsSentence(prev.text)) && word.text.first().isUpperCase()) capital = true
                continue
            }
            val w = if (capital) word.copy(text = word.text.replaceFirstChar { it.uppercase() }) else word
            capital = false
            // "Jag jag gick" → "Jag gick": the first one's capital and start, the later one's punctuation
            if (prev != null && prev.text.none { it in ".?!…" } && bare(prev.text) == bare(w.text) && bare(w.text).none { it.isDigit() } && w.start - prev.end < 0.7) {
                out[out.lastIndex] = w.copy(start = prev.start, text = prev.text.first() + w.text.drop(1))
                continue
            }
            out += w
        }
        return out
    }

    private val articles = setOf("en", "ett", "den", "det", "de", "denna", "detta", "dessa", "min", "mitt", "mina", "din", "ditt", "dina", "sin", "sitt", "sina", "vår", "vårt", "våra", "er", "ert", "era", "hans", "hennes", "deras", "alla", "några", "the", "a", "an", "my", "your", "our", "their")
    private val prepositions = setOf("på", "i", "av", "för", "till", "med", "om", "från", "under", "över", "vid", "hos", "mot", "utan", "genom", "efter", "före", "mellan", "bakom", "framför", "of", "to", "in", "on", "at", "with", "from")
    private val conjunctions = setOf("och", "men", "eller", "att", "som", "så", "eftersom", "när", "medan", "fast", "innan", "tills", "and", "but", "or", "that", "because", "when")
    private val auxiliaries = setOf("har", "hade", "ska", "skulle", "kan", "kunde", "vill", "ville", "måste", "får", "fick", "är", "var", "blir", "blev", "is", "are", "was", "were", "have", "has", "will", "can")
    private val subjects = setOf("jag", "du", "han", "hon", "vi", "ni", "man", "i", "you", "he", "she", "we", "they")
    private val staysWithVerb = setOf("inte", "aldrig", "också", "bara", "mig", "dig", "sig", "oss", "not", "never")
    /** Small words a recognizer capitalizes where its own pieces begin (after a pause) – inside a sentence they are lower case. ("I" isn't one: English keeps it.) */
    private val lowerInside = (articles + prepositions + conjunctions + auxiliaries + subjects + staysWithVerb + setOf("då", "sedan", "sen", "här", "där", "nu", "ju", "väl")) - setOf("i")

    /** A pause this long ends a sentence the recognizer left open, when the next word begins with a capital. */
    private const val END_PAUSE = 1.2
    /** A pause this long ends it whatever comes after. */
    private const val SURE_PAUSE = 2.0
    /** A pause this long after a short reply ("Ja,") ends it. */
    private const val REPLY_PAUSE = 0.7
    /** Words that begin a new sentence after a pause as often as they go on with the one before. */
    private val openers = setOf("men", "och", "eller", "så", "sen", "sedan", "då", "but", "and", "so", "then")
    /** Replies that are sentences on their own. */
    private val replies = setOf("ja", "nej", "jo", "nä", "japp", "nja", "okej", "ok", "visst", "absolut", "precis", "exakt", "yes", "no", "okay", "sure", "right")

    private val swedishNumbers = listOf("noll", "ett", "två", "tre", "fyra", "fem", "sex", "sju", "åtta", "nio", "tio", "elva", "tolv")
    /** Words after which a number stays in digits: a time, a page, a number of something. */
    private val numberBefore = setOf("kl", "klockan", "sidan", "sida", "nummer", "nr", "kapitel", "avsnitt", "del", "version", "rum", "buss", "linje",
        "spår", "plats", "steg", "punkt", "säsong", "grad", "nivå")
    /** Units after which a number stays in digits. */
    private val numberUnits = setOf("procent", "kr", "kronor", "km", "kg", "cm", "mm", "m", "g", "mb", "gb", "grader", "tum", "dl", "cl", "ml", "l", "mil", "timmar", "min", "sek", "x")
    /**
     * [word] with a number from 2 to 12 written out, as Swedish has it in running text ("10 år" → "tio år"); not after a
     * time or a page ("kl. 10"), before a unit ("10 kr", "10 %") or beside another number ("10 12"). 0 and 1 stay ("en"
     * or "ett" depends on the word after).
     */
    private fun swedishNumber(word: String, before: String?, after: String?): String {
        val m = Regex("^(\\d{1,2})([,.?!…;:]?)$").matchEntire(word) ?: return word
        val n = m.groupValues[1].toInt()
        if (n !in 2..12) return word
        val b = before?.let(::bare); val a = after?.let(::bare)
        if (b in numberBefore || a in numberUnits || after?.startsWith("%") == true || b?.all { it.isDigit() } == true && b.isNotEmpty() ||
            a?.all { it.isDigit() } == true && a.isNotEmpty() || before?.endsWith(":") == true) return word
        return swedishNumbers[n] + m.groupValues[2]
    }

    /**
     * Sentence ends and capitals, as written Swedish has them (the recognizer hears in pieces, and its capitals and full
     * stops follow the pieces): a word after a sentence end gets a capital; a small word ("och", "det", "innan") with a
     * capital inside a sentence gets a small letter; a sentence left open gets its full stop at the end of the speech,
     * before a pause of 2 s, and before a pause of 1.2 s or a join between two clips' sound ([joins]) when the next word
     * begins with a capital and isn't one of the small words. The recognizer often hears a sentence end as a comma: a
     * comma before a pause of 1.2 s and "men", "och", "eller" … ("värre, | men nu" → "värre. Men nu"), and a short reply
     * before a pause ("Ja, | absolut." → "Ja. Absolut."), end the sentence. "..." is written "…"; in Swedish ([language]
     * "sv") the numbers 2–12 are words ("10 år" → "tio år"), not with a unit, a time or a number of something ("10 %",
     * "kl. 10", "sidan 10").
     */
    fun sentences(words: List<SpeechLine>, joins: List<Double> = emptyList(), language: String = ""): List<SpeechLine> {
        val sorted = words.sortedBy { it.start }.map { it.copy(text = it.text.replace("...", "…")) }
        val w = (if (language == "sv") sorted.mapIndexed { i, x -> x.copy(text = swedishNumber(x.text, sorted.getOrNull(i - 1)?.text, sorted.getOrNull(i + 1)?.text)) } else sorted).toMutableList()
        // (a small word – not one in capitals throughout, as an acronym is)
        fun small(s: String) = bare(s) in lowerInside && (s.count { it.isLetter() } == 1 || !s.filter { it.isLetter() }.all { it.isUpperCase() })
        for (i in w.indices) {
            val cur = w[i]
            val prev = w.getOrNull(i - 1)
            val next = w.getOrNull(i + 1)
            // the start of a sentence: a capital; inside one, a small word's capital goes
            val text = when {
                prev == null || endsSentence(prev.text) && !prev.text.endsWith("…") -> cur.text.replaceFirstChar { it.uppercase() }
                cur.text.first().isUpperCase() && small(cur.text) && !endsSentence(prev.text) -> cur.text.replaceFirstChar { it.lowercase() }
                else -> cur.text
            }
            w[i] = cur.copy(text = text)
            if (endsSentence(text) || text.last() in ":;") continue
            val pause = if (next == null) Double.MAX_VALUE else next.start - cur.end
            val joined = next != null && joins.any { it > cur.start && it <= next.start + 1e-6 }
            val capital = next != null && next.text.first().isUpperCase() && !small(next.text)
            // a comma the recognizer put where the speaker stopped, before a word that begins a new sentence as often as not
            val comma = next != null && text.endsWith(",") && pause >= END_PAUSE && bare(next.text) in openers
            // "Ja, … absolut": a reply on its own
            val reply = next != null && bare(text) in replies && (prev == null || endsSentence(prev.text)) && pause >= REPLY_PAUSE
            if (next == null || pause >= SURE_PAUSE || capital && (pause >= END_PAUSE || joined) || comma || reply) w[i] = cur.copy(text = text.trimEnd(',', ';', '–', '-') + ".")
        }
        return w
    }

    /** A number holds on to what it counts ("två | personer"). */
    private val numberWords = setOf("två", "tre", "fyra", "fem", "sex", "sju", "åtta", "nio", "tio", "elva", "tolv", "tjugo", "hundra", "tusen",
        "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "twenty", "hundred", "thousand")
    /** A question word leads its clause ("hur | man textar"). */
    private val questionWords = setOf("hur", "vad", "vem", "vilken", "vilket", "vilka", "varför", "vart", "how", "what", "who", "which", "why")

    /** What it costs to end a line between [a] and [b] (words of the same sentence). */
    internal fun breakCost(a: String, b: String): Double {
        if (a.last() in ",;:") return 0.0
        val x = bare(a); val y = bare(b)
        // (a pronoun holds on to its verb – "jag | tycker" – not to a conjunction: "Här sitter jag | och spelar …")
        val tied = x in articles || x in prepositions || x in conjunctions || x in auxiliaries || x in subjects && y !in conjunctions || y in staysWithVerb ||
            (x.isNotEmpty() && x.all { it.isDigit() }) || x in numberWords || x in questionWords || (a.first().isUpperCase() && b.first().isUpperCase())
        return when {
            tied -> 20.0
            // a verb and its subject after it: "använder | man", "säger | hon" (not Swedish "i", a preposition)
            y in subjects && y != "i" -> 6.0
            y in conjunctions -> 1.0
            y in prepositions -> 2.0
            else -> 4.0
        }
    }

    /** Words (longer than they can have been spoken: whisper counts the silence before a line into its first word) cut to a plausible length. */
    private fun plausible(w: SpeechLine) = 0.35 + 0.1 * w.text.count { it.isLetterOrDigit() }

    /**
     * A clip's words (media seconds, from its item's transcript) on the timeline: those whose middle lies in the part of
     * the source the clip plays, in timeline seconds (cut at the clip's edges). A reversed clip gets none.
     */
    fun onTimeline(words: List<SpeechLine>, start: Double, sourceIn: Double, duration: Double, speed: Double, reverse: Boolean = false): List<SpeechLine> {
        if (reverse) return emptyList()
        val sp = kotlin.math.abs(speed).coerceAtLeast(1e-3)
        val srcEnd = sourceIn + duration * sp
        fun map(m: Double) = (start + (m - sourceIn) / sp).coerceIn(start, start + duration)
        return words.filter { (it.start + it.end) / 2 in sourceIn..<srcEnd }.map { it.copy(start = map(it.start), end = map(it.end)) }
    }

    /** A pause shorter than this between two blocks of one sentence is no pause: they are joined by dashes, not dots. */
    private const val RUN_ON = 0.5

    /**
     * Words (timeline seconds) → caption blocks (their speech times; two lines are "\n" apart). A sentence end and a
     * pause longer than [maxGap] always end a block. A sentence too long for one block ([Plan.lineChars] – one line, or
     * two in [Plan.twoLines]; [Plan.maxLen] s) is divided where it costs least: at punctuation, before a conjunction or
     * preposition – not between words that belong together ("en | bil", "har | gjort", "jag | tycker") – and without
     * fragments too short or too fast to read; two lines break the same way, the upper one the shorter when it can be. A
     * sentence that goes on in the next block ends with a dash and the next one begins with one ("grottan–" "–innan"),
     * or three dots each across a pause ("inte…" "…om").
     */
    fun group(words: List<SpeechLine>, plan: Plan = Plan(), maxGap: Double = 0.7): List<SpeechLine> {
        val sorted = words.sortedBy { it.start }
        val out = ArrayList<SpeechLine>()
        var from = 0
        for (i in sorted.indices) {
            val next = sorted.getOrNull(i + 1)
            if (next != null && !endsSentence(sorted[i].text) && next.start - sorted[i].end <= maxGap) continue
            divide(sorted, from, i + 1, plan, out)
            from = i + 1
        }
        // a sentence that goes on in the next block: dashes, or dots across a pause
        for (i in 0 until out.size - 1) {
            val a = out[i]; val b = out[i + 1]
            val last = a.text.substringAfterLast(' ').substringAfterLast('\n')
            if (endsSentence(last) && !last.endsWith("…")) continue
            val dots = last.endsWith("…") || b.start - a.end >= RUN_ON
            out[i] = a.copy(text = if (last.endsWith("…")) a.text else a.text.trimEnd(',', ';') + if (dots) "…" else "–")
            out[i + 1] = b.copy(text = (if (dots) "…" else "–") + b.text)
        }
        return out
    }

    /**
     * The cheapest place to break [w] ([a] until [b]) into two lines of at most [max] characters: (cost, index of the
     * lower line's first word), null if no break fits. Grammatical units are kept together; the upper line is the shorter.
     */
    private fun twoLines(w: List<SpeechLine>, a: Int, b: Int, max: Int): Pair<Double, Int>? {
        var best: Pair<Double, Int>? = null
        for (k in a + 1 until b) {
            val up = (a until k).sumOf { w[it].text.length + 1 } - 1
            val down = (k until b).sumOf { w[it].text.length + 1 } - 1
            if (up > max || down > max) continue
            // (and of two good places, the one that makes the lines more alike)
            val c = breakCost(w[k - 1].text, w[k].text) + (if (up > down) 1.0 + (up - down) / 8.0 else 0.0) + kotlin.math.abs(up - down) / 40.0
            if (best == null || c < best.first) best = c to k
        }
        return best
    }

    /** The cheapest division of the sentence [from] until [to] into blocks (dynamic programming over the block ends). */
    private fun divide(w: List<SpeechLine>, from: Int, to: Int, plan: Plan, out: MutableList<SpeechLine>) {
        val n = to - from
        val best = DoubleArray(n + 1) { Double.MAX_VALUE }
        val prev = IntArray(n + 1) { -1 }
        // (a two-line block's lower line: its first word, by the block's end and start)
        val lineAt = HashMap<Long, Int>()
        best[0] = 0.0
        val L = plan.lineChars
        for (a in 0 until n) {
            if (best[a] == Double.MAX_VALUE) continue
            var chars = -1
            for (b in a + 1..n) {
                chars += w[from + b - 1].text.length + 1
                val dur = w[from + b - 1].end - w[from + a].start
                // (a single word always fits; in two-line blocks a new block costs more than a new line – the eye has to find it)
                var c = if (plan.twoLines) 3.0 else 1.0
                var at = -1
                if (b > a + 1) {
                    if (dur > plan.maxLen || chars > (if (plan.twoLines) 2 * L + 1 else L)) break
                    if (plan.twoLines && chars > L) {
                        val t = twoLines(w, from + a, from + b, L) ?: continue
                        c += 0.5 * t.first; at = t.second
                    }
                }
                // (a block ends at a clause rather than in the middle of one: in two-line blocks that weighs double)
                if (b < n) c += (if (plan.twoLines) 2.0 else 1.0) * breakCost(w[from + b - 1].text, w[from + b].text)
                if (n > b - a) {
                    if (b - a == 1) c += 6.0 else if (chars < 12) c += 3.0
                }
                val rate = chars / dur.coerceAtLeast(0.2)
                if (rate > 17.0) c += (rate - 17.0) * 0.5
                if (best[a] + c < best[b]) { best[b] = best[a] + c; prev[b] = a; lineAt[b.toLong() * 100_000 + a] = at }
            }
        }
        val ends = ArrayList<Int>()
        var e = n
        while (e > 0) { ends += e; e = prev[e] }
        var a = 0
        for (b in ends.reversed()) {
            val first = w[from + a]; val last = w[from + b - 1]
            val before = w.getOrNull(from + a - 1); val after = w.getOrNull(from + b)
            val start = if (before == null || first.start - before.end >= 0.3) maxOf(first.start, first.end - plausible(first)) else first.start
            val end = if (after == null || after.start - last.end >= 0.3) minOf(last.end, last.start + plausible(last)) else last.end
            val k = lineAt[b.toLong() * 100_000 + a] ?: -1
            val text = if (k > 0) w.subList(from + a, k).joinToString(" ") { it.text } + "\n" + w.subList(k, from + b).joinToString(" ") { it.text }
                else w.subList(from + a, from + b).joinToString(" ") { it.text }
            out += SpeechLine(start, end, text)
            a = b
        }
    }

    fun srt(lines: List<SpeechLine>): String = buildString {
        fun tc(t: Double): String {
            val ms = (t.coerceAtLeast(0.0) * 1000).roundToInt()
            return "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
        }
        lines.forEachIndexed { i, l -> append(i + 1).append('\n').append(tc(l.start)).append(" --> ").append(tc(l.end)).append('\n').append(l.text).append("\n\n") }
    }
}

/**
 * Auto captions for an audio track: downloads the model if needed, decodes each clip's audio and
 * transcribes it on the phone. One job at a time; keeps going even if you switch modes in the app.
 */
object AutoCaptions {
    var progress by mutableStateOf<Float?>(null)
        private set
    var phase by mutableStateOf("")
        private set
    var message by mutableStateOf<String?>(null)
    private val scope = MainScope()
    @Volatile private var handle = 0L
    /** Running (read by the UI – e.g. animations pause so the phone can put everything into speech recognition). */
    var running by mutableStateOf(false)
        private set
    private var job: Job? = null
    /** The job running is a model download (not a transcription of some clip). */
    var downloading by mutableStateOf(false)
        private set

    /** Downloads the model (a separate step, so you see the size before anything is downloaded). */
    fun download(context: Context, model: SpeechModel) {
        if (running) return
        message = null
        progress = 0f
        phase = Str.t(R.string.transcribe_downloading, model.bytes / 1_000_000)
        running = true
        downloading = true
        job = scope.launch {
            try {
                SpeechModels.download(context, model) { p -> scope.launch { progress = p } }
                message = Str.t(R.string.transcribe_downloaded)
                modelRevision++
            } catch (e: CancellationException) {
                message = Str.t(R.string.transcribe_canceled)
                throw e
            } catch (e: Throwable) {
                message = Str.t(R.string.transcribe_download_failed, Str.netError(e))
            } finally {
                progress = null
                phase = ""
                running = false
                downloading = false
            }
        }
    }

    /** Whether a word transcript in [language] with [model] also wants the word-edge model, still missing. */
    fun needsAligner(context: Context, model: SpeechModel, language: String): Boolean =
        SpeechChoice.whisperLanguage(model, language) == WordAligner.LANGUAGE && WordAligner.enabled(context) && !WordAligner.ready(context)

    /** What [downloadForWords] fetches: the speech model, plus the word-edge model when it is switched on and missing. */
    fun downloadBytes(context: Context, model: SpeechModel, language: String): Long =
        model.bytes + if (needsAligner(context, model, language)) WordAligner.BYTES else 0L

    /** Everything a word transcript needs, in one go: the speech model, then the word-edge model when it is wanted. */
    fun downloadForWords(context: Context, model: SpeechModel, language: String) {
        if (running) return
        val aligner = needsAligner(context, model, language)
        if (!aligner) { download(context, model); return }
        if (SpeechModels.ready(context, model)) { downloadAligner(context); return }
        message = null
        progress = 0f
        val total = model.bytes + WordAligner.BYTES
        phase = Str.t(R.string.transcribe_downloading, total / 1_000_000)
        running = true
        downloading = true
        job = scope.launch {
            try {
                SpeechModels.download(context, model) { p -> scope.launch { progress = p * model.bytes / total } }
                WordAligner.download(context) { p -> scope.launch { progress = (model.bytes + p * WordAligner.BYTES) / total } }
                message = Str.t(R.string.transcribe_downloaded)
                modelRevision++
            } catch (e: CancellationException) {
                message = Str.t(R.string.transcribe_canceled)
                throw e
            } catch (e: Throwable) {
                message = Str.t(R.string.transcribe_download_failed, Str.netError(e))
            } finally {
                progress = null
                phase = ""
                running = false
                downloading = false
            }
        }
    }

    /** Downloads the word-edge model ([WordAligner], Swedish). */
    fun downloadAligner(context: Context) {
        if (running) return
        message = null
        progress = 0f
        phase = Str.t(R.string.transcribe_downloading, WordAligner.BYTES / 1_000_000)
        running = true
        downloading = true
        job = scope.launch {
            try {
                WordAligner.download(context) { p -> scope.launch { progress = p } }
                message = Str.t(R.string.transcribe_downloaded)
                modelRevision++
            } catch (e: CancellationException) {
                message = Str.t(R.string.transcribe_canceled)
                throw e
            } catch (e: Throwable) {
                message = Str.t(R.string.transcribe_download_failed, Str.netError(e))
            } finally {
                progress = null
                phase = ""
                running = false
                downloading = false
            }
        }
    }

    /** Increments when a model has been downloaded or deleted (the UI re-reads which ones exist). */
    var modelRevision by mutableStateOf(0)
        private set

    /**
     * Captions for the clips on audio track [track] (index into the sequence's audio tracks), made from the same word
     * transcript as text-based editing: files already transcribed are not listened to again (then it takes a moment and
     * needs no model); the others are transcribed first – and then are ready for text-based editing too.
     */
    fun start(context: Context, controller: ProjectController, model: SpeechModel, language: String, track: Int) {
        if (running) return
        val q = controller.snapshot.sequence ?: run { message = Str.t(R.string.transcribe_no_sequence); return }
        val trackId = q.audio.getOrNull(track)?.id
        val clips = captionable(q.audio.getOrNull(track)?.clips.orEmpty())
        if (clips.isEmpty()) { message = Str.t(R.string.transcribe_no_audio, track + 1); return }
        // (the project load the clips are of: the captions and transcripts are stored only in it)
        val epoch = controller.projectEpoch
        captions(context, clips, object : CaptionProject {
            override fun sameLoad() = controller.projectEpoch == epoch
            override fun clips() = controller.snapshot.sequence?.audio?.firstOrNull { it.id == trackId }?.clips.orEmpty()
            override suspend fun words(sound: SpeechSource) = controller.mediaWords(sound.item, sound)
            override suspend fun import(srt: File) = controller.importCaptionFile(srt, Str.t(R.string.transcribe_track_name), epoch)
            override fun plan() = planOf(context, controller.snapshot).copy(language = language)
            override suspend fun transcribe(run: Run, sounds: List<SpeechSource>, then: suspend () -> String): String {
                if (!Whisper.available) return Str.t(R.string.transcribe_unavailable)
                val sources = sourcesFor(controller, sounds, trackId)
                return run.speech(context, model, language, words = true) { recognize ->
                    transcribeWords(context, controller, model, language, sources, epoch, recognize)
                    then()
                }
            }
        })
    }

    /** Auto captions as Swedish TV has them – blocks of one or two lines – rather than one line a block (the choice is kept). */
    fun twoLines(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(TWO_LINES, false)
    fun setTwoLines(context: Context, on: Boolean) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(TWO_LINES, on).apply()
    private const val PREFS = "captions"
    private const val TWO_LINES = "twoLines"

    /**
     * The captions' plan for the project as it is ([s]): its frame rate, its picture changes – where a media clip on a
     * shown video track begins or ends, and the timeline's end – its shape (a portrait picture has shorter lines) and the
     * chosen layout ([twoLines]).
     */
    internal fun planOf(context: Context, s: Snapshot): SpeechText.Plan {
        val q = s.sequence ?: return SpeechText.Plan()
        val fps = s.fps.takeIf { it > 0.0 } ?: 25.0
        val cuts = (q.video.filter { it.enabled }.flatMap { t -> t.clips.filter { it.enabled && it.item > 0 }.flatMap { listOf(it.start, it.start + it.duration) } } + q.duration)
            .filter { it > 1e-6 }.map { kotlin.math.round(it * 1000) / 1000 }.distinct().sorted()
        return if (twoLines(context)) SpeechText.Plan.tv(fps, cuts, emptyList(), portrait = q.height > q.width) else SpeechText.Plan.oneLine(fps, cuts, emptyList())
    }

    /** What a captions run asks of the project its clips are in (a seam: the tests give their own). */
    internal interface CaptionProject {
        /** Still the project load the clips are of (another project opened: nothing read or made is kept). */
        fun sameLoad(): Boolean
        /** The track's clips as they are now (null: as asked). */
        fun clips(): List<ClipSnap>? = null
        /** A sound's stored word transcript – what a clip playing it reads (empty: none yet). */
        suspend fun words(sound: SpeechSource): List<SpeechLine>
        /** The captions file imported as the auto captions track; false = not kept (another project load). */
        suspend fun import(srt: File): Boolean
        /** How the captions are laid out and timed (the picture's changes and frame rate, one or two lines). */
        fun plan(): SpeechText.Plan = SpeechText.Plan()
        /** Transcribes [sounds] (stored in the project), then [then] (the captions) – inside the caller's job; its message. */
        suspend fun transcribe(run: Run, sounds: List<SpeechSource>, then: suspend () -> String): String
    }

    /**
     * The captions run for [clips]: ONE job, registered as [job] (Cancel and leaving the project reach it) and [running]
     * from the tap to its very end – the lookup of the transcripts already there, any recognition of the missing ones,
     * the captions file and its import. (The lookup ran as a job of its own nobody could cancel, and with every transcript
     * already there the captions were imported after Cancel; [running] went false before the import, so a second tap
     * started a second run.)
     */
    internal fun captions(context: Context, clips: List<ClipSnap>, project: CaptionProject) {
        if (running) return
        message = null
        val asked = captionable(clips)
        launchRun {
            // (by sound: two clips of one camera file playing its two microphones have their own words)
            val known = asked.map { SpeechSource.of(it) }.distinct().associateWith { project.words(it) }
            // (another project was opened while they were read: what was read is that project's)
            if (!project.sameLoad()) throw NotKept()
            val missing = known.filterValues { it.isEmpty() }.keys.toList()
            // the words are placed by the clips as they are when the captions are made – one moved, trimmed, sped up or
            // turned off while it was listened to gets them where it plays now (the alpha.15 review's F09: the clips as
            // they were at the tap; recognition can take minutes, and editing goes on meanwhile)
            fun now() = project.clips()?.let { captionable(it) } ?: asked
            if (missing.isEmpty()) captionsFrom(context, now(), known, this, project.plan(), project::import)
            else project.transcribe(this, missing) { captionsFrom(context, now(), known + missing.associateWith { project.words(it) }, this, project.plan(), project::import) }
        }
    }

    /**
     * The clips whose speech is captioned: on, long enough, of a media item – in timeline order. (A turned-off clip's
     * speech was captioned and exported; the transcript's own choice already left it out – the alpha.15 review's F26.)
     */
    private fun captionable(clips: List<ClipSnap>) = clips.filter { it.enabled && it.duration > 0.2 && it.item > 0 }.sortedBy { it.start }

    /**
     * A sound of a media item to transcribe as it was when the job was asked for: its file and length, and what its clips
     * play – the stream and channels ([layout]: the file whose streams the clip counts, if not [uri]). Its transcript is
     * stored for that sound ([sound]): each clip reads the transcript of the sound it plays.
     */
    private class Source(val item: Long, val uri: android.net.Uri?, val duration: Double,
                         val layout: android.net.Uri? = null, val stream: Int = 0, val channels: List<Int> = emptyList()) {
        val sound get() = SpeechSource(item, stream, channels)
    }

    /**
     * The sounds an item's transcripts are made of: what its clips play – the clips on [track] (auto captions of that
     * track), else those that are on, else any; one per sound (stream, channels). A camera file whose two microphones
     * are on A1 and A2 gets two transcripts (the alpha.15 review's F05: the file's first stream was listened to, all of
     * it; F27: the clips of one file shared one transcript, whatever they played). No clip: the item as the source view
     * plays it.
     */
    internal fun speechSoundsOf(q: SequenceSnap?, item: Long, track: Long? = null): List<SpeechSource> {
        val all = q?.audio.orEmpty().flatMap { t -> t.clips.filter { it.item == item }.map { t.id to it } }
        val picked = all.filter { it.first == track && it.second.enabled }.ifEmpty { all.filter { it.second.enabled } }.ifEmpty { all }
        return picked.map { SpeechSource.of(it.second) }.distinct().ifEmpty { listOf(SpeechSource(item)) }
    }

    /** The items' sounds to transcribe ([speechSoundsOf]). */
    private fun sourcesOf(controller: ProjectController, items: List<Long>, track: Long? = null): List<Source> =
        sourcesFor(controller, items.flatMap { speechSoundsOf(controller.snapshot.sequence, it, track) }, track)

    /**
     * The sounds' files, lengths and layouts, read when the job is asked for (not as each is reached: by then another
     * project could be open, whose items have the same numbers).
     */
    private fun sourcesFor(controller: ProjectController, sounds: List<SpeechSource>, track: Long? = null): List<Source> {
        val q = controller.snapshot.sequence
        return sounds.distinct().map { s ->
            // (a clip that plays it, for the file whose streams it counts)
            val c = q?.audio.orEmpty().sortedBy { if (it.id == track) 0 else 1 }.flatMap { it.clips }.firstOrNull { it.item == s.item && SpeechSource.of(it) == s }
            Source(s.item, controller.uriOf(s.item), controller.snapshot.media.firstOrNull { it.id == s.item }?.duration ?: 0.0,
                c?.layoutItem?.let { controller.uriOf(it) }, s.stream, s.channels)
        }
    }

    /**
     * What [src]'s clip plays ([AudioChannels.played]); a stream's stand-in still being made is asked for and waited on
     * (at most five minutes). null: not to be had.
     */
    private suspend fun pickOf(context: Context, src: Source, s: Snapshot, uriOf: (Long) -> android.net.Uri?): AudioChannels.Pick? {
        val file = src.uri ?: return null
        fun now() = AudioChannels.played(file, src.layout ?: file, src.stream, src.channels)
        now()?.let { return it }
        AudioStreams.ensure(context, s, uriOf)
        repeat(600) { kotlinx.coroutines.delay(500); now()?.let { return it } }
        se.gendut.klipp.CrashReport.note("transcribe: no sound for item ${src.item} stream ${src.stream}")
        return null
    }

    /** A result could not be stored: the project or the item changed while the job ran (see [se.gendut.klipp.AnalysisGuard]). */
    private class NotKept : Exception()

    /** The clips' words on the timeline, grouped into lines, imported as the auto captions track (replacing the last one). */
    private suspend fun captionsFrom(context: Context, clips: List<ClipSnap>, words: Map<SpeechSource, List<SpeechLine>>, run: Run, plan: SpeechText.Plan,
                                     import: suspend (File) -> Boolean): String {
        val onTimeline = clips.flatMap { c -> SpeechText.onTimeline(words[SpeechSource.of(c)].orEmpty(), c.start, c.sourceIn, c.duration, c.speed, c.reverse) }
        // (where one clip's sound gives way to the next one's: a sentence cut there may end unmarked)
        val p = plan.copy(joins = clips.drop(1).map { it.start })
        val lines = SpeechText.tidy(SpeechText.group(SpeechText.sentences(SpeechText.clean(onTimeline), p.joins, p.language), p), p)
        if (lines.isEmpty()) return Str.t(R.string.transcribe_no_speech)
        val f = File(File(context.cacheDir, "captions").apply { mkdirs() }, "auto_${System.currentTimeMillis()}.srt")
        withContext(Dispatchers.IO) { f.writeText(SpeechText.srt(lines)) }
        // (called off meanwhile: no captions track)
        currentCoroutineContext().ensureActive()
        // Once begun, the import runs whole: it is several engine steps (the last run's captions deleted, the new ones
        // imported, the snapshot read again), and a Cancel between them left the old captions deleted, no new track and
        // a stale snapshot. A project switch is still turned away by the import's own epoch check.
        val done = Str.p(R.plurals.transcribe_done, lines.size, lines.size, run.seconds())
        withContext(NonCancellable) {
            if (!import(f)) throw NotKept()
            // (made: a Cancel that came during the import doesn't say "Canceled")
            run.kept = done
        }
        return done
    }

    /**
     * A word-level transcript of every media item on the audio tracks (text-based editing): each file's audio, word by
     * word, stored in the project with media times (the engine maps them to the timeline and follows every edit).
     */
    fun transcript(context: Context, controller: ProjectController, model: SpeechModel, language: String) {
        if (running) return
        // every sound the clips play: a file's two microphones on two tracks get a transcript each
        val sounds = controller.speechSounds()
        if (sounds.isEmpty()) { message = Str.t(R.string.transcribe_no_speech_clips); return }
        transcriptOf(context, controller, model, language, sounds.map { it.item }.distinct(), sounds)
    }

    /** The media item being transcribed by [transcriptOf] (the source monitor shows the progress for its clip). */
    var item by mutableStateOf<Long?>(null)
        private set

    /**
     * A word-level transcript of the given media items (the source monitor: one clip from the media library) – of each
     * sound their clips play ([sounds]; null: [speechSoundsOf] each item).
     */
    fun transcriptOf(context: Context, controller: ProjectController, model: SpeechModel, language: String, items: List<Long>, sounds: List<SpeechSource>? = null) {
        if (running || items.isEmpty()) return
        item = items.singleOrNull()
        val epoch = controller.projectEpoch
        val sources = if (sounds != null) sourcesFor(controller, sounds) else sourcesOf(controller, items)
        launchJob(context, model, language, words = true) { recognize ->
            val count = transcribeWords(context, controller, model, language, sources, epoch, recognize)
            if (count == 0) Str.t(R.string.transcribe_no_speech) else Str.p(R.plurals.transcribe_words_done, count, count, seconds())
        }
    }

    /**
     * Word transcripts of [items], each stored in the project (no speech: an earlier one is removed). Returns the word
     * count. Stored only in the project load [epoch], for an item still playing the same file – otherwise the job ends
     * there ([NotKept]).
     */
    private suspend fun transcribeWords(context: Context, controller: ProjectController, model: SpeechModel, language: String, items: List<Source>, epoch: Long,
                                        recognize: suspend (FloatArray, Int, (Int) -> Unit) -> String): Int {
        val total = items.sumOf { it.duration }.coerceAtLeast(1e-3)
        var done = 0.0
        var count = 0
        // exact word edges (Swedish): the CTC model is loaded once for the job, on first use
        val lang = SpeechChoice.whisperLanguage(model, language)
        val align = lang == WordAligner.LANGUAGE && WordAligner.enabled(context) && WordAligner.ready(context)
        var aligner: WordAligner.Session? = null
        try {
        // (the snapshot and files the job was asked for, to make a stream's stand-in)
        val asked = controller.snapshot
        val askedUris = items.associate { it.item to it.uri }
        // (and the generation of each file's content: words heard in a file replaced meanwhile aren't stored – F08)
        val askedGens = items.associate { it.item to controller.sourceGenOf(it.item) }
        for ((i, src) in items.withIndex()) {
            val item = src.item
            val uri = src.uri ?: continue
            val pick = pickOf(context, src, asked) { askedUris[it] ?: controller.uriOf(it) } ?: continue
            val len = src.duration
            val words = ArrayList<SpeechLine>()
            var a = 0.0
            while (a < len - 0.2) {
                currentCoroutineContext().ensureActive()
                val b = minOf(len, a + 300.0)
                phase = Str.t(R.string.transcribe_listening, i + 1, items.size)
                val pcm = SpeechAudio.decode(context, pick.uri, a, b, picks = pick.picks, layout = pick.layout)
                if (pcm.size > SpeechAudio.RATE / 4) {
                    val base = done
                    val part = b - a
                    // one word per segment (max_len 1 with word splitting), with token timestamps
                    val json = recognize(pcm, 1) { pct -> progress = ((base + part * pct / 100.0) / total).toFloat().coerceIn(0f, 1f) }
                    val heard = SpeechText.words(json, a)
                    if (align && heard.isNotEmpty()) {
                        phase = Str.t(R.string.transcribe_aligning, i + 1, items.size)
                        val s = aligner ?: withContext(Dispatchers.IO) { WordAligner.Session(context) }.also { aligner = it }
                        val t0 = System.nanoTime()
                        // (times relative to the decoded piece, then back to media seconds)
                        val exact = runCatching { WordAligner.align(s, pcm, heard.map { it.copy(start = it.start - a, end = it.end - a) }) }
                            .onFailure { if (it is CancellationException) throw it; se.gendut.klipp.CrashReport.note("align: ${it.message}") }.getOrNull()
                        se.gendut.klipp.CrashReport.note("align: %.1f s for %.1f s of audio".format(java.util.Locale.ROOT, (System.nanoTime() - t0) / 1e9, part))
                        words += exact?.map { it.copy(start = it.start + a, end = it.end + a) } ?: heard
                    } else words += heard
                }
                done += b - a
                progress = (done / total).toFloat().coerceIn(0f, 1f)
                a = b
            }
            // no speech found: an earlier transcript of the item (another language, model) must not stay behind
            // (stored for the sound it was heard in: the clips that play it read it)
            val stored = if (words.isNotEmpty()) controller.setTranscript(item, SpeechChoice.whisperLanguage(model, language).takeIf { it != "auto" } ?: "", words, epoch, uri, src.sound, askedGens[item])
                else controller.deleteTranscript(item, epoch, uri, src.sound, askedGens[item])
            if (!stored) throw NotKept()
            count += words.size
        }
        } finally {
            aligner?.let { withContext(NonCancellable + Dispatchers.IO) { it.close() } }
        }
        return count
    }

    /** The job's start time (for "… in 12 s"). */
    internal class Run(val t0: Long = System.nanoTime()) {
        fun seconds() = (System.nanoTime() - t0) / 1e9
        /** The result's message once it is stored for good (shown even when a call-off came while it was stored). */
        @Volatile var kept: String? = null
    }

    /**
     * One speech job: the model is loaded (on the CPU) and freed afterwards. [work] gets a recognizer (pcm, max segment
     * length, progress → JSON) and returns the message to show. [words]: a word transcript (word times by DTW).
     */
    private fun launchJob(context: Context, model: SpeechModel, language: String, words: Boolean, work: suspend Run.(recognize: suspend (FloatArray, Int, (Int) -> Unit) -> String) -> String) {
        if (!Whisper.available) { message = Str.t(R.string.transcribe_unavailable); item = null; return }
        message = null
        progress = 0f
        launchRun { speech(context, model, language, words, work) }
    }

    /**
     * The one job of a transcript or captions run: [running] and [job] from here until its finally; [work] returns the
     * message to show (a call-off, a result not kept or an error give theirs).
     */
    private fun launchRun(work: suspend Run.() -> String) {
        running = true
        job = scope.launch {
            val run = Run()
            try {
                message = run.work()
            } catch (e: CancellationException) {
                message = run.kept ?: Str.t(if (left === coroutineContext.job) R.string.analysis_left_project else R.string.transcribe_canceled)
                throw e
            } catch (e: NotKept) {
                message = Str.t(R.string.analysis_not_kept)
            } catch (e: Throwable) {
                message = Str.t(R.string.transcribe_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                se.gendut.klipp.CrashReport.note("speech: finished after %.1f s".format(java.util.Locale.ROOT, run.seconds()))
                progress = null
                phase = ""
                running = false
                item = null
            }
        }
    }

    /** The model loaded (on the CPU) for [work] and freed afterwards – inside the calling job. */
    private suspend fun Run.speech(context: Context, model: SpeechModel, language: String, words: Boolean,
                                   work: suspend Run.(recognize: suspend (FloatArray, Int, (Int) -> Unit) -> String) -> String): String {
        if (!SpeechModels.ready(context, model)) error("the model is not downloaded")
        progress = 0f
        phase = Str.t(R.string.transcribe_starting)
        val path = SpeechModels.file(context, model).absolutePath
        val lang = SpeechChoice.whisperLanguage(model, language)
        val vad = withContext(Dispatchers.IO) { SpeechModels.vad(context) }
        // DTW word times only for word transcripts (captions don't need them, and DTW turns flash attention off)
        val dtw = model.dtw.takeIf { words }
        se.gendut.klipp.CrashReport.note("speech: start ${model.name}, language=$lang, vad=${vad != null}, dtw=${dtw != null}")
        val threads = (Runtime.getRuntime().availableProcessors() / 2 + 1).coerceIn(2, 6)
        // (the model is freed also when the job is called off while it loads – see NativeHandle)
        return NativeHandle.use(
            init = { Whisper.nativeInit(path, dtw?.heads) },
            free = { h ->
                // first remove it from [handle] (under the lock) – then no abort can reach the memory being freed
                synchronized(handleLock) { if (handle == h) handle = 0L }
                Whisper.nativeFree(h)
            },
        ) { h ->
            if (h == 0L) error("the model could not be loaded")
            synchronized(handleLock) { handle = h }
            work { pcm, maxLen, onPct ->
                val out = withContext(Dispatchers.Default) {
                    Whisper.nativeTranscribe(h, pcm, lang, threads, maxLen, null, vad, dtw?.startMs ?: 0, dtw?.endMs ?: 0, dtw?.startCharMs ?: 0, dtw?.endCharMs ?: 0,
                        dtw != null && Whisper.rawDtw) { pct -> scope.launch { onPct(pct) } }
                }
                out?.toString(Charsets.UTF_8) ?: run { currentCoroutineContext().ensureActive(); error("speech recognition failed") }
            }
        }
    }

    /** Guards [handle]: abort and free must never interleave (otherwise writes into freed memory). */
    private val handleLock = Any()

    fun cancel() {
        synchronized(handleLock) { handle.takeIf { it != 0L }?.let { Whisper.nativeAbort(it) } }
        job?.cancel()
    }

    /** The speech job stopped by [leave] (its message says why). */
    private var left: Job? = null

    /**
     * The project is being left: a transcript or captions being made for it stop (they would not be stored – see
     * [ProjectController.projectEpoch]). A model download goes on: it belongs to no project.
     */
    fun leave() {
        if (downloading) return
        message = null
        if (running) { left = job; cancel() }
    }
}

/**
 * A native handle (a loaded speech model) that is freed exactly once – also when the job is called off while it is
 * being made. The handle came back from the background thread after the call-off, the job dropped the result, and the
 * model (55–575 MB) stayed in memory for as long as the app ran.
 */
internal object NativeHandle {
    suspend fun <T> use(init: () -> Long, free: (Long) -> Unit, block: suspend (Long) -> T): T {
        val slot = java.util.concurrent.atomic.AtomicLong(0L)
        try {
            // (set inside the background call: kept even when the job's resumption is dropped)
            withContext(Dispatchers.IO) { slot.set(init()) }
            return block(slot.get())
        } finally {
            val h = slot.getAndSet(0L)
            if (h != 0L) withContext(NonCancellable + Dispatchers.IO) { free(h) }
        }
    }
}
