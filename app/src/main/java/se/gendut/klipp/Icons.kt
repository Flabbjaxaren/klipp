package se.gendut.klipp

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Line icons (24×24, 2 px stroke) – the same shapes as in the design mockup. */
object Ic {
    private fun stroke(name: String, vararg paths: String): ImageVector = shifted(name, 0f, 0f, *paths)

    /**
     * A line icon moved by ([dx], [dy]) so its shape sits in the middle of the 24×24 box (buttons center the box, so an
     * off-center shape looks misplaced). IconCenteringTest measures every icon.
     */
    private fun shifted(name: String, dx: Float, dy: Float, vararg paths: String): ImageVector {
        val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        b.addGroup(translationX = dx, translationY = dy)
        for (p in paths) {
            b.addPath(
                pathData = addPathNodes(p),
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        b.clearGroup()
        return b.build()
    }

    private fun filled(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.White))
            .build()

    val Back = stroke("back", "M15 18l-6-6 6-6")
    val Close = stroke("close", "M6 6l12 12M18 6L6 18")
    val Folder = stroke("folder", "M3 7a2 2 0 012-2h4l2 2h8a2 2 0 012 2v8a2 2 0 01-2 2H5a2 2 0 01-2-2z")
    val Lock = stroke("lock", "M6 11h12v9H6z", "M8.5 11V8a3.5 3.5 0 017 0v3")
    /** Film strip (spektrafilm). */
    val Film = stroke("film", "M5 3h14v18H5z", "M9 3v18", "M15 3v18", "M5 7.5h4", "M5 12h4", "M5 16.5h4", "M15 7.5h4", "M15 12h4", "M15 16.5h4")
    val Eye = stroke("eye", "M3 12s3.5-6 9-6 9 6 9 6-3.5 6-9 6-9-6-9-6z", "M12 9a3 3 0 1 1 0 6a3 3 0 1 1 0 -6z")
    /** On/off (disabled clip). */
    val Tag = stroke("tag", "M3 12V4a1 1 0 011-1h8l9 9-9 9z", "M7.5 7.5h.01")
    val Power = shifted("power", 0f, 1.3f, "M12 3v8", "M7 6.5a7 7 0 1010 0")
    val Speaker = shifted("speaker", 1f, 0f, "M4 9h4l5-4v14l-5-4H4z", "M16.5 9a4 4 0 010 6")
    val SpeakerOff = shifted("speakeroff", -0.5f, 0f, "M4 9h4l5-4v14l-5-4H4z", "M16 9.5l5 5", "M21 9.5l-5 5")
    val Gear = stroke("gear",
        "M18.97 10.21L21.49 10.56L21.49 13.44L18.97 13.79L18.20 15.67L19.73 17.69L17.69 19.73L15.67 18.20L13.79 18.97L13.44 21.49L10.56 21.49L10.21 18.97L8.33 18.20L6.31 19.73L4.27 17.69L5.80 15.67L5.03 13.79L2.51 13.44L2.51 10.56L5.03 10.21L5.80 8.33L4.27 6.31L6.31 4.27L8.33 5.80L10.21 5.03L10.56 2.51L13.44 2.51L13.79 5.03L15.67 5.80L17.69 4.27L19.73 6.31L18.20 8.33z",
        "M12 9a3 3 0 1 1 0 6a3 3 0 1 1 0 -6z")
    val EyeOff = stroke("eyeoff", "M3 12s3.5-6 9-6 9 6 9 6-3.5 6-9 6-9-6-9-6z", "M4 4l16 16")
    val Trim = stroke("trim", "M8 4v16", "M16 4v16", "M4 9l4 3-4 3", "M20 9l-4 3 4 3")
    val Undo = shifted("undo", 0f, 0.5f, "M9 14L4 9l5-5", "M4 9h11a5 5 0 010 10h-3")
    val Redo = shifted("redo", 0f, 0.5f, "M15 14l5-5-5-5", "M20 9H9a5 5 0 000 10h3")
    val Play = filled("play", "M8 5v14l11-7z")
    val PlayCaption = filled("playCaption", "M2 5h2v14H2zM8 5v14l10-7zM20 5h2v14h-2z")
    val Pause = filled("pause", "M7 5h4v14H7zM13 5h4v14h-4z")
    val Prev = stroke("prev", "M17 6l-7 6 7 6", "M7 6v12")
    val Next = stroke("next", "M7 6l7 6-7 6", "M17 6v12")
    /** Two arrows round a loop: playback starts again at the start. */
    val Loop = stroke("loop", "M17 2l4 4-4 4", "M3 11V9a3 3 0 0 1 3-3h15", "M7 22l-4-4 4-4", "M21 13v2a3 3 0 0 1-3 3H3")
    val MarkIn = shifted("in", 4.5f, 0f, "M9 4H6v16h3")
    val MarkOut = shifted("out", -4.5f, 0f, "M15 4h3v16h-3")
    val Select = shifted("select", 0f, 1f, "M5 3l14 8-6 2-3 6z")
    val Ripple = shifted("ripple", -1f, 0f, "M8 4v16", "M14 8l4 4-4 4")
    val Razor = shifted("razor", 0.5f, 0f, "M6 3a3 3 0 1 0 0.01 0", "M6 15a3 3 0 1 0 0.01 0", "M8.5 7.5L20 18", "M8.5 16.5L20 6")
    val Plus = stroke("plus", "M12 5v14", "M5 12h14")
    val Media = stroke("media", "M6 5h12a3 3 0 013 3v8a3 3 0 01-3 3H6a3 3 0 01-3-3V8a3 3 0 013-3z", "M3 9h18")
    /** Overwrite (the source monitor's edit buttons): the lines the edit page had. */
    val Overwrite = stroke("overwrite", "M4 7h16", "M4 12h16", "M4 17h16")
    /** The edit page: clips on two tracks of a timeline (three lines read as a menu). */
    val Edit = stroke("edit", "M4.5 5H10.5A1.5 1.5 0 0 1 12 6.5V8.5A1.5 1.5 0 0 1 10.5 10H4.5A1.5 1.5 0 0 1 3 8.5V6.5A1.5 1.5 0 0 1 4.5 5Z", "M16.5 5H19.5A1.5 1.5 0 0 1 21 6.5V8.5A1.5 1.5 0 0 1 19.5 10H16.5A1.5 1.5 0 0 1 15 8.5V6.5A1.5 1.5 0 0 1 16.5 5Z", "M8.5 14H15.5A1.5 1.5 0 0 1 17 15.5V17.5A1.5 1.5 0 0 1 15.5 19H8.5A1.5 1.5 0 0 1 7 17.5V15.5A1.5 1.5 0 0 1 8.5 14Z")
    /** A pencil: writing by hand. */
    val Pencil = stroke("pencil", "M4 20l1-5L16 4l4 4L9 19z", "M13.5 6.5l4 4")
    val Color_ = stroke("color", "M12 3a9 9 0 1 0 0.01 0", "M12 3v18")
    val Audio = stroke("audio", "M4 10v4", "M8 6v12", "M12 9v6", "M16 4v16", "M20 10v4")
    /** A sound to add (a note) – apart from the Sound mode's waveform. */
    val Note = shifted("note", 0.25f, 0.63f, "M9 17V5l11-2v12", "M9 9l11-2", "M3.5 17a2.75 2.75 0 105.5 0a2.75 2.75 0 10-5.5 0", "M14.5 15a2.75 2.75 0 105.5 0a2.75 2.75 0 10-5.5 0")
    val Text = stroke("text", "M5 6V4h14v2", "M12 4v16", "M9 20h6")
    val Delete = stroke("delete", "M4 7h16", "M10 11v6", "M14 11v6", "M6 7l1 13h10l1-13", "M9 7V4h6v3")
    val Split = stroke("split", "M12 3v18", "M8 8l-4 4 4 4", "M16 8l4 4-4 4")
    val Marker = stroke("marker", "M6 3h12v13l-6 5-6-5z")
    val Magnet = shifted("magnet", 0f, 1.5f, "M5 3h4v8a3 3 0 006 0V3h4v8a7 7 0 01-14 0z", "M5 7h4", "M15 7h4")
    val Link = stroke("link", "M10 14a4 4 0 005.7 0l3-3a4 4 0 00-5.7-5.7l-1 1", "M14 10a4 4 0 00-5.7 0l-3 3a4 4 0 005.7 5.7l1-1")
    /** A link broken in two (a disconnected clip). */
    val Unlink = stroke("unlink", "M9 15l-1.5 1.5a3.5 3.5 0 01-5-5L4 10", "M15 9l1.5-1.5a3.5 3.5 0 015 5L20 14", "M8 3v3", "M3 8h3", "M16 21v-3", "M21 16h-3")
    /** Four ways (the position tool). */
    val Position = stroke("position", "M12 3v18", "M3 12h18", "M9 6l3-3 3 3", "M9 18l3 3 3-3", "M6 9l-3 3 3 3", "M18 9l3 3-3 3")
    /** The storyline with a clip hanging above it (the magnetic timeline). */
    val Storyline = shifted("storyline", 0f, 1f, "M3 16h18", "M7 6h7v4H7z", "M10 10v6")
    /** Up out of the storyline (lift). */
    val LiftUp = shifted("liftUp", 0f, -0.5f, "M12 17V5", "M7 10l5-5 5 5", "M5 20h14")
    /** Down into the storyline (overwrite to primary). */
    val DropDown = stroke("dropDown", "M12 4v12", "M7 11l5 5 5-5", "M5 20h14")
    val Crop = stroke("crop", "M6 2v16h16", "M2 6h16v16")
    val Mic = stroke("mic", "M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z", "M5 11a7 7 0 0 0 14 0", "M12 18v3", "M9 21h6")
    val Check = stroke("check", "M5 12l5 5 9-10")
    val Copy = stroke("copy", "M9 9h10a2 2 0 012 2v8a2 2 0 01-2 2H9a2 2 0 01-2-2v-8a2 2 0 012-2z", "M15 9V5a2 2 0 00-2-2H5a2 2 0 00-2 2v8a2 2 0 002 2h2")
    val NextEdit = stroke("nextedit", "M4 6l7 6-7 6", "M12 6l7 6-7 6", "M20 5v14")
    val PrevEdit = stroke("prevedit", "M20 6l-7 6 7 6", "M12 6l-7 6 7 6", "M4 5v14")
    /** More (a menu of the rest). */
    val More = stroke("more", "M5 12h.01", "M12 12h.01", "M19 12h.01")
    /** More for one item in a list (the dots stand on each other). */
    val MoreVert = stroke("morevert", "M12 5h.01", "M12 12h.01", "M12 19h.01")
    /** Export: out of the box, upwards. */
    /** Three points joined: send a finished file on. */
    val Share = stroke("share", "M18 8a2.6 2.6 0 1 0 0-5.2 2.6 2.6 0 0 0 0 5.2z", "M6 14.6a2.6 2.6 0 1 0 0-5.2 2.6 2.6 0 0 0 0 5.2z", "M18 21.2a2.6 2.6 0 1 0 0-5.2 2.6 2.6 0 0 0 0 5.2z", "M8.3 10.7l7.4-4", "M8.3 13.3l7.4 4")
    val File = stroke("file", "M6 3h8l4 4v14H6z", "M14 3v5h4")
    val Export = shifted("export", 0f, 0.5f, "M12 15V4", "M7 9l5-5 5 5", "M5 19h14")
    val Speed = stroke("speed", "M12 5a8 8 0 1 0 0.01 0", "M12 13l4-4", "M10 3h4")
    val Sliders = stroke("sliders", "M4 7h10", "M18 7h2", "M16 5v4", "M4 17h4", "M12 17h8", "M10 15v4")
    val Fade = stroke("fade", "M3 19L12 5l9 14", "M7.5 12h9")
    /** A transition between two clips: two halves meeting at the edit point (a bow tie). */
    val Transition = stroke("transition", "M4 6l8 6-8 6z", "M20 6l-8 6 8 6z")
    val Subs = stroke("subs", "M4 6h16v12H4z", "M7 14h4", "M13 14h4", "M7 11h10")
    val Stopwatch = stroke("stopwatch", "M12 7a7 7 0 1 0 0.01 0", "M12 14V10", "M10 3h4", "M12 3v4")
    val KfPrev = shifted("kfprev", 0.5f, 0f, "M14 7l-5 5 5 5")
    val KfNext = shifted("kfnext", -0.5f, 0f, "M10 7l5 5-5 5")
    val Diamond = stroke("diamond", "M12 5l7 7-7 7-7-7z")
    /** The keyframe before: back to a diamond. */
    val KeyPrev = stroke("keyprev", "M9 7l-5 5 5 5", "M16.5 9l3 3-3 3-3-3z")
    /** The keyframe after: on to a diamond. */
    val KeyNext = stroke("keynext", "M15 7l5 5-5 5", "M7.5 9l3 3-3 3-3-3z")
    /** Fit the view to the keyframes: a curve between two brackets (not corners – those are for a bigger view). */
    val FitKeys = stroke("fitkeys", "M4 5v14", "M20 5v14", "M8 16c4 0 4-8 8-8")
    /** The curve over the whole sheet: arrows out to two corners. */
    val FillSheet = stroke("fillsheet", "M14 4h6v6", "M10 20H4v-6", "M20 4l-6 6", "M4 20l6-6")
    /** A curve: the graph of a property's values. */
    val Curve = stroke("curve", "M4 18c8 0 8-12 16-12")
    /** Sync by sound: two waveforms lined up on a common line. */
    val SyncAudio = stroke("syncaudio", "M4 9v-2", "M7 10v-6", "M10 9v-2", "M14 17v-2", "M17 18v-6", "M20 17v-2", "M12 3v18")
    /** The volume line: a level line with two keyframes. */
    val VolLine = shifted("volline", 0f, -0.5f, "M3 16h4l5-7h9", "M7 13.5l2.5 2.5-2.5 2.5-2.5-2.5z", "M12 6.5l2.5 2.5-2.5 2.5-2.5-2.5z")
    /** Pre-render (lightning bolt). */
    val Bolt = shifted("bolt", 0.5f, 0f, "M13 3L5 14h6l-1 7 8-11h-6z")
    val Center = stroke("center", "M12 3v18", "M6 9l-3 3 3 3", "M18 9l3 3-3 3", "M9 3h6")
    /** Lines of text set to the left, the middle and the right. */
    val AlignLeft = stroke("alignleft", "M4 6h16", "M4 12h10", "M4 18h16")
    val AlignCenter = stroke("aligncenter", "M4 6h16", "M7 12h10", "M4 18h16")
    val AlignRight = stroke("alignright", "M4 6h16", "M10 12h10", "M4 18h16")
    // color mode
    val Wheels = stroke("wheels", "M12 3a9 9 0 1 0 0.01 0", "M14.5 9.5a1.5 1.5 0 1 0 0.01 0")
    val Graph = stroke("graph", "M3 4v16h18", "M6 16c5 0 5-9 12-9")
    val Curves = stroke("curves", "M4 4h16v16H4z", "M4 20c6 0 4-12 16-16")
    val Cube = stroke("cube", "M12 3l8 4.5v9L12 21l-8-4.5v-9z", "M4 7.5l8 4.5 8-4.5", "M12 12v9")
    val Dropper = shifted("dropper", -0.58f, 0.58f, "M19.5 4.5a2.1 2.1 0 0 0-3 0L14 7l3 3 2.5-2.5a2.1 2.1 0 0 0 0-3z", "M15 8l-9.5 9.5L5 19l1.5-.5L16 9")
    val Window = stroke("window", "M12 4c4.4 0 8 3.6 8 8s-3.6 8-8 8-8-3.6-8-8 3.6-8 8-8z", "M12 8c2.2 0 4 1.8 4 4s-1.8 4-4 4-4-1.8-4-4 1.8-4 4-4z")
    val Paste = shifted("paste", 0f, -0.5f, "M9 4h6v3H9z", "M15 5h2a2 2 0 012 2v12a2 2 0 01-2 2H7a2 2 0 01-2-2V7a2 2 0 012-2h2")
    val Layers = shifted("layers", 0f, 0.5f, "M12 4l9 5-9 5-9-5z", "M3 14l9 5 9-5")
    val Reset = stroke("reset", "M4 12a8 8 0 1 0 2.3-5.7", "M4 4v4h4")
    val Target = stroke("target", "M12 4a8 8 0 1 0 0.01 0", "M12 2v4", "M12 18v4", "M2 12h4", "M18 12h4", "M12 11a1 1 0 1 0 0.01 0")
    /** A face (head outline, eyes, smile) – face following. */
    val Face = stroke("face", "M12 3a8 9 0 1 0 0.01 0", "M9 10.5v0.5", "M15 10.5v0.5", "M9 15.5c1.8 1.5 4.2 1.5 6 0")
    val Person = stroke("person", "M12 3.5a3.5 3.5 0 1 0 0.01 0", "M5 21v-2a7 7 0 0 1 14 0v2")
    val Waveform = stroke("waveform", "M3 5v14h18", "M6 14l3-6 3 8 3-10 3 6")
    val Parade = stroke("parade", "M3 5v14h18", "M7 9v7", "M12 7v9", "M17 11v5")
    val Vectorscope = stroke("vectorscope", "M12 3a9 9 0 1 0 0.01 0", "M12 7v10", "M7 12h10")
    val ChevronDown = stroke("chevdown", "M6 9l6 6 6-6")
    val ChevronRight = stroke("chevright", "M9 6l6 6-6 6")
    val Minus = stroke("minus", "M5 12h14")
    val Download = shifted("download", 0f, 0.5f, "M12 4v11", "M7 10l5 5 5-5", "M5 19h14")
    val Freeze = stroke("freeze", "M12 3v18", "M4.2 7.5l15.6 9", "M4.2 16.5l15.6-9", "M9.5 4.5L12 6l2.5-1.5", "M9.5 19.5L12 18l2.5 1.5")
    val Reverse = shifted("reverse", -1f, 0f, "M19 7l-5 5 5 5", "M12 7l-5 5 5 5")
    val Group = stroke("group", "M4 5h10v8H4z", "M10 11h10v8H10z")
    val Ungroup = stroke("ungroup", "M3 4h8v7H3z", "M13 13h8v7h-8z")
    /** Transcript (a page with lines of text). */
    val Transcript = shifted("transcript", -0.5f, 0f, "M6 3h9l4 4v14H6z", "M9 10h6", "M9 14h7", "M9 18h4")
    val Search = stroke("search", "M10.5 4a6.5 6.5 0 1 0 0.01 0", "M15.5 15.5L20 20")
    /** A tip (light bulb). */
    val Bulb = stroke("bulb", "M9 18h6", "M10 21h4", "M12 3a6 6 0 0 0-3.5 10.9V16h7v-2.1A6 6 0 0 0 12 3z")
    val Still = stroke("still", "M4 7h3l2-2h6l2 2h3v12H4z", "M12 10a3 3 0 1 0 0.01 0")
    val Fullscreen = stroke("fullscreen", "M4 9V4h5", "M20 9V4h-5", "M4 15v5h5", "M20 15v5h-5")
    /** A phone with the bands an app's buttons and text cover (the safe zones over the picture). */
    val SafeZone = stroke("safezone", "M8 2h8a2 2 0 012 2v16a2 2 0 01-2 2H8a2 2 0 01-2-2V4a2 2 0 012-2z", "M9 6h6", "M9 18h4", "M15 11v4")
    /** Four tiles: the gallery. */
    val Grid = stroke(
        "grid", "M5 3h4a2 2 0 012 2v4a2 2 0 01-2 2H5a2 2 0 01-2-2V5a2 2 0 012-2z", "M15 3h4a2 2 0 012 2v4a2 2 0 01-2 2h-4a2 2 0 01-2-2V5a2 2 0 012-2z",
        "M5 13h4a2 2 0 012 2v4a2 2 0 01-2 2H5a2 2 0 01-2-2v-4a2 2 0 012-2z", "M15 13h4a2 2 0 012 2v4a2 2 0 01-2 2h-4a2 2 0 01-2-2v-4a2 2 0 012-2z",
    )
    /** Rows with a dot each: a list. */
    val ListView = stroke("listview", "M9 6h11", "M9 12h11", "M9 18h11", "M4.5 6h0.01", "M4.5 12h0.01", "M4.5 18h0.01")
    /** A picture split in two: compare. */
    val Compare = stroke("compare", "M5 5h14a2 2 0 012 2v10a2 2 0 01-2 2H5a2 2 0 01-2-2V7a2 2 0 012-2z", "M12 3v18")
    /** A circled i: a clip's details. */
    val Info = stroke("info", "M12 3a9 9 0 110 18a9 9 0 010-18z", "M12 11v6", "M12 7.5h0.01")
    /** A wave: the scopes. */
    val Scope = shifted("scope", 0f, -1f, "M3 18c3 0 3-10 6-10s3 7 6 7 3-4 6-4")
}
