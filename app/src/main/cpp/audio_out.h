#pragma once

#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <vector>

// Stereo 16-bit PCM output through OpenSL ES. Also acts as the playback master clock.
// Input is stereo, or first-order ambisonics (AmbiX: ACN order W, Y, Z, X with SN3D
// normalization), which is turned into stereo at output time for the latest listener rotation,
// so head tracking does not wait for the queued audio to play out.
class AudioOut {
public:
    static constexpr int kSampleRate = 48000;
    static constexpr int kChannels = 2;
    static constexpr int kAmbisonicChannels = 4;

    bool Open();
    void Close();

    // Queues interleaved samples (`channels`: kChannels or kAmbisonicChannels) whose first frame
    // has presentation time `pts` (seconds); each frame covers `speed` frames of media time.
    // Blocks while the internal buffer is full; returns false if `cancelled()` became true.
    bool Write(const int16_t *samples, int frames, int channels, double pts, double speed,
               const std::function<bool()> &cancelled);
    void Flush();
    void SetPaused(bool paused);
    // Presentation time of the sample currently audible, or < 0 if unknown.
    double Clock();
    // Rotation (row-major 3x3) taking ambisonic directions of the recording into the listener's
    // head frame, both in ambisonic axes (x front, y left, z up).
    void SetRotation(const float rotation[9]);

private:
    static void Callback(SLAndroidSimpleBufferQueueItf queue, void *context);
    void FillBuffer();

    struct Chunk {
        std::vector<int16_t> samples;
        int channels = kChannels;
        size_t offset = 0;  // in frames
        double pts = 0;
        double speed = 1;
        size_t Frames() const { return samples.size() / channels; }
    };

    static constexpr int kBufferFrames = 1024;
    static constexpr int kNumBuffers = 2;
    static constexpr int kMaxQueuedFrames = kSampleRate / 2;

    SLObjectItf engineObject_ = nullptr;
    SLObjectItf mixObject_ = nullptr;
    SLObjectItf playerObject_ = nullptr;
    SLPlayItf play_ = nullptr;
    SLAndroidSimpleBufferQueueItf queue_ = nullptr;

    std::mutex mutex_;
    std::condition_variable space_;
    std::deque<Chunk> chunks_;
    int queuedFrames_ = 0;
    int16_t buffers_[kNumBuffers][kBufferFrames * kChannels] = {};
    int nextBuffer_ = 0;

    bool paused_ = false;
    double clockPts_ = -1;   // pts of the audible sample at clockTime_
    double clockTime_ = 0;
    double clockSpeed_ = 1;  // media seconds per second at the clock
    float rotation_[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    // Ambisonic to stereo gains (left W Y Z X, right W Y Z X) used at the end of the last buffer,
    // so a turn of the head is spread over the next buffer instead of jumping.
    float lastGains_[8] = {};
    bool haveGains_ = false;
};
