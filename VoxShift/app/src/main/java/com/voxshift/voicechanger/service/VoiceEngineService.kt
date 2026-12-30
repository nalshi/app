package com.voxshift.voicechanger.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.voxshift.voicechanger.R
import com.voxshift.voicechanger.VoxShiftApp
import com.voxshift.voicechanger.audio.NativeAudioBridge
import com.voxshift.voicechanger.model.TelemetryState
import com.voxshift.voicechanger.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground Service keeping the Oboe low-latency audio pipeline, ONNX AI worker,
 * and Shizuku virtual microphone pipe alive while PUBG Mobile is in the foreground.
 *
 * Motorola Edge 30 Pro (MyUX Android 13/14) hardening:
 *  - Declares `FOREGROUND_SERVICE_TYPE_MICROPHONE` explicitly via ServiceCompat.
 *  - Holds a scoped PARTIAL_WAKE_LOCK while active to prevent Doze CPU throttling.
 *  - Monitors Qualcomm thermal status via PowerManager + optional Shizuku thermal_zone read.
 */
class VoiceEngineService : LifecycleService() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var telemetryJob: Job? = null
    private var thermalStatusLabel: String = "Nominal"
    private var cachedSocTempC: Float = -1f
    private var engineRunning: Boolean = false

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalStatusLabel = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "Nominal"
            PowerManager.THERMAL_STATUS_LIGHT -> "Warm"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "Hot"
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
            else -> "Unknown"
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.addThermalStatusListener(thermalListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngine()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_ROUTING -> {
                lifecycleScope.launch { attachShizukuRoutingIfEnabled() }
                return START_STICKY
            }
            else -> {
                promoteToForeground()
                startEngine()
                return START_STICKY
            }
        }
    }

    private fun promoteToForeground() {
        val notification = buildNotification("Active — Ultra-Low Latency Ready")
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun startEngine() {
        if (engineRunning) return
        val app = VoxShiftApp.instance

        acquireWakeLock()

        val started = NativeAudioBridge.start(48000)
        if (!started) {
            Log.e(TAG, "Oboe AudioEngine failed to start")
            releaseWakeLock()
            stopSelf()
            return
        }

        engineRunning = true
        NativeAudioBridge.applySettings(app.settings.value)

        // Load ONNX models off main thread & start AI worker
        lifecycleScope.launch(Dispatchers.IO) {
            app.voiceConverter.loadModels()
            app.voiceConverter.startWorker(lifecycleScope) { app.settings.value }
            attachShizukuRoutingIfEnabled()
        }

        startTelemetryLoop()
        updateNotification("Live • ${app.settings.value.preset.displayName} • ${app.settings.value.mode.label}")
    }

    private suspend fun attachShizukuRoutingIfEnabled() {
        val app = VoxShiftApp.instance
        val settings = app.settings.value
        if (!settings.shizukuRoutingEnabled) {
            NativeAudioBridge.detachVirtualMicPipe()
            app.shizukuRouter.stopRouting()
            return
        }
        val pfd = app.shizukuRouter.startRouting(
            sampleRate = 48000,
            targetPackage = settings.targetPackage,
            mutePhysicalMic = settings.mutePhysicalMicOnInject
        )
        if (pfd != null) {
            NativeAudioBridge.attachVirtualMicPipe(pfd.fd)
        } else {
            NativeAudioBridge.detachVirtualMicPipe()
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = lifecycleScope.launch(Dispatchers.IO) {
            val app = VoxShiftApp.instance
            var tick = 0
            while (isActive && engineRunning) {
                val native = NativeAudioBridge.getTelemetry()

                // Poll SoC thermal zone via Shizuku once every ~2 seconds to stay ultra-lightweight
                if (tick % 30 == 0) {
                    val temp = app.shizukuRouter.readSoCTemperatureC()
                    if (temp > 0f) {
                        cachedSocTempC = temp
                    }
                }
                tick++

                app.updateTelemetry(
                    TelemetryState(
                        engineRunning = true,
                        inputRms = native.inputRms,
                        outputRms = native.outputRms,
                        ioLatencyMs = native.ioLatencyMs,
                        aiLatencyMs = native.aiLatencyMs,
                        sampleRate = native.sampleRate,
                        xrunCount = native.xrunCount,
                        pipeActive = native.pipeActive,
                        pipeBytesSentMb = native.pipeBytesSentMb,
                        socTempC = cachedSocTempC,
                        thermalStatusLabel = thermalStatusLabel,
                        onnxBackend = app.voiceConverter.activeBackendLabel,
                        modelsLoaded = app.voiceConverter.isModelLoaded
                    )
                )
                delay(65L) // ~15 Hz HUD refresh
            }
        }
    }

    private fun stopEngine() {
        engineRunning = false
        telemetryJob?.cancel()
        telemetryJob = null

        val app = VoxShiftApp.instance
        app.voiceConverter.stopWorker()
        NativeAudioBridge.detachVirtualMicPipe()
        app.shizukuRouter.stopRouting()
        NativeAudioBridge.stop()

        releaseWakeLock()
        app.updateTelemetry(
            TelemetryState(
                engineRunning = false,
                onnxBackend = app.voiceConverter.activeBackendLabel,
                modelsLoaded = app.voiceConverter.isModelLoaded,
                thermalStatusLabel = thermalStatusLabel
            )
        )
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoxShift::AudioEngineLock").apply {
            setReferenceCounted(false)
            // 4-hour gaming session safeguard timeout
            acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VoxShift Live Audio Engine",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps real-time voice conversion running during PUBG Mobile matches"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceEngineService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_stat)
            .setContentTitle("VoxShift Voice Engine")
            .setContentText(statusText)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    override fun onDestroy() {
        stopEngine()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        runCatching { pm.removeThermalStatusListener(thermalListener) }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VoiceEngineService"
        private const val CHANNEL_ID = "voxshift_engine_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.voxshift.action.START"
        const val ACTION_STOP = "com.voxshift.action.STOP"
        const val ACTION_REFRESH_ROUTING = "com.voxshift.action.REFRESH_ROUTING"

        fun start(context: Context) {
            val intent = Intent(context, VoiceEngineService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceEngineService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun refreshRouting(context: Context) {
            val intent = Intent(context, VoiceEngineService::class.java).apply { action = ACTION_REFRESH_ROUTING }
            context.startService(intent)
        }
    }
}
