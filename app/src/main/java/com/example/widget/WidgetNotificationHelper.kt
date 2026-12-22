package com.example.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

object WidgetNotificationHelper {
  const val CHANNEL_SYNC = "widget_sync_channel"
  private const val LEGACY_CHANNEL_BUILDS = "widget_builds_channel"
  const val SYNC_NOTIF_ID = 7001
  const val EXTRA_STAGED_FOLDER_PATH = "extra_staged_folder_path"
  const val EXTRA_INSTALL_APK_PATH = "extra_install_apk_path"

  fun ensureChannels(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.deleteNotificationChannel(LEGACY_CHANNEL_BUILDS)
    mgr.createNotificationChannel(
      NotificationChannel(
        CHANNEL_SYNC,
        context.getString(R.string.notif_channel_sync_name),
        NotificationManager.IMPORTANCE_MIN,
      ).apply {
        description = context.getString(R.string.notif_channel_sync_desc)
        setShowBadge(false)
      },
    )
  }

  fun cancelAllNotifications(context: Context) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancelAll()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      mgr.deleteNotificationChannel(LEGACY_CHANNEL_BUILDS)
    }
  }

  fun hasPermission(context: Context): Boolean = false

  /** Silent foreground service placeholder required by Android for background sync/downloads. */
  fun buildSyncNotification(context: Context, text: String, isMonitorMode: Boolean = false): Notification {
    ensureChannels(context)
    val openIntent =
      PendingIntent.getActivity(
        context,
        10,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    return NotificationCompat.Builder(context, CHANNEL_SYNC)
      .setSmallIcon(android.R.drawable.stat_sys_download)
      .setContentTitle(if (isMonitorMode) "GitHub Assistant" else "Syncing")
      .setContentText(text)
      .setPriority(NotificationCompat.PRIORITY_MIN)
      .setOngoing(true)
      .setSilent(true)
      .setContentIntent(openIntent)
      .build()
  }

  @Suppress("UNUSED_PARAMETER")
  fun showBuildSuccessfulNotification(context: Context, item: RepoWidgetItem) = Unit

  @Suppress("UNUSED_PARAMETER")
  fun showReadyToInstallNotification(context: Context, item: RepoWidgetItem) = Unit

  @Suppress("UNUSED_PARAMETER")
  fun showInstalledNotification(context: Context, packageName: String, repoSlug: String) = Unit

  @Suppress("UNUSED_PARAMETER")
  fun showTestNotification(context: Context) = Unit
}
