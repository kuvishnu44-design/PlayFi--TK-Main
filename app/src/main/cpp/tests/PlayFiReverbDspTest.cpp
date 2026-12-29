#include "../PlayFiReverbDsp.hpp"

#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <iostream>
#include <vector>

using playfi::dsp::PlayFiReverbDsp;
using playfi::dsp::ReverbSpec;
using playfi::dsp::ReverbUserParams;

namespace {

float computeRms(const std::vector<float>& interleaved, std::size_t startFrame, std::size_t endFrame, int channel) {
    double sumSq = 0.0;
    std::size_t count = 0;
    for (std::size_t f = startFrame; f < endFrame; ++f) {
        const double v = interleaved[f * 2 + static_cast<std::size_t>(channel)];
        sumSq += v * v;
        ++count;
    }
    return count > 0 ? static_cast<float>(std::sqrt(sumSq / static_cast<double>(count))) : 0.0f;
}

void testParameterClampingAndDefaults() {
    PlayFiReverbDsp dsp(48000.0);
    const auto defUser = dsp.getUserParams();
    const auto defInternal = dsp.getInternalParams();

    assert(defUser.mechanismEnabled == true);
    assert(std::fabs(defUser.volumePercent - 44.0f) < 1e-4f);
    assert(std::fabs(defUser.distancePercent - 70.0f) < 1e-4f);
    assert(std::fabs(defUser.spreadPercent - 69.0f) < 1e-4f);

    assert(std::fabs(defInternal.decayTimeSeconds - 2.10f) < 0.05f);
    assert(std::fabs(defInternal.preDelayMs - 33.552f) < 0.5f);
    assert(std::fabs(defInternal.diffusionPercent - 80.0f) < 0.5f);
    assert(std::fabs(defInternal.sizePercent - 72.0f) < 0.5f);
    assert(std::fabs(defInternal.dampingPercent - 40.0f) < 0.5f);
    assert(std::fabs(defInternal.stereoWidthPercent - 138.0f) < 0.5f);
    assert(std::fabs(defInternal.modulationDepthPercent - 40.0f) < 0.01f);
    assert(std::fabs(defInternal.modulationRateHz - 0.67f) < 0.01f);

    dsp.setVolumePercent(-25.0f);
    assert(dsp.getUserParams().volumePercent == 0.0f);
    dsp.setVolumePercent(250.0f);
    assert(dsp.getUserParams().volumePercent == 100.0f);

    dsp.setDistancePercent(-10.0f);
    assert(dsp.getUserParams().distancePercent == 0.0f);
    dsp.setDistancePercent(999.0f);
    assert(dsp.getUserParams().distancePercent == 100.0f);

    dsp.setSpreadPercent(-5.0f);
    assert(dsp.getUserParams().spreadPercent == 0.0f);
    assert(dsp.getInternalParams().stereoWidthPercent == 0.0f);
    dsp.setSpreadPercent(180.0f);
    assert(dsp.getUserParams().spreadPercent == 100.0f);
    assert(dsp.getInternalParams().stereoWidthPercent == 200.0f);

    dsp.setStereoWidthPercent(-15.0f);
    assert(dsp.getInternalParams().stereoWidthPercent == 0.0f);
    dsp.setStereoWidthPercent(350.0f);
    assert(dsp.getInternalParams().stereoWidthPercent == 200.0f);

    dsp.setDecayTimeSeconds(0.01f);
    assert(dsp.getInternalParams().decayTimeSeconds == ReverbSpec::kDecayTimeMinSec);
    dsp.setDecayTimeSeconds(50.0f);
    assert(dsp.getInternalParams().decayTimeSeconds == ReverbSpec::kDecayTimeMaxSec);

    dsp.setPreDelayMs(-10.0f);
    assert(dsp.getInternalParams().preDelayMs == 0.0f);
    dsp.setPreDelayMs(150.0f);
    assert(dsp.getInternalParams().preDelayMs == ReverbSpec::kPreDelayMaxMs);

    dsp.setDiffusionPercent(-10.0f);
    assert(dsp.getInternalParams().diffusionPercent == 0.0f);
    dsp.setDiffusionPercent(150.0f);
    assert(dsp.getInternalParams().diffusionPercent == 100.0f);

    dsp.setSizePercent(-10.0f);
    assert(dsp.getInternalParams().sizePercent == 0.0f);
    dsp.setSizePercent(150.0f);
    assert(dsp.getInternalParams().sizePercent == 100.0f);

    dsp.setDampingPercent(200.0f);
    assert(dsp.getInternalParams().dampingPercent == ReverbSpec::kDampingMaxPct);

    dsp.setModulationDepthPercent(150.0f);
    assert(dsp.getInternalParams().modulationDepthPercent == ReverbSpec::kModDepthMaxPct);

    dsp.setModulationRateHz(5.0f);
    assert(dsp.getInternalParams().modulationRateHz == ReverbSpec::kModRateMaxHz);

    dsp.setAlgorithm(5);
    dsp.updateUserControls(true, 45.0f, 60.0f, 80.0f);
    assert(dsp.getAlgorithmId() == 5);
    assert(std::fabs(dsp.getUserParams().volumePercent - 45.0f) < 1e-4f);
    assert(std::fabs(dsp.getUserParams().distancePercent - 60.0f) < 1e-4f);
    assert(std::fabs(dsp.getUserParams().spreadPercent - 80.0f) < 1e-4f);
}

void testSmoothDecayTailAndNoClippingAt44100And48000() {
    for (double sr : {44100.0, 48000.0}) {
        PlayFiReverbDsp dsp(sr);
        ReverbUserParams p;
        p.mechanismEnabled = true;
        p.volumePercent = 60.0f;
        p.distancePercent = 55.0f;
        p.spreadPercent = 75.0f;
        dsp.setUserParams(p);

        const std::size_t totalFrames = static_cast<std::size_t>(sr * 4.0);
        std::vector<float> buf(totalFrames * 2, 0.0f);

        const std::size_t burstFrames = static_cast<std::size_t>(sr * 0.015);
        for (std::size_t i = 0; i < burstFrames; ++i) {
            const float win = 0.5f - 0.5f * std::cos(2.0f * 3.14159265f * static_cast<float>(i) / static_cast<float>(burstFrames));
            const float s = 0.5f * win * std::sin(2.0f * 3.14159265f * 1000.0f * static_cast<float>(i) / static_cast<float>(sr));
            buf[i * 2] = s;
            buf[i * 2 + 1] = s * 0.8f;
        }

        const std::size_t block = 512;
        for (std::size_t off = 0; off < totalFrames; off += block) {
            const std::size_t n = std::min(block, totalFrames - off);
            dsp.processBlock(buf.data() + off * 2, n);
        }

        for (float v : buf) {
            assert(std::isfinite(v));
            assert(std::fabs(v) <= 1.0f);
        }

        const float earlyTail = computeRms(buf, static_cast<std::size_t>(sr * 0.10), static_cast<std::size_t>(sr * 0.50), 0);
        const float midTail = computeRms(buf, static_cast<std::size_t>(sr * 1.00), static_cast<std::size_t>(sr * 1.50), 0);
        const float lateTail = computeRms(buf, static_cast<std::size_t>(sr * 2.50), static_cast<std::size_t>(sr * 3.00), 0);
        assert(earlyTail > 5e-3f);
        assert(earlyTail > midTail);
        assert(midTail > lateTail);
    }
}

void testBandPassVoicingVolumeScalingAndDryPreservation() {
    constexpr double sr = 48000.0;
    const std::size_t toneFrames = static_cast<std::size_t>(sr * 0.25);
    const std::size_t tailFrames = static_cast<std::size_t>(sr * 0.55);
    const std::size_t totalFrames = toneFrames + tailFrames;

    auto runToneBurst = [&](double freqHz, float volumePct, float distancePct, float spreadPct) {
        PlayFiReverbDsp dsp(sr);
        ReverbUserParams p;
        p.mechanismEnabled = true;
        p.volumePercent = volumePct;
        p.distancePercent = distancePct;
        p.spreadPercent = spreadPct;
        dsp.setUserParams(p);

        std::vector<float> buf(totalFrames * 2, 0.0f);
        const std::size_t ramp = 256;
        for (std::size_t i = 0; i < toneFrames; ++i) {
            float env = 1.0f;
            if (i < ramp) env = static_cast<float>(i) / static_cast<float>(ramp);
            else if (i > toneFrames - ramp) env = static_cast<float>(toneFrames - i) / static_cast<float>(ramp);
            const float s = 0.4f * env * static_cast<float>(std::sin(2.0 * 3.141592653589793 * freqHz * static_cast<double>(i) / sr));
            buf[i * 2] = s;
            buf[i * 2 + 1] = s;
        }
        dsp.processBlock(buf.data(), totalFrames);
        return buf;
    };

    // 1. CleanReverb 1 kHz BandPass focuses tail energy around 1 kHz while rolling off extreme lows & highs.
    const auto f60 = runToneBurst(60.0, 75.0f, 65.0f, 30.0f);
    const auto f1000 = runToneBurst(1000.0, 75.0f, 65.0f, 30.0f);
    const auto f10k = runToneBurst(10000.0, 75.0f, 65.0f, 30.0f);
    const float tail60 = computeRms(f60, toneFrames + 2400, toneFrames + 14400, 0);
    const float tail1000 = computeRms(f1000, toneFrames + 2400, toneFrames + 14400, 0);
    const float tail10k = computeRms(f10k, toneFrames + 2400, toneFrames + 14400, 0);

    assert(tail1000 > 0.020f);
    assert(tail1000 > tail60 * 3.0f);
    assert(tail1000 > tail10k * 3.0f);

    // 2. Progressive Volume 0 -> 25 -> 50 -> 75 -> 100%
    const auto v0 = runToneBurst(1000.0, 0.0f, 50.0f, 69.0f);
    const auto v25 = runToneBurst(1000.0, 25.0f, 50.0f, 69.0f);
    const auto v50 = runToneBurst(1000.0, 50.0f, 50.0f, 69.0f);
    const auto v75 = runToneBurst(1000.0, 75.0f, 50.0f, 69.0f);
    const auto v100 = runToneBurst(1000.0, 100.0f, 50.0f, 69.0f);

    const float t0 = computeRms(v0, toneFrames + 2400, toneFrames + 14400, 0);
    const float t25 = computeRms(v25, toneFrames + 2400, toneFrames + 14400, 0);
    const float t50 = computeRms(v50, toneFrames + 2400, toneFrames + 14400, 0);
    const float t75 = computeRms(v75, toneFrames + 2400, toneFrames + 14400, 0);
    const float t100 = computeRms(v100, toneFrames + 2400, toneFrames + 14400, 0);
    assert(t0 < 1e-6f);
    assert(t25 > 0.015f);
    assert(t50 > t25 * 1.45f);
    assert(t75 > t50 * 1.25f);
    assert(t100 > t75 * 1.15f);
}

void testDistanceSpreadBandwidthAndMonoProcessing() {
    constexpr double sr = 48000.0;
    const std::size_t totalFrames = static_cast<std::size_t>(sr * 1.8);

    auto runBurst = [&](float volumePct, float distancePct, float spreadPct, double freqHz) {
        PlayFiReverbDsp dsp(sr);
        ReverbUserParams p;
        p.mechanismEnabled = true;
        p.volumePercent = volumePct;
        p.distancePercent = distancePct;
        p.spreadPercent = spreadPct;
        dsp.setUserParams(p);

        std::vector<float> buf(totalFrames * 2, 0.0f);
        const std::size_t burst = static_cast<std::size_t>(sr * 0.012);
        for (std::size_t i = 0; i < burst; ++i) {
            const float win = 0.5f - 0.5f * std::cos(2.0f * 3.14159265f * static_cast<float>(i) / static_cast<float>(burst));
            const float s = 0.45f * win * static_cast<float>(std::sin(2.0 * 3.14159265 * freqHz * static_cast<double>(i) / sr));
            buf[i * 2] = s;
            buf[i * 2 + 1] = s;
        }
        dsp.processBlock(buf.data(), totalFrames);
        return buf;
    };

    // Distance 0 -> 25 -> 50 -> 75 -> 100% extends late spatial tail progressively (room = 0.70..0.90)
    float prevLate = 0.0f;
    for (float d : {0.0f, 25.0f, 50.0f, 75.0f, 100.0f}) {
        const auto buf = runBurst(60.0f, d, 69.0f, 1000.0);
        const float late = computeRms(buf, static_cast<std::size_t>(sr * 0.35), static_cast<std::size_t>(sr * 1.40), 0);
        assert(late > prevLate * 1.10f);
        prevLate = late;
    }

    // Spread 0 -> 100% lowers bandpass Q (0.70 -> 0.05), broadening off-center bandwidth while preserving L/R stereo decorrelation
    const auto narrow350 = runBurst(70.0f, 70.0f, 0.0f, 350.0);
    const auto wide350 = runBurst(70.0f, 70.0f, 100.0f, 350.0);
    const float tailNarrow350 = computeRms(narrow350, static_cast<std::size_t>(sr * 0.08), static_cast<std::size_t>(sr * 0.70), 0);
    const float tailWide350 = computeRms(wide350, static_cast<std::size_t>(sr * 0.08), static_cast<std::size_t>(sr * 0.70), 0);
    assert(tailWide350 > tailNarrow350 * 2.0f);

    double diffSq = 0.0;
    const std::size_t start = static_cast<std::size_t>(sr * 0.04);
    for (std::size_t i = start; i < totalFrames; ++i) {
        const double d = wide350[i * 2] - wide350[i * 2 + 1];
        diffSq += d * d;
    }
    const double diffRms = std::sqrt(diffSq / static_cast<double>(totalFrames - start));
    assert(diffRms > 1e-4);

    // Mono 1-channel processing via process(data, frames, 1)
    PlayFiReverbDsp monoDsp(sr);
    monoDsp.updateUserControls(true, 55.0f, 70.0f, 69.0f);
    std::vector<float> monoBuf(totalFrames, 0.0f);
    for (std::size_t i = 0; i < 256; ++i) {
        const float win = 0.5f - 0.5f * std::cos(2.0f * 3.14159265f * static_cast<float>(i) / 255.0f);
        monoBuf[i] = 0.5f * win * std::sin(2.0f * 3.14159265f * 1000.0f * static_cast<float>(i) / static_cast<float>(sr));
    }
    monoDsp.process(monoBuf.data(), static_cast<int>(totalFrames), 1);
    double monoTailSq = 0.0;
    const std::size_t mStart = static_cast<std::size_t>(sr * 0.08);
    for (std::size_t i = mStart; i < totalFrames; ++i) {
        assert(std::isfinite(monoBuf[i]));
        assert(std::fabs(monoBuf[i]) <= 1.0f);
        monoTailSq += static_cast<double>(monoBuf[i]) * static_cast<double>(monoBuf[i]);
    }
    const double monoTailRms = std::sqrt(monoTailSq / static_cast<double>(totalFrames - mStart));
    assert(monoTailRms > 1e-3);
}

void testBypassAndReset() {
    PlayFiReverbDsp dsp(48000.0);
    dsp.setMechanismEnabled(false);

    std::vector<float> buf(1024, 0.0f);
    for (std::size_t i = 0; i < 512; ++i) {
        buf[i * 2] = 0.4f * std::sin(2.0f * 3.14159265f * 440.0f * static_cast<float>(i) / 48000.0f);
        buf[i * 2 + 1] = 0.0f;
    }
    const auto original = buf;
    dsp.processBlock(buf.data(), 512);
    for (std::size_t i = 0; i < buf.size(); ++i) {
        assert(std::fabs(buf[i] - original[i]) < 1e-6f);
    }

    dsp.setMechanismEnabled(true);
    dsp.setVolumePercent(100.0f);
    dsp.reset();
    std::vector<float> silence(512 * 2, 0.0f);
    dsp.processBlock(silence.data(), 512);
    for (float v : silence) {
        assert(std::fabs(v) < 1e-6f);
    }
}

void testLushAmbientCloudZeroClapsOrPeriodicEchoes() {
    constexpr double sr = 48000.0;
    PlayFiReverbDsp dsp(sr);
    ReverbUserParams p;
    p.mechanismEnabled = true;
    p.volumePercent = 70.0f;
    p.distancePercent = 65.0f;
    p.spreadPercent = 75.0f;
    dsp.setUserParams(p);

    const std::size_t totalFrames = static_cast<std::size_t>(sr * 2.0);
    std::vector<float> buf(totalFrames * 2, 0.0f);
    for (std::size_t i = 0; i < 24; ++i) {
        const float w = 0.5f * (1.0f - std::cos(2.0f * 3.14159265f * static_cast<float>(i) / 23.0f));
        const float s = 0.85f * w;
        buf[i * 2] = s;
        buf[i * 2 + 1] = s;
    }

    for (std::size_t off = 0; off < totalFrames; off += 512) {
        const std::size_t n = std::min<std::size_t>(512, totalFrames - off);
        dsp.processBlock(buf.data() + off * 2, n);
    }

    const std::size_t eStart = static_cast<std::size_t>(sr * 0.045);
    const std::size_t eEnd = static_cast<std::size_t>(sr * 0.250);
    double eSq = 0.0;
    double ePeak = 0.0;
    for (std::size_t f = eStart; f < eEnd; ++f) {
        const double l = buf[f * 2];
        const double r = buf[f * 2 + 1];
        eSq += 0.5 * (l * l + r * r);
        ePeak = std::max(ePeak, std::max(std::fabs(l), std::fabs(r)));
    }
    const double eRms = std::sqrt(eSq / static_cast<double>(eEnd - eStart));
    assert(eRms > 0.002);
    assert((ePeak / eRms) < 6.0);

    const std::size_t acStart = static_cast<std::size_t>(sr * 0.080);
    const std::size_t acLen = static_cast<std::size_t>(sr * 0.620);
    double acE0 = 0.0;
    for (std::size_t i = 0; i < acLen; ++i) {
        const double v = buf[(acStart + i) * 2];
        acE0 += v * v;
    }
    double maxAc = 0.0;
    const std::size_t minLag = static_cast<std::size_t>(sr * 0.012);
    const std::size_t maxLag = static_cast<std::size_t>(sr * 0.150);
    for (std::size_t lag = minLag; lag < maxLag; lag += 2) {
        double dot = 0.0;
        for (std::size_t i = 0; i < acLen - lag; ++i) {
            dot += static_cast<double>(buf[(acStart + i) * 2]) * static_cast<double>(buf[(acStart + i + lag) * 2]);
        }
        maxAc = std::max(maxAc, std::fabs(dot) / acE0);
    }
    assert(maxAc < 0.28);
}

void testProfilesTailContinuityAndDryIndependence() {
    constexpr double sr = 48000.0;
    // Live control changes preserve active tail without clearing delay buffers
    PlayFiReverbDsp live(sr);
    live.setAlgorithm(2);
    live.updateUserControls(true, 70.0f, 50.0f, 65.0f);
    std::vector<float> excite(4096 * 2, 0.0f);
    for (std::size_t i = 0; i < 64; ++i) {
        const float s = 0.5f * std::sin(2.0f * 3.14159265f * 1000.0f * static_cast<float>(i) / static_cast<float>(sr));
        excite[i * 2] = s;
        excite[i * 2 + 1] = s;
    }
    live.processBlock(excite.data(), 4096);
    live.updateUserControls(true, 65.0f, 60.0f, 75.0f);
    std::vector<float> tail(2048 * 2, 0.0f);
    live.processBlock(tail.data(), 2048);
    assert(computeRms(tail, 0, 2048, 0) > 1e-4f);

    // Dry signal stays unchanged at 100% when wet volume = 0%
    PlayFiReverbDsp dryOnly(sr);
    dryOnly.updateUserControls(true, 0.0f, 50.0f, 100.0f);
    std::vector<float> w0(4096 * 2, 0.0f);
    dryOnly.processBlock(w0.data(), 4096);
    std::vector<float> dryIn(512 * 2, 0.0f);
    for (std::size_t i = 0; i < 512; ++i) {
        dryIn[i * 2] = 0.35f * std::sin(2.0f * 3.14159265f * 440.0f * static_cast<float>(i) / static_cast<float>(sr));
        dryIn[i * 2 + 1] = -0.25f * std::cos(2.0f * 3.14159265f * 880.0f * static_cast<float>(i) / static_cast<float>(sr));
    }
    const auto dryExpected = dryIn;
    dryOnly.processBlock(dryIn.data(), 512);
    for (std::size_t i = 0; i < dryIn.size(); ++i) {
        assert(std::fabs(dryIn[i] - dryExpected[i]) < 1e-5f);
    }

    // Starting profile metadata for all 6 algorithms stays consistent
    constexpr std::array<float, 6> expectedRoom = {36.0f, 54.0f, 72.0f, 88.0f, 92.0f, 76.0f};
    constexpr std::array<float, 6> expectedDecay = {0.85f, 1.40f, 2.10f, 3.10f, 3.85f, 2.75f};
    constexpr std::array<float, 6> expectedDamp = {50.0f, 54.0f, 40.0f, 28.0f, 32.0f, 34.0f};
    constexpr std::array<float, 6> expectedSpread = {76.0f, 86.0f, 94.0f, 98.0f, 100.0f, 100.0f};
    constexpr std::array<float, 6> expectedDist = {20.0f, 34.0f, 48.0f, 68.0f, 76.0f, 58.0f};
    constexpr std::array<float, 6> expectedDepth = {38.0f, 50.0f, 64.0f, 76.0f, 84.0f, 90.0f};
    constexpr std::array<float, 6> expectedDiff = {66.0f, 74.0f, 80.0f, 86.0f, 90.0f, 94.0f};
    PlayFiReverbDsp profileDsp(sr);
    profileDsp.setVolumePercent(52.0f);
    for (std::size_t a = 0; a < 6; ++a) {
        profileDsp.setAlgorithm(static_cast<int>(a));
        const auto u = profileDsp.getUserParams();
        const auto ip = profileDsp.getInternalParams();
        assert(u.algorithmId == static_cast<int>(a));
        assert(std::fabs(ip.sizePercent - expectedRoom[a]) < 1e-3f);
        assert(std::fabs(ip.decayTimeSeconds - expectedDecay[a]) < 1e-3f);
        assert(std::fabs(ip.dampingPercent - expectedDamp[a]) < 1e-3f);
        assert(std::fabs(u.spreadPercent - expectedSpread[a]) < 1e-3f);
        assert(std::fabs(u.distancePercent - expectedDist[a]) < 1e-3f);
        assert(std::fabs(ip.depthPercent - expectedDepth[a]) < 1e-3f);
        assert(std::fabs(ip.diffusionPercent - expectedDiff[a]) < 1e-3f);
        assert(std::fabs(u.volumePercent - 52.0f) < 1e-3f);

        profileDsp.setPresetParams(true, 65.0f, expectedDist[a], expectedSpread[a], static_cast<int>(a), expectedDepth[a], expectedDiff[a]);
        const auto ipPreset = profileDsp.getInternalParams();
        assert(std::fabs(ipPreset.depthPercent - expectedDepth[a]) < 1e-3f);
        assert(std::fabs(ipPreset.diffusionPercent - expectedDiff[a]) < 1e-3f);
    }
}

} // namespace

int main() {
    testParameterClampingAndDefaults();
    testSmoothDecayTailAndNoClippingAt44100And48000();
    testBandPassVoicingVolumeScalingAndDryPreservation();
    testDistanceSpreadBandwidthAndMonoProcessing();
    testBypassAndReset();
    testLushAmbientCloudZeroClapsOrPeriodicEchoes();
    testProfilesTailContinuityAndDryIndependence();
    std::cout << "All CleanReverb PlayFiReverbDsp C++17 validation tests passed." << std::endl;
    return 0;
}
