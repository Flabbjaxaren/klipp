package se.gendut.klipp

import android.media.MediaCodec.BufferInfo
import android.media.MediaFormat
import android.media.metrics.LogSessionId
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.AssetLoader
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.SampleConsumer
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import com.google.common.collect.ImmutableMap
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

/**
 * An export that ends with an error releases its sample exporters (the audio graph among them) before its asset loaders,
 * whose own threads may still be feeding them. A late call from such a thread reached a released AudioGraphInput and
 * threw an IllegalStateException there: logged by the asset loader's player as a second "Playback error" after the
 * export had already failed with its first error (seen on an emulator, where the first error was the video decoder's),
 * and at every cancel. Through a real Transformer with an asset loader of its own (PCM audio, one track): the first
 * error is the one reported, once, and late input after the shutdown is refused – no buffer, not queued – instead of
 * throwing on the loader's thread. A later error from the loader doesn't replace the first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransformerShutdownTest {

    private val pcm = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48_000).setChannelCount(2)
        .setPcmEncoding(C.ENCODING_PCM_16BIT).build()
    private val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(48_000).setChannelCount(2).build()

    @Before fun anAacEncoderIsKnown() {
        // Transformer picks the output type among the encoders the system lists
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, 48_000, 2)).setIsEncoder(true).build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder().setName("klipp.test.aac.encoder").setIsEncoder(true).setCapabilities(caps).build(),
        )
    }

    @After fun noCodecs() = ShadowMediaCodecList.reset()

    /** What the loader's thread saw after the export had ended. */
    private class Late {
        @Volatile var bufferAfterEnd: DecoderInputBuffer? = null
        @Volatile var queuedAfterEnd: Boolean? = null
        @Volatile var thrown: Throwable? = null
        @Volatile var stage = "not started"
        val done = CountDownLatch(1)
    }

    /**
     * An asset loader whose own thread feeds PCM, holds one filled buffer it hasn't queued yet, then reports [first] – the
     * original failure – (or, without it, waits for the export to be cancelled) and makes its late calls only while
     * Transformer is releasing it: after the sample exporters were released, as a player thread may. Then it reports a
     * second error, a consequence, which must not count.
     */
    private inner class Loader(private val listener: AssetLoader.Listener, private val first: ExportException?, private val late: Late) : AssetLoader {
        private val releasing = CountDownLatch(1)
        private val thread = Thread({ feed() }, "test-asset-loader")

        override fun start() = thread.start()

        private fun feed() {
            try {
                listener.onDurationUs(10_000_000)
                listener.onTrackCount(1)
                listener.onTrackAdded(aac, AssetLoader.SUPPORTED_OUTPUT_TYPE_DECODED)
                var consumer: SampleConsumer? = null
                while (consumer == null) { consumer = listener.onOutputFormat(pcm); if (consumer == null) Thread.sleep(5) }
                var t = 0L
                fun next(): DecoderInputBuffer {
                    val until = System.currentTimeMillis() + 5_000
                    while (System.currentTimeMillis() < until) { consumer.inputBuffer?.let { return it }; Thread.sleep(2) }
                    error("no input buffer in 5 s (${late.stage})")
                }
                fun fill(b: DecoderInputBuffer) {
                    b.ensureSpaceForWrite(1920); b.data!!.put(ByteArray(1920)); b.data!!.flip(); b.timeUs = t; t += 10_000
                }
                repeat(5) { late.stage = "feeding buffer ${it + 1}"; fill(next()); assertTrue(consumer.queueInputBuffer()) }
                late.stage = "filling the buffer held at the failure"
                fill(next())                                   // a buffer filled, not yet queued, when the source fails
                if (first != null) { late.stage = "reporting the first error"; listener.onError(first) }
                late.stage = "waiting to be released"
                assertTrue("Transformer didn't release the asset loader", releasing.await(10, TimeUnit.SECONDS))
                late.stage = "late calls"
                try {
                    late.queuedAfterEnd = consumer.queueInputBuffer()
                    late.bufferAfterEnd = consumer.inputBuffer
                } catch (e: Throwable) {
                    late.thrown = e
                }
                late.stage = "reporting a consequence"
                listener.onError(ExportException.createForUnexpected(IllegalStateException("a consequence of the first")))
                late.stage = "done"
            } catch (e: Throwable) {
                if (late.thrown == null) late.thrown = e
            } finally {
                late.done.countDown()
            }
        }

        override fun getProgress(progressHolder: ProgressHolder) = Transformer.PROGRESS_STATE_UNAVAILABLE
        override fun getDecoderNames(): ImmutableMap<Int, String> = ImmutableMap.of()

        /** Called by Transformer after it released the sample exporters; the loader's thread is still running here. */
        override fun release() {
            releasing.countDown()
            late.done.await(5, TimeUnit.SECONDS)
        }
    }

    /** An encoder that takes everything and puts out nothing: the export never gets that far. */
    private class SinkEncoder(private val format: Format) : Codec {
        private val input = ByteBuffer.allocateDirect(1 shl 16)
        override fun getConfigurationFormat() = format
        override fun getName() = "klipp.test.aac.encoder"
        override fun getInputSurface(): Surface = throw UnsupportedOperationException()
        override fun maybeDequeueInputBuffer(inputBuffer: DecoderInputBuffer): Boolean { input.clear(); inputBuffer.data = input; return true }
        override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) {}
        override fun signalEndOfInputStream() {}
        override fun getInputFormat() = format.buildUpon().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        override fun getOutputFormat(): Format? = null
        override fun getOutputBuffer(): ByteBuffer? = null
        override fun getOutputBufferInfo(): BufferInfo? = null
        override fun releaseOutputBuffer(render: Boolean) {}
        override fun releaseOutputBuffer(renderPresentationTimeUs: Long) {}
        override fun isEnded() = false
        override fun release() {}
    }

    private class Encoders : Codec.EncoderFactory {
        override fun createForAudioEncoding(format: Format, logSessionId: LogSessionId?): Codec = SinkEncoder(format)
        override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec = throw UnsupportedOperationException()
    }

    private class NoMuxer : Muxer.Factory {
        override fun create(path: String): Muxer = object : Muxer {
            override fun addTrack(format: Format) = 0
            override fun writeSampleData(trackId: Int, byteBuffer: ByteBuffer, bufferInfo: androidx.media3.muxer.BufferInfo) {}
            override fun addMetadataEntry(metadataEntry: Metadata.Entry) {}
            override fun close() {}
        }
        override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> =
            if (trackType == C.TRACK_TYPE_AUDIO) ImmutableList.of(MimeTypes.AUDIO_AAC) else ImmutableList.of()
    }

    private class Run(val late: Late, val errors: List<ExportException>, val completed: Boolean) {
        val seen get() = "stage: ${late.stage}; errors: ${errors.map { "${it.errorCodeName}: ${it.cause}" }}; thrown: ${late.thrown}"
    }

    /** An export of one PCM source through [Loader]; ended by [first], or else cancelled once the loader waits. */
    private fun export(first: ExportException?): Run {
        val late = Late()
        val errors = mutableListOf<ExportException>()
        var completed = false
        val transformer = Transformer.Builder(RuntimeEnvironment.getApplication())
            .setAssetLoaderFactory(object : AssetLoader.Factory {
                override fun createAssetLoader(editedMediaItem: EditedMediaItem, looper: Looper, listener: AssetLoader.Listener, compositionSettings: AssetLoader.CompositionSettings): AssetLoader =
                    Loader(listener, first, late)
            })
            .setEncoderFactory(Encoders())
            .setMuxerFactory(NoMuxer())
            .setMaxDelayBetweenMuxerSamplesMs(C.TIME_UNSET)  // the sink encoder writes nothing: no muxer watchdog
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) { completed = true }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) { errors += exportException }
            })
            .build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri("file:///klipp-test/source.m4a")).build()
        val out = File.createTempFile("shutdown", ".mp4").apply { deleteOnExit() }
        transformer.start(Composition.Builder(EditedMediaItemSequence.withAudioFrom(listOf(item))).build(), out.path)

        val main = shadowOf(Looper.getMainLooper())
        val until = System.currentTimeMillis() + 15_000
        // Transformer's own thread drains its exporters every 10 ms of the (Robolectric) clock: the clock moves on here
        fun step() { main.idleFor(Duration.ofMillis(10)); Thread.sleep(2) }
        if (first == null) {
            while (late.stage != "waiting to be released" && late.done.count > 0 && System.currentTimeMillis() < until) step()
            transformer.cancel()                            // blocks until Transformer has released everything
        }
        while ((first != null && errors.isEmpty() || late.done.count > 0) && System.currentTimeMillis() < until) step()
        repeat(50) { step() }                               // anything posted by the late error would land here
        return Run(late, errors, completed)
    }

    private fun assertLateInputRefused(r: Run) {
        assertTrue("the loader's thread didn't finish – ${r.seen}", r.late.done.count == 0L)
        assertEquals("the loader's thread stopped early – ${r.seen}", "done", r.late.stage)
        assertNull("a late call after the shutdown threw on the loader's thread – ${r.seen}", r.late.thrown)
        assertEquals("the buffer filled before the end was queued after the shutdown", false, r.late.queuedAfterEnd)
        assertNull("an input buffer was handed out after the shutdown", r.late.bufferAfterEnd)
        assertFalse(r.completed)
    }

    @Test fun theFirstErrorIsReportedAndLateInputAfterTheShutdownIsRefused() {
        val r = export(ExportException.createForAssetLoader(IOException("injected source failure"), ExportException.ERROR_CODE_IO_UNSPECIFIED))
        assertLateInputRefused(r)
        assertEquals("one error reported – ${r.seen}", 1, r.errors.size)
        assertEquals(ExportException.ERROR_CODE_IO_UNSPECIFIED, r.errors[0].errorCode)
        assertEquals("injected source failure", r.errors[0].cause?.message)
    }

    @Test fun lateInputAfterACancelIsRefusedAndNothingIsReported() {
        val r = export(first = null)
        assertLateInputRefused(r)
        assertEquals("nothing reported after a cancel – ${r.seen}", 0, r.errors.size)
    }
}
