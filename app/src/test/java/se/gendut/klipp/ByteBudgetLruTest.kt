package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import se.gendut.klipp.engine.ByteBudgetLru

/** The LUT store's memory budget: the least recently used go first, the newest always stays, the byte count is exact. */
class ByteBudgetLruTest {
    private fun lru(budget: Long) = ByteBudgetLru<String, ByteArray>({ budget }, { it.size.toLong() })

    @Test fun pastTheBudgetTheLeastRecentlyUsedGo() {
        val m = lru(30)
        m.putIfAbsent("a", ByteArray(10)); m.putIfAbsent("b", ByteArray(10)); m.putIfAbsent("c", ByteArray(10))
        m.get("a") // a is now used more recently than b
        m.putIfAbsent("d", ByteArray(10))
        assertNull(m.get("b"))
        assertEquals(setOf("a", "c", "d"), m.keys())
        assertEquals(30L, m.bytes())
    }

    @Test fun oneEntryOverTheBudgetStays() {
        val m = lru(30)
        m.putIfAbsent("a", ByteArray(10))
        val big = ByteArray(50)
        assertSame(big, m.putIfAbsent("big", big))
        assertEquals(setOf("big"), m.keys())
        assertEquals(50L, m.bytes())
    }

    @Test fun putIfAbsentKeepsWhatIsThere() {
        val m = lru(100)
        val first = ByteArray(10)
        m.putIfAbsent("a", first)
        assertSame(first, m.putIfAbsent("a", ByteArray(20)))
        assertEquals(10L, m.bytes())
    }

    @Test fun removeCountsTheBytesOff() {
        val m = lru(100)
        m.putIfAbsent("a", ByteArray(10)); m.putIfAbsent("b", ByteArray(25))
        m.remove("a"); m.remove("missing")
        assertEquals(25L, m.bytes())
        assertEquals(setOf("b"), m.keys())
    }
}
