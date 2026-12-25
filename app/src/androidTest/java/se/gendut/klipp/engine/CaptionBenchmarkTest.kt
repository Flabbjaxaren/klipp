package se.gendut.klipp.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opt in with -e variant A|A0|B|C|D. Run one fresh process per measurement, using the same mono F32 input. */
@RunWith(AndroidJUnit4::class)
class CaptionBenchmarkTest {
    @Test fun compare() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val variant = InstrumentationRegistry.getArguments().getString("variant").orEmpty()
        assumeTrue(variant in listOf("A", "A0", "B", "C", "D"))
        val fixtures = File(ctx.filesDir, "subtitle-fixtures")
        val audio = File(fixtures, "bench.f32")
        require(audio.length() in 4..(300L * 16000 * 4))
        val pcm = FloatArray((audio.length() / 4).toInt())
        ByteBuffer.wrap(audio.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(pcm)
        val sub = variant == "C" || variant == "D"
        val m = SpeechChoice.captionModel("sv", 1, sub)
        val model = if (sub) File(fixtures, m.fileName) else SpeechModels.file(ctx, m)
        val dtw = m.dtw
        val start = System.nanoTime()
        check(Whisper.available)
        val handle = Whisper.nativeInit(model.path, dtw?.heads)
        check(handle != 0L)
        val result = try {
            val vad = requireNotNull(SpeechModels.vad(ctx))
            val threads = (Runtime.getRuntime().availableProcessors() / 2 + 1).coerceIn(2, 6)
            val json = checkNotNull(Whisper.nativeTranscribe(handle, pcm, "sv", threads, 1, null, vad,
                dtw?.startMs ?: 0, dtw?.endMs ?: 0, dtw?.startCharMs ?: 0, dtw?.endCharMs ?: 0, false, null))
            val raw = SpeechText.words(json.toString(Charsets.UTF_8), 0.0)
            if (variant == "D") WordAligner.Session(ctx).use { WordAligner.anchored(it, pcm, raw) }
            else HeardWords(raw)
        } finally {
            Whisper.nativeFree(handle)
        }
        val words = result.words
        val duration = pcm.size / 16000.0
        val lines = if (variant.startsWith("A")) {
            SpeechText.tidy(SpeechText.group(if (variant == "A") SpeechText.clean(words) else words))
        } else CaptionSegmenter.generate(words, CaptionProfile.TV, "sv", 25.0, duration, uncertain = result.uncertain).lines
        val seconds = (System.nanoTime() - start) / 1e9
        val peak = File("/proc/self/status").useLines { seq -> seq.first { it.startsWith("VmHWM:") }.filter(Char::isDigit).toLong() }
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.zipWithNext().all { (a, b) -> a.end <= b.start + 1e-6 })
        fun list(items: List<SpeechLine>) = JSONArray().apply {
            for (l in items) put(JSONArray().put(l.start).put(l.end).put(l.text))
        }
        val summary = JSONObject().put("seconds", seconds).put("peakKiB", peak).put("duration", duration)
            .put("lines", list(lines)).put("words", list(words)).put("uncertain", result.uncertain.size)
        File(fixtures, "result-$variant.json").writeText(summary.toString())
    }
}
