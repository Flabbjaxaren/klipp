package se.gendut.klipp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.ScrubHandoff
import se.gendut.klipp.engine.ScrubHandoff.Phase

@Implements(value = ProgramPlayback::class, isInAndroidSdk = false)
class K90dScrubShadow {
    companion object {
        var view by mutableStateOf(ScrubHandoff.View(0, Phase.IDLE))
    }

    @Implementation
    fun scrubSeek(sec: Double): Int {
        val id = view.request + 1
        view = ScrubHandoff.View(id, Phase.SEEKING)
        return id
    }

    @Implementation
    fun getHandoffView(): ScrubHandoff.View = view
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K90dScrubShadow::class])
class K90dScrubSyncTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private val state get() = fix.state
    private val errors = ArrayList<String>()
    private val request get() = K90dScrubShadow.view.request

    private fun ui(change: () -> Unit) {
        rule.runOnUiThread { change(); Snapshot.sendApplyNotifications() }
        rule.k75Step(180)
    }

    private fun phase(p: Phase, id: Int = request) = ui { K90dScrubShadow.view = ScrubHandoff.View(id, p) }

    private fun land(sec: Float = 1f): Int {
        K90dScrubShadow.view = ScrubHandoff.View(0, Phase.IDLE)
        fix.openFilm()
        state.playhead = 0f
        state.pictureAt = null
        val playback = players.program()
        rule.mainClock.autoAdvance = false
        val activity = players.activity()
        rule.setContent {
            CompositionLocalProvider(LocalContext provides activity) {
                PlaybackSync(fix.controller, playback, state, loopRange = { null }, loopKey = { null }, onError = { errors += it })
            }
        }
        rule.k75Step()
        ui { state.scrubFinger = true; state.playhead = sec }
        ui { state.scrubFinger = false }
        assertTrue("no scrubSeek: check land()", request > 0)
        assertNotNull("no landing", state.landing)
        return request
    }

    private fun assertDone() {
        assertNull("landing", state.landing)
        assertFalse("scrubbing", state.scrubbing)
        assertFalse("holdStill", state.holdStill)
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test fun confirmedEndsLanding() {
        land()
        phase(Phase.CONFIRMED)
        assertDone()
    }

    @Test fun twoUnconfirmedThenLateConfirmation() {
        val first = land()
        phase(Phase.UNCONFIRMED)
        assertEquals(first + 1, request)
        phase(Phase.UNCONFIRMED)
        assertEquals("no retry before its gap", first + 1, request)
        assertNotNull(state.landing)
        phase(Phase.CONFIRMED)
        assertDone()
    }

    @Test fun waitsForOverlayFrame() {
        land()
        var ready = false
        ui { state.layerAtTarget["k90d"] = { ready } }
        phase(Phase.CONFIRMED)
        assertNotNull("left before the overlay's frame", state.landing)
        ui { ready = true }
        assertDone()
    }

    @Test fun newerRequestEndsOnlyTheOldLanding() {
        val old = land()
        phase(Phase.SEEKING, old + 1)
        assertNull(state.landing)
        ui { state.playhead = 2f }
        val current = request
        assertTrue(current > old + 1)
        phase(Phase.CONFIRMED, current)
        assertNull("confirmation left a picture", state.pictureAt)
        assertEquals("confirmation caused another seek", current, request)
        assertEquals(2f, state.playhead, 0f)
    }

    @Test fun fallbackThenLateConfirmation() {
        val id = land()
        rule.mainClock.advanceTimeBy(1_000)
        rule.k75Step(180)
        assertTrue("holdStill", state.holdStill)
        assertFalse("scrubbing", state.scrubbing)
        assertNotNull(state.landing)
        assertEquals(id, request)
        phase(Phase.CONFIRMED)
        assertDone()
    }
}
