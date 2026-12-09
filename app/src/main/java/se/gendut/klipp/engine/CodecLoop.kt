package se.gendut.klipp.engine

import android.media.MediaCodec

/**
 * A codec run to its end of stream, its buffers handled by the caller (the RAW develop's sound: the AAC encoder in
 * [McrawConvert], the DNG folder's sound file decoder in [DngSeq]). [dequeueIn] / [dequeueOut]: the codec's
 * dequeueInputBuffer / dequeueOutputBuffer with their timeouts; [input] fills and queues the input buffer it is given
 * (true once the end of stream is queued); [output] takes and releases the output buffer it is given (true at the end
 * of stream); [onFormat]: the output format came.
 *
 * A codec that stops answering – [MAX_IDLE] rounds in a row with no input buffer taken and nothing given back, a few
 * seconds at the 10 ms timeouts – ends the run with an error, and so does [cancelled]. The loops waited for good: a
 * stalled sound encoder held the whole develop, which then waited on the sound thread without a limit (A15-F19).
 */
internal object CodecLoop {
    const val MAX_IDLE = 500

    fun run(
        dequeueIn: () -> Int, input: (Int) -> Boolean,
        dequeueOut: () -> Int, output: (Int) -> Boolean,
        onFormat: () -> Unit = {},
        cancelled: () -> Boolean = { false },
    ) {
        var inputDone = false
        var idle = 0
        while (true) {
            if (cancelled()) error("stopped")
            var moved = false
            if (!inputDone) {
                val ii = dequeueIn()
                if (ii >= 0) { inputDone = input(ii); moved = true }
            }
            val oi = dequeueOut()
            when {
                oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { onFormat(); moved = true }
                oi >= 0 -> { if (output(oi)) return; moved = true }
                // (the output buffers changed, older phones: no buffer, but the codec answered)
                oi != MediaCodec.INFO_TRY_AGAIN_LATER -> moved = true
            }
            idle = if (moved) 0 else idle + 1
            if (idle >= MAX_IDLE) error("the codec gave nothing back for $MAX_IDLE tries")
        }
    }

    /**
     * A codec's end: [stop], then [release] whatever [stop] did. A codec in its error state (or one whose stop() an
     * interrupted loop never reached) throws from stop(): the sound's encoder was then never released (A15-F19).
     */
    fun close(stop: () -> Unit, release: () -> Unit) {
        runCatching(stop)
        runCatching(release)
    }

    /** [close] for [codec] (none: nothing). */
    fun close(codec: MediaCodec?) {
        if (codec != null) close(codec::stop, codec::release)
    }
}
