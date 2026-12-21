package se.gendut.klipp.engine

import kotlin.math.abs

/** What Paste attributes takes from the copied clip. */
data class PasteWhat(
    /** Position, scale and rotation (with their keyframes). */
    val motion: Boolean = false,
    val opacity: Boolean = false,
    /** The colour page's nodes. */
    val color: Boolean = false,
    /** Blend mode, key, mask and crop. */
    val picture: Boolean = false,
    val volume: Boolean = false,
    /** The clip's sound effects (they take the place of the receiving clip's). */
    val soundFx: Boolean = false,
) {
    /** Something the engine holds. */
    val engine get() = motion || opacity || volume || soundFx
    /** Something the app holds beside the engine (the grade). */
    val grade get() = color || picture
    val any get() = engine || grade
}

/** A copied clip as it was, with its track: [video] or sound, [track] = the track's number within its kind (0 = V1 / A1). */
class CopiedClip(val clip: ClipSnap, val video: Boolean, val track: Int, val trackId: Long = 0)

/** What lies on the clipboard, for what can be offered: [count] clips; a picture, a title, sound, sound effects among them. */
data class ClipboardInfo(val count: Int, val picture: Boolean, val title: Boolean, val sound: Boolean, val soundFx: Boolean) {
    /** What Paste attributes can take from it. */
    val offers get() = PasteWhat(motion = picture || title, opacity = picture || title, color = picture, picture = picture, volume = sound, soundFx = soundFx)
}

/**
 * Copy and paste of timeline clips. The engine holds the clips themselves (its clipboard: Copy takes the selection with
 * its linked sound, Paste puts it at the playhead on the tracks it came from, Paste insert pushes what follows later,
 * Paste attributes puts a copied clip's settings on others). What the app keeps per clip beside the engine – the grade
 * with its key, mask, blend and crop – goes along here: a pasted clip gets its original's, Paste attributes the parts
 * asked for.
 */
object ClipCopy {
    private const val EPS = 2e-3

    fun info(copied: List<CopiedClip>) = ClipboardInfo(
        count = copied.size,
        picture = copied.any { it.video && it.clip.text == null },
        title = copied.any { it.video && it.clip.text != null },
        sound = copied.any { !it.video },
        soundFx = sourceOf(copied, video = false)?.clip?.afx?.isNotEmpty() == true,
    )

    /**
     * The clip Paste attributes reads from, as the engine picks it: of the copied clips of that kind the one on the
     * lowest track, there the earliest.
     */
    fun sourceOf(copied: List<CopiedClip>, video: Boolean): CopiedClip? =
        copied.filter { it.video == video }.minWithOrNull(compareBy<CopiedClip>({ it.track }, { it.clip.start }))

    /**
     * The clips a paste made, each with the copied clip it is a copy of: pasted id → copied id. [fresh] = the clips
     * that are new after the paste – the pieces of clips it cut are among them, and match none. A copy lies where its
     * original lay from the first copied clip's start, moved to [at]; it has its original's file, stretch and kind
     * (a clip and its linked sound are the same file and stretch: the kind tells them apart).
     */
    fun originals(copied: List<CopiedClip>, fresh: List<CopiedClip>, at: Double): Map<Long, Long> {
        val first = copied.minOfOrNull { it.clip.start } ?: return emptyMap()
        val out = HashMap<Long, Long>()
        val used = HashSet<Long>()
        for (f in fresh) {
            val o = copied.filter { o ->
                o.clip.id !in used && o.video == f.video && o.clip.item == f.clip.item && (o.clip.text == null) == (f.clip.text == null) &&
                    abs(f.clip.start - (at + o.clip.start - first)) < EPS && abs(o.clip.sourceIn - f.clip.sourceIn) < EPS && abs(o.clip.duration - f.clip.duration) < EPS
            }.minByOrNull { abs(it.track - f.track) } ?: continue
            used += o.clip.id
            out[f.clip.id] = o.clip.id
        }
        return out
    }

    /**
     * [target]'s grade with what [what] takes from the copied clip's [src]: the colour is the nodes, as a grade goes to
     * another clip (tracked windows stay where they are, see [ClipGrade.forOtherClip]); the picture effects are the
     * layer. The stabilization and the motion blur are the receiving clip's own (made from its file).
     */
    fun grade(src: ClipGrade, target: ClipGrade, what: PasteWhat): ClipGrade {
        val colored = if (what.color) src.forOtherClip(keepStab = target.stab, keepLayer = target.layer, keepBlur = target.mblur) else target
        return if (what.picture) colored.copy(layer = src.layer) else colored
    }
}
