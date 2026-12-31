@file:Suppress("UNUSED_PARAMETER", "FunctionName", "TestFunctionName")

package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Looper
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

/**
 * The native side of speech recognition, answered by the test: whisper.cpp, the Rust engine, the ONNX session and the
 * phone's decoder. Everything above them (jobs, the project controller, Media3's reading, word placement) is the app's own.
 */
internal object SpeechCoverageNative {
    class Asked(val handle: Long, val pcm: FloatArray, val language: String, val maxLen: Int, val vad: String?, val dtw: List<Int>, val listener: Whisper.Listener?)

    const val HANDLE = 71L

    @Volatile var available = true
    @Volatile var handle = HANDLE
    val opened = CopyOnWriteArrayList<Pair<String, String?>>()
    val freed = CopyOnWriteArrayList<Long>()
    val aborted = CopyOnWriteArrayList<Long>()
    val asked = CopyOnWriteArrayList<Asked>()
    /** JSON of what is heard; null = the native call failed or was aborted. */
    @Volatile var transcribe: (Asked) -> String? = { "[]" }
    @Volatile var onAbort: () -> Unit = {}
    val probsAsked = AtomicInteger()
    @Volatile var speechProbs: (FloatArray) -> FloatArray? = { FloatArray((it.size + 511) / 512) }
    val retried = CopyOnWriteArrayList<FloatArray>()
    @Volatile var retry: (FloatArray) -> String? = { "[]" }
    @Volatile var convert: (File, File, ByteArray, Whisper.Listener) -> Boolean = { _, _, _, _ -> false }

    /** The engine's state, and the commands it was given. */
    @Volatile var project: Snapshot = Snapshot.EMPTY
    val commands = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    @Volatile var execute: (String, JSONObject) -> JSONObject = { _, _ -> JSONObject() }

    val sessions = AtomicInteger()
    val sessionsClosed = AtomicInteger()
    /** Runs as the word-edge model is loaded: throws where it can't be. */
    @Volatile var openSession: () -> Unit = {}
    @Volatile var logProbs: (FloatArray) -> Array<FloatArray> = { speechCoverageProbs(it.size / 320) }

    /** A file's hash as the test says it (sparse files of hundreds of MB); null = its real one. */
    @Volatile var hash: (File) -> String? = { null }

    val decoders = AtomicInteger()
    @Volatile var decoder: (String) -> MediaDecoder = { SpeechCoverageDecoder() }

    fun reset() {
        available = true; handle = HANDLE
        opened.clear(); freed.clear(); aborted.clear(); asked.clear(); retried.clear(); commands.clear()
        transcribe = { "[]" }; onAbort = {}
        speechProbs = { FloatArray((it.size + 511) / 512) }; retry = { "[]" }; probsAsked.set(0)
        convert = { _, _, _, _ -> false }
        project = Snapshot.EMPTY; execute = { _, _ -> JSONObject() }
        sessions.set(0); sessionsClosed.set(0); openSession = {}; logProbs = { speechCoverageProbs(it.size / 320) }
        hash = { null }
        decoders.set(0); decoder = { SpeechCoverageDecoder() }
    }
}

@Implements(Whisper::class)
internal class SpeechCoverageWhisper {
    @Implementation fun getAvailable(): Boolean = SpeechCoverageNative.available

    companion object {
        @JvmStatic @Implementation fun nativeInit(modelPath: String, dtwHeads: String?): Long {
            SpeechCoverageNative.opened += modelPath to dtwHeads
            return SpeechCoverageNative.handle
        }

        @JvmStatic @Implementation fun nativeFree(handle: Long) { SpeechCoverageNative.freed += handle }

        @JvmStatic @Implementation fun nativeAbort(handle: Long) {
            SpeechCoverageNative.aborted += handle
            SpeechCoverageNative.onAbort()
        }

        @JvmStatic @Implementation fun nativeConvert(source: String, target: String, recipe: ByteArray, progress: Whisper.Listener): Boolean =
            SpeechCoverageNative.convert(File(source), File(target), recipe, progress)

        @JvmStatic @Implementation fun nativeTranscribe(
            handle: Long, pcm: FloatArray, language: String, threads: Int, maxLen: Int, prompt: String?, vadModel: String?,
            dtwStartMs: Int, dtwEndMs: Int, dtwStartCharMs: Int, dtwEndCharMs: Int, dtwRaw: Boolean, listener: Whisper.Listener?,
        ): ByteArray? {
            val a = SpeechCoverageNative.Asked(handle, pcm, language, maxLen, vadModel, listOf(dtwStartMs, dtwEndMs, dtwStartCharMs, dtwEndCharMs), listener)
            SpeechCoverageNative.asked += a
            listener?.onProgress(50)
            return SpeechCoverageNative.transcribe(a)?.toByteArray()
        }

        @JvmStatic @Implementation fun nativeRetry(
            handle: Long, pcm: FloatArray, language: String, threads: Int, vadModel: String, threshold: Float,
            dtwStartMs: Int, dtwEndMs: Int, dtwStartCharMs: Int, dtwEndCharMs: Int,
        ): ByteArray? {
            SpeechCoverageNative.retried += pcm
            return SpeechCoverageNative.retry(pcm)?.toByteArray()
        }

        @JvmStatic @Implementation fun nativeSpeechProbs(handle: Long, pcm: FloatArray, vadModel: String, threads: Int): FloatArray? {
            SpeechCoverageNative.probsAsked.incrementAndGet()
            return SpeechCoverageNative.speechProbs(pcm)
        }
    }
}

/** (the suspend functions as the JVM sees them: they answer at once) */
@Implements(Engine::class)
internal class SpeechCoverageEngine {
    @Implementation fun __constructor__() {}

    @Implementation fun exec(id: String, params: JSONObject, k: Continuation<JSONObject>): Any? {
        SpeechCoverageNative.commands += id to params
        return SpeechCoverageNative.execute(id, params)
    }

    @Implementation fun snapshot(k: Continuation<Snapshot>): Any? = SpeechCoverageNative.project
    @Implementation fun close() {}
}

@Implements(WordAligner.Session::class)
internal class SpeechCoverageSession {
    @Implementation fun __constructor__(c: Context) { SpeechCoverageNative.sessions.incrementAndGet(); SpeechCoverageNative.openSession() }
    @Implementation fun logProbs(pcm: FloatArray, k: Continuation<Array<FloatArray>>): Any? = SpeechCoverageNative.logProbs(pcm)
    @Implementation fun close() { SpeechCoverageNative.sessionsClosed.incrementAndGet() }
}

@Implements(SpeechModels::class)
internal class SpeechCoverageHashes {
    @Implementation fun sha256(f: File): String = SpeechCoverageNative.hash(f)
        ?: MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
}

@Implements(MediaDecoder.Companion::class)
internal class SpeechCoverageDecoders {
    @Implementation fun audio(mime: String): MediaDecoder {
        SpeechCoverageNative.decoders.incrementAndGet()
        return SpeechCoverageNative.decoder(mime)
    }
}

/** A decoder that gives [output] of each packet (its bytes, the channel count), and says [said] as its output format first. */
internal open class SpeechCoverageDecoder(private val said: MediaFormat? = null, private val output: (ByteArray, Int) -> ByteArray = { b, _ -> b }) : MediaDecoder() {
    private class Out(val data: ByteArray, val timeUs: Long, val flags: Int)

    val released = AtomicInteger()
    override val name: String = "speech-coverage"
    private val input: ByteBuffer = ByteBuffer.allocateDirect(1 shl 20)
    private val queue = ArrayDeque<Out>()
    private var current: Out? = null
    private var told = said == null
    private var channels = 1

    override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    }
    override fun start() {}
    override fun flush() {}
    override fun stop() {}
    override fun release() { released.incrementAndGet() }
    override fun dequeueInputBuffer(timeoutUs: Long): Int = 0
    override fun getInputBuffer(index: Int): ByteBuffer? = input
    override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        val b = ByteArray(size)
        val from = input.duplicate()
        from.clear(); from.position(offset); from.get(b)
        queue.addLast(Out(if (size > 0) output(b, channels) else b, presentationTimeUs, flags))
    }
    override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (!told) { told = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
        val o = queue.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        current = o
        info.set(0, o.data.size, o.timeUs, o.flags)
        return 0
    }
    override val outputFormat: MediaFormat get() = said!!
    override fun getOutputBuffer(index: Int): ByteBuffer? = ByteBuffer.wrap(current!!.data)
    override fun releaseOutputBuffer(index: Int, render: Boolean) { current = null }
}

/** Log-probabilities that spell each text from its frame on, one letter a frame (a blank between two alike). */
internal fun speechCoverageProbs(frames: Int, vararg said: Pair<Int, String>): Array<FloatArray> {
    val marks = HashMap<Int, Int>()
    for ((at, text) in said) {
        var f = at
        var last = -1
        for (t in Ctc.tokens(text)) { if (t == last) f++; marks[f++] = t; last = t }
    }
    return Array(frames) { f -> FloatArray(WordAligner.VOCAB.size) { v -> if (v == (marks[f] ?: WordAligner.BLANK)) 0f else -10f } }
}

/** Whisper's answer: words with their times in ms. */
internal fun speechCoverageJson(vararg words: Triple<Int, Int, String>, p: Int = 900): String = JSONArray().also { a ->
    for ((t0, t1, text) in words) a.put(JSONObject().put("t0", t0).put("t1", t1).put("text", text).put("p", p))
}.toString()

/** A PCM WAV of 16 or 24 bits; [sample]: −1…1 for a frame and channel. */
internal fun speechCoverageWav(f: File, rate: Int, frames: Int, channels: Int = 1, bits: Int = 16, sample: (Int, Int) -> Float = { _, _ -> 0f }): File {
    val per = bits / 8
    val data = frames * channels * per
    val b = ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
    b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * per)
        .putShort((channels * per).toShort()).putShort(bits.toShort())
    b.put("data".toByteArray()).putInt(data)
    val full = 1 shl (bits - 1)
    for (i in 0 until frames) for (c in 0 until channels) {
        val v = Math.round(sample(i, c) * full)
        for (k in 0 until per) b.put((v shr (8 * k)).toByte())
    }
    f.writeBytes(b.array())
    return f
}

/** A file of [bytes] zeros that takes no room. */
internal fun speechCoverageSparse(f: File, bytes: Long): File {
    f.parentFile!!.mkdirs()
    RandomAccessFile(f, "rw").use { it.setLength(bytes) }
    return f
}

/** Runs the main thread's work until [done]; the time limit only ends a test that would hang. */
internal fun speechCoverageUntil(what: String, done: () -> Boolean) {
    val end = System.nanoTime() + 60_000_000_000L
    val main = shadowOf(Looper.getMainLooper())
    while (true) {
        main.idle()
        if (done()) return
        check(System.nanoTime() < end) { "still waiting: $what" }
        Thread.yield()
    }
}

/** Both extractors' reading of every file's timing. */
internal fun speechCoverageTiming(v: AudioTiming.Verdict) {
    val r = AudioTiming.Report(v, 0, 0, 0, 10, 100_000.0, "test")
    AudioStreams.deviceScanForTest = { _, _ -> r }
    AudioStreams.playerScanForTest = { _, _ -> r }
}

internal fun speechCoverageForgetAudio() {
    AudioStreams.clearForTest()
    AudioStreams.deviceScanForTest = null
    AudioStreams.playerScanForTest = null
    AudioStreams.probeForTest = null
}
