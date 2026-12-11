#include "time_stretch.h"

#include <algorithm>
#include <cmath>

#include "audio_out.h"

namespace {
constexpr int kHalf = 960;         // segment half length: 20 ms; segments overlap by half
constexpr int kSearch = 288;       // frames either side of the nominal position to search
constexpr int kSearchStride = 2;   // candidate positions tried
constexpr int kCompareStride = 4;  // frames compared per candidate
}  // namespace

void TimeStretch::Reset(int channels, double speed) {
    channels_ = channels;
    speed_ = speed;
    input_.clear();
    tail_.clear();
    nominal_ = 0;
    started_ = false;
}

// Normalized correlation between the segment starting at `start` and the tail it would follow,
// on a downmix of all channels.
double TimeStretch::Similarity(int start) const {
    double cross = 0, energy = 1;
    for (int i = 0; i < kHalf; i += kCompareStride) {
        int a = 0, b = 0;
        for (int c = 0; c < channels_; c++) {
            a += input_[(size_t) (start + i) * channels_ + c];
            b += tail_[(size_t) i * channels_ + c];
        }
        cross += (double) a * b;
        energy += (double) a * a;
    }
    return cross / std::sqrt(energy);
}

int TimeStretch::Process(const int16_t *in, int frames, double pts, std::vector<int16_t> *out, double *outPts) {
    if (input_.empty()) inputPts_ = pts;
    input_.insert(input_.end(), in, in + (size_t) frames * channels_);
    const size_t first = out->size();
    bool ptsSet = false;
    auto emitPts = [&](double framePosition) {
        if (!ptsSet) *outPts = inputPts_ + framePosition / AudioOut::kSampleRate;
        ptsSet = true;
    };

    if (!started_) {
        if (Available() < 2 * kHalf) return 0;
        // The first segment plays as it is.
        emitPts(0);
        out->insert(out->end(), input_.begin(), input_.begin() + (size_t) kHalf * channels_);
        tail_.assign(input_.begin() + (size_t) kHalf * channels_, input_.begin() + (size_t) 2 * kHalf * channels_);
        nominal_ = 0;
        started_ = true;
    }

    for (;;) {
        // Each output half advances the input by speed half lengths.
        const double nominal = nominal_ + kHalf * speed_;
        const int center = (int) std::lround(nominal);
        const int low = std::max(0, center - kSearch), high = center + kSearch;
        if (Available() < high + 2 * kHalf) break;

        int best = center;
        double bestScore = -1e300;
        for (int start = low; start <= high; start += kSearchStride) {
            const double score = Similarity(start);
            if (score > bestScore) {
                bestScore = score;
                best = start;
            }
        }

        // Raised-cosine cross-fade from the previous tail into the chosen segment.
        emitPts(nominal);
        const size_t base = out->size();
        out->resize(base + (size_t) kHalf * channels_);
        int16_t *dst = out->data() + base;
        const int16_t *segment = input_.data() + (size_t) best * channels_;
        for (int i = 0; i < kHalf; i++) {
            const float w = 0.5f - 0.5f * cosf((float) M_PI * (i + 0.5f) / kHalf);
            for (int c = 0; c < channels_; c++) {
                const size_t j = (size_t) i * channels_ + c;
                dst[j] = (int16_t) std::lround(tail_[j] * (1 - w) + segment[j] * w);
            }
        }
        tail_.assign(segment + (size_t) kHalf * channels_, segment + (size_t) 2 * kHalf * channels_);
        nominal_ = nominal;

        // Drop input no later search can reach.
        const int drop = std::min(best, (int) nominal_ - kSearch);
        if (drop > 0) {
            input_.erase(input_.begin(), input_.begin() + (size_t) drop * channels_);
            nominal_ -= drop;
            inputPts_ += (double) drop / AudioOut::kSampleRate;
        }
    }
    return (int) ((out->size() - first) / channels_);
}
