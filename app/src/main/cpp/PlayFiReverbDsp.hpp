#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <vector>

namespace playfi::dsp {

/**
 * Parameter ranges and defaults for the PlayFi Full-Range Lush Ambient Stereo Reverb DSP engine.
 */
struct ReverbSpec {
    static constexpr float kVolumeMin = 0.0f;
    static constexpr float kVolumeMax = 100.0f;
    static constexpr float kVolumeDefault = 30.0f;

    static constexpr float kDistanceMin = 0.0f;
    static constexpr float kDistanceMax = 100.0f;
    static constexpr float kDistanceDefault = 50.0f;

    static constexpr float kSpreadMin = 0.0f;
    static constexpr float kSpreadMax = 100.0f;
    static constexpr float kSpreadDefault = 65.0f;

    static constexpr float kDecayTimeMinSec = 0.2f;
    static constexpr float kDecayTimeMaxSec = 8.0f;
    static constexpr float kDecayTimeDefaultSec = 2.7f;

    static constexpr float kPreDelayMinMs = 0.0f;
    static constexpr float kPreDelayMaxMs = 100.0f;
    static constexpr float kPreDelayDefaultMs = 25.5f;

    static constexpr float kDiffusionMinPct = 0.0f;
    static constexpr float kDiffusionMaxPct = 100.0f;
    static constexpr float kDiffusionDefaultPct = 84.7f;

    static constexpr float kSizeMinPct = 0.0f;
    static constexpr float kSizeMaxPct = 100.0f;
    static constexpr float kSizeDefaultPct = 66.2f;

    static constexpr float kDampingMinPct = 0.0f;
    static constexpr float kDampingMaxPct = 100.0f;
    static constexpr float kDampingDefaultPct = 44.8f;

    static constexpr float kStereoWidthMinPct = 0.0f;
    static constexpr float kStereoWidthMaxPct = 200.0f;
    static constexpr float kStereoWidthDefaultPct = 130.0f;

    static constexpr float kModDepthMinPct = 0.0f;
    static constexpr float kModDepthMaxPct = 2.0f;
    static constexpr float kModDepthDefaultPct = 0.5f;

    static constexpr float kModRateMinHz = 0.05f;
    static constexpr float kModRateMaxHz = 0.5f;
    static constexpr float kModRateDefaultHz = 0.15f;

    static constexpr float kWetDryMinPct = 0.0f;
    static constexpr float kWetDryMaxPct = 100.0f;

    static constexpr std::size_t kEarlyBloomStages = 4;
    static constexpr std::size_t kDiffuserStages = 8;
    static constexpr std::size_t kFdnChannels = 16;
    static constexpr std::size_t kPostDecorStages = 4;
};

struct ReverbUserParams {
    bool mechanismEnabled = true;
    float volumePercent = ReverbSpec::kVolumeDefault;
    float distancePercent = ReverbSpec::kDistanceDefault;
    float spreadPercent = ReverbSpec::kSpreadDefault;
};

struct ReverbInternalParams {
    float decayTimeSeconds = ReverbSpec::kDecayTimeDefaultSec;
    float preDelayMs = ReverbSpec::kPreDelayDefaultMs;
    float diffusionPercent = ReverbSpec::kDiffusionDefaultPct;
    float sizePercent = ReverbSpec::kSizeDefaultPct;
    float dampingPercent = ReverbSpec::kDampingDefaultPct;
    float stereoWidthPercent = ReverbSpec::kStereoWidthDefaultPct;
    float modulationDepthPercent = ReverbSpec::kModDepthDefaultPct;
    float modulationRateHz = ReverbSpec::kModRateDefaultHz;
    float wetDryMixPercent = ReverbSpec::kVolumeDefault;
};

/**
 * Real-time-safe full-range lush ambient stereo reverb DSP engine in C++17.
 *
 * Architecture:
 *  - Full-range reverb processing (150 Hz - 20 kHz, zero fixed crossover restriction)
 *  - Original dry stereo signal preserved cleanly with distance-controlled Direct-to-Reverberant balance
 *  - Gentle 72 Hz 1st-order bilinear HPF on reverb send only (prevents sub-bass mud while keeping 150 Hz warm)
 *  - Fractional-interpolated stereo pre-delay (0..100 ms) with zero slapback split into the FDN
 *  - Continuous 4-stage modulated cross-coupled Early Bloom all-pass cloud (ZERO discrete clap-clap taps)
 *  - Deep 8-stage modulated cross-coupled stereo all-pass diffusion network (dissolves transients into silk)
 *  - Size-scalable (0..100%) 16-channel modulated FDN with mutually coprime prime delays (0.2..8.0 s RT60)
 *  - Orthogonal signed-permuted 16x16 Walsh-Hadamard feedback matrix (zero axial/metallic ringing)
 *  - Per-channel delay-normalized frequency-dependent loop damping (uniform silky HF roll-off + 48 Hz LF guard)
 *  - 4-stage modulated post-FDN stereo decorrelation + atmospheric distance air-absorption filter
 *  - Mono-compatible Mid/Side stereo width & diffusion mixer (0..200% width / 0..100% Spread)
 *  - Smooth transparent soft-knee headroom guard above 0.94 (zero clipping)
 *  - Per-sample parameter smoothing, denormal flushing, zero audio-thread allocations
 */
class PlayFiReverbDsp {
public:
    PlayFiReverbDsp();
    explicit PlayFiReverbDsp(double sampleRate);
    ~PlayFiReverbDsp() = default;

    PlayFiReverbDsp(const PlayFiReverbDsp&) = delete;
    PlayFiReverbDsp& operator=(const PlayFiReverbDsp&) = delete;
    PlayFiReverbDsp(PlayFiReverbDsp&&) noexcept = default;
    PlayFiReverbDsp& operator=(PlayFiReverbDsp&&) noexcept = default;

    void prepare(double sampleRate);
    void reset() noexcept;
    void cleanup() noexcept;

    [[nodiscard]] bool isPrepared() const noexcept { return prepared_; }
    [[nodiscard]] double sampleRate() const noexcept { return sampleRate_; }

    void setUserParams(const ReverbUserParams& params) noexcept;
    void setMechanismEnabled(bool enabled) noexcept;
    void setVolumePercent(float volumePercent) noexcept;
    void setDistancePercent(float distancePercent) noexcept;
    void setSpreadPercent(float spreadPercent) noexcept;

    void setDecayTimeSeconds(float seconds) noexcept;
    void setPreDelayMs(float milliseconds) noexcept;
    void setDiffusionPercent(float percent) noexcept;
    void setSizePercent(float percent) noexcept;
    void setDampingPercent(float percent) noexcept;
    void setStereoWidthPercent(float percent) noexcept;
    void setModulationDepthPercent(float percent) noexcept;
    void setModulationRateHz(float hz) noexcept;
    void setWetDryMixPercent(float percent) noexcept;

    [[nodiscard]] ReverbUserParams getUserParams() const noexcept { return userParams_; }
    [[nodiscard]] ReverbInternalParams getInternalParams() const noexcept { return internalParams_; }

    void processBlock(float* interleavedStereo, std::size_t frameCount) noexcept;
    void processStereo(const float* inLeft,
                       const float* inRight,
                       float* outLeft,
                       float* outRight,
                       std::size_t frameCount) noexcept;

private:
    struct DelayLine {
        std::vector<float> buffer;
        std::size_t mask = 0;
        std::size_t writeIndex = 0;
        std::size_t baseDelaySamples = 1;

        void allocate(std::size_t maxSamples) {
            std::size_t cap = 64;
            while (cap < maxSamples + 8) {
                cap <<= 1;
            }
            buffer.assign(cap, 0.0f);
            mask = cap - 1;
            writeIndex = 0;
        }

        void clear() noexcept {
            std::fill(buffer.begin(), buffer.end(), 0.0f);
            writeIndex = 0;
        }

        void release() noexcept {
            std::vector<float>().swap(buffer);
            mask = 0;
            writeIndex = 0;
            baseDelaySamples = 1;
        }

        inline void write(float sample) noexcept {
            buffer[writeIndex] = sample;
            writeIndex = (writeIndex + 1) & mask;
        }

        [[nodiscard]] inline float readLinear(float delaySamples) const noexcept {
            const float clamped = delaySamples < 1.0f ? 1.0f : delaySamples;
            const std::size_t dInt = static_cast<std::size_t>(clamped);
            const float frac = clamped - static_cast<float>(dInt);
            const std::size_t idx0 = (writeIndex - dInt) & mask;
            const std::size_t idx1 = (idx0 - 1) & mask;
            const float s0 = buffer[idx0];
            const float s1 = buffer[idx1];
            return s0 + (s1 - s0) * frac;
        }

        [[nodiscard]] inline float readCubicHermite(float delaySamples) const noexcept {
            const float clamped = delaySamples < 2.0f ? 2.0f : delaySamples;
            const std::size_t dInt = static_cast<std::size_t>(clamped);
            const float t = clamped - static_cast<float>(dInt);
            const std::size_t i0 = (writeIndex - dInt + 1) & mask;
            const std::size_t i1 = (writeIndex - dInt) & mask;
            const std::size_t i2 = (writeIndex - dInt - 1) & mask;
            const std::size_t i3 = (writeIndex - dInt - 2) & mask;

            const float xm1 = buffer[i0];
            const float x0 = buffer[i1];
            const float x1 = buffer[i2];
            const float x2 = buffer[i3];

            const float c0 = x0;
            const float c1 = 0.5f * (x1 - xm1);
            const float c2 = xm1 - 2.5f * x0 + 2.0f * x1 - 0.5f * x2;
            const float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);
            return ((c3 * t + c2) * t + c1) * t + c0;
        }
    };

    void updateMappedInternalFromDistance() noexcept;
    void updateTargets() noexcept;
    void updateLoopDecayAndDamping() noexcept;
    void snapSmoothingToTargets() noexcept;
    void flushDenormals() noexcept;

    double sampleRate_ = 48000.0;
    bool prepared_ = false;
    bool hasProcessedAnyBlock_ = false;

    ReverbUserParams userParams_{};
    ReverbInternalParams internalParams_{};

    float paramSmoothAlpha_ = 0.001f;
    float fastSmoothAlpha_ = 0.002f;

    float targetMechanismMix_ = 1.0f;
    float smoothMechanismMix_ = 1.0f;
    float targetWetGain_ = 0.45f;
    float smoothWetGain_ = 0.45f;
    float targetDryGain_ = 0.95f;
    float smoothDryGain_ = 0.95f;
    float targetWidthNorm_ = 1.30f;
    float smoothWidthNorm_ = 1.30f;
    float targetPreDelaySamples_ = 1224.0f;
    float smoothPreDelaySamples_ = 1224.0f;
    float targetDiffusionCoeff_ = 0.65f;
    float smoothDiffusionCoeff_ = 0.65f;
    float targetSizeScale_ = 1.05f;
    float smoothSizeScale_ = 1.05f;
    float targetDampingNorm_ = 0.448f;
    float smoothDampingNorm_ = 0.448f;
    float targetAirLpCoeff_ = 0.45f;
    float smoothAirLpCoeff_ = 0.45f;
    float targetErMix_ = 0.38f;
    float smoothErMix_ = 0.38f;
    float targetLateMix_ = 0.85f;
    float smoothLateMix_ = 0.85f;
    float targetDecayTimeSec_ = ReverbSpec::kDecayTimeDefaultSec;
    float smoothDecayTimeSec_ = ReverbSpec::kDecayTimeDefaultSec;
    float targetModDepthNorm_ = 0.005f;
    float smoothModDepthNorm_ = 0.005f;
    float targetModRateHz_ = ReverbSpec::kModRateDefaultHz;
    float smoothModRateHz_ = ReverbSpec::kModRateDefaultHz;

    // Gentle 72 Hz 1st-order bilinear HPF on reverb send only (150 Hz - 20 kHz passes cleanly)
    float sendHpCoeffA_ = 0.99f;
    float sendHpGainNorm_ = 0.995f;
    float sendHpPrevInL_ = 0.0f;
    float sendHpPrevInR_ = 0.0f;
    float sendHpStateL_ = 0.0f;
    float sendHpStateR_ = 0.0f;

    // Smooth pre-delay stereo lines (0..100 ms)
    DelayLine preDelayL_;
    DelayLine preDelayR_;

    // Continuous 4-stage Early Bloom all-pass cloud (no discrete reflection points)
    std::array<DelayLine, ReverbSpec::kEarlyBloomStages> erBloomL_{};
    std::array<DelayLine, ReverbSpec::kEarlyBloomStages> erBloomR_{};
    std::array<float, ReverbSpec::kEarlyBloomStages> erBloomLfoPhaseL_{};
    std::array<float, ReverbSpec::kEarlyBloomStages> erBloomLfoPhaseR_{};
    float erSoftLpCoeff_ = 0.30f;
    float erSoftLpStateL_ = 0.0f;
    float erSoftLpStateR_ = 0.0f;

    // Deep 8-stage modulated cross-coupled stereo all-pass diffusion network
    std::array<DelayLine, ReverbSpec::kDiffuserStages> diffL_{};
    std::array<DelayLine, ReverbSpec::kDiffuserStages> diffR_{};
    std::array<float, ReverbSpec::kDiffuserStages> diffLfoPhaseL_{};
    std::array<float, ReverbSpec::kDiffuserStages> diffLfoPhaseR_{};

    // 16-channel size-scalable modulated Feedback Delay Network
    std::array<DelayLine, ReverbSpec::kFdnChannels> fdnLines_{};
    std::array<float, ReverbSpec::kFdnChannels> fdnDelaySec_{};
    std::array<float, ReverbSpec::kFdnChannels> fdnDecayGains_{};
    std::array<float, ReverbSpec::kFdnChannels> fdnChannelDampCoeff_{};
    std::array<float, ReverbSpec::kFdnChannels> fdnDampLpState_{};
    std::array<float, ReverbSpec::kFdnChannels> fdnLfHpState_{};
    std::array<float, ReverbSpec::kFdnChannels> fdnLfoPhase_{};
    float fdnLfHpCoeff_ = 0.993f;
    float lastAppliedDecaySec_ = -1.0f;
    float lastAppliedSizeScale_ = -1.0f;
    float lastAppliedDampingNorm_ = -1.0f;

    // 4-stage modulated post-FDN stereo decorrelation
    std::array<DelayLine, ReverbSpec::kPostDecorStages> postDecorL_{};
    std::array<DelayLine, ReverbSpec::kPostDecorStages> postDecorR_{};
    std::array<float, ReverbSpec::kPostDecorStages> postDecorLfoPhaseL_{};
    std::array<float, ReverbSpec::kPostDecorStages> postDecorLfoPhaseR_{};

    // Distance air-absorption LPF & DC removal
    float outAirStateL_ = 0.0f;
    float outAirStateR_ = 0.0f;
    float outDcHpCoeff_ = 0.999f;
    float outDcStateL_ = 0.0f;
    float outDcStateR_ = 0.0f;
    float ceilingGain_ = 1.0f;
    float ceilingReleaseAlpha_ = 0.0003f;

    bool reverbWasActive_ = false;
    std::size_t denormalFlushCounter_ = 0;
};

} // namespace playfi::dsp
