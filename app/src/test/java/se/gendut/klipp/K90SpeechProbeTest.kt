package se.gendut.klipp

import android.media.MediaFormat
import androidx.activity.ComponentActivity
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*
import se.gendut.klipp.engine.SpeechCoverageNative as Native

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SpeechCoverageDecoders::class])
class K90SpeechProbeTest {
    private val previous = McpBridge.activity
    private val dir = File(System.getProperty("java.io.tmpdir"), "k90-run-${System.nanoTime()}").apply { mkdirs() }

    @Before fun setUp() {
        Native.reset()
        Native.decoder = { SpeechCoverageDecoder(MediaFormat()) }
        AudioStreams.probeForTest = { listOf(1) }
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
    }

    @After fun tearDown() {
        McpBridge.activity = previous
        speechCoverageForgetAudio()
        Native.reset()
        dir.deleteRecursively()
    }

    private fun wav(seconds: Int = 1, level: (Int) -> Float) =
        speechCoverageWav(File(dir, "${System.nanoTime()}.wav"), 16_000, seconds * 16_000) { i, _ -> level(i) }

    private fun args(f: File) = JSONObject().put("path", f.absolutePath)

    private fun call(a: JSONObject): JSONObject {
        val out = K75BridgeCalls.function("speechAudio", JSONObject::class.java)
            .invoke(McpBridge, a) as JSONArray
        return JSONObject(out.getJSONObject(0).getString("text"))
    }

    private fun assertOnsets(r: JSONObject, vararg expected: Double) {
        val on = r.getJSONArray("onsets")
        assertEquals(on.toString(), expected.size, on.length())
        expected.forEachIndexed { i, t -> assertEquals(t, on.getDouble(i), 0.0001) }
    }

    private fun twoTones() = wav { if (it in 1600 until 3200 || it in 8000 until 9600) 0.5f else 0f }

    @Test fun defaultsFindTwoTones() {
        val r = call(args(twoTones()))
        assertOnsets(r, 0.1, 0.5)
        assertEquals(1.0, r.getDouble("seconds"), 0.001)
        assertEquals("REGULAR", r.getString("timing"))
    }

    @Test fun longerQuietJoinsTheTones() {
        assertOnsets(call(args(twoTones()).put("quiet_ms", 400)), 0.1)
    }

    @Test fun thresholdIsInclusiveAndQuietHasAnExactEdge() {
        // 2400 silent samples before 2401, only 2399 before 4801.
        val f = wav { if (it == 0 || it == 2401 || it == 4801) 0.25f else 0f }
        assertOnsets(call(args(f).put("threshold", 0.25)), 0.0, 2401 / 16_000.0)
        assertOnsets(call(args(f).put("threshold", 0.2501)))
    }

    @Test fun defaultThresholdSeparatesLowFromAudible() {
        val f = wav { when (it) { 1600 -> 0.09f; 8000 -> 0.11f; else -> 0f } }
        assertOnsets(call(args(f)), 0.5)
    }

    @Test fun silenceHasNoOnsets() {
        val r = call(args(wav { 0f }))
        assertOnsets(r)
        assertEquals(1.0, r.getDouble("seconds"), 0.001)
    }

    @Test fun onsetsAreRelativeToFrom() {
        val f = wav(2) { if (it in 16_000 until 17_600) 0.5f else 0f }
        val r = call(args(f).put("from", 0.75).put("to", 1.5))
        assertOnsets(r, 0.25) // absolute time is 1.0
        assertEquals(0.75, r.getDouble("seconds"), 0.001)
        // Starting inside the tone counts as an onset at zero.
        assertOnsets(call(args(f).put("from", 1.05).put("to", 1.5)), 0.0)
    }

    private fun failure(a: JSONObject): String {
        val e = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { call(a) }
        return e.targetException.message.orEmpty()
    }

    @Test fun noActivityIsReported() {
        McpBridge.activity = null
        assertTrue(failure(args(twoTones())).contains("no activity"))
    }

    @Test fun missingPathIsReported() {
        assertTrue(failure(JSONObject()).contains("path"))
    }
}
