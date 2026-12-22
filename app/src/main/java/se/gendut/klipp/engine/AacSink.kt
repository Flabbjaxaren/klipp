package se.gendut.klipp.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** One AAC-LC access unit per output buffer. Keep sample counts in frames until the codec boundary. */
internal class AacSink(
    val file: RandomAccessFile, val spec: SoundOutput, val frames: Long, val title: String, val cancel: () -> Unit
) : SoundSink {
    private val info = MediaCodec.BufferInfo()
    private var submitted = 0L
    private var config: ByteArray? = null
    private var delay: Int? = null
    private var sizes = IntArray(4096)
    private var count = 0
    private var eos = false
    private val start = file.run {
        write(box("ftyp") { ascii("M4A "); writeInt(0); ascii("M4A isommp42") })
        writeInt(0)
        writeBytes("mdat")
        filePointer.toInt()
    }
    private val encoderName = checkNotNull(spec.aacEncoder())
    private val codec = MediaCodec.createByCodecName(encoderName).also { encoder ->
        try {
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, spec.rate, spec.channels)
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            f.setInteger(MediaFormat.KEY_BIT_RATE, spec.kbps * 1000)
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
        } catch (e: Throwable) {
            encoder.release()
            throw e
        }
    }

    private fun drain(wait: Long): Boolean {
        cancel()
        val i = codec.dequeueOutputBuffer(info, wait)
        if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val f = codec.outputFormat
            check(f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == spec.channels && f.getInteger(MediaFormat.KEY_SAMPLE_RATE) == spec.rate)
            val csd = checkNotNull(f.getByteBuffer("csd-0"))
            config = ByteArray(csd.remaining()).also { csd.get(it) }
            if (f.containsKey(MediaFormat.KEY_ENCODER_DELAY)) delay = f.getInteger(MediaFormat.KEY_ENCODER_DELAY).takeIf { it > 0 }
            return true
        }
        if (i < 0) return false
        try {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val buf = checkNotNull(codec.getOutputBuffer(i))
                buf.limit(info.offset + info.size).position(info.offset)
                while (buf.hasRemaining()) check(file.channel.write(buf) > 0)
                if (count == 0 && info.presentationTimeUs < 0)
                    delay = (-info.presentationTimeUs * spec.rate / 1e6).roundToInt()
                if (count == sizes.size) sizes = sizes.copyOf(count * 2)
                sizes[count++] = info.size
            }
            eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        } finally { codec.releaseOutputBuffer(i, false) }
        return true
    }

    private fun input(): Int {
        val deadline = SystemClock.elapsedRealtime() + 30000
        while (true) {
            while (drain(0)) check(!eos)
            val i = codec.dequeueInputBuffer(10000)
            if (i >= 0) return i
            check(SystemClock.elapsedRealtime() < deadline) { "AAC: $encoderName takes no more sound" }
        }
    }

    override fun write(samples: FloatArray, frames: Int) {
        var offset = 0
        while (offset < frames) {
            val i = input()
            val b = checkNotNull(codec.getInputBuffer(i)).order(ByteOrder.nativeOrder())
            val n = minOf(frames - offset, b.remaining() / (2 * spec.channels))
            check(n > 0)
            repeat(n * spec.channels) {
                b.putShort((samples[offset * spec.channels + it] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
            }
            codec.queueInputBuffer(i, 0, b.position(), submitted * 1000000 / spec.rate, 0)
            submitted += n
            offset += n
        }
    }

    override fun finish() {
        check(submitted == frames)
        // Some codecs end after the last input block without flushing their lookahead (Android 12's own among them): silence
        // enough for the longest delay and the frame it ends in. What isn't needed is left out below.
        write(FloatArray(4096 * spec.channels), 4096)
        codec.queueInputBuffer(input(), 0, 0, submitted * 1000000 / spec.rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var last = SystemClock.elapsedRealtime()
        while (!eos) {
            if (drain(10000)) last = SystemClock.elapsedRealtime()
            check(SystemClock.elapsedRealtime() - last < 30000) { "AAC: $encoderName stopped answering" }
        }
        // Android's own encoder doesn't say its delay: 2048 samples, measured – an exported file against its source sample
        // by sample. (1600, its lookahead alone, had the sound 448 samples late.)
        val priming = delay ?: when (encoderName) {
            "c2.android.aac.encoder", "OMX.google.aac.encoder" -> 2048
            else -> 1024
        }
        val needed = Math.toIntExact((frames + priming + 1023) / 1024)
        check(count >= needed) { "AAC: $count of $needed frames from $encoderName" }
        var end = file.filePointer
        while (count > needed) end -= sizes[--count]
        file.setLength(end)
        check(end < 0xffffffffL)
        file.seek(start - 8L)
        file.writeInt((end - start + 8).toInt())
        file.seek(end)
        file.write(audioMovie(spec, frames, priming, checkNotNull(config), sizes.copyOf(count), start, title))
    }

    override fun close() = codec.release()
}

// Single contiguous chunk. MediaMuxer does not expose a sample-accurate edit list.
// Both movie and media timescales equal the sample rate, including the final partial AAC frame.
private fun DataOutputStream.ascii(s: String) = writeBytes(s)
private fun box(type: String, body: DataOutputStream.() -> Unit): ByteArray {
    val data = ByteArrayOutputStream()
    val out = DataOutputStream(data)
    out.writeInt(0)
    out.ascii(type)
    out.body()
    return data.toByteArray().also { java.nio.ByteBuffer.wrap(it).putInt(it.size) }
}

internal fun audioMovie(s: SoundOutput, frames: Long, delay: Int, config: ByteArray, sizes: IntArray,
                        offset: Int, title: String): ByteArray {
    fun DataOutputStream.ints(vararg values: Int) = values.forEach { writeInt(it) }
    fun DataOutputStream.matrix() = ints(65536, 0, 0, 0, 65536, 0, 0, 0, 1 shl 30)
    fun DataOutputStream.handler(type: String) = write(box("hdlr") {
        ints(0, 0); ascii(type); ints(0, 0, 0); writeByte(0)
    })
    val duration = Math.toIntExact(frames)
    require(config.size in 2..100)
    return box("moov") {
        write(box("mvhd") {
            ints(0, 0, 0, s.rate, duration, 65536, 0x01000000, 0, 0)
            matrix(); ints(0, 0, 0, 0, 0, 0, 2)
        })
        write(box("trak") {
            write(box("tkhd") {
                ints(7, 0, 0, 1, 0, duration, 0, 0, 0, 0x01000000)
                matrix(); ints(0, 0)
            })
            write(box("edts") {
                write(box("elst") { ints(0, 1, duration, delay, 65536) })
            })
            write(box("mdia") {
                write(box("mdhd") { ints(0, 0, 0, s.rate, sizes.size * 1024, 0x55c40000) })
                handler("soun")
                write(box("minf") {
                    write(box("smhd") { ints(0, 0) })
                    write(box("dinf") {
                        write(box("dref") { ints(0, 1); write(box("url ") { writeInt(1) }) })
                    })
                    write(box("stbl") {
                        write(box("stsd") {
                            ints(0, 1)
                            write(box("mp4a") {
                                ints(0, 1, 0, 0, (s.channels shl 16) or 16, 0, if (s.rate <= 65535) s.rate shl 16 else 0)
                                write(box("esds") {
                                    writeInt(0)
                                    writeByte(3); writeByte(23 + config.size); writeShort(1); writeByte(0)
                                    writeByte(4); writeByte(15 + config.size); writeByte(0x40); writeByte(0x15)
                                    writeByte(0); writeShort(8192); ints(s.kbps * 1000, s.kbps * 1000)
                                    writeByte(5); writeByte(config.size); write(config)
                                    writeByte(6); writeByte(1); writeByte(2)
                                })
                            })
                        })
                        write(box("stts") { ints(0, 1, sizes.size, 1024) })
                        write(box("stsc") { ints(0, 1, 1, sizes.size, 1) })
                        write(box("stsz") { ints(0, 0, sizes.size); sizes.forEach { writeInt(it) } })
                        write(box("stco") { ints(0, 1, offset) })
                    })
                })
            })
        })
        write(box("udta") {
            write(box("meta") {
                writeInt(0); handler("mdir")
                write(box("ilst") {
                    write(box("©nam") { write(box("data") { ints(1, 0); write(title.toByteArray()) }) })
                })
            })
        })
    }
}
