#include "AudioEngine.h"

#include <jni.h>
#include <memory>

namespace {
std::unique_ptr<voxshift::AudioEngine> gEngine;

voxshift::AudioEngine& ensureEngine() {
    if (!gEngine) {
        gEngine = std::make_unique<voxshift::AudioEngine>();
    }
    return *gEngine;
}
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeStart(
    JNIEnv*,
    jobject,
    jint sampleRate
) {
    return ensureEngine().start(sampleRate) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeStop(
    JNIEnv*,
    jobject
) {
    if (gEngine) {
        gEngine->stop();
    }
}

JNIEXPORT void JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeSetParams(
    JNIEnv*,
    jobject,
    jboolean enabled,
    jfloat pitchSemitones,
    jfloat formantShift,
    jfloat noiseSuppression,
    jfloat micGainDb,
    jfloat breathiness,
    jfloat smoothing
) {
    voxshift::VoiceParams p{};
    p.enabled = (enabled == JNI_TRUE);
    p.pitchSemitones = pitchSemitones;
    p.formantShift = formantShift;
    p.noiseSuppression = noiseSuppression;
    p.micGainDb = micGainDb;
    p.breathiness = breathiness;
    p.smoothing = smoothing;
    ensureEngine().setVoiceParams(p);
}

JNIEXPORT void JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeSetMode(
    JNIEnv*,
    jobject,
    jint mode
) {
    ensureEngine().setMode(mode == 1 ? voxshift::EngineMode::AI_NEURAL : voxshift::EngineMode::DSP_ULTRA_LOW);
}

JNIEXPORT void JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeSetMonitorEnabled(
    JNIEnv*,
    jobject,
    jboolean enabled
) {
    ensureEngine().setMonitorEnabled(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeAttachVirtualMicPipe(
    JNIEnv*,
    jobject,
    jint fd
) {
    ensureEngine().attachVirtualMicPipe(fd);
}

JNIEXPORT void JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeSetAiLatencyMs(
    JNIEnv*,
    jobject,
    jfloat ms
) {
    ensureEngine().setAiLatencyMs(ms);
}

JNIEXPORT jint JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativePopAiInput16k(
    JNIEnv* env,
    jobject,
    jfloatArray dstArray,
    jint maxSamples
) {
    if (!gEngine || !dstArray || maxSamples <= 0) return 0;
    const jsize len = env->GetArrayLength(dstArray);
    const size_t count = static_cast<size_t>(maxSamples < len ? maxSamples : len);
    jfloat* ptr = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(dstArray, nullptr));
    if (!ptr) return 0;
    const size_t popped = gEngine->popAiInput16k(ptr, count);
    env->ReleasePrimitiveArrayCritical(dstArray, ptr, 0);
    return static_cast<jint>(popped);
}

JNIEXPORT jint JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativePushAiOutput16k(
    JNIEnv* env,
    jobject,
    jfloatArray srcArray,
    jint numSamples
) {
    if (!gEngine || !srcArray || numSamples <= 0) return 0;
    const jsize len = env->GetArrayLength(srcArray);
    const size_t count = static_cast<size_t>(numSamples < len ? numSamples : len);
    jfloat* ptr = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(srcArray, nullptr));
    if (!ptr) return 0;
    const size_t pushed = gEngine->pushAiOutput16k(ptr, count);
    env->ReleasePrimitiveArrayCritical(srcArray, ptr, JNI_ABORT);
    return static_cast<jint>(pushed);
}

/**
 * Returns packed float[8]:
 * [0] inputRms, [1] outputRms, [2] ioLatencyMs, [3] aiLatencyMs,
 * [4] sampleRate, [5] xrunCount, [6] pipeActive (1/0), [7] pipeBytesSentMB
 */
JNIEXPORT jfloatArray JNICALL
Java_com_voxshift_voicechanger_audio_NativeAudioBridge_nativeGetTelemetry(
    JNIEnv* env,
    jobject
) {
    jfloatArray out = env->NewFloatArray(8);
    if (!out) return nullptr;
    const auto t = ensureEngine().getTelemetry();
    const jfloat data[8] = {
        t.inputRms,
        t.outputRms,
        t.ioLatencyMs,
        t.aiLatencyMs,
        static_cast<jfloat>(t.sampleRate),
        static_cast<jfloat>(t.xrunCount),
        t.pipeActive ? 1.0f : 0.0f,
        static_cast<jfloat>(static_cast<double>(t.pipeBytesSent) / (1024.0 * 1024.0))
    };
    env->SetFloatArrayRegion(out, 0, 8, data);
    return out;
}

} // extern "C"
