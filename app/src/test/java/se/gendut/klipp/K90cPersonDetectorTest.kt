package se.gendut.klipp

import android.graphics.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.PersonDetector

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [TrackCoverageShadows.Persons::class])
class K90cPersonDetectorTest {
    @Test fun rgb565() = check(Bitmap.Config.RGB_565)
    @Test fun argb8888() = check(Bitmap.Config.ARGB_8888)

    private fun check(config: Bitmap.Config) {
        TrackCoverageShadows.Film.detectorFails = false
        TrackCoverageShadows.Film.onDetect = null
        val picture = Bitmap.createBitmap(512, 512, config)
        val detector = PersonDetector(RuntimeEnvironment.getApplication())
        try {
            val canvas = Canvas(picture).apply { drawColor(Color.BLACK) }
            val white = Paint().apply { color = Color.WHITE }
            canvas.drawRect(Rect(0, 0, 2, 100), white) // 2 px bred
            canvas.drawRect(Rect(412, 0, 512, 2), white) // 2 px hög
            canvas.drawRect(Rect(384, 256, 512, 512), white)
            val (x0, y0, x1, y1, score) = detector.detect(picture).single()
            assertArrayEquals(floatArrayOf(0.75f, 0.5f, 1f, 1f), floatArrayOf(x0, y0, x1, y1), 0.002f)
            assertEquals(0.9f, score, 0.0001f)
            assertFalse(picture.isRecycled)
        } finally {
            detector.close()
            picture.recycle()
        }
    }
}
