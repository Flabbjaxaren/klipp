package se.gendut.klipp.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opt-in. Use the private test application's files/subtitle-fixtures with the pinned F16 files. */
@RunWith(AndroidJUnit4::class)
class SubtitleDeviceTest {
    @Test fun cancelResumeVerifyAndLoad() = runBlocking {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtures = File(c.filesDir, "subtitle-fixtures")
        assumeTrue(File(fixtures, "small.safetensors").isFile)
        assertTrue(Whisper.available)
        for (m in listOf(SpeechModel.SV_SUB_SMALL, SpeechModel.SV_SUB_BASE)) {
            val pack = checkNotNull(m.pack)
            val bin = File(fixtures, m.fileName)
            val source = File(bin.path + ".source")
            File(fixtures, pack.recipe + ".safetensors").copyTo(source, overwrite = true)
            try {
                pack.install(c, m, bin) { if (it > .86f) throw CancellationException() }
                fail("conversion must stop")
            } catch (_: CancellationException) {
                assertTrue(source.exists())
                assertFalse(File(bin.path + ".converting").exists())
            }
            pack.install(c, m, bin) {}
            assertEquals(pack.installedHash, SpeechModels.sha256(bin))
            val handle = Whisper.nativeInit(bin.path, null)
            assertNotEquals(0L, handle)
            Whisper.nativeFree(handle)
            assertFalse(source.exists())
        }
    }
}
