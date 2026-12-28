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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.InstallTrampolineActivity
import com.example.MainActivity
import com.example.R
import com.example.engine.ApkInstallConfirmReceiver
import com.example.engine.ExportBuildPipeline
import com.example.engine.FormatUtils
import com.example.engine.TermuxApkBuilder
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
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
  const val UNIFIED_NOTIF_ID = SYNC_NOTIF_ID
  const val BADGE_NOTIF_ID = 7099
  private const val BUILD_NOTIF_BASE = 7100
  const val OPEN_APP_NOTIF_BASE = 7500
  private const val OPEN_APP_NOTIF_RANGE = 4096
  const val EXTRA_STAGED_FOLDER_PATH = "extra_staged_folder_path"
  const val EXTRA_INSTALL_APK_PATH = "extra_install_apk_path"
  const val EXTRA_CONFIRM_INSTALL_APK_PATH = "extra_confirm_install_apk_path"
  const val EXTRA_CONFIRM_DISPLAY_LABEL = "extra_confirm_display_label"
  const val EXTRA_SKIP_CONFIRM_ONCE = "extra_skip_confirm_once"
  const val EXTRA_CANCEL_NOTIF_ID = "extra_cancel_notif_id"
  const val EXTRA_REPO_SLUG = "extra_repo_slug"
  const val EXTRA_OPEN_BUILD_ACTIVITY = "extra_open_build_activity"
  const val EXTRA_ACTIVITY_REPO = "extra_activity_repo"
  private const val EXTRA_IS_PENDING_SYS_INSTALL = "aw_pending_sys_install"
  const val EXTRA_IS_BUILDING_NOTIF = "aw_is_building_notif"
  private const val TRANSIENT_EVENT_TTL_MS = 30L * 60L * 1000L

  private enum class TransientKind {
    BUILD_STARTED,
    BUILD_COMPLETE,
    READY_TO_INSTALL,
    EXPORT_BUILT,
    INSTALLED,
    SIG_MISMATCH,
    ERROR,
    TEST,
  }

  private data class PendingSystemInstallState(
    val repoLabel: String,
    val apkPath: String,
    val confirmIntent: Intent,
    val webInstallOnly: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis(),
  )

  private data class PendingConfirmState(
    val apkFile: File,
    val displayLabel: String,
    val isUpdate: Boolean,
    val packageName: String,
    val versionName: String,
    val fileSizeBytes: Long,
    val hasSignatureMismatch: Boolean,
    val hasVersionDowngrade: Boolean,
    val updatedAtMs: Long = System.currentTimeMillis(),
  )

  private data class TransientAlertState(
    val kind: TransientKind,
    val repoLabel: String,
    val title: String,
    val message: String,
    val apkFile: File? = null,
    val stagedApkPath: String = "",
    val stagedFolderPath: String = "",
    val downloadUrl: String = "",
    val htmlUrl: String = "",
    val runNumber: Int = 0,
    val progressPercent: Int = 0,
    val autoInstalling: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
  )

  data class ActiveBuildNotificationInfo(
    val label: String,
    val detail: String = "",
    val runNumber: Int = 0,
    val startedAtMs: Long = 0L,
    val progressPercent: Int = 0,
    val htmlUrl: String = "",
  )

  private val startedActivityCount = AtomicInteger(0)
  private val stateLock = Any()
  @Volatile private var pendingSystemInstallState: PendingSystemInstallState? = null
  @Volatile private var pendingConfirmState: PendingConfirmState? = null
  @Volatile private var transientAlertState: TransientAlertState? = null

  private val recentToastAtMs = ConcurrentHashMap<String, Long>()
  private val recentOpenAppNotifAtMs = ConcurrentHashMap<String, Long>()
  @Volatile private var activeToastRef: WeakReference<Toast>? = null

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

  fun clearToastCooldownsForTest() {
    recentToastAtMs.clear()
    activeToastRef = null
  }

  /**
   * Shows at most one short OS Toast at a time, deduplicating identical event keys within
   * [cooldownMs] and suppressing noisy update toasts when Archive Watcher is already open.
   */
  fun showDeduplicatedToast(
    context: Context,
    dedupeKey: String,
    message: String,
    cooldownMs: Long = 20_000L,
    suppressInForeground: Boolean = true,
    duration: Int = Toast.LENGTH_SHORT,
  ): Boolean {
    val cleanMsg = message.trim()
    if (cleanMsg.isBlank()) return false
    if (suppressInForeground && isAppInForeground()) return false

    val now = System.currentTimeMillis()
    val normKey = dedupeKey.trim().lowercase().ifBlank { cleanMsg.lowercase() }
    val prevAt = recentToastAtMs[normKey]
    if (prevAt != null && (now - prevAt) in 0L until cooldownMs) {
      return false
    }
    if (recentToastAtMs.size > 64) {
      recentToastAtMs.entries.removeIf { (_, ts) -> now - ts > 60_000L }
    }
    recentToastAtMs[normKey] = now

    val appCtx = context.applicationContext
    val showRunnable = Runnable {
      runCatching {
        activeToastRef?.get()?.cancel()
        val toast = Toast.makeText(appCtx, cleanMsg, duration)
        activeToastRef = WeakReference(toast)
        toast.show()
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      showRunnable.run()
    } else {
      Handler(Looper.getMainLooper()).post(showRunnable)
    }
    return true
  }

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

  fun hasPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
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
    val latestJobAlreadyInstalled =
      latestTermuxJob?.statusText?.startsWith("Installed", ignoreCase = true) == true
    val hasDistinctReadyTermuxApk =
      latestTermuxApk != null &&
        !latestJobAlreadyInstalled &&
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
          !latestTermuxJob.statusText.startsWith("Installed", ignoreCase = true) &&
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

  private fun loadScopedRepos(context: Context): List<RepoWidgetItem> {
    val appCtx = context.applicationContext
    val snapshot = WidgetSyncEngine.loadSnapshot(appCtx)
    val trackedSlugs =
      WidgetSyncEngine.loadConfig(appCtx).trackedRepos.map { it.lowercase() }.toSet()
    return if (trackedSlugs.isNotEmpty()) {
      snapshot.repos.filter { it.repoSlug.lowercase() in trackedSlugs }
    } else {
      snapshot.repos
    }
  }

  fun computePendingBuildDotSummary(context: Context): PendingBuildDotSummary {
    val appCtx = context.applicationContext
    val scopedRepos = loadScopedRepos(appCtx)
    val termuxJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
    val activeTermuxBuild = ExportBuildPipeline.loadActiveBuild(appCtx)
    val queuedTermuxCount = ExportBuildPipeline.getQueuedCount(appCtx)
    return computeBadgeSummary(
      repos = scopedRepos,
      termuxRecentJobs = termuxJobs,
      queuedTermuxBuildCount = queuedTermuxCount,
      hasActiveTermuxBuild = activeTermuxBuild != null,
      activeTermuxProjectName = activeTermuxBuild?.projectName.orEmpty(),
    )
  }

  fun resolveCurrentActiveBuildInfo(context: Context): ActiveBuildNotificationInfo? {
    val appCtx = context.applicationContext
    val activeTermux = ExportBuildPipeline.loadActiveBuild(appCtx)
    if (activeTermux != null) {
      val label = activeTermux.projectName.trim().ifBlank { "Export" }
      val recentJob =
        TermuxApkBuilder.loadRecentJobs(appCtx)
          .firstOrNull { it.id == activeTermux.jobId || it.projectName.equals(label, ignoreCase = true) }
      val statusDetail =
        recentJob?.statusText?.takeIf {
          it.isNotBlank() &&
            !it.startsWith("Failed", ignoreCase = true) &&
            !it.startsWith("Built", ignoreCase = true) &&
            !it.startsWith("Installed", ignoreCase = true) &&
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

  fun openAppNotifId(packageName: String): Int =
    OPEN_APP_NOTIF_BASE + (packageName.trim().lowercase().hashCode() and (OPEN_APP_NOTIF_RANGE - 1))

  private fun isOpenAppNotifId(id: Int): Boolean =
    id in OPEN_APP_NOTIF_BASE until (OPEN_APP_NOTIF_BASE + OPEN_APP_NOTIF_RANGE)

  private fun cancelSecondaryNotifications(
    mgr: NotificationManager,
    cancelOpenApp: Boolean = false,
  ) {
    mgr.cancel(BADGE_NOTIF_ID)
    runCatching {
      mgr.activeNotifications
        .filter { it.id != UNIFIED_NOTIF_ID && (cancelOpenApp || !isOpenAppNotifId(it.id)) }
        .forEach { mgr.cancel(it.id) }
    }
  }

  private fun clearExpiredTransient() {
    val now = System.currentTimeMillis()
    synchronized(stateLock) {
      transientAlertState?.let { t ->
        if (now - t.timestampMs > TRANSIENT_EVENT_TTL_MS) transientAlertState = null
      }
      pendingConfirmState?.let { c ->
        if (!c.apkFile.exists() || now - c.updatedAtMs > TRANSIENT_EVENT_TTL_MS) {
          pendingConfirmState = null
        }
      }
    }
  }

  fun cancelAllNotifications(context: Context) {
    synchronized(stateLock) {
      pendingSystemInstallState = null
      pendingConfirmState = null
      transientAlertState = null
    }
    recentOpenAppNotifAtMs.clear()
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    mgr.cancelAll()
  }

  fun cancelBuildAlertNotifications(context: Context) {
    synchronized(stateLock) {
      pendingConfirmState = null
      transientAlertState = null
    }
    val appCtx = context.applicationContext
    val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    cancelSecondaryNotifications(mgr)
    refreshUnifiedNotification(appCtx)
  }

  fun cancelRepoNotification(context: Context, repoSlug: String) {
    if (repoSlug.isBlank()) return
    val clean = repoSlug.trim()
    synchronized(stateLock) {
      if (transientAlertState?.repoLabel.equals(clean, ignoreCase = true)) {
        transientAlertState = null
      }
      if (pendingConfirmState?.displayLabel.equals(clean, ignoreCase = true)) {
        pendingConfirmState = null
      }
      if (pendingSystemInstallState?.repoLabel.equals(clean, ignoreCase = true)) {
        pendingSystemInstallState = null
      }
    }
    refreshUnifiedNotification(context.applicationContext)
  }

  fun installConfirmNotifId(apkFile: File): Int = UNIFIED_NOTIF_ID

  fun cancelInstallConfirmNotification(context: Context, apkFile: File) {
    synchronized(stateLock) {
      val current = pendingConfirmState
      if (current != null &&
        (current.apkFile.absolutePath == apkFile.absolutePath ||
          runCatching { current.apkFile.canonicalPath == apkFile.canonicalPath }.getOrDefault(false))
      ) {
        pendingConfirmState = null
      }
    }
    refreshUnifiedNotification(context.applicationContext)
  }

  fun onDismissConfirmNotification(context: Context, notifId: Int) {
    synchronized(stateLock) {
      pendingConfirmState = null
      if (transientAlertState?.kind in setOf(TransientKind.SIG_MISMATCH, TransientKind.ERROR)) {
        transientAlertState = null
      }
    }
    val appCtx = context.applicationContext
    val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (notifId > 0 && notifId != UNIFIED_NOTIF_ID) {
      mgr.cancel(notifId)
    }
    refreshUnifiedNotification(appCtx)
  }

  fun pendingSystemInstallNotifId(repoLabel: String): Int = UNIFIED_NOTIF_ID

  fun cancelPendingSystemInstallNotification(
    context: Context,
    repoLabel: String,
    apkPath: String = "",
  ) {
    if (repoLabel.isBlank() && apkPath.isBlank()) return
    val cleanLabel = repoLabel.trim()
    val cleanPath = apkPath.trim()
    synchronized(stateLock) {
      val cur = pendingSystemInstallState
      if (cur == null ||
        (cleanLabel.isNotBlank() && cur.repoLabel.equals(cleanLabel, ignoreCase = true)) ||
        (cleanPath.isNotBlank() && cur.apkPath == cleanPath)
      ) {
        pendingSystemInstallState = null
      }
    }
    refreshUnifiedNotification(context.applicationContext)
  }

  /**
   * Synchronizes the single unified live-progress notification ([UNIFIED_NOTIF_ID]) whenever repo
   * status, downloads, compiles, installs, or foreground visibility changes.
   */
  fun syncAppBadgeDot(context: Context, forceClear: Boolean = false) {
    val appCtx = context.applicationContext
    if (forceClear) {
      synchronized(stateLock) {
        pendingConfirmState = null
        transientAlertState = null
        pendingSystemInstallState = null
      }
      val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      cancelSecondaryNotifications(mgr)
      if (!WidgetSyncService.isMonitorRunning.value) {
        mgr.cancel(UNIFIED_NOTIF_ID)
      } else {
        mgr.notify(
          UNIFIED_NOTIF_ID,
          buildSyncNotification(appCtx, "Watching for GitHub builds & export .zips", isMonitorMode = true),
        )
      }
      return
    }
    refreshUnifiedNotification(appCtx)
  }

  /**
   * Renders the single consolidated notification combining current builds, download %,
   * staged/ready installs, pending approvals, and recent install/error status.
   */
  private fun refreshUnifiedNotification(context: Context) {
    val appCtx = context.applicationContext
    val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val sysInstall = pendingSystemInstallState
    cancelSecondaryNotifications(mgr, cancelOpenApp = sysInstall?.webInstallOnly == true)
    clearExpiredTransient()

    val isMonitor = WidgetSyncService.isMonitorRunning.value
    val inForeground = isAppInForeground()
    val notificationsEnabled = WidgetSyncEngine.loadConfig(appCtx).notificationsEnabled

    val confirm = if (inForeground || sysInstall != null) null else pendingConfirmState
    val alert = if (inForeground || sysInstall != null) null else transientAlertState

    if (!hasPermission(appCtx)) {
      if (!isMonitor) mgr.cancel(UNIFIED_NOTIF_ID)
      return
    }

    if (inForeground) {
      if (sysInstall != null) {
        mgr.notify(UNIFIED_NOTIF_ID, composeUnifiedNotification(appCtx, idleText = "", isMonitorMode = isMonitor))
      } else if (isMonitor) {
        mgr.notify(
          UNIFIED_NOTIF_ID,
          buildSyncNotification(appCtx, "Watching for GitHub builds & export .zips", isMonitorMode = true),
        )
      } else {
        mgr.cancel(UNIFIED_NOTIF_ID)
      }
      return
    }

    if (!notificationsEnabled && sysInstall == null) {
      if (isMonitor) {
        mgr.notify(
          UNIFIED_NOTIF_ID,
          buildSyncNotification(appCtx, "Watching for GitHub builds & export .zips", isMonitorMode = true),
        )
      } else {
        mgr.cancel(UNIFIED_NOTIF_ID)
      }
      return
    }

    val scopedRepos = loadScopedRepos(appCtx)
    val termuxJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
    val activeTermux = ExportBuildPipeline.loadActiveBuild(appCtx)
    val queuedTermuxCount = ExportBuildPipeline.getQueuedCount(appCtx)
    val summary =
      computeBadgeSummary(
        repos = scopedRepos,
        termuxRecentJobs = termuxJobs,
        queuedTermuxBuildCount = queuedTermuxCount,
        hasActiveTermuxBuild = activeTermux != null,
        activeTermuxProjectName = activeTermux?.projectName.orEmpty(),
      )

    val hasAnyContent =
      summary.totalCount > 0 || sysInstall != null || confirm != null || alert != null
    if (!hasAnyContent) {
      if (isMonitor) {
        mgr.notify(
          UNIFIED_NOTIF_ID,
          buildSyncNotification(appCtx, "Watching for GitHub builds & export .zips", isMonitorMode = true),
        )
      } else {
        mgr.cancel(UNIFIED_NOTIF_ID)
      }
      return
    }

    mgr.notify(
      UNIFIED_NOTIF_ID,
      composeUnifiedNotification(
        context = appCtx,
        idleText = "",
        isMonitorMode = isMonitor,
      ),
    )
  }

  fun buildSyncNotification(
    context: Context,
    text: String,
    isMonitorMode: Boolean = false,
    activeBuildOverride: ActiveBuildNotificationInfo? = null,
  ): Notification {
    ensureChannels(context)
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    cancelSecondaryNotifications(mgr)
    return composeUnifiedNotification(
      context = context,
      idleText = text,
      isMonitorMode = isMonitorMode,
      activeBuildOverride = activeBuildOverride,
      forceOngoing = true,
    )
  }

  private fun composeUnifiedNotification(
    context: Context,
    idleText: String,
    isMonitorMode: Boolean,
    activeBuildOverride: ActiveBuildNotificationInfo? = null,
    forceOngoing: Boolean = false,
  ): Notification {
    ensureChannels(context)
    clearExpiredTransient()

    val inForeground = isAppInForeground()
    val sysInstall = pendingSystemInstallState
    if (sysInstall != null) {
      val installContentPi =
        resolveUnifiedContentIntent(
          context = context,
          sysInstall = sysInstall,
          confirm = null,
          alert = null,
          activeBuild = null,
        )
      val titleText = "Install · ${sysInstall.repoLabel}"
      val bodyText = "Tap Install to install ${sysInstall.repoLabel}."
      val extras = Bundle().apply {
        putBoolean(EXTRA_IS_PENDING_SYS_INSTALL, true)
      }
      val sysBuilder =
        NotificationCompat.Builder(context, CHANNEL_BUILDS)
          .setSmallIcon(android.R.drawable.stat_sys_download_done)
          .setContentTitle(titleText)
          .setContentText(bodyText)
          .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
          .setPriority(NotificationCompat.PRIORITY_HIGH)
          .setNumber(1)
          .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
          .setOngoing(forceOngoing)
          .setAutoCancel(!forceOngoing)
          .setOnlyAlertOnce(true)
          .setProgress(0, 0, false)
          .setContentIntent(installContentPi)
          .addExtras(extras)
      attachUnifiedActions(
        context = context,
        builder = sysBuilder,
        isMonitorMode = isMonitorMode,
        sysInstall = sysInstall,
        confirm = null,
        alert = null,
        activeBuild = null,
        stagedRepos = emptyList(),
        readyRepos = emptyList(),
      )
      return sysBuilder.build()
    }
    val confirm = if (inForeground) null else pendingConfirmState
    val alert = if (inForeground) null else transientAlertState

    val allRepos = WidgetSyncEngine.loadSnapshot(context).repos
    val trackedSlugs =
      WidgetSyncEngine.loadConfig(context).trackedRepos.map { it.lowercase() }.toSet()
    val scopedRepos =
      if (trackedSlugs.isNotEmpty()) allRepos.filter { it.repoSlug.lowercase() in trackedSlugs }
      else allRepos

    val termuxJobs = TermuxApkBuilder.loadRecentJobs(context)
    val activeTermux = ExportBuildPipeline.loadActiveBuild(context)
    val queuedTermuxCount = ExportBuildPipeline.getQueuedCount(context)
    val summary =
      computeBadgeSummary(
        repos = scopedRepos,
        termuxRecentJobs = termuxJobs,
        queuedTermuxBuildCount = queuedTermuxCount,
        hasActiveTermuxBuild = activeTermux != null,
        activeTermuxProjectName = activeTermux?.projectName.orEmpty(),
      )

    val downloadingRepos = scopedRepos.filter { it.stage == WidgetRepoStage.DOWNLOADING }
    val buildingRepos =
      scopedRepos.filter { it.stage == WidgetRepoStage.BUILDING || it.stage == WidgetRepoStage.QUEUED }
    val stagedRepos =
      scopedRepos.filter {
        !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank()
      }
    val readyRepos =
      scopedRepos.filter {
        !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank()
      }

    val activeBuild = activeBuildOverride ?: resolveCurrentActiveBuildInfo(context)
    val alertIsBuilding = alert?.kind == TransientKind.BUILD_STARTED
    val effectiveNewBuilds =
      if (activeBuildOverride != null && summary.newBuildsCount == 0) 1
      else if (alertIsBuilding && summary.newBuildsCount == 0) 1
      else summary.newBuildsCount
    val hasActiveWork =
      activeBuild != null || downloadingRepos.isNotEmpty() || effectiveNewBuilds > 0
    val hasAlertOrPending =
      sysInstall != null || confirm != null || alert != null || summary.totalCount > 0 || hasActiveWork

    val isAlertOnly = !hasActiveWork && !hasAlertOrPending && idleText.isNotBlank()
    if (isAlertOnly) {
      val openPi =
        PendingIntent.getActivity(
          context,
          10,
          Intent(context, MainActivity::class.java),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      val idleBuilder =
        NotificationCompat.Builder(context, CHANNEL_SYNC)
          .setSmallIcon(android.R.drawable.stat_sys_download)
          .setContentTitle("Archive Watcher")
          .setContentText(idleText)
          .setOngoing(true)
          .setSilent(true)
          .setOnlyAlertOnce(true)
          .setContentIntent(openPi)
      if (isMonitorMode) {
        addMonitorActions(context, idleBuilder)
      }
      return idleBuilder.build()
    }

    // Build detailed multi-line progress lines for BigTextStyle
    val detailLines = mutableListOf<String>()
    if (sysInstall != null) {
      detailLines.add("• Finish Install · ${sysInstall.repoLabel}: tap to approve Android install")
    }
    if (confirm != null) {
      val verb = if (confirm.isUpdate) "Update" else "Install"
      detailLines.add(
        when {
          confirm.hasSignatureMismatch -> "• Key Mismatch · ${confirm.displayLabel}"
          confirm.hasVersionDowngrade -> "• Older Version · ${confirm.displayLabel}"
          else -> "• Confirm $verb · ${confirm.displayLabel}" +
            (if (confirm.versionName.isNotBlank()) " v${confirm.versionName}" else "")
        },
      )
    }
    if (alert != null) {
      val prefix =
        when (alert.kind) {
          TransientKind.ERROR -> "⚠ ${alert.title}: ${alert.message}"
          TransientKind.SIG_MISMATCH -> "⚠ ${alert.title}: ${alert.message}"
          TransientKind.INSTALLED -> "✓ Installed · ${alert.repoLabel}: ${alert.message}"
          TransientKind.EXPORT_BUILT,
          TransientKind.BUILD_COMPLETE,
          TransientKind.READY_TO_INSTALL -> "✓ ${alert.title}: ${alert.message}"
          TransientKind.BUILD_STARTED ->
            "⚙ ${alert.repoLabel}${if (alert.runNumber > 0) " #${alert.runNumber}" else ""}: ${alert.message.ifBlank { "Building" }}"
          TransientKind.TEST -> alert.message
        }
      detailLines.add(prefix)
    }
    downloadingRepos.forEach { repo ->
      val pctLabel = "${repo.progressPercent.coerceIn(1, 99)}%"
      val extra = repo.detailText.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
      detailLines.add("↓ ${repo.repoSlug} ($pctLabel)$extra")
    }
    if (activeTermux != null) {
      val qNote = if (queuedTermuxCount > 0) " (+$queuedTermuxCount queued)" else ""
      detailLines.add("⚙ ${activeTermux.projectName.ifBlank { "Export" }}: Compiling in Termux$qNote")
    }
    buildingRepos.forEach { repo ->
      val alreadyShownAsAlert =
        alert?.kind == TransientKind.BUILD_STARTED && alert.repoLabel.equals(repo.repoSlug, ignoreCase = true)
      if (!alreadyShownAsAlert) {
        val runPart = if (repo.runNumber > 0) " #${repo.runNumber}" else ""
        val stateLabel = if (repo.stage == WidgetRepoStage.QUEUED) "Queued" else "Building"
        val pctPart = if (repo.progressPercent in 1..99) " (${repo.progressPercent}%)" else ""
        detailLines.add("⚙ ${repo.repoSlug}$runPart: $stateLabel$pctPart")
      }
    }
    if (stagedRepos.isNotEmpty()) {
      detailLines.add("⬇ Ready to install (${stagedRepos.size}): ${stagedRepos.take(3).joinToString(", ") { it.repoSlug }}")
    }
    if (readyRepos.isNotEmpty()) {
      detailLines.add("⬇ Ready to download (${readyRepos.size}): ${readyRepos.take(3).joinToString(", ") { it.repoSlug }}")
    }

    val activeBuildingLabel =
      when {
        alertIsBuilding && alert != null -> alert.repoLabel
        activeBuild != null -> activeBuild.label
        else -> summary.headline
      }.ifBlank { "Archive Watcher" }

    val breakdown =
      buildList {
        if (effectiveNewBuilds > 0) add("$effectiveNewBuilds building")
        if (summary.downloadsCount > 0) add("${summary.downloadsCount} to download")
        if (summary.installsCount > 0) add("${summary.installsCount} to install")
      }.joinToString(" · ")

    val title: String
    val singleLineBody: String
    when {
      sysInstall != null -> {
        val activeSuffix =
          if (summary.totalCount > 0) " · ${summary.totalCount} active" else ""
        title = "Finish Install · ${sysInstall.repoLabel}$activeSuffix"
        singleLineBody = "Android requires one-time approval for this app — tap to install."
      }
      confirm != null && summary.newBuildsCount == 0 && downloadingRepos.isEmpty() && alert == null -> {
        val verb = if (confirm.isUpdate) "Update" else "Install"
        title =
          when {
            confirm.hasSignatureMismatch -> "Key Mismatch · ${confirm.displayLabel}"
            confirm.hasVersionDowngrade -> "Older Version · ${confirm.displayLabel}"
            else -> "Confirm $verb · ${confirm.displayLabel}"
          }
        val detailsParts =
          buildList {
            if (confirm.versionName.isNotBlank()) add("v${confirm.versionName}")
            if (confirm.fileSizeBytes > 0L) add(FormatUtils.formatBytes(confirm.fileSizeBytes))
            if (confirm.packageName.isNotBlank()) add(confirm.packageName)
          }
        singleLineBody =
          when {
            confirm.hasSignatureMismatch ->
              "Different signing key detected${if (confirm.packageName.isNotBlank()) " (${confirm.packageName})" else ""} — tap to uninstall old copy once & reinstall."
            confirm.hasVersionDowngrade ->
              "Installed app has a newer versionCode than this APK — tap for details."
            detailsParts.isNotEmpty() -> "${detailsParts.joinToString(" · ")} — Tap to open & install"
            else -> "Ready to ${verb.lowercase()} — Tap to open Archive Watcher"
          }
      }
      alert?.kind == TransientKind.SIG_MISMATCH -> {
        title = alert.title
        singleLineBody = alert.message
      }
      alert?.kind == TransientKind.TEST && summary.totalCount == 0 -> {
        title = alert.title
        singleLineBody = alert.message
      }
      alert?.kind == TransientKind.ERROR && summary.totalCount == 0 -> {
        title = alert.title
        singleLineBody = alert.message
      }
      summary.readyCount > 0 && effectiveNewBuilds > 0 -> {
        title =
          "${summary.readyCount} new build${if (summary.readyCount == 1) "" else "s"} ready · $effectiveNewBuilds compiling"
        singleLineBody = breakdown.ifBlank { alert?.message.orEmpty() }
      }
      downloadingRepos.isNotEmpty() -> {
        val dl = downloadingRepos.first()
        val pct = dl.progressPercent.coerceIn(1, 99)
        title =
          if (summary.totalCount > 1) {
            "Downloading ${dl.repoSlug} ($pct%) · ${summary.totalCount} active"
          } else {
            "Downloading ${dl.repoSlug} · $pct%"
          }
        singleLineBody = breakdown.ifBlank { dl.detailText }
      }
      hasActiveWork -> {
        val countSuffix = if (effectiveNewBuilds > 1) " ($effectiveNewBuilds active)" else ""
        title = "Build Started · Compiling $activeBuildingLabel$countSuffix"
        val ts =
          activeBuild?.startedAtMs?.takeIf { it > 0L }?.let(FormatUtils::formatInstallTimestamp).orEmpty()
        val baseDetail =
          when {
            alertIsBuilding && alert != null && alert.message.isNotBlank() -> alert.message
            activeBuild != null && activeBuild.detail.isNotBlank() -> activeBuild.detail
            breakdown.isNotBlank() -> breakdown
            else -> "Compiling APK in the background"
          }
        singleLineBody =
          listOfNotNull(
            baseDetail.takeIf { it.isNotBlank() },
            breakdown.takeIf { it.isNotBlank() && it != baseDetail },
            ts.takeIf { it.isNotBlank() && !baseDetail.contains(ts) },
          ).joinToString(" · ")
      }
      alert != null && alert.kind in setOf(TransientKind.BUILD_COMPLETE, TransientKind.READY_TO_INSTALL, TransientKind.EXPORT_BUILT) && summary.readyCount <= 1 -> {
        title = alert.title
        singleLineBody = alert.message
      }
      alert?.kind == TransientKind.INSTALLED && summary.totalCount == 0 -> {
        title = alert.title
        singleLineBody = alert.message
      }
      summary.readyCount > 0 -> {
        title =
          when {
            summary.installsCount == 1 && summary.downloadsCount == 0 ->
              "Ready to install · ${summary.headline.ifBlank { "Archive Watcher" }}"
            summary.downloadsCount == 1 && summary.installsCount == 0 ->
              "New build ready · ${summary.headline.ifBlank { "Archive Watcher" }}"
            else -> "${summary.readyCount} new builds ready"
          }
        singleLineBody =
          if (breakdown.isNotBlank()) "$breakdown · Tap to open & install"
          else "Tap to open Archive Watcher and install"
      }
      else -> {
        title = alert?.title ?: "Archive Watcher"
        singleLineBody = alert?.message ?: idleText.ifBlank { "Watching builds" }
      }
    }

    val expandedText =
      if (detailLines.size > 1) detailLines.joinToString("\n")
      else singleLineBody

    val badgeNumber =
      (summary.totalCount +
        (if (alertIsBuilding && summary.newBuildsCount == 0) 1 else 0) +
        (if (confirm != null && summary.installsCount == 0) 1 else 0) +
        (if (sysInstall != null) 1 else 0)
        ).coerceAtLeast(if (alert != null || confirm != null || sysInstall != null) 1 else 0)

    val smallIcon =
      when {
        alert?.kind == TransientKind.ERROR || alert?.kind == TransientKind.SIG_MISMATCH || confirm?.hasSignatureMismatch == true ->
          android.R.drawable.stat_notify_error
        hasActiveWork -> android.R.drawable.stat_sys_download
        else -> android.R.drawable.stat_sys_download_done
      }

    val ongoing = forceOngoing || isMonitorMode || hasActiveWork
    val contentIntent =
      resolveUnifiedContentIntent(
        context = context,
        sysInstall = sysInstall,
        confirm = confirm,
        alert = alert,
        activeBuild = activeBuild,
      )

    val extras = Bundle().apply {
      if (hasActiveWork || activeBuild != null || alertIsBuilding) {
        putBoolean(EXTRA_IS_BUILDING_NOTIF, true)
      }
      if (sysInstall != null) {
        putBoolean(EXTRA_IS_PENDING_SYS_INSTALL, true)
      }
    }

    val builder =
      NotificationCompat.Builder(context, CHANNEL_BUILDS)
        .setSmallIcon(smallIcon)
        .setContentTitle(title)
        .setContentText(singleLineBody)
        .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
        .setPriority(
          if (alert?.kind == TransientKind.INSTALLED && summary.totalCount == 0 && !hasActiveWork) {
            NotificationCompat.PRIORITY_DEFAULT
          } else {
            NotificationCompat.PRIORITY_HIGH
          },
        )
        .setNumber(badgeNumber)
        .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
        .setOngoing(ongoing)
        .setAutoCancel(!ongoing)
        .setOnlyAlertOnce(true)
        .setContentIntent(contentIntent)
        .addExtras(extras)

    when {
      downloadingRepos.isNotEmpty() -> {
        val avgPct =
          downloadingRepos.map { it.progressPercent.coerceIn(1, 99) }.average().toInt().coerceIn(1, 99)
        builder.setProgress(100, avgPct, false)
      }
      activeBuild != null && activeBuild.progressPercent in 1..99 -> {
        builder.setProgress(100, activeBuild.progressPercent, false)
      }
      hasActiveWork -> {
        builder.setProgress(0, 0, true)
      }
      else -> {
        builder.setProgress(0, 0, false)
      }
    }

    val eventWhen =
      activeBuild?.startedAtMs?.takeIf { it > 0L }
        ?: alert?.timestampMs?.takeIf { it > 0L }
        ?: 0L
    if (eventWhen > 0L) {
      builder.setWhen(eventWhen).setShowWhen(true)
    }

    attachUnifiedActions(
      context = context,
      builder = builder,
      isMonitorMode = isMonitorMode,
      sysInstall = sysInstall,
      confirm = confirm,
      alert = alert,
      activeBuild = activeBuild,
      stagedRepos = stagedRepos,
      readyRepos = readyRepos,
    )

    return builder.build()
  }

  private fun resolveUnifiedContentIntent(
    context: Context,
    sysInstall: PendingSystemInstallState?,
    confirm: PendingConfirmState?,
    alert: TransientAlertState?,
    activeBuild: ActiveBuildNotificationInfo?,
  ): PendingIntent {
    if (sysInstall != null) {
      val directIntent =
        Intent(sysInstall.confirmIntent).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      val reqCode =
        if (directIntent.component?.className == InstallTrampolineActivity::class.java.name) {
          UNIFIED_NOTIF_ID + 17
        } else {
          UNIFIED_NOTIF_ID + 11
        }
      return PendingIntent.getActivity(
        context,
        reqCode,
        directIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
    if (confirm != null) {
      val popupIntent =
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          if (confirm.hasSignatureMismatch) {
            putExtra(EXTRA_INSTALL_APK_PATH, confirm.apkFile.absolutePath)
            putExtra(EXTRA_REPO_SLUG, confirm.displayLabel)
            putExtra(EXTRA_SKIP_CONFIRM_ONCE, true)
          } else {
            putExtra(EXTRA_CONFIRM_INSTALL_APK_PATH, confirm.apkFile.absolutePath)
            putExtra(EXTRA_CONFIRM_DISPLAY_LABEL, confirm.displayLabel)
          }
          putExtra(EXTRA_CANCEL_NOTIF_ID, UNIFIED_NOTIF_ID)
        }
      return PendingIntent.getActivity(
        context,
        UNIFIED_NOTIF_ID + 12,
        popupIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
    if (alert?.kind == TransientKind.SIG_MISMATCH && alert.apkFile != null) {
      val mismatchIntent =
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(EXTRA_INSTALL_APK_PATH, alert.apkFile.absolutePath)
          putExtra(EXTRA_REPO_SLUG, alert.repoLabel)
          putExtra(EXTRA_SKIP_CONFIRM_ONCE, true)
          putExtra(EXTRA_CANCEL_NOTIF_ID, UNIFIED_NOTIF_ID)
        }
      return PendingIntent.getActivity(
        context,
        UNIFIED_NOTIF_ID + 13,
        mismatchIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
    if (alert?.kind == TransientKind.READY_TO_INSTALL && alert.stagedApkPath.isNotBlank()) {
      return if (WidgetSyncEngine.loadConfig(context).confirmBeforeInstall) {
        val confirmPopupIntent =
          Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CONFIRM_INSTALL_APK_PATH, alert.stagedApkPath)
            putExtra(EXTRA_CONFIRM_DISPLAY_LABEL, alert.repoLabel)
            putExtra(EXTRA_CANCEL_NOTIF_ID, UNIFIED_NOTIF_ID)
          }
        PendingIntent.getActivity(
          context,
          UNIFIED_NOTIF_ID + 14,
          confirmPopupIntent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      } else {
        installPendingIntent(
          context = context,
          reqCode = UNIFIED_NOTIF_ID + 15,
          repoSlug = alert.repoLabel,
          apkPath = alert.stagedApkPath,
          folderPath = alert.stagedFolderPath,
        )
      }
    }
    if (alert?.kind == TransientKind.BUILD_STARTED || activeBuild != null) {
      val label = alert?.repoLabel?.takeIf { it.isNotBlank() } ?: activeBuild?.label.orEmpty()
      val openActivityIntent =
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(EXTRA_OPEN_BUILD_ACTIVITY, true)
          if (label.isNotBlank()) putExtra(EXTRA_ACTIVITY_REPO, label)
        }
      return PendingIntent.getActivity(
        context,
        UNIFIED_NOTIF_ID + 16,
        openActivityIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
    return PendingIntent.getActivity(
      context,
      UNIFIED_NOTIF_ID,
      Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      },
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
  }

  private fun attachUnifiedActions(
    context: Context,
    builder: NotificationCompat.Builder,
    isMonitorMode: Boolean,
    sysInstall: PendingSystemInstallState?,
    confirm: PendingConfirmState?,
    alert: TransientAlertState?,
    activeBuild: ActiveBuildNotificationInfo?,
    stagedRepos: List<RepoWidgetItem>,
    readyRepos: List<RepoWidgetItem>,
  ) {
    if (sysInstall != null) {
      val installPi =
        resolveUnifiedContentIntent(
          context = context,
          sysInstall = sysInstall,
          confirm = null,
          alert = null,
          activeBuild = null,
        )
      builder.addAction(0, "Install", installPi)
      return
    }

    if (confirm != null) {
      if (confirm.hasSignatureMismatch) {
        val popupIntent =
          Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_INSTALL_APK_PATH, confirm.apkFile.absolutePath)
            putExtra(EXTRA_REPO_SLUG, confirm.displayLabel)
            putExtra(EXTRA_SKIP_CONFIRM_ONCE, true)
            putExtra(EXTRA_CANCEL_NOTIF_ID, UNIFIED_NOTIF_ID)
          }
        val popupPi =
          PendingIntent.getActivity(
            context,
            UNIFIED_NOTIF_ID + 23,
            popupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        builder.addAction(0, "Review Key", popupPi)
      }
      val cancelPi =
        PendingIntent.getBroadcast(
          context,
          UNIFIED_NOTIF_ID + 24,
          Intent(context, ApkInstallConfirmReceiver::class.java).apply {
            action = ApkInstallConfirmReceiver.ACTION_DISMISS_CONFIRM
            putExtra(ApkInstallConfirmReceiver.EXTRA_NOTIF_ID, UNIFIED_NOTIF_ID)
          },
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "Cancel", cancelPi)
      return
    }

    if (alert?.kind == TransientKind.SIG_MISMATCH && alert.apkFile != null) {
      val openPi =
        PendingIntent.getActivity(
          context,
          UNIFIED_NOTIF_ID + 25,
          Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_INSTALL_APK_PATH, alert.apkFile.absolutePath)
            putExtra(EXTRA_REPO_SLUG, alert.repoLabel)
            putExtra(EXTRA_SKIP_CONFIRM_ONCE, true)
            putExtra(EXTRA_CANCEL_NOTIF_ID, UNIFIED_NOTIF_ID)
          },
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      builder.addAction(0, "Fix Key", openPi)
      return
    }

    if (alert?.kind == TransientKind.EXPORT_BUILT) {
      if (isMonitorMode) addStopAction(context, builder)
      return
    }

    if (alert?.kind == TransientKind.BUILD_COMPLETE || alert?.kind == TransientKind.READY_TO_INSTALL) {
      if (alert.htmlUrl.isNotBlank()) {
        builder.addAction(
          0,
          "View Run",
          PendingIntent.getActivity(
            context,
            UNIFIED_NOTIF_ID + 33,
            Intent(Intent.ACTION_VIEW, Uri.parse(alert.htmlUrl)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          ),
        )
      }
      if (isMonitorMode) addStopAction(context, builder)
      return
    }

    if (activeBuild != null) {
      if (activeBuild.htmlUrl.isNotBlank()) {
        builder.addAction(
          0,
          "View Run",
          PendingIntent.getActivity(
            context,
            UNIFIED_NOTIF_ID + 34,
            Intent(Intent.ACTION_VIEW, Uri.parse(activeBuild.htmlUrl)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          ),
        )
      }
      if (isMonitorMode) addStopAction(context, builder)
      return
    }

    if (isMonitorMode) {
      addMonitorActions(context, builder, skipSyncIfActionPresent = false)
    }
  }

  private fun addMonitorActions(
    context: Context,
    builder: NotificationCompat.Builder,
    skipSyncIfActionPresent: Boolean = false,
  ) {
    if (!skipSyncIfActionPresent) {
      val syncNowPi =
        servicePendingIntent(
          context,
          11,
          Intent(context, WidgetSyncService::class.java).apply {
            action = WidgetSyncService.ACTION_REFRESH
          },
        )
      builder.addAction(0, "Sync Now", syncNowPi)
    }
    addStopAction(context, builder)
  }

  private fun addStopAction(context: Context, builder: NotificationCompat.Builder) {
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

  private fun installPendingIntent(
    context: Context,
    reqCode: Int,
    repoSlug: String,
    apkPath: String,
    folderPath: String,
    cancelNotifId: Int = -1,
  ): PendingIntent {
    val installIntent =
      Intent(context, InstallTrampolineActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        putExtra(EXTRA_REPO_SLUG, repoSlug)
        if (apkPath.isNotBlank()) putExtra(EXTRA_INSTALL_APK_PATH, apkPath)
        if (folderPath.isNotBlank()) putExtra(EXTRA_STAGED_FOLDER_PATH, folderPath)
        if (cancelNotifId > 0) putExtra(EXTRA_CANCEL_NOTIF_ID, cancelNotifId)
      }
    return PendingIntent.getActivity(
      context,
      reqCode,
      installIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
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
    val appCtx = context.applicationContext
    val cleanLabel = titleLabel.trim().ifBlank { "Archive Watcher" }
    val baseDetail =
      when {
        detail.isNotBlank() -> detail
        runNumber > 0 -> "Run #$runNumber building now"
        else -> "Compiling APK in the background"
      }
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.BUILD_STARTED,
          repoLabel = cleanLabel,
          title = "Build Started · Compiling $cleanLabel",
          message = baseDetail,
          htmlUrl = htmlUrl,
          runNumber = runNumber,
          progressPercent = progressPercent,
          timestampMs = startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showBuildSuccessfulNotification(context: Context, item: RepoWidgetItem) {
    if (isAppInForeground() || !hasPermission(context)) return
    val appCtx = context.applicationContext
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
    val cfg = WidgetSyncEngine.loadConfig(appCtx)
    val autoInstalling = cfg.autoDownloadEnabled && cfg.autoInstallEnabled && !cfg.confirmBeforeInstall
    val contentText =
      if (autoInstalling) "$runLabel built$prevNote — installing automatically"
      else "$runLabel passed$prevNote — tap to open Archive Watcher"
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.BUILD_COMPLETE,
          repoLabel = item.repoSlug,
          title = "Build Complete · ${item.repoSlug}",
          message = contentText,
          stagedApkPath = item.stagedApkPath,
          stagedFolderPath = item.stagedFolderPath,
          downloadUrl = item.downloadUrl,
          htmlUrl = item.htmlUrl,
          runNumber = item.runNumber,
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showReadyToInstallNotification(context: Context, item: RepoWidgetItem) {
    if (isAppInForeground() || !hasPermission(context) || item.stagedApkPath.isBlank()) return
    val appCtx = context.applicationContext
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
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.READY_TO_INSTALL,
          repoLabel = item.repoSlug,
          title = "Build Complete · ${item.repoSlug}",
          message = "$runLabel ready$prevNote — tap to open Archive Watcher",
          stagedApkPath = item.stagedApkPath,
          stagedFolderPath = item.stagedFolderPath,
          downloadUrl = item.downloadUrl,
          htmlUrl = item.htmlUrl,
          runNumber = item.runNumber,
        )
    }
    refreshUnifiedNotification(appCtx)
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
    val appCtx = context.applicationContext
    val cleanLabel = displayLabel.ifBlank { apkFile.nameWithoutExtension.ifBlank { apkFile.name } }
    synchronized(stateLock) {
      if (pendingSystemInstallState?.webInstallOnly == true) return
      pendingConfirmState =
        PendingConfirmState(
          apkFile = apkFile,
          displayLabel = cleanLabel,
          isUpdate = isUpdate,
          packageName = packageName,
          versionName = versionName,
          fileSizeBytes = fileSizeBytes,
          hasSignatureMismatch = hasSignatureMismatch,
          hasVersionDowngrade = hasVersionDowngrade,
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showSignatureMismatchNotification(
    context: Context,
    apkFile: File,
    displayLabel: String,
    packageName: String,
    message: String,
  ) {
    if (isAppInForeground() || !hasPermission(context) || !apkFile.exists()) return
    val appCtx = context.applicationContext
    val cleanLabel = displayLabel.ifBlank { packageName.ifBlank { apkFile.name } }
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.SIG_MISMATCH,
          repoLabel = cleanLabel,
          title = "Key Mismatch · $cleanLabel",
          message = message,
          apkFile = apkFile,
          stagedApkPath = apkFile.absolutePath,
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showInstallErrorNotification(
    context: Context,
    title: String,
    message: String,
    uniqueKey: String = title,
  ) {
    if (isAppInForeground() || !hasPermission(context)) return
    val appCtx = context.applicationContext
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.ERROR,
          repoLabel = uniqueKey.ifBlank { title },
          title = title,
          message = message,
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showExportBuiltNotification(
    context: Context,
    apkFile: File,
    displayLabel: String,
    versionName: String = "",
    autoInstalling: Boolean = true,
  ) {
    if (isAppInForeground() || !hasPermission(context) || !apkFile.exists()) return
    val appCtx = context.applicationContext
    val cleanLabel = displayLabel.ifBlank { apkFile.nameWithoutExtension.ifBlank { apkFile.name } }
    val verPart = if (versionName.isNotBlank()) " v$versionName" else ""
    val bodyText =
      if (autoInstalling) "Built$verPart — installing automatically"
      else "Built$verPart — tap to open"
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.EXPORT_BUILT,
          repoLabel = cleanLabel,
          title = "Build Complete · $cleanLabel",
          message = bodyText,
          apkFile = apkFile,
          stagedApkPath = apkFile.absolutePath,
          autoInstalling = autoInstalling,
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showWebInstallNotification(
    context: Context,
    repoLabel: String,
    apkPath: String,
    confirmIntent: Intent,
  ) {
    showPendingSystemInstallNotification(
      context = context,
      repoLabel = repoLabel,
      apkPath = apkPath,
      confirmIntent = confirmIntent,
      webInstallOnly = true,
    )
  }

  fun showPendingSystemInstallNotification(
    context: Context,
    repoLabel: String,
    apkPath: String,
    confirmIntent: Intent,
    webInstallOnly: Boolean = false,
  ) {
    if (!hasPermission(context)) return
    val appCtx = context.applicationContext
    val cleanLabel = repoLabel.ifBlank { File(apkPath).nameWithoutExtension.ifBlank { "App" } }
    synchronized(stateLock) {
      val cur = pendingSystemInstallState
      val keepWebOnly =
        webInstallOnly ||
          (cur?.webInstallOnly == true &&
            (cur.repoLabel.equals(cleanLabel, ignoreCase = true) ||
              (apkPath.isNotBlank() && cur.apkPath == apkPath)))
      pendingConfirmState = null
      transientAlertState = null
      pendingSystemInstallState =
        PendingSystemInstallState(
          repoLabel = cleanLabel,
          apkPath = apkPath,
          confirmIntent = confirmIntent,
          webInstallOnly = keepWebOnly,
        )
    }
    refreshUnifiedNotification(appCtx)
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
    isUpdate: Boolean = true,
    versionName: String = "",
  ) {
    val appCtx = context.applicationContext
    if (!hasPermission(appCtx) || !WidgetSyncEngine.loadConfig(appCtx).notificationsEnabled) return

    val cleanPkg = packageName.trim()
    val cleanLabel = repoSlug.ifBlank { cleanPkg.ifBlank { "App" } }
    val launchIntent =
      cleanPkg.takeIf { it.isNotBlank() }?.let { pkg ->
        runCatching { appCtx.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
      }

    if (launchIntent != null && !(isAppInForeground() && cleanPkg == appCtx.packageName)) {
      val now = System.currentTimeMillis()
      val dedupeKey = "${cleanPkg.lowercase()}:$installedAtMs"
      val prevAt = recentOpenAppNotifAtMs[dedupeKey]
      if (prevAt == null || (now - prevAt) >= 10_000L) {
        if (recentOpenAppNotifAtMs.size > 32) {
          recentOpenAppNotifAtMs.entries.removeIf { (_, ts) -> now - ts > 60_000L }
        }
        recentOpenAppNotifAtMs[dedupeKey] = now
        val openIntent =
          Intent(launchIntent).apply {
            addFlags(
              Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
            )
          }
        val notifId = openAppNotifId(cleanPkg)
        val openAppPi =
          PendingIntent.getActivity(
            appCtx,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        val appDisplayName =
          runCatching {
            val ai = appCtx.packageManager.getApplicationInfo(cleanPkg, 0)
            appCtx.packageManager.getApplicationLabel(ai).toString()
          }.getOrNull()?.takeIf { it.isNotBlank() } ?: cleanLabel
        val statusWord = if (isUpdate) "Updated" else "Installed"
        val resolvedVersion =
          versionName.trim().ifBlank {
            runCatching {
              com.example.engine.ApkPackageInstaller.getInstalledAppInfo(appCtx, cleanPkg)?.versionName.orEmpty()
            }.getOrDefault("")
          }
        val body =
          listOfNotNull(
            resolvedVersion.takeIf { it.isNotBlank() }?.let { "v$it" },
            "Ready to open",
          ).joinToString(" · ")
        val openNotif =
          NotificationCompat.Builder(appCtx, CHANNEL_BUILDS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("$appDisplayName $statusWord")
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(openAppPi)
            .addAction(0, "Open App", openAppPi)
            .setWhen(installedAtMs.takeIf { it > 0L } ?: now)
            .setShowWhen(true)
            .build()
        val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(notifId, openNotif)
      }
    }

    if (isAppInForeground()) return
    val ts = FormatUtils.formatInstallTimestamp(installedAtMs)
    val bodyText =
      if (ts.isNotBlank()) "$packageName finished installing · $ts"
      else "$packageName finished installing on this device."
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.INSTALLED,
          repoLabel = cleanLabel,
          title = "Installed · $cleanLabel",
          message = bodyText,
          timestampMs = installedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }
    refreshUnifiedNotification(appCtx)
  }

  fun showTestNotification(context: Context) {
    if (!hasPermission(context)) return
    val appCtx = context.applicationContext
    synchronized(stateLock) {
      transientAlertState =
        TransientAlertState(
          kind = TransientKind.TEST,
          repoLabel = "Archive Watcher",
          title = "GitHub Assistant Alerts Active",
          message = "You'll receive Build Started, Build Complete, and Installed alerts here.",
        )
    }
    refreshUnifiedNotification(appCtx)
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
