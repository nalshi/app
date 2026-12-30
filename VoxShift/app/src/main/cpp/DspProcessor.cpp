#include "DspProcessor.h"

#include <algorithm>
#include <cmath>

#ifdef VOXSHIFT_USE_RNNOISE
extern "C" {
#include "rnnoise.h"
}
#endif

namespace voxshift {

namespace {
constexpr float kTwoPi = 6.28318530717958647692f;

inline float dbToLin(float db) noexcept {
    return std::pow(10.0f, db * 0.05f);
}

inline float clampf(float v, float lo, float hi) noexcept {
    return std::max(lo, std::min(hi, v));
}

inline float timeCoeff(float sampleRate, float ms) noexcept {
    const float samples = std::max(1.0f, sampleRate * ms * 0.001f);
    return std::exp(-1.0f / samples);
}
} // namespace

// ---------------------------------------------------------------------------
// BiquadFilter
// ---------------------------------------------------------------------------

void BiquadFilter::setHighPass(float sampleRate, float freqHz, float q) noexcept {
    const float w0 = kTwoPi * clampf(freqHz, 10.0f, sampleRate * 0.45f) / sampleRate;
    const float cosW0 = std::cos(w0);
    const float sinW0 = std::sin(w0);
    const float alpha = sinW0 / (2.0f * q);
    const float invA0 = 1.0f / (1.0f + alpha);

    b0_ = (1.0f + cosW0) * 0.5f * invA0;
    b1_ = -(1.0f + cosW0) * invA0;
    b2_ = b0_;
    a1_ = (-2.0f * cosW0) * invA0;
    a2_ = (1.0f - alpha) * invA0;
}

void BiquadFilter::setLowPass(float sampleRate, float freqHz, float q) noexcept {
    const float w0 = kTwoPi * clampf(freqHz, 10.0f, sampleRate * 0.45f) / sampleRate;
    const float cosW0 = std::cos(w0);
    const float sinW0 = std::sin(w0);
    const float alpha = sinW0 / (2.0f * q);
    const float invA0 = 1.0f / (1.0f + alpha);

    b0_ = (1.0f - cosW0) * 0.5f * invA0;
    b1_ = (1.0f - cosW0) * invA0;
    b2_ = b0_;
    a1_ = (-2.0f * cosW0) * invA0;
    a2_ = (1.0f - alpha) * invA0;
}

void BiquadFilter::setBandPass(float sampleRate, float freqHz, float q) noexcept {
    const float w0 = kTwoPi * clampf(freqHz, 20.0f, sampleRate * 0.45f) / sampleRate;
    const float cosW0 = std::cos(w0);
    const float sinW0 = std::sin(w0);
    const float alpha = sinW0 / (2.0f * q);
    const float invA0 = 1.0f / (1.0f + alpha);

    b0_ = alpha * invA0;
    b1_ = 0.0f;
    b2_ = -alpha * invA0;
    a1_ = (-2.0f * cosW0) * invA0;
    a2_ = (1.0f - alpha) * invA0;
}

void BiquadFilter::setPeaking(float sampleRate, float freqHz, float q, float gainDb) noexcept {
    const float a = std::pow(10.0f, gainDb / 40.0f);
    const float w0 = kTwoPi * clampf(freqHz, 20.0f, sampleRate * 0.45f) / sampleRate;
    const float cosW0 = std::cos(w0);
    const float sinW0 = std::sin(w0);
    const float alpha = sinW0 / (2.0f * q);
    const float invA0 = 1.0f / (1.0f + alpha / a);

    b0_ = (1.0f + alpha * a) * invA0;
    b1_ = (-2.0f * cosW0) * invA0;
    b2_ = (1.0f - alpha * a) * invA0;
    a1_ = (-2.0f * cosW0) * invA0;
    a2_ = (1.0f - alpha / a) * invA0;
}

void BiquadFilter::setLowShelf(float sampleRate, float freqHz, float gainDb, float slope) noexcept {
    const float a = std::pow(10.0f, gainDb / 40.0f);
    const float w0 = kTwoPi * clampf(freqHz, 20.0f, sampleRate * 0.45f) / sampleRate;
    const float cosW0 = std::cos(w0);
    const float sinW0 = std::sin(w0);
    const float alpha = (sinW0 * 0.5f) * std::sqrt(std::max(0.01f, (a + 1.0f / a) * (1.0f / slope - 1.0f) + 2.0f));
    const float twoSqrtAAlpha = 2.0f * std::sqrt(a) * alpha;
    const float invA0 = 1.0f / ((a + 1.0f) + (a - 1.0f) * cosW0 + twoSqrtAAlpha);

    b0_ = a * ((a + 1.0f) - (a - 1.0f) * cosW0 + twoSqrtAAlpha) * invA0;
    b1_ = 2.0f * a * ((a - 1.0f) - (a + 1.0f) * cosW0) * invA0;
    b2_ = a * ((a + 1.0f) - (a - 1.0f) * cosW0 - twoSqrtAAlpha) * invA0;
    a1_ = -2.0f * ((a - 1.0f) + (a + 1.0f) * cosW0) * invA0;
    a2_ = ((a + 1.0f) + (a - 1.0f) * cosW0 - twoSqrtAAlpha) * invA0;
}

void BiquadFilter::setHighShelf(float sampleRate, float freqHz, float gainDb, float slope) noexcept {
    const float a = std::pow(10.0f, gainDb / 40.0f);
    const float w0 = kTwoPi * clampf(freqHz, 20.0f, sampleRate * 0.45f) / sampleRate;
    const float cosW0 = std::cos(w0);
    const float sinW0 = std::sin(w0);
    const float alpha = (sinW0 * 0.5f) * std::sqrt(std::max(0.01f, (a + 1.0f / a) * (1.0f / slope - 1.0f) + 2.0f));
    const float twoSqrtAAlpha = 2.0f * std::sqrt(a) * alpha;
    const float invA0 = 1.0f / ((a + 1.0f) - (a - 1.0f) * cosW0 + twoSqrtAAlpha);

    b0_ = a * ((a + 1.0f) + (a - 1.0f) * cosW0 + twoSqrtAAlpha) * invA0;
    b1_ = -2.0f * a * ((a - 1.0f) + (a + 1.0f) * cosW0) * invA0;
    b2_ = a * ((a + 1.0f) + (a - 1.0f) * cosW0 - twoSqrtAAlpha) * invA0;
    a1_ = 2.0f * ((a - 1.0f) - (a + 1.0f) * cosW0) * invA0;
    a2_ = ((a + 1.0f) - (a - 1.0f) * cosW0 - twoSqrtAAlpha) * invA0;
}

// ---------------------------------------------------------------------------
// PreProcessor (HPF + 3-Band Adaptive Denoiser + Hysteretic Noise Gate)
// ---------------------------------------------------------------------------

void PreProcessor::init(float sampleRate) noexcept {
    sampleRate_ = sampleRate;
    dcBlockerHpf_.setHighPass(sampleRate, 82.0f, 0.7071f);
    lowLp_.setLowPass(sampleRate, 380.0f, 0.7071f);
    highHp_.setHighPass(sampleRate, 2800.0f, 0.7071f);
    bandMidLp_.setLowPass(sampleRate, 2800.0f, 0.7071f);

    envAttack_ = timeCoeff(sampleRate, 3.0f);
    envRelease_ = timeCoeff(sampleRate, 60.0f);
    floorRise_ = timeCoeff(sampleRate, 1800.0f);
    floorDrop_ = timeCoeff(sampleRate, 45.0f);
    gateAttack_ = timeCoeff(sampleRate, 2.0f);
    gateRelease_ = timeCoeff(sampleRate, 95.0f);
    holdSamples_ = static_cast<int>(sampleRate * 0.055f); // 55ms hold avoids cutting soft consonants

#ifdef VOXSHIFT_USE_RNNOISE
    if (rnnoiseState_ == nullptr) {
        rnnoiseState_ = rnnoise_create(nullptr);
    }
#endif
    reset();
}

void PreProcessor::reset() noexcept {
    dcBlockerHpf_.reset();
    lowLp_.reset();
    highHp_.reset();
    bandMidLp_.reset();
    bandEnv_ = {1e-4f, 1e-4f, 1e-4f};
    noiseFloor_ = {3e-4f, 3e-4f, 2e-4f};
    bandGain_ = {1.0f, 1.0f, 1.0f};
    gateEnv_ = 0.0f;
    gateGain_ = 1.0f;
    holdCounter_ = 0;
#ifdef VOXSHIFT_USE_RNNOISE
    rnnIn_.fill(0.0f);
    rnnOut_.fill(0.0f);
    rnnIdx_ = 0;
#endif
}

float PreProcessor::processSample(float x, float suppressionStrength) noexcept {
    const float hp = dcBlockerHpf_.process(x);
    float denoised = hp;

    const float strength = clampf(suppressionStrength, 0.0f, 1.0f);
    if (strength > 0.01f) {
#ifdef VOXSHIFT_USE_RNNOISE
        // RNNoise operates on 10ms frames (480 samples @ 48kHz) scaled to int16 range
        const float y = rnnOut_[rnnIdx_];
        rnnIn_[rnnIdx_] = hp * 32767.0f;
        rnnIdx_++;
        if (rnnIdx_ >= 480) {
            rnnIdx_ = 0;
            rnnoise_process_frame(static_cast<DenoiseState*>(rnnoiseState_), rnnOut_.data(), rnnIn_.data());
        }
        const float rnnSample = y * (1.0f / 32767.0f);
        denoised = hp * (1.0f - strength) + rnnSample * strength;
#else
        // 3-band adaptive minimum-statistics Wiener-like gain expander
        const float low = lowLp_.process(hp);
        const float high = highHp_.process(hp);
        const float mid = bandMidLp_.process(hp) - low;
        const std::array<float, 3> bands{low, mid, high};

        // Attenuation ceiling down to -28 dB at strength = 1.0
        const float minGain = dbToLin(-28.0f * strength);
        const float snrPivot = 1.8f + strength * 2.4f;

        float sum = 0.0f;
        for (size_t i = 0; i < 3; ++i) {
            const float absB = std::fabs(bands[i]);
            const float eCoeff = (absB > bandEnv_[i]) ? envAttack_ : envRelease_;
            bandEnv_[i] = eCoeff * bandEnv_[i] + (1.0f - eCoeff) * absB;

            // Slow upward drift, fast downward drop tracks steady fan/AC floor without eating speech
            const float fCoeff = (bandEnv_[i] > noiseFloor_[i]) ? floorRise_ : floorDrop_;
            noiseFloor_[i] = std::max(1e-5f, std::min(0.06f, fCoeff * noiseFloor_[i] + (1.0f - fCoeff) * bandEnv_[i]));

            const float snr = bandEnv_[i] / (noiseFloor_[i] + 1e-6f);
            float targetGain = 1.0f;
            if (snr < snrPivot) {
                const float norm = clampf((snr - 1.05f) / (snrPivot - 1.05f), 0.0f, 1.0f);
                // Smooth squared curve eliminates abrupt gating hiss pumping
                targetGain = minGain + (1.0f - minGain) * (norm * norm);
            }
            const float gCoeff = (targetGain > bandGain_[i]) ? envAttack_ : envRelease_;
            bandGain_[i] = gCoeff * bandGain_[i] + (1.0f - gCoeff) * targetGain;
            sum += bands[i] * bandGain_[i];
        }
        denoised = sum;
#endif
    }

    // Hysteretic broadband noise gate (open threshold higher than close threshold)
    const float absD = std::fabs(denoised);
    const float geCoeff = (absD > gateEnv_) ? gateAttack_ : gateRelease_;
    gateEnv_ = geCoeff * gateEnv_ + (1.0f - geCoeff) * absD;

    const float openThresh = dbToLin(-46.0f + strength * 10.0f);   // -46 to -36 dBFS
    const float closeThresh = openThresh * 0.56f;                  // ~5 dB hysteresis
    float targetGate = 1.0f;

    if (gateEnv_ >= openThresh) {
        holdCounter_ = holdSamples_;
        targetGate = 1.0f;
    } else if (holdCounter_ > 0) {
        holdCounter_--;
        targetGate = 1.0f;
    } else if (gateEnv_ < closeThresh) {
        // Gentle floor rather than hard digital zero keeps chat natural
        targetGate = dbToLin(-30.0f * strength);
    } else {
        targetGate = gateGain_;
    }

    const float gc = (targetGate > gateGain_) ? gateAttack_ : gateRelease_;
    gateGain_ = gc * gateGain_ + (1.0f - gc) * targetGate;
    return denoised * gateGain_;
}

// ---------------------------------------------------------------------------
// PitchFormantShifter (Pitch-Synchronous Dual-Grain OLA + Formant Filter Bank)
// ---------------------------------------------------------------------------

void PitchFormantShifter::init(float sampleRate) noexcept {
    sampleRate_ = sampleRate;
    grainSizeSamples_ = sampleRate * 0.024f; // 24ms nominal grain (<= ~12ms avg delay)
    smoothedPeriodSamples_ = sampleRate / 135.0f;
    reset();
    VoiceParams defaults{};
    updateFormantFilters(defaults);
}

void PitchFormantShifter::reset() noexcept {
    delayBuf_.fill(0.0f);
    writePos_ = 0;
    grainPhase_ = 0.0f;
    prevSample_ = 0.0f;
    samplesSinceZc_ = 0.0f;
    deEssEnv_ = 0.0f;
    chestCut_.reset();
    f1Boost_.reset();
    f2Boost_.reset();
    f3Presence_.reset();
    airShelf_.reset();
    deEsserDetect_.reset();
    deEsserCut_.reset();
    breathBp_.reset();
}

inline float PitchFormantShifter::readCubic(float delaySamples) const noexcept {
    const float d = clampf(delaySamples, 2.0f, static_cast<float>(kDelaySize - 4));
    const float readPosF = static_cast<float>(writePos_) - d;
    const int baseIdx = static_cast<int>(std::floor(readPosF));
    const float frac = readPosF - static_cast<float>(baseIdx);

    const float y0 = delayBuf_[static_cast<size_t>(baseIdx - 1) & kDelayMask];
    const float y1 = delayBuf_[static_cast<size_t>(baseIdx) & kDelayMask];
    const float y2 = delayBuf_[static_cast<size_t>(baseIdx + 1) & kDelayMask];
    const float y3 = delayBuf_[static_cast<size_t>(baseIdx + 2) & kDelayMask];

    // 4-point Hermite cubic interpolation (high SNR, minimal high-frequency droop)
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * frac + c2) * frac + c1) * frac + c0;
}

void PitchFormantShifter::updatePitchEstimate(float x) noexcept {
    samplesSinceZc_ += 1.0f;
    if (prevSample_ <= 0.0f && x > 0.0f) {
        const float minP = sampleRate_ / 360.0f; // 360 Hz max fundamental
        const float maxP = sampleRate_ / 75.0f;  // 75 Hz min fundamental
        if (samplesSinceZc_ >= minP && samplesSinceZc_ <= maxP) {
            smoothedPeriodSamples_ = 0.88f * smoothedPeriodSamples_ + 0.12f * samplesSinceZc_;
            // Snap grain duration to 3 pitch periods bounded to [14ms, 34ms] for phase-coherent OLA
            const float targetGrain = clampf(smoothedPeriodSamples_ * 3.0f,
                                             sampleRate_ * 0.014f,
                                             sampleRate_ * 0.034f);
            grainSizeSamples_ = 0.992f * grainSizeSamples_ + 0.008f * targetGrain;
        }
        samplesSinceZc_ = 0.0f;
    }
    prevSample_ = x;
}

void PitchFormantShifter::updateFormantFilters(const VoiceParams& params) noexcept {
    // Map normalized formant slider [0..1] into feminine vocal-tract tilt + warmth profile
    const float f = clampf(params.formantShift, 0.0f, 1.0f);
    const float s = clampf(params.smoothing, 0.0f, 1.0f);

    // Subtle chest-resonance cleanup prevents booming male fundamentals
    const float chestDb = -1.5f - f * 7.5f;
    chestCut_.setLowShelf(sampleRate_, 190.0f + f * 45.0f, chestDb, 0.80f);

    // Shift perceived F1/F2/F3 upward gently (never spiky enough to sound nasal/robotic)
    const float f1Freq = 460.0f + f * 210.0f;
    const float f2Freq = 1480.0f + f * 460.0f;
    const float f3Freq = 2550.0f + f * 580.0f;

    f1Boost_.setPeaking(sampleRate_, f1Freq, 1.15f, -1.0f + f * 2.5f);
    f2Boost_.setPeaking(sampleRate_, f2Freq, 1.25f, f * 3.8f);
    f3Presence_.setPeaking(sampleRate_, f3Freq, 1.40f, f * 3.0f - s * 0.8f);

    // Studio silk/air shelf (tamed when smoothing is high)
    airShelf_.setHighShelf(sampleRate_, 6800.0f + f * 1400.0f, 1.5f + f * 2.2f - s * 1.4f, 0.75f);

    // Sibilance detector and dynamic attenuation center
    deEsserDetect_.setBandPass(sampleRate_, 6400.0f, 1.8f);
    deEsserCut_.setPeaking(sampleRate_, 6400.0f, 1.6f, -6.5f * s);

    // Breath band filter for subtle unvoiced air
    breathBp_.setBandPass(sampleRate_, 3400.0f + f * 900.0f, 0.9f);
}

float PitchFormantShifter::processSample(float x, const VoiceParams& params) noexcept {
    // Smooth controls sample-by-sample so slider drags are zipper-free
    const float targetRatio = std::pow(2.0f, clampf(params.pitchSemitones, -12.0f, 12.0f) / 12.0f);
    smoothPitchRatio_ = 0.9965f * smoothPitchRatio_ + 0.0035f * targetRatio;
    smoothFormant_ = 0.9970f * smoothFormant_ + 0.0030f * clampf(params.formantShift, 0.0f, 1.0f);
    smoothSmoothing_ = 0.9970f * smoothSmoothing_ + 0.0030f * clampf(params.smoothing, 0.0f, 1.0f);

    if (--filterUpdateCountdown_ <= 0) {
        VoiceParams smoothed = params;
        smoothed.formantShift = smoothFormant_;
        smoothed.smoothing = smoothSmoothing_;
        updateFormantFilters(smoothed);
        filterUpdateCountdown_ = 64; // Recompute coefficients every ~1.3ms @ 48kHz
    }

    delayBuf_[writePos_] = x;
    updatePitchEstimate(x);

    // Dual-head pitch-synchronous overlap-add grain shifter (Hann-squared constant energy sum = 1)
    const float rateDelta = (1.0f - smoothPitchRatio_) / grainSizeSamples_;
    grainPhase_ += rateDelta;
    if (grainPhase_ >= 1.0f) grainPhase_ -= 1.0f;
    if (grainPhase_ < 0.0f) grainPhase_ += 1.0f;

    float phaseB = grainPhase_ + 0.5f;
    if (phaseB >= 1.0f) phaseB -= 1.0f;

    const float baseOffset = 4.0f;
    const float delayA = baseOffset + grainPhase_ * grainSizeSamples_;
    const float delayB = baseOffset + phaseB * grainSizeSamples_;

    // Raised-cosine Hann windows sum to exactly 1.0 at 0.5 phase offset
    const float winA = 0.5f * (1.0f - std::cos(kTwoPi * grainPhase_));
    const float winB = 1.0f - winA;

    const float pitched = readCubic(delayA) * winA + readCubic(delayB) * winB;
    writePos_ = (writePos_ + 1) & kDelayMask;

    // Formant / vocal-tract shaping chain
    float y = chestCut_.process(pitched);
    y = f1Boost_.process(y);
    y = f2Boost_.process(y);
    y = f3Presence_.process(y);
    y = airShelf_.process(y);

    // Subtle breathiness excitation modulated by speech envelope (natural soft-girl texture)
    if (params.breathiness > 0.005f) {
        rngState_ ^= rngState_ << 13;
        rngState_ ^= rngState_ >> 17;
        rngState_ ^= rngState_ << 5;
        const float white = (static_cast<float>(rngState_ & 0xFFFFu) / 32768.0f) - 1.0f;
        const float envMod = clampf(std::fabs(pitched) * 3.0f, 0.0f, 1.0f);
        y += breathBp_.process(white) * envMod * params.breathiness * 0.14f;
    }

    // Dynamic soft de-esser tames shifted s/sh harshness without dulling vowels
    const float sib = std::fabs(deEsserDetect_.process(y));
    const float dCoeff = (sib > deEssEnv_) ? 0.90f : 0.996f;
    deEssEnv_ = dCoeff * deEssEnv_ + (1.0f - dCoeff) * sib;
    if (deEssEnv_ > 0.045f && smoothSmoothing_ > 0.05f) {
        const float blend = clampf((deEssEnv_ - 0.045f) * 8.0f, 0.0f, 1.0f);
        y = y * (1.0f - blend) + deEsserCut_.process(y) * blend;
    } else {
        // Keep filter state warm to prevent switching pop
        (void)deEsserCut_.process(y);
    }

    return y;
}

// ---------------------------------------------------------------------------
// DspPipeline
// ---------------------------------------------------------------------------

void DspPipeline::init(float sampleRate) noexcept {
    sampleRate_ = sampleRate;
    pre_.init(sampleRate);
    shifter_.init(sampleRate);
    aiWarmthShelf_.setLowShelf(sampleRate, 240.0f, -1.5f, 0.8f);
    aiAirShelf_.setHighShelf(sampleRate, 7200.0f, 1.8f, 0.8f);
    aiDeEsserDetect_.setBandPass(sampleRate, 6200.0f, 1.8f);
    aiDeEsserCut_.setPeaking(sampleRate, 6200.0f, 1.6f, -5.5f);
    reset();
}

void DspPipeline::reset() noexcept {
    pre_.reset();
    shifter_.reset();
    aiWarmthShelf_.reset();
    aiAirShelf_.reset();
    aiDeEsserDetect_.reset();
    aiDeEsserCut_.reset();
    aiDeEssEnv_ = 0.0f;
    smoothGainLin_ = 1.0f;
}

inline float DspPipeline::softLimit(float x) noexcept {
    // Transparent up to 0.75, soft-knee tanh ceiling approaching 0.95 (-0.45 dBFS)
    constexpr float kThreshold = 0.75f;
    const float absX = std::fabs(x);
    if (absX <= kThreshold) {
        return x;
    }
    const float sign = (x >= 0.0f) ? 1.0f : -1.0f;
    const float excess = absX - kThreshold;
    return sign * (kThreshold + 0.20f * std::tanh(excess * 5.0f));
}

void DspPipeline::processBlock(
    const float* in,
    float* out,
    size_t numFrames,
    const VoiceParams& params,
    bool runPitchFormant,
    float& outInputRms,
    float& outOutputRms
) noexcept {
    const float targetGain = dbToLin(clampf(params.micGainDb, -12.0f, 18.0f));
    double inSq = 0.0;
    double outSq = 0.0;

    for (size_t i = 0; i < numFrames; ++i) {
        const float raw = in[i];
        inSq += static_cast<double>(raw) * static_cast<double>(raw);

        smoothGainLin_ = 0.996f * smoothGainLin_ + 0.004f * targetGain;
        float s = raw * smoothGainLin_;

        if (params.enabled) {
            s = pre_.processSample(s, params.noiseSuppression);
            if (runPitchFormant) {
                s = shifter_.processSample(s, params);
            }
        }

        const float limited = softLimit(s);
        out[i] = limited;
        outSq += static_cast<double>(limited) * static_cast<double>(limited);
    }

    const float invN = (numFrames > 0) ? (1.0f / static_cast<float>(numFrames)) : 0.0f;
    outInputRms = std::sqrt(static_cast<float>(inSq) * invN);
    outOutputRms = std::sqrt(static_cast<float>(outSq) * invN);
}

void DspPipeline::processPreOnly(
    const float* in,
    float* out,
    size_t numFrames,
    const VoiceParams& params,
    float& outInputRms
) noexcept {
    const float targetGain = dbToLin(clampf(params.micGainDb, -12.0f, 18.0f));
    double inSq = 0.0;

    for (size_t i = 0; i < numFrames; ++i) {
        const float raw = in[i];
        inSq += static_cast<double>(raw) * static_cast<double>(raw);
        smoothGainLin_ = 0.996f * smoothGainLin_ + 0.004f * targetGain;
        out[i] = pre_.processSample(raw * smoothGainLin_, params.noiseSuppression);
    }

    const float invN = (numFrames > 0) ? (1.0f / static_cast<float>(numFrames)) : 0.0f;
    outInputRms = std::sqrt(static_cast<float>(inSq) * invN);
}

void DspPipeline::processPostOnly(
    const float* in,
    float* out,
    size_t numFrames,
    const VoiceParams& params,
    float& outOutputRms
) noexcept {
    const float smoothAmt = clampf(params.smoothing, 0.0f, 1.0f);
    double outSq = 0.0;

    for (size_t i = 0; i < numFrames; ++i) {
        float y = aiWarmthShelf_.process(in[i]);
        y = aiAirShelf_.process(y);

        const float sib = std::fabs(aiDeEsserDetect_.process(y));
        const float coeff = (sib > aiDeEssEnv_) ? 0.90f : 0.996f;
        aiDeEssEnv_ = coeff * aiDeEssEnv_ + (1.0f - coeff) * sib;
        if (aiDeEssEnv_ > 0.045f && smoothAmt > 0.05f) {
            const float blend = clampf((aiDeEssEnv_ - 0.045f) * 7.5f * smoothAmt, 0.0f, 1.0f);
            y = y * (1.0f - blend) + aiDeEsserCut_.process(y) * blend;
        } else {
            (void)aiDeEsserCut_.process(y);
        }

        const float limited = softLimit(y);
        out[i] = limited;
        outSq += static_cast<double>(limited) * static_cast<double>(limited);
    }

    const float invN = (numFrames > 0) ? (1.0f / static_cast<float>(numFrames)) : 0.0f;
    outOutputRms = std::sqrt(static_cast<float>(outSq) * invN);
}

} // namespace voxshift
