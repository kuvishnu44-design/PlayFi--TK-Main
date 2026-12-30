#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace playfi::dsp {

/**
 * Six PlayFi reverb preset profiles preserved for preset metadata & compatibility.
 */
enum class ReverbAlgorithm : int {
    IntimateStudio = 0,
    AcousticWood = 1,
    ConcertStage = 2,
    CathedralAir = 3,
    CinematicHorizon = 4,
    VelvetBloom = 5
};

struct ReverbSpec {
    static constexpr float kVolumeMin = 0.0f;
    static constexpr float kVolumeMax = 100.0f;
    static constexpr float kVolumeDefault = 44.0f;

    static constexpr float kDistanceMin = 0.0f;
    static constexpr float kDistanceMax = 100.0f;
    static constexpr float kDistanceDefault = 70.0f;

    static constexpr float kSpreadMin = 0.0f;
    static constexpr float kSpreadMax = 100.0f;
    static constexpr float kSpreadDefault = 69.0f;

    static constexpr int kAlgorithmDefault = static_cast<int>(ReverbAlgorithm::ConcertStage);

    static constexpr float kDecayTimeMinSec = 0.1f;
    static constexpr float kDecayTimeMaxSec = 6.0f;
    static constexpr float kDecayTimeDefaultSec = 2.10f;

    static constexpr float kPreDelayMinMs = 0.0f;
    static constexpr float kPreDelayMaxMs = 100.0f;
    static constexpr float kPreDelayDefaultMs = 22.0f;

    static constexpr float kDiffusionMinPct = 0.0f;
    static constexpr float kDiffusionMaxPct = 100.0f;
    static constexpr float kDiffusionDefaultPct = 80.0f;
    static constexpr float kDepthDefaultPct = 64.0f;

    static constexpr float kSizeMinPct = 0.0f;
    static constexpr float kSizeMaxPct = 100.0f;
    static constexpr float kSizeDefaultPct = 72.0f;

    static constexpr float kDampingMinPct = 0.0f;
    static constexpr float kDampingMaxPct = 100.0f;
    static constexpr float kDampingDefaultPct = 40.0f;

    static constexpr float kStereoWidthMinPct = 0.0f;
    static constexpr float kStereoWidthMaxPct = 200.0f;
    static constexpr float kStereoWidthDefaultPct = 138.0f;

    static constexpr float kModDepthMinPct = 0.0f;
    static constexpr float kModDepthMaxPct = 100.0f;
    static constexpr float kModDepthDefaultPct = 40.0f;

    static constexpr float kModRateMinHz = 0.1f;
    static constexpr float kModRateMaxHz = 2.0f;
    static constexpr float kModRateDefaultHz = 0.67f;

    static constexpr std::size_t kCombCount = 8;
    static constexpr std::size_t kAllPassCount = 4;
    static constexpr std::size_t kFdnOrder = kCombCount;
};

struct ReverbUserParams {
    bool mechanismEnabled = true;
    float volumePercent = ReverbSpec::kVolumeDefault;
    float distancePercent = ReverbSpec::kDistanceDefault;
    float spreadPercent = ReverbSpec::kSpreadDefault;
    int algorithmId = ReverbSpec::kAlgorithmDefault;
};

struct ReverbInternalParams {
    int algorithmId = ReverbSpec::kAlgorithmDefault;
    float decayTimeSeconds = ReverbSpec::kDecayTimeDefaultSec;
    float preDelayMs = ReverbSpec::kPreDelayDefaultMs;
    float diffusionPercent = ReverbSpec::kDiffusionDefaultPct;
    float depthPercent = ReverbSpec::kDepthDefaultPct;
    float sizePercent = ReverbSpec::kSizeDefaultPct;
    float dampingPercent = ReverbSpec::kDampingDefaultPct;
    float stereoWidthPercent = ReverbSpec::kStereoWidthDefaultPct;
    float modulationDepthPercent = ReverbSpec::kModDepthDefaultPct;
    float modulationRateHz = ReverbSpec::kModRateDefaultHz;
    float wetDryMixPercent = ReverbSpec::kVolumeDefault;
};

/**
 * CleanReverb C++17 DSP engine (post-EQ & post-Sub, dry signal preserved at unity).
 *
 * Topology:
 *  - 8 parallel damped Schroeder-Moorer combs per L/R channel (`damp = 0.2f`, `fb = room`)
 *  - 4 series all-pass diffusers per L/R channel (`g = 0.5f`, `out = buf[pos] - in`)
 *  - 1 kHz Direct Form II Transposed BandPass per L/R channel (Q controlled by Spread)
 *  - 30 ms exponential parameter smoothing with zero heap allocations on audio callbacks
 */
class PlayFiReverbDsp {
public:
    PlayFiReverbDsp() noexcept;
    explicit PlayFiReverbDsp(double sampleRate) noexcept;
    ~PlayFiReverbDsp() = default;

    PlayFiReverbDsp(const PlayFiReverbDsp&) = delete;
    PlayFiReverbDsp& operator=(const PlayFiReverbDsp&) = delete;
    PlayFiReverbDsp(PlayFiReverbDsp&&) = delete;
    PlayFiReverbDsp& operator=(PlayFiReverbDsp&&) = delete;

    void prepare(double sampleRate) noexcept;
    void reset() noexcept;
    void cleanup() noexcept;

    [[nodiscard]] bool isPrepared() const noexcept { return prepared_; }
    [[nodiscard]] double sampleRate() const noexcept { return sampleRate_; }

    void setUserParams(const ReverbUserParams& params) noexcept;
    void setPresetParams(bool enabled,
                         float volumePercent,
                         float distancePercent,
                         float spreadPercent,
                         int algorithmId,
                         float depthPercent,
                         float diffusionPercent) noexcept;
    void updateUserControls(bool enabled,
                            float volumePercent,
                            float distancePercent,
                            float spreadPercent) noexcept;
    void setAlgorithm(int algorithmId) noexcept;
    void setAlgorithm(ReverbAlgorithm algorithm) noexcept;
    [[nodiscard]] int getAlgorithmId() const noexcept;

    void setMechanismEnabled(bool enabled) noexcept;
    void setVolumePercent(float volumePercent) noexcept;
    void setDistancePercent(float distancePercent) noexcept;
    void setSpreadPercent(float spreadPercent) noexcept;

    void setDecayTimeSeconds(float seconds) noexcept;
    void setPreDelayMs(float milliseconds) noexcept;
    void setDiffusionPercent(float percent) noexcept;
    void setDepthPercent(float percent) noexcept;
    void setSizePercent(float percent) noexcept;
    void setDampingPercent(float percent) noexcept;
    void setStereoWidthPercent(float percent) noexcept;
    void setModulationDepthPercent(float percent) noexcept;
    void setModulationRateHz(float hz) noexcept;
    void setWetDryMixPercent(float percent) noexcept;

    [[nodiscard]] ReverbUserParams getUserParams() const noexcept;
    [[nodiscard]] ReverbInternalParams getInternalParams() const noexcept;

    // Interleaved float audio in -1..1; supports channels == 1 (mono) or 2 (stereo).
    void process(float* data, int frames, int channels) noexcept;
    void processBlock(float* interleavedStereo, std::size_t frameCount) noexcept;
    void processStereo(const float* inLeft,
                       const float* inRight,
                       float* outLeft,
                       float* outRight,
                       std::size_t frameCount) noexcept;

private:
    struct Comb {
        std::vector<float> buf;
        std::size_t pos = 0;
        float store = 0.0f;

        void init(int n) noexcept {
            buf.assign(static_cast<std::size_t>(std::max(n, 1)), 0.0f);
            pos = 0;
            store = 0.0f;
        }

        void clear() noexcept {
            std::fill(buf.begin(), buf.end(), 0.0f);
            pos = 0;
            store = 0.0f;
        }

        inline float run(float in, float fb, float damp) noexcept {
            const float out = buf[pos];
            const float nextStore = out * (1.0f - damp) + store * damp;
            store = (std::fabs(nextStore) < 1e-15f) ? 0.0f : nextStore;
            float nextBuf = in + store * fb;
            if (!std::isfinite(nextBuf)) {
                nextBuf = 0.0f;
            } else if (nextBuf > 6.0f) {
                const float ex = nextBuf - 6.0f;
                nextBuf = 6.0f + 5.5f * (ex / (5.5f + ex));
            } else if (nextBuf < -6.0f) {
                const float ex = -nextBuf - 6.0f;
                nextBuf = -(6.0f + 5.5f * (ex / (5.5f + ex)));
            }
            buf[pos] = (std::fabs(nextBuf) < 1e-15f) ? 0.0f : nextBuf;
            if (++pos >= buf.size()) {
                pos = 0;
            }
            return out;
        }
    };

    struct AllPass {
        std::vector<float> buf;
        std::size_t pos = 0;

        void init(int n) noexcept {
            buf.assign(static_cast<std::size_t>(std::max(n, 1)), 0.0f);
            pos = 0;
        }

        void clear() noexcept {
            std::fill(buf.begin(), buf.end(), 0.0f);
            pos = 0;
        }

        inline float run(float in) noexcept {
            const float b = buf[pos];
            const float nextBuf = in + b * 0.5f;
            buf[pos] = (std::fabs(nextBuf) < 1e-15f) ? 0.0f : nextBuf;
            if (++pos >= buf.size()) {
                pos = 0;
            }
            return b - in;
        }
    };

    struct BandPass {
        float z1 = 0.0f;
        float z2 = 0.0f;

        void clear() noexcept {
            z1 = 0.0f;
            z2 = 0.0f;
        }

        inline float run(float x, float b0, float a1, float a2) noexcept {
            const float y = b0 * x + z1;
            const float nz1 = z2 - a1 * y;
            const float nz2 = -b0 * x - a2 * y;
            z1 = (std::fabs(nz1) < 1e-15f) ? 0.0f : nz1;
            z2 = (std::fabs(nz2) < 1e-15f) ? 0.0f : nz2;
            return y;
        }
    };

    struct ControlSnapshot {
        ReverbUserParams user{};
        ReverbInternalParams internal{};
        float depthPercentRaw = -1.0f;
        float diffusionPercentRaw = -1.0f;
        float overridePreDelayMs = -1.0f;
        float overrideModDepthPct = -1.0f;
        float overrideModRateHz = -1.0f;
    };

    void setBandPass() noexcept;
    void resetDelayStates() noexcept;
    void resetInternal() noexcept;
    void publishControlSnapshotLocked() noexcept;
    bool readControlSnapshot(ControlSnapshot& out, uint32_t& outSeq) const noexcept;
    void applyPendingParams() noexcept;

    bool prepared_ = false;
    double sampleRate_ = 48000.0;
    float fs_ = 48000.0f;
    float smooth_ = 0.0f;
    float qRampDenom_ = 0.03f * 48000.0f;
    float bpSinW_ = 0.0f;
    float bpCosW_ = 1.0f;
    float b0_ = 0.0f;
    float a1_ = 0.0f;
    float a2_ = 0.0f;
    float sendHpB01_ = 1.0f, sendHpB11_ = 0.0f, sendHpB21_ = 0.0f, sendHpA11_ = 0.0f, sendHpA21_ = 0.0f;
    float sendHpB02_ = 1.0f, sendHpB12_ = 0.0f, sendHpB22_ = 0.0f, sendHpA12_ = 0.0f, sendHpA22_ = 0.0f;
    float sendHp1Z1_ = 0.0f, sendHp1Z2_ = 0.0f, sendHp2Z1_ = 0.0f, sendHp2Z2_ = 0.0f;

    // Control-thread writer serialization (never touched by audio thread).
    mutable std::atomic_flag writerLock_ = ATOMIC_FLAG_INIT;
    ReverbUserParams userParams_{};
    ReverbInternalParams internalParams_{};
    float depthPercentRaw_ = -1.0f;
    float diffusionPercentRaw_ = -1.0f;
    float overridePreDelayMs_ = -1.0f;
    float overrideModDepthPct_ = -1.0f;
    float overrideModRateHz_ = -1.0f;

    // Lock-free seqlock snapshot read by the audio thread.
    mutable std::atomic<uint32_t> controlSeq_{0};
    ControlSnapshot publishedSnapshot_{};
    ControlSnapshot audioSnapshot_{};
    uint32_t lastAppliedSeq_ = 0;
    std::atomic<bool> pendingReset_{false};

    std::array<Comb, ReverbSpec::kCombCount> combL_{};
    std::array<Comb, ReverbSpec::kCombCount> combR_{};
    std::array<AllPass, ReverbSpec::kAllPassCount> apL_{};
    std::array<AllPass, ReverbSpec::kAllPassCount> apR_{};
    BandPass bpL_{};
    BandPass bpR_{};

    float targetEnabledMix_ = 1.0f;
    float targetWet_ = 0.594f;
    float targetRoom_ = 0.84f;
    float targetQ_ = 0.2515f;

    float enabledMix_ = 1.0f;
    float wet_ = 0.594f;
    float room_ = 0.84f;
    float q_ = 0.2515f;
    bool wasActive_ = false;
};

} // namespace playfi::dsp
