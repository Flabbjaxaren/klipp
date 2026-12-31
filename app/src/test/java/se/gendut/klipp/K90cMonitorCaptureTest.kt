package se.gendut.klipp

import android.graphics.*
import android.os.Handler
import android.view.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect as Area
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@Implements(PixelCopy::class)
class K90cPixelCopy {
    companion object {
        var color = 0
        var result = PixelCopy.SUCCESS
        var calls = 0
        var source = Rect()
        var surfaceColor = android.graphics.Color.BLUE
        var surfaceResult = PixelCopy.SUCCESS
        var surfaceCalls = 0
        var surfaceDest = 0 to 0

        fun resetSurface() {
            surfaceColor = android.graphics.Color.BLUE
            surfaceResult = PixelCopy.SUCCESS
            surfaceCalls = 0
            surfaceDest = 0 to 0
        }

        @JvmStatic @Implementation
        fun request(source: SurfaceView, dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
            surfaceCalls++
            surfaceDest = dest.width to dest.height
            if (surfaceResult == PixelCopy.SUCCESS) dest.eraseColor(surfaceColor)
            listener.onPixelCopyFinished(surfaceResult)
        }

        @JvmStatic @Implementation
        fun request(window: Window, src: Rect, dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
            calls++
            source = Rect(src)
            if (result == PixelCopy.SUCCESS) dest.eraseColor(color)
            listener.onPixelCopyFinished(result)
        }
    }
}

private object K90cClock : MonotonicFrameClock {
    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(System.nanoTime())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90cPixelCopy::class, K90BridgeSurfaceShadow::class, K75SurfaceViewShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90cMonitorCaptureTest {
    @get:Rule val rule = createComposeRule()
    private val cover = SurfaceCover()
    private var size by mutableStateOf(DpSize(160.dp, 90.dp))
    private var clip by mutableStateOf(160.dp)
    private var shown by mutableStateOf(true)

    @Before fun setUp() {
        K90cPixelCopy.color = android.graphics.Color.RED
        K90cPixelCopy.result = PixelCopy.SUCCESS
        K90cPixelCopy.calls = 0
        rule.setContent {
            val context = LocalView.current.context
            val texture = remember { TextureView(context) }
            SideEffect { cover.textureView = texture }
            if (shown) Box(Modifier.size(clip, size.height).clipToBounds()) {
                Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).size(size)
                    .onGloballyPositioned { cover.at = it })
            }
        }
    }

    private fun capture(crop: ((Area) -> Unit)? = null): ImageBitmap? {
        val image = rule.runOnIdle { runBlocking(K90cClock) { cover.grabWhole(true, crop) } }
        rule.runOnIdle { assertFalse(cover.taking) }
        return image
    }

    private fun assertImage(image: ImageBitmap?, width: Dp, height: Dp) {
        assertNotNull(image)
        val w = with(rule.density) { width.roundToPx() }
        val h = with(rule.density) { height.roundToPx() }
        assertEquals(w to h, image!!.width to image.height)
        assertEquals(w to h, K90cPixelCopy.source.width() to K90cPixelCopy.source.height())
        assertEquals(K90cPixelCopy.color, image.asAndroidBitmap().getPixel(w - 1, h - 1))
    }

    @Test fun panelSwapUsesNewSize() {
        assertImage(capture(), 160.dp, 90.dp)
        rule.runOnIdle { size = DpSize(240.dp, 135.dp); clip = 240.dp }
        K90cPixelCopy.color = android.graphics.Color.BLUE
        assertImage(capture(), 240.dp, 135.dp)
    }

    @Test fun clippedMonitorReportsCropFractions() {
        rule.runOnIdle { clip = 80.dp }
        assertNull(capture())
        assertEquals(0, K90cPixelCopy.calls)
        var area: Area? = null
        assertImage(capture { area = it }, 80.dp, 90.dp)
        assertEquals(Area(0f, 0f, 0.5f, 1f), area)
    }

    @Test fun copyErrorAndDetachedSurfaceReturnNull() {
        K90cPixelCopy.result = PixelCopy.ERROR_SOURCE_NO_DATA
        assertNull(capture())
        assertEquals(1, K90cPixelCopy.calls)
        K90cPixelCopy.result = PixelCopy.SUCCESS
        rule.runOnIdle { shown = false }
        assertNull(capture())
        rule.runOnIdle { cover.textureView = null }
        assertNull(capture())
        assertEquals(1, K90cPixelCopy.calls)
    }

    private val translucentRed = android.graphics.Color.argb(128, 255, 0, 0)
    private val noCrop: (Area) -> Unit = {}

    private fun withSurfaceView(
        visible: Boolean = true,
        valid: Boolean = true,
        frame: Rect = Rect(0, 0, 1920, 1080),
        block: () -> Unit,
    ) {
        val video = org.robolectric.util.ReflectionHelpers.callConstructor(Surface::class.java)
        if (valid) K90BridgeSurfaceShadow.made += video
        K90cPixelCopy.resetSurface()
        try {
            rule.runOnIdle {
                cover.surfaceView = object : SurfaceView(cover.textureView!!.context) {
                    override fun isShown() = visible
                    private val own = object : SurfaceHolder by K75SurfaceHolder() {
                        override fun getSurface() = video
                        override fun getSurfaceFrame() = frame
                    }
                    override fun getHolder(): SurfaceHolder = own
                }
            }
            block()
        } finally {
            cover.surfaceView = null
            K90BridgeSurfaceShadow.made.remove(video)
            video.release()
        }
    }

    @Test fun aVisitEndingDuringFullCopyCannotPublishThePicture() = withSurfaceView {
        rule.runOnIdle {
            runBlocking(K90cClock) {
                val calls = K90cPixelCopy.calls
                assertFalse(cover.handOver(null, 1.0, 7L) { K90cPixelCopy.calls == calls })
                assertTrue(K90cPixelCopy.calls > calls)
                assertNull(cover.standing)
                assertTrue(cover.handOver(null, 1.0, 8L))
                assertEquals(8L, cover.standing?.epoch)
                assertTrue(cover.standing!!.whole)
                val before = K90cPixelCopy.calls
                assertTrue(cover.handOver(null, 1.0, 9L, canCopy = false))
                assertNull(cover.standing)
                assertEquals(before, K90cPixelCopy.calls)
            }
        }
    }

    @Test fun invalidSurfaceCannotProvideAFrame() = withSurfaceView(valid = false) {
        assertNull(captureSv(monitor = false))
        assertEquals(0, K90cPixelCopy.surfaceCalls)
    }

    @Test fun zeroHeightSkipsTheSurface() = withSurfaceView(frame = Rect(0, 0, 100, 0)) {
        assertNull(captureSv(monitor = false))
        assertEquals(0, K90cPixelCopy.surfaceCalls)
    }

    /** SurfaceView path (texture = false). monitor = true gives monitorOnly (a crop callback is passed). */
    private fun captureSv(monitor: Boolean, window: Int = translucentRed): ImageBitmap? {
        K90cPixelCopy.color = window
        val image = rule.runOnIdle {
            runBlocking(K90cClock) { cover.grabWhole(false, if (monitor) noCrop else null) }
        }
        rule.runOnIdle { assertFalse(cover.taking) }
        return image
    }

    private fun lastPixel(image: ImageBitmap?): Int =
        image!!.asAndroidBitmap().getPixel(image.width - 1, image.height - 1)

    private fun assertNear(expected: Int, actual: Int, tol: Int = 1) {
        val shifts = listOf(24, 16, 8, 0)
        for (s in shifts) {
            val e = (expected ushr s) and 0xFF
            val a = (actual ushr s) and 0xFF
            assertTrue("channel@$s expected $e got $a", kotlin.math.abs(e - a) <= tol)
        }
    }

    private val blueOpaque = android.graphics.Color.BLUE

    @Test fun svMonitorTranslucentRedOverBlue() = withSurfaceView {
        val image = captureSv(monitor = true)
        assertEquals(1, K90cPixelCopy.surfaceCalls)
        // red a=128 over blue: R≈128, G=0, B≈127, opaque
        assertNear(android.graphics.Color.argb(255, 128, 0, 127), lastPixel(image))
    }

    @Test fun svMonitorFullyTransparentShowsSurface() = withSurfaceView {
        val image = captureSv(monitor = true, window = android.graphics.Color.TRANSPARENT)
        assertEquals(1, K90cPixelCopy.surfaceCalls)
        assertNear(blueOpaque, lastPixel(image), 0)
    }

    @Test fun svMonitorOpaqueWindowDoesNotCopySurface() = withSurfaceView {
        val image = captureSv(monitor = true, window = android.graphics.Color.RED)
        assertEquals(0, K90cPixelCopy.surfaceCalls)
        assertEquals(1, K90cPixelCopy.calls)
        assertNear(android.graphics.Color.RED, lastPixel(image), 0)
    }

    @Test fun svFullImageSurfaceErrorReturnsNull() = withSurfaceView {
        K90cPixelCopy.surfaceResult = PixelCopy.ERROR_SOURCE_NO_DATA
        assertNull(captureSv(monitor = false))
    }

    @Test fun svMonitorTranslucentSurfaceErrorReturnsNull() = withSurfaceView {
        K90cPixelCopy.surfaceResult = PixelCopy.ERROR_SOURCE_NO_DATA
        assertNull(captureSv(monitor = true))
        assertEquals(1, K90cPixelCopy.surfaceCalls) // it was asked, and failed
    }

    @Test fun svWindowCopyErrorReturnsNullWithoutAskingSurface() = withSurfaceView {
        K90cPixelCopy.result = PixelCopy.ERROR_SOURCE_NO_DATA
        assertNull(captureSv(monitor = true))
        assertEquals(0, K90cPixelCopy.surfaceCalls)
    }

    @Test fun svZeroSizeFrameReturnsNull() = withSurfaceView(frame = Rect(0, 0, 0, 0)) {
        assertNull(captureSv(monitor = true))
        assertNull(captureSv(monitor = false))
        assertEquals(0, K90cPixelCopy.surfaceCalls)
    }

    @Test fun svNotShownReturnsNull() = withSurfaceView(visible = false) {
        assertNull(captureSv(monitor = true))
        assertNull(captureSv(monitor = false))
        assertEquals(0, K90cPixelCopy.surfaceCalls)
    }

    @Test fun svMonitorCopiesAtExplicitMonitorSize() = withSurfaceView {
        val image = captureSv(monitor = true)!!
        assertEquals(image.width to image.height, K90cPixelCopy.surfaceDest)
        assertNotEquals(1920 to 1080, K90cPixelCopy.surfaceDest)
    }

    @Test fun svFullImageCopiesAtFrameSizeAndScalesToMonitor() = withSurfaceView {
        val image = captureSv(monitor = false)
        assertEquals(1920 to 1080, K90cPixelCopy.surfaceDest)
        val w = with(rule.density) { 160.dp.roundToPx() }
        val h = with(rule.density) { 90.dp.roundToPx() }
        assertEquals(w to h, image!!.width to image.height)
        assertNear(android.graphics.Color.argb(255, 128, 0, 127), lastPixel(image))
    }

    @Test fun svTimeoutWithZeroCopyMsReturnsNull() = withSurfaceView {
        val image = rule.runOnIdle { runBlocking(K90cClock) { cover.grab(false, null, 0) } }
        assertNull(image)
        assertEquals(0, K90cPixelCopy.surfaceCalls)
    }
}
