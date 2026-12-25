package org.telegram.ui.IBagram

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.ui.LaunchActivity

/**
 * Opt-in silent foreground service that keeps MTProto update sockets alive in the background
 * using [ConnectionsManager.resumeNetworkMaybe] (which resets the native network sleep timer
 * while keeping `lastPauseTime != 0`, so the user's online status stays Offline).
 *
 * This allows real-time capture of remote edits (`TL_updateEditMessage`) and deletes
 * (`TL_updateDeleteMessages`) even while iBagram is minimized or the screen is off.
 */
class IBagramBackgroundSyncService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!shouldRunService()) {
                stopSelf()
                return
            }
            keepConnectionsAlive()
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!shouldRunService()) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramBackgroundSyncService: startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        keepConnectionsAlive()
        handler.removeCallbacks(heartbeatRunnable)
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handler.removeCallbacks(heartbeatRunnable)
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(heartbeatRunnable)
        isRunning = false
        restorePushConnections()
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }

    private fun keepConnectionsAlive() {
        for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            try {
                if (!UserConfig.getInstance(acc).isClientActivated) continue
                val cm = ConnectionsManager.getInstance(acc)
                cm.setPushConnectionEnabled(true)
                // Only wake paused background sockets; never alter foreground state,
                // and resumeNetworkMaybe() keeps lastPauseTime != 0 (user stays Offline).
                if (cm.pauseTime != 0L) {
                    cm.resumeNetworkMaybe()
                }
            } catch (e: Throwable) {
                FileLog.e("IBagramBackgroundSyncService: heartbeat failed for acc=$acc", e)
            }
        }
    }

    private fun restorePushConnections() {
        for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            try {
                if (!UserConfig.getInstance(acc).isClientActivated) continue
                val cm = ConnectionsManager.getInstance(acc)
                cm.setPushConnectionEnabled(cm.isPushConnectionEnabled)
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildNotification(): Notification {
        ensureNotificationChannel()
        val launchIntent = Intent(this, LaunchActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification)
            .setContentTitle(LocaleController.getString(R.string.IBagramBackgroundSyncNotifTitle))
            .setContentText(LocaleController.getString(R.string.IBagramBackgroundSyncNotifText))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            LocaleController.getString(R.string.IBagramBackgroundSyncChannelName),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        try {
            nm.createNotificationChannel(channel)
        } catch (e: Throwable) {
            FileLog.e("IBagramBackgroundSyncService: createNotificationChannel failed", e)
        }
    }

    companion object {
        private const val CHANNEL_ID = "ibagram_bg_history_sync"
        private const val NOTIFICATION_ID = 49172
        private const val HEARTBEAT_INTERVAL_MS = 25_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        @JvmStatic
        fun shouldRunService(): Boolean {
            if (!IBagramHistoryPreferences.isBackgroundSyncEnabled) return false
            val anyCaptureOn = IBagramHistoryPreferences.isKeepDeletedEnabled ||
                IBagramHistoryPreferences.isKeepEditsEnabled ||
                IBagramHistoryPreferences.isKeepViewOnceEnabled ||
                IBagramHistoryPreferences.isKeepAutoDeleteTimerEnabled
            if (!anyCaptureOn) return false
            for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                try {
                    if (UserConfig.getInstance(acc).isClientActivated) {
                        return true
                    }
                } catch (_: Throwable) {
                }
            }
            return false
        }

        @JvmStatic
        fun syncServiceState(context: Context?) {
            val appCtx = context?.applicationContext ?: ApplicationLoader.applicationContext ?: return
            val intent = Intent(appCtx, IBagramBackgroundSyncService::class.java)
            if (shouldRunService()) {
                try {
                    ContextCompat.startForegroundService(appCtx, intent)
                } catch (e: Throwable) {
                    // Android 12+ may restrict starting FGS from background until next app open.
                    FileLog.e("IBagramBackgroundSyncService: syncServiceState start skipped", e)
                }
            } else if (isRunning) {
                try {
                    appCtx.stopService(intent)
                } catch (_: Throwable) {
                }
            }
        }

        @JvmStatic
        fun isIgnoringBatteryOptimizations(context: Context?): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            val appCtx = context?.applicationContext ?: ApplicationLoader.applicationContext ?: return true
            return try {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
            } catch (_: Throwable) {
                false
            }
        }

        @SuppressLint("BatteryLife")
        @JvmStatic
        fun openBatteryOptimizationSettings(activity: Activity?) {
            if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            val pkgUri = Uri.parse("package:${activity.packageName}")
            try {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                activity.startActivity(direct)
                return
            } catch (_: Throwable) {
            }
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                return
            } catch (_: Throwable) {
            }
            try {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
            } catch (_: Throwable) {
            }
        }
    }
}
