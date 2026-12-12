package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test

/** The ⓘ dialog's date, as the Xiaomi 17 Ultra writes it. */
class ClipSpecsTest {
    @Test fun date() {
        assertEquals("2026-12-08 11:15:52 UTC", ClipSpecs.date("20261208T111552.000Z"))
        assertEquals("2026-12-08 11:15:52", ClipSpecs.date("20261208T111552"))
        assertEquals("something else", ClipSpecs.date("something else"))
    }
}
