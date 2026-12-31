package se.gendut.klipp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.Format
import androidx.media3.effect.KlippPrecision
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.CutTrace
import se.gendut.klipp.engine.MainFrames
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.ScrubHandoff

/** PlaybackSync drives a loaded player. No physical codec: the test supplies releases and draw receipts separately. */
@Implements(value = ProgramPlayback::class, isInAndroidSdk = false)
class K90ScrubbingPlayer {
    @Implementation fun getHasContent() = true
    @Implementation fun scrubSeek(sec: Double) = 1
    @Implementation fun getHandoffView() = ScrubHandoff.View(1, ScrubHandoff.Phase.CONFIRMED)
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi",
    shadows = [ProjectCoverageEngineShadow::class, K90ScrubbingPlayer::class])
class K90PlayerScrubTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private val state get() = fix.state
    private lateinit var playback: ProgramPlayback
    private val errors = mutableListOf<String>()
    private val seeks = mutableListOf<Double>()

    private fun step(block: () -> Unit) {
        rule.runOnUiThread { block() }
        rule.k75Step(96)
    }

    private fun drag(covered: Boolean = true, layering: () -> Unit = {}, block: () -> Unit) {
        fix.openFilm()
        assertEquals(25.0, fix.controller.snapshot.fps, 0.0)
        val video = state.clips.filter { it.kind == ClipKind.VIDEO && it.enabled }
        assertTrue(video.any { left -> left.end == 2f && video.any { it.track == left.track && it.start == 2f } })
        val policy = CutTrace.playerScrub
        val origin = MainFrames.originUs
        val swap = KlippPrecision.scrubSwap
        check(swap == null)
        playback = players.program()
        try {
            CutTrace.playerScrub = "on"
            MainFrames.released.clear()
            MainFrames.originUs = 0L
            state.playhead = 0f
            state.previewCovers = covered
            state.dragSeeks["monitor"] = { seeks += it }
            layering()
            rule.mainClock.autoAdvance = false
            val activity = players.activity()
            rule.setContent {
                CompositionLocalProvider(LocalContext provides activity) {
                    PlaybackSync(fix.controller, playback, state, loopRange = { null }, loopKey = { null }, onError = { errors += it })
                }
            }
            rule.k75Step()
            step { state.scrubFinger = true; state.playhead = 2f }
            assertTrue(state.scrubbing && state.playerScrub)
            assertEquals(2.0, state.dragTarget)
            assertEquals(listOf(2.0), seeks)
            assertEquals(covered, state.hidePlayer)
            assertEquals(covered, playback.awaitsDrag)
            block()
            step { state.scrubFinger = false }
            assertNull(KlippPrecision.scrubSwap)
            assertNull(state.dragTarget)
            assertFalse(playback.awaitsDrag)
            assertFalse(state.scrubbing)
            assertTrue(errors.toString(), errors.isEmpty())
        } finally {
            CutTrace.playerScrub = policy
            MainFrames.released.clear()
            MainFrames.originUs = origin
            KlippPrecision.scrubSwap = swap
        }
    }

    private fun release(us: Long = 2_000_000L) {
        MainFrames.released.onVideoFrameAboutToBeRendered(us, System.nanoTime(), Format.Builder().build(), null)
    }

    private fun drawn(us: Long) {
        playback.dragDrawn.add(us, System.nanoTime() - ScrubHandoff.MARGIN_NS - 1_000_000L)
    }

    private fun visible() {
        assertFalse(state.hidePlayer)
        assertFalse(playback.awaitsDrag)
        assertEquals(2f, checkNotNull(state.pictureAt), 0.0001f)
    }

    @Test fun previousClipCannotShowEvenWhenItsPtsRoundsToTheCut() = drag {
        // The monitor still holds the first clip. A receipt just before the cut cannot replace it.
        assertNull(state.stillAt)
        assertEquals(0f, state.pictureAt)
        step { release(); drawn(1_999_998L) }
        assertEquals(0f, state.pictureAt)
        assertTrue(state.hidePlayer)
        step { drawn(2_000_000L) }
        visible()
    }

    @Test fun releaseAloneOrADrawInTheFutureCannotUncoverThePlayer() = drag {
        step { state.stillAt = 2.0; release() }
        assertTrue(state.hidePlayer)
        step { playback.dragDrawn.add(2_000_000L, Long.MAX_VALUE) }
        assertTrue(state.hidePlayer)
        step { drawn(2_000_000L) }
        visible()
    }

    @Test fun layersMustAgreeBeforeRevealAndTheSwapIsRemovedOnLift() {
        var ready = false
        val requests = mutableListOf<Double>()
        drag(layering = {
            state.dragLayers["V2"] = { requests += it; ready }
            state.dragSurfaces["V2"] = { { _: Long -> false } }
        }) {
            assertNotNull(KlippPrecision.scrubSwap)
            step { release(); drawn(2_000_000L) }
            assertTrue(requests.isNotEmpty() && requests.all { it == 2.0 })
            assertTrue(state.hidePlayer)
            step { ready = true }
            visible()
            assertNotNull(KlippPrecision.scrubSwap)
        }
    }

    @Test fun anInactiveLayerDoesNotBlockTheMonitor() = drag(layering = {
        state.dragLayers["V2"] = { null }
        state.dragSurfaces["V2"] = { null }
    }) {
        assertNull(KlippPrecision.scrubSwap)
        step { release(); drawn(2_000_000L) }
        visible()
    }

    @Test fun withoutAStillTheVisibleTimeFollowsTheReleasedPicture() = drag(covered = false) {
        step { release(1_960_000L) }
        assertEquals(1.96f, checkNotNull(state.pictureAt), 0.0001f)
        assertEquals(2f, state.playhead, 0f)
        step { release() }
        visible()
    }
}
