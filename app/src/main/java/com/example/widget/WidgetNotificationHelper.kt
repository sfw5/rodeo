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
import com.example.engine.ApkInstallConfirmReceiver
import com.example.engine.FormatUtils
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

data class PendingBuildDotSummary(
  val readyCount: Int = 0,
  val compilingCount: Int = 0,
  val newBuildsCount: Int = compilingCount,
  val downloadsCount: Int = 0,
  val installsCount: Int = 0,
  val headline: String = "",
) {
  val totalCount: Int
    get() = newBuildsCount + downloadsCount + installsCount
}

object WidgetNotificationHelper {
  const val CHANNEL_SYNC = "widget_sync_channel"
  const val CHANNEL_BUILDS = "widget_builds_channel"
  const val CHANNEL_BUILD_BADGE = "widget_build_badge_channel"
  const val SYNC_NOTIF_ID = 7001
  const val BADGE_NOTIF_ID = 7099
  private const val BUILD_NOTIF_BASE = 7100
  const val EXTRA_STAGED_FOLDER_PATH = "extra_staged_folder_path"
  const val EXTRA_INSTALL_APK_PATH = "extra_install_apk_path"
  const val EXTRA_CONFIRM_INSTALL_APK_PATH = "extra_confirm_install_apk_path"
  const val EXTRA_CONFIRM_DISPLAY_LABEL = "extra_confirm_display_label"
  const val EXTRA_SKIP_CONFIRM_ONCE = "extra_skip_confirm_once"
  const val EXTRA_CANCEL_NOTIF_ID = "extra_cancel_notif_id"
  const val EXTRA_REPO_SLUG = "extra_repo_slug"
  const val EXTRA_OPEN_BUILD_ACTIVITY = "extra_open_build_activity"
  const val EXTRA_ACTIVITY_REPO = "extra_activity_repo"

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
        setShowBadge(false)
      },
    )
    mgr.createNotificationChannel(
      NotificationChannel(
        CHANNEL_BUILDS,
        context.getString(R.string.notif_channel_builds_name),
        NotificationManager.IMPORTANCE_HIGH,
      ).apply {
        description = context.getString(R.string.notif_channel_builds_desc)
        setShowBadge(true)
      },
    )
    mgr.createNotificationChannel(
      NotificationChannel(
        CHANNEL_BUILD_BADGE,
        context.getString(R.string.notif_channel_badge_name),
        NotificationManager.IMPORTANCE_DEFAULT,
      ).apply {
        description = context.getString(R.string.notif_channel_badge_desc)
        setShowBadge(true)
        setSound(null, null)
        enableVibration(false)
      },
    )
  }

  fun computeBadgeSummary(
    repos: List<RepoWidgetItem>,
    termuxRecentJobs: List<com.example.engine.TermuxBuildJob>,
    queuedTermuxBuildCount: Int,
    hasActiveTermuxBuild: Boolean = false,
    activeTermuxProjectName: String = "",
  ): PendingBuildDotSummary {
    val buildingRepos =
      repos.filter {
        it.stage == WidgetRepoStage.BUILDING || it.stage == WidgetRepoStage.QUEUED
      }
    val downloadingRepos =
      repos.filter {
        it.stage == WidgetRepoStage.DOWNLOADING
      }
    val downloadReadyRepos =
      repos.filter {
        !it.isEffectivelyInstalled &&
          it.stage == WidgetRepoStage.READY &&
          it.downloadUrl.isNotBlank()
      }
    val stagedInstallRepos =
      repos.filter {
        !it.isEffectivelyInstalled &&
          it.stage == WidgetRepoStage.STAGED &&
          it.stagedApkPath.isNotBlank()
      }

    val latestTermuxJob = termuxRecentJobs.firstOrNull()
    val latestTermuxApk =
      latestTermuxJob?.builtApkPath
        ?.takeIf { it.isNotBlank() }
        ?.let(::File)
        ?.takeIf { it.exists() && it.isFile }
    val hasDistinctReadyTermuxApk =
      latestTermuxApk != null &&
        stagedInstallRepos.none { repo ->
          runCatching { File(repo.stagedApkPath).canonicalPath }.getOrDefault(repo.stagedApkPath) ==
            runCatching { latestTermuxApk.canonicalPath }.getOrDefault(latestTermuxApk.absolutePath)
        }
    val hasActiveTermuxCompile =
      hasActiveTermuxBuild ||
        (latestTermuxJob != null &&
          latestTermuxApk == null &&
          !latestTermuxJob.statusText.startsWith("Failed", ignoreCase = true) &&
          !latestTermuxJob.statusText.contains("APK ready", ignoreCase = true) &&
          !latestTermuxJob.statusText.startsWith("Built", ignoreCase = true) &&
          !latestTermuxJob.statusText.startsWith("Finished", ignoreCase = true))

    val newBuildsCount =
      buildingRepos.size +
        (if (hasActiveTermuxCompile) 1 else 0) +
        queuedTermuxBuildCount.coerceAtLeast(0)
    val downloadsCount = downloadReadyRepos.size + downloadingRepos.size
    val installsCount = stagedInstallRepos.size + if (hasDistinctReadyTermuxApk) 1 else 0
    val readyCount = downloadsCount + installsCount
    val headline =
      when {
        stagedInstallRepos.isNotEmpty() -> stagedInstallRepos.first().repoSlug
        hasDistinctReadyTermuxApk -> latestTermuxJob?.projectName.orEmpty().ifBlank { "Export APK" }
        downloadReadyRepos.isNotEmpty() -> downloadReadyRepos.first().repoSlug
        downloadingRepos.isNotEmpty() -> downloadingRepos.first().repoSlug
        buildingRepos.isNotEmpty() -> buildingRepos.first().repoSlug
        hasActiveTermuxCompile ->
          activeTermuxProjectName.ifBlank {
            latestTermuxJob?.projectName.orEmpty().ifBlank { "Export compile" }
          }
        else -> ""
      }
    return PendingBuildDotSummary(
      readyCount = readyCount,
      compilingCount = newBuildsCount,
      newBuildsCount = newBuildsCount,
      downloadsCount = downloadsCount,
      installsCount = installsCount,
      headline = headline,
    )
  }

  /**
   * Computes how many new builds, downloads, or pending installs should display on the notification badge.
   */
  fun computePendingBuildDotSummary(context: Context): PendingBuildDotSummary {
    val appCtx = context.applicationContext
    val snapshot = WidgetSyncEngine.loadSnapshot(appCtx)
    val trackedSlugs =
      WidgetSyncEngine.loadConfig(appCtx).trackedRepos.map { it.lowercase() }.toSet()
    val scopedRepos =
      if (trackedSlugs.isNotEmpty()) {
        snapshot.repos.filter { it.repoSlug.lowercase() in trackedSlugs }
      } else {
        snapshot.repos
      }
    val termuxJobs = com.example.engine.TermuxApkBuilder.loadRecentJobs(appCtx)
    val activeTermuxBuild = com.example.engine.ExportBuildPipeline.loadActiveBuild(appCtx)
    val queuedTermuxCount = com.example.engine.ExportBuildPipeline.getQueuedCount(appCtx)
    return computeBadgeSummary(
      repos = scopedRepos,
      termuxRecentJobs = termuxJobs,
      queuedTermuxBuildCount = queuedTermuxCount,
      hasActiveTermuxBuild = activeTermuxBuild != null,
      activeTermuxProjectName = activeTermuxBuild?.projectName.orEmpty(),
    )
  }

  /**
   * Keeps the Android launcher app icon notification badge number in sync whenever new builds,
   * downloads, or installs are pending while the app is in the background. Clears automatically
   * once builds are installed or the app is opened.
   */
  fun syncAppBadgeDot(context: Context, forceClear: Boolean = false) {
    val appCtx = context.applicationContext
    val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (forceClear || isAppInForeground() || !hasPermission(appCtx)) {
      mgr.cancel(BADGE_NOTIF_ID)
      return
    }
    if (!WidgetSyncEngine.loadConfig(appCtx).notificationsEnabled) {
      mgr.cancel(BADGE_NOTIF_ID)
      return
    }
    val summary = computePendingBuildDotSummary(appCtx)
    if (summary.totalCount <= 0) {
      mgr.cancel(BADGE_NOTIF_ID)
      return
    }
    val buildingNotifVisible = hasVisibleBuildingNotification(mgr)
    if (buildingNotifVisible && summary.readyCount == 0) {
      mgr.cancel(BADGE_NOTIF_ID)
      return
    }
    ensureChannels(appCtx)
    val openPi =
      PendingIntent.getActivity(
        appCtx,
        BADGE_NOTIF_ID,
        Intent(appCtx, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val displayCompilingCount = if (buildingNotifVisible) 0 else summary.newBuildsCount
    val displayTotalCount = if (buildingNotifVisible) summary.readyCount else summary.totalCount
    val title =
      when {
        summary.readyCount > 0 && displayCompilingCount > 0 ->
          "${summary.readyCount} new build${if (summary.readyCount == 1) "" else "s"} ready · $displayCompilingCount compiling"
        summary.installsCount == 1 && summary.downloadsCount == 0 ->
          "Ready to install · ${summary.headline.ifBlank { "Archive Watcher" }}"
        summary.downloadsCount == 1 && summary.installsCount == 0 ->
          "New build ready · ${summary.headline.ifBlank { "Archive Watcher" }}"
        summary.readyCount > 1 ->
          "${summary.readyCount} new builds ready"
        displayCompilingCount == 1 ->
          "Compiling · ${summary.headline.ifBlank { "New build" }}"
        else ->
          "$displayCompilingCount builds compiling"
      }
    val breakdown =
      buildList {
        if (displayCompilingCount > 0) add("$displayCompilingCount building")
        if (summary.downloadsCount > 0) add("${summary.downloadsCount} to download")
        if (summary.installsCount > 0) add("${summary.installsCount} to install")
      }.joinToString(" · ")
    val body =
      when {
        breakdown.isNotBlank() && summary.readyCount > 0 -> "$breakdown · Tap to open & install"
        breakdown.isNotBlank() -> "$breakdown · Tap to view live progress"
        summary.readyCount > 0 -> "Tap to open Archive Watcher and install"
        else -> "Tap to view live compile progress"
      }
    val iconRes =
      if (summary.readyCount > 0) android.R.drawable.stat_sys_download_done
      else android.R.drawable.stat_sys_download
    val notif =
      NotificationCompat.Builder(appCtx, CHANNEL_BUILD_BADGE)
        .setSmallIcon(iconRes)
        .setContentTitle(title)
        .setContentText(body)
        .setNumber(displayTotalCount)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .setContentIntent(openPi)
        .build()
    mgr.notify(BADGE_NOTIF_ID, notif)
  }

  fun cancelAllNotifications(context: Context) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancelAll()
  }

  private const val EXTRA_IS_PENDING_SYS_INSTALL = "aw_pending_sys_install"
  const val EXTRA_IS_BUILDING_NOTIF = "aw_is_building_notif"

  data class ActiveBuildNotificationInfo(
    val label: String,
    val detail: String = "",
    val runNumber: Int = 0,
    val startedAtMs: Long = 0L,
    val progressPercent: Int = 0,
    val htmlUrl: String = "",
  )

  private fun hasVisibleBuildingNotification(mgr: NotificationManager): Boolean =
    runCatching {
      mgr.activeNotifications.any { sbn ->
        sbn.notification.extras.getBoolean(EXTRA_IS_BUILDING_NOTIF, false)
      }
    }.getOrDefault(false)

  private fun hasVisibleSyncNotification(mgr: NotificationManager): Boolean =
    runCatching {
      mgr.activeNotifications.any { sbn -> sbn.id == SYNC_NOTIF_ID }
    }.getOrDefault(false)

  private fun cancelOtherBuildingNotifications(mgr: NotificationManager, keepId: Int) {
    runCatching {
      mgr.activeNotifications
        .filter { sbn ->
          sbn.id != keepId &&
            sbn.notification.extras.getBoolean(EXTRA_IS_BUILDING_NOTIF, false)
        }
        .forEach { mgr.cancel(it.id) }
    }
  }

  fun resolveCurrentActiveBuildInfo(context: Context): ActiveBuildNotificationInfo? {
    val appCtx = context.applicationContext
    val activeTermux = com.example.engine.ExportBuildPipeline.loadActiveBuild(appCtx)
    if (activeTermux != null) {
      val label = activeTermux.projectName.trim().ifBlank { "Export" }
      val recentJob =
        com.example.engine.TermuxApkBuilder.loadRecentJobs(appCtx)
          .firstOrNull { it.id == activeTermux.jobId || it.projectName.equals(label, ignoreCase = true) }
      val statusDetail =
        recentJob?.statusText?.takeIf {
          it.isNotBlank() &&
            !it.startsWith("Failed", ignoreCase = true) &&
            !it.startsWith("Built", ignoreCase = true) &&
            !it.contains("APK ready", ignoreCase = true)
        }.orEmpty().ifBlank { "Compiling APK in Termux" }
      return ActiveBuildNotificationInfo(
        label = label,
        detail = statusDetail,
        startedAtMs = activeTermux.startedAtMs,
        progressPercent = 0,
      )
    }

    val activeRepo =
      WidgetSyncEngine.loadSnapshot(appCtx).repos
        .filter { it.stage == WidgetRepoStage.BUILDING || it.stage == WidgetRepoStage.QUEUED }
        .sortedWith(
          compareBy<RepoWidgetItem> { if (it.stage == WidgetRepoStage.BUILDING) 0 else 1 }
            .thenByDescending { it.runUpdatedAtMs },
        )
        .firstOrNull()
        ?: return null

    val detail =
      listOfNotNull(
        if (activeRepo.runNumber > 0) "Run #${activeRepo.runNumber}" else null,
        activeRepo.branch.trim().ifBlank { null },
        activeRepo.workflowTitle.trim().ifBlank {
          if (activeRepo.stage == WidgetRepoStage.QUEUED) "Queued on GitHub" else "Building APK"
        },
      ).joinToString(" · ")
    return ActiveBuildNotificationInfo(
      label = activeRepo.repoSlug,
      detail = detail,
      runNumber = activeRepo.runNumber,
      startedAtMs = activeRepo.runUpdatedAtMs,
      progressPercent = activeRepo.progressPercent,
      htmlUrl = activeRepo.htmlUrl,
    )
  }

  fun cancelBuildAlertNotifications(context: Context) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    runCatching {
      mgr.activeNotifications
        .filter { sbn ->
          sbn.id != SYNC_NOTIF_ID &&
            !sbn.notification.extras.getBoolean(EXTRA_IS_PENDING_SYS_INSTALL, false)
        }
        .forEach { mgr.cancel(it.id) }
    }
  }

  fun cancelRepoNotification(context: Context, repoSlug: String) {
    if (repoSlug.isBlank()) return
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancel(repoNotifId(repoSlug))
  }

  fun installConfirmNotifId(apkFile: File): Int {
    val reqCode = apkFile.absolutePath.hashCode() and 0x7FFF
    return BUILD_NOTIF_BASE + 200 + (reqCode and 0x7F)
  }

  fun cancelInstallConfirmNotification(context: Context, apkFile: File) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancel(installConfirmNotifId(apkFile))
  }

  fun hasPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  private fun buildBuildingNotification(
    context: Context,
    info: ActiveBuildNotificationInfo,
    ongoing: Boolean = false,
    includeStopAction: Boolean = false,
  ): Notification {
    val cleanLabel = info.label.trim().ifBlank { "Archive Watcher" }
    val slugHash = cleanLabel.lowercase().hashCode()
    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_OPEN_BUILD_ACTIVITY, true)
        putExtra(EXTRA_ACTIVITY_REPO, cleanLabel)
      }
    val openPi =
      PendingIntent.getActivity(
        context,
        slugHash + 41,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val ts = if (info.startedAtMs > 0L) FormatUtils.formatInstallTimestamp(info.startedAtMs) else ""
    val baseDetail =
      when {
        info.detail.isNotBlank() -> info.detail
        info.runNumber > 0 -> "Run #${info.runNumber} building now"
        else -> "Compiling APK in the background"
      }
    val contentText = if (ts.isNotBlank()) "$baseDetail · $ts" else baseDetail
    val builder =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Build Started · $cleanLabel")
        .setContentText(contentText)
        .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setNumber(1)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
        .setOngoing(ongoing)
        .setAutoCancel(!ongoing)
        .setOnlyAlertOnce(true)
        .setContentIntent(openPi)
        .addExtras(android.os.Bundle().apply { putBoolean(EXTRA_IS_BUILDING_NOTIF, true) })
    if (info.progressPercent in 1..99) {
      builder.setProgress(100, info.progressPercent, false)
    } else {
      builder.setProgress(0, 0, true)
    }
    if (info.startedAtMs > 0L) {
      builder.setWhen(info.startedAtMs).setShowWhen(true)
    }
    if (info.htmlUrl.isNotBlank()) {
      val viewPi =
        PendingIntent.getActivity(
          context,
          slugHash + 42,
          Intent(Intent.ACTION_VIEW, Uri.parse(info.htmlUrl)),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "View Run", viewPi)
    }
    if (includeStopAction) {
      val stopPi =
        servicePendingIntent(
          context,
          12,
          Intent(context, WidgetSyncService::class.java).apply {
            action = WidgetSyncService.ACTION_STOP_MONITOR
          },
        )
      builder.addAction(0, "Stop", stopPi)
    }
    return builder.build()
  }

  fun buildSyncNotification(
    context: Context,
    text: String,
    isMonitorMode: Boolean = false,
    activeBuildOverride: ActiveBuildNotificationInfo? = null,
  ): Notification {
    ensureChannels(context)
    val activeBuild = activeBuildOverride ?: resolveCurrentActiveBuildInfo(context)
    if (activeBuild != null) {
      val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      cancelOtherBuildingNotifications(mgr, keepId = SYNC_NOTIF_ID)
      if (computePendingBuildDotSummary(context).readyCount == 0) {
        mgr.cancel(BADGE_NOTIF_ID)
      }
      return buildBuildingNotification(
        context = context,
        info = activeBuild,
        ongoing = true,
        includeStopAction = isMonitorMode,
      )
    }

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
        .setContentTitle("Archive Watcher")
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

  fun showBuildStartedNotification(
    context: Context,
    titleLabel: String,
    detail: String = "",
    runNumber: Int = 0,
    startedAtMs: Long = System.currentTimeMillis(),
    progressPercent: Int = 0,
    htmlUrl: String = "",
  ) {
    if (isAppInForeground() || !hasPermission(context)) return
    val cleanLabel = titleLabel.trim().ifBlank { "Archive Watcher" }
    ensureChannels(context)
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val useSyncSlot = WidgetSyncService.isMonitorRunning.value || hasVisibleSyncNotification(mgr)
    val targetNotifId = if (useSyncSlot) SYNC_NOTIF_ID else repoNotifId(cleanLabel)
    val notif =
      buildBuildingNotification(
        context = context,
        info =
          ActiveBuildNotificationInfo(
            label = cleanLabel,
            detail = detail,
            runNumber = runNumber,
            startedAtMs = startedAtMs,
            progressPercent = progressPercent,
            htmlUrl = htmlUrl,
          ),
        ongoing = useSyncSlot,
        includeStopAction = useSyncSlot && WidgetSyncService.isMonitorRunning.value,
      )
    cancelOtherBuildingNotifications(mgr, keepId = targetNotifId)
    mgr.notify(targetNotifId, notif)
    if (computePendingBuildDotSummary(context).readyCount == 0) {
      mgr.cancel(BADGE_NOTIF_ID)
    }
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
      when {
        item.installedVersionName.isNotBlank() && item.installedVersionCode > 0L ->
          " (Installed v${item.installedVersionName} (${item.installedVersionCode}))"
        item.installedVersionName.isNotBlank() ->
          " (Installed v${item.installedVersionName})"
        item.installedVersionCode > 0L ->
          " (Installed v${item.installedVersionCode})"
        else -> ""
      }
    val cfg = WidgetSyncEngine.loadConfig(context)
    val autoInstalling = cfg.autoDownloadEnabled && cfg.autoInstallEnabled && !cfg.confirmBeforeInstall
    val contentText =
      if (autoInstalling) "$runLabel built$prevNote — installing automatically"
      else "$runLabel passed$prevNote — Download or Install APK"
    val builder =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Complete · ${item.repoSlug}")
        .setContentText(contentText)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setNumber(1)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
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
      when {
        item.installedVersionName.isNotBlank() && item.installedVersionCode > 0L ->
          " (was v${item.installedVersionName} (${item.installedVersionCode}))"
        item.installedVersionName.isNotBlank() ->
          " (was v${item.installedVersionName})"
        item.installedVersionCode > 0L ->
          " (was v${item.installedVersionCode})"
        else -> ""
      }
    val confirmPopupIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_CONFIRM_INSTALL_APK_PATH, item.stagedApkPath)
        putExtra(EXTRA_CONFIRM_DISPLAY_LABEL, item.repoSlug)
        putExtra(EXTRA_CANCEL_NOTIF_ID, repoNotifId(item.repoSlug))
      }
    val contentPi =
      if (WidgetSyncEngine.loadConfig(context).confirmBeforeInstall) {
        PendingIntent.getActivity(
          context,
          slugHash + 32,
          confirmPopupIntent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      } else {
        installPi
      }
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Complete · ${item.repoSlug}")
        .setContentText("$runLabel ready$prevNote — Tap to confirm or install")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setNumber(1)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(contentPi)
        .addAction(0, "Download", dlPi)
        .addAction(0, "Install", installPi)
        .build()

    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(repoNotifId(item.repoSlug), notif)
  }

  fun showInstallConfirmationNotification(
    context: Context,
    apkFile: File,
    displayLabel: String,
    isUpdate: Boolean,
    packageName: String = "",
    versionName: String = "",
    fileSizeBytes: Long = apkFile.length(),
    hasSignatureMismatch: Boolean = false,
    hasVersionDowngrade: Boolean = false,
  ) {
    if (!hasPermission(context) || !apkFile.exists()) return
    ensureChannels(context)
    val notifId = installConfirmNotifId(apkFile)
    val reqBase = (apkFile.absolutePath.hashCode() and 0x7FFF) * 4
    val cleanLabel = displayLabel.ifBlank { apkFile.nameWithoutExtension.ifBlank { apkFile.name } }

    val confirmInstallIntent =
      Intent(context, InstallTrampolineActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        putExtra(EXTRA_INSTALL_APK_PATH, apkFile.absolutePath)
        putExtra(EXTRA_REPO_SLUG, cleanLabel)
        putExtra(EXTRA_CANCEL_NOTIF_ID, notifId)
      }
    val confirmInstallPi =
      PendingIntent.getActivity(
        context,
        reqBase + 1,
        confirmInstallIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val popupIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        if (hasSignatureMismatch) {
          putExtra(EXTRA_INSTALL_APK_PATH, apkFile.absolutePath)
          putExtra(EXTRA_REPO_SLUG, cleanLabel)
          putExtra(EXTRA_SKIP_CONFIRM_ONCE, true)
        } else {
          putExtra(EXTRA_CONFIRM_INSTALL_APK_PATH, apkFile.absolutePath)
          putExtra(EXTRA_CONFIRM_DISPLAY_LABEL, cleanLabel)
        }
        putExtra(EXTRA_CANCEL_NOTIF_ID, notifId)
      }
    val popupPi =
      PendingIntent.getActivity(
        context,
        reqBase + 2,
        popupIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val cancelIntent =
      Intent(context, ApkInstallConfirmReceiver::class.java).apply {
        action = ApkInstallConfirmReceiver.ACTION_DISMISS_CONFIRM
        putExtra(ApkInstallConfirmReceiver.EXTRA_NOTIF_ID, notifId)
      }
    val cancelPi =
      PendingIntent.getBroadcast(
        context,
        reqBase + 3,
        cancelIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val verb = if (isUpdate) "Update" else "Install"
    val confirmActionTitle =
      when {
        hasSignatureMismatch -> "Review Key"
        isUpdate -> "Confirm Update"
        else -> "Confirm Install"
      }
    val detailsParts =
      buildList {
        if (versionName.isNotBlank()) add("v$versionName")
        if (fileSizeBytes > 0L) add(FormatUtils.formatBytes(fileSizeBytes))
        if (packageName.isNotBlank()) add(packageName)
      }
    val titleText =
      when {
        hasSignatureMismatch -> "Key Mismatch · $cleanLabel"
        hasVersionDowngrade -> "Older Version · $cleanLabel"
        else -> "Confirm $verb · $cleanLabel"
      }
    val summaryLine =
      when {
        hasSignatureMismatch ->
          "Different signing key detected${if (packageName.isNotBlank()) " ($packageName)" else ""} — tap to uninstall old copy once & reinstall."
        hasVersionDowngrade ->
          "Installed app has a newer versionCode than this APK — tap for details."
        detailsParts.isNotEmpty() -> "${detailsParts.joinToString(" · ")} — Confirm to install"
        else -> "Ready to ${verb.lowercase()} — Tap Confirm or open details"
      }

    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle(titleText)
        .setContentText(summaryLine)
        .setStyle(NotificationCompat.BigTextStyle().bigText(summaryLine))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setNumber(1)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(popupPi)
        .addAction(0, confirmActionTitle, if (hasSignatureMismatch) popupPi else confirmInstallPi)
        .addAction(0, "Cancel", cancelPi)
        .build()

    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(notifId, notif)
  }

  fun showSignatureMismatchNotification(
    context: Context,
    apkFile: File,
    displayLabel: String,
    packageName: String,
    message: String,
  ) {
    if (isAppInForeground() || !hasPermission(context) || !apkFile.exists()) return
    ensureChannels(context)
    val notifId = installConfirmNotifId(apkFile)
    val cleanLabel = displayLabel.ifBlank { packageName.ifBlank { apkFile.name } }
    val reqBase = (apkFile.absolutePath.hashCode() and 0x7FFF) * 4
    val openIntent =
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_INSTALL_APK_PATH, apkFile.absolutePath)
        putExtra(EXTRA_REPO_SLUG, cleanLabel)
        putExtra(EXTRA_SKIP_CONFIRM_ONCE, true)
        putExtra(EXTRA_CANCEL_NOTIF_ID, notifId)
      }
    val openPi =
      PendingIntent.getActivity(
        context,
        reqBase + 2,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setContentTitle("Key Mismatch · $cleanLabel")
        .setContentText(message)
        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openPi)
        .addAction(0, "Fix Key", openPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(notifId, notif)
  }

  fun showInstallErrorNotification(
    context: Context,
    title: String,
    message: String,
    uniqueKey: String = title,
  ) {
    if (isAppInForeground() || !hasPermission(context)) return
    ensureChannels(context)
    val notifId = BUILD_NOTIF_BASE + 400 + (uniqueKey.lowercase().hashCode() and 0x7F)
    val openPi =
      PendingIntent.getActivity(
        context,
        notifId,
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setContentTitle(title)
        .setContentText(message)
        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(notifId, notif)
  }

  fun showExportBuiltNotification(
    context: Context,
    apkFile: File,
    displayLabel: String,
    versionName: String = "",
    autoInstalling: Boolean = true,
  ) {
    if (isAppInForeground() || !hasPermission(context) || !apkFile.exists()) return
    ensureChannels(context)
    val cleanLabel = displayLabel.ifBlank { apkFile.nameWithoutExtension.ifBlank { apkFile.name } }
    val verPart = if (versionName.isNotBlank()) " v$versionName" else ""
    val bodyText =
      if (autoInstalling) "Built$verPart — installing automatically"
      else "Built$verPart — tap to open"
    val openPi =
      PendingIntent.getActivity(
        context,
        repoNotifId(cleanLabel),
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Build Complete · $cleanLabel")
        .setContentText(bodyText)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setNumber(1)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(repoNotifId(cleanLabel), notif)
  }

  fun pendingSystemInstallNotifId(repoLabel: String): Int =
    repoNotifId("sys_install_${repoLabel.ifBlank { "App" }}")

  fun cancelPendingSystemInstallNotification(context: Context, repoLabel: String) {
    if (repoLabel.isBlank()) return
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancel(pendingSystemInstallNotifId(repoLabel))
  }

  fun showPendingSystemInstallNotification(
    context: Context,
    repoLabel: String,
    apkPath: String,
    confirmIntent: Intent,
  ) {
    if (!hasPermission(context)) return
    ensureChannels(context)
    val cleanLabel = repoLabel.ifBlank { File(apkPath).nameWithoutExtension.ifBlank { "App" } }
    val notifId = pendingSystemInstallNotifId(cleanLabel)
    val directIntent =
      Intent(confirmIntent).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    val directPi =
      PendingIntent.getActivity(
        context,
        notifId,
        directIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val extras = android.os.Bundle().apply { putBoolean(EXTRA_IS_PENDING_SYS_INSTALL, true) }
    val notif =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("Finish Install · $cleanLabel")
        .setContentText("Android requires one-time approval for this app — tap to install.")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .addExtras(extras)
        .setContentIntent(directPi)
        .addAction(0, "Install", directPi)
        .build()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.notify(notifId, notif)
  }

  fun showExportReadyInstallNotification(
    context: Context,
    apkFile: File,
    displayLabel: String,
    isUpdate: Boolean,
  ) {
    showInstallConfirmationNotification(
      context = context,
      apkFile = apkFile,
      displayLabel = displayLabel,
      isUpdate = isUpdate,
    )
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
        .setContentText("You'll receive Build Started, Build Complete, and Installed alerts here.")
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
