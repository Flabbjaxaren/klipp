package se.gendut.klipp.engine

/** A caption track's style after a change: its name (which carries Klipp's own settings) and what the engine's style is told. */
internal data class CaptionStyleChange(val name: String, val style: Map<String, Any>) {
    companion object {
        /** Where "below the middle" puts a caption block's center (a fraction of the frame's height from the top). */
        const val UNDER_MIDDLE = 0.6f

        private val WORD_KEYS = setOf("wordColor", "wordCount", "wordZoom")
        private val OWN_KEYS = setOf("preset", "social", "restoreOwn", "placement", "centerY", "wrapWidth")

        /** Keys that change the track's name (where Klipp keeps what the engine has no fields for) or set several values. */
        val KLIPP_KEYS = WORD_KEYS + OWN_KEYS + "reset"

        /**
         * [values] set on the track called [trackName] with style [now] ([tall]: a vertical sequence). Besides the engine's
         * own keys:
         *  * "preset" (a [CaptionPresets.Kind] name; "social" = Big social, as before): the preset's look – the track's own
         *    look is kept first when it is no preset, "restoreOwn" brings it back;
         *  * "placement" top / middle / under / bottom ("under" = below the middle, [UNDER_MIDDLE]), "centerY" its height;
         *  * the word marking ("wordColor", "" = off, "wordCount", "wordZoom").
         * A preset never changes the placement, the text or the times. null: "restoreOwn" with no look kept, nothing to do.
         */
        fun of(trackName: String, now: CaptionStyle, tall: Boolean, values: Map<String, Any>): CaptionStyleChange? {
            val v = HashMap<String, Any>()
            var saved = now.savedLook
            var centerY = now.centerY
            val preset = (values["preset"] as? String)?.let { n -> CaptionPresets.Kind.entries.firstOrNull { it.name == n } }
                ?: if (values["social"] == true) CaptionPresets.Kind.SOCIAL else null
            if (preset != null) {
                // the track's own look is kept, so it can be chosen again (a preset's isn't – it can be chosen anyway)
                if (CaptionPresets.of(now) == null) saved = CaptionPresets.encode(CaptionPresets.lookOf(now))
                v += CaptionPresets.look(preset, tall)
            }
            if (values["restoreOwn"] == true) {
                val own = saved?.let { CaptionPresets.decode(it) } ?: return null
                v += own
                saved = null
            }
            v += values - OWN_KEYS
            when (val pl = values["placement"] as? String) {
                null -> {}
                "under" -> { v["anchor"] = "middle"; if (centerY == null) centerY = UNDER_MIDDLE }
                else -> { v["anchor"] = pl; centerY = null }
            }
            (values["centerY"] as? Number)?.let { centerY = it.toFloat().coerceIn(0.05f, 0.95f) }
            var wrap = now.wrapWidth
            if (values.containsKey("wrapWidth")) wrap = (values["wrapWidth"] as? Number)?.toFloat()?.takeIf { it > 0f }?.coerceIn(0.2f, 0.9f)
            val reset = values["reset"] == true
            if (reset) { centerY = null; saved = null; wrap = null }
            val color = if (reset) "" else v["wordColor"] as? String ?: now.wordColor?.let { CaptionStyle.hex(it) } ?: ""
            val count = (v["wordCount"] as? Number)?.toInt() ?: if (reset) 0 else now.wordCount
            val zoom = (v["wordZoom"] as? Number)?.toFloat() ?: if (reset) 1f else now.wordZoom
            return CaptionStyleChange(CaptionStyle.shownName(trackName) + CaptionStyle.klippTag(color, count, zoom, centerY, saved, wrap), v - WORD_KEYS)
        }
    }
}
