package se.gendut.klipp.engine

import java.util.TreeMap

/**
 * Test builds (526): the frame choice on the timeline's own item starts – a prototype, OFF by default, switched only
 * through the bridge (film_test op=timemap). Nothing else reads it.
 *
 * Media3 starts each item where the items before it end by its own lengths (Sₙ: the sum of each item's
 * round(length / speed)); Klipp's item starts are the timeline's (Kₙ). They differ by a few µs (measured, see
 * docs/time-base-contract.md), and where a frame lies on a slot's edge the frame rule then picks another frame than a
 * freeze frame read for the same slot (522's minimal case: 59/59/60). With the prototype on, the frame CHOICE – and only
 * it – uses the canonical time C = Kₙ + (τ − Sₙ) of each frame, τ − Sₙ being the frame's time in its own item as Media3
 * gives it. The effects keep the timestamps they get today (τ, or the export's slots and FillPlanner.sourceOf's original
 * τ), and the output times keep their rules (slots; an item's last frames at their own time).
 *
 * The mapping is per item and per stream, never "the last offset seen":
 * - export: the fill of each item (FillPlanner, one per item) is told the offset Media3 adds to that item's frames, where
 *   Media3 adds it (VideoEncoderGraphInput → KlippFrameFill.klippItemOffset);
 * - playback: the renderer reports each frame it hands on (KlippFrameTimes) with the item it belongs to – the item's own
 *   PrerollDrop, which Klipp made for that item in this build – and its period in the composition's timeline;
 *   Sₙ = 0 for the first period, the period's positionInWindowUs for the others (ConcatenatingMediaSource2 gives every
 *   window after the first a period starting at its clip start, the first keeps its window offset; measured: the same
 *   across seeks, pauses and restarts, 526). The entry lives until the frame rule takes it; a renderer's seek or
 *   flush removes that renderer's entries.
 *
 * A frame without a mapping is NOT decided on another offset: it is counted ([Run.missing]) and decided on its own τ,
 * and the run is failed in its status – the attempt is invalid, said so. Builds the prototype doesn't cover (more than one
 * video layer, pictures and empty stretches without a key in playback, a render with no keys) are marked unsupported and
 * get no mapping at all.
 */
object TimeMap {
    /** The switch (the bridge; read when a composition is built). */
    @Volatile var enabled = false

    /** Does a timeline fit the prototype: one video layer with clips (the upper layers' own players are not covered). */
    fun supports(s: Snapshot): Boolean = (s.sequence?.video.orEmpty().count { t -> t.clips.any { it.enabled } }) <= 1

    /** One item of a run: its place (n) and Klipp's start, composition µs (timeline − the run's origin). */
    class Item(val run: Run, val n: Int, val startUs: Long)

    /** A frame's mapping in playback. */
    data class Entry(val renderer: Int, val epoch: Long, val period: Int, val item: Int, val deltaUs: Long)

    /** One composition build's prototype state and its counts (for the bridge's status). */
    class Run(val label: String) {
        @Volatile var unsupported: String? = null
            private set
        private var items = 0
        private val frames = TreeMap<Long, Entry>()
        var mapped = 0L; private set
        var missing = 0L; private set
        var conflicts = 0L; private set
        var purged = 0L; private set
        var registered = 0L; private set
        var firstMissing: String? = null; private set
        val active: Boolean get() = unsupported == null

        @Synchronized fun unsupported(why: String) { if (unsupported == null) unsupported = why }
        @Synchronized fun item(startUs: Long): Item? = if (unsupported != null) null else Item(this, items++, startUs)

        /** Playback: a frame handed on by a renderer (see KlippFrameTimes). */
        @Synchronized fun put(tauUs: Long, e: Entry) {
            registered++
            val old = frames[tauUs]
            if (old != null && old != e) {
                conflicts++
                if (firstMissing == null) firstMissing = "conflict at $tauUs: $old / $e"
                android.util.Log.w("Klipp", "TimeMap $label FAILED: two mappings for $tauUs: $old / $e")
                if (TauTrace.on) TauTrace.log("map $label conflict tau=$tauUs old=$old new=$e")
            }
            frames[tauUs] = e
        }

        /** Playback: the canonical time of the frame at [tauUs] (its entry taken, the older ones dropped), or null. */
        @Synchronized fun take(tauUs: Long): Long? {
            val e = frames[tauUs]
            // (entries before it were frames dropped before the rule – a pre-roll, a late frame: they never come)
            frames.headMap(tauUs, true).clear()
            if (e == null) { miss("no mapping for the frame at $tauUs"); return null }
            mapped++
            return tauUs + e.deltaUs
        }

        /** A renderer's seek, flush or end: its entries go. */
        @Synchronized fun purge(renderer: Int) {
            val it = frames.values.iterator()
            while (it.hasNext()) if (it.next().renderer == renderer) { it.remove(); purged++ }
        }

        /** Export: a frame decided on the item's own mapping. */
        @Synchronized fun exportMapped() { mapped++ }

        /** A frame without its mapping: counted, logged, the run failed (the frame is decided on its own time, said so). */
        @Synchronized fun miss(what: String) {
            missing++
            if (firstMissing == null) firstMissing = what
            android.util.Log.w("Klipp", "TimeMap $label FAILED: $what (decided on its own time; missing=$missing)")
            if (TauTrace.on) TauTrace.log("map $label miss $what")
        }

        val failed: Boolean get() = missing > 0 || conflicts > 0

        @Synchronized fun status(): org.json.JSONObject = org.json.JSONObject().put("label", label)
            .put("supported", unsupported == null).put("unsupported", unsupported ?: org.json.JSONObject.NULL)
            .put("items", items).put("registered", registered).put("mapped", mapped).put("missing", missing)
            .put("conflicts", conflicts).put("purged", purged).put("pending", frames.size)
            .put("failed", failed).put("first_problem", firstMissing ?: org.json.JSONObject.NULL)
    }

    /** The latest run per label (play, export, render) – the bridge's status. */
    private val latest = java.util.concurrent.ConcurrentHashMap<String, Run>()
    /** Playback runs that can still get frames (the renderers report into the run of the item they read). */
    private val live = java.util.Collections.synchronizedList(ArrayList<java.lang.ref.WeakReference<Run>>())

    /** A new run for a build, or null with the switch off. */
    fun run(label: String, playback: Boolean): Run? {
        if (!enabled) return null
        val r = Run(label)
        latest[label] = r
        if (playback) synchronized(live) { live.removeAll { it.get() == null }; live += java.lang.ref.WeakReference(r) }
        installSink()
        return r
    }

    fun status(): org.json.JSONObject = org.json.JSONObject().put("enabled", enabled)
        .put("runs", org.json.JSONArray().also { a -> latest.values.sortedBy { it.label }.forEach { a.put(it.status()) } })

    /** Sₙ in playback from the frame's period (see the class comment). */
    fun mediaStartUs(period: Int, positionInWindowUs: Long): Long = if (period == 0) 0L else positionInWindowUs

    /** The renderer's side (vendored KlippFrameTimes): frames, resets. */
    private val sink = object : androidx.media3.transformer.KlippFrameTimes.Sink {
        override fun onFrame(itemKey: Any?, renderer: Int, epoch: Long, period: Int, positionInWindowUs: Long, compositionTimeUs: Long) {
            val item = (itemKey as? PrerollDrop)?.timeMap?.takeIf { it.run.active } ?: return
            val s = mediaStartUs(period, positionInWindowUs)
            item.run.put(compositionTimeUs, Entry(renderer, epoch, period, item.n, item.startUs - s))
            if (TauTrace.on) TauTrace.log("map ${item.run.label} renderer=$renderer epoch=$epoch period=$period item=${item.n} tau=$compositionTimeUs K=${item.startUs} S=$s c=${compositionTimeUs + item.startUs - s}")
        }

        override fun onReset(renderer: Int) {
            val runs = synchronized(live) { live.mapNotNull { it.get() } }
            for (r in runs) r.purge(renderer)
        }
    }

    private fun installSink() { androidx.media3.transformer.KlippFrameTimes.sink = sink }

    /**
     * Switched on (takes effect at the next build). The status forgets the runs of before, so it is this switch's; the
     * live runs stay listed – a player built earlier still gets its renderers' resets.
     */
    fun on() { latest.clear(); enabled = true }

    /** Switched off: no more reports from the renderers (a player built while on then fails its run); the status forgets its runs. */
    fun off() { enabled = false; androidx.media3.transformer.KlippFrameTimes.sink = null; latest.clear() }
}
