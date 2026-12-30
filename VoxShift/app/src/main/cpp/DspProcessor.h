#pragma once

#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace voxshift {

struct VoiceParams {
    bool enabled = true;
    float pitchSemitones = 5.0f;       // [-12, +12], natural M->F typically +3.5 to +6.5
    float formantShift = 0.65f;        // [0.0, 1.0], timbre brightness/smoothness control
    float noiseSuppression = 0.70f;    // [0.0, 1.0], fan/room noise rejection strength
    float micGainDb = 2.0f;            // [-12, +18] dB input makeup gain
    float breathiness = 0.12f;         // [0.0, 0.4] subtle soft airiness
    float smoothing = 0.60f;           // [0.0, 1.0] de-esser & vocal warmth smoothing
};

/** Direct Form II Transposed biquad filter (numerically stable for float32 audio). */
class BiquadFilter {
public:
    void setHighPass(float sampleRate, float freqHz, float q = 0.7071f) noexcept;
    void setLowPass(float sampleRate, float freqHz, float q = 0.7071f) noexcept;
    void setLowShelf(float sampleRate, float freqHz, float gainDb, float slope = 0.85f) noexcept;
    void setHighShelf(float sampleRate, float freqHz, float gainDb, float slope = 0.85f) noexcept;
    void setPeaking(float sampleRate, float freqHz, float q, float gainDb) noexcept;
    void setBandPass(float sampleRate, float freqHz, float q) noexcept;

    inline float process(float x) noexcept {
        const float y = b0_ * x + z1_;
        z1_ = b1_ * x - a1_ * y + z2_;
        z2_ = b2_ * x - a2_ * y;
        return y;
    }

    void reset() noexcept {
        z1_ = 0.0f;
        z2_ = 0.0f;
    }

private:
    float b0_ = 1.0f, b1_ = 0.0f, b2_ = 0.0f;
    float a1_ = 0.0f, a2_ = 0.0f;
    float z1_ = 0.0f, z2_ = 0.0f;
};

/**
 * 3-band adaptive noise suppressor + hysteretic noise gate.
 * Strips steady room/fan/AC noise before pitch shifting or AI conversion
 * without inducing harsh gating clicks or watery spectral chirp.
 * Optional RNNoise C-API backend is invoked when VOXSHIFT_USE_RNNOISE is defined.
 */
class PreProcessor {
public:
    void init(float sampleRate) noexcept;
    void reset() noexcept;
    float processSample(float x, float suppressionStrength) noexcept;

private:
    float sampleRate_ = 48000.0f;

    BiquadFilter dcBlockerHpf_;
    BiquadFilter lowLp_, highHp_; // 3-band split (low < 380Hz, mid 380-2800Hz, high > 2800Hz)
    BiquadFilter bandMidLp_;

    // Envelope & noise-floor trackers
    std::array<float, 3> bandEnv_{1e-4f, 1e-4f, 1e-4f};
    std::array<float, 3> noiseFloor_{1e-4f, 1e-4f, 1e-4f};
    std::array<float, 3> bandGain_{1.0f, 1.0f, 1.0f};

    float gateEnv_ = 0.0f;
    float gateGain_ = 1.0f;
    int holdCounter_ = 0;
    int holdSamples_ = 0;

    float envAttack_ = 0.0f;
    float envRelease_ = 0.0f;
    float floorRise_ = 0.0f;
    float floorDrop_ = 0.0f;
    float gateAttack_ = 0.0f;
    float gateRelease_ = 0.0f;

#ifdef VOXSHIFT_USE_RNNOISE
    void* rnnoiseState_ = nullptr;
    std::array<float, 480> rnnIn_{};
    std::array<float, 480> rnnOut_{};
    size_t rnnIdx_ = 0;
#endif
};

/**
 * Real-time ultra-low-latency pitch + formant processor (~14ms algorithmic window).
 * Uses pitch-synchronous dual-head Hann overlap-add grain modulation to avoid
 * classic fixed-delay phasing/metallic artifacts, followed by a calibrated female
 * vocal-tract formant filter bank and dynamic sibilance de-esser.
 */
class PitchFormantShifter {
public:
    static constexpr size_t kDelaySize = 8192; // power of 2 (~170ms @ 48kHz)
    static constexpr size_t kDelayMask = kDelaySize - 1;

    void init(float sampleRate) noexcept;
    void reset() noexcept;
    float processSample(float x, const VoiceParams& params) noexcept;

private:
    inline float readCubic(float delaySamples) const noexcept;
    void updatePitchEstimate(float x) noexcept;
    void updateFormantFilters(const VoiceParams& params) noexcept;

    float sampleRate_ = 48000.0f;
    std::array<float, kDelaySize> delayBuf_{};
    size_t writePos_ = 0;

    // Normalized grain phase [0, 1)
    float grainPhase_ = 0.0f;
    float grainSizeSamples_ = 1152.0f; // Dynamically nudged toward multiple of T0

    // Lightweight running autocorrelation/zero-crossing period tracker
    float prevSample_ = 0.0f;
    float samplesSinceZc_ = 0.0f;
    float smoothedPeriodSamples_ = 360.0f; // ~133Hz default male F0 @ 48kHz

    // Parameter smoothing to prevent zipper noise while dragging sliders
    float smoothPitchRatio_ = 1.335f;
    float smoothFormant_ = 0.65f;
    float smoothSmoothing_ = 0.60f;
    int filterUpdateCountdown_ = 0;

    // Formant & studio-smoothing filter bank
    BiquadFilter chestCut_;
    BiquadFilter f1Boost_;
    BiquadFilter f2Boost_;
    BiquadFilter f3Presence_;
    BiquadFilter airShelf_;
    BiquadFilter deEsserDetect_;
    BiquadFilter deEsserCut_;
    BiquadFilter breathBp_;

    float deEssEnv_ = 0.0f;
    uint32_t rngState_ = 0x9E3779B9u; // Fast xorshift32 for optional breathiness noise
};

/**
 * Complete native DSP chain combining pre-processing, pitch/formant shifting,
 * makeup gain, and soft-knee limiting. All methods are allocation-free and safe
 * for real-time audio callbacks.
 */
class DspPipeline {
public:
    void init(float sampleRate) noexcept;
    void reset() noexcept;

    void processBlock(
        const float* in,
        float* out,
        size_t numFrames,
        const VoiceParams& params,
        bool runPitchFormant,
        float& outInputRms,
        float& outOutputRms
    ) noexcept;

    /** Pre-process only (feeds clean denoised audio into the ONNX AI model thread). */
    void processPreOnly(
        const float* in,
        float* out,
        size_t numFrames,
        const VoiceParams& params,
        float& outInputRms
    ) noexcept;

    /** Post-process only (softens AI vocoder output: warmth EQ, de-esser, limiter). */
    void processPostOnly(
        const float* in,
        float* out,
        size_t numFrames,
        const VoiceParams& params,
        float& outOutputRms
    ) noexcept;

private:
    static inline float softLimit(float x) noexcept;

    PreProcessor pre_;
    PitchFormantShifter shifter_;
    BiquadFilter aiWarmthShelf_;
    BiquadFilter aiAirShelf_;
    BiquadFilter aiDeEsserDetect_;
    BiquadFilter aiDeEsserCut_;
    float aiDeEssEnv_ = 0.0f;
    float smoothGainLin_ = 1.0f;
    float sampleRate_ = 48000.0f;
};

} // namespace voxshift
