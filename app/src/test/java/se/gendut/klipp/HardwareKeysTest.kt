package se.gendut.klipp

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareKeysTest {
    private var plays = 0
    private val keys = HardwareKeys { plays++ }
    private fun press(k: Int, writing: Boolean = false): Boolean = keys.take(k, true, false, writing).also { keys.take(k, false, false, writing) }

    @Test fun spacePlaysAndNeverPressesAButtonNobodyMarked() {
        assertTrue(press(KeyEvent.KEYCODE_SPACE))
        assertEquals(1, plays)
        assertTrue("Enter neither", press(KeyEvent.KEYCODE_ENTER))
        assertEquals(1, plays)
        assertTrue("held down it plays once", keys.take(KeyEvent.KEYCODE_SPACE, true, true, false))
        assertEquals(1, plays)
    }

    /** Android takes the first press after a touch for itself; the letting go is what is left of it. */
    @Test fun theFirstPressAfterATouchCounts() {
        keys.touched()
        assertTrue(keys.take(KeyEvent.KEYCODE_SPACE, false, false, false))
        assertEquals(1, plays)
        press(KeyEvent.KEYCODE_SPACE)
        assertEquals(2, plays)
    }

    @Test fun textAndKeyboardNavigationKeepTheirKeys() {
        assertFalse(press(KeyEvent.KEYCODE_SPACE, writing = true))
        assertFalse(press(KeyEvent.KEYCODE_TAB))
        assertFalse("presses the marked button", press(KeyEvent.KEYCODE_SPACE))
        keys.touched()
        assertTrue(press(KeyEvent.KEYCODE_SPACE))
        assertEquals(1, plays)
        assertFalse(press(KeyEvent.KEYCODE_H))
    }
}
