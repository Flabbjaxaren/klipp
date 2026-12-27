package se.gendut.klipp

import android.app.Dialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import android.util.Base64
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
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

/** The fingers and pictures of the bridge against a plain view that writes down what reaches it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K75BridgeTouchTest {
    @get:Rule val bridge = K75BridgeCalls()

    private class Touch(val action: Int, val x: Float, val y: Float, val fingers: Int, val span: Float, val source: Int)

    private class Pad(context: Context) : View(context) {
        val touches = ArrayList<Touch>()
        override fun onTouchEvent(e: MotionEvent): Boolean {
            touches += Touch(e.actionMasked, e.x, e.y, e.pointerCount, if (e.pointerCount > 1) e.getX(1) - e.getX(0) else 0f, e.source)
            return true
        }
    }

    private lateinit var screen: ActivityController<ComponentActivity>
    private lateinit var pad: Pad

    @Before fun setUp() {
        screen = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = screen.get()
        screen.create()
        pad = Pad(activity).apply { setBackgroundColor(Color.RED) }
        activity.setContentView(pad, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        screen.start().postCreate(null).resume().visible()
        shadowOf(Looper.getMainLooper()).idle()
        check(pad.width > 200 && pad.height > 250) { "the view wasn't laid out: ${pad.width}×${pad.height}" }
        McpBridge.activity = activity
    }

    @After fun tearDown() { screen.pause().stop().destroy() }

    private val moves get() = pad.touches.filter { it.action == MotionEvent.ACTION_MOVE }
    private fun from(t: Touch) = (t.x - pad.touches.first().x) to (t.y - pad.touches.first().y)

    @Test fun aDragRestsMovesAndGoesOnBeforeItLifts() {
        val r = bridge.tool("drag", "x1" to 50, "y1" to 100, "x2" to 110, "y2" to 160, "duration_ms" to 48, "press_ms" to 32,
            "then" to JSONArray(listOf(JSONArray(listOf(80, 120)))), "then_ms" to 32, "hold_ms" to 1)
        assertEquals("dragged (50.0, 100.0) → (110.0, 160.0)", r.text)
        assertEquals("no picture unless asked", 1, r.content.length())
        assertEquals(MotionEvent.ACTION_DOWN, pad.touches.first().action)
        assertEquals(MotionEvent.ACTION_UP, pad.touches.last().action)
        assertEquals(listOf(0f to 0f, 0f to 0f, 20f to 20f, 40f to 40f, 60f to 60f, 45f to 40f, 30f to 20f), moves.map { from(it) })
        assertEquals("it lifts where it ended", 30f to 20f, from(pad.touches.last()))
        assertTrue(pad.touches.all { it.fingers == 1 && it.source == InputDevice.SOURCE_TOUCHSCREEN })
    }

    @Test fun aDragWithoutItsEndNeverTouchesTheScreen() {
        assertTrue(bridge.tool("drag", "x1" to 50, "y1" to 100, "x2" to 110).error)
        assertTrue(bridge.tool("drag", "x2" to 110, "y2" to 100).error)
        assertTrue(bridge.tool("drag", "x1" to 50, "y1" to 100, "x2" to 60, "y2" to 100, "then" to JSONArray(listOf("up"))).error)
        assertEquals(0, pad.touches.size)
        // the shortest one is still a movement
        assertFalse(bridge.tool("drag", "x1" to 50, "y1" to 100, "x2" to 60, "y2" to 100, "duration_ms" to 0).error)
        assertEquals(listOf(10f to 0f), moves.map { from(it) })
    }

    @Test fun aPinchIsTwoFingersFromOneSpanToTheOther() {
        assertEquals("pinched", bridge.tool("pinch", "x" to 120, "y" to 150, "span1" to 40, "span2" to 100, "duration_ms" to 1).text)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP), pad.touches.map { it.action })
        assertEquals(listOf(1, 2, 2, 2, 2, 2, 1), pad.touches.map { it.fingers })
        assertEquals(listOf(40f, 60f, 80f, 100f, 100f), pad.touches.filter { it.fingers == 2 }.map { it.span })
        assertTrue(bridge.tool("pinch", "x" to 120, "y" to 150, "span1" to 40).error)
        assertEquals(7, pad.touches.size)
    }

    @Test fun aDialogOverTheAppTakesTheFinger() {
        val above = Pad(screen.get())
        val dialog = Dialog(screen.get()).apply { setContentView(above, ViewGroup.LayoutParams(120, 120)); show() }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val base = IntArray(2).also { screen.get().window.decorView.getLocationOnScreen(it) }
            val at = IntArray(2).also { above.getLocationOnScreen(it) }
            assertFalse(bridge.tool("tap", "x" to at[0] - base[0] + 60, "y" to at[1] - base[1] + 50).error)
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), above.touches.map { it.action })
            assertEquals(60f, above.touches.first().x, 0.01f)
            assertEquals(50f, above.touches.first().y, 0.01f)
            assertEquals("not the app under it", 0, pad.touches.size)
        } finally {
            dialog.dismiss()
        }
    }

    private fun picture(o: JSONObject) = Base64.decode(o.getString("data"), Base64.NO_WRAP).let { BitmapFactory.decodeByteArray(it, 0, it.size) }

    @Test fun aScreenshotIsAJpegOfTheWindowInTheAskedSize() {
        val decor = screen.get().window.decorView
        // (asked for size → the share of the window it is kept within)
        for ((asked, share) in listOf(0.5 to 0.5, 0.0 to 0.1, 4.0 to 1.0)) {
            val r = bridge.remote("screenshot", "scale" to asked)
            assertFalse(r.content.toString().take(200), r.error)
            val o = r.content.getJSONObject(0)
            assertEquals(listOf("image", "image/jpeg"), listOf(o.getString("type"), o.getString("mimeType")))
            val b = picture(o)
            assertEquals(listOf((decor.width * share).toInt(), (decor.height * share).toInt()), listOf(b.width, b.height))
            val c = b.getPixel(b.width / 2, b.height / 2)
            assertTrue(Integer.toHexString(c), Color.red(c) > 200 && Color.green(c) < 60 && Color.blue(c) < 60)
        }
    }

    @Test fun aHeldDragBringsItsPictureAndStillLifts() {
        val r = bridge.remote("drag", "x1" to 50, "y1" to 100, "x2" to 80, "y2" to 100, "duration_ms" to 16, "shot_while_held" to true, "scale" to 0.25)
        assertFalse(r.content.toString().take(200), r.error)
        assertEquals(2, r.content.length())
        assertEquals("dragged (50.0, 100.0) → (80.0, 100.0)", r.text)
        assertEquals((screen.get().window.decorView.width * 0.25).toInt(), picture(r.content.getJSONObject(1)).width)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), pad.touches.map { it.action })
    }
}
