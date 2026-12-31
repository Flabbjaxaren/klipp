package se.gendut.klipp

import se.gendut.klipp.engine.*
import se.gendut.klipp.TrackCoverageShadows.Film
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TrackCoverageShadows.Faces::class])
class K90cFaceFailureTest {
    @Before fun setUp() = TrackCoverageShadows.Film.reset()
    @After fun tearDown() = TrackCoverageShadows.Film.reset()

    @Test fun gpuFailureIsWrapped() {
        val e = failingLook(gpu = true)
        assertEquals(FaceCompute.GpuFailure::class.java, e.javaClass)
        assertCause(e.cause!!)
    }

    @Test fun cpuFailurePassesThrough() = assertCause(failingLook(gpu = false))

    private fun assertCause(e: Throwable) {
        assertEquals(IllegalStateException::class.java, e.javaClass)
        assertEquals("the GPU gave up", e.message)
    }

    private fun failingLook(gpu: Boolean): Throwable {
        TrackCoverageStage.film { listOf(TrackCoverageStage.box(0.25, 0.5)) }
        return Film.picture(0).use { img ->
            val p = img.planes[0]
            val pic = FacePicture(p.buffer, p.buffer.position(), p.rowStride, p.pixelStride, 320, 180, 0, 320, 180)
            FaceLandmarks(RuntimeEnvironment.getApplication(), 320, 180, gpu).use { lm ->
                Film.landmarkerFailsAt = 1
                val e = assertThrows(RuntimeException::class.java) { lm.look(pic, FaceFollow.Request(80.0, 90.0, 100.0, null)) }
                assertEquals(0, Film.landmarkerFailsAt)
                e
            }
        }
    }
}
