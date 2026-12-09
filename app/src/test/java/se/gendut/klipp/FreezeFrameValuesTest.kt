package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.HoldBitmaps
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A15-F23: a freeze frame carries the moving clip's values. The moving frame reaches the effects as the chain's
 * floating-point textures hold it (RGBA16F: the clip's code values, unclamped); the freeze frame is the same frame read
 * from the chain (VideoStill's 16-bit read), stored ([FrameHolds.storeChain]) and read back the way the players read it
 * ([HoldBitmaps.read] – the bitmap the chain uploads). The two must agree before and after a grade to within the half
 * float's own step: an 8-bit picture is up to 1/510 off (caught), a clamped one loses everything over 1 and under 0.
 *
 * Only on a phone: the GPU's upload of the bitmap (GLUtils, RGBA16F), Media3's image shader passing the values through,
 * VideoStill's read of a real decoded frame.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class FreezeFrameValuesTest {
    /** The known frame: a 10-bit gradient over limited range's whole code range, values over white and under black, saturated colours. */
    private fun knownPixels(): List<FloatArray> {
        val px = ArrayList<FloatArray>()
        // 10-bit limited range: codes 4…1019 → (code − 64) / 876 (−0.068…1.09), every 3rd code, as grey and per channel
        for (code in 4..1019 step 3) {
            val v = (code - 64) / 876f
            px += floatArrayOf(v, v, v)
            px += floatArrayOf(v, 0.5f, 1f - v)
        }
        // over white and under black, as a camera records them and beyond
        for (v in listOf(1.0f, 1.02f, 1.05f, 1.068f, 1.09f, 1.3f, 1.5f, -0.02f, -0.05f, -0.068f, -0.2f, -0.5f)) px += floatArrayOf(v, v, v)
        // saturated colours from YUV: BT.709 limited range at the corners of the chroma square
        px += floatArrayOf(1.787f, -0.21f, -0.787f) // Y 235, Cr 240, Cb 16 – a red past the RGB cube
        px += floatArrayOf(-0.787f, 0.33f, 1.93f)   // a blue past it
        px += floatArrayOf(0.95f, 1.12f, -0.4f)
        return px
    }

    private val w = 64

    /** The frame as VideoStill's read gives it (the encode shader's two bytes per value over the read's range, rows bottom up). */
    private fun frameOf(px: List<FloatArray>): VideoStill.Frame {
        val h = (px.size + w - 1) / w
        val hi = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val lo = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        for (y in 0 until h) for (x in 0 until w) {
            val p = px.getOrElse(y * w + x) { floatArrayOf(0f, 0f, 0f) }
            val i = ((h - 1 - y) * w + x) * 4
            for (c in 0 until 4) {
                // what the shader reads: the chain's texture (half float); what it writes: floor(… · 65535 + 0.5)
                val v = if (c == 3) HoldImage.HI else HoldImage.asTexture(p[c])
                val u = Math.floor(((v - HoldImage.LO) / (HoldImage.HI - HoldImage.LO)).coerceIn(0f, 1f) * 65535.0 + 0.5).toInt()
                hi.put(i + c, (u ushr 8).toByte()); lo.put(i + c, u.toByte())
            }
        }
        return VideoStill.Frame(w, h, hi, lo)
    }

    /** The moving frame's value in the chain (an RGBA16F texture). */
    private fun moving(v: Float) = HoldImage.asTexture(v)

    /** A grade that brings the super-whites down and the sub-blacks up: −0.75 stop, lift, a gamma (where the clip goes next). */
    private fun grade(v: Float): Float {
        val g = v * 0.6f + 0.03f
        return if (g >= 0f) Math.pow(g.toDouble(), 0.9).toFloat() else g
    }

    /** One step of a half float at [v] (the texture's own precision). */
    private fun halfStep(v: Float): Float {
        val a = kotlin.math.abs(v)
        if (a < 6.1e-5f) return 6e-8f
        val e = Math.floor(Math.log(a.toDouble()) / Math.log(2.0)).toInt()
        return Math.pow(2.0, (e - 10).toDouble()).toFloat()
    }

    @Test fun theStillCarriesTheMovingFramesValuesBeforeAndAfterTheGrade() {
        val px = knownPixels()
        val out = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "known.png")
        FrameHolds.storeChain(frameOf(px), out)
        val bmp = HoldBitmaps.read(out.readBytes())
        assertNotNull(bmp)
        var worst = 0f
        for ((k, p) in px.withIndex()) {
            val color = bmp!!.getColor(k % w, k / w)
            val still = floatArrayOf(color.red(), color.green(), color.blue())
            for (c in 0 until 3) {
                val m = moving(p[c])
                // one step of the half float, or near 0 the storage's own half step (16 bits over −1..2: 0.000023 –
                // a fiftieth of a 10-bit step); an 8-bit picture is up to 0.00196 off
                val tol = maxOf(halfStep(m) * 1.01f, 1.5f / 65535 + 1e-6f)
                assertEquals("pixel $k channel $c (${p[c]}) before the grade", m, still[c], tol)
                // the grade's slope is below 0.62 over this range: the same tolerance holds after it
                assertEquals("pixel $k channel $c (${p[c]}) after the grade", grade(m), grade(still[c]), tol)
                worst = maxOf(worst, kotlin.math.abs(m - still[c]))
            }
        }
        // far below an 8-bit step
        assertTrue("worst difference $worst", worst < 1f / 1020)
    }

    @Test fun theStoredPictureSaysWhatItHolds() {
        val out = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "info.png")
        FrameHolds.storeChain(frameOf(knownPixels()), out, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, toneMap = 2)
        val info = out.inputStream().use { HoldImage.info(it) }
        assertNotNull("the picture's own header (16-bit values over −1..2)", info)
        assertEquals(HoldImage.LO, info!!.lo, 0f)
        assertEquals(HoldImage.HI, info.hi, 0f)
        assertTrue(info.has(HoldImage.TONE_MAPPED))
        assertEquals(2, info.toneMap)
        assertEquals(w, info.width)
    }

    /** The preview player's image decoder: a freeze frame in floating point (at most the preview's size), others as Media3's. */
    @Test fun thePreviewsDecoderReadsFreezeFramesInFloatingPoint() {
        val out = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "decoder.png")
        FrameHolds.storeChain(frameOf(knownPixels()), out)
        val bytes = out.readBytes()
        val d = se.gendut.klipp.engine.HoldDecoders.Decoder()
        try {
            val input = d.dequeueInputBuffer()!!
            input.ensureSpaceForWrite(bytes.size)
            input.data!!.put(bytes)
            input.data!!.flip()
            input.timeUs = 1234
            d.queueInputBuffer(input)
            var output: androidx.media3.exoplayer.image.ImageOutputBuffer? = null
            val until = System.currentTimeMillis() + 10_000
            while (output == null && System.currentTimeMillis() < until) { output = d.dequeueOutputBuffer(); if (output == null) Thread.sleep(5) }
            val b = output!!.bitmap!!
            assertEquals(android.graphics.Bitmap.Config.RGBA_F16, b.config)
            assertEquals(1234L, output.timeUs)
            val k = knownPixels().indexOfFirst { it[0] == -0.5f }
            assertEquals(-0.5f, b.getColor(k % w, k / w).red(), 0.001f)
            output.release()
        } finally {
            d.release()
        }
    }

    /** The players' readers: a freeze frame comes back in floating point, any other picture through Media3's own decoder. */
    @Test fun theLoaderReadsFreezeFramesItselfAndHandsOtherPicturesOn() {
        val dir = org.robolectric.RuntimeEnvironment.getApplication().cacheDir
        val hold = File(dir, "hold.png")
        FrameHolds.storeChain(frameOf(knownPixels()), hold)
        val plain = File(dir, "plain.png")
        android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
            .let { b -> plain.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
        var handedOn = 0
        val delegate = object : androidx.media3.common.util.BitmapLoader {
            override fun supportsMimeType(mimeType: String) = true
            override fun decodeBitmap(data: ByteArray) = com.google.common.util.concurrent.Futures.immediateFuture(android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size))
            override fun loadBitmap(uri: Uri) = com.google.common.util.concurrent.Futures.immediateFuture(android.graphics.BitmapFactory.decodeFile(uri.path)).also { handedOn++ }
        }
        val loader = se.gendut.klipp.engine.HoldDecoders.Loader(delegate)
        val b = loader.loadBitmap(Uri.fromFile(hold)).get()
        assertEquals(android.graphics.Bitmap.Config.RGBA_F16, b.config)
        assertEquals(0, handedOn)
        // a super-white comes back as it is
        val k = knownPixels().indexOfFirst { it[0] == 1.09f }
        assertEquals(1.09f, b.getColor(k % w, k / w).red(), 0.001f)
        loader.loadBitmap(Uri.fromFile(plain)).get()
        assertEquals(1, handedOn)
    }
}
