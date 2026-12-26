package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [PropsBackend.saveWrittenCaption]'s default, which the fakes use (the controller's own needs the engine: tested on a phone). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SaveWrittenCaptionTest {
    private val slot = CaptionSlot(2f, 1.5f, null)

    @Test
    fun aChosenTrackIsUsedAndNoneIsMade() {
        val fake = FakeProps()
        val got = mutableListOf<Pair<Long?, Long?>>()
        fake.saveWrittenCaption(slot, "Hej", 7L, "Captions 1") { id, track -> got += id to track }
        assertEquals(listOf("addcaption @2.0 Hej 7 1.50s"), fake.log)
        assertEquals(listOf<Pair<Long?, Long?>>(99L to 7L), got)
    }

    @Test
    fun withNoTrackTheLineGoesToTheNewOne() {
        val fake = FakeProps()
        val got = mutableListOf<Pair<Long?, Long?>>()
        fake.saveWrittenCaption(slot, "Hej", null, "Captions 1") { id, track -> got += id to track }
        assertEquals(listOf("newtrack Captions 1", "addcaption @2.0 Hej 50 1.50s"), fake.log)
        assertEquals(listOf<Pair<Long?, Long?>>(99L to 50L), got)
    }
}
