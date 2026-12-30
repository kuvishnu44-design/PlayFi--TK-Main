#include "PlayFiReverbDsp.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace playfi::dsp {

namespace {

constexpr float kCleanTwoPi = 6.2831853f;
constexpr float kCleanBandPassHz = 1000.0f;
constexpr float kCleanSmoothSec = 0.03f;
constexpr float kCleanDamp = 0.2f;
constexpr float kCleanInputScale = 0.015f;
constexpr float kCleanSendHpHz = 160.0f;
constexpr float kCleanSendKnee = 1.2f;
constexpr float kCleanSendSpan = 0.8f;
constexpr float kCleanWetKnee = 0.48f;
constexpr float kCleanWetSpan = 0.36f;

constexpr std::array<int, ReverbSpec::kCombCount> kCleanCl = {
    1674, 1782, 1915, 2034, 2133, 2236, 2335, 2425
};
constexpr std::array<int, ReverbSpec::kCombCount> kCleanCr = {
    1708, 1816, 1950, 2068, 2167, 2271, 2370, 2460
};
constexpr std::array<int, ReverbSpec::kAllPassCount> kCleanAl = {
    834, 661, 511, 337
};
constexpr std::array<int, ReverbSpec::kAllPassCount> kCleanAr = {
    868, 696, 546, 372
};

struct AlgorithmProfile {
    float roomSizePercent;
    float decaySeconds;
    float dampingPercent;
    float defaultSpreadPercent;
    float defaultDistancePercent;
    float preDelayBaseMs;
    float preDelaySpanMs;
    float defaultDepth;
    float defaultDiffusion;
};

constexpr std::array<AlgorithmProfile, 6> kAlgorithmProfiles = {{
    {36.0f, 0.85f, 50.0f, 76.0f, 20.0f, 5.5f, 18.0f, 0.38f, 0.66f},
    {54.0f, 1.40f, 54.0f, 86.0f, 34.0f, 7.0f, 24.0f, 0.50f, 0.74f},
    {72.0f, 2.10f, 40.0f, 94.0f, 48.0f, 9.0f, 30.0f, 0.64f, 0.80f},
    {88.0f, 3.10f, 28.0f, 98.0f, 68.0f, 12.0f, 36.0f, 0.76f, 0.86f},
    {92.0f, 3.85f, 32.0f, 100.0f, 76.0f, 14.0f, 38.0f, 0.84f, 0.90f},
    {76.0f, 2.75f, 34.0f, 100.0f, 58.0f, 10.0f, 32.0f, 0.90f, 0.94f}
}};

inline float clampf(float v, float lo, float hi) noexcept {
    return std::max(lo, std::min(hi, v));
}

inline bool isFiniteFast(float value) noexcept {
    uint32_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    return (bits & 0x7F800000u) != 0x7F800000u;
}

inline float clamp01(float v) noexcept {
    return isFiniteFast(v) ? clampf(v, 0.0f, 1.0f) : 0.0f;
}

inline float limit(float v) noexcept {
    return isFiniteFast(v) ? clampf(v, -1.0f, 1.0f) : 0.0f;
}

inline float softLimitSend(float v) noexcept {
    if (v >= -kCleanSendKnee && v <= kCleanSendKnee) return v;
    if (!isFiniteFast(v)) return 0.0f;
    const float a = std::fabs(v);
    const float excess = a - kCleanSendKnee;
    const float shaped = kCleanSendKnee + kCleanSendSpan * (excess / (kCleanSendSpan + excess));
    return v < 0.0f ? -shaped : shaped;
}

inline float softLimitWet(float v) noexcept {
    if (v >= -kCleanWetKnee && v <= kCleanWetKnee) return v;
    if (!isFiniteFast(v)) return 0.0f;
    const float a = std::fabs(v);
    const float excess = a - kCleanWetKnee;
    const float shaped = kCleanWetKnee + kCleanWetSpan * (excess / (kCleanWetSpan + excess));
    return v < 0.0f ? -shaped : shaped;
}

inline std::size_t clampAlgorithmIndex(int algorithmId) noexcept {
    return static_cast<std::size_t>(std::clamp(algorithmId, 0, static_cast<int>(kAlgorithmProfiles.size()) - 1));
}

inline float mapVolumeToWet(float volumePercent) noexcept {
    return 1.35f * clamp01(volumePercent * 0.01f);
}

inline float mapDistanceToRoom(float distancePercent) noexcept {
    return 0.70f + 0.20f * clamp01(distancePercent * 0.01f);
}

inline float mapSpreadToQ(float spreadPercent) noexcept {
    return 0.70f - 0.65f * clamp01(spreadPercent * 0.01f);
}

} // namespace

PlayFiReverbDsp::PlayFiReverbDsp() noexcept {
    prepare(48000.0);
}

PlayFiReverbDsp::PlayFiReverbDsp(double sampleRate) noexcept {
    prepare(sampleRate);
}

void PlayFiReverbDsp::prepare(double sampleRate) noexcept {
    sampleRate_ = (std::isfinite(sampleRate) && sampleRate >= 8000.0)
        ? std::min(sampleRate, 192000.0)
        : 48000.0;
    fs_ = static_cast<float>(sampleRate_);

    const float k = fs_ / 44100.0f;
    for (std::size_t i = 0; i < ReverbSpec::kCombCount; ++i) {
        combL_[i].init(static_cast<int>(static_cast<float>(kCleanCl[i]) * k));
        combR_[i].init(static_cast<int>(static_cast<float>(kCleanCr[i]) * k));
    }
    for (std::size_t i = 0; i < ReverbSpec::kAllPassCount; ++i) {
        apL_[i].init(static_cast<int>(static_cast<float>(kCleanAl[i]) * k));
        apR_[i].init(static_cast<int>(static_cast<float>(kCleanAr[i]) * k));
    }

    smooth_ = 1.0f - std::exp(-1.0f / (kCleanSmoothSec * fs_));
    qRampDenom_ = kCleanSmoothSec * fs_;
    const float w = kCleanTwoPi * kCleanBandPassHz / fs_;
    bpSinW_ = std::sin(w);
    bpCosW_ = std::cos(w);

    const double hpW0 = static_cast<double>(kCleanTwoPi) * static_cast<double>(kCleanSendHpHz) / sampleRate_;
    const double cosHp = std::cos(hpW0);
    const double sinHp = std::sin(hpW0);
    const double a1q = sinHp / (2.0 * 0.5411961001461970);
    const double a01 = 1.0 + a1q;
    sendHpB01_ = static_cast<float>(((1.0 + cosHp) * 0.5) / a01);
    sendHpB11_ = static_cast<float>(-(1.0 + cosHp) / a01);
    sendHpB21_ = sendHpB01_;
    sendHpA11_ = static_cast<float>((-2.0 * cosHp) / a01);
    sendHpA21_ = static_cast<float>((1.0 - a1q) / a01);
    const double a2q = sinHp / (2.0 * 1.3065629648763764);
    const double a02 = 1.0 + a2q;
    sendHpB02_ = static_cast<float>(((1.0 + cosHp) * 0.5) / a02);
    sendHpB12_ = static_cast<float>(-(1.0 + cosHp) / a02);
    sendHpB22_ = sendHpB02_;
    sendHpA12_ = static_cast<float>((-2.0 * cosHp) / a02);
    sendHpA22_ = static_cast<float>((1.0 - a2q) / a02);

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

void PlayFiReverbDsp::setBandPass() noexcept {
    const float safeQ = std::max(q_, 0.01f);
    const float alpha = bpSinW_ / (2.0f * safeQ);
    const float a0 = 1.0f + alpha;
    b0_ = alpha / a0;
    a1_ = -2.0f * bpCosW_ / a0;
    a2_ = (1.0f - alpha) / a0;
}

void PlayFiReverbDsp::resetDelayStates() noexcept {
    for (auto& c : combL_) c.clear();
    for (auto& c : combR_) c.clear();
    for (auto& a : apL_) a.clear();
    for (auto& a : apR_) a.clear();
    bpL_.clear();
    bpR_.clear();
    sendHp1Z1_ = 0.0f;
    sendHp1Z2_ = 0.0f;
    sendHp2Z1_ = 0.0f;
    sendHp2Z2_ = 0.0f;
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
    const auto& snap = audioSnapshot_;
    targetEnabledMix_ = snap.user.mechanismEnabled ? 1.0f : 0.0f;
    targetWet_ = mapVolumeToWet(snap.user.volumePercent);
    targetRoom_ = mapDistanceToRoom(snap.user.distancePercent);
    targetQ_ = mapSpreadToQ(snap.user.spreadPercent);

    enabledMix_ = targetEnabledMix_;
    wet_ = targetWet_;
    room_ = targetRoom_;
    q_ = targetQ_;
    setBandPass();
}

void PlayFiReverbDsp::setUserParams(const ReverbUserParams& params) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    const std::size_t idx = clampAlgorithmIndex(params.algorithmId);
    const auto& profile = kAlgorithmProfiles[idx];
    userParams_.mechanismEnabled = params.mechanismEnabled;
    userParams_.volumePercent = isFiniteFast(params.volumePercent)
        ? clampf(params.volumePercent, 0.0f, 100.0f)
        : ReverbSpec::kVolumeDefault;
    userParams_.distancePercent = isFiniteFast(params.distancePercent)
        ? clampf(params.distancePercent, 0.0f, 100.0f)
        : ReverbSpec::kDistanceDefault;
    userParams_.spreadPercent = isFiniteFast(params.spreadPercent)
        ? clampf(params.spreadPercent, 0.0f, 100.0f)
        : ReverbSpec::kSpreadDefault;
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
    userParams_.volumePercent = isFiniteFast(volumePercent)
        ? clampf(volumePercent, 0.0f, 100.0f)
        : ReverbSpec::kVolumeDefault;
    userParams_.distancePercent = isFiniteFast(distancePercent)
        ? clampf(distancePercent, 0.0f, 100.0f)
        : profile.defaultDistancePercent;
    userParams_.spreadPercent = isFiniteFast(spreadPercent)
        ? clampf(spreadPercent, 0.0f, 100.0f)
        : profile.defaultSpreadPercent;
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
    userParams_.volumePercent = isFiniteFast(volumePercent)
        ? clampf(volumePercent, 0.0f, 100.0f)
        : ReverbSpec::kVolumeDefault;
    userParams_.distancePercent = isFiniteFast(distancePercent)
        ? clampf(distancePercent, 0.0f, 100.0f)
        : ReverbSpec::kDistanceDefault;
    userParams_.spreadPercent = isFiniteFast(spreadPercent)
        ? clampf(spreadPercent, 0.0f, 100.0f)
        : ReverbSpec::kSpreadDefault;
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
    userParams_.volumePercent = isFiniteFast(volumePercent)
        ? clampf(volumePercent, 0.0f, 100.0f)
        : ReverbSpec::kVolumeDefault;
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setDistancePercent(float distancePercent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.distancePercent = isFiniteFast(distancePercent)
        ? clampf(distancePercent, 0.0f, 100.0f)
        : ReverbSpec::kDistanceDefault;
    publishControlSnapshotLocked();
    writerLock_.clear(std::memory_order_release);
}

void PlayFiReverbDsp::setSpreadPercent(float spreadPercent) noexcept {
    while (writerLock_.test_and_set(std::memory_order_acquire)) {}
    userParams_.spreadPercent = isFiniteFast(spreadPercent)
        ? clampf(spreadPercent, 0.0f, 100.0f)
        : ReverbSpec::kSpreadDefault;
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
    const float w = isFiniteFast(percent) ? clampf(percent, 0.0f, 200.0f) : ReverbSpec::kStereoWidthDefaultPct;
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
    targetWet_ = mapVolumeToWet(snap.user.volumePercent);
    targetRoom_ = mapDistanceToRoom(snap.user.distancePercent);
    targetQ_ = mapSpreadToQ(snap.user.spreadPercent);
}

void PlayFiReverbDsp::process(float* data, int frames, int channels) noexcept {
    if (!prepared_ || data == nullptr || frames <= 0 || channels < 1 || channels > 2) return;
    if (combL_[0].buf.empty()) return;

    if (pendingReset_.exchange(false, std::memory_order_acq_rel)) {
        resetInternal();
    }
    applyPendingParams();

    const bool offSettled = (targetEnabledMix_ <= 1e-6f && enabledMix_ <= 1e-6f);
    const bool zeroWetSettled = (targetWet_ <= 1e-6f && wet_ <= 1e-6f);
    if (offSettled || zeroWetSettled) {
        if (wasActive_) {
            resetDelayStates();
            wasActive_ = false;
        }
        enabledMix_ = targetEnabledMix_;
        wet_ = targetWet_;
        room_ = targetRoom_;
        q_ = targetQ_;
        setBandPass();
        return;
    }

    const float wetT = targetWet_;
    const float roomT = targetRoom_;
    const float qT = targetQ_;
    const float mixT = targetEnabledMix_;

    if (!wasActive_) {
        wet_ = wetT;
        room_ = roomT;
        q_ = qT;
        enabledMix_ = 0.0f;
        setBandPass();
        wasActive_ = true;
    } else if (std::fabs(qT - q_) > 0.0005f) {
        q_ += (qT - q_) * std::min(1.0f, static_cast<float>(frames) / qRampDenom_);
        setBandPass();
    }

    for (int n = 0; n < frames; ++n) {
        wet_ += (wetT - wet_) * smooth_;
        room_ += (roomT - room_) * smooth_;
        enabledMix_ += (mixT - enabledMix_) * smooth_;

        float* f = data + static_cast<std::size_t>(n) * static_cast<std::size_t>(channels);
        const float rawL = f[0];
        const float rawR = (channels == 2) ? f[1] : rawL;
        const float inL = isFiniteFast(rawL) ? rawL : 0.0f;
        const float inR = isFiniteFast(rawR) ? rawR : 0.0f;
        const float monoSum = inL + inR;
        const float hp1 = sendHpB01_ * monoSum + sendHp1Z1_;
        sendHp1Z1_ = sendHpB11_ * monoSum - sendHpA11_ * hp1 + sendHp1Z2_;
        sendHp1Z2_ = sendHpB21_ * monoSum - sendHpA21_ * hp1;
        const float hp2 = sendHpB02_ * hp1 + sendHp2Z1_;
        sendHp2Z1_ = sendHpB12_ * hp1 - sendHpA12_ * hp2 + sendHp2Z2_;
        sendHp2Z2_ = sendHpB22_ * hp1 - sendHpA22_ * hp2;
        if (std::fabs(sendHp1Z1_) < 1e-15f) sendHp1Z1_ = 0.0f;
        if (std::fabs(sendHp1Z2_) < 1e-15f) sendHp1Z2_ = 0.0f;
        if (std::fabs(sendHp2Z1_) < 1e-15f) sendHp2Z1_ = 0.0f;
        if (std::fabs(sendHp2Z2_) < 1e-15f) sendHp2Z2_ = 0.0f;
        const float x = softLimitSend(hp2) * kCleanInputScale;

        float l = 0.0f;
        float r = 0.0f;
        for (std::size_t i = 0; i < ReverbSpec::kCombCount; ++i) {
            l += combL_[i].run(x, room_, kCleanDamp);
            r += combR_[i].run(x, room_, kCleanDamp);
        }
        for (std::size_t i = 0; i < ReverbSpec::kAllPassCount; ++i) {
            l = apL_[i].run(l);
            r = apR_[i].run(r);
        }
        const float wetGain = wet_ * enabledMix_;
        l = softLimitWet(bpL_.run(l, b0_, a1_, a2_) * wetGain);
        r = softLimitWet(bpR_.run(r, b0_, a1_, a2_) * wetGain);

        if (channels == 2) {
            f[0] = limit(inL + l);
            f[1] = limit(inR + r);
        } else {
            f[0] = limit(inL + 0.5f * (l + r));
        }
    }
}

void PlayFiReverbDsp::processBlock(float* interleavedStereo, std::size_t frameCount) noexcept {
    if (interleavedStereo == nullptr || frameCount == 0u) return;
    process(interleavedStereo, static_cast<int>(frameCount), 2);
}

void PlayFiReverbDsp::processStereo(
    const float* inLeft,
    const float* inRight,
    float* outLeft,
    float* outRight,
    std::size_t frameCount
) noexcept {
    if (inLeft == nullptr || inRight == nullptr || outLeft == nullptr || outRight == nullptr || frameCount == 0u) {
        return;
    }
    constexpr std::size_t kChunkFrames = 256;
    std::array<float, kChunkFrames * 2> scratch{};
    std::size_t offset = 0;
    while (offset < frameCount) {
        const std::size_t chunk = std::min(kChunkFrames, frameCount - offset);
        for (std::size_t i = 0; i < chunk; ++i) {
            scratch[i * 2] = inLeft[offset + i];
            scratch[i * 2 + 1] = inRight[offset + i];
        }
        processBlock(scratch.data(), chunk);
        for (std::size_t i = 0; i < chunk; ++i) {
            outLeft[offset + i] = scratch[i * 2];
            outRight[offset + i] = scratch[i * 2 + 1];
        }
        offset += chunk;
    }
}

} // namespace playfi::dsp
