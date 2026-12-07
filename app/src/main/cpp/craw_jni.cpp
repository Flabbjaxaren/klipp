#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>
#include <csetjmp>
#include <csignal>
#include <cstring>
#include <memory>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <thread>

#include "common/Clip.h"
#include "common/Json.h"

namespace {
using craw::tools::Clip;
using craw::tools::RawFrame;

// CRAW CFA values map each 2x2 tile to camera RGB. In recorded RGB, the
// bottom-right sample is unused and the other three samples form one pixel.
constexpr int bayer[4][4] = {{0, 1, 1, 2}, {1, 0, 2, 1}, {1, 2, 0, 1}, {2, 1, 1, 0}};
constexpr int rgbPlanes[] = {0, 1, 2};
// Camera2 lens shading planes are R, green on red row, green on blue row, B.
constexpr int shadingPlanes[4][4] = {{0, 1, 2, 3}, {1, 0, 3, 2}, {2, 3, 0, 1}, {3, 2, 1, 0}};

struct Plane {
    uint8_t* data;
    int row;
    int pixel;

    void put(int x, int y, unsigned value) const {
        const uint16_t word = value << 6;
        std::memcpy(data + size_t(y) * row + size_t(x) * pixel, &word, sizeof(word));
    }
};

Plane plane(JNIEnv* env, jobject buffer, int row, int pixel, int w, int h) {
    auto* ptr = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (!ptr || pixel < 2 || row < int64_t(w - 1) * pixel + 2 ||
        env->GetDirectBufferCapacity(buffer) < int64_t(h - 1) * row + int64_t(w - 1) * pixel + 2) {
        throw std::runtime_error("Invalid encoder image plane");
    }
    return {ptr, row, pixel};
}

using Color = std::array<float, 3>;
using Matrix = std::array<Color, 3>;

Matrix cameraToLogGamut(const craw::tools::ClipInfo& info, const Matrix& xyzToGamut) {
    const auto& forward = info.forwardMatrix1.size() == 9 ? info.forwardMatrix1 : info.forwardMatrix2;
    const bool calibrated = forward.size() == 9 &&
        std::all_of(forward.begin(), forward.end(), [](double v) { return std::isfinite(v) && std::abs(v) < 100; });
    constexpr Matrix d50ToD65{{{.9555766f, -.0230393f, .0631636f},
        {-.0282895f, 1.0099416f, .0210077f}, {.0122982f, -.0204830f, 1.3299098f}}};
    constexpr Matrix rec709ToXyz{{{.4123908f, .3575843f, .1804808f},
        {.212639f, .7151687f, .0721923f}, {.0193308f, .1191948f, .9505322f}}};
    Matrix cameraToXyz = rec709ToXyz;
    if (calibrated) {
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                cameraToXyz[r][c] = d50ToD65[r][0] * forward[c] +
                    d50ToD65[r][1] * forward[3 + c] + d50ToD65[r][2] * forward[6 + c];
            }
        }
    }
    Matrix result{};
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            result[r][c] = xyzToGamut[r][0] * cameraToXyz[0][c] +
                xyzToGamut[r][1] * cameraToXyz[1][c] + xyzToGamut[r][2] * cameraToXyz[2][c];
        }
    }
    return result;
}

constexpr float logLutMin = -.0625f;
constexpr int logLutScale = 4096;
constexpr size_t logLutSplit = 33024; // 8.0 = (8 + 0.0625) * 4096 (was 33280 = 8.0625: a step just above 8.0)
constexpr size_t logLutSize = logLutSplit + 120 * 64 + 1;

struct LogEncoding {
    Matrix matrix;
    float exposure;
    std::array<float, logLutSize> curve;
};

struct Source {
    Clip clip;
    std::unique_ptr<LogEncoding> encoding;
    explicit Source(int fd) : clip(fd, "CRAW import") {}
};

class Develop {
public:
    Develop(const RawFrame& raw, const Source& source)
        : raw_(raw), rgb_(source.clip.isRgb()), encoding_(*source.encoding) {
        if ((!rgb_ && (raw.cfa < 0 || raw.cfa > 3)) || raw.width < 2 || raw.height < 2 ||
            !std::isfinite(raw.white) || !std::all_of(raw.black.begin(), raw.black.end(),
                [&](double black) { return std::isfinite(black) && raw.white - black >= 1; })) {
            throw std::runtime_error("Invalid CRAW frame calibration");
        }
        double reference = 0;
        for (double n : raw.neutral) if (std::isfinite(n) && n > 0) reference = std::max(reference, n);
        for (int c = 0; c < 3; ++c) {
            const double n = raw.neutral[c];
            const double wb = std::isfinite(n) && n > 0 ? std::min(8.0, reference / n) : 1;
            whiteBalance_[c] = wb * encoding_.exposure;
        }
        for (int c = 0; c < 4; ++c) inverseRange_[c] = 1. / (raw.white - raw.black[c]);
        if (raw.shadingColumns > 0 && raw.shadingRows > 0 &&
            raw.shadingGains.size() == size_t(raw.shadingColumns) * raw.shadingRows * 4) {
            xShading_ = grid(raw.width, raw.shadingColumns, 4);
            yShading_ = grid(raw.height, raw.shadingRows, raw.shadingColumns * 4);
        }
    }

    // Each Bayer site's calibrated value (black, range, white balance, exposure, lens shading) once per frame, on
    // `threads` threads: at() read up to nine neighbours per pixel and worked out each one's shading every time –
    // about 0.5 s of a 12.5 MP frame's 0.55 s. The values are exactly what sample() gives.
    void prepare(int threads) {
        if (rgb_) return;
        const int w = int(raw_.width), h = int(raw_.height);
        sites_.resize(size_t(w) * h);
        std::atomic<int> next{0};
        auto work = [&] {
            for (int y; (y = next.fetch_add(1)) < h;) {
                float* out = sites_.data() + size_t(y) * w;
                for (int x = 0; x < w; ++x) out[x] = sample(x, y, channel(x, y));
            }
        };
        std::vector<std::jthread> pool;
        for (int i = 1; i < threads; ++i) pool.emplace_back(work);
        work();
    }

    Color at(int x, int y) const {
        Color camera{};
        const int w = int(raw_.width), h = int(raw_.height);
        if (!rgb_ && !sites_.empty() && x > 0 && y > 0 && x < w - 1 && y < h - 1) {
            // inside the frame: the same averages as the general case below – the 3x3 block's other two colours, from
            // its horizontal, vertical and diagonal neighbours (on a red or blue site the four sides share a colour)
            const float* r = sites_.data() + size_t(y) * w + x;
            const int own = channel(x, y), side = channel(x + 1, y), up = channel(x, y + 1), diag = channel(x + 1, y + 1);
            camera[own] = r[0];
            const float horizontal = r[-1] + r[1], vertical = r[-w] + r[w];
            if (side == up) camera[side] = (horizontal + vertical) * .25f;
            else { camera[side] = horizontal * .5f; camera[up] = vertical * .5f; }
            if (diag != own) camera[diag] = (r[-w - 1] + r[-w + 1] + r[w - 1] + r[w + 1]) * .25f;
        } else if (rgb_) {
            for (int c : rgbPlanes) camera[c] = sample(x * 2 + (c == 1), y * 2 + (c == 2), c);
        } else {
            int count[3]{};
            const int own = channel(x, y);
            camera[own] = sample(x, y, own);
            for (int yy = std::max(0, y - 1); yy <= std::min(int(raw_.height) - 1, y + 1); ++yy) {
                for (int xx = std::max(0, x - 1); xx <= std::min(int(raw_.width) - 1, x + 1); ++xx) {
                    const int c = channel(xx, yy);
                    if (c == own) continue;
                    camera[c] += sites_.empty() ? sample(xx, yy, c) : sites_[size_t(yy) * w + xx];
                    ++count[c];
                }
            }
            for (int c = 0; c < 3; ++c) if (count[c]) camera[c] /= count[c];
        }
        Color result{};
        for (int c = 0; c < 3; ++c) {
            const auto& m = encoding_.matrix[c];
            const float v = m[0] * camera[0] + m[1] * camera[1] + m[2] * camera[2];
            const float index = v <= 8.f ? (v - logLutMin) * logLutScale : logLutSplit + (v - 8.f) * 64.f;
            const float at = std::clamp(index, 0.f, float(logLutSize - 1));
            const size_t lo = size_t(at);
            const size_t hi = std::min(lo + 1, logLutSize - 1);
            result[c] = std::lerp(encoding_.curve[lo], encoding_.curve[hi], at - lo);
        }
        return result;
    }

private:
    int channel(int x, int y) const { return bayer[raw_.cfa][(y & 1) * 2 + (x & 1)]; }

    struct GridPoint { size_t first; size_t second; float fraction; };

    static std::vector<GridPoint> grid(unsigned size, int count, size_t stride) {
        std::vector<GridPoint> points(size);
        for (unsigned i = 0; i < size; ++i) {
            const float coordinate = std::clamp((i + .5f) / size * count - .5f, 0.f, float(count - 1));
            const int low = int(coordinate);
            points[i] = {low * stride, std::min(low + 1, count - 1) * stride, coordinate - low};
        }
        return points;
    }

    float sample(int x, int y, int c) const {
        const int site = rgb_ ? c : (y & 1) * 2 + (x & 1);
        const float normalized = (raw_.pixels[size_t(y) * raw_.width + x] - raw_.black[site]) * inverseRange_[site];
        float gain = 1;
        if (!xShading_.empty()) {
            constexpr int rgbShading[] = {0, 1, 3};
            const int plane = rgb_ ? rgbShading[c] : shadingPlanes[raw_.cfa][site];
            const auto& xx = xShading_[x];
            const auto& yy = yShading_[y];
            const auto* gains = raw_.shadingGains.data() + plane;
            const float a = std::lerp(gains[yy.first + xx.first], gains[yy.first + xx.second], xx.fraction);
            const float b = std::lerp(gains[yy.second + xx.first], gains[yy.second + xx.second], xx.fraction);
            const float value = std::lerp(a, b, yy.fraction);
            if (std::isfinite(value) && value > 0) gain = std::min(value, 8.f);
        }
        return std::max(normalized, 0.f) * whiteBalance_[c] * gain;
    }

    const RawFrame& raw_;
    bool rgb_;
    const LogEncoding& encoding_;
    std::array<float, 4> inverseRange_{};
    Color whiteBalance_{};
    std::vector<GridPoint> xShading_, yShading_;
    std::vector<float> sites_;
};

// How the phone was held, from the accelerometer (IMU_ chunks, type 2, Android device axes) over the take's first
// second: RawLens wrote no orientation, so a take filmed upright came in lying on its side. The angle is Android's
// OrientationEventListener's (0 = upright portrait), and the picture's clockwise turn the camera's usual one:
// sensor orientation plus it for the back camera, minus it for the front. Empty when the phone lay flat or the take
// has no accelerometer.
std::optional<int> heldRotation(const Clip& c, const craw::json::Value& meta) {
    const auto& reader = c.reader();
    const int64_t t0 = c.frameCount() ? reader.frame(0).timestampNs : 0;
    double sum[2][3]{};
    int count[2]{};
    for (const auto& chunk : reader.chunks()) {
        if (std::memcmp(chunk.fourcc.data(), "IMU_", 4) != 0 || !reader.crcOk(chunk)) continue;
        const auto payload = reader.payload(chunk);
        if (payload.size() < 8) continue;
        const auto* d = reinterpret_cast<const uint8_t*>(payload.data());
        uint32_t n;
        std::memcpy(&n, d + 4, 4);
        if (d[0] != 2 || payload.size() < 8 + size_t{n} * 20) continue;
        for (uint32_t i = 0; i < n; ++i) {
            int64_t t;
            float v[3];
            std::memcpy(&t, d + 8 + 20 * size_t{i}, 8);
            std::memcpy(v, d + 16 + 20 * size_t{i}, 12);
            if (!std::isfinite(v[0]) || !std::isfinite(v[1]) || !std::isfinite(v[2])) continue;
            const int early = t >= t0 && t - t0 <= 1'000'000'000 ? 0 : 1;
            for (int k = 0; k < 3; ++k) sum[early][k] += v[k];
            ++count[early];
        }
    }
    const int pick = count[0] ? 0 : 1;
    if (!count[pick]) return std::nullopt;
    const double x = sum[pick][0], y = sum[pick][1], z = sum[pick][2];
    // flat on its back or face (gravity mostly through the screen): no way to tell
    if (std::hypot(x, y) < .5 * std::sqrt(x * x + y * y + z * z)) return std::nullopt;
    // OrientationEventListener: X = -x, Y = -y, angle = 90 - atan2(-Y, X)
    const int angle = ((int(std::lround(90 - std::atan2(y, -x) * 180 / M_PI)) % 360) + 360) % 360;
    const int device = (angle + 45) / 90 * 90 % 360;
    const int sensor = ((int(meta["sensorOrientation"].num(90)) % 360) + 360) % 360;
    const bool front = meta["lensFacing"].str("back") == "front";
    return front ? (sensor - device + 360) % 360 : (sensor + device) % 360;
}

// The picture's clockwise turn: how the phone was held (the accelerometer) when the take has it – the physical fact –
// else an orientation the file states (the format's specification doesn't define that key: a stated 0 on an upright
// take left it lying on its side), else none.
int clipRotation(const Clip& c) {
    const auto meta = craw::json::parseOrEmpty(c.reader().metaJson());
    if (const auto held = heldRotation(c, meta)) return *held;
    return ((c.info().orientationDeg % 360) + 360) % 360;
}

// The file is read through a memory map: if it gets shorter while it is open (cut short, replaced, still being
// written), touching the lost part raises SIGBUS, which ended the whole app. Every call that reads the file runs on a
// guarded thread (CRAW_READS below): the signal jumps back to it and becomes an ordinary error ("damaged or
// incomplete"). Decoder threads never touch the map – a frame's bytes are copied on the guarded thread first
// (Clip::frameRaw). A SIGBUS on any other thread goes to the handler that was there before.
thread_local sigjmp_buf* busJump = nullptr;
struct sigaction previousBus{};

void onBus(int sig, siginfo_t* info, void* context) {
    if (busJump) siglongjmp(*busJump, 1);
    if (previousBus.sa_flags & SA_SIGINFO) {
        if (previousBus.sa_sigaction) { previousBus.sa_sigaction(sig, info, context); return; }
    } else if (previousBus.sa_handler != SIG_DFL && previousBus.sa_handler != SIG_IGN && previousBus.sa_handler) {
        previousBus.sa_handler(sig);
        return;
    }
    signal(SIGBUS, SIG_DFL);
    raise(SIGBUS);
}

void armBusGuard() {
    static std::once_flag once;
    std::call_once(once, [] {
        struct sigaction sa{};
        sa.sa_sigaction = onBus;
        sigemptyset(&sa.sa_mask);
        sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
        sigaction(SIGBUS, &sa, &previousBus);
    });
}

struct BusReset { ~BusReset() { busJump = nullptr; } };

void fail(JNIEnv* env, const std::exception& e) {
    if (!env->ExceptionCheck()) {
        env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
    }
}

Source& source(jlong handle) { return *reinterpret_cast<Source*>(handle); }

unsigned quantize(float v) { return unsigned(v + .5f); }
}

// At the top of a JNI call that reads the file (see armBusGuard): a SIGBUS while reading returns [fallback] with an
// IOException instead of ending the app.
#define CRAW_READS(fallback)                                                                          \
    armBusGuard();                                                                                    \
    sigjmp_buf busBuffer;                                                                             \
    if (sigsetjmp(busBuffer, 1)) {                                                                    \
        busJump = nullptr;                                                                            \
        fail(env, std::runtime_error("craw: the file got shorter while it was read"));                \
        return fallback;                                                                              \
    }                                                                                                 \
    busJump = &busBuffer;                                                                             \
    BusReset busReset;

extern "C" JNIEXPORT jlong JNICALL
Java_se_gendut_klipp_engine_CrawImport_open(JNIEnv* env, jobject, jint fd) {
    CRAW_READS(0)
    try {
        auto input = std::make_unique<Source>(fd);
        if (!input->clip.frameCount()) throw std::runtime_error("CRAW has no video frames");
        return reinterpret_cast<jlong>(input.release());
    } catch (const std::exception& e) {
        fail(env, e);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_se_gendut_klipp_engine_CrawImport_close(JNIEnv*, jobject, jlong handle) {
    delete &source(handle);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_se_gendut_klipp_engine_CrawImport_metadata(JNIEnv* env, jobject, jlong handle) {
    CRAW_READS(nullptr)
    // (reading frame 0 can throw – a C++ exception leaving a JNI function ends the process)
    try {
    const auto& c = source(handle).clip;
    const auto [w, h] = c.imageSize();
    const auto& info = c.info();
    const auto& audio = c.audio();
    const double fps = info.fpsNum / info.fpsDen;
    const int rotation = clipRotation(c);
    const jlong fields[] = {w, h, jlong(c.frameCount()), rotation,
        std::isfinite(fps) && fps >= 1 && fps <= 1000 ? jlong(std::round(fps * 1000)) : 30000,
        audio.channels, audio.sampleRate, jlong(audio.frames), c.reader().frame(0).timestampNs};
    auto result = env->NewLongArray(std::size(fields));
    if (result) env->SetLongArrayRegion(result, 0, std::size(fields), fields);
    return result;
    } catch (const std::exception& e) {
        fail(env, e);
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_se_gendut_klipp_engine_CrawImport_configure(JNIEnv* env, jobject, jlong handle,
    jfloatArray xyzToGamut, jfloatArray curve, jint ei) {
    CRAW_READS()
    try {
        auto& input = source(handle);
        auto encoding = std::make_unique<LogEncoding>();
        Matrix matrix{};
        if (env->GetArrayLength(xyzToGamut) != 9 || env->GetArrayLength(curve) != jsize(logLutSize)) {
            throw std::runtime_error("Invalid CRAW log encoding");
        }
        for (int r = 0; r < 3; ++r) env->GetFloatArrayRegion(xyzToGamut, r * 3, 3, matrix[r].data());
        env->GetFloatArrayRegion(curve, 0, logLutSize, encoding->curve.data());
        if (env->ExceptionCheck()) return;
        encoding->matrix = cameraToLogGamut(input.clip.info(), matrix);
        encoding->exposure = 1;
        if (ei > 0) {
            const double iso = input.clip.frameRaw(0).iso;
            const double base = std::isfinite(iso) && iso > 0 ? iso : 800;
            encoding->exposure = std::clamp(ei / base, .03125, 32.);
        }
        input.encoding = std::move(encoding);
    } catch (const std::exception& e) {
        fail(env, e);
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_se_gendut_klipp_engine_CrawImport_decode(JNIEnv* env, jobject, jlong handle, jint frame,
    jint w, jint h, jobject yBuffer, jint yRow, jint yPixel, jobject uBuffer, jint uRow, jint uPixel,
    jobject vBuffer, jint vRow, jint vPixel) {
    CRAW_READS(0)
    try {
        const auto& c = source(handle).clip;
        // 4:2:0 writes pixel pairs: an odd size would write one column/row past the planes checked below
        if (w < 2 || h < 2 || (w & 1) || (h & 1)) throw std::runtime_error("Invalid CRAW output size");
        if (!source(handle).encoding) throw std::runtime_error("CRAW log encoding not configured");
        const auto raw = c.frameRaw(frame, std::clamp(std::thread::hardware_concurrency(), 1u, 4u));

        const unsigned scale = c.isRgb() ? 2 : 1;
        if (raw.width / scale < unsigned(w) || raw.height / scale < unsigned(h) ||
            (raw.cfa == int(craw::Cfa::RGB)) != c.isRgb()) {
            throw std::runtime_error("CRAW frame layout changed");
        }
        const auto yPlane = plane(env, yBuffer, yRow, yPixel, w, h);
        const auto uPlane = plane(env, uBuffer, uRow, uPixel, w / 2, h / 2);
        const auto vPlane = plane(env, vBuffer, vRow, vPixel, w / 2, h / 2);
        // every core, rows handed out as they finish (big and little cores take different times)
        const int workers = int64_t(w) * h < 1'000'000 ? 1 : int(std::clamp(std::thread::hardware_concurrency(), 1u, 8u));
        Develop develop(raw, source(handle));
        develop.prepare(workers);
        const int sourceW = raw.width / scale, sourceH = raw.height / scale;
        struct AxisSample { int first, second; float weight; };
        const auto sampling = [](int from, int to) {
            std::vector<AxisSample> lookup(to);
            for (int i = 0; i < to; ++i) {
                const float position = std::clamp((i + .5f) * from / to - .5f, 0.f, float(from - 1));
                const int first = int(position);
                lookup[i] = {first, std::min(first + 1, from - 1), position - first};
            }
            return lookup;
        };
        const bool resize = sourceW != w || sourceH != h;
        const auto xLookup = resize ? sampling(sourceW, w) : std::vector<AxisSample>{};
        const auto yLookup = resize ? sampling(sourceH, h) : std::vector<AxisSample>{};
        auto writeRows = [&](int begin, int end, std::array<std::vector<Color>, 4>& rows) {
            std::array<int, 4> indices{-1, -1, -1, -1};
            std::array<int, 4> needed{};
            const auto developedRow = [&](int sy) -> const std::vector<Color>& {
                for (size_t i = 0; i < indices.size(); ++i) if (indices[i] == sy) return rows[i];
                size_t slot = 0;
                while (std::find(needed.begin(), needed.end(), indices[slot]) != needed.end()) ++slot;
                indices[slot] = sy;
                auto& row = rows[slot];
                for (int sx = 0; sx < sourceW; ++sx) row[sx] = develop.at(sx, sy);
                return row;
            };
            for (int y = begin; y < end; y += 2) {
                std::array<std::array<const std::vector<Color>*, 2>, 2> lines{};
                if (resize) {
                    needed = {yLookup[y].first, yLookup[y].second, yLookup[y + 1].first, yLookup[y + 1].second};
                    for (int dy = 0; dy < 2; ++dy) {
                        const auto& cy = yLookup[y + dy];
                        lines[dy] = {&developedRow(cy.first), &developedRow(cy.second)};
                    }
                }
                for (int x = 0; x < w; x += 2) {
                    float cb = 0, cr = 0;
                    for (int dy = 0; dy < 2; ++dy) {
                        for (int dx = 0; dx < 2; ++dx) {
                            Color rgb;
                            if (resize) {
                                const auto& cx = xLookup[x + dx];
                                const auto& cy = yLookup[y + dy];
                                const auto& a = *lines[dy][0];
                                const auto& b = *lines[dy][1];
                                for (int c = 0; c < 3; ++c) {
                                    rgb[c] = std::lerp(std::lerp(a[cx.first][c], a[cx.second][c], cx.weight),
                                        std::lerp(b[cx.first][c], b[cx.second][c], cx.weight), cy.weight);
                                }
                            } else {
                                rgb = develop.at(x + dx, y + dy);
                            }
                            const auto [r, g, b] = rgb;
                            const float luma = .2126f * r + .7152f * g + .0722f * b;
                            yPlane.put(x + dx, y + dy, quantize(std::clamp(64 + 876 * luma, 0.f, 1023.f)));
                            cb += b - luma;
                            cr += r - luma;
                        }
                    }
                    // cb/cr are the 2x2 block's sums: 224 x sum = 896 x average, 896 being 10-bit limited range's chroma scale
                    uPlane.put(x / 2, y / 2, quantize(std::clamp(512 + 224 * cb / 1.8556f, 0.f, 1023.f)));
                    vPlane.put(x / 2, y / 2, quantize(std::clamp(512 + 224 * cr / 1.5748f, 0.f, 1023.f)));
                }
            }
        };
        std::vector<std::array<std::vector<Color>, 4>> rowCaches(workers);
        if (resize) for (auto& cache : rowCaches) for (auto& row : cache) row.resize(sourceW);
        constexpr int band = 32;  // rows per hand-out (even: 4:2:0 writes row pairs)
        std::atomic<int> nextBand{0};
        auto bands = [&](int k) {
            for (int b; (b = nextBand.fetch_add(1)) * band < h;) writeRows(b * band, std::min(h, (b + 1) * band), rowCaches[k]);
        };
        std::vector<std::jthread> tasks;
        for (int k = 1; k < workers; ++k) tasks.emplace_back(bands, k);
        bands(0);
        tasks.clear(); // Join before the encoder receives the image.
        return raw.timestampNs;
    } catch (const std::exception& e) {
        fail(env, e);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_se_gendut_klipp_engine_CrawImport_pcm16(JNIEnv* env, jobject, jlong handle, jlong start,
    jint frames, jobject buffer) {
    CRAW_READS()
    try {
        const auto& c = source(handle).clip;
        const auto& audio = c.audio();
        const size_t samples = size_t(frames) * audio.channels;
        auto* out = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
        if (!out || env->GetDirectBufferCapacity(buffer) < int64_t(samples * 2) ||
            start < 0 || frames < 0 || uint64_t(start) + frames > audio.frames) {
            throw std::runtime_error("Invalid CRAW audio range");
        }
        const size_t stride = audio.format == 1 ? 2 : 3;
        const auto bytes = audio.frames * audio.channels * stride;
        const uint64_t payload = c.wavSize() - bytes - (bytes & 1);
        const auto offset = payload + uint64_t(start) * audio.channels * stride;
        if (stride == 2) {
            if (c.readWav(offset, out, samples * 2) != samples * 2) throw std::runtime_error("Short CRAW audio");
        } else {
            std::vector<uint8_t> pcm(samples * 3);
            if (c.readWav(offset, pcm.data(), pcm.size()) != pcm.size()) throw std::runtime_error("Short CRAW audio");
            for (size_t i = 0; i < samples; ++i) {
                out[2 * i] = pcm[3 * i + 1];
                out[2 * i + 1] = pcm[3 * i + 2];
            }
        }
    } catch (const std::exception& e) {
        fail(env, e);
    }
}

// ---- The GPU develop's reader (engine/Craw.kt, McrawConvert): each frame's CFA samples and its metadata as JSON with
// MotionCam's keys (blackLevel, asShotNeutral, lensShadingMap…), so .CRAW is developed as MotionCam RAW is – the same
// settings, quick import and speed. RGB-cell takes are not CFA: CrawImport develops those. After utalpt's Klipp Lab.

namespace {
std::string num(double v) {
    if (!std::isfinite(v)) return "0";
    char b[40];
    std::snprintf(b, sizeof b, "%.9g", v);
    return b;
}

template <class T>
std::string array(const T& v) {
    std::string s = "[";
    bool first = true;
    for (double x : v) { if (!first) s += ","; s += num(x); first = false; }
    return s + "]";
}

const char* cfaName(int cfa) {
    switch (cfa) { case 1: return "grbg"; case 2: return "gbrg"; case 3: return "bggr"; default: return "rggb"; }
}

std::vector<double> neutralOf(const std::string& metaJson) {
    const auto fm = craw::json::parseOrEmpty(metaJson);
    const auto& n = fm["asShotNeutral"];
    if (n.isArray() && n.size() == 3) {
        std::vector<double> v{n[0].num(1), n[1].num(1), n[2].num(1)};
        if (v[0] > 0 && v[1] > 0 && v[2] > 0) return v;
    }
    return {1, 1, 1};
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_se_gendut_klipp_engine_Craw_nativeOpen(JNIEnv* env, jclass, jint fd) {
    CRAW_READS(0)
    try {
        auto input = std::make_unique<Source>(fd);
        if (!input->clip.frameCount()) throw std::runtime_error("CRAW has no video frames");
        return reinterpret_cast<jlong>(input.release());
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT void JNICALL
Java_se_gendut_klipp_engine_Craw_nativeClose(JNIEnv*, jclass, jlong handle) {
    delete &source(handle);
}

// {"container":{…, "sensorOrientation": the turn}, "frames":[ns…], "firstFrame":{width,height,asShotNeutral,
// "orientation":0}, "audioRate", "audioChannels", "rgb"} – the turn as Mcraw.rotationOf reads it (sensor − 0)
extern "C" JNIEXPORT jstring JNICALL
Java_se_gendut_klipp_engine_Craw_nativeInfo(JNIEnv* env, jclass, jlong handle) {
    CRAW_READS(nullptr)
    try {
        const Clip& c = source(handle).clip;
        const auto& info = c.info();
        const auto [w, hh] = c.frameSize();
        std::string s = "{\"container\":{";
        s += "\"blackLevel\":" + array(info.black);
        s += ",\"whiteLevel\":" + num(info.white);
        s += std::string(",\"sensorArrangment\":\"") + cfaName(info.cfa) + "\"";
        if (info.colorMatrix1.size() == 9) s += ",\"colorMatrix1\":" + array(info.colorMatrix1);
        if (info.colorMatrix2.size() == 9) s += ",\"colorMatrix2\":" + array(info.colorMatrix2);
        if (info.forwardMatrix1.size() == 9) s += ",\"forwardMatrix1\":" + array(info.forwardMatrix1);
        if (info.forwardMatrix2.size() == 9) s += ",\"forwardMatrix2\":" + array(info.forwardMatrix2);
        if (info.calibration1.size() == 9) s += ",\"calibrationMatrix1\":" + array(info.calibration1);
        if (info.calibration2.size() == 9) s += ",\"calibrationMatrix2\":" + array(info.calibration2);
        s += ",\"sensorOrientation\":" + std::to_string(clipRotation(c));
        s += "},\"frames\":[";
        // the times from the chunk table (Reader::frame would read and check every frame's payload)
        bool firstTs = true;
        for (const auto& ch : c.reader().chunks()) {
            if (std::memcmp(ch.fourcc.data(), "FRAM", 4) != 0) continue;
            if (!firstTs) s += ",";
            s += std::to_string(ch.timestampNs);
            firstTs = false;
        }
        s += "],\"firstFrame\":{\"width\":" + std::to_string(w) + ",\"height\":" + std::to_string(hh);
        s += ",\"asShotNeutral\":" + array(neutralOf(c.reader().frame(0).metaJson)) + ",\"orientation\":0}";
        const auto& a = c.audio();
        s += ",\"audioRate\":" + std::to_string(a.format ? a.sampleRate : 0);
        s += ",\"audioChannels\":" + std::to_string(a.format ? a.channels : 0);
        s += std::string(",\"rgb\":") + (c.isRgb() ? "true" : "false") + "}";
        return env->NewStringUTF(s.c_str());
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}

// Frame [index]'s CFA samples (16-bit, width × height) into [out]; its metadata as JSON, or null when it failed.
extern "C" JNIEXPORT jstring JNICALL
Java_se_gendut_klipp_engine_Craw_nativeDecodeTo(JNIEnv* env, jclass, jlong handle, jint index, jobject out) {
    CRAW_READS(nullptr)
    try {
        const Clip& c = source(handle).clip;
        if (c.isRgb()) throw std::runtime_error("RGB-cell CRAW: not a CFA frame");
        if (index < 0 || size_t(index) >= c.frameCount()) throw std::runtime_error("CRAW: no such frame");
        const RawFrame raw = c.frameRaw(size_t(index), 2);
        auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(out));
        const size_t bytes = raw.pixels.size() * 2;
        if (!dst || env->GetDirectBufferCapacity(out) < jlong(bytes)) throw std::runtime_error("CRAW frame buffer too small");
        std::memcpy(dst, raw.pixels.data(), bytes);
        std::string s = "{\"asShotNeutral\":" + array(raw.neutral);
        s += ",\"dynamicBlackLevel\":" + array(raw.black);
        s += ",\"dynamicWhiteLevel\":" + num(raw.white);
        const size_t pts = size_t(raw.shadingColumns) * raw.shadingRows;
        if (pts > 0 && raw.shadingGains.size() == pts * 4) {
            s += ",\"lensShadingMapWidth\":" + std::to_string(raw.shadingColumns);
            s += ",\"lensShadingMapHeight\":" + std::to_string(raw.shadingRows);
            s += ",\"lensShadingMap\":[";
            for (int ch = 0; ch < 4; ++ch) {
                if (ch) s += ",";
                s += "[";
                for (size_t k = 0; k < pts; ++k) { if (k) s += ","; s += num(raw.shadingGains[k * 4 + ch]); }
                s += "]";
            }
            s += "]";
        }
        return env->NewStringUTF((s + "}").c_str());
    } catch (const std::exception&) { return nullptr; }
}

// All the sound, interleaved 16-bit (24-bit takes keep their top 16 bits); it starts with the first frame.
extern "C" JNIEXPORT jshortArray JNICALL
Java_se_gendut_klipp_engine_Craw_nativeAudio(JNIEnv* env, jclass, jlong handle) {
    CRAW_READS(nullptr)
    try {
        const Clip& c = source(handle).clip;
        const auto& audio = c.audio();
        if (audio.format == 0 || audio.channels <= 0 || audio.frames == 0) return nullptr;
        const uint64_t samples = audio.frames * uint64_t(audio.channels);
        if (samples > uint64_t(INT32_MAX)) throw std::runtime_error("CRAW sound too long");
        const size_t stride = audio.format == 1 ? 2 : 3;
        const uint64_t bytes = samples * stride;
        const uint64_t payload = c.wavSize() - bytes - (bytes & 1);
        std::vector<int16_t> pcm(samples);
        if (stride == 2) {
            if (c.readWav(payload, reinterpret_cast<uint8_t*>(pcm.data()), samples * 2) != samples * 2) throw std::runtime_error("Short CRAW audio");
        } else {
            std::vector<uint8_t> raw(samples * 3);
            if (c.readWav(payload, raw.data(), raw.size()) != raw.size()) throw std::runtime_error("Short CRAW audio");
            for (size_t i = 0; i < samples; ++i) pcm[i] = int16_t(uint16_t(raw[3 * i + 1]) | uint16_t(raw[3 * i + 2]) << 8);
        }
        jshortArray arr = env->NewShortArray(jsize(samples));
        if (arr) env->SetShortArrayRegion(arr, 0, jsize(samples), pcm.data());
        return arr;
    } catch (const std::exception& e) { fail(env, e); return nullptr; }
}
