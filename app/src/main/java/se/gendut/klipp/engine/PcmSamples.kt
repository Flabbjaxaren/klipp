package se.gendut.klipp.engine

import java.nio.ByteBuffer

/**
 * A decoder's or a file's PCM in any of Android's integer and float encodings as float samples (−1…1). The continuous
 * mix's source, speech and beat analysis (F103) and the DNG import's WAV (F117) read through it: they used to read every
 * integer encoding as 16-bit, so a 24- or 32-bit decoder output or WAV was noise.
 */
internal object PcmSamples {
    /** The bytes one sample takes in [encoding]; null = an encoding this doesn't read. */
    fun bytesPer(encoding: Int): Int? = when (encoding) {
        android.media.AudioFormat.ENCODING_PCM_8BIT -> 1
        android.media.AudioFormat.ENCODING_PCM_16BIT -> 2
        android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        android.media.AudioFormat.ENCODING_PCM_32BIT, android.media.AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> null
    }

    /** [size] bytes of [b] (from its position, in its byte order) in [encoding] as float samples. */
    fun floats(b: ByteBuffer, size: Int, encoding: Int): FloatArray {
        val p = b.position()
        return when (encoding) {
            android.media.AudioFormat.ENCODING_PCM_FLOAT -> FloatArray(size / 4).also { b.asFloatBuffer().get(it) }
            android.media.AudioFormat.ENCODING_PCM_16BIT -> FloatArray(size / 2).also { val sh = b.asShortBuffer(); for (k in it.indices) it[k] = sh.get(k) / 32768f }
            android.media.AudioFormat.ENCODING_PCM_8BIT -> FloatArray(size).also { for (k in it.indices) it[k] = ((b.get(p + k).toInt() and 0xff) - 128) / 128f }
            android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> FloatArray(size / 3).also {
                val little = b.order() == java.nio.ByteOrder.LITTLE_ENDIAN
                for (k in it.indices) {
                    val lo = if (little) p + 3 * k else p + 3 * k + 2
                    val hi = if (little) p + 3 * k + 2 else p + 3 * k
                    val v = (b.get(lo).toInt() and 0xff) or ((b.get(p + 3 * k + 1).toInt() and 0xff) shl 8) or (b.get(hi).toInt() shl 16)
                    it[k] = v / 8_388_608f
                }
            }
            android.media.AudioFormat.ENCODING_PCM_32BIT -> FloatArray(size / 4).also { val ib = b.asIntBuffer(); for (k in it.indices) it[k] = ib.get(k) / 2_147_483_648f }
            else -> throw java.io.IOException("PCM encoding $encoding isn't supported")
        }
    }

    /**
     * Interleaved [samples] of [channels] channels as one value per frame: the mean of channels [picks] (empty: all of
     * them; a pick past the last channel reads the last – as the player's channel picker does).
     */
    fun mono(samples: FloatArray, channels: Int, picks: List<Int> = emptyList(), layout: ChannelLayout? = null): FloatArray {
        val ch = channels.coerceAtLeast(1)
        val use = if (picks.isEmpty()) (0 until ch).toList() else picks.map { it.coerceIn(0, ch - 1) }
        // a stream of more than two channels: the mean of its stereo fold, by where its channels play – the centre's
        // dialogue counts, the LFE doesn't (the same rule as playback and export: F15); else the plain mean
        val lay = layout?.takeIf { use.size > 2 && it.count == use.size }
        if (lay != null) {
            val w = FloatArray(use.size) { k -> val (l, r) = Downmix.gains(lay, k); 0.5f * (l + r) }
            return FloatArray(samples.size / ch) { f -> var s = 0f; for ((k, c) in use.withIndex()) s += samples[f * ch + c] * w[k]; s }
        }
        return FloatArray(samples.size / ch) { f -> var s = 0f; for (c in use) s += samples[f * ch + c]; s / use.size }
    }
}
