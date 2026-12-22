package se.gendut.klipp.engine

import android.media.MediaCodecList
import android.media.MediaFormat
import se.gendut.klipp.R
import se.gendut.klipp.Str
import se.gendut.klipp.engine.mix.ContinuousExport
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

enum class SoundFormat(val ext: String, val mime: String) {
    WAV("wav", "audio/wav"), MP3("mp3", "audio/mpeg"), AAC("m4a", "audio/mp4");

    companion object {
        val mp3Rates = listOf(128, 192, 256, 320)
        fun title(name: String): String = name.map { if (it.isISOControl() || it in "/\\:*?\"<>|") '_' else it }
            .joinToString("").trim().trim('.').replace(Regex("(?i)\\.(wav|mp3|m4a|mp4)$"), "")
            .take(80).dropLastWhile { it.isHighSurrogate() }.ifBlank { "Klipp" }
    }
}

internal data class SoundOutput(val format: SoundFormat, val rate: Int, val channels: Int, val kbps: Int) {
    constructor(s: ExportSettings, projectRate: Int, mono: Boolean) : this(
        s.soundFormat, s.sampleRate.takeIf { it > 0 } ?: projectRate,
        if (mono || s.mono) 1 else 2, if (s.soundFormat == SoundFormat.MP3) s.mp3Kbps else s.audioKbps
    )

    fun supported(): Boolean = when (format) {
        SoundFormat.WAV -> rate in 8000..192000
        SoundFormat.MP3 -> rate in listOf(44100, 48000) && kbps in SoundFormat.mp3Rates && Lame.available
        SoundFormat.AAC -> aacEncoder() != null
    }

    fun aacEncoder(): String? = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .sortedBy { when (it.name) { "c2.android.aac.encoder" -> 0; "OMX.google.aac.encoder" -> 1; else -> 2 } }
            .firstOrNull { info ->
                info.isEncoder && info.supportedTypes.contains(MediaFormat.MIMETYPE_AUDIO_AAC) && runCatching {
                    val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_AUDIO_AAC).audioCapabilities!!
                    caps.isSampleRateSupported(rate) && channels <= caps.maxInputChannelCount && caps.bitrateRange.contains(kbps * 1000)
                }.getOrDefault(false)
            }?.name
    }.getOrNull()

    fun wavTooLarge(seconds: Double, projectRate: Int): Boolean {
        if (format != SoundFormat.WAV) return false
        val frames = se.gendut.klipp.engine.mix.SampleClock.frameAt(secToTicks(seconds).coerceAtLeast(0), projectRate)
        return runCatching { waveHeader(rate, channels, outputFrames(frames, projectRate)) }.isFailure
    }

    fun outputFrames(frames: Long, projectRate: Int) =
        Math.addExact(Math.multiplyExact(frames, rate.toLong()), projectRate / 2L) / projectRate

    fun mb(seconds: Double) = seconds * (if (format == SoundFormat.WAV) rate * channels * 3 else kbps * 125) / 1e6
}

internal interface SoundSink : AutoCloseable {
    fun write(samples: FloatArray, frames: Int)
    fun finish()
    override fun close() {}
}

internal object SoundExport {
    const val BLOCK = 4096

    fun encode(mix: ContinuousExport.Mix, out: File, title: String, spec: SoundOutput,
               cancel: () -> Unit, progress: (Int) -> Unit) {
        val source = mix.file ?: error(Str.t(R.string.sound_empty))
        val frames = spec.outputFrames(mix.frames, mix.rate)
        check(frames > 0) { Str.t(R.string.sound_empty) }
        RandomAccessFile(source, "r").use { input ->
            val pcm = MixReader(input, mix, spec)
            RandomAccessFile(out, "rw").use { file ->
                val sink = when (spec.format) {
                    SoundFormat.WAV -> WaveSink(file, spec, frames)
                    SoundFormat.MP3 -> LameSink(file, spec, title)
                    SoundFormat.AAC -> AacSink(file, spec, frames, title, cancel)
                }
                sink.use {
                    val samples = FloatArray(BLOCK * spec.channels)
                    var pos = 0L
                    var shown = -1
                    var audible = false
                    while (pos < frames) {
                        cancel()
                        val n = minOf(frames - pos, BLOCK.toLong()).toInt()
                        pcm.read(samples, pos, n)
                        if (!audible) audible = (0 until n * spec.channels).any { samples[it] != 0f }
                        sink.write(samples, n)
                        pos += n
                        val pc = (pos * 100 / frames).toInt()
                        if (pc != shown) { progress(pc); shown = pc }
                    }
                    check(audible) { Str.t(R.string.sound_empty) }
                    sink.finish()
                }
                file.fd.sync()
            }
        }
    }

    // ContinuousExport owns this fixed 44-byte header. Its long-form fallback uses PCM16.
    // Fractional phases come from absolute frame numbers, so neither block boundaries nor
    // sample-rate changes add delay. Symmetric windowed sinc with zero extension at both ends.
    private class MixReader(val input: RandomAccessFile, val mix: ContinuousExport.Mix, val spec: SoundOutput) {
        val bytes = ((input.length() - 44) / mix.frames).toInt().also { require(it == 4 || it == 8) }
        val radius = if (mix.rate == spec.rate) 0 else 48
        val capacity = ceil(BLOCK.toDouble() * mix.rate / spec.rate).toInt() + 2 * radius + 1
        val buffer = ByteBuffer.allocate(capacity * bytes).order(ByteOrder.LITTLE_ENDIAN)
        val data = FloatArray(capacity * spec.channels)
        val phases = HashMap<Int, FloatArray>()

        private fun kernel(phase: Int): FloatArray {
            val cutoff = min(1.0, spec.rate.toDouble() / mix.rate) * 0.95
            val taps = DoubleArray(radius * 2) {
                val x = it - radius + 1 - phase.toDouble() / spec.rate
                val w = PI * x / radius
                val sinc = if (x == 0.0) cutoff else sin(PI * cutoff * x) / (PI * x)
                sinc * (0.42 + 0.5 * cos(w) + 0.08 * cos(2 * w))
            }
            val sum = taps.sum()
            return FloatArray(taps.size) { (taps[it] / sum).toFloat() }
        }

        fun read(out: FloatArray, pos: Long, n: Int) {
            val start = pos * mix.rate / spec.rate - radius
            val first = maxOf(0L, start)
            val count = (minOf(mix.frames, start + capacity) - first).toInt()
            input.seek(44 + first * bytes)
            buffer.clear()
            input.readFully(buffer.array(), 0, count * bytes)
            val ch = spec.channels
            val dst = if (radius == 0) out else data.also { it.fill(0f) }
            var j = ((first - start) * ch).toInt()
            repeat(if (radius == 0) n else count) {
                val l = if (bytes == 8) buffer.float else buffer.short / 32768f
                val r = if (bytes == 8) buffer.float else buffer.short / 32768f
                check(l.isFinite() && r.isFinite())
                if (ch == 1) dst[j++] = (l + r) * 0.5f
                else { dst[j++] = l; dst[j++] = r }
            }
            if (radius == 0) return
            repeat(n) { i ->
                val time = (pos + i) * mix.rate
                val phase = (time % spec.rate).toInt()
                val taps = phases.getOrPut(phase) { kernel(phase) }
                val offset = ((time / spec.rate - start).toInt() - radius + 1) * ch
                repeat(ch) { c ->
                    var v = 0.0
                    for (k in taps.indices) v += data[offset + k * ch + c] * taps[k]
                    out[i * ch + c] = v.toFloat()
                }
            }
        }
    }
}

internal fun waveHeader(rate: Int, channels: Int, frames: Long): ByteArray {
    val stride = channels * 3
    require(channels in 1..2 && frames in 0..((0xffffffffL - 36) / stride))
    val size = frames * stride
    val riff = 36 + size + size % 2
    require(riff <= 0xffffffffL)
    return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(riff.toInt()).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * stride)
        .putShort(stride.toShort()).putShort(24).put("data".toByteArray()).putInt(size.toInt()).array()
}

private class WaveSink(val file: RandomAccessFile, val spec: SoundOutput, frames: Long) : SoundSink {
    val bytes = ByteArray(SoundExport.BLOCK * spec.channels * 3)
    val size = 44 + frames * spec.channels * 3
    init {
        val header = try { waveHeader(spec.rate, spec.channels, frames) }
        catch (_: IllegalArgumentException) { error(Str.t(R.string.sound_large)) }
        file.write(header)
    }
    override fun write(samples: FloatArray, frames: Int) {
        var j = 0
        repeat(frames * spec.channels) {
            val v = (samples[it] * 8388608f).roundToInt().coerceIn(-8388608, 8388607)
            bytes[j++] = v.toByte()
            bytes[j++] = (v shr 8).toByte()
            bytes[j++] = (v shr 16).toByte()
        }
        file.write(bytes, 0, j)
    }
    override fun finish() {
        check(file.length() == size)
        if (size % 2 != 0L) file.write(0)
    }
}
