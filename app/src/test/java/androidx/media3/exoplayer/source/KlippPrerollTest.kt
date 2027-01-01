package androidx.media3.exoplayer.source

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.upstream.DefaultAllocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KlippPrerollTest {
    private val q = SampleQueue.createWithoutDrm(DefaultAllocator(true, 64))
    private val holder = FormatHolder()
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private val start = 2_999_000L
    private val idr = byteArrayOf(0, 0, 0, 1, 9, 16, 0, 0, 1, 0x65, 1)

    private fun setup(mime: String = MimeTypes.VIDEO_H264, end: Long = 4_000_000, progressive: Boolean = true) {
        q.klippProgressive = progressive
        q.setStartTimeUs(start)
        q.setReadEndTimeUs(end)
        q.format(Format.Builder().setSampleMimeType(mime).build())
    }

    private fun sample(time: Long, data: ByteArray = idr, key: Boolean = true) {
        q.sampleData(ParsableByteArray(data), data.size)
        q.sampleMetadata(time, if (key) C.BUFFER_FLAG_KEY_FRAME else 0, data.size, 0, null)
    }

    private fun first(): Long {
        buffer.clear()
        if (q.read(holder, buffer, 0, false) == C.RESULT_FORMAT_READ) {
            assertEquals(C.RESULT_BUFFER_READ, q.read(holder, buffer, 0, false))
        }
        assertFalse(buffer.isEndOfStream)
        return buffer.timeUs
    }

    @Test fun delayedLoadAndSeekSkipTheInvisibleGop() {
        setup()
        assertEquals(C.RESULT_FORMAT_READ, q.read(holder, buffer, 0, false))
        assertEquals(C.RESULT_NOTHING_READ, q.read(holder, buffer, 0, false))
        sample(2_000_000)
        for (i in 1..119) sample(2_000_000L + i * 8333, key = false)
        sample(3_000_000)
        assertEquals(3_000_000L, first())
        assertEquals(121, q.readIndex)
        assertTrue(q.seekTo(2_500_000L, true))
        assertEquals(2_000_000L, first())
        assertTrue(q.seekTo(start, true))
        assertEquals(3_000_000L, first())
    }

    @Test fun visibleBeforeIdr() {
        setup()
        sample(2_000_000)
        sample(start, key = false)
        sample(3_000_000)
        assertEquals(2_000_000L, first())
    }

    @Test fun incompleteQueueDoesNotStall() {
        setup()
        sample(2_000_000)
        assertEquals(2_000_000L, first())
    }

    @Test fun parameterSetsAndSeiBeforeIdrAcrossAllocations() {
        setup()
        sample(2_000_000, ByteArray(62))
        sample(start, byteArrayOf(0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 1, 0, 0, 1, 6, 1) + idr)
        assertEquals(start, first())
    }

    @Test fun lateIdrDoesNotDiscardRemainderOfPartiallyConsumedGop() {
        setup()
        sample(2_000_000)
        assertEquals(2_000_000L, first())
        sample(2_500_000, key = false)
        sample(3_000_000)
        assertEquals(2_500_000L, first())
    }

    @Test fun uncertainRandomAccessFallsBack() {
        for (i in 0..10) {
            q.reset()
            setup(if (i == 0) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264,
                when (i) { 1 -> 3_000_000L; 8 -> C.TIME_END_OF_SOURCE; else -> 4_000_000L }, progressive = i != 2)
            sample(2_000_000)
            if (i == 3) q.format(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(640).build())
            val data = when (i) {
                4 -> byteArrayOf(0, 0, 1, 0x41, 0, 0, 1, 0x65)
                5 -> byteArrayOf(0, 0, 1)
                else -> idr
            }
            if (i == 9 || i == 10) {
                val flag = if (i == 9) C.BUFFER_FLAG_ENCRYPTED else C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA
                q.sampleData(ParsableByteArray(idr), idr.size)
                q.sampleMetadata(2_500_000L, flag, idr.size, 0, null)
            }
            sample(if (i == 6) 3_000_001 else 3_000_000, data, key = i != 7)
            assertEquals("case $i", 2_000_000L, first())
        }
    }

    @Test fun inBandParameterSetsKeepTheWholeGop() {
        for (type in listOf(7, 8)) for (zeros in 2..3) for (split in 0..zeros + 1) {
            q.reset()
            setup()
            val prefix = idr + ByteArray(64 - split - idr.size) { 3 }
            sample(2_000_000, prefix + ByteArray(zeros) + byteArrayOf(1, type.toByte(), 2))
            sample(3_000_000)
            assertEquals(2_000_000L, first())
        }
    }

    @Test fun byteBudgetAndMissingData() {
        val bytes = SampleDataQueue(DefaultAllocator(true, 65536))
        val limit = 2 * 1024 * 1024
        val data = ByteArray(limit + 1)
        bytes.sampleData(ParsableByteArray(data), data.size)
        assertTrue(bytes.klippCanDiscard(0, limit.toLong()))
        assertFalse(bytes.klippCanDiscard(0, limit + 1L))
        assertFalse(bytes.klippCanDiscard(limit.toLong(), limit + 2L))
    }

    @Test fun veryLongGopFallsBack() {
        setup()
        sample(2_000_000)
        repeat(512) { sample(2_000_001L + it, key = false) }
        sample(3_000_000)
        assertEquals(2_000_000L, first())
    }
}
