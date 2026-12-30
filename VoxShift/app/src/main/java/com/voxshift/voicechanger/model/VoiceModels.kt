package com.voxshift.voicechanger.model

/** Operating engine pipeline mode. */
enum class ProcessingMode(val nativeId: Int, val label: String, val latencyNote: String) {
    DSP_ULTRA_LOW(
        nativeId = 0,
        label = "Ultra-Low DSP",
        latencyNote = "18–35 ms total (Hardware I/O + Pitch-Sync Shifter)"
    ),
    AI_NEURAL(
        nativeId = 1,
        label = "AI Neural (ONNX)",
        latencyNote = "150–320 ms total (HuBERT/RVC-lite + Vocoder)"
    )
}

/** Curated Male-to-Female voice presets tuned for PUBG Mobile voice chat clarity. */
enum class VoicePreset(
    val displayName: String,
    val pitchSemitones: Float,
    val formantShift: Float,
    val noiseSuppression: Float,
    val micGainDb: Float,
    val breathiness: Float,
    val smoothing: Float
) {
    SOFT_GIRL(
        displayName = "Soft Girl",
        pitchSemitones = 5.2f,
        formantShift = 0.68f,
        noiseSuppression = 0.72f,
        micGainDb = 2.5f,
        breathiness = 0.22f,
        smoothing = 0.78f
    ),
    NATURAL_FEMALE(
        displayName = "Natural Female",
        pitchSemitones = 4.4f,
        formantShift = 0.58f,
        noiseSuppression = 0.65f,
        micGainDb = 2.0f,
        breathiness = 0.10f,
        smoothing = 0.64f
    ),
    ANIME_CUTE(
        displayName = "Anime / Cute",
        pitchSemitones = 7.4f,
        formantShift = 0.85f,
        noiseSuppression = 0.76f,
        micGainDb = 3.0f,
        breathiness = 0.16f,
        smoothing = 0.55f
    ),
    CUSTOM(
        displayName = "Custom",
        pitchSemitones = 5.0f,
        formantShift = 0.62f,
        noiseSuppression = 0.70f,
        micGainDb = 2.0f,
        breathiness = 0.12f,
        smoothing = 0.65f
    )
}

/** Immutable DSP/AI tuning parameters sent atomically to C++ and ONNX layers. */
data class VoiceSettings(
    val enabled: Boolean = true,
    val mode: ProcessingMode = ProcessingMode.DSP_ULTRA_LOW,
    val preset: VoicePreset = VoicePreset.NATURAL_FEMALE,
    val pitchSemitones: Float = VoicePreset.NATURAL_FEMALE.pitchSemitones,
    val formantShift: Float = VoicePreset.NATURAL_FEMALE.formantShift,
    val noiseSuppression: Float = VoicePreset.NATURAL_FEMALE.noiseSuppression,
    val micGainDb: Float = VoicePreset.NATURAL_FEMALE.micGainDb,
    val breathiness: Float = VoicePreset.NATURAL_FEMALE.breathiness,
    val smoothing: Float = VoicePreset.NATURAL_FEMALE.smoothing,
    val monitorEnabled: Boolean = false,
    val shizukuRoutingEnabled: Boolean = true,
    val mutePhysicalMicOnInject: Boolean = false,
    val targetPackage: String = PubgPackages.GLOBAL
)

/** Known PUBG Mobile package identifiers for UID-targeted AudioMixingRule injection. */
object PubgPackages {
    const val ALL_APPS = "*"
    const val GLOBAL = "com.tencent.ig"
    const val BGMI = "com.pubg.imobile"
    const val KOREA = "com.pubg.krmobile"
    const val VIETNAM = "com.vng.pubgmobile"
    const val TAIWAN = "com.rekoo.pubgm"

    val options = listOf(
        GLOBAL to "PUBG Global",
        BGMI to "BGMI (India)",
        KOREA to "PUBG KR",
        VIETNAM to "PUBG VN",
        TAIWAN to "PUBG TW",
        ALL_APPS to "All Mic Apps"
    )
}

/** Shizuku server & virtual-mic router status. */
data class ShizukuStatus(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val userServiceBound: Boolean = false,
    val routingActive: Boolean = false,
    val serviceUid: Int = -1,
    val selinuxContext: String = "unknown",
    val message: String = "Waiting for Shizuku"
)

/** Live performance metrics polled at ~15 Hz from Oboe + Thermal API. */
data class TelemetryState(
    val engineRunning: Boolean = false,
    val inputRms: Float = 0f,
    val outputRms: Float = 0f,
    val ioLatencyMs: Float = 0f,
    val aiLatencyMs: Float = 0f,
    val sampleRate: Int = 48000,
    val xrunCount: Int = 0,
    val pipeActive: Boolean = false,
    val pipeBytesSentMb: Float = 0f,
    val socTempC: Float = -1f,
    val thermalStatusLabel: String = "Nominal",
    val onnxBackend: String = "CPU (No model loaded)",
    val modelsLoaded: Boolean = false
) {
    val totalLatencyMs: Float
        get() = ioLatencyMs + if (aiLatencyMs > 0f) aiLatencyMs else 14f
}
