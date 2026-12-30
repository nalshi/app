package com.voxshift.voicechanger.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voxshift.voicechanger.VoxShiftApp
import com.voxshift.voicechanger.audio.VoiceConverter
import com.voxshift.voicechanger.model.ProcessingMode
import com.voxshift.voicechanger.model.ShizukuStatus
import com.voxshift.voicechanger.model.TelemetryState
import com.voxshift.voicechanger.model.VoicePreset
import com.voxshift.voicechanger.model.VoiceSettings
import com.voxshift.voicechanger.service.FloatingOverlayService
import com.voxshift.voicechanger.service.VoiceEngineService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app: VoxShiftApp = application as VoxShiftApp

    val settings: StateFlow<VoiceSettings> = app.settings
    val telemetry: StateFlow<TelemetryState> = app.telemetry
    val shizukuStatus: StateFlow<ShizukuStatus> = app.shizukuRouter.status
    val overlayVisible: StateFlow<Boolean> = app.overlayVisible

    private val _diagnosticsText = MutableStateFlow<String?>(null)
    val diagnosticsText: StateFlow<String?> = _diagnosticsText.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    fun toggleEngine(start: Boolean) {
        if (start) {
            VoiceEngineService.start(app)
        } else {
            VoiceEngineService.stop(app)
        }
    }

    fun setVoiceEnabled(enabled: Boolean) {
        app.updateSettings { it.copy(enabled = enabled) }
    }

    fun setMode(mode: ProcessingMode) {
        app.updateSettings { it.copy(mode = mode) }
    }

    fun selectPreset(preset: VoicePreset) {
        app.applyPreset(preset)
    }

    fun setPitch(semitones: Float) {
        app.updateSettings { it.copy(pitchSemitones = semitones, preset = VoicePreset.CUSTOM) }
    }

    fun setFormant(formant: Float) {
        app.updateSettings { it.copy(formantShift = formant, smoothing = 0.35f + formant * 0.55f, preset = VoicePreset.CUSTOM) }
    }

    fun setNoiseSuppression(level: Float) {
        app.updateSettings { it.copy(noiseSuppression = level, preset = VoicePreset.CUSTOM) }
    }

    fun setMicGainDb(db: Float) {
        app.updateSettings { it.copy(micGainDb = db, preset = VoicePreset.CUSTOM) }
    }

    fun setBreathiness(level: Float) {
        app.updateSettings { it.copy(breathiness = level, preset = VoicePreset.CUSTOM) }
    }

    fun setMonitorEnabled(enabled: Boolean) {
        app.updateSettings { it.copy(monitorEnabled = enabled) }
    }

    fun setMutePhysicalMic(enabled: Boolean) {
        app.updateSettings { it.copy(mutePhysicalMicOnInject = enabled) }
        if (telemetry.value.engineRunning) {
            VoiceEngineService.refreshRouting(app)
        }
    }

    fun setTargetPackage(pkg: String) {
        app.updateSettings { it.copy(targetPackage = pkg) }
        if (telemetry.value.engineRunning) {
            VoiceEngineService.refreshRouting(app)
        }
    }

    fun authorizeShizuku() {
        app.shizukuRouter.refreshPermissionState()
        app.shizukuRouter.requestPermission()
    }

    fun rebindRouting() {
        app.shizukuRouter.bindUserService()
        if (telemetry.value.engineRunning) {
            VoiceEngineService.refreshRouting(app)
        }
    }

    fun loadDiagnostics() {
        viewModelScope.launch {
            _diagnosticsText.value = app.shizukuRouter.fetchAudioDiagnostics()
        }
    }

    fun dismissDiagnostics() {
        _diagnosticsText.value = null
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun toggleOverlay(enable: Boolean) {
        if (!enable) {
            FloatingOverlayService.stop(app)
            return
        }
        if (Settings.canDrawOverlays(app)) {
            FloatingOverlayService.start(app)
            return
        }
        // Try silent Shizuku appops grant first; fallback to System Settings screen
        viewModelScope.launch {
            val grantedViaShizuku = app.shizukuRouter.tryGrantOverlayPermissionViaShizuku()
            if (grantedViaShizuku && Settings.canDrawOverlays(app)) {
                FloatingOverlayService.start(app)
            } else {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${app.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(intent)
                _statusBanner.value = "Enable 'Display over other apps' for the in-game overlay"
            }
        }
    }

    fun requestIgnoreBatteryOptimizations() {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(app.packageName)) {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${app.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
        } else {
            _statusBanner.value = "Already whitelisted from battery optimization"
        }
    }

    fun importOnnxModel(uri: Uri, targetFileName: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val dest = File(app.voiceConverter.modelsDir, targetFileName)
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        dest.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("Cannot read selected file")
                    app.voiceConverter.loadModels().getOrThrow()
                }
            }
            _statusBanner.value = result.fold(
                onSuccess = { backend -> "Imported $targetFileName • $backend" },
                onFailure = { err -> "Model import failed: ${err.message}" }
            )
        }
    }

    fun openShizukuApp() {
        val intent = app.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent != null) {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            _statusBanner.value = "Install Shizuku first (Wireless Debugging mode)"
        }
    }

    companion object {
        const val VC_FILE = VoiceConverter.VC_MODEL_FILENAME
        const val F0_FILE = VoiceConverter.F0_MODEL_FILENAME
    }
}
