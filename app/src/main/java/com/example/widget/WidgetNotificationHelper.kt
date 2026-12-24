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

import java.util.concurrent.atomic.AtomicInteger

object WidgetNotificationHelper {
  const val CHANNEL_SYNC = "widget_sync_channel"
  const val CHANNEL_BUILDS = "widget_builds_channel"
  const val SYNC_NOTIF_ID = 7001
  private const val BUILD_NOTIF_BASE = 7100
  const val EXTRA_STAGED_FOLDER_PATH = "extra_staged_folder_path"
  const val EXTRA_INSTALL_APK_PATH = "extra_install_apk_path"
  const val EXTRA_REPO_SLUG = "extra_repo_slug"

  private val startedActivityCount = AtomicInteger(0)

  fun isAppInForeground(): Boolean = startedActivityCount.get() > 0

  fun onActivityStarted(context: Context) {
    startedActivityCount.incrementAndGet()
    cancelBuildAlertNotifications(context)
  }

  fun onActivityStopped() {
    startedActivityCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
  }

  fun setAppInForegroundForTest(inForeground: Boolean) {
    startedActivityCount.set(if (inForeground) 1 else 0)
  }

  private fun repoNotifId(repoSlug: String): Int =
    BUILD_NOTIF_BASE + (repoSlug.lowercase().hashCode() and 0x7F)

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

  fun cancelBuildAlertNotifications(context: Context) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    runCatching {
      mgr.activeNotifications
        .filter { it.id != SYNC_NOTIF_ID }
        .forEach { mgr.cancel(it.id) }
    }
  }

  fun cancelRepoNotification(context: Context, repoSlug: String) {
    if (repoSlug.isBlank()) return
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancel(repoNotifId(repoSlug))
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
    if (isAppInForeground() || !hasPermission(context)) return
    ensureChannels(context)
    val slugHash = item.repoSlug.lowercase().hashCode()
    val openAppIntent =
      PendingIntent.getActivity(
        context,
        slugHash,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val runLabel = if (item.runNumber > 0) "Run #${item.runNumber}" else "Latest build"
    val prevNote =
      if (item.installedRunNumber > 0 && item.runNumber > item.installedRunNumber) {
        " (Installed #${item.installedRunNumber})"
      } else {
        ""
      }
    val builder =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Complete · ${item.repoSlug}")
        .setContentText("$runLabel passed$prevNote — Download or Install APK")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openAppIntent)

    if (item.downloadUrl.isNotBlank()) {
      val dlIntent =
        Intent(context, WidgetSyncService::class.java).apply {
          action = WidgetSyncService.ACTION_DOWNLOAD_REPO
          putExtra(WidgetSyncService.EXTRA_REPO_SLUG, item.repoSlug)
          putExtra(WidgetSyncService.EXTRA_FROM_NOTIFICATION, true)
        }
      builder.addAction(0, "Download", servicePendingIntent(context, slugHash + 1, dlIntent))
    }

    val installIntent =
      Intent(context, InstallTrampolineActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        putExtra(EXTRA_REPO_SLUG, item.repoSlug)
        if (item.stagedApkPath.isNotBlank()) {
          putExtra(EXTRA_INSTALL_APK_PATH, item.stagedApkPath)
        }
        if (item.stagedFolderPath.isNotBlank()) {
          putExtra(EXTRA_STAGED_FOLDER_PATH, item.stagedFolderPath)
        }
      }
    val installPi =
      PendingIntent.getActivity(
        context,
        slugHash + 3,
        installIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    builder.addAction(0, "Install", installPi)

    if (item.htmlUrl.isNotBlank()) {
      val viewPi =
        PendingIntent.getActivity(
          context,
          slugHash + 2,
          Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "View Run", viewPi)
    }

    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(repoNotifId(item.repoSlug), builder.build())
  }

  fun showReadyToInstallNotification(context: Context, item: RepoWidgetItem) {
    if (isAppInForeground() || !hasPermission(context) || item.stagedApkPath.isBlank()) return
    ensureChannels(context)
    val slugHash = item.repoSlug.lowercase().hashCode()
    val installIntent =
      Intent(context, InstallTrampolineActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        putExtra(EXTRA_REPO_SLUG, item.repoSlug)
        putExtra(EXTRA_INSTALL_APK_PATH, item.stagedApkPath)
        putExtra(EXTRA_STAGED_FOLDER_PATH, item.stagedFolderPath)
      }
    val installPi =
      PendingIntent.getActivity(
        context,
        slugHash + 31,
        installIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val dlIntent =
      Intent(context, WidgetSyncService::class.java).apply {
        action = WidgetSyncService.ACTION_DOWNLOAD_REPO
        putExtra(WidgetSyncService.EXTRA_REPO_SLUG, item.repoSlug)
        putExtra(WidgetSyncService.EXTRA_FROM_NOTIFICATION, true)
      }
    val dlPi = servicePendingIntent(context, slugHash + 1, dlIntent)
    val runLabel = if (item.runNumber > 0) "Run #${item.runNumber}" else "Latest build"
    val prevNote =
      if (item.installedRunNumber > 0 && item.runNumber > item.installedRunNumber) {
        " (was #${item.installedRunNumber})"
      } else {
        ""
      }
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Complete · ${item.repoSlug}")
        .setContentText("$runLabel ready$prevNote — Download or Install APK")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(installPi)
        .addAction(0, "Download", dlPi)
        .addAction(0, "Install", installPi)
        .build()

    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(repoNotifId(item.repoSlug), notif)
  }

  fun showExportReadyInstallNotification(
    context: Context,
    apkFile: java.io.File,
    displayLabel: String,
    isUpdate: Boolean,
  ) {
    if (!hasPermission(context) || !apkFile.exists()) return
    ensureChannels(context)
    val installIntent =
      Intent(context, InstallTrampolineActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        putExtra(EXTRA_INSTALL_APK_PATH, apkFile.absolutePath)
      }
    val reqCode = apkFile.absolutePath.hashCode() and 0x7FFF
    val installPi =
      PendingIntent.getActivity(
        context,
        reqCode + 50,
        installIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val actionWord = if (isUpdate) "Update" else "Install"
    val cleanLabel = displayLabel.ifBlank { apkFile.name }
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("$actionWord Ready · $cleanLabel")
        .setContentText("Tap to install built APK from Auto Pipeline")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(installPi)
        .addAction(0, actionWord, installPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(BUILD_NOTIF_BASE + 200 + (reqCode and 0x7F), notif)
  }

  fun showInstalledNotification(
    context: Context,
    packageName: String,
    repoSlug: String,
    installedAtMs: Long = 0L,
  ) {
    if (isAppInForeground() || !hasPermission(context)) return
    ensureChannels(context)
    val openPi =
      PendingIntent.getActivity(
        context,
        packageName.hashCode(),
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val ts = com.example.engine.FormatUtils.formatInstallTimestamp(installedAtMs)
    val bodyText =
      if (ts.isNotBlank()) "$packageName finished installing · $ts"
      else "$packageName finished installing on this device."
    val builder =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Installed · $repoSlug")
        .setContentText(bodyText)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openPi)
    if (installedAtMs > 0L) {
      builder.setWhen(installedAtMs).setShowWhen(true)
    }
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(repoNotifId(repoSlug.ifBlank { packageName }), builder.build())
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
