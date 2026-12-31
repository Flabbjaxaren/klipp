package se.gendut.klipp.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class K90eQtBoxesTest {
    private val pana = "com.panasonic.SemiPro.metadata.xml"
    private val sony = "<NonRealTimeMeta/>"
    private fun cat(vararg p: ByteArray) = ByteArrayOutputStream().apply { p.forEach { write(it) } }.toByteArray()
    private fun int(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun long(v: Long) = ByteBuffer.allocate(8).putLong(v).array()
    private fun raw(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun box(type: String, vararg body: ByteArray) = cat(*body).let { cat(int(8 + it.size), raw(type), it) }
    private val ftyp = box("ftyp", raw("qt  "), int(0))
    private fun movie(vararg c: ByteArray) = cat(ftyp, box("moov", *c))
    private fun key(name: String) = box("mdta", name.toByteArray())
    private fun keys(vararg n: String) = box("keys", int(0), int(n.size), *n.map { key(it) }.toTypedArray())
    private fun idx(i: Int) = String(int(i), Charsets.ISO_8859_1)
    private fun item(type: String, v: ByteArray) = box(type, box("data", int(1), int(0), v))
    private fun item(type: String, v: String) = item(type, v.toByteArray())
    private fun xml(s: String) = box("xml ", int(0), s.toByteArray())
    private fun meta(vararg items: ByteArray) = box("meta", box("ilst", *items))
    private val named = box("meta", keys(pana), box("ilst", item(idx(1), "<P/>")))
    private fun parse(b: ByteArray) = QtBoxes.of(b)!!
    private fun trak(handler: String, codec: String) = box("trak", box("mdia",
        box("hdlr", int(0), raw("mhlr"), raw(handler)),
        box("minf", box("stbl", box("stsd", int(0), int(1), box(codec, ByteArray(8)))))))

    @Test fun bothMetadataLayoutsAndTrackTypes() {
        val full = box("meta", int(0), keys(pana), box("ilst", item(idx(1), "<P/>")))
        for (m in listOf(named, full)) assertEquals(mapOf(pana to "<P/>"), parse(movie(m)).meta)
        val info = parse(movie(trak("vide", "apch"), trak("soun", "sowt")))
        assertEquals(listOf("apch"), info.video)
        assertEquals(listOf("sowt"), info.audio)
    }

    @Test fun extendedAndOpenEndedContainers() {
        val ext = cat(int(1), raw("moov"), long(16L + named.size), named)
        val toEnd = cat(int(0), raw("moov"), named)
        for (moov in listOf(ext, toEnd)) assertEquals("<P/>", parse(cat(ftyp, moov)).meta[pana])
    }

    @Test fun nestedAndTopLevelXml() {
        val inner = box("meta", int(0), xml(sony), box("udta", xml("<b/>")))
        val info = parse(cat(movie(box("udta", inner)), xml("<c/>")))
        assertEquals(listOf(sony, "<b/>", "<c/>"), info.xml)
    }

    @Test fun classicTagsAndIndexedKeys() {
        val m = box("meta", keys("a", "b"), box("ilst", item(idx(2), "2"), item("\u00a9nam", "n"), item(idx(1), "1")))
        assertEquals(mapOf("b" to "2", "\u00a9nam" to "n", "a" to "1"), parse(movie(m)).meta)
    }

    @Test fun blankAndInvalidTextAreIgnored() {
        val bad = listOf(byteArrayOf(), raw("  "), byteArrayOf(0, 0), byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf(65, 1))
        val items = bad.mapIndexed { i, v -> item("bad$i", v) } + item("good", "ok\u0000")
        assertEquals(mapOf("good" to "ok"), parse(movie(meta(*items.toTypedArray()))).meta)
    }

    @Test fun limitsOnTextAndBoxLengths() {
        val max = 1 shl 20
        val m = meta(item("maxi", ByteArray(max) { 97 }), item("over", ByteArray(max + 1) { 97 }))
        assertEquals(setOf("maxi"), parse(movie(m)).meta.keys)
        for (size in listOf(4, 1000, -1))
            assertEquals("<P/>", parse(cat(movie(named), int(size), raw("free"))).meta[pana])
        val huge = cat(ftyp, int(1), raw("moov"), long(Long.MAX_VALUE))
        QtBoxes.probe(huge.size.toLong()) { pos, len ->
            assertTrue(pos >= 0)
            huge.copyOfRange(pos.toInt(), minOf(huge.size, pos.toInt() + len))
        }
    }

    @Test fun partialFilesAndShortReads() {
        val file = movie(trak("vide", "apcn"), named, xml(sony))
        for (n in 0..file.size) {
            val cut = file.copyOf(n)
            QtBoxes.of(cut)
            QtBoxes.probe(file.size.toLong()) { pos, len ->
                if (pos >= n) ByteArray(0) else cut.copyOfRange(pos.toInt(), minOf(n, pos.toInt() + len))
            }
        }
        assertNull(QtBoxes.probe(file.size.toLong()) { _, _ -> ByteArray(7) })
        val f = File.createTempFile("k90e", ".mov")
        try {
            f.writeBytes(file)
            f.inputStream().channel.use { assertEquals(parse(file), QtBoxes.of(it)) }
        } finally { f.delete() }
    }

    @Test fun truncatedFinalKeyKeepsEarlierMetadata() {
        val last = cat(int(11), raw("mdtabb")) // declares 11 bytes, contains 10
        val k = box("keys", int(0), int(2), key("a"), last)
        val m = box("meta", k, box("ilst", item(idx(1), "1")))
        assertEquals(mapOf("a" to "1"), parse(movie(m)).meta)
    }

    @Test fun shortExtendedHeaderAndUnknownFileType() {
        val short = cat(int(1), raw("free"), int(0))
        assertNull(QtBoxes.of(short))
        assertNull(QtBoxes.of(box("zzzz")))
        assertEquals("<P/>", parse(movie(named, short)).meta[pana])
    }

    @Test fun brokenDuplicateAndStrayTrackBoxes() {
        val hdlr = { t: String -> box("hdlr", int(0), raw("mhlr"), raw(t)) }
        val stsd = { c: String -> box("stsd", int(0), int(1), box(c, ByteArray(8))) }
        val trak = box("trak", box("mdia",
            box("hdlr", int(0)), hdlr("vide"), hdlr("soun"),
            box("minf", box("stbl", box("stsd", int(0)), stsd("avc1"), stsd("hvc1")))))
        val silent = box("trak", box("mdia", hdlr("soun")))
        val r = parse(movie(hdlr("soun"), stsd("mp4a"), trak, silent))
        assertEquals(listOf("avc1"), r.video)
        assertTrue(r.audio.isEmpty())
    }

    @Test fun emptyAndUnknownMetaChildren() {
        val odd = box("meta", box("zzzz"), box("ilst", box("zzzz"), item("zzzz", "x")))
        assertEquals(mapOf("zzzz" to "x", pana to "<P/>"), parse(movie(box("meta"), meta(), odd, named)).meta)
    }

    @Test fun depthLimitKeepsReadableSiblings() {
        var deep = xml("<deep/>")
        repeat(12) { deep = box("udta", deep) }
        assertEquals(listOf(sony, "<P/>"), parse(movie(xml(sony), deep, xml("<P/>"))).xml)
    }
}
