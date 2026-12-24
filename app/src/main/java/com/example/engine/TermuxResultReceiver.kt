package com.example.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.widget.AutoPipelineStatus
import com.example.widget.AutoPipelineWidgetEngine
import com.example.widget.WidgetNotificationHelper
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives direct execution results from Termux `RunCommandService` via
 * `com.termux.RUN_COMMAND_PENDING_INTENT` so background APK builds trigger
 * automatic staging/install dialogs or error alerts without relying on `am start`.
 */
class TermuxResultReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    val appCtx = context.applicationContext
    val jobId = intent.getStringExtra(EXTRA_JOB_ID).orEmpty()
    val projectName = intent.getStringExtra(EXTRA_PROJECT_NAME).orEmpty().ifBlank { "Export" }
    val outputDir = intent.getStringExtra(EXTRA_OUTPUT_DIR).orEmpty()

    val resultBundle = intent.getBundleExtra("result")
    val exitCode = resultBundle?.getInt("exitCode", -1) ?: -1
    val errCode = resultBundle?.getInt("err", 0) ?: 0
    val errMsg = resultBundle?.getString("errmsg").orEmpty().trim()
    val stderr = resultBundle?.getString("stderr").orEmpty().trim()

    val pendingResult = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
      try {
        if (errCode != 0 || exitCode != 0) {
          val liveStatus = outputDir.takeIf { it.isNotBlank() }?.let { TermuxApkBuilder.readLiveBuildStatus(it) }
          val reason =
            when {
              errMsg.isNotBlank() -> errMsg
              liveStatus?.state == "ERROR" && liveStatus.detail.isNotBlank() -> liveStatus.detail
              stderr.isNotBlank() -> stderr.lineSequence().lastOrNull { it.isNotBlank() }?.take(180).orEmpty()
              else ->
                outputDir.takeIf { it.isNotBlank() }
                  ?.let { TermuxApkBuilder.readLastBuildErrorLine(it) }
                  ?.takeIf { it.isNotBlank() }
                  ?: "Termux build exited with code $exitCode — check ArchiveWatcher_Built/last_build.log"
            }
          val needsSetup =
            reason.contains("allow-external-apps", ignoreCase = true) ||
              reason.contains("not installed", ignoreCase = true) ||
              reason.contains("SDK", ignoreCase = true) ||
              reason.contains("storage", ignoreCase = true) ||
              reason.contains("permission", ignoreCase = true)
          TermuxApkBuilder.markWatchFinished(outputDir)
          TermuxApkBuilder.updateJobStatus(appCtx, jobId, projectName, "Failed: $reason")
          TermuxApkBuilder.emitStatusEvent(
            TermuxStatusEvent.Failed(
              jobId = jobId,
              projectName = projectName,
              outputDir = outputDir,
              message = reason,
              needsSetup = needsSetup,
            ),
          )
          AutoPipelineWidgetEngine.saveAndUpdateWidget(
            appCtx,
            if (needsSetup) AutoPipelineStatus.SETUP else AutoPipelineStatus.READY,
            if (needsSetup) "Termux setup" else "Build failed",
          )
          WidgetNotificationHelper.showInstallErrorNotification(
            context = appCtx,
            title = "Build Failed · $projectName",
            message = reason,
            uniqueKey = "termux_build_$projectName",
          )
          return@launch
        }

        // exitCode == 0: scan immediately for newly built APK(s) and trigger install/confirm flow
        TermuxApkBuilder.markWatchFinished(outputDir)
        val scanResult = ExportFolderWatcher.scanExportFolder(appCtx, ignoreProcessed = false)
        if (scanResult.readyToInstall.isNotEmpty()) {
          val first = scanResult.readyToInstall.first()
          TermuxApkBuilder.updateJobStatus(
            appCtx,
            jobId,
            projectName,
            "APK ready — confirm to install (${first.zipName})",
          )
          AutoPipelineWidgetEngine.saveAndUpdateWidget(
            appCtx,
            AutoPipelineStatus.DONE,
            "${scanResult.readyToInstall.size} APK",
          )
          val inForeground = WidgetNotificationHelper.isAppInForeground()
          if (!inForeground) {
            scanResult.readyToInstall.forEach { candidate ->
              val info =
                ApkPackageInstaller.inspectInstallConfirmation(
                  context = appCtx,
                  apkFile = candidate.apkFile,
                  displayLabel = candidate.zipName,
                )
              val compat = ApkPackageInstaller.checkInstallCompatibility(appCtx, candidate.apkFile)
              WidgetNotificationHelper.showInstallConfirmationNotification(
                context = appCtx,
                apkFile = candidate.apkFile,
                displayLabel = info.displayLabel,
                isUpdate = info.isUpdate,
                packageName = info.packageName,
                versionName = info.newVersionName,
                fileSizeBytes = info.fileSizeBytes,
                hasSignatureMismatch = compat is InstallCompatibility.SignatureMismatch,
                hasVersionDowngrade = compat is InstallCompatibility.VersionDowngrade,
              )
            }
          }
          scanResult.readyToInstall.forEach { candidate ->
            TermuxApkBuilder.emitStatusEvent(
              TermuxStatusEvent.ApkReady(
                jobId = jobId,
                projectName = candidate.zipName,
                apkPath = candidate.apkFile.absolutePath,
                displayLabel = candidate.zipName,
              ),
            )
          }
        } else {
          val liveStatus = outputDir.takeIf { it.isNotBlank() }?.let { TermuxApkBuilder.readLiveBuildStatus(it) }
          val doneApk =
            liveStatus?.takeIf { it.state == "DONE" && it.detail.isNotBlank() }?.detail
              ?.let(::File)
              ?.takeIf { it.exists() && it.isFile }
          if (doneApk != null) {
            TermuxApkBuilder.updateJobStatus(appCtx, jobId, projectName, "APK ready — ${doneApk.name}")
            AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.DONE, "1 APK")
            TermuxApkBuilder.emitStatusEvent(
              TermuxStatusEvent.ApkReady(
                jobId = jobId,
                projectName = projectName,
                apkPath = doneApk.absolutePath,
                displayLabel = doneApk.name,
              ),
            )
          } else {
            TermuxApkBuilder.updateJobStatus(appCtx, jobId, projectName, "Finished — no new APK found")
            AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.READY)
          }
        }
      } finally {
        pendingResult?.finish()
      }
    }
  }

  companion object {
    const val ACTION_TERMUX_RESULT = "com.example.action.TERMUX_BUILD_RESULT"
    const val EXTRA_JOB_ID = "extra_termux_job_id"
    const val EXTRA_PROJECT_NAME = "extra_termux_project_name"
    const val EXTRA_OUTPUT_DIR = "extra_termux_output_dir"
  }
}
