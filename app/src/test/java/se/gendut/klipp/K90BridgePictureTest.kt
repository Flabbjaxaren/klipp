package se.gendut.klipp

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** The screen's own copy: the window red with a hole where a video lies, each video as its test says. */
@Implements(PixelCopy::class)
class K90BridgePixelCopyShadow {
    companion object {
        @Volatile var window = PixelCopy.SUCCESS
        val holes = CopyOnWriteArrayList<Rect>()
        /** Paints the video's picture; its answer is the copy's. */
        @Volatile var video: (SurfaceView, Bitmap) -> Int = { _, _ -> PixelCopy.SUCCESS }
        val asked = CopyOnWriteArrayList<SurfaceView>()
        fun reset() { window = PixelCopy.SUCCESS; holes.clear(); asked.clear(); video = { _, _ -> PixelCopy.SUCCESS } }

        @JvmStatic @Implementation fun request(source: Window, dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
            val c = Canvas(dest)
            c.drawColor(Color.RED)
            for (h in holes) c.drawRect(h, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) })
            val answer = window
            handler.post { listener.onPixelCopyFinished(answer) }
        }
        @JvmStatic @Implementation fun request(source: SurfaceView, dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
            asked += source
            val answer = video(source, dest)
            handler.post { listener.onPixelCopyFinished(answer) }
        }
    }
}

/** Which surfaces are there, by the test's word: none has anything native behind it. */
@Implements(Surface::class)
class K90BridgeSurfaceShadow {
    companion object { val made: MutableSet<Surface> = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Surface, Boolean>())) }
    @field:RealObject lateinit var real: Surface
    @Implementation fun isValid(): Boolean = real in made
}

/** The bridge's screenshot put together of the window, the videos under it and the dialogs over it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90BridgePixelCopyShadow::class, K90BridgeSurfaceShadow::class, K75SurfaceViewShadow::class])
class K90BridgePictureTest {
    @get:Rule val bridge = K75BridgeCalls()

    private class Video(context: Context, made: Boolean) : SurfaceView(context) {
        private val surface = ReflectionHelpers.callConstructor(Surface::class.java).also { if (made) K90BridgeSurfaceShadow.made += it }
        private val own = object : SurfaceHolder by K75SurfaceHolder() { override fun getSurface(): Surface = this@Video.surface }
        override fun getHolder(): SurfaceHolder = own
    }

    private lateinit var screen: ActivityController<ComponentActivity>
    private lateinit var page: FrameLayout

    @Before fun setUp() {
        K90BridgePixelCopyShadow.reset()
        screen = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = screen.get()
        screen.create()
        page = FrameLayout(activity)
        activity.setContentView(page, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        screen.start().postCreate(null).resume().visible()
        idle()
        McpBridge.activity = activity
    }

    @After fun tearDown() {
        screen.pause().stop().destroy()
        K90BridgePixelCopyShadow.reset()
        K90BridgeSurfaceShadow.made.clear()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun video(top: Int, w: Int = 60, h: Int = 60, made: Boolean = true, visible: Boolean = true) = Video(screen.get(), made).also { v ->
        v.visibility = if (visible) View.VISIBLE else View.GONE
        page.addView(v, FrameLayout.LayoutParams(w, h).apply { leftMargin = 40; topMargin = top })
    }

    /** Where [v] is in the picture. */
    private fun place(v: View): Rect {
        val base = IntArray(2).also { screen.get().window.decorView.getLocationOnScreen(it) }
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        return Rect(at[0] - base[0], at[1] - base[1], at[0] - base[0] + v.width, at[1] - base[1] + v.height)
    }

    private fun picture(): Bitmap {
        val r = bridge.remote("screenshot", "scale" to 1.0)
        assertFalse(r.content.toString().take(200), r.error)
        val b = Base64.decode(r.content.getJSONObject(0).getString("data"), Base64.NO_WRAP)
        return BitmapFactory.decodeByteArray(b, 0, b.size)
    }

    private fun assertColor(what: String, want: Int, b: Bitmap, at: Rect) {
        val c = b.getPixel(at.centerX(), at.centerY())
        val off = listOf(Color.red(c) - Color.red(want), Color.green(c) - Color.green(want), Color.blue(c) - Color.blue(want)).maxOf { kotlin.math.abs(it) }
        assertTrue("$what: ${Integer.toHexString(c)}, not ${Integer.toHexString(want)}", off < 40)
    }

    @Test fun eachVideoFillsItsOwnHoleAndOneThatCannotBeReadStopsNothing() {
        val playing = video(20)
        val empty = video(100)
        val leaving = video(180)
        // none of these has a picture to ask for
        video(260, visible = false); video(260, made = false); video(260, w = 0); video(260, h = 0)
        idle()
        val at = listOf(playing, empty, leaving).map { place(it) }
        assertTrue("$at", at.all { it.width() == 60 && it.height() == 60 })
        K90BridgePixelCopyShadow.holes += at
        K90BridgePixelCopyShadow.video = { v, b ->
            b.eraseColor(Color.BLUE)
            when (v) {
                playing -> PixelCopy.SUCCESS
                empty -> PixelCopy.ERROR_SOURCE_NO_DATA
                else -> throw IllegalArgumentException("Surface isn't valid")
            }
        }
        val b = picture()
        assertEquals("only the videos on screen", listOf<SurfaceView>(playing, empty, leaving), K90BridgePixelCopyShadow.asked.toList())
        assertColor("the video in its place", Color.BLUE, b, at[0])
        assertColor("a video without a picture", Color.BLACK, b, at[1])
        assertColor("a video going away", Color.BLACK, b, at[2])
        assertColor("the window beside them", Color.RED, b, Rect(at[0]).apply { offset(100, 0) })
    }

    @Test fun aVideoLiesUnderTheWindowNeverOverIt() {
        val v = video(20)
        idle()
        val at = place(v)
        // (the app draws a control over the upper half of the video)
        K90BridgePixelCopyShadow.holes += Rect(at.left, at.centerY(), at.right, at.bottom)
        K90BridgePixelCopyShadow.video = { _, b -> b.eraseColor(Color.BLUE); PixelCopy.SUCCESS }
        val b = picture()
        assertColor("the control", Color.RED, b, Rect(at.left, at.top, at.right, at.centerY()))
        assertColor("the video below it", Color.BLUE, b, Rect(at.left, at.centerY(), at.right, at.bottom))
    }

    @Test fun aWindowThatCannotBeCopiedIsSaidWithItsReason() {
        K90BridgePixelCopyShadow.window = PixelCopy.ERROR_SOURCE_NO_DATA
        val r = bridge.remote("screenshot")
        assertTrue(r.error)
        assertEquals("IllegalStateException: the screenshot failed (${PixelCopy.ERROR_SOURCE_NO_DATA})", r.text)
        K90BridgePixelCopyShadow.window = PixelCopy.SUCCESS
        assertColor("the next one works", Color.RED, picture(), Rect(100, 100, 120, 120))
    }

    @Test fun aDialogIsInThePictureOnlyWhileItShows() {
        val inside = View(screen.get()).apply { setBackgroundColor(Color.GREEN) }
        val dialog = Dialog(screen.get()).apply { setContentView(inside, ViewGroup.LayoutParams(120, 120)); show() }
        try {
            idle()
            val at = place(inside)
            assertColor("over the app", Color.GREEN, picture(), at)
            dialog.hide()
            idle()
            assertColor("hidden, though its window is still there", Color.RED, picture(), at)
        } finally {
            dialog.dismiss()
        }
    }
}
