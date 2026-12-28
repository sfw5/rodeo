package com.example.engine

import android.content.Context
import com.example.widget.AutoPipelineStatus
import com.example.widget.AutoPipelineWidgetEngine
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class QueuedTermuxBuild(
  val projectName: String,
  val zipName: String,
  val extractedSourceDir: String,
  val sharedInputPath: String,
  val sharedOutputDir: String,
  val variant: String = "debug",
  val minVersionCode: Long = 0L,
  val enqueuedAtMs: Long = System.currentTimeMillis(),
)

data class ActiveTermuxBuild(
  val jobId: String,
  val projectName: String,
  val zipName: String,
  val sharedInputPath: String,
  val outputDir: String,
  val startedAtMs: Long,
)

data class StagedExportApk(
  val displayLabel: String,
  val apkFile: File,
  val packageName: String,
  val versionName: String,
  val versionCode: Long,
  val isUpdate: Boolean,
)

data class ExportSweepSummary(
  val scanResult: ExportFolderScanResult = ExportFolderScanResult(),
  val enqueuedCount: Int = 0,
  val startedJob: TermuxBuildJob? = null,
  val readyApks: List<StagedExportApk> = emptyList(),
  val launchError: String? = null,
  val needsTermuxPermission: Boolean = false,
  val termuxNotInstalled: Boolean = false,
  val queuedRemaining: Int = 0,
)

/**
 * Unified, sequential export pipeline:
 * 1) Scans `/Download` and the configured SAF export folder for new `.zip` exports and built `.apk`s.
 * 2) Direct `.apk` archives are staged into internal storage and handed straight to the install prompt/notification.
 * 3) Android Gradle source `.zip` exports are enqueued into a persistent FIFO queue and built one at a time
 *    in Termux in the background (no overlapping Termux runs, no cancelled watchers).
 * 4) When Termux finishes a build, the output `.apk` is staged into app-internal storage, handed to the
 *    install confirmation flow (the only manual step), and the next queued `.zip` starts automatically.
 */
object ExportBuildPipeline {
  private const val PREFS_NAME = "export_build_pipeline_prefs"
  private const val KEY_QUEUE = "queued_termux_builds_json"
  private const val KEY_ACTIVE = "active_termux_build_json"
  private const val ACTIVE_STALE_TIMEOUT_MS = 16L * 60L * 1000L
  private const val FALLBACK_PIPELINE_COOLDOWN_MS = 20_000L

  private val pipelineMutex = Mutex()
  private val handledJobIds = LinkedHashSet<String>()
  @Volatile private var lastFallbackPipelineAtMs: Long = 0L

  fun loadQueue(context: Context): List<QueuedTermuxBuild> {
    val raw =
      context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getString(KEY_QUEUE, "[]")
        ?: "[]"
    return runCatching {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val o = arr.optJSONObject(i) ?: continue
          val input = o.optString("sharedInputPath")
          if (input.isBlank()) continue
          add(
            QueuedTermuxBuild(
              projectName = o.optString("projectName"),
              zipName = o.optString("zipName"),
              extractedSourceDir = o.optString("extractedSourceDir"),
              sharedInputPath = input,
              sharedOutputDir = o.optString("sharedOutputDir"),
              variant = o.optString("variant", "debug"),
              minVersionCode = o.optLong("minVersionCode", 0L),
              enqueuedAtMs = o.optLong("enqueuedAtMs", 0L),
            ),
          )
        }
      }
    }.getOrDefault(emptyList())
  }

  private fun saveQueue(context: Context, queue: List<QueuedTermuxBuild>) {
    val arr = JSONArray()
    queue.forEach { item ->
      arr.put(
        JSONObject().apply {
          put("projectName", item.projectName)
          put("zipName", item.zipName)
          put("extractedSourceDir", item.extractedSourceDir)
          put("sharedInputPath", item.sharedInputPath)
          put("sharedOutputDir", item.sharedOutputDir)
          put("variant", item.variant)
          put("minVersionCode", item.minVersionCode)
          put("enqueuedAtMs", item.enqueuedAtMs)
        },
      )
    }
    context.applicationContext
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_QUEUE, arr.toString())
      .commit()
  }

  fun loadActiveBuild(context: Context): ActiveTermuxBuild? {
    val raw =
      context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getString(KEY_ACTIVE, null)
        ?: return null
    val parsed =
      runCatching {
        val o = JSONObject(raw)
        val jobId = o.optString("jobId")
        val startedAt = o.optLong("startedAtMs", 0L)
        if (jobId.isBlank() || startedAt <= 0L) return@runCatching null
        ActiveTermuxBuild(
          jobId = jobId,
          projectName = o.optString("projectName"),
          zipName = o.optString("zipName"),
          sharedInputPath = o.optString("sharedInputPath"),
          outputDir = o.optString("outputDir"),
          startedAtMs = startedAt,
        )
      }.getOrNull() ?: return null

    if (System.currentTimeMillis() - parsed.startedAtMs > ACTIVE_STALE_TIMEOUT_MS) {
      saveActiveBuild(context, null)
      return null
    }
    return parsed
  }

  private fun saveActiveBuild(context: Context, active: ActiveTermuxBuild?) {
    val editor =
      context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
    if (active == null) {
      editor.remove(KEY_ACTIVE)
    } else {
      editor.putString(
        KEY_ACTIVE,
        JSONObject().apply {
          put("jobId", active.jobId)
          put("projectName", active.projectName)
          put("zipName", active.zipName)
          put("sharedInputPath", active.sharedInputPath)
          put("outputDir", active.outputDir)
          put("startedAtMs", active.startedAtMs)
        }.toString(),
      )
    }
    editor.commit()
  }

  fun getQueuedCount(context: Context): Int = loadQueue(context).size

  fun clearForTest(context: Context) {
    handledJobIds.clear()
    lastFallbackPipelineAtMs = 0L
    context.applicationContext
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
  }

  /**
   * Copies an APK file into Archive Watcher's internal staging folder so `FileProvider` and
   * `PackageInstaller` always have reliable read access regardless of external storage permissions.
   */
  fun stageBuiltApkForInstall(
    context: Context,
    rawApkFile: File,
    displayLabel: String = rawApkFile.name,
  ): StagedExportApk? {
    if (!rawApkFile.exists() || !rawApkFile.isFile || rawApkFile.length() <= 0L) return null
    val appCtx = context.applicationContext
    val centralDir = ZipExtractionEngine(appCtx).getCentralOutputDir()
    val alreadyInCentral =
      runCatching {
        rawApkFile.canonicalPath.startsWith(centralDir.canonicalPath)
      }.getOrDefault(false)

    val stagedFile =
      if (alreadyInCentral) {
        rawApkFile
      } else {
        val safeName = rawApkFile.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "built.apk" }
        val target = File(centralDir, "termux_$safeName")
        val copied =
          runCatching {
            rawApkFile.copyTo(target, overwrite = true)
            target.exists() && target.length() > 0L
          }.getOrDefault(false)
        if (!copied) return null
        target
      }

    val pkgInfo = ApkPackageInstaller.inspectApkPackage(appCtx, stagedFile)
    val installedOnDevice =
      pkgInfo?.packageName?.takeIf { it.isNotBlank() }?.let {
        ApkPackageInstaller.getInstalledAppInfo(appCtx, it) != null
      } ?: false

    return StagedExportApk(
      displayLabel = displayLabel.ifBlank { stagedFile.name },
      apkFile = stagedFile,
      packageName = pkgInfo?.packageName.orEmpty(),
      versionName = pkgInfo?.versionName.orEmpty(),
      versionCode = pkgInfo?.versionCode ?: 0L,
      isUpdate = installedOnDevice,
    )
  }

  /**
   * Enqueues one or more Android Gradle source `.zip` builds and automatically launches the next
   * job in Termux if no build is currently running.
   */
  suspend fun enqueueSourceBuilds(
    context: Context,
    builds: List<QueuedTermuxBuild>,
    launcher: (Context, QueuedTermuxBuild) -> TermuxLaunchResult = ::defaultTermuxLauncher,
  ): ExportSweepSummary = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    pipelineMutex.withLock {
      val currentQueue = loadQueue(appCtx).toMutableList()
      val active = loadActiveBuild(appCtx)
      var addedCount = 0
      for (item in builds) {
        if (item.sharedInputPath.isBlank()) continue
        val matchesActive = active?.sharedInputPath == item.sharedInputPath
        val alreadyQueued = currentQueue.any { it.sharedInputPath == item.sharedInputPath }
        if (!matchesActive && !alreadyQueued) {
          currentQueue.add(item)
          addedCount++
        }
      }
      if (addedCount > 0) {
        saveQueue(appCtx, currentQueue)
      }
      val drain = drainQueueLocked(appCtx, launcher)
      WidgetNotificationHelper.syncAppBadgeDot(appCtx)
      drain.copy(enqueuedCount = addedCount)
    }
  }

  suspend fun drainQueue(
    context: Context,
    launcher: (Context, QueuedTermuxBuild) -> TermuxLaunchResult = ::defaultTermuxLauncher,
  ): ExportSweepSummary = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    pipelineMutex.withLock {
      drainQueueLocked(appCtx, launcher)
    }
  }

  private fun defaultTermuxLauncher(context: Context, build: QueuedTermuxBuild): TermuxLaunchResult {
    return TermuxApkBuilder.launchBuild(
      context = context,
      projectName = build.projectName,
      zipName = build.zipName,
      extractedSourceDir = build.extractedSourceDir,
      sharedInputPath = build.sharedInputPath,
      sharedOutputDir = build.sharedOutputDir,
      variant = build.variant,
      background = true,
      minVersionCode = build.minVersionCode,
    )
  }

  private suspend fun drainQueueLocked(
    appCtx: Context,
    launcher: (Context, QueuedTermuxBuild) -> TermuxLaunchResult,
  ): ExportSweepSummary {
    val existingActive = loadActiveBuild(appCtx)
    val queue = loadQueue(appCtx).toMutableList()
    if (existingActive != null || queue.isEmpty()) {
      return ExportSweepSummary(queuedRemaining = queue.size)
    }

    val next = queue.first()
    val launchResult = launcher(appCtx, next)
    return when (launchResult) {
      is TermuxLaunchResult.Started -> {
        queue.removeAt(0)
        saveQueue(appCtx, queue)
        saveActiveBuild(
          appCtx,
          ActiveTermuxBuild(
            jobId = launchResult.job.id,
            projectName = launchResult.job.projectName,
            zipName = launchResult.job.zipName,
            sharedInputPath = next.sharedInputPath,
            outputDir = launchResult.job.sharedOutputDir,
            startedAtMs = launchResult.job.triggeredAtMs,
          ),
        )
        AutoPipelineWidgetEngine.saveAndUpdateWidget(
          appCtx,
          AutoPipelineStatus.RUNNING,
          if (queue.isEmpty()) launchResult.job.projectName else "${launchResult.job.projectName} (+${queue.size})",
        )
        ExportSweepSummary(
          startedJob = launchResult.job,
          queuedRemaining = queue.size,
        )
      }

      is TermuxLaunchResult.TermuxNotInstalled -> {
        // Keep queue intact so user can install Termux and retry, or report clearly
        saveQueue(appCtx, emptyList())
        val msg = "Termux is not installed — install Termux to build ${next.projectName}."
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Termux missing")
        ExportSweepSummary(
          launchError = msg,
          termuxNotInstalled = true,
          queuedRemaining = 0,
        )
      }

      is TermuxLaunchResult.PermissionRequired -> {
        val msg = "Allow Termux RUN_COMMAND permission in Archive Watcher to build ${next.projectName}."
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Permission needed")
        ExportSweepSummary(
          launchError = msg,
          needsTermuxPermission = true,
          queuedRemaining = queue.size,
        )
      }

      is TermuxLaunchResult.LaunchFailed -> {
        queue.removeAt(0)
        saveQueue(appCtx, queue)
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Termux setup")
        ExportSweepSummary(
          launchError = launchResult.reason,
          queuedRemaining = queue.size,
        )
      }
    }
  }

  /**
   * Single unified entry point for automatic or user-triggered export sweeps.
   * Discovers new `.zip`s and built `.apk`s, stages ready `.apk`s for install confirmation,
   * enqueues new source `.zip` projects into Termux, and advances the sequential build queue.
   */
  suspend fun runFullExportSweep(
    context: Context,
    ignoreProcessed: Boolean = false,
    dispatchReadyToUiOrNotify: Boolean = true,
    ignoreDisabled: Boolean = false,
    launcher: (Context, QueuedTermuxBuild) -> TermuxLaunchResult = ::defaultTermuxLauncher,
  ): ExportSweepSummary = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
    val termuxCfg = TermuxApkBuilder.loadConfig(appCtx)

    if (!exportCfg.autoPipelineEnabled && !ignoreDisabled) {
      return@withContext ExportSweepSummary(queuedRemaining = getQueuedCount(appCtx))
    }

    // When direct /Download access isn't granted yet, let Termux's background sweep move & build
    // Download/*.zip into the SAF export folder (only if no active build is already running).
    if (!exportCfg.hasDownloadsAccess && termuxCfg.isTermuxInstalled && termuxCfg.hasRunCommandPermission) {
      val active = loadActiveBuild(appCtx)
      val now = System.currentTimeMillis()
      val canTriggerFallback =
        active == null && (ignoreProcessed || (now - lastFallbackPipelineAtMs) >= FALLBACK_PIPELINE_COOLDOWN_MS)
      if (canTriggerFallback) {
        lastFallbackPipelineAtMs = now
        val fallbackRes =
          TermuxApkBuilder.launchDownloadsAutoPipeline(
            context = appCtx,
            exportTreeUri = exportCfg.treeUri,
            background = true,
            continuousWatch = false,
          )
        if (fallbackRes is TermuxLaunchResult.Started) {
          pipelineMutex.withLock {
            saveActiveBuild(
              appCtx,
              ActiveTermuxBuild(
                jobId = fallbackRes.job.id,
                projectName = fallbackRes.job.projectName,
                zipName = fallbackRes.job.zipName,
                sharedInputPath = fallbackRes.job.sharedInputPath,
                outputDir = fallbackRes.job.sharedOutputDir,
                startedAtMs = fallbackRes.job.triggeredAtMs,
              ),
            )
          }
          AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.RUNNING, "Sweeping…")
        }
      }
    }

    if (!exportCfg.isPipelineReady) {
      return@withContext ExportSweepSummary(queuedRemaining = getQueuedCount(appCtx))
    }

    val scanResult = ExportFolderWatcher.scanExportFolder(appCtx, ignoreProcessed = ignoreProcessed)
    val stagedReady =
      scanResult.readyToInstall.mapNotNull { candidate ->
        stageBuiltApkForInstall(appCtx, candidate.apkFile, candidate.zipName)
      }

    if (dispatchReadyToUiOrNotify && stagedReady.isNotEmpty()) {
      stagedReady.forEach { ready ->
        dispatchReadyApkForInstall(
          context = appCtx,
          staged = ready,
          jobId = "",
          projectName = ready.displayLabel,
        )
      }
    }

    val variant = termuxCfg.buildVariant
    val toEnqueue =
      scanResult.sourceProjectsToBuild
        .filter { it.sharedZipPath.isNotBlank() }
        .map { src ->
          QueuedTermuxBuild(
            projectName = src.projectName,
            zipName = src.zipName,
            extractedSourceDir = src.extractedProjectDir,
            sharedInputPath = src.sharedZipPath,
            sharedOutputDir = src.sharedOutputDir,
            variant = variant,
            minVersionCode = if (src.installedVersionCode > 0L) src.installedVersionCode + 1L else 0L,
          )
        }

    val queueSummary =
      if (toEnqueue.isNotEmpty()) {
        enqueueSourceBuilds(appCtx, toEnqueue, launcher)
      } else {
        drainQueue(appCtx, launcher)
      }

    if (queueSummary.launchError != null && !WidgetNotificationHelper.isAppInForeground()) {
      WidgetNotificationHelper.showInstallErrorNotification(
        context = appCtx,
        title = "Termux Build Needed",
        message = queueSummary.launchError,
        uniqueKey = "termux_launch_error",
      )
    }

    val hasActive = loadActiveBuild(appCtx) != null
    val widgetStatus =
      when {
        queueSummary.launchError != null -> AutoPipelineStatus.SETUP
        hasActive || queueSummary.startedJob != null -> AutoPipelineStatus.RUNNING
        stagedReady.isNotEmpty() -> AutoPipelineStatus.DONE
        else -> AutoPipelineStatus.READY
      }
    val widgetLabel =
      when {
        queueSummary.launchError != null -> "Termux setup"
        queueSummary.startedJob != null -> queueSummary.startedJob.projectName
        hasActive -> loadActiveBuild(appCtx)?.projectName.orEmpty().ifBlank { "Building…" }
        stagedReady.isNotEmpty() -> "${stagedReady.size} APK"
        else -> ""
      }
    AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, widgetStatus, widgetLabel)
    WidgetNotificationHelper.syncAppBadgeDot(appCtx)

    ExportSweepSummary(
      scanResult = scanResult,
      enqueuedCount = queueSummary.enqueuedCount,
      startedJob = queueSummary.startedJob,
      readyApks = stagedReady,
      launchError = queueSummary.launchError,
      needsTermuxPermission = queueSummary.needsTermuxPermission,
      termuxNotInstalled = queueSummary.termuxNotInstalled,
      queuedRemaining = queueSummary.queuedRemaining,
    )
  }

  /**
   * Called by both [TermuxResultReceiver] and [com.example.widget.WidgetSyncService]'s live watcher
   * when a Termux build finishes or fails. Guarantees once-per-job execution, stages the output APK,
   * notifies or prompts the user to install, and immediately starts the next queued `.zip`.
   */
  suspend fun onTermuxBuildCompleted(
    context: Context,
    jobId: String,
    projectName: String,
    outputDir: String,
    success: Boolean,
    doneApkPath: String = "",
    errorMessage: String = "",
    needsSetup: Boolean = false,
    launcher: (Context, QueuedTermuxBuild) -> TermuxLaunchResult = ::defaultTermuxLauncher,
  ): StagedExportApk? = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val dedupKey = jobId.ifBlank { "$outputDir|$projectName|${if (success) "ok" else "err"}" }
    var activeStartedAtMs = 0L

    val shouldProceed =
      pipelineMutex.withLock {
        if (dedupKey in handledJobIds) {
          false
        } else {
          handledJobIds.add(dedupKey)
          if (handledJobIds.size > 64) {
            val first = handledJobIds.firstOrNull()
            if (first != null) handledJobIds.remove(first)
          }
          val active = loadActiveBuild(appCtx)
          activeStartedAtMs = active?.startedAtMs ?: 0L
          if (active != null && (jobId.isBlank() || active.jobId == jobId)) {
            saveActiveBuild(appCtx, null)
          }
          true
        }
      }
    if (!shouldProceed) return@withContext null

    TermuxApkBuilder.markWatchFinished(outputDir, jobId)

    if (!success) {
      val reason =
        errorMessage.ifBlank {
          TermuxApkBuilder.readLiveBuildStatus(outputDir, jobId)
            ?.takeIf { it.state == "ERROR" && it.detail.isNotBlank() }
            ?.detail
            ?: TermuxApkBuilder.readLastBuildErrorLine(outputDir).ifBlank {
              "Termux build failed — check ArchiveWatcher_Built/last_build.log"
            }
        }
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
      WidgetNotificationHelper.showInstallErrorNotification(
        context = appCtx,
        title = "Build Failed · $projectName",
        message = reason,
        uniqueKey = "termux_build_$projectName",
      )
      val nextDrain = drainQueue(appCtx, launcher)
      if (nextDrain.startedJob == null) {
        AutoPipelineWidgetEngine.saveAndUpdateWidget(
          appCtx,
          if (needsSetup) AutoPipelineStatus.SETUP else AutoPipelineStatus.READY,
          if (needsSetup) "Termux setup" else "Build failed",
        )
      }
      WidgetNotificationHelper.syncAppBadgeDot(appCtx)
      return@withContext null
    }

    // Success path: detect whether Termux already installed the APK via ADB, then locate the APK
    val rawLiveDone =
      TermuxApkBuilder.readLiveBuildStatus(outputDir, jobId)
        ?.takeIf { it.state == "DONE" && it.detail.isNotBlank() }
        ?.detail
        .orEmpty()
    val rawDoneSignal = doneApkPath.ifBlank { rawLiveDone }
    val installedViaAdb = rawDoneSignal.startsWith(TermuxApkBuilder.ADB_INSTALLED_PREFIX)
    val resolvedDonePath =
      if (installedViaAdb) {
        rawDoneSignal.removePrefix(TermuxApkBuilder.ADB_INSTALLED_PREFIX).trim()
      } else {
        rawDoneSignal.trim()
      }

    val explicitApk =
      resolvedDonePath
        .takeIf { it.isNotBlank() }
        ?.let(::File)
        ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
        ?: rawLiveDone
          .removePrefix(TermuxApkBuilder.ADB_INSTALLED_PREFIX)
          .trim()
          .takeIf { it.isNotBlank() }
          ?.let(::File)
          ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
        ?: outputDir.takeIf { it.isNotBlank() }?.let { dir ->
          File(dir).listFiles()
            ?.filter {
              it.isFile &&
                it.name.lowercase(Locale.US).endsWith(".apk") &&
                !it.name.lowercase(Locale.US).endsWith(".tmp") &&
                it.length() > 0L &&
                (activeStartedAtMs <= 0L || it.lastModified() >= activeStartedAtMs - 2_000L)
            }
            ?.maxByOrNull { it.lastModified() }
        }

    var stagedPrimary: StagedExportApk? = null
    if (explicitApk != null) {
      val fp =
        ExportFolderWatcher.buildZipEntryFingerprint(
          "dl_built:${explicitApk.absolutePath}",
          explicitApk.lastModified(),
          explicitApk.length(),
        )
      ExportFolderWatcher.markZipProcessed(appCtx, fp)
      stagedPrimary = stageBuiltApkForInstall(appCtx, explicitApk, explicitApk.name)
    }

    if (installedViaAdb) {
      handleAdbInstalledCompletion(
        appCtx = appCtx,
        staged = stagedPrimary,
        fallbackLabel = projectName.ifBlank { explicitApk?.name ?: "Export" },
        fallbackApkPath = explicitApk?.absolutePath ?: resolvedDonePath,
        jobId = jobId,
        projectName = projectName,
      )
    } else if (stagedPrimary != null) {
      dispatchReadyApkForInstall(
        context = appCtx,
        staged = stagedPrimary,
        jobId = jobId,
        projectName = projectName,
      )
    } else {
      // Fallback: scan SAF / Download built folders (covers non-direct SAF export folder setups)
      val scanResult = ExportFolderWatcher.scanExportFolder(appCtx, ignoreProcessed = false)
      val stagedFromScan =
        scanResult.readyToInstall.mapNotNull { candidate ->
          stageBuiltApkForInstall(appCtx, candidate.apkFile, candidate.zipName)
        }
      if (stagedFromScan.isNotEmpty()) {
        stagedPrimary = stagedFromScan.first()
        stagedFromScan.forEach { ready ->
          dispatchReadyApkForInstall(
            context = appCtx,
            staged = ready,
            jobId = jobId,
            projectName = projectName,
          )
        }
      } else {
        TermuxApkBuilder.updateJobStatus(appCtx, jobId, projectName, "Finished — no new APK found")
        AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.READY)
      }
    }

    // Automatically advance to the next queued export .zip if any
    drainQueue(appCtx, launcher)
    stagedPrimary
  }

  private suspend fun handleAdbInstalledCompletion(
    appCtx: Context,
    staged: StagedExportApk?,
    fallbackLabel: String,
    fallbackApkPath: String,
    jobId: String,
    projectName: String,
  ) {
    val label = staged?.displayLabel?.ifBlank { fallbackLabel } ?: fallbackLabel
    val apkPath = staged?.apkFile?.absolutePath ?: fallbackApkPath
    val pkgName = staged?.packageName.orEmpty()
    val versionName = staged?.versionName.orEmpty()
    val isUpdate = staged?.isUpdate ?: true
    val nowMs = System.currentTimeMillis()

    if (jobId.isNotBlank() || projectName.isNotBlank()) {
      TermuxApkBuilder.updateJobStatus(
        context = appCtx,
        jobId = jobId,
        projectName = projectName.ifBlank { label },
        statusText = "Installed via ADB ($label)",
        builtApkPath = apkPath,
      )
    }
    AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.DONE, "ADB OK")

    com.example.widget.BuildActivityStore.record(
      appCtx,
      com.example.widget.BuildActivityEntry(
        id = "installed:termux_adb:${jobId.ifBlank { label.lowercase(Locale.US) }}",
        type = com.example.widget.BuildActivityType.INSTALLED,
        title = projectName.ifBlank { label },
        detail = listOfNotNull(
          versionName.takeIf { it.isNotBlank() }?.let { "v$it" },
          "Installed via ADB",
        ).joinToString(" · "),
        source = com.example.widget.InstallSource.EXPORTS,
        timestampMs = nowMs,
      ),
    )

    if (pkgName.isNotBlank()) {
      runCatching { WidgetSyncEngine.markPackageInstalled(appCtx, pkgName) }
      val widgetCfg = WidgetSyncEngine.loadConfig(appCtx)
      if (widgetCfg.notificationsEnabled && WidgetNotificationHelper.hasPermission(appCtx)) {
        WidgetNotificationHelper.showInstalledNotification(
          context = appCtx,
          packageName = pkgName,
          repoSlug = projectName.ifBlank { label },
          installedAtMs = nowMs,
          isUpdate = isUpdate,
          versionName = versionName,
        )
      }
    }
    WidgetNotificationHelper.syncAppBadgeDot(appCtx)

    TermuxApkBuilder.emitStatusEvent(
      TermuxStatusEvent.AdbInstalled(
        jobId = jobId,
        projectName = projectName.ifBlank { label },
        apkPath = apkPath,
        displayLabel = label,
        packageName = pkgName,
      ),
    )
  }

  /**
   * Hands a verified, internally-staged APK to the install step (the only manual step):
   * - Updates Termux job history with `builtApkPath` so the Builds tab offers a direct Install button.
   * - Updates the 1x1 widget to DONE.
   * - When backgrounded, posts a high-priority "Ready to Install" confirmation notification.
   * - Always emits [TermuxStatusEvent.ApkReady] so a foreground Archive Watcher opens the Confirm
   *   Install popup (or launches Android's installer directly) immediately.
   */
  suspend fun dispatchReadyApkForInstall(
    context: Context,
    staged: StagedExportApk,
    jobId: String,
    projectName: String,
  ) {
    val appCtx = context.applicationContext
    val widgetCfg = WidgetSyncEngine.loadConfig(appCtx)
    val handsFreeAutoInstall = widgetCfg.autoInstallEnabled && !widgetCfg.confirmBeforeInstall
    if (jobId.isNotBlank()) {
      TermuxApkBuilder.updateJobStatus(
        context = appCtx,
        jobId = jobId,
        projectName = projectName,
        statusText =
          if (handsFreeAutoInstall) "Built — installing (${staged.displayLabel})"
          else "APK ready — tap Install (${staged.displayLabel})",
        builtApkPath = staged.apkFile.absolutePath,
      )
    }
    AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.DONE, "1 APK")

    val parsedForActivity = ApkPackageInstaller.inspectApkPackage(appCtx, staged.apkFile)
    com.example.widget.BuildActivityStore.record(
      appCtx,
      com.example.widget.BuildActivityEntry(
        id = "build_complete:termux:${jobId.ifBlank { staged.apkFile.name }}",
        type = com.example.widget.BuildActivityType.BUILD_COMPLETE,
        title = staged.displayLabel,
        detail = listOfNotNull(
          parsedForActivity?.versionName?.takeIf { it.isNotBlank() }?.let { "v$it" },
          "Built via Termux",
        ).joinToString(" · "),
        source = com.example.widget.InstallSource.EXPORTS,
        timestampMs = System.currentTimeMillis(),
      ),
    )

    val inForeground = WidgetNotificationHelper.isAppInForeground()
    if (handsFreeAutoInstall) {
      val parsed = parsedForActivity
      val canInstall = ApkPackageInstaller.canInstallPackages(appCtx)
      if (!inForeground && widgetCfg.notificationsEnabled && WidgetNotificationHelper.hasPermission(appCtx)) {
        WidgetNotificationHelper.showExportBuiltNotification(
          context = appCtx,
          apkFile = staged.apkFile,
          displayLabel = staged.displayLabel,
          versionName = parsed?.versionName.orEmpty(),
          autoInstalling = canInstall,
        )
      }
      if (canInstall) {
        WidgetSyncEngine.attemptAutoInstall(
          context = appCtx,
          apkFile = staged.apkFile,
          displayLabel = staged.displayLabel,
          installSource = com.example.widget.InstallSource.EXPORTS,
        )
      }
    } else if (!inForeground && widgetCfg.notificationsEnabled && WidgetNotificationHelper.hasPermission(appCtx)) {
      val info =
        ApkPackageInstaller.inspectInstallConfirmation(
          context = appCtx,
          apkFile = staged.apkFile,
          displayLabel = staged.displayLabel,
        )
      val compat = ApkPackageInstaller.checkInstallCompatibility(appCtx, staged.apkFile)
      WidgetNotificationHelper.showInstallConfirmationNotification(
        context = appCtx,
        apkFile = staged.apkFile,
        displayLabel = info.displayLabel,
        isUpdate = info.isUpdate,
        packageName = info.packageName,
        versionName = info.newVersionName,
        fileSizeBytes = info.fileSizeBytes,
        hasSignatureMismatch = compat is InstallCompatibility.SignatureMismatch,
        hasVersionDowngrade = compat is InstallCompatibility.VersionDowngrade,
      )
    }
    WidgetNotificationHelper.syncAppBadgeDot(appCtx)

    TermuxApkBuilder.emitStatusEvent(
      TermuxStatusEvent.ApkReady(
        jobId = jobId,
        projectName = projectName.ifBlank { staged.displayLabel },
        apkPath = staged.apkFile.absolutePath,
        displayLabel = staged.displayLabel,
      ),
    )
  }
}
