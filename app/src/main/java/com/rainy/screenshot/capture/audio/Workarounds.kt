@file:SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")

package com.rainy.screenshot.capture.audio

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream

/**
 * Following scrcpy's Workarounds.java: make ActivityThread report com.android.shell,
 * so that AudioRecord objects created by the framework use the shell package name.
 */
internal object Workarounds {

    private const val LOG_PATH = "/storage/emulated/0/Movies/Rainy/audio_debug.log"

    fun apply(context: Context) {
        runCatching {
            val file = File(LOG_PATH)
            file.parentFile?.mkdirs()
            System.setErr(PrintStream(FileOutputStream(file, false), true))
        }
        runCatching { fillActivityThread(context) }
            .onSuccess { System.err.println("Workarounds applied") }
            .onFailure { it.printStackTrace() }
    }

    private fun fillActivityThread(context: Context) {
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getDeclaredMethod("currentActivityThread").invoke(null)
            ?: error("No current ActivityThread")

        val bindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
        val constructor = bindDataClass.getDeclaredConstructor()
        constructor.isAccessible = true
        val bindData = constructor.newInstance()

        val appInfo = ApplicationInfo()
        appInfo.packageName = FakeContext.SHELL_PACKAGE
        val appInfoField = bindDataClass.getDeclaredField("appInfo")
        appInfoField.isAccessible = true
        appInfoField.set(bindData, appInfo)

        val boundField = threadClass.getDeclaredField("mBoundApplication")
        boundField.isAccessible = true
        boundField.set(thread, bindData)

        val application = Instrumentation.newApplication(Application::class.java, context)
        val initialField = threadClass.getDeclaredField("mInitialApplication")
        initialField.isAccessible = true
        initialField.set(thread, application)
    }
}
