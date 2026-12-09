// The app's DNG reader (app/src/main/cpp/dng_jni.cpp) tested on this computer: small DNGs are made here, written to
// temporary files and read by the reader's own code (its source included as it is, with the JDK's jni.h for the JNI
// part, which is not called). Not part of the app's build – run.sh builds and runs it.
//
// Allocations over 1 GB are refused (std::bad_alloc) instead of made: a reader that takes a corrupt size at its word
// fails here rather than filling the computer's memory.
#include <sys/types.h>

#include <cstdio>
#include <cstdlib>
#include <new>
#include <string>
#include <vector>

#define pread64 pread
#define off64_t off_t
#include "../../app/src/main/cpp/dng_jni.cpp"

static size_t bigAsked = 0;

void* operator new(size_t n) {
    if (n > (size_t(1) << 30)) { bigAsked = n; throw std::bad_alloc(); }
    if (void* p = std::malloc(n ? n : 1)) return p;
    throw std::bad_alloc();
}
void operator delete(void* p) noexcept { std::free(p); }
void operator delete(void* p, size_t) noexcept { std::free(p); }

namespace {

// A little-endian TIFF with one IFD: the raw image's tags, then their value arrays, then the samples
struct Writer {
    struct Tag { uint16_t tag, type; uint32_t count; std::vector<uint32_t> values; };
    std::vector<Tag> tags;
    void add(uint16_t tag, uint16_t type, std::vector<uint32_t> values, uint32_t count = 0) {
        tags.push_back({tag, type, count ? count : uint32_t(values.size()), std::move(values)});
    }
    static void put16(std::vector<uint8_t>& b, size_t at, uint32_t v) { b[at] = uint8_t(v); b[at + 1] = uint8_t(v >> 8); }
    static void put32(std::vector<uint8_t>& b, size_t at, uint32_t v) { for (int k = 0; k < 4; ++k) b[at + k] = uint8_t(v >> (8 * k)); }

    // [data] goes after the IFD and the arrays; the tags given as offsets into it ([dataTags]) are moved by where it lands
    std::vector<uint8_t> build(const std::vector<uint8_t>& data, std::vector<uint16_t> dataTags) {
        std::sort(tags.begin(), tags.end(), [](const Tag& a, const Tag& b) { return a.tag < b.tag; });
        const size_t ifdAt = 8, ifdLen = 2 + tags.size() * 12 + 4;
        size_t arrays = ifdAt + ifdLen;
        std::vector<size_t> arrayAt(tags.size(), 0);
        for (size_t i = 0; i < tags.size(); ++i) {
            const size_t bytes = size_t(Tiff::typeSize(tags[i].type)) * tags[i].values.size();
            if (bytes > 4) { arrayAt[i] = arrays; arrays += bytes; }
        }
        const size_t dataAt = arrays;
        std::vector<uint8_t> b(dataAt + data.size(), 0);
        b[0] = 'I'; b[1] = 'I'; put16(b, 2, 42); put32(b, 4, uint32_t(ifdAt));
        put16(b, ifdAt, uint32_t(tags.size()));
        for (size_t i = 0; i < tags.size(); ++i) {
            Tag t = tags[i];
            if (std::find(dataTags.begin(), dataTags.end(), t.tag) != dataTags.end()) for (auto& v : t.values) v += uint32_t(dataAt);
            const size_t e = ifdAt + 2 + i * 12;
            put16(b, e, t.tag); put16(b, e + 2, t.type); put32(b, e + 4, t.count);
            const size_t ts = Tiff::typeSize(t.type);
            const size_t at = arrayAt[i] ? arrayAt[i] : e + 8;
            if (arrayAt[i]) put32(b, e + 8, uint32_t(arrayAt[i]));
            for (size_t k = 0; k < t.values.size(); ++k) {
                if (ts == 1) b[at + k] = uint8_t(t.values[k]);
                else if (ts == 2) put16(b, at + 2 * k, t.values[k]);
                else put32(b, at + 4 * k, t.values[k]);
            }
        }
        std::copy(data.begin(), data.end(), b.begin() + long(dataAt));
        return b;
    }
};

uint16_t sample(uint32_t x, uint32_t y) { return uint16_t((x * 7 + y * 13) & 0xFFFF); }

// the tags every test file has: an uncompressed 16-bit CFA picture
Writer base(uint32_t w, uint32_t h) {
    Writer t;
    t.add(254, 4, {0});
    t.add(256, 4, {w});
    t.add(257, 4, {h});
    t.add(258, 3, {16});
    t.add(259, 3, {1});
    t.add(262, 3, {32803});
    t.add(277, 3, {1});
    t.add(33421, 3, {2, 2});
    t.add(33422, 1, {0, 1, 1, 2});
    return t;
}

// one strip per [rps] rows
std::vector<uint8_t> stripped(uint32_t w, uint32_t h, uint32_t rps) {
    Writer t = base(w, h);
    std::vector<uint8_t> data;
    std::vector<uint32_t> offs, lens;
    for (uint32_t y0 = 0; y0 < h; y0 += rps) {
        offs.push_back(uint32_t(data.size()));
        const uint32_t rows = std::min(rps, h - y0);
        for (uint32_t y = y0; y < y0 + rows; ++y) for (uint32_t x = 0; x < w; ++x) { uint16_t v = sample(x, y); data.push_back(uint8_t(v)); data.push_back(uint8_t(v >> 8)); }
        lens.push_back(rows * w * 2);
    }
    t.add(273, 4, offs);
    t.add(278, 4, {rps});
    t.add(279, 4, lens);
    return t.build(data, {273});
}

// tiles of [tw] × [th] (the edge tiles padded)
std::vector<uint8_t> tiled(uint32_t w, uint32_t h, uint32_t tw, uint32_t th) {
    Writer t = base(w, h);
    std::vector<uint8_t> data;
    std::vector<uint32_t> offs, lens;
    for (uint32_t ty = 0; ty < (h + th - 1) / th; ++ty) for (uint32_t tx = 0; tx < (w + tw - 1) / tw; ++tx) {
        offs.push_back(uint32_t(data.size()));
        for (uint32_t r = 0; r < th; ++r) for (uint32_t c = 0; c < tw; ++c) {
            const uint32_t x = tx * tw + c, y = ty * th + r;
            const uint16_t v = x < w && y < h ? sample(x, y) : 0;
            data.push_back(uint8_t(v)); data.push_back(uint8_t(v >> 8));
        }
        lens.push_back(tw * th * 2);
    }
    t.add(322, 4, {tw});
    t.add(323, 4, {th});
    t.add(324, 4, offs);
    t.add(325, 4, lens);
    return t.build(data, {324});
}

// the file decoded by the reader: "" when it decoded and every sample is right, else what went wrong
std::string decode(const std::vector<uint8_t>& file, uint32_t w, uint32_t h) {
    const char* tmp = std::getenv("TMPDIR");
    std::string path = std::string(tmp && *tmp ? tmp : "/tmp") + "/klipp-dng-XXXXXX";
    const int fd = mkstemp(path.data());
    if (fd < 0) return "no temporary file";
    unlink(path.c_str());
    if (write(fd, file.data(), file.size()) != ssize_t(file.size())) { close(fd); return "temporary file not written"; }
    std::string out;
    bigAsked = 0;
    try {
        Dng d(fd);
        if (d.width != w || d.height != h) out = "size " + std::to_string(d.width) + "×" + std::to_string(d.height);
        else {
            std::vector<uint16_t> px(size_t(w) * h, 0xDEAD);
            d.decode(px.data());
            size_t bad = 0;
            for (uint32_t y = 0; y < h; ++y) for (uint32_t x = 0; x < w; ++x) if (px[size_t(y) * w + x] != sample(x, y)) ++bad;
            if (bad) out = std::to_string(bad) + " samples wrong";
        }
    } catch (const std::bad_alloc&) {
        out = "an allocation of " + std::to_string(bigAsked) + " bytes was asked for";
    } catch (const std::exception& e) {
        out = std::string("threw: ") + e.what();
    }
    close(fd);
    return out;
}

int failed = 0;

void expectOk(const char* name, const std::vector<uint8_t>& file, uint32_t w, uint32_t h) {
    const std::string r = decode(file, w, h);
    std::printf("%s %s%s\n", r.empty() ? "PASS" : "FAIL", name, r.empty() ? "" : (" – " + r).c_str());
    if (!r.empty()) ++failed;
}

// refused with the reader's own error (not an allocation it tried, not a picture made of nothing)
void expectRefused(const char* name, const std::vector<uint8_t>& file, uint32_t w, uint32_t h) {
    const std::string r = decode(file, w, h);
    const bool ok = r.rfind("threw: ", 0) == 0;
    std::printf("%s %s – %s\n", ok ? "PASS" : "FAIL", name, r.empty() ? "decoded without an error" : r.c_str());
    if (!ok) ++failed;
}

}  // namespace

int main() {
    // A15-F20: more than 4096 strips or tiles is a valid DNG (one row a strip, small tiles)
    expectOk("8×5000, one row a strip (5000 strips)", stripped(8, 5000, 1), 8, 5000);
    expectOk("1280×960 in 16×16 tiles (4800 tiles)", tiled(1280, 960, 16, 16), 1280, 960);
    expectOk("64×48 in 16×16 tiles", tiled(64, 48, 16, 16), 64, 48);
    expectOk("64×50, 8 rows a strip", stripped(64, 50, 8), 64, 50);
    // a table that says it runs past the file is refused before anything is read into memory
    {
        auto f = stripped(8, 8, 1);
        // StripOffsets' count (the first tag after 262, 273 sits at IFD entry 6 of the sorted tags) set to 2^30
        const size_t e = 8 + 2 + 6 * 12;
        if (f[e] != uint8_t(273)) { std::printf("FAIL test file layout\n"); return 2; }
        Writer::put32(f, e + 4, 1u << 30);
        expectRefused("StripOffsets with 2^30 values in a small file", f, 8, 8);
    }
    // A15-F21: an uncompressed tile 0xFFFFFFF0 wide (the tile count wrapped to 0 and a row buffer of 8 GB was asked for)
    {
        Writer t = base(8, 8);
        t.add(322, 4, {0xFFFFFFF0u});
        t.add(323, 4, {8});
        t.add(324, 4, {0});
        t.add(325, 4, {128});
        std::vector<uint8_t> data(128, 0);
        expectRefused("TileWidth 0xFFFFFFF0", t.build(data, {324}), 8, 8);
    }
    std::printf(failed ? "%d failed\n" : "all passed\n", failed);
    return failed ? 1 : 0;
}
