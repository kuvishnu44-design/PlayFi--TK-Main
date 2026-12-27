#include "PlayFiReverbDsp.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace playfi::dsp {

namespace {

constexpr float kTwoPi = 6.28318530717958647692f;
constexpr double kTwoPiD = 6.28318530717958647692;
constexpr float kInvSqrt2 = 0.70710678118654752440f;
constexpr float kDenormalThreshold = 1.0e-20f;
constexpr double kDenormalThresholdD = 1.0e-24;

constexpr float kFdnNorm = 0.35355339f; // 1 / sqrt(8)
constexpr float kMaxSafeFeedback = 0.962f;
constexpr float kEarlyNormScale = 0.56f;
constexpr float kReverbSendHpfHz = 220.0f;
constexpr float kVocalPocketHz = 2050.0f;
constexpr float kVocalPocketQ = 1.05f;
constexpr float kTankDampFilterHz = 3600.0f;
constexpr float kDcBlockCoeff = 0.995f;
constexpr float kDcBlockNorm = 0.5f * (1.0f + kDcBlockCoeff);

constexpr std::array<float, 8> kWalshFlatSigns = {
    1.0f, 1.0f, 1.0f, -1.0f,
    1.0f, 1.0f, -1.0f, 1.0f
};

constexpr std::array<float, 4> kInputDiffuserLengthsL48k = {89.0f, 137.0f, 211.0f, 317.0f};
constexpr std::array<float, 4> kInputDiffuserLengthsR48k = {97.0f, 149.0f, 227.0f, 331.0f};
constexpr std::array<float, 4> kInputDiffuserWeights = {1.05f, 1.00f, 0.94f, 0.86f};

constexpr std::array<float, 2> kEarlyDiffuserLengthsL48k = {37.0f, 83.0f};
constexpr std::array<float, 2> kEarlyDiffuserLengthsR48k = {43.0f, 97.0f};

constexpr std::array<float, 2> kBloomDiffuserLengthsL48k = {263.0f, 397.0f};
constexpr std::array<float, 2> kBloomDiffuserLengthsR48k = {281.0f, 419.0f};

constexpr std::array<float, 8> kTankDiffuserLengths48k = {
    59.0f, 79.0f, 101.0f, 127.0f, 151.0f, 181.0f, 211.0f, 241.0f
};

constexpr std::array<float, 8> kLfoRatesHz = {
    0.31f, 0.41f, 0.53f, 0.67f, 0.79f, 0.94f, 1.09f, 1.27f
};

struct AlgorithmProfile {
    float roomSizePercent;
    float decaySeconds;
    float dampingPercent;
    float defaultSpreadPercent;
    float defaultDistancePercent;
    std::array<float, 8> fdnLengths48k;
    std::array<float, 8> earlyTimesMsL;
    std::array<float, 8> earlyTimesMsR;
    std::array<float, 8> earlyGains;
    float preDelayBaseMs;
    float preDelaySpanMs;
    float inputDiffCoeff;
    float tankDiffCoeff;
    float earlyDiffCoeff;
    float givensAngle;
    float hfDampScale;
    float modDepthBase;
    float bloomMix;
    float earlyLevel;
    float lateLevel;
    float crossInject;
    float defaultDepth;
    float defaultDiffusion;
};

constexpr std::array<AlgorithmProfile, 6> kAlgorithmProfiles = {{
    // 0: Intimate Studio - Room 36%, Decay 0.85 s, Damping 50%, Spread 76%, Distance 20%, Depth 38%, Diffusion 66%
    {
        36.0f, 0.85f, 50.0f, 76.0f, 20.0f,
        {673.0f, 797.0f, 929.0f, 1061.0f, 1201.0f, 1361.0f, 1511.0f, 1699.0f},
        {4.7f, 8.1f, 11.9f, 15.8f, 19.7f, 23.9f, 28.1f, 32.7f},
        {5.3f, 9.1f, 13.1f, 17.2f, 21.1f, 25.4f, 29.7f, 34.9f},
        {0.34f, -0.28f, 0.24f, -0.21f, 0.18f, -0.15f, 0.12f, -0.09f},
        5.5f, 18.0f, 0.54f, 0.36f, 0.40f, 0.18f, 1.00f, 1.8f, 0.08f, 0.64f, 0.60f, 0.12f, 0.38f, 0.66f
    },
    // 1: Acoustic Wood - Room 54%, Decay 1.40 s, Damping 54%, Spread 86%, Distance 34%, Depth 50%, Diffusion 74%
    {
        54.0f, 1.40f, 54.0f, 86.0f, 34.0f,
        {821.0f, 967.0f, 1123.0f, 1297.0f, 1471.0f, 1663.0f, 1861.0f, 2179.0f},
        {5.9f, 10.3f, 15.1f, 20.1f, 25.1f, 30.2f, 35.4f, 42.1f},
        {6.7f, 11.5f, 16.3f, 21.6f, 26.8f, 31.9f, 37.3f, 44.5f},
        {0.32f, -0.27f, 0.23f, -0.20f, 0.17f, -0.14f, 0.11f, -0.08f},
        7.0f, 24.0f, 0.58f, 0.42f, 0.44f, 0.26f, 1.12f, 3.2f, 0.16f, 0.58f, 0.70f, 0.16f, 0.50f, 0.74f
    },
    // 2: Concert Stage - Room 72%, Decay 2.10 s, Damping 40%, Spread 94%, Distance 48%, Depth 64%, Diffusion 80%
    {
        72.0f, 2.10f, 40.0f, 94.0f, 48.0f,
        {1031.0f, 1217.0f, 1409.0f, 1627.0f, 1867.0f, 2111.0f, 2357.0f, 2741.0f},
        {7.1f, 12.9f, 19.3f, 26.0f, 32.8f, 39.4f, 46.1f, 55.1f},
        {8.3f, 14.4f, 21.0f, 27.8f, 34.6f, 41.5f, 48.3f, 57.7f},
        {0.30f, -0.26f, 0.22f, -0.19f, 0.17f, -0.14f, 0.12f, -0.09f},
        9.0f, 30.0f, 0.61f, 0.46f, 0.48f, 0.30f, 0.92f, 4.4f, 0.24f, 0.52f, 0.78f, 0.20f, 0.64f, 0.80f
    },
    // 3: Cathedral Air - Room 88%, Decay 3.10 s, Damping 28%, Spread 98%, Distance 68%, Depth 76%, Diffusion 86%
    {
        88.0f, 3.10f, 28.0f, 98.0f, 68.0f,
        {1279.0f, 1511.0f, 1777.0f, 2039.0f, 2293.0f, 2557.0f, 2833.0f, 3251.0f},
        {9.1f, 16.3f, 24.1f, 31.8f, 39.7f, 47.9f, 55.7f, 66.3f},
        {10.3f, 18.0f, 26.0f, 34.1f, 42.3f, 50.4f, 58.3f, 69.5f},
        {0.25f, -0.23f, 0.20f, -0.18f, 0.16f, -0.14f, 0.11f, -0.09f},
        12.0f, 36.0f, 0.64f, 0.50f, 0.52f, 0.34f, 0.72f, 5.6f, 0.38f, 0.42f, 0.86f, 0.26f, 0.76f, 0.86f
    },
    // 4: Cinematic Horizon - Room 92%, Decay 3.85 s, Damping 32%, Spread 100%, Distance 76%, Depth 84%, Diffusion 90%
    {
        92.0f, 3.85f, 32.0f, 100.0f, 76.0f,
        {1151.0f, 1409.0f, 1693.0f, 1951.0f, 2221.0f, 2503.0f, 2791.0f, 3229.0f},
        {7.9f, 14.3f, 21.5f, 28.7f, 36.1f, 43.4f, 50.8f, 60.1f},
        {9.1f, 15.8f, 23.2f, 30.5f, 37.9f, 45.3f, 52.6f, 62.5f},
        {0.20f, -0.19f, 0.18f, -0.17f, 0.15f, -0.14f, 0.12f, -0.10f},
        14.0f, 38.0f, 0.65f, 0.52f, 0.55f, 0.40f, 0.78f, 6.8f, 0.58f, 0.34f, 0.92f, 0.32f, 0.84f, 0.90f
    },
    // 5: Velvet Bloom - Room 76%, Decay 2.75 s, Damping 34%, Spread 100%, Distance 58%, Depth 90%, Diffusion 94%
    {
        76.0f, 2.75f, 34.0f, 100.0f, 58.0f,
        {977.0f, 1213.0f, 1453.0f, 1721.0f, 1999.0f, 2287.0f, 2593.0f, 3089.0f},
        {6.7f, 12.1f, 18.5f, 25.2f, 32.3f, 39.5f, 46.9f, 57.1f},
        {7.7f, 13.3f, 20.0f, 26.9f, 34.1f, 41.4f, 49.0f, 59.3f},
        {0.15f, -0.15f, 0.15f, -0.15f, 0.14f, -0.13f, 0.12f, -0.10f},
        10.0f, 32.0f, 0.68f, 0.54f, 0.58f, 0.44f, 0.80f, 8.2f, 0.78f, 0.24f, 0.96f, 0.38f, 0.90f, 0.94f
    }
}};

inline float clampf(float v, float lo, float hi) noexcept {
    return std::max(lo, std::min(hi, v));
}

inline double clampd(double v, double lo, double hi) noexcept {
    return std::max(lo, std::min(hi, v));
}

inline std::size_t clampAlgorithmIndex(int algorithmId) noexcept {
    return static_cast<std::size_t>(std::clamp(algorithmId, 0, static_cast<int>(kAlgorithmProfiles.size()) - 1));
}

inline float flushDenormal(float value) noexcept {
    return (std::fabs(value) < kDenormalThreshold) ? 0.0f : value;
}

inline double flushDenormalD(double value) noexcept {
    return (std::fabs(value) < kDenormalThresholdD) ? 0.0 : value;
}

inline bool isFiniteFast(float value) noexcept {
    uint32_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    return (bits & 0x7F800000u) != 0x7F800000u;
}

inline bool isFiniteFastD(double value) noexcept {
    uint64_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    return (bits & 0x7FF0000000000000ULL) != 0x7FF0000000000000ULL;
}

inline float sanitizeSample(float value) noexcept {
    return isFiniteFast(value) ? flushDenormal(value) : 0.0f;
}

inline float fastSoftBound(float x, float knee, float ceiling) noexcept {
    const float absVal = std::fabs(x);
    if (absVal <= knee) {
        return x;
    }
    const float sign = (x >= 0.0f) ? 1.0f : -1.0f;
    const float span = std::max(ceiling - knee, 0.05f);
    const float excess = absVal - knee;
    return sign * (knee + span * (excess / (span + excess)));
}

inline float computeSmoothingCoeff(double sampleRate, float timeMs) noexcept {
    const float safeRate = static_cast<float>(std::max(sampleRate, 1.0));
    const float safeMs = std::max(timeMs, 0.1f);
    const float samples = (safeMs * 0.001f) * safeRate;
    return 1.0f - std::exp(-1.0f / samples);
}

} // namespace

template <std::size_t Capacity>
float PlayFiReverbDsp::AllPassDiffuser<Capacity>::process(float input, float coeff) noexcept {
    const float delayed = buffer[index];
    const float vn = flushDenormal(input + delayed * coeff);
    buffer[index] = vn;
    index = (index + 1 >= delaySamples) ? 0 : (index + 1);
    return flushDenormal(delayed - vn * coeff);
}

void PlayFiReverbDsp::WetSendHighPass::configure(double sampleRate, float freqHz, float q) noexcept {
    const double fs = std::max(8000.0, sampleRate);
    const double w0 = kTwoPiD * clampd(freqHz, 20.0, 0.45 * fs) / fs;
    const double cosW0 = std::cos(w0);
    const double alpha = std::sin(w0) / (2.0 * clampd(q, 0.1, 24.0));
    const double onePlusCos = 1.0 + cosW0;
    const double a0 = 1.0 + alpha;
    if (std::fabs(a0) < 1.0e-15 || !isFiniteFastD(a0)) {
        b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0;
        return;
    }
    const double invA0 = 1.0 / a0;
    b0 = (onePlusCos * 0.5) * invA0;
    b1 = (-onePlusCos) * invA0;
    b2 = (onePlusCos * 0.5) * invA0;
    a1 = (-2.0 * cosW0) * invA0;
    a2 = (1.0 - alpha) * invA0;
}

void PlayFiReverbDsp::WetSendHighPass::reset() noexcept {
    z1.fill(0.0);
    z2.fill(0.0);
}

float PlayFiReverbDsp::WetSendHighPass::processSample(float input, int channel) noexcept {
    if (channel < 0 || channel >= 2) return sanitizeSample(input);
    const double x = static_cast<double>(sanitizeSample(input));
    const double y = b0 * x + z1[channel];
    z1[channel] = flushDenormalD(b1 * x - a1 * y + z2[channel]);
    z2[channel] = flushDenormalD(b2 * x - a2 * y);
    if (!isFiniteFastD(y)) {
        z1[channel] = 0.0;
        z2[channel] = 0.0;
        return static_cast<float>(x);
    }
    return flushDenormal(static_cast<float>(y));
}

void PlayFiReverbDsp::BandPassTap::configure(double sampleRate, float centerHz, float q) noexcept {
    const double fs = std::max(8000.0, sampleRate);
    const double w0 = kTwoPiD * clampd(centerHz, 40.0, 0.45 * fs) / fs;
    const double alpha = std::sin(w0) / (2.0 * clampd(q, 0.2, 8.0));
    const double cosW0 = std::cos(w0);
    const double invA0 = 1.0 / (1.0 + alpha);
    b0 = alpha * invA0;
    b2 = -alpha * invA0;
    a1 = (-2.0 * cosW0) * invA0;
    a2 = (1.0 - alpha) * invA0;
}

void PlayFiReverbDsp::BandPassTap::reset() noexcept {
    z1.fill(0.0);
    z2.fill(0.0);
}

float PlayFiReverbDsp::BandPassTap::processSample(float input, int channel) noexcept {
    if (channel < 0 || channel >= 2) return 0.0f;
    const double x = static_cast<double>(sanitizeSample(input));
    const double y = b0 * x + z1[channel];
    z1[channel] = flushDenormalD(-a1 * y + z2[channel]);
    z2[channel] = flushDenormalD(b2 * x - a2 * y);
    if (!isFiniteFastD(y)) {
        z1[channel] = 0.0;
        z2[channel] = 0.0;
        return 0.0f;
    }
    return flushDenormal(static_cast<float>(y));
}

PlayFiReverbDsp::PlayFiReverbDsp() noexcept {
    prepare(48000.0);
}

PlayFiReverbDsp::PlayFiReverbDsp(double sampleRate) noexcept {
    prepare(sampleRate);
}

void PlayFiReverbDsp::prepare(double sampleRate) noexcept {
    sampleRate_ = (std::isfinite(sampleRate) && sampleRate >= 8000.0) ? std::min(sampleRate, 48000.0) : 48000.0;
    fs_ = static_cast<float>(sampleRate_);
    const float rateScale = fs_ / 48000.0f;

    smoothCoeff_ = computeSmoothingCoeff(sampleRate_, 18.0f);
    preDelaySmoothCoeff_ = computeSmoothingCoeff(sampleRate_, 45.0f);
    tailCrossfadeTotalFrames_ = std::max<std::size_t>(64u, static_cast<std::size_t>(std::lround(0.065 * sampleRate_)));
    tankDampAlpha_ = std::exp(-kTwoPi * kTankDampFilterHz / fs_);
    srExp_ = 48000.0f / fs_;
    isNative48k_ = std::fabs(srExp_ - 1.0f) < 1.0e-4f;
    bloomLpKeep_ = isNative48k_ ? 0.72f : std::pow(0.72f, srExp_);
    bloomLpMix_ = 1.0f - bloomLpKeep_;
    cachedInputLpAlpha48k_ = -1.0f;
    cachedInputLpAlpha_ = 0.35f;

    inputHpf_.configure(sampleRate_, kReverbSendHpfHz, kInvSqrt2);
    vocalPresenceTap_.configure(sampleRate_, kVocalPocketHz, kVocalPocketQ);

    updateLfoStepRates(1.0f);

    for (std::size_t d = 0; d < ReverbSpec::kNumEarlyDiffusers; ++d) {
        earlyDiffusersL_[d].setDelay(static_cast<std::size_t>(std::lround(kEarlyDiffuserLengthsL48k[d] * rateScale)));
        earlyDiffusersR_[d].setDelay(static_cast<std::size_t>(std::lround(kEarlyDiffuserLengthsR48k[d] * rateScale)));
    }
    for (std::size_t d = 0; d < ReverbSpec::kNumInputDiffusers; ++d) {
        inputDiffusersL_[d].setDelay(static_cast<std::size_t>(std::lround(kInputDiffuserLengthsL48k[d] * rateScale)));
        inputDiffusersR_[d].setDelay(static_cast<std::size_t>(std::lround(kInputDiffuserLengthsR48k[d] * rateScale)));
    }
    for (std::size_t d = 0; d < ReverbSpec::kNumBloomDiffusers; ++d) {
        bloomDiffusersL_[d].setDelay(static_cast<std::size_t>(std::lround(kBloomDiffuserLengthsL48k[d] * rateScale)));
        bloomDiffusersR_[d].setDelay(static_cast<std::size_t>(std::lround(kBloomDiffuserLengthsR48k[d] * rateScale)));
    }
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        const auto len = static_cast<std::size_t>(std::lround(kTankDiffuserLengths48k[c] * rateScale));
        tankDiffusers_[c].setDelay(len);
        fadeTankDiffusers_[c].setDelay(len);
    }

    prepared_ = true;
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
    pendingReset_.store(false, std::memory_order_release);
    resetInternal();
}

void PlayFiReverbDsp::cleanup() noexcept {
    resetDelayStates();
    prepared_ = false;
}

void PlayFiReverbDsp::clearPrimaryTank() noexcept {
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        fdnLines_[c].fill(0.0f);
        tankDiffusers_[c].clear();
        fdnWriteIdx_[c] = 0;
        fdnDampState_[c] = 0.0f;
        fdnDcStateX_[c] = 0.0f;
        fdnDcStateY_[c] = 0.0f;
        const float phase = kTwoPi * (static_cast<float>(c) / static_cast<float>(ReverbSpec::kFdnOrder));
        fdnLfoCos_[c] = std::cos(phase);
        fdnLfoSin_[c] = std::sin(phase);
    }
}

void PlayFiReverbDsp::clearFadeTank() noexcept {
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        fadeFdnLines_[c].fill(0.0f);
        fadeTankDiffusers_[c].clear();
        fadeFdnWriteIdx_[c] = 0;
        fadeFdnDampState_[c] = 0.0f;
        fadeFdnDcStateX_[c] = 0.0f;
        fadeFdnDcStateY_[c] = 0.0f;
        fadeFdnLfoCos_[c] = 1.0f;
        fadeFdnLfoSin_[c] = 0.0f;
    }
    tailCrossfadeRemaining_ = 0;
}

void PlayFiReverbDsp::resetDelayStates() noexcept {
    inputHpf_.reset();
    vocalPresenceTap_.reset();
    inputLpState_.fill(0.0f);

    earlyBufferL_.fill(0.0f);
    earlyBufferR_.fill(0.0f);
    earlyWriteIdx_ = 0;

    for (auto& d : earlyDiffusersL_) d.clear();
    for (auto& d : earlyDiffusersR_) d.clear();
    for (auto& d : inputDiffusersL_) d.clear();
    for (auto& d : inputDiffusersR_) d.clear();
    for (auto& d : bloomDiffusersL_) d.clear();
    for (auto& d : bloomDiffusersR_) d.clear();
    bloomStateL_ = 0.0f;
    bloomStateR_ = 0.0f;

    clearPrimaryTank();
    clearFadeTank();
    lfoRenormCounter_ = 0;
}

void PlayFiReverbDsp::startTailCrossfade(const ControlSnapshot& snap, int newAlgorithm, float newRoomSize) noexcept {
    fadeFdnLengths_ = currentFdnLengths_;
    fadeFdnFeedback_ = currentFdnFeedback_;
    fadeTankDiffCoeff_ = currentTankDiffCoeff_;
    fadeBaseDampMix_ = currentDamping_ * currentHfDampScale_;
    fadeGivensCos_ = cachedGivensCos_;
    fadeGivensSin_ = cachedGivensSin_;
    fadeFdnModDepth_ = currentFdnModDepth_;
    const float depthLateScale = 0.56f + 0.74f * currentDepth_;
    fadeDepthGain_ = 0.76f + 0.44f * currentDepth_;
    fadeLateWeight_ = currentLateLevel_ * (0.68f + 0.62f * currentDistance_) * depthLateScale;
    fadeSpreadFactor_ = 1.28f * currentSpread_;
    fadeWet_ = currentWet_;
    fadeEnabledMix_ = currentEnabledMix_;

    std::swap(tankDiffusers_, fadeTankDiffusers_);
    std::swap(fdnLines_, fadeFdnLines_);
    std::swap(fdnWriteIdx_, fadeFdnWriteIdx_);
    std::swap(fdnDampState_, fadeFdnDampState_);
    std::swap(fdnDcStateX_, fadeFdnDcStateX_);
    std::swap(fdnDcStateY_, fadeFdnDcStateY_);
    std::swap(fdnLfoCos_, fadeFdnLfoCos_);
    std::swap(fdnLfoSin_, fadeFdnLfoSin_);

    clearPrimaryTank();
    activeAlgorithm_ = newAlgorithm;
    roomSize_ = newRoomSize;
    updateAlgorithmGeometry(snap);
    computeFdnFeedbacks();
    currentPreDelaySamples_ = targetPreDelaySamples_;
    currentEarlyTapsL_ = targetEarlyTapsL_;
    currentEarlyTapsR_ = targetEarlyTapsR_;
    currentEarlyGains_ = targetEarlyGains_;
    currentFdnLengths_ = targetFdnLengths_;
    currentFdnFeedback_ = targetFdnFeedback_;
    tailCrossfadeRemaining_ = tailCrossfadeTotalFrames_;
}

void PlayFiReverbDsp::renormLfoOscillators() noexcept {
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        const float n2 = fdnLfoCos_[c] * fdnLfoCos_[c] + fdnLfoSin_[c] * fdnLfoSin_[c];
        if (n2 > 1.0e-6f && isFiniteFast(n2)) {
            const float inv = 1.0f / std::sqrt(n2);
            fdnLfoCos_[c] *= inv;
            fdnLfoSin_[c] *= inv;
        } else {
            fdnLfoCos_[c] = 1.0f;
            fdnLfoSin_[c] = 0.0f;
        }
    }
    if (tailCrossfadeRemaining_ > 0) {
        for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
            const float n2 = fadeFdnLfoCos_[c] * fadeFdnLfoCos_[c] + fadeFdnLfoSin_[c] * fadeFdnLfoSin_[c];
            if (n2 > 1.0e-6f && isFiniteFast(n2)) {
                const float inv = 1.0f / std::sqrt(n2);
                fadeFdnLfoCos_[c] *= inv;
                fadeFdnLfoSin_[c] *= inv;
            } else {
                fadeFdnLfoCos_[c] = 1.0f;
                fadeFdnLfoSin_[c] = 0.0f;
            }
        }
    }
}

void PlayFiReverbDsp::updateLfoStepRates(float rateScale) noexcept {
    activeModRateScale_ = rateScale;
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        const float inc = kTwoPi * (kLfoRatesHz[c] * rateScale) / fs_;
        fdnLfoStepCos_[c] = std::cos(inc);
        fdnLfoStepSin_[c] = std::sin(inc);
    }
}

void PlayFiReverbDsp::publishControlSnapshotLocked() noexcept {
    const std::size_t idx = clampAlgorithmIndex(userParams_.algorithmId);
    const auto& profile = kAlgorithmProfiles[idx];
    const float roomSz = internalParams_.sizePercent * 0.01f;
    const float dist = userParams_.distancePercent * 0.01f;
    internalParams_.preDelayMs = (overridePreDelayMs_ >= 0.0f)
        ? overridePreDelayMs_
        : (profile.preDelayBaseMs + profile.preDelaySpanMs * (0.18f + 0.42f * roomSz + 0.48f * dist));
    internalParams_.diffusionPercent = (diffusionPercentRaw_ >= 0.0f)
        ? diffusionPercentRaw_
        : (profile.defaultDiffusion * 100.0f);
    internalParams_.depthPercent = (depthPercentRaw_ >= 0.0f)
        ? depthPercentRaw_
        : (profile.defaultDepth * 100.0f);

    uint32_t seq = controlSeq_.load(std::memory_order_relaxed);
    // Ensure seq transitions even -> odd (writer active) -> even (snapshot ready).
    if ((seq & 1u) != 0u) {
        ++seq;
    }
    controlSeq_.store(seq + 1u, std::memory_order_release);
    publishedSnapshot_.user = userParams_;
    publishedSnapshot_.internal = internalParams_;
    publishedSnapshot_.depthPercentRaw = depthPercentRaw_;
    publishedSnapshot_.diffusionPercentRaw = diffusionPercentRaw_;
    publishedSnapshot_.overridePreDelayMs = overridePreDelayMs_;
    publishedSnapshot_.overrideModDepthPct = overrideModDepthPct_;
    publishedSnapshot_.overrideModRateHz = overrideModRateHz_;
    controlSeq_.store(seq + 2u, std::memory_order_release);
}

bool PlayFiReverbDsp::readControlSnapshot(ControlSnapshot& out, uint32_t& outSeq) const noexcept {
    for (int attempt = 0; attempt < 4; ++attempt) {
        const uint32_t seq1 = controlSeq_.load(std::memory_order_acquire);
        if ((seq1 & 1u) != 0u) {
            continue;
        }
        const ControlSnapshot candidate = publishedSnapshot_;
        std::atomic_thread_fence(std::memory_order_acquire);
        const uint32_t seq2 = controlSeq_.load(std::memory_order_relaxed);
        if (seq1 == seq2) {
            out = candidate;
            outSeq = seq1;
            return true;
        }
    }
    return false;
}

void PlayFiReverbDsp::reset() noexcept {
    pendingReset_.store(true, std::memory_order_release);
}

void PlayFiReverbDsp::resetInternal() noexcept {
    resetDelayStates();
    wasActive_ = false;

    uint32_t seq = lastAppliedSeq_;
    if (readControlSnapshot(audioSnapshot_, seq)) {
        lastAppliedSeq_ = seq;
    }
    // Force immediate snapshot application to target/current states.
    const auto& snap = audioSnapshot_;
    targetEnabledMix_ = snap.user.mechanismEnabled ? 1.0f : 0.0f;
    activeAlgorithm_ = static_cast<int>(clampAlgorithmIndex(snap.user.algorithmId));
    roomSize_ = snap.internal.sizePercent * 0.01f;
    decaySeconds_ = snap.internal.decayTimeSeconds;
    targetDistance_ = snap.user.distancePercent * 0.01f;
    targetDamping_ = clampf(snap.internal.dampingPercent * 0.0088f, 0.02f, 0.88f);
    targetWet_ = snap.user.volumePercent * 0.01f;
    targetDry_ = 1.0f;
    targetSpread_ = snap.user.spreadPercent * 0.01f;

    updateAlgorithmGeometry(snap);
    computeFdnFeedbacks();

    currentEnabledMix_ = targetEnabledMix_;
    currentWet_ = targetWet_;
    currentDry_ = targetDry_;
    currentSpread_ = targetSpread_;
    currentDamping_ = targetDamping_;
    currentDistance_ = targetDistance_;
    currentDepth_ = targetDepth_;
    currentDiffusion_ = targetDiffusion_;

    currentHfDampScale_ = targetHfDampScale_;
    currentInputDiffCoeff_ = targetInputDiffCoeff_;
    currentTankDiffCoeff_ = targetTankDiffCoeff_;
    currentEarlyDiffCoeff_ = targetEarlyDiffCoeff_;
    currentGivensAngle_ = targetGivensAngle_;
    cachedGivensAngle_ = currentGivensAngle_;
    cachedGivensCos_ = std::cos(currentGivensAngle_);
    cachedGivensSin_ = std::sin(currentGivensAngle_);
    currentBloomMix_ = targetBloomMix_;
    currentEarlyLevel_ = targetEarlyLevel_;
    currentLateLevel_ = targetLateLevel_;
    currentCrossInject_ = targetCrossInject_;

    currentPreDelaySamples_ = targetPreDelaySamples_;
    currentEarlyTapsL_ = targetEarlyTapsL_;
    currentEarlyTapsR_ = targetEarlyTapsR_;
    currentEarlyGains_ = targetEarlyGains_;
    currentFdnLengths_ = targetFdnLengths_;
    currentFdnFeedback_ = targetFdnFeedback_;
    currentFdnModDepth_ = targetFdnModDepth_;
    currentTankDrive_ = targetTankDrive_;
}

void PlayFiReverbDsp::setUserParams(const ReverbUserParams& params) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const std::size_t idx = clampAlgorithmIndex(params.algorithmId);
    const auto& profile = kAlgorithmProfiles[idx];
    userParams_.mechanismEnabled = params.mechanismEnabled;
    userParams_.volumePercent = isFiniteFast(params.volumePercent) ? clampf(params.volumePercent, 0.0f, 100.0f) : ReverbSpec::kVolumeDefault;
    userParams_.distancePercent = isFiniteFast(params.distancePercent) ? clampf(params.distancePercent, 0.0f, 100.0f) : ReverbSpec::kDistanceDefault;
    userParams_.spreadPercent = isFiniteFast(params.spreadPercent) ? clampf(params.spreadPercent, 0.0f, 100.0f) : ReverbSpec::kSpreadDefault;
    userParams_.algorithmId = static_cast<int>(idx);

    internalParams_.algorithmId = static_cast<int>(idx);
    internalParams_.sizePercent = profile.roomSizePercent;
    internalParams_.decayTimeSeconds = profile.decaySeconds;
    internalParams_.dampingPercent = profile.dampingPercent;
    internalParams_.stereoWidthPercent = userParams_.spreadPercent * 2.0f;
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    internalParams_.modulationDepthPercent = ReverbSpec::kModDepthDefaultPct;
    internalParams_.modulationRateHz = ReverbSpec::kModRateDefaultHz;
    depthPercentRaw_ = profile.defaultDepth * 100.0f;
    diffusionPercentRaw_ = profile.defaultDiffusion * 100.0f;
    internalParams_.depthPercent = depthPercentRaw_;
    internalParams_.diffusionPercent = diffusionPercentRaw_;
    overridePreDelayMs_ = -1.0f;
    overrideModDepthPct_ = -1.0f;
    overrideModRateHz_ = -1.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setPresetParams(
    bool enabled,
    float volumePercent,
    float distancePercent,
    float spreadPercent,
    int algorithmId,
    float depthPercent,
    float diffusionPercent
) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const std::size_t idx = clampAlgorithmIndex(algorithmId);
    const auto& profile = kAlgorithmProfiles[idx];
    userParams_.mechanismEnabled = enabled;
    userParams_.volumePercent = isFiniteFast(volumePercent) ? clampf(volumePercent, 0.0f, 100.0f) : ReverbSpec::kVolumeDefault;
    userParams_.distancePercent = isFiniteFast(distancePercent) ? clampf(distancePercent, 0.0f, 100.0f) : profile.defaultDistancePercent;
    userParams_.spreadPercent = isFiniteFast(spreadPercent) ? clampf(spreadPercent, 0.0f, 100.0f) : profile.defaultSpreadPercent;
    userParams_.algorithmId = static_cast<int>(idx);

    const float resolvedDepthPct = (isFiniteFast(depthPercent) && depthPercent >= 0.0f)
        ? clampf(depthPercent, 0.0f, 100.0f)
        : (profile.defaultDepth * 100.0f);
    const float resolvedDiffPct = (isFiniteFast(diffusionPercent) && diffusionPercent >= 0.0f)
        ? clampf(diffusionPercent, 0.0f, 100.0f)
        : (profile.defaultDiffusion * 100.0f);

    internalParams_.algorithmId = static_cast<int>(idx);
    internalParams_.sizePercent = profile.roomSizePercent;
    internalParams_.decayTimeSeconds = profile.decaySeconds;
    internalParams_.dampingPercent = profile.dampingPercent;
    internalParams_.stereoWidthPercent = userParams_.spreadPercent * 2.0f;
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    internalParams_.depthPercent = resolvedDepthPct;
    internalParams_.diffusionPercent = resolvedDiffPct;
    internalParams_.modulationDepthPercent = ReverbSpec::kModDepthDefaultPct;
    internalParams_.modulationRateHz = ReverbSpec::kModRateDefaultHz;
    depthPercentRaw_ = resolvedDepthPct;
    diffusionPercentRaw_ = resolvedDiffPct;
    overridePreDelayMs_ = -1.0f;
    overrideModDepthPct_ = -1.0f;
    overrideModRateHz_ = -1.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::updateUserControls(
    bool enabled,
    float volumePercent,
    float distancePercent,
    float spreadPercent
) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.mechanismEnabled = enabled;
    userParams_.volumePercent = isFiniteFast(volumePercent) ? clampf(volumePercent, 0.0f, 100.0f) : ReverbSpec::kVolumeDefault;
    userParams_.distancePercent = isFiniteFast(distancePercent) ? clampf(distancePercent, 0.0f, 100.0f) : ReverbSpec::kDistanceDefault;
    userParams_.spreadPercent = isFiniteFast(spreadPercent) ? clampf(spreadPercent, 0.0f, 100.0f) : ReverbSpec::kSpreadDefault;
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    internalParams_.stereoWidthPercent = userParams_.spreadPercent * 2.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

int PlayFiReverbDsp::getAlgorithmId() const noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const int id = userParams_.algorithmId;
    writerLock_.clear(std::memory_order_release);
    return id;
}

ReverbUserParams PlayFiReverbDsp::getUserParams() const noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const ReverbUserParams copy = userParams_;
    writerLock_.clear(std::memory_order_release);
    return copy;
}

ReverbInternalParams PlayFiReverbDsp::getInternalParams() const noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const ReverbInternalParams copy = internalParams_;
    writerLock_.clear(std::memory_order_release);
    return copy;
}

void PlayFiReverbDsp::setAlgorithm(int algorithmId) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const std::size_t idx = clampAlgorithmIndex(algorithmId);
    const auto& profile = kAlgorithmProfiles[idx];
    userParams_.algorithmId = static_cast<int>(idx);
    userParams_.spreadPercent = profile.defaultSpreadPercent;
    userParams_.distancePercent = profile.defaultDistancePercent;
    internalParams_.algorithmId = static_cast<int>(idx);
    internalParams_.sizePercent = profile.roomSizePercent;
    internalParams_.decayTimeSeconds = profile.decaySeconds;
    internalParams_.dampingPercent = profile.dampingPercent;
    internalParams_.stereoWidthPercent = profile.defaultSpreadPercent * 2.0f;
    internalParams_.modulationDepthPercent = ReverbSpec::kModDepthDefaultPct;
    internalParams_.modulationRateHz = ReverbSpec::kModRateDefaultHz;
    depthPercentRaw_ = profile.defaultDepth * 100.0f;
    diffusionPercentRaw_ = profile.defaultDiffusion * 100.0f;
    internalParams_.depthPercent = depthPercentRaw_;
    internalParams_.diffusionPercent = diffusionPercentRaw_;
    overridePreDelayMs_ = -1.0f;
    overrideModDepthPct_ = -1.0f;
    overrideModRateHz_ = -1.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setAlgorithm(ReverbAlgorithm algorithm) noexcept {
    setAlgorithm(static_cast<int>(algorithm));
}

void PlayFiReverbDsp::setMechanismEnabled(bool enabled) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.mechanismEnabled = enabled;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setVolumePercent(float volumePercent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.volumePercent = isFiniteFast(volumePercent) ? clampf(volumePercent, 0.0f, 100.0f) : ReverbSpec::kVolumeDefault;
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setDistancePercent(float distancePercent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.distancePercent = isFiniteFast(distancePercent) ? clampf(distancePercent, 0.0f, 100.0f) : ReverbSpec::kDistanceDefault;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setSpreadPercent(float spreadPercent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.spreadPercent = isFiniteFast(spreadPercent) ? clampf(spreadPercent, 0.0f, 100.0f) : ReverbSpec::kSpreadDefault;
    internalParams_.stereoWidthPercent = userParams_.spreadPercent * 2.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setDecayTimeSeconds(float seconds) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    internalParams_.decayTimeSeconds = isFiniteFast(seconds) ? clampf(seconds, 0.1f, 6.0f) : 2.10f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setPreDelayMs(float milliseconds) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    overridePreDelayMs_ = isFiniteFast(milliseconds) ? clampf(milliseconds, 0.0f, 100.0f) : -1.0f;
    if (overridePreDelayMs_ >= 0.0f) {
        internalParams_.preDelayMs = overridePreDelayMs_;
    }
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setDiffusionPercent(float percent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    diffusionPercentRaw_ = (!isFiniteFast(percent) || percent < 0.0f) ? -1.0f : clampf(percent, 0.0f, 100.0f);
    if (diffusionPercentRaw_ >= 0.0f) {
        internalParams_.diffusionPercent = diffusionPercentRaw_;
    }
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setDepthPercent(float percent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    depthPercentRaw_ = (!isFiniteFast(percent) || percent < 0.0f) ? -1.0f : clampf(percent, 0.0f, 100.0f);
    if (depthPercentRaw_ >= 0.0f) {
        internalParams_.depthPercent = depthPercentRaw_;
    }
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setSizePercent(float percent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    internalParams_.sizePercent = isFiniteFast(percent) ? clampf(percent, 0.0f, 100.0f) : 72.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setDampingPercent(float percent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    internalParams_.dampingPercent = isFiniteFast(percent) ? clampf(percent, 0.0f, 100.0f) : 40.0f;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setStereoWidthPercent(float percent) noexcept {
    const float w = isFiniteFast(percent) ? clampf(percent, 0.0f, 200.0f) : 130.0f;
    setSpreadPercent(w * 0.5f);
}

void PlayFiReverbDsp::setModulationDepthPercent(float percent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const float clamped = isFiniteFast(percent) ? clampf(percent, 0.0f, 100.0f) : ReverbSpec::kModDepthDefaultPct;
    internalParams_.modulationDepthPercent = clamped;
    overrideModDepthPct_ = clamped;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setModulationRateHz(float hz) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const float clamped = isFiniteFast(hz) ? clampf(hz, 0.1f, 2.0f) : ReverbSpec::kModRateDefaultHz;
    internalParams_.modulationRateHz = clamped;
    overrideModRateHz_ = clamped;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setWetDryMixPercent(float percent) noexcept {
    setVolumePercent(percent);
}

void PlayFiReverbDsp::updateAlgorithmGeometry(const ControlSnapshot& snap) noexcept {
    const float rateScale = fs_ / 48000.0f;
    const float roomScale = 0.62f + 0.63f * roomSize_;
    const auto& profile = kAlgorithmProfiles[clampAlgorithmIndex(activeAlgorithm_)];

    targetDepth_ = (snap.depthPercentRaw >= 0.0f)
        ? clampf(snap.depthPercentRaw * 0.01f, 0.0f, 1.0f)
        : profile.defaultDepth;

    targetDiffusion_ = (snap.diffusionPercentRaw >= 0.0f)
        ? clampf(snap.diffusionPercentRaw * 0.01f, 0.0f, 1.0f)
        : profile.defaultDiffusion;

    const float preDelayMs = (snap.overridePreDelayMs >= 0.0f)
        ? snap.overridePreDelayMs
        : (profile.preDelayBaseMs + profile.preDelaySpanMs * (0.18f + 0.42f * roomSize_ + 0.48f * targetDistance_));
    targetPreDelaySamples_ = clampf(preDelayMs * 0.001f * fs_, 16.0f, static_cast<float>(ReverbSpec::kEarlyCapacity - 16));

    const float erScale = 0.55f + 0.75f * roomSize_;
    for (std::size_t t = 0; t < ReverbSpec::kNumEarlyTaps; ++t) {
        targetEarlyTapsL_[t] = clampf(profile.earlyTimesMsL[t] * erScale * 0.001f * fs_, 8.0f, static_cast<float>(ReverbSpec::kEarlyCapacity - 8));
        targetEarlyTapsR_[t] = clampf(profile.earlyTimesMsR[t] * erScale * 0.001f * fs_, 8.0f, static_cast<float>(ReverbSpec::kEarlyCapacity - 8));
        targetEarlyGains_[t] = profile.earlyGains[t];
    }

    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        targetFdnLengths_[c] = clampf(profile.fdnLengths48k[c] * rateScale * roomScale, 128.0f, static_cast<float>(ReverbSpec::kFdnCapacity - 16));
    }

    const float modDepthScale = (snap.overrideModDepthPct >= 0.0f)
        ? clampf(snap.overrideModDepthPct / ReverbSpec::kModDepthDefaultPct, 0.0f, 2.5f)
        : 1.0f;
    targetFdnModDepth_ = profile.modDepthBase * (0.65f + 0.55f * roomSize_) * rateScale * modDepthScale;

    const float desiredModRateScale = (snap.overrideModRateHz >= 0.0f)
        ? clampf(snap.overrideModRateHz / ReverbSpec::kModRateDefaultHz, 0.15f, 3.0f)
        : 1.0f;
    if (std::fabs(desiredModRateScale - activeModRateScale_) > 1.0e-4f) {
        updateLfoStepRates(desiredModRateScale);
    }

    const float diffScale = 0.25f + 0.95f * targetDiffusion_;
    targetInputDiffCoeff_ = clampf(profile.inputDiffCoeff * diffScale, 0.12f, 0.70f);
    targetTankDiffCoeff_ = clampf(profile.tankDiffCoeff * diffScale, 0.12f, 0.66f);
    targetEarlyDiffCoeff_ = clampf(profile.earlyDiffCoeff * diffScale, 0.12f, 0.68f);
    targetGivensAngle_ = clampf(profile.givensAngle * (0.35f + 0.85f * targetDiffusion_), 0.06f, 0.60f);

    targetHfDampScale_ = profile.hfDampScale;
    targetBloomMix_ = profile.bloomMix;
    targetEarlyLevel_ = profile.earlyLevel;
    targetLateLevel_ = profile.lateLevel;
    targetCrossInject_ = profile.crossInject;
}

void PlayFiReverbDsp::computeFdnFeedbacks() noexcept {
    const float effectiveT60 = clampf(decaySeconds_ * (0.72f + 0.30f * roomSize_), 0.1f, 6.5f);
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        const float lenSamples = targetFdnLengths_[c];
        const float g = std::pow(10.0f, -3.0f * lenSamples / (effectiveT60 * fs_));
        targetFdnFeedback_[c] = clampf(g, 0.0f, kMaxSafeFeedback);
    }
    targetTankDrive_ = clampf(0.62f / std::sqrt(0.45f + 0.55f * decaySeconds_), 0.30f, 0.65f);
}

void PlayFiReverbDsp::applyPendingParams() noexcept {
    const uint32_t currentSeq = controlSeq_.load(std::memory_order_acquire);
    if (currentSeq == lastAppliedSeq_) return;

    uint32_t loadedSeq = lastAppliedSeq_;
    if (!readControlSnapshot(audioSnapshot_, loadedSeq)) {
        return;
    }
    lastAppliedSeq_ = loadedSeq;
    const ControlSnapshot& snap = audioSnapshot_;

    targetEnabledMix_ = snap.user.mechanismEnabled ? 1.0f : 0.0f;
    const int newAlgorithm = static_cast<int>(clampAlgorithmIndex(snap.user.algorithmId));
    const float newRoomSize = snap.internal.sizePercent * 0.01f;
    const float newDecay = snap.internal.decayTimeSeconds;
    const float newDistance = snap.user.distancePercent * 0.01f;

    const bool algorithmChanged = (newAlgorithm != activeAlgorithm_);
    const bool roomChanged = (std::fabs(newRoomSize - roomSize_) > 0.005f);
    const bool decayChanged = algorithmChanged || roomChanged || (std::fabs(newDecay - decaySeconds_) > 1.0e-3f);

    decaySeconds_ = newDecay;
    targetDistance_ = newDistance;

    if (algorithmChanged || roomChanged) {
        if (!wasActive_ || currentEnabledMix_ < 1.0e-4f) {
            activeAlgorithm_ = newAlgorithm;
            roomSize_ = newRoomSize;
            tailCrossfadeRemaining_ = 0;
            updateAlgorithmGeometry(snap);
            computeFdnFeedbacks();
            currentPreDelaySamples_ = targetPreDelaySamples_;
            currentEarlyTapsL_ = targetEarlyTapsL_;
            currentEarlyTapsR_ = targetEarlyTapsR_;
            currentEarlyGains_ = targetEarlyGains_;
            currentFdnLengths_ = targetFdnLengths_;
            currentFdnFeedback_ = targetFdnFeedback_;
        } else {
            // Click-free, zero-Doppler 65 ms equal-power dual-tank crossfade preserving the old tail.
            startTailCrossfade(snap, newAlgorithm, newRoomSize);
        }
    } else {
        updateAlgorithmGeometry(snap);
        if (decayChanged) {
            computeFdnFeedbacks();
        }
    }

    targetDamping_ = clampf(snap.internal.dampingPercent * 0.0088f, 0.02f, 0.88f);
    targetWet_ = snap.user.volumePercent * 0.01f;
    targetDry_ = 1.0f;
    targetSpread_ = snap.user.spreadPercent * 0.01f;
}

float PlayFiReverbDsp::readEarlyLinear(
    const std::array<float, ReverbSpec::kEarlyCapacity>& buffer,
    float delaySamples
) const noexcept {
    const float safeDelay = clampf(delaySamples, 2.0f, static_cast<float>(ReverbSpec::kEarlyCapacity - 4));
    const std::size_t d0 = static_cast<std::size_t>(safeDelay);
    const float frac = safeDelay - static_cast<float>(d0);
    const std::size_t idx0 = (earlyWriteIdx_ + ReverbSpec::kEarlyCapacity - d0) & ReverbSpec::kEarlyMask;
    const std::size_t idx1 = (idx0 + ReverbSpec::kEarlyCapacity - 1) & ReverbSpec::kEarlyMask;
    return buffer[idx0] * (1.0f - frac) + buffer[idx1] * frac;
}

void PlayFiReverbDsp::processSingleFrame(float dryL, float dryR, float& outL, float& outR) noexcept {
    if ((lfoRenormCounter_ & 255u) == 0u) {
        renormLfoOscillators();
    }
    lfoRenormCounter_ = (lfoRenormCounter_ + 1u) & 0x7FFFu;

    currentEnabledMix_ += (targetEnabledMix_ - currentEnabledMix_) * smoothCoeff_;
    currentWet_ += (targetWet_ - currentWet_) * smoothCoeff_;
    currentDry_ += (targetDry_ - currentDry_) * smoothCoeff_;
    currentSpread_ += (targetSpread_ - currentSpread_) * smoothCoeff_;
    currentDamping_ += (targetDamping_ - currentDamping_) * smoothCoeff_;
    currentDistance_ += (targetDistance_ - currentDistance_) * smoothCoeff_;
    currentDepth_ += (targetDepth_ - currentDepth_) * smoothCoeff_;
    currentDiffusion_ += (targetDiffusion_ - currentDiffusion_) * smoothCoeff_;
    currentPreDelaySamples_ += (targetPreDelaySamples_ - currentPreDelaySamples_) * preDelaySmoothCoeff_;

    currentHfDampScale_ += (targetHfDampScale_ - currentHfDampScale_) * smoothCoeff_;
    currentInputDiffCoeff_ += (targetInputDiffCoeff_ - currentInputDiffCoeff_) * smoothCoeff_;
    currentTankDiffCoeff_ += (targetTankDiffCoeff_ - currentTankDiffCoeff_) * smoothCoeff_;
    currentEarlyDiffCoeff_ += (targetEarlyDiffCoeff_ - currentEarlyDiffCoeff_) * smoothCoeff_;
    currentGivensAngle_ += (targetGivensAngle_ - currentGivensAngle_) * smoothCoeff_;
    currentBloomMix_ += (targetBloomMix_ - currentBloomMix_) * smoothCoeff_;
    currentEarlyLevel_ += (targetEarlyLevel_ - currentEarlyLevel_) * smoothCoeff_;
    currentLateLevel_ += (targetLateLevel_ - currentLateLevel_) * smoothCoeff_;
    currentCrossInject_ += (targetCrossInject_ - currentCrossInject_) * smoothCoeff_;
    currentFdnModDepth_ += (targetFdnModDepth_ - currentFdnModDepth_) * smoothCoeff_;
    currentTankDrive_ += (targetTankDrive_ - currentTankDrive_) * smoothCoeff_;

    if (std::fabs(currentGivensAngle_ - cachedGivensAngle_) > 5.0e-4f) {
        cachedGivensAngle_ = currentGivensAngle_;
        cachedGivensCos_ = std::cos(currentGivensAngle_);
        cachedGivensSin_ = std::sin(currentGivensAngle_);
    }

    // Equal-power dual-tank tail-preserving crossfade gains computed smoothly when active.

    const float sDryL = sanitizeSample(dryL);
    const float sDryR = sanitizeSample(dryR);

    // 1. Pre-condition wet send
    const float hpL = inputHpf_.processSample(sDryL, 0);
    const float hpR = inputHpf_.processSample(sDryR, 1);

    const float pocketDip = 0.28f * currentDepth_;
    const float bpL = vocalPresenceTap_.processSample(hpL, 0);
    const float bpR = vocalPresenceTap_.processSample(hpR, 1);

    const float safeHpL = fastSoftBound(hpL - bpL * pocketDip, 0.85f, 1.20f);
    const float safeHpR = fastSoftBound(hpR - bpR * pocketDip, 0.85f, 1.20f);

    const float inputLpAlpha48k = clampf(0.08f + 0.44f * currentDistance_ + 0.20f * currentDamping_ * currentHfDampScale_, 0.06f, 0.78f);
    float inputLpAlpha;
    if (isNative48k_) {
        inputLpAlpha = inputLpAlpha48k;
    } else if (std::fabs(inputLpAlpha48k - cachedInputLpAlpha48k_) < 1.0e-4f) {
        inputLpAlpha = cachedInputLpAlpha_;
    } else {
        inputLpAlpha = std::pow(inputLpAlpha48k, srExp_);
        cachedInputLpAlpha48k_ = inputLpAlpha48k;
        cachedInputLpAlpha_ = inputLpAlpha;
    }
    inputLpState_[0] = flushDenormal(safeHpL * (1.0f - inputLpAlpha) + inputLpState_[0] * inputLpAlpha);
    inputLpState_[1] = flushDenormal(safeHpR * (1.0f - inputLpAlpha) + inputLpState_[1] * inputLpAlpha);

    const float monoSend = 0.5f * (inputLpState_[0] + inputLpState_[1]);
    const float sendWidth = 0.15f + 0.85f * currentSpread_;
    const float sendL = monoSend + (inputLpState_[0] - monoSend) * sendWidth;
    const float sendR = monoSend + (inputLpState_[1] - monoSend) * sendWidth;

    // 2. Write early buffer
    earlyBufferL_[earlyWriteIdx_] = flushDenormal(sendL);
    earlyBufferR_[earlyWriteIdx_] = flushDenormal(sendR);

    // 3. 8-tap stereo early reflections -> 2-stage stereo early allpass scatterers
    float erRawL = 0.0f;
    float erRawR = 0.0f;
    for (std::size_t t = 0; t < ReverbSpec::kNumEarlyTaps; ++t) {
        erRawL += readEarlyLinear(earlyBufferL_, currentEarlyTapsL_[t]) * currentEarlyGains_[t];
        erRawR += readEarlyLinear(earlyBufferR_, currentEarlyTapsR_[t]) * currentEarlyGains_[t];
    }
    float erL = erRawL * kEarlyNormScale;
    float erR = erRawR * kEarlyNormScale;
    for (std::size_t d = 0; d < ReverbSpec::kNumEarlyDiffusers; ++d) {
        erL = earlyDiffusersL_[d].process(erL, currentEarlyDiffCoeff_);
        erR = earlyDiffusersR_[d].process(erR, currentEarlyDiffCoeff_);
    }

    // 4. Pre-delayed feed -> 4-stage cascaded stereo input allpass diffusers -> 2-stage bloom
    float diffL = readEarlyLinear(earlyBufferL_, currentPreDelaySamples_) * currentTankDrive_;
    float diffR = readEarlyLinear(earlyBufferR_, currentPreDelaySamples_) * currentTankDrive_;
    for (std::size_t d = 0; d < ReverbSpec::kNumInputDiffusers; ++d) {
        const float c = clampf(currentInputDiffCoeff_ * kInputDiffuserWeights[d], 0.12f, 0.72f);
        diffL = inputDiffusersL_[d].process(diffL, c);
        diffR = inputDiffusersR_[d].process(diffR, c);
    }

    const float bloomDiffCoeff0 = clampf(0.38f + 0.24f * currentDiffusion_, 0.30f, 0.64f);
    const float bloomDiffCoeff1 = clampf(0.34f + 0.22f * currentDiffusion_, 0.26f, 0.58f);
    float bloomL = bloomDiffusersL_[0].process(diffL + 0.30f * bloomStateR_, bloomDiffCoeff0);
    bloomL = bloomDiffusersL_[1].process(bloomL, bloomDiffCoeff1);
    float bloomR = bloomDiffusersR_[0].process(diffR - 0.30f * bloomStateL_, bloomDiffCoeff0);
    bloomR = bloomDiffusersR_[1].process(bloomR, bloomDiffCoeff1);
    bloomStateL_ = flushDenormal(bloomL * bloomLpMix_ + bloomStateL_ * bloomLpKeep_);
    bloomStateR_ = flushDenormal(bloomR * bloomLpMix_ + bloomStateR_ * bloomLpKeep_);

    const float bloomMix = clampf(currentBloomMix_ * (0.30f + 1.05f * currentDepth_), 0.0f, 0.92f);
    const float tankInL = diffL + (bloomStateL_ - diffL) * bloomMix;
    const float tankInR = diffR + (bloomStateR_ - diffR) * bloomMix;

    earlyWriteIdx_ = (earlyWriteIdx_ + 1u) & ReverbSpec::kEarlyMask;

    // 5. Read 8 modulated FDN lines -> nested in-tank allpass -> passive HF shelving damper -> DC block
    const float oneMinusDampAlpha = 1.0f - tankDampAlpha_;
    const float baseDampMix = currentDamping_ * currentHfDampScale_;
    std::array<float, ReverbSpec::kFdnOrder> tapOut{};

    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        currentFdnFeedback_[c] += (targetFdnFeedback_[c] - currentFdnFeedback_[c]) * smoothCoeff_;

        const float curCos = fdnLfoCos_[c];
        const float curSin = fdnLfoSin_[c];
        const float nextCos = curCos * fdnLfoStepCos_[c] - curSin * fdnLfoStepSin_[c];
        const float nextSin = curSin * fdnLfoStepCos_[c] + curCos * fdnLfoStepSin_[c];
        fdnLfoCos_[c] = nextCos;
        fdnLfoSin_[c] = nextSin;

        const float modOffset = nextSin * currentFdnModDepth_;
        const float exactDelay = clampf(currentFdnLengths_[c] + modOffset, 32.0f, static_cast<float>(ReverbSpec::kFdnCapacity - 4));
        const std::size_t intDelay = static_cast<std::size_t>(exactDelay);
        const float frac = exactDelay - static_cast<float>(intDelay);

        const std::size_t r0 = (fdnWriteIdx_[c] + ReverbSpec::kFdnCapacity - intDelay) & ReverbSpec::kFdnMask;
        const std::size_t r1 = (r0 + ReverbSpec::kFdnCapacity - 1u) & ReverbSpec::kFdnMask;
        const float rawTap = fdnLines_[c][r0] * (1.0f - frac) + fdnLines_[c][r1] * frac;

        const float diffusedTap = tankDiffusers_[c].process(rawTap, currentTankDiffCoeff_);

        const float lp = flushDenormal(diffusedTap * oneMinusDampAlpha + fdnDampState_[c] * tankDampAlpha_);
        fdnDampState_[c] = lp;
        const float lineDampMix = clampf(baseDampMix * (0.82f + 0.045f * static_cast<float>(c)), 0.02f, 0.90f);
        const float damped = diffusedTap + (lp - diffusedTap) * lineDampMix;

        const float dcIn = damped * currentFdnFeedback_[c];
        const float dcOut = kDcBlockNorm * (dcIn - fdnDcStateX_[c]) + kDcBlockCoeff * fdnDcStateY_[c];
        fdnDcStateX_[c] = dcIn;
        fdnDcStateY_[c] = flushDenormal(dcOut);

        tapOut[c] = isFiniteFast(dcOut) ? dcOut : 0.0f;
    }

    // 6. Unitary 8x8 Fast Walsh-Hadamard Matrix + Orthogonal Pairwise Givens Rotation
    std::array<float, ReverbSpec::kFdnOrder> s1{};
    for (std::size_t k = 0; k < ReverbSpec::kFdnOrder; k += 2) {
        s1[k] = tapOut[k] + tapOut[k + 1];
        s1[k + 1] = tapOut[k] - tapOut[k + 1];
    }
    std::array<float, ReverbSpec::kFdnOrder> s2{};
    for (std::size_t k = 0; k < ReverbSpec::kFdnOrder; k += 4) {
        s2[k] = s1[k] + s1[k + 2];
        s2[k + 1] = s1[k + 1] + s1[k + 3];
        s2[k + 2] = s1[k] - s1[k + 2];
        s2[k + 3] = s1[k + 1] - s1[k + 3];
    }
    std::array<float, ReverbSpec::kFdnOrder> hadamard{};
    for (std::size_t k = 0; k < 4; ++k) {
        hadamard[k] = (s2[k] + s2[k + 4]) * kFdnNorm;
        hadamard[k + 4] = (s2[k] - s2[k + 4]) * kFdnNorm;
    }

    const float cosG = cachedGivensCos_;
    const float sinG = cachedGivensSin_;
    std::array<float, ReverbSpec::kFdnOrder> mixed{};
    for (std::size_t k = 0; k < ReverbSpec::kFdnOrder; k += 2) {
        const float a = hadamard[k];
        const float b = hadamard[k + 1];
        mixed[k] = a * cosG - b * sinG;
        mixed[k + 1] = a * sinG + b * cosG;
    }

    const float effCrossInject = clampf(currentCrossInject_ * (0.55f + 0.65f * currentDepth_), 0.0f, 0.55f);
    const float injL = tankInL + effCrossInject * tankInR;
    const float injR = tankInR + effCrossInject * tankInL;
    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        const float stereoFeed = ((c & 1u) == 0u) ? injL : injR;
        const float nextVal = mixed[c] + kWalshFlatSigns[c] * stereoFeed;
        fdnLines_[c][fdnWriteIdx_[c]] = flushDenormal(isFiniteFast(nextVal) ? fastSoftBound(nextVal, 1.50f, 2.20f) : 0.0f);
        fdnWriteIdx_[c] = (fdnWriteIdx_[c] + 1u) & ReverbSpec::kFdnMask;
    }

    // 7. Decorrelated 8-channel stereo readout + Depth/Distance Early/Late balance + Stereo Spread
    const float sumL = tapOut[0] - tapOut[2] + tapOut[4] - tapOut[6];
    const float sumR = tapOut[1] - tapOut[3] + tapOut[5] - tapOut[7];
    const float fdnL = 0.55f * (sumL + 0.25f * (tapOut[1] - tapOut[5]));
    const float fdnR = 0.55f * (sumR + 0.25f * (tapOut[0] - tapOut[4]));

    const float depthErScale = 1.08f - 0.24f * currentDepth_;
    const float depthLateScale = 0.56f + 0.74f * currentDepth_;
    const float depthGain = 0.76f + 0.44f * currentDepth_;

    const float erWeight = currentEarlyLevel_ * (1.26f - 0.60f * currentDistance_) * depthErScale;
    const float lateWeight = currentLateLevel_ * (0.68f + 0.62f * currentDistance_) * depthLateScale;

    const float rawWetL = fastSoftBound((erL * erWeight + fdnL * lateWeight) * depthGain, 0.90f, 1.20f);
    const float rawWetR = fastSoftBound((erR * erWeight + fdnR * lateWeight) * depthGain, 0.90f, 1.20f);

    const float wetMid = 0.5f * (rawWetL + rawWetR);
    const float wetSide = 0.5f * (rawWetL - rawWetR) * (1.28f * currentSpread_);

    float fadeInGain = 1.0f;
    float fadeWetL = 0.0f;
    float fadeWetR = 0.0f;
    if (tailCrossfadeRemaining_ > 0) {
        const float progress = clampf(
            1.0f - static_cast<float>(tailCrossfadeRemaining_) / static_cast<float>(tailCrossfadeTotalFrames_),
            0.0f,
            1.0f
        );
        const float angle = 0.25f * kTwoPi * progress;
        const float fadeOutGain = std::cos(angle);
        fadeInGain = std::sin(angle);

        float oldRawL = 0.0f;
        float oldRawR = 0.0f;
        stepFadeTankFreeDecay(oldRawL, oldRawR);
        const float oldScale = fadeLateWeight_ * fadeDepthGain_;
        const float bOldL = fastSoftBound(oldRawL * oldScale, 0.90f, 1.20f);
        const float bOldR = fastSoftBound(oldRawR * oldScale, 0.90f, 1.20f);
        const float fMid = 0.5f * (bOldL + bOldR);
        const float fSide = 0.5f * (bOldL - bOldR) * fadeSpreadFactor_;
        const float fGain = fadeWet_ * fadeEnabledMix_ * fadeOutGain;
        fadeWetL = (fMid + fSide) * fGain;
        fadeWetR = (fMid - fSide) * fGain;

        --tailCrossfadeRemaining_;
        if (tailCrossfadeRemaining_ == 0) {
            clearFadeTank();
        }
    }

    const float newWetGain = currentWet_ * currentEnabledMix_ * fadeInGain;
    const float dryGain = 1.0f + (currentDry_ - 1.0f) * currentEnabledMix_;
    const float finalL = sDryL * dryGain + (wetMid + wetSide) * newWetGain + fadeWetL;
    const float finalR = sDryR * dryGain + (wetMid - wetSide) * newWetGain + fadeWetR;
    outL = flushDenormal(fastSoftBound(finalL, 0.85f, 0.995f));
    outR = flushDenormal(fastSoftBound(finalR, 0.85f, 0.995f));
}

void PlayFiReverbDsp::stepFadeTankFreeDecay(float& outL, float& outR) noexcept {
    const float oneMinusDampAlpha = 1.0f - tankDampAlpha_;
    std::array<float, ReverbSpec::kFdnOrder> tapOut{};

    for (std::size_t c = 0; c < ReverbSpec::kFdnOrder; ++c) {
        const float curCos = fadeFdnLfoCos_[c];
        const float curSin = fadeFdnLfoSin_[c];
        const float nextCos = curCos * fdnLfoStepCos_[c] - curSin * fdnLfoStepSin_[c];
        const float nextSin = curSin * fdnLfoStepCos_[c] + curCos * fdnLfoStepSin_[c];
        fadeFdnLfoCos_[c] = nextCos;
        fadeFdnLfoSin_[c] = nextSin;

        const float exactDelay = clampf(
            fadeFdnLengths_[c] + nextSin * fadeFdnModDepth_,
            32.0f,
            static_cast<float>(ReverbSpec::kFdnCapacity - 4)
        );
        const std::size_t intDelay = static_cast<std::size_t>(exactDelay);
        const float frac = exactDelay - static_cast<float>(intDelay);

        const std::size_t r0 = (fadeFdnWriteIdx_[c] + ReverbSpec::kFdnCapacity - intDelay) & ReverbSpec::kFdnMask;
        const std::size_t r1 = (r0 + ReverbSpec::kFdnCapacity - 1u) & ReverbSpec::kFdnMask;
        const float rawTap = fadeFdnLines_[c][r0] * (1.0f - frac) + fadeFdnLines_[c][r1] * frac;

        const float diffusedTap = fadeTankDiffusers_[c].process(rawTap, fadeTankDiffCoeff_);

        const float lp = flushDenormal(diffusedTap * oneMinusDampAlpha + fadeFdnDampState_[c] * tankDampAlpha_);
        fadeFdnDampState_[c] = lp;
        const float lineDampMix = clampf(fadeBaseDampMix_ * (0.82f + 0.045f * static_cast<float>(c)), 0.02f, 0.90f);
        const float damped = diffusedTap + (lp - diffusedTap) * lineDampMix;

        const float dcIn = damped * fadeFdnFeedback_[c];
        const float dcOut = kDcBlockNorm * (dcIn - fadeFdnDcStateX_[c]) + kDcBlockCoeff * fadeFdnDcStateY_[c];
        fadeFdnDcStateX_[c] = dcIn;
        fadeFdnDcStateY_[c] = flushDenormal(dcOut);

        tapOut[c] = isFiniteFast(dcOut) ? dcOut : 0.0f;
    }

    const float sumL = tapOut[0] - tapOut[2] + tapOut[4] - tapOut[6];
    const float sumR = tapOut[1] - tapOut[3] + tapOut[5] - tapOut[7];
    outL = 0.55f * (sumL + 0.25f * (tapOut[1] - tapOut[5]));
    outR = 0.55f * (sumR + 0.25f * (tapOut[0] - tapOut[4]));

    std::array<float, ReverbSpec::kFdnOrder> s1{};
    for (std::size_t k = 0; k < ReverbSpec::kFdnOrder; k += 2) {
        s1[k] = tapOut[k] + tapOut[k + 1];
        s1[k + 1] = tapOut[k] - tapOut[k + 1];
    }
    std::array<float, ReverbSpec::kFdnOrder> s2{};
    for (std::size_t k = 0; k < ReverbSpec::kFdnOrder; k += 4) {
        s2[k] = s1[k] + s1[k + 2];
        s2[k + 1] = s1[k + 1] + s1[k + 3];
        s2[k + 2] = s1[k] - s1[k + 2];
        s2[k + 3] = s1[k + 1] - s1[k + 3];
    }
    std::array<float, ReverbSpec::kFdnOrder> hadamard{};
    for (std::size_t k = 0; k < 4; ++k) {
        hadamard[k] = (s2[k] + s2[k + 4]) * kFdnNorm;
        hadamard[k + 4] = (s2[k] - s2[k + 4]) * kFdnNorm;
    }

    const float cosG = fadeGivensCos_;
    const float sinG = fadeGivensSin_;
    for (std::size_t k = 0; k < ReverbSpec::kFdnOrder; k += 2) {
        const float a = hadamard[k];
        const float b = hadamard[k + 1];
        const float m0 = a * cosG - b * sinG;
        const float m1 = a * sinG + b * cosG;
        fadeFdnLines_[k][fadeFdnWriteIdx_[k]] = flushDenormal(isFiniteFast(m0) ? fastSoftBound(m0, 1.50f, 2.20f) : 0.0f);
        fadeFdnLines_[k + 1][fadeFdnWriteIdx_[k + 1]] = flushDenormal(isFiniteFast(m1) ? fastSoftBound(m1, 1.50f, 2.20f) : 0.0f);
        fadeFdnWriteIdx_[k] = (fadeFdnWriteIdx_[k] + 1u) & ReverbSpec::kFdnMask;
        fadeFdnWriteIdx_[k + 1] = (fadeFdnWriteIdx_[k + 1] + 1u) & ReverbSpec::kFdnMask;
    }
}

void PlayFiReverbDsp::processBlock(float* interleavedStereo, std::size_t frameCount) noexcept {
    if (!prepared_ || interleavedStereo == nullptr || frameCount == 0) return;

    if (pendingReset_.exchange(false, std::memory_order_acq_rel)) {
        resetInternal();
    }
    applyPendingParams();
    if (currentEnabledMix_ < 1.0e-5f && targetEnabledMix_ < 1.0e-5f) {
        if (wasActive_) {
            resetInternal();
        }
        return;
    }
    wasActive_ = true;

    for (std::size_t i = 0; i < frameCount; ++i) {
        const std::size_t idx = i * 2u;
        float outL = 0.0f;
        float outR = 0.0f;
        processSingleFrame(interleavedStereo[idx], interleavedStereo[idx + 1u], outL, outR);
        interleavedStereo[idx] = isFiniteFast(outL) ? outL : interleavedStereo[idx];
        interleavedStereo[idx + 1u] = isFiniteFast(outR) ? outR : interleavedStereo[idx + 1u];
    }
}

void PlayFiReverbDsp::processStereo(
    const float* inLeft,
    const float* inRight,
    float* outLeft,
    float* outRight,
    std::size_t frameCount
) noexcept {
    if (!prepared_ || inLeft == nullptr || inRight == nullptr || outLeft == nullptr || outRight == nullptr || frameCount == 0) {
        return;
    }

    if (pendingReset_.exchange(false, std::memory_order_acq_rel)) {
        resetInternal();
    }
    applyPendingParams();
    if (currentEnabledMix_ < 1.0e-5f && targetEnabledMix_ < 1.0e-5f) {
        if (wasActive_) {
            resetInternal();
        }
        for (std::size_t i = 0; i < frameCount; ++i) {
            outLeft[i] = inLeft[i];
            outRight[i] = inRight[i];
        }
        return;
    }
    wasActive_ = true;

    for (std::size_t i = 0; i < frameCount; ++i) {
        float l = 0.0f;
        float r = 0.0f;
        processSingleFrame(inLeft[i], inRight[i], l, r);
        outLeft[i] = isFiniteFast(l) ? l : inLeft[i];
        outRight[i] = isFiniteFast(r) ? r : inRight[i];
    }
}

} // namespace playfi::dsp
