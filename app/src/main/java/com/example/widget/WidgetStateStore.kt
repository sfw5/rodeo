package com.example.widget

import android.content.Context
import androidx.glance.appwidget.updateAll
import com.example.data.AppDatabase
import com.example.data.ApprovalStatus
import com.example.data.ArchiveRecord
import com.example.data.ArchiveStatus
import com.example.data.PendingApproval
import com.example.data.WatcherPreferences
import com.example.engine.BuildPipelineBus
import com.example.engine.FormatUtils
import com.example.engine.GitHubArtifact
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.GitHubWorkflowRun
import com.example.ui.DownloadProgressState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class WidgetRepoStage(val wire: String) {
  DOWNLOADING("downloading"),
  STAGED("staged"),
  READY("ready"),
  BUILDING("building"),
  QUEUED("queued"),
  FAILED("failed"),
  IDLE("idle");

  companion object {
    fun fromWire(value: String): WidgetRepoStage =
      entries.firstOrNull { it.wire == value } ?: IDLE
  }
}

data class RepoWidgetProgressItem(
  val repoSlug: String,
  val displayName: String,
  val runNumber: Int,
  val branch: String,
  val stage: WidgetRepoStage,
  val progressPercent: Int,
  val badgeText: String,
  val detailText: String,
  val downloadUrl: String = "",
  val assetName: String = "",
  val assetId: Long = 0L,
  val sourceType: String = "artifact",
  val versionLabel: String = "",
  val sizeBytes: Long = 0L,
  val htmlUrl: String = "",
  val stagedArchiveId: Long? = null,
  val approvalId: Long? = null,
)

data class WidgetStateSnapshot(
  val repos: List<RepoWidgetProgressItem> = emptyList(),
  val isSyncing: Boolean = false,
  val updatedAt: Long = 0L,
  val summaryText: String = "Tap Refresh to sync",
)

object WidgetStateStore {
  private const val PREFS_NAME = "widget_build_state"
  private const val KEY_SNAPSHOT_JSON = "snapshot_json"
  private const val KEY_IS_SYNCING = "is_syncing"

  @Volatile
  private var lastBroadcastProgressBucket: Map<String, Int> = emptyMap()

  private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @Volatile
  private var throttledJob: Job? = null

  fun requestThrottledDownloadBroadcast(context: Context) {
    if (throttledJob?.isActive == true) return
    val appCtx = context.applicationContext
    throttledJob =
      widgetScope.launch {
        rebuildAndBroadcast(appCtx, throttleDownloadUpdates = true)
      }
  }

  fun loadSnapshot(context: Context): WidgetStateSnapshot {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_SNAPSHOT_JSON, null)
    val isSyncing = prefs.getBoolean(KEY_IS_SYNCING, false)
    if (raw.isNullOrBlank()) {
      val cfg = WatcherPreferences(appCtx).config.value
      val slugs =
        (cfg.trackedRepos + listOf(cfg.repoUrl))
          .mapNotNull { GitHubArtifactFetcher.extractRepoSlug(it) }
          .distinctBy { it.lowercase() }
      val initialItems =
        slugs.map { slug ->
          RepoWidgetProgressItem(
            repoSlug = slug,
            displayName = slug,
            runNumber = 0,
            branch = "",
            stage = WidgetRepoStage.IDLE,
            progressPercent = 0,
            badgeText = "SYNC",
            detailText = "Tap to sync build progress",
          )
        }
      return WidgetStateSnapshot(
        repos = initialItems,
        isSyncing = isSyncing,
        updatedAt = 0L,
        summaryText =
          if (initialItems.isEmpty()) "Add repos in Watcher"
          else "${initialItems.size} repo(s) · Tap to check",
      )
    }

    return runCatching {
      val root = JSONObject(raw)
      val arr = root.optJSONArray("repos") ?: JSONArray()
      val items =
        buildList {
          for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(
              RepoWidgetProgressItem(
                repoSlug = o.optString("repoSlug"),
                displayName = o.optString("displayName"),
                runNumber = o.optInt("runNumber", 0),
                branch = o.optString("branch"),
                stage = WidgetRepoStage.fromWire(o.optString("stage")),
                progressPercent = o.optInt("progressPercent", 0).coerceIn(0, 100),
                badgeText = o.optString("badgeText", "0%"),
                detailText = o.optString("detailText"),
                downloadUrl = o.optString("downloadUrl"),
                assetName = o.optString("assetName"),
                assetId = o.optLong("assetId", 0L),
                sourceType = o.optString("sourceType", "artifact"),
                versionLabel = o.optString("versionLabel"),
                sizeBytes = o.optLong("sizeBytes", 0L),
                htmlUrl = o.optString("htmlUrl"),
                stagedArchiveId = o.optLong("stagedArchiveId", -1L).takeIf { it > 0L },
                approvalId = o.optLong("approvalId", -1L).takeIf { it > 0L },
              )
            )
          }
        }
      WidgetStateSnapshot(
        repos = items,
        isSyncing = isSyncing,
        updatedAt = root.optLong("updatedAt", 0L),
        summaryText = root.optString("summaryText", ""),
      )
    }.getOrDefault(WidgetStateSnapshot(isSyncing = isSyncing))
  }

  fun findRepoItem(context: Context, repoSlug: String): RepoWidgetProgressItem? {
    val target = GitHubArtifactFetcher.extractRepoSlug(repoSlug) ?: repoSlug
    return loadSnapshot(context).repos.firstOrNull { it.repoSlug.equals(target, ignoreCase = true) }
  }

  suspend fun setSyncingAndUpdateWidgets(context: Context, syncing: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_IS_SYNCING, syncing)
      .apply()
    runCatching { BuildProgressGlanceWidget().updateAll(appCtx) }
  }

  suspend fun rebuildAndBroadcast(
    context: Context,
    throttleDownloadUpdates: Boolean = false,
  ) {
    val appCtx = context.applicationContext
    val snapshot =
      withContext(Dispatchers.IO) {
        val cfg = WatcherPreferences(appCtx).config.value
        val dao = AppDatabase.getInstance(appCtx).watcherDao()
        val archives = dao.getAllArchives()
        val approvals = dao.getAllApprovals()
        val runs = BuildPipelineBus.workflowRuns.value
        val artifacts = BuildPipelineBus.githubArtifacts.value
        val downloads = BuildPipelineBus.downloadHistory.value
        val existing = loadSnapshot(appCtx)

        val slugs =
          (cfg.trackedRepos + listOf(cfg.repoUrl))
            .mapNotNull { GitHubArtifactFetcher.extractRepoSlug(it) }
            .distinctBy { it.lowercase() }

        buildSnapshot(
          trackedSlugs = slugs,
          runs = runs,
          artifacts = artifacts,
          downloads = downloads,
          archives = archives,
          approvals = approvals,
          previousSnapshot = existing,
          isSyncing = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_IS_SYNCING, false),
        )
      }

    if (throttleDownloadUpdates) {
      val bucketMap =
        snapshot.repos.associate { it.repoSlug.lowercase() to (it.progressPercent / 8) * 8 + it.stage.ordinal * 1000 }
      if (bucketMap == lastBroadcastProgressBucket) return
      lastBroadcastProgressBucket = bucketMap
    } else {
      lastBroadcastProgressBucket =
        snapshot.repos.associate { it.repoSlug.lowercase() to (it.progressPercent / 8) * 8 + it.stage.ordinal * 1000 }
    }

    saveSnapshot(appCtx, snapshot)
    runCatching { BuildProgressGlanceWidget().updateAll(appCtx) }
  }

  internal fun buildSnapshot(
    trackedSlugs: List<String>,
    runs: List<GitHubWorkflowRun>,
    artifacts: List<GitHubArtifact>,
    downloads: List<DownloadProgressState>,
    archives: List<ArchiveRecord>,
    approvals: List<PendingApproval>,
    previousSnapshot: WidgetStateSnapshot?,
    isSyncing: Boolean,
  ): WidgetStateSnapshot {
    val previousBySlug =
      previousSnapshot?.repos?.associateBy { it.repoSlug.lowercase() }.orEmpty()

    val items =
      trackedSlugs.map { slug ->
        val slugKey = slug.lowercase()
        val activeDl =
          downloads.firstOrNull {
            !it.isComplete &&
              !it.isFailed &&
              (it.repoSlug.equals(slug, ignoreCase = true) ||
                it.id.contains(slug, ignoreCase = true))
          }
        val latestRun =
          runs
            .filter { it.repoSlug.equals(slug, ignoreCase = true) }
            .maxByOrNull { it.updatedAt }
        val latestSuccessArtifact =
          artifacts
            .filter { art ->
              art.repoSlug.equals(slug, ignoreCase = true) &&
                (art.sourceType == "release" ||
                  art.workflowConclusion.equals("success", ignoreCase = true) ||
                  art.workflowConclusion.isBlank())
            }
            .maxByOrNull { it.createdAt }
        val prev = previousBySlug[slugKey]

        val runNum = latestRun?.runNumber ?: latestSuccessArtifact?.runNumber ?: prev?.runNumber ?: 0
        val branch = latestRun?.headBranch?.ifBlank { prev?.branch.orEmpty() }
          ?: latestSuccessArtifact?.branch?.ifBlank { prev?.branch.orEmpty() }
          ?: prev?.branch.orEmpty()
        val htmlUrl = latestRun?.htmlUrl?.ifBlank { prev?.htmlUrl.orEmpty() }
          ?: latestSuccessArtifact?.htmlUrl?.ifBlank { prev?.htmlUrl.orEmpty() }
          ?: prev?.htmlUrl.orEmpty()
        val dlUrl = latestSuccessArtifact?.downloadUrl?.ifBlank { prev?.downloadUrl.orEmpty() }
          ?: prev?.downloadUrl.orEmpty()
        val assetName = latestSuccessArtifact?.name?.ifBlank { prev?.assetName.orEmpty() }
          ?: prev?.assetName.orEmpty()
        val assetId = latestSuccessArtifact?.id ?: prev?.assetId ?: 0L
        val sourceType = latestSuccessArtifact?.sourceType ?: prev?.sourceType ?: "artifact"
        val versionLabel = latestSuccessArtifact?.version
          ?: latestRun?.versionLabel
          ?: prev?.versionLabel.orEmpty()
        val sizeBytes = latestSuccessArtifact?.sizeInBytes ?: prev?.sizeBytes ?: 0L

        val matchingApproval =
          approvals.firstOrNull { app ->
            val appSlug = GitHubArtifactFetcher.extractRepoSlug(app.title) ?: app.title
            appSlug.equals(slug, ignoreCase = true) &&
              (assetName.isBlank() || app.assetName.equals(assetName, ignoreCase = true)) &&
              (versionLabel.isBlank() || app.version.equals(versionLabel, ignoreCase = true))
          }

        val matchingArchive =
          archives.firstOrNull { rec ->
            rec.status == ArchiveStatus.STAGED.name &&
              rec.sourceLabel.contains(slug, ignoreCase = true) &&
              (assetName.isBlank() ||
                rec.zipFileName.contains(assetName.substringBeforeLast("."), ignoreCase = true))
          }

        val isAlreadyStaged =
          matchingArchive != null || matchingApproval?.status == ApprovalStatus.APPROVED.name

        when {
          activeDl != null -> {
            val pct = (activeDl.progress * 100f).toInt().coerceIn(0, 99)
            RepoWidgetProgressItem(
              repoSlug = slug,
              displayName = slug,
              runNumber = runNum,
              branch = branch,
              stage = WidgetRepoStage.DOWNLOADING,
              progressPercent = pct,
              badgeText = "DL $pct%",
              detailText = "${activeDl.statusLabel} · ${activeDl.artifactName}",
              downloadUrl = dlUrl,
              assetName = assetName,
              assetId = assetId,
              sourceType = sourceType,
              versionLabel = versionLabel,
              sizeBytes = sizeBytes,
              htmlUrl = htmlUrl,
              stagedArchiveId = matchingArchive?.id,
              approvalId = matchingApproval?.id,
            )
          }

          latestRun != null && latestRun.isRunning -> {
            val stage =
              if (latestRun.status.equals("queued", ignoreCase = true)) WidgetRepoStage.QUEUED
              else WidgetRepoStage.BUILDING
            val pct = latestRun.progressPercent.coerceIn(0, 99)
            val runTag = if (runNum > 0) "#$runNum " else ""
            val branchTag = if (branch.isNotBlank()) "$branch · " else ""
            val stepText = latestRun.progressDetail.ifBlank {
              if (stage == WidgetRepoStage.QUEUED) "Queued" else "Building…"
            }
            RepoWidgetProgressItem(
              repoSlug = slug,
              displayName = slug,
              runNumber = runNum,
              branch = branch,
              stage = stage,
              progressPercent = pct,
              badgeText = "$pct%",
              detailText = "$runTag$branchTag$stepText",
              downloadUrl = dlUrl,
              assetName = assetName,
              assetId = assetId,
              sourceType = sourceType,
              versionLabel = versionLabel,
              sizeBytes = sizeBytes,
              htmlUrl = htmlUrl,
              stagedArchiveId = matchingArchive?.id,
              approvalId = matchingApproval?.id,
            )
          }

          latestRun != null && latestRun.isFailed -> {
            val runTag = if (runNum > 0) "#$runNum " else ""
            val conc = latestRun.conclusion.ifBlank { "failed" }
            RepoWidgetProgressItem(
              repoSlug = slug,
              displayName = slug,
              runNumber = runNum,
              branch = branch,
              stage = WidgetRepoStage.FAILED,
              progressPercent = 0,
              badgeText = "FAIL",
              detailText = "${runTag}Build $conc · Tap to refresh",
              downloadUrl = dlUrl,
              assetName = assetName,
              assetId = assetId,
              sourceType = sourceType,
              versionLabel = versionLabel,
              sizeBytes = sizeBytes,
              htmlUrl = htmlUrl,
              stagedArchiveId = matchingArchive?.id,
              approvalId = matchingApproval?.id,
            )
          }

          isAlreadyStaged -> {
            val apkText =
              matchingArchive?.let { "${it.apkCount} APK${if (it.apkCount == 1) "" else "s"}" }
                ?: "Staged"
            val runTag = if (runNum > 0) "#$runNum · " else ""
            RepoWidgetProgressItem(
              repoSlug = slug,
              displayName = slug,
              runNumber = runNum,
              branch = branch,
              stage = WidgetRepoStage.STAGED,
              progressPercent = 100,
              badgeText = "100%",
              detailText = "$runTag$apkText ready · Tap for Termux / Inspect",
              downloadUrl = dlUrl,
              assetName = assetName,
              assetId = assetId,
              sourceType = sourceType,
              versionLabel = versionLabel,
              sizeBytes = sizeBytes,
              htmlUrl = htmlUrl,
              stagedArchiveId = matchingArchive?.id,
              approvalId = matchingApproval?.id,
            )
          }

          (latestRun != null && latestRun.isSucceeded) || latestSuccessArtifact != null -> {
            val runTag = if (runNum > 0) "#$runNum · " else ""
            val sizeTag = if (sizeBytes > 0L) " (${FormatUtils.formatBytes(sizeBytes)})" else ""
            val actionHint =
              if (dlUrl.isNotBlank()) "Tap to download$sizeTag"
              else "100% passed · Tap to sync"
            RepoWidgetProgressItem(
              repoSlug = slug,
              displayName = slug,
              runNumber = runNum,
              branch = branch,
              stage = WidgetRepoStage.READY,
              progressPercent = 100,
              badgeText = "100%",
              detailText = "$runTag$actionHint",
              downloadUrl = dlUrl,
              assetName = assetName,
              assetId = assetId,
              sourceType = sourceType,
              versionLabel = versionLabel,
              sizeBytes = sizeBytes,
              htmlUrl = htmlUrl,
              stagedArchiveId = null,
              approvalId = matchingApproval?.id,
            )
          }

          prev != null && prev.stage != WidgetRepoStage.IDLE -> prev

          else -> {
            RepoWidgetProgressItem(
              repoSlug = slug,
              displayName = slug,
              runNumber = 0,
              branch = "",
              stage = WidgetRepoStage.IDLE,
              progressPercent = 0,
              badgeText = "0%",
              detailText = "Tap to check build status",
            )
          }
        }
      }

    val readyCount = items.count { it.stage == WidgetRepoStage.STAGED || it.stage == WidgetRepoStage.READY }
    val buildingCount = items.count {
      it.stage == WidgetRepoStage.BUILDING || it.stage == WidgetRepoStage.QUEUED || it.stage == WidgetRepoStage.DOWNLOADING
    }
    val failedCount = items.count { it.stage == WidgetRepoStage.FAILED }
    val summary =
      when {
        items.isEmpty() -> "No repos tracked"
        else ->
          buildList {
            add("${items.size} repo${if (items.size == 1) "" else "s"}")
            if (buildingCount > 0) add("$buildingCount active")
            if (readyCount > 0) add("$readyCount at 100%")
            if (failedCount > 0) add("$failedCount failed")
          }.joinToString(" · ")
      }

    return WidgetStateSnapshot(
      repos = items,
      isSyncing = isSyncing,
      updatedAt = System.currentTimeMillis(),
      summaryText = summary,
    )
  }

  private fun saveSnapshot(context: Context, snapshot: WidgetStateSnapshot) {
    val root = JSONObject().apply {
      put("updatedAt", snapshot.updatedAt)
      put("summaryText", snapshot.summaryText)
      val arr = JSONArray()
      snapshot.repos.forEach { item ->
        arr.put(
          JSONObject().apply {
            put("repoSlug", item.repoSlug)
            put("displayName", item.displayName)
            put("runNumber", item.runNumber)
            put("branch", item.branch)
            put("stage", item.stage.wire)
            put("progressPercent", item.progressPercent)
            put("badgeText", item.badgeText)
            put("detailText", item.detailText)
            put("downloadUrl", item.downloadUrl)
            put("assetName", item.assetName)
            put("assetId", item.assetId)
            put("sourceType", item.sourceType)
            put("versionLabel", item.versionLabel)
            put("sizeBytes", item.sizeBytes)
            put("htmlUrl", item.htmlUrl)
            put("stagedArchiveId", item.stagedArchiveId ?: -1L)
            put("approvalId", item.approvalId ?: -1L)
          }
        )
      }
      put("repos", arr)
    }

    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_SNAPSHOT_JSON, root.toString())
      .apply()
  }
}
