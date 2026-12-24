package se.gendut.klipp.engine

import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi

/**
 * An OpenGL ES 3 context without a window, current on the thread that makes it. [close] on the same thread.
 *
 * The EGL display is one for the whole process, shared with the RenderThread that draws the app's windows. So [close]
 * frees only what was made here (the placeholder surface, the context, the thread's EGL state) and never terminates the
 * display. Its initialization is kept on purpose: with that reference left, no balanced eglTerminate elsewhere (Media3's
 * release) can tear the display down either, also when this ran before the first window.
 */
@UnstableApi
class OffscreenGl : AutoCloseable {
    private val display: EGLDisplay = GlUtil.getDefaultEglDisplay()
    private val context: EGLContext = GlUtil.createEglContext(EGL14.EGL_NO_CONTEXT, display, 3, GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888)
    /** EGL_NO_SURFACE where the phone allows a context without a surface. */
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var closed = false

    init {
        try {
            surface = GlUtil.createFocusedPlaceholderEglSurface(context, display)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}
