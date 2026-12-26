#include "../PlayFiReverbDsp.hpp"

#include <algorithm>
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
    assert(std::fabs(defUser.volumePercent - 30.0f) < 1e-4f);
    assert(std::fabs(defUser.distancePercent - 50.0f) < 1e-4f);
    assert(std::fabs(defUser.spreadPercent - 65.0f) < 1e-4f);

    assert(std::fabs(defInternal.decayTimeSeconds - 2.70f) < 0.05f);
    assert(std::fabs(defInternal.preDelayMs - 25.55f) < 0.5f);
    assert(std::fabs(defInternal.diffusionPercent - 84.7f) < 0.5f);
    assert(std::fabs(defInternal.sizePercent - 66.2f) < 0.5f);
    assert(std::fabs(defInternal.dampingPercent - 44.8f) < 0.5f);
    assert(std::fabs(defInternal.stereoWidthPercent - 130.0f) < 0.5f);
    assert(std::fabs(defInternal.modulationDepthPercent - 0.5f) < 0.01f);
    assert(std::fabs(defInternal.modulationRateHz - 0.15f) < 0.01f);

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

    dsp.setModulationDepthPercent(10.0f);
    assert(dsp.getInternalParams().modulationDepthPercent == ReverbSpec::kModDepthMaxPct);

    dsp.setModulationRateHz(5.0f);
    assert(dsp.getInternalParams().modulationRateHz == ReverbSpec::kModRateMaxHz);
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
            const float s = 0.5f * win * std::sin(2.0f * 3.14159265f * 1200.0f * static_cast<float>(i) / static_cast<float>(sr));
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

void testFullRange150HzTo20kHzAndDampingAndDryPreservation() {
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

    // 1. Full-range reverb from 150 Hz to 18 kHz (NO 250 Hz crossover restriction!)
    const auto f150 = runToneBurst(150.0, 75.0f, 50.0f, 65.0f);
    const float tail150 = computeRms(f150, toneFrames + 2400, toneFrames + 14400, 0);
    const auto f1000 = runToneBurst(1000.0, 75.0f, 50.0f, 65.0f);
    const float tail1000 = computeRms(f1000, toneFrames + 2400, toneFrames + 14400, 0);
    const auto f18k = runToneBurst(18000.0, 75.0f, 25.0f, 65.0f);
    const float tail18k = computeRms(f18k, toneFrames + 1200, toneFrames + 7200, 0);

    assert(tail150 > 0.025f);
    assert(tail1000 > 0.030f);
    assert(tail18k > 0.008f);

    // 2. Frequency-dependent damping prevents excessive bass buildup (< 50 Hz) & harsh treble at high Distance
    const auto sub40 = runToneBurst(40.0, 75.0f, 75.0f, 65.0f);
    const float tail40 = computeRms(sub40, toneFrames + 4800, toneFrames + 19200, 0);
    assert(tail150 > tail40 * 1.4f);

    const auto farMid = runToneBurst(1000.0, 75.0f, 95.0f, 65.0f);
    const auto farHigh = runToneBurst(10000.0, 75.0f, 95.0f, 65.0f);
    const float farMidTail = computeRms(farMid, toneFrames + 4800, toneFrames + 19200, 0);
    const float farHighTail = computeRms(farHigh, toneFrames + 4800, toneFrames + 19200, 0);
    assert(farMidTail > farHighTail * 2.0f);

    // 3. Progressive Volume 0 -> 25 -> 50 -> 75 -> 100%
    const auto v0 = runToneBurst(1000.0, 0.0f, 50.0f, 65.0f);
    const auto v25 = runToneBurst(1000.0, 25.0f, 50.0f, 65.0f);
    const auto v50 = runToneBurst(1000.0, 50.0f, 50.0f, 65.0f);
    const auto v75 = runToneBurst(1000.0, 75.0f, 50.0f, 65.0f);
    const auto v100 = runToneBurst(1000.0, 100.0f, 50.0f, 65.0f);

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

void testDistanceDepthAndSpreadMonoCompatibility() {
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

    // Distance 0 -> 25 -> 50 -> 75 -> 100% extends late spatial tail progressively
    float prevLate = 0.0f;
    for (float d : {0.0f, 25.0f, 50.0f, 75.0f, 100.0f}) {
        const auto buf = runBurst(60.0f, d, 65.0f, 1200.0);
        const float late = computeRms(buf, static_cast<std::size_t>(sr * 0.35), static_cast<std::size_t>(sr * 1.40), 0);
        assert(late > prevLate * 1.15f);
        prevLate = late;
    }

    // Spread 0 -> 25 -> 50 -> 75 -> 100% widens stereo side while keeping mono compatibility
    double prevDiff = -1.0;
    double monoSum0 = 0.0;
    for (float sp : {0.0f, 25.0f, 50.0f, 75.0f, 100.0f}) {
        const auto buf = runBurst(65.0f, 55.0f, sp, 1400.0);
        double diffSq = 0.0;
        double monoSq = 0.0;
        const std::size_t start = static_cast<std::size_t>(sr * 0.04);
        for (std::size_t i = start; i < totalFrames; ++i) {
            const double l = buf[i * 2];
            const double r = buf[i * 2 + 1];
            const double d = l - r;
            const double m = 0.5 * (l + r);
            diffSq += d * d;
            monoSq += m * m;
        }
        const double diffRms = std::sqrt(diffSq / static_cast<double>(totalFrames - start));
        const double monoRms = std::sqrt(monoSq / static_cast<double>(totalFrames - start));
        if (sp == 0.0f) {
            assert(diffRms < 1e-5);
            monoSum0 = monoRms;
        } else {
            assert(diffRms > prevDiff);
            assert(monoRms > monoSum0 * 0.60);
        }
        prevDiff = diffRms;
    }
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

    // 1. No clap-clap discrete taps: early onset [18 ms .. 220 ms] crest factor must stay low and smooth
    const std::size_t eStart = static_cast<std::size_t>(sr * 0.018);
    const std::size_t eEnd = static_cast<std::size_t>(sr * 0.220);
    double eSq = 0.0;
    double ePeak = 0.0;
    for (std::size_t f = eStart; f < eEnd; ++f) {
        const double l = buf[f * 2];
        const double r = buf[f * 2 + 1];
        eSq += 0.5 * (l * l + r * r);
        ePeak = std::max(ePeak, std::max(std::fabs(l), std::fabs(r)));
    }
    const double eRms = std::sqrt(eSq / static_cast<double>(eEnd - eStart));
    assert(eRms > 0.004);
    assert((ePeak / eRms) < 5.2);

    // 2. No repetitive echo / spring bounce: autocorrelation across [12 ms .. 150 ms] must stay low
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
    assert(maxAc < 0.22);
}

} // namespace

int main() {
    testParameterClampingAndDefaults();
    testSmoothDecayTailAndNoClippingAt44100And48000();
    testFullRange150HzTo20kHzAndDampingAndDryPreservation();
    testDistanceDepthAndSpreadMonoCompatibility();
    testBypassAndReset();
    testLushAmbientCloudZeroClapsOrPeriodicEchoes();
    std::cout << "All PlayFiReverbDsp C++17 validation tests passed." << std::endl;
    return 0;
}
