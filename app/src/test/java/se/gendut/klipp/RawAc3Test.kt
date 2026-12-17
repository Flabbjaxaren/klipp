package se.gendut.klipp

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ImportCheck
import se.gendut.klipp.engine.PlayerExtractors
import se.gendut.klipp.engine.RawAc3
import java.io.File

/**
 * A bare AC-3 / E-AC-3 file (refused by the engine) is put into a Matroska sound file frame for frame: the player reads
 * the same frames back at the same times (within the millisecond Matroska keeps), can seek in it (cues), and knows its
 * length. Files: 1.5 s of AC-3 stereo at 48 kHz and E-AC-3 at 44.1 kHz (test/resources/ac3, made with ffmpeg).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RawAc3Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private class Frames(val mime: String, val rate: Int, val channels: Int, val times: List<Long>, val data: List<ByteArray>, val durationUs: Long)

    private fun read(f: File): Frames {
        val ex = androidx.media3.inspector.MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(ctx))
        try {
            ex.setDataSource(Uri.fromFile(f), 0)
            assertEquals(1, ex.trackCount)
            val fmt = ex.getTrackFormat(0)
            ex.selectTrack(0)
            val times = ArrayList<Long>()
            val data = ArrayList<ByteArray>()
            val buf = java.nio.ByteBuffer.allocate(1 shl 16)
            while (ex.sampleTrackIndex >= 0 && times.size < 10_000) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                times += ex.sampleTime
                data += buf.array().copyOf(n)
                if (!ex.advance()) break
            }
            val dur = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else -1
            return Frames(fmt.getString(MediaFormat.KEY_MIME)!!, fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT), times, data, dur)
        } finally { ex.release() }
    }

    private fun roundTrip(name: String) {
        val src = File("src/test/resources/ac3/$name").absoluteFile
        assertTrue(RawAc3.isRaw(ctx, Uri.fromFile(src)))
        val out = File.createTempFile("klipp", ".mka")
        try {
            RawAc3.remux(ctx, Uri.fromFile(src), out)
            val a = read(src)
            val b = read(out)
            assertEquals(a.mime, b.mime)
            assertEquals(a.rate, b.rate)
            assertEquals(a.channels, b.channels)
            assertEquals(a.times.size, b.times.size)
            for (i in a.times.indices) {
                assertTrue("frame $i at ${b.times[i]}, was ${a.times[i]}", kotlin.math.abs(a.times[i] - b.times[i]) <= 500)
                assertArrayEquals("frame $i", a.data[i], b.data[i])
            }
            // the length: to the end of the last frame
            val end = a.times.last() + (a.times.last() - a.times[a.times.size - 2])
            assertTrue("duration ${b.durationUs} vs $end", kotlin.math.abs(b.durationUs - end) <= 1000)
            // a remuxed file is no bare stream
            assertFalse(RawAc3.isRaw(ctx, Uri.fromFile(out)))
            // seekable: the player finds a frame near the middle
            val ex = androidx.media3.inspector.MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(ctx))
            try {
                ex.setDataSource(Uri.fromFile(out), 0)
                ex.selectTrack(0)
                ex.seekTo(1_100_000, androidx.media3.inspector.MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                assertTrue("seek landed at ${ex.sampleTime}", ex.sampleTime in 900_000..1_100_000)
            } finally { ex.release() }
        } finally { out.delete() }
    }

    @Test fun ac3() = roundTrip("tone.ac3")
    @Test fun eac3() = roundTrip("tone441.eac3")

    @Test fun notRaw() {
        assertFalse(RawAc3.isRaw(ctx, Uri.fromFile(File("src/test/resources/audio_timing/tone.flac").absoluteFile)))
        assertFalse(RawAc3.sniff(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
    }

    /** The import check's first-bytes tests: MPEG transport/program streams, and pictures the phone doesn't show. */
    @Test fun firstBytes() {
        val ts = ByteArray(600).also { it[0] = 0x47; it[188] = 0x47; it[376] = 0x47 }
        assertTrue(ImportCheck.mpegStream(ts))
        val m2ts = ByteArray(600).also { it[4] = 0x47; it[196] = 0x47; it[388] = 0x47 }
        assertTrue(ImportCheck.mpegStream(m2ts))
        assertTrue(ImportCheck.mpegStream(byteArrayOf(0, 0, 1, 0xBA.toByte(), 0x44)))
        assertTrue(ImportCheck.mpegStream(byteArrayOf(0, 0, 1, 0xB3.toByte(), 0x14)))
        // an MP4 (ftyp), a Matroska file, AC-3, and a file that only starts with 0x47 aren't
        assertFalse(ImportCheck.mpegStream("\u0000\u0000\u0000\u0018ftypmp42".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(ImportCheck.mpegStream(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
        assertFalse(ImportCheck.mpegStream(File("src/test/resources/ac3/tone.ac3").readBytes().copyOf(600)))
        assertFalse(ImportCheck.mpegStream(ByteArray(600).also { it[0] = 0x47 }))
        assertTrue(ImportCheck.otherPicture(byteArrayOf(0x76, 0x2F, 0x31, 0x01), "a.bin"))
        assertTrue(ImportCheck.otherPicture("8BPS".toByteArray(), "a.bin"))
        assertTrue(ImportCheck.otherPicture(ByteArray(4), "title.tga"))
        assertFalse(ImportCheck.otherPicture("\u0000\u0000\u0000\u0018ftyp".toByteArray(Charsets.ISO_8859_1), "a.mp4"))
    }

    @Test fun codecNames() {
        val avc = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10)
        }
        assertEquals("H.264 High 10", ImportCheck.videoName(avc))
        assertEquals("MPEG-2", ImportCheck.videoName(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_MPEG2, 720, 576)))
        assertEquals("Motion JPEG", ImportCheck.videoName(MediaFormat.createVideoFormat("video/mjpeg", 640, 480)))
        assertEquals("ALAC", ImportCheck.audioName(MediaFormat.createAudioFormat("audio/alac", 48000, 2)))
        assertEquals("MP2", ImportCheck.audioName(MediaFormat.createAudioFormat("audio/mpeg-L2", 48000, 2)))
        // HEVC without a profile key: the codec string names the range extensions (4:2:2) profile
        assertTrue(ImportCheck.hevcRange("hvc1.4.10.L120.B0"))
        assertTrue(ImportCheck.hevcRange("hev1.A4.10.L93.B0"))
        assertFalse(ImportCheck.hevcRange("hvc1.2.4.L120.B0"))
        assertFalse(ImportCheck.hevcRange(null))
        // only zeros from a lossless decoder: packets of sound (kilobytes) are a broken decoder, packets of silence aren't
        assertFalse(ImportCheck.silentVerdict(12 * 4000L, 12))
        assertTrue(ImportCheck.silentVerdict(12 * 20L, 12))
        assertEquals("DNxHD", ImportCheck.fourccName("AVdn"))
        assertEquals("CineForm", ImportCheck.fourccName("CFHD"))
    }
}
