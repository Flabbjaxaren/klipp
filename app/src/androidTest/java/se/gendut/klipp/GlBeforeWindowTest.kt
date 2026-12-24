package se.gendut.klipp

import android.content.Intent
import android.opengl.EGL14
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.Window
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Offscreen GL before the app's first window in the same process: on the Galaxy S21 Ultra the RenderThread then died with
 * EGL_BAD_ACCESS, "Failed to set damage region on surface". [GlHarness] now lets Android's renderer draw first
 * ([WindowRendererWarmUp]); this checks that order, and that a window then draws. Run this class alone (a process of its
 * own): once a window has been drawn, it proves nothing. The screen must be on and unlocked for the window.
 */
@RunWith(AndroidJUnit4::class)
class GlBeforeWindowTest {
    private fun useGl() = GlHarness(16, 16).use {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glFinish()
    }

    @Test fun closingFreesTheThreadAndKeepsTheDisplay() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        repeat(3) {
            useGl()
            assertEquals("no context left on the thread", EGL14.EGL_NO_CONTEXT, EGL14.eglGetCurrentContext())
            assertNotNull("the display is still initialized", EGL14.eglQueryString(display, EGL14.EGL_VERSION))
        }
        GlHarness(16, 16).run { close(); close() }
    }

    @Test fun androidsRendererDrawsBeforeAndAfterOffscreenGl() {
        GlHarness(16, 16).use {
            assertTrue("Android's renderer drew before the context was made", WindowRendererWarmUp.frames > 0)
        }
        val before = WindowRendererWarmUp.frames
        useGl()
        assertEquals("the warm-up is done once", before, WindowRendererWarmUp.frames)
        repeat(5) {
            useGl()
            assertTrue("Android's renderer still draws after offscreen GL", WindowRendererWarmUp.drawFrame())
        }
    }

    @Test fun aWindowDrawsAfterOffscreenGl() {
        repeat(2) { useGl() }
        val ins = InstrumentationRegistry.getInstrumentation()
        val activity = ins.startActivitySync(
            Intent(ins.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // frame metrics come after the RenderThread has drawn a frame (a crash there ends the process, and the test)
        val frames = CountDownLatch(20)
        val listener = Window.OnFrameMetricsAvailableListener { _, _, _ -> frames.countDown() }
        try {
            ins.runOnMainSync { activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (frames.count > 0 && System.nanoTime() < until) {
                ins.runOnMainSync { activity.window.decorView.invalidate() }
                frames.await(30, TimeUnit.MILLISECONDS)
            }
            assertTrue("the window drew its frames (${frames.count} missing)", frames.count == 0L)
        } finally {
            ins.runOnMainSync {
                runCatching { activity.window.removeOnFrameMetricsAvailableListener(listener) }
                activity.finish()
            }
        }
    }
}
