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
}
