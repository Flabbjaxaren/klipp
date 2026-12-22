package se.gendut.klipp.engine

import androidx.annotation.Keep
import java.io.RandomAccessFile
import java.nio.ByteBuffer

@Keep
internal object Lame {
    val available by lazy {
        runCatching {
            System.loadLibrary("klipp_lame")
            val handle = initEncoder(48000, 2, 192)
            if (handle != 0L) release(handle)
            handle != 0L
        }.getOrDefault(false)
    }

    external fun initEncoder(rate: Int, channels: Int, kbps: Int): Long
    external fun encode(handle: Long, pcm: FloatArray, frames: Int, out: ByteArray): Int
    external fun flush(handle: Long, out: ByteArray): Int
    external fun info(handle: Long, out: ByteArray): Int
    external fun release(handle: Long)
}

// ID3v2.3 TIT2, UTF-16 with BOM. Frame size is big endian, tag size is synchsafe.
internal fun id3Title(title: String): ByteArray {
    val text = title.toByteArray(Charsets.UTF_16)
    val size = 11 + text.size
    return ByteBuffer.allocate(10 + size).apply {
        put("ID3".toByteArray()).put(3).put(0).put(0)
        for (shift in 21 downTo 0 step 7) put(((size shr shift) and 127).toByte())
        put("TIT2".toByteArray()).putInt(text.size + 1).putShort(0).put(1).put(text)
    }.array()
}

internal class LameSink(val file: RandomAccessFile, spec: SoundOutput, title: String) : SoundSink {
    private val out = ByteArray(16384) // >= 1.25 * BLOCK + 7200
    private val start = id3Title(title).also { file.write(it) }.size.toLong()
    private val handle = Lame.initEncoder(spec.rate, spec.channels, spec.kbps).also { check(it != 0L) }

    override fun write(samples: FloatArray, frames: Int) {
        val n = Lame.encode(handle, samples, frames, out)
        check(n in 0..out.size)
        file.write(out, 0, n)
    }

    override fun finish() {
        val n = Lame.flush(handle, out)
        check(n in 0..out.size)
        file.write(out, 0, n)
        val length = Lame.info(handle, out)
        check(length in 1..out.size && start + length < file.length())
        // Replace the reserved first MPEG frame in place, preserving the external ID3.
        file.seek(start)
        file.write(out, 0, length)
    }

    override fun close() = Lame.release(handle)
}
