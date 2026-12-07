package se.gendut.klipp

import androidx.compose.ui.input.pointer.PointerEvent

/**
 * The system took the gesture away (ACTION_CANCEL: a notification shade pulled down, another window over the app, the
 * screen turned). Compose doesn't pass the cancel on: it ends the pointers with a synthetic release – each finger up at
 * its last place and time, already consumed, with no MotionEvent behind it – so a drag loop that waits for `!pressed`
 * took it as a release and saved what was dragged. A drag ended this way is undone instead. (A real release comes with
 * its MotionEvent and a later time.)
 */
internal fun PointerEvent.isSystemCancel(): Boolean {
    if (motionEvent?.actionMasked == android.view.MotionEvent.ACTION_CANCEL) return true
    if (motionEvent != null || changes.isEmpty()) return false
    return changes.all { !it.pressed && it.previousPressed && it.isConsumed && it.uptimeMillis == it.previousUptimeMillis }
}
