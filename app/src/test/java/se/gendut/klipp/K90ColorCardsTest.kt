package se.gendut.klipp

import android.net.Uri
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.SourceIds
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90MonitorChainShadow::class, K90MonitorKeyframes::class, K75LayersFrameGrabber::class])
class K90ColorCardsTest {
    @get:Rule val rule = createComposeRule()

    private data class Shot(val clip: ColorClip, val lut: LutPreview?, val small: FilmPreview?, val big: FilmPreview?) {
        val ready get() = lut != null && small != null && big != null
    }

    private val state = EditorState(emptyList()).apply { playhead = 0f }
    private val grades = GradeState()
    private var clip by mutableStateOf(clipOf(1, film(1)))
    private var active by mutableStateOf(true)
    private val seen = java.util.concurrent.CopyOnWriteArrayList<Shot>()

    @Before fun fresh() {
        K90MonitorChain.reset()
        se.gendut.klipp.engine.Spektra.init(RuntimeEnvironment.getApplication())
        K90MonitorChain.usable = false
    }

    @After fun back() = K90MonitorChain.reset()

    private fun film(n: Int): Uri = Uri.fromFile(
        File(RuntimeEnvironment.getApplication().filesDir, "k90-${UUID.randomUUID()}.mp4")
            .apply { writeText(K75LayersFrameGrabber.FILM + n) })

    private fun clipOf(id: Long, uri: Uri?) = ColorClip(id, "c$id", 0f, 10f, uri, 0.0, 0, gen = 1)

    private fun show() = rule.setContent {
        val current = clip
        val lut = rememberLutPreview(state, grades, current, 1, active)
        val films = rememberFilmPreviews(state, grades, current, 1, active)
        SideEffect { seen += Shot(current, lut, films.first, films.second) }
    }

    private fun latest() = rule.runOnIdle { seen.last() }

    private fun await(what: String, test: (Shot) -> Boolean): Shot {
        rule.waitUntil(10_000) { seen.lastOrNull()?.let(test) == true }
        return latest().also { assertTrue(what, test(it)) }
    }

    private fun change(block: () -> Unit) {
        rule.runOnIdle { seen.clear(); block() }
        rule.waitForIdle()
    }

    private fun replaced(old: Shot): (Shot) -> Boolean = {
        it.clip == clip && it.ready && it.lut !== old.lut && it.small !== old.small && it.big !== old.big
    }

    /** Render cards off the composition. */
    private fun lutImage(s: Shot): ImageBitmap = runBlocking { requireNotNull(s.lut!!(null)) }
    private fun smallImage(s: Shot): ImageBitmap = runBlocking { requireNotNull(s.small!!(Film())) }
    private fun bigImage(s: Shot): ImageBitmap = runBlocking { requireNotNull(s.big!!(Film())) }

    private fun assertColor(expected: Int, image: ImageBitmap) {
        val actual = image.asAndroidBitmap().getPixel(image.width / 2, image.height / 2)
        for (shift in listOf(16, 8, 0)) {
            assertEquals(((expected shr shift) and 255).toFloat(), ((actual shr shift) and 255).toFloat(), 3f)
        }
    }

    @Test fun picturesHaveSizeColourDetailAndCache() {
        show()
        val s = await("första bilderna") { it.ready }
        val lut = lutImage(s)
        assertEquals(192, lut.width)
        assertEquals(108, lut.height)
        assertColor(K75LayersFrameGrabber.colorOf(1, 0), lut)
        val small = smallImage(s)
        val big = bigImage(s)
        assertEquals(16f / 9f, small.width.toFloat() / small.height, 0.05f)
        assertEquals(213 to 119, big.width to big.height)
        assertNotSame(small, big)
        assertSame(small, smallImage(s))
        assertSame(big, bigImage(s))
    }

    @Test fun inactiveWaitsAndKeepsWhatItHas() {
        active = false
        show()
        rule.runOnIdle { assertTrue(seen.all { it.lut == null && it.small == null && it.big == null }) }
        change { active = true }
        await("aktiv") { it.ready }
        change { active = false }
        rule.runOnIdle { assertTrue(seen.isNotEmpty() && seen.all { it.ready }) }
    }

    @Test fun playingAtStartWaitsForPause() {
        state.playing = true
        show()
        rule.runOnIdle { assertTrue(seen.all { it.lut == null && it.small == null && it.big == null }) }
        change { state.playing = false }
        await("pausad") { it.ready }
    }

    @Test fun sameClipKeepsThumbnailsWhileMoving() {
        show()
        val old = await("före") { it.ready }
        change { clip = clip.copy(srcIn = 1.0) }
        val new = await("ny tid", replaced(old))
        rule.runOnIdle { assertTrue(seen.all { it.ready }) }
        assertColor(K75LayersFrameGrabber.colorOf(1, 25), lutImage(new))
    }

    @Test fun anotherClipNeverShowsThePreviousOne() {
        show()
        val old = await("klipp A") { it.ready }
        val oldSmall = smallImage(old).asAndroidBitmap()
        val next = clipOf(2, film(2))
        change { clip = next }
        val new = await("klipp B", replaced(old))
        rule.runOnIdle {
            assertTrue(seen.none { it.lut === old.lut || it.small === old.small || it.big === old.big })
        }
        assertColor(K75LayersFrameGrabber.colorOf(2, 0), lutImage(new))
        assertFalse(oldSmall.sameAs(smallImage(new).asAndroidBitmap()))
    }

    @Test fun clipWithoutUriShowsNothing() {
        show()
        await("fungerande klipp") { it.ready }
        change { clip = clipOf(2, null) }
        rule.runOnIdle {
            assertTrue(seen.isNotEmpty())
            assertTrue(seen.all { it.lut == null && it.small == null && it.big == null })
        }
    }

    @Test fun newGenerationAtSameUriMakesNewPictures() {
        val uri = requireNotNull(clip.uri)
        val ctx = RuntimeEnvironment.getApplication()
        SourceIds.validate(ctx, listOf(uri), full = false)
        show()
        val old = await("gen 1") { it.ready }
        assertEquals(1, SourceIds.gen(uri))
        val small = smallImage(old)
        val big = bigImage(old)
        File(uri.path!!).writeText(K75LayersFrameGrabber.FILM + "02")
        SourceIds.validate(ctx, listOf(uri), full = false)
        assertEquals(2, SourceIds.gen(uri))
        change { clip = clip.copy(gen = SourceIds.gen(uri)) }
        val new = await("gen 2", replaced(old))
        assertColor(K75LayersFrameGrabber.colorOf(2, 0), lutImage(new))
        assertNotSame(small, smallImage(new))
        assertNotSame(big, bigImage(new))
    }

    @Test fun sameSourceOtherSrcInNeverShowsOldPicture() {
        show()
        val old = await("A") { it.ready }
        val oldSmall = smallImage(old)
        val oldBig = bigImage(old)
        change { clip = clip.copy(id = 2, srcIn = 1.0) }
        val new = await("B", replaced(old))
        rule.runOnIdle {
            val first = seen.first()
            assertTrue(first.lut == null && first.small == null && first.big == null)
        }
        assertColor(K75LayersFrameGrabber.colorOf(1, 25), lutImage(new))
        assertFalse(oldSmall.asAndroidBitmap().sameAs(smallImage(new).asAndroidBitmap()))
        assertFalse(oldBig.asAndroidBitmap().sameAs(bigImage(new).asAndroidBitmap()))
    }

    @Test fun otherIdSamePictureReusesFilmCache() {
        show()
        val old = await("A") { it.ready }
        val small = smallImage(old)
        val big = bigImage(old)
        change { clip = clip.copy(id = 2) }
        val new = await("B", replaced(old))
        assertSame(small, smallImage(new))
        assertSame(big, bigImage(new))
    }

    @Test fun switchingWhilePlayingThenPausingShowsOnlyNewClip() {
        show()
        val old = await("A") { it.ready }
        change { state.playing = true }
        change { clip = clip.copy(id = 2, srcIn = 1.0) }
        rule.runOnIdle {
            assertTrue(seen.none { it.lut === old.lut || it.small === old.small || it.big === old.big })
        }
        change { state.playing = false }
        val new = await("B pausad", replaced(old))
        assertColor(K75LayersFrameGrabber.colorOf(1, 25), lutImage(new))
    }

    @Test fun distinctSourceTimesWithinOneTickCannotShareGradedCards() {
        show()
        val old = await("A") { it.ready }
        val small = smallImage(old)
        change { clip = clip.copy(id = 2, srcIn = 0.2) }
        val new = await("B", replaced(old))
        assertNotSame(small, smallImage(new))
    }
}
