package se.gendut.klipp.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class K90eTiffInfoTest {
    private class T(val tag: Int, val type: Int, vararg val v: Long)
    private class Sparse(override val size: Long, private val parts: Map<Long, ByteArray>) : TiffDecoder.Source {
        override fun read(offset: Long, buf: ByteArray, len: Int) {
            if (offset < 0 || len < 0 || offset > size - len) throw java.io.EOFException()
            buf.fill(0, 0, len)
            for ((at, b) in parts) {
                val from = maxOf(offset, at)
                val to = minOf(offset + len, at + b.size)
                if (from < to) b.copyInto(buf, (from - offset).toInt(), (from - at).toInt(), (to - at).toInt())
            }
        }
    }
    private val orders = listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)
    private val dng = T(50706, 1, 1, 4, 0, 0)
    private fun head(o: ByteOrder, big: Boolean, at: Long): ByteArray {
        val b = ByteBuffer.allocate(if (big) 16 else 8).order(o)
        val c = if (o == ByteOrder.LITTLE_ENDIAN) 'I' else 'M'
        b.put(c.code.toByte()).put(c.code.toByte())
        if (big) b.putShort(43).putShort(8).putShort(0).putLong(at) else b.putShort(42).putInt(at.toInt())
        return b.array()
    }
    private fun ifd(o: ByteOrder, big: Boolean, tags: List<T>): ByteArray {
        val start = if (big) 8 else 2
        val step = if (big) 20 else 12
        val b = ByteBuffer.allocate(start + tags.size * step + if (big) 8 else 4).order(o)
        if (big) b.putLong(tags.size.toLong()) else b.putShort(tags.size.toShort())
        tags.sortedBy { it.tag }.forEachIndexed { i, t ->
            b.position(start + i * step)
            b.putShort(t.tag.toShort()).putShort(t.type.toShort())
            if (big) b.putLong(t.v.size.toLong()) else b.putInt(t.v.size)
            for (x in t.v) when (t.type) {
                1 -> b.put(x.toByte())
                3 -> b.putShort(x.toShort())
                16 -> b.putLong(x)
                else -> b.putInt(x.toInt())
            }
        }
        return b.array()
    }
    private fun small(o: ByteOrder, big: Boolean, tags: List<T>) =
        TiffDecoder.Bytes(head(o, big, if (big) 16L else 8L) + ifd(o, big, tags))
    private fun base(type: Int = 3, photo: Long = 2, spp: Long = 3) =
        listOf(T(256, type, 300), T(257, type, 200), T(262, 3, photo), T(277, 3, spp))
    private fun check(s: TiffDecoder.Source, orientation: Int = 1, alpha: Boolean = false) {
        val i = TiffDecoder.info(s)
        assertEquals(300, i.width)
        assertEquals(200, i.height)
        assertEquals(orientation, i.orientation)
        assertEquals(alpha, i.alpha)
    }
    @Test fun sizeAboveTwoGiB() {
        val size = (1L shl 31) + 256
        for (o in orders) for (big in listOf(false, true)) {
            val at = if (big) (1L shl 31) + 16 else 8L
            val s = Sparse(size, mapOf(0L to head(o, big, at), at to ifd(o, big, base() + T(274, 3, 6) + dng)))
            check(s, orientation = 6)
            assertTrue(TiffDecoder.isDng(s))
        }
    }
    @Test fun smallFilesAndWidths() {
        for (o in orders) for ((big, type) in listOf(false to 3, false to 4, true to 3, true to 4, true to 16)) {
            check(small(o, big, base(type)))
            assertFalse(TiffDecoder.isDng(small(o, big, base(type))))
            assertTrue(TiffDecoder.isDng(small(o, big, base(type) + dng)))
        }
    }
    @Test fun orientation() {
        for (o in orders) for (big in listOf(false, true)) {
            for (v in 1..8) check(small(o, big, base() + T(274, 3, v.toLong())), orientation = v)
            for (v in listOf(0L, 9L, 65535L)) check(small(o, big, base() + T(274, 3, v)))
        }
    }
    @Test fun rgbAndCmykAlpha() {
        for (o in orders) for (big in listOf(false, true)) for ((photo, colours) in listOf(2L to 3L, 5L to 4L)) {
            check(small(o, big, base(photo = photo, spp = colours)))
            for (kind in listOf(1L, 2L))
                check(small(o, big, base(photo = photo, spp = colours + 1) + T(338, 3, kind)), alpha = true)
        }
    }
    @Test fun unsupportedFieldTypesAreIgnored() {
        for (o in orders) for (big in listOf(false, true)) for (type in listOf(5, 10, 12, 99)) {
            val tags = base(spp = 4) + T(274, type, 6) + T(338, type, 2) + T(65000, type, 1)
            check(small(o, big, tags))
        }
    }
}
