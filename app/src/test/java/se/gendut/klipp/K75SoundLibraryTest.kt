package se.gendut.klipp

import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.SoundFx
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/** The sound library's packs from the app's own files, and the WAV each sound becomes; only the phone's decoder is the test's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SpeechCoverageDecoders::class])
class K75SoundLibraryTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val ui = SoundFx.PACKS.first { it.id == "kenney-ui" }
    private val whoosh = SoundFx.PACKS.first { it.id == "bsb-whoosh" }

    @Before fun empty() { SpeechCoverageNative.reset(); SoundFx.dir(ctx).deleteRecursively() }
    @After fun reset() { SpeechCoverageNative.reset(); SoundFx.dir(ctx).deleteRecursively(); SoundFx.progress.clear() }

    private fun samples(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> v.forEach { b.putShort(it.toShort()) } }.array()
    private fun pcm(f: File): List<Int> = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).let { b -> List((f.length().toInt() - 44) / 2) { b.getShort(44 + it * 2).toInt() } }

    /** The phone's extractor finds [data] in the file at [path]. */
    private fun holds(path: String, data: ByteArray, rate: Int = 1000, channels: Int = 1, mime: String = "audio/vorbis") =
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(path), MediaFormat.createAudioFormat(mime, rate, channels), data)

    private fun source(data: ByteArray, rate: Int = 1000, channels: Int = 1): String =
        File(ctx.cacheDir, "k75_source.ogg").apply { writeText("x") }.path.also { holds(it, data, rate, channels) }

    private fun out() = File(ctx.cacheDir, "k75_out.wav").apply { delete() }

    // ---- one sound

    @Test fun aWholeSoundIsKeptSampleForSample() {
        val data = samples(*IntArray(500) { it * 30 - 7000 })
        val f = out()
        SoundFx.decodeToWav(source(data, channels = 2), f)
        assertArrayEquals(data, f.readBytes().copyOfRange(44, f.length().toInt()))
        assertEquals(0.25, SoundFx.wavSeconds(f), 1e-9)
        assertFalse(File(f.path + ".tmp").exists())
    }

    @Test fun aCutSoundIsRaisedAndFadedAtItsEnds() {
        val f = out()
        SoundFx.decodeToWav(source(samples(*IntArray(1000) { 8000 })), f, t0 = 0.1, t1 = 0.2, gainDb = 6.0206f, fade = 0.02)
        val v = pcm(f)
        assertEquals(100, v.size)
        assertEquals("from silence, no click", 0, v[0])
        assertEquals(16_000.0, v[50].toDouble(), 3.0)
        assertTrue("up over 5 ms: ${v.take(6)}", v[1] < v[2] && v[2] < v[5] && v[5] >= 15_990)
        assertEquals("down over the fade", 800.0, v[99].toDouble(), 3.0)
        assertTrue(v[79] > v[85] && v[85] > v[95])
    }

    @Test fun bothSidesAreCutAlikeAndALoudOneNeverWraps() {
        val f = out()
        SoundFx.decodeToWav(source(samples(*IntArray(400) { if (it % 2 == 0) 16_000 else -16_000 }), channels = 2), f, t0 = 0.05, gainDb = 20f)
        val v = pcm(f)
        assertEquals("150 frames of two", 300, v.size)
        assertTrue(v.drop(20).filterIndexed { i, _ -> i % 2 == 0 }.all { it in 29_490..32_767 })
        assertTrue(v.drop(20).filterIndexed { i, _ -> i % 2 == 1 }.all { it in -32_767..-29_490 })
    }

    @Test fun theDecodersOwnFormatIsTheWavs() {
        val said = MediaFormat.createAudioFormat("audio/raw", 2000, 2)
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder(said) }
        val f = out()
        SoundFx.decodeToWav(source(samples(*IntArray(400) { it })), f)
        val h = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2 to 2000, h.getShort(22).toInt() to h.getInt(24))
        assertEquals(0.1, SoundFx.wavSeconds(f), 1e-9)
    }

    @Test fun aFileWithoutSoundLeavesNothing() {
        val path = File(ctx.cacheDir, "k75_picture.mp4").apply { writeText("x") }.path
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(path), MediaFormat.createVideoFormat("video/avc", 64, 64), ByteArray(10))
        val f = out()
        assertTrue(runCatching { SoundFx.decodeToWav(path, f) }.isFailure)
        assertFalse(f.exists() || File(f.path + ".tmp").exists())
        val d = SpeechCoverageDecoder { _, _ -> throw java.io.IOException("the decoder broke") }
        SpeechCoverageNative.decoder = { d }
        assertEquals("the decoder broke", runCatching { SoundFx.decodeToWav(source(samples(1, 2)), f) }.exceptionOrNull()?.message)
        assertEquals("released all the same", 1, d.released.get())
        assertFalse(f.exists() || File(f.path + ".tmp").exists())
    }

    // ---- whole packs

    private fun soundsIn(pack: SoundFx.Pack): Int = ZipInputStream(ctx.assets.open(pack.bundled!!.asset)).use { z ->
        generateSequence { z.nextEntry }.count { !it.isDirectory && it.name.endsWith(".ogg") && it.name.substringAfterLast('/') != "Preview.ogg" }
    }

    @Test fun aZipPackIsInstalledFromTheAppRemovedAndInstalledAgain() {
        holds(File(ctx.cacheDir, "sfx_src.ogg").path, samples(*IntArray(500) { 100 }))
        val revision = SoundFx.revision
        val n = runBlocking { SoundFx.download(ctx, ui) }.getOrThrow()
        assertEquals(soundsIn(ui), n)
        assertTrue(SoundFx.installed(ctx, ui))
        val sounds = SoundFx.sounds(ctx, ui.id)
        assertEquals(n, sounds.size)
        assertTrue(sounds.all { it.seconds == 0.5 && it.name.first().isUpperCase() && it.author == null })
        assertTrue(SoundFx.revision > revision)
        assertTrue("no progress left, and no work files", SoundFx.progress.isEmpty() && ctx.cacheDir.list()!!.none { it.startsWith("sfx_") })

        // a project uses one of them: it stays, and the pack counts as not installed
        val used = sounds.first().file
        val inUse = MediaRefs.Inventory.of(setOf(Uri.fromFile(used).toString()))
        assertEquals(SoundFx.Removal(1), SoundFx.remove(ctx, ui, inUse))
        assertEquals(listOf(used), SoundFx.sounds(ctx, ui.id).map { it.file })
        assertFalse(SoundFx.installed(ctx, ui))
        assertEquals(n, runBlocking { SoundFx.download(ctx, ui, inUse) }.getOrThrow())
        assertEquals(n, SoundFx.sounds(ctx, ui.id).size)
    }

    @Test fun aPackOfClipsIsCutAndNamed() {
        for (id in whoosh.clips.map { it.file }.distinct()) holds(File(ctx.cacheDir, "bsb_$id.ogg").path, samples(*IntArray(1500) { 1000 }), rate = 100)
        assertEquals(whoosh.clips.size, runBlocking { SoundFx.download(ctx, whoosh) }.getOrThrow())
        val sounds = SoundFx.sounds(ctx, whoosh.id)
        assertEquals(whoosh.clips.map { it.name }.sorted(), sounds.map { it.name }.sorted())
        for (s in sounds) {
            val c = whoosh.clips.first { it.name == s.name }
            assertEquals(s.name, c.t1 - c.t0, s.seconds, 0.011)
        }
        assertTrue(ctx.cacheDir.list()!!.none { it.startsWith("bsb_") || it.startsWith("sfx_") })
        assertTrue(SoundFx.progress.isEmpty())
    }

    @Test fun aPackNoneOfWhichCanBeReadIsNotInstalledButUsedSoundsStay() {
        for (pack in listOf(ui, whoosh)) {
            val dir = File(SoundFx.dir(ctx), pack.id).apply { mkdirs() }
            val used = File(dir, "used.wav").apply { writeBytes(SoundFx.wavHeader(0, 1000, 1)) }
            File(dir, "unused.wav").writeBytes(ByteArray(44))
            val r = runBlocking { SoundFx.download(ctx, pack, MediaRefs.Inventory.of(setOf(Uri.fromFile(used).toString()))) }
            assertEquals(pack.id, "no sounds in the pack", r.exceptionOrNull()?.message)
            assertEquals(pack.id, listOf("used.wav"), dir.list()!!.toList())
            assertFalse(SoundFx.installed(ctx, pack))
            assertTrue(SoundFx.progress.isEmpty())
        }
    }

    @Test fun onlyThePinnedFileIsUsed() {
        for (pack in listOf(ui, whoosh)) {
            val pin = pack.bundled!!
            for (wrong in listOf(pin.copy(sha256 = "0".repeat(64)), pin.copy(bytes = pin.bytes + 1))) {
                val r = runBlocking { SoundFx.download(ctx, pack.copy(bundled = wrong)) }
                assertEquals("${pin.file} is not the expected file", r.exceptionOrNull()?.message)
                assertFalse(SoundFx.installed(ctx, pack))
            }
            assertTrue(runBlocking { SoundFx.download(ctx, pack.copy(bundled = null)) }.exceptionOrNull() is SoundFx.PackUnavailable)
            assertTrue(runBlocking { SoundFx.download(ctx, pack.copy(bundled = pin.copy(file = "gone.zip"))) }.isFailure)
        }
        assertEquals(0, SpeechCoverageNative.decoders.get())
    }

    @Test fun aSoundsAuthorOrFolderIsShownWithIt() {
        val dir = File(SoundFx.dir(ctx), SoundFx.FREESOUND).apply { mkdirs() }
        fun sound(name: String, side: String?) { File(dir, "$name.wav").writeBytes(SoundFx.wavHeader(2000, 1000, 1)); side?.let { File(dir, "$name.json").writeText(it) } }
        sound("a", """{"name":"Regn","user":"kim","folder":"Väder"}""")
        sound("b", """{"name":" ","folder":"Dörrar"}""")
        sound("door_slamHard-2", null)
        sound("e", "{broken")
        assertEquals(listOf("B" to "Dörrar", "Door slam hard 2" to null, "E" to null, "Regn" to "kim"), SoundFx.sounds(ctx, SoundFx.FREESOUND).map { it.name to it.author })
    }
}
