package com.voxshift.voicechanger.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.voxshift.voicechanger.IAudioInjectorService
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService executed under ADB shell identity (UID 2000).
 *
 * Why routing runs HERE (not via `pm grant`):
 *  - `CAPTURE_AUDIO_OUTPUT` and `MODIFY_AUDIO_ROUTING` are `signature|privileged` permissions.
 *    Android forbids `pm grant` from assigning them to ordinary app UIDs (10xxx).
 *  - Starting on Android 13 (API 33), `com.android.shell` (UID 2000) holds both permissions.
 *  - This process registers a hidden `AudioPolicy` with an `AudioMix` (`ROUTE_FLAG_LOOP_BACK`,
 *    `MIX_ROLE_INJECTOR`, matching `CAPTURE_PRESET` + optional target app UID such as PUBG Mobile)
 *    and creates an `AudioTrack` source fed directly from the unprivileged app over a
 *    low-overhead `ParcelFileDescriptor` pipe.
 *
 * Zero memory injection into PUBG Mobile: purely OS-level AudioFlinger / AudioPolicy routing.
 *
 * Known OEM / Qualcomm HAL caveats (Motorola Edge 30 Pro, MyUX Android 13/14):
 *  - `tinymix` / `/dev/snd/` device nodes are denied to `u:r:shell:s0` by SELinux on unrooted builds.
 *  - Some carrier/OEM VoIP fast-paths may still mix the hardware mic with REMOTE_SUBMIX unless
 *    `mutePhysMic = true` is enabled during testing (behavior varies by HAL build).
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class AudioInjectorUserService : IAudioInjectorService.Stub() {

    private var audioManager: AudioManager? = null
    private var audioPolicy: Any? = null
    private var virtualTrack: AudioTrack? = null
    private var pipeReadFd: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private var priorMicMute: Boolean = false
    private var didMuteMic: Boolean = false

    private val active = AtomicBoolean(false)
    private val bytesInjected = AtomicLong(0L)
    @Volatile private var lastStatus = "Idle"

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("Landroid/media", "Landroid/app", "Landroid/content")
        }
        // Ensure a main Looper exists if AudioPolicy.Builder requests one inside app_process
        if (Looper.getMainLooper() == null) {
            runCatching { Looper.prepareMainLooper() }
        }
        Log.i(TAG, "AudioInjectorUserService started with uid=${Process.myUid()} pid=${Process.myPid()}")
    }

    override fun getUid(): Int = Process.myUid()

    override fun getSeLinuxContext(): String {
        return runCatching {
            File("/proc/self/attr/current").readText().trim().trimEnd('\u0000')
        }.getOrDefault("unknown")
    }

    override fun startVirtualMic(sampleRate: Int, targetUid: Int, mutePhysMic: Boolean): ParcelFileDescriptor? {
        stopVirtualMic()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            lastStatus = "Android 13+ required for shell MODIFY_AUDIO_ROUTING (current SDK ${Build.VERSION.SDK_INT})"
            Log.e(TAG, lastStatus)
            return null
        }

        val sr = if (sampleRate == 16000 || sampleRate == 48000) sampleRate else 48000
        return try {
            val shellCtx = ShellContextWrapper.obtain()
            val am = shellCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am

            val mixingRule = buildInjectionMixingRule(targetUid)
            val audioMix = buildLoopbackMix(mixingRule, sr)
            val policy = buildAndRegisterPolicy(shellCtx, am, audioMix)
            audioPolicy = policy

            val createTrackSource = policy.javaClass.getMethod("createAudioTrackSource", audioMix.javaClass)
            val track = createTrackSource.invoke(policy, audioMix) as? AudioTrack
                ?: throw IllegalStateException("AudioPolicy.createAudioTrackSource returned null")
            virtualTrack = track

            if (mutePhysMic) {
                priorMicMute = am.isMicrophoneMute
                am.isMicrophoneMute = true
                didMuteMic = true
            }

            // Create unidirectional pipe: app writes S16LE mono PCM -> UserService feeds AudioTrack
            val pipe = ParcelFileDescriptor.createPipe()
            pipeReadFd = pipe[0]
            val writeEndForClient = pipe[1]

            bytesInjected.set(0L)
            active.set(true)
            track.play()

            val readFd = pipe[0]
            drainThread = Thread({
                drainPipeToTrack(readFd, track, sr)
            }, "VoxShiftPipeDrain").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
                start()
            }

            lastStatus = "Active: ${sr}Hz virtual mic (targetUid=$targetUid, mutePhys=$mutePhysMic)"
            Log.i(TAG, lastStatus)
            writeEndForClient
        } catch (t: Throwable) {
            lastStatus = "AudioPolicy injection failed: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, lastStatus, t)
            stopVirtualMic()
            null
        }
    }

    /**
     * Builds an AudioMixingRule targeting common game/VoIP capture presets.
     * On Android 12/13+, sets `MIX_ROLE_INJECTOR` (1) so AudioPolicy treats this mix
     * as an input injection source rather than a playback loopback capturer.
     */
    private fun buildInjectionMixingRule(targetUid: Int): Any {
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val builderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val builder = builderClass.getDeclaredConstructor().newInstance()

        val ruleMatchCapturePreset = ruleClass.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
        val ruleMatchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null)

        // Optional on some OEM builds, mandatory on AOSP 13/14 for recorder-mix injection
        runCatching {
            val mixRoleInjector = ruleClass.getField("MIX_ROLE_INJECTOR").getInt(null)
            builderClass.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                .invoke(builder, mixRoleInjector)
        }

        val addMixRule = builderClass.getMethod(
            "addMixRule",
            Int::class.javaPrimitiveType,
            Any::class.java
        )
        val addRule = builderClass.getMethod(
            "addRule",
            AudioAttributes::class.java,
            Int::class.javaPrimitiveType
        )

        // Cover every capture source PUBG Mobile / Android VoIP SDKs (GVoice/Agora/AAudio) may select
        val captureSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        )

        val setCapturePresetMethod = AudioAttributes.Builder::class.java
            .getMethod("setCapturePreset", Int::class.javaPrimitiveType)

        for (src in captureSources) {
            val attrsBuilder = AudioAttributes.Builder()
            setCapturePresetMethod.invoke(attrsBuilder, src)
            val attrs = attrsBuilder.build()
            addRule.invoke(builder, attrs, ruleMatchCapturePreset)
        }

        // Scope strictly to PUBG Mobile UID if selected so unrelated apps keep the normal mic
        if (targetUid > 0) {
            addMixRule.invoke(builder, ruleMatchUid, Integer.valueOf(targetUid))
        }

        return builderClass.getMethod("build").invoke(builder)!!
    }

    /**
     * Wraps the AudioMixingRule in an AudioMix configured for LOOPBACK injection.
     * Note: `createAudioTrackSource()` expects an output channel mask (CHANNEL_OUT_MONO).
     */
    private fun buildLoopbackMix(mixingRule: Any, sampleRate: Int): Any {
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val builderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val builder = builderClass.getDeclaredConstructor(ruleClass).newInstance(mixingRule)

        val routeFlagLoopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        builderClass.getMethod("setFormat", AudioFormat::class.java).invoke(builder, format)
        builderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(builder, routeFlagLoopBack)
        return builderClass.getMethod("build").invoke(builder)!!
    }

    private fun buildAndRegisterPolicy(context: Context, am: AudioManager, audioMix: Any): Any {
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val builder = builderClass.getDeclaredConstructor(Context::class.java).newInstance(context)

        builderClass.getMethod("addMix", mixClass).invoke(builder, audioMix)
        val looper = Looper.getMainLooper()
        if (looper != null) {
            builderClass.getMethod("setLooper", Looper::class.java).invoke(builder, looper)
        }
        val policy = builderClass.getMethod("build").invoke(builder)!!

        val registerMethod = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass)
        val status = registerMethod.invoke(am, policy) as Int
        // AudioManager.SUCCESS == 0
        if (status != 0) {
            throw IllegalStateException("registerAudioPolicy returned error status=$status (check MODIFY_AUDIO_ROUTING & HAL policy)")
        }
        return policy
    }

    private fun drainPipeToTrack(readFd: ParcelFileDescriptor, track: AudioTrack, sampleRate: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        // 5ms chunks keep pipe buffering tight (240 samples * 2 bytes = 480 bytes @ 48kHz)
        val chunkBytes = ((sampleRate / 200) * 2).coerceAtLeast(160)
        val buffer = ByteArray(chunkBytes)

        try {
            FileInputStream(readFd.fileDescriptor).use { input ->
                while (active.get()) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue

                    // Ensure even byte alignment for S16LE frames
                    val aligned = read and 1.inv()
                    if (aligned > 0) {
                        val written = track.write(buffer, 0, aligned, AudioTrack.WRITE_BLOCKING)
                        if (written > 0) {
                            bytesInjected.addAndGet(written.toLong())
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (active.get()) {
                lastStatus = "Pipe drain interrupted: ${t.message}"
                Log.w(TAG, lastStatus)
            }
        } finally {
            active.set(false)
        }
    }

    override fun stopVirtualMic() {
        active.set(false)

        runCatching { pipeReadFd?.close() }
        pipeReadFd = null

        drainThread?.let {
            it.interrupt()
            runCatching { it.join(250) }
        }
        drainThread = null

        virtualTrack?.let { track ->
            runCatching {
                track.pause()
                track.flush()
                track.stop()
                track.release()
            }
        }
        virtualTrack = null

        val am = audioManager
        val policy = audioPolicy
        if (am != null && policy != null) {
            runCatching {
                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass)
                    .invoke(am, policy)
            }.onFailure {
                Log.w(TAG, "unregisterAudioPolicy failed: ${it.message}")
            }
        }
        audioPolicy = null

        if (didMuteMic && am != null) {
            runCatching { am.isMicrophoneMute = priorMicMute }
            didMuteMic = false
        }
        if (lastStatus.startsWith("Active:")) {
            lastStatus = "Stopped"
        }
    }

    override fun isRoutingActive(): Boolean = active.get()

    override fun getBytesInjected(): Long = bytesInjected.get()

    override fun getLastStatusMessage(): String = lastStatus

    override fun runDiagnosticCommand(command: String?): String {
        val cmd = command?.trim().orEmpty()
        // Allowlist strictly read-only inspection commands
        val allowed = cmd == "dumpsys audio" ||
            cmd == "dumpsys media.audio_policy" ||
            cmd == "id" ||
            cmd == "getenforce"
        if (!allowed) {
            return "Blocked command (read-only allowlist): $cmd"
        }
        return execShell(cmd, maxLines = 120)
    }

    override fun readSoCTemperatureC(): Float {
        // Snapdragon 8 Gen 1 (taro/SM8450) exposes cpuss/cpu-0-0/tsens zones when readable by shell
        val thermalDir = File("/sys/class/thermal")
        val zones = thermalDir.listFiles { f -> f.name.startsWith("thermal_zone") } ?: return -1f
        var bestTemp = -1f
        for (zone in zones) {
            val type = runCatching { File(zone, "type").readText().trim().lowercase() }.getOrNull() ?: continue
            if (type.contains("cpu") || type.contains("soc") || type.contains("tsens") || type.contains("ap")) {
                val raw = runCatching { File(zone, "temp").readText().trim().toFloatOrNull() }.getOrNull() ?: continue
                val celsius = if (raw > 1000f) raw / 1000f else raw
                if (celsius in 15f..115f && celsius > bestTemp) {
                    bestTemp = celsius
                }
            }
        }
        return bestTemp
    }

    override fun setAppOpMode(packageName: String?, op: String?, mode: String?): Boolean {
        if (packageName.isNullOrBlank() || op.isNullOrBlank() || mode.isNullOrBlank()) return false
        val safeRegex = Regex("^[a-zA-Z0-9._:]+$")
        if (!safeRegex.matches(packageName) || !safeRegex.matches(op) || !safeRegex.matches(mode)) {
            return false
        }
        val out = execShell("cmd appops set $packageName $op $mode", maxLines = 10)
        return !out.contains("Error", ignoreCase = true)
    }

    private fun execShell(command: String, maxLines: Int): String {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var lines = 0
                while (lines < maxLines) {
                    val line = reader.readLine() ?: break
                    sb.appendLine(line)
                    lines++
                }
            }
            proc.waitFor()
            sb.toString().trim()
        } catch (t: Throwable) {
            "Error: ${t.message}"
        }
    }

    override fun destroy() {
        Log.i(TAG, "AudioInjectorUserService destroy() invoked")
        stopVirtualMic()
        exitProcess(0)
    }

    companion object {
        private const val TAG = "VoxShiftUserService"
    }
}
