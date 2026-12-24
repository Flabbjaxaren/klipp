package se.gendut.klipp

import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.opengl.EGL14

/**
 * Lets Android's own renderer (the RenderThread that draws every window of the process) set up its EGL and draw before
 * a test makes a GL context. In the app a window always comes first; in an instrumented test process there is none, and
 * on the Galaxy S21 Ultra the first window drawn after offscreen GL sometimes died with EGL_BAD_ACCESS.
 *
 * It draws into an [ImageReader] instead of a window: no activity, and the screen may be off or locked.
 */
object WindowRendererWarmUp {
    private const val SIZE = 16
    private const val FRAMES = 3
    private const val ATTEMPTS = 50

    /** Kept for the life of the process: without any renderer left, the RenderThread may give up its EGL context. */
    private class Target {
        val reader: ImageReader = ImageReader.newInstance(SIZE, SIZE, PixelFormat.RGBA_8888, 2,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN)
        val node = RenderNode("warm-up").apply { setPosition(0, 0, SIZE, SIZE) }
        val renderer = HardwareRenderer().apply { setSurface(reader.surface); setContentRoot(node) }
    }
    private val target by lazy { Target() }

    /** Frames drawn so far. */
    var frames = 0
        private set

    /**
     * Before the first offscreen context; does nothing once done. Nor does it with a context current on this thread:
     * GL is already in use then, and the order can't be mended.
     */
    @Synchronized fun ensure() {
        if (frames >= FRAMES || EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT) return
        while (frames < FRAMES) check(drawFrame()) { "Android's renderer drew no frame before the test's GL" }
    }

    /** One frame drawn by the RenderThread and received: false if none came, or not with the color drawn. */
    @Synchronized fun drawFrame(): Boolean {
        val t = target
        repeat(ATTEMPTS) {
            t.node.beginRecording().drawColor(Color.GREEN)
            t.node.endRecording()
            t.renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            val image = t.reader.acquireNextImage()
            if (image != null) {
                val green = image.use { it.planes[0].buffer.get(1).toInt() and 255 }
                if (green != 255) return false
                frames++
                return true
            }
            // (the renderer may skip a frame, for one when it already drew for the same vsync)
            Thread.sleep(10)
        }
        return false
    }
}
