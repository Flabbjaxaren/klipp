package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class Mp4DateTest {
    private fun box(type: String, vararg body: ByteArray): ByteArray {
        val inner = body.fold(ByteArray(0)) { a, b -> a + b }
        val out = ByteArrayOutputStream(); val d = DataOutputStream(out)
        d.writeInt(8 + inner.size); d.writeBytes(type); d.write(inner)
        return out.toByteArray()
    }
    /** A version 0 full box with a creation and a modification time (seconds since 1904) and 12 more bytes. */
    private fun timed(type: String, t: Long) = box(type, ByteArrayOutputStream().also { o ->
        DataOutputStream(o).apply { writeInt(0); writeInt(t.toInt()); writeInt(t.toInt()); write(ByteArray(12)) }
    }.toByteArray())

    @Test fun theFileDateIsWrittenIntoEveryTimeFieldAndReadBack() {
        val f = File.createTempFile("date", ".mp4")
        try {
            f.writeBytes(box("ftyp", "isom".toByteArray()) + box("moov", timed("mvhd", 0), box("trak", timed("tkhd", 0), box("mdia", timed("mdhd", 0)))) + box("mdat", ByteArray(16)))
            assertNull("1904 is no date", Mp4Date.read(f))
            val ms = 1_764_590_400_000L // 2025-12-01 12:00 UTC
            Mp4Date.set(f, ms)
            assertEquals(ms, Mp4Date.read(f))
            // every time field holds it: mvhd, tkhd and mdhd, creation and modification
            val b = f.readBytes()
            val t = ms / 1000 + 2_082_844_800L
            var n = 0
            for (i in 0 until b.size - 4) {
                val v = ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)
                if (v == t) n++
            }
            assertEquals(6, n)
        } finally { f.delete() }
    }

    @Test fun theDateChoiceIsSavedWithTheExportSettings() {
        val s = ExportSettings(exportDate = true)
        assertEquals(true, ExportSettings.fromJson(s.toJson()).exportDate)
        assertEquals(false, ExportSettings.fromJson(ExportSettings().toJson()).exportDate)
    }

    private val T0 = 2_082_844_800L
    private val MS = 1_764_590_400_000L

    private fun be(v: Long, n: Int) = ByteArray(n) { i -> (v ushr (8 * (n - 1 - i))).toByte() }

    /** Full box: version, flags, creation + modification (4 bytes each, 8 for version 1) and [tail] extra bytes. */
    private fun full(type: String, version: Int, t: Long, tail: Int = 12): ByteArray {
        val w = if (version == 1) 8 else 4
        return box(type, byteArrayOf(version.toByte(), 0, 0, 0), be(t, w), be(t, w), ByteArray(tail))
    }

    /** A time box that is too short: version + flags and only [extra] more bytes. */
    private fun shortFull(type: String, version: Int, extra: Int) =
        box(type, byteArrayOf(version.toByte(), 0, 0, 0), ByteArray(extra))

    /** A box with size 0 = to end of file. */
    private fun toEnd(type: String, body: ByteArray) = byteArrayOf(0, 0, 0, 0) + type.toByteArray() + body

    private fun moovOf(vararg b: ByteArray) =
        box("ftyp", "isom".toByteArray()) + box("moov", *b) + box("mdat", ByteArray(16) { 0x5a })

    private fun withFile(bytes: ByteArray, block: (File) -> Unit) {
        val f = File.createTempFile("date", ".mp4")
        try { f.writeBytes(bytes); block(f) } finally { f.delete() }
    }

    private fun assertBytes(msg: String, expected: ByteArray, f: File) =
        assertEquals(msg, expected.toList(), f.readBytes().toList())

    /** set() must neither throw nor change a single byte, and read() finds no date. */
    private fun untouched(bytes: ByteArray, ms: Long = MS) = withFile(bytes) { f ->
        Mp4Date.set(f, ms)
        assertBytes("file unchanged", bytes, f)
        assertNull(Mp4Date.read(f))
    }

    private fun layout(t: Long) = box("ftyp", "isom".toByteArray()) +
        box("moov", full("mvhd", 1, t), box("trak", full("tkhd", 0, t), box("mdia", full("mdhd", 1, t, 0)))) +
        toEnd("mdat", ByteArray(16) { 0x5a })

    @Test fun aVersion0MvhdTooShortIsNotWrittenIntoTheNextBox() =
        untouched(moovOf(shortFull("mvhd", 0, 4)))

    @Test fun aVersion1MvhdTooShortIsNotWrittenIntoTheNextBox() =
        untouched(moovOf(shortFull("mvhd", 1, 12)))

    @Test fun anUnknownVersionIsLeftAlone() =
        untouched(moovOf(full("mvhd", 2, T0 + 1_000_000_000L)))

    @Test fun aTruncatedExtendedSizeStopsWithoutExceptionOrWrite() {
        val head = box("ftyp", "isom".toByteArray())
        untouched(head + byteArrayOf(0, 0, 0, 1) + "moov".toByteArray() + byteArrayOf(0, 0, 0))
        // inside moov: a header claiming extended size with only 4 of 8 bytes before moov ends
        untouched(box("ftyp", "isom".toByteArray()) +
            box("moov", byteArrayOf(0, 0, 0, 1) + "trak".toByteArray() + ByteArray(4)) + box("mdat", ByteArray(16)))
    }

    @Test fun anExtendedSizeThatOverflowsPosPlusSizeIsRejected() {
        val body = full("mvhd", 0, T0 + 1_000_000_000L).drop(8).toByteArray()
        val huge = byteArrayOf(0, 0, 0, 1) + "mvhd".toByteArray() + be(Long.MAX_VALUE - 4, 8) + body
        untouched(moovOf(huge))
    }

    @Test fun aHuge64BitCreationTimeGivesNullInsteadOfOverflow() {
        for (t in listOf(Long.MAX_VALUE, Long.MAX_VALUE / 1000 + T0 + 1, -1L)) {
            withFile(moovOf(full("mvhd", 1, t))) { f -> assertNull("t=$t", Mp4Date.read(f)) }
        }
    }

    @Test fun secondsThatDoNotFitVersion0AreSkippedButVersion1TakesThem() {
        val ms = 2_300_000_000_000L // 2042, past 2^32 s since 1904
        untouched(moovOf(full("mvhd", 0, 0)), ms)
        withFile(moovOf(full("mvhd", 1, 0))) { f ->
            Mp4Date.set(f, ms)
            assertBytes("version 1 written", moovOf(full("mvhd", 1, ms / 1000 + T0)), f)
            assertEquals(ms, Mp4Date.read(f))
        }
    }

    @Test fun validVersion1AndSizeZeroToEndGiveUnchangedByteExactOutput() = withFile(layout(0)) { f ->
        Mp4Date.set(f, MS)
        assertBytes("only the time fields differ", layout(MS / 1000 + T0), f)
        assertEquals(MS, Mp4Date.read(f))
    }

    @Test fun aTooShortMdhdIsLeftAloneWhileEarlierBoxesAreStillWritten() {
        val t = MS / 1000 + T0
        fun file(x: Long) = box("ftyp", "isom".toByteArray()) +
            box("moov", full("mvhd", 0, x), box("trak", full("tkhd", 1, x), box("mdia", shortFull("mdhd", 0, 4)))) +
            box("mdat", ByteArray(16) { 0x5a })
        withFile(file(0)) { f ->
            Mp4Date.set(f, MS)
            assertBytes("mvhd and tkhd written, mdhd and mdat intact", file(t), f)
        }
    }

    @Test fun aDateBefore1904WritesNothing() =
        untouched(moovOf(full("mvhd", 1, 0), box("trak", full("tkhd", 0, 0))), -3_000_000_000_000L)

    @Test fun extendedHeadersContainOnlyTheirOwnTimestamps() {
        fun extended(type: String, data: ByteArray) =
            be(1L, 4) + type.toByteArray() + be(data.size + 16L, 8) + data
        fun file(t: Long) = extended("moov", extended("mvhd", full("mvhd", 1, t).copyOfRange(8, 28)))
        withFile(file(0)) { f ->
            Mp4Date.set(f, MS)
            assertBytes("extended", file(MS / 1000 + T0), f)
            assertEquals(MS, Mp4Date.read(f))
        }
    }

    @Test fun truncatedDateCannotBorrowBytesFromTheNextBox() {
        for (n in listOf(0, 3, 4, 7, 11)) {
            val b = moovOf(box("mvhd", ByteArray(n) { if (it == 0) 0 else -1 }))
            withFile(b) { f -> assertNull(Mp4Date.read(f)) }
            untouched(b)
        }
    }

    @Test fun malformedSizesStayInsideParentEvenWhenThereIsDataAfterIt() {
        for (n in listOf(2L, 7L, 20L, 0xffff_ffffL)) {
            untouched(moovOf(be(n, 4) + "mvhd".toByteArray() + ByteArray(10)))
        }
    }

    @Test fun shortHeaderAtTheEndOfATrackCannotBorrowFromItsSibling() {
        for (n in 1..7) {
            val short = box("trak", ByteArray(n) { 0x7f })
            withFile(moovOf(short, full("mvhd", 0, 0))) { f ->
                Mp4Date.set(f, MS)
                assertEquals(MS, Mp4Date.read(f))
                assertBytes("only the sibling's dates change", moovOf(short, full("mvhd", 0, T0 + MS / 1000)), f)
            }
        }
    }

    @Test fun tooDeepToRewriteEvenWithAValidDateInside() {
        val hidden = box("trak", box("mdia", box("trak", box("mdia", full("tkhd", 0, 0)))))
        untouched(moovOf(hidden))
    }

    @Test fun readingStopsAtTheSecondNestedMovie() {
        val stamp = full("mvhd", 1, T0 + MS / 1000)
        withFile(box("moov", box("moov", stamp))) { assertEquals(MS, Mp4Date.read(it)) }
        withFile(box("moov", box("moov", box("moov", stamp)))) { assertNull(Mp4Date.read(it)) }
    }

    @Test fun dateReadOfAMissingFileDoesNotCreateIt() {
        withFile(byteArrayOf()) { f ->
            val missing = File(f.parentFile, f.name + ".missing")
            assertNull(Mp4Date.read(missing))
            assertEquals(false, missing.exists())
        }
    }
}
