package se.gendut.klipp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Fonts
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Importing a font under a name that is already installed (Fonts.import): the picked file was copied straight over
 * the installed one and only then checked – with a check that can't fail on the phones (createFromFile gives the
 * default typeface for a file that isn't a font) – so a broken file of the same name replaced a working font for good
 * and every title and caption using it fell back to the plain sans, and a read error midway left half a font behind.
 * Now the file is written beside the font, checked, and only then renamed over it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FontImportTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val fonts get() = File(ctx.filesDir, "fonts")

    // a font's first bytes (a TrueType header) and the rest of a file; only the header is looked at here
    private val good = byteArrayOf(0, 1, 0, 0) + "the installed font".toByteArray()
    private val newer = byteArrayOf(0, 1, 0, 0) + "a newer version of it".toByteArray()
    private val bad = "not a font at all".toByteArray()
    private val sfnt: (File) -> Boolean = { f -> f.readBytes().take(4) == listOf<Byte>(0, 1, 0, 0) }

    @Before fun fresh() {
        // Fonts is a singleton that reads its folder once: each test starts it over on this test's files
        Fonts::class.java.getDeclaredField("dir").apply { isAccessible = true }.set(Fonts, null)
        fonts.deleteRecursively()
        fonts.mkdirs()
    }

    private fun leftovers() = fonts.list().orEmpty().filter { it.endsWith(".tmp") }

    @Test fun aFileThatIsNotAFontLeavesTheInstalledFontInPlace() {
        File(fonts, "Typsnitt.ttf").writeBytes(good)
        val uri = Uri.parse("content://se.gendut.klipp.test/doc/1")
        // no name from the provider: the import is named "Typsnitt.ttf", as the installed font
        shadowOf(ctx.contentResolver).registerInputStream(uri, bad.inputStream())
        val r = runCatching { Fonts.import(ctx, uri) }
        assertTrue("a file that isn't a font is refused (the caller shows its error)", r.isFailure)
        assertArrayEquals(good, File(fonts, "Typsnitt.ttf").readBytes())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun aReadErrorMidwayLeavesTheInstalledFontInPlace() {
        File(fonts, "X.ttf").writeBytes(good)
        val broken = object : InputStream() {
            var n = 0
            override fun read(): Int = if (n++ < 10) 0 else throw IOException("the provider went away")
        }
        val r = runCatching { Fonts.install(fonts, "X", "ttf", broken, sfnt) }
        assertTrue(r.exceptionOrNull() is IOException)
        assertArrayEquals(good, File(fonts, "X.ttf").readBytes())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun anInvalidFileIsRefusedWithoutTouchingTheFont() {
        File(fonts, "X.ttf").writeBytes(good)
        val r = runCatching { Fonts.install(fonts, "X", "ttf", bad.inputStream(), sfnt) }
        assertTrue(r.isFailure)
        assertArrayEquals(good, File(fonts, "X.ttf").readBytes())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun aValidFontOfTheSameNameReplacesIt() {
        File(fonts, "X.ttf").writeBytes(good)
        val f = Fonts.install(fonts, "X", "ttf", newer.inputStream(), sfnt)
        assertEquals(File(fonts, "X.ttf"), f)
        assertArrayEquals(newer, f.readBytes())
        assertEquals(listOf("X.ttf"), fonts.list().orEmpty().toList())
    }

    @Test fun theOtherExtensionGoesSoTheNewFileIsTheOneUsed() {
        // the lookup takes X.ttf before X.otf: an X.otf imported beside an old X.ttf was never used
        File(fonts, "X.ttf").writeBytes(good)
        Fonts.install(fonts, "X", "otf", newer.inputStream(), sfnt)
        assertEquals(listOf("X.otf"), fonts.list().orEmpty().toList())
        assertArrayEquals(newer, File(fonts, "X.otf").readBytes())
    }

    @Test fun aNewNameIsInstalledAsBefore() {
        Fonts.install(fonts, "Y", "ttf", newer.inputStream(), sfnt)
        assertArrayEquals(newer, File(fonts, "Y.ttf").readBytes())
        assertFalse(leftovers().isNotEmpty())
    }

    @Test fun theHeaderCheckKnowsTheFontFormats() {
        fun head(vararg b: Int) = File(fonts, "h").apply { writeBytes(b.map { it.toByte() }.toByteArray() + ByteArray(8)) }
        for (tag in listOf("OTTO", "true", "typ1", "ttcf", "wOFF", "wOF2"))
            assertTrue(tag, Fonts.fontHeader(File(fonts, "h").apply { writeBytes(tag.toByteArray() + ByteArray(8)) }))
        assertTrue(Fonts.fontHeader(head(0, 1, 0, 0)))
        assertFalse(Fonts.fontHeader(head('n'.code, 'o'.code, 't'.code, ' '.code)))
        assertFalse(Fonts.fontHeader(File(fonts, "short").apply { writeBytes(byteArrayOf(0, 1)) }))
    }

    @Test fun startingOverSweepsAnImportCutShortByTheProcessDying() {
        File(fonts, ".import-123.tmp").writeBytes(good)
        File(fonts, "X.ttf").writeBytes(good)
        Fonts.init(ctx)
        assertEquals(listOf("X.ttf"), fonts.list().orEmpty().toList())
        assertEquals(listOf("X"), Fonts.custom.toList())
    }
}
