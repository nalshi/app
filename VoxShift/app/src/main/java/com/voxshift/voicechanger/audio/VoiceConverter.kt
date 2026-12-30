package com.voxshift.voicechanger.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.os.Process
import android.util.Log
import com.voxshift.voicechanger.model.ProcessingMode
import com.voxshift.voicechanger.model.VoiceSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.EnumSet
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Real-time AI voice conversion & smoothing pipeline powered by ONNX Runtime Mobile.
 *
 * Designed for Snapdragon 8 Gen 1 (SM8450 / Adreno 730 / Hexagon HTP V69):
 *  - Attempts NNAPI Execution Provider with `USE_FP16` first.
 *  - Automatically falls back to multi-threaded XNNPACK/CPU (`OptLevel.ALL_OPT`) if an
 *    ONNX graph contains dynamic ops or operators unsupported by the OEM NNAPI HAL driver
 *    (common on quantized RVC-lite / So-VITS-SVC graphs).
 *  - Supports optional paired F0 model (`f0_model.onnx`, e.g. RMVPE-lite / CREPE-tiny);
 *    when absent, uses an integrated zero-allocation YIN pitch tracker.
 *  - Applies SOLA (Synchronized Overlap-Add) crossfading, RMS loudness matching, and
 *    spectral formant tilt smoothing so chunk boundaries never click or sound metallic.
 *
 * Expected user-imported model directory: `<filesDir>/models/`
 *  - `vc_model.onnx` : Quantized FP16/INT8 streaming RVC-lite / So-VITS-SVC synthesizer
 *                      accepting audio/feature waveform `[1, N]`, optional `f0` `[1, T]`
 *                      and optional `pitch_shift` / `sid` tensors.
 *  - `f0_model.onnx` : Optional RMVPE-lite / CREPE-tiny F0 estimator `[1, N] -> [1, T]`.
 *
 * Note on latency: Neural chunked voice conversion inherently adds 150–320ms algorithmic
 * context/crossfade latency on mobile CPUs/NPUs; switch to `DSP_ULTRA_LOW` for <35ms chat.
 */
class VoiceConverter(private val context: Context) {

    val modelsDir: File = File(context.filesDir, "models").apply { mkdirs() }
    val vcModelFile: File get() = File(modelsDir, VC_MODEL_FILENAME)
    val f0ModelFile: File get() = File(modelsDir, F0_MODEL_FILENAME)

    private var ortEnv: OrtEnvironment? = null
    private var vcSession: OrtSession? = null
    private var f0Session: OrtSession? = null

    @Volatile var activeBackendLabel: String = "CPU (No model loaded)"
        private set
    @Volatile var isModelLoaded: Boolean = false
        private set

    private var workerJob: Job? = null
    private var rollingContext = FloatArray(CONTEXT_SAMPLES)
    private var prevTailOverlap = FloatArray(OVERLAP_SAMPLES)
    private var smoothedF0Hz = 140f

    // Pre-allocated Hann fade tables for SOLA chunk splicing
    private val fadeIn = FloatArray(OVERLAP_SAMPLES) { i ->
        0.5f * (1f - cos(PI * i / OVERLAP_SAMPLES)).toFloat()
    }
    private val fadeOut = FloatArray(OVERLAP_SAMPLES) { i -> 1f - fadeIn[i] }

    /**
     * Loads `vc_model.onnx` (and optional `f0_model.onnx`) using NNAPI FP16 with CPU fallback.
     * Safe to invoke from IO dispatcher whenever the user imports a new voice model.
     */
    @Synchronized
    fun loadModels(): Result<String> {
        releaseSessions()
        if (!vcModelFile.exists() || vcModelFile.length() < 1024L) {
            isModelLoaded = false
            activeBackendLabel = "No vc_model.onnx imported (DSP fallback active)"
            return Result.success(activeBackendLabel)
        }

        return try {
            val env = OrtEnvironment.getEnvironment()
            ortEnv = env

            // Attempt NNAPI FP16 first for SM8450 acceleration, fallback to CPU if driver rejects graph
            val (session, backend) = createSessionWithFallback(env, vcModelFile.absolutePath, tryNnapi = true)
            vcSession = session
            activeBackendLabel = backend

            if (f0ModelFile.exists() && f0ModelFile.length() > 1024L) {
                val (f0Sess, f0Backend) = createSessionWithFallback(env, f0ModelFile.absolutePath, tryNnapi = true)
                f0Session = f0Sess
                activeBackendLabel = "$backend + F0:$f0Backend"
            }

            isModelLoaded = true
            Log.i(TAG, "Loaded ONNX models: $activeBackendLabel")
            Result.success(activeBackendLabel)
        } catch (t: Throwable) {
            releaseSessions()
            isModelLoaded = false
            activeBackendLabel = "Load failed: ${t.message}"
            Log.e(TAG, "Failed to load ONNX models", t)
            Result.failure(t)
        }
    }

    private fun createSessionWithFallback(
        env: OrtEnvironment,
        modelPath: String,
        tryNnapi: Boolean
    ): Pair<OrtSession, String> {
        if (tryNnapi) {
            var nnapiOpts: OrtSession.SessionOptions? = null
            try {
                nnapiOpts = buildSessionOptions(useNnapi = true)
                val sess = env.createSession(modelPath, nnapiOpts)
                return sess to "NNAPI-FP16"
            } catch (t: Throwable) {
                Log.w(TAG, "NNAPI EP rejected graph ($modelPath): ${t.message}; falling back to CPU")
                nnapiOpts?.close()
            }
        }
        val cpuOpts = buildSessionOptions(useNnapi = false)
        val sess = env.createSession(modelPath, cpuOpts)
        return sess to "CPU-XNNPACK(4T)"
    }

    private fun buildSessionOptions(useNnapi: Boolean): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setMemoryPatternOptimization(true)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            // Pin intra-op threads to Snapdragon 8 Gen 1's 1x Cortex-X2 + 3x Cortex-A710 big cluster
            setIntraOpNumThreads(4)
            setInterOpNumThreads(1)
            if (useNnapi) {
                addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            }
        }
    }

    /** Starts the background 16kHz ring-buffer <-> ONNX inference loop. */
    fun startWorker(scope: CoroutineScope, settingsProvider: () -> VoiceSettings) {
        if (workerJob?.isActive == true) return
        rollingContext.fill(0f)
        prevTailOverlap.fill(0f)

        workerJob = scope.launch(Dispatchers.Default) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val hopBuf = FloatArray(HOP_SAMPLES)
            var hopFill = 0
            val tmpPop = FloatArray(HOP_SAMPLES)

            while (isActive) {
                val settings = settingsProvider()
                if (!settings.enabled || settings.mode != ProcessingMode.AI_NEURAL) {
                    hopFill = 0
                    NativeAudioBridge.setAiLatencyMs(0f)
                    delay(15L)
                    continue
                }

                val need = HOP_SAMPLES - hopFill
                val got = NativeAudioBridge.popAiInput16k(tmpPop, need)
                if (got > 0) {
                    System.arraycopy(tmpPop, 0, hopBuf, hopFill, got)
                    hopFill += got
                } else {
                    delay(3L)
                    continue
                }

                if (hopFill < HOP_SAMPLES) continue
                hopFill = 0

                val t0Ns = System.nanoTime()
                val convertedHop = processHop(hopBuf, settings)
                val inferMs = (System.nanoTime() - t0Ns) / 1_000_000f

                // Algorithmic latency = hop window + overlap crossfade + measured inference duration
                val hopMs = (HOP_SAMPLES * 1000f) / SAMPLE_RATE_16K
                val overlapMs = (OVERLAP_SAMPLES * 1000f) / SAMPLE_RATE_16K
                NativeAudioBridge.setAiLatencyMs(hopMs + overlapMs + inferMs)

                NativeAudioBridge.pushAiOutput16k(convertedHop, convertedHop.size)
            }
        }
    }

    fun stopWorker() {
        workerJob?.cancel()
        workerJob = null
        NativeAudioBridge.setAiLatencyMs(0f)
    }

    private fun processHop(hop: FloatArray, settings: VoiceSettings): FloatArray {
        // Shift rolling context window (provides acoustic lookback for HuBERT/RVC-lite)
        val keep = CONTEXT_SAMPLES - HOP_SAMPLES
        System.arraycopy(rollingContext, HOP_SAMPLES, rollingContext, 0, keep)
        System.arraycopy(hop, 0, rollingContext, keep, HOP_SAMPLES)

        val inputRms = computeRms(hop)
        // Skip expensive neural vocoder inference during silence frames to save battery & thermals
        if (inputRms < SILENCE_BYPASS_RMS) {
            prevTailOverlap.fill(0f)
            return FloatArray(HOP_SAMPLES)
        }

        val rawConverted = runCatching {
            if (isModelLoaded && vcSession != null && ortEnv != null) {
                runOnnxConversion(rollingContext, settings)
            } else {
                // Real-time YIN-guided spectral/pitch fallback when no external .onnx file is imported
                runYinPitchFallback(hop, settings)
            }
        }.getOrElse { err ->
            Log.w(TAG, "Inference hop failed, using fallback: ${err.message}")
            runYinPitchFallback(hop, settings)
        }

        // Extract latest HOP_SAMPLES + OVERLAP_SAMPLES slice if model returned full context
        val hopOut = if (rawConverted.size >= HOP_SAMPLES) {
            rawConverted.copyOfRange(rawConverted.size - HOP_SAMPLES, rawConverted.size)
        } else {
            FloatArray(HOP_SAMPLES).also { dst ->
                System.arraycopy(rawConverted, 0, dst, 0, min(rawConverted.size, HOP_SAMPLES))
            }
        }

        // 1. Loudness follower keeps speaking dynamics expressive and natural
        val outRms = computeRms(hopOut)
        if (outRms > 1e-4f) {
            val targetRms = inputRms * 10f.pow(0.05f * 1.5f) // gentle +1.5 dB female vocal presence match
            val gain = (targetRms / outRms).coerceIn(0.35f, 3.0f)
            val blend = 0.65f
            val finalGain = 1f + (gain - 1f) * blend
            for (i in hopOut.indices) hopOut[i] *= finalGain
        }

        // 2. Formant brightness tilt & smoothness low-pass shaping
        applySmoothingTilt(hopOut, settings.formantShift, settings.smoothing)

        // 3. SOLA crossfade at chunk head removes block-boundary clicks
        val searchMax = min(SOLA_SEARCH_SAMPLES, hopOut.size - OVERLAP_SAMPLES).coerceAtLeast(0)
        var bestOffset = 0
        if (searchMax > 0) {
            var bestCorr = Float.NEGATIVE_INFINITY
            for (off in 0..searchMax step 2) {
                var corr = 0f
                for (i in 0 until OVERLAP_SAMPLES step 2) {
                    corr += prevTailOverlap[i] * hopOut[off + i]
                }
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestOffset = off
                }
            }
        }

        val spliced = FloatArray(HOP_SAMPLES)
        for (i in 0 until OVERLAP_SAMPLES) {
            val srcIdx = (bestOffset + i).coerceAtMost(hopOut.lastIndex)
            spliced[i] = prevTailOverlap[i] * fadeOut[i] + hopOut[srcIdx] * fadeIn[i]
        }
        for (i in OVERLAP_SAMPLES until HOP_SAMPLES) {
            val srcIdx = (bestOffset + i).coerceAtMost(hopOut.lastIndex)
            spliced[i] = hopOut[srcIdx]
        }

        // Save end of current chunk for next crossfade
        System.arraycopy(hopOut, max(0, hopOut.size - OVERLAP_SAMPLES), prevTailOverlap, 0, OVERLAP_SAMPLES)
        return spliced
    }

    /**
     * Executes ONNX inference dynamically matching common RVC-lite / So-VITS-SVC tensor names.
     */
    private fun runOnnxConversion(contextAudio: FloatArray, settings: VoiceSettings): FloatArray {
        val env = ortEnv!!
        val session = vcSession!!
        val inputs = mutableMapOf<String, OnnxTensor>()

        try {
            val baseF0Frames = extractF0Curve(contextAudio, env)
            val pitchMult = 2.0.pow(settings.pitchSemitones.toDouble() / 12.0).toFloat()
            val shiftedF0 = FloatArray(baseF0Frames.size) { i ->
                if (baseF0Frames[i] > 0f) (baseF0Frames[i] * pitchMult).coerceIn(60f, 1100f) else 0f
            }

            // Populate tensors based on the loaded graph's declared input names
            for ((name, _) in session.inputInfo) {
                val lower = name.lowercase()
                when {
                    lower.contains("audio") || lower.contains("phone") || lower.contains("wave") || lower == "x" -> {
                        inputs[name] = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(contextAudio),
                            longArrayOf(1L, contextAudio.size.toLong())
                        )
                    }
                    lower.contains("f0") || lower == "pitchf" -> {
                        inputs[name] = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(shiftedF0),
                            longArrayOf(1L, shiftedF0.size.toLong())
                        )
                    }
                    lower == "pitch" -> {
                        // Mel-quantized integer pitch bin (RVC standard: 1..255)
                        val bins = LongArray(shiftedF0.size) { i ->
                            val hz = shiftedF0[i]
                            if (hz <= 0f) 1L else ((1127.0 * kotlin.math.ln(1.0 + hz / 700.0)).toLong() / 10L).coerceIn(1L, 255L)
                        }
                        inputs[name] = OnnxTensor.createTensor(
                            env,
                            LongBuffer.wrap(bins),
                            longArrayOf(1L, bins.size.toLong())
                        )
                    }
                    lower.contains("sid") || lower.contains("speaker") -> {
                        inputs[name] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(0L)), longArrayOf(1L))
                    }
                    lower.contains("length") -> {
                        inputs[name] = OnnxTensor.createTensor(
                            env,
                            LongBuffer.wrap(longArrayOf(shiftedF0.size.toLong())),
                            longArrayOf(1L)
                        )
                    }
                    lower.contains("formant") -> {
                        inputs[name] = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(floatArrayOf(settings.formantShift)),
                            longArrayOf(1L)
                        )
                    }
                }
            }

            if (inputs.isEmpty()) {
                val firstName = session.inputNames.first()
                inputs[firstName] = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(contextAudio),
                    longArrayOf(1L, contextAudio.size.toLong())
                )
            }

            session.run(inputs).use { result ->
                val raw = result[0].value
                return flattenAudioOutput(raw)
            }
        } finally {
            inputs.values.forEach { runCatching { it.close() } }
        }
    }

    /** Runs optional RMVPE-lite / CREPE-tiny ONNX F0 model, or lightweight YIN fallback. */
    private fun extractF0Curve(audio: FloatArray, env: OrtEnvironment): FloatArray {
        val f0Sess = f0Session
        if (f0Sess != null) {
            runCatching {
                val inputName = f0Sess.inputNames.first()
                val tensor = OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(audio),
                    longArrayOf(1L, audio.size.toLong())
                )
                try {
                    f0Sess.run(mapOf(inputName to tensor)).use { out ->
                        return flattenAudioOutput(out[0].value)
                    }
                } finally {
                    tensor.close()
                }
            }.onFailure {
                Log.w(TAG, "f0_model.onnx inference failed, falling back to YIN: ${it.message}")
            }
        }

        val hop = 160 // 10ms frames @ 16kHz
        val numFrames = max(1, audio.size / hop)
        val f0 = FloatArray(numFrames)
        for (i in 0 until numFrames) {
            val start = i * hop
            val end = min(audio.size, start + 512)
            if (end - start < 256) {
                f0[i] = smoothedF0Hz
            } else {
                val est = estimateYinF0(audio, start, end - start)
                if (est > 0f) {
                    smoothedF0Hz = 0.72f * smoothedF0Hz + 0.28f * est
                    f0[i] = smoothedF0Hz
                } else {
                    f0[i] = 0f
                }
            }
        }
        return f0
    }

    /**
     * Lightweight YIN cumulative mean normalized difference F0 estimator (no heap allocs).
     */
    private fun estimateYinF0(buf: FloatArray, offset: Int, len: Int): Float {
        val minLag = SAMPLE_RATE_16K / 380 // 380Hz max
        val maxLag = min(SAMPLE_RATE_16K / 75, len / 2) // 75Hz min
        if (maxLag <= minLag) return 0f

        var runningSum = 0f
        var bestLag = -1
        var bestVal = 1f
        val threshold = 0.16f

        for (tau in 1..maxLag) {
            var diff = 0f
            val limit = len - tau
            for (j in 0 until limit step 2) {
                val d = buf[offset + j] - buf[offset + j + tau]
                diff += d * d
            }
            runningSum += diff
            val cmnd = if (runningSum > 1e-6f) diff * tau / runningSum else 1f
            if (tau >= minLag) {
                if (cmnd < threshold) {
                    bestLag = tau
                    break
                }
                if (cmnd < bestVal) {
                    bestVal = cmnd
                    bestLag = tau
                }
            }
        }

        if (bestLag <= 0 || bestVal > 0.42f) return 0f
        return SAMPLE_RATE_16K.toFloat() / bestLag.toFloat()
    }

    /**
     * YIN-guided overlap-add pitch shifter fallback used if `vc_model.onnx` is not imported.
     */
    private fun runYinPitchFallback(hop: FloatArray, settings: VoiceSettings): FloatArray {
        val ratio = 2.0.pow(settings.pitchSemitones.toDouble() / 12.0).toFloat()
        val f0 = estimateYinF0(hop, 0, hop.size)
        val period = if (f0 > 75f) (SAMPLE_RATE_16K / f0).coerceIn(45f, 210f) else 115f
        val grain = (period * 3f).coerceIn(220f, 520f)
        val out = FloatArray(hop.size)
        var phase = 0f
        for (i in hop.indices) {
            phase += (1f - ratio) / grain
            if (phase >= 1f) phase -= 1f
            if (phase < 0f) phase += 1f
            val phaseB = if (phase + 0.5f >= 1f) phase - 0.5f else phase + 0.5f
            val idxA = (i - phase * grain).coerceIn(0f, (hop.size - 1).toFloat()).toInt()
            val idxB = (i - phaseB * grain).coerceIn(0f, (hop.size - 1).toFloat()).toInt()
            val wA = 0.5f * (1f - cos(2.0 * PI * phase)).toFloat()
            out[i] = hop[idxA] * wA + hop[idxB] * (1f - wA)
        }
        return out
    }

    /** One-pole formant tilt / warmth smoothing filter eliminating harsh vocoder fizz. */
    private fun applySmoothingTilt(samples: FloatArray, formant: Float, smoothing: Float) {
        val cutoffHz = 5200f + formant * 2000f - smoothing * 1800f
        val alpha = (1f - exp(-2.0 * PI * cutoffHz / SAMPLE_RATE_16K)).toFloat().coerceIn(0.1f, 0.99f)
        var lp = 0f
        val dryMix = 0.25f + (1f - smoothing) * 0.55f
        for (i in samples.indices) {
            lp += alpha * (samples[i] - lp)
            samples[i] = samples[i] * dryMix + lp * (1f - dryMix)
        }
    }

    private fun flattenAudioOutput(raw: Any?): FloatArray {
        return when (raw) {
            is FloatArray -> raw
            is Array<*> -> {
                val first = raw.firstOrNull()
                if (first is FloatArray) first else flattenAudioOutput(first)
            }
            else -> FloatArray(0)
        }
    }

    private fun computeRms(buf: FloatArray): Float {
        if (buf.isEmpty()) return 0f
        var sum = 0.0
        for (v in buf) sum += v * v
        return sqrt(sum / buf.size).toFloat()
    }

    @Synchronized
    fun releaseSessions() {
        runCatching { vcSession?.close() }
        runCatching { f0Session?.close() }
        vcSession = null
        f0Session = null
        isModelLoaded = false
    }

    fun release() {
        stopWorker()
        releaseSessions()
    }

    companion object {
        private const val TAG = "VoiceConverter"
        const val VC_MODEL_FILENAME = "vc_model.onnx"
        const val F0_MODEL_FILENAME = "f0_model.onnx"

        const val SAMPLE_RATE_16K = 16000
        const val HOP_SAMPLES = 2560       // 160ms hop chunk
        const val CONTEXT_SAMPLES = 5120   // 320ms lookback context
        const val OVERLAP_SAMPLES = 320    // 20ms SOLA crossfade
        const val SOLA_SEARCH_SAMPLES = 160
        private const val SILENCE_BYPASS_RMS = 0.0045f
    }
}
