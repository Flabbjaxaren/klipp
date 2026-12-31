package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A late answer from the system's microphone question must never start a recording the user no longer asked for. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi",
    shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class],
)
class K90AppVoiceTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    /** Only the RECORD_AUDIO question is the system's; every other launch is ignored. */
    private class Phone : ActivityResultRegistryOwner {
        val open = mutableListOf<Int>()
        var asked = 0
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.RequestPermission &&
                    (input as? String) == android.Manifest.permission.RECORD_AUDIO
                ) { open += requestCode; asked++ }
            }
        }
        fun answer(granted: Boolean) {
            assertEquals(1, open.size)
            assertTrue(activityResultRegistry.dispatchResult(open.removeAt(0), granted))
        }
    }

    private val phone = Phone()
    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }
    private val toaster = Toaster()

    private fun open(name: String, locked: Boolean = false, occupied: Boolean = false) = film.k75Open(name) { movie ->
        movie.put("media", org.json.JSONArray())
        movie.k75NoClips("video")
        if (!occupied) movie.k75NoClips("audio")
        movie.k75NoCaptions()
        if (locked) movie.k75Track(0).put("locked", true)
    }

    private fun start(locked: Boolean = false, occupied: Boolean = false) {
        open("empty", locked, occupied)
        val ui = AppUi()
        rule.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides phone,
            ) { KlippTheme { KlippApp(film.state, ui, film.controller, toaster) } }
        }
        app.settle()
        assertEquals("empty", film.controller.currentId)
    }

    private fun count(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().size
    private fun click(tag: String) {
        rule.onNodeWithTag(tag).performClick()
        if (!rule.mainClock.autoAdvance) rule.mainClock.advanceTimeBy(80)
        app.settle()
    }
    private fun openVoice() {
        if (count("voStart") + count("voCancel") + count("voStop") > 0) return
        click("add:voice")
        if (!rule.mainClock.autoAdvance) hold(400)
        click("voTrack:0") // The default is A2. Our locked and occupied track is A1.
    }
    private fun closeSheet() = click("sheet:done")
    private fun answer(granted: Boolean) {
        if (granted) rule.mainClock.autoAdvance = false // Stop before the recorder can start.
        rule.runOnUiThread { phone.answer(granted) }
        app.settle()
    }
    private fun hold(ms: Long = 1_000) { rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() } // < 3 x 700 ms
    private fun assertNothingRunning() {
        assertEquals(0, count("voCancel"))
        assertEquals(0, count("voStop"))
        assertEquals(1, count("voStart"))
    }

    @Test fun grantedAnswerStartsCountdownAndCancelLeavesNothing() {
        start(); openVoice()
        click("voStart")
        assertEquals(1, phone.open.size)
        answer(true); hold()
        assertEquals(1, count("voCancel"))
        assertEquals(0, count("voStop")) // recorder.start not reached
        click("voCancel")
        assertNothingRunning()
    }

    @Test fun deniedAnswerStartsNothingAndRetryAsksAgain() {
        start(); openVoice()
        click("voStart"); answer(false)
        assertEquals(Str.t(R.string.app_mic_permission), toaster.message)
        assertNothingRunning()
        click("voStart")
        assertEquals(2, phone.asked)
        answer(true); hold()
        assertEquals(1, count("voCancel"))
        click("voCancel")
        assertNothingRunning()
    }

    @Test fun lockedTrackNeverAsks() {
        start(locked = true); openVoice()
        click("voStart")
        assertEquals(0, phone.asked)
        assertEquals(1, count("voNotice"))
        assertNothingRunning()
    }

    @Test fun onlyOneLaunchOutstandingAtATime() {
        start(); openVoice()
        click("voStart"); click("voStart")
        assertEquals(1, phone.open.size)
        assertEquals(1, phone.asked)
    }

    @Test fun aMissingReplyDoesNotBlockTheNextVisitOrAnswerItsQuestion() {
        start(); openVoice(); click("voStart")
        closeSheet(); openVoice(); click("voStart")
        assertEquals(2, phone.open.size)
        val old = phone.open.removeAt(0)
        assertTrue(old != phone.open.single())
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { phone.activityResultRegistry.dispatchResult(old, true) }
        hold(200)
        assertNothingRunning()
        answer(true); hold()
        assertEquals(1, count("voCancel"))
        click("voCancel")
        assertNothingRunning()
    }

    @Test fun lateAnswerAfterRestoreStartsNothing() {
        start(); openVoice()
        click("voStart")
        val before = film.controller.projectEpoch
        film.run { restore() }
        assertTrue(film.controller.projectEpoch > before) // same project, new projectEpoch
        app.settle()
        answer(true); hold()
        openVoice()
        assertNothingRunning()
    }

    @Test fun lateAnswerAfterCloseStartsNothing() {
        start(); openVoice()
        click("voStart")
        closeSheet()
        assertEquals(0, count("voiceSheet"))
        answer(true); hold()
        assertEquals(0, count("voCancel"))
        openVoice()
        assertNothingRunning()
    }

    @Test fun lateAnswerFromEarlierSheetSessionIgnoredAfterReopen() {
        start(); openVoice()
        click("voStart")
        closeSheet()
        assertEquals(0, count("voiceSheet"))
        openVoice() // a new sheet session, nothing asked in it
        answer(true); hold()
        assertNothingRunning()
    }

    @Test fun lateAnswerAfterSwitchingToLockedProjectStartsNothing() {
        start(); openVoice()
        click("voStart")
        open("other", locked = true) // switching: the track is locked there
        app.settle()
        answer(true); hold()
        openVoice()
        assertEquals(0, count("voCancel"))
        assertEquals(0, count("voStop"))
    }

    @Test fun plainRecompositionDoesNotRevokeTheAnswer() {
        start(); openVoice()
        click("voStart")
        rule.runOnUiThread { film.state.magnetic = !film.state.magnetic }
        app.settle()
        assertEquals(1, phone.open.size)
        answer(true); hold()
        assertEquals(1, count("voCancel"))
        click("voCancel")
        assertNothingRunning()
    }

    @Test fun changingTrackWhileWaitingDoesNotRecordOnTheNewTrack() {
        start(); openVoice()
        click("voStart")
        click("voTrack:1")
        answer(true); hold()
        assertNothingRunning()
    }

    @Test fun userMaySelectAnotherTrackWhenTheFirstIsLocked() {
        start(locked = true); openVoice()
        click("voTrack:1")
        assertEquals(0, count("voNotice"))
        click("voStart"); answer(true); hold()
        assertEquals(1, count("voCancel"))
        click("voCancel")
        assertNothingRunning()
    }

    @Test fun permissionAlreadyGrantedSkipsTheQuestion() {
        start(); openVoice()
        org.robolectric.Shadows.shadowOf(rule.activity.application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        rule.mainClock.autoAdvance = false
        click("voStart"); hold()
        assertEquals(0, phone.asked)
        assertEquals(1, count("voCancel"))
        click("voCancel")
        assertNothingRunning()
    }

    @Test fun noticeDependsOnTheSelectedTrackAndMagneticMode() {
        start(occupied = true)
        rule.runOnUiThread { film.state.magnetic = false; film.state.playhead = 0f }
        openVoice()
        assertEquals(1, count("voNotice"))
        click("voTrack:1")
        assertEquals(0, count("voNotice"))
        click("voTrack:0")
        assertEquals(1, count("voNotice"))
        rule.runOnUiThread { film.state.magnetic = true }
        app.settle()
        assertEquals(0, count("voNotice"))
        assertEquals(0, phone.asked)
    }
}
