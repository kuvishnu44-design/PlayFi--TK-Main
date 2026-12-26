#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cmath>
#include <cstring>

namespace playfi::dsp {

/**
 * Exact original PlayFi-7 reverb algorithms restored from vis112/PlayFi-7.
 */
enum class ReverbAlgorithm : int {
    IntimateStudio = 0,   // StudioChamber: Room 36%, Decay 0.85 s, Damping 50%
    AcousticWood = 1,     // AcousticWood: Room 54%, Decay 1.40 s, Damping 54%
    ConcertStage = 2,     // ConcertSanctuary: Room 72%, Decay 2.10 s, Damping 40%
    CathedralAir = 3,     // CathedralAir: Room 88%, Decay 3.10 s, Damping 28%
    CinematicHorizon = 4, // CinematicHorizon: Room 92%, Decay 3.85 s, Damping 32%
    VelvetBloom = 5       // VelvetBloom: Room 76%, Decay 2.75 s, Damping 34%
};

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

    static constexpr float kSizeMinPct = 0.0f;
    static constexpr float kSizeMaxPct = 100.0f;
    static constexpr float kSizeDefaultPct = 72.0f;

    static constexpr float kDampingMinPct = 0.0f;
    static constexpr float kDampingMaxPct = 100.0f;
    static constexpr float kDampingDefaultPct = 40.0f;

    static constexpr float kStereoWidthMinPct = 0.0f;
    static constexpr float kStereoWidthMaxPct = 200.0f;
    static constexpr float kStereoWidthDefaultPct = 130.0f;

    static constexpr float kModDepthMinPct = 0.0f;
    static constexpr float kModDepthMaxPct = 100.0f;
    static constexpr float kModDepthDefaultPct = 40.0f;

    static constexpr float kModRateMinHz = 0.1f;
    static constexpr float kModRateMaxHz = 2.0f;
    static constexpr float kModRateDefaultHz = 0.67f;

    static constexpr std::size_t kFdnOrder = 8;
    static constexpr std::size_t kFdnCapacity = 4096;
    static constexpr std::size_t kFdnMask = kFdnCapacity - 1;
    static constexpr std::size_t kNumInputDiffusers = 4;
    static constexpr std::size_t kNumEarlyDiffusers = 2;
    static constexpr std::size_t kNumBloomDiffusers = 2;
    static constexpr std::size_t kDiffuserCapacity = 512;
    static constexpr std::size_t kEarlyDiffuserCapacity = 256;
    static constexpr std::size_t kTankDiffuserCapacity = 512;
    static constexpr std::size_t kEarlyCapacity = 8192;
    static constexpr std::size_t kEarlyMask = kEarlyCapacity - 1;
    static constexpr std::size_t kNumEarlyTaps = 8;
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
    float sizePercent = ReverbSpec::kSizeDefaultPct;
    float dampingPercent = ReverbSpec::kDampingDefaultPct;
    float stereoWidthPercent = ReverbSpec::kStereoWidthDefaultPct;
    float modulationDepthPercent = ReverbSpec::kModDepthDefaultPct;
    float modulationRateHz = ReverbSpec::kModRateDefaultHz;
    float wetDryMixPercent = ReverbSpec::kVolumeDefault;
};

/**
 * Exact C++17 restoration of the original PlayFi-7 8-channel modulated FDN reverb
 * (`vis112/PlayFi-7`: AudiaDSP/include/Reverb.h & AudiaDSP/src/Reverb.cpp).
 */
class PlayFiReverbDsp {
public:
    PlayFiReverbDsp() noexcept;
    explicit PlayFiReverbDsp(double sampleRate) noexcept;
    ~PlayFiReverbDsp() = default;

    PlayFiReverbDsp(const PlayFiReverbDsp&) = delete;
    PlayFiReverbDsp& operator=(const PlayFiReverbDsp&) = delete;
    PlayFiReverbDsp(PlayFiReverbDsp&&) noexcept = default;
    PlayFiReverbDsp& operator=(PlayFiReverbDsp&&) noexcept = default;

    void prepare(double sampleRate) noexcept;
    void reset() noexcept;
    void cleanup() noexcept;

    [[nodiscard]] bool isPrepared() const noexcept { return prepared_; }
    [[nodiscard]] double sampleRate() const noexcept { return sampleRate_; }

    void setUserParams(const ReverbUserParams& params) noexcept;
    void setAlgorithm(int algorithmId) noexcept;
    void setAlgorithm(ReverbAlgorithm algorithm) noexcept;
    [[nodiscard]] int getAlgorithmId() const noexcept { return userParams_.algorithmId; }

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
    template <std::size_t Capacity>
    struct AllPassDiffuser {
        std::array<float, Capacity> buffer{};
        std::size_t delaySamples = 64;
        std::size_t index = 0;

        void clear() noexcept {
            buffer.fill(0.0f);
            index = 0;
        }

        void setDelay(std::size_t newDelay) noexcept {
            delaySamples = (newDelay < 4) ? 4 : ((newDelay >= Capacity - 2) ? (Capacity - 2) : newDelay);
            if (index >= delaySamples) {
                index = 0;
            }
        }

        float process(float input, float coeff) noexcept;
    };

    struct WetSendHighPass {
        double b0 = 1.0;
        double b1 = 0.0;
        double b2 = 0.0;
        double a1 = 0.0;
        double a2 = 0.0;
        std::array<double, 2> z1{};
        std::array<double, 2> z2{};

        void configure(double sampleRate, float freqHz, float q) noexcept;
        void reset() noexcept;
        float processSample(float input, int channel) noexcept;
    };

    struct BandPassTap {
        double b0 = 0.0;
        double b2 = 0.0;
        double a1 = 0.0;
        double a2 = 0.0;
        std::array<double, 2> z1{};
        std::array<double, 2> z2{};

        void configure(double sampleRate, float centerHz, float q) noexcept;
        void reset() noexcept;
        float processSample(float input, int channel) noexcept;
    };

    void updateAlgorithmGeometry() noexcept;
    void computeFdnFeedbacks() noexcept;
    void resetDelayStates() noexcept;
    void renormLfoOscillators() noexcept;
    void applyPendingParams() noexcept;
    float readEarlyLinear(const std::array<float, ReverbSpec::kEarlyCapacity>& buffer, float delaySamples) const noexcept;
    void processSingleFrame(float dryL, float dryR, float& outL, float& outR) noexcept;

    bool prepared_ = false;
    double sampleRate_ = 48000.0;
    float fs_ = 48000.0f;
    float smoothCoeff_ = 0.001f;
    float preDelaySmoothCoeff_ = 0.0005f;
    float swapRampStep_ = 0.002f;
    float tankDampAlpha_ = 0.6f;

    ReverbUserParams userParams_{};
    ReverbInternalParams internalParams_{};
    float depthPercentRaw_ = -1.0f;
    float diffusionPercentRaw_ = -1.0f;
    float overridePreDelayMs_ = -1.0f;
    bool paramsDirty_ = true;

    int activeAlgorithm_ = ReverbSpec::kAlgorithmDefault;
    int pendingAlgorithm_ = ReverbSpec::kAlgorithmDefault;
    float roomSize_ = 0.72f;
    float pendingRoomSize_ = 0.72f;
    float decaySeconds_ = 2.10f;
    bool wasActive_ = false;
    bool pendingGeometrySwap_ = false;
    float geometrySwapGain_ = 1.0f;
    std::size_t lfoRenormCounter_ = 0;

    WetSendHighPass inputHpf_{};
    BandPassTap vocalPresenceTap_{};
    std::array<float, 2> inputLpState_{};

    std::array<float, ReverbSpec::kEarlyCapacity> earlyBufferL_{};
    std::array<float, ReverbSpec::kEarlyCapacity> earlyBufferR_{};
    std::size_t earlyWriteIdx_ = 0;

    std::array<AllPassDiffuser<ReverbSpec::kEarlyDiffuserCapacity>, ReverbSpec::kNumEarlyDiffusers> earlyDiffusersL_{};
    std::array<AllPassDiffuser<ReverbSpec::kEarlyDiffuserCapacity>, ReverbSpec::kNumEarlyDiffusers> earlyDiffusersR_{};
    std::array<AllPassDiffuser<ReverbSpec::kDiffuserCapacity>, ReverbSpec::kNumInputDiffusers> inputDiffusersL_{};
    std::array<AllPassDiffuser<ReverbSpec::kDiffuserCapacity>, ReverbSpec::kNumInputDiffusers> inputDiffusersR_{};
    std::array<AllPassDiffuser<ReverbSpec::kDiffuserCapacity>, ReverbSpec::kNumBloomDiffusers> bloomDiffusersL_{};
    std::array<AllPassDiffuser<ReverbSpec::kDiffuserCapacity>, ReverbSpec::kNumBloomDiffusers> bloomDiffusersR_{};
    std::array<AllPassDiffuser<ReverbSpec::kTankDiffuserCapacity>, ReverbSpec::kFdnOrder> tankDiffusers_{};

    float bloomStateL_ = 0.0f;
    float bloomStateR_ = 0.0f;

    std::array<std::array<float, ReverbSpec::kFdnCapacity>, ReverbSpec::kFdnOrder> fdnLines_{};
    std::array<std::size_t, ReverbSpec::kFdnOrder> fdnWriteIdx_{};
    std::array<float, ReverbSpec::kFdnOrder> fdnDampState_{};
    std::array<float, ReverbSpec::kFdnOrder> fdnDcStateX_{};
    std::array<float, ReverbSpec::kFdnOrder> fdnDcStateY_{};

    std::array<float, ReverbSpec::kFdnOrder> fdnLfoCos_{};
    std::array<float, ReverbSpec::kFdnOrder> fdnLfoSin_{};
    std::array<float, ReverbSpec::kFdnOrder> fdnLfoStepCos_{};
    std::array<float, ReverbSpec::kFdnOrder> fdnLfoStepSin_{};

    // Targets
    float targetEnabledMix_ = 0.0f;
    float targetWet_ = 0.30f;
    float targetDry_ = 1.0f;
    float targetSpread_ = 0.65f;
    float targetDamping_ = 0.352f;
    float targetDistance_ = 0.50f;
    float targetDepth_ = 0.64f;
    float targetDiffusion_ = 0.80f;
    float targetPreDelaySamples_ = 1000.0f;
    float targetHfDampScale_ = 0.92f;
    float targetInputDiffCoeff_ = 0.61f;
    float targetTankDiffCoeff_ = 0.46f;
    float targetEarlyDiffCoeff_ = 0.48f;
    float targetGivensAngle_ = 0.30f;
    float targetBloomMix_ = 0.24f;
    float targetEarlyLevel_ = 0.52f;
    float targetLateLevel_ = 0.78f;
    float targetCrossInject_ = 0.20f;
    float targetFdnModDepth_ = 4.4f;
    float targetTankDrive_ = 0.45f;

    std::array<float, ReverbSpec::kNumEarlyTaps> targetEarlyTapsL_{};
    std::array<float, ReverbSpec::kNumEarlyTaps> targetEarlyTapsR_{};
    std::array<float, ReverbSpec::kNumEarlyTaps> targetEarlyGains_{};
    std::array<float, ReverbSpec::kFdnOrder> targetFdnLengths_{};
    std::array<float, ReverbSpec::kFdnOrder> targetFdnFeedback_{};

    // Smoothed currents
    float currentEnabledMix_ = 0.0f;
    float currentWet_ = 0.30f;
    float currentDry_ = 1.0f;
    float currentSpread_ = 0.65f;
    float currentDamping_ = 0.352f;
    float currentDistance_ = 0.50f;
    float currentDepth_ = 0.64f;
    float currentDiffusion_ = 0.80f;
    float currentPreDelaySamples_ = 1000.0f;
    float currentHfDampScale_ = 0.92f;
    float currentInputDiffCoeff_ = 0.61f;
    float currentTankDiffCoeff_ = 0.46f;
    float currentEarlyDiffCoeff_ = 0.48f;
    float currentGivensAngle_ = 0.30f;
    float cachedGivensAngle_ = 0.30f;
    float cachedGivensCos_ = 0.9553365f;
    float cachedGivensSin_ = 0.2955202f;
    float currentBloomMix_ = 0.24f;
    float currentEarlyLevel_ = 0.52f;
    float currentLateLevel_ = 0.78f;
    float currentCrossInject_ = 0.20f;
    float currentFdnModDepth_ = 4.4f;
    float currentTankDrive_ = 0.45f;

    std::array<float, ReverbSpec::kNumEarlyTaps> currentEarlyTapsL_{};
    std::array<float, ReverbSpec::kNumEarlyTaps> currentEarlyTapsR_{};
    std::array<float, ReverbSpec::kNumEarlyTaps> currentEarlyGains_{};
    std::array<float, ReverbSpec::kFdnOrder> currentFdnLengths_{};
    std::array<float, ReverbSpec::kFdnOrder> currentFdnFeedback_{};
};

} // namespace playfi::dsp
