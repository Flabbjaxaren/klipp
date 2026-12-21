package se.gendut.klipp.engine

import android.net.Uri
import java.util.TreeMap

/**
 * Test builds (526, 527): the frame choice on the timeline's own item starts – a prototype, OFF by default, switched only
 * through the bridge (film_test op=timemap). See docs/time-base-contract.md, section 6.
 *
 * Media3 starts each item where the items before it end by its own lengths (Sₙ); Klipp's item starts are the timeline's
 * (Kₙ). With the prototype on, the frame CHOICE – and only it – uses the canonical time C = Kₙ + (τ − Sₙ) of each frame.
 * The effects keep the timestamps they get today, the output times keep their rules.
 *
 * **One decision per plan** ([decide], carried by [LayerPlan.timeMap]): the switch, an earlier invalid attempt, the
 * timeline's [scope] and its freeze frames' readiness – the same function, read from the snapshot each path plans, for the
 * preview, the export, a part render, the freeze frames' picks and the pre-rendered pieces' keys. Out of scope means the
 * baseline in every path (no "/f"), said with its reason.
 *
 * **One run per build** ([Run]): a prototype run maps, a baseline run maps nothing and says why. A prototype run's first
 * missing mapping, conflict or broken build assumption makes it INVALID for good, with its first reason: none of its frames
 * is passed on after that (the preview drops them and is built again once, in the baseline; an export or part render fails,
 * and its file is checked again before it is published or installed), and new plans are baseline until the switch is set
 * again. A run already going (an export while the preview fails) keeps its own decision.
 *
 * **Playback's entries live as long as their frames' chain** (section 6.3 of the contract): the renderer reports a frame
 * on the playback thread before it hands it on, and Media3's flush of the video sink runs on the same thread and waits for
 * the chain's flush (DefaultVideoFrameProcessor.flush: registered frames dropped, then every shader program flushed, end
 * to start) – so every entry reported before a flush belongs to a frame the flush dropped. The frame rule's flush clears
 * them and advances the rule's counter. Compare the graph's independent stamp at registration and consumption. A renderer's reset or disable is
 * only counted: a disable without a flush leaves its frames in the chain. A frame without its entry, an entry of another
 * generation, or a τ reported again with another item or offset (the "same τ, same item and offset" assumption checked,
 * not trusted) makes the run invalid.
 */
object TimeMap {
    /** The switch (the bridge; read when a plan is made). */
    @Volatile var enabled = false
        private set

    /** The first invalid attempt since the switch was set: new plans are baseline while it is set. */
    @Volatile var baselineAfter: String? = null
        private set

    /** A freeze frame the prototype needs as video in the preview, not made yet: its source, time, pick and length. */
    data class Freeze(val uri: Uri, val sec: Double, val pick: HoldPick, val dur: Double)

    /** What a plan was made under; [waiting]: the freeze frames the prototype waits for (made in the background). */
    data class Decision(val prototype: Boolean, val reason: String, val waiting: List<Freeze> = emptyList()) {
        /** For the keys of what is made under the decision (pre-rendered pieces): only the prototype makes other frames. */
        val token: String get() = if (prototype) "|tm1" else ""

        companion object {
            /** The switch off: no run at all – the code paths of before. */
            val OFF = Decision(false, "off")
        }
    }

    /**
     * The decision for a plan: [s] the snapshot planned (playable), [layers] how many picture layers its plan has, [uriOf]
     * the items' original files (null: the freeze frames can't be checked – a timeline with one is then not in scope).
     */
    fun decide(s: Snapshot, layers: Int, uriOf: ((Long) -> Uri?)?): Decision {
        if (!enabled) return Decision.OFF
        baselineAfter?.let { return Decision(false, "baseline after an invalid attempt ($it)") }
        scope(s)?.let { return Decision(false, "not supported: $it") }
        if (layers != 1) return Decision(false, "not supported: the plan has $layers picture layers")
        val waiting = ArrayList<Freeze>()
        freezes(s, uriOf, waiting)?.let { return Decision(false, "not supported: $it") }
        if (waiting.isNotEmpty()) return Decision(false, "waiting: ${waiting.size} freeze frame(s) not made as video yet", waiting)
        return Decision(true, "prototype")
    }

    /**
     * Why a timeline is outside the prototype, or null when it is inside (from the snapshot and the preview's renderer
     * setting only): the preview's one renderer (its items' keys); one picture layer – the shown tracks' enabled clips that
     * aren't titles (titles are drawn over the picture); no transition between two clips on a shown track (it adds a
     * composition layer in the export – a fade to or from black doesn't); every picture clip's source known, resolved and a
     * video with a frame rate (no project pictures, nothing synthetic); no reversed clip (not measured); a forward speed; no
     * empty stretch from 0 to the timeline's end.
     */
    fun scope(s: Snapshot): String? {
        if (!LiveCuts.oneRenderer) return "the preview plays with more than one renderer (no item keys)"
        val q = s.sequence ?: return "no sequence"
        if (!(s.fps > 0.0) || !s.fps.isFinite()) return "no frame rate (the preview has no frame rule)"
        val shown = q.video.filter { it.enabled }
        val picture = shown.filter { t -> t.clips.any { it.enabled && it.text == null } }
        if (picture.size > 1) return "more than one video layer"
        if (shown.any { t -> t.transitions.any { it.from != null && it.to != null } }) return "a transition between two clips (it adds a composition layer)"
        val t = picture.firstOrNull() ?: return "no picture"
        val media = s.media.associateBy { it.id }
        var at = 0.0
        for (c in t.clips.filter { it.enabled && it.text == null }.sortedBy { it.start }) {
            if (c.reverse || c.reversedFile) return "a reversed clip (not measured)"
            val m = media[c.item] ?: return "a clip's source is not known"
            if (m.offline || m.path.isNullOrEmpty()) return "a clip's source is not resolved"
            if (m.kind != "movie" || !m.hasVideo || !(m.fps > 0.0)) return "a clip's source is not a known video (${m.kind})"
            if (!(c.speed > 0.0)) return "a clip without a forward speed"
            if (c.start > at + EDGE) return "an empty stretch at ${fmt(at)} s"
            at = maxOf(at, c.start + c.duration)
        }
        if (q.duration > at + EDGE) return "an empty stretch at ${fmt(at)} s (the end)"
        return null
    }

    /**
     * The freeze frames: the preview maps an item only when it plays as video with its key, and a freeze frame plays as
     * video only when its picture and its video are made (otherwise as a picture, which has no mapping, or not at all). So
     * each needs, for the prototype's pick: its source resolved and known SDR (an HDR source's freeze frame plays as a
     * picture; with a freeze frame every picture source must be known SDR – the preview's pictures are made for its tone
     * mapping, which an HDR source changes), a length its video can carry, and its picture and video ready – those not
     * ready yet go to [waiting]. Returns why the timeline is out (permanently, until it changes), or null.
     *
     * Always asked of the ORIGINAL files – those the preview plays and makes its freeze frames' videos from: an export
     * reads its own copies of the sources (ExportSources), and asked of a copy the answer was "not made" (measured on the
     * phone, 527: the export decided "waiting" while the preview played the prototype).
     */
    private fun freezes(s: Snapshot, uriOf0: ((Long) -> Uri?)?, waiting: MutableList<Freeze>): String? {
        val q = s.sequence ?: return null
        val t = q.video.firstOrNull { tr -> tr.enabled && tr.clips.any { it.enabled && it.text == null } } ?: return null
        val pictureClips = t.clips.filter { it.enabled && it.text == null }
        if (pictureClips.none { it.hold != null }) return null
        if (uriOf0 == null) return "freeze frames without the files to check them"
        val uriOf: (Long) -> Uri? = { id -> uriOf0(id)?.let { ExportSources.originalOf(it) ?: it } }
        // Resolve once per source. A changing resolver must not switch files between the HDR and readiness checks.
        val originals = HashMap<Long, Uri>()
        for (c in pictureClips) {
            val u = originals.getOrPut(c.item) { uriOf(c.item) ?: return "a clip's file is not resolved" }
            when (Perf.cachedHdr(u)) {
                null -> return "a clip's HDR is not known yet (beside a freeze frame)"
                true -> return "an HDR clip beside a freeze frame"
                else -> {}
            }
        }
        for (c in pictureClips) {
            val h = c.hold ?: continue
            val u = originals.getValue(c.item)
            if (HoldVideos.lengthFor(c.duration) == null) return "a freeze frame too long to play as video"
            val pick = HoldPicks.forClip(s.fps, t.clips, c, true)
            val still = FrameHolds.file(u, h, pick = pick)
            if (still == null || HoldVideos.file(still, c.duration) == null) waiting += Freeze(u, h, pick, c.duration)
        }
        return null
    }

    private const val EDGE = 1e-6
    private fun fmt(x: Double) = String.format(java.util.Locale.ROOT, "%.6f", x)

    /** One item of a prototype run: its place (n) and Klipp's start, composition µs (timeline − the run's origin). */
    class Item(val run: Run, val n: Int, val startUs: Long)

    /** A frame's mapping in playback: who reported it, its item and C − τ, and the chain generation it was reported in. */
    data class Entry(val renderer: Int, val epoch: Long, val period: Int, val item: Int, val deltaUs: Long, val gen: Long)

    /** A prototype attempt that is invalid: what an export's or render's frame or file fails with – never retried. */
    class InvalidAttempt(message: String) : IllegalStateException(message)

    /** [e] or one of its causes is an [InvalidAttempt]. */
    fun isInvalidAttempt(e: Throwable?): Boolean = generateSequence(e) { it.cause }.take(16).any { it is InvalidAttempt }

    /**
     * A test hook (bridge): the next prototype run of [label] gets a missing mapping ("miss") or a conflict ("conflict")
     * at its [frame]-th frame (playback: registration; export and render: chosen frame), or is made invalid after its file
     * is made and before it is published or installed ("late"). [current]: the label's latest run instead, from its
     * [frame]-th frame on counted from now (a preview already playing).
     */
    data class Inject(val kind: String, val label: String, val frame: Int, val current: Boolean = false)

    @Volatile private var inject: Inject? = null
    fun inject(i: Inject?) {
        if (i != null && i.current) { (latest(i.label) ?: throw IllegalStateException("no run of ${i.label}")).arm(i); return }
        inject = i
    }

    private val ids = java.util.concurrent.atomic.AtomicLong()

    /** One composition build's prototype state and its counts. */
    class Run(val label: String, val decision: Decision) {
        val id: Long = ids.incrementAndGet()
        val prototype: Boolean get() = decision.prototype

        /** The first reason the run is invalid (null: valid). Never set back. */
        @Volatile var invalid: String? = null
            private set

        /** Mapping in use: a prototype run that is still valid. */
        val active: Boolean get() = prototype && invalid == null

        @Volatile private var inject: Inject? = if (!decision.prototype) null else synchronized(TimeMap) {
            TimeMap.inject?.takeIf { it.label == label }?.also { TimeMap.inject = null }
        }
        private var items = 0
        private val frames = TreeMap<Long, Entry>()
        /** Every τ reported in the run with its item and offset: a τ again with others makes the run invalid. */
        private val seen = HashMap<Long, Pair<Int, Long>>()
        // CompositionPlayer reuses the graph across setComposition calls. Anchor once before any entry exists.
        private var graphBase: Long? = null
        private var lastGraphGeneration: Long? = null
        var registered = 0L; private set
        var mapped = 0L; private set
        var dropped = 0L; private set
        var flushes = 0L; private set
        var cleared = 0L; private set
        var resets = 0L; private set
        private var exportFrames = 0
        private var listener: ((Run) -> Unit)? = null
        private var told = false

        @Synchronized fun item(startUs: Long): Item? = if (!prototype) null else Item(this, items++, startUs)

        /** The τ an injected miss left without an entry (test hook). */
        private var missTau: Long? = null

        /** Test hook ([TimeMap.inject] with current): [i] at its frame counted from the frames already seen. */
        @Synchronized fun arm(i: Inject) {
            require(prototype) { "run $label#$id is the baseline's" }
            inject = i.copy(frame = (if (label == "play") registered.toInt() else exportFrames) + i.frame)
        }

        /** Makes the run invalid (only a prototype run; the first reason stays); the new plans and the owner hear of it. */
        fun invalidate(why: String) {
            synchronized(this) { if (invalid != null || !prototype) return; invalid = why }
            notifyInvalid(why)
        }

        private fun notifyInvalid(why: String) {
            android.util.Log.w("Klipp", "TimeMap $label#$id INVALID: $why")
            if (TauTrace.on) TauTrace.log("map $label#$id invalid $why")
            synchronized(TimeMap) { if (baselineAfter == null && enabled) baselineAfter = "$label#$id: $why" }
            tell()
        }

        /** A build assumption that broke after the scope said yes. */
        fun broken(why: String) = invalidate("broken assumption: $why")

        /** The owner (the preview) is told once when the run is invalid – at once if it already is. */
        fun whenInvalid(f: (Run) -> Unit) { synchronized(this) { listener = f }; tell() }

        private fun tell() {
            val f = synchronized(this) { if (invalid == null || told || listener == null) null else { told = true; listener } }
            f?.invoke(this)
        }

        /** Playback: a frame reported by a renderer before it is handed on (the playback thread). */
        fun put(tauUs: Long, renderer: Int, epoch: Long, period: Int, item: Int, deltaUs: Long, graphGeneration: Long) {
            val problem = synchronized(this) {
                if (!active) return
                register(tauUs, renderer, epoch, period, item, deltaUs, graphGeneration)?.also { invalid = it }
            }
            problem?.let(::notifyInvalid)
        }

        // Called with the run locked. Commit a failure before a concurrent take can consume the previous entry.
        private fun register(tauUs: Long, renderer: Int, epoch: Long, period: Int, item: Int, deltaUs: Long, graphGeneration: Long): String? {
            registered++
            lastGraphGeneration = graphGeneration
            if (graphGeneration < 0) return "τ $tauUs: missing graph generation"
            val base = graphBase ?: (graphGeneration - flushes).also { graphBase = it }
            if (graphGeneration != base + flushes) return "τ $tauUs: graph generation $graphGeneration, expected ${base + flushes} (base $base, rule $flushes)"
            val inj = inject?.takeIf { it.frame.toLong() == registered }
            // (an injected miss keeps its τ without an entry: the same buffer is reported again while the sink waits)
            if (inj?.kind == "miss") missTau = tauUs
            if (tauUs == missTau) return null
            val before = seen.put(tauUs, item to deltaUs)
            if (before != null && before != (item to deltaUs)) return "τ $tauUs reported again with another item or offset: $before / ${item to deltaUs}"
            val e = Entry(renderer, epoch, period, item, deltaUs, graphGeneration)
            val old = frames[tauUs]
            if (old != null && (old.item != item || old.deltaUs != deltaUs)) return "two mappings for τ $tauUs: $old / $e"
            frames[tauUs] = e
            return if (inj?.kind == "conflict") "two mappings for τ $tauUs (injected)" else null
        }

        /** Playback: the canonical time of the frame at [tauUs] (its entry taken, older ones dropped); null: don't pass it on. */
        fun take(tauUs: Long): Long? {
            val problem: String
            synchronized(this) {
                if (!active) { dropped++; return null }
                val e = frames[tauUs]
                frames.headMap(tauUs, true).clear()
                if (e != null && e.gen == graphBase?.plus(flushes)) { mapped++; return tauUs + e.deltaUs }
                dropped++
                problem = if (e == null) "no mapping for the frame at $tauUs" else "the entry for $tauUs is from generation ${e.gen}, base $graphBase, rule $flushes"
                invalid = problem
            }
            notifyInvalid(problem)
            return null
        }

        /** The frame rule's chain was flushed: every frame in it is gone, and so are their entries (a new generation). */
        @Synchronized fun onChainFlush() { flushes++; cleared += frames.size; frames.clear() }

        /** A renderer's reset or disable: counted only (see the class comment). */
        @Synchronized fun onRendererReset() { resets++ }

        /** Export and part render: one frame chosen on its item's own mapping (the injections' place). */
        fun exportFrame() {
            val n = synchronized(this) { mapped++; ++exportFrames }
            val inj = inject ?: return
            if (inj.frame != n) return
            when (inj.kind) {
                "miss" -> invalidate("no offset for the export's frame $n (injected)")
                "conflict" -> invalidate("two offsets for the export's frame $n (injected)")
            }
        }

        /** The file is made: the late injection (invalid after the last frame, before publishing or installing). */
        fun beforePublish() { if (inject?.kind == "late") invalidate("made invalid after encoding, before publishing (injected)") }

        /** Throws [InvalidAttempt] when the run is invalid. */
        fun checkValid() { invalid?.let { throw InvalidAttempt("TimeMap $label#$id invalid: $it") } }

        /**
         * The run's file is made (an export's, a part render's, a pre-rendered piece's): why it must not be published or
         * installed ([InvalidAttempt]), or null when it may. Asked after the encode, before the save or the install.
         */
        fun publishable(): Throwable? { beforePublish(); return runCatching { checkValid() }.exceptionOrNull() }

        @Synchronized fun status(): org.json.JSONObject = org.json.JSONObject().put("label", label).put("id", id)
            .put("mode", if (prototype) "prototype" else "baseline").put("reason", decision.reason)
            .put("state", if (invalid == null) "valid" else "invalid").put("invalid", invalid ?: org.json.JSONObject.NULL)
            .put("items", items).put("registered", registered).put("mapped", mapped).put("dropped", dropped)
            .put("graphBase", graphBase ?: org.json.JSONObject.NULL)
            .put("graphGeneration", lastGraphGeneration ?: org.json.JSONObject.NULL)
            .put("flushes", flushes).put("cleared", cleared).put("resets", resets).put("pending", frames.size)
            .put("inject", inject?.toString() ?: org.json.JSONObject.NULL)
    }

    /** The latest runs (the bridge's status), oldest first. */
    private val history = java.util.ArrayDeque<Run>()
    /** Playback runs that can still get frames (the renderers report into the run of the item they read). */
    private val live = java.util.Collections.synchronizedList(ArrayList<java.lang.ref.WeakReference<Run>>())

    /** A new run for a build planned under [decision], or null with the switch off (the code paths of before). */
    fun run(label: String, playback: Boolean, decision: Decision): Run? {
        if (!enabled || decision == Decision.OFF) return null
        val r = Run(label, decision)
        synchronized(history) { history.addLast(r); while (history.size > 16) history.removeFirst() }
        if (r.prototype) {
            if (playback) synchronized(live) { live.removeAll { it.get() == null }; live += java.lang.ref.WeakReference(r) }
            installSink()
        }
        if (TauTrace.on) TauTrace.log("map run $label#${r.id} ${if (r.prototype) "prototype" else "baseline"}: ${decision.reason}")
        return r
    }

    fun status(): org.json.JSONObject = org.json.JSONObject().put("enabled", enabled)
        .put("baseline_after", baselineAfter ?: org.json.JSONObject.NULL).put("inject_pending", inject?.toString() ?: org.json.JSONObject.NULL)
        .put("runs", org.json.JSONArray().also { a -> synchronized(history) { history.forEach { a.put(it.status()) } } })

    /** The latest run of [label] (the bridge, tests). */
    fun latest(label: String): Run? = synchronized(history) { history.lastOrNull { it.label == label } }

    /** Sₙ in playback from the frame's period: 0 for the first, the period's positionInWindowUs for the others. */
    fun mediaStartUs(period: Int, positionInWindowUs: Long): Long = if (period == 0) 0L else positionInWindowUs

    /** The renderer's side (vendored KlippFrameTimes): frames, resets. */
    private val sink = object : androidx.media3.transformer.KlippFrameTimes.Sink {
        override fun onFrame(itemKey: Any?, renderer: Int, epoch: Long, graphGeneration: Long, period: Int, positionInWindowUs: Long, compositionTimeUs: Long) {
            val item = (itemKey as? PrerollDrop)?.timeMap?.takeIf { it.run.active } ?: return
            val s = mediaStartUs(period, positionInWindowUs)
            item.run.put(compositionTimeUs, renderer, epoch, period, item.n, item.startUs - s, graphGeneration)
            if (TauTrace.on) TauTrace.log("map ${item.run.label}#${item.run.id} put renderer=$renderer epoch=$epoch period=$period item=${item.n} tau=$compositionTimeUs K=${item.startUs} S=$s c=${compositionTimeUs + item.startUs - s} graphGen=$graphGeneration")
        }

        override fun onReset(renderer: Int) {
            val runs = synchronized(live) { live.mapNotNull { it.get() } }
            for (r in runs) r.onRendererReset()
            if (TauTrace.on) TauTrace.log("map reset renderer=$renderer")
        }
    }

    private fun installSink() { androidx.media3.transformer.KlippFrameTimes.sink = sink }

    /** Switched on (takes effect at the next plan): an earlier invalid attempt and the status's runs are forgotten. */
    fun on() { synchronized(this) { baselineAfter = null; enabled = true }; synchronized(history) { history.clear() } }

    /** Switched off: no more reports from the renderers; the status's runs and a pending test hook are forgotten. */
    fun off() {
        synchronized(this) { enabled = false; baselineAfter = null; inject = null }
        androidx.media3.transformer.KlippFrameTimes.sink = null
        synchronized(history) { history.clear() }
    }

    /** Test hook: makes the latest run of [label] invalid as its own failure would (e.g. the preview's while an export runs). */
    fun invalidateLatest(label: String, why: String): Run? = latest(label)?.also { it.invalidate("$why (injected)") }
}
