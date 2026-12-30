#pragma once

#include "DspProcessor.h"
#include "LockFreeRingBuffer.h"

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include <oboe/Oboe.h>

namespace voxshift {

enum class EngineMode : int32_t {
    DSP_ULTRA_LOW = 0, // < 25ms I/O + ~14ms pitch-synchronous DSP (zero AI chunk delay)
    AI_NEURAL = 1      // 16kHz ring-buffer offload to Kotlin ONNX Runtime thread (150-320ms total)
};

struct EngineTelemetry {
    float inputRms = 0.0f;
    float outputRms = 0.0f;
    float ioLatencyMs = 0.0f;
    float aiLatencyMs = 0.0f;
    int32_t sampleRate = 48000;
    int32_t xrunCount = 0;
    uint64_t pipeBytesSent = 0;
    bool inputRunning = false;
    bool monitorRunning = false;
    bool pipeActive = false;
};

/**
 * Full-duplex ultra-low-latency Oboe audio engine optimized for Snapdragon 8 Gen 1 (AAudio).
 *
 * Threading model (strictly zero mutexes and zero allocations on audio callbacks):
 *  - Input Oboe callback  -> PreProcessor -> [DSP shifter OR aiInputRing_] -> monitorRing_ & virtualMicRing_
 *  - Output Oboe callback -> monitorRing_ -> Headphones (only when Hear Yourself is enabled)
 *  - Pipe Writer thread   -> virtualMicRing_ -> int16 S16LE -> Shizuku UserService ParcelFileDescriptor
 *  - AI Worker (Kotlin)   -> popAiInput16k() -> ONNX Runtime -> pushAiOutput16k()
 */
class AudioEngine {
public:
    static constexpr int32_t kNativeSampleRate = 48000;
    static constexpr int32_t kAiSampleRate = 16000;
    static constexpr size_t kMaxFramesPerCallback = 2048;

    AudioEngine();
    ~AudioEngine();

    AudioEngine(const AudioEngine&) = delete;
    AudioEngine& operator=(const AudioEngine&) = delete;

    bool start(int32_t sampleRate = kNativeSampleRate);
    void stop();
    bool isRunning() const noexcept { return isRunning_.load(std::memory_order_acquire); }

    void setVoiceParams(const VoiceParams& params) noexcept;
    void setMode(EngineMode mode) noexcept;
    void setMonitorEnabled(bool enabled) noexcept;
    void setAiLatencyMs(float ms) noexcept { aiLatencyMs_.store(ms, std::memory_order_relaxed); }

    /**
     * Attaches the write-end fd of the Shizuku UserService pipe (takes ownership by dup).
     * Pass fd < 0 to detach and stop streaming into the virtual microphone.
     */
    void attachVirtualMicPipe(int fd);

    // Bridge for Kotlin ONNX Runtime inference thread (16kHz mono float PCM)
    size_t popAiInput16k(float* dst, size_t maxSamples) noexcept;
    size_t pushAiOutput16k(const float* src, size_t numSamples) noexcept;

    EngineTelemetry getTelemetry() const noexcept;

private:
    class InputCallback : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
    public:
        explicit InputCallback(AudioEngine& owner) : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData, int32_t numFrames) override;
        void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;
    private:
        AudioEngine& owner_;
    };

    class OutputCallback : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
    public:
        explicit OutputCallback(AudioEngine& owner) : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData, int32_t numFrames) override;
        void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;
    private:
        AudioEngine& owner_;
    };

    bool openInputStream(int32_t sampleRate);
    bool openOutputStream(int32_t sampleRate);
    void closeStreams();
    void handleInputCallback(const float* input, int32_t numFrames);
    void handleOutputCallback(float* output, int32_t numFrames);
    void pipeWriterLoop();
    void updateLatencyEstimate();

    std::mutex lifecycleMutex_;
    std::shared_ptr<oboe::AudioStream> inputStream_;
    std::shared_ptr<oboe::AudioStream> outputStream_;
    InputCallback inputCallback_;
    OutputCallback outputCallback_;

    DspPipeline dsp_;
    BiquadFilter decimateAntiAliasLp_;
    int32_t decimatePhase_ = 0;
    float lastAiUpsampleSample_ = 0.0f;

    // Pre-allocated scratch buffers (never resized in real-time callbacks)
    std::array<float, kMaxFramesPerCallback> scratchPre_{};
    std::array<float, kMaxFramesPerCallback> scratchOut_{};
    std::array<float, kMaxFramesPerCallback> scratchDecim_{};
    std::array<float, kMaxFramesPerCallback> scratchAiRead_{};

    // Wait-free SPSC ring buffers (powers of 2)
    LockFreeRingBuffer<float, 16384> monitorRing_;     // ~341ms cap @ 48kHz (kept near ~2 bursts)
    LockFreeRingBuffer<float, 16384> virtualMicRing_;  // fed to Shizuku pipe writer thread
    LockFreeRingBuffer<float, 16384> aiInputRing_;     // 16kHz denoised feed -> Kotlin ONNX
    LockFreeRingBuffer<float, 32768> aiOutputRing_;    // 48kHz converted feed <- Kotlin ONNX

    // Lock-free atomic parameters shared between UI/AI and audio callbacks
    std::atomic<bool> isRunning_{false};
    std::atomic<bool> monitorEnabled_{false};
    std::atomic<int32_t> mode_{static_cast<int32_t>(EngineMode::DSP_ULTRA_LOW)};
    std::atomic<int32_t> sampleRate_{kNativeSampleRate};

    std::atomic<bool> paramEnabled_{true};
    std::atomic<float> paramPitch_{5.0f};
    std::atomic<float> paramFormant_{0.65f};
    std::atomic<float> paramNoiseSup_{0.70f};
    std::atomic<float> paramMicGain_{2.0f};
    std::atomic<float> paramBreath_{0.12f};
    std::atomic<float> paramSmooth_{0.60f};

    // Telemetry
    std::atomic<float> inputRms_{0.0f};
    std::atomic<float> outputRms_{0.0f};
    std::atomic<float> ioLatencyMs_{0.0f};
    std::atomic<float> aiLatencyMs_{0.0f};
    std::atomic<int32_t> xrunCount_{0};
    std::atomic<uint64_t> pipeBytesSent_{0};

    // Shizuku pipe writer thread state
    std::atomic<int> pipeFd_{-1};
    std::atomic<bool> pipeThreadRunning_{false};
    std::thread pipeThread_;
};

} // namespace voxshift
