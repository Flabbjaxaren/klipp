package se.gendut.klipp

import se.gendut.klipp.engine.PersonDetector
import android.graphics.Bitmap
import android.graphics.RectF
import androidx.test.core.app.ApplicationProvider
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.components.containers.Detection
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@Implements(value = ObjectDetector::class, isInAndroidSdk = false)
class ScoreDetectorShadow {
    companion object {
        var found: List<Detection> = emptyList()
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation
        fun createFromOptions(c: android.content.Context, o: ObjectDetector.ObjectDetectorOptions): ObjectDetector =
            TrackCoverageShadows.Persons.createFromOptions(c, o)
    }
    @Implementation fun close() {}
    @Implementation fun detect(image: MPImage): ObjectDetectorResult = object : ObjectDetectorResult() {
        override fun timestampMs(): Long = 0L
        override fun detections(): List<Detection> = found
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ScoreDetectorShadow::class])
class K90cDetectionScoresTest {
    private fun found(rect: RectF, vararg scores: Float) =
        Detection.create(scores.map { Category.create(it, 0, "person", "") }, rect)

    @Test fun dropsEmptyPicksHighestAndClips() {
        ScoreDetectorShadow.found = listOf(
            found(RectF(10f, 20f, 50f, 100f)),
            found(RectF(-10f, 20f, 50f, 250f), 0.9f, 0.6f, 0.7f),
            found(RectF(50f, -40f, 120f, 100f), 0.6f, 0.8f, 0.7f),
            found(RectF(10f, 20f, 60f, 120f), 0.6f, 0.7f, 0.95f),
        )
        val bitmap = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        val boxes = try {
            PersonDetector(ApplicationProvider.getApplicationContext()).use { it.detect(bitmap) }
        } finally {
            ScoreDetectorShadow.found = emptyList()
            bitmap.recycle()
        }
        val actual = boxes.flatMap { listOf(it.l, it.t, it.r, it.b, it.score) }
        val expected = listOf(
            0f, .1f, .5f, 1f, .9f,
            .5f, 0f, 1f, .5f, .8f,
            .1f, .1f, .6f, .6f, .95f,
        )
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, 0.0001f) }
    }
}
