#include "audio_out.h"

#include <algorithm>
#include <chrono>
#include <cstring>

#include "common.h"

namespace {
constexpr double kBufferSeconds = 1024.0 / AudioOut::kSampleRate;
}

bool AudioOut::Open() {
    if (slCreateEngine(&engineObject_, 0, nullptr, 0, nullptr, nullptr) != SL_RESULT_SUCCESS) return false;
    (*engineObject_)->Realize(engineObject_, SL_BOOLEAN_FALSE);
    SLEngineItf engine;
    (*engineObject_)->GetInterface(engineObject_, SL_IID_ENGINE, &engine);

    if ((*engine)->CreateOutputMix(engine, &mixObject_, 0, nullptr, nullptr) != SL_RESULT_SUCCESS) return false;
    (*mixObject_)->Realize(mixObject_, SL_BOOLEAN_FALSE);

    SLDataLocator_AndroidSimpleBufferQueue queueLocator = {SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, kNumBuffers};
    SLDataFormat_PCM format = {SL_DATAFORMAT_PCM, kChannels, SL_SAMPLINGRATE_48,
                               SL_PCMSAMPLEFORMAT_FIXED_16, SL_PCMSAMPLEFORMAT_FIXED_16,
                               SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT, SL_BYTEORDER_LITTLEENDIAN};
    SLDataSource source = {&queueLocator, &format};
    SLDataLocator_OutputMix mixLocator = {SL_DATALOCATOR_OUTPUTMIX, mixObject_};
    SLDataSink sink = {&mixLocator, nullptr};

    const SLInterfaceID ids[] = {SL_IID_BUFFERQUEUE};
    const SLboolean required[] = {SL_BOOLEAN_TRUE};
    if ((*engine)->CreateAudioPlayer(engine, &playerObject_, &source, &sink, 1, ids, required) != SL_RESULT_SUCCESS) {
        LOGE("CreateAudioPlayer failed");
        return false;
    }
    (*playerObject_)->Realize(playerObject_, SL_BOOLEAN_FALSE);
    (*playerObject_)->GetInterface(playerObject_, SL_IID_PLAY, &play_);
    (*playerObject_)->GetInterface(playerObject_, SL_IID_BUFFERQUEUE, &queue_);
    (*queue_)->RegisterCallback(queue_, Callback, this);

    for (int i = 0; i < kNumBuffers; i++) FillBuffer();
    (*play_)->SetPlayState(play_, SL_PLAYSTATE_PLAYING);
    return true;
}

void AudioOut::Close() {
    if (playerObject_) (*playerObject_)->Destroy(playerObject_);
    if (mixObject_) (*mixObject_)->Destroy(mixObject_);
    if (engineObject_) (*engineObject_)->Destroy(engineObject_);
    playerObject_ = mixObject_ = engineObject_ = nullptr;
    play_ = nullptr;
    queue_ = nullptr;
}

void AudioOut::Callback(SLAndroidSimpleBufferQueueItf, void *context) {
    static_cast<AudioOut *>(context)->FillBuffer();
}

namespace {

// Stereo from first-order ambisonics: two virtual cardioid microphones 60° either side of the
// listener's nose, after rotating the recording into the head frame. `out` is W Y Z X gains for
// the left ear, then the right.
void AmbisonicGains(const float m[9], float out[8]) {
    const float side = 0.8660254f, front = 0.5f;  // sin / cos 60°
    for (int ear = 0; ear < 2; ear++) {
        const float u[3] = {front, ear == 0 ? side : -side, 0};  // ambisonic axes: x front, y left, z up
        float g[3];
        for (int j = 0; j < 3; j++) g[j] = m[0 * 3 + j] * u[0] + m[1 * 3 + j] * u[1] + m[2 * 3 + j] * u[2];
        float *gains = out + ear * 4;
        gains[0] = 0.5f;
        gains[1] = 0.5f * g[1];
        gains[2] = 0.5f * g[2];
        gains[3] = 0.5f * g[0];
    }
}

int16_t Clamp16(float value) { return (int16_t) std::max(-32768.0f, std::min(32767.0f, value)); }

}  // namespace

void AudioOut::FillBuffer() {
    int16_t *out = buffers_[nextBuffer_];
    nextBuffer_ = (nextBuffer_ + 1) % kNumBuffers;
    const size_t needed = kBufferFrames;
    size_t written = 0;  // frames
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!chunks_.empty()) {
            const Chunk &front = chunks_.front();
            const double firstPts = front.pts + (double) front.offset / kSampleRate * front.speed;
            // This buffer becomes audible once the buffer already queued has played.
            clockPts_ = firstPts - kBufferSeconds * front.speed;
            clockTime_ = NowSeconds();
            clockSpeed_ = front.speed;
        }
        float gains[8];
        AmbisonicGains(rotation_, gains);
        if (!haveGains_) std::copy(gains, gains + 8, lastGains_);
        haveGains_ = true;
        while (written < needed && !chunks_.empty()) {
            Chunk &chunk = chunks_.front();
            const size_t n = std::min(needed - written, chunk.Frames() - chunk.offset);
            const int16_t *src = chunk.samples.data() + chunk.offset * chunk.channels;
            int16_t *dst = out + written * kChannels;
            if (chunk.channels == kChannels) {
                memcpy(dst, src, n * kChannels * sizeof(int16_t));
            } else {
                for (size_t i = 0; i < n; i++, src += chunk.channels, dst += kChannels) {
                    const float t = (float) (written + i) / needed;
                    for (int ear = 0; ear < 2; ear++) {
                        float sum = 0;
                        for (int c = 0; c < kAmbisonicChannels; c++) {
                            const float g = lastGains_[ear * 4 + c] + (gains[ear * 4 + c] - lastGains_[ear * 4 + c]) * t;
                            sum += g * src[c];
                        }
                        dst[ear] = Clamp16(sum);
                    }
                }
            }
            written += n;
            chunk.offset += n;
            queuedFrames_ -= (int) n;
            if (chunk.offset == chunk.Frames()) chunks_.pop_front();
        }
        std::copy(gains, gains + 8, lastGains_);
    }
    space_.notify_all();
    if (written < needed) memset(out + written * kChannels, 0, (needed - written) * kChannels * sizeof(int16_t));
    (*queue_)->Enqueue(queue_, out, needed * kChannels * sizeof(int16_t));
}

bool AudioOut::Write(const int16_t *samples, int frames, int channels, double pts, double speed,
                     const std::function<bool()> &cancelled) {
    std::unique_lock<std::mutex> lock(mutex_);
    while (queuedFrames_ >= kMaxQueuedFrames) {
        if (cancelled()) return false;
        space_.wait_for(lock, std::chrono::milliseconds(20));
    }
    Chunk chunk;
    chunk.samples.assign(samples, samples + (size_t) frames * channels);
    chunk.channels = channels;
    chunk.pts = pts;
    chunk.speed = speed;
    chunks_.push_back(std::move(chunk));
    queuedFrames_ += frames;
    return true;
}

void AudioOut::Flush() {
    std::lock_guard<std::mutex> lock(mutex_);
    chunks_.clear();
    queuedFrames_ = 0;
    clockPts_ = -1;
    space_.notify_all();
}

void AudioOut::SetPaused(bool paused) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (paused == paused_) return;
        if (paused && clockPts_ >= 0) {
            clockPts_ += std::min(NowSeconds() - clockTime_, kBufferSeconds * kNumBuffers) * clockSpeed_;
        }
        clockTime_ = NowSeconds();
        paused_ = paused;
    }
    (*play_)->SetPlayState(play_, paused ? SL_PLAYSTATE_PAUSED : SL_PLAYSTATE_PLAYING);
}

double AudioOut::Clock() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (clockPts_ < 0 || paused_) return clockPts_;
    return clockPts_ + std::min(NowSeconds() - clockTime_, kBufferSeconds * kNumBuffers) * clockSpeed_;
}

void AudioOut::SetRotation(const float rotation[9]) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::copy(rotation, rotation + 9, rotation_);
}
