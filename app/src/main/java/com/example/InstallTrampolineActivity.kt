package com.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.example.engine.ApkPackageInstaller
import com.example.engine.InstallLaunchResult
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Trampoline activity in an isolated translucent task that launches the Android
 * system package installer directly over the home screen without opening
 * Archive Watcher's main UI, and reconciles widget state when the installer closes.
 */
class InstallTrampolineActivity : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState != null) {
      finishAndRemoveTaskCompat()
      return
    }

    val repoSlug = intent.getStringExtra(WidgetNotificationHelper.EXTRA_REPO_SLUG).orEmpty()
    val apkPath = intent.getStringExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH).orEmpty()
    val cancelNotifId = intent.getIntExtra(WidgetNotificationHelper.EXTRA_CANCEL_NOTIF_ID, -1)
    if (cancelNotifId > 0) {
      val mgr = getSystemService(NOTIFICATION_SERVICE) as? android.app.NotificationManager
      mgr?.cancel(cancelNotifId)
    }
    if (apkPath.isBlank() && repoSlug.isBlank()) {
      finishAndRemoveTaskCompat()
      return
    }

    if (repoSlug.isNotBlank()) {
      WidgetNotificationHelper.cancelRepoNotification(this, repoSlug)
    }

    if (!ApkPackageInstaller.canInstallPackages(this)) {
      WidgetNotificationHelper.showDeduplicatedToast(
        context = this,
        dedupeKey = "perm_install_unknown",
        message = "Enable 'Install unknown apps' permission to install",
        cooldownMs = 15_000L,
        suppressInForeground = false,
        duration = Toast.LENGTH_LONG,
      )
      ApkPackageInstaller.openUnknownSourcesSettings(this)
      finishAndRemoveTaskCompat()
      return
    }

    val appCtx = applicationContext
    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    CoroutineScope(Dispatchers.IO).launch {
      var apkFile = apkPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.isFile }
      var resolvedRepo = repoSlug

      if (apkFile == null && repoSlug.isNotBlank()) {
        val snap = WidgetSyncEngine.loadSnapshot(appCtx)
        val existing = snap.repos.firstOrNull { it.repoSlug.equals(repoSlug, ignoreCase = true) }
        apkFile =
          existing?.stagedApkPath?.takeIf { it.isNotBlank() }?.let(::File)
            ?.takeIf { it.exists() && it.isFile }
        if (apkFile == null) {
          WidgetNotificationHelper.showDeduplicatedToast(
            context = appCtx,
            dedupeKey = "trampoline_dl:$repoSlug",
            message = "Downloading $repoSlug APK…",
            cooldownMs = 15_000L,
            suppressInForeground = false,
            duration = Toast.LENGTH_SHORT,
          )
          val downloaded =
            WidgetSyncEngine.downloadAndExtractRepo(
              context = appCtx,
              repoSlug = repoSlug,
              triggerAutoInstall = false,
              forceInstall = true,
            )
          apkFile =
            downloaded?.stagedApkPath?.takeIf { it.isNotBlank() }?.let(::File)
              ?.takeIf { it.exists() && it.isFile }
          if (downloaded != null) {
            resolvedRepo = downloaded.repoSlug
          }
        }
      }

      val targetApk = apkFile
      if (targetApk == null || !targetApk.exists() || !targetApk.isFile) {
        WidgetNotificationHelper.showDeduplicatedToast(
          context = appCtx,
          dedupeKey = "trampoline_not_ready:$resolvedRepo",
          message = "APK not ready yet for ${resolvedRepo.ifBlank { "repo" }}",
          cooldownMs = 15_000L,
          suppressInForeground = false,
          duration = Toast.LENGTH_SHORT,
        )
        mainHandler.post {
          finishAndRemoveTaskCompat()
        }
        return@launch
      }

      val timeoutRunnable = Runnable { finishAndRemoveTaskCompat() }
      mainHandler.post {
        ApkPackageInstaller.setActiveHost(this@InstallTrampolineActivity) {
          mainHandler.removeCallbacks(timeoutRunnable)
          finishAndRemoveTaskCompat()
        }
        mainHandler.postDelayed(timeoutRunnable, 6_000L)
      }
      WidgetSyncEngine.recordPendingInstall(appCtx, targetApk)
      val result = ApkPackageInstaller.launchPackageInstaller(this@InstallTrampolineActivity, targetApk, repoLabel = resolvedRepo)
      mainHandler.post {
        when (result) {
          InstallLaunchResult.Launched -> Unit
          InstallLaunchResult.PermissionRequired -> {
            mainHandler.removeCallbacks(timeoutRunnable)
            WidgetSyncEngine.clearPendingInstall(appCtx)
            WidgetNotificationHelper.showDeduplicatedToast(
              context = appCtx,
              dedupeKey = "perm_install_unknown",
              message = "Enable 'Install unknown apps' permission to install",
              cooldownMs = 15_000L,
              suppressInForeground = false,
              duration = Toast.LENGTH_LONG,
            )
            ApkPackageInstaller.openUnknownSourcesSettings(appCtx)
            finishAndRemoveTaskCompat()
          }
          is InstallLaunchResult.SignatureMismatch -> {
            mainHandler.removeCallbacks(timeoutRunnable)
            WidgetSyncEngine.clearPendingInstall(appCtx)
            WidgetNotificationHelper.showDeduplicatedToast(
              context = appCtx,
              dedupeKey = "trampoline_sig:${result.packageName}",
              message = result.message,
              cooldownMs = 20_000L,
              suppressInForeground = false,
              duration = Toast.LENGTH_LONG,
            )
            WidgetNotificationHelper.showSignatureMismatchNotification(
              context = appCtx,
              apkFile = targetApk,
              displayLabel = resolvedRepo.ifBlank { result.repoLabel },
              packageName = result.packageName,
              message = result.message,
            )
            runCatching {
              startActivity(
                Intent(appCtx, MainActivity::class.java).apply {
                  addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                  putExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH, targetApk.absolutePath)
                  putExtra(WidgetNotificationHelper.EXTRA_REPO_SLUG, resolvedRepo.ifBlank { result.repoLabel })
                  putExtra(WidgetNotificationHelper.EXTRA_SKIP_CONFIRM_ONCE, true)
                },
              )
            }
            finishAndRemoveTaskCompat()
          }
          is InstallLaunchResult.Error -> {
            mainHandler.removeCallbacks(timeoutRunnable)
            WidgetSyncEngine.clearPendingInstall(appCtx)
            WidgetNotificationHelper.showInstallErrorNotification(
              context = appCtx,
              title = "Install Failed · ${resolvedRepo.ifBlank { targetApk.name }}",
              message = result.message,
              uniqueKey = targetApk.absolutePath,
            )
            WidgetNotificationHelper.showDeduplicatedToast(
              context = appCtx,
              dedupeKey = "trampoline_err:${resolvedRepo.ifBlank { targetApk.name }}",
              message = result.message,
              cooldownMs = 20_000L,
              suppressInForeground = false,
              duration = Toast.LENGTH_LONG,
            )
            finishAndRemoveTaskCompat()
          }
        }
      }
    }
  }

  override fun onDestroy() {
    ApkPackageInstaller.clearActiveHost(this)
    super.onDestroy()
  }

  private fun finishAndRemoveTaskCompat() {
    ApkPackageInstaller.clearActiveHost(this)
    if (!isFinishing && !isDestroyed) {
      runCatching { finishAndRemoveTask() }.onFailure { finish() }
    }
  }
}
