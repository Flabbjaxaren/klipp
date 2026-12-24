package se.gendut.klipp.engine

/**
 * Which players show a clip whose blend mode is being tried out (F0928). An opaque full-frame clip in Normal is played by the
 * main player alone, with what it covers left out ([StackCover]); in Difference it is a layer over the clip below. Each
 * press moved the picture between the two: another composition, another surface, new decoders – pressed quickly while
 * playing, the layer never had time to come back, and a decoder closed in the middle of its start failed.
 *
 * So a clip that has had a blend mode stays a layer of its own ([apart]) in Normal too, as long as this playback lives: a
 * blend mode is then only how a finished layer is drawn. And right after a change its stretch plays live ([live]),
 * whichever modes happen to be pre-rendered: the ready file is taken in once the choice has rested, and never while playing.
 *
 * The first press still paid for the change of players (2–3 s on an S21 Ultra with proxies being made). So a photo whose
 * blend modes are on the screen is made a layer before it ([prepare]), where that costs no more than the clip below in
 * the main player ([preparable]); it goes back when they are closed with nothing chosen ([release]).
 */
internal class BlendRoutes {
    private var blends: Map<Long, BlendMode>? = null
    private val changed = HashMap<Long, Long>()
    /** The clips that have had a blend mode, and the one (at most) made ready for its first. */
    private var tried: Set<Long> = emptySet()
    private var prepared: Long? = null
    val ready: Boolean get() = prepared != null

    /** Clip [id] is a layer of its own from the next [update], played live as after a change. */
    fun prepare(id: Long, nowMs: Long) { prepared = id; changed[id] = nowMs }

    /** Nothing is made ready any more (a clip that got its blend mode stays [apart]). False: nothing was. */
    fun release(): Boolean = (prepared != null).also { prepared = null }

    var apart: Set<Long> = emptySet()
        private set
    /**
     * Played live though a render is ready: those changed lately, and the one made ready until it gets its first blend mode
     * – a render taken in while its blend modes were still on the screen took its layer away again before the press.
     */
    val live: Set<Long> get() = changed.keys + setOfNotNull(prepared?.takeIf { blends?.containsKey(it) != true })
    /** A blend mode was changed less than [REST_MS] ago (or a clip made ready less than [READY_MS]), or playback has gone on since. */
    val trying: Boolean get() = changed.isNotEmpty()

    /** How long clip [id] counts as being tried out after its latest change: longer while made ready and not yet pressed. */
    private fun restOf(id: Long) = if (id == prepared && blends?.containsKey(id) != true) READY_MS else REST_MS

    /** The time (ms) until the first of the clips tried out has rested; null: none is. Zero or less: at the next [update] while paused. */
    fun restsIn(nowMs: Long): Long? = changed.minOfOrNull { (id, at) -> at + restOf(id) - nowMs }

    /** [clips]: the video clips there are now; the others are forgotten. */
    fun update(grades: Map<Long, ClipGrade>, clips: Set<Long>, nowMs: Long, playing: Boolean) {
        val now = clips.mapNotNull { id -> grades[id]?.layer?.blend?.takeIf { it != BlendMode.NORMAL }?.let { id to it } }.toMap()
        // (the first time: a project opened with its blend modes – nobody is changing them)
        blends?.let { old -> for (id in clips) if (old[id] != now[id]) changed[id] = nowMs }
        blends = now
        tried = tried.filterTo(HashSet()) { it in clips } + now.keys
        if (prepared !in clips) prepared = null
        apart = tried + setOfNotNull(prepared)
        changed.entries.removeAll { (id, at) -> id !in clips || !playing && nowMs - at >= restOf(id) }
    }

    companion object {
        /** A blend mode chosen this long ago is no longer being tried out. */
        const val REST_MS = 2000L
        /**
         * A clip made ready keeps the background work waiting this long for its first blend mode. After [REST_MS] a proxy
         * began again just before the press: 0.7–0.8 s to Difference, against 0.2–0.3 s while it still waited (S21 Ultra).
         * Not for as long as the panel is open: a panel left open would keep the proxies from ever being made.
         */
        const val READY_MS = 20_000L

        /**
         * May clip [id] be made a layer before it has a blend mode? [now] is the plan with it in the main player, [next] with
         * it apart. Only a photo ([still]: its layer needs no video decoder) with a picture under it, and nothing else in a
         * layer while it shows: the main player's clip is then the only video decoded.
         */
        fun preparable(id: Long, now: LayerPlan?, next: LayerPlan?, still: (Long) -> Boolean): Boolean {
            if (now == null || next == null || now.layers.isEmpty() || next.layers.size < 2) return false
            fun own(l: Layer) = l.segs.filter { it.clip?.id == id }
            if (own(now.layers.last()).isEmpty() || now.layers.dropLast(1).any { own(it).isNotEmpty() }) return false
            val upper = next.layers.dropLast(1)
            val mine = upper.flatMap(::own)
            if (mine.isEmpty() || mine.any { it.src !is SegSrc.Media || !still(it.src.item) }) return false
            fun meets(s: Seg) = mine.any { s.start < it.end - 1e-6 && s.end > it.start + 1e-6 }
            return next.layers.last().segs.any(::meets) && upper.none { l -> l.segs.any { it.clip?.id != id && meets(it) } }
        }

        /** [g] as the layers are planned by it: a clip kept [apart] neither covers what is below nor goes down to the main player. */
        fun planned(g: ClipGrade?, apart: Boolean): ClipGrade? {
            if (!apart || g?.layer?.blend.let { it != null && it != BlendMode.NORMAL }) return g
            // (any mode but Normal: the planning only asks whether there is one)
            val grade = g ?: ClipGrade()
            return grade.copy(layer = (grade.layer ?: LayerFx()).copy(blend = BlendMode.DIFFERENCE))
        }

        /** [g] without its blend mode: all that a player itself draws. */
        fun withoutBlend(g: ClipGrade?): ClipGrade? {
            val l = g?.layer ?: return g
            if (l.blend == BlendMode.NORMAL && !l.isNone) return g
            return g.copy(layer = l.copy(blend = BlendMode.NORMAL).takeUnless { it.isNone })
        }

        fun withoutBlends(grades: Map<Long, ClipGrade>): Map<Long, ClipGrade> = grades.mapValues { withoutBlend(it.value)!! }

        /** Do the players draw the same frames with [a] and [b] – nothing but blend modes changed? */
        fun samePicture(a: Map<Long, ClipGrade>?, b: Map<Long, ClipGrade>): Boolean {
            if (a == null) return false
            if (a === b) return true
            val none = ClipGrade()
            fun of(g: ClipGrade?) = withoutBlend(g)?.takeUnless { it == none }
            return (a.keys + b.keys).all { of(a[it]) == of(b[it]) }
        }
    }
}
