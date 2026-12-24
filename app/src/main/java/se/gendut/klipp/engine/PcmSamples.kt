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

    /** Raw PCM as an extractor gives it: Android's [encoding] and the bytes' [order]. */
    data class Raw(val encoding: Int, val order: java.nio.ByteOrder) {
        val bytes: Int get() = bytesPer(encoding)!!
    }

    /** Media3's own key for its PCM encoding (big-endian ones have no Android value). */
    const val KEY_EXO_PCM_ENCODING = "exo-pcm-encoding-int"

    /**
     * How an uncompressed (audio/raw) track's samples are stored, from its extractor's format: Media3's own encoding when
     * given (also big-endian), else KEY_PCM_ENCODING, else 16-bit; null = one this can't read (never read as another).
     */
    fun rawOf(f: android.media.MediaFormat): Raw? {
        val exo = if (f.containsKey(KEY_EXO_PCM_ENCODING)) f.getInteger(KEY_EXO_PCM_ENCODING) else null
        val enc = exo ?: if (f.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING)) f.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
        return when (enc) {
            // (Media3's C.ENCODING_PCM_16BIT_BIG_ENDIAN, _24BIT_BIG_ENDIAN, _32BIT_BIG_ENDIAN)
            0x10000000 -> Raw(android.media.AudioFormat.ENCODING_PCM_16BIT, java.nio.ByteOrder.BIG_ENDIAN)
            0x50000000 -> Raw(android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED, java.nio.ByteOrder.BIG_ENDIAN)
            0x60000000 -> Raw(android.media.AudioFormat.ENCODING_PCM_32BIT, java.nio.ByteOrder.BIG_ENDIAN)
            else -> if (bytesPer(enc) != null) Raw(enc, java.nio.ByteOrder.LITTLE_ENDIAN) else null
        }
    }

    /**
     * What the device's decoder gives for an uncompressed track: it passes the bytes through, but may say another
     * encoding than they are in (a OnePlus 7 Pro, Android 11: 24-bit packed in, "16-bit" said out – read as said, a
     * second of 48 kHz became 72000 frames of noise). So the input's encoding counts; the output's only when the decoder
     * really changed the size of what it was given (then it must hold just as many samples). Anything else – a buffer
     * that isn't whole frames, a size that fits neither – is an error, never sound read the wrong way.
     */
    class RawPassthrough(inFormat: android.media.MediaFormat) {
        val raw: Raw = rawOf(inFormat) ?: throw java.io.IOException("PCM encoding ${
            if (inFormat.containsKey(KEY_EXO_PCM_ENCODING)) inFormat.getInteger(KEY_EXO_PCM_ENCODING)
            else if (inFormat.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING)) inFormat.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) else "?"} isn't supported")
        private val sizes = LinkedHashMap<Long, Int>()

        /** A sample of [size] bytes at [timeUs] given to the decoder. */
        fun queued(timeUs: Long, size: Int) {
            sizes[timeUs] = size
            while (sizes.size > 512) sizes.remove(sizes.keys.first())
        }

        /** After a seek or a flush: what was given before is gone. */
        fun reset() = sizes.clear()

        /** How the decoder's buffer of [size] bytes at [timeUs] ([channels] channels) is to be read; [said]: its output format's encoding. */
        fun encodingOf(timeUs: Long, size: Int, channels: Int, said: Int?): Raw {
            val inSize = sizes.remove(timeUs)
            // converted: the decoder said another encoding AND gave exactly the input's samples in it (a buffer the
            // same size as the input's is the input's bytes; one cut in parts is too)
            val ob = said?.let { bytesPer(it) }
            val converted = inSize != null && inSize != size && said != null && said != raw.encoding && ob != null &&
                size % ob == 0 && inSize % raw.bytes == 0 && size / ob == inSize / raw.bytes
            val r = if (converted) Raw(said!!, java.nio.ByteOrder.nativeOrder()) else raw
            val frame = r.bytes * channels.coerceAtLeast(1)
            if (size % frame != 0) throw java.io.IOException("the PCM decoder gave $size bytes, not whole frames of $frame")
            return r
        }
    }

    /** [samples] (−1…1, clamped) as 16-bit little-endian bytes. */
    fun to16(samples: FloatArray): ByteArray {
        val s = ByteArray(samples.size * 2)
        for ((k, f) in samples.withIndex()) { val v = (f.coerceIn(-1f, 1f) * 32767f).toInt(); s[2 * k] = v.toByte(); s[2 * k + 1] = (v shr 8).toByte() }
        return s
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
