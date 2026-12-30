#include "AudioEngine.h"

#include <android/log.h>
#include <fcntl.h>
#include <sys/resource.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstring>

namespace voxshift {

namespace {
constexpr const char* kTag = "VoxShiftAudio";
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kTag, __VA_ARGS__)

inline int16_t floatToS16(float v) noexcept {
    const float clamped = std::max(-1.0f, std::min(1.0f, v));
    return static_cast<int16_t>(clamped * 32767.0f);
}
} // namespace

AudioEngine::AudioEngine()
    : inputCallback_(*this),
      outputCallback_(*this) {}

AudioEngine::~AudioEngine() {
    stop();
    attachVirtualMicPipe(-1);
}

bool AudioEngine::start(int32_t sampleRate) {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    if (isRunning_.load(std::memory_order_relaxed)) {
        return true;
    }

    const int32_t targetRate = (sampleRate == 16000 || sampleRate == 48000) ? sampleRate : kNativeSampleRate;
    sampleRate_.store(targetRate, std::memory_order_relaxed);

    dsp_.init(static_cast<float>(targetRate));
    // Anti-aliasing low-pass before 48k -> 16k decimation (fc = 6.8kHz < 8kHz Nyquist)
    decimateAntiAliasLp_.setLowPass(static_cast<float>(targetRate), 6800.0f, 0.7071f);
    decimatePhase_ = 0;
    lastAiUpsampleSample_ = 0.0f;

    monitorRing_.reset();
    virtualMicRing_.reset();
    aiInputRing_.reset();
    aiOutputRing_.reset();
    xrunCount_.store(0, std::memory_order_relaxed);

    const bool inOk = openInputStream(targetRate);
    if (!inOk) {
        LOGE("Failed to open Oboe input stream");
        closeStreams();
        return false;
    }

    // Output stream stays open at low latency so toggling Hear Yourself is click-free
    const bool outOk = openOutputStream(targetRate);
    if (!outOk) {
        LOGW("Monitor output stream failed to open; continuing capture-only");
    }

    if (inputStream_->requestStart() != oboe::Result::OK) {
        LOGE("Failed to start Oboe input stream");
        closeStreams();
        return false;
    }
    if (outputStream_) {
        outputStream_->requestStart();
    }

    isRunning_.store(true, std::memory_order_release);

    if (!pipeThreadRunning_.exchange(true, std::memory_order_acq_rel)) {
        pipeThread_ = std::thread(&AudioEngine::pipeWriterLoop, this);
    }

    updateLatencyEstimate();
    LOGI("AudioEngine started at %d Hz (AAudio LowLatency)", targetRate);
    return true;
}

void AudioEngine::stop() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    if (!isRunning_.exchange(false, std::memory_order_acq_rel)) {
        return;
    }

    pipeThreadRunning_.store(false, std::memory_order_release);
    if (pipeThread_.joinable()) {
        pipeThread_.join();
    }

    closeStreams();
    inputRms_.store(0.0f, std::memory_order_relaxed);
    outputRms_.store(0.0f, std::memory_order_relaxed);
    LOGI("AudioEngine stopped");
}

bool AudioEngine::openInputStream(int32_t sampleRate) {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Input)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setAudioApi(oboe::AudioApi::AAudio)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Mono)
        ->setSampleRate(sampleRate)
        // VoiceRecognition avoids OEM VoIP NS/AGC fighting our custom denoiser + AI model
        ->setInputPreset(oboe::InputPreset::VoiceRecognition)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setDataCallback(&inputCallback_)
        ->setErrorCallback(&inputCallback_);

    oboe::Result result = builder.openStream(inputStream_);
    if (result != oboe::Result::OK) {
        LOGW("Exclusive AAudio input failed (%s), retrying Shared", oboe::convertToText(result));
        builder.setSharingMode(oboe::SharingMode::Shared);
        result = builder.openStream(inputStream_);
    }
    if (result != oboe::Result::OK || !inputStream_) {
        LOGE("Oboe openStream(input) error: %s", oboe::convertToText(result));
        return false;
    }

    const int32_t burst = inputStream_->getFramesPerBurst();
    if (burst > 0) {
        inputStream_->setBufferSizeInFrames(burst * 2);
    }
    sampleRate_.store(inputStream_->getSampleRate(), std::memory_order_relaxed);
    return true;
}

bool AudioEngine::openOutputStream(int32_t sampleRate) {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setAudioApi(oboe::AudioApi::AAudio)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(oboe::ChannelCount::Mono)
        ->setSampleRate(sampleRate)
        ->setUsage(oboe::Usage::Game)
        ->setContentType(oboe::ContentType::Speech)
        ->setDataCallback(&outputCallback_)
        ->setErrorCallback(&outputCallback_);

    oboe::Result result = builder.openStream(outputStream_);
    if (result != oboe::Result::OK) {
        builder.setSharingMode(oboe::SharingMode::Shared);
        result = builder.openStream(outputStream_);
    }
    if (result != oboe::Result::OK || !outputStream_) {
        outputStream_.reset();
        return false;
    }

    const int32_t burst = outputStream_->getFramesPerBurst();
    if (burst > 0) {
        outputStream_->setBufferSizeInFrames(burst * 2);
    }
    return true;
}

void AudioEngine::closeStreams() {
    if (inputStream_) {
        inputStream_->stop();
        inputStream_->close();
        inputStream_.reset();
    }
    if (outputStream_) {
        outputStream_->stop();
        outputStream_->close();
        outputStream_.reset();
    }
}

void AudioEngine::setVoiceParams(const VoiceParams& params) noexcept {
    paramEnabled_.store(params.enabled, std::memory_order_relaxed);
    paramPitch_.store(params.pitchSemitones, std::memory_order_relaxed);
    paramFormant_.store(params.formantShift, std::memory_order_relaxed);
    paramNoiseSup_.store(params.noiseSuppression, std::memory_order_relaxed);
    paramMicGain_.store(params.micGainDb, std::memory_order_relaxed);
    paramBreath_.store(params.breathiness, std::memory_order_relaxed);
    paramSmooth_.store(params.smoothing, std::memory_order_relaxed);
}

void AudioEngine::setMode(EngineMode mode) noexcept {
    const int32_t next = static_cast<int32_t>(mode);
    if (mode_.exchange(next, std::memory_order_acq_rel) != next) {
        aiInputRing_.reset();
        aiOutputRing_.reset();
    }
}

void AudioEngine::setMonitorEnabled(bool enabled) noexcept {
    if (enabled && !monitorEnabled_.load(std::memory_order_relaxed)) {
        monitorRing_.reset();
    }
    monitorEnabled_.store(enabled, std::memory_order_relaxed);
}

void AudioEngine::attachVirtualMicPipe(int fd) {
    int newFd = -1;
    if (fd >= 0) {
        // Duplicate FD so Java/AIDL ParcelFileDescriptor can be closed independently
        newFd = ::dup(fd);
        if (newFd >= 0) {
            const int flags = ::fcntl(newFd, F_GETFL, 0);
            if (flags >= 0) {
                ::fcntl(newFd, F_SETFL, flags | O_NONBLOCK);
            }
            virtualMicRing_.reset();
            pipeBytesSent_.store(0, std::memory_order_relaxed);
        }
    }
    const int oldFd = pipeFd_.exchange(newFd, std::memory_order_acq_rel);
    if (oldFd >= 0) {
        ::close(oldFd);
    }
}

size_t AudioEngine::popAiInput16k(float* dst, size_t maxSamples) noexcept {
    return aiInputRing_.pop(dst, maxSamples);
}

size_t AudioEngine::pushAiOutput16k(const float* src, size_t numSamples) noexcept {
    if (numSamples == 0) return 0;

    const int32_t sr = sampleRate_.load(std::memory_order_relaxed);
    if (sr == kAiSampleRate) {
        return aiOutputRing_.push(src, numSamples);
    }

    // 1:3 linear-interpolated upsample from 16kHz AI output back to 48kHz native stream rate
    size_t pushed = 0;
    float localBuf[576]; // 192 * 3 samples
    size_t idx = 0;
    while (idx < numSamples) {
        const size_t chunk = std::min(numSamples - idx, size_t{192});
        size_t outPos = 0;
        for (size_t i = 0; i < chunk; ++i) {
            const float cur = src[idx + i];
            const float prev = lastAiUpsampleSample_;
            localBuf[outPos++] = prev + (cur - prev) * (1.0f / 3.0f);
            localBuf[outPos++] = prev + (cur - prev) * (2.0f / 3.0f);
            localBuf[outPos++] = cur;
            lastAiUpsampleSample_ = cur;
        }
        pushed += aiOutputRing_.push(localBuf, outPos);
        idx += chunk;
    }
    return pushed;
}

void AudioEngine::handleInputCallback(const float* input, int32_t numFrames) {
    if (numFrames <= 0) return;
    const size_t n = std::min(static_cast<size_t>(numFrames), kMaxFramesPerCallback);

    const VoiceParams params{
        .enabled = paramEnabled_.load(std::memory_order_relaxed),
        .pitchSemitones = paramPitch_.load(std::memory_order_relaxed),
        .formantShift = paramFormant_.load(std::memory_order_relaxed),
        .noiseSuppression = paramNoiseSup_.load(std::memory_order_relaxed),
        .micGainDb = paramMicGain_.load(std::memory_order_relaxed),
        .breathiness = paramBreath_.load(std::memory_order_relaxed),
        .smoothing = paramSmooth_.load(std::memory_order_relaxed)
    };

    float inRms = 0.0f;
    float outRms = 0.0f;

    const auto engineMode = static_cast<EngineMode>(mode_.load(std::memory_order_relaxed));
    if (engineMode == EngineMode::AI_NEURAL && params.enabled) {
        // 1. Real-time pre-processing (HPF + 3-band denoise + noise gate)
        dsp_.processPreOnly(input, scratchPre_.data(), n, params, inRms);

        // 2. Decimate 48kHz -> 16kHz (with anti-alias LPF) and enqueue for Kotlin ONNX thread
        const int32_t sr = sampleRate_.load(std::memory_order_relaxed);
        if (sr == kAiSampleRate) {
            aiInputRing_.push(scratchPre_.data(), n);
        } else {
            size_t decimCount = 0;
            for (size_t i = 0; i < n; ++i) {
                const float filtered = decimateAntiAliasLp_.process(scratchPre_[i]);
                if (decimatePhase_ == 0) {
                    scratchDecim_[decimCount++] = filtered;
                }
                decimatePhase_ = (decimatePhase_ + 1) % 3;
            }
            if (decimCount > 0) {
                aiInputRing_.push(scratchDecim_.data(), decimCount);
            }
        }

        // 3. Drain AI-converted samples if ready; otherwise emit silence (never leak raw male voice!)
        const size_t got = aiOutputRing_.pop(scratchAiRead_.data(), n);
        if (got < n) {
            std::memset(scratchAiRead_.data() + got, 0, (n - got) * sizeof(float));
        }

        // 4. Post-process AI vocoder audio (warmth/air EQ + de-esser + soft limiter)
        dsp_.processPostOnly(scratchAiRead_.data(), scratchOut_.data(), n, params, outRms);
    } else {
        // Ultra-Low Latency DSP path (< 25ms I/O + ~14ms pitch-synchronous shifter)
        dsp_.processBlock(input, scratchOut_.data(), n, params, true, inRms, outRms);
    }

    inputRms_.store(inRms, std::memory_order_relaxed);
    outputRms_.store(outRms, std::memory_order_relaxed);

    // Push into Shizuku virtual microphone ring buffer
    if (pipeFd_.load(std::memory_order_relaxed) >= 0) {
        virtualMicRing_.push(scratchOut_.data(), n);
    }

    // Push into local headphone monitor ring buffer (capped to prevent runaway latency)
    if (monitorEnabled_.load(std::memory_order_relaxed)) {
        if (monitorRing_.readAvailable() > 4096) {
            monitorRing_.skip(monitorRing_.readAvailable() - 1024);
        }
        monitorRing_.push(scratchOut_.data(), n);
    }
}

void AudioEngine::handleOutputCallback(float* output, int32_t numFrames) {
    if (numFrames <= 0) return;
    const size_t n = static_cast<size_t>(numFrames);

    if (!monitorEnabled_.load(std::memory_order_relaxed)) {
        std::memset(output, 0, n * sizeof(float));
        return;
    }

    const size_t popped = monitorRing_.pop(output, n);
    if (popped < n) {
        std::memset(output + popped, 0, (n - popped) * sizeof(float));
    }
}

void AudioEngine::pipeWriterLoop() {
    // Elevate thread priority to minimize IPC jitter into Shizuku's AudioTrack
    ::setpriority(PRIO_PROCESS, 0, -16);

    constexpr size_t kChunkFrames = 240; // 5ms @ 48kHz
    std::array<float, kChunkFrames> fBuf{};
    std::array<int16_t, kChunkFrames> pcmBuf{};

    while (pipeThreadRunning_.load(std::memory_order_acquire)) {
        const int fd = pipeFd_.load(std::memory_order_relaxed);
        if (fd < 0 || virtualMicRing_.readAvailable() < kChunkFrames) {
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
            continue;
        }

        // Prevent latency buildup if UserService drains slower temporarily
        if (virtualMicRing_.readAvailable() > kChunkFrames * 16) {
            virtualMicRing_.skip(virtualMicRing_.readAvailable() - kChunkFrames * 4);
        }

        const size_t n = virtualMicRing_.pop(fBuf.data(), kChunkFrames);
        for (size_t i = 0; i < n; ++i) {
            pcmBuf[i] = floatToS16(fBuf[i]);
        }

        const uint8_t* ptr = reinterpret_cast<const uint8_t*>(pcmBuf.data());
        size_t remaining = n * sizeof(int16_t);
        while (remaining > 0 && pipeThreadRunning_.load(std::memory_order_relaxed)) {
            const ssize_t written = ::write(fd, ptr, remaining);
            if (written > 0) {
                ptr += written;
                remaining -= static_cast<size_t>(written);
                pipeBytesSent_.fetch_add(static_cast<uint64_t>(written), std::memory_order_relaxed);
            } else if (written < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
                break; // Drop remainder gently rather than backing up latency
            } else {
                // Broken pipe (UserService stopped/restarted)
                LOGW("Virtual mic pipe write failed (errno=%d); detaching", errno);
                int expected = fd;
                if (pipeFd_.compare_exchange_strong(expected, -1)) {
                    ::close(fd);
                }
                break;
            }
        }
    }
}

void AudioEngine::updateLatencyEstimate() {
    float latencyMs = 0.0f;
    if (inputStream_) {
        const auto inLat = inputStream_->calculateLatencyMillis();
        if (inLat) {
            latencyMs += static_cast<float>(inLat.value());
        } else {
            latencyMs += 1000.0f * static_cast<float>(inputStream_->getBufferSizeInFrames())
                         / static_cast<float>(std::max(1, inputStream_->getSampleRate()));
        }
    }
    if (outputStream_ && monitorEnabled_.load(std::memory_order_relaxed)) {
        const auto outLat = outputStream_->calculateLatencyMillis();
        if (outLat) {
            latencyMs += static_cast<float>(outLat.value());
        }
    }
    ioLatencyMs_.store(latencyMs, std::memory_order_relaxed);
}

EngineTelemetry AudioEngine::getTelemetry() const noexcept {
    EngineTelemetry t{};
    t.inputRms = inputRms_.load(std::memory_order_relaxed);
    t.outputRms = outputRms_.load(std::memory_order_relaxed);
    t.ioLatencyMs = ioLatencyMs_.load(std::memory_order_relaxed);
    t.aiLatencyMs = aiLatencyMs_.load(std::memory_order_relaxed);
    t.sampleRate = sampleRate_.load(std::memory_order_relaxed);

    int32_t xruns = static_cast<int32_t>(monitorRing_.getUnderrunCount() + virtualMicRing_.getOverrunCount());
    if (inputStream_) {
        const auto r = inputStream_->getXRunCount();
        if (r) xruns += r.value();
        t.inputRunning = (inputStream_->getState() == oboe::StreamState::Started);
    }
    if (outputStream_) {
        const auto r = outputStream_->getXRunCount();
        if (r) xruns += r.value();
        t.monitorRunning = (outputStream_->getState() == oboe::StreamState::Started);
    }
    t.xrunCount = xruns;
    t.pipeBytesSent = pipeBytesSent_.load(std::memory_order_relaxed);
    t.pipeActive = (pipeFd_.load(std::memory_order_relaxed) >= 0);
    return t;
}

// ---------------------------------------------------------------------------
// Oboe callbacks & hot-plug auto-recovery
// ---------------------------------------------------------------------------

oboe::DataCallbackResult AudioEngine::InputCallback::onAudioReady(
    oboe::AudioStream*,
    void* audioData,
    int32_t numFrames
) {
    owner_.handleInputCallback(static_cast<const float*>(audioData), numFrames);
    return oboe::DataCallbackResult::Continue;
}

void AudioEngine::InputCallback::onErrorAfterClose(oboe::AudioStream*, oboe::Result error) {
    LOGW("Input stream disconnected (%s); attempting reopen", oboe::convertToText(error));
    if (error == oboe::Result::ErrorDisconnected && owner_.isRunning()) {
        std::lock_guard<std::mutex> lock(owner_.lifecycleMutex_);
        if (owner_.openInputStream(owner_.sampleRate_.load())) {
            owner_.inputStream_->requestStart();
            owner_.updateLatencyEstimate();
        }
    }
}

oboe::DataCallbackResult AudioEngine::OutputCallback::onAudioReady(
    oboe::AudioStream*,
    void* audioData,
    int32_t numFrames
) {
    owner_.handleOutputCallback(static_cast<float*>(audioData), numFrames);
    return oboe::DataCallbackResult::Continue;
}

void AudioEngine::OutputCallback::onErrorAfterClose(oboe::AudioStream*, oboe::Result error) {
    LOGW("Output stream disconnected (%s); attempting reopen", oboe::convertToText(error));
    if (error == oboe::Result::ErrorDisconnected && owner_.isRunning()) {
        std::lock_guard<std::mutex> lock(owner_.lifecycleMutex_);
        if (owner_.openOutputStream(owner_.sampleRate_.load())) {
            owner_.outputStream_->requestStart();
            owner_.updateLatencyEstimate();
        }
    }
}

} // namespace voxshift
