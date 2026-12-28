package se.gendut.klipp.engine

import android.media.MediaCodec
import androidx.media3.common.PlaybackException

/**
 * Whether a player's error is the phone taking its codec back (F0928, S21 Ultra: "Released by resource manager", then
 * 0xffffffe0 from the codec and a failed start of the next one). The file is fine: what helps is that others let go of
 * their codecs ([BackgroundWork.codecLost]) and a new try a moment later. Main thread only.
 */
internal object CodecLoss {
    /** ERROR_INSUFFICIENT_RESOURCE, ERROR_RECLAIMED, and the native DEAD_OBJECT (0xffffffe0) and NO_MEMORY. */
    private val CODES = setOf(1100, 1101, -32, -12)
    /** A decoder that can't start this soon after a loss has the same cause, whatever it says. */
    private const val NEAR_MS = 5_000L
    private var lastAt: Long? = null

    fun errorsOf(e: Throwable): List<Int> =
        generateSequence(e) { it.cause }.take(10).filterIsInstance<MediaCodec.CodecException>().map { it.errorCode }.toList()

    /** The phone had no codec to spare, or took it back: says nothing about the file. (Keeps no state: any thread.) */
    fun busy(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(10).any { it is MediaCodec.CodecException && (it.errorCode in CODES || it.isTransient) }

    fun seen(code: Int, errors: List<Int>, nowMs: Long): Boolean {
        if (code == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED || errors.any { it in CODES }) {
            lastAt = nowMs
            return true
        }
        // (doesn't move [lastAt]: starts that go on failing are told in the end)
        return code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED && lastAt?.let { nowMs - it in 0 until NEAR_MS } == true
    }

    /** Two tries, the second after a longer wait; then the error is told. */
    class Retry {
        private var used = 0
        fun reset() { used = 0 }
        /** How long to wait before the next try (ms); null: none left. */
        fun next(): Long? = DELAYS.getOrNull(used)?.also { used++ }
    }

    // (well under the two seconds – one at 120 Hz – an idle player is waited for, see PlaybackSync)
    private val DELAYS = listOf(250L, 700L)
}
