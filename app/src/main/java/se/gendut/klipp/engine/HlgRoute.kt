package se.gendut.klipp.engine

/**
 * How a clip goes into the HLG export (an SDR chain whose output the encoder is told is BT.2100 HLG). One decision, read
 * by the export dialog's note (App.hlgInputs), by the render (CompositionBuilder: the clip and its freeze frames and
 * transition handles alike) and by the receipt – they decided apart before and drifted: the dialog said a graded HDR
 * clip went in as SDR with floating point off or a film in its grade, while the render still sent it the HDR way, where
 * the 8-bit textures or the film cut its highlights hard at SDR white.
 *
 * What it says about an HDR input. SDR video is graded and expanded with BT.2446 (except [OWN]).
 */
enum class HlgRoute {
    /** Ungraded (no active node): the HDR clip's HLG signal as it is (KlippHlgPass; a freeze frame: FrameHolds.HLG). */
    SIGNAL,

    /** The grade ends in OpenDRT ([ClipGrade.hlgReady]): it renders HLG itself. */
    OWN,

    /**
     * Graded on SDR values made from the HLG signal with BT.2408's exact inverse, unclamped (reference white at 1, the
     * highlights above it), and back after: the HDR range is kept. Needs the floating-point chain and nodes that don't
     * stop at SDR white.
     */
    EXACT,

    /**
     * Tone mapped to SDR on the GPU (as the preview and an SDR export do), graded, then BT.2408: a planned treatment –
     * the clip's highlights stop at SDR white, rolled off by the tone mapping instead of cut by the chain.
     */
    TONE_MAPPED;

    /** An HDR input keeps its HDR range in the file. */
    val keepsHdr: Boolean get() = this == SIGNAL || this == EXACT

    enum class Limit { FILM, LUT, HSL, DRT, DEPTH, BEFORE_DRT }

    companion object {
        /**
         * The route of a clip with grade [g] (null: none). [float]: the video chain's textures are floating point
         * (KlippPrecision.highPrecision, Settings) – the export never changes that setting.
         */
        fun of(g: ClipGrade?, float: Boolean = androidx.media3.effect.KlippPrecision.highPrecision, wideGrade: Boolean = false, wideFilm: Boolean = false): HlgRoute = when {
            g == null || g.chain.all { it.isNeutral } -> SIGNAL
            g.hlgReady -> OWN
            !float || firstLimit(g, wideGrade, wideFilm) != null -> TONE_MAPPED
            else -> EXACT
        }

        /**
         * An active node of [g] that stops at SDR white: a film (its tables read 0..1), in the default mode a LUT or HSL curves (clamped to
         * 0..1 in the node), an OpenDRT that isn't the grade's last rendering (an SDR display picture). Only what acts:
         * a node turned off, at zero mix or with nothing set is neutral and doesn't count – nor a film turned off
         * (kept aside in filmOff), a LUT at zero mix or flat HSL curves in a node that does something else.
         */
        fun firstLimit(g: ClipGrade, wideGrade: Boolean = false, wideFilm: Boolean = false): Limit? {
            // Film mode includes HSL and creative LUTs in the same clip, never other clips.
            val chain = g.chain
            val extend = wideGrade || (wideFilm && chain.any { !it.isNeutral && it.film != null })
            return chain.firstNotNullOfOrNull { n ->
                when {
                    n.isNeutral -> null
                    n.film != null && (!wideFilm || n.film.input != OpenDrt.Input.REC709.key) -> Limit.FILM
                    !extend && n.hasLut -> Limit.LUT
                    !extend && n.hasHsl -> Limit.HSL
                    n.drt != null -> Limit.DRT
                    else -> null
                }
            }
        }
    }
}

/**
 * What an HLG export's build made of its clips, for the receipt: filled by CompositionBuilder for that build only, so
 * an earlier attempt that failed leaves nothing in the next one's.
 */
class HlgBuildNotes(val shotPowers: Map<Long, Float> = emptyMap()) {
    /** HDR clips that went in [HlgRoute.TONE_MAPPED] (their freeze frames and handles with them). */
    val toneMapped: MutableSet<Long> = java.util.Collections.synchronizedSet(HashSet())

    /** OpenDRT renders new HLG from a tone-mapped HDR source. Its output can exceed SDR white. */
    @Volatile var hdrBeforeDrt = false

    /** The pictures of HDR clips' freeze frames and transition handles the build used. */
    val holdPictures: MutableSet<java.io.File> = java.util.Collections.synchronizedSet(LinkedHashSet())

    /** Of [holdPictures]: those Android's frame grabber made (tone mapped, 8 bits) – the video chain gave no frame. */
    fun grabbed(): Int = holdPictures.toList().count { f ->
        runCatching { f.inputStream().use { HoldImage.info(it) } }.getOrNull()?.has(HoldImage.FROM_GRABBER) == true
    }
}
