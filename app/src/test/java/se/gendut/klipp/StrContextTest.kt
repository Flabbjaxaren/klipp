package se.gendut.klipp

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Which application [Str] reads from: the one given to init is kept, the one it finds by itself is not. A kept one gave
 * every later test in the same run the first test's language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class StrContextTest {
    private val field = Str::class.java.getDeclaredField("app").apply { isAccessible = true }
    private var before: Any? = null

    /** As in a new process, whatever earlier tests have given to init. */
    @Before fun notInitialized() { before = field.get(null); field.set(null, null) }
    @After fun putBack() = field.set(null, before)

    @Test fun withoutInitTheTextIsInTheTestsSwedish() = readsWithoutKeeping("Avbryt")

    @Test @Config(sdk = [35], qualifiers = "en") fun withoutInitTheTextIsInTheTestsEnglish() = readsWithoutKeeping("Cancel")

    private fun readsWithoutKeeping(expected: String) {
        assertEquals(expected, Str.t(R.string.titleui_cancel))
        assertNull("the application it found is not kept", field.get(null))
    }

    @Test fun theApplicationGivenToInitIsKept() {
        val app: Context = RuntimeEnvironment.getApplication()
        Str.init(app)
        assertEquals("Avbryt", Str.t(R.string.titleui_cancel))
        assertSame(app.applicationContext, field.get(null))
    }
}
