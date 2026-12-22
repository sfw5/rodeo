package com.example.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.widget.RemoteViews
import androidx.glance.appwidget.updateAll
import com.example.R
import com.example.engine.FormatUtils
import com.example.engine.ZipExtractionEngine
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class WidgetRepoStage(val wire: String, val sortRank: Int) {
  DOWNLOADING("downloading", 0),
  FAILED("failed", 1),
  READY("ready", 2),
  BUILDING("building", 3),
  QUEUED("queued", 4),
  STAGED("staged", 5),
  IDLE("idle", 6);

  companion object {
    fun fromWire(value: String): WidgetRepoStage =
      entries.firstOrNull { it.wire == value } ?: IDLE
  }
}

data class RepoWidgetItem(
  val repoSlug: String,
  val runId: Long = 0L,
  val runNumber: Int = 0,
  val branch: String = "",
  val stage: WidgetRepoStage = WidgetRepoStage.IDLE,
  val progressPercent: Int = 0,
  val badgeText: String = "0%",
  val detailText: String = "Tap Refresh to check builds",
  val downloadUrl: String = "",
  val assetName: String = "",
  val sizeBytes: Long = 0L,
  val htmlUrl: String = "",
  val stagedFolderPath: String = "",
  val stagedApkCount: Int = 0,
)

data class WidgetSnapshot(
  val repos: List<RepoWidgetItem> = emptyList(),
  val isSyncing: Boolean = false,
  val updatedAt: Long = 0L,
  val lastError: String? = null,
) {
  val readyCount: Int
    get() = repos.count { it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }

  val activeCount: Int
    get() = repos.count {
      it.stage == WidgetRepoStage.BUILDING ||
        it.stage == WidgetRepoStage.QUEUED ||
        it.stage == WidgetRepoStage.DOWNLOADING
    }

  val failedCount: Int
    get() = repos.count { it.stage == WidgetRepoStage.FAILED }

  val stagedCount: Int
    get() = repos.count { it.stage == WidgetRepoStage.STAGED }

  val summaryText: String
    get() =
      when {
        repos.isEmpty() -> "No repos tracked"
        isSyncing -> "Syncing ${repos.size} repo(s)…"
        else ->
          buildList {
            add("${repos.size} repo${if (repos.size == 1) "" else "s"}")
            if (activeCount > 0) add("$activeCount active")
            if (readyCount > 0) add("$readyCount ready")
            if (stagedCount > 0) add("$stagedCount staged")
            if (failedCount > 0) add("$failedCount failed")
          }.joinToString(" · ")
      }
}

data class WidgetConfig(
  val trackedRepos: List<String> = emptyList(),
  val githubToken: String = "",
  val notificationsEnabled: Boolean = true,
)

object WidgetSyncEngine {
  private const val PREFS_NAME = "build_progress_widget_prefs"
  private const val KEY_REPOS = "tracked_repos"
  private const val KEY_TOKEN = "github_token"
  private const val KEY_NOTIFS = "notifications_enabled"
  private const val KEY_SNAPSHOT = "snapshot_json"
  private const val KEY_NOTIFIED_RUNS = "notified_runs"
  private const val KEY_SAF_TREE_URI = "saf_output_tree_uri"
  private const val USER_AGENT = "ArchiveWatcher-Widget/1.0"
  private const val MAX_EXTRACT_MB = 512

  fun loadConfig(context: Context): WidgetConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val rawRepos = prefs.getString(KEY_REPOS, "") ?: ""
    val repos =
      rawRepos.split("\n").mapNotNull { extractRepoSlug(it) }.distinctBy { it.lowercase() }
    val token = normalizeToken(prefs.getString(KEY_TOKEN, "") ?: "")
    val notifs = prefs.getBoolean(KEY_NOTIFS, true)
    return WidgetConfig(trackedRepos = repos, githubToken = token, notificationsEnabled = notifs)
  }

  fun saveTrackedRepos(context: Context, repos: List<String>) {
    val clean = repos.mapNotNull { extractRepoSlug(it) }.distinctBy { it.lowercase() }
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_REPOS, clean.joinToString("\n"))
      .apply()
  }

  fun saveToken(context: Context, rawToken: String) {
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_TOKEN, normalizeToken(rawToken))
      .apply()
  }

  fun saveNotificationsEnabled(context: Context, enabled: Boolean) {
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_NOTIFS, enabled)
      .apply()
  }

  fun loadSnapshot(context: Context): WidgetSnapshot {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_SNAPSHOT, null)
    val cfg = loadConfig(appCtx)
    if (raw.isNullOrBlank()) {
      return WidgetSnapshot(
        repos = cfg.trackedRepos.map { RepoWidgetItem(repoSlug = it) },
      )
    }
    return runCatching {
      val root = JSONObject(raw)
      val arr = root.optJSONArray("repos") ?: JSONArray()
      val items =
        buildList {
          for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val slug = o.optString("repoSlug").takeIf { it.isNotBlank() } ?: continue
            add(
              RepoWidgetItem(
                repoSlug = slug,
                runId = o.optLong("runId", 0L),
                runNumber = o.optInt("runNumber", 0),
                branch = o.optString("branch"),
                stage = WidgetRepoStage.fromWire(o.optString("stage")),
                progressPercent = o.optInt("progressPercent", 0).coerceIn(0, 100),
                badgeText = o.optString("badgeText", "0%"),
                detailText = o.optString("detailText"),
                downloadUrl = o.optString("downloadUrl"),
                assetName = o.optString("assetName"),
                sizeBytes = o.optLong("sizeBytes", 0L),
                htmlUrl = o.optString("htmlUrl"),
                stagedFolderPath = o.optString("stagedFolderPath"),
                stagedApkCount = o.optInt("stagedApkCount", 0),
              ),
            )
          }
        }
      WidgetSnapshot(
        repos = sortReposForProductivity(items),
        isSyncing = root.optBoolean("isSyncing", false),
        updatedAt = root.optLong("updatedAt", 0L),
        lastError = root.optString("lastError").takeIf { it.isNotBlank() },
      )
    }.getOrDefault(WidgetSnapshot(repos = cfg.trackedRepos.map { RepoWidgetItem(repoSlug = it) }))
  }

  fun saveSnapshot(context: Context, snapshot: WidgetSnapshot) {
    val root = JSONObject().apply {
      put("isSyncing", snapshot.isSyncing)
      put("updatedAt", snapshot.updatedAt)
      put("lastError", snapshot.lastError ?: "")
      val arr = JSONArray()
      sortReposForProductivity(snapshot.repos).forEach { item ->
        arr.put(
          JSONObject().apply {
            put("repoSlug", item.repoSlug)
            put("runId", item.runId)
            put("runNumber", item.runNumber)
            put("branch", item.branch)
            put("stage", item.stage.wire)
            put("progressPercent", item.progressPercent)
            put("badgeText", item.badgeText)
            put("detailText", item.detailText)
            put("downloadUrl", item.downloadUrl)
            put("assetName", item.assetName)
            put("sizeBytes", item.sizeBytes)
            put("htmlUrl", item.htmlUrl)
            put("stagedFolderPath", item.stagedFolderPath)
            put("stagedApkCount", item.stagedApkCount)
          },
        )
      }
      put("repos", arr)
    }
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_SNAPSHOT, root.toString())
      .apply()
  }

  suspend fun saveAndBroadcast(context: Context, snapshot: WidgetSnapshot) {
    val appCtx = context.applicationContext
    saveSnapshot(appCtx, snapshot)
    runCatching { BuildProgressGlanceWidget().updateAll(appCtx) }
  }

  fun registerGeneratedPreview(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
    val appCtx = context.applicationContext
    runCatching {
      val mgr = AppWidgetManager.getInstance(appCtx)
      val provider = ComponentName(appCtx, BuildProgressGlanceWidgetReceiver::class.java)
      val preview = RemoteViews(appCtx.packageName, R.layout.widget_build_progress_preview)
      mgr.setWidgetPreview(provider, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN, preview)
    }
  }

  fun extractRepoSlug(raw: String): String? {
    val trimmed = raw.trim().removeSuffix("/").removeSuffix(".git")
    if (trimmed.isBlank()) return null
    val ghIdx = trimmed.indexOf("github.com/", ignoreCase = true)
    val candidate = if (ghIdx >= 0) trimmed.substring(ghIdx + "github.com/".length) else trimmed
    val parts = candidate.split("/").filter { it.isNotBlank() }
    if (parts.size < 2) return null
    val owner = parts[0]
    val repo = parts[1].substringBefore("?").substringBefore("#")
    if (!owner.matches(Regex("[A-Za-z0-9_.-]+")) || !repo.matches(Regex("[A-Za-z0-9_.-]+"))) {
      return null
    }
    return "$owner/$repo"
  }

  fun normalizeToken(raw: String): String {
    var clean = raw.trim().removeSurrounding("\"").removeSurrounding("'")
    if (clean.startsWith("Bearer ", ignoreCase = true)) clean = clean.substring(7).trim()
    if (clean.startsWith("token ", ignoreCase = true)) clean = clean.substring(6).trim()
    return clean.removeSurrounding("\"").removeSurrounding("'").trim()
  }

  fun sortReposForProductivity(items: List<RepoWidgetItem>): List<RepoWidgetItem> {
    return items.sortedWith(
      compareBy<RepoWidgetItem> { it.stage.sortRank }.thenBy { it.repoSlug.lowercase() },
    )
  }

  fun computeProgressFromJobsJson(json: String, runStatus: String): Pair<Int, String> {
    return runCatching {
      val jobs = JSONObject(json).optJSONArray("jobs") ?: return fallbackProgress(runStatus)
      var totalSteps = 0
      var completedSteps = 0
      var activeStep = ""
      for (i in 0 until jobs.length()) {
        val job = jobs.optJSONObject(i) ?: continue
        val steps = job.optJSONArray("steps") ?: continue
        for (j in 0 until steps.length()) {
          val step = steps.optJSONObject(j) ?: continue
          totalSteps++
          val status = step.optString("status")
          if (status == "completed") {
            completedSteps++
          } else if (status == "in_progress" && activeStep.isBlank()) {
            activeStep = step.optString("name")
          }
        }
      }
      if (totalSteps <= 0) return fallbackProgress(runStatus)
      val pct = ((completedSteps * 100f) / totalSteps).toInt().coerceIn(5, 96)
      val label =
        if (activeStep.isNotBlank()) "$completedSteps/$totalSteps · $activeStep"
        else "$completedSteps/$totalSteps steps"
      pct to label
    }.getOrElse { fallbackProgress(runStatus) }
  }

  private fun fallbackProgress(runStatus: String): Pair<Int, String> =
    if (runStatus.equals("queued", ignoreCase = true)) 8 to "Queued"
    else 25 to "Building…"

  suspend fun verifyToken(token: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    val clean = normalizeToken(token)
    if (clean.isBlank()) return@withContext false to "Enter a GitHub token first"
    runCatching {
      val conn = openGitHubGet("https://api.github.com/user", clean)
      try {
        val code = conn.responseCode
        if (code in 200..299) {
          val body = conn.inputStream.bufferedReader().use { it.readText() }
          val login = JSONObject(body).optString("login").ifBlank { "account" }
          true to "Verified as @$login"
        } else {
          false to "GitHub returned HTTP $code"
        }
      } finally {
        conn.disconnect()
      }
    }.getOrElse { err ->
      false to (err.message ?: "Network error verifying token")
    }
  }

  suspend fun syncAllRepos(context: Context): WidgetSnapshot = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val cfg = loadConfig(appCtx)
    val prev = loadSnapshot(appCtx)
    if (cfg.trackedRepos.isEmpty()) {
      val empty = WidgetSnapshot(repos = emptyList(), isSyncing = false, updatedAt = System.currentTimeMillis())
      saveAndBroadcast(appCtx, empty)
      return@withContext empty
    }

    val syncingSnap = prev.copy(isSyncing = true, lastError = null)
    saveAndBroadcast(appCtx, syncingSnap)

    val prevBySlug = prev.repos.associateBy { it.repoSlug.lowercase() }
    val updatedItems = mutableListOf<RepoWidgetItem>()
    var firstError: String? = null

    for (slug in cfg.trackedRepos) {
      val existing = prevBySlug[slug.lowercase()]
      val result = runCatching { fetchRepoItem(slug, cfg.githubToken, existing) }
      result.onSuccess { item ->
        updatedItems.add(item)
        if (
          cfg.notificationsEnabled &&
          item.stage == WidgetRepoStage.READY &&
          item.runId > 0L &&
          markRunNotifiedIfNew(appCtx, slug, item.runId)
        ) {
          WidgetNotificationHelper.showBuildSuccessfulNotification(appCtx, item)
        }
      }.onFailure { err ->
        if (firstError == null) firstError = "$slug: ${err.message ?: "Sync failed"}"
        updatedItems.add(
          existing?.copy(detailText = "Offline / sync error · Tap to retry")
            ?: RepoWidgetItem(repoSlug = slug, detailText = "Sync failed · Tap to retry"),
        )
      }
    }

    val finalSnap =
      WidgetSnapshot(
        repos = sortReposForProductivity(updatedItems),
        isSyncing = false,
        updatedAt = System.currentTimeMillis(),
        lastError = firstError,
      )
    saveAndBroadcast(appCtx, finalSnap)
    finalSnap
  }

  suspend fun downloadAndExtractRepo(
    context: Context,
    repoSlug: String,
    onProgressText: ((String) -> Unit)? = null,
  ): Boolean = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val cfg = loadConfig(appCtx)
    val snap = loadSnapshot(appCtx)
    val item =
      snap.repos.firstOrNull { it.repoSlug.equals(repoSlug, ignoreCase = true) }
        ?: return@withContext false
    if (item.downloadUrl.isBlank()) return@withContext false

    updateRepoItem(
      appCtx,
      item.copy(
        stage = WidgetRepoStage.DOWNLOADING,
        progressPercent = 2,
        badgeText = "DL 2%",
        detailText = "Downloading ${item.assetName.ifBlank { "build artifact" }}…",
      ),
    )
    onProgressText?.invoke("Downloading ${item.repoSlug}…")

    val engine = ZipExtractionEngine(appCtx)
    val safeName =
      "${item.repoSlug.replace("/", "_")}_r${item.runNumber}.zip".replace(Regex("[^A-Za-z0-9._-]"), "_")
    val tempZip = File(engine.getWatchInboxDir(), safeName)

    return@withContext runCatching {
      val conn = openDownloadConnection(item.downloadUrl, cfg.githubToken)
      try {
        val code = conn.responseCode
        if (code !in 200..299) {
          throw IllegalStateException("Download HTTP $code")
        }
        val total = conn.contentLengthLong.takeIf { it > 0L } ?: item.sizeBytes
        var downloaded = 0L
        var lastBucket = -1
        BufferedInputStream(conn.inputStream).use { input ->
          FileOutputStream(tempZip).use { output ->
            val buf = ByteArray(16 * 1024)
            while (true) {
              val read = input.read(buf)
              if (read <= 0) break
              output.write(buf, 0, read)
              downloaded += read
              if (total > 0L) {
                val pct = ((downloaded * 85f) / total).toInt().coerceIn(5, 85)
                val bucket = pct / 10
                if (bucket != lastBucket) {
                  lastBucket = bucket
                  updateRepoItem(
                    appCtx,
                    item.copy(
                      stage = WidgetRepoStage.DOWNLOADING,
                      progressPercent = pct,
                      badgeText = "DL $pct%",
                      detailText = "${FormatUtils.formatBytes(downloaded)} / ${FormatUtils.formatBytes(total)}",
                    ),
                  )
                }
              }
            }
          }
        }
      } finally {
        conn.disconnect()
      }

      updateRepoItem(
        appCtx,
        item.copy(
          stage = WidgetRepoStage.DOWNLOADING,
          progressPercent = 92,
          badgeText = "UNZIP",
          detailText = "Extracting & inspecting APK…",
        ),
      )

      val savedTree =
        appCtx.getSharedPreferences("zip_extractor_prefs", Context.MODE_PRIVATE)
          .getString(KEY_SAF_TREE_URI, null)
          ?.takeIf { it.isNotBlank() }
          ?.let { runCatching { Uri.parse(it) }.getOrNull() }

      val extracted =
        engine.extractArchive(
          sourceUri = Uri.fromFile(tempZip),
          zipFileName = safeName,
          maxExtractSizeMb = MAX_EXTRACT_MB,
          safOutputTreeUri = savedTree,
        )

      val apkCount = extracted.apkArtifacts.size
      val mirrorNote = if (extracted.mirroredToSaf) " · saved to folder" else ""
      updateRepoItem(
        appCtx,
        item.copy(
          stage = WidgetRepoStage.STAGED,
          progressPercent = 100,
          badgeText = "READY",
          detailText = "${if (apkCount > 0) "$apkCount APK" else "${extracted.extractedFileCount} files"}$mirrorNote · Tap to hand off",
          stagedFolderPath = extracted.extractedDirPath,
          stagedApkCount = apkCount,
        ),
      )
      tempZip.delete()
      true
    }.getOrElse { err ->
      tempZip.delete()
      updateRepoItem(
        appCtx,
        item.copy(
          stage = WidgetRepoStage.READY,
          progressPercent = 100,
          badgeText = "100%",
          detailText = "Download failed (${err.message ?: "error"}) · Tap to retry",
        ),
      )
      false
    }
  }

  private suspend fun updateRepoItem(context: Context, updated: RepoWidgetItem) {
    val snap = loadSnapshot(context)
    val merged =
      snap.repos.map { if (it.repoSlug.equals(updated.repoSlug, ignoreCase = true)) updated else it }
    saveAndBroadcast(context, snap.copy(repos = sortReposForProductivity(merged)))
  }

  private fun fetchRepoItem(
    slug: String,
    token: String,
    existing: RepoWidgetItem?,
  ): RepoWidgetItem {
    val runsJson = getJson("https://api.github.com/repos/$slug/actions/runs?per_page=3", token)
    val runs = JSONObject(runsJson).optJSONArray("workflow_runs") ?: JSONArray()
    if (runs.length() == 0) {
      return RepoWidgetItem(repoSlug = slug, detailText = "No workflow runs found")
    }
    val latest = runs.getJSONObject(0)
    val runId = latest.optLong("id", 0L)
    val runNumber = latest.optInt("run_number", 0)
    val branch = latest.optString("head_branch")
    val status = latest.optString("status")
    val conclusion = latest.optString("conclusion")
    val htmlUrl = latest.optString("html_url")
    val runTag = if (runNumber > 0) "#$runNumber " else ""
    val branchTag = if (branch.isNotBlank()) "$branch · " else ""

    if (status == "in_progress" || status == "queued") {
      val (pct, stepLabel) =
        runCatching {
          val jobsJson = getJson("https://api.github.com/repos/$slug/actions/runs/$runId/jobs?per_page=20", token)
          computeProgressFromJobsJson(jobsJson, status)
        }.getOrElse { fallbackProgress(status) }
      val stage = if (status == "queued") WidgetRepoStage.QUEUED else WidgetRepoStage.BUILDING
      return RepoWidgetItem(
        repoSlug = slug,
        runId = runId,
        runNumber = runNumber,
        branch = branch,
        stage = stage,
        progressPercent = pct,
        badgeText = "$pct%",
        detailText = "$runTag$branchTag$stepLabel",
        htmlUrl = htmlUrl,
      )
    }

    if (conclusion == "failure" || conclusion == "cancelled" || conclusion == "timed_out") {
      return RepoWidgetItem(
        repoSlug = slug,
        runId = runId,
        runNumber = runNumber,
        branch = branch,
        stage = WidgetRepoStage.FAILED,
        progressPercent = 0,
        badgeText = "FAIL",
        detailText = "${runTag}Build $conclusion · Tap to open logs",
        htmlUrl = htmlUrl,
      )
    }

    // Completed & succeeded — check if already staged for this run
    if (
      existing != null &&
      existing.runId == runId &&
      existing.stage == WidgetRepoStage.STAGED &&
      existing.stagedFolderPath.isNotBlank() &&
      File(existing.stagedFolderPath).exists()
    ) {
      return existing
    }

    val artifactsJson =
      getJson("https://api.github.com/repos/$slug/actions/runs/$runId/artifacts?per_page=10", token)
    val artifacts = JSONObject(artifactsJson).optJSONArray("artifacts") ?: JSONArray()
    var bestAssetName = ""
    var bestUrl = ""
    var bestSize = 0L
    for (i in 0 until artifacts.length()) {
      val art = artifacts.optJSONObject(i) ?: continue
      if (art.optBoolean("expired", false)) continue
      val name = art.optString("name")
      val url = art.optString("archive_download_url")
      if (url.isNotBlank()) {
        bestAssetName = name
        bestUrl = url
        bestSize = art.optLong("size_in_bytes", 0L)
        if (name.contains("apk", ignoreCase = true)) break
      }
    }
    val sizeTag = if (bestSize > 0L) " (${FormatUtils.formatBytes(bestSize)})" else ""
    return RepoWidgetItem(
      repoSlug = slug,
      runId = runId,
      runNumber = runNumber,
      branch = branch,
      stage = WidgetRepoStage.READY,
      progressPercent = 100,
      badgeText = "100%",
      detailText =
        if (bestUrl.isNotBlank()) "$runTag$branchTag${bestAssetName}$sizeTag · Tap to DL"
        else "${runTag}Passed · No artifact ZIP",
      downloadUrl = bestUrl,
      assetName = bestAssetName,
      sizeBytes = bestSize,
      htmlUrl = htmlUrl,
    )
  }

  private fun getJson(url: String, token: String): String {
    val conn = openGitHubGet(url, token)
    try {
      val code = conn.responseCode
      if (code !in 200..299) {
        throw IllegalStateException("HTTP $code")
      }
      return conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
      conn.disconnect()
    }
  }

  private fun openGitHubGet(url: String, token: String): HttpURLConnection {
    return (URL(url).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      connectTimeout = 15_000
      readTimeout = 20_000
      setRequestProperty("Accept", "application/vnd.github+json")
      setRequestProperty("User-Agent", USER_AGENT)
      if (token.isNotBlank()) {
        setRequestProperty("Authorization", "Bearer $token")
      }
    }
  }

  private fun openDownloadConnection(url: String, token: String): HttpURLConnection {
    var currentUrl = url
    repeat(5) {
      val conn =
        (URL(currentUrl).openConnection() as HttpURLConnection).apply {
          instanceFollowRedirects = false
          requestMethod = "GET"
          connectTimeout = 20_000
          readTimeout = 60_000
          setRequestProperty("User-Agent", USER_AGENT)
          // Only send GitHub auth header to GitHub API host (strip on S3/Azure signed redirect URL)
          if (token.isNotBlank() && currentUrl.contains("api.github.com", ignoreCase = true)) {
            setRequestProperty("Authorization", "Bearer $token")
          }
        }
      val code = conn.responseCode
      if (code in listOf(301, 302, 303, 307, 308)) {
        val next = conn.getHeaderField("Location")
        conn.disconnect()
        if (next.isNullOrBlank()) throw IllegalStateException("Empty redirect location")
        currentUrl = next
      } else {
        return conn
      }
    }
    throw IllegalStateException("Too many redirects")
  }

  private fun markRunNotifiedIfNew(context: Context, repoSlug: String, runId: Long): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = "${repoSlug.lowercase()}:$runId"
    val existing = prefs.getStringSet(KEY_NOTIFIED_RUNS, emptySet())?.toMutableSet() ?: mutableSetOf()
    if (existing.contains(key)) return false
    existing.add(key)
    val trimmed = if (existing.size > 120) existing.drop(existing.size - 120).toSet() else existing
    prefs.edit().putStringSet(KEY_NOTIFIED_RUNS, trimmed).apply()
    return true
  }
}
