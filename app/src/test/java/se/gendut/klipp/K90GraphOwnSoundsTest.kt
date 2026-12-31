package se.gendut.klipp

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.OwnSounds
import se.gendut.klipp.engine.OwnSounds.Problem
import se.gendut.klipp.engine.SoundFx
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import se.gendut.klipp.engine.speechCoverageUntil
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The user's own sounds: what counts as a sound, names, failures midway, the import the sheet starts, and the app's own
 * decoding loop (the phone's extractor and decoder are the test's: [K90GraphTape], [SpeechCoverageDecoder]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90GraphDeviceExtractor::class, K90GraphPlayerExtractor::class, SpeechCoverageDecoders::class])
@org.robolectric.annotation.LooperMode(org.robolectric.annotation.LooperMode.Mode.PAUSED)
class K90GraphOwnSoundsTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val sfx = SoundFx.dir(ctx)
    private val loose = File(sfx, OwnSounds.LOOSE)
    private val limits = OwnSounds.Limits(reserve = 0)
    /** Makes a sound of anything. */
    private val plain = OwnSounds.Decoder { _, out, _ -> out.writeBytes(wav()) }

    @Before fun setUp() {
        OwnSounds.cancel(); OwnSounds.seen()
        sfx.deleteRecursively()
        SpeechCoverageNative.reset(); K90GraphTape.reset()
        OwnSoundsTest.FilesProvider.dir = File(ctx.cacheDir, "k90picked").apply { deleteRecursively(); mkdirs() }
        Robolectric.setupContentProvider(OwnSoundsTest.FilesProvider::class.java, "klipp.test.sounds")
    }

    @After fun tidy() { OwnSounds.cancel(); sfx.deleteRecursively(); SpeechCoverageNative.reset(); K90GraphTape.reset() }

    private fun wav(frames: Int = 480) = SoundFx.wavHeader(frames * 2L, 48_000, 1) + ByteArray(frames * 2) { 1 }

    private fun picked(name: String, bytes: ByteArray = wav()): Uri {
        File(OwnSoundsTest.FilesProvider.dir, name).writeBytes(bytes)
        return Uri.Builder().scheme("content").authority("klipp.test.sounds").appendPath(name).build()
    }

    private fun zip(name: String, vararg entries: String): Uri {
        val f = File(ctx.cacheDir, "k90.zip")
        ZipOutputStream(f.outputStream()).use { z -> for (n in entries) { z.putNextEntry(ZipEntry(n)); if (!n.endsWith("/")) z.write(wav()); z.closeEntry() } }
        return picked(name, f.readBytes())
    }

    private fun take(vararg uris: Uri, limits: OwnSounds.Limits = this.limits, decoder: OwnSounds.Decoder = plain) =
        runBlocking { OwnSounds.importAll(ctx, uris.toList(), limits, decoder) }

    private fun left() = sfx.list().orEmpty().toList()

    // ---- what is taken, and what it is called

    @Test fun aSoundIsKnownByItsFirstBytes() {
        fun b(s: String) = s.toByteArray(Charsets.ISO_8859_1) + ByteArray(20)
        val sounds = mapOf("ogg" to b("OggS"), "flac" to b("fLaC"), "tagged" to b("ID3"), "m4a" to b("\u0000\u0000\u0000\u0018ftypM4A "),
            "mp3" to b("\u00FF\u00FB"), "adts" to b("\u00FF\u00F1"))
        val others = mapOf("video" to b("RIFF\u0000\u0000\u0000\u0000AVI "), "jpeg" to b("\u00FF\u00D8"), "one" to byteArrayOf(-1), "none" to ByteArray(0), "cut" to "RIFF".toByteArray())
        val r = take(*(sounds + others).map { (n, bytes) -> picked("$n.wav", bytes) }.toTypedArray())
        assertEquals(OwnSounds.Outcome(sounds.size, others.size, OwnSounds.LOOSE, null), r)
        assertEquals(sounds.keys.sorted(), OwnSounds.packs(ctx).single().sounds.map { it.name })
    }

    @Test fun everySoundGetsANameAndAFileOfItsOwn() {
        val long = "a".repeat(79)
        val r = take(picked(".wav"), picked("....wav"), picked("\u202E.wav"), picked("$long\uD83D\uDE00b.wav"))
        assertEquals(4, r.added)
        val byName = OwnSounds.packs(ctx).single().sounds.associate { it.name to it.file.nameWithoutExtension }
        assertEquals(mapOf(".wav" to "wav", "..." to "sound", "Sound" to "Sound 2", long to "a".repeat(60)), byName)
    }

    @Test fun aZipsHiddenFilesAndFoldersAreNoSoundsAndItsOwnFolderIsntShown() {
        File(sfx, "own-old").mkdirs() // (a pack whose name can't be read doesn't take one)
        val r = take(zip("Forest.zip", "Forest/", "Forest/bird.wav", "forest/.hidden.wav", "Forest/Night/owl.mp3", "readme"))
        assertEquals(2, r.added); assertEquals(0, r.skipped)
        val p = OwnSounds.packs(ctx).single()
        assertEquals("Forest", p.name)
        assertEquals(listOf("bird" to null, "owl" to "Night"), p.sounds.map { it.name to it.author })
    }

    @Test fun packsAreListedAndSearchedWithoutTheirNotes() {
        fun pack(id: String, sound: String, meta: String?) = File(sfx, id).apply { mkdirs(); File(this, "$sound.wav").writeBytes(wav()); meta?.let { File(this, ".pack.json").writeText(it) } }
        pack("own-late", "bell", JSONObject().put("name", "Huset").put("created", 9).toString())
        pack("own-blank", "door", JSONObject().put("name", " ").put("created", 5).toString())
        pack("own-broken", "rain", "{")
        pack(OwnSounds.LOOSE, "wind", null)
        File(sfx, "own-empty").mkdirs()
        val packs = OwnSounds.packs(ctx)
        assertEquals(listOf(null, "broken", "blank", "Huset"), packs.map { it.name })
        assertEquals("single files have no pack's name to match", listOf("Wind"), OwnSounds.find(packs, " wind ").map { it.name })
        assertEquals(listOf("Bell"), OwnSounds.find(packs, "huset BELL").map { it.name })
        assertEquals(emptyList<Any>(), OwnSounds.find(packs, "  "))
    }

    // ---- what goes wrong midway

    @Test fun nothingThatArrivedMeanwhileIsWrittenOver() {
        for (there in listOf("boom.wav", "boom.json")) {
            sfx.deleteRecursively()
            val r = take(picked("boom.wav"), decoder = { _, out, _ -> out.writeBytes(wav()); loose.mkdirs(); File(loose, there).writeText("theirs") })
            assertEquals(OwnSounds.Outcome(0, 1, null, null), r)
            assertEquals(listOf(there), loose.list()!!.toList())
            assertEquals("theirs", File(loose, there).readText())
            assertEquals("no work folder", listOf(OwnSounds.LOOSE), left())
        }
        // a file where the folder should be
        sfx.deleteRecursively(); sfx.mkdirs(); loose.writeText("in the way")
        assertEquals(OwnSounds.Outcome(0, 1, null, null), take(picked("boom.wav")))
        assertEquals("in the way", loose.readText())
        assertEquals(listOf(OwnSounds.LOOSE), left())
    }

    @Test fun aFullPhoneEndsTheImportAtOnce() {
        var tried = 0
        val r = take(picked("a.wav"), picked("b.wav"), decoder = { _, _, _ -> tried++; throw IOException("write failed", IOException("ENOSPC")) })
        assertEquals(OwnSounds.Outcome(0, 0, null, Problem.NO_SPACE), r)
        assertEquals("the second isn't tried", 1, tried)
        assertEquals(emptyList<String>(), left())
    }

    @Test fun aLimitOrAMissingFileStopsOnlyWhatItConcerns() {
        val gone = picked("gone.wav").also { File(OwnSoundsTest.FilesProvider.dir, "gone.wav").delete() }
        assertEquals("the file after it comes in", OwnSounds.Outcome(1, 0, OwnSounds.LOOSE, Problem.UNREADABLE), take(gone, picked("a.wav")))
        sfx.deleteRecursively()
        val many = take(picked("a.wav"), picked("b.wav"), limits = limits.copy(maxSounds = 1))
        assertEquals(OwnSounds.Outcome(1, 0, OwnSounds.LOOSE, Problem.TOO_LARGE), many)
        assertEquals(listOf("a"), OwnSounds.packs(ctx).single().sounds.map { it.name })
        // the sounds' folder can't be made
        sfx.deleteRecursively(); sfx.writeText("in the way")
        assertEquals(OwnSounds.Outcome(0, 0, null, Problem.UNREADABLE), take(picked("a.wav")))
        assertEquals("in the way", sfx.readText())
    }

    @Test fun aZipNoSoundOfWhichWorksBecomesNoPack() {
        val silent = OwnSounds.Decoder { _, out, _ -> out.writeBytes(wav(0)) }
        assertEquals(OwnSounds.Outcome(0, 2, null, Problem.NO_SOUNDS), take(zip("a.zip", "1.wav", "2.wav"), decoder = silent))
        assertEquals("an empty zip", OwnSounds.Outcome(0, 0, null, Problem.NO_SOUNDS), take(zip("b.zip")))
        assertEquals(emptyList<String>(), left())
    }

    // ---- the import the sheet starts

    private fun shorts(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> v.forEach { b.putShort(it.toShort()) } }.array()
    private fun phoneReads(format: MediaFormat, vararg blocks: ByteArray) {
        K90GraphTape.formats = listOf(format)
        K90GraphTape.blocks = blocks.mapIndexed { i, b -> K90GraphTape.Block(i * 10_000L, b) }
    }
    private fun finished() = speechCoverageUntil("the import") { OwnSounds.progress == null }

    @Test fun oneImportRunsAtATimeAndIsShownUntilSeen() {
        phoneReads(K90GraphTape.format("audio/vorbis"), shorts(1, 2, 3, 4))
        OwnSounds.start(ctx, emptyList())
        assertNull("nothing picked", OwnSounds.progress)
        // OwnSounds.start queues work on Dispatchers.Main. Keep it paused until both requests have arrived.
        OwnSounds.start(ctx, listOf(picked("first.wav")))
        assertEquals(0f, OwnSounds.progress!!, 0f)
        OwnSounds.start(ctx, listOf(picked("second.wav")))
        finished()
        assertEquals(OwnSounds.Outcome(1, 0, OwnSounds.LOOSE, null), OwnSounds.outcome)
        assertEquals(listOf("first"), OwnSounds.packs(ctx).single().sounds.map { it.name })
        OwnSounds.seen()
        assertNull(OwnSounds.outcome)
        // done: the next one may start
        OwnSounds.start(ctx, listOf(picked("second.wav")))
        finished()
        assertEquals(2, OwnSounds.packs(ctx).single().sounds.size)
    }

    @Test fun aCancelledStartSaysNothingAndLeavesNothing() {
        phoneReads(K90GraphTape.format("audio/vorbis"), shorts(1, 2, 3, 4))
        val decoding = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val d = object : SpeechCoverageDecoder() {
            override fun dequeueInputBuffer(timeoutUs: Long): Int { decoding.countDown(); goOn.await(30, TimeUnit.SECONDS); return super.dequeueInputBuffer(timeoutUs) }
        }
        SpeechCoverageNative.decoder = { d }
        OwnSounds.start(ctx, listOf(picked("a.wav"), picked("b.wav")))
        speechCoverageUntil("the decoder") { decoding.count == 0L }
        OwnSounds.cancel()
        goOn.countDown()
        finished()
        assertNull(OwnSounds.outcome)
        assertEquals("the decoder is let go", 1, d.released.get())
        assertEquals("the second file isn't decoded", 1, SpeechCoverageNative.decoders.get())
        assertEquals(emptyList<String>(), left())
    }

    @Test fun anImportThatCantEvenBeginSaysWhy() {
        for ((why, problem) in listOf("No space left on device" to Problem.NO_SPACE, "the storage is locked" to Problem.UNREADABLE)) {
            val broken = object : ContextWrapper(ctx) {
                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = throw IllegalStateException(why)
            }
            OwnSounds.start(broken, listOf(picked("a.wav")))
            finished()
            assertEquals(OwnSounds.Outcome(0, 0, null, problem), OwnSounds.outcome)
        }
    }

    // ---- decoding

    /** Imports a file the phone reads as [K90GraphTape] says; the WAV made of it, null when it was passed over. */
    private fun decoded(decoder: SpeechCoverageDecoder = SpeechCoverageDecoder()): ByteArray? {
        sfx.deleteRecursively()
        SpeechCoverageNative.decoder = { decoder }
        val r = runBlocking { OwnSounds.importAll(ctx, listOf(picked("a.wav")), limits) }
        assertNull(r.problem)
        assertEquals("every extractor is released", K90GraphTape.opened.get(), K90GraphTape.released.get())
        if (r.added == 0) { assertEquals(1, r.skipped); assertEquals(emptyList<String>(), left()); return null }
        assertEquals("the decoder is let go", 1, decoder.released.get())
        return OwnSounds.packs(ctx).single().sounds.single().file.readBytes()
    }

    private fun samples(wav: ByteArray?): List<Int> = ByteBuffer.wrap(wav!!).order(ByteOrder.LITTLE_ENDIAN).let { b -> List((wav.size - 44) / 2) { b.getShort(44 + it * 2).toInt() } }
    private fun rateAndChannels(wav: ByteArray?) = ByteBuffer.wrap(wav!!).order(ByteOrder.LITTLE_ENDIAN).let { it.getInt(24) to it.getShort(22).toInt() }
    private val encoding = MediaFormat.KEY_PCM_ENCODING
    private val mask = MediaFormat.KEY_CHANNEL_MASK

    @Test fun sixteenBitStereoIsKeptAsItIs() {
        phoneReads(K90GraphTape.format("audio/mpeg", 44_100), shorts(1, -2, 300, -400), shorts(32_767, -32_768))
        K90GraphTape.formats = listOf(MediaFormat.createVideoFormat("video/mjpeg", 64, 64)) + K90GraphTape.formats // (a cover picture first)
        // a decoder that has no room at first, and can't be stopped at the end
        val busy = object : SpeechCoverageDecoder() {
            var asked = 0
            override fun dequeueInputBuffer(timeoutUs: Long) = if (asked++ == 0) -1 else super.dequeueInputBuffer(timeoutUs)
            override fun stop() { throw IllegalStateException("not running") }
        }
        val w = decoded(busy)
        assertEquals(44_100 to 2, rateAndChannels(w))
        assertArrayEquals(shorts(1, -2, 300, -400, 32_767, -32_768), w!!.copyOfRange(44, w.size))
    }

    @Test fun floatSoundIsClampedToSixteenBitsAtTheDecodersRate() {
        phoneReads(K90GraphTape.format("audio/flac"), ByteArray(4))
        val floats = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder()).putFloat(0.5f).putFloat(-1f).putFloat(3f).putFloat(0f).array()
        val w = decoded(SpeechCoverageDecoder(K90GraphTape.format("audio/raw", 96_000, 2, encoding to AudioFormat.ENCODING_PCM_FLOAT)) { _, _ -> floats })
        assertEquals(96_000 to 2, rateAndChannels(w))
        assertEquals(listOf(16_383, -32_767, 32_767, 0), samples(w))
    }

    @Test fun surroundIsFoldedByWhereItsChannelsPlay() {
        // 5.1: a frame of the centre alone, one of the bass alone, one of the left surround alone
        phoneReads(K90GraphTape.format("audio/ac4", 48_000, 6, mask to 0xFC), shorts(0, 0, 10_000, 0, 0, 0, 0, 0, 0, 10_000, 0, 0, 0, 0, 0, 0, 10_000, 0))
        val w = decoded()
        assertEquals(48_000 to 2, rateAndChannels(w))
        assertEquals(listOf(7_070, 7_070, 0, 0, 7_070, 0), samples(w))
        // three channels: 2.1 by the file's word or the decoder's (the bass isn't a voice), a centre when nobody says
        val third = shorts(0, 0, 10_000)
        phoneReads(K90GraphTape.format("audio/ac4", 48_000, 3, mask to 0x2C), third)
        assertEquals("the file's", listOf(0, 0), samples(decoded(SpeechCoverageDecoder(K90GraphTape.format("audio/raw", 48_000, 3)))))
        phoneReads(K90GraphTape.format("audio/ac4", 48_000, 3), third)
        assertEquals("the decoder's", listOf(0, 0), samples(decoded(SpeechCoverageDecoder(K90GraphTape.format("audio/raw", 48_000, 3, mask to 0x2C)))))
        assertEquals("nobody's", listOf(7_070, 7_070), samples(decoded()))
    }

    @Test fun uncompressedSoundIsReadAsTheFileHoldsIt() {
        // 24 bits passed through by a decoder that says 16
        phoneReads(K90GraphTape.format("audio/raw", 48_000, 1, encoding to AudioFormat.ENCODING_PCM_24BIT_PACKED), byteArrayOf(0, 0, 0x40, 0, 0, 0xC0.toByte()))
        assertEquals(listOf(16_383, -16_383), samples(decoded(SpeechCoverageDecoder(K90GraphTape.format("audio/raw", 48_000, 1, encoding to AudioFormat.ENCODING_PCM_16BIT)))))
        // 16 bits, the high byte first
        phoneReads(K90GraphTape.format("audio/raw", 48_000, 1, "exo-pcm-encoding-int" to 0x10000000), byteArrayOf(0x40, 0, 0, 0x40))
        assertEquals(listOf(16_383, 63), samples(decoded()))
    }

    /** Says a new format after its first buffer. */
    private class Changing(private val to: MediaFormat) : SpeechCoverageDecoder() {
        private var asked = 0
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = if (++asked == 2) MediaCodec.INFO_OUTPUT_FORMAT_CHANGED else super.dequeueOutputBuffer(info, timeoutUs)
        override val outputFormat get() = to
    }

    @Test fun aFormatThatChangesMidwayIsRefusedTheSameSaidAgainIsNot() {
        val two = arrayOf(shorts(1, 2), shorts(3, 4))
        phoneReads(K90GraphTape.format("audio/vorbis"), *two)
        assertEquals(listOf(1, 2, 3, 4), samples(decoded(Changing(K90GraphTape.format("audio/raw")))))
        CrashReport.install(ctx)
        for (other in listOf(K90GraphTape.format("audio/raw", 44_100, 2), K90GraphTape.format("audio/raw", 48_000, 1))) {
            val d = Changing(other)
            assertNull(decoded(d))
            assertEquals(1, d.released.get())
            assertTrue(CrashReport.trail().last(), CrashReport.trail().last().endsWith("the sound's format changes in the middle"))
        }
    }

    @Test fun aSoundThePhoneCantDecodeIsPassedOverWithItsReason() {
        CrashReport.install(ctx)
        fun refused(why: String, format: MediaFormat, d: SpeechCoverageDecoder = SpeechCoverageDecoder(), used: Boolean = true) {
            phoneReads(format, ByteArray(36))
            assertNull(why, decoded(d))
            assertTrue("$why: ${CrashReport.trail().last()}", CrashReport.trail().last().endsWith(why))
            assertEquals("$why: the decoder is let go", if (used) 1 else 0, d.released.get())
        }
        val vorbis = K90GraphTape.format("audio/vorbis")
        refused("no audio track", MediaFormat.createVideoFormat("video/avc", 64, 64), used = false)
        refused("9 channels at 48000 Hz", K90GraphTape.format("audio/vorbis", 48_000, 9))
        refused("0 channels at 48000 Hz", K90GraphTape.format("audio/vorbis", 48_000, 0))
        refused("2 channels at 1000 Hz", K90GraphTape.format("audio/vorbis", 1_000))
        refused("the decoder gave no buffer", vorbis, object : SpeechCoverageDecoder() { override fun getOutputBuffer(index: Int): ByteBuffer? = null })
        refused("the decoder stopped", vorbis, object : SpeechCoverageDecoder() {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = MediaCodec.INFO_TRY_AGAIN_LATER
        })
        // no decoder at all for it
        phoneReads(vorbis, ByteArray(36))
        SpeechCoverageNative.decoder = { throw IOException("no decoder for it") }
        assertEquals(OwnSounds.Outcome(0, 1, null, null), runBlocking { OwnSounds.importAll(ctx, listOf(picked("a.wav")), limits) })
        assertTrue(CrashReport.trail().last().endsWith("no decoder for it"))
    }
}
