package se.gendut.klipp

import se.gendut.klipp.engine.MediaProbe
import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@Implements(MediaExtractor::class)
class K90eExtractorShadow {
    companion object {
        var mimes = listOf<String>(); var times = listOf<Long>()
        var broken = false
        var reads = 0; var released = 0; var selected = -1; var pos = 0
    }
    @Implementation fun setDataSource(c: Context, uri: Uri, headers: Map<String, String>?) {
        if (broken) throw IOException("unreadable")
    }
    @Implementation fun setDataSource(source: MediaDataSource) {
        if (broken) throw IOException("unreadable")
    }
    @Implementation fun getTrackCount(): Int = mimes.size
    @Implementation fun getTrackFormat(i: Int): MediaFormat =
        MediaFormat().apply { setString(MediaFormat.KEY_MIME, mimes[i]) }
    @Implementation fun selectTrack(i: Int) { selected = i }
    @Implementation fun getSampleTime(): Long { reads++; return times.getOrElse(pos) { -1L } }
    @Implementation fun advance(): Boolean = ++pos < times.size
    @Implementation fun release() { released++ }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90eExtractorShadow::class])
class K90eProbeRateTest {
    private val s = K90eExtractorShadow.Companion
    private val context get() = RuntimeEnvironment.getApplication()

    @org.junit.After fun cleanup() { MediaProbe.clearForTest() }

    private fun frames(n: Int, step: Long) = List(n) { it * step }

    private fun probe(times: List<Long>, mimes: List<String> = listOf("audio/mp4a-latm", "video/avc"), broken: Boolean = false): MediaProbe.Info {
        s.times = times; s.mimes = mimes; s.broken = broken
        s.reads = 0; s.released = 0; s.selected = -1; s.pos = 0
        val file = File(context.cacheDir, "noaudio.mp4")
        javaClass.classLoader!!.getResourceAsStream("audio_timing/noaudio.mp4")!!.use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        val uri = Uri.fromFile(file)
        MediaProbe.clearForTest()
        val info = MediaProbe.probe(context, uri)
        assertSame(info, MediaProbe.cached(uri))
        assertEquals("released exactly once", 1, s.released)
        return info!!
    }

    private lateinit var stated: MediaProbe.Info

    @Before fun baseline() {
        stated = probe(emptyList(), mimes = emptyList())
        assertTrue(stated.duration > 0)
        assertNotEquals(100.0, stated.fps)
    }

    @Test fun measuresSecondTrack() {
        val info = probe(frames(300, 10_000))
        assertEquals(stated.copy(fps = 100.0), info)
        assertEquals(1, s.selected)
        assertEquals("through 2.01 seconds plus 16 frames for reordering", 218, s.reads)
    }

    @Test fun fallbacks() {
        assertEquals(stated, probe(frames(2, 10_000)))
        assertEquals(2, s.reads)
        assertEquals(stated, probe(frames(300, 10_000), mimes = listOf("audio/mp4a-latm")))
        assertEquals(0, s.reads)
        assertEquals(-1, s.selected)
        assertEquals(stated, probe(frames(300, 10_000), broken = true))
        assertEquals(0, s.reads)
        assertEquals(stated, probe(listOf(-20_000L, 0L, 10_000L)))
        assertEquals(1, s.reads)
    }

    @Test fun highRateStopsAtMax() {
        val max = 600 + 16
        assertEquals(1000.0, probe(frames(max + 100, 1_000)).fps!!, 0.001)
        assertEquals(max, s.reads)
    }
}
