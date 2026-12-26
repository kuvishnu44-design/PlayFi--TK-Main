#include "PlayFiReverbDsp.hpp"

#include <algorithm>
#include <cmath>

namespace playfi::dsp {

namespace {

constexpr double kTwoPi = 6.28318530717958647692;
constexpr float kInvSqrt16 = 0.25f;
constexpr double kLn1000 = 6.907755278982137; // ln(1000) for exact -60 dB RT60 decay

// Continuous 4-stage Early Bloom stereo all-pass lengths at 48 kHz (mutually coprime primes)
constexpr std::array<int, ReverbSpec::kEarlyBloomStages> kErBloomSamplesL = {139, 227, 349, 503};
constexpr std::array<int, ReverbSpec::kEarlyBloomStages> kErBloomSamplesR = {149, 241, 367, 523};
constexpr std::array<double, ReverbSpec::kEarlyBloomStages> kErBloomLfoRatiosL = {0.5317, 0.6429, 0.7681, 0.8933};
constexpr std::array<double, ReverbSpec::kEarlyBloomStages> kErBloomLfoRatiosR = {0.5741, 0.6911, 0.8191, 0.9419};

// Deep 8-stage mutually coprime prime diffuser lengths at 48 kHz (2.2 ms .. 19.1 ms)
constexpr std::array<int, ReverbSpec::kDiffuserStages> kDiffBaseSamplesL = {
    107, 157, 223, 307, 409, 541, 701, 887
};
constexpr std::array<int, ReverbSpec::kDiffuserStages> kDiffBaseSamplesR = {
    113, 167, 239, 331, 439, 571, 733, 919
};
constexpr std::array<double, ReverbSpec::kDiffuserStages> kDiffLfoRatiosL = {
    0.5213, 0.6180, 0.7071, 0.7937, 0.8819, 0.9673, 1.0615, 1.1547
};
constexpr std::array<double, ReverbSpec::kDiffuserStages> kDiffLfoRatiosR = {
    0.5571, 0.6519, 0.7423, 0.8321, 0.9197, 1.0119, 1.1045, 1.2017
};

// 16 coprime prime FDN delay lengths at 48 kHz (spanning 19.5 ms .. 92.5 ms, smooth geometric progression)
constexpr std::array<int, ReverbSpec::kFdnChannels> kFdnBaseSamples48k = {
    937, 1049, 1171, 1307, 1459, 1627, 1811, 2017,
    2243, 2491, 2767, 3067, 3391, 3739, 4099, 4441
};
// Irrational-ratio LFO multipliers so modulation patterns never align or repeat
constexpr std::array<double, ReverbSpec::kFdnChannels> kFdnLfoRatios = {
    0.6180, 0.6742, 0.7321, 0.7931, 0.8541, 0.9165, 0.9798, 1.0417,
    1.1068, 1.1726, 1.2361, 1.3038, 1.3748, 1.4491, 1.5297, 1.6180
};

// 4-stage modulated post-FDN stereo decorrelator primes at 48 kHz
constexpr std::array<int, ReverbSpec::kPostDecorStages> kPostDecorSamplesL = {113, 179, 271, 397};
constexpr std::array<int, ReverbSpec::kPostDecorStages> kPostDecorSamplesR = {131, 209, 311, 443};
constexpr std::array<double, ReverbSpec::kPostDecorStages> kPostDecorLfoRatiosL = {0.4713, 0.5931, 0.7219, 0.8637};
constexpr std::array<double, ReverbSpec::kPostDecorStages> kPostDecorLfoRatiosR = {0.5117, 0.6371, 0.7689, 0.9073};

[[nodiscard]] inline float clampf(float v, float lo, float hi) noexcept {
    if (!std::isfinite(v)) return lo;
    return v < lo ? lo : (v > hi ? hi : v);
}

[[nodiscard]] inline float flushDenormal(float x) noexcept {
    if (!std::isfinite(x) || std::fabs(x) < 1e-18f) return 0.0f;
    return x;
}

[[nodiscard]] inline float softLimitCeiling(float x) noexcept {
    constexpr float kThresh = 0.95f;
    constexpr float kKnee = 0.05f;
    const float ax = std::fabs(x);
    if (ax <= kThresh) return x;
    const float limited = kThresh + kKnee * std::tanh((ax - kThresh) / kKnee);
    return x >= 0.0f ? limited : -limited;
}

inline int scalePrimeDelay(int base48k, double sampleRate) noexcept {
    const double scaled = static_cast<double>(base48k) * (sampleRate / 48000.0);
    int n = static_cast<int>(std::llround(scaled));
    if (n < 17) n = 17;
    if ((n & 1) == 0) n += 1;
    return n;
}

// Orthogonal signed-permuted 16-channel normalized Walsh-Hadamard Transform (lossless, zero axial ringing)
inline void applyPermutedHadamard16(std::array<float, 16>& v) noexcept {
    std::array<float, 16> t{};
    // Stage 1
    for (int i = 0; i < 16; i += 2) {
        t[i]     = v[i] + v[i + 1];
        t[i + 1] = v[i] - v[i + 1];
    }
    // Stage 2
    for (int i = 0; i < 16; i += 4) {
        v[i]     = t[i] + t[i + 2];
        v[i + 1] = t[i + 1] + t[i + 3];
        v[i + 2] = t[i] - t[i + 2];
        v[i + 3] = t[i + 1] - t[i + 3];
    }
    // Stage 3
    for (int i = 0; i < 16; i += 8) {
        for (int j = 0; j < 4; ++j) {
            t[i + j]     = v[i + j] + v[i + j + 4];
            t[i + j + 4] = v[i + j] - v[i + j + 4];
        }
    }
    // Stage 4 + signed cyclic permutation (preserves P^T P = I while eliminating modal lock-in)
    for (int j = 0; j < 8; ++j) {
        const float hLo = (t[j] + t[j + 8]) * kInvSqrt16;
        const float hHi = (t[j] - t[j + 8]) * kInvSqrt16;
        const int dstLo = (j + 1) & 15;
        const int dstHi = (j + 9) & 15;
        v[dstLo] = (j & 1) ? -hLo : hLo;
        v[dstHi] = (j & 1) ? hHi : -hHi;
    }
}

} // namespace

PlayFiReverbDsp::PlayFiReverbDsp() {
    prepare(48000.0);
}

PlayFiReverbDsp::PlayFiReverbDsp(double sampleRate) {
    prepare(sampleRate);
}

void PlayFiReverbDsp::prepare(double sampleRate) {
    sampleRate_ = std::clamp(sampleRate, 8000.0, 192000.0);

    paramSmoothAlpha_ = static_cast<float>(1.0 - std::exp(-1.0 / (sampleRate_ * 0.018)));
    fastSmoothAlpha_ = static_cast<float>(1.0 - std::exp(-1.0 / (sampleRate_ * 0.012)));

    const std::size_t maxPreDelaySamples =
        static_cast<std::size_t>(std::ceil(sampleRate_ * 0.105)) + 16;
    preDelayL_.allocate(maxPreDelaySamples);
    preDelayR_.allocate(maxPreDelaySamples);

    // Gentle 72 Hz 1st-order bilinear HPF on reverb send only (full 150 Hz - 20 kHz passes cleanly)
    const double sendHpFc = std::min(72.0, sampleRate_ * 0.15);
    const double gHp = std::tan(kTwoPi * 0.5 * sendHpFc / sampleRate_);
    sendHpGainNorm_ = static_cast<float>(1.0 / (1.0 + gHp));
    sendHpCoeffA_ = static_cast<float>((1.0 - gHp) / (1.0 + gHp));

    // Gentle ~3.8 kHz LPF on early bloom cloud for soft onset without harsh transient click
    const double erFc = std::min(3800.0, sampleRate_ * 0.40);
    erSoftLpCoeff_ = static_cast<float>(1.0 - std::exp(-kTwoPi * erFc / sampleRate_));

    // 4-stage continuous Early Bloom all-pass cloud
    const std::size_t diffMargin = static_cast<std::size_t>(std::ceil(sampleRate_ * 0.002)) + 32;
    for (std::size_t s = 0; s < ReverbSpec::kEarlyBloomStages; ++s) {
        const int dL = scalePrimeDelay(kErBloomSamplesL[s], sampleRate_);
        const int dR = scalePrimeDelay(kErBloomSamplesR[s], sampleRate_);
        erBloomL_[s].baseDelaySamples = static_cast<std::size_t>(dL);
        erBloomR_[s].baseDelaySamples = static_cast<std::size_t>(dR);
        erBloomL_[s].allocate(static_cast<std::size_t>(dL) + diffMargin);
        erBloomR_[s].allocate(static_cast<std::size_t>(dR) + diffMargin);
        erBloomLfoPhaseL_[s] = static_cast<float>(kTwoPi * (static_cast<double>(s) / 4.0));
        erBloomLfoPhaseR_[s] = static_cast<float>(kTwoPi * ((static_cast<double>(s) + 0.5) / 4.0));
    }

    // Deep 8-stage stereo diffusion network
    for (std::size_t s = 0; s < ReverbSpec::kDiffuserStages; ++s) {
        const int dL = scalePrimeDelay(kDiffBaseSamplesL[s], sampleRate_);
        const int dR = scalePrimeDelay(kDiffBaseSamplesR[s], sampleRate_);
        diffL_[s].baseDelaySamples = static_cast<std::size_t>(dL);
        diffR_[s].baseDelaySamples = static_cast<std::size_t>(dR);
        diffL_[s].allocate(static_cast<std::size_t>(dL) + diffMargin);
        diffR_[s].allocate(static_cast<std::size_t>(dR) + diffMargin);
        diffLfoPhaseL_[s] = static_cast<float>(kTwoPi * (static_cast<double>(s) / 8.0));
        diffLfoPhaseR_[s] = static_cast<float>(kTwoPi * ((static_cast<double>(s) + 0.5) / 8.0));
    }

    // 16-channel size-scalable modulated FDN
    const std::size_t modMargin = static_cast<std::size_t>(std::ceil(sampleRate_ * 0.004)) + 16;
    for (std::size_t c = 0; c < ReverbSpec::kFdnChannels; ++c) {
        const int len = scalePrimeDelay(kFdnBaseSamples48k[c], sampleRate_);
        const std::size_t maxScaled = static_cast<std::size_t>(std::ceil(static_cast<double>(len) * 1.32)) + modMargin;
        fdnLines_[c].baseDelaySamples = static_cast<std::size_t>(len);
        fdnLines_[c].allocate(maxScaled);
        fdnDelaySec_[c] = static_cast<float>(static_cast<double>(len) / sampleRate_);
        fdnLfoPhase_[c] = static_cast<float>(kTwoPi * (static_cast<double>(c) / 16.0));
    }
    fdnLfHpCoeff_ = static_cast<float>(std::exp(-kTwoPi * 48.0 / sampleRate_));

    // 4-stage modulated post-FDN stereo decorrelation
    for (std::size_t s = 0; s < ReverbSpec::kPostDecorStages; ++s) {
        const int dL = scalePrimeDelay(kPostDecorSamplesL[s], sampleRate_);
        const int dR = scalePrimeDelay(kPostDecorSamplesR[s], sampleRate_);
        postDecorL_[s].baseDelaySamples = static_cast<std::size_t>(dL);
        postDecorR_[s].baseDelaySamples = static_cast<std::size_t>(dR);
        postDecorL_[s].allocate(static_cast<std::size_t>(dL) + diffMargin);
        postDecorR_[s].allocate(static_cast<std::size_t>(dR) + diffMargin);
        postDecorLfoPhaseL_[s] = static_cast<float>(kTwoPi * (static_cast<double>(s) / 4.0));
        postDecorLfoPhaseR_[s] = static_cast<float>(kTwoPi * ((static_cast<double>(s) + 0.5) / 4.0));
    }

    outDcHpCoeff_ = static_cast<float>(std::exp(-kTwoPi * 18.0 / sampleRate_));
    ceilingReleaseAlpha_ = static_cast<float>(1.0 - std::exp(-1.0 / (sampleRate_ * 0.080)));

    prepared_ = true;
    hasProcessedAnyBlock_ = false;
    updateMappedInternalFromDistance();
    updateTargets();
    snapSmoothingToTargets();
    reset();
}

void PlayFiReverbDsp::reset() noexcept {
    preDelayL_.clear();
    preDelayR_.clear();
    erSoftLpStateL_ = 0.0f;
    erSoftLpStateR_ = 0.0f;

    sendHpPrevInL_ = 0.0f;
    sendHpPrevInR_ = 0.0f;
    sendHpStateL_ = 0.0f;
    sendHpStateR_ = 0.0f;

    for (std::size_t s = 0; s < ReverbSpec::kEarlyBloomStages; ++s) {
        erBloomL_[s].clear();
        erBloomR_[s].clear();
    }
    for (std::size_t s = 0; s < ReverbSpec::kDiffuserStages; ++s) {
        diffL_[s].clear();
        diffR_[s].clear();
    }
    for (std::size_t c = 0; c < ReverbSpec::kFdnChannels; ++c) {
        fdnLines_[c].clear();
        fdnDampLpState_[c] = 0.0f;
        fdnLfHpState_[c] = 0.0f;
    }
    for (std::size_t s = 0; s < ReverbSpec::kPostDecorStages; ++s) {
        postDecorL_[s].clear();
        postDecorR_[s].clear();
    }
    outAirStateL_ = 0.0f;
    outAirStateR_ = 0.0f;
    outDcStateL_ = 0.0f;
    outDcStateR_ = 0.0f;
    ceilingGain_ = 1.0f;
    reverbWasActive_ = false;
    denormalFlushCounter_ = 0;
}

void PlayFiReverbDsp::cleanup() noexcept {
    reset();
    preDelayL_.release();
    preDelayR_.release();
    for (auto& e : erBloomL_) e.release();
    for (auto& e : erBloomR_) e.release();
    for (auto& d : diffL_) d.release();
    for (auto& d : diffR_) d.release();
    for (auto& f : fdnLines_) f.release();
    for (auto& p : postDecorL_) p.release();
    for (auto& p : postDecorR_) p.release();
    prepared_ = false;
}

void PlayFiReverbDsp::setUserParams(const ReverbUserParams& params) noexcept {
    userParams_.mechanismEnabled = params.mechanismEnabled;
    userParams_.volumePercent = clampf(params.volumePercent, ReverbSpec::kVolumeMin, ReverbSpec::kVolumeMax);
    userParams_.distancePercent = clampf(params.distancePercent, ReverbSpec::kDistanceMin, ReverbSpec::kDistanceMax);
    userParams_.spreadPercent = clampf(params.spreadPercent, ReverbSpec::kSpreadMin, ReverbSpec::kSpreadMax);
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    internalParams_.stereoWidthPercent = clampf(userParams_.spreadPercent * 2.0f, ReverbSpec::kStereoWidthMinPct, ReverbSpec::kStereoWidthMaxPct);
    updateMappedInternalFromDistance();
    updateTargets();
}

void PlayFiReverbDsp::setMechanismEnabled(bool enabled) noexcept {
    userParams_.mechanismEnabled = enabled;
    updateTargets();
}

void PlayFiReverbDsp::setVolumePercent(float volumePercent) noexcept {
    userParams_.volumePercent = clampf(volumePercent, ReverbSpec::kVolumeMin, ReverbSpec::kVolumeMax);
    internalParams_.wetDryMixPercent = userParams_.volumePercent;
    updateTargets();
}

void PlayFiReverbDsp::setDistancePercent(float distancePercent) noexcept {
    userParams_.distancePercent = clampf(distancePercent, ReverbSpec::kDistanceMin, ReverbSpec::kDistanceMax);
    updateMappedInternalFromDistance();
    updateTargets();
}

void PlayFiReverbDsp::setSpreadPercent(float spreadPercent) noexcept {
    userParams_.spreadPercent = clampf(spreadPercent, ReverbSpec::kSpreadMin, ReverbSpec::kSpreadMax);
    internalParams_.stereoWidthPercent = clampf(userParams_.spreadPercent * 2.0f, ReverbSpec::kStereoWidthMinPct, ReverbSpec::kStereoWidthMaxPct);
    updateTargets();
}

void PlayFiReverbDsp::setDecayTimeSeconds(float seconds) noexcept {
    internalParams_.decayTimeSeconds = clampf(seconds, ReverbSpec::kDecayTimeMinSec, ReverbSpec::kDecayTimeMaxSec);
    updateTargets();
}

void PlayFiReverbDsp::setPreDelayMs(float milliseconds) noexcept {
    internalParams_.preDelayMs = clampf(milliseconds, ReverbSpec::kPreDelayMinMs, ReverbSpec::kPreDelayMaxMs);
    updateTargets();
}

void PlayFiReverbDsp::setDiffusionPercent(float percent) noexcept {
    internalParams_.diffusionPercent = clampf(percent, ReverbSpec::kDiffusionMinPct, ReverbSpec::kDiffusionMaxPct);
    updateTargets();
}

void PlayFiReverbDsp::setSizePercent(float percent) noexcept {
    internalParams_.sizePercent = clampf(percent, ReverbSpec::kSizeMinPct, ReverbSpec::kSizeMaxPct);
    updateTargets();
}

void PlayFiReverbDsp::setDampingPercent(float percent) noexcept {
    internalParams_.dampingPercent = clampf(percent, ReverbSpec::kDampingMinPct, ReverbSpec::kDampingMaxPct);
    updateTargets();
}

void PlayFiReverbDsp::setStereoWidthPercent(float percent) noexcept {
    const float clamped = clampf(percent, ReverbSpec::kStereoWidthMinPct, ReverbSpec::kStereoWidthMaxPct);
    internalParams_.stereoWidthPercent = clamped;
    userParams_.spreadPercent = clampf(clamped * 0.5f, ReverbSpec::kSpreadMin, ReverbSpec::kSpreadMax);
    updateTargets();
}

void PlayFiReverbDsp::setModulationDepthPercent(float percent) noexcept {
    internalParams_.modulationDepthPercent = clampf(percent, ReverbSpec::kModDepthMinPct, ReverbSpec::kModDepthMaxPct);
    updateTargets();
}

void PlayFiReverbDsp::setModulationRateHz(float hz) noexcept {
    internalParams_.modulationRateHz = clampf(hz, ReverbSpec::kModRateMinHz, ReverbSpec::kModRateMaxHz);
    updateTargets();
}

void PlayFiReverbDsp::setWetDryMixPercent(float percent) noexcept {
    const float clamped = clampf(percent, ReverbSpec::kWetDryMinPct, ReverbSpec::kWetDryMaxPct);
    userParams_.volumePercent = clamped;
    internalParams_.wetDryMixPercent = clamped;
    updateTargets();
}

void PlayFiReverbDsp::updateMappedInternalFromDistance() noexcept {
    const double d = static_cast<double>(userParams_.distancePercent) * 0.01;
    internalParams_.decayTimeSeconds = clampf(
        static_cast<float>(0.45 + 5.55 * std::pow(d, 1.30)),
        ReverbSpec::kDecayTimeMinSec,
        ReverbSpec::kDecayTimeMaxSec);
    internalParams_.preDelayMs = clampf(
        static_cast<float>(2.0 + 56.0 * std::pow(d, 1.25)),
        ReverbSpec::kPreDelayMinMs,
        ReverbSpec::kPreDelayMaxMs);
    internalParams_.diffusionPercent = clampf(
        static_cast<float>(55.0 + 45.0 * std::pow(d, 0.60)),
        ReverbSpec::kDiffusionMinPct,
        ReverbSpec::kDiffusionMaxPct);
    internalParams_.sizePercent = clampf(
        static_cast<float>(24.0 + 76.0 * std::pow(d, 0.85)),
        ReverbSpec::kSizeMinPct,
        ReverbSpec::kSizeMaxPct);
    internalParams_.dampingPercent = clampf(
        static_cast<float>(12.0 + 68.0 * std::pow(d, 1.05)),
        ReverbSpec::kDampingMinPct,
        ReverbSpec::kDampingMaxPct);
}

void PlayFiReverbDsp::updateTargets() noexcept {
    const float volNorm = clampf(internalParams_.wetDryMixPercent * 0.01f, 0.0f, 1.0f);
    const bool active = userParams_.mechanismEnabled && volNorm > 0.00001f;
    targetMechanismMix_ = active ? 1.0f : 0.0f;

    const float distNorm = clampf(userParams_.distancePercent * 0.01f, 0.0f, 1.0f);
    targetWetGain_ = active
        ? std::pow(volNorm, 0.95f) * 1.12f * (0.80f + 0.44f * distNorm)
        : 0.0f;
    targetDryGain_ = active
        ? (1.0f - 0.20f * distNorm * std::sqrt(volNorm))
        : 1.0f;

    targetWidthNorm_ = clampf(internalParams_.stereoWidthPercent * 0.01f, 0.0f, 2.0f);
    targetPreDelaySamples_ = static_cast<float>(
        std::clamp(static_cast<double>(internalParams_.preDelayMs) * 0.001 * sampleRate_, 1.0, sampleRate_ * 0.102));

    // Diffusion [0%..100%] -> all-pass coefficient [0.0..0.69] for ultra-smooth cloud density
    const float diffNorm = clampf(internalParams_.diffusionPercent * 0.01f, 0.0f, 1.0f);
    targetDiffusionCoeff_ = 0.69f * std::sqrt(diffNorm);

    // Reverb Size [0%..100%] -> FDN delay scale [0.56x .. 1.30x]
    const float sizeNorm = clampf(internalParams_.sizePercent * 0.01f, 0.0f, 1.0f);
    targetSizeScale_ = 0.56f + 0.74f * sizeNorm;

    targetDecayTimeSec_ = clampf(internalParams_.decayTimeSeconds, ReverbSpec::kDecayTimeMinSec, ReverbSpec::kDecayTimeMaxSec);
    targetDampingNorm_ = clampf(internalParams_.dampingPercent * 0.01f, 0.0f, 1.0f);

    // Atmospheric distance air-absorption LPF on wet output (~23.5 kHz close -> ~5.6 kHz far)
    const double airWeight = std::clamp(0.65 * static_cast<double>(distNorm) + 0.35 * static_cast<double>(targetDampingNorm_), 0.0, 1.0);
    const double airCutoffHz = std::min(24000.0 * std::pow(0.24, airWeight), sampleRate_ * 0.47);
    targetAirLpCoeff_ = static_cast<float>(std::clamp(1.0 - std::exp(-kTwoPi * airCutoffHz / sampleRate_), 0.05, 0.96));

    // Soft diffused early bloom blends invisibly into the lush FDN tail
    const float tailGainComp = 1.0f / (0.85f + 0.16f * std::sqrt(targetDecayTimeSec_));
    targetErMix_ = 0.72f - 0.22f * distNorm;
    targetLateMix_ = (0.46f + 0.58f * distNorm) * tailGainComp;

    targetModDepthNorm_ = clampf(internalParams_.modulationDepthPercent * 0.01f, 0.0f, 0.02f);
    targetModRateHz_ = clampf(internalParams_.modulationRateHz, ReverbSpec::kModRateMinHz, ReverbSpec::kModRateMaxHz);
}

void PlayFiReverbDsp::updateLoopDecayAndDamping() noexcept {
    lastAppliedDecaySec_ = smoothDecayTimeSec_;
    lastAppliedSizeScale_ = smoothSizeScale_;
    lastAppliedDampingNorm_ = smoothDampingNorm_;

    const double invDecay = 1.0 / static_cast<double>(smoothDecayTimeSec_);
    const double sScale = static_cast<double>(smoothSizeScale_);
    // Delay-normalized two-band decay ratio:
    // HF decays smoothly ~1.05x .. 6.2x faster than mid-band (preventing metallic treble buzz while keeping 18 kHz alive at low damping)
    const double hfExtraRatio = 0.02 + 9.0 * std::pow(static_cast<double>(smoothDampingNorm_), 2.0);

    for (std::size_t c = 0; c < ReverbSpec::kFdnChannels; ++c) {
        const double delaySec = static_cast<double>(fdnDelaySec_[c]) * sScale;
        const double gDc = std::exp(-kLn1000 * delaySec * invDecay);
        const double r = std::pow(gDc, hfExtraRatio);
        const double p = std::clamp((1.0 - r) / (1.0 + r), 0.0, 0.86);
        fdnDecayGains_[c] = static_cast<float>(gDc);
        fdnChannelDampCoeff_[c] = static_cast<float>(p);
    }
}

void PlayFiReverbDsp::snapSmoothingToTargets() noexcept {
    smoothMechanismMix_ = targetMechanismMix_;
    smoothWetGain_ = targetWetGain_;
    smoothDryGain_ = targetDryGain_;
    smoothWidthNorm_ = targetWidthNorm_;
    smoothPreDelaySamples_ = targetPreDelaySamples_;
    smoothDiffusionCoeff_ = targetDiffusionCoeff_;
    smoothSizeScale_ = targetSizeScale_;
    smoothDampingNorm_ = targetDampingNorm_;
    smoothAirLpCoeff_ = targetAirLpCoeff_;
    smoothErMix_ = targetErMix_;
    smoothLateMix_ = targetLateMix_;
    smoothDecayTimeSec_ = targetDecayTimeSec_;
    smoothModDepthNorm_ = targetModDepthNorm_;
    smoothModRateHz_ = targetModRateHz_;
    updateLoopDecayAndDamping();
}

void PlayFiReverbDsp::flushDenormals() noexcept {
    sendHpPrevInL_ = flushDenormal(sendHpPrevInL_);
    sendHpPrevInR_ = flushDenormal(sendHpPrevInR_);
    sendHpStateL_ = flushDenormal(sendHpStateL_);
    sendHpStateR_ = flushDenormal(sendHpStateR_);
    erSoftLpStateL_ = flushDenormal(erSoftLpStateL_);
    erSoftLpStateR_ = flushDenormal(erSoftLpStateR_);
    outAirStateL_ = flushDenormal(outAirStateL_);
    outAirStateR_ = flushDenormal(outAirStateR_);
    outDcStateL_ = flushDenormal(outDcStateL_);
    outDcStateR_ = flushDenormal(outDcStateR_);
    for (std::size_t c = 0; c < ReverbSpec::kFdnChannels; ++c) {
        fdnDampLpState_[c] = flushDenormal(fdnDampLpState_[c]);
        fdnLfHpState_[c] = flushDenormal(fdnLfHpState_[c]);
    }
}

void PlayFiReverbDsp::processBlock(float* interleavedStereo, std::size_t frameCount) noexcept {
    if (!prepared_ || interleavedStereo == nullptr || frameCount == 0) return;

    if (!hasProcessedAnyBlock_) {
        hasProcessedAnyBlock_ = true;
        snapSmoothingToTargets();
    }

    if (targetMechanismMix_ <= 0.0f && smoothMechanismMix_ < 0.0005f) {
        smoothMechanismMix_ = 0.0f;
        if (reverbWasActive_) {
            reset();
        }
        return;
    }
    reverbWasActive_ = true;

    const float pA = paramSmoothAlpha_;
    const float fA = fastSmoothAlpha_;
    const double twoPiOverSr = kTwoPi / sampleRate_;
    const float maxModSamples = static_cast<float>(sampleRate_ * 0.0014);
    const float hpA = sendHpCoeffA_;
    const float hpG = sendHpGainNorm_;

    std::array<float, ReverbSpec::kFdnChannels> fdnRead{};
    std::array<float, ReverbSpec::kFdnChannels> fdnMixed{};

    for (std::size_t i = 0; i < frameCount; ++i) {
        smoothMechanismMix_ += (targetMechanismMix_ - smoothMechanismMix_) * fA;
        smoothWetGain_ += (targetWetGain_ - smoothWetGain_) * fA;
        smoothDryGain_ += (targetDryGain_ - smoothDryGain_) * fA;
        smoothWidthNorm_ += (targetWidthNorm_ - smoothWidthNorm_) * pA;
        smoothPreDelaySamples_ += (targetPreDelaySamples_ - smoothPreDelaySamples_) * pA;
        smoothDiffusionCoeff_ += (targetDiffusionCoeff_ - smoothDiffusionCoeff_) * pA;
        smoothSizeScale_ += (targetSizeScale_ - smoothSizeScale_) * pA;
        smoothDampingNorm_ += (targetDampingNorm_ - smoothDampingNorm_) * pA;
        smoothAirLpCoeff_ += (targetAirLpCoeff_ - smoothAirLpCoeff_) * pA;
        smoothErMix_ += (targetErMix_ - smoothErMix_) * pA;
        smoothLateMix_ += (targetLateMix_ - smoothLateMix_) * pA;
        smoothDecayTimeSec_ += (targetDecayTimeSec_ - smoothDecayTimeSec_) * pA;
        smoothModDepthNorm_ += (targetModDepthNorm_ - smoothModDepthNorm_) * pA;
        smoothModRateHz_ += (targetModRateHz_ - smoothModRateHz_) * pA;

        if (std::fabs(smoothDecayTimeSec_ - lastAppliedDecaySec_) > 0.002f ||
            std::fabs(smoothSizeScale_ - lastAppliedSizeScale_) > 0.001f ||
            std::fabs(smoothDampingNorm_ - lastAppliedDampingNorm_) > 0.001f) {
            updateLoopDecayAndDamping();
        }

        const float rawL = interleavedStereo[i * 2];
        const float rawR = interleavedStereo[i * 2 + 1];
        const float dryL = std::isfinite(rawL) ? rawL : 0.0f;
        const float dryR = std::isfinite(rawR) ? rawR : 0.0f;

        // 1. Full-range reverb send (150 Hz - 20 kHz, NO fixed crossover) with gentle 72 Hz bilinear HPF
        const float sendRawL = dryL * smoothMechanismMix_;
        const float sendRawR = dryR * smoothMechanismMix_;
        const float sendL = hpA * sendHpStateL_ + hpG * (sendRawL - sendHpPrevInL_);
        const float sendR = hpA * sendHpStateR_ + hpG * (sendRawR - sendHpPrevInR_);
        sendHpPrevInL_ = sendRawL;
        sendHpPrevInR_ = sendRawR;
        sendHpStateL_ = sendL;
        sendHpStateR_ = sendR;

        // 2. Smoothly interpolated stereo pre-delay (single clean path to diffuser; no slapback split)
        preDelayL_.write(sendL);
        preDelayR_.write(sendR);
        const float latePreL = preDelayL_.readLinear(smoothPreDelaySamples_);
        const float latePreR = preDelayR_.readLinear(smoothPreDelaySamples_);
        const float bridgeDelay = std::max(1.0f, smoothPreDelaySamples_ * 0.38f);
        const float erFeedL = preDelayL_.readLinear(bridgeDelay);
        const float erFeedR = preDelayR_.readLinear(bridgeDelay);

        // 3. Continuous 4-stage Early Bloom all-pass cloud (ZERO discrete reflection taps)
        erSoftLpStateL_ += erSoftLpCoeff_ * (erFeedL - erSoftLpStateL_);
        erSoftLpStateR_ += erSoftLpCoeff_ * (erFeedR - erSoftLpStateR_);
        float ebL = erSoftLpStateL_;
        float ebR = erSoftLpStateR_;
        const float diffModAmp = std::min(static_cast<float>(sampleRate_ * 0.00024), 12.0f * smoothModDepthNorm_ * 100.0f);
        const float gBloom = std::max(0.45f, smoothDiffusionCoeff_ * 0.92f);

        for (std::size_t s = 0; s < ReverbSpec::kEarlyBloomStages; ++s) {
            erBloomLfoPhaseL_[s] += static_cast<float>(twoPiOverSr * static_cast<double>(smoothModRateHz_) * kErBloomLfoRatiosL[s]);
            if (erBloomLfoPhaseL_[s] >= static_cast<float>(kTwoPi)) erBloomLfoPhaseL_[s] -= static_cast<float>(kTwoPi);
            erBloomLfoPhaseR_[s] += static_cast<float>(twoPiOverSr * static_cast<double>(smoothModRateHz_) * kErBloomLfoRatiosR[s]);
            if (erBloomLfoPhaseR_[s] >= static_cast<float>(kTwoPi)) erBloomLfoPhaseR_[s] -= static_cast<float>(kTwoPi);

            const float tL = (s & 1) != 0
                ? erBloomL_[s].readCubicHermite(static_cast<float>(erBloomL_[s].baseDelaySamples) + diffModAmp * std::sin(erBloomLfoPhaseL_[s]))
                : erBloomL_[s].buffer[(erBloomL_[s].writeIndex - erBloomL_[s].baseDelaySamples) & erBloomL_[s].mask];
            const float tR = (s & 1) != 0
                ? erBloomR_[s].readCubicHermite(static_cast<float>(erBloomR_[s].baseDelaySamples) + diffModAmp * std::sin(erBloomLfoPhaseR_[s]))
                : erBloomR_[s].buffer[(erBloomR_[s].writeIndex - erBloomR_[s].baseDelaySamples) & erBloomR_[s].mask];
            const float vL = ebL - gBloom * tL;
            const float vR = ebR - gBloom * tR;
            erBloomL_[s].write(vL);
            erBloomR_[s].write(vR);
            const float yL = tL + gBloom * vL;
            const float yR = tR + gBloom * vR;

            // Continuous cross-stereo rotation melts early energy into an enveloping cloud
            constexpr float kEbC = 0.9659258f; // cos(15 deg)
            constexpr float kEbS = 0.2588190f; // sin(15 deg)
            if ((s & 1) == 0) {
                ebL = yL * kEbC + yR * kEbS;
                ebR = yR * kEbC - yL * kEbS;
            } else {
                ebL = yL * kEbC - yR * kEbS;
                ebR = yR * kEbC + yL * kEbS;
            }
        }

        // 4. Deep 8-stage modulated cross-coupled stereo all-pass diffusion network
        float xL = latePreL;
        float xR = latePreR;
        const float gDiff = smoothDiffusionCoeff_;

        for (std::size_t s = 0; s < ReverbSpec::kDiffuserStages; ++s) {
            diffLfoPhaseL_[s] += static_cast<float>(twoPiOverSr * static_cast<double>(smoothModRateHz_) * kDiffLfoRatiosL[s]);
            if (diffLfoPhaseL_[s] >= static_cast<float>(kTwoPi)) diffLfoPhaseL_[s] -= static_cast<float>(kTwoPi);
            diffLfoPhaseR_[s] += static_cast<float>(twoPiOverSr * static_cast<double>(smoothModRateHz_) * kDiffLfoRatiosR[s]);
            if (diffLfoPhaseR_[s] >= static_cast<float>(kTwoPi)) diffLfoPhaseR_[s] -= static_cast<float>(kTwoPi);

            const float tapL = (s & 1) != 0
                ? diffL_[s].readCubicHermite(static_cast<float>(diffL_[s].baseDelaySamples) + diffModAmp * std::sin(diffLfoPhaseL_[s]))
                : diffL_[s].buffer[(diffL_[s].writeIndex - diffL_[s].baseDelaySamples) & diffL_[s].mask];
            const float tapR = (s & 1) != 0
                ? diffR_[s].readCubicHermite(static_cast<float>(diffR_[s].baseDelaySamples) + diffModAmp * std::sin(diffLfoPhaseR_[s]))
                : diffR_[s].buffer[(diffR_[s].writeIndex - diffR_[s].baseDelaySamples) & diffR_[s].mask];

            const float vL = xL - gDiff * tapL;
            const float vR = xR - gDiff * tapR;
            diffL_[s].write(vL);
            diffR_[s].write(vR);

            const float yL = tapL + gDiff * vL;
            const float yR = tapR + gDiff * vR;

            if (s == 1 || s == 5) {
                constexpr float kCrossC = 0.9612617f; // cos(16 deg)
                constexpr float kCrossS = 0.2756374f; // sin(16 deg)
                xL = yL * kCrossC + yR * kCrossS;
                xR = yR * kCrossC - yL * kCrossS;
            } else if (s == 3 || s == 7) {
                constexpr float kCrossC = 0.9455186f; // cos(-19 deg)
                constexpr float kCrossS = -0.3255682f; // sin(-19 deg)
                xL = yL * kCrossC + yR * kCrossS;
                xR = yR * kCrossC - yL * kCrossS;
            } else {
                xL = yL;
                xR = yR;
            }
        }

        // Smoothly diffused Early Cloud merges pre-bloom eb + full 8-stage diffused cloud xL/xR
        const float earlyDiffusedL = 0.62f * ebL + 0.68f * xL;
        const float earlyDiffusedR = 0.62f * ebR + 0.68f * xR;

        // 5. Size-scalable 16-channel modulated Feedback Delay Network (FDN)
        const float modDepth = smoothModDepthNorm_;
        const float rateHz = smoothModRateHz_;
        const float sizeScale = smoothSizeScale_;
        for (std::size_t c = 0; c < ReverbSpec::kFdnChannels; ++c) {
            fdnLfoPhase_[c] += static_cast<float>(twoPiOverSr * static_cast<double>(rateHz) * kFdnLfoRatios[c]);
            if (fdnLfoPhase_[c] >= static_cast<float>(kTwoPi)) {
                fdnLfoPhase_[c] -= static_cast<float>(kTwoPi);
            }
            const float scaledLen = static_cast<float>(fdnLines_[c].baseDelaySamples) * sizeScale;
            const float excursion = std::min(scaledLen * modDepth, maxModSamples);
            const float modDelay = scaledLen + excursion * std::sin(fdnLfoPhase_[c]);
            fdnRead[c] = fdnLines_[c].readCubicHermite(modDelay);
        }

        // Orthogonal signed-permuted 16x16 Walsh-Hadamard feedback matrix
        fdnMixed = fdnRead;
        applyPermutedHadamard16(fdnMixed);

        // Inject diffused stereo energy orthogonally into all 16 FDN channels with per-channel normalized damping
        const float inMid = 0.5f * (xL + xR);
        const float inSide = 0.5f * (xL - xR);

        for (std::size_t c = 0; c < ReverbSpec::kFdnChannels; ++c) {
            const float sSign = (c & 1) == 0 ? 1.0f : -1.0f;
            const float qSign = (c & 2) == 0 ? 1.0f : -1.0f;
            const float inj = (inMid * qSign + sSign * inSide) * kInvSqrt16;

            const float loopSig = fdnMixed[c] * fdnDecayGains_[c];
            const float pC = fdnChannelDampCoeff_[c];
            fdnDampLpState_[c] = (1.0f - pC) * loopSig + pC * fdnDampLpState_[c];
            float damped = fdnDampLpState_[c];

            fdnLfHpState_[c] = fdnLfHpCoeff_ * fdnLfHpState_[c] + (1.0f - fdnLfHpCoeff_) * damped;
            damped -= fdnLfHpState_[c];

            fdnLines_[c].write(damped + inj);
        }

        // 6. Orthogonal stereo output tap extraction from 16 channels (matched gain)
        const float sumL =
            (fdnRead[0] + fdnRead[1] - fdnRead[2] - fdnRead[3]) +
            (fdnRead[4] - fdnRead[5] + fdnRead[6] - fdnRead[7]) -
            (fdnRead[8] + fdnRead[9] - fdnRead[10] - fdnRead[11]) +
            (fdnRead[12] - fdnRead[13] + fdnRead[14] - fdnRead[15]);
        const float sumR =
            (fdnRead[0] - fdnRead[1] + fdnRead[2] - fdnRead[3]) -
            (fdnRead[4] + fdnRead[5] - fdnRead[6] - fdnRead[7]) +
            (fdnRead[8] - fdnRead[9] + fdnRead[10] - fdnRead[11]) -
            (fdnRead[12] + fdnRead[13] - fdnRead[14] - fdnRead[15]);
        float lateL = 0.50f * sumL;
        float lateR = 0.50f * sumR;

        // 7. 4-stage modulated post-FDN stereo decorrelation all-pass filters
        constexpr float kPostDecorG = 0.44f;
        for (std::size_t s = 0; s < ReverbSpec::kPostDecorStages; ++s) {
            postDecorLfoPhaseL_[s] += static_cast<float>(twoPiOverSr * static_cast<double>(rateHz) * kPostDecorLfoRatiosL[s]);
            if (postDecorLfoPhaseL_[s] >= static_cast<float>(kTwoPi)) postDecorLfoPhaseL_[s] -= static_cast<float>(kTwoPi);
            postDecorLfoPhaseR_[s] += static_cast<float>(twoPiOverSr * static_cast<double>(rateHz) * kPostDecorLfoRatiosR[s]);
            if (postDecorLfoPhaseR_[s] >= static_cast<float>(kTwoPi)) postDecorLfoPhaseR_[s] -= static_cast<float>(kTwoPi);

            const float tL = (s & 1) != 0
                ? postDecorL_[s].readCubicHermite(static_cast<float>(postDecorL_[s].baseDelaySamples) + diffModAmp * std::sin(postDecorLfoPhaseL_[s]))
                : postDecorL_[s].buffer[(postDecorL_[s].writeIndex - postDecorL_[s].baseDelaySamples) & postDecorL_[s].mask];
            const float tR = (s & 1) != 0
                ? postDecorR_[s].readCubicHermite(static_cast<float>(postDecorR_[s].baseDelaySamples) + diffModAmp * std::sin(postDecorLfoPhaseR_[s]))
                : postDecorR_[s].buffer[(postDecorR_[s].writeIndex - postDecorR_[s].baseDelaySamples) & postDecorR_[s].mask];
            const float vL = lateL - kPostDecorG * tL;
            const float vR = lateR - kPostDecorG * tR;
            postDecorL_[s].write(vL);
            postDecorR_[s].write(vR);
            lateL = tL + kPostDecorG * vL;
            lateR = tR + kPostDecorG * vR;
        }

        // Smoothly combine diffused Early Bloom + Late FDN tail & apply atmospheric air absorption
        const float combinedWetL = smoothErMix_ * earlyDiffusedL + smoothLateMix_ * lateL;
        const float combinedWetR = smoothErMix_ * earlyDiffusedR + smoothLateMix_ * lateR;

        outAirStateL_ += smoothAirLpCoeff_ * (combinedWetL - outAirStateL_);
        outAirStateR_ += smoothAirLpCoeff_ * (combinedWetR - outAirStateR_);
        outDcStateL_ = outDcHpCoeff_ * outDcStateL_ + (1.0f - outDcHpCoeff_) * outAirStateL_;
        outDcStateR_ = outDcHpCoeff_ * outDcStateR_ + (1.0f - outDcHpCoeff_) * outAirStateR_;
        const float cleanWetL = outAirStateL_ - outDcStateL_;
        const float cleanWetR = outAirStateR_ - outDcStateR_;

        // 8. Mono-compatible Stereo Width & Diffusion Mixer (0..200% width, mapped from Spread 0..100%)
        const float wetMid = 0.5f * (cleanWetL + cleanWetR);
        const float wetSide = 0.5f * (cleanWetL - cleanWetR);
        const float widthNorm = smoothWidthNorm_;
        const float midGain = 1.0f;
        const float sideGain = widthNorm * 0.52f;
        const float energyDenom = 0.5f * (midGain * midGain + sideGain * sideGain);
        const float norm = energyDenom > 1e-6f ? (1.0f / std::sqrt(energyDenom)) : 1.0f;

        const float shapedWetL = (wetMid * midGain + wetSide * sideGain) * norm;
        const float shapedWetR = (wetMid * midGain - wetSide * sideGain) * norm;

        // 9. Preserve original dry stereo signal + distance-balanced D/R ratio + controlled wet output
        const float effDryGain = 1.0f + (smoothDryGain_ - 1.0f) * smoothMechanismMix_;
        const float wetAmp = smoothWetGain_ * smoothMechanismMix_;

        const float rawOutL = dryL * effDryGain + shapedWetL * wetAmp;
        const float rawOutR = dryR * effDryGain + shapedWetR * wetAmp;
        const float peak = std::max(std::fabs(rawOutL), std::fabs(rawOutR));
        const float targetCeiling = peak > 0.92f ? (0.92f / peak) : 1.0f;
        const float envAlpha = targetCeiling < ceilingGain_ ? 0.18f : ceilingReleaseAlpha_;
        ceilingGain_ += (targetCeiling - ceilingGain_) * envAlpha;

        interleavedStereo[i * 2] = softLimitCeiling(rawOutL * ceilingGain_);
        interleavedStereo[i * 2 + 1] = softLimitCeiling(rawOutR * ceilingGain_);
    }

    if ((++denormalFlushCounter_ & 7U) == 0U) {
        flushDenormals();
    }
}

void PlayFiReverbDsp::processStereo(const float* inLeft,
                                    const float* inRight,
                                    float* outLeft,
                                    float* outRight,
                                    std::size_t frameCount) noexcept {
    if (!prepared_ || inLeft == nullptr || inRight == nullptr ||
        outLeft == nullptr || outRight == nullptr || frameCount == 0) {
        return;
    }

    constexpr std::size_t kChunkFrames = 256;
    float scratch[kChunkFrames * 2];

    std::size_t offset = 0;
    while (offset < frameCount) {
        const std::size_t n = std::min(kChunkFrames, frameCount - offset);
        for (std::size_t i = 0; i < n; ++i) {
            scratch[i * 2] = inLeft[offset + i];
            scratch[i * 2 + 1] = inRight[offset + i];
        }
        processBlock(scratch, n);
        for (std::size_t i = 0; i < n; ++i) {
            outLeft[offset + i] = scratch[i * 2];
            outRight[offset + i] = scratch[i * 2 + 1];
        }
        offset += n;
    }
}

} // namespace playfi::dsp
