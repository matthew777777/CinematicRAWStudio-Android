// SPDX-License-Identifier: GPL-3.0-or-later
// Video and audio of files the phone's own codecs cannot decode, through FFmpeg.
// Host test: tests/native/soft_video_test.cpp
#pragma once
#include <sys/stat.h>
#include <unistd.h>
#include <algorithm>
#include <climits>
#include <cmath>
#include <functional>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include "../video_yuv.h"
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/display.h>
#include <libavutil/pixdesc.h>
}

namespace crs {

inline void ffCheck(int code, const char* what) {
    if (code >= 0) return;
    char text[AV_ERROR_MAX_STRING_SIZE]{};
    av_strerror(code, text, sizeof text);
    throw std::runtime_error(std::string(what) + ": " + text);
}

class SoftVideo {
public:
    struct Info {
        int width, height, rotation, bits, chromaX, chromaY;
        int64_t durationUs, frames;
        double fps;
        int matrix, transfer, fullRange;  // ITU-T H.273 codes
        bool audio, decodable;
        std::string codec, pixels;
    };
    static constexpr int64_t kNone = INT64_MIN;

    /** Takes its own copy of [descriptor], which must be seekable. */
    explicit SoftVideo(int descriptor) : file{dup(descriptor)} {
        struct stat s{};
        if (file.fd < 0 || fstat(file.fd, &s) != 0 || !S_ISREG(s.st_mode)) throw std::runtime_error("The file cannot be read in place");
        file.size = s.st_size;
        constexpr int size = 1 << 17;
        auto* buffer = static_cast<uint8_t*>(av_malloc(size));
        io.reset(avio_alloc_context(buffer, size, 0, &file, File::read, nullptr, File::seek));
        AVFormatContext* made = avformat_alloc_context();
        if (!io || !made) throw std::bad_alloc();
        made->pb = io.get();
        ffCheck(avformat_open_input(&made, nullptr, nullptr, nullptr), "Not a readable video");  // frees `made` on failure
        format.reset(made);
        ffCheck(avformat_find_stream_info(made, nullptr), "Not a readable video");
        video = av_find_best_stream(made, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
        audio = av_find_best_stream(made, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
        if (audio >= 0 && !avcodec_find_decoder(made->streams[audio]->codecpar->codec_id)) audio = -1;
    }

    bool hasVideo() const { return video >= 0; }
    bool hasAudio() const { return audio >= 0; }

    Info info() const {
        if (video < 0) throw std::runtime_error("No video track");
        const AVStream* s = format->streams[video];
        const AVCodecParameters* p = s->codecpar;
        const auto* pixels = av_pix_fmt_desc_get(AVPixelFormat(p->format));
        int rotation = 0;
        if (const auto* side = av_packet_side_data_get(p->coded_side_data, p->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX); side && side->size >= 36) {
            const double angle = av_display_rotation_get(reinterpret_cast<const int32_t*>(side->data));
            if (std::isfinite(angle)) rotation = ((int(std::lround(-angle / 90)) % 4 + 4) % 4) * 90;
        }
        const int64_t duration = s->duration != AV_NOPTS_VALUE ? av_rescale_q(s->duration, s->time_base, AV_TIME_BASE_Q)
            : format->duration != AV_NOPTS_VALUE ? format->duration : 0;
        const AVRational rate = s->avg_frame_rate.num > 0 ? s->avg_frame_rate : s->r_frame_rate;
        return {p->width, p->height, rotation, pixels ? pixels->comp[0].depth : 0, pixels ? pixels->log2_chroma_w : 0, pixels ? pixels->log2_chroma_h : 0,
            duration, s->nb_frames, rate.num > 0 && rate.den > 0 ? av_q2d(rate) : 0, p->color_space, p->color_trc, p->color_range == AVCOL_RANGE_JPEG,
            audio >= 0, supported(AVPixelFormat(p->format)) && avcodec_find_decoder(p->codec_id) != nullptr,
            avcodec_get_name(p->codec_id), pixels ? pixels->name : ""};
    }

    /** Decodes the last frame at or before [target] microseconds. When it is not the one shown already, [use] gets it.
     *  Returns its time. */
    int64_t decode(int64_t target, unsigned threads, const std::function<void(const YuvFrame&)>& use) {
        if (!codec) open(threads);
        const int64_t head = heldTime != kNone ? heldTime : shown;
        // Every frame of an intra codec stands alone, so skipping never costs a decode.
        const int64_t reach = intra ? frameUs * 3 / 2 : 1'500'000;
        if (shown == kNone || target < shown || (!ended && target - head > reach)) restart(target);
        bool fresh = false;
        int64_t bestTime = kNone;
        if (heldTime != kNone) {
            if (heldTime > target) return shown;
            av_frame_unref(best.get()); av_frame_move_ref(best.get(), held.get());
            bestTime = heldTime; heldTime = kNone; fresh = true;
        }
        while (!ended) {
            const int code = avcodec_receive_frame(codec.get(), next.get());
            if (code == AVERROR_EOF) { ended = true; break; }
            if (code == AVERROR(EAGAIN)) { feed(); continue; }
            ffCheck(code, "Cannot decode the video");
            const int64_t stamp = next->best_effort_timestamp;
            const int64_t time = stamp != AV_NOPTS_VALUE ? av_rescale_q(stamp, format->streams[video]->time_base, AV_TIME_BASE_Q) : (bestTime != kNone ? bestTime + frameUs : 0);
            if (time <= target || (!fresh && shown == kNone)) {
                av_frame_unref(best.get()); av_frame_move_ref(best.get(), next.get());
                bestTime = time; fresh = true;
                if (time > target) break;  // the file starts later than asked
            } else { av_frame_move_ref(held.get(), next.get()); heldTime = time; break; }
        }
        if (fresh) {
            shown = kNone;
            use(view(*best));
            av_frame_unref(best.get());
            shown = bestTime;
        }
        if (shown == kNone) throw std::runtime_error("No picture could be decoded");
        return shown;
    }

    /** The whole audio track as little-endian 16-bit PCM of one or two channels, in pieces. Returns rate and channels. */
    std::pair<int, int> decodeAudio(const std::function<void(const std::vector<int16_t>&)>& write) {
        if (audio < 0) throw std::runtime_error("This file has no supported audio track");
        const AVStream* s = format->streams[audio];
        auto decoder = decoderFor(s, 1);
        for (unsigned i = 0; i < format->nb_streams; ++i) format->streams[i]->discard = int(i) == audio ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
        av_seek_frame(format.get(), audio, INT64_MIN, AVSEEK_FLAG_BACKWARD);
        std::unique_ptr<AVPacket, PacketFree> packet(av_packet_alloc());
        std::vector<int16_t> pcm;
        std::pair<int, int> layout{0, 0};
        const auto drain = [&] {
            while (avcodec_receive_frame(decoder.get(), next.get()) >= 0) {
                const std::pair<int, int> now{next->sample_rate, std::min(next->ch_layout.nb_channels, 2)};
                if (!layout.first) layout = now;
                if (now != layout) throw std::runtime_error("The audio format changes within the file");
                samples(*next, layout.second, pcm);
                write(pcm);
                av_frame_unref(next.get());
            }
        };
        while (av_read_frame(format.get(), packet.get()) >= 0) {
            if (packet->stream_index == audio && avcodec_send_packet(decoder.get(), packet.get()) >= 0) drain();
            av_packet_unref(packet.get());
        }
        avcodec_send_packet(decoder.get(), nullptr);
        drain();
        shown = kNone;  // the reading position moved
        if (!layout.first) throw std::runtime_error("The audio track is empty");
        return layout;
    }

private:
    struct File {
        int fd; int64_t size = 0, at = 0;
        ~File() { if (fd >= 0) close(fd); }
        static int read(void* self, uint8_t* to, int count) {
            auto& f = *static_cast<File*>(self);
            const auto got = pread64(f.fd, to, size_t(count), f.at);
            if (got < 0) return AVERROR(errno);
            if (got == 0) return AVERROR_EOF;
            f.at += got;
            return int(got);
        }
        static int64_t seek(void* self, int64_t offset, int whence) {
            auto& f = *static_cast<File*>(self);
            if (whence & AVSEEK_SIZE) return f.size;
            whence &= ~AVSEEK_FORCE;
            const int64_t to = whence == SEEK_SET ? offset : whence == SEEK_CUR ? f.at + offset : f.size + offset;
            return to < 0 ? AVERROR(EINVAL) : f.at = to;
        }
#ifdef __APPLE__
        static ssize_t pread64(int fd, void* to, size_t count, off_t at) { return ::pread(fd, to, count, at); }
#endif
    };
    struct IoFree { void operator()(AVIOContext* p) const { av_freep(&p->buffer); avio_context_free(&p); } };
    struct FormatFree { void operator()(AVFormatContext* p) const { avformat_close_input(&p); } };
    struct CodecFree { void operator()(AVCodecContext* p) const { avcodec_free_context(&p); } };
    struct FrameFree { void operator()(AVFrame* p) const { av_frame_free(&p); } };
    struct PacketFree { void operator()(AVPacket* p) const { av_packet_free(&p); } };
    using Codec = std::unique_ptr<AVCodecContext, CodecFree>;
    using Frame = std::unique_ptr<AVFrame, FrameFree>;

    // Order matters: the codec and format go before the I/O and file they read.
    File file;
    std::unique_ptr<AVIOContext, IoFree> io;
    std::unique_ptr<AVFormatContext, FormatFree> format;
    int video = -1, audio = -1;
    Codec codec;
    Frame best{av_frame_alloc()}, held{av_frame_alloc()}, next{av_frame_alloc()};
    int64_t shown = kNone, heldTime = kNone, frameUs = 40'000;
    bool ended = false, intra = false;

    static bool supported(AVPixelFormat format) {
        const auto* d = av_pix_fmt_desc_get(format);
        return d && !(d->flags & (AV_PIX_FMT_FLAG_RGB | AV_PIX_FMT_FLAG_BE | AV_PIX_FMT_FLAG_FLOAT | AV_PIX_FMT_FLAG_HWACCEL | AV_PIX_FMT_FLAG_PAL)) &&
            (d->flags & AV_PIX_FMT_FLAG_PLANAR) && d->nb_components >= 3 && d->comp[0].depth >= 8 && d->comp[0].depth <= 12 &&
            d->comp[1].plane == 1 && d->comp[2].plane == 2 && d->log2_chroma_w <= 1 && d->log2_chroma_h <= 1;
    }

    static Codec decoderFor(const AVStream* s, int threads) {
        const AVCodec* decoder = avcodec_find_decoder(s->codecpar->codec_id);
        if (!decoder) throw std::runtime_error(std::string("Unsupported codec: ") + avcodec_get_name(s->codecpar->codec_id));
        Codec made(avcodec_alloc_context3(decoder));
        if (!made) throw std::bad_alloc();
        ffCheck(avcodec_parameters_to_context(made.get(), s->codecpar), "Unsupported codec parameters");
        made->pkt_timebase = s->time_base;
        made->thread_count = threads;
        // Frame threads hold whole pictures: only where slices are not enough.
        const auto* about = avcodec_descriptor_get(s->codecpar->codec_id);
        made->thread_type = about && (about->props & AV_CODEC_PROP_INTRA_ONLY) ? FF_THREAD_SLICE : FF_THREAD_FRAME | FF_THREAD_SLICE;
        ffCheck(avcodec_open2(made.get(), decoder, nullptr), "Cannot start the video decoder");
        return made;
    }

    void open(unsigned threads) {
        if (video < 0) throw std::runtime_error("No video track");
        AVStream* s = format->streams[video];
        const auto* about = avcodec_descriptor_get(s->codecpar->codec_id);
        intra = about && (about->props & AV_CODEC_PROP_INTRA_ONLY);
        codec = decoderFor(s, int(intra ? threads : std::min(threads, 4u)));
        for (unsigned i = 0; i < format->nb_streams; ++i) format->streams[i]->discard = int(i) == video ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
        const double fps = info().fps;
        if (fps > 0) frameUs = int64_t(1e6 / fps);
    }

    void restart(int64_t target) {
        const AVRational base = format->streams[video]->time_base;
        const int64_t at = av_rescale_q(target, AV_TIME_BASE_Q, base);
        if (av_seek_frame(format.get(), video, at, AVSEEK_FLAG_BACKWARD) < 0)
            ffCheck(av_seek_frame(format.get(), video, INT64_MIN, AVSEEK_FLAG_BACKWARD), "Cannot find this position");
        avcodec_flush_buffers(codec.get());
        av_frame_unref(held.get());
        shown = heldTime = kNone; ended = false;
    }

    void feed() {
        std::unique_ptr<AVPacket, PacketFree> packet(av_packet_alloc());
        while (true) {
            const int code = av_read_frame(format.get(), packet.get());
            if (code < 0) { avcodec_send_packet(codec.get(), nullptr); return; }  // the end, or a file cut short: show what there is
            if (packet->stream_index == video) {
                const int sent = avcodec_send_packet(codec.get(), packet.get());
                if (sent != AVERROR_INVALIDDATA) { ffCheck(sent, "Cannot decode the video"); return; }  // skips a damaged packet
            }
            av_packet_unref(packet.get());
        }
    }

    static YuvFrame view(const AVFrame& f) {
        const auto format = AVPixelFormat(f.format);
        if (!supported(format)) throw std::runtime_error(std::string("Unsupported pixel format ") + (av_get_pix_fmt_name(format) ? av_get_pix_fmt_name(format) : "?"));
        const auto* d = av_pix_fmt_desc_get(format);
        const int bytes = d->comp[0].depth > 8 ? 2 : 1;
        for (int i = 0; i < 3; ++i) if (!f.data[i] || f.linesize[i] <= 0) throw std::runtime_error("Unsupported picture layout");
        return {{f.data[0], f.linesize[0], bytes}, {f.data[1], f.linesize[1], bytes}, {f.data[2], f.linesize[2], bytes},
            0, 0, f.width, f.height, d->comp[0].depth, d->comp[0].shift, d->log2_chroma_w, d->log2_chroma_h};
    }

    static void samples(const AVFrame& f, int kept, std::vector<int16_t>& out) {
        const auto format = AVSampleFormat(f.format);
        const bool planar = av_sample_fmt_is_planar(format);
        const int channels = f.ch_layout.nb_channels;
        const auto kind = av_get_packed_sample_fmt(format);
        out.resize(size_t(f.nb_samples) * kept);
        for (int c = 0; c < kept; ++c) for (int n = 0; n < f.nb_samples; ++n) {
            const uint8_t* plane = f.extended_data[planar ? c : 0];
            const size_t at = planar ? size_t(n) : size_t(n) * channels + c;
            int value;
            if (kind == AV_SAMPLE_FMT_S16) value = reinterpret_cast<const int16_t*>(plane)[at];
            else if (kind == AV_SAMPLE_FMT_S32) value = reinterpret_cast<const int32_t*>(plane)[at] >> 16;
            else if (kind == AV_SAMPLE_FMT_FLT) {
                const float x = reinterpret_cast<const float*>(plane)[at];
                value = std::isfinite(x) ? int(std::clamp(x, -1.f, 1.f) * 32767) : 0;
            } else throw std::runtime_error("Unsupported audio samples");
            out[size_t(n) * kept + c] = int16_t(value);
        }
    }
};

}  // namespace crs
