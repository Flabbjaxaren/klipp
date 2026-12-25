package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Test
import se.gendut.klipp.engine.*

class SubtitleModelTest {
    @Test fun noSubtitleModelLeaksIntoEditingOrOtherLanguages() {
        for (lang in SpeechChoice.LANGUAGES) for (tier in 0..2) {
            val edit = SpeechChoice.model(lang, tier)
            val sub = SpeechChoice.captionModel(lang, tier, true)
            assertFalse(edit.condensed)
            assertEquals(edit, SpeechChoice.captionModel(lang, tier, false))
            assertEquals(lang == "sv", sub.condensed)
            if (lang != "sv") assertEquals(edit, sub)
            else {
                assertNotEquals(edit.fileName, sub.fileName)
                assertEquals(if (tier == 0) SpeechModel.SV_SUB_BASE else SpeechModel.SV_SUB_SMALL, sub)
                assertTrue(sub.pack!!.installedBytes in 1 until sub.bytes)
                assertTrue(sub.pack!!.installedHash.matches(Regex("[a-f0-9]{64}")))
            }
        }
    }
}
