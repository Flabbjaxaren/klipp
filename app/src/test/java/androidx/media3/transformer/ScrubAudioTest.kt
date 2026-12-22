package androidx.media3.transformer

import android.content.Context
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class ScrubAudioTest {
    @Test fun dragDefersGraphResetAndOrdinarySeeksResumeImmediately() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        var resets = 0
        val sink = object : ForwardingAudioSink(DefaultAudioSink.Builder(ctx).build()) {
            override fun flush() { resets++; super.flush() }
        }
        val graph = PlaybackAudioGraphWrapper(DefaultAudioMixer.Factory(), sink)
        graph.setAudioProcessors(emptyList())
        try {
            graph.klippSetScrubbing(true)
            repeat(20) { graph.startSeek(it * 33_333L); graph.endSeek() }
            assertEquals(0, resets)
            graph.klippSetScrubbing(false)
            assertEquals(1, resets)
            graph.startSeek(900_000L)
            graph.endSeek()
            assertEquals(2, resets)
            graph.klippSetScrubbing(true)
            graph.klippSetScrubbing(false)
            assertEquals(2, resets)
        } finally { graph.release() }
    }
}
