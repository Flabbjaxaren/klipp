package se.gendut.klipp

import android.net.Uri
import se.gendut.klipp.engine.ClipSnap

/**
 * Where a background analysis's result may land. Stabilization, tracking, mask, pin, reframe and speech run for
 * seconds to minutes in jobs of their own that outlive the project they were started in, and their results are
 * addressed by the engine's clip and media numbers – which every project hands out from 1, and Undo hands out again.
 * A stabilization started in one project was written onto the next project's clip with the same number, a transcript
 * onto its media item, captions replaced its auto captions track. A result lands now only in the same project load
 * (the controller's [se.gendut.klipp.engine.ProjectController.projectEpoch], the grades' [GradeState.session]) and on
 * a clip that is still the one it was made for; and leaving a project stops the analyses ([leaveProjectAnalyses]).
 */
internal object AnalysisGuard {
    /** The project load a result was made in ([then], null = no such check) is still the open one ([now]). */
    fun sameLoad(then: Long?, now: Long): Boolean = then == null || then == now

    /** The media item still plays the file it was analysed from (an item number reused after an Undo plays another). */
    fun sameFile(then: Uri?, now: Uri?): Boolean = then != null && then == now

    /**
     * The clip is still the one the work was done on: the same media item and file. Results in source time
     * (stabilization, window and mask tracks) still fit after a trim.
     */
    fun sameSource(was: ColorClip, now: ColorClip?): Boolean =
        now != null && sameFile(was.uri, now.uri) && (was.item < 0 || now.item < 0 || was.item == now.item)

    /**
     * Timeline-timed results (reframe keyframes): also where the clip begins and how its source runs. A trim at the end
     * keeps them (the keyframes after it are not reached).
     */
    fun sameTiming(was: ClipSnap, now: ClipSnap?): Boolean =
        now != null && now.item == was.item && now.start == was.start && now.sourceIn == was.sourceIn && now.speed == was.speed && now.reverse == was.reverse
}

/**
 * The project is being left (another one opened or a new one made): the analyses running for it stop – their results
 * would not be kept – and what they show of it (messages, tracked points, the person chosen) goes, so none of it is
 * shown on, or applied to, the next project's clip with the same number. Model downloads go on (they belong to no
 * project). The guards in [AnalysisGuard] remain: a result already on its way is still turned away there.
 */
internal fun leaveProjectAnalyses() {
    se.gendut.klipp.engine.AutoCaptions.leave()
    TrackService.leave()
    StabService.leave()
    MaskTrackService.leave()
    PinTrackService.leave()
    AutoReframe.leave()
    FollowPerson.leave()
}
