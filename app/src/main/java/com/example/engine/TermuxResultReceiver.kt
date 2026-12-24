package com.example.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives direct execution results from Termux `RunCommandService` via
 * `com.termux.RUN_COMMAND_PENDING_INTENT` and forwards them to [ExportBuildPipeline]
 * for once-only APK staging, install prompt/notification handoff, and queue advancement.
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
          val liveStatus = outputDir.takeIf { it.isNotBlank() }?.let { TermuxApkBuilder.readLiveBuildStatus(it, jobId) }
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
              reason.contains("permission", ignoreCase = true) ||
              reason.contains("Java", ignoreCase = true) ||
              reason.contains("unzip", ignoreCase = true)
          ExportBuildPipeline.onTermuxBuildCompleted(
            context = appCtx,
            jobId = jobId,
            projectName = projectName,
            outputDir = outputDir,
            success = false,
            errorMessage = reason,
            needsSetup = needsSetup,
          )
          return@launch
        }

        ExportBuildPipeline.onTermuxBuildCompleted(
          context = appCtx,
          jobId = jobId,
          projectName = projectName,
          outputDir = outputDir,
          success = true,
        )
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
