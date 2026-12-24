package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioStreams

/**
 * The export's message for sound the phone can't read at all (an MPEG-1 .mpg: neither reader opens it) says so and what
 * helps – muting the clip's sound or exporting without sound – not "free up space": the files were fine, the phone
 * just doesn't read them. A reading that failed for another reason (an I/O error, said in brackets) keeps "check the
 * file, then export again".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnreadableSoundMessageTest {
    private val unreadable get() = Str.t(R.string.audio_timing_unreadable)

    @Test fun soundThePhoneCantReadSaysWhatHelps() {
        val e = AudioStreams.MissingStreamsException(listOf(Triple("a.mpg", -1, unreadable), Triple("b.mpg", -1, unreadable)))
        assertEquals(Str.t(R.string.audio_unreadable_export, "a.mpg, b.mpg"), e.message)
    }

    @Test fun aFailedReadingStillSaysTryAgain() {
        val why = "$unreadable (I/O error)"
        val e = AudioStreams.MissingStreamsException(listOf(Triple("a.mp4", -1, why)))
        assertEquals(Str.t(R.string.audio_streams_missing, Str.t(R.string.audio_timing_unchecked_item, "a.mp4", why)), e.message)
    }

    @Test fun aMissingStandInStillSaysTryAgain() {
        val e = AudioStreams.MissingStreamsException(listOf(Triple("a.mp4", -1, unreadable), Triple("c.mov", 1, "no room")))
        assertEquals(true, e.message!!.startsWith(Str.t(R.string.audio_streams_missing, "").substringBefore("–").trim()))
    }

    /** A sound track the phone can't read: freeing space isn't advised, as it is when the space ran out. */
    @Test fun aSoundTrackThePhoneCantReadIsNotAboutSpace() {
        val read = AudioStreams.whyNot(AudioStreams.NoStream("the file has no audio stream 2"))
        assertEquals(Str.t(R.string.audio_stream_unreadable), read)
        val item = Str.t(R.string.audio_stream_missing_item, 2, "c.mov", read)
        assertEquals(Str.t(R.string.audio_streams_missing_read, item), AudioStreams.MissingStreamsException(listOf(Triple("c.mov", 1, read))).message)
        val full = AudioStreams.whyNot(java.io.IOException("write failed", Exception("ENOSPC (No space left on device)")))
        assertEquals(Str.t(R.string.audio_standin_full), full)
        assertEquals(Str.t(R.string.audio_streams_missing, Str.t(R.string.audio_stream_missing_item, 2, "c.mov", full)),
            AudioStreams.MissingStreamsException(listOf(Triple("c.mov", 1, full))).message)
    }
}
