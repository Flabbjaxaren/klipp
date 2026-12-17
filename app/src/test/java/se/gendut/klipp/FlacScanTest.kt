package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.PlayerExtractors
import java.io.File

/**
 * A FLAC file read with the player's extractor outside the player (MediaExtractorCompat) ends: Media3's FLAC extractor
 * gave its last frame again on every read after the end, and MediaExtractorCompat kept reading – the timing check never
 * ended (out of memory on the phone) and the file's sound counted as unreadable, so the export refused it.
 * The file: 3 s of a 698 Hz tone, 48 kHz mono, 141 frames (test/resources/audio_timing/tone.flac, made with ffmpeg).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlacScanTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val flac = Uri.fromFile(File("src/test/resources/audio_timing/tone.flac").absoluteFile)

    private fun frames(factory: androidx.media3.extractor.ExtractorsFactory): List<Long> {
        val ex = androidx.media3.inspector.MediaExtractorCompat(factory, androidx.media3.datasource.DefaultDataSource.Factory(ctx))
        try {
            ex.setDataSource(flac, 0)
            ex.selectTrack(0)
            val times = ArrayList<Long>()
            while (ex.sampleTrackIndex >= 0 && times.size < 1000) {
                times += ex.sampleTime
                if (!ex.advance()) break
            }
            return times
        } finally { ex.release() }
    }

    @Test(timeout = 60_000)
    fun theFileEndsAfterItsLastFrame() {
        val t = frames(PlayerExtractors.factory())
        assertEquals("one sample per frame", 141, t.size)
        assertTrue("in order, none twice", t.zipWithNext().all { (a, b) -> b > a })
        // (Media3's own set gives the last frame over and over: the reason for the wrapper)
        assertEquals(1000, frames(androidx.media3.extractor.DefaultExtractorsFactory()).size)
    }

    @Test(timeout = 60_000)
    fun thePlayersTimingCheckReadsIt() {
        val r = AudioTiming.scan(ctx, flac, 0, AudioTiming.By.MEDIA3)
        assertEquals(141, r.packets)
        assertEquals(AudioTiming.Verdict.REGULAR, r.verdict)
    }

    @Test(timeout = 60_000)
    fun aSeekAfterTheEndReadsAgain() {
        val ex = androidx.media3.inspector.MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(ctx))
        try {
            ex.setDataSource(flac, 0)
            ex.selectTrack(0)
            while (ex.advance()) Unit
            ex.seekTo(1_000_000, androidx.media3.inspector.MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
            assertTrue("a sample after the seek", ex.sampleTrackIndex == 0 && ex.sampleTime in 900_000..1_000_000)
            var n = 0
            while (ex.advance()) n++
            assertTrue("read on to the end once more ($n)", n in 80..100)
        } finally { ex.release() }
    }
}
