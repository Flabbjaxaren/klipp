package se.gendut.klipp

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.SpeechFile
import java.io.File
import java.util.Locale

/** The language's name in the app's language; its country too when the phone has the language from several. */
internal fun speechLabel(l: SpeechFile.Language, all: List<SpeechFile.Language>, app: Locale): String {
    val shown = SpeechFile.shown(l.locale)
    val name = shown.getDisplayLanguage(app).replaceFirstChar { it.titlecase(app) }
    val country = shown.getDisplayCountry(app)
    return if (country.isNotEmpty() && all.count { SpeechFile.sameLanguage(it.locale, l.locale) } > 1) "$name ($country)" else name
}

/** The speech being made now, and whether only to be heard. */
private class Work { var job: Job? = null; var listening = false }

/** null when it fails or takes too long; a cancellation goes on. */
private suspend fun <T> quiet(run: suspend () -> T): T? =
    try { run() } catch (e: Exception) { if (e is CancellationException && e !is TimeoutCancellationException) throw e; null }

/** The speech engine's own list of voices to download; else the phone's speech settings. */
private fun openVoiceSettings(context: Context) {
    val install = TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA
    val engine = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.TTS_DEFAULT_SYNTH)
    val tries = listOfNotNull(engine?.takeIf { it.isNotEmpty() }?.let { Intent(install).setPackage(it) }, Intent(install),
        Intent("com.android.settings.TTS_SETTINGS"), Intent(android.provider.Settings.ACTION_SETTINGS))
    tries.any { runCatching { context.startActivity(it) }.isSuccess }
}

/**
 * Text read aloud by one of the phone's own voices, in a language of one's choice, placed at the playhead. [listen] plays
 * a file (or stops it); [playing] is the path of the one playing. [open] false: the sheet is closing, nothing more happens.
 */
@Composable
internal fun TextToSpeechCard(
    add: (File, String, Double) -> Unit,
    choose: ((File, String, Double) -> Unit)? = null,
    playing: String? = null,
    listen: (File?) -> Unit = {},
    open: Boolean = true,
    load: suspend (Context) -> List<SpeechFile.Language> = { SpeechFile.languages(it) },
    make: suspend (Context, String, SpeechFile.LocalVoice) -> SpeechFile.Result? = { c, t, v -> SpeechFile.make(c, t, v) },
) {
    val context = LocalContext.current
    val app = LocalConfiguration.current.locales[0]
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("klipp", Context.MODE_PRIVATE) }
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var reading by remember { mutableStateOf(true) }
    // null: no speech engine answers
    var found by remember { mutableStateOf<List<SpeechFile.Language>?>(emptyList()) }
    var kept by remember { mutableStateOf(prefs.getString("ttsLanguage", null)) }
    var round by remember { mutableIntStateOf(0) }
    val work = remember { Work() }
    fun drop() { work.job?.cancel(); work.job = null; work.listening = false; busy = false; listen(null) }
    fun changed() { error = null; drop() }
    // Read again on the way back from the phone's settings: a voice may have been downloaded there.
    LifecycleResumeEffect(Unit) {
        reading = true; round++; error = null
        onPauseOrDispose { if (work.listening) drop() else listen(null) }
    }
    LaunchedEffect(open) { if (!open) drop() }
    LaunchedEffect(round) {
        if (round == 0) return@LaunchedEffect
        found = quiet { load(context) }
        reading = false
    }
    val languages = remember(found, app) { found.orEmpty().let { all -> all.sortedWith(compareBy(java.text.Collator.getInstance(app)) { speechLabel(it, all, app) }) } }
    val language = SpeechFile.choose(languages, kept, app)
    var voiceName by remember(language?.key) { mutableStateOf(language?.let { prefs.getString("ttsVoice:${it.key}", null) }) }
    val voice = language?.let { l -> l.voices.firstOrNull { it.name == voiceName } ?: l.voices.firstOrNull() }

    // A change of the text or the voice, or the sheet closing, drops what is being made ([drop]).
    fun generate(listening: Boolean = false, use: (SpeechFile.Result, String) -> Unit) {
        val by = voice
        if (busy || !open || reading || text.isBlank() || by == null) return
        busy = true; error = null; work.listening = listening
        val draft = text.trim()
        work.job = scope.launch {
            var why = R.string.tts_error
            val r = quiet { make(context, draft, by).also { if (it == null) why = R.string.tts_failed } }
            busy = false; work.listening = false
            if (r == null) { error = why; if (why == R.string.tts_failed) { reading = true; round++ } } else use(r, draft)
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        OutlinedTextField(text, { text = it; changed() }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("ttsText"),
            placeholder = { Text(stringResource(R.string.tts_hint)) }, maxLines = 4)
        if (languages.isNotEmpty()) {
            val pickLanguage = @Composable { m: Modifier ->
                DropField(stringResource(R.string.tts_language), languages.map { Opt<String?>(it.key, speechLabel(it, languages, app), key = it.key) },
                    language?.key, "ttsLanguage", m) { kept = it; prefs.edit().putString("ttsLanguage", it).apply(); changed() }
            }
            val pickVoice: (@Composable (Modifier) -> Unit)? = if (language == null || language.voices.size < 2) null else { m ->
                DropField(stringResource(R.string.tts_voice), language.voices.mapIndexed { i, v -> Opt<String?>(v.name, stringResource(R.string.tts_voice_n, i + 1), key = "$i") },
                    voice?.name, "ttsVoice", m) { voiceName = it; prefs.edit().putString("ttsVoice:${language.key}", it).apply(); changed() }
            }
            // (one over the other where half the width wouldn't hold a language and its country)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth / LocalDensity.current.fontScale < 340.dp) Column { pickLanguage(Modifier); pickVoice?.invoke(Modifier) }
                else Row { pickLanguage(Modifier.weight(1f)); pickVoice?.invoke(Modifier.weight(1f)) }
            }
        }
        val problem = error?.let { stringResource(it) } ?: when {
            reading -> null
            found == null -> stringResource(R.string.tts_engine)
            languages.isEmpty() -> stringResource(R.string.tts_none)
            language == null -> stringResource(R.string.tts_missing, app.getDisplayLanguage(app).replaceFirstChar { it.titlecase(app) })
            else -> null
        }
        if (problem != null) Text(problem, color = K.Error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("ttsProblem"))
        val ready = voice != null && !reading && text.isNotBlank()
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PillButton(stringResource(if (busy) R.string.tts_busy else R.string.tts_add), {
                haptics.confirm()
                generate { r, draft -> listen(null); text = ""; add(r.file, draft.take(40), r.seconds) }
            }, Modifier.testTag("ttsAdd"), enabled = ready && !busy)
            if (playing != null) PillButton(stringResource(R.string.tts_stop), { listen(null) }, Modifier.testTag("ttsListen"), filled = false)
            else PillButton(stringResource(R.string.tts_listen), { generate(listening = true) { r, _ -> listen(r.file) } },
                Modifier.testTag("ttsListen"), filled = false, enabled = ready && !busy)
            if (choose != null) PillButton(stringResource(R.string.placement_place), { generate { r, draft -> choose(r.file, draft.take(40), r.seconds) } },
                Modifier.testTag("ttsPlace"), filled = false, enabled = ready && !busy)
        }
        Text(stringResource(R.string.tts_local), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        FlatTextButton(onClick = { drop(); openVoiceSettings(context) }, modifier = Modifier.padding(horizontal = 4.dp).testTag("ttsMore")) { Text(stringResource(R.string.tts_more)) }
    }
}
