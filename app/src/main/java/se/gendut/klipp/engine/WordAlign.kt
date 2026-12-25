package se.gendut.klipp.engine

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Exact word edges for text-based editing: Whisper says *what* was said, a CTC speech model says *where* each letter
 * sounds. The words Whisper heard are forced through the CTC model's letter probabilities (Viterbi), which places each
 * word within one 20 ms frame; the edges are then moved to where the word's sound really starts and dies away (level
 * against the word's own peak and the recording's noise floor). Measured on Swedish speech with known word edges
 * (2026-11-21, noise at 20 and 10 dB SNR): starts and ends within a few ms in the typical case, against about 40 ms
 * with Whisper's DTW times.
 *
 * Model: KBLab's wav2vec2 large VoxRex Swedish (CC0), as ONNX (OpenVoiceOS export, pinned revision), run with ONNX
 * Runtime on the CPU. Swedish only for now; other languages keep Whisper's times.
 */
object WordAligner {
    /** One file of the model: pinned URL, SHA-256 and size. */
    class Part(val name: String, val url: String, val sha256: String, val bytes: Long)

    private const val REV = "ca6e90fe72df91cab9bd40118a9661f741c03b12"
    private const val BASE = "https://huggingface.co/OpenVoiceOS/wav2vec2-large-voxrex-swedish-onnx/resolve/$REV"
    val PARTS = listOf(
        Part("model.onnx", "$BASE/model.onnx", "cb02e1e3bf3aab0ec7fce34396524ee8e18dee595542b75475d21934810dd04c", 3_313_972),
        Part("model.onnx.data", "$BASE/model.onnx.data", "966a0c7dd7ca041e3a2a9ca82f651de440ade394c4d675321a91b114fba65e4a", 1_261_961_216),
    )
    val BYTES = PARTS.sumOf { it.bytes }
    const val LANGUAGE = "sv"

    fun dir(c: Context) = File(c.filesDir, "speech/align-sv-$REV").apply { mkdirs() }
    fun ready(c: Context) = PARTS.all { p -> File(dir(c), p.name).let { it.isFile && it.length() == p.bytes } }
    fun delete(c: Context) { dir(c).deleteRecursively() }

    /** The switch as set in this run (null: not changed yet, read from the settings); state, so download buttons that
     *  count this model's size follow it. */
    private var switch by mutableStateOf<Boolean?>(null)

    /** Whether the user turned exact word edges on (the model is downloaded on demand). */
    fun enabled(c: Context) = switch ?: c.getSharedPreferences("klipp", Context.MODE_PRIVATE).getBoolean("alignWords", true)
    fun setEnabled(c: Context, on: Boolean) {
        c.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().putBoolean("alignWords", on).apply()
        switch = on
    }

    /** Downloads both files (resumable, checked against the pinned hashes). [onProgress] 0..1 over all bytes. */
    suspend fun download(c: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        var before = 0L
        for (p in PARTS) {
            val m = Download(p.url, p.sha256, p.bytes, File(dir(c), p.name))
            val base = before
            m.run { got -> onProgress(((base + got).toDouble() / BYTES).toFloat()) }
            before += p.bytes
        }
        onProgress(1f)
    }

    /** The CTC vocabulary (index = token id): blank, specials, word separator, then the letters. */
    val VOCAB: List<String> = listOf("<blk>", "<s>", "</s>", "<unk>", "|") +
        "TEANRSILDOMKGUVFHÄÅPÖBJCYXWZÉQ8259167340'".map { it.toString() }
    const val BLANK = 0
    const val SEP = 4
    /** Model frame: 320 samples at 16 kHz. */
    const val FRAME_S = 0.02

    /** A loaded model (close it; it holds about 1.3 GB). */
    class Session(c: Context) : AutoCloseable {
        private val env = Ort.env
        private val s = env.createSession(File(dir(c), "model.onnx").absolutePath, ai.onnxruntime.OrtSession.SessionOptions().apply {
            setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2 + 1).coerceIn(2, 6))
            setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
        })

        /** Letter log-probabilities, one row per 20 ms frame, for 16 kHz mono [pcm] (windows of 30 s, 1 s overlap). */
        suspend fun logProbs(pcm: FloatArray): Array<FloatArray> {
            val win = 30 * SpeechAudio.RATE
            val ctxS = SpeechAudio.RATE
            val hop = 320
            val frames = pcm.size / hop
            val out = arrayOfNulls<FloatArray>(frames)
            var a = 0
            while (a < pcm.size) {
                currentCoroutineContext().ensureActive()
                val from = (a - ctxS).coerceAtLeast(0)
                val to = minOf(pcm.size, a + win - ctxS)
                val n = to - from
                if (n < hop * 2) break
                val x = ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(pcm, from, n), longArrayOf(1, n.toLong()))
                val l = ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.LongBuffer.wrap(longArrayOf(n.toLong())), longArrayOf(1))
                try {
                    s.run(mapOf("input_values" to x, "input_lengths" to l)).use { r ->
                        @Suppress("UNCHECKED_CAST")
                        val lp = (r[0].value as Array<Array<FloatArray>>)[0]
                        // keep the frames from [a] on (the context before belongs to the previous window), up to the next window
                        val f0 = from / hop
                        for (k in lp.indices) {
                            val f = f0 + k
                            if (f * hop < a || f >= frames) continue
                            if (out[f] == null) out[f] = lp[k]
                        }
                    }
                } finally { x.close(); l.close() }
                a = to
            }
            val empty = FloatArray(VOCAB.size) { if (it == BLANK) 0f else -30f }
            return Array(frames) { out[it] ?: empty }
        }

        override fun close() = s.close()
    }

    /**
     * Words with exact times: [words] (Whisper's, seconds relative to [pcm]'s start) are aligned in blocks (split
     * where Whisper heard a pause, at most ~20 s each) inside a little more than their own time. A word without any
     * letter the model knows, or a block that can't be aligned, keeps Whisper's times.
     */
    suspend fun align(session: Session, pcm: FloatArray, words: List<SpeechLine>): List<SpeechLine> = withContext(Dispatchers.Default) {
        if (words.isEmpty() || pcm.size < SpeechAudio.RATE / 4) return@withContext words
        val lp = session.logProbs(pcm)
        val level = Level(pcm)
        val out = words.toMutableList()
        for (block in Ctc.blocks(words)) {
            currentCoroutineContext().ensureActive()
            val ws = block.map { words[it] }
            val f0 = ((ws.first().start - 0.6) / FRAME_S).toInt().coerceIn(0, lp.size)
            val f1 = ((ws.last().end + 0.6) / FRAME_S).toInt().coerceIn(f0, lp.size)
            val times = Ctc.align(lp, f0, f1, ws.map { it.text }) ?: continue
            val edges = level.refine(times.map { p -> p?.let { it.first * FRAME_S to it.second * FRAME_S } })
            for ((k, i) in block.withIndex()) {
                val e = edges[k] ?: continue
                out[i] = words[i].copy(start = e.first, end = maxOf(e.second, e.first + 0.02))
            }
        }
        out
    }

    /** [words] that may not be word for word what is said (condensed captions), with times: see [CaptionAnchors]. */
    internal suspend fun anchored(session: Session, pcm: FloatArray, words: List<SpeechLine>): HeardWords = withContext(Dispatchers.Default) {
        if (words.isEmpty() || pcm.size < SpeechAudio.RATE / 4) return@withContext HeardWords(words)
        val lp = session.logProbs(pcm)
        val level = Level(pcm)
        CaptionAnchors.place(lp, words) { level.refine(it) }
    }

    /**
     * Level in 5 ms steps (dB), for moving the edges to where the sound starts and dies away – the whole band, and the
     * treble above 2.5 kHz on its own: an s or the release of a t is quiet in the whole band but clear in the treble
     * (on Swedish speech at 20 dB SNR the worst tenth of the edges went from 72 to 31 ms at the starts, 86 to 55 at the ends).
     */
    class Level(pcm: FloatArray) {
        val hop = 80
        private val bands = arrayOf(db(pcm), db(highPass(pcm)))
        /** The whole band's level (kept for tests). */
        val db get() = bands[0]
        private val floors = bands.map { b -> if (b.isEmpty()) -120f else b.sortedArray()[b.size / 10] }

        private fun db(x: FloatArray) = FloatArray(x.size / hop) { i ->
            var s = 0.0
            for (j in i * hop until (i + 1) * hop) s += x[j] * x[j]
            (10 * log10(s / hop + 1e-12)).toFloat()
        }

        /** 4th-order Butterworth high-pass at [hz] (16 kHz sound), two biquads. */
        private fun highPass(x: FloatArray, hz: Double = 2500.0): FloatArray {
            var y = x
            for (q in doubleArrayOf(0.5412, 1.3066)) {
                val w = 2 * Math.PI * hz / SpeechAudio.RATE
                val cw = kotlin.math.cos(w); val al = kotlin.math.sin(w) / (2 * q)
                val a0 = 1 + al
                val b0 = ((1 + cw) / 2 / a0).toFloat(); val b1 = (-(1 + cw) / a0).toFloat(); val b2 = b0
                val a1 = (-2 * cw / a0).toFloat(); val a2 = ((1 - al) / a0).toFloat()
                val o = FloatArray(y.size)
                var x1 = 0f; var x2 = 0f; var y1 = 0f; var y2 = 0f
                for (i in y.indices) {
                    val v = b0 * y[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                    x2 = x1; x1 = y[i]; y2 = y1; y1 = v; o[i] = v
                }
                y = o
            }
            return y
        }

        /** A weak s or f is no louder than the noise in one 5 ms step, but it lasts: the mean power of [POOL] steps
         *  from step i on varies so little in steady noise that a few dB more is a sound. The band above 4 kHz is
         *  added here, where an s has its energy and white noise only half of its own. */
        private val weakBands = arrayOf(bands[0], bands[1], db(highPass(pcm, 4000.0)))
        private val pooled = weakBands.map { pool(it, POOL) }
        /** The band above 4 kHz over [LONG] steps, for the faint release of a stop (see [faintRelease]). */
        private val longTreble = pool(weakBands[2], LONG)

        /** Mean power (dB) of the [steps] steps from each step on. */
        private fun pool(b: FloatArray, steps: Int) = FloatArray((b.size - steps + 1).coerceAtLeast(0)) { i ->
            var s = 0.0
            for (j in i until i + steps) s += 10.0.pow(b[j] / 10.0)
            (10 * log10(s / steps)).toFloat()
        }

        private val pooledFloors = FloatArray(pooled.size)
        /** How far above the floor a pooled level must be: 3 dB in steady noise, up to the usual 8 dB in uneven noise
         *  (judged by how far the quietest steps spread). */
        private val margins = FloatArray(pooled.size)

        init {
            for ((c, p) in pooled.withIndex()) {
                val sorted = p.sortedArray()
                pooledFloors[c] = if (sorted.isEmpty()) -120f else sorted[sorted.size / 10]
                val spread = if (sorted.isEmpty()) 8f else pooledFloors[c] - sorted[sorted.size / 100]
                margins[c] = (1.5f + 3f * spread).coerceIn(3f, 8f)
            }
        }

        /** The pooled thresholds beside a word, from the noise in steps [from, to) there; null if there is no room to
         *  judge it. The place's own quietest moment counts, so louder noise in one part isn't taken for sound. */
        private fun weakThresholds(from: Int, to: Int, peaks: FloatArray): FloatArray? {
            if (to - from < POOL) return null
            return FloatArray(pooled.size) { c ->
                var low = Float.MAX_VALUE
                for (i in from..to - POOL) low = minOf(low, pooled[c][i])
                maxOf(peaks[c] - 30f, maxOf(pooledFloors[c], low + 0.5f) + margins[c])
            }
        }

        /** Whether the [POOL] steps from [i] on hold a sound, however weak. */
        private fun weak(i: Int, thr: FloatArray?) =
            thr != null && i >= 0 && i < pooled[0].size && pooled.indices.any { c -> pooled[c][i] > thr[c] }

        /**
         * The end of a stop's faint release after a word that ends at step [end], or null. A softly released t is only
         * a dB or two above the noise, too little for [weak], but it lasts: over [LONG] steps steady noise varies by
         * about 0.3 dB, so half the usual margin over the pause's own (median) noise is enough. Because the margin is
         * small the whole shape must be there: a silent closure, a short release, and quiet again before [hi]. With a
         * next word ([hasNext]) at [hi] the release must also lie nearer to this word. [peak] is the word's own peak
         * above 4 kHz.
         */
        private fun faintRelease(end: Int, hi: Int, hasNext: Boolean, peak: Float): Int? {
            val stop = minOf(hi, end + NEAR) - LONG // the last window that lies wholly in the pause
            val closed = end + CLOSURE_MIN
            if (stop < closed + LONG) return null
            val noise = longTreble.copyOfRange(end, stop + 1).apply { sort() }
            val thr = maxOf(peak - 30f, noise[noise.size / 2] + margins[2] / 2)
            if (longTreble[closed] > thr) return null // no closure: a tail or a background sound
            val first = (closed..minOf(stop, end + CLOSURE_MAX)).firstOrNull { longTreble[it] > thr } ?: return null
            // looked for a little past the longest release, so one weak moment doesn't pass for its end
            val last = (first..minOf(stop, first + RELEASE_MAX + LONG)).last { longTreble[it] > thr }
            if (last == stop || last - first >= RELEASE_MAX) return null // it goes on: background, or the next word's sound
            // a release this faint passes the threshold only when most of the window ([LONG_HELD]) holds it: the first
            // window ends that far into the release, the last one starts that far before its end
            val from = first + LONG - LONG_HELD; val to = last + LONG_HELD
            return to.takeIf { !hasNext || hi - to >= from - end }
        }

        /**
         * Each (start, end) in seconds moved outward, never past a neighbour:
         * 1. while either band stays within 30 dB of the word's own peak in it and 8 dB above its floor,
         * 2. on through a weak sound that lasts (a quiet s or f). One that runs into the neighbour or never ends is
         *    background or belongs to both words, and is left out,
         * 3. at the end, over the silent closure of a stop to its release (the t in "katt"), if the release is short
         *    and lies nearer to this word than to the next. A release too faint for that is looked for over a longer
         *    time ([faintRelease]).
         */
        fun refine(edges: List<Pair<Double, Double>?>): List<Pair<Double, Double>?> {
            val r = 1.0 * hop / SpeechAudio.RATE
            val n = bands[0].size
            val idx = edges.indices.filter { edges[it] != null }
            val starts = IntArray(idx.size) { (edges[idx[it]]!!.first / r).toInt().coerceIn(0, n) }
            val ends = IntArray(idx.size) { (edges[idx[it]]!!.second / r).toInt().coerceIn(starts[it], n) }
            val valid = BooleanArray(idx.size) { ends[it] > starts[it] }
            val a0 = starts.copyOf(); val b0 = ends.copyOf()
            val strong = arrayOfNulls<FloatArray>(idx.size)
            val after = arrayOfNulls<FloatArray>(idx.size)
            val treblePeaks = FloatArray(idx.size)
            fun sounds(i: Int, thr: FloatArray) = bands.indices.any { c -> bands[c][i] > thr[c] }

            for (j in idx.indices) {
                if (!valid[j]) continue
                var a = a0[j]; var b = b0[j]
                val lo = if (j > 0) b0[j - 1].coerceIn(0, a) else 0
                val hi = if (j + 1 < idx.size) a0[j + 1].coerceIn(b, n) else n
                val peaks = FloatArray(weakBands.size) { c ->
                    var peak = -200f
                    for (i in a until b) if (weakBands[c][i] > peak) peak = weakBands[c][i]
                    peak
                }
                val thr = FloatArray(bands.size) { c -> maxOf(peaks[c] - 30f, floors[c] + 8f) }
                val before = weakThresholds(maxOf(lo, a - NEAR), a, peaks)
                val behind = weakThresholds(b, minOf(hi, b + NEAR), peaks)
                strong[j] = thr; after[j] = behind; treblePeaks[j] = peaks[2]
                while (b < hi && sounds(b, thr)) b++
                while (a > lo && sounds(a - 1, thr)) a--
                // the pooled steps lie wholly outside the edge, so the word's own loud sound doesn't carry it outward
                var wb = b
                while (wb < hi && wb - b <= WEAK_MAX && (sounds(wb, thr) || weak(wb, behind))) wb++
                if (wb < hi && wb - b <= WEAK_MAX) b = wb
                var wa = a
                while (wa > lo && a - wa <= WEAK_MAX && (sounds(wa - 1, thr) || weak(wa - POOL, before))) wa--
                if (wa > lo && a - wa <= WEAK_MAX) a = wa
                starts[j] = a; ends[j] = b
            }

            for (j in idx.indices) {
                if (!valid[j]) continue
                val thr = strong[j]!!
                val hasNext = j + 1 < idx.size
                val hi = if (hasNext) starts[j + 1].coerceIn(ends[j], n) else n
                fun on(i: Int) = sounds(i, thr) || weak(i, after[j])
                val faint = faintRelease(ends[j], hi, hasNext, treblePeaks[j])
                val last = minOf(hi, ends[j] + CLOSURE_MAX + 1)
                var q = ends[j]
                while (q < last) {
                    if (!on(q)) { q++; continue }
                    val from = q
                    while (q < hi && q - from <= RELEASE_MAX && on(q)) q++
                    val own = q - from <= RELEASE_MAX && (!hasNext || (q < hi && hi - q >= from - ends[j]))
                    if (!own) break
                    ends[j] = q
                }
                // the long window is less exact: a release found above keeps its end unless only a part of it was heard
                // (the last long window starts at or after that end: steps from the end on are not in the word, so a
                // window that starts right at it holds only sound that was missed)
                if (faint != null && faint - ends[j] >= LONG_HELD) ends[j] = faint
            }

            val res = edges.toMutableList()
            for ((j, k) in idx.withIndex()) if (valid[j]) res[k] = starts[j] * r to ends[j] * r
            return res
        }

        private companion object {
            // in steps of 5 ms
            /** Steps in one pooled level (20 ms). */
            const val POOL = 4
            /** Steps in one long pooled level, for a faint release (50 ms). */
            const val LONG = 10
            /** Steps of a long window that must hold a faint release before it passes the threshold: a release 2.3 dB
             *  above the noise (0.7 of its power) against a threshold of 1.5–1.7 dB (0.4–0.5) needs 60–70 % of it. */
            const val LONG_HELD = 7
            /** The shortest closure before a faint release (40 ms). */
            const val CLOSURE_MIN = 8
            /** How far beside a word its noise is judged (1 s). */
            const val NEAR = 200
            /** The longest weak sound added to a word (350 ms). */
            const val WEAK_MAX = 70
            /** The longest closure before a stop's release (150 ms). */
            const val CLOSURE_MAX = 30
            /** The longest release with its breath (150 ms). */
            const val RELEASE_MAX = 30
        }
    }
}

/** CTC forced alignment (pure, testable): the letters of known words through per-frame log-probabilities. */
object Ctc {
    /** A word's letters as token ids (upper case; letters the model doesn't know are skipped). */
    fun tokens(word: String): IntArray = word.uppercase().mapNotNull { ch -> WordAligner.VOCAB.indexOf(ch.toString()).takeIf { it > WordAligner.SEP } }.toIntArray()

    /** Word indices in blocks: a new block after a pause of 0.7 s or more, or when a block reaches ~20 s. */
    fun blocks(words: List<SpeechLine>): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        var cur = ArrayList<Int>()
        for (i in words.indices) {
            if (cur.isNotEmpty()) {
                val prev = words[cur.last()]; val first = words[cur.first()]
                if (words[i].start - prev.end >= 0.7 || words[i].end - first.start > 20.0) { out += cur; cur = ArrayList() }
            }
            cur += i
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /**
     * The frames (start inclusive, end exclusive, absolute frame numbers) of each word in frames [f0, f1) of [lp], or
     * null if the words don't fit. A word without known letters gets null.
     */
    fun align(lp: Array<FloatArray>, f0: Int, f1: Int, words: List<String>): List<Pair<Int, Int>?>? =
        fit(lp, f0, f1, words)?.map { w -> w?.let { it.from to it.to } }

    /** A word's frames ([to] exclusive) and how well its letters are heard there: the mean of each one's best log-probability. */
    class Fit(val from: Int, val to: Int, val score: Float)

    /** [align] with each word's score. */
    fun fit(lp: Array<FloatArray>, f0: Int, f1: Int, words: List<String>): List<Fit?>? {
        val toks = ArrayList<Int>(); val owner = ArrayList<Int>()
        for ((k, w) in words.withIndex()) {
            val t = tokens(w)
            if (t.isEmpty()) continue
            if (toks.isNotEmpty()) { toks += WordAligner.SEP; owner += -1 }
            for (x in t) { toks += x; owner += k }
        }
        val n = f1 - f0
        val states = 2 * toks.size + 1
        if (toks.isEmpty() || n < toks.size) return null
        val lab = IntArray(states) { if (it % 2 == 0) WordAligner.BLANK else toks[it / 2] }
        val neg = -1e30f
        var prev = FloatArray(states) { neg }
        var cur = FloatArray(states)
        val back = Array(n) { ByteArray(states) }
        prev[0] = lp[f0][lab[0]]; prev[1] = lp[f0][lab[1]]
        for (t in 1 until n) {
            val row = lp[f0 + t]
            for (s in 0 until states) {
                var best = prev[s]; var k = 0
                if (s >= 1 && prev[s - 1] > best) { best = prev[s - 1]; k = 1 }
                if (s >= 2 && s % 2 == 1 && lab[s] != lab[s - 2] && prev[s - 2] > best) { best = prev[s - 2]; k = 2 }
                cur[s] = if (best <= neg) neg else best + row[lab[s]]
                back[t][s] = k.toByte()
            }
            val x = prev; prev = cur; cur = x
        }
        var s = if (prev[states - 1] >= prev[states - 2]) states - 1 else states - 2
        if (prev[s] <= neg / 2) return null
        val first = IntArray(words.size) { -1 }; val last = IntArray(words.size) { -1 }
        val peak = FloatArray(toks.size) { neg }
        for (t in n - 1 downTo 0) {
            if (s % 2 == 1) {
                peak[s / 2] = maxOf(peak[s / 2], lp[f0 + t][lab[s]])
                val w = owner[s / 2]
                if (w >= 0) { first[w] = f0 + t; if (last[w] < 0) last[w] = f0 + t + 1 }
            }
            s -= back[t][s]
        }
        val sum = FloatArray(words.size); val letters = IntArray(words.size)
        for ((i, w) in owner.withIndex()) if (w >= 0) { sum[w] += peak[i]; letters[w]++ }
        return words.indices.map { k -> if (first[k] >= 0) Fit(first[k], last[k], sum[k] / letters[k]) else null }
    }
}

/**
 * A resumable download of one pinned file (checked against its SHA-256). A whole .part (the last attempt stopped
 * between the download and the check or the rename) is checked and saved without asking the server again – F102: the
 * next attempt asked for the bytes after the file's end, the server's 416 failed it, and the file stayed stuck forever.
 * A 416 for a part that isn't whole means the server's file isn't the one asked for: the part is dropped.
 */
class Download(private val url: String, private val sha256: String, private val bytes: Long, private val out: File,
               private val open: (String) -> java.net.HttpURLConnection = { java.net.URL(it).openConnection() as java.net.HttpURLConnection }) {
    suspend fun run(onBytes: (Long) -> Unit) = withContext(Dispatchers.IO) {
        if (out.isFile && out.length() == bytes) { onBytes(bytes); return@withContext }
        val part = File(out.path + ".part")
        var have = if (part.isFile) part.length() else 0L
        if (have > bytes) { part.delete(); have = 0 }
        if (have < bytes) {
            val conn = open(url).apply {
                connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            try {
                val code = conn.responseCode
                if (code == 416) { part.delete(); error("the download couldn't go on from where it stopped – try again") }
                if (code != 200 && code != 206) error("server responded $code")
                if (code == 200) have = 0
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(part, have > 0).use { o ->
                        val buf = ByteArray(1 shl 16)
                        var n: Int
                        var last = 0L
                        while (input.read(buf).also { n = it } >= 0) {
                            currentCoroutineContext().ensureActive()
                            o.write(buf, 0, n); have += n
                            if (have - last > 1 shl 20) { last = have; onBytes(have) }
                        }
                        // flush to storage now (otherwise the file is written out in the background, and an
                        // interrupted download can leave one that looks complete but isn't)
                        o.fd.sync()
                    }
                }
            } finally { conn.disconnect() }
        }
        if (part.length() != bytes) error("download incomplete (${part.length()} of $bytes bytes)")
        // the pinned file, nothing else: a different file (a changed or tampered download) is deleted, not used
        if (!SpeechModels.sha256(part).equals(sha256, ignoreCase = true)) { part.delete(); error("the downloaded file is not the expected one – try again") }
        if (!part.renameTo(out)) error("could not save the file")
        onBytes(bytes)
    }
}
