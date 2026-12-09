package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Text read aloud by the phone's own voice, to a sound file (kept per text and language). */
object SpeechFile {
    private const val TIMEOUT_MS = 60_000L

    class Result(val file: File, val seconds: Double)

    /** The text as speech; null = the phone has no voice of its own for the language ([offlineVoice]). */
    suspend fun make(context: Context, text: String, locale: Locale = Locale.getDefault()): Result? {
        val dir = File(context.filesDir, "speech").apply { mkdirs() }
        // (what earlier runs cut short left: a run's own part file goes with it now, B14)
        sweepTemps(dir, System.currentTimeMillis())
        val ready = CompletableDeferred<Int>()
        val tts = TextToSpeech(context.applicationContext) { ready.complete(it) }
        // this run's own part file: deleted on every way out unless published (a timeout, a cancellation, an error left it)
        var tmp: File? = null
        try {
            if (withTimeout(TIMEOUT_MS) { ready.await() } != TextToSpeech.SUCCESS) return null
            if (tts.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) return null
            // a voice on the phone itself, or none (the text never leaves the phone)
            val voice = offlineVoice(runCatching { tts.voices }.getOrNull().orEmpty(), locale) ?: return null
            if (tts.setVoice(voice) != TextToSpeech.SUCCESS) return null
            // (kept per voice: read once, played again from the file)
            val name = cacheName(locale, tts.defaultEngine, voice.name, text)
            val out = File(dir, "$name.wav")
            if (out.length() > 0) return Result(out, seconds(out))
            val done = CompletableDeferred<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.complete(true) }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { done.complete(false) }
                override fun onError(id: String?, code: Int) { done.complete(false) }
            })
            val t = File.createTempFile("$name.", ".tmp", dir)
            tmp = t
            if (tts.synthesizeToFile(text, null, t, name) != TextToSpeech.SUCCESS) return null
            if (!withTimeout(TIMEOUT_MS) { done.await() } || t.length() == 0L || !t.renameTo(out)) return null
            tmp = null
            return Result(out, seconds(out))
        } finally {
            tmp?.delete()
            tts.shutdown()
        }
    }

    /**
     * The voice the text is read with: one on the phone itself – never one that needs the network (it sends the text to
     * the engine's server; the alpha.15 review's F29) or one not downloaded yet – of the language, the locale's own
     * country first, then the best quality and the shortest wait. null: none.
     */
    internal fun offlineVoice(voices: Collection<android.speech.tts.Voice>, locale: Locale): android.speech.tts.Voice? =
        voices.filter { v -> v.locale.language == locale.language && !v.isNetworkConnectionRequired &&
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features.orEmpty() }
            .sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == locale.country }
                .thenByDescending { it.quality }.thenBy { it.latency })
            .firstOrNull()

    /** The kept file's name: per language, engine, voice and text – another voice reads the text anew (F28). */
    internal fun cacheName(locale: Locale, engine: String?, voice: String?, text: String): String =
        MessageDigest.getInstance("SHA-1").digest("$locale|$engine|$voice|$text".toByteArray()).joinToString("") { "%02x".format(it) }

    /** Part files a run left (the app closed in the middle): older than [STALE_MS] – none of a run still going. */
    internal fun sweepTemps(dir: File, now: Long) {
        dir.listFiles { f -> f.name.endsWith(".tmp") && now - f.lastModified() > STALE_MS }?.forEach { it.delete() }
    }

    private const val STALE_MS = 10 * 60_000L

    private fun seconds(f: File): Double {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.path)
            ex.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) / 1e6
        } finally { ex.release() }
    }
}
