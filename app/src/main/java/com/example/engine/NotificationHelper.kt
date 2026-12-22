package com.example.engine

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.service.ArchiveWatcherService

class NotificationHelper(private val context: Context) {

  private val manager =
    context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

  fun ensureChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val watcherChannel =
        NotificationChannel(
          CHANNEL_WATCHER,
          context.getString(R.string.notif_channel_watcher_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = context.getString(R.string.notif_channel_watcher_desc)
          setShowBadge(false)
        }

      val alertChannel =
        NotificationChannel(
          CHANNEL_ALERTS,
          context.getString(R.string.notif_channel_alerts_name),
          NotificationManager.IMPORTANCE_HIGH,
        ).apply {
          description = context.getString(R.string.notif_channel_alerts_desc)
          enableVibration(true)
        }

      manager.createNotificationChannel(watcherChannel)
      manager.createNotificationChannel(alertChannel)
    }
  }

  fun hasNotificationPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
  }

  fun buildServiceNotification(statusLine: String, stagedCount: Int): Notification {
    ensureChannels()
    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      }
    val openPending =
      PendingIntent.getActivity(
        context,
        10,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val scanIntent =
      Intent(context, ArchiveWatcherService::class.java).apply {
        action = ArchiveWatcherService.ACTION_SCAN_NOW
      }
    val scanPending =
      PendingIntent.getService(
        context,
        11,
        scanIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stopIntent =
      Intent(context, ArchiveWatcherService::class.java).apply {
        action = ArchiveWatcherService.ACTION_STOP
      }
    val stopPending =
      PendingIntent.getService(
        context,
        12,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat.Builder(context, CHANNEL_WATCHER)
      .setSmallIcon(android.R.drawable.stat_sys_download_done)
      .setContentTitle("Archive Watcher Active")
      .setContentText("$statusLine · $stagedCount staged")
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openPending)
      .addAction(0, context.getString(R.string.action_scan_now), scanPending)
      .addAction(0, context.getString(R.string.action_stop_watcher), stopPending)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .build()
  }

  fun showArchiveStagedNotification(
    recordId: Long,
    zipName: String,
    apkCount: Int,
    apkNamesSummary: String,
    sha256: String,
    centralFolderLabel: String,
  ): Boolean {
    ensureChannels()
    if (!hasNotificationPermission()) return false

    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_ARCHIVE_ID, recordId)
      }
    val pending =
      PendingIntent.getActivity(
        context,
        recordId.toInt(),
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val title =
      if (apkCount > 0) "Archive Staged · $apkCount APK${if (apkCount > 1) "s" else ""} Ready"
      else "Archive Extracted Successfully"
    val body =
      buildString {
        append(zipName)
        if (apkNamesSummary.isNotBlank()) append("\nAPKs: $apkNamesSummary")
        append("\nFolder: $centralFolderLabel")
        append("\nSHA-256: ${FormatUtils.shortHash(sha256, 16)}")
      }

    val notification =
      NotificationCompat.Builder(context, CHANNEL_ALERTS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle(title)
        .setContentText("$zipName extracted to $centralFolderLabel")
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(pending)
        .build()

    NotificationManagerCompat.from(context)
      .notify((ALERT_ID_BASE + (recordId % 10_000)).toInt(), notification)
    return true
  }

  fun showBuildSuccessfulNotification(
    approvalId: Long,
    archiveRecordId: Long?,
    repoTitle: String,
    assetName: String,
    version: String,
    sizeBytes: Long,
    statusSummary: String,
  ): Boolean {
    ensureChannels()
    if (!hasNotificationPermission()) return false

    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_OPEN_WATCHER, true)
        putExtra(EXTRA_PROMPT_APPROVAL_ID, approvalId)
        if (archiveRecordId != null && archiveRecordId > 0L) {
          putExtra(EXTRA_ARCHIVE_ID, archiveRecordId)
        }
      }
    val reqCode = (BUILD_NOTIF_BASE + (approvalId % 10_000)).toInt()
    val pending =
      PendingIntent.getActivity(
        context,
        reqCode,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val sizeLabel = FormatUtils.formatBytes(sizeBytes)
    val body =
      buildString {
        append("$repoTitle · $assetName ($sizeLabel)")
        append("\nVersion: $version")
        append("\n$statusSummary")
      }

    val notification =
      NotificationCompat.Builder(context, CHANNEL_ALERTS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Successful · $version")
        .setContentText("$assetName · $statusSummary")
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(pending)
        .addAction(0, "Review Build", pending)
        .build()

    NotificationManagerCompat.from(context).notify(reqCode, notification)
    return true
  }

  fun showAutoInstallFailedNotification(
    approvalId: Long?,
    archiveRecordId: Long?,
    repoTitle: String,
    assetName: String,
    version: String,
    failureReason: String,
  ): Boolean {
    ensureChannels()
    if (!hasNotificationPermission()) return false

    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_OPEN_WATCHER, true)
        if (approvalId != null) putExtra(EXTRA_PROMPT_APPROVAL_ID, approvalId)
      }
    val reqCode = (BUILD_NOTIF_BASE + ((approvalId ?: 101L) % 1000L) + 500L).toInt()
    val pending =
      PendingIntent.getActivity(
        context,
        reqCode,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val body =
      buildString {
        append("$repoTitle · $assetName")
        append("\nVersion: $version")
        append("\nAuto-install issue: $failureReason")
        append("\nTap to open manual install & Termux handoff")
      }

    val notification =
      NotificationCompat.Builder(context, CHANNEL_ALERTS)
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setContentTitle("Auto-Install Failed · Manual Install")
        .setContentText("$assetName · Tap for manual install")
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(pending)
        .addAction(0, "Manual Install", pending)
        .build()

    NotificationManagerCompat.from(context).notify(reqCode, notification)
    return true
  }

  fun showAppInstalledNotification(
    packageName: String,
    repoTitle: String,
    versionLabel: String = "",
  ): Boolean {
    ensureChannels()
    if (!hasNotificationPermission()) return false

    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_OPEN_WATCHER, true)
      }
    val reqCode = (INSTALLED_NOTIF_BASE + (packageName.hashCode() and 0x0FFF))
    val pending =
      PendingIntent.getActivity(
        context,
        reqCode,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val appLabel = repoTitle.substringAfter("/").ifBlank { packageName }
    val versionSuffix = if (versionLabel.isNotBlank()) " · $versionLabel" else ""
    val notification =
      NotificationCompat.Builder(context, CHANNEL_ALERTS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Installed · $appLabel$versionSuffix")
        .setContentText("Package updated: $packageName")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(pending)
        .build()

    NotificationManagerCompat.from(context).notify(reqCode, notification)
    return true
  }

  fun showTestNotification(): Boolean {
    ensureChannels()
    if (!hasNotificationPermission()) return false

    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      }
    val pending =
      PendingIntent.getActivity(
        context,
        999,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val notification =
      NotificationCompat.Builder(context, CHANNEL_ALERTS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Successful · Test Alert")
        .setContentText("Notifications are active for successful builds and staged ZIP archives.")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(pending)
        .build()

    NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
    return true
  }

  companion object {
    const val CHANNEL_WATCHER = "watcher_status"
    const val CHANNEL_ALERTS = "archive_alerts"
    const val SERVICE_NOTIFICATION_ID = 1001
    private const val ALERT_ID_BASE = 2000
    private const val BUILD_NOTIF_BASE = 4000
    private const val INSTALLED_NOTIF_BASE = 6000
    private const val TEST_NOTIFICATION_ID = 9001
    const val EXTRA_ARCHIVE_ID = "extra_archive_id"
    const val EXTRA_OPEN_WATCHER = "extra_open_watcher"
    const val EXTRA_PROMPT_APPROVAL_ID = "extra_prompt_approval_id"
  }
}
