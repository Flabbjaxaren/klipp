package se.gendut.klipp.engine

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder

/**
 * The player's extractors (Media3's default set) for reading a file outside the player, with MediaExtractorCompat: an
 * extractor that has found the end of the file keeps saying so until it is sought.
 *
 * MediaExtractorCompat asks its extractor for more after the end, on every advance, and Media3's FLAC extractor gives
 * its last frame once more on each such call: a FLAC file never ended. The player's timing check read on until it ran
 * out of memory (a 512 MB array after a minute) and the file's sound counted as unreadable – the export refused it.
 * The player itself stops at the end and never saw it.
 */
@OptIn(UnstableApi::class)
object PlayerExtractors {
    fun factory(): ExtractorsFactory {
        val all = DefaultExtractorsFactory()
        return object : ExtractorsFactory {
            override fun createExtractors(): Array<Extractor> = all.createExtractors().map { EndOnce(it) }.toTypedArray()
            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                all.createExtractors(uri, responseHeaders).map { EndOnce(it) }.toTypedArray()
        }
    }

    /** [inner], whose end stays the end until a seek. */
    internal class EndOnce(private val inner: Extractor) : Extractor {
        private var ended = false
        override fun sniff(input: ExtractorInput): Boolean = inner.sniff(input)
        override fun getSniffFailureDetails() = inner.sniffFailureDetails
        override fun init(output: ExtractorOutput) = inner.init(output)
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            if (ended) return Extractor.RESULT_END_OF_INPUT
            return inner.read(input, seekPosition).also { if (it == Extractor.RESULT_END_OF_INPUT) ended = true }
        }
        override fun seek(position: Long, timeUs: Long) { ended = false; inner.seek(position, timeUs) }
        override fun release() = inner.release()
        override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation
    }
}
