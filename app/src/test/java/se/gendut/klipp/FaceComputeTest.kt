package se.gendut.klipp

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.FaceCompute.Mode
import se.gendut.klipp.engine.FaceCompute.Path

/**
 * Face analysis runs on the GPU first and falls back to the CPU ([FaceCompute.gpuFirst]): a GPU failure runs the whole
 * analysis again on the CPU, from the start, and is remembered; a cancel ends it; no face found is a result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FaceComputeTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val calls = ArrayList<Boolean>()
    private var restarts = 0

    @Before fun reset() {
        FaceCompute.setMode(ctx, Mode.AUTO)
        FaceCompute.fault = null
    }

    @After fun clean() = FaceCompute.setMode(ctx, Mode.AUTO)

    private fun gpuFails(stage: String = "run") = FaceCompute.GpuFailure(stage, RuntimeException("delegate error"))

    private fun <T> analyse(follow: suspend (Boolean) -> T): T = runBlocking {
        FaceCompute.gpuFirst(ctx, { restarts++ }) { gpu, _ -> calls += gpu; follow(gpu) }
    }

    @Test fun theGpuIsTriedFirstAndAWorkingGpuIsAllThatRuns() {
        assertEquals("gpu", analyse { gpu -> if (gpu) "gpu" else "cpu" })
        assertEquals(listOf(true), calls)
        assertEquals(0, restarts)
        assertEquals(Path.GPU, FaceCompute.last!!.path)
        assertEquals("done", FaceCompute.last!!.outcome)
        assertNull(FaceCompute.gpuFailure)
    }

    @Test fun aGpuFailureRunsTheWholeAnalysisAgainOnTheCpuAndIsRemembered() {
        shadowOf(Looper.getMainLooper()).idle()
        val told = FaceCompute.fallbacks
        val r = analyse { gpu -> if (gpu) throw gpuFails() else "cpu" }
        assertEquals("cpu", r)
        assertEquals(listOf(true, false), calls)
        assertEquals("the caller drops what the GPU run gave it", 1, restarts)
        assertEquals(Path.CPU, FaceCompute.last!!.path)
        assertNotNull(FaceCompute.last!!.fellBack)
        assertNotNull(FaceCompute.gpuFailure)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("told once", told + 1, FaceCompute.fallbacks)
        // the next analysis goes straight to the CPU: no GPU try after the same failure
        calls.clear()
        analyse { gpu -> if (gpu) "gpu" else "cpu" }
        assertEquals(listOf(false), calls)
        assertNull(FaceCompute.last!!.fellBack)
    }

    @Test fun aFailureAtStartUpFallsBackToo() {
        assertEquals("cpu", analyse { gpu -> if (gpu) throw gpuFails("init") else "cpu" })
        assertEquals(listOf(true, false), calls)
    }

    @Test fun noFaceFoundIsAResultNotAFailure() {
        val r = analyse { emptyList<Int>() }
        assertTrue(r.isEmpty())
        assertEquals(listOf(true), calls)
        assertNull(FaceCompute.gpuFailure)
    }

    @Test fun aCancelEndsTheAnalysisWithoutACpuRun() = runBlocking {
        val job = launch {
            FaceCompute.gpuFirst(ctx, { restarts++ }) { gpu, _ ->
                calls += gpu
                // the GPU call fails as the analysis is cancelled: the cancel wins
                currentCoroutineContext().cancel()
                throw gpuFails()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(true), calls)
        assertEquals(0, restarts)
        assertNull("a cancel isn't a GPU failure", FaceCompute.gpuFailure)
        assertEquals("cancelled", FaceCompute.last!!.outcome)
    }

    @Test fun anotherFailureIsTheAnalysisOwnAndIsNotRunAgain() {
        try {
            analyse<String> { throw IllegalStateException("no video in the file") }
            fail()
        } catch (e: IllegalStateException) {
            assertEquals("no video in the file", e.message)
        }
        assertEquals(listOf(true), calls)
        assertNull(FaceCompute.gpuFailure)
        assertEquals("failed", FaceCompute.last!!.outcome)
    }

    @Test fun theCpuSettingNeverTriesTheGpu() {
        FaceCompute.setMode(ctx, Mode.CPU)
        analyse { gpu -> if (gpu) "gpu" else "cpu" }
        assertEquals(listOf(false), calls)
    }

    @Test fun aSecondAnalysisWhileTheGpuIsBusyRunsOnTheCpu() = runBlocking {
        var inner: List<Boolean>? = null
        FaceCompute.gpuFirst(ctx, {}) { gpu, _ ->
            calls += gpu
            // (another analysis started meanwhile)
            val c2 = ArrayList<Boolean>()
            FaceCompute.gpuFirst(ctx, {}) { g2, _ -> c2 += g2 }
            inner = c2
        }
        assertEquals(listOf(true), calls)
        assertEquals(listOf(false), inner)
        // and the GPU is free again afterwards
        calls.clear()
        FaceCompute.gpuFirst(ctx, {}) { gpu, _ -> calls += gpu }
        assertEquals(listOf(true), calls)
    }

    @Test fun aRememberedFailureHoldsForThisVersionAndIsForgottenWhenTheSettingChanges() {
        analyse { gpu -> if (gpu) throw gpuFails() else "cpu" }
        val why = FaceCompute.gpuFailure
        assertNotNull(why)
        FaceCompute.init(ctx)
        assertEquals("kept over a restart of the app", why, FaceCompute.gpuFailure)
        FaceCompute.setMode(ctx, Mode.AUTO)
        assertNull(FaceCompute.gpuFailure)
        assertTrue(FaceCompute.gpuFirst())
        // a failure remembered by another app version or system build is forgotten
        ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().putString("faceGpuFailed", "1|other/build|GPU run: x").apply()
        FaceCompute.init(ctx)
        assertNull(FaceCompute.gpuFailure)
    }

    @Test fun theSettingIsKept() {
        FaceCompute.setMode(ctx, Mode.CPU)
        FaceCompute.init(ctx)
        assertEquals(Mode.CPU, FaceCompute.mode)
        FaceCompute.setMode(ctx, Mode.AUTO)
        FaceCompute.init(ctx)
        assertEquals(Mode.AUTO, FaceCompute.mode)
    }

    @Test fun faultsCanOnlyBeInjectedInTestBuilds() {
        FaceCompute.fault = "init"
        assertEquals(BuildConfig.TEST_HOOKS, FaceCompute.injected(true, "init", 0))
        FaceCompute.fault = "run:3"
        assertEquals(BuildConfig.TEST_HOOKS, FaceCompute.injected(true, "run", 3))
        assertFalse("never on the CPU", FaceCompute.injected(false, "run", 3))
        assertFalse(FaceCompute.injected(true, "run", 2))
    }

    @Test fun theReasonShownIsShort() {
        val long = "internal: CalculatorGraph::Run() failed: \nCalculator::Process() for node \"" + "x".repeat(300) +
            "\" failed: [GL_INVALID_ENUM]: An unacceptable value is specified for an enumerated argument.: glGetBufferParameteri64v in external/litert/tflite/delegates/gpu/gl/gl_buffer.cc:51"
        val r = FaceCompute.reason(FaceCompute.GpuFailure("run", RuntimeException(long)))
        assertTrue(r, r.startsWith("GPU run: [GL_INVALID_ENUM]"))
        assertTrue(r.length <= 120)
        assertEquals("GPU init: delegate error", FaceCompute.reason(gpuFails("init").let { FaceCompute.GpuFailure("init", RuntimeException("delegate error")) }))
    }
}
