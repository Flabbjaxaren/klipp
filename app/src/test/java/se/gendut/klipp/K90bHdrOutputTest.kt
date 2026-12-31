package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.HevcConfig
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90bHdrOutputTest {
    @get:Rule val tmp = TemporaryFolder()
    private val x = K90bHdrBoxes
    private val hvcC by lazy {
        val file = listOf("src", "app/src").map { File("$it/androidTest/assets/signals/hlg.mp4") }.first { it.isFile }
        val d = ByteBuffer.wrap(file.readBytes())
        fun kids(from: Int, to: Int) = buildList {
            var p = from
            while (p < to) {
                val size = d.getInt(p).toLong() and 0xffffffffL
                val len = when (size) { 0L -> (to - p).toLong(); 1L -> d.getLong(p + 8); else -> size }.toInt()
                require(len in 8..(to - p))
                add(Triple(String(d.array(), p + 4, 4, Charsets.US_ASCII), p + if (size == 1L) 16 else 8, p + len))
                p += len
            }
        }
        var boxes = kids(0, d.capacity())
        for (name in listOf("moov", "trak", "mdia", "minf", "stbl")) boxes = boxes.filter { it.first == name }.flatMap { kids(it.second, it.third) }
        val entries = boxes.filter { it.first == "stsd" }.flatMap { kids(it.second + 8, it.third) }
        val entry = entries.single { it.first == "hvc1" || it.first == "hev1" }
        val config = kids(entry.second + 78, entry.third).single { it.first == "hvcC" }
        d.array().copyOfRange(config.second, config.third)
    }
    private val stream by lazy { HevcConfig.parse(ParsableByteArray(hvcC)) }
    private val full get() = stream.colorRange == C.COLOR_RANGE_FULL
    private fun config(bytes: ByteArray = hvcC) = x.box("hvcC", bytes)
    private fun colr(transfer: Int = 18) = x.colr(transfer, full = full)
    private fun entry(vararg ext: ByteArray, type: String = "hvc1") = x.box(type, ByteArray(78), *ext)
    private fun body(vararg entries: ByteArray) =
        x.box("trak", x.box("mdia", x.box("minf", x.box("stbl", x.box("stsd", ByteArray(4), x.int(entries.size), *entries)))))
    private fun movie(vararg entries: ByteArray) = x.box("moov", body(*entries))
    private fun sample(vararg ext: ByteArray) = movie(entry(config(), *ext))
    private fun verify(bytes: ByteArray, pq: Boolean = false, dolby: Boolean = false) =
        HdrOutputCheck.verify(tmp.newFile().apply { writeBytes(bytes) }, pq, dolby)
    private fun fails(message: String, bytes: ByteArray, pq: Boolean = false, dolby: Boolean = false) =
        assertEquals(message, assertThrows(IllegalStateException::class.java) { verify(bytes, pq, dolby) }.message)
    private inline fun <reified T : Throwable> broken(bytes: ByteArray, dolby: Boolean = false) {
        assertThrows(T::class.java) { verify(bytes, dolby = dolby) }
    }
    private fun dv(profile: Int = 8, flags: Int = 5, compat: Int = 4, type: String = "dvvC") =
        x.box(type, byteArrayOf(1, 0, (profile shl 1).toByte(), flags.toByte(), (compat shl 4).toByte()))

    @Test fun acceptsHlgInEveryBoxForm() {
        verify(sample(colr()))
        verify(sample(x.colr(18, "nclc")))
        verify(sample(colr(), x.box("colr", byteArrayOf(0, 0)), x.box("colr", "prof".toByteArray())))
        verify(x.longBox("moov", body(entry(config(), colr()))))
        verify(x.openBox("moov", body(entry(config(), colr()))))
        verify(movie(entry(config(), colr(), type = "hev1")))
    }
    @Test fun rejectsWrongColourAndDepth() {
        fails("MP4 primaries", sample(x.colr(18, primaries = 1, full = full)))
        fails("MP4 transfer", sample(colr(16)))
        fails("MP4 matrix", sample(x.colr(18, matrix = 1, full = full)))
        val flipped = sample(x.colr(18, full = !full))
        if (stream.colorRange == -1) verify(flipped) else fails("MP4 range", flipped)
        if (stream.colorTransfer != -1) fails("HEVC transfer", sample(colr(16)), pq = true)
        if (stream.colorTransfer == C.COLOR_TRANSFER_HLG && stream.colorSpace == C.COLOR_SPACE_BT2020) verify(sample())
        else fails(if (stream.colorTransfer != C.COLOR_TRANSFER_HLG) "HEVC transfer" else "HEVC primaries", sample())
        fails("HEVC depth", movie(entry(config(ByteArray(23).also { it[0] = 1 }), colr())))
    }
    @Test fun checksDolbyVisionFields() {
        for (type in listOf("dvvC", "dvcC", "dvwC")) {
            verify(sample(colr(), dv(type = type)), dolby = true)
            fails("Unexpected Dolby Vision", sample(colr(), dv(type = type)))
        }
        for (bad in listOf(dv(profile = 5), dv(flags = 7), dv(compat = 1), x.box("dvvC", ByteArray(4))))
            fails("Dolby Vision 8.4", sample(colr(), bad), dolby = true)
        fails("Unexpected Dolby Vision", movie(entry(config(), colr(), type = "dvh1")))
        broken<NoSuchElementException>(sample(colr()), dolby = true)
        broken<IllegalArgumentException>(sample(colr(), dv(), dv()), dolby = true)
    }
    @Test fun rejectsStructuralDamage() {
        val good = sample(colr())
        for (tail in listOf(ByteArray(7), x.int(4) + "free".toByteArray(), x.int(9) + "free".toByteArray()))
            broken<IllegalArgumentException>(good + tail)
        broken<IllegalArgumentException>(movie(entry(config(ByteArray(0)), colr())))
        broken<IllegalArgumentException>(sample(x.box("colr", ByteArray(1_048_577))))
        broken<IllegalArgumentException>(movie(entry(config()), entry(config())))
        broken<NoSuchElementException>(movie(entry(config(), type = "avc1")))
        broken<NoSuchElementException>(movie(entry(colr())))
    }
}
