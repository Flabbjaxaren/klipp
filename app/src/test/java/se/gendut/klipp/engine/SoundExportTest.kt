package se.gendut.klipp.engine

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.mix.ContinuousExport
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class SoundExportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun gamlaProjektOchRundtur() {
        assertEquals(ExportSettings(), ExportSettings.fromJson(JSONObject()))
        assertEquals(SoundFormat.WAV, ExportSettings.fromJson(JSONObject().put("soundFormat", "?")).soundFormat)
        for (f in SoundFormat.entries) {
            val s = ExportSettings(audio = false, soundOnly = true, soundFormat = f, mp3Kbps = 320, mono = true, sampleRate = 44100)
            assertEquals(s, ExportSettings.fromJson(JSONObject(s.toJson().toString())))
        }
    }

    @Test fun ljudUtanVideokrav() {
        fun plan(sound: Boolean, supported: Boolean) = ExportPlan.resolve(
            ExportSettings(soundOnly = true, audio = false, hdr = true, hlg = true), 0, 0, 0.0, false, false,
            true, PhoneEncoders, hasSound = sound, soundSupported = supported)
        assertEquals(ExportPlan.Kind.NO_SOUND, plan(false, true).errors.single().kind)
        assertEquals(ExportPlan.Kind.SOUND_UNAVAILABLE, plan(true, false).errors.single().kind)
        assertTrue(plan(true, true).ok)
        assertTrue(plan(true, true).effective.audio)
        assertFalse(plan(true, true).hlg)
        assertTrue(SoundOutput(SoundFormat.WAV, 96000, 2, 0).supported())
        assertFalse(SoundOutput(SoundFormat.MP3, 96000, 2, 256).supported())
    }

    @Test fun filnamn() {
        assertEquals("Röst_2", SoundFormat.title(" Röst/2.MP3 "))
        assertEquals("Klipp", SoundFormat.title(".."))
        assertEquals("Sång.m4a", SoundFormat.title("Sång.wav") + "." + SoundFormat.AAC.ext)
        assertEquals("x".repeat(79), SoundFormat.title("x".repeat(79) + "🎧"))
    }

    @Test fun wavStorlekOchGräns() {
        val h = ByteBuffer.wrap(waveHeader(48000, 2, 48000)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44, h.capacity())
        assertEquals(288036, h.getInt(4))
        assertEquals(1, h.getShort(20).toInt())
        assertEquals(2, h.getShort(22).toInt())
        assertEquals(288000, h.getInt(28))
        assertEquals(6, h.getShort(32).toInt())
        assertEquals(24, h.getShort(34).toInt())
        assertEquals(288000, h.getInt(40))
        assertTrue(runCatching { waveHeader(48000, 2, 715827877L) }.isFailure)
        assertTrue(runCatching { waveHeader(48000, 2, Long.MAX_VALUE) }.isFailure)
    }

    @Test fun monoMedUddaAntalByte() {
        val src = folder.newFile()
        val buf = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(44)
        buf.asFloatBuffer().put(floatArrayOf(1f, 0f, -1f, -1f, 1f, 1f))
        src.writeBytes(buf.array())
        val out = folder.newFile()
        SoundExport.encode(ContinuousExport.Mix(null, src, 3, 48000), out, "Prov",
            SoundOutput(SoundFormat.WAV, 48000, 1, 0), {}, {})
        val bytes = out.readBytes()
        val h = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(46, h.getInt(4))
        assertEquals(9, h.getInt(40))
        assertArrayEquals(byteArrayOf(0, 0, 64, 0, 0, -128, -1, -1, 127, 0), bytes.copyOfRange(44, bytes.size))
    }

    @Test fun samplingsbyteUtanFörskjutningÖverBlockgräns() {
        val src = folder.newFile()
        val buf = ByteBuffer.allocate(44 + 9600 * 8).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(44 + 8960 * 8)
        buf.putFloat(1f).putFloat(1f)
        src.writeBytes(buf.array())
        val out = folder.newFile()
        SoundExport.encode(ContinuousExport.Mix(null, src, 9600, 96000), out, "Prov",
            SoundOutput(SoundFormat.WAV, 44100, 1, 0), {}, {})
        val bytes = out.readBytes()
        assertEquals(44 + 4410 * 3, bytes.size)
        val peak = (0 until 4410).maxByOrNull { kotlin.math.abs(bytes[46 + it * 3].toInt()) }
        assertEquals(4116, peak)
    }

    @Test fun id3MedUnicodeOchSynksäkerStorlek() {
        val title = "Åäö 🎤".repeat(12)
        val b = id3Title(title)
        assertEquals("ID3", String(b, 0, 3))
        val size = (6..9).fold(0) { n, i -> assertTrue(b[i] >= 0); n * 128 + b[i] }
        assertEquals(b.size - 10, size)
        assertEquals("TIT2", String(b, 10, 4))
        assertEquals(size - 10, ByteBuffer.wrap(b).getInt(14))
        assertEquals(title, String(b, 21, b.size - 21, Charsets.UTF_16))
    }

    @Test fun aacKlipperBortFördröjningOchUtfyllnad() {
        val bytes = audioMovie(SoundOutput(SoundFormat.AAC, 48000, 2, 192), 1500, 1024,
            byteArrayOf(0x11, 0x90.toByte()), intArrayOf(40, 42, 44), 36, "Musik")
        val b = ByteBuffer.wrap(bytes)
        assertEquals(bytes.size, b.getInt(0))
        val edit = String(bytes, Charsets.ISO_8859_1).indexOf("elst")
        assertTrue(edit > 0)
        assertEquals(1500, b.getInt(edit + 12))
        assertEquals(1024, b.getInt(edit + 16))
    }

    private class Avbrott : java.util.concurrent.CancellationException()

    private fun pcm16(vararg v: Int): File = folder.newFile().also { f ->
        val b = ByteBuffer.allocate(44 + v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.position(44)
        v.forEach { b.putShort(it.toShort()) }
        f.writeBytes(b.array())
    }

    private fun kör(src: File?, frames: Long, out: File, progress: MutableList<Int>,
                    rate: Int = 48000, spec: SoundOutput = SoundOutput(SoundFormat.WAV, 48000, 2, 0),
                    cancel: () -> Unit = {}) =
        SoundExport.encode(ContinuousExport.Mix(null, src, frames, rate), out, "Prov",
            spec, cancel) { progress.add(it) }

    @Test fun pcm16StereoBlirExakt24Bitar() {
        val out = File(folder.root, "ut.wav")
        val p = mutableListOf<Int>()
        kör(pcm16(-32768, 32767, 0, 1, -1, 0), 3, out, p)
        val b = out.readBytes()
        assertEquals(62, b.size)
        assertArrayEquals(waveHeader(48000, 2, 3), b.copyOfRange(0, 44))
        assertArrayEquals(byteArrayOf(0, 0, -128, 0, -1, 127, 0, 0, 0,
            0, 1, 0, 0, -1, -1, 0, 0, 0), b.copyOfRange(44, b.size))
        assertEquals(listOf(100), p)
    }

    @Test fun monoBlandarPcm16Extremer() {
        val out = File(folder.root, "mono.wav")
        kör(pcm16(32767, -32768), 1, out, mutableListOf(),
            spec = SoundOutput(SoundFormat.WAV, 48000, 1, 0))
        assertArrayEquals(byteArrayOf(-128, -1, -1, 0), out.readBytes().copyOfRange(44, 48))
    }

    @Test fun saknadOchTrunkeradKällaSkaparIngenFil() {
        val out = File(folder.root, "ut.wav")
        val p = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) { kör(null, 4, out, p) }
        assertThrows(IllegalArgumentException::class.java) { kör(pcm16(1, 1, 1, 1, 1, 1), 4, out, p) }
        assertFalse(out.exists())
        assertTrue(p.isEmpty())
    }

    @Test fun tystKällaGerFelEfterSkrivning() {
        val out = File(folder.root, "tyst.wav")
        val p = mutableListOf<Int>()
        val fel = assertThrows(IllegalStateException::class.java) { kör(pcm16(*IntArray(8)), 4, out, p) }
        assertEquals(se.gendut.klipp.Str.t(se.gendut.klipp.R.string.sound_empty), fel.message)
    }

    @Test fun nanPåEnderaSidanAvvisas() {
        listOf(Float.NaN to 0f, 0f to Float.NaN).forEachIndexed { i, (l, r) ->
            val src = folder.newFile()
            val b = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
            b.putFloat(44, l).putFloat(48, r)
            src.writeBytes(b.array())
            val out = File(folder.root, "nan$i.wav")
            val p = mutableListOf<Int>()
            assertThrows(IllegalStateException::class.java) { kör(src, 1, out, p) }
            assertTrue(p.isEmpty())
        }
    }

    @Test fun avrundningTillNollFrames() {
        val spec = SoundOutput(SoundFormat.WAV, 8000, 2, 0)
        assertEquals(0L, spec.outputFrames(5, 96000))
        assertEquals(1L, spec.outputFrames(6, 96000))
        val out = File(folder.root, "noll.wav")
        val p = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) {
            kör(pcm16(*IntArray(10)), 5, out, p, 96000, spec)
        }
        assertFalse(out.exists())
        assertTrue(p.isEmpty())
    }

    @Test fun avbrottDirektEfterFörstaBlocket() {
        val out = File(folder.root, "avbruten.wav")
        val p = mutableListOf<Int>()
        var anrop = 0
        assertThrows(Avbrott::class.java) {
            kör(pcm16(*IntArray(16384) { 1 }), 8192, out, p,
                cancel = { if (++anrop == 2) throw Avbrott() })
        }
        assertEquals(2, anrop)
        assertEquals(listOf(50), p)
    }

    @Test fun bitraterOchMono() {
        val s = ExportSettings(soundFormat = SoundFormat.MP3, mp3Kbps = 320,
            audioKbps = 192, sampleRate = 0, mono = false)
        assertEquals(SoundOutput(SoundFormat.MP3, 44100, 2, 320), SoundOutput(s, 44100, false))
        assertEquals(1, SoundOutput(s, 44100, true).channels)
        assertEquals(1, SoundOutput(s.copy(mono = true), 44100, false).channels)
        assertEquals(192, SoundOutput(s.copy(soundFormat = SoundFormat.AAC), 44100, false).kbps)
        assertFalse(SoundOutput(SoundFormat.MP3, 44100, 2, 160).supported())
        assertEquals(96000, SoundOutput(s.copy(sampleRate = 96000), 44100, false).rate)
        assertFalse(SoundOutput(s, 44100, false).wavTooLarge(20000.0, 48000))
        assertEquals(0.4, SoundOutput(s, 44100, false).mb(10.0), 1e-9)
    }

    @Test fun riffOchFormatgränserUtanStoraFiler() {
        for ((ch, max) in listOf(1 to 1431655752L, 2 to 715827876L)) {
            val h = ByteBuffer.wrap(waveHeader(48000, ch, max)).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(4294967292L, h.getInt(4).toLong() and 0xffffffffL)
            assertEquals(max * ch * 3, h.getInt(40).toLong() and 0xffffffffL)
            assertThrows(IllegalArgumentException::class.java) { waveHeader(48000, ch, max + 1) }
        }
        for ((ch, frames) in listOf(0 to 1L, 3 to 1L, 2 to -1L)) {
            assertThrows(IllegalArgumentException::class.java) { waveHeader(48000, ch, frames) }
        }
        for ((rate, ok) in listOf(7999 to false, 8000 to true, 192000 to true, 192001 to false)) {
            assertEquals(ok, SoundOutput(SoundFormat.WAV, rate, 2, 0).supported())
        }
        val wav = SoundOutput(SoundFormat.WAV, 48000, 2, 0)
        assertEquals(2.88, wav.mb(10.0), 1e-9)
        assertFalse(wav.wavTooLarge(10000.0, 48000))
        assertTrue(wav.wavTooLarge(20000.0, 48000))
    }
}
