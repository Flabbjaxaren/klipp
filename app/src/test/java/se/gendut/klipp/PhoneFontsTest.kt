package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.Fonts
import se.gendut.klipp.engine.Fonts.PhoneFont

/**
 * The phone's own families from their files (Fonts.phoneFace): a phone that answers every family name with its system
 * typeface showed Serif, Mono, Handwriting, Casual and Condensed as the same sans. Here: which of the phone's files
 * make up a family, and which one a style gets.
 */
class PhoneFontsTest {
    // a phone's list as the system gives it (file, weight, italic, axes) – other scripts' serif files among them
    private val phone = listOf(
        PhoneFont("SysFont-Regular.ttf", 400, false, mapOf("wght" to 400f)),
        PhoneFont("Roboto-Regular.ttf", 400, false, emptyMap()),
        PhoneFont("Roboto-Regular.ttf", 400, false, mapOf("wdth" to 75f)),
        PhoneFont("NotoSerif-Regular.ttf", 400, false, emptyMap()),
        PhoneFont("NotoSerif-Bold.ttf", 700, false, emptyMap()),
        PhoneFont("NotoSerif-Italic.ttf", 400, true, emptyMap()),
        PhoneFont("NotoSerif-BoldItalic.ttf", 700, true, emptyMap()),
        PhoneFont("NotoSerifArmenian-VF.ttf", 400, false, emptyMap()),
        PhoneFont("NotoSerifHebrew-Bold.ttf", 700, false, emptyMap()),
        PhoneFont("DroidSansMono.ttf", 400, false, emptyMap()),
        PhoneFont("CutiveMono.ttf", 400, false, emptyMap()),
        PhoneFont("ComingSoon.ttf", 400, false, emptyMap()),
        PhoneFont("DancingScript-Regular.ttf", 400, false, mapOf("wght" to 400f)),
        PhoneFont("DancingScript-Regular.ttf", 700, false, mapOf("wght" to 700f)),
    )

    private fun family(fam: String, all: List<PhoneFont> = phone) = Fonts.familyFonts(fam, all) { it }
    private fun pick(fam: String, bold: Boolean, italic: Boolean) = Fonts.closest(family(fam), bold, italic) { it }

    @Test fun eachFamilyIsItsOwnFiles() {
        assertEquals(listOf("NotoSerif-Regular.ttf", "NotoSerif-Bold.ttf", "NotoSerif-Italic.ttf", "NotoSerif-BoldItalic.ttf"), family("serif").map { it.name })
        assertEquals(listOf("DroidSansMono.ttf"), family("monospace").map { it.name })
        assertEquals(listOf("ComingSoon.ttf"), family("casual").map { it.name })
        assertEquals(2, family("cursive").size)
        // the condensed family is the sans file at width 75 – not the same file at its normal width
        assertEquals(listOf(mapOf("wdth" to 75f)), family("sans-serif-condensed").map { it.axes })
        // every family the font list offers beside the sans ones has its files named
        assertTrue(Fonts.builtIn.values.filter { !it.startsWith("sans-serif") || it == "sans-serif-condensed" }.all { it in Fonts.phoneFiles })
    }

    @Test fun aStyleGetsItsOwnFile() {
        assertEquals("NotoSerif-Regular.ttf", pick("serif", bold = false, italic = false)?.name)
        assertEquals("NotoSerif-Bold.ttf", pick("serif", bold = true, italic = false)?.name)
        assertEquals("NotoSerif-Italic.ttf", pick("serif", bold = false, italic = true)?.name)
        assertEquals("NotoSerif-BoldItalic.ttf", pick("serif", bold = true, italic = true)?.name)
        assertEquals(700, pick("cursive", bold = true, italic = false)?.weight)
        // a family without the style: its nearest file (Android then slants / thickens it)
        assertEquals("ComingSoon.ttf", pick("casual", bold = true, italic = true)?.name)
    }

    @Test fun olderPhonesAndMissingFiles() {
        // separate condensed files come before the shared sans file
        val old = phone + PhoneFont("RobotoCondensed-Regular.ttf", 400, false, emptyMap()) + PhoneFont("RobotoCondensed-Bold.ttf", 700, false, emptyMap())
        assertEquals("RobotoCondensed-Bold.ttf", Fonts.closest(family("sans-serif-condensed", old), true, false) { it }?.name)
        assertEquals("ComingSoon-Regular.ttf", family("casual", listOf(PhoneFont("ComingSoon-Regular.ttf", 400, false, emptyMap()))).single().name)
        // a phone without the files, or a family that has none named: nothing (the lookup by name is used)
        assertTrue(family("serif", phone.filter { !it.name.startsWith("NotoSerif-") }).isEmpty())
        assertNull(Fonts.closest(family("sans-serif-light"), false, false) { it })
    }
}
