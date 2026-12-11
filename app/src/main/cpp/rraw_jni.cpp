// Rawr's RAW video (.rraw, from the Rawr 17U fork, utalpt/rawr) for the GPU develop (engine/Rraw.kt,
// McrawConvert). The file layout is Rawr's (video/RawVideoWriter.h there):
//   "RRAW" u32 version u32 headerBytes, the header JSON; then records: 4-byte type, u32 payloadBytes, i64 timestampNs, payload.
//   "VFRM": u32 width, height, bits, tileRows, tileCount, u32 tileBytes[tileCount], the tiles' lossless JPEG streams.
//   "META": f32 black[4] (R, Gr, Gb, B), f32 white, f32 asShotNeutral[3], i32 iso, i64 exposureNs (44 bytes); when
//     the camera's lens shading map changed (always on the first META that has one) it goes on with u32 cols, u32 rows,
//     f32 gains[rows][cols][4] (R, G on even rows, G on odd rows, B – Camera2's STATISTICS_LENS_SHADING_MAP). A META of
//     44 bytes keeps the last map. Files from Rawr builds before the map have none (#22; layout and reader after Klipp
//     Lab, by utalpt, and the Rawr 17U fork's RawVideoWriter.h).
//   "AUDI": signed 16-bit interleaved PCM.  "END ": the recording's stats (JSON).
// Opening reads only the record headers (an index); a frame is read and its tiles decoded when asked for, with the
// LJ92 decoder Rawr itself uses (third_party/lj92, TinyDNG's, MIT). Everything else (the header's colour, the levels
// per frame) goes to Kotlin as it is and becomes MotionCam's JSON keys there.
#include <jni.h>
#include <unistd.h>

#include <algorithm>
#include <climits>
#include <cstdint>
#include <cmath>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include "tiny_dng_ljpeg92_v2.h"

namespace {

struct Rec {
    int64_t offset;  // of the payload
    uint32_t bytes;
    int64_t ts;
};

struct Handle {
    int fd = -1;
    std::string header;
    std::vector<Rec> frames, metas, audio;
    std::vector<uint8_t> buf;  // the last frame's payload
};

void readAt(int fd, int64_t at, void* dst, size_t n) {
    auto* p = static_cast<uint8_t*>(dst);
    while (n > 0) {
        const ssize_t r = pread64(fd, p, n, at);
        if (r <= 0) throw std::runtime_error("RRAW: short read");
        p += r; at += r; n -= size_t(r);
    }
}

template <class T>
T le(const uint8_t* p) { T v; std::memcpy(&v, p, sizeof v); return v; }

void fail(JNIEnv* env, const std::exception& e) {
    if (env->ExceptionCheck()) return;
    jclass c = env->FindClass("java/lang/IllegalStateException");
    if (c) env->ThrowNew(c, e.what());
}

Handle& handle(jlong h) { return *reinterpret_cast<Handle*>(h); }

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeOpen(JNIEnv* env, jclass, jint fd) {
    try {
        auto h = std::make_unique<Handle>();
        h->fd = fd;
        const int64_t size = lseek64(fd, 0, SEEK_END);
        uint8_t head[12];
        readAt(fd, 0, head, 12);
        if (std::memcmp(head, "RRAW", 4) != 0) throw std::runtime_error("not a Rawr RAW video");
        const uint32_t headerBytes = le<uint32_t>(head + 8);
        if (headerBytes > (16u << 20) || 12 + int64_t(headerBytes) > size) throw std::runtime_error("RRAW: bad header");
        h->header.resize(headerBytes);
        readAt(fd, 12, h->header.data(), headerBytes);
        int64_t at = 12 + headerBytes;
        uint8_t r[16];
        while (at + 16 <= size) {
            readAt(fd, at, r, 16);
            const uint32_t n = le<uint32_t>(r + 4);
            const int64_t ts = le<int64_t>(r + 8);
            // a recording cut short (the phone stopped mid-write): the frames before it are kept
            if (at + 16 + int64_t(n) > size) break;
            const Rec rec{at + 16, n, ts};
            // (a frame of 8K × 8K at 16 bits is 128 MB uncompressed: anything larger is not a record of this format)
            if (n > (512u << 20)) throw std::runtime_error("RRAW: record too large");
            if (std::memcmp(r, "VFRM", 4) == 0) h->frames.push_back(rec);
            else if (std::memcmp(r, "META", 4) == 0) h->metas.push_back(rec);
            else if (std::memcmp(r, "AUDI", 4) == 0) h->audio.push_back(rec);
            at += 16 + n;
        }
        if (h->frames.empty()) throw std::runtime_error("RRAW has no video frames");
        return reinterpret_cast<jlong>(h.release());
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT void JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeClose(JNIEnv*, jclass, jlong h) {
    delete reinterpret_cast<Handle*>(h);
}

extern "C" JNIEXPORT jstring JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeHeader(JNIEnv* env, jclass, jlong h) {
    return env->NewStringUTF(handle(h).header.c_str());
}

// Per frame: timestamp, width, height (the size from each frame's own record head).
extern "C" JNIEXPORT jlongArray JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeFrames(JNIEnv* env, jclass, jlong h) {
    try {
        Handle& s = handle(h);
        std::vector<jlong> v;
        v.reserve(s.frames.size() * 3);
        uint8_t wh[8];
        for (size_t i = 0; i < s.frames.size(); ++i) {
            if (i == 0 || i + 1 == s.frames.size()) readAt(s.fd, s.frames[i].offset, wh, 8);
            v.push_back(s.frames[i].ts);
            v.push_back(le<uint32_t>(wh));
            v.push_back(le<uint32_t>(wh + 4));
        }
        jlongArray a = env->NewLongArray(jsize(v.size()));
        if (a) env->SetLongArrayRegion(a, 0, jsize(v.size()), v.data());
        return a;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}

// Per META record, 10 values: timestamp, black R Gr Gb B, white, neutral R G B, iso (exposure left out).
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeMetas(JNIEnv* env, jclass, jlong h) {
    try {
        Handle& s = handle(h);
        std::vector<jdouble> v;
        uint8_t m[48];
        for (const Rec& r : s.metas) {
            if (r.bytes < 40) continue;
            readAt(s.fd, r.offset, m, 40);
            v.push_back(double(r.ts));
            for (int k = 0; k < 8; ++k) v.push_back(le<float>(m + 4 * k));
            v.push_back(le<int32_t>(m + 32));
        }
        jdoubleArray a = env->NewDoubleArray(jsize(v.size()));
        if (a) env->SetDoubleArrayRegion(a, 0, jsize(v.size()), v.data());
        return a;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}

// The timestamps of the META records that carry a lens shading map, in file order.
extern "C" JNIEXPORT jlongArray JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeShadingTimes(JNIEnv* env, jclass, jlong h) {
    try {
        Handle& s = handle(h);
        std::vector<jlong> v;
        for (const Rec& r : s.metas) if (r.bytes > 52) v.push_back(r.ts);
        jlongArray a = env->NewLongArray(jsize(v.size()));
        if (a) env->SetLongArrayRegion(a, 0, jsize(v.size()), v.data());
        return a;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}

// Map [index] (of nativeShadingTimes): cols, rows, then gains[rows][cols][4]; null when it doesn't fit its record.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeShadingMap(JNIEnv* env, jclass, jlong h, jint index) {
    try {
        Handle& s = handle(h);
        int k = -1;
        for (const Rec& r : s.metas) {
            if (r.bytes <= 52) continue;
            if (++k != index) continue;
            uint8_t dim[8];
            readAt(s.fd, r.offset + 44, dim, 8);
            const uint32_t cols = le<uint32_t>(dim), rows = le<uint32_t>(dim + 4);
            // (Camera2's maps are a few dozen points a side: anything far larger is not a map)
            if (cols < 2 || rows < 2 || cols > 256 || rows > 256) return nullptr;
            const size_t n = size_t(cols) * rows * 4;
            if (52 + n * 4 > r.bytes) return nullptr;
            std::vector<float> g(n + 2);
            g[0] = float(cols); g[1] = float(rows);
            readAt(s.fd, r.offset + 52, g.data() + 2, n * 4);
            for (size_t i = 2; i < g.size(); ++i) if (!std::isfinite(g[i]) || g[i] <= 0.f || g[i] > 64.f) return nullptr;
            jfloatArray a = env->NewFloatArray(jsize(g.size()));
            if (a) env->SetFloatArrayRegion(a, 0, jsize(g.size()), g.data());
            return a;
        }
        return nullptr;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}

// Frame [index]'s CFA samples (16-bit, width x height) into [out]. Returns null when done, else the reason.
extern "C" JNIEXPORT jstring JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeDecodeTo(JNIEnv* env, jclass, jlong h, jint index, jobject out) {
    try {
        Handle& s = handle(h);
        if (index < 0 || size_t(index) >= s.frames.size()) throw std::runtime_error("RRAW: no such frame");
        const Rec& r = s.frames[size_t(index)];
        s.buf.resize(r.bytes);
        readAt(s.fd, r.offset, s.buf.data(), r.bytes);
        const uint8_t* p = s.buf.data();
        if (r.bytes < 20) throw std::runtime_error("RRAW: short frame");
        const uint32_t w = le<uint32_t>(p), hh = le<uint32_t>(p + 4), tileRows = le<uint32_t>(p + 12), tiles = le<uint32_t>(p + 16);
        if (!w || !hh || w > 16384 || hh > 16384 || !tileRows || !tiles || tiles > hh || 20 + size_t(tiles) * 4 > r.bytes)
            throw std::runtime_error("RRAW: bad frame head");
        // the tiles must cover every row: fewer left the rest of the reused buffer – the frame before – as this one's
        // picture, said decoded (F125)
        if (uint64_t(tiles) * tileRows < hh) throw std::runtime_error("RRAW: the tiles don't cover the frame");
        auto* dst = static_cast<uint16_t*>(env->GetDirectBufferAddress(out));
        if (!dst || env->GetDirectBufferCapacity(out) < jlong(size_t(w) * hh * 2)) throw std::runtime_error("RRAW frame buffer too small");
        size_t at = 20 + size_t(tiles) * 4;
        for (uint32_t i = 0; i < tiles; ++i) {
            const uint32_t len = le<uint32_t>(p + 20 + 4 * i);
            const uint32_t row0 = i * tileRows;
            if (at + len > r.bytes) throw std::runtime_error("RRAW: frame cut short");
            if (row0 >= hh) break;
            const uint32_t rows = std::min(tileRows, hh - row0);
            tdng_lj92 lj = nullptr;
            int w2 = 0, h2 = 0, bd = 0, comps = 0;
            if (tdng_lj92_open(&lj, p + at, int(len), &w2, &h2, &bd, &comps) != 0)
                throw std::runtime_error("RRAW: tile " + std::to_string(i) + " unreadable");
            // a tile is two half-width components (as CinemaDNG stores it): w2 * comps == the frame's width
            const bool ok = uint32_t(w2 * comps) == w && uint32_t(h2) == rows &&
                            tdng_lj92_decode(lj, dst + size_t(row0) * w, int(w), 0, nullptr, 0) == 0;
            tdng_lj92_close(lj);
            if (!ok) throw std::runtime_error("RRAW: tile " + std::to_string(i) + " decode");
            at += len;
        }
        return nullptr;
    } catch (const std::exception& e) { return env->NewStringUTF(e.what()); }
}

// Each AUDI block's time (ns, the frames' clock) and sample count (all channels), in pairs: Kotlin puts the blocks of
// nativeAudio where their times say (RawSound).
extern "C" JNIEXPORT jlongArray JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeAudioBlocks(JNIEnv* env, jclass, jlong h) {
    try {
        Handle& s = handle(h);
        std::vector<jlong> v;
        v.reserve(s.audio.size() * 2);
        for (const Rec& r : s.audio) { v.push_back(jlong(r.ts)); v.push_back(jlong((r.bytes & ~1u) / 2)); }
        jlongArray a = env->NewLongArray(jsize(v.size()));
        if (a) env->SetLongArrayRegion(a, 0, jsize(v.size()), v.data());
        return a;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}

// All the sound, interleaved 16-bit, the blocks end to end (placed by their times in Kotlin, see nativeAudioBlocks);
// [t0] gets the first block's time (ns, the frames' clock).
extern "C" JNIEXPORT jshortArray JNICALL
Java_se_gendut_klipp_engine_Rraw_nativeAudio(JNIEnv* env, jclass, jlong h, jlongArray t0) {
    try {
        Handle& s = handle(h);
        if (s.audio.empty()) return nullptr;
        size_t bytes = 0;
        for (const Rec& r : s.audio) bytes += r.bytes & ~1u;
        if (bytes / 2 > size_t(INT32_MAX)) throw std::runtime_error("RRAW sound too long");
        std::vector<int16_t> pcm(bytes / 2);
        size_t at = 0;
        for (const Rec& r : s.audio) {
            const size_t n = r.bytes & ~1u;
            readAt(s.fd, r.offset, reinterpret_cast<uint8_t*>(pcm.data()) + at, n);
            at += n;
        }
        const jlong first = s.audio.front().ts;
        env->SetLongArrayRegion(t0, 0, 1, &first);
        jshortArray a = env->NewShortArray(jsize(pcm.size()));
        if (a) env->SetShortArrayRegion(a, 0, jsize(pcm.size()), pcm.data());
        return a;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}
