@file:Suppress("FunctionName", "TestFunctionName", "UNUSED_PARAMETER")

package se.gendut.klipp

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtSession
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.WordAligner
import se.gendut.klipp.engine.speechCoverageProbs
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The word-edge model behind ONNX Runtime, answered by the test: how many samples each window had, and its rows. */
internal object K90SpeechOrt {
    val windows = CopyOnWriteArrayList<Int>()
    val closed = AtomicInteger()
    /** The rows for window [number] (from 1) of [samples]. */
    @Volatile var rows: (number: Int, samples: Int) -> Array<FloatArray> = { _, n -> speechCoverageProbs(n / 320) }

    fun reset() { windows.clear(); closed.set(0); rows = { _, n -> speechCoverageProbs(n / 320) } }

    /** What the model gives back: one value, [rows] in a batch of one. */
    fun result(rows: Array<FloatArray>): OrtSession.Result {
        val batch = arrayOf(rows)
        val value = Proxy.newProxyInstance(OnnxValue::class.java.classLoader, arrayOf(OnnxValue::class.java)) { _, m, _ ->
            when (m.name) { "getValue" -> batch; "isClosed" -> false; "toString" -> "rows"; else -> null }
        } as OnnxValue
        // (the constructor is the library's own: its arguments are given by their types)
        val make = OrtSession.Result::class.java.declaredConstructors.first { c -> c.parameterTypes.any { it == Array<OnnxValue>::class.java } }
        make.isAccessible = true
        return make.newInstance(*make.parameterTypes.map<Class<*>, Any> { t ->
            when (t) {
                Array<String>::class.java -> arrayOf("logits")
                Array<OnnxValue>::class.java -> arrayOf(value)
                BooleanArray::class.java -> booleanArrayOf(true)
                else -> error("unknown argument of ONNX Runtime's Result: $t")
            }
        }.toTypedArray()) as OrtSession.Result
    }
}

/** ONNX Runtime's libraries exist for phones only: nothing to load here. */
@Implements(className = "ai.onnxruntime.OnnxRuntime", isInAndroidSdk = false)
internal class K90SpeechOrtLibrary {
    companion object {
        @JvmStatic @Implementation fun init() {}
    }
}

@Implements(OrtSession::class, isInAndroidSdk = false)
internal class K90SpeechOrtSession {
    @Implementation fun getInputNames(api: Long, session: Long, allocator: Long): Array<String> = arrayOf("input_values", "input_lengths")
    @Implementation fun getOutputNames(api: Long, session: Long, allocator: Long): Array<String> = arrayOf("logits")

    @Implementation fun run(inputs: Map<String, OnnxTensorLike>): OrtSession.Result {
        val shape = (inputs.getValue("input_values") as OnnxTensor).info.shape
        check(shape[0] == 1L && (inputs.getValue("input_lengths") as OnnxTensor).info.shape.contentEquals(longArrayOf(1))) { "one sound at a time" }
        K90SpeechOrt.windows += shape[1].toInt()
        return K90SpeechOrt.result(K90SpeechOrt.rows(K90SpeechOrt.windows.size, shape[1].toInt()))
    }

    @Implementation fun close() { K90SpeechOrt.closed.incrementAndGet() }
}

/** The word-edge model's own code: a long sound in overlapping windows, one row per 20 ms, each from the right window. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], instrumentedPackages = ["ai.onnxruntime"], shadows = [K90SpeechOrtLibrary::class, K90SpeechOrtSession::class])
class K90SpeechModelTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val second = 16_000

    @Before fun setUp() = K90SpeechOrt.reset()

    @After fun tearDown() {
        K90SpeechOrt.reset()
        WordAligner.delete(ctx)
    }

    private fun probs(samples: Int): Array<FloatArray> = WordAligner.Session(ctx).use { s -> runBlocking { s.logProbs(FloatArray(samples)) } }

    /** Rows that say which window they are of and their place in it. */
    private fun marked(extra: Int) { K90SpeechOrt.rows = { w, n -> Array(n / 320 + extra) { k -> floatArrayOf(w.toFloat(), k.toFloat()) } } }

    private fun Array<FloatArray>.at(frame: Int) = this[frame][0].toInt() to this[frame][1].toInt()

    @Test fun aLongSoundIsReadInWindowsWithASecondOfContext() {
        marked(0)
        val r = probs(60 * second)
        assertEquals(listOf(29 * second, 30 * second, 3 * second), K90SpeechOrt.windows.toList())
        assertEquals(3000, r.size)
        assertEquals(1 to 0, r.at(0))
        assertEquals(1 to 1449, r.at(1449))
        // the second window begins a second earlier: its first 50 rows are context, the first window's
        assertEquals(2 to 50, r.at(1450))
        assertEquals(2 to 1499, r.at(2899))
        assertEquals(3 to 50, r.at(2900))
        assertEquals(3 to 149, r.at(2999))
        assertEquals(1, K90SpeechOrt.closed.get())
    }

    /** The model's last row is often missing (its filters need the whole frame): silence there, not another row's letters. */
    @Test fun aRowTheModelDoesNotGiveIsSilence() {
        marked(-1)
        val r = probs(60 * second)
        val silence = FloatArray(WordAligner.VOCAB.size) { if (it == WordAligner.BLANK) 0f else -30f }
        for (f in listOf(1449, 2899, 2999)) assertArrayEquals("frame $f", silence, r[f], 0f)
        assertEquals(1 to 1448, r.at(1448))
        assertEquals(2 to 50, r.at(1450))
    }

    @Test fun rowsPastTheSoundsEndAreDropped() {
        marked(5)
        val r = probs(2 * second + 100)
        assertEquals(100, r.size)
        assertEquals(1 to 99, r.at(99))
    }

    @Test fun aSoundTooShortForTheModelIsNotAskedAbout() {
        assertEquals(0, probs(0).size)
        val one = probs(639)
        assertEquals(1, one.size)
        assertEquals(0f, one[0][WordAligner.BLANK], 0f)
        assertEquals(-30f, one[0][WordAligner.SEP], 0f)
        assertTrue(K90SpeechOrt.windows.isEmpty())
        probs(640)
        assertEquals(listOf(640), K90SpeechOrt.windows.toList())
    }

    @Test fun aFailureInTheModelIsToldAndItCanStillBeClosed() {
        K90SpeechOrt.rows = { w, n -> if (w == 2) error("out of memory") else speechCoverageProbs(n / 320) }
        val e = assertThrows(IllegalStateException::class.java) { probs(60 * second) }
        assertEquals("out of memory", e.message)
        assertEquals("nothing is asked after it", 2, K90SpeechOrt.windows.size)
        assertEquals(1, K90SpeechOrt.closed.get())
    }

    @Test fun aCallOffStopsBeforeTheNextWindow() = runBlocking {
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        K90SpeechOrt.rows = { _, n -> asked.countDown(); go.await(30, TimeUnit.SECONDS); speechCoverageProbs(n / 320) }
        WordAligner.Session(ctx).use { s ->
            val job = launch(Dispatchers.Default) { s.logProbs(FloatArray(60 * second)) }
            assertTrue(asked.await(30, TimeUnit.SECONDS))
            job.cancel()
            go.countDown()
            job.cancelAndJoin()
        }
        assertEquals(1, K90SpeechOrt.windows.size)
        assertEquals(1, K90SpeechOrt.closed.get())
    }

    @Test fun aWordIsPlacedWhereTheModelHearsItsLetters() {
        K90SpeechOrt.rows = { _, n -> speechCoverageProbs(n / 320, 25 to "hej") }
        val pcm = FloatArray(2 * second)
        val heard = listOf(SpeechLine(0.3, 0.6, "Hej"))
        WordAligner.Session(ctx).use { s ->
            val w = runBlocking { WordAligner.align(s, pcm, heard) }.single()
            assertEquals("Hej", w.text)
            assertEquals(0.50, w.start, 0.006)
            assertEquals(0.56, w.end, 0.006)
            // nothing to place, or too short a sound to place it in: the model isn't asked
            K90SpeechOrt.windows.clear()
            val none = runBlocking { WordAligner.anchored(s, pcm, emptyList()) }
            assertTrue(none.words.isEmpty() && none.uncertain.isEmpty())
            assertEquals(heard, runBlocking { WordAligner.anchored(s, FloatArray(second / 4 - 1), heard) }.words)
            assertEquals(heard, runBlocking { WordAligner.align(s, FloatArray(second / 4 - 1), heard) })
            assertTrue(K90SpeechOrt.windows.isEmpty())
        }
    }
}
