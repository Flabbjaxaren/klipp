package se.gendut.klipp

import android.graphics.SurfaceTexture
import android.media.*
import android.opengl.*
import android.view.Surface
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.engine.TenBitProbe
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** The phone the try-out meets: which encodes stay silent (by ten bits or not), and what fails ([fault]). */
object K90HdrPhone {
    val encoders = CopyOnWriteArrayList<K90HdrEncoder>()
    val bits = CopyOnWriteArrayList<Int>()
    val made = AtomicInteger(); val gone = AtomicInteger(); val swaps = AtomicInteger()
    val drawing = ThreadLocal<K90HdrEncoder>()
    @Volatile var silent: (Boolean) -> Boolean = { false }
    @Volatile var fault = ""
    @Volatile var gate: CountDownLatch? = null
    fun reset() { encoders.clear(); bits.clear(); listOf(made, gone, swaps).forEach { it.set(0) }; silent = { false }; fault = ""; gate = null }
}

/** An encoder that states its format and parameter sets, and gives the first picture once it has all twelve. */
@Implements(MediaCodec::class)
class K90HdrEncoder {
    val drawn = LinkedBlockingQueue<Long>()
    val seen = CopyOnWriteArrayList<Long>()
    @Volatile var surface: Surface? = null
    @Volatile var released = false
    private var ten = false
    private var step = 0
    private fun open() {
        K90HdrPhone.gate?.await(20, TimeUnit.SECONDS)
        if (K90HdrPhone.fault == "open") throw java.io.IOException("busy")
        K90HdrPhone.encoders.addIfAbsent(this)
    }
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean) = open()
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean, pid: Int, uid: Int) = open()
    @Implementation fun getName(): String = "k90.hevc"
    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        require(K90HdrPhone.fault != "configure") { "not this format" }
        ten = format!!.containsKey(MediaFormat.KEY_PROFILE)
    }
    @Implementation fun createInputSurface(): Surface = Surface(SurfaceTexture(1)).also { surface = it }
    @Implementation fun start() {}
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        check(K90HdrPhone.fault != "output") { "died" }
        if (K90HdrPhone.silent(ten)) { ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1)); return MediaCodec.INFO_TRY_AGAIN_LATER }
        when (step++) {
            0 -> return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            1 -> info.set(0, 5, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            2 -> info.set(0, 0, 0, 0)
            else -> { repeat(12) { seen += checkNotNull(drawn.poll(10, TimeUnit.SECONDS)) { "no picture drawn" } }; info.set(0, 100, 0, 0) }
        }
        return 0
    }
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) {}
    @Implementation fun release() { released = true }
}

private inline fun <reified T : Any> handle(): T = ReflectionHelpers.callConstructor(T::class.java, ClassParameter.from(Long::class.javaPrimitiveType, 1L))

@Implements(EGL14::class)
class K90HdrEgl {
    companion object {
        @JvmStatic @Implementation fun eglGetDisplay(id: Int): EGLDisplay = handle()
        @JvmStatic @Implementation fun eglInitialize(d: EGLDisplay?, major: IntArray?, a: Int, minor: IntArray?, b: Int): Boolean = K90HdrPhone.fault != "init"
        @JvmStatic @Implementation fun eglChooseConfig(d: EGLDisplay?, attrs: IntArray?, a: Int, configs: Array<EGLConfig?>?, c: Int, size: Int, num: IntArray?, n: Int): Boolean {
            K90HdrPhone.bits += attrs!![attrs.indexOf(EGL14.EGL_RED_SIZE) + 1]
            if (K90HdrPhone.fault != "config") configs!![c] = handle()
            return true
        }
        @JvmStatic @Implementation fun eglCreateContext(d: EGLDisplay?, c: EGLConfig?, share: EGLContext?, attrs: IntArray?, a: Int): EGLContext { K90HdrPhone.made.incrementAndGet(); return handle() }
        @JvmStatic @Implementation fun eglCreateWindowSurface(d: EGLDisplay?, c: EGLConfig?, win: Any?, attrs: IntArray?, a: Int): EGLSurface {
            K90HdrPhone.drawing.set(K90HdrPhone.encoders.first { it.surface === win }); return handle()
        }
        @JvmStatic @Implementation fun eglMakeCurrent(d: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, c: EGLContext?): Boolean = K90HdrPhone.fault != "current"
        @JvmStatic @Implementation fun eglSwapBuffers(d: EGLDisplay?, s: EGLSurface?): Boolean {
            K90HdrPhone.swaps.incrementAndGet()
            return K90HdrPhone.fault != "swap" && K90HdrPhone.drawing.get()!!.drawn.add(K75MediaPlatform.presentation.get()!!)
        }
        @JvmStatic @Implementation fun eglDestroyContext(d: EGLDisplay?, c: EGLContext?): Boolean { K90HdrPhone.gone.incrementAndGet(); return true }
    }
}

/** The 10-bit encoder's try-out as it runs: what is drawn, what is kept, and what tells nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90HdrEncoder::class, K90HdrEgl::class, K75MediaEglExtShadow::class])
class K90HdrTenBitTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("klipp", 0)
    private val changed = AtomicInteger()
    private fun forget() { for (f in listOf("works", "running")) ReflectionHelpers.setStaticField(TenBitProbe::class.java, f, null) }
    @Before fun setUp() { K90HdrPhone.reset(); forget(); prefs.edit().clear().commit() }
    @After fun tearDown() { K90HdrPhone.reset(); forget() }

    private fun start() = TenBitProbe.start(ctx) { changed.incrementAndGet() }
    private fun answer(): Boolean? {
        start()
        val a = TenBitProbe.await(30_000)
        Thread.getAllStackTraces().keys.filter { it.name == "TenBitProbeDraw" }.forEach { it.join(10_000) }
        assertTrue("every encoder is given back", K90HdrPhone.encoders.all { it.released })
        assertEquals("every GPU context is given back", K90HdrPhone.made.get(), K90HdrPhone.gone.get())
        return a
    }
    private fun kept() = prefs.getString("ten_bit_encodes", null)

    @Test fun picturesThatComeOutAreKeptAsWorkingAndNotTriedAgain() {
        prefs.edit().putString("ten_bit_encodes", TenBitProbe.kept(false, "an older system")).commit()
        K90HdrPhone.gate = CountDownLatch(1)
        start(); start() // (one try-out at a time)
        K90HdrPhone.gate!!.countDown()
        assertEquals(true, answer())
        assertEquals(List(12) { it * 33_333_333L }, K90HdrPhone.encoders.single().seen.toList())
        assertEquals(listOf(10), K90HdrPhone.bits.toList())
        assertEquals(TenBitProbe.kept(true, android.os.Build.FINGERPRINT), kept())
        assertEquals(1, changed.get())
        prefs.edit().clear().commit(); start()
        assertEquals("known in this run", 1, K90HdrPhone.encoders.size)
    }

    @Test fun aSilentTenBitEncoderBesideAWorkingEightBitOneIsStuckAlsoAfterARestart() {
        K90HdrPhone.silent = { ten -> ten }
        assertEquals(false, answer())
        assertEquals(listOf(8, 10), K90HdrPhone.bits.sorted())
        assertEquals(TenBitProbe.kept(false, android.os.Build.FINGERPRINT), kept())
        forget()
        assertEquals("read back", false, answer())
        assertEquals("nothing new to tell", 2 to 1, K90HdrPhone.encoders.size to changed.get())
    }

    @Test fun anEncoderOrGpuThatCannotBeTriedTellsNothingAndIsTriedNextTime() {
        for (fault in listOf("open", "configure", "output", "init", "config", "current", "swap")) {
            K90HdrPhone.reset(); K90HdrPhone.fault = fault
            K90HdrPhone.silent = { true }
            assertNull(fault, answer())
            assertNull(fault, kept())
            assertEquals("$fault: the drawing ends at the first refusal", if (fault == "swap") 2 else 0, if (fault == "output") 0 else K90HdrPhone.swaps.get())
        }
        assertEquals(0, changed.get())
        K90HdrPhone.reset()
        assertEquals(true, answer())
    }
}
