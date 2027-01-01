package com.rainy.screenshot.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.rainy.screenshot.MainActivity
import com.rainy.screenshot.R
import com.rainy.screenshot.RainyScreenShotApplication
import com.rainy.screenshot.collapseQuickSettings
import com.rainy.screenshot.data.local.controlNotificationEnabled
import com.rainy.screenshot.recordingSessionManager
import com.rainy.screenshot.screenshotQuick
import com.rainy.screenshot.session.RecordingSessionManager
import com.rainy.screenshot.settingsStore
import com.rainy.screenshot.util.LocaleCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

object ControlNotification {

    const val CHANNEL_ID = "rainy_controls"
    const val NOTIFICATION_ID = 2001

    const val ACTION_TOGGLE_RECORD = "com.rainy.screenshot.action.TOGGLE_RECORD"
    const val ACTION_SCREENSHOT = "com.rainy.screenshot.action.SCREENSHOT"

    private const val REQ_OPEN = 2001
    private const val REQ_TOGGLE_RECORD = 2002
    private const val REQ_SCREENSHOT = 2003

    fun hasPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel(context: Context) {
        val localized = LocaleCompat.localized(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            localized.getString(R.string.notif_control_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    @SuppressLint("MissingPermission")
    fun sync(context: Context) {
        val app = context.applicationContext as? RainyScreenShotApplication ?: return
        if (!app.controlNotificationEnabled || !hasPermission(app)) {
            cancel(app)
            return
        }
        ensureChannel(app)
        val localized = LocaleCompat.localized(app)
        val recording = app.recordingSessionManager.currentState() is
            RecordingSessionManager.SessionState.Recording

        val openIntent = PendingIntent.getActivity(
            app,
            REQ_OPEN,
            Intent(app, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleRecordIntent = PendingIntent.getBroadcast(
            app,
            REQ_TOGGLE_RECORD,
            Intent(app, ControlNotificationReceiver::class.java).setAction(ACTION_TOGGLE_RECORD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val screenshotIntent = PendingIntent.getBroadcast(
            app,
            REQ_SCREENSHOT,
            Intent(app, ControlNotificationReceiver::class.java).setAction(ACTION_SCREENSHOT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val recordLabel = localized.getString(
            if (recording) R.string.notif_action_stop_record else R.string.notif_action_start_record
        )
        val statusText = localized.getString(
            if (recording) R.string.notif_control_recording else R.string.notif_control_idle
        )

        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(if (recording) R.drawable.ic_tile_record else R.drawable.ic_tile_screenshot)
            .setContentTitle(localized.getString(R.string.notif_control_title))
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_tile_record, recordLabel, toggleRecordIntent)
            .addAction(
                R.drawable.ic_tile_screenshot,
                localized.getString(R.string.notif_action_screenshot),
                screenshotIntent
            )
            .build()

        runCatching {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, notification)
        }
    }

    fun cancel(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context.applicationContext).cancel(NOTIFICATION_ID)
        }
    }
}

class ControlNotificationReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext as? RainyScreenShotApplication ?: return
        val pendingResult = goAsync()

        scope.launch {
            try {
                when (action) {
                    ControlNotification.ACTION_TOGGLE_RECORD -> toggleRecording(app)
                    ControlNotification.ACTION_SCREENSHOT -> captureScreenshot(app)
                }
            } finally {
                ControlNotification.sync(app)
                pendingResult.finish()
            }
        }
    }

    private suspend fun toggleRecording(app: RainyScreenShotApplication) {
        val manager = app.recordingSessionManager
        val localized = LocaleCompat.localized(app)
        if (manager.currentState() is RecordingSessionManager.SessionState.Recording) {
            when (val result = manager.stop()) {
                is RecordingSessionManager.StopResult.Success -> {
                    val warn = result.audioWarning?.takeIf { it.isNotBlank() }
                    val text = if (warn != null) {
                        localized.getString(
                            R.string.home_record_toast_stop_audio_warn,
                            result.durationMs / 1000,
                            warn
                        )
                    } else {
                        localized.getString(R.string.home_record_toast_stop, result.durationMs / 1000)
                    }
                    Toast.makeText(localized, text, if (warn != null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
                }
                is RecordingSessionManager.StopResult.Failure -> {
                    Toast.makeText(
                        localized,
                        localized.getString(R.string.home_toast_failed, result.reason),
                        Toast.LENGTH_LONG
                    ).show()
                }
                RecordingSessionManager.StopResult.NotRecording -> Unit
            }
        } else {
            val config = app.settingsStore.recordConfigFlow.first().normalized()
            val audioErr = try {
                manager.start(config)
            } catch (e: Exception) {
                Toast.makeText(
                    localized,
                    localized.getString(R.string.home_toast_failed, e.message ?: localized.getString(R.string.common_unknown_error)),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            if (!audioErr.isNullOrBlank()) {
                Toast.makeText(
                    localized,
                    localized.getString(R.string.home_record_toast_start_audio_warn, audioErr),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private suspend fun captureScreenshot(app: RainyScreenShotApplication) {
        runCatching { app.collapseQuickSettings() }
        delay(250L)
        val ok = runCatching { app.screenshotQuick() }.getOrElse { false }
        if (!ok) {
            Toast.makeText(
                LocaleCompat.localized(app),
                R.string.ball_toast_screenshot_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}
