package se.gendut.klipp.engine

/**
 * The export's attempts in order ([Exporter]): the plan's settings; for HDR sources the other tone mapping; after a
 * failed 10-bit encode the plan's settings in 8-bit. Each only after the one before failed in making the file – never
 * after a failed save (the copy into the chosen folder or Movies: the whole file was made, an encode again would not
 * help), nor after a cancel.
 *
 * A15-F31: the 8-bit attempt was made with the settings as asked for rather than the plan's (an HLG the plan refused
 * went back on, with the other codec), also after a failed save, and the receipt never said the file was 8-bit.
 */
internal object ExportAttempts {
    /** What one attempt is made with: [hdrFallback] = the other tone mapping path (see VideoPipeline.toneMapMode). */
    data class Attempt(val settings: ExportSettings, val tenBit: Boolean, val hdrFallback: Boolean)

    /** A failure in saving the made file where it goes (the chosen folder, Movies): no encode again would help. */
    class SaveFailed(cause: Throwable) : Exception(cause.message, cause)

    /** The export's result, and whether it came from the 8-bit attempt after the 10-bit encode failed. */
    data class Outcome<T>(val result: Result<T>, val eightBit: Boolean, val usedAlternateTone: Boolean)

    /** [st]: the plan's settings ([ExportPlan.effective]), [tenBit] the plan's; [once] makes one attempt. */
    suspend fun <T> run(st: ExportSettings, tenBit: Boolean, anyHdr: Boolean, once: suspend (Attempt) -> Result<T>): Outcome<T> {
        suspend fun encode(settings: ExportSettings, ten: Boolean): Outcome<T> {
            val first = once(Attempt(settings, ten, hdrFallback = false))
            val alternate = anyHdr && retryable(first)
            val result = if (alternate) once(Attempt(settings, ten, hdrFallback = true)) else first
            return Outcome(result, tenBit && !ten, alternate)
        }
        val first = encode(st, tenBit)
        val final = if (tenBit && retryable(first.result))
            encode(st.copy(hdr = false, hlg = false, dolby = false, bitDepth = 8), false)
        else first
        return final.copy(result = saved(final.result))
    }

    /**
     * [r] failed in making the file (not cancelled, not in saving it): another attempt may help. Not an invalid attempt of
     * the test builds' prototype (TimeMap): the export stops with its error – another attempt would be made in the
     * baseline and saved as if the prototype had made it.
     */
    fun retryable(r: Result<*>): Boolean = r.exceptionOrNull().let {
        it != null && it !is kotlinx.coroutines.CancellationException && it !is SaveFailed && !TimeMap.isInvalidAttempt(it)
    }

    /** [r] with a failed save's own error (the cause [SaveFailed] carries). */
    fun <T> saved(r: Result<T>): Result<T> = (r.exceptionOrNull() as? SaveFailed)?.let { Result.failure(it.cause ?: it) } ?: r
}
