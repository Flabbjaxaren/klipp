package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The program player's rebuild key: what only the timeline's UI shows (a clip's name, color label, group and link)
 * must not rebuild the player, while everything the picture and sound are made from must.
 */
class PlaybackKeyTest {
    private val title = ClipSnap(
        id = 2, item = 11, name = "Title", start = 4.0, duration = 3.0, sourceIn = 0.0, speed = 1.0, link = null,
        text = TextSnap("Hello", 64.0, null, null, name = "look"),
    )
    private val video = ClipSnap(
        id = 1, item = 10, name = "Clip", start = 0.0, duration = 4.0, sourceIn = 1.0, speed = 1.0, link = 3,
        afx = listOf(AfxSnap(0, "eq", true, mapOf("gain" to 1.0))),
    )
    private val audio = ClipSnap(
        id = 3, item = 10, name = "Clip", start = 0.0, duration = 4.0, sourceIn = 1.0, speed = 1.0, link = 1,
        afx = listOf(AfxSnap(0, "comp", true, mapOf("ratio" to 2.0))),
    )
    private val base = Snapshot(
        0.0, 25.0, false, false, emptyList(),
        SequenceSnap(
            1920, 1080, 7.0,
            video = listOf(TrackSnap(100, "V1", false, false, listOf(video, title))),
            audio = listOf(TrackSnap(200, "A1", false, false, listOf(audio))),
        ),
    )

    private fun key(s: Snapshot) = PlaybackKey.timeline(s, "head") { id -> "file$id" }

    /** The same project with the video track's first clip changed. */
    private fun withClip(f: (ClipSnap) -> ClipSnap) = withVideo { it.copy(clips = listOf(f(it.clips[0])) + it.clips.drop(1)) }
    private fun withTitle(f: (ClipSnap) -> ClipSnap) = withVideo { it.copy(clips = listOf(it.clips[0], f(it.clips[1]))) }
    private fun withVideo(f: (TrackSnap) -> TrackSnap) = base.copy(sequence = base.sequence!!.copy(video = listOf(f(base.sequence!!.video[0]))))
    private fun withAudio(f: (TrackSnap) -> TrackSnap) = base.copy(sequence = base.sequence!!.copy(audio = listOf(f(base.sequence!!.audio[0]))))

    @Test
    fun uiMetadataDoesNotChangeKey() {
        val k = key(base)
        assertEquals("color label", k, key(withClip { it.copy(label = "Red") }))
        assertEquals("group", k, key(withClip { it.copy(group = 42) }))
        assertEquals("link removed", k, key(withClip { it.copy(link = null) }))
        assertEquals("link to another clip", k, key(withClip { it.copy(link = 99) }))
        assertEquals("clip name", k, key(withClip { it.copy(name = "Other") }))
        assertEquals("audio clip's label", k, key(withAudio { t -> t.copy(clips = t.clips.map { it.copy(label = "Blue", group = 7) }) }))
    }

    @Test
    fun avFieldsChangeKey() {
        val k = key(base)
        val changed = mapOf<String, Snapshot>(
            "item" to withClip { it.copy(item = 12) },
            "start" to withClip { it.copy(start = 0.5) },
            "duration" to withClip { it.copy(duration = 3.5) },
            "sourceIn" to withClip { it.copy(sourceIn = 1.5) },
            "speed" to withClip { it.copy(speed = 2.0) },
            "x" to withClip { it.copy(x = 10.0) },
            "y" to withClip { it.copy(y = 10.0) },
            "scale" to withClip { it.copy(scale = 120.0) },
            "rotation" to withClip { it.copy(rotation = 5.0) },
            "opacity" to withClip { it.copy(opacity = 50.0) },
            "levelDb" to withClip { it.copy(levelDb = -3.0) },
            "text" to withTitle { it.copy(text = it.text!!.copy(text = "Hi")) },
            "text look" to withTitle { it.copy(text = it.text!!.copy(name = "other look")) },
            "text size" to withTitle { it.copy(text = it.text!!.copy(size = 70.0)) },
            "text color" to withTitle { it.copy(text = it.text!!.copy(color = listOf(1f, 0f, 0f, 1f))) },
            "keyframes" to withClip { it.copy(kf = mapOf("opacity" to listOf(Kf(0, 0.0, listOf(1.0))))) },
            "afx id" to withClip { it.copy(afx = listOf(AfxSnap(0, "reverb", true, mapOf("gain" to 1.0)))) },
            "afx on" to withClip { it.copy(afx = listOf(AfxSnap(0, "eq", false, mapOf("gain" to 1.0)))) },
            "enabled" to withClip { it.copy(enabled = false) },
            "reverse" to withClip { it.copy(reverse = true) },
            "hold" to withClip { it.copy(hold = 2.0) },
            "audioStream" to withClip { it.copy(audioStream = 1) },
            "sourceChannels" to withClip { it.copy(sourceChannels = listOf(0)) },
            "layoutItem" to withClip { it.copy(layoutItem = 10) },
            "trackAfx" to withClip { it.copy(trackAfx = emptyList()) },
            "track enabled" to withVideo { it.copy(enabled = false) },
            "track muted" to withAudio { it.copy(muted = true) },
            "track solo" to withAudio { it.copy(solo = true) },
            "track volume" to withAudio { it.copy(volumeDb = -6.0) },
            "track transitions" to withVideo { it.copy(transitions = listOf(TransitionSnap(5, "cross", 3.5, 1.0, 1, 2))) },
            "track volume keyframes" to withAudio { it.copy(volKf = listOf(0.0 to -3.0)) },
            "track automation mode" to withAudio { it.copy(autoMode = "Off") },
            "track afx" to withAudio { it.copy(afx = listOf(AfxSnap(0, "limiter", true, emptyMap()))) },
            "width" to base.copy(sequence = base.sequence!!.copy(width = 1280)),
            "height" to base.copy(sequence = base.sequence!!.copy(height = 720)),
            "captions" to base.copy(sequence = base.sequence!!.copy(captions = listOf(CaptionSnap(1, 0.0, 1.0, "Hi")))),
        )
        for ((what, s) in changed) assertNotEquals(what, k, key(s))
        assertNotEquals("the item's file", k, PlaybackKey.timeline(base, "head") { id -> "proxy$id" })
        assertNotEquals("the player's own state", k, PlaybackKey.timeline(base, "other") { id -> "file$id" })
    }

    /**
     * The sequence settings the player is built from – the frame rate (the preview's frame-rate effect), the sample rate
     * (the mix's rate) and Mono/Stereo (the preview's downmix) – each rebuild it on its own: Project settings changes only
     * the frame rate or the sample rate without moving a clip, and the player kept the old composition.
     */
    @Test
    fun sequenceSettingsChangeKey() {
        val k = key(base)
        assertNotEquals("frame rate", k, key(base.copy(fps = 50.0)))
        assertNotEquals("sample rate", k, key(base.copy(sequence = base.sequence!!.copy(sampleRate = 44100))))
        assertNotEquals("mono", k, key(base.copy(sequence = base.sequence!!.copy(mix = "Mono"))))
        assertEquals("the playhead is not a setting", k, key(base.copy(playhead = 2.0)))
    }

    @Test
    fun afxParamsDoNotChangeKey() {
        val k = key(base)
        assertEquals(k, key(withClip { it.copy(afx = listOf(AfxSnap(0, "eq", true, mapOf("gain" to 5.0)))) }))
        val track = withAudio { it.copy(afx = listOf(AfxSnap(0, "limiter", true, mapOf("ceiling" to -1.0)))) }
        assertEquals(key(track), key(withAudio { it.copy(afx = listOf(AfxSnap(0, "limiter", true, mapOf("ceiling" to -3.0)))) }))
    }
}
