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
import com.example.InstallTrampolineActivity
import com.example.MainActivity
import com.example.R

object WidgetNotificationHelper {
  const val CHANNEL_SYNC = "widget_sync_channel"
  const val CHANNEL_BUILDS = "widget_builds_channel"
  const val SYNC_NOTIF_ID = 7001
  private const val BUILD_NOTIF_BASE = 7100
  private const val READY_INSTALL_NOTIF_BASE = 7250
  private const val INSTALLED_NOTIF_BASE = 7400
  const val EXTRA_STAGED_FOLDER_PATH = "extra_staged_folder_path"
  const val EXTRA_INSTALL_APK_PATH = "extra_install_apk_path"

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

  fun cancelAllNotifications(context: Context) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancelAll()
  }

  fun hasPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  fun buildSyncNotification(context: Context, text: String, isMonitorMode: Boolean = false): Notification {
    ensureChannels(context)
    val openIntent =
      PendingIntent.getActivity(
        context,
        10,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val builder =
      NotificationCompat.Builder(context, CHANNEL_SYNC)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(if (isMonitorMode) "GitHub Assistant Active" else "GitHub Assistant")
        .setContentText(text)
        .setOngoing(true)
        .setSilent(true)
        .setContentIntent(openIntent)

    if (isMonitorMode) {
      val syncNowPi =
        servicePendingIntent(
          context,
          11,
          Intent(context, WidgetSyncService::class.java).apply {
            action = WidgetSyncService.ACTION_REFRESH
          },
        )
      val stopPi =
        servicePendingIntent(
          context,
          12,
          Intent(context, WidgetSyncService::class.java).apply {
            action = WidgetSyncService.ACTION_STOP_MONITOR
          },
        )
      builder.addAction(0, "Sync Now", syncNowPi)
      builder.addAction(0, "Stop", stopPi)
    }

    return builder.build()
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
          if (item.runNumber > 0) "Run #${item.runNumber} passed — tap to download APK"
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
      builder.addAction(0, "Download", servicePendingIntent(context, item.repoSlug.hashCode() + 1, dlIntent))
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
    mgr.notify(BUILD_NOTIF_BASE + (item.repoSlug.hashCode() and 0x7F), builder.build())
  }

  fun showReadyToInstallNotification(context: Context, item: RepoWidgetItem) {
    if (!hasPermission(context) || item.stagedApkPath.isBlank()) return
    ensureChannels(context)
    val installIntent =
      Intent(context, InstallTrampolineActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        putExtra(EXTRA_INSTALL_APK_PATH, item.stagedApkPath)
        putExtra(EXTRA_STAGED_FOLDER_PATH, item.stagedFolderPath)
      }
    val installPi =
      PendingIntent.getActivity(
        context,
        item.repoSlug.hashCode() + 31,
        installIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val verText = item.apkVersionName.takeIf { it.isNotBlank() }?.let { "v$it · " } ?: ""
    val runText = if (item.runNumber > 0) "#${item.runNumber} · " else ""
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Ready to Install · ${item.repoSlug}")
        .setContentText("${runText}${verText}Downloaded & extracted — tap to install APK")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(installPi)
        .addAction(0, "Install Now", installPi)
        .build()

    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(READY_INSTALL_NOTIF_BASE + (item.repoSlug.hashCode() and 0x7F), notif)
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
        .setContentText("$packageName finished installing on this device.")
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setAutoCancel(true)
        .setContentIntent(openPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(INSTALLED_NOTIF_BASE + (packageName.hashCode() and 0x7F), notif)
  }

  fun showTestNotification(context: Context) {
    if (!hasPermission(context)) return
    ensureChannels(context)
    val openPi =
      PendingIntent.getActivity(
        context,
        99,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("GitHub Assistant Alerts Active")
        .setContentText("You'll receive Ready to Install and Installed alerts here.")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(openPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(7999, notif)
  }

  private fun servicePendingIntent(context: Context, requestCode: Int, intent: Intent): PendingIntent {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      PendingIntent.getForegroundService(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    } else {
      PendingIntent.getService(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
  }
}
