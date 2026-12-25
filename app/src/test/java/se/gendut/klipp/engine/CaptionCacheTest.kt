package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Captions step 4 (cache): what automatic captions heard is kept per content and settings, and never served for others. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptionCacheTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private val key = CaptionKey("content", 0, emptyList(), "", "MODEL", "sha", "sv", true, SpeechDtw("small", 1, 2, 3, 4), "vad", "edges")
    private val heard = HeardWords(listOf(SpeechLine(0.25, 0.5, "Hej"), SpeechLine(0.5, 1.125, "på \"dig\",")), listOf(0.75))

    @Before fun setUp() { dir = File(tmp.root, "words") }

    @Test fun wordsComeBackAsTheyWereKept() {
        assertNull(CaptionCache.load(dir, key))
        assertTrue(CaptionCache.store(dir, key, heard))
        assertEquals(heard, CaptionCache.load(dir, key))
        assertEquals("no part file left", 1, dir.listFiles()!!.size)
    }

    @Test fun silenceIsKeptToo() {
        assertTrue(CaptionCache.store(dir, key, HeardWords(emptyList())))
        assertEquals(HeardWords(emptyList()), CaptionCache.load(dir, key))
    }

    @Test fun everythingThatDecidesTheWordsIsInTheKey() {
        CaptionCache.store(dir, key, heard)
        val others = listOf(
            key.copy(content = "other"), key.copy(stream = 1), key.copy(channels = listOf(0)), key.copy(layout = "FL,FR,FC"),
            key.copy(model = "OTHER"), key.copy(modelSha = "other"), key.copy(language = "auto"), key.copy(condensed = false),
            key.copy(dtw = null), key.copy(dtw = SpeechDtw("small", 1, 2, 3, 5)), key.copy(vad = null), key.copy(aligner = null),
        )
        for (k in others) assertNull(k.text(), CaptionCache.load(dir, k))
        assertEquals(others.size + 1, (others + key).map { it.text() }.distinct().size)
    }

    @Test fun aDamagedFileIsDroppedNotUsed() {
        CaptionCache.store(dir, key, heard)
        val f = dir.listFiles()!!.single()
        f.writeText(f.readText().dropLast(9))
        assertNull(CaptionCache.load(dir, key))
        assertFalse(f.exists())
    }

    @Test fun anotherKeysFileUnderThisNameIsNotUsed() {
        val other = key.copy(content = "other")
        CaptionCache.store(dir, other, heard)
        CaptionCache.file(dir, other).renameTo(CaptionCache.file(dir, key))
        assertNull(CaptionCache.load(dir, key))
    }

    @Test fun timesThatCantBeAreNotKeptAndTheEarlierResultStays() {
        CaptionCache.store(dir, key, heard)
        for (bad in listOf(SpeechLine(Double.NaN, 1.0, "x"), SpeechLine(2.0, 1.0, "x"), SpeechLine(-1.0, 1.0, "x"), SpeechLine(0.0, 1.0, " ")))
            assertFalse(bad.toString(), CaptionCache.store(dir, key, HeardWords(listOf(bad))))
        assertEquals(heard, CaptionCache.load(dir, key))
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun aFolderThatCantBeWrittenIsNoError() {
        dir.writeText("a file where the folder should be")
        assertFalse(CaptionCache.store(dir, key, heard))
        assertNull(CaptionCache.load(dir, key))
    }

    @Test fun theLongestUnusedGoFirst() {
        for (i in 0 until CaptionCache.KEEP + 3) {
            val k = key.copy(stream = i)
            CaptionCache.store(dir, k, heard)
            CaptionCache.file(dir, k).setLastModified(1_000_000L + i * 10_000L)
        }
        CaptionCache.store(dir, key.copy(content = "newest"), heard)
        assertEquals(CaptionCache.KEEP, dir.listFiles()!!.size)
        assertNull(CaptionCache.load(dir, key.copy(stream = 0)))
        assertEquals(heard, CaptionCache.load(dir, key.copy(content = "newest")))
    }
}
