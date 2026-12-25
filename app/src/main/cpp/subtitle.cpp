// Stream a pinned F16 checkpoint through the same ggml reference quantizer on device and host.
// Only the build-time recipe determines shapes, offsets and types. No allocation depends on a download.
#include "ggml.h"
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <sstream>
#include <vector>

namespace {
template<class Progress>
bool convert(const char *source, const char *target, std::istream &recipe, Progress progress) {
    std::ifstream in(source, std::ios::binary);
    std::ofstream out(target, std::ios::binary);
    if (!in || !out) return false;
    auto read = [&](uint32_t &x) { return bool(recipe.read(reinterpret_cast<char *>(&x), 4)); };
    // Each operation copies literal GGML metadata, then converts one Safetensors slice.
    uint32_t ops;
    if (!read(ops) || ops < 2 || ops > 2000) return false;
    constexpr int batch = 65536;
    std::vector<ggml_fp16_t> half(batch);
    std::vector<float> fp(batch);
    std::vector<char> buf(1 << 20);
    for (uint32_t i = 0; i < ops; ++i) {
        uint32_t bytes, offset, count, type;
        if (!read(bytes) || bytes > buf.size() || !recipe.read(buf.data(), bytes) ||
            !out.write(buf.data(), bytes) || !read(offset) || !read(count) || !read(type) ||
            !in.seekg(offset) || !progress(i * 100 / ops)) return false;
        while (count) {
            const auto n = std::min<uint32_t>(count, batch);
            if (!in.read(reinterpret_cast<char *>(half.data()), n * 2)) return false;
            if (type == GGML_TYPE_F16) {
                out.write(reinterpret_cast<char *>(half.data()), n * 2);
            } else {
                ggml_fp16_to_fp32_row(half.data(), fp.data(), n);
                if (type == GGML_TYPE_F32) out.write(reinterpret_cast<char *>(fp.data()), n * 4);
                else if (type == GGML_TYPE_Q5_0 && n % 32 == 0) {
                    const auto size = ggml_quantize_chunk(GGML_TYPE_Q5_0, fp.data(), buf.data(), 0, 1, n, nullptr);
                    if (size != n / 32 * 22) return false;
                    out.write(buf.data(), size);
                } else return false;
            }
            if (!out) return false;
            count -= n;
        }
    }
    out.close();
    return bool(out) && progress(100);
}
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jboolean JNICALL
Java_se_gendut_klipp_engine_Whisper_nativeConvert(JNIEnv *env, jclass, jstring src, jstring dst,
                                                   jbyteArray plan, jobject listener) {
    const auto cb = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(I)V");
    if (!cb) return false;
    std::string bytes(env->GetArrayLength(plan), '\0');
    env->GetByteArrayRegion(plan, 0, bytes.size(), reinterpret_cast<jbyte *>(bytes.data()));
    if (env->ExceptionCheck()) return false;
    std::istringstream recipe(bytes);
    const char *s = env->GetStringUTFChars(src, nullptr);
    if (!s) return false;
    const char *t = env->GetStringUTFChars(dst, nullptr);
    int last = -1;
    const bool ok = t && convert(s, t, recipe, [&](int pct) {
        if (pct != last) env->CallVoidMethod(listener, cb, jint(last = pct));
        return !env->ExceptionCheck(); // propagate cancellation to the installer
    });
    if (t) env->ReleaseStringUTFChars(dst, t);
    env->ReleaseStringUTFChars(src, s);
    return ok;
}
#else
#include "whisper.h"
#include <iostream>
int main(int argc, char **argv) {
    if (argc != 5) return 2;
    std::ifstream recipe(argv[3], std::ios::binary);
    if (!convert(argv[1], argv[2], recipe, [](int) { return true; })) return 3;
    auto cfg = whisper_context_default_params();
    cfg.use_gpu = false;
    auto *w = whisper_init_from_file_with_params(argv[2], cfg);
    if (!w) return 4;
    std::ifstream pcm(argv[4], std::ios::binary | std::ios::ate);
    if (!pcm || pcm.tellg() <= 0 || pcm.tellg() > 16000 * 4 * 60) return 5;
    std::vector<float> audio(size_t(pcm.tellg()) / 4);
    pcm.seekg(0);
    pcm.read(reinterpret_cast<char *>(audio.data()), audio.size() * 4);
    auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.language = "sv";
    p.no_context = true;
    p.greedy.best_of = 1;
    p.temperature_inc = 0;
    p.print_progress = p.print_realtime = false;
    if (whisper_full(w, p, audio.data(), int(audio.size()))) return 6;
    for (int i = 0; i < whisper_full_n_segments(w); ++i) std::cout << whisper_full_get_segment_text(w, i);
    std::cout << std::endl;
    whisper_free(w);
}
#endif
