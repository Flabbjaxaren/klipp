package se.gendut.klipp

import android.content.Context
import org.json.JSONObject
import se.gendut.klipp.engine.CaptionProfile
import se.gendut.klipp.engine.CaptionReport
import se.gendut.klipp.engine.SpeechChoice
import se.gendut.klipp.engine.SpeechModel
import kotlin.math.abs

/** How the captions are divided and timed: a ready-made profile, or the user's own. */
enum class CaptionPreset { TV, SOCIAL, VERBATIM, CUSTOM }

/**
 * What automatic captions are made with. Kept apart from [SpeechChoice], which text-based editing uses: a choice made
 * here never changes which model listens there. Each kind of text remembers its own quality ([condensedTier],
 * [verbatimTier]), as they don't have the same models.
 */
data class AutoCaptionChoice(
    val language: String,
    /** Text adapted for captions rather than word for word, where there is a model for it ([canCondense]). */
    val wantsCondensed: Boolean = true,
    val condensedTier: Int = 1,
    val verbatimTier: Int = 1,
    val preset: CaptionPreset = CaptionPreset.TV,
    val custom: CaptionProfile = CaptionProfile.TV,
) {
    val canCondense: Boolean get() = language == "sv"
    val condensed: Boolean get() = canCondense && wantsCondensed
    /** The number of qualities to choose from: the best one isn't offered for condensed text. */
    val tiers: Int get() = if (condensed) 2 else 3
    val tier: Int get() = (if (condensed) condensedTier else verbatimTier).coerceIn(0, tiers - 1)
    val model: SpeechModel get() = SpeechChoice.captionModel(language, tier, condensed)
    val profile: CaptionProfile get() = profileOf(preset)

    fun profileOf(p: CaptionPreset): CaptionProfile = when (p) {
        CaptionPreset.TV -> CaptionProfile.TV
        CaptionPreset.SOCIAL -> CaptionProfile.SOCIAL
        CaptionPreset.VERBATIM -> CaptionProfile.VERBATIM
        CaptionPreset.CUSTOM -> custom
    }

    fun withTier(t: Int) = if (condensed) copy(condensedTier = t) else copy(verbatimTier = t)

    /** One of the profile's values changed: the result is the user's own profile (a ready-made one stays as it is). */
    fun edited(p: CaptionProfile): AutoCaptionChoice {
        val next = p.limited(profile)
        return if (next == profile) this else copy(preset = CaptionPreset.CUSTOM, custom = next)
    }

    fun save(c: Context) {
        prefs(c).edit().putString("autoCapsLang", language).putBoolean("autoCapsCondensed", wantsCondensed)
            .putInt("autoCapsCondensedTier", condensedTier).putInt("autoCapsVerbatimTier", verbatimTier)
            .putString("autoCapsPreset", preset.name).putString("autoCapsCustom", encodeProfile(custom)).apply()
    }

    companion object {
        private fun prefs(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)

        /** The saved choice; before the first one, the language and the word-for-word quality already used for speech. */
        fun load(c: Context): AutoCaptionChoice {
            val p = prefs(c)
            return AutoCaptionChoice(
                language = p.getString("autoCapsLang", null) ?: SpeechChoice.language(c),
                wantsCondensed = p.getBoolean("autoCapsCondensed", true),
                condensedTier = p.getInt("autoCapsCondensedTier", 1),
                verbatimTier = p.getInt("autoCapsVerbatimTier", SpeechChoice.tier(c)),
                preset = CaptionPreset.entries.firstOrNull { it.name == p.getString("autoCapsPreset", null) } ?: CaptionPreset.TV,
                custom = decodeProfile(p.getString("autoCapsCustom", null)),
            )
        }
    }
}

/** The ranges the profile's values are chosen in. */
internal object CaptionLimits {
    val CHARS = 16..60
    val LINES = 1..3
    val GAP = 0..12
    val TARGET_CPS = 8.0..24.0
    val MAX_CPS = 10.0..30.0
    val MIN_SECONDS = 0.3..3.0
    val MAX_SECONDS = 1.0..12.0
    val PAUSE = 0.1..1.5
    val LONG_PAUSE = 0.2..3.0
    val EXTENSION = 0.0..2.0
    val SNAP = 0.0..0.5
}

/**
 * Within [CaptionLimits], and with each pair in order (the target speed below the highest, the shortest time below the
 * longest, a pause below a long one): the value just changed since [from] stays, and takes the other one along.
 */
internal fun CaptionProfile.limited(from: CaptionProfile = this): CaptionProfile {
    val def = CaptionProfile.TV
    fun d(v: Double, r: ClosedFloatingPointRange<Double>, or: Double) = (if (v.isFinite()) v else or).coerceIn(r)
    fun pair(low: Double, high: Double, was: Double): Pair<Double, Double> =
        if (low <= high) low to high else if (low != was) low to low else high to high
    val (target, most) = pair(d(targetCps, CaptionLimits.TARGET_CPS, def.targetCps), d(maxCps, CaptionLimits.MAX_CPS, def.maxCps), from.targetCps)
    val (shortest, longest) = pair(d(minSeconds, CaptionLimits.MIN_SECONDS, def.minSeconds), d(maxSeconds, CaptionLimits.MAX_SECONDS, def.maxSeconds), from.minSeconds)
    val (short, long) = pair(d(pause, CaptionLimits.PAUSE, def.pause), d(longPause, CaptionLimits.LONG_PAUSE, def.longPause), from.pause)
    return copy(
        maxChars = maxChars.coerceIn(CaptionLimits.CHARS), maxLines = maxLines.coerceIn(CaptionLimits.LINES),
        targetCps = target, maxCps = most, minSeconds = shortest, maxSeconds = longest,
        gapFrames = gapFrames.coerceIn(CaptionLimits.GAP), pause = short, longPause = long,
        extension = d(extension, CaptionLimits.EXTENSION, def.extension), snapSeconds = d(snapSeconds, CaptionLimits.SNAP, def.snapSeconds),
    )
}

/** [v] to the nearest whole [step], without the last digits a sum of steps leaves. */
internal fun stepped(v: Double, step: Double): Double = Math.round(Math.round(v / step) * step * 1000) / 1000.0

internal fun encodeProfile(p: CaptionProfile): String = JSONObject()
    .put("maxChars", p.maxChars).put("maxLines", p.maxLines).put("targetCps", p.targetCps).put("maxCps", p.maxCps)
    .put("minSeconds", p.minSeconds).put("maxSeconds", p.maxSeconds).put("gapFrames", p.gapFrames)
    .put("snap", p.snap).put("balance", p.balance).put("pause", p.pause).put("longPause", p.longPause)
    .put("extension", p.extension).put("snapSeconds", p.snapSeconds).toString()

/** A saved profile; what is missing or can't be read is the TV profile's. */
internal fun decodeProfile(s: String?): CaptionProfile {
    val d = CaptionProfile.TV
    val o = s?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return d
    return CaptionProfile(
        maxChars = o.optInt("maxChars", d.maxChars), maxLines = o.optInt("maxLines", d.maxLines),
        targetCps = o.optDouble("targetCps", d.targetCps), maxCps = o.optDouble("maxCps", d.maxCps),
        minSeconds = o.optDouble("minSeconds", d.minSeconds), maxSeconds = o.optDouble("maxSeconds", d.maxSeconds),
        gapFrames = o.optInt("gapFrames", d.gapFrames), snap = o.optBoolean("snap", d.snap), balance = o.optBoolean("balance", d.balance),
        pause = o.optDouble("pause", d.pause), longPause = o.optDouble("longPause", d.longPause),
        extension = o.optDouble("extension", d.extension), snapSeconds = o.optDouble("snapSeconds", d.snapSeconds),
    ).limited()
}

/** The last run's check as it stands now: the captions on its track, and those still to look at. */
data class CaptionReview(val total: Int, val toReview: List<UiCaption>, val averageCps: Double) {
    val fine: Int get() = total - toReview.size
}

private fun flat(s: String) = s.trim().replace(Regex("\\s+"), " ")

/**
 * [report] against the [captions] now on the automatic track. A caption is found by its text: it follows along
 * when an edit moves it, and one rewritten or deleted since is no longer asked about. Null when nothing
 * of the report is left there (undone, or replaced).
 */
fun captionReview(report: CaptionReport?, captions: List<UiCaption>): CaptionReview? {
    if (report == null || captions.isEmpty()) return null
    val byText = captions.sortedBy { it.start }.groupBy { flat(it.text) }
    val lines = report.lines.sortedBy { it.start }
    val counts = HashMap<String, Int>()
    val byTime = lines.associate { line ->
        val text = flat(line.text)
        val index = counts[text] ?: 0
        counts[text] = index + 1
        Math.round(line.start * 1000) to (line to index)
    }
    if (counts.keys.none { it in byText }) return null
    val used = HashSet<Long>()
    val left = report.review.sorted().mapNotNull { t ->
        val (line, index) = byTime[Math.round(t * 1000)] ?: return@mapNotNull null
        val text = flat(line.text)
        val same = byText[text].orEmpty()
        // When an edit changed the number of occurrences, follow the nearest remaining match.
        val found = if (same.size == counts[text]) same[index] else same.filter { it.id !in used }.minByOrNull { abs(it.start - line.start) }
        found?.also { used += it.id }
    }.distinctBy { it.id }
    return CaptionReview(captions.size, left.sortedBy { it.start }, report.averageCps)
}

/** The caption to go to from the [selected] one, or from the playhead [at] when none of them is selected; past the last, the first. */
fun reviewStep(targets: List<UiCaption>, selected: Long?, at: Float, by: Int): UiCaption? {
    if (targets.isEmpty()) return null
    val i = targets.indexOfFirst { it.id == selected }
    if (i >= 0) return targets[(i + by).mod(targets.size)]
    return if (by > 0) targets.firstOrNull { it.start >= at } ?: targets.first() else targets.lastOrNull { it.start < at } ?: targets.last()
}
