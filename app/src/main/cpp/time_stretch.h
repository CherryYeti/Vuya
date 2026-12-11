#pragma once

#include <cstdint>
#include <vector>

// Changes playback speed without changing pitch (WSOLA: overlap-add of input segments, each
// picked near its nominal position where it best continues the previous one). Interleaved 16-bit
// PCM at AudioOut::kSampleRate with any channel count. Not thread safe.
class TimeStretch {
public:
    // Drops buffered audio and starts over.
    void Reset(int channels, double speed);
    double Speed() const { return speed_; }

    // Feeds `frames` input frames whose first has media time `pts` (only used when nothing is
    // buffered; input is assumed contiguous otherwise). Appends finished output to `out`; `outPts`
    // receives the media time of the first appended frame. Returns the number of frames appended.
    int Process(const int16_t *in, int frames, double pts, std::vector<int16_t> *out, double *outPts);

private:
    int Available() const { return (int) (input_.size() / channels_); }
    double Similarity(int start) const;

    int channels_ = 2;
    double speed_ = 1;
    std::vector<int16_t> input_;  // not yet consumed input, interleaved
    double inputPts_ = 0;         // media time of input_[0]
    double nominal_ = 0;          // analysis position of the last segment, frames into input_
    bool started_ = false;
    std::vector<int16_t> tail_;   // second half of the last segment, to be cross-faded
};
