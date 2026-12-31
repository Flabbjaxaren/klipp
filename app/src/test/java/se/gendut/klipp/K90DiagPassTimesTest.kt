package se.gendut.klipp

import android.opengl.GLES20
import androidx.media3.effect.KlippPrecision
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.PassTimes
import java.lang.reflect.InvocationTargetException

/** A GPU that only tells when it was waited for. */
@Implements(GLES20::class)
class K90DiagGlFinish {
    companion object {
        val events = ArrayList<String>()
        @JvmStatic @Implementation fun glFinish() { events.add("finish") }
    }
}

/** The diagnostics' stage times: what is measured, and the lines made of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90DiagGlFinish::class])
class K90DiagPassTimesTest {
    private val lastAt = PassTimes::class.java.getDeclaredField("lastAt").apply { isAccessible = true }
    private val enabled = PassTimes.enabled
    private val size = PassTimes.size
    private val shown = KlippPrecision.framesShown
    private val late = KlippPrecision.framesLate
    private val events = K90DiagGlFinish.events

    private fun reset(on: Boolean, picture: String?) {
        events.clear()
        PassTimes.resetCounts()
        PassTimes.enabled = on
        PassTimes.size = picture
        lastAt.setLong(PassTimes, 0L)
    }
    @Before fun setUp() = reset(true, null)
    @After fun tearDown() { reset(enabled, size); KlippPrecision.framesShown = shown; KlippPrecision.framesLate = late }

    /** The compiled method itself (Kotlin callers get a copy of its body, which says nothing of the one in the class). */
    private fun measure(kind: String, block: () -> Unit) {
        try { PassTimes::class.java.methods.single { it.name == "measure" }.invoke(PassTimes, kind, block) }
        catch (e: InvocationTargetException) { throw e.targetException }
    }

    /** The lines when the last ones are a thousand seconds old: long enough that the test's own time doesn't show. */
    private fun later(): String { lastAt.setLong(PassTimes, System.nanoTime() - 1_000_000_000_000L); return PassTimes.describe() }
    private fun n(v: Double) = "%.1f".format(v)

    @Test fun aStageIsTimedBetweenTwoWaitsForTheGpuOnlyWithDiagnosticsOpen() {
        measure("k90 film") { events.add("draw") }
        assertEquals(listOf("finish", "draw", "finish"), events)
        PassTimes.enabled = false
        measure("k90 film") { events.add("draw again") }
        assertEquals(listOf("finish", "draw", "finish", "draw again"), events)
        assertEquals(mapOf("k90 film" to 1L), PassTimes.counts())
    }

    @Test fun aStageThatFailsIsStillCountedAndItsErrorComesThrough() {
        val lost = IllegalStateException("context lost")
        assertSame(lost, runCatching { measure("k90 film") { events.add("draw"); throw lost } }.exceptionOrNull())
        assertEquals(listOf("finish", "draw", "finish"), events)
        assertEquals(mapOf("k90 film" to 1L), PassTimes.counts())
    }

    @Test fun theLinesTellRatesTimesAndStagesDrawnSeveralTimesAFrame() {
        KlippPrecision.framesShown = 100
        KlippPrecision.framesLate = 5
        PassTimes.record("k90 idle", 1.0)
        assertEquals("nothing to compare with yet", "", PassTimes.describe())
        KlippPrecision.framesShown = 100 + 30_000
        KlippPrecision.framesLate = 5 + 2_000
        repeat(30_000) { PassTimes.record("k90 a", 10.0) }
        repeat(90_000) { PassTimes.record("k90 b", 2.0) }
        PassTimes.noteSize(1920, 1080)
        // (no picture sizes)
        PassTimes.noteSize(0, 720)
        PassTimes.noteSize(1280, 0)
        val text = later()
        assertEquals("frames out: ${n(30.0)}/s, ${n(2.0)}/s too late (dropped)\n" +
            "GPU stages: k90 a ${n(10.0)} ms, k90 b ${n(2.0)} ms ×3 (image 1920×1080)\n", text)
        // asked again at once: the same lines, whatever has happened since
        KlippPrecision.framesShown += 500
        assertEquals(text, PassTimes.describe())
    }

    @Test fun aNewTimeMovesTheShownOneAFifthOfTheWay() {
        PassTimes.describe()
        PassTimes.record("k90 smooth", 10.0)
        PassTimes.record("k90 smooth", 20.0)
        // no frame came out: no count per frame, and no size is known
        assertEquals("frames out: ${n(0.0)}/s\nGPU stages: k90 smooth ${n(12.0)} ms\n", later())
        assertEquals("no stage since the last lines", "frames out: ${n(0.0)}/s\n", later())
        PassTimes.enabled = false
        assertEquals("frames out: ${n(0.0)}/s\nstage times: measured while diagnostics are open\n", later())
    }
}
