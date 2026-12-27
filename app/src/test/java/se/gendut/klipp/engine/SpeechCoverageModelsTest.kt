package se.gendut.klipp.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import se.gendut.klipp.engine.SpeechCoverageNative as Native

/**
 * The speech models on the phone: what counts as there, and what an interrupted, damaged or called-off installation
 * leaves for the next try. Every download here has its bytes in the .part file already, so nothing asks a server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv", shadows = [SpeechCoverageWhisper::class, SpeechCoverageEngine::class, SpeechCoverageSession::class,
    SpeechCoverageHashes::class, SpeechCoverageDecoders::class])
class SpeechCoverageModelsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val alignBefore = WordAligner.enabled(ctx)
    private val speech = File(ctx.filesDir, "speech")

    @Before fun setUp() { Native.reset(); speech.deleteRecursively() }

    @After fun tearDown() {
        AutoCaptions.cancel()
        speechCoverageUntil("the download's end") { !AutoCaptions.running }
        AutoCaptions.message = null
        WordAligner.setEnabled(ctx, alignBefore)
        speech.deleteRecursively()
        Native.reset()
    }

    private fun file(m: SpeechModel, suffix: String = "") = File(SpeechModels.file(ctx, m).path + suffix)
    private fun finish() = speechCoverageUntil("the download") { !AutoCaptions.running }

    /** All of [m]'s bytes fetched, not yet checked. */
    private fun fetched(m: SpeechModel) = speechCoverageSparse(file(m, ".part"), m.bytes)
    private fun alignerFetched() { for (p in WordAligner.PARTS) speechCoverageSparse(File(WordAligner.dir(ctx), p.name + ".part"), p.bytes) }

    /** Every fetched file is the pinned one. */
    private fun hashesMatch() {
        val pinned = SpeechModel.entries.associate { it.fileName + ".part" to it.sha256 } + WordAligner.PARTS.associate { it.name + ".part" to it.sha256 }
        Native.hash = { pinned[it.name] }
    }

    @Test fun theVoiceModelIsCopiedOutAndRepaired() {
        val path = SpeechModels.vad(ctx)!!
        val asset = ctx.assets.open("silero-vad-v6.2.0.bin").use { it.readBytes() }
        assertArrayEquals(asset, File(path).readBytes())
        // cut short (the phone ran out of space, the app died): copied out again
        File(path).writeBytes(asset.copyOf(1000))
        assertEquals(path, SpeechModels.vad(ctx))
        assertArrayEquals(asset, File(path).readBytes())
        // no folder to put it in: none, and speech recognition goes on without it
        speech.deleteRecursively()
        speech.writeText("in the way")
        assertNull(SpeechModels.vad(ctx))
    }

    @Test fun onlyAWholeModelIsReadyAndDeletingItTakesItsLeftovers() {
        val m = SpeechModel.SV_SUB_BASE
        assertFalse(SpeechModels.ready(ctx, m))
        speechCoverageSparse(file(m), m.bytes)
        assertFalse("the checkpoint's size isn't the installed model's", SpeechModels.ready(ctx, m))
        speechCoverageSparse(file(m), m.pack!!.installedBytes)
        assertTrue(SpeechModels.ready(ctx, m))
        val suffixes = listOf(".part", ".source", ".source.part", ".converting")
        for (s in suffixes) file(m, s).writeText("x")
        val other = file(SpeechModel.SV_SUB_SMALL, ".part").apply { writeText("x") }
        SpeechModels.delete(ctx, m)
        for (s in suffixes + "") assertFalse(s, file(m, s).exists())
        assertTrue("another model's download stays", other.exists())
    }

    // ---- the subtitle models: downloaded, converted on the phone

    private val sub = SpeechModel.SV_SUB_BASE

    private fun checkpointFetched() {
        speechCoverageSparse(file(sub, ".source"), sub.bytes)
        Native.hash = { if (it.name.endsWith(".source")) sub.sha256 else if (it.name.endsWith(".converting")) sub.pack!!.installedHash else null }
    }

    private fun convertsWell() {
        Native.convert = { _, target, _, p -> p.onProgress(50); speechCoverageSparse(target, sub.pack!!.installedBytes); true }
    }

    private fun install(seen: MutableList<Float> = ArrayList()) = runBlocking { SpeechModels.download(ctx, sub) { seen += it } }

    @Test fun aCheckpointAlreadyFetchedIsConvertedAndRemoved() {
        checkpointFetched()
        file(sub, ".converting").writeText("left by a crash")
        var recipe = ByteArray(0)
        Native.convert = { source, target, r, p ->
            recipe = r
            assertEquals(file(sub, ".source"), source)
            assertFalse("the crash's file is gone", target.exists())
            p.onProgress(50)
            speechCoverageSparse(target, sub.pack!!.installedBytes)
            true
        }
        val seen = ArrayList<Float>()
        install(seen)
        assertArrayEquals(ctx.assets.open("subtitle/base.recipe").use { it.readBytes() }, recipe)
        assertTrue(SpeechModels.ready(ctx, sub))
        assertFalse(file(sub, ".source").exists())
        assertFalse(file(sub, ".converting").exists())
        assertEquals(listOf(0.85f, 0.92f, 1f), seen.map { Math.round(it * 100) / 100f })
        // there already: nothing is done again
        Native.convert = { _, _, _, _ -> error("converted again") }
        install(seen)
        assertEquals(3, seen.size)
    }

    @Test fun aFailedConversionKeepsTheCheckpointForTheNextTry() {
        checkpointFetched()
        Native.convert = { _, target, _, _ -> target.writeText("half"); false }
        assertEquals("Model conversion failed", assertThrows(IllegalStateException::class.java) { install() }.message)
        // converted, but not into the model that was tested
        Native.convert = { _, target, _, _ -> speechCoverageSparse(target, sub.pack!!.installedBytes - 1); true }
        assertEquals("Unexpected converted model", assertThrows(IllegalStateException::class.java) { install() }.message)
        assertFalse(SpeechModels.ready(ctx, sub))
        assertFalse(file(sub, ".converting").exists())
        assertEquals("200 MB not to be fetched again", sub.bytes, file(sub, ".source").length())
        convertsWell()
        install()
        assertTrue(SpeechModels.ready(ctx, sub))
    }

    @Test fun aCallOffDuringTheConversionLeavesNoHalfModel() = runBlocking {
        checkpointFetched()
        val job = launch(Dispatchers.Default, CoroutineStart.LAZY) { SpeechModels.download(ctx, sub) {} }
        var wentOn = false
        Native.convert = { _, target, _, p ->
            target.writeText("half")
            job.cancel()
            p.onProgress(10)
            wentOn = true
            true
        }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse("the native conversion is stopped from its progress", wentOn)
        assertFalse(file(sub, ".converting").exists())
        assertFalse(SpeechModels.ready(ctx, sub))
        assertTrue(file(sub, ".source").exists())
    }

    @Test fun aDamagedCheckpointIsNeverConverted() {
        speechCoverageSparse(file(sub, ".source"), sub.bytes)
        speechCoverageSparse(file(sub, ".source.part"), sub.bytes)
        Native.hash = { "0".repeat(64) }
        Native.convert = { _, _, _, _ -> error("converted") }
        val e = assertThrows(IllegalStateException::class.java) { install() }
        assertTrue(e.message, e.message!!.contains("not the expected one"))
        assertFalse(file(sub, ".source").exists())
        assertFalse(file(sub, ".source.part").exists())
    }

    // ---- the download jobs

    @Test fun aWrongFileIsDroppedAndTheUserIsTold() {
        val m = SpeechModel.SV_FAST
        val part = fetched(m)
        Native.hash = { "0".repeat(64) }
        val before = AutoCaptions.modelRevision
        AutoCaptions.download(ctx, m)
        assertTrue(AutoCaptions.running && AutoCaptions.downloading)
        assertEquals(Str.t(R.string.transcribe_downloading, m.bytes / 1_000_000), AutoCaptions.phase)
        finish()
        assertEquals(Str.t(R.string.transcribe_download_failed, "the downloaded file is not the expected one – try again"), AutoCaptions.message)
        assertFalse(AutoCaptions.downloading)
        assertNull(AutoCaptions.progress)
        assertFalse(part.exists())
        assertFalse(SpeechModels.ready(ctx, m))
        assertEquals("the UI has nothing new to read", before, AutoCaptions.modelRevision)
    }

    @Test fun bothModelsForWordsAreInstalledInOneGo() {
        val m = SpeechModel.SV_FAST
        WordAligner.setEnabled(ctx, true)
        assertTrue(AutoCaptions.needsAligner(ctx, m, "sv"))
        assertFalse("Swedish only", AutoCaptions.needsAligner(ctx, SpeechModel.EN_BASE, "en"))
        assertEquals(m.bytes + WordAligner.BYTES, AutoCaptions.downloadBytes(ctx, m, "sv"))
        fetched(m); alignerFetched(); hashesMatch()
        val before = AutoCaptions.modelRevision
        AutoCaptions.downloadForWords(ctx, m, "sv")
        assertEquals(Str.t(R.string.transcribe_downloading, (m.bytes + WordAligner.BYTES) / 1_000_000), AutoCaptions.phase)
        finish()
        assertEquals(Str.t(R.string.transcribe_downloaded), AutoCaptions.message)
        assertTrue(SpeechModels.ready(ctx, m) && WordAligner.ready(ctx))
        assertEquals(before + 1, AutoCaptions.modelRevision)
        assertFalse(AutoCaptions.needsAligner(ctx, m, "sv"))
        assertEquals(m.bytes, AutoCaptions.downloadBytes(ctx, m, "sv"))
    }

    @Test fun onlyTheMissingWordModelIsFetchedAndAWrongPartCanBeRetried() {
        val m = SpeechModel.SV_FAST
        speechCoverageSparse(file(m), m.bytes)
        WordAligner.setEnabled(ctx, true)
        alignerFetched()
        val second = WordAligner.PARTS[1]
        // the first part is right, the second isn't
        Native.hash = { f -> WordAligner.PARTS[0].sha256.takeIf { f.name == "model.onnx.part" } ?: "0".repeat(64) }
        AutoCaptions.downloadForWords(ctx, m, "sv")
        assertEquals(Str.t(R.string.transcribe_downloading, WordAligner.BYTES / 1_000_000), AutoCaptions.phase)
        finish()
        assertTrue(AutoCaptions.message, AutoCaptions.message!!.contains("not the expected one"))
        assertFalse(WordAligner.ready(ctx))
        assertTrue("the right part stays", File(WordAligner.dir(ctx), WordAligner.PARTS[0].name).isFile)
        // fetched again, right this time
        speechCoverageSparse(File(WordAligner.dir(ctx), second.name + ".part"), second.bytes)
        hashesMatch()
        AutoCaptions.downloadForWords(ctx, m, "sv")
        finish()
        assertEquals(Str.t(R.string.transcribe_downloaded), AutoCaptions.message)
        assertTrue(WordAligner.ready(ctx))
    }

    @Test fun aDownloadOutlivesTheProjectButNotACancel() {
        val m = SpeechModel.SV_FAST
        WordAligner.setEnabled(ctx, false)
        fetched(m)
        val checking = CountDownLatch(1)
        val go = CountDownLatch(1)
        Native.hash = { checking.countDown(); go.await(30, TimeUnit.SECONDS); m.sha256 }
        AutoCaptions.downloadForWords(ctx, m, "sv")
        speechCoverageUntil("the check") { checking.count == 0L }
        AutoCaptions.leave()
        assertTrue("it belongs to no project", AutoCaptions.running)
        // (one job at a time)
        AutoCaptions.downloadAligner(ctx)
        assertEquals(Str.t(R.string.transcribe_downloading, m.bytes / 1_000_000), AutoCaptions.phase)
        AutoCaptions.cancel()
        go.countDown()
        finish()
        assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
        assertFalse(AutoCaptions.downloading)
        // and it can be started again (from the check: the called-off one may have saved its right file already)
        SpeechModels.delete(ctx, m)
        assertFalse(SpeechModels.ready(ctx, m))
        fetched(m); hashesMatch()
        AutoCaptions.download(ctx, m)
        finish()
        assertEquals(Str.t(R.string.transcribe_downloaded), AutoCaptions.message)
        assertTrue(SpeechModels.ready(ctx, m))
    }
}
