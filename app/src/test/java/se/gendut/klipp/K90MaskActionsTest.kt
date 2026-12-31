package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.pass
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.WindowTracker

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class K90MaskActionsTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val file: Uri = TrackCoverageStage.newFile()
    private val gs = GradeState()
    private var steps = 0
    @get:Rule val rule = createComposeRule()
    private val walk = { t: Double -> 0.3 + 0.2 * t }

    @Before fun setUp() {
        TrackCoverageStage.reset(ctx)
        WindowTracker.faces = false
        film { t -> listOf(box(walk(t), 0.5)) }
        gs.history = { _, _, _ -> steps++ }
    }

    @After fun tearDown() {
        Film.open.countDown()
        MaskTrackService.leave()
        until("nothing runs") { MaskTrackService.target == null && Film.codecs.get() == 0 && Film.extractors.get() == 0 }
        pass(1000)
    }


    private var info = ColorClip(1, "clip", 0f, 2f, file, 0.0, 0, item = 1)
    private val original = LayerMask(w = 0.2f, h = 0.3f)
    private fun masked(mask: LayerMask) {
        gs.set(1, ClipGrade(layer = LayerFx(mask = mask)))
        steps = 0
    }

    private fun open() {
        Film.gateAt = 30
        masked(original)
        gs.clipInfo = { id -> info.takeIf { id == it.id } }
        val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 2f) }
        val st = EditorState().apply { props = fake; selected = 1L; inspecting = true; playhead = 1f }
        rule.setContent {
            KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { PropertiesPanel(st) {} } }
        }
        rule.onNodeWithTag("propTab:mask").performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun action(tag: String) = rule.onNodeWithTag(tag)
        .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    private fun ignored(change: () -> Unit) {
        open()
        val start = action("mask:track")
        rule.runOnIdle {
            change()
            start()
            assertNull(MaskTrackService.target)
            assertNull(MaskTrackService.lastClip)
            assertNull(MaskTrackService.message)
            assertEquals(0, steps)
        }
    }

    @Test fun previousProjectCannotStartTrackingEvenWithIdenticalClipAndMask() = ignored {
        gs.load(null)
        masked(original)
    }
    @Test fun trimmedSinceComposition() = ignored { info = info.copy(start = 0.5f) }
    @Test fun changedMaskSinceComposition() = ignored { masked(original.copy(w = 0.5f)) }

    @Test fun doubleTapKeepsTheOriginalRun() {
        open()
        val start = action("mask:track")
        rule.runOnIdle {
            start()
            val first = runningMaskJob()
            start()
            assertSame(first, runningMaskJob())
        }
    }

    private fun restart(cancelAgain: Boolean) {
        open()
        val start = action("mask:track")
        rule.runOnIdle { start() }
        until("first run reaches the gate") { Film.reached.count == 0L }
        val old = action("mask:trackCancel")
        rule.runOnIdle {
            MaskTrackService.start(ctx, gs, info, 1f)
            old()
        }
        if (cancelAgain) {
            val fresh = action("mask:trackCancel")
            rule.runOnIdle { fresh() }
        }
        Film.open.countDown()
        until("tracking ends") { MaskTrackService.target == null }
        assertEquals(!cancelAgain, gs.of(1).layer!!.mask!!.animated)
        assertEquals(if (cancelAgain) 0 else 1, steps)
        if (cancelAgain) assertEquals(Str.t(R.string.masktrack_canceled), MaskTrackService.message)
    }

    @Test fun oldCancelSparesRestart() = restart(false)
    @Test fun newCancelStopsRestart() = restart(true)
}
