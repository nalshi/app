package com.voxshift.voicechanger.shizuku

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Process
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Spoofs the Context identity inside Shizuku's UserService process (UID 2000) so
 * system_server / AudioService sees package "com.android.shell" matching SHELL_UID.
 *
 * Without this wrapper, ActivityThread.getSystemContext() reports package "android",
 * causing Android 13/14 Binder validation to reject AudioPolicy registration with:
 * "SecurityException: Package android does not belong to uid 2000".
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class ShellContextWrapper private constructor(base: Context) : ContextWrapper(base) {

    override fun getPackageName(): String = SHELL_PACKAGE

    override fun getOpPackageName(): String = SHELL_PACKAGE

    override fun getApplicationContext(): Context = this

    override fun createPackageContext(packageName: String?, flags: Int): Context = this

    override fun getAttributionSource(): AttributionSource {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build()
        } else {
            super.getAttributionSource()
        }
    }

    companion object {
        private const val SHELL_PACKAGE = "com.android.shell"

        @Volatile
        private var cached: ShellContextWrapper? = null

        fun obtain(): ShellContextWrapper {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/app/ActivityThread;",
                        "Landroid/content/AttributionSource;",
                        "Landroid/media/"
                    )
                }
                val activityThreadClass = Class.forName("android.app.ActivityThread")
                val currentAtMethod = activityThreadClass.getDeclaredMethod("currentActivityThread")
                currentAtMethod.isAccessible = true
                var activityThread = currentAtMethod.invoke(null)
                if (activityThread == null) {
                    val systemMainMethod = activityThreadClass.getDeclaredMethod("systemMain")
                    systemMainMethod.isAccessible = true
                    activityThread = systemMainMethod.invoke(null)
                }
                val getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
                getSystemContext.isAccessible = true
                val sysContext = getSystemContext.invoke(activityThread) as Context
                return ShellContextWrapper(sysContext).also { cached = it }
            }
        }
    }
}
