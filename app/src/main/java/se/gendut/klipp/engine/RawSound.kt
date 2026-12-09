package se.gendut.klipp.engine

/**
 * A RAW recording's sound blocks (RRAW's AUDI records, MotionCam's audio chunks) put where their times say, frame 0 at
 * the first block – by the rule a decoded stream follows ([PcmBlocks]): a block within [PcmBlocks.SLACK_US] of the end
 * of what is placed follows straight on (a recorder's times are a few ms off now and then: no gap, no cut for that); one
 * further after it leaves silence (a block the recorder dropped); one further before it has the frames already placed
 * cut (an overlap; a repeated block is dropped). The blocks were joined end to end with only the first one's time, so
 * after a dropped block the sound ran early for the rest of the take (A15-F18).
 *
 * A block more than [JUMP_S] off the end is taken for a clock that jumped, not for sound lost, and follows straight on;
 * blocks without times (an older MotionCam file: -1) are joined as they come.
 */
internal object RawSound {
    private const val JUMP_S = 10L

    /**
     * [pcm]: the blocks' samples one after the other (16-bit, [channels] interleaved); [blocks]: per block its time
     * (ns, the frames' clock) and its sample count (all channels), in pairs. The sound, frame 0 at the first block.
     */
    fun place(pcm: ShortArray, blocks: LongArray, rate: Int, channels: Int): ShortArray {
        val nb = blocks.size / 2
        if (nb < 2 || rate <= 0 || channels <= 0 || (0 until nb).any { blocks[2 * it] < 0 }) return pcm
        val t0 = blocks[0]
        val slack = maxOf(1L, rate * PcmBlocks.SLACK_US / 1_000_000L)
        val jump = rate * JUMP_S
        // per block: the frame it goes to (-1: dropped), how many of its first frames are cut, its frames
        val at = LongArray(nb)
        val skip = LongArray(nb)
        val len = LongArray(nb) { blocks[2 * it + 1] / channels }
        var written = 0L
        var moved = false
        for (k in 0 until nb) {
            val dt = blocks[2 * k] - t0
            // (a nonsense time, days away, is a jump too – and is not multiplied up past a Long)
            val own = if (Math.abs(dt) > 86_400_000_000_000L) Long.MIN_VALUE else Math.floorDiv(dt * rate, 1_000_000_000L)
            val d = own - written
            val a = if (k == 0 || own == Long.MIN_VALUE || Math.abs(d) <= slack || Math.abs(d) > jump) written else own
            // (an overlap: its frames before the end are cut, the rest goes on at the end)
            val s = maxOf(0L, written - a)
            if (s >= len[k]) { at[k] = -1; moved = true; continue }
            at[k] = maxOf(a, written); skip[k] = s
            if (a != written || blocks[2 * k + 1] % channels != 0L) moved = true
            written = at[k] + len[k] - s
        }
        if (!moved) return pcm
        if (written * channels > Int.MAX_VALUE) error("RAW sound too long")
        val out = ShortArray((written * channels).toInt())
        var src = 0L
        for (k in 0 until nb) {
            val from = src + skip[k] * channels
            val n = minOf((len[k] - skip[k]) * channels, pcm.size - from)
            if (at[k] >= 0 && n > 0) System.arraycopy(pcm, from.toInt(), out, (at[k] * channels).toInt(), n.toInt())
            src += blocks[2 * k + 1]
        }
        return out
    }
}
