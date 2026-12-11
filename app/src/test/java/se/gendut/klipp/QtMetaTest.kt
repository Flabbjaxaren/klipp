package se.gendut.klipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import se.gendut.klipp.engine.QtMeta
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * #21: Blackmagic Camera's empty metadata fields left out of a QuickTime file's 'meta' for Android's readers, the box's
 * length kept (after Klipp Lab's QtFixTest, by utalpt).
 */
class QtMetaTest {
    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
        return ByteArrayOutputStream().apply { write(be(8 + body.size)); write(type.toByteArray()); write(body) }.toByteArray()
    }
    private fun be(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun entry(index: Int, value: String) = ByteArrayOutputStream().apply {
        val data = box("data", be(1), be(0), value.toByteArray())
        write(be(8 + data.size)); write(be(index)); write(data)
    }.toByteArray()
    private fun meta(vararg entries: ByteArray) = box("meta",
        box("hdlr", ByteArray(4), ByteArray(4), "mdta".toByteArray(), ByteArray(12), byteArrayOf(0)),
        box("keys", ByteArray(4), be(0)),
        box("ilst", *entries))

    private fun scan(bytes: ByteArray): QtMeta.Patch? {
        val f = File.createTempFile("qtmeta", ".mov")
        try {
            f.writeBytes(bytes)
            return RandomAccessFile(f, "r").use { QtMeta.scan(it.channel) }
        } finally { f.delete() }
    }

    private val ftyp = box("ftyp", "qt  ".toByteArray(), ByteArray(4))

    @Test fun emptyFieldsLeftOut() {
        val m = meta(entry(1, "Apple Inc."), entry(2, ""), entry(3, "Blackmagic Cam"), entry(4, ""))
        val out = QtMeta.rebuildMeta(m)
        assertNotNull(out)
        assertEquals(m.size, out!!.size)
        // the same box with only the two filled fields, then 'free' padding to the old length
        val want = meta(entry(1, "Apple Inc."), entry(3, "Blackmagic Cam"))
        assertArrayEquals(want, out.copyOfRange(0, want.size))
        assertEquals("free", String(out, want.size + 4, 4))
        assertEquals(m.size - want.size, java.nio.ByteBuffer.wrap(out, want.size, 4).int)
    }

    @Test fun nothingEmptyNothingChanged() {
        assertNull(QtMeta.rebuildMeta(meta(entry(1, "Apple Inc."), entry(3, "Blackmagic Cam"))))
    }

    @Test fun oneEmptyFieldIsRoomEnoughForTheFreeBox() {
        // an empty field is 24 bytes: the 'free' box's 8-byte header always fits in what it leaves
        val m = meta(entry(1, "x"), entry(2, ""))
        assertEquals(m.size, QtMeta.rebuildMeta(m)!!.size)
    }

    @Test fun scanFindsTheMovieMetaAfterTheMedia() {
        val m = meta(entry(1, "x"), entry(2, ""))
        val bytes = ftyp + box("mdat", ByteArray(100)) + box("moov", box("mvhd", ByteArray(100)), box("trak", ByteArray(40)), m)
        val p = scan(bytes)
        assertNotNull(p)
        assertEquals((bytes.size - m.size).toLong(), p!!.at)
        assertEquals(m.size, p.bytes.size)
    }

    @Test fun scanFindsTheMovieMetaBeforeTheMedia() {
        val m = meta(entry(1, ""), entry(2, "y"))
        val moov = box("moov", box("mvhd", ByteArray(100)), m)
        val p = scan(ftyp + moov + box("mdat", ByteArray(100)))
        assertEquals((ftyp.size + 8 + 108).toLong(), p!!.at)
    }

    @Test fun aFileWithoutEmptyFieldsOrWithoutMetaIsLeftAsItIs() {
        assertNull(scan(ftyp + box("mdat", ByteArray(100)) + box("moov", box("mvhd", ByteArray(100)), meta(entry(1, "x")))))
        assertNull(scan(ftyp + box("mdat", ByteArray(100)) + box("moov", box("mvhd", ByteArray(100)))))
        // a 'meta' inside 'udta' is not the movie's mdta metadata Android's reader stumbles on
        assertNull(scan(ftyp + box("moov", box("udta", meta(entry(1, ""))))))
    }

    @Test fun damagedBoxesAreNotPatched() {
        // a child claiming more than its parent holds
        val bad = ftyp + box("moov", be(4000) + "meta".toByteArray() + ByteArray(20))
        assertNull(scan(bad))
        assertNull(scan(ByteArray(3)))
    }
}
