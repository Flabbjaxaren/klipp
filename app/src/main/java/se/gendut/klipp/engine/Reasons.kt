package se.gendut.klipp.engine

/** Error reasons as the app says them. */
object Reasons {
    /**
     * [m] without a codec's whole configuration dump (Media3's "Codec exception: CodecInfo{…}" runs to some 600
     * characters), first line only, at most 120 characters.
     */
    fun short(m: String): String {
        val s = m.substringBefore(": CodecInfo{").substringBefore('\n').trim()
        return if (s.length > 120) s.take(117) + "…" else s
    }
}
