package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test

/** HDR10 static metadata from the file: the mdcv / clli boxes and the first frame's SEI (after Klipp Lab, utalpt). */
class HdrMetaTest {
    private fun be16(vararg v: Int) = v.flatMap { listOf((it shr 8).toByte(), it.toByte()) }
    private fun be32(vararg v: Long) = v.flatMap { x -> (3 downTo 0).map { (x shr (it * 8)).toByte() } }
    private val mdcv = be16(13250, 34500, 7500, 3000, 34000, 16000, 15635, 16450) + be32(10000000, 50)
    private val clli = be16(1000, 400)

    @Test fun fromBoxes() {
        val moov = be32(8 + 24) + "mdcv".toByteArray().toList() + mdcv + be32(12) + "clli".toByteArray().toList() + clli
        val h = HdrMeta.boxes((be32(0, 0).take(6) + moov).toByteArray())!!
        assertEquals(1000.0, h.maxNits!!, 0.001); assertEquals(0.005, h.minNits!!, 1e-6)
        assertEquals(1000, h.maxCll); assertEquals(400, h.maxFall); assertEquals("Display P3 (DCI-P3 D65)", h.gamut)
    }

    @Test fun fromSei() {
        // prefix SEI NAL (type 39): payload 137 (24 bytes) and 144 (4 bytes), then the trailing bits
        val payload = listOf(137.toByte(), 24.toByte()) + mdcv + listOf(144.toByte(), 4.toByte()) + clli + listOf(0x80.toByte())
        // emulation prevention: 00 00 followed by 00..03 gets a 03 inserted
        val esc = ArrayList<Byte>(); var z = 0
        for (b in payload) { if (z >= 2 && (b.toInt() and 0xff) <= 3) { esc += 3; z = 0 }; esc += b; z = if (b.toInt() == 0) z + 1 else 0 }
        val nal = listOf((39 shl 1).toByte(), 1) + esc
        val annexB = listOf<Byte>(0, 0, 0, 1) + nal + listOf<Byte>(0, 0, 0, 1, 0x26, 1, 0xAF.toByte())
        val h = HdrMeta.sei(annexB.toByteArray())!!
        assertEquals(1000.0, h.maxNits!!, 0.001); assertEquals(1000, h.maxCll); assertEquals(400, h.maxFall)
        assertEquals("Display P3 (DCI-P3 D65)", h.gamut)
        val lengths = be32(nal.size.toLong()) + nal
        assertEquals(400, HdrMeta.sei(lengths.toByteArray())!!.maxFall)
    }
}
