package se.gendut.klipp

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.mix.ContinuousPreview
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The app's effects ask the player, which takes calls on the main thread only. In the tests' older Compose rule a state
 * change told from a worker woke them on that worker, now and then: "Player is accessed on the wrong thread".
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class AppEffectThreadTest {
    /** The process's number, put back when the composition that follows it has gone (so it lies outside [rule]). */
    @get:Rule(order = 0) val revision = object : ExternalResource() {
        private var had = 0
        override fun before() { had = ContinuousPreview.revision }
        override fun after() { ContinuousPreview.revision = had }
    }
    @get:Rule(order = 1) val globals = K75AppGlobals()
    @get:Rule(order = 2) val film = ProjectCoverageFixture()
    @get:Rule(order = 3) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    @Test fun aChangeToldFromAWorkerIsTakenInOnTheMainThread() {
        film.openFilm()
        val took = CopyOnWriteArrayList<Thread>()
        rule.setContent {
            // (the app follows the same number, and refreshes the player when it changes)
            LaunchedEffect(Unit) { snapshotFlow { ContinuousPreview.revision }.collect { took += Thread.currentThread() } }
            KlippTheme { KlippApp(film.state, app.ui, film.controller) }
        }
        app.settle()
        took.clear()
        val wrong = AtomicReference<Throwable>()
        val worker = thread(isDaemon = true, name = "revision worker") {
            try {
                ContinuousPreview.revision++
                Snapshot.sendApplyNotifications()
            } catch (e: Throwable) {
                wrong.set(e)
            }
        }
        worker.join(10_000)
        assertFalse("the worker never finished", worker.isAlive)
        wrong.get()?.let { throw AssertionError("the change failed on the worker", it) }
        // (a player asked on the wrong thread throws in the app's effect, which fails the test here)
        app.settle()
        assertEquals(setOf(Looper.getMainLooper().thread), took.toSet())
    }
}
