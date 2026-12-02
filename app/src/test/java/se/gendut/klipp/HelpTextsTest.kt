package se.gendut.klipp

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class HelpTextsTest {
    private fun texts(locale: String): Map<String, String> {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        val conf = android.content.res.Configuration(c.resources.configuration).apply { setLocale(java.util.Locale.forLanguageTag(locale)) }
        val r = c.createConfigurationContext(conf).resources
        return HelpTexts.tags.associateWith { tag -> r.getString(HelpTexts.idOf(tag)!!) }
    }

    @Test fun everyHelpTextIsThereInEnglishAndSwedish() {
        val en = texts("en"); val sv = texts("sv")
        assertTrue(en.isNotEmpty())
        for (tag in HelpTexts.tags) {
            assertTrue("$tag en", en.getValue(tag).length > 10)
            assertTrue("$tag sv", sv.getValue(tag).length > 10)
            assertTrue("$tag is translated", en.getValue(tag) != sv.getValue(tag))
        }
        // shown as they are (never formatted: a plain % in a text must not break the control it belongs to)
        for (tag in HelpTexts.tags) assertTrue(tag, HelpTexts.of(tag)!!.isNotEmpty())
        // other programs are never named
        val banned = Regex("(?i)final cut|premiere|capcut|resolve|davinci(?! intermediate)|apple(?! log)|mister horse")
        for ((tag, t) in en + sv.mapKeys { it.key + " sv" }) assertTrue("$tag: $t", !banned.containsMatchIn(t))
    }
}
