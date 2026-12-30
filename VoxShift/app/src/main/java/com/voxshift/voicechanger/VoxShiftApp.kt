package com.voxshift.voicechanger

import android.app.Application
import com.voxshift.voicechanger.audio.NativeAudioBridge
import com.voxshift.voicechanger.audio.VoiceConverter
import com.voxshift.voicechanger.model.TelemetryState
import com.voxshift.voicechanger.model.VoicePreset
import com.voxshift.voicechanger.model.VoiceSettings
import com.voxshift.voicechanger.shizuku.ShizukuAudioRouter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import rikka.shizuku.ShizukuProvider

/**
 * Application-scoped coordinator holding the single source of truth shared across
 * MainActivity, VoiceEngineService, and FloatingOverlayService with zero Binder overhead.
 */
class VoxShiftApp : Application() {

    lateinit var shizukuRouter: ShizukuAudioRouter
        private set

    lateinit var voiceConverter: VoiceConverter
        private set

    private val _settings = MutableStateFlow(VoiceSettings())
    val settings: StateFlow<VoiceSettings> = _settings.asStateFlow()

    private val _telemetry = MutableStateFlow(TelemetryState())
    val telemetry: StateFlow<TelemetryState> = _telemetry.asStateFlow()

    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        instance = this
        ShizukuProvider.enableMultiProcessSupport(false)
        shizukuRouter = ShizukuAudioRouter(this).also { it.register() }
        voiceConverter = VoiceConverter(this)
    }

    fun updateSettings(transform: (VoiceSettings) -> VoiceSettings) {
        _settings.update { current ->
            transform(current).also { next ->
                runCatching { NativeAudioBridge.applySettings(next) }
            }
        }
    }

    fun applyPreset(preset: VoicePreset) {
        updateSettings { cur ->
            if (preset == VoicePreset.CUSTOM) {
                cur.copy(preset = VoicePreset.CUSTOM)
            } else {
                cur.copy(
                    preset = preset,
                    pitchSemitones = preset.pitchSemitones,
                    formantShift = preset.formantShift,
                    noiseSuppression = preset.noiseSuppression,
                    micGainDb = preset.micGainDb,
                    breathiness = preset.breathiness,
                    smoothing = preset.smoothing
                )
            }
        }
    }

    fun updateTelemetry(state: TelemetryState) {
        _telemetry.value = state
    }

    fun setOverlayVisible(visible: Boolean) {
        _overlayVisible.value = visible
    }

    companion object {
        @Volatile
        lateinit var instance: VoxShiftApp
            private set
    }
}
