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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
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
    @JvmStatic external fun nativeConvert(source: String, target: String, recipe: ByteArray, progress: Listener): Boolean
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeAbort(handle: Long)
    @JvmStatic external fun nativeTranscribe(
        handle: Long, pcm: FloatArray, language: String, threads: Int, maxLen: Int, prompt: String?, vadModel: String?,
        dtwStartMs: Int, dtwEndMs: Int, dtwStartCharMs: Int, dtwEndCharMs: Int, dtwRaw: Boolean, listener: Listener?,
    ): ByteArray?
    /** The second listen to a short piece, word by word with probabilities ([SpeechRetry.parse]); null = failed or aborted. */
    @JvmStatic external fun nativeRetry(
        handle: Long, pcm: FloatArray, language: String, threads: Int, vadModel: String, threshold: Float,
        dtwStartMs: Int, dtwEndMs: Int, dtwStartCharMs: Int, dtwEndCharMs: Int,
    ): ByteArray?
    /** The voice probability of each [SpeechRetry.FRAME] samples; null = failed or aborted. */
    @JvmStatic external fun nativeSpeechProbs(handle: Long, pcm: FloatArray, vadModel: String, threads: Int): FloatArray?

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
enum class SpeechModel(val title: String, val url: String, val sha256: String, val bytes: Long, val language: String, val tier: Int, val dtw: SpeechDtw? = null, val pack: SubtitlePack? = null) {
    SV_FAST("KB-Whisper base", "https://huggingface.co/KBLab/kb-whisper-base/resolve/1499d2d2f0c7ed545bd6f2eec85287cf8d8c8b38/ggml-model-q5_0.bin", "aead29b356bca8840e72a8dc2286e2d69e6702639751a1e60cb3c8eacefec546", 55_295_450, "sv", 0, SpeechDtw("base", 105, -10, 53, 41)),
    SV_BEST("KB-Whisper small", "https://huggingface.co/KBLab/kb-whisper-small/resolve/3564d61a42fc210ceaa55a22a96dd64478959c78/ggml-model-q5_0.bin", "6768836a51abc902e420c613153e6d418c90ea2774e913274d02ab23170225b7", 175_209_680, "sv", 1, SpeechDtw("small", 165, 5, 31, 40)),
    SV_LARGE("KB-Whisper medium", "https://huggingface.co/KBLab/kb-whisper-medium/resolve/0abe10b9d7f75d0902656e5c06c5c4d549604dc5/ggml-model-q5_0.bin", "7f8762e0ade9e0073674c0d5acae942a0b1ea98add9baa008ee89c94eaba43d0", 539_212_484, "sv", 2, SpeechDtw("medium", 175, -55, 70, 0)),
    SV_SUB_BASE("KB-Whisper base Subtitle", "https://huggingface.co/KBLab/kb-whisper-base/resolve/7a57b541ccf4aebef73ecfdc064ef4b5cab3b02e/model.safetensors", "7aa69a8cd7c8f46513aaf8f73a732f0914d0a0fd004fa9581665315c4dfefff2", 198_325_672, "sv", 0,
        pack = SubtitlePack("base", 55_295_450, "5499d9c807168491a42983f34624ceabc4f85ec5b2ab55136990315c377cff2f")),
    SV_SUB_SMALL("KB-Whisper small Subtitle", "https://huggingface.co/KBLab/kb-whisper-small/resolve/8d49820338edb72829d1c44fa70a2ba94a4a20fa/model.safetensors", "1bc6e9b8a0b42dba65026354cf6247e4b5dbe6a1a3a663d7f0a0d1f5ef3a3ae7", 563_189_936, "sv", 1,
        dtw = SpeechDtw("small", 165, 5, 31, 40), pack = SubtitlePack("small", 175_209_680, "cb639c0309ada3a3d83c335e65d26f1fc52935f24d75d468d95ea2f5fd475140")),
    MULTI_BASE("Whisper base", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-base-q5_1.bin", "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", 59_707_625, "", 0, SpeechDtw("base", 70, 105, 51, 0)),
    MULTI("Whisper small", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin", "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", 190_085_487, "", 1, SpeechDtw("small", 105, 40, 33, 25)),
    MULTI_TURBO("Whisper large-v3-turbo", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-large-v3-turbo-q5_0.bin", "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2", 574_041_195, "", 2, SpeechDtw("large-v3-turbo", 105, 50, 36, 20)),
    EN_BASE("Whisper base.en", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-base.en-q5_1.bin", "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f", 59_721_011, "en", 0, SpeechDtw("base.en", 60, 150, 26, 22)),
    EN_SMALL("Whisper small.en", "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small.en-q5_1.bin", "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30", 190_098_681, "en", 1, SpeechDtw("small.en", 130, 30, 41, 15));

    /** "KB-Whisper small · 175 MB". */
    val detail: String get() = "$title · ${bytes / 1_000_000} MB"
    val condensed get() = pack != null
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

    /** Text editing never selects a subtitle checkpoint. Large is held back until device validation. */
    fun captionModel(language: String, tier: Int, condensed: Boolean): SpeechModel =
        if (language != "sv" || !condensed) model(language, tier)
        else if (tier == 0) SpeechModel.SV_SUB_BASE else SpeechModel.SV_SUB_SMALL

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
    fun ready(c: Context, m: SpeechModel) = file(c, m).let { it.isFile && it.length() == (m.pack?.installedBytes ?: m.bytes) }

    /** Downloads the model (resumes an interrupted download; a whole one is checked and saved – [Download]). [onProgress] 0..1. */
    suspend fun download(c: Context, m: SpeechModel, onProgress: (Float) -> Unit) {
        if (ready(c, m)) return
        m.pack?.let { return it.install(c, m, file(c, m), onProgress) }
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

    fun delete(c: Context, m: SpeechModel) {
        val f = file(c, m)
        for (suffix in listOf("", ".part", ".source", ".source.part", ".converting")) File(f.path + suffix).delete()
    }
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
        val ex = MediaExtractorCompat(se.gendut.klipp.engine.PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try {
            ex.setDataSource(uri, 0)
            // (no sound: no speech – nothing to wait for)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return@withContext FloatArray(0)
            // the file's timing verdict (cancellable): it decides the time base; one that can't be had stops here
            val byTime = byTime(context, uri)
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val out = FloatArrayBuilder()
            val codec = MediaDecoder.audio(fmt.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(fmt, null, null, 0)
                codec.start()
                val feed = CodecInput(codec)
                ex.seekTo((from * 1e6).toLong().coerceAtLeast(0), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                var rate = runCatching { fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(48_000)
                var channels = runCatching { fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(2)
                var mask = runCatching { fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK) }.getOrDefault(0)
                // (the decoder's output encoding: 16-bit unless it says otherwise – F103: 24- and 32-bit were read as 16)
                var encoding = runCatching { fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull() ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                if (PcmSamples.bytesPer(encoding) == null) encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
                // (uncompressed: in the file's own encoding whatever the decoder says – a 24-bit WAV said to be 16 on a OnePlus
                // 7 Pro was noise to the model: "no speech found", where the same words in 16 bits were written down)
                val raw = if (fmt.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) PcmSamples.RawPassthrough(fmt) else null
                var said: Int? = null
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
                            val n = ex.readSampleData(feed.buffer(i), 0)
                            val st = ex.sampleTime
                            if (n < 0 || st > ((to + 0.1) * 1e6).toLong()) {
                                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                raw?.queued(st, n)
                                feed.queue(i, n, st, 0)
                                ex.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = runCatching { f.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(rate)
                        val previousChannels = channels
                        channels = runCatching { f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(channels)
                        mask = runCatching { f.getInteger(MediaFormat.KEY_CHANNEL_MASK) }
                            .getOrDefault(if (channels == previousChannels) mask else 0)
                        said = runCatching { f.getInteger(MediaFormat.KEY_PCM_ENCODING) }.getOrNull()
                        encoding = said ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                    } else if (o >= 0) {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0) {
                            // A decoder may correct the input format before the first block. Never feed an invalid
                            // rate to the resampler (a zero rate would keep emitting samples indefinitely).
                            if (rate <= 0 || channels <= 0 || channels > Int.MAX_VALUE / 4)
                                throw java.io.IOException("Invalid PCM format: $rate Hz, $channels channels")
                            val how = raw?.encodingOf(info.presentationTimeUs, info.size, channels, said) ?: PcmSamples.Raw(encoding, java.nio.ByteOrder.nativeOrder())
                            val b = codec.getOutputBuffer(o)!!.order(how.order)
                            b.position(info.offset); b.limit(info.offset + info.size)
                            val per = PcmSamples.bytesPer(how.encoding) ?: throw java.io.IOException("PCM encoding ${how.encoding} isn't supported")
                            val usable = info.size / (channels * per) * channels * per
                            // (more than two channels: folded by where they play – the user's layout, the decoder's mask, the file's)
                            val lay = when { picks.size > 2 -> layout; picks.isEmpty() && channels > 2 -> ChannelLayouts.resolve(channels, mask, layout); else -> null }
                            val mono = PcmSamples.mono(PcmSamples.floats(b, usable, how.encoding), channels, picks, lay)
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

    /** Grow only with decoded samples. A requested end time need not be the end of the file. */
    private const val PAGE_SAMPLES = 256 * 1024

    class FloatArrayBuilder(cap: Int = 32 * 1024) {
        private val full = ArrayList<FloatArray>()
        private var page = FloatArray(cap.coerceIn(1024, PAGE_SAMPLES))
        private var used = 0
        var size = 0; private set

        fun add(v: Float) {
            if (used == page.size) {
                val next = FloatArray(PAGE_SAMPLES)
                full.add(page)
                page = next
                used = 0
            }
            page[used++] = v
            size++
        }

        fun toArray(): FloatArray {
            val out = FloatArray(size)
            var at = 0
            for (p in full) {
                p.copyInto(out, at)
                at += p.size
            }
            page.copyInto(out, at, 0, used)
            return out
        }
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

    internal fun isJunk(text: String) = junk.containsMatchIn(text)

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

    /** The shortest time a caption line is shown. */
    private const val MIN_SHOWN = 0.7

    /**
     * Sorted, without overlap (a line ends where the next begins), at least 0.7 s on screen: a line the next one would
     * cut shorter keeps the screen until it has been read and the next one comes in that much later (a word said just
     * before the next sentence flashed by in a frame or two) – unless that would leave the next one less than its own
     * 0.7 s. A gap shorter than [closeGap] is closed by holding the line: a caption blinking off and on reads as flicker.
     * A line the next one leaves less than 0.05 s (it starts within 50 ms and can spare nothing) is joined to the front
     * of that next line instead of being dropped: its words stay, in order, from its own start (it was filtered away
     * with its text – words said just before the next line never reached the captions).
     */
    fun tidy(lines: List<SpeechLine>, closeGap: Double = 0.4): List<SpeechLine> {
        val s = lines.sortedBy { it.start }.toMutableList()
        for (i in s.indices) {
            val l = s[i]
            val after = s.getOrNull(i + 1)
            var next = after?.start ?: Double.MAX_VALUE
            if (after != null && next - l.start < MIN_SHOWN) {
                val later = minOf(l.start + MIN_SHOWN, after.end - MIN_SHOWN)
                if (later > next) { next = later; s[i + 1] = after.copy(start = later) }
            }
            // Keep two long captions separate if both can be displayed before the following cue.
            // Joining them can fill most of a portrait frame. Only intervene if the first would be lost.
            if (after != null && next - l.start < 0.05 && l.text.length + 1 + after.text.length > 42 &&
                (s.getOrNull(i + 2)?.start ?: Double.MAX_VALUE) >= l.start + 2 * MIN_SHOWN) {
                next = l.start + MIN_SHOWN
                s[i + 1] = after.copy(start = next, end = maxOf(l.end, after.end, next + MIN_SHOWN))
            }
            val end = maxOf(l.end, minOf(l.start + MIN_SHOWN, next)).coerceAtMost(next)
            val kept = if (next - end < closeGap) next else end
            if (after != null && kept - l.start < 0.05) {
                // too short to be shown: its text goes first in the next line (as it was, not moved later), which now
                // starts where this one did and ends at the later of the two ends – the previous line already ends at
                // or before this start, so nothing overlaps; several such lines in a row join one after another
                s[i + 1] = after.copy(start = l.start, end = maxOf(l.end, after.end), text = l.text + " " + after.text)
                s[i] = l.copy(end = l.start)
                continue
            }
            s[i] = l.copy(end = kept)
        }
        return s.filter { it.end - it.start >= 0.05 }
    }

    private val fillers = setOf("eh", "ehm", "öh", "öhm", "äh", "ähm", "hm", "hmm", "mm", "mmm", "uh", "um", "uhm")
    private fun bare(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
    private fun endsSentence(s: String) = s.last() in ".?!…"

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
    private val conjunctions = setOf("och", "men", "eller", "att", "som", "så", "eftersom", "när", "medan", "fast", "and", "but", "or", "that", "because", "when")
    private val auxiliaries = setOf("har", "hade", "ska", "skulle", "kan", "kunde", "vill", "ville", "måste", "får", "fick", "är", "var", "blir", "blev", "is", "are", "was", "were", "have", "has", "will", "can")
    private val subjects = setOf("jag", "du", "han", "hon", "vi", "ni", "man", "i", "you", "he", "she", "we", "they")
    private val staysWithVerb = setOf("inte", "aldrig", "också", "bara", "mig", "dig", "sig", "oss", "not", "never")

    /** What it costs to end a line between [a] and [b] (words of the same sentence). */
    private fun breakCost(a: String, b: String): Double {
        if (a.last() in ",;:") return 0.0
        val x = bare(a); val y = bare(b)
        val tied = x in articles || x in prepositions || x in conjunctions || x in auxiliaries || x in subjects || y in staysWithVerb ||
            (x.isNotEmpty() && x.all { it.isDigit() }) || (a.first().isUpperCase() && b.first().isUpperCase())
        return when {
            tied -> 20.0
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

    /**
     * Words (timeline seconds) → caption lines. A sentence end and a pause longer than [maxGap] always end a line. A
     * sentence too long for one line ([maxChars], [maxLen] s) is divided where it costs least: at punctuation, before a
     * conjunction or preposition – not between words that belong together ("en | bil", "har | gjort", "jag | tycker") –
     * and without fragments too short or too fast to read.
     */
    fun group(words: List<SpeechLine>, maxChars: Int = 42, maxGap: Double = 0.7, maxLen: Double = 6.0): List<SpeechLine> {
        val sorted = words.sortedBy { it.start }
        val out = ArrayList<SpeechLine>()
        var from = 0
        for (i in sorted.indices) {
            val next = sorted.getOrNull(i + 1)
            if (next != null && !endsSentence(sorted[i].text) && next.start - sorted[i].end <= maxGap) continue
            divide(sorted, from, i + 1, maxChars, maxLen, out)
            from = i + 1
        }
        return out
    }

    /** The cheapest division of the sentence [from] until [to] into lines (dynamic programming over the line ends). */
    private fun divide(w: List<SpeechLine>, from: Int, to: Int, maxChars: Int, maxLen: Double, out: MutableList<SpeechLine>) {
        val n = to - from
        val best = DoubleArray(n + 1) { Double.MAX_VALUE }
        val prev = IntArray(n + 1) { -1 }
        best[0] = 0.0
        for (a in 0 until n) {
            if (best[a] == Double.MAX_VALUE) continue
            var chars = -1
            for (b in a + 1..n) {
                chars += w[from + b - 1].text.length + 1
                val dur = w[from + b - 1].end - w[from + a].start
                // (a single word always fits)
                if (b > a + 1 && (chars > maxChars || dur > maxLen)) break
                var c = 1.0
                if (b < n) c += breakCost(w[from + b - 1].text, w[from + b].text)
                if (n > b - a) {
                    if (b - a == 1) c += 6.0 else if (chars < 12) c += 3.0
                }
                val rate = chars / dur.coerceAtLeast(0.2)
                if (rate > 17.0) c += (rate - 17.0) * 0.5
                if (best[a] + c < best[b]) { best[b] = best[a] + c; prev[b] = a }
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
            out += SpeechLine(start, end, w.subList(from + a, from + b).joinToString(" ") { it.text })
            a = b
        }
    }

    fun srt(lines: List<SpeechLine>): String = buildString {
        fun tc(t: Double): String {
            val ms = (t.coerceAtLeast(0.0) * 1000).roundToInt()
            return "%02d:%02d:%02d,%03d".format(java.util.Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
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
    private var job by mutableStateOf<Job?>(null)
    /** A new job can have exactly the same progress and label as its predecessor. */
    internal val cancelKey: Any? get() = job

    internal fun cancelAction(): () -> Unit {
        val shown = job
        return { if (shown === job && shown?.isActive == true) cancel() }
    }

    /** The job running is a model download (not a transcription of some clip). */
    var downloading by mutableStateOf(false)
        private set

    /** Downloads the model (a separate step, so you see the size before anything is downloaded). */
    fun download(context: Context, model: SpeechModel) {
        if (running) return
        launchDownload(model.bytes) { report -> SpeechModels.download(context, model, report) }
    }

    /** A callback can already be queued on Main when the job ends or another one takes its place. */
    private fun postProgress(owner: Job, update: () -> Unit) {
        scope.launch { if (owner === job && owner.isActive) update() }
    }

    // ATOMIC enters the cleanup block even if Cancel wins before Main starts the coroutine.
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchDownload(bytes: Long, fetch: suspend ((Float) -> Unit) -> Unit) {
        message = null
        progress = 0f
        phase = Str.t(R.string.transcribe_downloading, bytes / 1_000_000)
        running = true
        downloading = true
        job = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                ensureActive()
                val owner = coroutineContext.job
                fetch { p -> postProgress(owner) { progress = p } }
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
        val total = model.bytes + WordAligner.BYTES
        launchDownload(total) { report ->
            SpeechModels.download(context, model) { p -> report(p * model.bytes / total) }
            WordAligner.download(context) { p -> report((model.bytes + p * WordAligner.BYTES) / total) }
        }
    }

    /** Downloads the word-edge model ([WordAligner], Swedish). */
    fun downloadAligner(context: Context) {
        if (running) return
        launchDownload(WordAligner.BYTES) { report -> WordAligner.download(context, report) }
    }

    /** Increments when a model has been downloaded or deleted (the UI re-reads which ones exist). */
    var modelRevision by mutableStateOf(0)
        private set

    /** What the last captions run made, with the places worth a look; null: none made for the open project since it was opened. */
    var report by mutableStateOf<CaptionReport?>(null)
        private set
    /** The caption track (id) [report]'s captions are on; null without a report, or when the project didn't say. */
    var reportTrack by mutableStateOf<Long?>(null)
        private set

    /** A sound's content and how it is listened to, as looked up before a captions run: what its words are kept under. */
    private class CaptionSlot(val file: Uri, val gen: Int, val key: CaptionKey, val mix: CaptionMix?)

    /** Only a whole multichannel stream is folded. A user choice overrides the decoder's mask, even
     * when the assumed order has the same speakers. Recheck that particular stream, not a global revision. */
    private class CaptionMix(val file: Uri, val stream: Int, val layout: ChannelLayout) {
        val key = (if (layout.source == ChannelLayout.Source.USER) "U:" else "A:") + layout.code
        fun current(): Boolean {
            val now = ChannelLayouts.of(file, stream, layout.count) ?: return false
            return now.sameOrder(layout) && (now.source == ChannelLayout.Source.USER) == (layout.source == ChannelLayout.Source.USER)
        }
    }

    /** Takes the words of a sound heard for captions (instead of the project's transcripts); [exact]: the word-edge model placed them all. False = not kept. */
    private fun interface CaptionSink {
        suspend fun keep(src: Source, heard: HeardWords, exact: Boolean, gen: Int?, used: ChannelLayout?): Boolean
    }

    private var edgeFallback = false

    private fun canAlign(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return !info.lowMemory && info.availMem > WordAligner.BYTES + info.threshold + (384L shl 20)
    }

    /** Whether words in [lang] get their edges from [WordAligner]. */
    internal class CaptionSettings(context: Context, model: SpeechModel, language: String) {
        val lang = SpeechChoice.whisperLanguage(model, language)
        val align = aligns(context, lang)
    }

    /**
     * Whether a job asked to place words with the word-edge model ([align]) goes without it from the start: too little
     * memory to load it ([roomy] false, see [canAlign]; only asked when [align]). The same for captions and transcripts;
     * the words heard keep their own times then.
     */
    internal inline fun skipsEdges(align: Boolean, roomy: () -> Boolean): Boolean = align && !roomy()

    private fun aligns(context: Context, lang: String) = lang == WordAligner.LANGUAGE && WordAligner.enabled(context) && WordAligner.ready(context)

    /**
     * What [src]'s words are kept under ([CaptionCache]); null = not to be kept: its content can't be read to be told
     * apart from another (the whole file is hashed now, [SourceIds.verified] – an address, size and time are no proof).
     */
    private suspend fun captionSlot(context: Context, controller: ProjectController, src: Source, model: SpeechModel, lang: String, align: Boolean): CaptionSlot? {
        if (Whisper.rawDtw || src.layout != null) return null
        val file = controller.originalUriOf(src.item) ?: return null
        return withContext(Dispatchers.IO) {
            // Populate the stream counts for playback even when hashing later fails.
            val count = AudioStreams.probe(context, file)?.getOrNull(src.stream)
            val gen = SourceIds.verified(context, listOf(file))?.get(file) ?: return@withContext null
            val sha = SourceIds.record(file)?.takeIf { it.gen == gen }?.sha256 ?: return@withContext null
            // (more than two channels are folded down by their layout, which the user can choose)
            val mix = if (src.channels.isEmpty() && count != null)
                ChannelLayouts.of(file, src.stream, count)?.let { CaptionMix(file, src.stream, it) } else null
            val vad = SpeechModels.vad(context)?.let { File(it) }?.let { "${it.name}:${it.length()}" }
            val aligner = if (align) WordAligner.PARTS.joinToString(",") { it.sha256 } else null
            CaptionSlot(file, gen, CaptionKey(sha, src.stream, src.channels, mix?.key.orEmpty(), model.name, model.sha256, lang, model.condensed, model.dtw, vad, aligner), mix)
        }
    }

    /** [slot]'s file still has the content it had when it was looked up. */
    private suspend fun sameContent(context: Context, slot: CaptionSlot): Boolean = withContext(Dispatchers.IO) {
        val r = SourceIds.record(slot.file)
        // (a provider that doesn't tell size and time: only the content does)
        if (r == null || r.size < 0 || r.modified < 0) SourceIds.changedSince(context, mapOf(slot.file to slot.gen)).isEmpty()
        else SourceIds.checkCheap(context, slot.file) == false && SourceIds.gen(slot.file) == slot.gen
    }

    /**
     * Whether a caption's text fits the picture's width with style [st], each of its lines on one line as drawn
     * ([OverlayRenderer]); null when the frame has no size.
     */
    internal fun captionFits(st: CaptionStyle, w: Int, h: Int): ((String) -> Boolean)? {
        if (w <= 0 || h <= 0) return null
        val unwrapped = st.copy(wrapWidth = 1000f)
        val room = w * (st.wrapWidth ?: 0.9f) + 2 * OverlayRenderer.captionPad(st, h) + 0.5f
        return { text -> OverlayRenderer.captionBounds(text, unwrapped, w, h)?.let { it.width() <= room } ?: true }
    }

    /**
     * Captions for the clips on audio track [track] (index into the sequence's audio tracks), divided and timed by
     * [profile]. The words are the run's own: never read from the project's transcripts (text-based editing) nor stored
     * there. What was heard is kept on the phone ([CaptionCache]): the same content and settings are not listened to
     * again (then it needs no model). [target]: the caption track (id) whose lines they replace, held from here on
     * whatever is chosen meanwhile – one deleted, locked or written on before the captions are done is left as it is, and
     * the run says it wasn't used. null: a new caption track.
     */
    fun start(context: Context, controller: ProjectController, model: SpeechModel, language: String, track: Int, profile: CaptionProfile = CaptionProfile.TV,
              target: Long? = null) {
        if (running) return
        val q = controller.snapshot.sequence ?: run { message = Str.t(R.string.transcribe_no_sequence); return }
        val trackId = q.audio.getOrNull(track)?.id
        val clips = captionable(q.audio.getOrNull(track)?.clips.orEmpty())
        if (clips.isEmpty()) { message = Str.t(R.string.transcribe_no_audio, track + 1); return }
        // (the project load the clips are of: the captions and transcripts are stored only in it)
        val epoch = controller.projectEpoch
        // (the chosen track's lines as they were confirmed to be replaced; nothing is listened to for one that can't be)
        val into = target?.let { CaptionReplace.asConfirmed(q, it) ?: run { message = Str.t(R.string.analysis_not_kept); return } }
        if (into != null && !CaptionReplace.ready(q, into)) { message = Str.t(R.string.projectcontroller_track_locked); return }
        val settings = CaptionSettings(context, model, language)
        val lang = settings.lang
        val align = settings.align
        val dir = File(context.cacheDir, "caption-words")
        captions(context, clips, object : CaptionProject {
            /** Each sound looked for (null: its words can't be kept), and the words found or heard. */
            private val slots = HashMap<SpeechSource, CaptionSlot?>()
            private val found = HashMap<SpeechSource, HeardWords>()
            private val mixes = HashMap<SpeechSource, CaptionMix>()
            private var imported: Long? = null

            override fun sameLoad() = controller.projectEpoch == epoch
            override fun clips() = controller.snapshot.sequence?.audio?.firstOrNull { it.id == trackId }?.clips.orEmpty()
            override fun sequence() = controller.snapshot.sequence
            override fun fps() = controller.snapshot.fps
            // (the chosen track keeps its look, as it is now: the lines are divided to fit it)
            override fun style() = into?.let { t -> controller.snapshot.sequence?.captionTracks?.firstOrNull { it.id == t.id } }?.style ?: CaptionStyle()
            private fun missingAudio(clip: ClipSnap): java.io.IOException {
                val name = controller.snapshot.media.firstOrNull { it.id == clip.item }?.name ?: clip.name
                return java.io.IOException(Str.t(R.string.speech_missing_source, name))
            }

            // One set of words per sound. Never apply it to a different layout, even on a cache hit
            // or when the track changed during recognition.
            private val layouts = HashMap<SpeechSource, Long?>()
            private fun checkLayouts(active: List<ClipSnap>) {
                for (clip in active) {
                    val sound = SpeechSource.of(clip)
                    if (sound in layouts && layouts[sound] != clip.layoutItem) {
                        val name = controller.snapshot.media.firstOrNull { it.id == clip.item }?.name ?: clip.name
                        throw java.io.IOException(Str.t(R.string.audio_stream_missing_item,
                            sound.stream + 1, name, Str.t(R.string.audio_stream_unreadable)))
                    }
                    layouts[sound] = clip.layoutItem
                }
            }

            override suspend fun heard(sound: SpeechSource): HeardWords? {
                if (layouts.isEmpty()) checkLayouts(captionable(clips()))
                found[sound]?.let { return it }
                if (sound in slots) return null
                val slot = captionSlot(context, controller, sourcesFor(controller, listOf(sound), trackId).first(), model, lang, align)
                slots[sound] = slot
                if (slot == null) return null
                return withContext(Dispatchers.IO) { CaptionCache.load(dir, slot.key) }?.also { words ->
                    slot.mix?.let { mixes[sound] = it }
                    found[sound] = words
                }
            }
            override suspend fun import(srt: File) = importWords(srt, emptyList(), null)
            override fun revision() = controller.revision
            override suspend fun importWords(srt: File, lines: List<SpeechLine>, revision: Int?): Boolean {
                // (a file replaced or relinked since its words were looked up: they are the old file's)
                if (slots.any { (sound, slot) -> slot != null && (controller.originalUriOf(sound.item) != slot.file || controller.sourceGenOf(sound.item) != slot.gen) }) return false
                // Silence is a valid result. A missing file has no result at all: never overwrite
                // the chosen track with just the other clips' lines.
                val active = captionable(clips())
                checkLayouts(active)
                val missing = active.firstOrNull { SpeechSource.of(it) !in found }
                if (missing != null) {
                    if (controller.uriOf(missing.item) != null) return false
                    throw missingAudio(missing)
                }
                if (mixes.values.any { !it.current() }) return false
                imported = controller.importCaptionFile(srt, Str.t(R.string.transcribe_track_name), epoch, into, lines, revision)
                return imported != null
            }
            override fun importedTrack() = imported
            override fun onImported(track: Long) { controller.onCaptionsImported?.invoke(track) }
            override suspend fun transcribe(run: Run, sounds: List<SpeechSource>, then: suspend () -> String): String {
                if (!Whisper.available) return Str.t(R.string.transcribe_unavailable)
                val sources = sourcesFor(controller, sounds, trackId)
                if (sources.any { it.uri == null }) {
                    val active = captionable(clips())
                    val available = { c: ClipSnap -> SpeechSource.of(c) in found || controller.uriOf(c.item) != null }
                    val missing = active.firstOrNull { !available(it) }
                    if (missing != null) throw missingAudio(missing)
                }
                return run.speech(context, model, language, words = true) { recognize ->
                    transcribeWords(context, controller, model, language, sources, epoch, recognize, CaptionSink(::keep), align)
                    then()
                }
            }
            private suspend fun keep(src: Source, heard: HeardWords, exact: Boolean, gen: Int?, used: ChannelLayout?): Boolean {
                if (!sameLoad() || !se.gendut.klipp.AnalysisGuard.sameFile(src.uri, controller.uriOf(src.item))) return false
                val slot = slots[src.sound]
                val mix = used?.let {
                    val file = src.layout ?: src.uri ?: return false
                    CaptionMix(ProRes.originalOf(file) ?: file, src.stream, it)
                }
                if (mix != null) {
                    if (!mix.current()) return false
                    mixes[src.sound] = mix
                }
                if (slot?.mix != null && slot.mix.key != mix?.key) return false
                // (words the edge model was to place and didn't aren't what the key says: used now, not kept)
                // Checking the source also detects replacements when alignment fell back and we skip caching.
                if (slot != null && sameContent(context, slot) && slot.mix?.key == mix?.key && exact == (slot.key.aligner != null))
                    withContext(Dispatchers.IO) { CaptionCache.store(dir, slot.key, heard) }
                if (!sameLoad() || !se.gendut.klipp.AnalysisGuard.sameContent(slot?.gen ?: gen, controller.sourceGenOf(src.item))) return false
                found[src.sound] = heard
                return true
            }
        }, profile, model.condensed, lang)
    }

    /** What a captions run asks of the project its clips are in (a seam: the tests give their own). */
    internal interface CaptionProject {
        /** Still the project load the clips are of (another project opened: nothing read or made is kept). */
        fun sameLoad(): Boolean
        /** The track's clips as they are now (null: as asked). */
        fun clips(): List<ClipSnap>? = null
        /** The sequence the captions go into, as it is now (null: only the clips are known), its frame rate, and their look. */
        fun sequence(): SequenceSnap? = null
        fun fps(): Double = 25.0
        fun style(): CaptionStyle = CaptionStyle()
        /** What was heard in a sound, in this run or an earlier one with the same settings (null: not listened to yet). */
        suspend fun heard(sound: SpeechSource): HeardWords?
        fun revision(): Int? = null
        fun alignmentUnavailable() = edgeFallback
        /** The captions file imported into the chosen caption track, or a new one; false = not kept (another project load, the track changed). */
        suspend fun importWords(srt: File, lines: List<SpeechLine>, revision: Int?) = import(srt)
        suspend fun import(srt: File): Boolean
        /** The caption track the import went into (null: not known). */
        fun importedTrack(): Long? = null
        /** The captions are on [track], in the project still open, and the report is there. */
        fun onImported(track: Long) {}
        /** Listens to [sounds] ([heard] has their words then), then [then] (the captions) – inside the caller's job; its message. */
        suspend fun transcribe(run: Run, sounds: List<SpeechSource>, then: suspend () -> String): String
    }

    /**
     * The captions run for [clips]: ONE job, registered as [job] (Cancel and leaving the project reach it) and [running]
     * from the tap to its very end – the lookup of the words already heard, any recognition of the missing ones,
     * the captions file and its import. (The lookup ran as a job of its own nobody could cancel, and with every transcript
     * already there the captions were imported after Cancel; [running] went false before the import, so a second tap
     * started a second run.) [condensed]: the model writes edited captions, not every word ([SpeechModel.condensed]).
     */
    internal fun captions(context: Context, clips: List<ClipSnap>, project: CaptionProject, profile: CaptionProfile = CaptionProfile.TV,
                          condensed: Boolean = false, language: String = "sv") {
        if (running) return
        message = null
        // (shown from the start: the files are read through before anything is heard)
        progress = 0f
        phase = Str.t(R.string.transcribe_starting)
        report = null
        reportTrack = null
        edgeFallback = false
        val asked = captionable(clips)
        launchRun {
            // the words are placed by the clips as they are when the captions are made – one moved, trimmed, sped up or
            // turned off while it was listened to gets them where it plays now (the alpha.15 review's F09: the clips as
            // they were at the tap; recognition can take minutes, and editing goes on meanwhile)
            fun now() = project.clips()?.let { captionable(it) } ?: asked
            // (by sound: two clips of one camera file playing its two microphones have their own words)
            val words = HashMap<SpeechSource, HeardWords>()
            var clips = asked
            while (true) {
                // (a clip of another file added meanwhile too: it was left without captions, and nothing said so)
                val need = clips.map { SpeechSource.of(it) }.distinct().filter { it !in words }
                if (need.isEmpty()) break
                val missing = ArrayList<SpeechSource>()
                for (s in need) {
                    val known = project.heard(s)
                    // (another project was opened while they were read: what was read is that project's)
                    if (!project.sameLoad()) throw NotKept()
                    if (known != null) words[s] = known else missing += s
                }
                if (missing.isNotEmpty()) {
                    var heard = false
                    val said = project.transcribe(this, missing) { heard = true; "" }
                    if (!heard) return@launchRun said
                    // (a sound that can't be had has no words)
                    for (m in missing) words[m] = project.heard(m) ?: HeardWords(emptyList())
                    if (!project.sameLoad()) throw NotKept()
                }
                clips = now()
            }
            captionsFrom(context, now(), words, this, project, profile, condensed, language)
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
    private class Source(val item: Long, val uri: android.net.Uri?, val duration: Double, val name: String?,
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
        val tracks = q?.audio.orEmpty().sortedBy { if (it.id == track) 0 else 1 }
        val candidates = tracks.flatMap { it.clips }
        return sounds.distinct().map { s ->
            val matches = candidates.filter { it.item == s.item && SpeechSource.of(it) == s }
            val c = matches.firstOrNull { it.enabled && it.duration > 0.2 }
                ?: matches.firstOrNull { it.enabled } ?: matches.firstOrNull()
            val media = controller.snapshot.media.firstOrNull { it.id == s.item }
            Source(s.item, controller.uriOf(s.item), media?.duration ?: 0.0, media?.name,
                c?.layoutItem?.let { controller.uriOf(it) }, s.stream, s.channels)
        }
    }

    /** Resolve the exact stream or fail the run. A failed microphone is not a silent microphone. */
    private suspend fun pickOf(context: Context, src: Source, file: Uri): AudioChannels.Pick {
        val layout = src.layout ?: file
        fun now() = AudioChannels.played(file, layout, src.stream, src.channels)
        fun problem(reason: Int) = java.io.IOException(Str.t(R.string.audio_stream_missing_item,
            src.stream + 1, src.name ?: AudioStreams.nameOf(layout), Str.t(reason)))
        now()?.let { return it }
        if (ProRes.audioSlots(layout) != null || layout != file) throw problem(R.string.audio_stream_unreadable)
        return kotlinx.coroutines.withTimeoutOrNull(300_000L) {
            if (src.stream == 0 && AudioStreams.timing(file) == AudioStreams.Timing.FAILED) {
                if (AudioStreams.awaitTiming(context, file) == AudioStreams.Timing.FAILED)
                    throw problem(R.string.audio_timing_unreadable)
                now()?.let { return@withTimeoutOrNull it }
            }
            AudioStreams.awaitSpeech(context, file, src.stream, src.name)
            now() ?: throw problem(R.string.audio_stream_unreadable)
        } ?: throw problem(R.string.speech_stream_timeout)
    }

    /** A result could not be stored: the project or the item changed while the job ran (see [se.gendut.klipp.AnalysisGuard]). */
    private class NotKept : Exception()

    /** The clips' words on the timeline, divided into captions and imported ([CaptionProject.importWords]). */
    private suspend fun captionsFrom(context: Context, clips: List<ClipSnap>, words: Map<SpeechSource, HeardWords>, run: Run, project: CaptionProject,
                                     profile: CaptionProfile, condensed: Boolean, language: String): String {
        val revision = project.revision()
        val q = project.sequence()
        val fallback = project.alignmentUnavailable()
        var marked = emptyList<SpeechLine>()
        progress = 0f
        phase = Str.t(R.string.autocaps_optimizing)
        val style = project.style()
        val fps = project.fps().takeIf { it.isFinite() && it > 0 } ?: 25.0
        val duration = q?.duration?.takeIf { it > 0 } ?: clips.maxOfOrNull { it.end } ?: 0.0
        val here = currentCoroutineContext()
        val made = withContext(Dispatchers.Default) {
            fun placed(pick: (HeardWords) -> List<SpeechLine>) = clips.flatMap { c ->
                SpeechText.onTimeline(words[SpeechSource.of(c)]?.let(pick).orEmpty(), c.start, c.sourceIn, c.duration, c.speed, c.reverse)
            }
            // (an edited caption's words are all meant: nothing is left out of them)
            val said = placed { it.words }
            marked = if (fallback) emptyList() else said
            if (said.isEmpty()) return@withContext null
            val uncertain = if (fallback) said.map { it.start } else placed { h -> h.uncertain.map { SpeechLine(it, it, "") } }.map { it.start }
            var shown = 0f
            CaptionSegmenter.generate(said, profile, language, fps, duration, q?.let { CaptionCuts.visible(it) }.orEmpty(), uncertain,
                q?.let { captionFits(style, it.width, it.height) }) { p ->
                here.ensureActive()
                if (p - shown >= 0.01f) { shown = p; scope.launch { if (here.job === job && here.job.isActive) progress = maxOf(progress ?: 0f, p.coerceAtMost(1f)) } }
            }
        }
        val lines = made?.lines.orEmpty()
        if (made == null || lines.isEmpty()) return Str.t(R.string.transcribe_no_speech)
        val f = File(File(context.cacheDir, "captions").apply { mkdirs() }, "auto_${System.currentTimeMillis()}.srt")
        withContext(Dispatchers.IO) { f.writeText(SpeechText.srt(lines)) }
        // (called off meanwhile: no captions track)
        currentCoroutineContext().ensureActive()
        // Once begun, the import runs whole: it is several steps (the captions imported, their word times kept, the
        // snapshot read again), and a Cancel between them left a stale snapshot. A project switch is still turned away by
        // the import's own epoch check.
        val done = Str.p(R.plurals.transcribe_done, lines.size, lines.size, run.seconds()) +
            if (fallback) " " + Str.t(R.string.autocaps_alignment_fallback) else ""
        withContext(NonCancellable) {
            if (!project.sameLoad() || project.revision() != revision || !project.importWords(f, marked, revision)) throw NotKept()
            // (made: a Cancel that came during the import doesn't say "Canceled")
            run.kept = done
            // (not of a project that was left meanwhile)
            if (project.sameLoad() && left !== job) {
                reportTrack = project.importedTrack()
                report = made
                reportTrack?.let { project.onImported(it) }
            }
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
        if (running || items.isEmpty() || model.condensed) return
        val epoch = controller.projectEpoch
        val sources = if (sounds != null) sourcesFor(controller, sounds) else sourcesOf(controller, items)
        // A missing recording is not silence. Check the entire request before the first
        // transcript can be replaced, or Whisper loaded for a file we cannot hear.
        val offline = sources.firstOrNull { it.uri == null }
        if (offline != null) {
            message = offline.name?.let { Str.t(R.string.speech_missing_source, it) }
                ?: Str.t(R.string.analysis_not_kept)
            return
        }
        item = items.singleOrNull()
        launchJob(context, model, language, words = true) { recognize ->
            val count = transcribeWords(context, controller, model, language, sources, epoch, recognize)
            if (count == 0) Str.t(R.string.transcribe_no_speech) else Str.p(R.plurals.transcribe_words_done, count, count, seconds())
        }
    }

    /**
     * Word transcripts of [items], each stored in the project (no speech: an earlier one is removed). Returns the word
     * count. Stored only in the project load [epoch], for an item still playing the same file – otherwise the job ends
     * there ([NotKept]). [captions]: the words are for captions and go there, never into the project's transcripts; a
     * condensed model's get no second listen (it would put left-out words back) and only careful anchors ([CaptionAnchors]).
     */
    private suspend fun transcribeWords(context: Context, controller: ProjectController, model: SpeechModel, language: String, items: List<Source>, epoch: Long,
                                        recognize: Recognizer, captions: CaptionSink? = null, captionAlign: Boolean? = null): Int {
        val total = items.sumOf { it.duration }.coerceAtLeast(1e-3)
        var done = 0.0
        var count = 0
        // exact word edges (Swedish): the CTC model is loaded once for the job, on first use
        val lang = SpeechChoice.whisperLanguage(model, language)
        val align = captionAlign ?: aligns(context, lang)
        val condensed = captions != null && model.condensed
        var aligner: WordAligner.Session? = null
        // (captions do without exact edges when the model can't be loaded or fails, a transcript when it can't be loaded –
        // once is enough to know. Too little free memory for it is known before loading, for a transcript too: loading
        // it anyway could take the app down with the whole transcription – the words are kept with their own times.)
        var noEdges = skipsEdges(align) { canAlign(context) }
        if (noEdges && captions != null) edgeFallback = true
        try {
        // A replacement may arrive while the requested audio stream is being prepared.
        val askedGens = items.associate { it.item to controller.sourceGenOf(it.item) }
        for ((i, src) in items.withIndex()) {
            val item = src.item
            val uri = src.uri ?: continue
            val pick = pickOf(context, src, uri)
            if (controller.projectEpoch != epoch || controller.uriOf(item) != uri ||
                !se.gendut.klipp.AnalysisGuard.sameContent(askedGens[item], controller.sourceGenOf(item))) throw NotKept()
            val len = src.duration
            val words = ArrayList<SpeechLine>()
            val uncertain = ArrayList<Double>()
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
                    val heard = secondListen(pcm, SpeechText.words(json, a), a, recognize.retry.takeIf { !Whisper.rawDtw && !condensed })
                    if (align && captions != null && !noEdges && heard.isNotEmpty()) {
                        phase = Str.t(R.string.transcribe_aligning, i + 1, items.size)
                        val exact = try {
                            val s = aligner ?: withContext(Dispatchers.IO) { WordAligner.Session(context).also { aligner = it } }
                            val near = heard.map { it.copy(start = it.start - a, end = it.end - a) }
                            if (condensed) WordAligner.anchored(s, pcm, near) else HeardWords(WordAligner.align(s, pcm, near))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            noEdges = true
                            edgeFallback = true
                            se.gendut.klipp.CrashReport.note("align captions: ${e.message}")
                            null
                        }
                        words += exact?.words?.map { it.copy(start = it.start + a, end = it.end + a) } ?: heard
                        exact?.uncertain?.mapTo(uncertain) { it + a }
                    } else if (align && captions == null && !noEdges && heard.isNotEmpty()) {
                        phase = Str.t(R.string.transcribe_aligning, i + 1, items.size)
                        // (noted where it is made: called off meanwhile, it never came back here and its 1.3 GB stayed)
                        val s = aligner ?: try {
                            withContext(Dispatchers.IO) { WordAligner.Session(context).also { aligner = it } }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            // (damaged, or no memory for it: what was heard is kept with its own times, as when an alignment
                            // fails – the whole transcription was lost)
                            noEdges = true
                            se.gendut.klipp.CrashReport.note("align: could not load the model: ${e.message}")
                            null
                        }
                        val t0 = System.nanoTime()
                        // (times relative to the decoded piece, then back to media seconds)
                        val exact = if (s == null) null else runCatching { WordAligner.align(s, pcm, heard.map { it.copy(start = it.start - a, end = it.end - a) }) }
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
            val stored = if (captions != null) captions.keep(src, HeardWords(words, uncertain), align && !noEdges, askedGens[item], pick.layout)
                else if (words.isNotEmpty()) controller.setTranscript(item, SpeechChoice.whisperLanguage(model, language).takeIf { it != "auto" } ?: "", words, epoch, uri, src.sound, askedGens[item])
                else controller.deleteTranscript(item, epoch, uri, src.sound, askedGens[item])
            if (!stored) throw NotKept()
            count += words.size
        }
        } finally {
            aligner?.let { withContext(NonCancellable + Dispatchers.IO) { it.close() } }
        }
        return count
    }

    /** [first] (media seconds, of the piece from [at]) with the phrases a second listen found in its gaps ([SpeechRetry]). */
    private suspend fun secondListen(pcm: FloatArray, first: List<SpeechLine>, at: Double, engine: SpeechRetry.Engine?): List<SpeechLine> {
        if (engine == null) return first
        val t0 = System.nanoTime()
        val r = withContext(Dispatchers.Default) {
            SpeechRetry.improve(pcm, first.map { it.copy(start = it.start - at, end = it.end - at) }, engine)
        }
        se.gendut.klipp.CrashReport.note("speech retry: %d pieces, %d words added in %.1f s%s".format(java.util.Locale.ROOT,
            r.windows.size, r.added.size, (System.nanoTime() - t0) / 1e9, r.failure?.let { " – kept the first result: $it" } ?: ""))
        if (r.added.isEmpty()) return first
        return r.words.map { it.copy(start = it.start + at, end = it.end + at) }
    }

    /** The loaded model: pcm, max segment length, progress → JSON; [retry]: its second listen, null where there is none. */
    private interface Recognizer {
        suspend operator fun invoke(pcm: FloatArray, maxLen: Int, onPct: (Int) -> Unit): String
        val retry: SpeechRetry.Engine?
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
    private fun launchJob(context: Context, model: SpeechModel, language: String, words: Boolean, work: suspend Run.(recognize: Recognizer) -> String) {
        if (!Whisper.available) { message = Str.t(R.string.transcribe_unavailable); item = null; return }
        message = null
        progress = 0f
        launchRun { speech(context, model, language, words, work) }
    }

    /**
     * The one job of a transcript or captions run: [running] and [job] from here until its finally; [work] returns the
     * message to show (a call-off, a result not kept or an error give theirs).
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchRun(work: suspend Run.() -> String) {
        running = true
        job = scope.launch(start = CoroutineStart.ATOMIC) {
            val run = Run()
            try {
                ensureActive()
                message = run.work()
            } catch (e: CancellationException) {
                message = run.kept ?: Str.t(if (left === coroutineContext.job) R.string.analysis_left_project else R.string.transcribe_canceled)
                throw e
            } catch (e: CaptionReplace.BeingEdited) {
                message = Str.t(R.string.captiontracks_busy)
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
                                   work: suspend Run.(recognize: Recognizer) -> String): String {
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
        val owner = currentCoroutineContext().job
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
            work(object : Recognizer {
                override suspend fun invoke(pcm: FloatArray, maxLen: Int, onPct: (Int) -> Unit): String {
                    val out = withContext(Dispatchers.Default) {
                        Whisper.nativeTranscribe(h, pcm, lang, threads, maxLen, null, vad, dtw?.startMs ?: 0, dtw?.endMs ?: 0, dtw?.startCharMs ?: 0, dtw?.endCharMs ?: 0,
                            dtw != null && Whisper.rawDtw) { pct -> postProgress(owner) { onPct(pct) } }
                    }
                    return out?.toString(Charsets.UTF_8) ?: run { currentCoroutineContext().ensureActive(); error("speech recognition failed") }
                }
                // (KB-Whisper's word transcripts only: what the second listen's limits are meant for)
                override val retry: SpeechRetry.Engine? = if (vad == null || dtw == null || model.language != "sv") null else object : SpeechRetry.Engine {
                    override suspend fun speechProbs(pcm: FloatArray): FloatArray? =
                        withContext(Dispatchers.Default) { Whisper.nativeSpeechProbs(h, pcm, vad, threads) }
                    override suspend fun listen(pcm: FloatArray): List<SpeechRetry.Heard>? =
                        withContext(Dispatchers.Default) {
                            Whisper.nativeRetry(h, pcm, lang, threads, vad, SpeechRetry.THRESHOLD, dtw.startMs, dtw.endMs, dtw.startCharMs, dtw.endCharMs)
                        }?.let { SpeechRetry.parse(it.toString(Charsets.UTF_8)) }
                }
            })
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
        report = null
        reportTrack = null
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
