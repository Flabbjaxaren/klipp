package androidx.media3.transformer

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

/**
 * The vendored MuxerWrapper leaves QuickTime metadata entries without a value out of what it writes (issue #21's
 * export side): Android's own MP4 reader refuses a whole file with one, and a Blackmagic Camera clip's empty project,
 * title and director fields were copied into the export and proxies of a timeline that began with it – the gallery
 * then showed no length and no picture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KlippMuxerMetadataTest {
    private class Recording : Muxer {
        val entries = ArrayList<Metadata.Entry>()
        override fun addTrack(format: Format) = 0
        override fun writeSampleData(trackId: Int, byteBuffer: ByteBuffer, bufferInfo: BufferInfo) {}
        override fun addMetadataEntry(metadataEntry: Metadata.Entry) { entries += metadataEntry }
        override fun close() {}
    }

    private fun written(vararg entries: Metadata.Entry): List<Metadata.Entry> {
        val muxer = Recording()
        val factory = object : Muxer.Factory {
            override fun create(path: String): Muxer = muxer
            override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> = ImmutableList.of(MimeTypes.AUDIO_AAC)
        }
        val listener = object : MuxerWrapper.Listener {
            override fun onTrackEnded(trackType: Int, format: Format, averageBitrate: Int, sampleCount: Int) {}
            override fun onSampleWrittenOrDropped() {}
            override fun onEnded(approximateDurationMs: Long) {}
            override fun onFileSizeBytesAvailable(fileSizeBytes: Long) {}
            override fun onError(exportException: ExportException) {}
        }
        val wrapper = MuxerWrapper("unused.mp4", factory, listener, MuxerWrapper.MUXER_MODE_DEFAULT, false, null)
        wrapper.setTrackCount(1)
        wrapper.addTrackFormat(
            Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setChannelCount(2).setSampleRate(48_000)
                .setMetadata(Metadata(*entries)).build())
        return muxer.entries
    }

    private fun text(key: String, value: String) = MdtaMetadataEntry(key, value.toByteArray(), MdtaMetadataEntry.TYPE_INDICATOR_STRING)

    @Test fun emptyQuickTimeEntriesAreLeftOutTheRestKept() {
        val model = text("com.apple.quicktime.model", "Apple iPhone 16 Pro 13mm")
        val date = text("com.apple.quicktime.creationdate", "2024-11-05T12:13:38+0200")
        val out = written(model, text("com.apple.quicktime.title", ""), date, text("com.blackmagic-design.camera.director", ""))
        assertEquals(listOf(model, date), out)
    }

    @Test fun nothingEmptyEverythingKept() {
        val a = text("com.apple.quicktime.software", "Blackmagic Cam 2.1.000170")
        val b = text("com.blackmagic-design.camera.iso", "15")
        assertEquals(listOf(a, b), written(a, b))
    }

    @Test fun onlyAnEntryWithoutValueIsEmpty() {
        assertEquals(true, MuxerWrapper.isEmptyMdtaEntry(text("k", "")))
        assertEquals(false, MuxerWrapper.isEmptyMdtaEntry(text("k", " ")))
        assertEquals(false, MuxerWrapper.isEmptyMdtaEntry(MdtaMetadataEntry("k", byteArrayOf(0), MdtaMetadataEntry.TYPE_INDICATOR_INT32)))
    }
}
