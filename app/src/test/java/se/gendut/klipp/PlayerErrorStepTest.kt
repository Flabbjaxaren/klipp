package se.gendut.klipp

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.PlayerErrorStep

/** What the main player does about an error: a fresh player, another way to show the picture, or a message. */
class PlayerErrorStepTest {
    private val decoder = PlaybackException.ERROR_CODE_DECODING_FAILED
    private val frame = PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
    private val missing = PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND

    private fun step(code: Int, reloaded: Boolean = false, tone: Boolean = false, lut: Boolean = false) = PlayerErrorStep.of(code, reloaded, tone, lut)

    @Test fun anErrorThatMayPassGetsOneFreshPlayer() {
        for (code in listOf(PlaybackException.ERROR_CODE_TIMEOUT, PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK, PlaybackException.ERROR_CODE_UNSPECIFIED)) {
            assertEquals(PlayerErrorStep.RELOAD, step(code))
            assertEquals(PlayerErrorStep.TELL, step(code, reloaded = true))
        }
    }

    @Test fun aFailedFrameGivesUpNothingBeforeAFreshPlayerIsTried() {
        assertEquals(PlayerErrorStep.RELOAD, step(frame, tone = true, lut = true))
        assertEquals(PlayerErrorStep.OTHER_TONE_MAPPING, step(frame, reloaded = true, tone = true, lut = true))
        assertEquals(PlayerErrorStep.PLAIN_LUT, step(frame, reloaded = true, lut = true))
        assertEquals(PlayerErrorStep.TELL, step(frame, reloaded = true))
    }

    @Test fun aDecoderErrorSwitchesTheToneMappingAndIsThenTold() {
        assertEquals(PlayerErrorStep.OTHER_TONE_MAPPING, step(decoder, tone = true))
        assertEquals(PlayerErrorStep.TELL_DECODER, step(decoder))
        // the shader has nothing to do with it
        assertEquals(PlayerErrorStep.TELL_DECODER, step(decoder, lut = true))
    }

    @Test fun everyDecoderErrorIsToldAsOne() {
        for (code in listOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES))
            assertEquals(PlayerErrorStep.TELL_DECODER, step(code))
    }

    @Test fun aMissingFileChangesNothingAboutThePicture() {
        assertEquals(PlayerErrorStep.TELL, step(missing, tone = true, lut = true))
    }
}
