// SPDX-License-Identifier: GPL-3.0-or-later
#include "cineform.h"

#include "cfhd_tables.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <functional>
#include <mutex>
#include <stdexcept>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

namespace crs::cineform {
namespace {
[[noreturn]] void fail(const std::string& why) { throw std::runtime_error(why); }
void need(bool ok, const char* why) { if (!ok) fail(why); }

void parallel(int count, unsigned threads, const std::function<void(int)>& work) {
    std::atomic<int> next{0};
    std::mutex lock;
    std::exception_ptr failure;
    const auto take = [&] {
        try { for (int i; (i = next.fetch_add(1)) < count;) work(i); }
        catch (...) { std::lock_guard<std::mutex> l(lock); if (!failure) failure = std::current_exception(); next = count; }
    };
    std::vector<std::thread> pool;
    for (int i = 1; i < std::min(int(threads), count); ++i) pool.emplace_back(take);
    take();
    for (auto& t : pool) t.join();
    if (failure) std::rethrow_exception(failure);
}

// ---- entropy codes: zero runs, signed values, and the end of a band

struct Codes {
    static constexpr int kFirst = 13;                // bits looked up at once; longer codes continue in a second table
    enum Kind : uint8_t { kBad, kRun, kValue, kEnd, kMore };
    struct Entry { int32_t value = 0; uint8_t bits = 0, kind = kBad, more = 0; };   // kMore: value = table offset, more = its index bits
    std::vector<Entry> table;
    Codes() : table(size_t{1} << kFirst) {
        struct Code { uint32_t code; int size; Entry entry; };
        std::vector<Code> all;
        for (int m = 1; m < CFHD_MAG_LEN; ++m) {
            // Values are stored on a cubic curve. 255 fits the SDK's encoder table (kCfhdValue) without bias; ffmpeg divides by 256.
            const int size = int(kCfhdMag[m].size) + 1, v = m + int(int64_t{768} * m * m * m / (255 * 255 * 255));
            if (kCfhdMag[m].size == 0) continue;
            all.push_back({kCfhdMag[m].bits << 1, size, {v, uint8_t(size), kValue}});
            all.push_back({kCfhdMag[m].bits << 1 | 1, size, {-v, uint8_t(size), kValue}});
        }
        for (const auto& r : kCfhdRun) if (r.size) all.push_back({r.bits, r.size, {r.count, uint8_t(r.size), kRun}});
        all.push_back({CFHD_BAND_END_CODE, CFHD_BAND_END_SIZE, {0, CFHD_BAND_END_SIZE, kEnd}});
        // The run table also lists several codes in a row as one; those begin with a shorter code that is known already.
        std::stable_sort(all.begin(), all.end(), [](const Code& a, const Code& b) { return a.size < b.size; });
        std::vector<int> longest(table.size());
        for (const Code& c : all) if (c.size > kFirst) longest[c.code >> (c.size - kFirst)] = std::max(longest[c.code >> (c.size - kFirst)], c.size - kFirst);
        for (const Code& c : all) {
            if (c.size <= kFirst) {
                const size_t at = size_t{c.code} << (kFirst - c.size), n = size_t{1} << (kFirst - c.size);
                if (table[at].kind == kBad) std::fill_n(table.begin() + ptrdiff_t(at), n, c.entry);
                continue;
            }
            const size_t head = c.code >> (c.size - kFirst);
            if (table[head].kind != kBad && table[head].kind != kMore) continue;
            const int bits = longest[head];
            if (table[head].kind == kBad) {
                const auto offset = int32_t(table.size());
                table.resize(table.size() + (size_t{1} << bits));
                table[head] = {offset, 0, kMore, uint8_t(bits)};
            }
            const int spare = bits - (c.size - kFirst);
            const size_t at = size_t(table[head].value) + (size_t(c.code & ((1u << (c.size - kFirst)) - 1)) << spare);
            if (table[at].kind == kBad) std::fill_n(table.begin() + ptrdiff_t(at), size_t{1} << spare, c.entry);
        }
    }
};
const Codes& codes() { static const Codes made; return made; }

/** Decodes up to [room] samples of one band into [out] (zero before), multiplied by [quant]. Leaves their number in [count] and
 *  returns the bytes used, up to a multiple of 4. */
size_t decodeCodes(const uint8_t* data, size_t size, int16_t* out, size_t room, int quant, size_t& count) {
    const Codes::Entry* table = codes().table.data();
    uint64_t window = 0;
    int have = 0;
    size_t pos = 0, at = 0;
    const auto fill = [&] {
        if (pos + 8 <= size) {
            uint64_t next; std::memcpy(&next, data + pos, 8);
            window |= __builtin_bswap64(next) >> have;
            pos += size_t(63 - have) >> 3, have |= 56;
        } else while (have <= 56) { window |= uint64_t(pos < size ? data[pos] : 0) << (56 - have), have += 8, ++pos; }
    };
    for (;;) {
        if (have < 32) fill();
        Codes::Entry e = table[window >> (64 - Codes::kFirst)];
        if (e.kind == Codes::kMore) e = table[size_t(e.value) + ((window << Codes::kFirst) >> (64 - e.more))];
        window <<= e.bits, have -= e.bits;
        if (e.kind == Codes::kRun) {
            at += size_t(e.value);
        } else if (e.kind == Codes::kValue) {
            need(at < room, "A CineForm frame is damaged");
            out[at++] = int16_t(std::clamp(e.value * quant, -32768, 32767));
        } else if (e.kind == Codes::kEnd) break;
        else fail("A CineForm frame is damaged");
        need(at <= room && pos <= size + 8, "A CineForm frame is damaged");
    }
    count = at;
    return std::min(size, ((pos * 8 - size_t(have) + 31) / 32) * 4);
}

// ---- inverse 2/6 wavelet: every pair of samples from its sum (low), its difference (high) and the sums beside it

/** Row pair [i] of [n]: columns of two rows. [step]: distance between rows. */
void unfoldRows(const int16_t* low, const int16_t* high, int width, int i, int n, int32_t* even, int32_t* odd) {
    const int16_t *l = low + size_t(i) * width, *h = high + size_t(i) * width;
    if (i == 0 || i == n - 1) {
        const ptrdiff_t s = i == 0 ? width : -ptrdiff_t(width);
        for (int x = 0; x < width; ++x) {
            const int far = (11 * l[x] - 4 * l[x + s] + l[x + 2 * s] + 4) >> 3, near = (5 * l[x] + 4 * l[x + s] - l[x + 2 * s] + 4) >> 3;
            even[x] = ((i == 0 ? far : near) + h[x]) >> 1, odd[x] = ((i == 0 ? near : far) - h[x]) >> 1;
        }
        return;
    }
    const int16_t *a = l - width, *b = l + width;
    for (int x = 0; x < width; ++x) {
        even[x] = (((a[x] - b[x] + 4) >> 3) + l[x] + h[x]) >> 1;
        odd[x] = (((b[x] - a[x] + 4) >> 3) + l[x] - h[x]) >> 1;
    }
}
void unfoldRow(const int32_t* l, const int32_t* h, int n, int shift, int low, int high, int16_t* out) {
    const auto put = [&](int at, int v) { out[at] = int16_t(std::clamp(v << shift, low, high)); };
    put(0, (((11 * l[0] - 4 * l[1] + l[2] + 4) >> 3) + h[0]) >> 1), put(1, (((5 * l[0] + 4 * l[1] - l[2] + 4) >> 3) - h[0]) >> 1);
    for (int x = 1; x < n - 1; ++x) {
        out[2 * x] = int16_t(std::clamp(((((l[x - 1] - l[x + 1] + 4) >> 3) + l[x] + h[x]) >> 1) * (1 << shift), low, high));
        out[2 * x + 1] = int16_t(std::clamp(((((l[x + 1] - l[x - 1] + 4) >> 3) + l[x] - h[x]) >> 1) * (1 << shift), low, high));
    }
    const int m = n - 1;
    put(2 * m, (((5 * l[m] + 4 * l[m - 1] - l[m - 2] + 4) >> 3) + h[m]) >> 1), put(2 * m + 1, (((11 * l[m] - 4 * l[m - 1] + l[m - 2] + 4) >> 3) - h[m]) >> 1);
}

struct Band { int width = 0, height = 0; std::vector<int16_t> v; };

/** [sums]: rows hold the differences between neighbours. Returns the bytes used. */
size_t decodeBand(const uint8_t* data, size_t size, Band& band, int quant, bool sums) {
    constexpr size_t kPadding = 64;
    const size_t w = size_t(band.width), h = size_t(band.height);
    band.v.assign((w + kPadding) * h, 0);
    size_t count = 0;
    const size_t used = decodeCodes(data, size, band.v.data(), band.v.size(), quant, count);
    // Rows are padded, by encoders in different ways, and the padding is coded too: the number of samples tells how much there is.
    const size_t row = count % h == 0 ? count / h : count > w ? (count - w) / (h - 1) : 0;
    need(row >= w && (row * h == count || row * (h - 1) + w == count), "A CineForm frame is damaged");
    if (row > w) for (size_t y = 1; y < h; ++y) std::memmove(&band.v[y * w], &band.v[y * row], w * 2);
    band.v.resize(w * h);
    if (sums) for (size_t y = 0; y < h; ++y) for (size_t x = 1; x < w; ++x) band.v[y * w + x] = int16_t(band.v[y * w + x] + band.v[y * w + x - 1]);
    return used;
}
struct Channel { Band low, high[3][3]; };           // high[level - 1][band - 1]: level 1 is the full-size step

int tagOf(const uint8_t* p) { return std::abs(int(int16_t(p[0] << 8 | p[1]))); }
int valueOf(const uint8_t* p) { return p[2] << 8 | p[3]; }
}  // namespace

void decode(const uint8_t* data, size_t size, int halvings, unsigned threads, Picture& out) {
    enum { kIndex = 2, kMarker = 4, kTransform = 10, kFrames = 11, kChannels = 12, kWidth = 20, kHeight = 21, kLowWidth = 27, kLowHeight = 28, kLevel = 39,
           kPrecisionOfLow = 35, kHighWidth = 41, kHighHeight = 42, kBandNumber = 48, kBandWidth = 49, kBandHeight = 50, kBandQuant = 53, kBandHeader = 55,
           kChannel = 62, kSampleFlags = 68, kPrecision = 70, kCodingFlags = 72, kPrescale = 83, kFormat = 84 };
    halvings = std::clamp(halvings, 0, 2);
    thread_local std::array<Channel, 3> channels;    // keeps its memory: fresh memory costs as much as decoding
    std::array<int, 128> tag{};
    tag[kFormat] = 1, tag[kPrecision] = 10, tag[kSampleFlags] = 1, tag[kFrames] = 1, tag[kPrescale] = -1, tag[kCodingFlags] = 1;
    struct Job { const uint8_t* at; size_t size; Band* band; int quant; bool sums; };
    std::vector<Job> jobs;
    unsigned seen[3] = {};
    size_t i = 0, body = 0;                          // body: bytes of the band that follows, 0 when the stream does not say
    const auto channel = [&]() -> Channel* { return tag[kChannel] < 3 ? &channels[size_t(tag[kChannel])] : nullptr; };
    while (i + 4 <= size) {
        const int t = tagOf(data + i), v = valueOf(data + i);
        i += 4;
        if (t >= 0x4000) { i += size_t(v) * 4; continue; }                      // notes for other programs
        if (t >= 0x2000) { if ((t & 0xff00) == 0x2000) body = (size_t(t & 0xff) << 16 | size_t(v)) * 4; continue; }
        if (t < int(tag.size())) tag[size_t(t)] = v;
        if (t == kIndex) { i += size_t(v) * 4; continue; }
        if (t == kMarker && v == 0x0f0f) {           // the smallest picture, not coded
            const int w = tag[kLowWidth], h = tag[kLowHeight];
            const size_t bytes = size_t(w) * h * 2;
            need(w >= 3 && h >= 3 && w <= 4096 && h <= 4096 && bytes <= size - i, "A CineForm frame is damaged");
            need(tag[kPrecisionOfLow] == 16, "This kind of CineForm video is not supported");
            if (Channel* c = channel()) {
                c->low.width = w, c->low.height = h, c->low.v.resize(size_t(w) * h);
                for (size_t k = 0; k < c->low.v.size(); ++k) c->low.v[k] = int16_t(data[i + 2 * k] << 8 | data[i + 2 * k + 1]);
                seen[tag[kChannel]] |= 1;
            }
            i += (bytes + 3) & ~size_t{3}, body = 0;
        } else if (t == kBandHeader) {
            const int w = tag[kBandWidth], h = tag[kBandHeight], level = tag[kLevel], b = tag[kBandNumber];
            need(w >= 3 && h >= 3 && w <= 16384 && h <= 16384 && level >= 1 && level <= 3 && b >= 1 && b <= 3, "A CineForm frame is damaged");
            const size_t left = size - i;
            const size_t known = body >= 8 && body - 4 <= left ? body - 4 : 0;   // the size counts the header tag before the band
            body = 0;
            Channel* c = channel();
            if (known && (!c || level <= halvings)) { i += known; continue; }
            need((tag[kCodingFlags] & 0xf) != 0, "This file uses an older kind of CineForm that is not supported");
            Band spare, &band = c ? c->high[level - 1][b - 1] : spare;
            band.width = w, band.height = h;
            if (c) seen[tag[kChannel]] |= 1u << (level * 3 + b - 3);
            const Job job{data + i, known ? known : left, &band, tag[kBandQuant], (tag[kCodingFlags] & 0x10) != 0};
            if (known) { jobs.push_back(job); i += known; continue; }
            i += decodeBand(job.at, job.size, band, job.quant, job.sums);
        }
    }
    need(tag[kTransform] == 0 && tag[kFrames] == 1, "CineForm video that stores frames in pairs is not supported");
    need(tag[kSampleFlags] & 1, "Interlaced CineForm video is not supported");
    need(tag[kFormat] == 1 || tag[kFormat] == 3 || tag[kFormat] == 4, "CineForm RAW is not supported");
    const unsigned all = 1u | (halvings < 1 ? 0xeu : 0) | (halvings < 2 ? 0x70u : 0) | 0x380u;
    for (unsigned s : seen) need((s & all) == all, "A CineForm frame is damaged");

    // Longest first, so that no thread is left with a big one at the end.
    std::sort(jobs.begin(), jobs.end(), [](const Job& a, const Job& b) { return a.size > b.size; });
    parallel(int(jobs.size()), threads, [&](int k) {
        const Job& j = jobs[size_t(k)];
        decodeBand(j.at, j.size, *j.band, j.quant, j.sums);
    });

    out.rgb = tag[kFormat] != 1, out.halvings = halvings;
    const int precision = tag[kPrecision];
    need(precision == 10 || precision == 12, "This kind of CineForm video is not supported");
    const int prescale = tag[kPrescale] >= 0 ? tag[kPrescale] : precision == 12 ? 0x2800 : 0x2000;
    const auto shiftAt = [&](int level) { return (prescale >> (16 - 2 * level)) & 3; };
    // Each level adds up 2 x 2 samples; the prescale took some of that back.
    int sums = 0;
    for (int level = 1; level <= halvings; ++level) sums += 2 - shiftAt(level);
    out.bits = precision + sums;
    // Stored as Y Cr Cb or G R B.
    static const int kYuv[3] = {0, 2, 1}, kRgb[3] = {1, 0, 2};
    for (int level = 3; level > halvings; --level) {
        const bool last = level == halvings + 1;
        struct Step { const Band *ll, *a, *b, *c; int16_t* to; int width, height; };
        Step step[3];
        static thread_local std::array<Band, 3> made;
        std::array<Band, 3>& next = made;
        for (int k = 0; k < 3; ++k) {
            Channel& c = channels[size_t(k)];
            const Band *h = c.high[level - 1], &low = c.low;
            const int w = h[0].width, n = h[0].height;
            for (int b = 1; b < 3; ++b) need(h[b].width == w && h[b].height == n, "A CineForm frame is damaged");
            need(low.width >= w && low.height >= n && low.width <= w + 1 && low.height <= n + 1, "A CineForm frame is damaged");
            if (low.width != w || low.height != n) {                             // odd sizes: the level below was padded
                Band cut; cut.width = w, cut.height = n, cut.v.resize(size_t(w) * n);
                for (int y = 0; y < n; ++y) std::copy_n(low.v.data() + size_t(y) * low.width, w, cut.v.data() + size_t(y) * w);
                c.low = std::move(cut);
            }
            int16_t* to;
            if (last) {
                Picture::Plane& p = out.plane[(out.rgb ? kRgb : kYuv)[k]];
                p.width = w * 2, p.height = n * 2, p.samples.resize(size_t(w) * n * 4), to = p.samples.data();
            } else next[size_t(k)].width = w * 2, next[size_t(k)].height = n * 2, next[size_t(k)].v.resize(size_t(w) * n * 4), to = next[size_t(k)].v.data();
            step[k] = {&c.low, &h[0], &h[1], &h[2], to, w, n};
        }
        const int shift = shiftAt(level), top = last ? (1 << out.bits) - 1 : 32767, bottom = last ? 0 : -32768;
        constexpr int kRows = 16;
        std::vector<std::pair<int, int>> pieces;
        for (int k = 0; k < 3; ++k) for (int y = 0; y < step[k].height; y += kRows) pieces.emplace_back(k, y);
        parallel(int(pieces.size()), threads, [&](int p) {
            const Step& s = step[pieces[size_t(p)].first];
            const int from = pieces[size_t(p)].second, w = s.width;
            thread_local std::vector<int32_t> rows;
            rows.resize(size_t(w) * 4);
            int32_t *l0 = rows.data(), *l1 = l0 + w, *h0 = l1 + w, *h1 = h0 + w;
            for (int y = from; y < std::min(from + kRows, s.height); ++y) {
                unfoldRows(s.ll->v.data(), s.b->v.data(), w, y, s.height, l0, l1);
                unfoldRows(s.a->v.data(), s.c->v.data(), w, y, s.height, h0, h1);
                unfoldRow(l0, h0, w, shift, bottom, top, s.to + size_t(y) * w * 4);
                unfoldRow(l1, h1, w, shift, bottom, top, s.to + size_t(y) * w * 4 + w * 2);
            }
        });
        if (!last) for (int k = 0; k < 3; ++k) std::swap(channels[size_t(k)].low, next[size_t(k)]);
    }
}

// ---- QuickTime

namespace {
struct Box { std::string type; const uint8_t* data; size_t size; };
uint32_t u32(const Box& b, size_t at) { need(at + 4 <= b.size, "The video file is damaged"); const uint8_t* p = b.data + at; return uint32_t(p[0]) << 24 | uint32_t(p[1]) << 16 | uint32_t(p[2]) << 8 | p[3]; }
uint64_t u64(const Box& b, size_t at) { return uint64_t{u32(b, at)} << 32 | u32(b, at + 4); }
std::vector<Box> boxes(const uint8_t* p, size_t size) {
    std::vector<Box> out;
    for (size_t at = 0; at + 8 <= size;) {
        const Box all{"", p, size};
        uint64_t n = u32(all, at);
        size_t head = 8;
        if (n == 1 && at + 16 <= size) n = u64(all, at + 8), head = 16;
        else if (n == 0) n = size - at;
        if (n < head || n > size - at) break;       // QuickTime may end a list with a zero word
        out.push_back({std::string(reinterpret_cast<const char*>(p + at + 4), 4), p + at + head, size_t(n) - head});
        at += size_t(n);
    }
    return out;
}
const Box* find(const std::vector<Box>& in, const char* type) { for (const Box& b : in) if (b.type == type) return &b; return nullptr; }
Box child(const Box& in, std::initializer_list<const char*> path) {
    Box at = in;
    for (const char* type : path) { const auto list = boxes(at.data, at.size); const Box* b = find(list, type); need(b, "The video file is damaged"); at = *b; }
    return at;
}
void readAll(int fd, void* to, size_t size, int64_t at) {
    auto* p = static_cast<uint8_t*>(to);
    while (size) {
#ifdef __APPLE__
        const auto n = ::pread(fd, p, size, at);
#else
        const auto n = ::pread64(fd, p, size, at);
#endif
        if (n < 0 && errno == EINTR) continue;
        need(n > 0, "Cannot read the video file");
        p += n, at += n, size -= size_t(n);
    }
}
}  // namespace

bool Movie::open(int fd) {
    struct stat info{};
    if (fstat(fd, &info) != 0 || !S_ISREG(info.st_mode)) return false;
    std::vector<uint8_t> moov;
    for (int64_t at = 0; at + 8 <= info.st_size;) {
        uint8_t head[16] = {};
        readAll(fd, head, at + 16 <= info.st_size ? 16 : 8, at);
        const Box h{"", head, 16};
        int64_t size = u32(h, 0), skip = 8;
        const std::string type(reinterpret_cast<const char*>(head + 4), 4);
        if (size == 1) size = int64_t(u64(h, 8)), skip = 16;
        else if (size == 0) size = info.st_size - at;
        if (at == 0 && type != "ftyp" && type != "wide" && type != "mdat" && type != "moov" && type != "free" && type != "skip") return false;
        if (size < skip || size > info.st_size - at) return false;
        if (type == "moov") {
            if (size > 256 << 20) return false;
            moov.resize(size_t(size - skip));
            readAll(fd, moov.data(), moov.size(), at + skip);
            break;
        }
        at += size;
    }
    for (const Box& trak : boxes(moov.data(), moov.size())) {
        if (trak.type != "trak") continue;
        const auto parts = boxes(trak.data, trak.size);
        const Box* mdia = find(parts, "mdia");
        if (!mdia) continue;
        const Box handler = child(*mdia, {"hdlr"});
        if (handler.size < 12 || std::memcmp(handler.data + 8, "vide", 4) != 0) continue;
        const Box stbl = child(*mdia, {"minf", "stbl"}), stsd = child(stbl, {"stsd"});
        const auto entries = boxes(stsd.data + std::min<size_t>(8, stsd.size), stsd.size - std::min<size_t>(8, stsd.size));
        if (entries.empty() || entries[0].type != "CFHD") continue;
        const Box& entry = entries[0];
        need(entry.size >= 78, "The video file is damaged");
        width = int(u32(entry, 24) >> 16), height = int(u32(entry, 24) & 0xffff);
        need(width >= 32 && height >= 32 && width <= 16384 && height <= 16384, "The video file is damaged");
        const auto notes = boxes(entry.data + 78, entry.size - 78);
        if (const Box* colr = find(notes, "colr"); colr && colr->size >= 10 && std::memcmp(colr->data, "ncl", 3) == 0)
            primaries = int(u32(*colr, 4) >> 16), transfer = int(u32(*colr, 4) & 0xffff), matrix = colr->data[8] << 8 | colr->data[9];
        if (const Box* head = find(parts, "tkhd")) {
            const size_t m = head->size && head->data[0] == 1 ? 52 : 40;
            const auto a = int32_t(u32(*head, m)), b = int32_t(u32(*head, m + 4));
            rotation = std::abs(a) >= std::abs(b) ? (a < 0 ? 180 : 0) : (b > 0 ? 90 : 270);
        }
        const Box mdhd = child(*mdia, {"mdhd"});
        const double scale = u32(mdhd, mdhd.data[0] == 1 ? 20 : 12);
        need(scale > 0, "The video file is damaged");

        const Box stsz = child(stbl, {"stsz"}), stsc = child(stbl, {"stsc"}), stts = child(stbl, {"stts"});
        const auto tables = boxes(stbl.data, stbl.size);
        const Box *co64 = find(tables, "co64"), *stco = find(tables, "stco");
        need(co64 || stco, "The video file is damaged");
        const uint32_t count = u32(stsz, 8), same = u32(stsz, 4);
        need(count > 0 && count < 10'000'000, "The video file has no frames");
        samples.reserve(count);
        const Box& offsets = co64 ? *co64 : *stco;
        const uint32_t chunks = u32(offsets, 4), groups = u32(stsc, 4);
        need(groups > 0, "The video file is damaged");
        for (uint32_t chunk = 0, group = 0; chunk < chunks && samples.size() < count; ++chunk) {
            while (group + 1 < groups && u32(stsc, 8 + (group + 1) * 12) <= chunk + 1) ++group;
            auto at = int64_t(co64 ? u64(offsets, 8 + size_t(chunk) * 8) : u32(offsets, 8 + size_t(chunk) * 4));
            for (uint32_t k = u32(stsc, 8 + size_t(group) * 12 + 4); k && samples.size() < count; --k) {
                const uint32_t size = same ? same : u32(stsz, 12 + samples.size() * 4);
                need(at >= 0 && size <= info.st_size && at <= info.st_size - int64_t(size), "The end of the video file is missing");
                samples.push_back({at, size, 0});
                at += size;
            }
        }
        need(samples.size() == count, "The video file is damaged");
        uint64_t ticks = 0;
        size_t k = 0;
        for (uint32_t r = 0, runs = u32(stts, 4); r < runs; ++r)
            for (uint32_t n = u32(stts, 8 + size_t(r) * 8), d = u32(stts, 12 + size_t(r) * 8); n && k < count; --n) samples[k++].timeUs = int64_t(double(ticks) / scale * 1e6 + .5), ticks += d;
        need(k == count && ticks > 0, "The video file is damaged");
        durationUs = int64_t(double(ticks) / scale * 1e6 + .5), fps = count * scale / double(ticks);
        return true;
    }
    return false;
}

size_t Movie::at(int64_t timeUs) const {
    const auto next = std::upper_bound(samples.begin(), samples.end(), timeUs, [](int64_t t, const Sample& s) { return t < s.timeUs; });
    return next == samples.begin() ? 0 : size_t(next - samples.begin()) - 1;
}

void Movie::read(int fd, const Sample& sample, std::vector<uint8_t>& out) {
    out.resize(sample.size);
    readAll(fd, out.data(), out.size(), sample.offset);
}

}  // namespace crs::cineform
