package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test

/** A clip's name in the sheet's head and the selection chip: no extension, everything else as it is. */
class ShownNameTest {
    @Test fun onlyAFilesExtensionGoes() {
        assertEquals("video_20261219_204603", shownName("video_20261219_204603.mp4"))
        assertEquals("IMG_6820", shownName("IMG_6820.MOV"))
        assertEquals("take", shownName("take.m2ts"))
        // a title's own words, a version number, a name that is only an ending
        assertEquals("Hej. Nu kör vi", shownName("Hej. Nu kör vi"))
        assertEquals("Klipp 0.23", shownName("Klipp 0.23"))
        assertEquals(".mp4", shownName(".mp4"))
        assertEquals("Slut", shownName("Slut"))
    }
}
