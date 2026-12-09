package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.effect.KlippYuv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Curve
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HoldBitmaps
import se.gendut.klipp.engine.HoldFrames
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.VideoStill
import se.gendut.klipp.engine.Wheel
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
        // the chain's YUV read at the ends of the code range (KlippYuv, unclamped): Y and Cb at their tops give the
        // brightest blue (BT.709 8-bit 2.14, BT.2020 10-bit 2.17), both at 0 the darkest (−1.13, −1.15) – outside −1..2
        for ((space, depth) in listOf(C.COLOR_SPACE_BT709 to 8, C.COLOR_SPACE_BT2020 to 10, C.COLOR_SPACE_BT601 to 8)) {
            val top = if (depth > 8) 1023 else 255
            val mid = if (depth > 8) 512 else 128
            px += yuv(space, depth, top, top, mid)
            px += yuv(space, depth, 0, 0, mid)
            px += yuv(space, depth, top, 0, top)
            px += yuv(space, depth, 0, top, 0)
        }
        return px
    }

    /** The chain's value for limited-range codes [y], [cb], [cr] of a [depth]-bit file in [space] ([KlippYuv], as the GPU samples them). */
    private fun yuv(space: Int, depth: Int, y: Int, cb: Int, cr: Int): FloatArray {
        val (m, o) = KlippYuv.transform(space, C.COLOR_RANGE_LIMITED, depth).let { it[0] to it[1] }
        fun s(code: Int) = if (depth > 8) code * 64f / 65535f else code / 255f
        val v = floatArrayOf(s(y) - o[0], s(cb) - o[1], s(cr) - o[2])
        return FloatArray(3) { r -> m[r] * v[0] + m[3 + r] * v[1] + m[6 + r] * v[2] }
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

    /**
     * How far the still may be from the moving frame's [m]: one step of the half float, or near 0 the storage's own half
     * step (16 bits over −1.5..2.5: 0.00003 – a thirty-seventh of a 10-bit step) and the half float's rounding after it;
     * an 8-bit picture is up to 0.00196 off, a clamped one loses everything past its ends.
     */
    private fun tolerance(m: Float) = maxOf(halfStep(m) * 1.01f, (HoldImage.HI - HoldImage.LO) / 2 / 65535 + halfStep(m) / 2 + 1e-6f)

    /** The still as the player reads it: the stored picture of [px] read back into the bitmap the chain uploads. */
    private fun stillOf(px: List<FloatArray>, name: String): android.graphics.Bitmap {
        val out = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, name)
        FrameHolds.storeChain(frameOf(px), out)
        return HoldBitmaps.read(out.readBytes())!!
    }

    /**
     * The bitmap's own half floats, RGB of pixel [k] – what GLUtils uploads into the RGBA16F texture. (Not getColor: a
     * colour read through the bitmap's colour space is clamped to extended sRGB's range, −0.799..2.399; the upload is not.)
     */
    private fun halves(bmp: android.graphics.Bitmap): (Int) -> FloatArray {
        val b = ByteBuffer.allocateDirect(bmp.byteCount).order(ByteOrder.nativeOrder())
        bmp.copyPixelsToBuffer(b)
        return { k -> FloatArray(3) { c -> HoldImage.fromHalf(b.getShort((k / w) * bmp.rowBytes + (k % w) * 8 + c * 2)) } }
    }

    /**
     * What a difference of at most [tol] in each of the input's channels can become through [g] at [m]: per channel the
     * larger move of the output when that one channel moves by its tolerance either way, summed – the grade's own slope
     * over exactly that width (a gamma's or a curve's kink included).
     */
    private fun spread(g: (FloatArray) -> FloatArray, m: FloatArray, tol: FloatArray): FloatArray {
        val at = g(m)
        val out = FloatArray(3)
        for (c in 0 until 3) {
            val up = g(m.copyOf().also { it[c] += tol[c] }); val down = g(m.copyOf().also { it[c] -= tol[c] })
            for (r in 0 until 3) out[r] += maxOf(kotlin.math.abs(up[r] - at[r]), kotlin.math.abs(at[r] - down[r]))
        }
        return out
    }

    /**
     * The same grade on both – a real node (GradeNode's own math, the shader's reference): lift, a gamma that bends the
     * mid-tones (and holds what is under black at 0), more contrast, more saturation (it mixes the channels), a gain and an
     * S-curve. The still's graded values are the moving frame's to within what the stored difference can become through
     * the grade: its slope at that value (each channel's, measured on both sides) times the tolerance before it. A
     * value the store cut (−1..2 cut 2.17 and −1.15) or an 8-bit picture is far outside that.
     */
    @Test fun afterTheSameNodeGradeTheStillIsTheMovingFrame() {
        val px = knownPixels()
        val stillAt = halves(stillOf(px, "graded.png"))
        val node = GradeNode(1, lift = Wheel(0.05f, 0f, -0.03f), gamma = Wheel(-0.1f, 0.15f, 0.25f), gain = Wheel(0f, 0f, -0.15f),
            contrast = 1.35f, sat = 1.4f, curveY = Curve(listOf(0f to 0f, 0.25f to 0.18f, 0.75f to 0.84f, 1f to 1f)))
        val p = node.params()
        fun graded(rgb: FloatArray) = rgb.copyOf().also { GradeNode.apply(p, it) }
        var worst = 0f
        // (an 8-bit picture of the same values, not even clamped: 1/255 steps through the same grade)
        var worst8 = 0f
        var checked = 0
        for ((k, raw) in px.withIndex()) {
            val still = stillAt(k)
            val moving = FloatArray(3) { moving(raw[it]) }
            for (c in 0 until 3) assertEquals("pixel $k ${raw.toList()} channel $c before the grade", moving[c], still[c], tolerance(moving[c]))
            val gm = graded(moving); val gs = graded(still)
            val g8 = graded(FloatArray(3) { Math.round(moving[it] * 255f) / 255f })
            for (r in 0 until 3) worst8 = maxOf(worst8, kotlin.math.abs(gm[r] - g8[r]))
            // what each channel's difference before the grade can become after it
            val bound = spread(::graded, moving, FloatArray(3) { tolerance(moving[it]) })
            for (r in 0 until 3) {
                assertEquals("pixel $k ${raw.toList()} channel $r after the grade", gm[r], gs[r], bound[r] * 1.5f + 2e-6f)
                worst = maxOf(worst, kotlin.math.abs(gm[r] - gs[r]))
                checked++
            }
        }
        assertTrue(checked > 1000)
        // far below what an 8-bit picture gives through this grade
        assertTrue("worst difference after the grade $worst (8-bit: $worst8)", worst * 8 < worst8)
    }

    /** The node the freeze-frame comparisons grade with (GradeNode's own math), as in [afterTheSameNodeGradeTheStillIsTheMovingFrame]. */
    private val nodeParams = GradeNode(1, lift = Wheel(0.05f, 0f, -0.03f), gamma = Wheel(-0.1f, 0.15f, 0.25f), gain = Wheel(0f, 0f, -0.15f),
        contrast = 1.35f, sat = 1.4f, curveY = Curve(listOf(0f to 0f, 0.25f to 0.18f, 0.75f to 0.84f, 1f to 1f))).params()

    private fun nodeGraded(rgb: FloatArray) = rgb.copyOf().also { GradeNode.apply(nodeParams, it) }

    /** A bitmap's raw halves, as GLUtils uploads them: pixel ([x], [y]) channel [c]'s 16 bits. */
    private fun rawHalves(bmp: android.graphics.Bitmap): (Int, Int, Int) -> Short {
        val b = ByteBuffer.allocateDirect(bmp.byteCount).order(ByteOrder.nativeOrder())
        bmp.copyPixelsToBuffer(b)
        return { x, y, c -> b.getShort(y * bmp.rowBytes + x * 8 + c * 2) }
    }

    /**
     * A15-F23, the one renderer's freeze frame: live playback with one video renderer shows a freeze frame over a carrier
     * video from its frame file ([HoldFrames], uploaded by [se.gendut.klipp.engine.HoldFrame]); the image renderer, the
     * export and the pre-render from its picture ([HoldBitmaps]' bitmap, uploaded by GLUtils). Both must hand the effects
     * the same values – under black, over white and the colours the YUV read gives outside 0..1 too – so the frozen frame
     * looks the same whichever plays it: compared half float for half float (what the two uploads put into the RGBA16F
     * texture) and after the same node, whole (the export's size) and at the preview's downscale. The 10-bit video with
     * the headroom mapping that stood in its place cut everything outside −0.07..1.09
     * ([aTenBitVideoOfTheFreezeFrameIsNotItsPicture]).
     */
    @Test fun theOneRenderersFreezeFrameHasThePicturesValuesAfterTheGrade() {
        val px = knownPixels()
        val dir = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "holds").apply { mkdirs() }
        val still = File(dir, "${FrameHolds.PREFIX}values.png")
        FrameHolds.storeChain(frameOf(px), still)
        val bytes = still.readBytes()
        for (factor in listOf(1, 2)) {
            val picture = HoldBitmaps.read(bytes, factor = factor)!!
            val pictureAt = rawHalves(picture)
            val out = HoldFrames.fileFor(still, factor)
            HoldFrames.write(still, factor, out)
            assertTrue(out.name, HoldFrames.isFrame(out))
            val frame = HoldFrames.read(out)!!
            assertEquals(picture.width, frame.width)
            assertEquals(picture.height, frame.height)
            var worst = 0f
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            for (y in 0 until frame.height) for (x in 0 until frame.width) {
                for (c in 0 until 4) assertEquals("factor $factor pixel $x,$y channel $c: the same half float", pictureAt(x, y, c), frame.data.getShort(((y * frame.width + x) * 4 + c) * 2))
                val fromPicture = FloatArray(3) { HoldImage.fromHalf(pictureAt(x, y, it)) }
                val fromFrame = FloatArray(3) { frame.at(x, y, it) }
                for (v in fromFrame) { lo = minOf(lo, v); hi = maxOf(hi, v) }
                val gp = nodeGraded(fromPicture); val gf = nodeGraded(fromFrame)
                for (r in 0 until 3) worst = maxOf(worst, kotlin.math.abs(gp[r] - gf[r]))
            }
            println("A15-F23 factor $factor: one renderer's frame vs the picture after the node – worst difference $worst over values $lo…$hi")
            assertEquals("factor $factor: after the same node", 0f, worst, 0f)
            // (the picture's whole range reached the frame: the darkest and brightest colours of the YUV read, under black, over white)
            if (factor == 1) assertTrue("values $lo…$hi", lo < -1.1f && hi > 2.1f)
        }
    }

    /**
     * A freeze frame's values through a 10-bit video mapped [lo]..[hi] (RGBA_1010102 into the encoder, the inverse when it
     * is played), as the chain's half floats. Only the 10 bits – no YUV, chroma subsampling or compression: a real file is
     * further off.
     */
    private fun tenBit(v: Float, lo: Float, hi: Float): Float {
        val x = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
        return HoldImage.asTexture(lo + Math.round(x * 1023f) / 1023f * (hi - lo))
    }

    /**
     * Why the one renderer's freeze frame is no longer a 10-bit video: compared with the picture after the same node, the
     * headroom mapping (−0.07..1.09, what HoldVideos made) cuts the super-whites and sub-blacks outright, and a mapping wide
     * enough for them (−1.5..2.5) holds them in steps of 4/1023 ≈ 0.0039 – an 8-bit picture's – which the node spreads to
     * several times the picture's own tolerance (the same bound [afterTheSameNodeGradeTheStillIsTheMovingFrame] holds the
     * picture to). The numbers are printed for the record.
     */
    @Test fun aTenBitVideoOfTheFreezeFrameIsNotItsPicture() {
        val px = knownPixels()
        val stillAt = halves(stillOf(px, "tenbit.png"))
        fun compare(lo: Float, hi: Float): Triple<Float, Float, Int> {
            var worst = 0f; var worstIn = 0f; var outside = 0
            for (k in px.indices) {
                val still = stillAt(k)
                val video = FloatArray(3) { tenBit(still[it], lo, hi) }
                val gs = nodeGraded(still); val gv = nodeGraded(video)
                val bound = spread(::nodeGraded, still, FloatArray(3) { tolerance(still[it]) })
                val inRange = still.all { it in lo..hi }
                for (r in 0 until 3) {
                    val d = kotlin.math.abs(gs[r] - gv[r])
                    worst = maxOf(worst, d)
                    if (inRange) worstIn = maxOf(worstIn, d)
                    if (d > bound[r] * 1.5f + 2e-6f) outside++
                }
            }
            return Triple(worst, worstIn, outside)
        }
        val (headroom, headroomIn, headroomOut) = compare(se.gendut.klipp.engine.Headroom.LO, se.gendut.klipp.engine.Headroom.HI)
        val (wide, _, wideOut) = compare(HoldImage.LO, HoldImage.HI)
        println("A15-F23 10-bit headroom video (−0.07..1.09) vs the picture after the node: worst $headroom (inside its range $headroomIn), $headroomOut values outside the picture's bound")
        println("A15-F23 10-bit wide video (−1.5..2.5) vs the picture after the node: worst $wide, $wideOut values outside the picture's bound (an 8-bit step is ${1f / 255})")
        // the headroom mapping cuts: 1.5 comes back 1.09, −0.5 as −0.07 – far apart after the grade
        assertTrue("headroom video worst $headroom", headroom > 0.1f)
        // the wide one keeps the range but not the precision the picture is held to
        assertTrue("wide video: $wideOut values outside the bound", wideOut > 0)
    }

    @Test fun theStillCarriesTheMovingFramesValuesBeforeAndAfterTheGrade() {
        val px = knownPixels()
        val out = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "known.png")
        FrameHolds.storeChain(frameOf(px), out)
        val bmp = HoldBitmaps.read(out.readBytes())
        assertNotNull(bmp)
        val stillAt = halves(bmp!!)
        var worst = 0f
        for ((k, p) in px.withIndex()) {
            val still = stillAt(k)
            for (c in 0 until 3) {
                val m = moving(p[c])
                val tol = tolerance(m)
                assertEquals("pixel $k channel $c (${p[c]}) before the grade", m, still[c], tol)
                // after it: what the grade makes of that tolerance at this value (its slope over that width – steep
                // just above its kink at −0.05)
                val after = maxOf(kotlin.math.abs(grade(m + tol) - grade(m)), kotlin.math.abs(grade(m) - grade(m - tol)))
                assertEquals("pixel $k channel $c (${p[c]}) after the grade", grade(m), grade(still[c]), after * 1.01f + 1e-7f)
                worst = maxOf(worst, kotlin.math.abs(m - still[c]))
            }
        }
        // far below an 8-bit step
        assertTrue("worst difference $worst", worst < 1f / 1020)
    }

    /**
     * Alpha (a freeze frame of video is opaque – the chain's read writes 1 – but the reader is the one for any such
     * picture): the halves are premultiplied, as an Android bitmap holds them and GLUtils uploads them; read through the
     * bitmap the colour is the straight one again, and the preview's downscale averages colour times alpha (an opaque
     * white beside a transparent black is a half-transparent white, not a grey). A video frame stays opaque.
     */
    @Test fun alphaIsPremultipliedAsTheBitmapHoldsItAndVideoIsOpaque() {
        val out = java.io.ByteArrayOutputStream()
        // row 0: (0.8, a 0.5), (2.2, a 1); row 1: white opaque, black transparent
        HoldImage.write(out, HoldImage.Info(2, 2)) { y, dst ->
            val px = if (y == 0) listOf(floatArrayOf(0.8f, 0.8f, 0.8f, 0.5f), floatArrayOf(2.2f, -1.2f, 0.5f, 1f))
                else listOf(floatArrayOf(1f, 1f, 1f, 1f), floatArrayOf(0f, 0f, 0f, 0f))
            for (x in 0 until 2) for (c in 0 until 4) dst[x * 4 + c] = if (c == 3) Math.round(px[x][3] * 65535f) else HoldImage.sample(px[x][c])
        }
        val bytes = out.toByteArray()
        val b = HoldBitmaps.read(bytes)!!
        assertTrue(b.isPremultiplied)
        val raw = halves(b)
        assertEquals("premultiplied in the bitmap's memory", 0.4f, raw(0)[0], 0.001f)
        assertEquals(0.8f, b.getColor(0, 0).red(), 0.002f)
        assertEquals(0.5f, b.getColor(0, 0).alpha(), 0.001f)
        assertEquals("opaque: as it is, past 1 and under 0 too", 2.2f, raw(1)[0], 0.002f)
        assertEquals(-1.2f, raw(1)[1], 0.002f)
        // the preview's downscale: the bottom row's two pixels into one
        val d = HoldImage.decode(bytes, factor = 2)!!
        // (rows 0 and 1, columns 0 and 1 → one pixel: Σ colour·alpha / 4, Σ alpha / 4)
        assertEquals((0.8f * 0.5f + 2.2f + 1f + 0f) / 4, d.at(0, 0, 0), 0.002f)
        assertEquals((0.5f + 1f + 1f + 0f) / 4, d.at(0, 0, 3), 0.001f)
        // a video frame as the chain's read stores it: alpha 1 everywhere
        val f = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "opaque.png")
        FrameHolds.storeChain(frameOf(knownPixels()), f)
        val v = HoldImage.decode(f.readBytes())!!
        for (y in 0 until v.height) for (x in 0 until v.width) assertEquals(1f, v.at(x, y, 3), 0f)
    }

    @Test fun theStoredPictureSaysWhatItHolds() {
        val out = File(org.robolectric.RuntimeEnvironment.getApplication().cacheDir, "info.png")
        FrameHolds.storeChain(frameOf(knownPixels()), out, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, toneMap = 2)
        val info = out.inputStream().use { HoldImage.info(it) }
        assertNotNull("the picture's own header (16-bit values over −1.5..2.5)", info)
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
