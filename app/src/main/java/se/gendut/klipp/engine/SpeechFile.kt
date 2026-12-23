package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** Text read aloud by the phone's own voice, to a sound file (kept per text and language). */
object SpeechFile {
    private const val TIMEOUT_MS = 60_000L

    class Result(val file: File, val seconds: Double)

    /** One voice on the phone itself. [name] is the engine's own, not fit to show. */
    data class LocalVoice(val name: String, val locale: Locale)

    /** A language and its voices, the best first; [key] is kept as the user's choice. */
    data class Language(val key: String, val locale: Locale, val voices: List<LocalVoice>)

    /** The languages the phone can read by itself; throws when it has no speech engine that answers. */
    suspend fun languages(context: Context): List<Language> = withEngine(context) { tts ->
        withContext(Dispatchers.IO) { languages(tts.voices ?: throw IOException("no voice list")) }
    }

    /** One language per spoken language and country (British and American English are two). */
    internal fun languages(voices: Collection<Voice>): List<Language> =
        voices.filter(::onPhone).groupBy { key(it.locale) }.map { (key, all) ->
            // (an engine may list a language's standard voice twice, the second time as "…-language")
            val own = all.filterNot { it.name.endsWith("-language") }.ifEmpty { all }
            Language(key, all.first().locale, own.sortedWith(BEST.thenBy { it.name }).map { LocalVoice(it.name, it.locale) })
        }

    /** The language to begin with: the one kept, else the app's (its own country first); null = the phone lacks it. */
    internal fun choose(languages: List<Language>, kept: String?, app: Locale): Language? =
        languages.firstOrNull { it.key == kept } ?: languages.firstOrNull { it.key == key(app) }
            ?: languages.firstOrNull { sameLanguage(it.locale, app) }

    /** Engines write languages with two letters or three (sv-SE, swe-SWE): the same key for both. */
    internal fun key(l: Locale): String = language3(l) + "-" + (runCatching { l.isO3Country }.getOrNull() ?: l.country)

    private fun language3(l: Locale): String =
        (runCatching { l.isO3Language }.getOrNull() ?: l.language).let { if (it == "nob" || it == "nno") "nor" else it }

    internal fun sameLanguage(a: Locale, b: Locale) = language3(a) == language3(b)

    private val BEST = compareByDescending<Voice> { it.quality }.thenBy { it.latency }

    /** Never a voice that needs the network (it sends the text to the engine's server) or one not downloaded yet. */
    @Suppress("DEPRECATION") // (an older engine tells of the network only through its features)
    private fun onPhone(v: Voice): Boolean {
        val f = v.features.orEmpty()
        return !v.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in f &&
            (TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS !in f || TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS in f)
    }

    /** [l] with two-letter codes, which have names to show (swe-SWE → sv-SE). */
    internal fun shown(l: Locale): Locale {
        fun iso3(x: Locale, country: Boolean) = runCatching { if (country) x.isO3Country else x.isO3Language }.getOrNull()
        val language = if (l.language.length != 3) l.language else
            Locale.getISOLanguages().firstOrNull { iso3(Locale(it), false).equals(l.language, true) } ?: l.language
        val country = if (l.country.length != 3) l.country else
            Locale.getISOCountries().firstOrNull { iso3(Locale("", it), true).equals(l.country, true) } ?: l.country
        return Locale(language, country)
    }

    private suspend fun <T> withEngine(context: Context, use: suspend (TextToSpeech) -> T): T {
        val ready = CompletableDeferred<Int>()
        val tts = TextToSpeech(context.applicationContext) { ready.complete(it) }
        try {
            if (withTimeout(TIMEOUT_MS) { ready.await() } != TextToSpeech.SUCCESS) throw IOException("no speech engine")
            return use(tts)
        } finally { tts.shutdown() }
    }

    /**
     * The text as speech, read by [voice] (null: the best for [locale]); null = the phone has no such voice of its own.
     * Throws when the voice is there but the text couldn't be read.
     */
    suspend fun make(context: Context, text: String, voice: LocalVoice? = null, locale: Locale = voice?.locale ?: Locale.getDefault()): Result? =
        withEngine(context) { tts -> read(context, tts, text, voice, locale) }

    private suspend fun read(context: Context, tts: TextToSpeech, text: String, wanted: LocalVoice?, locale: Locale): Result? {
        val dir = File(context.filesDir, "speech").apply { mkdirs() }
        // (what earlier runs cut short left: a run's own part file goes with it now, B14)
        sweepTemps(dir, System.currentTimeMillis())
        // this run's own part file: deleted on every way out unless published (a timeout, a cancellation, an error left it)
        var tmp: File? = null
        try {
            // a voice on the phone itself, or none (the text never leaves the phone)
            val all = withContext(Dispatchers.IO) { runCatching { tts.voices }.getOrNull().orEmpty() }
            val voice = (if (wanted == null) offlineVoice(all, locale) else all.firstOrNull { it.name == wanted.name && key(it.locale) == key(wanted.locale) && onPhone(it) }) ?: return null
            if (tts.setVoice(voice) != TextToSpeech.SUCCESS) throw IOException("voice refused")
            // (kept per voice: read once, played again from the file)
            val name = cacheName(locale, tts.defaultEngine, voice.name, text)
            val out = File(dir, "$name.wav")
            // (one that can't be read is made again)
            if (out.length() > 0) runCatching { seconds(out) }.getOrNull()?.let { return Result(out, it) }
            val done = CompletableDeferred<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.complete(true) }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { done.complete(false) }
                override fun onError(id: String?, code: Int) { done.complete(false) }
            })
            val t = File.createTempFile("$name.", ".tmp", dir)
            tmp = t
            if (tts.synthesizeToFile(text, null, t, name) != TextToSpeech.SUCCESS) throw IOException("speech refused")
            if (!withTimeout(TIMEOUT_MS) { done.await() } || t.length() == 0L) throw IOException("speech failed")
            val length = seconds(t)
            if (!t.renameTo(out)) throw IOException("speech not kept")
            tmp = null
            return Result(out, length)
        } finally { tmp?.delete() }
    }

    /**
     * The voice the text is read with: one on the phone itself – never one that needs the network (it sends the text to
     * the engine's server; the alpha.15 review's F29) or one not downloaded yet – of the language, the locale's own
     * country first, then the best quality and the shortest wait. null: none.
     */
    internal fun offlineVoice(voices: Collection<Voice>, locale: Locale): Voice? =
        voices.filter { sameLanguage(it.locale, locale) && onPhone(it) }
            .sortedWith(compareByDescending<Voice> { key(it.locale) == key(locale) }.then(BEST))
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
