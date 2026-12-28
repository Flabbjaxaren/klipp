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
    data class Outcome<T>(val result: Result<T>, val eightBit: Boolean, val usedAlternateTone: Boolean,
        /** The 10-bit encode failed and 8 bits weren't allowed (10 chosen by hand): no file was made. */
        val tenBitRefused: Boolean = false)

    /**
     * [st]: the plan's settings ([ExportPlan.effective]), [tenBit] the plan's; [once] makes one attempt. [eightBitAllowed]:
     * whether a failed 10-bit encode may become an 8-bit file (Auto) – not when 10 bits were chosen by hand.
     */
    suspend fun <T> run(st: ExportSettings, tenBit: Boolean, anyHdr: Boolean, eightBitAllowed: Boolean = true, once: suspend (Attempt) -> Result<T>): Outcome<T> {
        suspend fun encode(settings: ExportSettings, ten: Boolean): Outcome<T> {
            val first = once(Attempt(settings, ten, hdrFallback = false))
            val alternate = anyHdr && retryable(first)
            val result = if (alternate) once(Attempt(settings, ten, hdrFallback = true)) else first
            return Outcome(result, tenBit && !ten, alternate)
        }
        val first = encode(st, tenBit)
        if (tenBit && !eightBitAllowed && retryable(first.result)) return first.copy(tenBitRefused = true)
        val final = if (tenBit && retryable(first.result))
            encode(st.copy(hdr = false, hlg = false, dolby = false, bitDepth = 8), false)
        else first
        return final.copy(result = saved(final.result))
    }

    /**
     * [r] failed in making the file (not cancelled, not in saving it): another attempt may help. Not an invalid attempt of
     * the test builds' prototype (TimeMap): the export stops with its error – another attempt would be made in the
     * baseline and saved as if the prototype had made it. Nor a full disk: every attempt writes a file as large, and
     * the 8-bit one could be saved if room came meanwhile, though nothing was wrong with 10 bits.
     */
    fun retryable(r: Result<*>): Boolean = r.exceptionOrNull().let {
        it != null && it !is kotlinx.coroutines.CancellationException && it !is SaveFailed && it !is SourceChangedException && !TimeMap.isInvalidAttempt(it) && !outOfSpace(it)
    }

    /**
     * What the user is told of the failure [e]: its own message, but a full disk in words where the message is the
     * system's or Media3's ("Muxer error", the ENOSPC only in its cause). A message of Klipp's own with a full disk as its
     * cause stays (e.g. that the finished file was kept in Klipp).
     */
    fun failureText(e: Throwable?): String {
        val own = e?.message.orEmpty()
        val full = e is se.gendut.klipp.engine.mix.ContinuousExport.NoRoom || outOfSpace(java.io.IOException(own)) ||
            (e is androidx.media3.transformer.ExportException && outOfSpace(e))
        return if (full) se.gendut.klipp.Str.t(se.gendut.klipp.R.string.projectcontroller_out_of_space) else own
    }

    /** [e] came from encoding or drawing the video – where 10 bits can be the reason (not the sound, the reading or the card). */
    fun videoFailed(e: Throwable?): Boolean = (e as? androidx.media3.transformer.ExportException)?.errorCode.let {
        it != null && it in androidx.media3.transformer.ExportException.ERROR_CODE_ENCODER_INIT_FAILED..androidx.media3.transformer.ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
    }

    /** [r] with a failed save's own error (the cause [SaveFailed] carries). */
    fun <T> saved(r: Result<T>): Result<T> = (r.exceptionOrNull() as? SaveFailed)?.let { Result.failure(it.cause ?: it) } ?: r
}

/** An encoded file's bit rate as text (bit/s): below 1 Mbit/s in kbit/s – a still or synthetic picture said "0 Mbit/s". */
internal fun rateText(bitsPerSecond: Int): String =
    if (bitsPerSecond < 1_000_000) "%.0f kbit/s".format(bitsPerSecond / 1e3) else "%.0f Mbit/s".format(bitsPerSecond / 1e6)

/** An error with what caused it, for the log: Media3's own message ("Video frame processing error") hides the reason. */
internal fun causesOf(e: Throwable?): String =
    generateSequence(e) { it.cause }.take(6).joinToString(" ← ") { "${it.javaClass.simpleName}: ${it.message}" }.take(600)
