package se.gendut.klipp

/**
 * The long-press help texts, by a control's tag (a slider's tag, a dock action's, a tool tab's, a drop-down field's).
 * The texts are string resources (strings_help.xml), so they follow the app's language.
 */
object HelpTexts {
    fun of(tag: String?): String? = idOf(tag)?.let { Str.t(it) }
    fun idOf(tag: String?): Int? = tag?.let { BY_TAG[it] }

    /** Every tag with help (for the test that each has its text in both languages). */
    val tags: Set<String> get() = BY_TAG.keys

    private val BY_TAG: Map<String, Int> = mapOf(
        "loop" to R.string.help_loop,
    )
}
