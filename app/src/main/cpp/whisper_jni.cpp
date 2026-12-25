// JNI bridge to whisper.cpp: load model, transcribe 16 kHz mono audio, cancel, release.
// The result is JSON (UTF-8 bytes): [{"t0":ms,"t1":ms,"text":"..."}, ...].
#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cctype>
#include <string>
#include <vector>
#include "whisper.h"

namespace {

struct Ctx {
    whisper_context *w = nullptr;
    bool dtw = false;
    std::atomic<bool> abort{false};
};

struct Progress {
    JNIEnv *env = nullptr;
    jobject listener = nullptr;
    jmethodID method = nullptr;
};

void on_progress(whisper_context *, whisper_state *, int progress, void *user) {
    auto *p = static_cast<Progress *>(user);
    if (p->listener && p->method) {
        p->env->CallVoidMethod(p->listener, p->method, (jint) progress);
        if (p->env->ExceptionCheck()) p->env->ExceptionClear();
    }
}

bool on_abort(void *user) { return static_cast<Ctx *>(user)->abort.load(); }

void json_escape(std::string &out, const char *s) {
    for (const unsigned char *c = (const unsigned char *) s; *c; ++c) {
        switch (*c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (*c < 0x20) {
                    char b[8];
                    snprintf(b, sizeof b, "\\u%04x", *c);
                    out += b;
                } else {
                    out += (char) *c;
                }
        }
    }
}

void silent_log(ggml_log_level, const char *, void *) {}

whisper_alignment_heads_preset heads(const char *s) {
    std::string n = s ? s : "";
    if (n == "base") return WHISPER_AHEADS_BASE;
    if (n == "small") return WHISPER_AHEADS_SMALL;
    if (n == "medium") return WHISPER_AHEADS_MEDIUM;
    if (n == "base.en") return WHISPER_AHEADS_BASE_EN;
    if (n == "small.en") return WHISPER_AHEADS_SMALL_EN;
    if (n == "large-v3-turbo") return WHISPER_AHEADS_LARGE_V3_TURBO;
    return WHISPER_AHEADS_NONE;
}

// a word or only punctuation? ASCII letters/digits or any other UTF-8 byte (å, é – also a token holding only part of
// one) count as a word; the general punctuation block U+2000–U+206F (– … ”) does not.
bool has_word(const char *s) {
    for (const unsigned char *c = (const unsigned char *) s; *c; ++c) {
        if (isalnum(*c)) return true;
        if (*c == 0xE2 && (c[1] == 0x80 || c[1] == 0x81)) {
            if (c[2]) c += 2; else break;
            continue;
        }
        if (*c >= 0x80) return true;
    }
    return false;
}

// How long a token's text is: its letters and digits (UTF-8 characters; spaces and ASCII punctuation not counted), at
// most 9 – the measure a word's edge offsets follow (see words_by_dtw).
int token_chars(const char *s) {
    int n = 0;
    for (const unsigned char *c = (const unsigned char *) s; *c; ++c) {
        if (*c < 0x80) { if (isalnum(*c)) ++n; }
        else if ((*c & 0xC0) != 0x80) ++n;   // the first byte of a longer character
    }
    return n < 1 ? 1 : (n > 9 ? 9 : n);
}

/*
 * Word times by DTW (one word per segment: max_len 1 with word splitting). whisper's own token times put word edges
 * a median ~0.2 s off; the DTW alignment of the cross-attention is far tighter. whisper.cpp gives each token the
 * time the alignment LEAVES it (the first jump goes to the first token), a time inside the token's own sound: the
 * longer the token, the further from its start. So a word starts [startMs] + [startCharMs] for each character of its
 * first token before that token's DTW time, and ends [endMs] + [endCharMs] per character of its last token after
 * that one's – offsets measured per model against speech with known word edges (KB-Whisper on Swedish, the other
 * models on English, German and Spanish; with one offset whatever the token, a language split into short tokens
 * needed another than one of whole-word tokens: about 200 ms against 300). Neighbours that overlap meet halfway.
 * Segments without a DTW time keep whisper's times; punctuation keeps the previous word's end.
 *
 * [raw] (measuring the offsets, never a transcript to use): each word's times are its first and last token's DTW
 * times as they are, in whole 10 ms, with that token's length in the last digit (start 1234 = 1.23 s, 4 characters).
 */
void words_by_dtw(whisper_context *w, std::vector<std::pair<int64_t, int64_t>> &times, int startMs, int endMs, int startCharMs, int endCharMs, bool raw) {
    const whisper_token eot = whisper_token_eot(w);
    std::vector<bool> word(times.size());
    int prev = -1;
    for (int i = 0; i < (int) times.size(); ++i) {
        if (!(word[i] = has_word(whisper_full_get_segment_text(w, i)))) continue;
        int64_t first = -1, last = -1;
        int firstChars = 1, lastChars = 1;
        for (int k = 0; k < whisper_full_n_tokens(w, i); ++k) {
            if (whisper_full_get_token_id(w, i, k) >= eot) continue;
            const char *text = whisper_full_get_token_text(w, i, k);
            if (!has_word(text)) continue;
            const int64_t t = whisper_full_get_token_t_dtw(w, i, k);
            if (t < 0) continue;
            if (first < 0) { first = t; firstChars = token_chars(text); }
            last = t; lastChars = token_chars(text);
        }
        if (first < 0) { prev = i; continue; }
        if (raw) { times[i] = {first * 10 + firstChars, last * 10 + lastChars}; prev = i; continue; }
        int64_t t0 = std::max<int64_t>(0, first * 10 - (startMs + startCharMs * firstChars));
        int64_t t1 = std::max(t0 + 50, last * 10 + endMs + endCharMs * lastChars);
        if (prev >= 0 && times[prev].second > t0) {
            const int64_t mid = std::max((times[prev].second + t0) / 2, times[prev].first + 50);
            times[prev].second = mid;
            t0 = std::max(t0, mid);
            t1 = std::max(t1, t0 + 50);
        }
        times[i] = {t0, t1};
        prev = i;
    }
    // punctuation ends where the word before it ends (it is joined onto that word)
    for (int i = 1; i < (int) times.size(); ++i)
        if (!word[i]) times[i] = {times[i - 1].second, times[i - 1].second};
}

// The mean probability of a segment's text tokens, in thousandths (0: none).
int segment_permille(whisper_context *w, int i) {
    const whisper_token eot = whisper_token_eot(w);
    float sum = 0;
    int n = 0;
    for (int k = 0; k < whisper_full_n_tokens(w, i); ++k) {
        if (whisper_full_get_token_id(w, i, k) >= eot) continue;
        sum += whisper_full_get_token_p(w, i, k);
        ++n;
    }
    return n ? (int) (sum / n * 1000) : 0;
}

} // namespace

extern "C" {

// [dtwHeads]: the model's alignment heads ("base", "small", "medium", "base.en", "small.en", "large-v3-turbo") for word
// times by DTW, or null. DTW needs flash
// attention off – only used for word transcripts, where the times decide where text-based edits cut.
JNIEXPORT jlong JNICALL Java_se_gendut_klipp_engine_Whisper_nativeInit(JNIEnv *env, jclass, jstring path, jstring dtwHeads) {
    whisper_log_set(silent_log, nullptr);
    const char *p = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    if (!p) return 0;
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    const char *dh = dtwHeads ? env->GetStringUTFChars(dtwHeads, nullptr) : nullptr;
    const whisper_alignment_heads_preset preset = heads(dh);
    if (dh) env->ReleaseStringUTFChars(dtwHeads, dh);
    if (preset != WHISPER_AHEADS_NONE) {
        cp.flash_attn = false;
        cp.dtw_token_timestamps = true;
        cp.dtw_aheads_preset = preset;
    }
    whisper_context *w = whisper_init_from_file_with_params(p, cp);
    env->ReleaseStringUTFChars(path, p);
    if (!w) return 0;
    auto *c = new Ctx();
    c->w = w;
    c->dtw = preset != WHISPER_AHEADS_NONE;
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT void JNICALL Java_se_gendut_klipp_engine_Whisper_nativeFree(JNIEnv *, jclass, jlong h) {
    auto *c = reinterpret_cast<Ctx *>(h);
    if (!c) return;
    whisper_free(c->w);
    delete c;
}

JNIEXPORT void JNICALL Java_se_gendut_klipp_engine_Whisper_nativeAbort(JNIEnv *, jclass, jlong h) {
    auto *c = reinterpret_cast<Ctx *>(h);
    if (c) c->abort.store(true);
}

// Both kinds of listening. [retryThreshold] > 0: the second listen to a short piece (nativeRetry), with that voice
// detection threshold and each word's probability in the result; 0: the ordinary one.
static jbyteArray transcribe(
        JNIEnv *env, jlong h, jfloatArray pcm, jstring lang, jint threads, jint maxLen, jstring prompt, jstring vadModel,
        jint dtwStartMs, jint dtwEndMs, jint dtwStartCharMs, jint dtwEndCharMs, jboolean dtwRaw, jobject listener, float retryThreshold) {
    auto *c = reinterpret_cast<Ctx *>(h);
    if (!c || !pcm) return nullptr;
    // (an abort asked for before this began holds: the context is one job's, never used again after a call-off)
    if (c->abort.load()) return nullptr;

    whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
    wp.beam_search.beam_size = 2;
    wp.n_threads = threads > 0 ? threads : 4;
    wp.translate = false;
    wp.print_progress = false;
    wp.print_realtime = false;
    wp.print_special = false;
    wp.print_timestamps = false;
    // short lines for captions: word wrap at no more than maxLen characters
    wp.token_timestamps = maxLen > 0;
    wp.max_len = maxLen > 0 ? maxLen : 0;
    wp.split_on_word = true;
    wp.suppress_nst = true;

    const char *l = lang ? env->GetStringUTFChars(lang, nullptr) : nullptr;
    wp.language = (l && *l) ? l : "auto";
    wp.detect_language = false;
    const char *pr = prompt ? env->GetStringUTFChars(prompt, nullptr) : nullptr;
    if (pr && *pr) wp.initial_prompt = pr;
    // voice activity detection (Silero): only the parts with speech are transcribed – no invented text over room
    // noise, music or silence, and long pauses are skipped
    const char *vm = vadModel ? env->GetStringUTFChars(vadModel, nullptr) : nullptr;
    if (vm && *vm) {
        wp.vad = true;
        wp.vad_model_path = vm;
        wp.vad_params = whisper_vad_default_params();
    }
    if (retryThreshold > 0) {
        // (VAD stays on: the context keeps the last run's VAD time mapping, and only a run with VAD is sure to replace it)
        wp.vad_params.threshold = retryThreshold;
        wp.vad_params.min_speech_duration_ms = 120;
        wp.vad_params.speech_pad_ms = 200;
        wp.no_context = true;
        // one careful try: no guessing at higher temperatures
        wp.temperature_inc = 0.0f;
    }

    Progress prog;
    prog.env = env;
    prog.listener = listener;
    if (listener) {
        jclass k = env->GetObjectClass(listener);
        prog.method = env->GetMethodID(k, "onProgress", "(I)V");
        env->DeleteLocalRef(k);
        if (env->ExceptionCheck()) { env->ExceptionClear(); prog.method = nullptr; }
    }
    wp.progress_callback = on_progress;
    wp.progress_callback_user_data = &prog;
    wp.abort_callback = on_abort;
    wp.abort_callback_user_data = c;

    jsize n = env->GetArrayLength(pcm);
    jfloat *data = env->GetFloatArrayElements(pcm, nullptr);
    if (!data) {
        // out of memory: nothing to listen to (the Java exception stays pending and is rethrown)
        if (l) env->ReleaseStringUTFChars(lang, l);
        if (pr) env->ReleaseStringUTFChars(prompt, pr);
        return nullptr;
    }
    int r = whisper_full(c->w, wp, data, n);
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
    if (l) env->ReleaseStringUTFChars(lang, l);
    if (pr) env->ReleaseStringUTFChars(prompt, pr);
    if (vm) env->ReleaseStringUTFChars(vadModel, vm);
    if (r != 0 || c->abort.load()) return nullptr;

    // With VAD, a segment's start after a long pause is placed where the previous speech ended (whisper maps the
    // joined speech back to the original time only roughly) – it is clamped into the speech segment it ends in.
    std::vector<std::pair<int64_t, int64_t>> speech;
    for (int i = 0; i < whisper_full_n_vad_segments(c->w); ++i)
        speech.emplace_back(whisper_full_get_vad_segment_t0(c->w, i), whisper_full_get_vad_segment_t1(c->w, i));

    const int segs = whisper_full_n_segments(c->w);
    // times in ms: whisper's segment times (hundredths of a second), or for word transcripts the DTW word times
    std::vector<std::pair<int64_t, int64_t>> times(segs);
    for (int i = 0; i < segs; ++i) {
        int64_t t0 = whisper_full_get_segment_t0(c->w, i), t1 = whisper_full_get_segment_t1(c->w, i);
        for (auto &sp : speech) {
            if (t1 > sp.first && t1 <= sp.second + 2) { if (t0 < sp.first) t0 = sp.first; break; }
        }
        times[i] = {t0 * 10, t1 * 10};
    }
    if (c->dtw && maxLen == 1) words_by_dtw(c->w, times, dtwStartMs, dtwEndMs, dtwStartCharMs, dtwEndCharMs, dtwRaw == JNI_TRUE);

    std::string out = "[";
    for (int i = 0; i < segs; ++i) {
        if (i) out += ',';
        out += "{\"t0\":" + std::to_string(times[i].first);
        out += ",\"t1\":" + std::to_string(times[i].second);
        out += ",\"text\":\"";
        json_escape(out, whisper_full_get_segment_text(c->w, i));
        out += '"';
        if (retryThreshold > 0) out += ",\"p\":" + std::to_string(segment_permille(c->w, i));
        out += '}';
    }
    out += "]";
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

// [dtwStartMs]/[dtwEndMs]/[dtwStartCharMs]/[dtwEndCharMs]/[dtwRaw] (word transcripts on a DTW context, maxLen 1): see
// words_by_dtw above.
JNIEXPORT jbyteArray JNICALL Java_se_gendut_klipp_engine_Whisper_nativeTranscribe(
        JNIEnv *env, jclass, jlong h, jfloatArray pcm, jstring lang, jint threads, jint maxLen, jstring prompt, jstring vadModel,
        jint dtwStartMs, jint dtwEndMs, jint dtwStartCharMs, jint dtwEndCharMs, jboolean dtwRaw, jobject listener) {
    return transcribe(env, h, pcm, lang, threads, maxLen, prompt, vadModel, dtwStartMs, dtwEndMs, dtwStartCharMs, dtwEndCharMs, dtwRaw, listener, 0.0f);
}

// The second listen to a short piece, word by word (see SpeechRetry.kt): as nativeTranscribe with maxLen 1, with
// "p" (the mean token probability in thousandths) for each word.
JNIEXPORT jbyteArray JNICALL Java_se_gendut_klipp_engine_Whisper_nativeRetry(
        JNIEnv *env, jclass, jlong h, jfloatArray pcm, jstring lang, jint threads, jstring vadModel, jfloat threshold,
        jint dtwStartMs, jint dtwEndMs, jint dtwStartCharMs, jint dtwEndCharMs) {
    if (!vadModel || !(threshold > 0)) return nullptr;
    return transcribe(env, h, pcm, lang, threads, 1, nullptr, vadModel, dtwStartMs, dtwEndMs, dtwStartCharMs, dtwEndCharMs, JNI_FALSE, nullptr, threshold);
}

// Silero's voice probability for each 512 samples of [pcm], or null. A VAD context of its own: the speech model's state
// is not touched ([h] is only asked whether the job was called off – before and after, the detection itself runs whole).
JNIEXPORT jfloatArray JNICALL Java_se_gendut_klipp_engine_Whisper_nativeSpeechProbs(
        JNIEnv *env, jclass, jlong h, jfloatArray pcm, jstring vadModel, jint threads) {
    auto *c = reinterpret_cast<Ctx *>(h);
    if (!c || !pcm || !vadModel || c->abort.load()) return nullptr;
    const char *vm = env->GetStringUTFChars(vadModel, nullptr);
    if (!vm) return nullptr;
    whisper_vad_context_params vp = whisper_vad_default_context_params();
    vp.n_threads = threads > 0 ? threads : 4;
    vp.use_gpu = false;
    whisper_vad_context *v = whisper_vad_init_from_file_with_params(vm, vp);
    env->ReleaseStringUTFChars(vadModel, vm);
    if (!v) return nullptr;
    jfloatArray arr = nullptr;
    if (jfloat *data = env->GetFloatArrayElements(pcm, nullptr)) {
        const bool ok = whisper_vad_detect_speech(v, data, env->GetArrayLength(pcm));
        env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
        if (ok && !c->abort.load()) {
            const int n = whisper_vad_n_probs(v);
            arr = env->NewFloatArray(n);
            if (arr) env->SetFloatArrayRegion(arr, 0, n, whisper_vad_probs(v));
        }
    }
    whisper_vad_free(v);
    return arr;
}

} // extern "C"
