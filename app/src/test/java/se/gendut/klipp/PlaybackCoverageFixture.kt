package se.gendut.klipp

import android.net.Uri
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap

/** Small timelines for the PlaybackCoverage tests: 1280×720 at 25 fps, files that are named but never opened by the build. */
internal object PlaybackCoverageFixture {
    val uriOf: (Long) -> Uri? = { Uri.parse("file:///coverage/play/$it.mp4") }

    fun clip(id: Long, start: Double, duration: Double, item: Long = id, sourceIn: Double = 1.0, speed: Double = 1.0) =
        ClipSnap(id, item, "c$id", start, duration, sourceIn, speed, null)

    fun track(id: Long, clips: List<ClipSnap>, transitions: List<TransitionSnap> = emptyList()) =
        TrackSnap(id, "T$id", locked = false, muted = false, clips = clips, transitions = transitions)

    /** [video] from the bottom track up. Every item's file is [mediaSec] long. */
    fun snap(
        video: List<TrackSnap>, audio: List<TrackSnap> = emptyList(), mediaSec: Double = 10.0, captions: List<CaptionSnap> = emptyList(),
    ): Snapshot {
        val clips = (video + audio).flatMap { it.clips }
        val media = clips.map { it.item }.distinct().map { MediaInfo(it, "m$it.mp4", "/coverage/play/$it.mp4", mediaSec, true, true, 1280, 720, 25.0, null, null) }
        return Snapshot(0.0, 25.0, false, false, media,
            SequenceSnap(1280, 720, clips.maxOfOrNull { it.end } ?: 0.0, video, audio, captions = captions))
    }
}
