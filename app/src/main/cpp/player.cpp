#include "player.h"

#include <android/native_window_jni.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstring>

#include "common.h"
#include "time_stretch.h"

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavcodec/mediacodec.h>
#include <libavformat/avformat.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_mediacodec.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libavutil/spherical.h>
#include <libavutil/stereo3d.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

namespace {
constexpr size_t kMaxQueuedBytes = 32 * 1024 * 1024;
constexpr size_t kEnoughPackets = 100;

void SleepMs(int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }

// Typical frame shapes of VR and 3D video, for files that carry neither metadata nor a telling name.
int ModeFromAspect(float aspect) {
    auto near = [aspect](float value, float tolerance) { return std::fabs(aspect - value) < tolerance; };
    if (near(1.0f, 0.05f)) return MakeMode(PROJ_360, STEREO_TB);     // 360° over-under, e.g. 4096x4096
    if (near(2.0f, 0.05f)) return MakeMode(PROJ_180, STEREO_SBS);    // VR180: two square eyes, e.g. 5760x2880
    if (near(4.0f, 0.1f)) return MakeMode(PROJ_360, STEREO_SBS);     // 360° side-by-side
    if (near(32.0f / 9, 0.1f)) return MakeMode(PROJ_FLAT, STEREO_SBS);  // full side-by-side 16:9
    if (near(8.0f / 9, 0.04f)) return MakeMode(PROJ_FLAT, STEREO_TB);   // full top-bottom 16:9
    return MakeMode(PROJ_FLAT, STEREO_MONO);
}
}  // namespace

// ---------------------------------------------------------------------------------------------
// PacketQueue

PacketQueue::~PacketQueue() { Flush(); }

void PacketQueue::Put(AVPacket *packet) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (aborted_) {
        av_packet_free(&packet);
        return;
    }
    bytes_ += packet->size;
    packets_.push_back(packet);
    cv_.notify_one();
}

AVPacket *PacketQueue::Get(int *serial) {
    std::unique_lock<std::mutex> lock(mutex_);
    cv_.wait(lock, [this] { return aborted_ || !packets_.empty(); });
    if (aborted_) return nullptr;
    AVPacket *packet = packets_.front();
    packets_.pop_front();
    bytes_ -= packet->size;
    *serial = serial_;
    return packet;
}

void PacketQueue::Flush() {
    std::lock_guard<std::mutex> lock(mutex_);
    for (AVPacket *packet : packets_) av_packet_free(&packet);
    packets_.clear();
    bytes_ = 0;
    serial_++;
}

void PacketQueue::Abort() {
    std::lock_guard<std::mutex> lock(mutex_);
    aborted_ = true;
    cv_.notify_all();
}

int PacketQueue::Serial() {
    std::lock_guard<std::mutex> lock(mutex_);
    return serial_;
}

size_t PacketQueue::Bytes() {
    std::lock_guard<std::mutex> lock(mutex_);
    return bytes_;
}

size_t PacketQueue::Count() {
    std::lock_guard<std::mutex> lock(mutex_);
    return packets_.size();
}

// ---------------------------------------------------------------------------------------------
// Player lifecycle

Player::Player(JavaVM *vm, jobject surface, std::string url, jobject smbSource, int nameHint,
               std::vector<ExternalSubtitle> externalSubtitles)
    : vm_(vm), surface_(surface), url_(std::move(url)), smbSource_(smbSource), nameHint_(nameHint),
      externalSubtitles_(std::move(externalSubtitles)),
      network_(smbSource != nullptr || url_.find("://") != std::string::npos) {}

Player::~Player() {
    abort_ = true;
    if (demuxThread_.joinable()) demuxThread_.join();
    ScopedJniThread jni(vm_);
    jni.env()->DeleteGlobalRef(surface_);
    if (smbSource_) {
        jclass cls = jni.env()->GetObjectClass(smbSource_);
        jmethodID close = jni.env()->GetMethodID(cls, "close", "()V");
        jni.env()->CallVoidMethod(smbSource_, close);
        CheckJavaException(jni.env(), "SmbSource.close");
        jni.env()->DeleteLocalRef(cls);
        jni.env()->DeleteGlobalRef(smbSource_);
    }
}

void Player::Start() { demuxThread_ = std::thread(&Player::DemuxThread, this); }

void Player::Release(Player *player) {
    if (!player) return;
    player->abort_ = true;
    player->videoQueue_.Abort();
    player->audioQueue_.Abort();
    std::thread([player] { delete player; }).detach();
}

void Player::SetPaused(bool paused) {
    if (paused == paused_) return;
    {
        std::lock_guard<std::mutex> lock(clockMutex_);
        if (wallPts_ >= 0) {
            if (paused) wallPts_ += (NowSeconds() - wallTime_) * speed_;
            wallTime_ = NowSeconds();
        }
    }
    paused_ = paused;
    if (audio_) audio_->SetPaused(paused);
}

void Player::SetSpeed(double speed) {
    std::lock_guard<std::mutex> lock(clockMutex_);
    if (wallPts_ >= 0 && !paused_) wallPts_ += (NowSeconds() - wallTime_) * speed_;
    wallTime_ = NowSeconds();
    speed_ = speed;  // the audio thread re-times its output when it sees the change
}

void Player::SetListenerRotation(const float rotation[9]) {
    if (audioReady_) audio_->SetRotation(rotation);
}

void Player::Seek(double seconds) {
    seconds = std::max(0.0, duration_ > 0 ? std::min(seconds, duration_ - 1.0) : seconds);
    seekTarget_ = startTime_ + seconds;
    lastPts_ = startTime_ + seconds;
    seekRequested_ = true;
}

double Player::Position() const { return std::max(0.0, lastPts_ - startTime_); }

int Player::InterruptCallback(void *opaque) { return static_cast<Player *>(opaque)->abort_ ? 1 : 0; }

// ---------------------------------------------------------------------------------------------
// Messages for the user

void Player::Fail(const std::string &message) {
    LOGE("%s", message.c_str());
    {
        std::lock_guard<std::mutex> lock(messageMutex_);
        if (error_.empty()) error_ = message;  // the first failure is the cause
    }
    state_ = STATE_ERROR;
}

void Player::Notify(const std::string &message) {
    LOGI("Notice: %s", message.c_str());
    std::lock_guard<std::mutex> lock(messageMutex_);
    notice_ = message;
}

std::string Player::ErrorMessage() {
    std::lock_guard<std::mutex> lock(messageMutex_);
    return error_;
}

std::string Player::TakeNotice() {
    std::lock_guard<std::mutex> lock(messageMutex_);
    std::string notice;
    notice.swap(notice_);
    return notice;
}

namespace {

// "HEVC", "AV1", "VP9", … for messages.
std::string CodecName(AVCodecID id) {
    std::string name = avcodec_get_name(id);
    for (char &c : name) c = (char) toupper(c);
    return name;
}

std::string ErrorText(int error) {
    char text[AV_ERROR_MAX_STRING_SIZE];
    av_strerror(error, text, sizeof(text));
    return text;
}

}  // namespace

// "HEVC video (3840×2160)".
std::string Player::VideoDescription() const {
    const AVCodecParameters *par = format_->streams[videoIndex_]->codecpar;
    std::string description = CodecName(par->codec_id) + " video";
    if (par->width > 0 && par->height > 0) {
        description += " (" + std::to_string(par->width) + "×" + std::to_string(par->height) + ")";
    }
    return description;
}

// Software decoding keeps up with HD at most on these phones.
void Player::NotifySoftwareDecoding() {
    const AVCodecParameters *par = format_->streams[videoIndex_]->codecpar;
    if (par->width * par->height > 1920 * 1088) {
        Notify("The hardware decoder cannot play this " + VideoDescription() +
               "; decoding in software, which will likely be too slow");
    }
}

// ---------------------------------------------------------------------------------------------
// Opening

bool Player::Open(JNIEnv *env) {
    format_ = avformat_alloc_context();
    format_->interrupt_callback.callback = InterruptCallback;
    format_->interrupt_callback.opaque = this;

    AVDictionary *options = nullptr;
    if (smbSource_) {
        format_->pb = smbIo_.Open(env, smbSource_);
        if (!format_->pb) {
            Fail("Could not read the file from the server");
            return false;
        }
        format_->flags |= AVFMT_FLAG_CUSTOM_IO;
    } else {
        av_dict_set(&options, "rw_timeout", "15000000", 0);
        av_dict_set(&options, "reconnect", "1", 0);
        av_dict_set(&options, "reconnect_on_network_error", "1", 0);
        av_dict_set(&options, "reconnect_delay_max", "4", 0);
        av_dict_set(&options, "user_agent", "Vuya/1.0", 0);
    }

    const int result = avformat_open_input(&format_, url_.c_str(), nullptr, &options);
    av_dict_free(&options);
    if (result < 0) {
        LOGE("avformat_open_input(%s) failed: %s", url_.c_str(), av_err2str(result));
        Fail(result == AVERROR_INVALIDDATA ? "This file is not a video format the player knows, or it is damaged"
                                           : "Could not open the video: " + ErrorText(result));
        return false;
    }
    if (avformat_find_stream_info(format_, nullptr) < 0) {
        Fail("Could not read the video's format; the file may be damaged");
        return false;
    }

    videoIndex_ = av_find_best_stream(format_, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    audioIndex_ = av_find_best_stream(format_, AVMEDIA_TYPE_AUDIO, -1, videoIndex_, nullptr, 0);
    if (videoIndex_ < 0) {
        Fail("This file has no video, or only video in a format the player does not know");
        return false;
    }
    if (format_->duration != AV_NOPTS_VALUE) duration_ = format_->duration / (double) AV_TIME_BASE;
    if (format_->start_time != AV_NOPTS_VALUE) startTime_ = format_->start_time / (double) AV_TIME_BASE;
    lastPts_ = startTime_;

    AVStream *video = format_->streams[videoIndex_];
    const AVRational sar = av_guess_sample_aspect_ratio(format_, video, nullptr);
    const float pixelAspect = sar.num > 0 && sar.den > 0 ? (float) av_q2d(sar) : 1.0f;
    if (video->codecpar->height > 0) {
        displayAspect_ = pixelAspect * video->codecpar->width / (float) video->codecpar->height;
    }
    detectedMode_ = DetectMode(video);

    if (!OpenVideoDecoder(true)) {
        if (!OpenVideoDecoder(false)) {
            Fail("This phone cannot decode " + VideoDescription() + ": its hardware decoder does not support it and "
                 "there is no software decoder for it");
            return false;
        }
        NotifySoftwareDecoding();
    }
    if (audioIndex_ >= 0 && !OpenAudioDecoder()) {
        Notify("Playing without sound: this phone cannot play the " +
               CodecName(format_->streams[audioIndex_]->codecpar->codec_id) + " audio");
        audioIndex_ = -1;
    }
    for (unsigned i = 0; i < format_->nb_streams; i++) {
        if ((int) i != videoIndex_ && (int) i != audioIndex_) format_->streams[i]->discard = AVDISCARD_ALL;
    }
    ListTracks();
    LoadExternalSubtitles();
    tracksReady_ = true;
    return true;
}

namespace {

// "English · AAC 5.1", "Commentary (eng) · AC3 stereo", or "Track 3 · SUBRIP" when untagged.
std::string TrackLabel(AVStream *stream, int number) {
    const AVDictionaryEntry *title = av_dict_get(stream->metadata, "title", nullptr, 0);
    const AVDictionaryEntry *language = av_dict_get(stream->metadata, "language", nullptr, 0);
    std::string label = title ? title->value : language ? language->value : "Track " + std::to_string(number);
    if (title && language) label += std::string(" (") + language->value + ")";
    std::string codec = avcodec_get_name(stream->codecpar->codec_id);
    for (char &c : codec) c = (char) toupper(c);
    label += " · " + codec;
    if (stream->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) {
        const int channels = stream->codecpar->ch_layout.nb_channels;
        label += channels == 1 ? " mono" : channels == 2 ? " stereo" : channels == 6 ? " 5.1" : channels == 8 ? " 7.1"
                                                                    : " " + std::to_string(channels) + "ch";
    }
    return label;
}

// Plain text from an ASS dialogue line: drops the leading fields and {override} tags.
std::string AssToText(const char *ass) {
    // ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
    int commas = 0;
    while (*ass && commas < 8) {
        if (*ass == ',') commas++;
        ass++;
    }
    std::string text;
    for (; *ass; ass++) {
        if (*ass == '{') {
            while (*ass && *ass != '}') ass++;
            if (!*ass) break;
        } else if (*ass == '\\' && (ass[1] == 'N' || ass[1] == 'n')) {
            text += '\n';
            ass++;
        } else if (*ass == '\\' && ass[1] == 'h') {
            text += ' ';
            ass++;
        } else {
            text += *ass;
        }
    }
    return text;
}

// Reads an in-memory file (external subtitles) through FFmpeg custom IO.
struct MemoryFile {
    const std::string *data;
    size_t position = 0;
};

int ReadMemory(void *opaque, uint8_t *buf, int size) {
    auto *file = static_cast<MemoryFile *>(opaque);
    const size_t n = std::min((size_t) size, file->data->size() - file->position);
    if (n == 0) return AVERROR_EOF;
    memcpy(buf, file->data->data() + file->position, n);
    file->position += n;
    return (int) n;
}

int64_t SeekMemory(void *opaque, int64_t offset, int whence) {
    auto *file = static_cast<MemoryFile *>(opaque);
    const int64_t size = (int64_t) file->data->size();
    if (whence & AVSEEK_SIZE) return size;
    int64_t target = offset;
    if ((whence & ~AVSEEK_FORCE) == SEEK_CUR) target += (int64_t) file->position;
    else if ((whence & ~AVSEEK_FORCE) == SEEK_END) target += size;
    if (target < 0 || target > size) return AVERROR(EINVAL);
    file->position = (size_t) target;
    return target;
}

}  // namespace

void Player::ListTracks() {
    int audioNumber = 0, subtitleNumber = 0;
    for (unsigned i = 0; i < format_->nb_streams; i++) {
        AVStream *stream = format_->streams[i];
        if (stream->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) {
            if ((int) i == audioIndex_) audioTrack_ = (int) audioTracks_.size();
            audioTracks_.push_back({(int) i, TrackLabel(stream, ++audioNumber)});
        } else if (stream->codecpar->codec_type == AVMEDIA_TYPE_SUBTITLE) {
            // Text subtitles, and picture ones (PGS, VobSub, DVB) drawn as images.
            const AVCodecDescriptor *descriptor = avcodec_descriptor_get(stream->codecpar->codec_id);
            if (descriptor && (descriptor->props & (AV_CODEC_PROP_TEXT_SUB | AV_CODEC_PROP_BITMAP_SUB)) &&
                avcodec_find_decoder(stream->codecpar->codec_id)) {
                subtitleTracks_.push_back({(int) i, TrackLabel(stream, ++subtitleNumber)});
            }
        }
    }
}

// Demux thread, while opening. Decodes each external file completely up front (they are small)
// and adds it as a track; the first one that works is turned on.
void Player::LoadExternalSubtitles() {
    for (const ExternalSubtitle &file : externalSubtitles_) {
        std::vector<Cue> cues;
        MemoryFile memory{&file.data};
        constexpr int kBufferSize = 4096;
        auto *buffer = static_cast<unsigned char *>(av_malloc(kBufferSize));
        AVIOContext *io = avio_alloc_context(buffer, kBufferSize, 0, &memory, ReadMemory, nullptr, SeekMemory);
        AVFormatContext *format = avformat_alloc_context();
        format->pb = io;
        format->flags |= AVFMT_FLAG_CUSTOM_IO;
        // The name helps FFmpeg recognize the format by its extension.
        if (avformat_open_input(&format, file.name.c_str(), nullptr, nullptr) >= 0 &&
            avformat_find_stream_info(format, nullptr) >= 0) {
            const int index = av_find_best_stream(format, AVMEDIA_TYPE_SUBTITLE, -1, -1, nullptr, 0);
            AVCodecContext *codec = index >= 0 ? OpenDecoder(format->streams[index]) : nullptr;
            if (codec) {
                AVPacket *packet = av_packet_alloc();
                while (!abort_ && av_read_frame(format, packet) >= 0) {
                    Cue cue;
                    bool empty;
                    if (packet->stream_index == index && DecodeCue(codec, format->streams[index], packet, &cue, &empty) &&
                        !empty) {
                        cues.push_back(std::move(cue));
                    }
                    av_packet_unref(packet);
                }
                av_packet_free(&packet);
                avcodec_free_context(&codec);
            }
        }
        avformat_close_input(&format);
        av_freep(&io->buffer);
        avio_context_free(&io);
        if (cues.empty()) {
            Notify("Could not read the subtitle file " + file.name);
            continue;
        }
        std::stable_sort(cues.begin(), cues.end(), [](const Cue &a, const Cue &b) { return a.start < b.start; });
        const int external = (int) externalCues_.size();
        externalCues_.push_back(std::move(cues));
        if (external == 0) subtitleRequest_ = (int) subtitleTracks_.size();
        subtitleTracks_.push_back({-1, file.name + " · file", external});
    }
}

std::vector<std::string> Player::AudioTrackLabels() const {
    std::vector<std::string> labels;
    if (tracksReady_) for (const Track &track : audioTracks_) labels.push_back(track.label);
    return labels;
}

std::vector<std::string> Player::SubtitleTrackLabels() const {
    std::vector<std::string> labels;
    if (tracksReady_) for (const Track &track : subtitleTracks_) labels.push_back(track.label);
    return labels;
}

void Player::RequestSeekToCurrent() {
    seekTarget_ = lastPts_.load();
    seekRequested_ = true;
}

// Demux thread. The audio thread picks the new decoder up when it sees the queue flush that the
// following seek causes, so old-track packets never reach the new decoder.
void Player::SwitchAudioTrack(int index) {
    if (!audio_ || index < 0 || index >= (int) audioTracks_.size() || index == audioTrack_) return;
    AVStream *stream = format_->streams[audioTracks_[index].stream];
    AVCodecContext *ctx = OpenDecoder(stream);
    if (!ctx) {
        Notify("This phone cannot play the " + CodecName(stream->codecpar->codec_id) + " audio of that track");
        return;
    }
    format_->streams[audioIndex_]->discard = AVDISCARD_ALL;
    stream->discard = AVDISCARD_DEFAULT;
    {
        std::lock_guard<std::mutex> lock(audioSwitchMutex_);
        avcodec_free_context(&pendingAudioCodec_);
        pendingAudioCodec_ = ctx;
    }
    audioIndex_ = audioTracks_[index].stream;
    audioTrack_ = index;
    RequestSeekToCurrent();
}

// Demux thread. Re-seeks so the cue on screen right now is decoded too.
void Player::SwitchSubtitleTrack(int index) {
    if (index >= (int) subtitleTracks_.size() || index == subtitleTrack_) return;
    if (subtitleIndex_ >= 0) format_->streams[subtitleIndex_]->discard = AVDISCARD_ALL;
    avcodec_free_context(&subtitleCodec_);
    subtitleIndex_ = -1;
    subtitleTrack_ = -1;
    externalTrack_ = -1;
    {
        std::lock_guard<std::mutex> lock(cuesMutex_);
        cues_.clear();
    }
    if (index < 0) return;
    if (subtitleTracks_[index].external >= 0) {
        externalTrack_ = subtitleTracks_[index].external;  // decoded already: nothing to seek for
        subtitleTrack_ = index;
        return;
    }
    AVStream *stream = format_->streams[subtitleTracks_[index].stream];
    subtitleCodec_ = OpenDecoder(stream);
    if (!subtitleCodec_) {
        Notify("These subtitles (" + CodecName(stream->codecpar->codec_id) + ") cannot be shown");
        return;
    }
    stream->discard = AVDISCARD_DEFAULT;
    subtitleIndex_ = subtitleTracks_[index].stream;
    subtitleTrack_ = index;
    RequestSeekToCurrent();
}

bool Player::DecodeCue(AVCodecContext *codec, AVStream *stream, AVPacket *packet, Cue *cue, bool *empty) {
    AVSubtitle subtitle;
    int got = 0;
    if (avcodec_decode_subtitle2(codec, &subtitle, &got, packet) < 0 || !got) return false;
    const double timeBase = av_q2d(stream->time_base);
    const double pts = packet->pts != AV_NOPTS_VALUE ? packet->pts * timeBase : lastPts_.load();
    std::string text;
    int left = INT_MAX, top = INT_MAX, right = INT_MIN, bottom = INT_MIN;
    for (unsigned i = 0; i < subtitle.num_rects; i++) {
        const AVSubtitleRect *rect = subtitle.rects[i];
        if (rect->type == SUBTITLE_BITMAP) {
            if (rect->w <= 0 || rect->h <= 0) continue;
            left = std::min(left, rect->x);
            top = std::min(top, rect->y);
            right = std::max(right, rect->x + rect->w);
            bottom = std::max(bottom, rect->y + rect->h);
            continue;
        }
        const std::string line = rect->type == SUBTITLE_ASS && rect->ass ? AssToText(rect->ass)
                                 : rect->type == SUBTITLE_TEXT && rect->text ? rect->text : "";
        if (line.empty()) continue;
        if (!text.empty()) text += '\n';
        text += line;
    }
    std::shared_ptr<SubtitleImage> image;
    if (right > left && bottom > top) {
        // Palettized rects (8-bit indices into a 32-bit ARGB palette) composed into one image.
        image = std::make_shared<SubtitleImage>();
        image->width = right - left;
        image->height = bottom - top;
        image->canvasWidth = codec->width > 0 ? codec->width : format_->streams[videoIndex_]->codecpar->width;
        image->pixels.assign((size_t) image->width * image->height, 0);
        for (unsigned i = 0; i < subtitle.num_rects; i++) {
            const AVSubtitleRect *rect = subtitle.rects[i];
            if (rect->type != SUBTITLE_BITMAP || rect->w <= 0 || rect->h <= 0) continue;
            const auto *palette = reinterpret_cast<const uint32_t *>(rect->data[1]);
            for (int y = 0; y < rect->h; y++) {
                const uint8_t *row = rect->data[0] + (size_t) y * rect->linesize[0];
                uint32_t *out = image->pixels.data() + (size_t) (rect->y - top + y) * image->width + (rect->x - left);
                for (int x = 0; x < rect->w; x++) {
                    const uint32_t color = palette[row[x]];
                    if (color >> 24) out[x] = color;
                }
            }
        }
    }
    const double start = pts + subtitle.start_display_time / 1000.0;
    double end;
    if (subtitle.end_display_time > 0 && subtitle.end_display_time != UINT32_MAX) {
        end = pts + subtitle.end_display_time / 1000.0;
    } else if (packet->duration > 0) {
        end = pts + packet->duration * timeBase;
    } else {
        // Picture subtitles (PGS) usually stay up until an empty event clears them.
        end = start + (image ? 60 : 5);
    }
    avsubtitle_free(&subtitle);
    cue->start = start;
    cue->end = end;
    cue->text = std::move(text);
    cue->image = std::move(image);
    *empty = cue->text.empty() && !cue->image;
    return true;
}

void Player::DecodeSubtitle(AVPacket *packet) {
    Cue cue;
    bool empty;
    if (!DecodeCue(subtitleCodec_, format_->streams[subtitleIndex_], packet, &cue, &empty)) return;
    std::lock_guard<std::mutex> lock(cuesMutex_);
    if (empty) {
        // An empty event clears whatever is showing.
        for (Cue &shown : cues_) shown.end = std::min(shown.end, cue.start);
    } else {
        cues_.push_back(std::move(cue));
    }
}

Player::Subtitle Player::CurrentSubtitle() {
    Subtitle subtitle;
    auto show = [&subtitle](const Cue &cue) {
        if (cue.image) {
            subtitle.image = cue.image;
        } else {
            if (!subtitle.text.empty()) subtitle.text += '\n';
            subtitle.text += cue.text;
        }
    };
    const int external = externalTrack_;
    if (external >= 0) {
        // Sorted by start: look at the few cues starting last before now (overlaps are rare).
        const double position = lastPts_ - startTime_;
        const std::vector<Cue> &cues = externalCues_[external];
        auto it = std::upper_bound(cues.begin(), cues.end(), position,
                                   [](double time, const Cue &cue) { return time < cue.start; });
        std::vector<const Cue *> current;
        for (int n = 0; it != cues.begin() && n < 8; n++) {
            --it;
            if (position < it->end) current.push_back(&*it);
        }
        for (auto cue = current.rbegin(); cue != current.rend(); ++cue) show(**cue);
        return subtitle;
    }
    const double position = lastPts_;
    std::lock_guard<std::mutex> lock(cuesMutex_);
    while (!cues_.empty() && cues_.front().end < position - 1) cues_.pop_front();
    for (const Cue &cue : cues_) {
        if (cue.start <= position && position < cue.end) show(cue);
    }
    return subtitle;
}

int Player::DetectMode(AVStream *stream) const {
    const int base = nameHint_ >= 0 ? nameHint_ : ModeFromAspect(displayAspect_);
    int projection = ModeProjection(base);
    int stereo = ModeStereo(base);
    const AVCodecParameters *par = stream->codecpar;

    if (const AVPacketSideData *sd = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                                            AV_PKT_DATA_SPHERICAL)) {
        const auto *mapping = reinterpret_cast<const AVSphericalMapping *>(sd->data);
        if (mapping->projection == AV_SPHERICAL_FISHEYE) {
            projection = PROJ_FISHEYE;
        } else if (mapping->projection == AV_SPHERICAL_HALF_EQUIRECTANGULAR) {
            projection = PROJ_180;
        } else if (mapping->projection == AV_SPHERICAL_EQUIRECTANGULAR) {
            // Bounds are 0.32 fixed point fractions of the full sphere that are cropped away.
            const double covered = 1.0 - ((double) mapping->bound_left + mapping->bound_right) / 4294967296.0;
            projection = covered < 0.75 ? PROJ_180 : PROJ_360;
        }
    }
    if (const AVPacketSideData *sd = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                                            AV_PKT_DATA_STEREO3D)) {
        const auto *s3d = reinterpret_cast<const AVStereo3D *>(sd->data);
        if (s3d->type == AV_STEREO3D_SIDEBYSIDE) stereo = STEREO_SBS;
        else if (s3d->type == AV_STEREO3D_TOPBOTTOM) stereo = STEREO_TB;
        else if (s3d->type == AV_STEREO3D_2D) stereo = STEREO_MONO;
    }
    return MakeMode(projection, stereo);
}

bool Player::OpenVideoDecoder(bool hardware) {
    AVStream *stream = format_->streams[videoIndex_];
    const AVCodec *codec;
    if (hardware) {
        const std::string name = std::string(avcodec_get_name(stream->codecpar->codec_id)) + "_mediacodec";
        codec = avcodec_find_decoder_by_name(name.c_str());
    } else {
        codec = avcodec_find_decoder(stream->codecpar->codec_id);
        // FFmpeg's own AV1 decoder only drives hardware decoders; it cannot decode by itself.
        if (codec && strcmp(codec->name, "av1") == 0) codec = nullptr;
    }
    if (!codec) return false;

    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    avcodec_parameters_to_context(ctx, stream->codecpar);
    ctx->pkt_timebase = stream->time_base;
    if (hardware) {
        AVBufferRef *device = av_hwdevice_ctx_alloc(AV_HWDEVICE_TYPE_MEDIACODEC);
        auto *hw = reinterpret_cast<AVMediaCodecDeviceContext *>(
            reinterpret_cast<AVHWDeviceContext *>(device->data)->hwctx);
        hw->surface = surface_;
        if (av_hwdevice_ctx_init(device) < 0) {
            av_buffer_unref(&device);
            avcodec_free_context(&ctx);
            return false;
        }
        ctx->hw_device_ctx = device;
    } else {
        ctx->thread_count = 0;  // auto
    }
    const int result = avcodec_open2(ctx, codec, nullptr);
    if (result < 0) {
        LOGE("Opening %s failed: %s", codec->name, av_err2str(result));
        avcodec_free_context(&ctx);
        return false;
    }
    LOGI("Video decoder: %s %dx%d", codec->name, ctx->width, ctx->height);
    avcodec_free_context(&videoCodec_);
    videoCodec_ = ctx;
    hardware_ = hardware;
    framesDecoded_ = 0;
    return true;
}

// Software decoder for an audio or subtitle stream, or null.
AVCodecContext *Player::OpenDecoder(AVStream *stream) {
    const AVCodec *codec = avcodec_find_decoder(stream->codecpar->codec_id);
    if (!codec) return nullptr;
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    avcodec_parameters_to_context(ctx, stream->codecpar);
    ctx->pkt_timebase = stream->time_base;
    if (avcodec_open2(ctx, codec, nullptr) < 0) avcodec_free_context(&ctx);
    return ctx;
}

bool Player::OpenAudioDecoder() {
    audioCodec_ = OpenDecoder(format_->streams[audioIndex_]);
    if (!audioCodec_) return false;
    audio_ = std::make_unique<AudioOut>();
    if (!audio_->Open()) {
        audio_->Close();
        audio_.reset();
        avcodec_free_context(&audioCodec_);
        return false;
    }
    return true;
}

// ---------------------------------------------------------------------------------------------
// Demuxing

void Player::DemuxThread() {
    ScopedJniThread jni(vm_);
    if (!Open(jni.env())) {
        if (!abort_) state_ = STATE_ERROR;
        Shutdown();
        return;
    }
    audioReady_ = audio_ != nullptr;
    state_ = STATE_PLAYING;
    videoThread_ = std::thread(&Player::VideoThread, this);
    if (audioIndex_ >= 0) audioThread_ = std::thread(&Player::AudioThread, this);

    AVPacket *packet = av_packet_alloc();
    bool eof = false;
    // An end of file well before the duration, over the network, is taken as a lost connection
    // too; a few attempts without getting further mean it really ends there.
    int earlyEnds = 0;
    double earlyEndAt = -1;
    while (!abort_) {
        // Track switches first: each requests a seek, handled right below.
        const int audioRequest = audioRequest_.exchange(kNoRequest);
        if (audioRequest != kNoRequest) SwitchAudioTrack(audioRequest);
        const int subtitleRequest = subtitleRequest_.exchange(kNoRequest);
        if (subtitleRequest != kNoRequest) SwitchSubtitleTrack(subtitleRequest);

        if (seekRequested_.exchange(false)) {
            const int64_t target = (int64_t) (seekTarget_ * AV_TIME_BASE);
            const int result = avformat_seek_file(format_, -1, INT64_MIN, target, target, 0);
            if (result < 0) LOGE("Seek failed: %s", av_err2str(result));
            videoQueue_.Flush();
            audioQueue_.Flush();
            ResetWallClock(-1);
            videoDone_ = false;
            audioDone_ = audioIndex_ < 0;
            eof = false;
            if (subtitleCodec_) avcodec_flush_buffers(subtitleCodec_);
            std::lock_guard<std::mutex> lock(cuesMutex_);
            cues_.clear();
        }

        const size_t videoCount = videoQueue_.Count();
        const size_t audioCount = audioIndex_ >= 0 ? audioQueue_.Count() : kEnoughPackets + 1;
        const bool full = videoQueue_.Bytes() + audioQueue_.Bytes() > kMaxQueuedBytes ||
                          (videoCount > kEnoughPackets && audioCount > kEnoughPackets);
        if (eof || full) {
            SleepMs(10);
            continue;
        }

        const int result = av_read_frame(format_, packet);
        if (result < 0 && network_ && !abort_) {
            const double position = lastPts_ - startTime_;
            bool retry = result != AVERROR_EOF;
            if (!retry && duration_ > 0 && position < duration_ - 5) {
                if (position > earlyEndAt + 2) earlyEnds = 0;  // got further since the last try
                earlyEndAt = position;
                retry = ++earlyEnds <= 3;
            }
            if (retry) {
                // Wait a moment, then reopen from where the picture is (like a seek: buffered
                // packets are dropped), until it works or the user stops or seeks.
                if (!reconnecting_) LOGE("Reading failed (%s); reconnecting", av_err2str(result));
                reconnecting_ = true;
                for (int i = 0; i < 20 && !abort_ && !seekRequested_; i++) SleepMs(100);
                if (format_->pb) {
                    format_->pb->error = 0;
                    format_->pb->eof_reached = 0;
                }
                if (!seekRequested_) RequestSeekToCurrent();
                continue;
            }
        }
        if (result >= 0 && reconnecting_) {
            LOGI("Reconnected");
            reconnecting_ = false;
        }
        if (result < 0) {
            if (result != AVERROR_EOF) LOGE("av_read_frame: %s", av_err2str(result));
            // Empty packets tell the decoders to drain.
            videoQueue_.Put(av_packet_alloc());
            if (audioIndex_ >= 0) audioQueue_.Put(av_packet_alloc());
            eof = true;
            continue;
        }
        if (packet->stream_index == videoIndex_) {
            videoQueue_.Put(av_packet_clone(packet));
        } else if (packet->stream_index == audioIndex_) {
            audioQueue_.Put(av_packet_clone(packet));
        } else if (packet->stream_index == subtitleIndex_) {
            DecodeSubtitle(packet);
        }
        av_packet_unref(packet);
    }
    av_packet_free(&packet);
    Shutdown();
}

void Player::Shutdown() {
    abort_ = true;
    videoQueue_.Abort();
    audioQueue_.Abort();
    if (videoThread_.joinable()) videoThread_.join();
    if (audioThread_.joinable()) audioThread_.join();
    if (audio_) audio_->Close();
    avcodec_free_context(&videoCodec_);
    avcodec_free_context(&audioCodec_);
    avcodec_free_context(&pendingAudioCodec_);
    avcodec_free_context(&subtitleCodec_);
    avformat_close_input(&format_);
    smbIo_.Close();
    sws_freeContext(sws_);
    sws_ = nullptr;
}

// ---------------------------------------------------------------------------------------------
// Clock

double Player::MasterClock() {
    if (audio_ && !audioDone_) {
        double clock = audio_->Clock();
        if (clock >= 0) {
            // Pictures run ahead of the sound by the audio delay.
            clock += audioDelay_;
            ResetWallClock(clock);
        }
        return clock;
    }
    std::lock_guard<std::mutex> lock(clockMutex_);
    if (wallPts_ < 0) return -1;
    return paused_ ? wallPts_ : wallPts_ + (NowSeconds() - wallTime_) * speed_;
}

void Player::ResetWallClock(double pts) {
    std::lock_guard<std::mutex> lock(clockMutex_);
    wallPts_ = pts;
    wallTime_ = NowSeconds();
}

// ---------------------------------------------------------------------------------------------
// Video

void Player::VideoThread() {
    ScopedJniThread jni(vm_);
    int currentSerial = videoQueue_.Serial();
    while (!abort_) {
        int serial;
        AVPacket *packet = videoQueue_.Get(&serial);
        if (!packet) break;
        if (serial != currentSerial) {
            avcodec_flush_buffers(videoCodec_);
            currentSerial = serial;
        }
        DecodeVideoPacket(packet, serial, jni.env());
        av_packet_free(&packet);
    }
    if (window_) ANativeWindow_release(window_);
    window_ = nullptr;
}

void Player::DecodeVideoPacket(AVPacket *packet, int serial, JNIEnv *env) {
    AVFrame *frame = av_frame_alloc();
    const bool drain = packet->data == nullptr;
    for (;;) {
        int result = avcodec_send_packet(videoCodec_, drain ? nullptr : packet);
        const bool retry = result == AVERROR(EAGAIN);
        if (result < 0 && !retry && result != AVERROR_EOF) {
            LOGE("Video decode error: %s", av_err2str(result));
            // Some devices accept a MediaCodec config but cannot decode the stream (e.g. too large).
            if (hardware_ && framesDecoded_ == 0) {
                LOGI("Falling back to software video decoding");
                if (OpenVideoDecoder(false)) {
                    NotifySoftwareDecoding();
                } else {
                    Fail("This phone cannot decode " + VideoDescription() +
                         ": its hardware decoder failed and there is no software decoder for it");
                }
            } else if (!hardware_ && framesDecoded_ == 0 && ++decodeErrors_ >= 30) {
                // A few broken packets at the start are normal; nothing but errors is not.
                Fail("Could not decode " + VideoDescription() + "; the file may be damaged");
            }
            break;
        }
        while ((result = avcodec_receive_frame(videoCodec_, frame)) == 0) {
            framesDecoded_++;
            PresentVideoFrame(frame, serial, env);
            av_frame_unref(frame);
        }
        if (result == AVERROR_EOF) videoDone_ = true;
        if (!retry || abort_) break;
        SleepMs(2);
    }
    if (drain) {
        // Wait for MediaCodec to finish outputting before declaring the stream done.
        while (!abort_ && !videoDone_ && serial == videoQueue_.Serial()) {
            const int result = avcodec_receive_frame(videoCodec_, frame);
            if (result == 0) {
                PresentVideoFrame(frame, serial, env);
                av_frame_unref(frame);
            } else if (result != AVERROR(EAGAIN)) {
                videoDone_ = true;
            } else {
                SleepMs(5);
            }
        }
    }
    av_frame_free(&frame);
    if (videoDone_ && (audioIndex_ < 0 || audioDone_)) state_ = STATE_ENDED;
}

void Player::PresentVideoFrame(AVFrame *frame, int serial, JNIEnv *env) {
    const AVRational timeBase = format_->streams[videoIndex_]->time_base;
    const double pts = frame->best_effort_timestamp != AV_NOPTS_VALUE
                           ? frame->best_effort_timestamp * av_q2d(timeBase)
                           : lastPts_.load();

    // Wait until the frame is due on the master clock.
    bool render = true;
    const double waitStart = NowSeconds();
    while (!abort_ && serial == videoQueue_.Serial()) {
        if (paused_) {
            SleepMs(10);
            continue;
        }
        const double clock = MasterClock();
        if (clock < 0) {
            // Audio not started yet (start or after seek): give it a moment, then drive by wall clock.
            if (audio_ && !audioDone_ && NowSeconds() - waitStart < 1.0) {
                SleepMs(5);
                continue;
            }
            ResetWallClock(pts);
            break;
        }
        const double delay = pts - clock;
        if (delay <= 0.005) {
            // Drop late frames, but keep showing something if decoding is consistently slow.
            if (delay < -0.1 && NowSeconds() - lastRenderTime_ < 0.5) render = false;
            break;
        }
        if (delay > 5.0) {  // timestamp discontinuity
            ResetWallClock(pts);
            break;
        }
        SleepMs((int) std::min(10.0, delay * 1000.0));
    }
    if (abort_ || serial != videoQueue_.Serial()) render = false;

    if (frame->format == AV_PIX_FMT_MEDIACODEC) {
        av_mediacodec_release_buffer(reinterpret_cast<AVMediaCodecBuffer *>(frame->data[3]), render ? 1 : 0);
    } else if (render) {
        DrawSoftwareFrame(frame, env);
    }
    if (render) {
        lastPts_ = pts;
        lastRenderTime_ = NowSeconds();
        presented_ = true;
    }
}

void Player::DrawSoftwareFrame(AVFrame *frame, JNIEnv *env) {
    if (!window_) window_ = ANativeWindow_fromSurface(env, surface_);
    if (!window_) return;
    if (frame->width != windowWidth_ || frame->height != windowHeight_) {
        ANativeWindow_setBuffersGeometry(window_, frame->width, frame->height, WINDOW_FORMAT_RGBA_8888);
        windowWidth_ = frame->width;
        windowHeight_ = frame->height;
    }
    sws_ = sws_getCachedContext(sws_, frame->width, frame->height, (AVPixelFormat) frame->format,
                                frame->width, frame->height, AV_PIX_FMT_RGBA, SWS_BILINEAR, nullptr, nullptr, nullptr);
    if (!sws_) return;
    ANativeWindow_Buffer buffer;
    if (ANativeWindow_lock(window_, &buffer, nullptr) != 0) return;
    uint8_t *dst[4] = {static_cast<uint8_t *>(buffer.bits), nullptr, nullptr, nullptr};
    int dstStride[4] = {buffer.stride * 4, 0, 0, 0};
    sws_scale(sws_, frame->data, frame->linesize, 0, frame->height, dst, dstStride);
    ANativeWindow_unlockAndPost(window_);
}

// ---------------------------------------------------------------------------------------------
// Audio

void Player::AudioThread() {
    SwrContext *swr = nullptr;
    const AVChannelLayout stereo = AV_CHANNEL_LAYOUT_STEREO;
    int decodedChannels = AudioOut::kChannels;  // per frame out of swr
    int channels = AudioOut::kChannels;         // per frame handed to AudioOut
    AVFrame *frame = av_frame_alloc();
    std::vector<int16_t> samples, spatial, stretched;
    TimeStretch stretch;
    int currentSerial = audioQueue_.Serial();
    AVRational timeBase = audioCodec_->pkt_timebase;
    double nextPts = 0;

    while (!abort_) {
        int serial;
        AVPacket *packet = audioQueue_.Get(&serial);
        if (!packet) break;
        if (serial != currentSerial) {
            {
                // A track switch hands over a new decoder together with this flush.
                std::lock_guard<std::mutex> lock(audioSwitchMutex_);
                if (pendingAudioCodec_) {
                    avcodec_free_context(&audioCodec_);
                    audioCodec_ = pendingAudioCodec_;
                    pendingAudioCodec_ = nullptr;
                    timeBase = audioCodec_->pkt_timebase;
                    swr_free(&swr);  // the new track may have another format
                }
            }
            avcodec_flush_buffers(audioCodec_);
            audio_->Flush();
            stretch.Reset(channels, speed_);
            currentSerial = serial;
        }
        const bool drain = packet->data == nullptr;
        avcodec_send_packet(audioCodec_, drain ? nullptr : packet);
        av_packet_free(&packet);

        int result;
        while ((result = avcodec_receive_frame(audioCodec_, frame)) == 0) {
            if (!swr) {
                // Ambisonics (tagged as such, or four channels under 180/360 video) keep their
                // channels as they are, for AudioOut to render with head tracking; anything else
                // is mixed down to stereo.
                const AVChannelLayout &tagged = format_->streams[audioIndex_]->codecpar->ch_layout;
                const int count = frame->ch_layout.nb_channels;
                const bool ambisonic = count >= AudioOut::kAmbisonicChannels &&
                                       (tagged.order == AV_CHANNEL_ORDER_AMBISONIC ||
                                        (count == AudioOut::kAmbisonicChannels &&
                                         ModeProjection(std::max(0, detectedMode_.load())) != PROJ_FLAT));
                AVChannelLayout in, out;
                if (ambisonic) {
                    // Unspecified order on both sides: resample only, never reorder or remix.
                    in = {AV_CHANNEL_ORDER_UNSPEC, count};
                    out = {AV_CHANNEL_ORDER_UNSPEC, count};
                    decodedChannels = count;
                    channels = AudioOut::kAmbisonicChannels;  // first order only
                } else {
                    if (frame->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC) {
                        av_channel_layout_default(&in, count);
                    } else {
                        av_channel_layout_copy(&in, &frame->ch_layout);
                    }
                    out = stereo;
                    decodedChannels = channels = AudioOut::kChannels;
                }
                LOGI("Audio: %d channels%s", count, ambisonic ? ", ambisonic" : "");
                swr_alloc_set_opts2(&swr, &out, AV_SAMPLE_FMT_S16, AudioOut::kSampleRate, &in,
                                    (AVSampleFormat) frame->format, frame->sample_rate, 0, nullptr);
                av_channel_layout_uninit(&in);
                if (!swr || swr_init(swr) < 0) {
                    Notify("Playing without sound: the audio format is not supported");
                    audioDone_ = true;
                    av_frame_free(&frame);
                    return;
                }
                stretch.Reset(channels, speed_);
            }
            const int maxOut = swr_get_out_samples(swr, frame->nb_samples);
            samples.resize((size_t) maxOut * decodedChannels);
            uint8_t *out = reinterpret_cast<uint8_t *>(samples.data());
            const int converted = swr_convert(swr, &out, maxOut, (const uint8_t **) frame->extended_data,
                                              frame->nb_samples);
            const double pts = frame->best_effort_timestamp != AV_NOPTS_VALUE
                                   ? frame->best_effort_timestamp * av_q2d(timeBase)
                                   : nextPts;
            nextPts = pts + frame->nb_samples / (double) frame->sample_rate;
            av_frame_unref(frame);
            if (converted <= 0) continue;

            const int16_t *data = samples.data();
            if (decodedChannels != channels) {
                // Higher-order ambisonics: the first four channels are the first-order part.
                spatial.resize((size_t) converted * channels);
                for (int i = 0; i < converted; i++) {
                    memcpy(&spatial[(size_t) i * channels], &samples[(size_t) i * decodedChannels], channels * sizeof(int16_t));
                }
                data = spatial.data();
            }
            const double speed = speed_;
            if (speed != stretch.Speed()) stretch.Reset(channels, speed);
            auto cancelled = [this, serial] { return abort_ || serial != audioQueue_.Serial(); };
            if (speed == 1) {
                audio_->Write(data, converted, channels, pts, 1, cancelled);
            } else {
                stretched.clear();
                double stretchedPts = pts;
                const int frames = stretch.Process(data, converted, pts, &stretched, &stretchedPts);
                if (frames > 0) audio_->Write(stretched.data(), frames, channels, stretchedPts, speed, cancelled);
            }
        }
        if (result == AVERROR_EOF) {
            audioDone_ = true;
            if (videoDone_) state_ = STATE_ENDED;
        }
    }
    swr_free(&swr);
    av_frame_free(&frame);
}
