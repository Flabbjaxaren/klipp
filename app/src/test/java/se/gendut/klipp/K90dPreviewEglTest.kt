package se.gendut.klipp

import android.opengl.*
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultGlObjectsProvider
import androidx.media3.effect.KlippPrecision
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.engine.TenBitGlObjectsProvider

private var nextHandle = 100L
private inline fun <reified T : Any> k90dHandle(): T = ReflectionHelpers.callConstructor(T::class.java, ClassParameter.from(Long::class.javaPrimitiveType, ++nextHandle))

@Implements(EGL14::class)
class K90dEgl {
    companion object {
        var ok = true; var count = 1; var windows = 0
        var window: EGLSurface? = null
        @JvmStatic @Implementation fun eglChooseConfig(d: EGLDisplay?, a: IntArray?, ao: Int, c: Array<EGLConfig?>?, co: Int, size: Int, n: IntArray?, no: Int): Boolean {
            assertArrayEquals(GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_1010102, a)
            if (count > 0) c!![co] = k90dHandle<EGLConfig>()
            n!![no] = count
            return ok
        }
        @JvmStatic @Implementation fun eglCreateWindowSurface(d: EGLDisplay?, c: EGLConfig?, w: Any?, a: IntArray?, o: Int): EGLSurface? { windows++; return window }
    }
}

@OptIn(UnstableApi::class)
@Implements(value = DefaultGlObjectsProvider::class, isInAndroidSdk = false)
class K90dBase {
    companion object { var surfaces = 0; var surface: EGLSurface? = null; var attrs: IntArray? = null }
    @Implementation fun createEglSurface(d: EGLDisplay?, w: Any?, transfer: Int, encoder: Boolean): EGLSurface? { surfaces++; return surface }
    @Implementation fun createEglContext(d: EGLDisplay?, version: Int, a: IntArray?): EGLContext { attrs = a; return k90dHandle() }
}

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90dEgl::class, K90dBase::class])
class K90dPreviewEglTest {
    private lateinit var display: EGLDisplay
    private var oldLast: String? = null
    private var oldYuv = false
    private val sdr = listOf(C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_GAMMA_2_2)

    @Before fun setUp() {
        Str.init(RuntimeEnvironment.getApplication())
        oldLast = TenBitGlObjectsProvider.lastDisplay; oldYuv = KlippPrecision.sdrYuv
        display = k90dHandle()
        K90dEgl.ok = true; K90dEgl.count = 1; K90dEgl.windows = 0; K90dEgl.window = k90dHandle()
        K90dBase.surfaces = 0; K90dBase.surface = k90dHandle(); K90dBase.attrs = null
        TenBitGlObjectsProvider.lastDisplay = null
    }
    @After fun tearDown() {
        TenBitGlObjectsProvider.lastDisplay = oldLast; KlippPrecision.sdrYuv = oldYuv
    }
    private fun make(p: TenBitGlObjectsProvider, transfer: Int, encoder: Boolean) = p.createEglSurface(display, Any(), transfer, encoder)
    private fun failures() = listOf<() -> Unit>(
        { K90dEgl.window = null }, { K90dEgl.window = EGL14.EGL_NO_SURFACE }, { K90dEgl.ok = false }, { K90dEgl.count = 0 })

    @Test fun tenBitSurface() {
        for (t in sdr) for (encoder in listOf(false, true)) {
            TenBitGlObjectsProvider.lastDisplay = null
            assertSame(K90dEgl.window, make(TenBitGlObjectsProvider(true, requireTenBit = true), t, encoder))
            assertEquals(if (encoder) null else "RGBA_1010102", TenBitGlObjectsProvider.lastDisplay)
        }
        assertEquals(0, K90dBase.surfaces)
    }
    @Test fun optionalFailuresFallBackToEightBit() = failures().forEach { fail ->
        K90dEgl.ok = true; K90dEgl.count = 1; K90dEgl.window = k90dHandle(); fail()
        for (t in sdr) for (encoder in listOf(false, true)) {
            TenBitGlObjectsProvider.lastDisplay = null
            assertSame(K90dBase.surface, make(TenBitGlObjectsProvider(true), t, encoder))
            assertEquals(if (encoder) null else "RGBA_8888", TenBitGlObjectsProvider.lastDisplay)
        }
    }
    @Test fun requiredEncoderNeverFallsBack() = failures().forEach { fail ->
        K90dEgl.ok = true; K90dEgl.count = 1; K90dEgl.window = k90dHandle(); fail()
        for (t in sdr) {
            val e = assertThrows(GlUtil.GlException::class.java) { make(TenBitGlObjectsProvider(true, requireTenBit = true), t, true) }
            assertEquals(Str.t(R.string.playback_no_ten_surface), e.message)
        }
        assertEquals(0, K90dBase.surfaces)
        assertNull(TenBitGlObjectsProvider.lastDisplay)
    }
    @Test fun hdrAndEightBitModeUseBase() {
        for (t in listOf(C.COLOR_TRANSFER_HLG, C.COLOR_TRANSFER_ST2084)) {
            assertSame(K90dBase.surface, make(TenBitGlObjectsProvider(true, requireTenBit = true), t, false))
            assertEquals("HDR", TenBitGlObjectsProvider.lastDisplay)
            assertSame(K90dBase.surface, make(TenBitGlObjectsProvider(true, requireTenBit = true), t, true))
        }
        assertSame(K90dBase.surface, make(TenBitGlObjectsProvider(false), C.COLOR_TRANSFER_SDR, false))
        assertEquals("RGBA_8888", TenBitGlObjectsProvider.lastDisplay)
        assertEquals(0, K90dEgl.windows)
    }
    @Test fun contextAttributesAndYuvChoice() {
        val eight = intArrayOf(EGL14.EGL_NONE)
        for ((ten, count) in listOf(true to 1, true to 0, false to 1)) {
            K90dEgl.count = count
            TenBitGlObjectsProvider(ten).createEglContext(display, 3, eight)
            assertSame(if (ten && count > 0) GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_1010102 else eight, K90dBase.attrs)
        }
        for (global in listOf(false, true)) {
            KlippPrecision.sdrYuv = global
            assertEquals(global, TenBitGlObjectsProvider(true).klippSdrYuv())
            assertEquals(!global, TenBitGlObjectsProvider(true, !global).klippSdrYuv())
        }
    }
}
