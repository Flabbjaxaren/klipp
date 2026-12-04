package se.gendut.klipp.engine

import java.io.OutputStream

/**
 * Decoded 16-bit PCM blocks written where their times put them, frame 0 at the output's start: the one rule of a
 * stream's stand-in ([AudioStreams.PcmPlacer], frame 0 at the file's 0) and of a decoded range
 * ([Reversals.RangePlacer], frame 0 at the range's start).
 * - The first block that reaches past frame 0 is placed strictly at its own frame (within one frame, the times'
 *   rounding): its frames before 0 are cut (decoder priming, the part before a range) and a later start is silence
 *   first (a stream that starts late keeps its leading silence).
 * - Once a block is written, one within [SLACK_US] of the end of what is written follows straight on: container times
 *   are often whole milliseconds (a 21.33 ms block stamped 0, 21000, 43000 …) or a little off, and a one-frame
 *   tolerance padded or cut nearly every block of such a stream, which crackled all through. The first block gets no
 *   slack: there is nothing to follow, and it would move that block onto frame 0 – keeping up to 5 ms from before it,
 *   or dropping a real leading silence.
 * - A block further after the end is silence first (a real gap, however long); one further before it has the frames
 *   already written cut (an overlap; a repeated block lies further back and is dropped).
 */
internal abstract class PcmBlocks(private val sink: OutputStream) {
    companion object {
        /** How far (µs) a block's time may be off the end of what is written and still count as following on. */
        internal const val SLACK_US = 5_000L
    }

    /** Sample frames written so far. */
    var written = 0L
        private set

    /** Whether a block has been written at its own time: from then on, a block a little off the end follows on. */
    private var following = false

    private val zeros = ByteArray(1 shl 16)

    /**
     * Where a block of [n] frames whose own first frame is [own] (at [rate]) goes: the frame it is written at (never
     * before the end of what is written) and how many of its first frames are cut. Null when nothing of it is left.
     */
    protected fun place(own: Long, n: Long, rate: Int): LongArray? {
        val slack = if (following) maxOf(1L, rate * SLACK_US / 1_000_000L) else 1L
        val at = if (Math.abs(own - written) <= slack) written else own
        val skip = maxOf(0L, written - at)
        if (skip >= n) return null
        return longArrayOf(maxOf(at, written), skip)
    }

    /** Silence up to frame [at] (≥ [written]), then [k] frames of [pcm] from its frame [from]. */
    protected fun write(at: Long, pcm: ByteArray, from: Long, k: Long, frameBytes: Int) {
        silence(at - written, frameBytes)
        sink.write(pcm, (from * frameBytes).toInt(), (k * frameBytes).toInt())
        written += k
        following = true
    }

    /** [frames] frames of silence, from a reused buffer (a gap may be hours long). */
    protected fun silence(frames: Long, frameBytes: Int) {
        var left = frames * frameBytes
        while (left > 0) {
            val k = minOf(left, zeros.size.toLong()).toInt()
            sink.write(zeros, 0, k)
            left -= k
        }
        written += frames
    }
}
