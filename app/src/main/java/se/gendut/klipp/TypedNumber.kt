package se.gendut.klipp

/**
 * A typed number as Kotlin reads it: plain digits, a point and a hyphen. The app shows numbers the way the phone's
 * language writes them, and in some languages (Arabic, Persian) with other digits, another decimal sign and invisible
 * direction marks – a value the app had put in a field itself could then not be read back.
 */
internal fun plainDigits(text: String): String = buildString(text.length) {
    for (c in text) when (c) {
        '\u200E', '\u200F', '\u061C' -> {}
        '\u2212' -> append('-')
        ',', '\u066B' -> append('.')
        else -> Character.digit(c, 10).let { d -> append(if (d >= 0) '0' + d else c) }
    }
}
