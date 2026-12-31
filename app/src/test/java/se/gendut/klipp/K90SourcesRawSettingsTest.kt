package se.gendut.klipp

import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.McrawConvert.SoundLoss
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.RawJobs
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The color page's RAW chip: a clip's develop made again with other settings, in the project it was asked in. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [K75MediaMcrawShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class,
    K75MediaExtractorShadow::class, K75MediaEglShadow::class, K75MediaEglExtShadow::class, K75MediaGlShadow::class])
class K90SourcesRawSettingsTest {
    @get:Rule val rule = createComposeRule()

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val take = K75MediaRawTake
    private val slog3 = OpenDrt.Input.SLOG3.key
    private val di = OpenDrt.Input.DI.key
    private val relinkWas = McrawStore.relink
    private val relinked = CopyOnWriteArrayList<Pair<Uri, Uri>>()
    private val toaster = Toaster()
    private val gs = GradeState()
    private lateinit var src: File
    private var clips by mutableStateOf(emptyList<ColorClip>())
    private var current by mutableStateOf(ColorClip(1, "take", 0f, 1f, null, 0.0, 0))

    @Before fun setUp() {
        K75MediaPlatform.reset(); take.reset(); RawJobs.resetForTest()
        K75MediaPlatform.addHevc("k75.hevc")
        McrawStore.clearAll(ctx); McrawStore.working = null
        McrawStore.relink = { a, b -> relinked += a to b }
        src = File(ctx.cacheDir, "k90settings.mcraw").apply { writeText("raw") }
    }

    @After fun tearDown() {
        McrawStore.relink = relinkWas; McrawStore.working = null; McrawStore.clearAll(ctx)
        RawJobs.resetForTest(); K75MediaPlatform.reset(); take.reset(); src.delete()
    }

    /** A develop in the store, its picture [lengthUs] long. */
    private fun develop(name: String, auto: Boolean = false, lengthUs: Long = 200_000, lost: SoundLoss? = null): Uri {
        val f = File(McrawStore.dir(ctx), name)
        f.writeBytes(K75MediaMovie(0, listOf(K75MediaMovie.Track(MediaFormat.MIMETYPE_VIDEO_HEVC, 64, 48)), listOf(
            K75MediaMovie.Sample(0, 0, 10, MediaCodec.BUFFER_FLAG_KEY_FRAME), K75MediaMovie.Sample(0, lengthUs, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM))).bytes())
        assertTrue(McrawStore.record(ctx, f, Uri.fromFile(src), "take.mcraw", 800, slog3, auto, soundLost = lost))
        return Uri.fromFile(f)
    }

    private fun clip(id: Long, u: Uri?) = ColorClip(id, "clip $id", id.toFloat(), id + 1f, u, 0.0, 0)

    private fun show(c: ColorClip, all: List<ColorClip> = listOf(c)) {
        current = c; clips = all
        rule.setContent { CompositionLocalProvider(LocalToaster provides toaster) { KlippTheme { McrawRawButton(gs, clips, current) } } }
        rule.waitForIdle()
    }

    private fun there(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun tap(tag: String, scroll: Boolean = false) {
        rule.onNodeWithTag(tag, useUnmergedTree = true).let { if (scroll) it.performScrollTo() else it }.performClick()
        rule.waitForIdle()
    }
    private fun open() { rule.waitUntil(10_000) { there("raw:open") }; tap("raw:open"); rule.onNodeWithTag("raw:develop").assertExists() }
    private fun told(): String { rule.waitUntil(20_000) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); toaster.message != null && McrawStore.working == null }; rule.waitForIdle(); return toaster.message!! }

    @Test fun aClipDevelopedAgainIsSwitchedAndItsNodesReadTheNewLog() {
        val old = develop("old.mp4"); val other = develop("other.mp4")
        val grade = ClipGrade(nodes = listOf(GradeNode(1, drt = Drt(input = slog3)), GradeNode(2, film = Film(input = slog3))))
        for (id in 1L..3L) gs.set(id, grade, record = false)
        show(clip(1, old), listOf(clip(1, old), clip(2, old), clip(3, other)))
        open()
        rule.onNodeWithTag("raw:develop").assertIsNotEnabled()
        tap("raw:ei1600", scroll = true)
        rule.onNodeWithTag("raw:develop").assertIsEnabled()
        tap("raw:out"); tap("raw:out:$di", scroll = true)
        tap("raw:quality"); tap("raw:quality:high")
        tap("raw:develop")
        rule.onNodeWithTag("raw:develop").assertDoesNotExist()
        assertEquals(Str.t(R.string.mcraw_developed, "1600", OpenDrt.Input.DI.label), told())
        val (from, to) = relinked.single()
        assertEquals(old, from)
        assertEquals(McrawStore.Info(Uri.fromFile(src), "take.mcraw", 1600, di, auto = false, high = true), McrawStore.infoOf(ctx, to))
        for (id in 1L..2L) assertEquals("clip $id", listOf(di, di), gs.of(id).nodes.map { it.drt?.input ?: it.film?.input })
        assertEquals("another file's clip is left alone", grade, gs.of(3))
    }

    @Test fun autoAndAFixedExposureAreDifferentChoices() {
        show(clip(1, develop("old.mp4", auto = true, lost = SoundLoss(SoundLoss.LATE))))
        open()
        // the develop that lost its sound keeps saying so
        rule.onNodeWithText(soundLostLine(SoundLoss(SoundLoss.LATE))).assertExists()
        rule.onNodeWithText(Str.t(R.string.mcraw_auto_was, 800)).assertExists()
        rule.onNodeWithTag("raw:develop").assertIsNotEnabled()
        tap("raw:ei800", scroll = true)
        rule.onNodeWithTag("raw:develop").assertIsEnabled()
        tap("raw:ei0", scroll = true)
        rule.onNodeWithTag("raw:develop").assertIsNotEnabled()
        rule.onNodeWithText(ctx.getString(android.R.string.cancel)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("raw:develop").assertDoesNotExist()
        assertNull(toaster.message)
        assertTrue(relinked.isEmpty())
        // a clip that isn't a develop has no chip
        rule.runOnIdle { current = clip(2, Uri.fromFile(src)) }
        rule.waitUntil(10_000) { !there("raw:open") }
        rule.runOnIdle { current = clip(3, null) }
        rule.waitForIdle()
        rule.onNodeWithTag("raw:open").assertDoesNotExist()
    }

    /** A develop from before single pictures got a length: made again with the settings it has. */
    @Test fun aDevelopWithoutALengthCanBeMadeAgainAsItIs() {
        val old = develop("old.mp4", lengthUs = 0)
        // (the clip is on no list of the page's: it is switched all the same)
        show(clip(1, old), emptyList())
        open()
        rule.waitUntil(10_000) { runCatching { rule.onNodeWithTag("raw:develop").assertIsEnabled() }.isSuccess }
        tap("raw:develop")
        assertEquals(Str.t(R.string.mcraw_developed, "800", OpenDrt.Input.SLOG3.label), told())
        assertEquals(old, relinked.single().first)
    }

    @Test fun aDevelopThatFailsLeavesTheClipAndSaysWhy() {
        val old = develop("old.mp4")
        show(clip(1, old))
        open()
        tap("raw:ei400", scroll = true)
        take.opens = false
        tap("raw:develop")
        val m = told()
        assertTrue(m, m.startsWith(Str.t(R.string.mcraw_not_developed, "take.mcraw", "Could not open it as RAW video")))
        assertTrue(relinked.isEmpty())
        assertEquals(800, McrawStore.infoOf(ctx, old)!!.ei)
    }

    /** F120: the project was switched while the develop ran: its clip numbers are other clips' now. */
    @Test fun aDevelopThatEndsInAnotherProjectChangesNothingThere() {
        val held = CountDownLatch(1)
        take.rate = 48_000; take.sound = ShortArray(9600) { 7 }
        take.onSoundRead = { held.await(20, TimeUnit.SECONDS) }
        val grade = ClipGrade(nodes = listOf(GradeNode(1, drt = Drt(input = slog3))))
        show(clip(1, develop("old.mp4")))
        try {
            open()
            tap("raw:out"); tap("raw:out:$di", scroll = true)
            tap("raw:develop")
            rule.waitUntil(10_000) { McrawStore.working != null }
            tap("raw:open")
            rule.onNodeWithTag("raw:develop").assertDoesNotExist()
            assertTrue("a tap says how far it has come: ${toaster.message}", toaster.message!!.startsWith("take.mcraw"))
            rule.runOnIdle { gs.load(null); gs.set(1, grade, record = false); toaster.message = null }
        } finally {
            held.countDown()
        }
        assertEquals(Str.t(R.string.mcraw_developed_elsewhere, "take.mcraw"), told())
        assertTrue(relinked.isEmpty())
        assertEquals(grade, gs.of(1))
    }
}
