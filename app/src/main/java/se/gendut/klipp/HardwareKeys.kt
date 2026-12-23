package se.gendut.klipp

import android.view.KeyEvent

/**
 * The space bar and Enter of a keyboard that is plugged in or paired. Android gives a key nobody waits for to the window's
 * first button: a space typed before the title field was tapped pressed "Projects", and the next opened another project
 * (the four-phone trial). Space plays and pauses instead, as in every editor. A key goes on as usual while text is written
 * and once the keyboard is used to move between the buttons (Tab, the arrows) – then Space and Enter press the marked one.
 */
class HardwareKeys(private val play: () -> Unit) {
    private var moving = false
    private var held = false

    /** The screen was touched: the keyboard's mark is gone. */
    fun touched() { moving = false }

    /** Whether [key] was taken here ([down]: pressed – it comes again when let go; [writing]: a text field has the keys). */
    fun take(key: Int, down: Boolean, repeat: Boolean, writing: Boolean): Boolean {
        when (key) {
            KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!writing) moving = true
                return false
            }
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Unit
            else -> return false
        }
        if (writing || moving) { held = false; return false }
        // (the first press after a touch is Android's own, spent on leaving the touch mode: only its letting go comes here)
        val pressed = if (down) !repeat && !held else !held
        held = down
        if (key == KeyEvent.KEYCODE_SPACE && pressed) play()
        return true
    }

    companion object {
        /** Plays or pauses the film; null where it isn't in front (the projects, the settings, the media). */
        @Volatile var playPause: (() -> Unit)? = null
    }
}
