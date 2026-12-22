package com.example.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R

object WidgetNotificationHelper {
  const val CHANNEL_SYNC = "widget_sync_channel"
  const val CHANNEL_BUILDS = "widget_builds_channel"
  const val SYNC_NOTIF_ID = 7001
  private const val BUILD_NOTIF_BASE = 7100
  private const val INSTALLED_NOTIF_BASE = 7400
  const val EXTRA_STAGED_FOLDER_PATH = "extra_staged_folder_path"

  fun ensureChannels(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.createNotificationChannel(
      NotificationChannel(
        CHANNEL_SYNC,
        context.getString(R.string.notif_channel_sync_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = context.getString(R.string.notif_channel_sync_desc)
      },
    )
    mgr.createNotificationChannel(
      NotificationChannel(
        CHANNEL_BUILDS,
        context.getString(R.string.notif_channel_builds_name),
        NotificationManager.IMPORTANCE_HIGH,
      ).apply {
        description = context.getString(R.string.notif_channel_builds_desc)
      },
    )
  }

  fun hasPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  fun buildSyncNotification(context: Context, text: String): Notification {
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
      .setContentTitle("Build Progress Widget")
      .setContentText(text)
      .setOngoing(true)
      .setSilent(true)
      .setContentIntent(openIntent)
      .build()
  }

  fun showBuildSuccessfulNotification(context: Context, item: RepoWidgetItem) {
    if (!hasPermission(context)) return
    ensureChannels(context)
    val openAppIntent =
      PendingIntent.getActivity(
        context,
        item.repoSlug.hashCode(),
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val builder =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Successful · ${item.repoSlug}")
        .setContentText(
          if (item.runNumber > 0) "Run #${item.runNumber} passed — ready to download & extract"
          else "Latest build passed — ready to download",
        )
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(openAppIntent)

    if (item.downloadUrl.isNotBlank()) {
      val dlIntent =
        Intent(context, WidgetSyncService::class.java).apply {
          action = WidgetSyncService.ACTION_DOWNLOAD_REPO
          putExtra(WidgetSyncService.EXTRA_REPO_SLUG, item.repoSlug)
        }
      val dlPi =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          PendingIntent.getForegroundService(
            context,
            item.repoSlug.hashCode() + 1,
            dlIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        } else {
          PendingIntent.getService(
            context,
            item.repoSlug.hashCode() + 1,
            dlIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        }
      builder.addAction(0, "Download ZIP", dlPi)
    }

    if (item.htmlUrl.isNotBlank()) {
      val viewPi =
        PendingIntent.getActivity(
          context,
          item.repoSlug.hashCode() + 2,
          Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "View Run", viewPi)
    }

    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(BUILD_NOTIF_BASE + (item.repoSlug.hashCode() and 0xFF), builder.build())
  }

  fun showInstalledNotification(context: Context, packageName: String, repoSlug: String) {
    if (!hasPermission(context)) return
    ensureChannels(context)
    val openPi =
      PendingIntent.getActivity(
        context,
        packageName.hashCode(),
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Installed · $repoSlug")
        .setContentText("$packageName was added or updated on this device.")
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setAutoCancel(true)
        .setContentIntent(openPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(INSTALLED_NOTIF_BASE + (packageName.hashCode() and 0xFF), notif)
  }
}
