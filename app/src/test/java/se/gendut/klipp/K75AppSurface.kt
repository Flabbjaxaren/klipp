package se.gendut.klipp

import android.graphics.Canvas
import android.graphics.Rect
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSurfaceView
import org.robolectric.util.ReflectionHelpers

/**
 * A SurfaceView whose holder keeps the size it was given. Robolectric's own holder has no frame at all (null), which no
 * phone answers. Use it with `@Config(shadows = [K75SurfaceViewShadow::class])`.
 */
@Implements(SurfaceView::class)
class K75SurfaceViewShadow : ShadowSurfaceView() {
    private val stable by lazy { K75SurfaceHolder() }

    @Implementation
    override fun getHolder(): SurfaceHolder = stable
}

/**
 * The same holder, frame and surface for the view's whole life. The surface is there but never made, as before a phone's
 * first surfaceCreated: nothing is drawn on it or read from it, and no callback is called.
 */
class K75SurfaceHolder : SurfaceHolder {
    private val frame = Rect()
    private val unmade: Surface by lazy { ReflectionHelpers.callConstructor(Surface::class.java).also { it.release() } }
    /** Who listens now, in order. */
    val callbacks = LinkedHashSet<SurfaceHolder.Callback>()

    override fun getSurfaceFrame(): Rect = frame
    override fun getSurface(): Surface = unmade
    /** Every size it was given that wasn't the one it had, the first included. */
    val given = ArrayList<Rect>()
    override fun setFixedSize(width: Int, height: Int) {
        if (frame.width() == width && frame.height() == height) return
        frame.set(0, 0, width, height)
        given += Rect(frame)
    }
    override fun addCallback(callback: SurfaceHolder.Callback) { callbacks += callback }
    override fun removeCallback(callback: SurfaceHolder.Callback) { callbacks -= callback }

    override fun isCreating(): Boolean = false
    override fun setSizeFromLayout() {}
    override fun setFormat(format: Int) {}
    override fun setKeepScreenOn(screenOn: Boolean) {}
    @Deprecated("Deprecated in Java")
    override fun setType(type: Int) {}
    override fun lockCanvas(): Canvas? = null
    override fun lockCanvas(dirty: Rect?): Canvas? = null
    override fun unlockCanvasAndPost(canvas: Canvas?) {}
}
