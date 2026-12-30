package com.rainy.screenshot.capture.audio

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Process

/**
 * Minimal shell Context for running [AudioRecord] and [android.media.audiopolicy.AudioPolicy]
 * inside `app_process` (uid 2000 / `com.android.shell`).
 *
 * Follows scrcpy's FakeContext pattern: delegates system service lookups to the system context
 * while reporting `com.android.shell` as the package/opPackage/attribution source so Android 12+
 * audio permission checks match the shell process UID.
 */
internal class FakeContext(base: Context?) : ContextWrapper(base) {

    override fun getPackageName(): String = SHELL_PACKAGE

    override fun getOpPackageName(): String = SHELL_PACKAGE

    override fun getAttributionSource(): AttributionSource {
        return AttributionSource.Builder(Process.myUid())
            .setPackageName(SHELL_PACKAGE)
            .build()
    }

    override fun getApplicationContext(): Context = this

    override fun getSystemService(name: String): Any? {
        return baseContext?.getSystemService(name)
    }

    override fun getDeviceId(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Context.DEVICE_ID_DEFAULT
        } else {
            0
        }
    }

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"

        /** Creates a [FakeContext] backed by `ActivityThread.systemMain().getSystemContext()`. */
        fun create(): FakeContext {
            val systemContext = runCatching {
                val activityThreadClass = Class.forName("android.app.ActivityThread")
                val systemMain = activityThreadClass.getDeclaredMethod("systemMain")
                val thread = systemMain.invoke(null)
                val getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
                getSystemContext.invoke(thread) as? Context
            }.getOrNull()
            return FakeContext(systemContext)
        }
    }
}
