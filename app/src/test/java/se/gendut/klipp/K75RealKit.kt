package se.gendut.klipp

import android.app.Activity
import android.hardware.display.DisplayManager
import android.net.Uri
import android.view.Display
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.ExternalResource
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import se.gendut.klipp.engine.LiveLevel
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.SourcePlayback
import java.io.File

/**
 * An activity on the device's own display, as on a phone. Robolectric gives its activities the application's context,
 * which belongs to no display: Activity.getDisplay throws there, and play asks for it (DisplayRate).
 */
class K75RealActivity : Activity() {
    override fun getDisplay(): Display? =
        RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
}

/**
 * The players a test makes (and the activity they play in), released after the composition that shows them has gone and before the project closes: its
 * rule lies between the project's (order 0) and the composition's (order 2).
 */
class K75RealPlayers : ExternalResource() {
    private val programs = ArrayList<ProgramPlayback>()
    private val sources = ArrayList<SourcePlayback>()
    private val activities = ArrayList<ActivityController<K75RealActivity>>()

    fun activity(): Activity = Robolectric.buildActivity(K75RealActivity::class.java).also { activities += it }.create().get()
    fun program(): ProgramPlayback = ProgramPlayback(RuntimeEnvironment.getApplication()).also { programs += it }
    fun source(): SourcePlayback = SourcePlayback(RuntimeEnvironment.getApplication()).also { sources += it }

    override fun after() {
        programs.forEach { it.release() }
        sources.forEach { it.release() }
        activities.forEach { it.destroy() }
        LiveLevel.clear()
    }
}

/** Lets [ms] of the composition's own time pass, what was changed before it included. */
internal fun ComposeContentTestRule.k75Step(ms: Long = 100) {
    runOnUiThread { Snapshot.sendApplyNotifications() }
    mainClock.advanceTimeBy(ms)
    waitForIdle()
}

internal fun JSONObject.k75Sequence(): JSONObject = getJSONObject("sequence")
internal fun JSONObject.k75Clips(kind: String, track: Int = 0): JSONArray = k75Sequence().getJSONArray(kind).getJSONObject(track).getJSONArray("clips")
internal fun JSONObject.k75NoClips(kind: String) = k75Sequence().getJSONArray(kind).getJSONObject(0).put("clips", JSONArray())
internal fun JSONObject.k75NoCaptions() = k75Sequence().put("captions", JSONArray())

/** Project [id] written and opened. */
internal fun ProjectCoverageFixture.k75Open(id: String, media: JSONArray = JSONArray(), change: (JSONObject) -> Unit = {}) {
    write(id, media = media, change = change)
    run { openProject(id) }
    check(controller.currentId == id && controller.snapshotProject == id) { "$id didn't open: $messages" }
    messages.clear()
}

/** Files for the film's two media items: they are there (so the timeline is planned and built), but hold no video. */
internal fun ProjectCoverageFixture.k75Files(): JSONArray {
    // (linking a file is the engine's own business; the test engine only has to accept it)
    engine.answer("media.relink") { JSONObject() }
    // (the files written again for another project are changed sources: their words are dropped, and the film has none)
    engine.answer("transcript.forget") { JSONObject() }
    return JSONArray((1L..2L).map { item ->
        val f = File(context.filesDir, "k75real-$item.mp4").apply { writeText("not a video") }
        JSONObject().put("item", item).put("uri", Uri.fromFile(f).toString())
    })
}
