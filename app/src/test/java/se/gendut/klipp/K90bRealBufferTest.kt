package se.gendut.klipp

import android.graphics.*
import android.util.Size
import android.view.TextureView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowView

@Implements(TextureView::class)
class K90bShadowTexture : ShadowView() {
    @Implementation fun isAvailable(): Boolean = available
    @Implementation fun getSurfaceTexture(): SurfaceTexture? = surface
    @Implementation fun getBitmap(width: Int, height: Int): Bitmap {
        failure?.let { throw it }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .also { it.eraseColor(Color.RED); made += it }
    }
    companion object {
        var available = true
        var surface: SurfaceTexture? = null
        var failure: Throwable? = null
        val made = mutableListOf<Bitmap>()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90bShadowTexture::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90bRealBufferTest {
    private val fake = K90bShadowTexture.Companion
    private val texture = SurfaceTexture(0)
    private lateinit var view: TextureView
    private lateinit var cover: SurfaceCover

    @Before fun setUp() {
        fake.available = true; fake.surface = texture; fake.failure = null; fake.made.clear()
        view = TextureView(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 100, 50) }
        cover = SurfaceCover().also { it.textureView = view }
    }
    @After fun tearDown() {
        if (::cover.isInitialized) cover.textureView = null
        fake.surface = null; fake.failure = null; fake.available = true
        fake.made.forEach { it.recycle() }; fake.made.clear(); texture.release()
    }
    private fun verify(image: ImageBitmap?, w: Int, h: Int) {
        val bitmap = image!!.asAndroidBitmap()
        assertSame(fake.made.last(), bitmap)
        assertEquals(w, bitmap.width); assertEquals(h, bitmap.height)
        assertEquals(Color.RED, bitmap.getPixel(w - 1, h - 1))
    }
    private suspend fun assertNone() {
        assertNull(cover.grab(true)); assertNull(cover.take(true, 1.0))
    }
    @Test fun bufferSizeWinsOverViewSize() = runBlocking<Unit> {
        view.tag = Size(320, 180); verify(cover.grab(true), 320, 180)
        view.tag = Size(640, 360); verify(cover.grab(true), 640, 360)
        view.layout(0, 0, 200, 200)
        val standing = cover.take(true, 1.0)!!
        verify(standing.image, 640, 360); assertFalse(standing.whole)
        view.tag = null; verify(cover.grab(true), 200, 200)
    }
    @Test fun missingSurfaceOrSizeGivesNull() = runBlocking<Unit> {
        fake.available = false; assertNone()
        fake.available = true; fake.surface = null; assertNone()
        fake.surface = texture; view.tag = Size(0, 360); assertNone()
        view.tag = Size(640, 0); assertNone()
        cover.textureView = null; assertNone()
        assertNull(cover.grab(false))
        assertTrue(fake.made.isEmpty())
    }
    @Test fun errorGivesNull() = runBlocking<Unit> {
        fake.failure = IllegalStateException("copy"); assertNone()
    }
    @Test fun cancellationIsRethrown() {
        fake.failure = CancellationException("stop")
        assertThrows(CancellationException::class.java) { runBlocking { cover.grab(true) } }
        assertThrows(CancellationException::class.java) { runBlocking { cover.take(true, 1.0) } }
    }
}
