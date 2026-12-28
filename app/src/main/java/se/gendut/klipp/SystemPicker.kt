package se.gendut.klipp

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher

/**
 * Opens one of the phone's file or folder pickers. Not every phone or profile has one (a restricted profile, the files
 * app turned off) or lets Klipp open it, and launch then throws: it is said in [toaster], and false is returned – no
 * answer will come, so what waited for one is put back by the caller.
 */
internal fun <I> ActivityResultLauncher<I>.openPicker(input: I, toaster: Toaster?): Boolean = try {
    launch(input)
    true
} catch (_: ActivityNotFoundException) {
    noPicker(toaster)
} catch (_: SecurityException) {
    noPicker(toaster)
}

private fun noPicker(toaster: Toaster?): Boolean {
    toaster?.show(Str.t(R.string.own_sounds_no_picker))
    return false
}
