package se.gendut.klipp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.ProgramPlayback

object K90dFake {
    var position = 0.0
    var playbackState = Player.STATE_READY
    var playWhenReady = false
    var startPending = false
    val starts = ArrayList<Double>()
    val pauses = ArrayList<Double?>()
    fun reset() {
        position = 0.0; playbackState = Player.STATE_READY
        playWhenReady = false; startPending = false
        starts.clear(); pauses.clear()
    }
}

@Implements(value = ProgramPlayback::class, isInAndroidSdk = false)
class K90dPlaybackShadow {
    @Implementation fun start(sec: Double): String? {
        K90dFake.starts += sec
        K90dFake.position = sec
        K90dFake.playbackState = Player.STATE_READY
        K90dFake.playWhenReady = true
        return null
    }
    @Implementation fun getPositionSec(): Double = K90dFake.position
    @Implementation fun seek(sec: Double, moves: Boolean) { K90dFake.position = sec }
    @Implementation fun pause(atSec: Double?) { K90dFake.pauses += atSec; K90dFake.playWhenReady = false }
    @Implementation fun getStartPending(): Boolean = K90dFake.startPending
}

@Implements(value = SimpleBasePlayer::class, isInAndroidSdk = false)
class K90dPlayerShadow {
    @Implementation fun getPlaybackState(): Int = K90dFake.playbackState
    @Implementation fun getPlayWhenReady(): Boolean = K90dFake.playWhenReady
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi",
    shadows = [ProjectCoverageEngineShadow::class, K90dPlaybackShadow::class, K90dPlayerShadow::class])
class K90dPlaybackClockTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private var range: ClosedFloatingPointRange<Double>? = null
    private lateinit var playback: ProgramPlayback
    private val errors = ArrayList<String>()
    private val state get() = fix.state
    private val end get() = fix.controller.snapshot.sequence!!.duration

    private fun step() = repeat(3) { rule.k75Step() }

    private fun play(loop: Boolean = false) {
        K90dFake.reset()
        fix.openFilm()
        state.playhead = 0f
        state.pictureAt = null
        playback = players.program()
        rule.mainClock.autoAdvance = false
        val activity = players.activity()
        rule.setContent {
            CompositionLocalProvider(LocalContext provides activity) {
                PlaybackSync(fix.controller, playback, state, loopRange = { range }, loopKey = { range }, onError = { errors += it })
            }
        }
        step()
        assertTrue(end > 0.5)
        rule.runOnUiThread { state.loop = loop; state.playing = true }
        step()
        assertEquals(listOf(0.0), K90dFake.starts)
        K90dFake.position = 0.25
        step()
        assertEquals(0.25f, state.playhead, 0.001f)
        assertTrue(state.playing)
        K90dFake.starts.clear()
        K90dFake.pauses.clear()
    }

    @Test fun stopsAtEnd() {
        play()
        K90dFake.position = end + 0.2
        step()
        assertFalse(state.playing)
        assertEquals(end.toFloat(), state.playhead, 0.001f)
        assertTrue(K90dFake.pauses.any { it != null && abs(it - end) < 0.001 })
        assertTrue(K90dFake.starts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test fun loopsFromStart() {
        play(loop = true)
        assertTrue(state.projectEnd > 0f)
        K90dFake.position = end + 0.2
        step()
        assertEquals(listOf(0.0), K90dFake.starts)
        assertTrue(state.playing)
        assertEquals(0f, state.playhead, 0.001f)
        assertTrue(errors.isEmpty())
    }

    @Test fun externalPauseStopsAfterPendingStart() {
        play()
        K90dFake.startPending = true
        K90dFake.playWhenReady = false
        step()
        assertTrue(state.playing)
        K90dFake.startPending = false
        step()
        assertFalse(state.playing)
        assertEquals(0.25f, state.playhead, 0.001f)
        assertTrue(errors.isEmpty())
    }

    @Test fun shortIdleRecoversAndResetsCounter() {
        play()
        repeat(2) { round ->
            K90dFake.playbackState = Player.STATE_IDLE
            repeat(100) { rule.mainClock.advanceTimeByFrame() }
            assertTrue(state.playing)
            K90dFake.position = 0.4 + round * 0.1
            K90dFake.playbackState = Player.STATE_READY
            step()
            assertTrue(state.playing)
            assertEquals(K90dFake.position.toFloat(), state.playhead, 0.001f)
        }
        assertTrue(K90dFake.starts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test fun longIdleStops() {
        play()
        K90dFake.playbackState = Player.STATE_IDLE
        repeat(100) { rule.mainClock.advanceTimeByFrame() }
        assertTrue(state.playing)
        repeat(30) { rule.mainClock.advanceTimeByFrame() }
        assertFalse(state.playing)
        assertEquals(0.25f, state.playhead, 0.001f)
        assertTrue(K90dFake.starts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test fun markedLoopSeeksOrRestartsAtItsStart() {
        play(loop = true)
        range = 0.2..1.0
        step()
        K90dFake.position = 1.2
        step()
        assertEquals(0.2, K90dFake.position, 0.001)
        assertEquals(0.2f, state.playhead, 0.001f)
        assertTrue(K90dFake.starts.isEmpty())
        K90dFake.position = 1.2
        K90dFake.playbackState = Player.STATE_ENDED
        step()
        assertEquals(listOf(0.2), K90dFake.starts)
        assertTrue(state.playing)
        assertTrue(errors.isEmpty())
    }

    @Test fun captionPreviewIgnoresLoop() {
        play(loop = true)
        range = 0.2..1.0
        step()
        val preview = CaptionPreview(UiCaption(1L, 1f, 1.5f, "a"), end.toFloat(), 25.0, null)
        rule.runOnUiThread { state.captionPreview = preview }
        step()
        K90dFake.starts.clear()
        K90dFake.position = 1.2
        step()
        assertTrue(state.playing)
        assertTrue(state.captionPreview === preview)
        assertEquals(1.2, K90dFake.position, 0.001)
        K90dFake.position = preview.end + 0.05
        step()
        assertFalse(state.playing)
        assertTrue(state.captionPreview == null)
        assertEquals(preview.returnTime.toFloat(), state.playhead, 0.001f)
        assertEquals(preview.returnTime, K90dFake.position, 0.001)
        assertEquals(Long.MAX_VALUE, playback.loopBoundaryUs)
        assertTrue(K90dFake.starts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test fun stalePositionWhileBufferingIsIgnored() {
        play(loop = true)
        K90dFake.playbackState = Player.STATE_BUFFERING
        K90dFake.position = end + 0.2
        step()
        assertTrue(state.playing)
        assertEquals(0.25f, state.playhead, 0.001f)
        assertTrue(K90dFake.starts.isEmpty())
        K90dFake.position = 0.3
        K90dFake.playbackState = Player.STATE_READY
        step()
        assertEquals(0.3f, state.playhead, 0.001f)
        assertTrue(errors.isEmpty())
    }
}
