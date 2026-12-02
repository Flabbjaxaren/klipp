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
}
