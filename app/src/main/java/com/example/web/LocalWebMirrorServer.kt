package com.example.web

import android.content.Context
import android.content.Intent
import com.example.InstallTrampolineActivity
import com.example.engine.ApkPackageInstaller
import com.example.engine.ExportBuildPipeline
import com.example.engine.ExportFolderWatcher
import com.example.engine.InstallLaunchResult
import com.example.engine.TermuxApkBuilder
import com.example.engine.ZipExtractionEngine
import com.example.widget.AutoPipelineStatus
import com.example.widget.AutoPipelineWidgetEngine
import com.example.widget.BuildActivityStore
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetPeriodicSyncJobService
import com.example.widget.WidgetSyncEngine
import com.example.widget.WidgetSyncService
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight localhost-only HTTP companion server (`127.0.0.1`) designed for desktop browser
 * mirroring over ADB (`adb forward tcp:8765 tcp:8765`). Never binds to external interfaces.
 */
object LocalWebMirrorServer {
  const val DEFAULT_PORT = 8765
  const val BIND_HOST = "127.0.0.1"
  private const val MAX_BODY_BYTES = 64 * 1024
  private const val MAX_HEADER_BYTES = 16 * 1024

  private val lock = Any()
  private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @Volatile private var serverSocket: ServerSocket? = null
  @Volatile private var acceptJob: Job? = null
  @Volatile private var appContext: Context? = null

  private val _isRunning = MutableStateFlow(false)
  val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

  private val _activePort = MutableStateFlow(0)
  val activePort: StateFlow<Int> = _activePort.asStateFlow()

  private val _lastError = MutableStateFlow<String?>(null)
  val lastError: StateFlow<String?> = _lastError.asStateFlow()

  private val _stateChangedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
  val stateChangedEvents: SharedFlow<Unit> = _stateChangedEvents.asSharedFlow()

  fun adbForwardCommand(port: Int = DEFAULT_PORT): String = "adb forward tcp:$port tcp:$port"

  fun dashboardUrl(port: Int = DEFAULT_PORT): String = "http://localhost:$port"

  fun start(context: Context, port: Int = DEFAULT_PORT): Boolean {
    val appCtx = context.applicationContext
    appContext = appCtx
    synchronized(lock) {
      val currentSocket = serverSocket
      if (_isRunning.value && currentSocket != null && !currentSocket.isClosed) {
        if (port == 0 || currentSocket.localPort == port) {
          return true
        }
        stopLocked()
      }
      return runCatching {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(java.net.InetSocketAddress(InetAddress.getByName(BIND_HOST), port), 50)
        val boundPort = socket.localPort
        serverSocket = socket
        _activePort.value = boundPort
        _isRunning.value = true
        _lastError.value = null
        acceptJob =
          serverScope.launch {
            acceptLoop(appCtx, socket)
          }
        true
      }.getOrElse { err ->
        _lastError.value = err.message ?: "Failed to start local server on $BIND_HOST:$port"
        _isRunning.value = false
        _activePort.value = 0
        false
      }
    }
  }

  fun stop() {
    synchronized(lock) {
      stopLocked()
    }
  }

  private fun stopLocked() {
    acceptJob?.cancel()
    acceptJob = null
    runCatching { serverSocket?.close() }
    serverSocket = null
    _isRunning.value = false
    _activePort.value = 0
  }

  private fun acceptLoop(appCtx: Context, socket: ServerSocket) {
    while (serverScope.isActive && !socket.isClosed) {
      val client =
        runCatching { socket.accept() }.getOrNull() ?: break
      serverScope.launch {
        handleClient(appCtx, client)
      }
    }
  }

  private suspend fun handleClient(appCtx: Context, client: Socket) {
    client.use { sock ->
      runCatching { sock.soTimeout = 10_000 }
      val req =
        runCatching { parseRequest(BufferedInputStream(sock.getInputStream())) }.getOrNull()
          ?: return
      val out = sock.getOutputStream()

      val hostHeader = req.headers["host"].orEmpty().trim().lowercase(Locale.US)
      if (!isAllowedLocalHost(hostHeader)) {
        writeResponse(
          out = out,
          statusCode = 403,
          statusText = "Forbidden",
          contentType = "application/json; charset=utf-8",
          body = jsonError("Invalid Host header").toByteArray(Charsets.UTF_8),
        )
        return
      }

      if (req.method == "POST") {
        val originHeader = req.headers["origin"].orEmpty().trim().lowercase(Locale.US)
        if (originHeader.isNotBlank() && !isAllowedLocalOrigin(originHeader)) {
          writeResponse(
            out = out,
            statusCode = 403,
            statusText = "Forbidden",
            contentType = "application/json; charset=utf-8",
            body = jsonError("Invalid Origin header").toByteArray(Charsets.UTF_8),
          )
          return
        }
      }

      val cleanPath = req.path.substringBefore('?')
      when {
        req.method == "GET" && (cleanPath == "/" || cleanPath == "/index.html") -> {
          val port = _activePort.value.takeIf { it > 0 } ?: DEFAULT_PORT
          val html = WebDashboardHtml.buildPageHtml(port).toByteArray(Charsets.UTF_8)
          writeResponse(
            out = out,
            statusCode = 200,
            statusText = "OK",
            contentType = "text/html; charset=utf-8",
            body = html,
          )
        }

        req.method == "GET" && cleanPath == "/api/state" -> {
          val json = buildStateJson(appCtx).toString().toByteArray(Charsets.UTF_8)
          writeResponse(
            out = out,
            statusCode = 200,
            statusText = "OK",
            contentType = "application/json; charset=utf-8",
            body = json,
          )
        }

        req.method == "GET" &&
          (cleanPath == "/api/shortcut" || cleanPath.equals("/ArchiveWatcher.bat", ignoreCase = true)) -> {
          val query = req.path.substringAfter('?', "")
          val os =
            if (cleanPath.equals("/ArchiveWatcher.bat", ignoreCase = true)) {
              "win"
            } else {
              query.split('&')
                .firstOrNull { it.startsWith("os=", ignoreCase = true) }
                ?.substringAfter('=')
                .orEmpty()
                .ifBlank { "win" }
            }
          val port = _activePort.value.takeIf { it > 0 } ?: DEFAULT_PORT
          val spec = WebShortcutScripts.forOs(os = os, port = port)
          writeResponse(
            out = out,
            statusCode = 200,
            statusText = "OK",
            contentType = spec.contentType,
            body = spec.content.toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"${spec.fileName}\""),
          )
        }

        req.method == "POST" && cleanPath.startsWith("/api/actions/") -> {
          val bodyJson =
            runCatching {
              if (req.body.isBlank()) JSONObject() else JSONObject(req.body)
            }.getOrDefault(JSONObject())
          val (code, payload) = handleAction(appCtx, cleanPath, bodyJson)
          writeResponse(
            out = out,
            statusCode = code,
            statusText = if (code in 200..299) "OK" else "Bad Request",
            contentType = "application/json; charset=utf-8",
            body = payload.toString().toByteArray(Charsets.UTF_8),
          )
        }

        else -> {
          writeResponse(
            out = out,
            statusCode = 404,
            statusText = "Not Found",
            contentType = "application/json; charset=utf-8",
            body = jsonError("Not found: $cleanPath").toByteArray(Charsets.UTF_8),
          )
        }
      }
    }
  }

  private fun isAllowedLocalHost(host: String): Boolean {
    if (host.isBlank()) return true
    val hostname = host.substringBefore(':').trim()
    return hostname == "localhost" || hostname == "127.0.0.1"
  }

  private fun isAllowedLocalOrigin(origin: String): Boolean {
    return origin.startsWith("http://localhost") ||
      origin.startsWith("http://127.0.0.1")
  }

  private suspend fun handleAction(
    appCtx: Context,
    path: String,
    body: JSONObject,
  ): Pair<Int, JSONObject> {
    return when (path) {
      "/api/actions/sync" -> {
        val cfg = WidgetSyncEngine.loadConfig(appCtx)
        val snap = WidgetSyncEngine.syncAllRepos(appCtx, cfg.autoDownloadEnabled)
        if (ExportFolderWatcher.loadConfig(appCtx).autoPipelineEnabled) {
          runCatching { ExportBuildPipeline.runFullExportSweep(appCtx) }
        }
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(snap.summaryText)
      }

      "/api/actions/export-sweep" -> {
        val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
        if (!exportCfg.autoPipelineEnabled) {
          return 200 to JSONObject().apply {
            put("ok", false)
            put("message", "Auto Pipeline is paused in Settings")
          }
        }
        val sweep = ExportBuildPipeline.runFullExportSweep(appCtx, ignoreProcessed = true)
        _stateChangedEvents.tryEmit(Unit)
        val msg =
          when {
            sweep.startedJob != null -> "Started Termux build: ${sweep.startedJob.projectName}"
            sweep.readyApks.isNotEmpty() -> "Ready: ${sweep.readyApks.size} APK(s)"
            !sweep.launchError.isNullOrBlank() -> sweep.launchError
            else -> "Export sweep complete"
          }
        200 to jsonOk(msg)
      }

      "/api/actions/toggle-auto-pipeline" -> {
        val current = ExportFolderWatcher.loadConfig(appCtx).autoPipelineEnabled
        val next = if (body.has("enabled")) body.optBoolean("enabled", !current) else !current
        val updated = ExportFolderWatcher.saveAutoPipelineEnabled(appCtx, next)
        WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
        if (next) {
          AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.READY)
          if (updated.isPipelineReady) {
            runCatching { ExportBuildPipeline.runFullExportSweep(appCtx) }
          }
        } else {
          AutoPipelineWidgetEngine.saveAndUpdateWidget(appCtx, AutoPipelineStatus.SETUP, "Paused")
        }
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(if (next) "Auto Pipeline enabled" else "Auto Pipeline paused")
      }

      "/api/actions/toggle-auto-watch" -> {
        val current = WidgetSyncEngine.loadConfig(appCtx).autoWatchEnabled
        val next = if (body.has("enabled")) body.optBoolean("enabled", !current) else !current
        WidgetSyncEngine.saveAutoWatchEnabled(appCtx, next)
        WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
        WidgetSyncService.start(
          appCtx,
          if (next) WidgetSyncService.ACTION_START_MONITOR else WidgetSyncService.ACTION_STOP_MONITOR,
        )
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(if (next) "Auto-watch started" else "Auto-watch stopped")
      }

      "/api/actions/toggle-auto-download" -> {
        val current = WidgetSyncEngine.loadConfig(appCtx).autoDownloadEnabled
        val next = if (body.has("enabled")) body.optBoolean("enabled", !current) else !current
        WidgetSyncEngine.saveAutoDownloadEnabled(appCtx, next)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(if (next) "Auto-download enabled" else "Auto-download disabled")
      }

      "/api/actions/toggle-auto-install" -> {
        val current = WidgetSyncEngine.loadConfig(appCtx).autoInstallEnabled
        val next = if (body.has("enabled")) body.optBoolean("enabled", !current) else !current
        WidgetSyncEngine.saveAutoInstallEnabled(appCtx, next)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(if (next) "Auto-install enabled" else "Auto-install disabled")
      }

      "/api/actions/toggle-confirm-install" -> {
        val current = WidgetSyncEngine.loadConfig(appCtx).confirmBeforeInstall
        val next = if (body.has("enabled")) body.optBoolean("enabled", !current) else !current
        WidgetSyncEngine.saveConfirmBeforeInstall(appCtx, next)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(if (next) "Confirm before install enabled" else "Confirm before install disabled")
      }

      "/api/actions/toggle-notifications" -> {
        val current = WidgetSyncEngine.loadConfig(appCtx).notificationsEnabled
        val next = if (body.has("enabled")) body.optBoolean("enabled", !current) else !current
        WidgetSyncEngine.saveNotificationsEnabled(appCtx, next)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(if (next) "Notifications enabled" else "Notifications disabled")
      }

      "/api/actions/set-poll-interval" -> {
        val sec = body.optInt("seconds", 30).coerceIn(15, 300)
        WidgetSyncEngine.savePollIntervalSeconds(appCtx, sec)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Poll interval set to ${sec}s")
      }

      "/api/actions/add-repo" -> {
        val raw = body.optString("slug", "").trim()
        val slug = WidgetSyncEngine.extractRepoSlug(raw) ?: raw.takeIf { it.contains('/') }
        if (slug.isNullOrBlank()) {
          return 400 to JSONObject(jsonError("Enter owner/repo or a GitHub URL"))
        }
        val cfg = WidgetSyncEngine.loadConfig(appCtx)
        if (cfg.trackedRepos.none { it.equals(slug, ignoreCase = true) }) {
          WidgetSyncEngine.saveTrackedRepos(appCtx, cfg.trackedRepos + slug)
          WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
          WidgetSyncEngine.syncAllRepos(appCtx, cfg.autoDownloadEnabled)
          _stateChangedEvents.tryEmit(Unit)
          200 to jsonOk("Added $slug")
        } else {
          200 to jsonOk("$slug is already tracked")
        }
      }

      "/api/actions/remove-repo" -> {
        val slug = body.optString("slug", "").trim()
        if (slug.isBlank()) return 400 to JSONObject(jsonError("Missing repo slug"))
        val cfg = WidgetSyncEngine.loadConfig(appCtx)
        val updated = cfg.trackedRepos.filterNot { it.equals(slug, ignoreCase = true) }
        WidgetSyncEngine.saveTrackedRepos(appCtx, updated)
        WidgetPeriodicSyncJobService.ensureScheduled(appCtx)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Removed $slug")
      }

      "/api/actions/repo-variant" -> {
        val slug = body.optString("slug", "").trim()
        val variant = body.optString("variant", "").trim()
        if (slug.isBlank()) return 400 to JSONObject(jsonError("Missing repo slug"))
        WidgetSyncEngine.saveRepoVariantPref(appCtx, slug, variant)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Variant for $slug set to ${variant.ifBlank { "Auto" }}")
      }

      "/api/actions/download" -> {
        val slug = body.optString("slug", "").trim()
        if (slug.isBlank()) return 400 to JSONObject(jsonError("Missing repo slug"))
        val item = WidgetSyncEngine.downloadAndExtractRepo(appCtx, slug, forceInstall = false)
        _stateChangedEvents.tryEmit(Unit)
        if (item != null && item.stagedApkPath.isNotBlank()) {
          200 to jsonOk("Downloaded $slug — ready to install")
        } else {
          200 to jsonOk("Download triggered for $slug")
        }
      }

      "/api/actions/install" -> {
        val slug = body.optString("slug", "").trim()
        val requestedPath = body.optString("apkPath", "").trim()
        val apkFile = resolveAllowedStagedApk(appCtx, slug, requestedPath)
        if (apkFile == null || !apkFile.exists() || !apkFile.isFile) {
          return 404 to JSONObject(jsonError("Staged APK not found"))
        }
        val label = slug.ifBlank { apkFile.nameWithoutExtension }
        WidgetSyncEngine.recordPendingInstall(appCtx, apkFile)
        val result =
          if (ApkPackageInstaller.hasActiveHost()) {
            ApkPackageInstaller.launchPackageInstaller(appCtx, apkFile, repoLabel = label)
          } else {
            val installIntent =
              Intent(appCtx, InstallTrampolineActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                putExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH, apkFile.absolutePath)
                putExtra(WidgetNotificationHelper.EXTRA_REPO_SLUG, label)
                putExtra(WidgetNotificationHelper.EXTRA_CANCEL_NOTIF_ID, WidgetNotificationHelper.UNIFIED_NOTIF_ID)
              }
            WidgetNotificationHelper.showWebInstallNotification(
              context = appCtx,
              repoLabel = label,
              apkPath = apkFile.absolutePath,
              confirmIntent = installIntent,
            )
            val installResult = ApkPackageInstaller.launchPackageInstaller(appCtx, apkFile, repoLabel = label)
            if (installResult !is InstallLaunchResult.Launched) {
              WidgetNotificationHelper.cancelPendingSystemInstallNotification(
                context = appCtx,
                repoLabel = label,
                apkPath = apkFile.absolutePath,
              )
            }
            installResult
          }
        _stateChangedEvents.tryEmit(Unit)
        when (result) {
          InstallLaunchResult.Launched -> 200 to jsonOk("Install notification sent to phone")
          InstallLaunchResult.PermissionRequired ->
            200 to JSONObject().apply {
              put("ok", false)
              put("message", "Enable 'Install unknown apps' on phone")
            }
          is InstallLaunchResult.SignatureMismatch ->
            200 to JSONObject().apply {
              put("ok", false)
              put("message", result.message)
            }
          is InstallLaunchResult.Error ->
            200 to JSONObject().apply {
              put("ok", false)
              put("message", result.message)
            }
        }
      }

      "/api/actions/cancel" -> {
        val slug = body.optString("slug", "").trim()
        if (slug.isBlank()) return 400 to JSONObject(jsonError("Missing repo slug"))
        WidgetSyncEngine.cancelDownload(appCtx, slug)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Cancelled $slug")
      }

      "/api/actions/cancel-termux" -> {
        val clearQueue = body.optBoolean("clearQueue", false)
        ExportBuildPipeline.cancelActiveBuild(appCtx, clearQueue = clearQueue)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Cancelled Termux build")
      }

      "/api/actions/clear-termux-job" -> {
        val jobId = body.optString("jobId", "").trim()
        if (jobId.isBlank()) return 400 to JSONObject(jsonError("Missing jobId"))
        TermuxApkBuilder.clearJob(appCtx, jobId)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Deleted Termux job")
      }

      "/api/actions/clean-artificial-zips" -> {
        val removed = ZipExtractionEngine(appCtx).cleanArtificialZipInstalls(force = true)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk(
          if (removed > 0) "Cleaned $removed artificial install(s)"
          else "No artificial installs found",
        )
      }

      "/api/actions/clear-activity" -> {
        BuildActivityStore.clear(appCtx)
        _stateChangedEvents.tryEmit(Unit)
        200 to jsonOk("Cleared build activity")
      }

      else -> 404 to JSONObject(jsonError("Unknown action: $path"))
    }
  }

  private fun resolveAllowedStagedApk(
    appCtx: Context,
    slug: String,
    requestedPath: String,
  ): File? {
    val snap = WidgetSyncEngine.loadSnapshot(appCtx)
    val recentJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
    val knownPaths =
      buildSet {
        snap.repos.forEach { if (it.stagedApkPath.isNotBlank()) add(it.stagedApkPath) }
        recentJobs.forEach { if (it.builtApkPath.isNotBlank()) add(it.builtApkPath) }
      }
    if (requestedPath.isNotBlank() && requestedPath in knownPaths) {
      return File(requestedPath)
    }
    if (slug.isNotBlank()) {
      val repoMatch =
        snap.repos.firstOrNull { it.repoSlug.equals(slug, ignoreCase = true) && it.stagedApkPath.isNotBlank() }
      if (repoMatch != null) return File(repoMatch.stagedApkPath)
      val jobMatch =
        recentJobs.firstOrNull { it.projectName.equals(slug, ignoreCase = true) && it.builtApkPath.isNotBlank() }
      if (jobMatch != null) return File(jobMatch.builtApkPath)
    }
    return null
  }

  internal fun buildStateJson(appCtx: Context): JSONObject {
    val cfg = WidgetSyncEngine.loadConfig(appCtx)
    val snap = WidgetSyncEngine.loadSnapshot(appCtx)
    val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
    val termuxCfg = TermuxApkBuilder.loadConfig(appCtx)
    val recentJobs = TermuxApkBuilder.loadRecentJobs(appCtx)
    val queuedCount = ExportBuildPipeline.getQueuedCount(appCtx)
    val activities = BuildActivityStore.load(appCtx)

    return JSONObject().apply {
      put("serverPort", _activePort.value.takeIf { it > 0 } ?: DEFAULT_PORT)
      put("updatedAtMs", System.currentTimeMillis())
      put("monitorRunning", WidgetSyncService.isMonitorRunning.value)
      put(
        "autoPipeline",
        JSONObject().apply {
          put("enabled", exportCfg.autoPipelineEnabled)
          put("folderLabel", exportCfg.folderLabel)
          put("hasDownloadsAccess", exportCfg.hasDownloadsAccess)
          put("isPipelineReady", exportCfg.isPipelineReady)
          put("isPipelineActive", exportCfg.isPipelineActive)
        },
      )
      put(
        "config",
        JSONObject().apply {
          put("autoWatchEnabled", cfg.autoWatchEnabled)
          put("autoDownloadEnabled", cfg.autoDownloadEnabled)
          put("autoInstallEnabled", cfg.autoInstallEnabled)
          put("confirmBeforeInstall", cfg.confirmBeforeInstall)
          put("notificationsEnabled", cfg.notificationsEnabled)
          put("pollIntervalSeconds", cfg.pollIntervalSeconds)
          put("hasToken", cfg.githubToken.isNotBlank())
          put("repoVariantPrefs", JSONObject(cfg.repoVariantPrefs))
        },
      )
      put(
        "snapshot",
        JSONObject().apply {
          put("isSyncing", snap.isSyncing)
          put("updatedAt", snap.updatedAt)
          put("lastError", snap.lastError ?: "")
          put("summaryText", snap.summaryText)
          put("activeCount", snap.activeCount)
          put("readyToInstallCount", snap.readyToInstallCount)
          put("readyToDownloadCount", snap.readyToDownloadCount)
          put("failedCount", snap.failedCount)
          put("installedCount", snap.installedCount)
          val reposArr = JSONArray()
          snap.repos.forEach { repo ->
            reposArr.put(
              JSONObject().apply {
                put("repoSlug", repo.repoSlug)
                put("runNumber", repo.runNumber)
                put("branch", repo.branch)
                put("workflowTitle", repo.workflowTitle)
                put("stage", repo.stage.wire)
                put("progressPercent", repo.progressPercent)
                put("detailText", repo.detailText)
                put("downloadUrl", repo.downloadUrl)
                put("stagedApkPath", repo.stagedApkPath)
                put("apkPackageName", repo.apkPackageName)
                put("apkVersionName", repo.apkVersionName)
                put("isInstalledOnDevice", repo.isInstalledOnDevice)
                put("isEffectivelyInstalled", repo.isEffectivelyInstalled)
              },
            )
          }
          put("repos", reposArr)
        },
      )
      put(
        "termux",
        JSONObject().apply {
          put("installed", termuxCfg.isTermuxInstalled)
          put("hasPermission", termuxCfg.hasRunCommandPermission)
          put("queuedCount", queuedCount)
          val jobsArr = JSONArray()
          recentJobs.forEach { job ->
            jobsArr.put(
              JSONObject().apply {
                put("id", job.id)
                put("projectName", job.projectName)
                put("zipName", job.zipName)
                put("statusText", job.statusText)
                put("triggeredAtMs", job.triggeredAtMs)
                put("builtApkPath", job.builtApkPath)
              },
            )
          }
          put("recentJobs", jobsArr)
        },
      )
      val actArr = JSONArray()
      activities.forEach { entry ->
        actArr.put(
          JSONObject().apply {
            put("id", entry.id)
            put("type", entry.type.wire)
            put("typeLabel", entry.type.label)
            put("title", entry.title)
            put("detail", entry.detail)
            put("source", entry.source.label)
            put("runNumber", entry.runNumber)
            put("timestampMs", entry.timestampMs)
          },
        )
      }
      put("activities", actArr)
    }
  }

  private data class ParsedHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
  )

  private fun parseRequest(input: BufferedInputStream): ParsedHttpRequest? {
    val headerBytes = ByteArrayOutputStream()
    var matchedEnd = 0
    while (headerBytes.size() < MAX_HEADER_BYTES) {
      val b = input.read()
      if (b == -1) break
      headerBytes.write(b)
      matchedEnd =
        when {
          (matchedEnd == 0 || matchedEnd == 2) && b == '\r'.code -> matchedEnd + 1
          (matchedEnd == 1 || matchedEnd == 3) && b == '\n'.code -> matchedEnd + 1
          b == '\r'.code -> 1
          else -> 0
        }
      if (matchedEnd == 4) break
    }
    if (matchedEnd != 4) return null

    val headerText = headerBytes.toString(Charsets.ISO_8859_1.name())
    val lines = headerText.split("\r\n")
    if (lines.isEmpty()) return null
    val requestLineParts = lines[0].trim().split(' ')
    if (requestLineParts.size < 2) return null
    val method = requestLineParts[0].uppercase(Locale.US)
    val path = requestLineParts[1]

    val headers = LinkedHashMap<String, String>()
    for (i in 1 until lines.size) {
      val line = lines[i]
      if (line.isBlank()) break
      val colon = line.indexOf(':')
      if (colon > 0) {
        val key = line.substring(0, colon).trim().lowercase(Locale.US)
        val value = line.substring(colon + 1).trim()
        headers[key] = value
      }
    }

    val contentLength = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, MAX_BODY_BYTES)
    val body =
      if (contentLength > 0) {
        val buf = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
          val n = input.read(buf, readTotal, contentLength - readTotal)
          if (n <= 0) break
          readTotal += n
        }
        String(buf, 0, readTotal, Charsets.UTF_8)
      } else {
        ""
      }

    return ParsedHttpRequest(method = method, path = path, headers = headers, body = body)
  }

  private fun writeResponse(
    out: OutputStream,
    statusCode: Int,
    statusText: String,
    contentType: String,
    body: ByteArray,
    extraHeaders: Map<String, String> = emptyMap(),
  ) {
    val header =
      buildString {
        append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
        append("Content-Type: ").append(contentType).append("\r\n")
        append("Content-Length: ").append(body.size).append("\r\n")
        extraHeaders.forEach { (k, v) ->
          append(k).append(": ").append(v).append("\r\n")
        }
        append("Cache-Control: no-store\r\n")
        append("X-Content-Type-Options: nosniff\r\n")
        append("Connection: close\r\n\r\n")
      }.toByteArray(Charsets.ISO_8859_1)
    out.write(header)
    out.write(body)
    out.flush()
  }

  private fun jsonOk(message: String): JSONObject =
    JSONObject().apply {
      put("ok", true)
      put("message", message)
    }

  private fun jsonError(message: String): String =
    JSONObject().apply {
      put("ok", false)
      put("message", message)
    }.toString()
}
