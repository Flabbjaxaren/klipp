package se.gendut.klipp.engine

import androidx.media3.common.PlaybackException

/**
 * What the main player does about an error, once a codec the phone took back ([CodecLoss]) and one that stopped halfway
 * ([CodecRetry]) are ruled out. A fallback is only for an error it can fix: a missing file or a read error must not turn
 * off HDR or the LUT.
 */
internal enum class PlayerErrorStep {
    /** A fresh player, once. */
    RELOAD,
    /** The other tone mapping (OpenGL ↔ the decoder). */
    OTHER_TONE_MAPPING,
    /** Media3's trilinear LUT instead of the tetrahedral shader. */
    PLAIN_LUT,
    TELL_DECODER,
    TELL;

    companion object {
        private val DECODER = setOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        )

        /**
         * Errors that can come from a race and be gone with a fresh player: an internal player (the previous
         * composition's) that did not release its decoder/surface in time – common with heavy files (4K 10-bit, APV, the
         * node cache) or a busy decoder; a failed runtime check in CompositionPlayer's renderers or audio graph; any other
         * exception thrown inside the player (UNSPECIFIED, seen while scrubbing); and a frame reaching an effect released
         * by a rebuild (vivo, paused seeks around a pre-rendered push). The last one before its fallbacks, as those give up
         * the LUT shader or the tone mapping for good.
         */
        private val PASSING = setOf(
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            PlaybackException.ERROR_CODE_UNSPECIFIED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
        )

        /**
         * [reloaded]: [RELOAD] is used up (until playback has been stable). [canSwitchToneMapping]: HDR is tone mapped and
         * the other way hasn't been tried. [lutShader]: the picture goes through the tetrahedral shader.
         */
        fun of(code: Int, reloaded: Boolean, canSwitchToneMapping: Boolean, lutShader: Boolean): PlayerErrorStep {
            val decoder = code in DECODER
            val frame = code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
            return when {
                code in PASSING && !reloaded -> RELOAD
                canSwitchToneMapping && (decoder || frame) -> OTHER_TONE_MAPPING
                lutShader && frame -> PLAIN_LUT
                decoder -> TELL_DECODER
                else -> TELL
            }
        }
    }
}
