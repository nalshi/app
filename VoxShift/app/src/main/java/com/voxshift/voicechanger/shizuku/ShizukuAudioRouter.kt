package com.voxshift.voicechanger.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxshift.voicechanger.BuildConfig
import com.voxshift.voicechanger.IAudioInjectorService
import com.voxshift.voicechanger.model.PubgPackages
import com.voxshift.voicechanger.model.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * Manages Shizuku binder lifecycle, permission requests, UserService binding,
 * and ParcelFileDescriptor pipe setup between the native C++ Oboe engine and
 * Android's privileged AudioPolicy virtual microphone injector.
 */
class ShizukuAudioRouter(private val context: Context) {

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile private var userService: IAudioInjectorService? = null
    @Volatile private var activePipeWriteEnd: ParcelFileDescriptor? = null
    private var isBinding = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        refreshPermissionState()
        if (hasPermission()) {
            bindUserService()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder died")
        userService = null
        closeLocalPipe()
        _status.value = ShizukuStatus(
            binderAlive = false,
            message = "Shizuku server stopped — restart via Wireless Debugging"
        )
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_SHIZUKU_PERMISSION) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            refreshPermissionState()
            if (granted) {
                bindUserService()
            } else {
                _status.value = _status.value.copy(
                    permissionGranted = false,
                    message = "Shizuku authorization denied"
                )
            }
        }
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, AudioInjectorUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("audio_router")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .tag("voxshift-audio-router")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            isBinding = false
            if (service == null || !service.pingBinder()) {
                _status.value = _status.value.copy(
                    userServiceBound = false,
                    message = "Shizuku UserService binder dead on connect"
                )
                return
            }
            val aidl = IAudioInjectorService.Stub.asInterface(service)
            userService = aidl
            val uid = runCatching { aidl.uid }.getOrDefault(-1)
            val ctx = runCatching { aidl.seLinuxContext }.getOrDefault("unknown")
            _status.value = ShizukuStatus(
                binderAlive = true,
                permissionGranted = true,
                userServiceBound = true,
                routingActive = runCatching { aidl.isRoutingActive }.getOrDefault(false),
                serviceUid = uid,
                selinuxContext = ctx,
                message = "Privileged audio router ready (uid=$uid)"
            )
            Log.i(TAG, "Bound AudioInjectorUserService uid=$uid selinux=$ctx")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBinding = false
            userService = null
            closeLocalPipe()
            _status.value = _status.value.copy(
                userServiceBound = false,
                routingActive = false,
                message = "UserService disconnected"
            )
        }
    }

    fun register() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshPermissionState()
    }

    fun unregister() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        stopRouting()
        unbindUserService()
    }

    fun refreshPermissionState() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = alive && hasPermission()
        _status.value = _status.value.copy(
            binderAlive = alive,
            permissionGranted = granted,
            message = when {
                !alive -> "Shizuku not running (enable Wireless Debugging & start Shizuku)"
                !granted -> "Shizuku running — tap Authorize"
                userService != null -> _status.value.message
                else -> "Authorized — binding audio router..."
            }
        )
    }

    fun requestPermission() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            _status.value = _status.value.copy(
                binderAlive = false,
                message = "Start the Shizuku app first"
            )
            return
        }
        if (hasPermission()) {
            bindUserService()
            return
        }
        if (Shizuku.shouldShowRequestPermissionRationale()) {
            _status.value = _status.value.copy(
                message = "Grant VoxShift in the Shizuku app to enable virtual mic routing"
            )
        }
        Shizuku.requestPermission(REQ_SHIZUKU_PERMISSION)
    }

    fun bindUserService() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false) || !hasPermission()) return
        if (userService != null || isBinding) return
        isBinding = true
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure {
            isBinding = false
            _status.value = _status.value.copy(message = "bindUserService failed: ${it.message}")
        }
    }

    fun unbindUserService() {
        runCatching {
            if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        }
        userService = null
        isBinding = false
    }

    /**
     * Requests a virtual mic pipe from the privileged UserService and returns the write-end
     * ParcelFileDescriptor (caller passes `.fd` to `NativeAudioBridge.attachVirtualMicPipe`).
     */
    suspend fun startRouting(
        sampleRate: Int,
        targetPackage: String,
        mutePhysicalMic: Boolean
    ): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        val svc = userService
        if (svc == null) {
            _status.value = _status.value.copy(
                routingActive = false,
                message = "UserService not bound — authorize Shizuku first"
            )
            return@withContext null
        }

        val targetUid = resolvePackageUid(targetPackage)
        try {
            val writeEnd = svc.startVirtualMic(sampleRate, targetUid, mutePhysicalMic)
            val svcMsg = runCatching { svc.lastStatusMessage }.getOrDefault("")
            if (writeEnd == null) {
                _status.value = _status.value.copy(
                    routingActive = false,
                    message = svcMsg.ifBlank { "Virtual mic failed to start" }
                )
                return@withContext null
            }

            closeLocalPipe()
            activePipeWriteEnd = writeEnd
            _status.value = _status.value.copy(
                routingActive = true,
                message = svcMsg.ifBlank { "Routing to $targetPackage (uid=$targetUid)" }
            )
            writeEnd
        } catch (t: Throwable) {
            _status.value = _status.value.copy(
                routingActive = false,
                message = "startRouting error: ${t.message}"
            )
            null
        }
    }

    fun stopRouting() {
        closeLocalPipe()
        val svc = userService
        if (svc != null) {
            runCatching { svc.stopVirtualMic() }
        }
        _status.value = _status.value.copy(routingActive = false)
    }

    /** Grants SYSTEM_ALERT_WINDOW via Shizuku appops fallback if the user skipped Settings. */
    suspend fun tryGrantOverlayPermissionViaShizuku(): Boolean = withContext(Dispatchers.IO) {
        val svc = userService ?: return@withContext false
        runCatching {
            svc.setAppOpMode(context.packageName, "SYSTEM_ALERT_WINDOW", "allow")
        }.getOrDefault(false)
    }

    suspend fun readSoCTemperatureC(): Float = withContext(Dispatchers.IO) {
        val svc = userService ?: return@withContext -1f
        runCatching { svc.readSoCTemperatureC() }.getOrDefault(-1f)
    }

    suspend fun fetchAudioDiagnostics(): String = withContext(Dispatchers.IO) {
        val svc = userService ?: return@withContext "Shizuku UserService not bound."
        runCatching {
            buildString {
                appendLine("=== IDENTITY ===")
                appendLine("uid=${svc.uid}  selinux=${svc.seLinuxContext}")
                appendLine("routingActive=${svc.isRoutingActive}  bytesInjected=${svc.bytesInjected}")
                appendLine("lastStatus=${svc.lastStatusMessage}")
                appendLine("\n=== DUMPSYS AUDIO (HEAD) ===")
                appendLine(svc.runDiagnosticCommand("dumpsys audio"))
            }
        }.getOrElse { "Diagnostic error: ${it.message}" }
    }

    private fun resolvePackageUid(pkg: String): Int {
        if (pkg == PubgPackages.ALL_APPS || pkg.isBlank()) return -1
        return runCatching {
            context.packageManager.getApplicationInfo(pkg, 0).uid
        }.getOrDefault(-1)
    }

    private fun hasPermission(): Boolean {
        return runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private fun closeLocalPipe() {
        runCatching { activePipeWriteEnd?.close() }
        activePipeWriteEnd = null
    }

    companion object {
        private const val TAG = "ShizukuAudioRouter"
        private const val REQ_SHIZUKU_PERMISSION = 4201
    }
}
