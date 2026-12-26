package com.example.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives commit results from [PackageInstaller.Session] so APK updates happen
 * in-place with explicit user confirmation when needed and accurate status feedback.
 */
class ApkInstallResultReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    val appCtx = context.applicationContext
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    val statusMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
    val targetPkg =
      intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
        .ifBlank { intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty() }
    val apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
    val repoLabel = intent.getStringExtra(EXTRA_REPO_LABEL).orEmpty().ifBlank { targetPkg.ifBlank { "App" } }

    when (status) {
      PackageInstaller.STATUS_PENDING_USER_ACTION -> {
        val confirmIntent =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
          } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
          }
        if (confirmIntent != null) {
          val canLaunchUi =
            com.example.widget.WidgetNotificationHelper.isAppInForeground() ||
              ApkPackageInstaller.hasActiveHost()
          if (canLaunchUi) {
            ApkPackageInstaller.dispatchUserActionIntent(appCtx, confirmIntent).onFailure { err ->
              ApkPackageInstaller.onSessionFinished(apkPath)
              WidgetSyncEngine.clearPendingInstall(appCtx, targetPackageName = targetPkg)
              WidgetSyncEngine.clearAutoInstallAttemptForPath(apkPath)
              com.example.widget.WidgetNotificationHelper.cancelPendingSystemInstallNotification(appCtx, repoLabel)
              WidgetSyncEngine.notifyInstallFailure(
                repoLabel,
                err.message ?: "Could not open Android update prompt",
              )
            }
          } else {
            com.example.widget.WidgetNotificationHelper.showPendingSystemInstallNotification(
              context = appCtx,
              repoLabel = repoLabel,
              apkPath = apkPath,
              confirmIntent = confirmIntent,
            )
          }
        } else {
          ApkPackageInstaller.onSessionFinished(apkPath)
          WidgetSyncEngine.clearPendingInstall(appCtx, targetPackageName = targetPkg)
          WidgetSyncEngine.clearAutoInstallAttemptForPath(apkPath)
          WidgetSyncEngine.notifyInstallFailure(
            repoLabel,
            "Could not open Android installer prompt for $repoLabel.",
          )
        }
      }

      PackageInstaller.STATUS_SUCCESS -> {
        ApkPackageInstaller.onSessionFinished(apkPath)
        com.example.widget.WidgetNotificationHelper.cancelPendingSystemInstallNotification(appCtx, repoLabel)
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
          try {
            val confirmed =
              WidgetSyncEngine.verifyPendingInstall(
                context = appCtx,
                targetPackageName = targetPkg,
              )
            if (confirmed == null && targetPkg.isNotBlank()) {
              WidgetSyncEngine.markPackageInstalled(appCtx, targetPkg)
              WidgetSyncEngine.notifyInstalledFallback(appCtx, targetPkg, repoLabel)
            } else {
              WidgetSyncEngine.reconcileWithDevicePackages(appCtx)
            }
            val toastText =
              if (confirmed != null) {
                val runPart = if (confirmed.runNumber > 0) " #${confirmed.runNumber}" else ""
                val verb = if (confirmed.isUpdate) "Updated" else "Installed"
                "$verb ${confirmed.repoSlug}$runPart successfully"
              } else {
                "Updated $repoLabel successfully"
              }
            WidgetNotificationHelper.showDeduplicatedToast(
              context = appCtx,
              dedupeKey = "install_success:${targetPkg.ifBlank { repoLabel }}",
              message = toastText,
              cooldownMs = 25_000L,
              suppressInForeground = true,
              duration = Toast.LENGTH_SHORT,
            )
          } finally {
            pendingResult.finish()
          }
        }
      }

      PackageInstaller.STATUS_FAILURE_ABORTED -> {
        ApkPackageInstaller.onSessionFinished(apkPath)
        com.example.widget.WidgetNotificationHelper.cancelPendingSystemInstallNotification(appCtx, repoLabel)
        WidgetSyncEngine.clearPendingInstall(appCtx, targetPackageName = targetPkg)
        WidgetSyncEngine.clearAutoInstallAttemptForPath(apkPath)
        WidgetSyncEngine.notifyInstallFailure(repoLabel, "Install cancelled for $repoLabel.")
      }

      else -> {
        ApkPackageInstaller.onSessionFinished(apkPath)
        com.example.widget.WidgetNotificationHelper.cancelPendingSystemInstallNotification(appCtx, repoLabel)
        WidgetSyncEngine.clearPendingInstall(appCtx, targetPackageName = targetPkg)
        val apkFile = apkPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() }
        val compat = apkFile?.let { ApkPackageInstaller.checkInstallCompatibility(appCtx, it) }
        val isSigConflict =
          compat is InstallCompatibility.SignatureMismatch ||
            status == PackageInstaller.STATUS_FAILURE_CONFLICT ||
            statusMsg.contains("UPDATE_INCOMPATIBLE", ignoreCase = true) ||
            statusMsg.contains("SIGNATURES", ignoreCase = true)
        if (!isSigConflict) {
          WidgetSyncEngine.clearAutoInstallAttemptForPath(apkPath)
        }
        val friendly =
          when {
            compat is InstallCompatibility.SignatureMismatch -> compat.message
            compat is InstallCompatibility.VersionDowngrade -> compat.message
            isSigConflict ->
              "Cannot overwrite $repoLabel because the installed app uses a different signing key. Uninstall once to switch keys so future updates overwrite in place."
            statusMsg.contains("VERSION_DOWNGRADE", ignoreCase = true) ->
              "Cannot overwrite $repoLabel with an older versionCode ($statusMsg)."
            status == PackageInstaller.STATUS_FAILURE_STORAGE ->
              "Not enough free storage to update $repoLabel."
            statusMsg.isNotBlank() ->
              "Update failed for $repoLabel: $statusMsg"
            else ->
              "Update failed for $repoLabel (code $status)."
          }
        val resolvedPkg =
          (compat as? InstallCompatibility.SignatureMismatch)?.packageName
            ?: targetPkg.ifBlank { apkFile?.let { ApkPackageInstaller.inspectApkPackage(appCtx, it)?.packageName }.orEmpty() }
        val stillInstalled =
          resolvedPkg.isNotBlank() && ApkPackageInstaller.getInstalledAppInfo(appCtx, resolvedPkg) != null
        if (isSigConflict && apkFile != null && stillInstalled) {
          WidgetSyncEngine.notifySignatureMismatch(
            repoSlug = repoLabel,
            packageName = resolvedPkg,
            apkPath = apkFile.absolutePath,
            installedCertPrefix = (compat as? InstallCompatibility.SignatureMismatch)?.installedCertPrefix.orEmpty(),
            apkCertPrefix = (compat as? InstallCompatibility.SignatureMismatch)?.apkCertPrefix.orEmpty(),
            message = friendly,
          )
          com.example.widget.WidgetNotificationHelper.showSignatureMismatchNotification(
            context = appCtx,
            apkFile = apkFile,
            displayLabel = repoLabel,
            packageName = resolvedPkg,
            message = friendly,
          )
        } else {
          WidgetSyncEngine.notifyInstallFailure(repoLabel, friendly)
          com.example.widget.WidgetNotificationHelper.showInstallErrorNotification(
            context = appCtx,
            title = "Install Failed · $repoLabel",
            message = friendly,
            uniqueKey = resolvedPkg.ifBlank { repoLabel },
          )
        }
        WidgetNotificationHelper.showDeduplicatedToast(
          context = appCtx,
          dedupeKey = "install_error:${resolvedPkg.ifBlank { repoLabel }}:${friendly.hashCode()}",
          message = friendly,
          cooldownMs = 25_000L,
          suppressInForeground = true,
          duration = Toast.LENGTH_SHORT,
        )
      }
    }
  }

  companion object {
    const val ACTION_INSTALL_RESULT = "com.example.action.APK_INSTALL_RESULT"
    const val EXTRA_APK_PATH = "extra_apk_path"
    const val EXTRA_REPO_LABEL = "extra_repo_label"
    const val EXTRA_TARGET_PACKAGE = "extra_target_package"
    const val EXTRA_SESSION_ID = "extra_session_id"
  }
}
