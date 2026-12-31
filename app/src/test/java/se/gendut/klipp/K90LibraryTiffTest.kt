package se.gendut.klipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.TiffDecoder
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.util.TreeMap
import java.util.zip.Deflater

/**
 * TIFFs the files in test/resources/tiff don't cover: odd depths and colour models, both byte orders, thumbnails, short and
 * damaged data, and what is refused (with the words the user sees). Each is written here, tag by tag.
 */
class K90LibraryTiffTest {
    // ---------------------------------------------------------------- a small TIFF writer

    private fun num(v: Long, bytes: Int, little: Boolean) = ByteArray(bytes) { i -> (v ushr (8 * if (little) i else bytes - 1 - i)).toByte() }
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun join(parts: List<ByteArray>) = ByteArrayOutputStream().also { o -> parts.forEach(o::write) }.toByteArray()

    /**
     * A [w] × [h] picture of [chunks] (strips; tiles with tag 322), 8-bit grey unless [tags] say otherwise. [thumb]: a 1 × 1
     * reduced copy's directory comes first. [next]: where the picture's directory says the following one is.
     */
    private fun tiff(
        w: Long, h: Long, chunks: List<ByteArray>, vararg tags: Pair<Int, List<Long>>, little: Boolean = true, big: Boolean = false,
        without: Set<Int> = emptySet(), types: Map<Int, Int> = emptyMap(), thumb: Boolean = false, next: (Long) -> Long = { 0L },
    ): ByteArray {
        val head = if (big) 16 else 8
        val word = if (big) 8 else 4
        fun n(v: Long, size: Int) = num(v, size, little)
        val data = join(chunks)
        var at = head.toLong()
        val offsets = chunks.map { c -> at.also { at += c.size } }
        val tiled = tags.any { it.first == 322 }
        val all = TreeMap<Int, List<Long>>()
        all[256] = listOf(w); all[257] = listOf(h); all[258] = listOf(8L); all[262] = listOf(1L)
        all[if (tiled) 324 else 273] = offsets
        all[if (tiled) 325 else 279] = chunks.map { it.size.toLong() }
        all += tags
        all -= without
        val far = ByteArrayOutputStream()
        fun entries(of: Map<Int, List<Long>>) = join(of.map { (id, vs) ->
            val type = types[id] ?: 4
            val v = join(vs.map { n(it, when (type) { 1 -> 1; 3 -> 2; 16 -> 8; else -> 4 }) })
            val field = if (v.size <= word) v.copyOf(word) else n(head + data.size + far.size().toLong(), word).also { far.write(v) }
            join(listOf(n(id.toLong(), 2), n(type.toLong(), 2), n(vs.size.toLong(), word), field))
        })
        fun directory(e: ByteArray, count: Int, following: Long) = join(listOf(n(count.toLong(), if (big) 8 else 2), e, n(following, word)))
        val small = mapOf(254 to listOf(1L), 256 to listOf(1L), 257 to listOf(1L))
        val smallEntries = entries(small)
        val mainEntries = entries(all)
        val first = head + data.size + far.size().toLong()
        val smallSize = directory(smallEntries, small.size, 0).size
        val main = if (thumb) first + smallSize else first
        val mark = if (little) 'I'.code else 'M'.code
        return join(listOfNotNull(
            bytes(mark, mark), n(if (big) 43 else 42, 2), if (big) n(8, 2) + n(0, 2) else null, n(first, word),
            data, far.toByteArray(),
            if (thumb) directory(smallEntries, small.size, main) else null,
            directory(mainEntries, all.size, next(main)),
        ))
    }

    private fun pixels(file: ByteArray, maxSide: Int = 1000): IntArray {
        val out = ArrayList<Int>()
        var rows = 0
        TiffDecoder.decode(TiffDecoder.Bytes(file), maxSide) { y, argb -> assertEquals("rows in order", rows++, y); out += argb.toList() }
        return out.toIntArray()
    }

    private fun gray(vararg v: Int) = IntArray(v.size) { (0xFF shl 24) or (v[it] * 0x010101) }
    private fun same(expected: IntArray, file: ByteArray, what: String = "") =
        assertArrayEquals(what, expected.map { "%08x".format(it) }.toTypedArray(), pixels(file).map { "%08x".format(it) }.toTypedArray())

    private fun refusal(file: ByteArray): String =
        assertThrows(TiffDecoder.Unsupported::class.java) { TiffDecoder.decode(TiffDecoder.Bytes(file), 100) { _, _ -> } }.what

    private fun deflate(b: ByteArray, dictionary: ByteArray? = null): ByteArray {
        val d = Deflater()
        dictionary?.let(d::setDictionary)
        d.setInput(b); d.finish()
        val out = ByteArray(b.size + 100)
        return out.copyOf(d.deflate(out)).also { d.end() }
    }

    /** Codes of the widths given, most significant bit first. */
    private fun codes(l: List<Pair<Int, Int>>): ByteArray {
        val bits = l.joinToString("") { (c, width) -> c.toString(2).padStart(width, '0') }
        return bits.chunked(8).map { it.padEnd(8, '0').toInt(2).toByte() }.toByteArray()
    }
    private fun nine(vararg c: Int) = codes(c.map { it to 9 })

    // ---------------------------------------------------------------- samples

    @Test fun greyWhereZeroIsWhite() = same(gray(255, 0, 155), tiff(3, 1, listOf(bytes(0, 255, 100)), 262 to listOf(0)))

    @Test fun packedSamplesOfTwoAndFourBits() {
        same(gray(0, 85, 170, 255), tiff(4, 1, listOf(bytes(0b00011011)), 258 to listOf(2)))
        // (each row starts on a byte of its own)
        same(gray(0, 255, 136, 255, 0, 17), tiff(3, 2, listOf(bytes(0x0F, 0x80, 0xF0, 0x10)), 258 to listOf(4)))
    }

    @Test fun wholeNumbersOf32BitsWithAndWithoutDifferences() {
        for (little in listOf(true, false)) {
            fun row(vararg v: Long) = join(v.map { num(it, 4, little) })
            same(gray(0, 127, 255), tiff(3, 1, listOf(row(0, 0x80000000L, 0xFFFFFFFFL)), 258 to listOf(32), little = little), "little $little")
            same(gray(0, 127, 255), tiff(3, 1, listOf(row(0, 0x80000000L, 0x7FFFFFFFL)), 258 to listOf(32), 317 to listOf(2), little = little), "differences, little $little")
        }
    }

    @Test fun floatsAreHeldToBlackAndWhite() {
        for (little in listOf(true, false)) {
            val doubles = join(listOf(0.5, 2.0, -1.0, Double.NaN).map { num(it.toRawBits(), 8, little) })
            same(gray(128, 255, 0, 0), tiff(4, 1, listOf(doubles), 258 to listOf(64), 339 to listOf(3), little = little), "64 bits, little $little")
            // half floats: a half, infinity, not a number, minus one, the smallest there is
            val halves = join(listOf(0x3800L, 0x7C00L, 0x7E00L, 0xBC00L, 0x0001L).map { num(it, 2, little) })
            same(gray(128, 255, 0, 0, 0), tiff(5, 1, listOf(halves), 258 to listOf(16), 339 to listOf(3), little = little), "16 bits, little $little")
        }
    }

    @Test fun aPaletteOfSixteenColoursWithoutAColourModel() {
        val map = List(16) { it * 0x1000L } + List(16) { 0L } + List(16) { if (it == 15) 0xFFFFL else 0L }
        val file = tiff(2, 1, listOf(bytes(0x1F)), 258 to listOf(4), 320 to map, without = setOf(262), types = mapOf(320 to 3))
        same(intArrayOf(0xFF100000.toInt(), 0xFFF000FF.toInt()), file)
        assertFalse(TiffDecoder.info(TiffDecoder.Bytes(file)).alpha)
    }

    // ---------------------------------------------------------------- transparency

    @Test fun whichExtraSampleIsTransparency() {
        fun greyWith(extra: List<Long>, spp: Long, vararg v: Int) = tiff(1, 1, listOf(bytes(*v)), 277 to listOf(spp), 258 to List(spp.toInt()) { 8L }, 338 to extra)
        // one extra sample that isn't said to be anything: transparency, as some programs write it
        same(intArrayOf(0x80323232.toInt()), greyWith(listOf(0), 2, 50, 128))
        // two such are something else
        same(gray(50), greyWith(listOf(0, 0), 3, 50, 128, 9))
        same(gray(50), greyWith(listOf(0), 3, 50, 128, 9))
        // the second extra is the transparency
        same(intArrayOf(0x09323232), greyWith(listOf(0, 2), 3, 50, 128, 9))
        // said to be there, but the pixels have no such sample
        val none = greyWith(listOf(2), 1, 50)
        same(gray(50), none)
        assertFalse(TiffDecoder.info(TiffDecoder.Bytes(none)).alpha)
    }

    @Test fun premultipliedColourIsDividedOnlyWhereItCanBe() {
        val px = bytes(200, 100, 50, 100, 70, 255, 0, 0)
        same(intArrayOf(0x64FFFFFF, 0x647F7F7F, 0xFF464646.toInt(), 0), tiff(4, 1, listOf(px), 277 to listOf(2), 258 to listOf(8, 8), 338 to listOf(1)))
    }

    @Test fun printColoursWithTransparency() = same(
        intArrayOf(0x80FF00FF.toInt(), 0xFF000000.toInt()),
        tiff(2, 1, listOf(bytes(0, 255, 0, 0, 128, 0, 0, 0, 255, 255)), 262 to listOf(5), 277 to listOf(5), 258 to List(5) { 8L }, 338 to listOf(2)),
    )

    /** Clear pixels lend no colour to the ones they are averaged with, and a sliver keeps one row. */
    @Test fun broughtDownWithClearPixels() {
        val px = bytes(200, 255, 9, 0, 0, 0, 0, 0)
        val file = tiff(4, 1, listOf(px), 277 to listOf(2), 258 to listOf(8, 8), 338 to listOf(2))
        assertArrayEquals(intArrayOf(0x80C8C8C8.toInt(), 0), pixels(file, maxSide = 2))
    }

    // ---------------------------------------------------------------- strips, tiles, planes

    @Test fun tilesReachPastThePicture() {
        val tiles = listOf(bytes(1, 2, 4, 5), bytes(3, 99, 6, 99), bytes(7, 8, 99, 99), bytes(9, 99, 99, 99))
        same(gray(1, 2, 3, 4, 5, 6, 7, 8, 9), tiff(3, 3, tiles, 322 to listOf(2), 323 to listOf(2)))
    }

    @Test fun tilesInPlanesWithoutTheirSizes() {
        val file = tiff(1, 1, listOf(bytes(10, 99, 99, 99), bytes(20, 99, 99, 99), bytes(30, 99, 99, 99)),
            262 to listOf(2), 277 to listOf(3), 258 to listOf(8, 8, 8), 284 to listOf(2), 322 to listOf(2), 323 to listOf(2), without = setOf(325))
        same(intArrayOf(0xFF0A141E.toInt()), file)
    }

    @Test fun stripsOfAnyHeight() {
        val rows = bytes(1, 2, 3)
        // "all rows in one strip" is often written as the largest number there is
        same(gray(1, 2, 3), tiff(1, 3, listOf(rows), 278 to listOf(0xFFFFFFFFL)))
        same(gray(1, 2, 3), tiff(1, 3, listOf(bytes(1, 2), bytes(3)), 278 to listOf(2)))
        // no sizes: a packed strip ends where its data says
        same(gray(1, 2, 3), tiff(1, 3, listOf(deflate(rows) + bytes(5, 5, 5)), 259 to listOf(32946), without = setOf(279)))
    }

    @Test fun aStripCutShortLeavesItsLastRowsBlack() {
        same(gray(1, 2, 0, 0), tiff(1, 4, listOf(bytes(1, 2))))
        same(gray(1, 2, 0, 0), tiff(1, 4, listOf(deflate(bytes(1, 2))), 259 to listOf(8)), "Deflate that ends early")
        val whole = deflate(ByteArray(64) { (it * 37).toByte() })
        assertEquals("Deflate cut in the middle", 64, pixels(tiff(64, 1, listOf(whole.copyOf(8)), 259 to listOf(8))).size)
    }

    @Test fun packBitsRunsAndLiterals() {
        // nothing (-128), three bytes as they are, a run of four; the last byte is missing
        same(gray(10, 20, 30, 7, 7, 7, 7, 0), tiff(4, 2, listOf(bytes(-128, 2, 10, 20, 30, -3, 7)), 259 to listOf(32773)))
        // a run longer than the picture stops at its end
        same(gray(7, 7, 7, 7), tiff(4, 1, listOf(bytes(-10, 7, 0, 9)), 259 to listOf(32773)))
    }

    @Test fun lzwCodesThatAreNotInTheTableYet() {
        same(gray(7, 7, 7, 0), tiff(4, 1, listOf(nine(256, 7, 258, 257)), 259 to listOf(5)), "ended early")
        same(gray(7, 8, 9, 0), tiff(4, 1, listOf(nine(256, 7, 8, 256, 9)), 259 to listOf(5)), "begun anew, cut off")
    }

    /** A writer that never starts its table over: it fills up at 4096 and the codes stay 12 bits. */
    @Test fun lzwGoesOnWithAFullTable() {
        val px = IntArray(4200) { it % 251 }
        val out = ArrayList<Pair<Int, Int>>().apply { add(256 to 9) }
        var next = 258
        var width = 9
        for ((i, v) in px.withIndex()) {
            out += v to width
            if (i > 0 && next < 4096) next++
            if (next + 1 >= (1 shl width) && width < 12) width++
        }
        same(gray(*px), tiff(70, 60, listOf(codes(out)), 259 to listOf(5)))
    }

    // ---------------------------------------------------------------- the file's structure

    @Test fun theThumbnailBeforeThePictureIsPassedOver() {
        for (little in listOf(true, false)) for (big in listOf(true, false)) {
            val file = tiff(2, 1, listOf(bytes(5, 6)), 274 to listOf(9), 50706 to listOf(1), little = little, big = big, thumb = true)
            same(gray(5, 6), file, "little $little, big $big")
            val info = TiffDecoder.info(TiffDecoder.Bytes(file))
            assertEquals(2 to 1, info.width to info.height)
            assertEquals("an Orientation that doesn't exist", 1, info.orientation)
            assertFalse("the DNG tag belongs to the first directory", TiffDecoder.isDng(TiffDecoder.Bytes(file)))
            assertTrue(TiffDecoder.isDng(TiffDecoder.Bytes(tiff(1, 1, listOf(bytes(1)), 50706 to listOf(1), little = little, big = big))))
        }
        // only a reduced copy, in a chain that leads back to itself: it is the picture, and the search ends
        same(gray(5), tiff(1, 1, listOf(bytes(5)), 254 to listOf(1), next = { it }))
    }

    @Test fun whatStartsAsATiff() {
        assertTrue(TiffDecoder.sniff(bytes('I'.code, 'I'.code, 43, 0)))
        assertTrue(TiffDecoder.sniff(bytes('M'.code, 'M'.code, 0, 43)))
        for (b in listOf(bytes('I'.code, 'I'.code, 42), bytes('I'.code, 'M'.code, 42, 0), bytes('I'.code, 'I'.code, 44, 0), bytes('I'.code, 'I'.code, 42, 1),
            bytes('M'.code, 'I'.code, 0, 42), bytes('M'.code, 'M'.code, 1, 42), bytes('M'.code, 'M'.code, 0, 44))) assertFalse(b.toList().toString(), TiffDecoder.sniff(b))
        assertFalse("an empty file", TiffDecoder.isDng(TiffDecoder.Bytes(ByteArray(0))))
    }

    @Test fun damagedDirectories() {
        val file = tiff(1, 1, listOf(bytes(5)))
        val at = (file[4].toInt() and 0xFF)
        assertEquals("no picture in the file", refusal(file.copyOf().also { it[4] = 0 }))
        assertEquals("a damaged directory", refusal(file.copyOf().also { it[at] = 0 }))
        assertEquals("a damaged directory", refusal(file.copyOf().also { it[at + 1] = 0x7F }))
        assertThrows(EOFException::class.java) { pixels(file.copyOf(file.size - 3)) }
        assertThrows(EOFException::class.java) { TiffDecoder.Bytes(file).read(-1, ByteArray(4), 4) }
    }

    @Test fun whatIsRefusedIsNamed() {
        fun one(vararg tags: Pair<Int, List<Long>>, w: Long = 1, h: Long = 1, data: ByteArray = ByteArray(64), without: Set<Int> = emptySet(), types: Map<Int, Int> = emptyMap()) =
            refusal(tiff(w, h, listOf(data), *tags, without = without, types = types))
        fun tag(id: Int, vararg v: Long) = id to v.toList()
        assertEquals("a picture without a size", one(w = 0))
        assertEquals("a picture without a size", one(h = 0))
        assertEquals("a width of a kind that doesn't exist", "a picture without a size", one(types = mapOf(256 to 99)))
        assertEquals("a picture of 40000 × 40000 pixels is too large", one(w = 40000, h = 40000))
        for ((c, said) in listOf(2L to "fax compression", 6L to "JPEG compression", 34712L to "JPEG 2000 compression", 50000L to "Zstandard compression", 99L to "compression 99"))
            assertEquals(said, one(tag(259, c)))
        for ((p, said) in listOf(6L to "YCbCr colour", 8L to "Lab colour", 32844L to "LogLuv colour", 9L to "colour model 9")) assertEquals(said, one(tag(262, p)))
        assertEquals("a separated picture that isn't CMYK", one(tag(262, 5), tag(277, 4), tag(332, 2)))
        for (n in listOf(0L, 17L)) assertEquals("$n samples per pixel", one(tag(277, n)))
        assertEquals("samples of different depths", one(tag(258, 8, 16)))
        assertEquals("12-bit samples", one(tag(258, 12)))
        assertEquals("8-bit floating-point samples", one(tag(339, 3)))
        assertEquals("signed samples", one(tag(339, 2)))
        assertEquals("sample format 4", one(tag(339, 4)))
        assertEquals("1 samples for colour model 2", one(tag(262, 2)))
        assertEquals("3 samples for colour model 5", one(tag(262, 5), tag(277, 3)))
        assertEquals("a 16-bit palette", one(tag(262, 3), tag(258, 16)))
        assertEquals("a palette picture without its palette", one(tag(262, 3)))
        assertEquals("a short palette", one(tag(262, 3), tag(320, 1, 2, 3)))
        assertEquals("tag 320 holds 769 values", one(tag(262, 3), tag(320, *LongArray(769))))
        assertEquals("the horizontal predictor on 4-bit samples", one(tag(258, 4), tag(317, 2)))
        assertEquals("the horizontal predictor on 64-bit samples", one(tag(258, 64), tag(339, 3), tag(317, 2)))
        assertEquals("the floating-point predictor on whole numbers", one(tag(317, 3)))
        assertEquals("predictor 4", one(tag(317, 4)))
        assertEquals("tiles without a size", one(tag(322, 4), tag(323, 0)))
        assertEquals("tiles without a size", one(tag(322, 0), tag(323, 4)))
        assertEquals("tiles or planes too large to put together", one(tag(322, 1000), tag(323, 1_000_000), w = 1000))
        assertEquals("no picture data", one(without = setOf(273)))
        assertEquals("missing picture data", one(tag(278, 1), h = 2))
        assertEquals("damaged picture data", one(tag(273, 999_999)))
        assertEquals("old-style LZW", one(tag(259, 5), data = bytes(0, 1, 2)))
        assertEquals("a first code that stands for nothing", "damaged LZW data", one(tag(259, 5), data = nine(256, 300)))
        assertEquals("a code far past the table", "damaged LZW data", one(tag(259, 5), w = 4, data = nine(256, 65, 400)))
        assertEquals("damaged Deflate data", one(tag(259, 8), data = bytes(1, 2, 3, 4, 5)))
        assertEquals("a dictionary nobody has", "damaged Deflate data", one(tag(259, 8), data = deflate(ByteArray(9), dictionary = bytes(1, 2, 3))))
    }
}
