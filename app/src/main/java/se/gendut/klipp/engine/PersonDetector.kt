package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.max

/**
 * Finds the persons in a picture: MediaPipe's object detector with EfficientDet-Lite0 (assets/[MODEL], COCO – only
 * "person" is asked for), on the phone. A person seen from behind or far away is found too – there needn't be a face
 * (see [PersonFollow]). One detector per thread; [close] it.
 */
class PersonDetector(context: Context) : java.io.Closeable {
    private val detector: ObjectDetector = ObjectDetector.createFromOptions(
        context,
        ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.IMAGE)
            .setMaxResults(12)
            .setScoreThreshold(MIN_SCORE)
            .setCategoryAllowlist(listOf("person"))
            .build(),
    )
    private var square: Bitmap? = null
    private var pixels = IntArray(0)

    /** The persons in [picture] (upright), as fractions of it. */
    fun detect(picture: Bitmap): List<PersonBox> {
        val src = if (picture.config == Bitmap.Config.ARGB_8888) picture else picture.copy(Bitmap.Config.ARGB_8888, false)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        return detector.detect(BitmapImageBuilder(src).build()).detections().mapNotNull { d ->
            val b = d.boundingBox()
            val score = d.categories().maxOfOrNull { it.score() } ?: return@mapNotNull null
            box(b.left / w, b.top / h, b.right / w, b.bottom / h, score)
        }
    }

    /**
     * The persons in a decoded frame's luma (see [FacePicture]; grey is enough to find a person): the frame is put into
     * a square of [SIDE] px – the detector's own shape, so nothing is squeezed – and the boxes brought back to the frame.
     */
    fun detect(pic: FacePicture): List<PersonBox> {
        val bmp = square ?: Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888).also { square = it; pixels = IntArray(SIDE * SIDE) }
        val side = max(pic.w, pic.h).toDouble()
        pic.crop(pic.w / 2.0, pic.h / 2.0, side, SIDE, pixels)
        bmp.setPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        // the square's fractions → the frame's (the frame is centred in the square)
        val ox = ((side - pic.w) / 2 / side).toFloat(); val oy = ((side - pic.h) / 2 / side).toFloat()
        val kx = (side / pic.w).toFloat(); val ky = (side / pic.h).toFloat()
        return detect(bmp).mapNotNull { b -> box((b.l - ox) * kx, (b.t - oy) * ky, (b.r - ox) * kx, (b.b - oy) * ky, b.score) }
    }

    private fun box(l: Float, t: Float, r: Float, b: Float, score: Float): PersonBox? {
        val x0 = l.coerceIn(0f, 1f); val y0 = t.coerceIn(0f, 1f); val x1 = r.coerceIn(0f, 1f); val y1 = b.coerceIn(0f, 1f)
        return if (x1 - x0 < 0.005f || y1 - y0 < 0.005f) null else PersonBox(x0, y0, x1, y1, score)
    }

    override fun close() { runCatching { detector.close() }; square?.recycle(); square = null }

    companion object {
        const val MODEL = "efficientdet_lite0.tflite"
        /** The picture given to the detector for a decoded frame (the model itself works at 320 px). */
        const val SIDE = 384
        const val MIN_SCORE = 0.3f
    }
}
