package com.voxshift.voicechanger;

import android.os.ParcelFileDescriptor;

/**
 * AIDL interface executed inside Shizuku's UserService process (UID 2000 / com.android.shell).
 *
 * IMPORTANT:
 *  - Audio PCM samples are NOT passed across Binder/AIDL transactions (which would incur
 *    Binder buffer copies and jitter). Instead, startVirtualMic() returns the write-end of
 *    a ParcelFileDescriptor pipe; the app writes raw 16-bit PCM mono frames directly into it,
 *    and the UserService drains it into an AudioPolicy track source.
 *  - Transaction code 16777114 is reserved by Shizuku for destroy().
 */
interface IAudioInjectorService {
    /** Returns the UID the UserService runs as (2000 for ADB shell, 0 for root). */
    int getUid() = 1;

    /** Returns SELinux context string for diagnostics (e.g. u:r:shell:s0). */
    String getSeLinuxContext() = 2;

    /**
     * Registers an Android AudioPolicy with a LOOPBACK AudioMix matching capture presets
     * (and optionally a specific target app UID such as PUBG Mobile).
     *
     * @param sampleRate  PCM sample rate (48000 or 16000 Hz)
     * @param targetUid   Target package UID, or -1 to match all capture streams
     * @param mutePhysMic Attempt to suppress physical mic mix-through while injecting
     * @return Write-end ParcelFileDescriptor for streaming S16LE mono PCM frames, or null on error
     */
    ParcelFileDescriptor startVirtualMic(int sampleRate, int targetUid, boolean mutePhysMic) = 3;

    /** Stops the virtual AudioTrack drain loop and unregisters the AudioPolicy cleanly. */
    void stopVirtualMic() = 4;

    /** Returns true if the AudioPolicy mix is currently registered and active. */
    boolean isRoutingActive() = 5;

    /** Returns total PCM bytes written to the injected AudioTrack since start. */
    long getBytesInjected() = 6;

    /** Returns last error or status message from the UserService. */
    String getLastStatusMessage() = 7;

    /** Executes a read-only shell diagnostic command (e.g. dumpsys audio / thermal info). */
    String runDiagnosticCommand(String command) = 8;

    /** Reads SoC thermal zone temperature in Celsius via shell (returns -1f if SELinux-blocked). */
    float readSoCTemperatureC() = 9;

    /** Grants/updates appops permission for a package (e.g. SYSTEM_ALERT_WINDOW fallback). */
    boolean setAppOpMode(String packageName, String op, String mode) = 10;

    /** Shizuku reserved destroy hook — MUST stay transaction 16777114. */
    void destroy() = 16777114;
}
