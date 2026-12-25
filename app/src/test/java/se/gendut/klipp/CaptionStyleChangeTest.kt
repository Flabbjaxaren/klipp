package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionPresets
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.CaptionStyleChange

/** A change of a caption track's style: what goes in the track's name and what the engine is told. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptionStyleChangeTest {
    /** A look that is no preset, with everything Klipp keeps in the name set. */
    private val own = CaptionStyle(font = "Lora", size = 40f, wordColor = 0xFF00FF00.toInt(), wordCount = 3, wordZoom = 1.2f, wrapWidth = 0.7f)

    private fun change(now: CaptionStyle, vararg values: Pair<String, Any>, name: String = "Captions", tall: Boolean = false) =
        CaptionStyleChange.of(name, now, tall, mapOf(*values))

    /** Klipp's settings as they are read back from the changed name. */
    private fun kept(c: CaptionStyleChange?) = CaptionStyle().withWordsOf(c!!.name)

    @Test fun anEngineValueGoesToTheEngineAndTheNameStays() {
        val c = change(CaptionStyle(), "size" to 60.0)!!
        assertEquals("Captions", c.name)
        assertEquals(mapOf("size" to 60.0), c.style)
    }

    @Test fun theWordMarkingGoesInTheNameOnly() {
        val c = change(CaptionStyle(), "wordColor" to "#ffd400ff", "wordCount" to 2, "wordZoom" to 1.5)!!
        assertTrue(c.style.isEmpty())
        assertEquals("Captions", CaptionStyle.shownName(c.name))
        assertEquals(0xFFFFD400.toInt(), kept(c).wordColor)
        assertEquals(2, kept(c).wordCount)
        assertEquals(1.5f, kept(c).wordZoom, 0f)
    }

    @Test fun aChangeKeepsKlippsOtherSettings() {
        val c = change(own.copy(centerY = 0.6f), "wordCount" to 5, name = "Captions" + CaptionStyle.klippTag("#00ff00ff", 3, 1.2f, 0.6f, null, 0.7f))
        assertEquals(CaptionStyle(wordColor = own.wordColor, wordCount = 5, wordZoom = 1.2f, centerY = 0.6f, wrapWidth = 0.7f), kept(c))
        assertEquals("Captions", CaptionStyle.shownName(c!!.name))
    }

    @Test fun aPresetKeepsTheTracksOwnLookAndRestoreOwnBringsItBack() {
        val preset = change(own, "preset" to "SOCIAL")
        assertEquals("Sans fet", preset!!.style["font"])
        val saved = kept(preset).savedLook
        assertNotNull(saved)

        val back = change(own.copy(font = "Sans fet", savedLook = saved), "restoreOwn" to true)!!
        assertEquals("Lora", back.style["font"])
        assertEquals(40.0, (back.style["size"] as Number).toDouble(), 0.0)
        assertEquals(own.wordColor, kept(back).wordColor)
        assertNull(kept(back).savedLook)
    }

    @Test fun oneThatIsAPresetAlreadyIsNotKeptAsTheTracksOwn() {
        // (the engine's default is Standard)
        assertNull(kept(change(CaptionStyle(), "preset" to "PLATE")).savedLook)
        // going from preset to preset, the look kept before them stays
        assertEquals("abc", kept(change(CaptionStyle(savedLook = "abc"), "preset" to "PLATE")).savedLook)
    }

    @Test fun aPresetLeavesPlacementAndTheWordsShownAsTheyAre() {
        val c = change(own.copy(centerY = 0.6f), "preset" to "PLATE")!!
        assertEquals(CaptionPresets.LOOK_KEYS.toSet() - "wordColor", c.style.keys)
        assertEquals(0.6f, kept(c).centerY!!, 0f)
        assertEquals(3, kept(c).wordCount)
        assertEquals(1.2f, kept(c).wordZoom, 0f)
        assertNull("a plate marks no word", kept(c).wordColor)
    }

    @Test fun bigSocialIsSmallerInAVerticalPicture() {
        assertEquals(104.0, change(own, "social" to true)!!.style["size"])
        assertEquals(64.0, change(own, "social" to true, tall = true)!!.style["size"])
    }

    @Test fun aValueGivenWithAPresetWins() {
        assertEquals(30.0, change(own, "preset" to "PLATE", "size" to 30.0)!!.style["size"])
    }

    @Test fun nothingKeptMeansNothingToRestore() {
        assertNull(change(own, "restoreOwn" to true))
        assertNull("unreadable", change(own.copy(savedLook = "?"), "restoreOwn" to true))
    }

    @Test fun belowTheMiddleHasAHeightAndTheOthersDoNot() {
        val under = change(CaptionStyle(), "placement" to "under")!!
        assertEquals("middle", under.style["anchor"])
        assertEquals(CaptionStyleChange.UNDER_MIDDLE, kept(under).centerY!!, 0f)
        // a height already chosen stays
        assertEquals(0.75f, kept(change(CaptionStyle(centerY = 0.75f), "placement" to "under")).centerY!!, 0f)

        val top = change(CaptionStyle(centerY = 0.75f), "placement" to "top")!!
        assertEquals("top", top.style["anchor"])
        assertNull(kept(top).centerY)
    }

    @Test fun heightAndWidthStayWithinThePicture() {
        assertEquals(0.95f, kept(change(CaptionStyle(), "centerY" to 2.0)).centerY!!, 0f)
        assertEquals(0.05f, kept(change(CaptionStyle(), "centerY" to -1.0)).centerY!!, 0f)
        assertEquals(0.9f, kept(change(CaptionStyle(), "wrapWidth" to 2.0)).wrapWidth!!, 0f)
        assertEquals(0.2f, kept(change(CaptionStyle(), "wrapWidth" to 0.01)).wrapWidth!!, 0f)
        assertNull("0 = the usual width again", kept(change(own, "wrapWidth" to 0)).wrapWidth)
    }

    @Test fun resetTakesAwayEverythingKlippKeeps() {
        val c = change(own.copy(centerY = 0.6f, savedLook = "abc"), "reset" to true, name = "Captions;klipp:word=#00ff00ff;n=3")!!
        assertEquals("Captions", c.name)
        assertEquals("the engine resets its own", mapOf("reset" to true), c.style)
    }
}
