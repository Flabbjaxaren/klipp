package se.gendut.klipp

import android.graphics.*
import android.media.*
import android.view.Surface
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.*
import java.io.File
import java.nio.ByteBuffer

/** The phone's GPU as the stills see it: what comes back in the reader's image. The AGSL itself is compiled for real. */
object K90FilmPhone {
    const val GRAY = 0xFF285078.toInt()
    var paint: (Int, Int) -> IntArray? = { _, _ -> null }
    var padding = 0; var fail: Throwable? = null; var draws = 0; var open = 0
    val readers = ArrayList<K90FilmReaderShadow>()
    fun reset() { paint = { w, h -> IntArray(w * h) { GRAY } }; padding = 0; fail = null; draws = 0; open = 0; readers.clear() }
}

@Implements(ImageReader::class)
class K90FilmReaderShadow {
    var w = 0; var h = 0; var closed = false
    @Implementation fun getSurface(): Surface? = null
    @Implementation fun close() { closed = true }
    @Implementation fun acquireLatestImage(): Image? {
        val px = K90FilmPhone.paint(w, h) ?: return null
        val stride = w * 4 + K90FilmPhone.padding
        val whole = if (K90FilmPhone.padding == 0) K75MediaImage(PixelFormat.RGBA_8888, w, h, 4) else null
        val buf = whole?.planes?.get(0)?.buffer ?: ByteBuffer.allocateDirect(stride * h)
        val packed = ByteBuffer.allocate(w * h * 4)
        val bitmap = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        try { bitmap.copyPixelsToBuffer(packed) } finally { bitmap.recycle() }
        repeat(h) { row ->
            buf.position(row * stride)
            buf.put(packed.array(), row * w * 4, w * 4)
        }
        buf.rewind()
        if (whole != null) return whole
        K90FilmPhone.open++
        return TrackCoverageImage(w, h, buf, stride) { K90FilmPhone.open-- }
    }
    companion object {
        @JvmStatic @Implementation fun newInstance(w: Int, h: Int, format: Int, max: Int, usage: Long): ImageReader = Shadow.newInstanceOf(ImageReader::class.java).also {
            val s = Shadow.extract<K90FilmReaderShadow>(it); s.w = w; s.h = h; K90FilmPhone.readers.add(s)
        }
    }
}

@Implements(HardwareRenderer::class)
class K90FilmRendererShadow {
    @Implementation fun __constructor__() {}
    @Implementation fun setSurface(s: Surface?) {}
    @Implementation fun setContentRoot(n: RenderNode?) {}
    @Implementation fun destroy() {}
    @Implementation fun createRenderRequest(): HardwareRenderer.FrameRenderRequest = Shadow.newInstanceOf(HardwareRenderer.FrameRenderRequest::class.java)
}

@Implements(HardwareRenderer.FrameRenderRequest::class)
class K90FilmRequestShadow {
    @RealObject lateinit var real: HardwareRenderer.FrameRenderRequest
    @Implementation fun setWaitForPresent(wait: Boolean): HardwareRenderer.FrameRenderRequest = real
    @Implementation fun syncAndDraw(): Int { K90FilmPhone.draws++; K90FilmPhone.fail?.let { throw it }; return 0 }
}

/** The preview's stills on the GPU: which shaders a grade needs, what is kept between images, and when the CPU takes over. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Keep the fake GPU in a separate Robolectric sandbox. Sharing ImageReader bindings
// with native PixelCopy can break screenshots in unrelated tests after this class.
@Config(sdk = [35], instrumentedPackages = ["se.gendut.klipp.K90FilmPhone"],
    shadows = [K90FilmReaderShadow::class, K90FilmRendererShadow::class, K90FilmRequestShadow::class])
class K90FilmStillTest {
    private val phone = K90FilmPhone
    private val impl = Class.forName("se.gendut.klipp.engine.GpuGrade\$Impl")
    private val sat = GradeNode(1, sat = 1.4f)
    private fun list(name: String) = ReflectionHelpers.getStaticField<ArrayList<RuntimeShader>>(impl, name)
    private fun source(w: Int, h: Int, c: Int = Color.WHITE) = Bitmap.createBitmap(IntArray(w * h) { c }, w, h, Bitmap.Config.ARGB_8888)
    private fun still(src: Bitmap, vararg n: GradeNode, key: Int? = null, film: Boolean = false) = GpuGrade.apply(src, ClipGrade(n.toList()), Look.NONE, key, film)
    /** While the phone still is Robolectric's, a reset only clears the state. */
    private fun forget() { ShadowBuild.reset(); GpuGrade.probe(null, Look.NONE, true); ShadowBuild.setFingerprint("google/phone/phone:13/TQ1A/1:user/release-keys") }

    @Before fun setUp() { phone.reset(); forget(); for (n in listOf("nodeShaders", "nestedShaders", "filmShaders")) list(n).clear() }
    @After fun tearDown() { forget(); ShadowBuild.reset(); ReflectionHelpers.setStaticField(GlStill::class.java, "broken", null) }

    @Test fun thePixelsComeBackWithAndWithoutPaddedRows() {
        val src = source(31, 5)
        phone.paint = { w, h -> IntArray(w * h) { (0xFF shl 24) or (it * 70_001 and 0xFFFFFF) } }
        for (pad in listOf(0, 12)) {
            phone.padding = pad
            val out = still(src, sat)!!
            assertArrayEquals("padding $pad", phone.paint(31, 5), IntArray(31 * 5).also { out.getPixels(it, 0, 31, 0, 0, 31, 5) })
            assertEquals("the buffer goes back", 0, phone.open)
        }
        assertSame("nothing to grade", src, still(src, GradeNode(1)))
        assertSame("a node that is off has no key", src, still(src, sat.copy(enabled = false), key = 1))
        assertEquals(2, phone.draws)
    }

    @Test fun theTwoLatestSizesAreKept() {
        for (w in listOf(41, 42, 41, 43)) still(source(w, 6), sat)
        assertEquals(listOf(41 to false, 42 to true, 43 to false), phone.readers.map { it.w to it.closed })
    }

    @Test fun neighboursNeedFinishedLayersAndTheRestIsNested() {
        val full = GradeNode(1, lift = Wheel(master = 0.1f), curveR = Curve(listOf(0f to 0.1f, 1f to 1f)), lut = LutStore.TEAL_ORANGE, density = 0.3f,
            hsl = HslCurves(hueSat = HslCurve(listOf(0.3f to 0.8f))), qual = Qualifier(true, 120f, 40f, invert = true), win = Window(2, invert = true, angle = 30f))
        val blur = GradeNode(2, blur = 0.5f)
        fun made() = list("nestedShaders").size to list("nodeShaders").size
        assertNotNull(still(source(32, 6), full, sat)); assertEquals(2 to 0, made())
        assertNotNull("the key ignores its own node's blur", still(source(32, 6), full, blur, key = 2)); assertEquals("reused", 2 to 0, made())
        assertNotNull(still(source(32, 6), full, blur, sat)); assertEquals(2 to 3, made())
        assertNull(GpuGrade.lastError)
    }

    @Test fun onlyAnUnexpectedlyBlackImageTurnsTheGpuOff() {
        phone.paint = { w, h -> IntArray(w * h) { Color.BLACK } }
        assertNotNull("graded to black", still(source(33, 6), GradeNode(1, gain = Wheel(master = -1f))))
        assertNotNull("black from the start", still(source(33, 6, Color.BLACK), sat))
        assertNotNull("a key may be black", still(source(33, 6), sat, key = 1))
        assertFalse(GpuGrade.broken)
        assertNull(still(source(33, 6), sat))
        assertEquals(true to "GPU returned a black image", GpuGrade.broken to GpuGrade.lastError)
        assertNull(still(source(33, 6), sat)); assertEquals("not tried again", 4, phone.draws)
    }

    @Test fun aMissingImageIsPassingButAnErrorIsNot() {
        phone.paint = { _, _ -> null }
        assertNull(still(source(34, 6), sat)); assertFalse(GpuGrade.broken)
        for ((e, text) in listOf(IllegalStateException("lost") to "lost", OutOfMemoryError() to "OutOfMemoryError")) {
            forget(); phone.fail = e
            assertNull(still(source(34, 6), sat)); assertEquals(true to text, GpuGrade.broken to GpuGrade.lastError)
        }
    }

    @Test fun aFilmIsOnlyDrawnAsItsColorsWhenAskedFor() {
        Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }
        ReflectionHelpers.setStaticField(GlStill::class.java, "broken", "off")
        assertNull(still(source(35, 6), GradeNode(1, film = Film()))); assertEquals(0, phone.draws)
        for ((film, shaders) in listOf(Film(effectsOnly = true) to 0, Film() to 1)) {
            assertNotNull(still(source(35, 6), GradeNode(1, film = film), film = true)); assertEquals(shaders, list("filmShaders").size)
        }
    }

    @Test fun theProbeSaysWhatTheGpuGaveBack() {
        val grade = ClipGrade(listOf(sat.copy(label = "A"), GradeNode(2, "B"), GradeNode(3, "C", lut = LutStore.TEAL_ORANGE)))
        fun says(vararg lines: String) { val text = GpuGrade.probe(grade, Look(contrast = 0.2f), false); for (l in lines) assertTrue("$l in\n$text", l in text) }
        phone.paint = { w, h -> IntArray(w * h) { if (h == 3) (0xFF shl 24) or GradeNode.curve24(null, it / w, it % w) else K90FilmPhone.GRAY } }
        says("gpu grade: on\n", "test image read back: largest byte change 215 (x 319 y 0: ffffff → 285078)", "identity curve table read back: largest byte change 0\n",
            "whole chain: gpu rgb 40 80 120 ·", "node 1 A: gpu rgb 40 80 120 ·", "node 2 B (neutral): gpu ", "node 3 C lut: gpu rgb 40 80 120 ·")
        phone.paint = { w, h -> IntArray(w * h) { Color.BLACK } }; says("whole chain: gpu rgb 0 0 0 BLACK ·")
        phone.paint = { _, _ -> null }; says("test image read back: no image\n", "whole chain: gpu null ·")
        phone.fail = IllegalStateException("lost"); says("test image read back: error lost\n", "whole chain: gpu error IllegalStateException: lost ·")
    }
}
