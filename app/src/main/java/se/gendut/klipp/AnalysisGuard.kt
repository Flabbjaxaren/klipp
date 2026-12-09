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
    /**
     * Auto reframe and Follow person need moving video: a freeze frame ([hold], its source time) shows one picture the
     * whole clip, and they analysed the moving stretch of the file behind it instead – keyframes for frames never shown.
     * The reason to show, or null when the clip may be analysed. Asked by the buttons and again when the jobs start.
     */
    fun reframeBlocked(hold: Double?): String? = if (hold != null) Str.t(R.string.analysis_freeze_frame) else null

    /** The project load a result was made in ([then], null = no such check) is still the open one ([now]). */
    fun sameLoad(then: Long?, now: Long): Boolean = then == null || then == now

    /** The media item still plays the file it was analysed from (an item number reused after an Undo plays another). */
    fun sameFile(then: Uri?, now: Uri?): Boolean = then != null && then == now

    /**
     * The content behind the address is still the one analysed: the source's generation ([se.gendut.klipp.engine.SourceIds],
     * F08) when the work began ([then]; null or −1 = not known) is the one now – a file replaced at the same address with
     * other bytes is another file.
     */
    fun sameContent(then: Int?, now: Int): Boolean = then == null || then < 0 || now < 0 || then == now

    /** [file] with its content's generation, for [sameFile] checks that a replaced file at the same address fails. */
    fun stamped(file: Uri, gen: Int): Uri = file.buildUpon().fragment("klipp-g$gen").build()

    /**
     * The clip is still the one the work was done on: the same media item and file. Results in source time
     * (stabilization, window and mask tracks) still fit after a trim.
     */
    fun sameSource(was: ColorClip, now: ColorClip?): Boolean =
        now != null && sameFile(was.uri, now.uri) && (was.item < 0 || now.item < 0 || was.item == now.item) &&
            // (the same address with another content – the file replaced while it was analysed, F08)
            sameContent(was.gen, now.gen)

    /**
     * Timeline-timed results (reframe keyframes): the clip still begins where it did and runs its source the same way –
     * the same speed and direction from the same source point: a forward clip's [ClipSnap.sourceIn], a reversed clip's
     * out point (sourceIn + duration · speed, which it counts down from), so a ripple trim of a reversed clip's In edge
     * (start and sourceIn kept, the out point moved) does not take keys placed for other frames – and the same freeze
     * frame. A trim at the end keeps them (the keyframes after it are not reached), also a reversed clip's.
     */
    fun sameTiming(was: ClipSnap, now: ClipSnap?): Boolean =
        now != null && now.item == was.item && now.start == was.start && now.speed == was.speed &&
            now.reverse == was.reverse && now.hold == was.hold && kotlin.math.abs(anchor(now) - anchor(was)) < ANCHOR_SLACK

    /**
     * A reframe's target ([sameTiming]) also still plays the file it was analysed from ([file], null = no such check;
     * [nowFile] = the item's file now): a relink keeps the item's number but plays another file.
     */
    fun sameReframeTarget(was: ClipSnap, file: Uri?, now: ClipSnap?, nowFile: Uri?): Boolean =
        (file == null || sameFile(file, nowFile)) && sameTiming(was, now)

    /** The source time a clip's keys are placed from (see [ClipSnap.keyTimeAt]). */
    private fun anchor(c: ClipSnap): Double = if (c.reverse) c.sourceIn + c.duration * kotlin.math.abs(c.speed) else c.sourceIn

    /** Rounding between the engine's ticks and these seconds – far below a frame. */
    private const val ANCHOR_SLACK = 1e-4
}

/**
 * Which files show the same frames, for [AnalysisGuard.sameReframeTarget]: a RAW clip's develop replaced by another
 * develop of the same source – a MotionCam quick develop by its full one when that is done (on its own, in the
 * background), a develop at other RAW settings – keeps the clip, its length and timing; only the picture's quality or
 * look differs, so a face found in the one is where it is in the other. Each such file is traced back to the file it
 * took over from ([identity]); any other file (a relink by the person, a placeholder's card) stays its own.
 */
internal class SameFrames {
    private val from = java.util.concurrent.ConcurrentHashMap<Uri, Uri>()

    /**
     * [new] took [old]'s place as a develop of the same source. A placeholder ([se.gendut.klipp.engine.Placeholder]:
     * one still picture, the clip's middle frame) did not show the clip's frames: its develop is a file of its own.
     */
    fun replaced(old: Uri, new: Uri) {
        if (se.gendut.klipp.engine.Placeholder.isPlaceholder(old)) return
        val id = identity(old) ?: return
        if (id == new) from.remove(new) else from[new] = id
    }

    /** The file [u] counts as for an analysis: the first develop in its line, or [u] itself. */
    fun identity(u: Uri?): Uri? = u?.let { from[it] ?: it }

    fun clear() = from.clear()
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
