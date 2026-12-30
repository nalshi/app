package com.voxshift.voicechanger.audio

import com.voxshift.voicechanger.model.ProcessingMode
import com.voxshift.voicechanger.model.VoiceSettings

/** Snapshot of raw native telemetry read lock-free from C++ atomics. */
data class NativeTelemetry(
    val inputRms: Float,
    val outputRms: Float,
    val ioLatencyMs: Float,
    val aiLatencyMs: Float,
    val sampleRate: Int,
    val xrunCount: Int,
    val pipeActive: Boolean,
    val pipeBytesSentMb: Float
)

/**
 * JNI wrapper around `libvoxshift_audio.so` (Oboe AAudio + Lock-Free SPSC Ring Buffers + DSP).
 */
object NativeAudioBridge {

    init {
        System.loadLibrary("voxshift_audio")
    }

    fun start(sampleRate: Int = 48000): Boolean = nativeStart(sampleRate)

    fun stop() = nativeStop()

    fun applySettings(settings: VoiceSettings) {
        nativeSetParams(
            enabled = settings.enabled,
            pitchSemitones = settings.pitchSemitones,
            formantShift = settings.formantShift,
            noiseSuppression = settings.noiseSuppression,
            micGainDb = settings.micGainDb,
            breathiness = settings.breathiness,
            smoothing = settings.smoothing
        )
        nativeSetMode(settings.mode.nativeId)
        nativeSetMonitorEnabled(settings.monitorEnabled)
    }

    fun setMode(mode: ProcessingMode) = nativeSetMode(mode.nativeId)

    fun setMonitorEnabled(enabled: Boolean) = nativeSetMonitorEnabled(enabled)

    fun attachVirtualMicPipe(fd: Int) = nativeAttachVirtualMicPipe(fd)

    fun detachVirtualMicPipe() = nativeAttachVirtualMicPipe(-1)

    fun setAiLatencyMs(ms: Float) = nativeSetAiLatencyMs(ms)

    fun popAiInput16k(dst: FloatArray, maxSamples: Int = dst.size): Int =
        nativePopAiInput16k(dst, maxSamples)

    fun pushAiOutput16k(src: FloatArray, numSamples: Int = src.size): Int =
        nativePushAiOutput16k(src, numSamples)

    fun getTelemetry(): NativeTelemetry {
        val raw = nativeGetTelemetry()
        if (raw.size < 8) {
            return NativeTelemetry(0f, 0f, 0f, 0f, 48000, 0, false, 0f)
        }
        return NativeTelemetry(
            inputRms = raw[0],
            outputRms = raw[1],
            ioLatencyMs = raw[2],
            aiLatencyMs = raw[3],
            sampleRate = raw[4].toInt(),
            xrunCount = raw[5].toInt(),
            pipeActive = raw[6] > 0.5f,
            pipeBytesSentMb = raw[7]
        )
    }

    private external fun nativeStart(sampleRate: Int): Boolean
    private external fun nativeStop()
    private external fun nativeSetParams(
        enabled: Boolean,
        pitchSemitones: Float,
        formantShift: Float,
        noiseSuppression: Float,
        micGainDb: Float,
        breathiness: Float,
        smoothing: Float
    )
    private external fun nativeSetMode(mode: Int)
    private external fun nativeSetMonitorEnabled(enabled: Boolean)
    private external fun nativeAttachVirtualMicPipe(fd: Int)
    private external fun nativeSetAiLatencyMs(ms: Float)
    private external fun nativePopAiInput16k(dstArray: FloatArray, maxSamples: Int): Int
    private external fun nativePushAiOutput16k(srcArray: FloatArray, numSamples: Int): Int
    private external fun nativeGetTelemetry(): FloatArray
}
