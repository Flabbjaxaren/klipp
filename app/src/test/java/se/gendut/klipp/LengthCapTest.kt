package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.LengthCap
import se.gendut.klipp.engine.Snapshot
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A piece played from a file Klipp wrote (a stand-in, a reversed or rendered file) ends at its length: Media3 kept the
 * WAV's last 100 ms block whole, and the next piece on the track came up to 100 ms late (60 ms measured on the phone).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LengthCapTest {
    @After fun clear() { AudioStreams.clearForTest() }

    private fun run(cap: LengthCap, blocks: List<Int>, offsetUs: Long = 0): Int {
        cap.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        cap.flush(AudioProcessor.StreamMetadata(offsetUs))
        var out = 0
        for (n in blocks) {
            val b = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            repeat(n * 2) { b.putShort(1000) }
            b.flip()
            cap.queueInput(b)
            assertEquals("the input is taken whole", 0, b.remaining())
            out += cap.output.remaining() / 4
        }
        return out
    }

    @Test fun aPieceEndsAtItsLengthNotAtTheEndOfTheBlockAfterIt() {
        // 6.04 s, read in 100 ms blocks (4800 frames): 61 blocks reach 6.1 s – 289 920 frames is 6.04 s at 48 kHz
        assertEquals(289_920, run(LengthCap(6_040_000), List(61) { 4800 }))
        // shorter than its length: all of it (the silence after is Media3's)
        assertEquals(4800, run(LengthCap(6_040_000), listOf(4800)))
        // an empty input, and input past the end (Media3 hands its one empty buffer in and gets an empty one back)
        val c = LengthCap(1_000)
        c.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)); c.flush(AudioProcessor.StreamMetadata(0))
        c.queueInput(AudioProcessor.EMPTY_BUFFER)
        assertEquals(0, c.output.remaining())
        c.queueInput(ByteBuffer.allocateDirect(4 * 4800).order(ByteOrder.nativeOrder()))
        c.queueInput(ByteBuffer.allocateDirect(4 * 4800).order(ByteOrder.nativeOrder()))
        c.queueInput(AudioProcessor.EMPTY_BUFFER)
        assertEquals(0, c.output.remaining())
        // after a seek 6 s into the piece: 40 ms left
        assertEquals(1920, run(LengthCap(6_040_000), List(3) { 4800 }, offsetUs = 6_000_000))
    }

    @Test fun everyPieceIsCappedTheStandInsAndTheFilesOwn() {
        val dir = java.nio.file.Files.createTempDirectory("cap").toFile()
        val f = Uri.parse("content://media/external/video/media/8")
        val wav = File(dir, "s1.wav").apply { writeBytes(ByteArray(100)) }
        AudioStreams.putForTest(f, listOf(2, 2), mapOf(1 to wav))
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText())
        val clips = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")
        clips.getJSONObject(0).put("audioStream", 1)
        val items = CompositionBuilder.build(Snapshot.parse(o), { f })!!.sequences.flatMap { it.editedMediaItems }.filter { it.removeVideo }
        val fromWav = items.filter { it.mediaItem.localConfiguration!!.uri == Uri.fromFile(wav) }
        val fromFile = items.filter { it.mediaItem.localConfiguration!!.uri == f }
        assertTrue(fromWav.isNotEmpty() && fromFile.isNotEmpty())
        assertTrue(fromWav.all { e -> e.effects.audioProcessors.first() is LengthCap })
        // (a file's own pieces too: an imported WAV runs over the same way, an AAC file by up to a frame)
        assertTrue(fromFile.all { e -> e.effects.audioProcessors.first() is LengthCap })
        dir.deleteRecursively()
    }

    @Test fun floatStereoKeepsWindowAndContentAtOffsetBoundary() {
        val cap = LengthCap(2_001)
        cap.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        cap.flush(AudioProcessor.StreamMetadata(1_000)) // 48.048 frames -> 49
        var sample = 0
        for (keep in listOf(30, 19, 0)) {
            val b = ByteBuffer.allocateDirect(8 + 30 * 8 + 8).order(ByteOrder.nativeOrder())
            b.position(8)
            val expected = FloatArray(keep * 2)
            repeat(60) { i ->
                val v = sample++ / 256f
                b.putFloat(v)
                if (i < expected.size) expected[i] = v
            }
            b.limit(b.position()).position(8)
            cap.queueInput(b)
            assertEquals(248, b.position())
            assertEquals(248, b.limit())
            val out = cap.output.order(ByteOrder.nativeOrder())
            assertEquals(keep * 8, out.remaining())
            val actual = FloatArray(keep * 2) { out.float }
            org.junit.Assert.assertArrayEquals(expected, actual, 0f)
        }
    }

    @Test fun unsupportedPcmIsRejected() {
        org.junit.Assert.assertThrows(AudioProcessor.UnhandledAudioFormatException::class.java) {
            LengthCap(1_000).configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT))
        }
    }

    @Test fun resetAndOutsideOffsetsGiveFullLength() {
        val cap = LengthCap(1_001)
        for (offset in longArrayOf(-1, 1_001, 1_002)) {
            assertEquals(49, run(cap, listOf(100), offset))
            cap.reset()
            assertEquals(49, run(cap, listOf(100)))
        }
    }
}
