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
import com.example.engine.ApkPackageInstaller
import com.example.engine.FormatUtils
import com.example.engine.ZipExtractionEngine
import android.content.Intent
import android.content.pm.PackageManager
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class WidgetRepoStage(val wire: String, val sortRank: Int) {
  DOWNLOADING("downloading", 0),
  STAGED("staged", 1),
  READY("ready", 2),
  FAILED("failed", 3),
  BUILDING("building", 4),
  QUEUED("queued", 5),
  INSTALLED("installed", 6),
  IDLE("idle", 7);

  companion object {
    fun fromWire(value: String): WidgetRepoStage =
      entries.firstOrNull { it.wire == value } ?: IDLE
  }
}

enum class InstallSource(val wire: String, val label: String) {
  GITHUB("github", "GitHub"),
  EXPORTS("exports", "Exports"),
  UNKNOWN("unknown", "Unknown");

  companion object {
    fun fromWire(value: String?): InstallSource =
      entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: UNKNOWN
  }
}

data class InstalledViaRecord(
  val displayName: String,
  val packageName: String,
  val source: InstallSource,
  val versionName: String = "",
  val versionCode: Long = 0L,
  val installedAtMs: Long = 0L,
  val runNumber: Int = 0,
  val apkSha256: String = "",
  val apkFileName: String = "",
  val isUpdate: Boolean = false,
)

data class RepoWidgetItem(
  val repoSlug: String,
  val runId: Long = 0L,
  val runNumber: Int = 0,
  val branch: String = "",
  val workflowTitle: String = "",
  val stage: WidgetRepoStage = WidgetRepoStage.IDLE,
  val progressPercent: Int = 0,
  val badgeText: String = "0%",
  val detailText: String = "Tap Sync to check builds",
  val downloadUrl: String = "",
  val assetName: String = "",
  val sizeBytes: Long = 0L,
  val htmlUrl: String = "",
  val stagedFolderPath: String = "",
  val stagedApkPath: String = "",
  val stagedApkCount: Int = 0,
  val apkPackageName: String = "",
  val apkVersionName: String = "",
  val apkVersionCode: Long = 0L,
  val artifactId: Long = 0L,
  val apkSha256: String = "",
  val artifactDigestSha256: String = "",
  val installedAtMs: Long = 0L,
  val installedRunNumber: Int = 0,
  val isInstalledOnDevice: Boolean = false,
  val installedVersionCode: Long = 0L,
  val installedVersionName: String = "",
  val installedApkSha256: String = "",
  val runUpdatedAtMs: Long = 0L,
  val installedVia: InstallSource = InstallSource.UNKNOWN,
) {
  val isSameApkAsInstalled: Boolean
    get() =
      isInstalledOnDevice &&
        apkSha256.isNotBlank() &&
        installedApkSha256.isNotBlank() &&
        apkSha256.equals(installedApkSha256, ignoreCase = true)

  val isInstalledNewerThanCandidate: Boolean
    get() =
      isInstalledOnDevice &&
        apkVersionCode > 0L &&
        installedVersionCode > 0L &&
        installedVersionCode > apkVersionCode

  val isEffectivelyInstalled: Boolean
    get() =
      stage == WidgetRepoStage.INSTALLED ||
        ((isSameApkAsInstalled || isInstalledNewerThanCandidate) && (stage == WidgetRepoStage.STAGED || stage == WidgetRepoStage.READY))
}

data class DeviceInstallRunStatus(
  val isInstalled: Boolean,
  val installedRunNumber: Int,
  val packageName: String,
  val versionCode: Long = 0L,
  val versionName: String = "",
  val apkSha256: String = "",
  val lastUpdateTime: Long = 0L,
  val installedVia: InstallSource = InstallSource.UNKNOWN,
)

data class RunComparison(
  val label: String,
  val deltaText: String,
  val isUpToDate: Boolean,
  val isBehind: Boolean,
)

data class WidgetSnapshot(
  val repos: List<RepoWidgetItem> = emptyList(),
  val isSyncing: Boolean = false,
  val updatedAt: Long = 0L,
  val lastError: String? = null,
) {
  val readyToInstallCount: Int
    get() = repos.count { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank() }

  val readyToDownloadCount: Int
    get() = repos.count { !it.isEffectivelyInstalled && it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }

  val activeCount: Int
    get() = repos.count {
      it.stage == WidgetRepoStage.BUILDING ||
        it.stage == WidgetRepoStage.QUEUED ||
        it.stage == WidgetRepoStage.DOWNLOADING
    }

  val failedCount: Int
    get() = repos.count { it.stage == WidgetRepoStage.FAILED }

  val installedCount: Int
    get() = repos.count { it.isEffectivelyInstalled }

  val summaryText: String
    get() =
      when {
        repos.isEmpty() -> "No repos tracked"
        isSyncing -> "Syncing ${repos.size} repo(s)…"
        else ->
          buildList {
            if (readyToInstallCount > 0) add("$readyToInstallCount ready to install")
            if (activeCount > 0) add("$activeCount building")
            if (readyToDownloadCount > 0) add("$readyToDownloadCount to download")
            if (failedCount > 0) add("$failedCount failed")
            if (isEmpty()) add("${repos.size} repo${if (repos.size == 1) "" else "s"} up to date")
          }.joinToString(" · ")
      }
}

data class WidgetConfig(
  val trackedRepos: List<String> = emptyList(),
  val githubToken: String = "",
  val notificationsEnabled: Boolean = true,
  val autoWatchEnabled: Boolean = true,
  val autoDownloadEnabled: Boolean = true,
  val autoInstallEnabled: Boolean = true,
  val confirmBeforeInstall: Boolean = false,
  val pollIntervalSeconds: Int = 30,
  val repoVariantPrefs: Map<String, String> = emptyMap(),
  val webDashboardEnabled: Boolean = false,
)

data class DiscoveredRepo(
  val repoSlug: String,
  val pushedAt: String = "",
  val isPrivate: Boolean = false,
  val defaultBranch: String = "",
  val htmlUrl: String = "",
)

data class PendingInstall(
  val repoSlug: String,
  val packageName: String,
  val runNumber: Int,
  val versionName: String,
  val expectedSha256: String,
  val prevLastUpdateTime: Long,
  val startedAtMs: Long,
  val expectedVersionCode: Long = 0L,
  val isReinstall: Boolean = false,
  val installSource: InstallSource = InstallSource.UNKNOWN,
  val apkFileName: String = "",
)

data class InstallConfirmation(
  val repoSlug: String,
  val packageName: String,
  val runNumber: Int,
  val versionName: String,
  val installedAtMs: Long,
  val isUpdate: Boolean = false,
  val installedVia: InstallSource = InstallSource.UNKNOWN,
  val apkFileName: String = "",
  val apkSha256: String = "",
  val versionCode: Long = 0L,
)

sealed interface AssistantEvent {
  data class BuildStarted(
    val repoSlug: String,
    val runNumber: Int = 0,
    val branch: String = "",
    val workflowTitle: String = "",
    val startedAtMs: Long = System.currentTimeMillis(),
    val htmlUrl: String = "",
    val source: InstallSource = InstallSource.GITHUB,
    val activityId: String = "",
  ) : AssistantEvent

  data class ReadyForAutoInstall(
    val repoSlug: String,
    val apkPath: String,
    val folderPath: String,
    val runNumber: Int,
    val forceInstall: Boolean = false,
  ) : AssistantEvent

  data class PackageInstalled(
    val repoSlug: String,
    val packageName: String,
    val runNumber: Int = 0,
    val versionName: String = "",
    val isUpdate: Boolean = false,
    val installedVia: InstallSource = InstallSource.UNKNOWN,
    val apkFileName: String = "",
    val apkSha256: String = "",
    val versionCode: Long = 0L,
  ) : AssistantEvent

  data class DownloadFailed(
    val repoSlug: String,
    val message: String,
  ) : AssistantEvent

  data class InstallNotCompleted(
    val repoSlug: String,
    val message: String,
  ) : AssistantEvent

  data class InstallSignatureMismatch(
    val repoSlug: String,
    val packageName: String,
    val apkPath: String,
    val installedCertPrefix: String,
    val apkCertPrefix: String,
    val message: String,
  ) : AssistantEvent
}

object WidgetSyncEngine {
  private const val PREFS_NAME = "build_progress_widget_prefs"
  private const val KEY_REPOS = "tracked_repos"
  private const val KEY_REPOS_SEEDED = "repos_seeded_from_asset"
  private const val KEY_TOKEN = "github_token"
  private const val KEY_NOTIFS = "notifications_enabled"
  private const val KEY_AUTO_WATCH = "auto_watch_enabled"
  private const val KEY_AUTO_DOWNLOAD = "auto_download_enabled"
  private const val KEY_AUTO_INSTALL = "auto_install_enabled"
  private const val KEY_CONFIRM_BEFORE_INSTALL = "confirm_before_install"
  private const val KEY_AUTO_PIPELINE_DEFAULTS_V2 = "auto_pipeline_defaults_v2"
  private const val KEY_POLL_INTERVAL = "poll_interval_seconds"
  private const val KEY_WEB_DASHBOARD_ENABLED = "web_dashboard_enabled"
  private const val KEY_SNAPSHOT = "snapshot_json"
  private const val KEY_PENDING_INSTALL = "pending_install_json"
  private const val KEY_PENDING_INSTALLS_MAP = "pending_installs_map_json"
  private const val KEY_NOTIFIED_RUNS = "notified_runs"
  private const val KEY_NOTIFIED_STARTED_RUNS = "notified_started_runs"
  private const val KEY_NOTIFIED_STAGED_RUNS = "notified_staged_runs"
  private const val KEY_NOTIFIED_INSTALLED_RUNS = "notified_installed_runs"
  private const val KEY_AUTO_DOWNLOADED_RUNS = "auto_downloaded_runs"
  private const val KEY_NO_APK_RUNS = "no_apk_runs"
  private const val KEY_INSTALLED_RUNS = "installed_runs_json"
  private const val KEY_INSTALLED_SOURCES = "installed_sources_json"
  private const val KEY_REPO_VARIANT_PREFS = "repo_variant_prefs_json"
  private const val KEY_SELF_REPO_SLUG = "self_repo_slug"
  private const val DEFAULT_SELF_REPO_SLUG = "sfw5/rodeo"
  private const val KEY_SAF_TREE_URI = "saf_output_tree_uri"
  private const val TOKEN_MIRROR_FILE = ".gh_token_store"
  private const val USER_AGENT = "GitHubAssistant-Android/1.0"
  private const val MAX_EXTRACT_MB = 512
  private const val DOWNLOAD_RETRY_COOLDOWN_MS = 10L * 60L * 1000L

  private val syncMutex = Mutex()
  private val pendingInstallMutex = Mutex()
  private val activeDownloads = ConcurrentHashMap.newKeySet<String>()
  private val failedDownloadAtMs = ConcurrentHashMap<String, Long>()
  private val attemptedAutoInstallKeys = ConcurrentHashMap.newKeySet<String>()
  private val recentPackageInstalledAtMs = ConcurrentHashMap<String, Long>()
  private val discoveredRepoPackageCache = ConcurrentHashMap<String, String>()
  private val _liveSnapshot = MutableStateFlow(WidgetSnapshot())
  val liveSnapshot: StateFlow<WidgetSnapshot> = _liveSnapshot.asStateFlow()

  private val _events = MutableSharedFlow<AssistantEvent>(extraBufferCapacity = 16)
  val events: SharedFlow<AssistantEvent> = _events.asSharedFlow()

  fun clearPackageInstalledCooldownsForTest() {
    recentPackageInstalledAtMs.clear()
  }

  private fun emitPackageInstalledDeduped(event: AssistantEvent.PackageInstalled): Boolean {
    val key =
      "${event.packageName.trim().lowercase()}:${event.versionCode}:${event.apkSha256.trim().lowercase()}:${event.runNumber}"
    val now = System.currentTimeMillis()
    val prev = recentPackageInstalledAtMs[key]
    if (prev != null && (now - prev) in 0L until 15_000L) {
      return false
    }
    if (recentPackageInstalledAtMs.size > 64) {
      recentPackageInstalledAtMs.entries.removeIf { (_, ts) -> now - ts > 60_000L }
    }
    recentPackageInstalledAtMs[key] = now
    _events.tryEmit(event)
    return true
  }

  fun loadConfig(context: Context): WidgetConfig {
    val appCtx = context.applicationContext
    restoreConfigAndTokenIfMissing(appCtx)
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val rawRepos = prefs.getString(KEY_REPOS, "") ?: ""
    var repos =
      rawRepos.split("\n").mapNotNull { extractRepoSlug(it) }.distinctBy { it.lowercase() }
    if (repos.isEmpty() && !prefs.getBoolean(KEY_REPOS_SEEDED, false)) {
      val seeded =
        runCatching {
          appCtx.assets.open("repos.conf").bufferedReader(Charsets.UTF_8).use {
            SharedRepoSync.parseReposConf(it.readText())
          }
        }.getOrDefault(emptyList())
      if (seeded.isNotEmpty()) {
        repos = seeded
        prefs.edit()
          .putString(KEY_REPOS, seeded.joinToString("\n"))
          .putBoolean(KEY_REPOS_SEEDED, true)
          .apply()
      }
    }
    var storedToken = normalizeToken(prefs.getString(KEY_TOKEN, "") ?: "")
    if (storedToken.isBlank()) {
      val mirrored = readTokenMirror(appCtx)
      if (mirrored.isNotBlank()) {
        storedToken = mirrored
        prefs.edit().putString(KEY_TOKEN, mirrored).commit()
      }
    }
    if (!prefs.getBoolean(KEY_AUTO_PIPELINE_DEFAULTS_V2, false)) {
      prefs.edit()
        .putBoolean(KEY_AUTO_WATCH, true)
        .putBoolean(KEY_AUTO_DOWNLOAD, true)
        .putBoolean(KEY_AUTO_INSTALL, true)
        .putBoolean(KEY_CONFIRM_BEFORE_INSTALL, false)
        .putBoolean(KEY_AUTO_PIPELINE_DEFAULTS_V2, true)
        .commit()
    }
    return WidgetConfig(
      trackedRepos = repos,
      githubToken = storedToken,
      notificationsEnabled = prefs.getBoolean(KEY_NOTIFS, true),
      autoWatchEnabled = prefs.getBoolean(KEY_AUTO_WATCH, true),
      autoDownloadEnabled = prefs.getBoolean(KEY_AUTO_DOWNLOAD, true),
      autoInstallEnabled = prefs.getBoolean(KEY_AUTO_INSTALL, true),
      confirmBeforeInstall = prefs.getBoolean(KEY_CONFIRM_BEFORE_INSTALL, false),
      pollIntervalSeconds = prefs.getInt(KEY_POLL_INTERVAL, 30).coerceIn(15, 300),
      repoVariantPrefs = loadRepoVariantPrefs(appCtx),
      webDashboardEnabled = prefs.getBoolean(KEY_WEB_DASHBOARD_ENABLED, false),
    )
  }

  fun loadRepoVariantPrefs(context: Context): Map<String, String> {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_REPO_VARIANT_PREFS, "{}") ?: "{}"
    return runCatching {
      val obj = JSONObject(raw)
      buildMap {
        val keys = obj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          val v = obj.optString(k).trim().lowercase(Locale.US)
          if (v == "debug" || v == "release") {
            put(k.lowercase(Locale.US), v)
          }
        }
      }
    }.getOrDefault(emptyMap())
  }

  fun saveRepoVariantPref(context: Context, repoSlug: String, variant: String) {
    val cleanSlug = repoSlug.trim().lowercase(Locale.US)
    if (cleanSlug.isBlank()) return
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val obj =
      runCatching { JSONObject(prefs.getString(KEY_REPO_VARIANT_PREFS, "{}") ?: "{}") }
        .getOrDefault(JSONObject())
    val norm = variant.trim().lowercase(Locale.US)
    if (norm == "debug" || norm == "release") {
      obj.put(cleanSlug, norm)
    } else {
      obj.remove(cleanSlug)
    }
    prefs.edit().putString(KEY_REPO_VARIANT_PREFS, obj.toString()).commit()
    backupConfigAndToken(appCtx)
  }

  private const val EXTERNAL_TOKEN_BACKUP_NAME = "archive_watcher_token_backup.txt"
  private const val EXTERNAL_CONFIG_BACKUP_NAME = "archive_watcher_config_backup.json"

  private fun getBackupDir(appCtx: Context): File {
    return runCatching { appCtx.getExternalFilesDir(null) }.getOrNull() ?: appCtx.filesDir
  }

  private fun readExternalTokenBackup(appCtx: Context): String {
    return runCatching {
      val dir = getBackupDir(appCtx)
      val file = File(dir, EXTERNAL_TOKEN_BACKUP_NAME)
      if (!file.exists() || !file.isFile) ""
      else normalizeToken(file.readText(Charsets.UTF_8))
    }.getOrDefault("")
  }

  private fun writeExternalTokenBackup(appCtx: Context, cleanToken: String) {
    runCatching {
      val dir = getBackupDir(appCtx)
      val target = File(dir, EXTERNAL_TOKEN_BACKUP_NAME)
      if (cleanToken.isBlank()) {
        if (target.exists()) target.delete()
      } else {
        target.writeText(cleanToken, Charsets.UTF_8)
      }
    }
  }

  fun backupConfigAndToken(context: Context) {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val token = prefs.getString(KEY_TOKEN, "").orEmpty()
    writeExternalTokenBackup(appCtx, token)
    runCatching {
      val dir = getBackupDir(appCtx)
      val configFile = File(dir, EXTERNAL_CONFIG_BACKUP_NAME)
      val json =
        JSONObject().apply {
          put("token", token)
          put("repos", prefs.getString(KEY_REPOS, ""))
          put("notifs", prefs.getBoolean(KEY_NOTIFS, true))
          put("autoWatch", prefs.getBoolean(KEY_AUTO_WATCH, true))
          put("autoDownload", prefs.getBoolean(KEY_AUTO_DOWNLOAD, true))
          put("autoInstall", prefs.getBoolean(KEY_AUTO_INSTALL, true))
          put("confirmBeforeInstall", prefs.getBoolean(KEY_CONFIRM_BEFORE_INSTALL, false))
          put("pollInterval", prefs.getInt(KEY_POLL_INTERVAL, 30))
          put("repoVariantPrefs", prefs.getString(KEY_REPO_VARIANT_PREFS, "{}"))
        }
      configFile.writeText(json.toString(), Charsets.UTF_8)
    }
  }

  fun restoreConfigAndTokenIfMissing(context: Context) {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val currentToken = normalizeToken(prefs.getString(KEY_TOKEN, "").orEmpty())
    val currentRepos = prefs.getString(KEY_REPOS, "").orEmpty()
    val currentVariantPrefs = prefs.getString(KEY_REPO_VARIANT_PREFS, "").orEmpty()

    if (currentToken.isBlank()) {
      var restored = readTokenMirror(appCtx)
      if (restored.isBlank()) {
        restored = readExternalTokenBackup(appCtx)
      }
      if (restored.isBlank()) {
        val configFile = File(getBackupDir(appCtx), EXTERNAL_CONFIG_BACKUP_NAME)
        if (configFile.exists() && configFile.isFile) {
          restored =
            runCatching {
              normalizeToken(JSONObject(configFile.readText(Charsets.UTF_8)).optString("token", ""))
            }.getOrDefault("")
        }
      }
      if (restored.isNotBlank()) {
        prefs.edit().putString(KEY_TOKEN, restored).commit()
        writeTokenMirror(appCtx, restored)
        writeExternalTokenBackup(appCtx, restored)
      }
    }

    if (currentRepos.isBlank() || currentVariantPrefs.isBlank() || currentVariantPrefs == "{}") {
      runCatching {
        val configFile = File(getBackupDir(appCtx), EXTERNAL_CONFIG_BACKUP_NAME)
        if (configFile.exists() && configFile.isFile) {
          val parsed = JSONObject(configFile.readText(Charsets.UTF_8))
          val editor = prefs.edit()
          var modified = false
          if (currentRepos.isBlank()) {
            val savedRepos = parsed.optString("repos", "")
            if (savedRepos.isNotBlank()) {
              editor.putString(KEY_REPOS, savedRepos).putBoolean(KEY_REPOS_SEEDED, true)
              modified = true
            }
          }
          if (currentVariantPrefs.isBlank() || currentVariantPrefs == "{}") {
            val savedVariants = parsed.optString("repoVariantPrefs", "")
            if (savedVariants.isNotBlank() && savedVariants != "{}") {
              editor.putString(KEY_REPO_VARIANT_PREFS, savedVariants)
              modified = true
            }
          }
          if (modified) editor.commit()
        }
      }
    }
  }

  private fun readTokenMirror(appCtx: Context): String {
    return runCatching {
      val file = File(appCtx.filesDir, TOKEN_MIRROR_FILE)
      if (!file.exists() || !file.isFile) ""
      else normalizeToken(file.readText(Charsets.UTF_8))
    }.getOrDefault("")
  }

  private fun writeTokenMirror(appCtx: Context, cleanToken: String) {
    runCatching {
      val target = File(appCtx.filesDir, TOKEN_MIRROR_FILE)
      if (cleanToken.isBlank()) {
        if (target.exists()) target.delete()
      } else {
        val tmp = File(appCtx.filesDir, "$TOKEN_MIRROR_FILE.tmp")
        tmp.writeText(cleanToken, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
          target.writeText(cleanToken, Charsets.UTF_8)
          tmp.delete()
        }
      }
    }
  }

  internal fun parseIsoTimestampMs(raw: String?): Long {
    val clean = raw?.trim().orEmpty()
    if (clean.isBlank()) return 0L
    val normalized =
      clean
        .replace(Regex("""\.\d+Z$"""), "Z")
        .replace(Regex("""([+-]\d\d):(\d\d)$"""), "$1$2")
    val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssZ")
    for (pattern in patterns) {
      val parsed =
        runCatching {
          java.text.SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
          }.parse(normalized)?.time
        }.getOrNull()
      if (parsed != null && parsed > 0L) return parsed
    }
    return 0L
  }

  private fun formatShortVersion(versionName: String, versionCode: Long): String {
    val cleanName = versionName.trim()
    return when {
      cleanName.isNotBlank() && versionCode > 0L -> "v$cleanName ($versionCode)"
      cleanName.isNotBlank() -> "v$cleanName"
      versionCode > 0L -> "v$versionCode"
      else -> ""
    }
  }

  private fun shortShaTag(sha: String): String =
    normalizeSha256Digest(sha).take(8).uppercase(Locale.US)

  fun extractArtifactVariant(assetName: String): String {
    val lower = assetName.trim().lowercase()
    return when {
      lower.contains("debug") && !lower.contains("release") -> "debug"
      lower.contains("release") && !lower.contains("debug") -> "release"
      else -> ""
    }
  }

  internal data class InstalledRecord(
    val runNumber: Int,
    val packageName: String,
    val apkSha256: String,
    val variant: String,
    val artifactId: Long,
    val zipSha256: String,
    val artifactDigestSha256: String,
    val updatedAtMs: Long,
  )

  internal data class Sha256InstallMatch(
    val matched: Boolean,
    val packageName: String,
    val installedApkSha256: String,
    val installedAtMs: Long,
    val matchedRunNumber: Int,
  )

  fun normalizeSha256Digest(raw: String?): String {
    val trimmed = raw?.trim()?.lowercase(Locale.US).orEmpty()
    val hex =
      if (trimmed.startsWith("sha256:")) trimmed.removePrefix("sha256:").trim()
      else trimmed
    return if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) hex else ""
  }

  private fun loadInstalledRecord(context: Context, repoSlug: String): InstalledRecord? {
    if (repoSlug.isBlank()) return null
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val rec = root.optJSONObject(repoSlug.lowercase(Locale.US)) ?: return null
    return InstalledRecord(
      runNumber = rec.optInt("runNumber", 0),
      packageName = rec.optString("packageName"),
      apkSha256 = normalizeSha256Digest(rec.optString("sha256")),
      variant = rec.optString("variant"),
      artifactId = rec.optLong("artifactId", 0L),
      zipSha256 = normalizeSha256Digest(rec.optString("zipSha256")),
      artifactDigestSha256 = normalizeSha256Digest(rec.optString("artifactDigestSha256")),
      updatedAtMs = rec.optLong("updatedAtMs", 0L),
    )
  }

  internal fun matchesInstalledBySha256(
    liveInstalledApkSha256: String?,
    recorded: InstalledRecord?,
    candidateArtifactId: Long,
    candidateDigestSha256: String,
    candidateApkSha256: String = "",
    localStagedApkSha256: String = "",
  ): Boolean {
    val liveSha = normalizeSha256Digest(liveInstalledApkSha256)
    if (liveSha.isBlank()) return false

    // 1. Direct APK SHA-256 comparison against live installed sourceDir
    val normCandApk = normalizeSha256Digest(candidateApkSha256)
    if (normCandApk.isNotBlank() && normCandApk == liveSha) return true

    val normLocalStaged = normalizeSha256Digest(localStagedApkSha256)
    if (normLocalStaged.isNotBlank() && normLocalStaged == liveSha) return true

    // 2. Remote artifact SHA-256 digest matches live installed APK directly (raw .apk artifact)
    val normCandDigest = normalizeSha256Digest(candidateDigestSha256)
    if (normCandDigest.isNotBlank() && normCandDigest == liveSha) return true

    // 3. Recorded installed artifact proof: live device APK SHA-256 MUST still match recorded APK SHA-256
    if (recorded == null) return false
    val normRecApk = normalizeSha256Digest(recorded.apkSha256)
    if (normRecApk.isBlank() || normRecApk != liveSha) return false

    val normRecZip = normalizeSha256Digest(recorded.zipSha256)
    val normRecDigest = normalizeSha256Digest(recorded.artifactDigestSha256)

    // 3a. Candidate GitHub artifact digest equals the installed build's ZIP SHA-256 or recorded digest
    if (normCandDigest.isNotBlank()) {
      if (normRecZip.isNotBlank() && normCandDigest == normRecZip) return true
      if (normRecDigest.isNotBlank() && normCandDigest == normRecDigest) return true
    }

    // 3b. No conflicting remote digest: same artifactId whose installed APK SHA-256 still matches device
    val hasConflictingDigest =
      normCandDigest.isNotBlank() &&
        ((normRecZip.isNotBlank() && normCandDigest != normRecZip) ||
          (normRecDigest.isNotBlank() && normCandDigest != normRecDigest))
    if (!hasConflictingDigest && candidateArtifactId > 0L && recorded.artifactId == candidateArtifactId) {
      return true
    }

    return false
  }

  internal fun checkInstalledMatchBySha256(
    context: Context,
    repoSlug: String,
    packageHint: String,
    artifactId: Long,
    artifactDigestSha256: String,
    candidateApkSha256: String = "",
    stagedApkPath: String = "",
  ): Sha256InstallMatch {
    val appCtx = context.applicationContext
    val recorded = loadInstalledRecord(appCtx, repoSlug)
    val pkg = resolvePackageHintForRepo(appCtx, repoSlug, packageHint.ifBlank { recorded?.packageName.orEmpty() })
    if (pkg.isBlank()) {
      return Sha256InstallMatch(false, "", "", 0L, 0)
    }
    val installed = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkg)
      ?: return Sha256InstallMatch(false, pkg, "", 0L, 0)
    val liveSha = normalizeSha256Digest(installed.apkSha256)
    val localStagedSha =
      stagedApkPath
        .takeIf { it.isNotBlank() }
        ?.let(::File)
        ?.takeIf { it.isFile }
        ?.let { normalizeSha256Digest(ApkPackageInstaller.computeFileSha256(it)) }
        .orEmpty()
    val matched =
      matchesInstalledBySha256(
        liveInstalledApkSha256 = liveSha,
        recorded = recorded,
        candidateArtifactId = artifactId,
        candidateDigestSha256 = artifactDigestSha256,
        candidateApkSha256 = candidateApkSha256,
        localStagedApkSha256 = localStagedSha,
      )
    return Sha256InstallMatch(
      matched = matched,
      packageName = pkg,
      installedApkSha256 = liveSha,
      installedAtMs = installed.lastUpdateTime,
      matchedRunNumber = recorded?.runNumber ?: 0,
    )
  }

  fun recordInstalledRun(
    context: Context,
    repoSlug: String,
    runNumber: Int,
    packageName: String,
    sha256: String = "",
    assetName: String = "",
    artifactId: Long = 0L,
    zipSha256: String = "",
    artifactDigestSha256: String = "",
    installSource: InstallSource = InstallSource.UNKNOWN,
  ) {
    if (repoSlug.isBlank()) return
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val key = repoSlug.lowercase()
    val prev = root.optJSONObject(key)
    val normNewSha = normalizeSha256Digest(sha256)
    val prevSha = normalizeSha256Digest(prev?.optString("sha256"))
    val apkChanged = normNewSha.isNotBlank() && prevSha.isNotBlank() && normNewSha != prevSha
    val normZipSha = normalizeSha256Digest(zipSha256)
    val normDigestSha = normalizeSha256Digest(artifactDigestSha256)
    val variant = extractArtifactVariant(assetName).ifBlank { prev?.optString("variant").orEmpty() }
    val resolvedArtifactId =
      when {
        artifactId > 0L -> artifactId
        !apkChanged -> prev?.optLong("artifactId", 0L) ?: 0L
        else -> 0L
      }
    val resolvedZipSha =
      when {
        normZipSha.isNotBlank() -> normZipSha
        !apkChanged -> normalizeSha256Digest(prev?.optString("zipSha256"))
        else -> ""
      }
    val resolvedDigestSha =
      when {
        normDigestSha.isNotBlank() -> normDigestSha
        !apkChanged -> normalizeSha256Digest(prev?.optString("artifactDigestSha256"))
        else -> ""
      }
    val prevSource = InstallSource.fromWire(prev?.optString("installedVia"))
    val resolvedSource =
      when {
        installSource != InstallSource.UNKNOWN -> installSource
        !apkChanged && prevSource != InstallSource.UNKNOWN -> prevSource
        artifactId > 0L || runNumber > 0 -> InstallSource.GITHUB
        else -> InstallSource.UNKNOWN
      }
    val obj =
      JSONObject().apply {
        put("runNumber", if (runNumber > 0) runNumber else (prev?.optInt("runNumber", 0) ?: 0))
        put("packageName", packageName.ifBlank { prev?.optString("packageName").orEmpty() })
        put("sha256", normNewSha.ifBlank { prevSha })
        if (resolvedArtifactId > 0L) put("artifactId", resolvedArtifactId)
        if (resolvedZipSha.isNotBlank()) put("zipSha256", resolvedZipSha)
        if (resolvedDigestSha.isNotBlank()) put("artifactDigestSha256", resolvedDigestSha)
        if (variant.isNotBlank()) put("variant", variant)
        if (resolvedSource != InstallSource.UNKNOWN) put("installedVia", resolvedSource.wire)
        put("updatedAtMs", System.currentTimeMillis())
      }
    root.put(key, obj)
    val editor = prefs.edit().putString(KEY_INSTALLED_RUNS, root.toString())
    val resolvedPkgForSelf = packageName.ifBlank { prev?.optString("packageName").orEmpty() }
    if (resolvedPkgForSelf.equals(appCtx.packageName, ignoreCase = true)) {
      editor.putString(KEY_SELF_REPO_SLUG, repoSlug.lowercase(Locale.US))
    }
    editor.commit()
  }

  /**
   * Detects whether [apkFile] came from a GitHub Actions workflow artifact or an AI Studio Export (.zip / Termux).
   */
  fun detectInstallSourceForApk(
    context: Context,
    apkFile: File,
    explicitSource: InstallSource = InstallSource.UNKNOWN,
  ): InstallSource {
    if (explicitSource != InstallSource.UNKNOWN) return explicitSource
    val appCtx = context.applicationContext
    val apkAbs = runCatching { apkFile.canonicalPath }.getOrDefault(apkFile.absolutePath)
    val snap = loadSnapshot(appCtx)
    if (snap.repos.any { repo ->
        repo.stagedApkPath.isNotBlank() &&
          runCatching { File(repo.stagedApkPath).canonicalPath }.getOrDefault(repo.stagedApkPath) == apkAbs
      }
    ) {
      return InstallSource.GITHUB
    }
    val lowerPath = apkAbs.lowercase(Locale.US)
    val lowerName = apkFile.name.lowercase(Locale.US)
    if (
      lowerPath.contains("/built_apks/") ||
      lowerPath.contains("/ai-studio") ||
      lowerPath.contains("/export") ||
      lowerPath.contains("/download/") ||
      lowerName.startsWith("picked_") ||
      lowerName.startsWith("export_")
    ) {
      return InstallSource.EXPORTS
    }
    val recentTermux = runCatching { com.example.engine.TermuxApkBuilder.loadRecentJobs(appCtx) }.getOrDefault(emptyList())
    if (recentTermux.any { job ->
        job.builtApkPath.isNotBlank() &&
          runCatching { File(job.builtApkPath).canonicalPath }.getOrDefault(job.builtApkPath) == apkAbs
      }
    ) {
      return InstallSource.EXPORTS
    }
    val centralDir = runCatching { ZipExtractionEngine(appCtx).getCentralOutputDir().canonicalPath }.getOrDefault("")
    if (centralDir.isNotBlank() && apkAbs.startsWith(centralDir)) {
      val matchesRepoPrefix =
        loadConfig(appCtx).trackedRepos.any { slug ->
          val repoShort = slug.substringAfter("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
          repoShort.isNotBlank() && lowerName.startsWith("${repoShort.lowercase(Locale.US)}_")
        }
      if (matchesRepoPrefix) return InstallSource.GITHUB
    }
    return InstallSource.EXPORTS
  }

  fun recordInstalledSource(context: Context, record: InstalledViaRecord) {
    if (record.packageName.isBlank()) return
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_SOURCES, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val key = record.packageName.lowercase(Locale.US)
    val obj =
      JSONObject().apply {
        put("displayName", record.displayName)
        put("packageName", record.packageName)
        put("source", record.source.wire)
        put("versionName", record.versionName)
        put("versionCode", record.versionCode)
        put("installedAtMs", record.installedAtMs)
        put("runNumber", record.runNumber)
        put("apkSha256", normalizeSha256Digest(record.apkSha256))
        put("apkFileName", record.apkFileName)
        put("isUpdate", record.isUpdate)
      }
    root.put(key, obj)
    prefs.edit().putString(KEY_INSTALLED_SOURCES, root.toString()).commit()
  }

  fun loadInstalledSourceForPackage(context: Context, packageName: String): InstalledViaRecord? {
    if (packageName.isBlank()) return null
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_SOURCES, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val obj = root.optJSONObject(packageName.lowercase(Locale.US)) ?: return null
    return InstalledViaRecord(
      displayName = obj.optString("displayName").ifBlank { packageName },
      packageName = obj.optString("packageName").ifBlank { packageName },
      source = InstallSource.fromWire(obj.optString("source")),
      versionName = obj.optString("versionName"),
      versionCode = obj.optLong("versionCode", 0L),
      installedAtMs = obj.optLong("installedAtMs", 0L),
      runNumber = obj.optInt("runNumber", 0),
      apkSha256 = normalizeSha256Digest(obj.optString("apkSha256")),
      apkFileName = obj.optString("apkFileName"),
      isUpdate = obj.optBoolean("isUpdate", false),
    )
  }

  fun resolveInstalledViaForRepo(
    context: Context,
    repoSlug: String,
    packageName: String = "",
    liveApkSha256: String = "",
  ): InstallSource {
    val appCtx = context.applicationContext
    val normLiveSha = normalizeSha256Digest(liveApkSha256)
    val resolvedPkg = packageName.ifBlank { resolvePackageHintForRepo(appCtx, repoSlug, "") }
    if (resolvedPkg.isNotBlank()) {
      val pkgRec = loadInstalledSourceForPackage(appCtx, resolvedPkg)
      if (pkgRec != null && pkgRec.source != InstallSource.UNKNOWN) {
        val shaMatchesOrEmpty =
          normLiveSha.isBlank() || pkgRec.apkSha256.isBlank() || pkgRec.apkSha256 == normLiveSha
        if (shaMatchesOrEmpty) return pkgRec.source
      }
    }
    if (repoSlug.isNotBlank()) {
      val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
      val rec = root.optJSONObject(repoSlug.lowercase(Locale.US))
      if (rec != null) {
        val recSha = normalizeSha256Digest(rec.optString("sha256"))
        val shaMatchesOrEmpty = normLiveSha.isBlank() || recSha.isBlank() || recSha == normLiveSha
        if (shaMatchesOrEmpty) {
          val explicit = InstallSource.fromWire(rec.optString("installedVia"))
          if (explicit != InstallSource.UNKNOWN) return explicit
          if (rec.optLong("artifactId", 0L) > 0L || rec.optInt("runNumber", 0) > 0) {
            return InstallSource.GITHUB
          }
        }
      }
    }
    return InstallSource.UNKNOWN
  }

  fun resolveInstalledViaDetails(
    context: Context,
    item: RepoWidgetItem,
  ): InstalledViaRecord {
    val appCtx = context.applicationContext
    val pkg = resolvePackageHintForRepo(appCtx, item.repoSlug, item.apkPackageName)
    val liveInfo = if (pkg.isNotBlank()) ApkPackageInstaller.getInstalledAppInfo(appCtx, pkg) else null
    val liveSha = normalizeSha256Digest(liveInfo?.apkSha256).ifBlank { normalizeSha256Digest(item.installedApkSha256) }
    val pkgRec = if (pkg.isNotBlank()) loadInstalledSourceForPackage(appCtx, pkg) else null
    val source =
      resolveInstalledViaForRepo(
        context = appCtx,
        repoSlug = item.repoSlug,
        packageName = pkg,
        liveApkSha256 = liveSha,
      ).takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia
    return InstalledViaRecord(
      displayName = item.repoSlug,
      packageName = pkg,
      source = source,
      versionName = liveInfo?.versionName.orEmpty().ifBlank { item.installedVersionName.ifBlank { item.apkVersionName } },
      versionCode = liveInfo?.versionCode?.takeIf { it > 0L } ?: item.installedVersionCode.takeIf { it > 0L } ?: item.apkVersionCode,
      installedAtMs = liveInfo?.lastUpdateTime?.takeIf { it > 0L } ?: item.installedAtMs.takeIf { it > 0L } ?: (pkgRec?.installedAtMs ?: 0L),
      runNumber =
        if (source == InstallSource.GITHUB) {
          item.installedRunNumber.takeIf { it > 0 } ?: item.runNumber.takeIf { it > 0 } ?: (pkgRec?.runNumber ?: 0)
        } else {
          0
        },
      apkSha256 = liveSha,
      apkFileName = pkgRec?.apkFileName.orEmpty().ifBlank { item.assetName },
    )
  }

  fun resolveInstalledViaDetails(
    context: Context,
    confirmation: InstallConfirmation,
  ): InstalledViaRecord {
    val appCtx = context.applicationContext
    val liveInfo = if (confirmation.packageName.isNotBlank()) ApkPackageInstaller.getInstalledAppInfo(appCtx, confirmation.packageName) else null
    val liveSha = normalizeSha256Digest(liveInfo?.apkSha256).ifBlank { normalizeSha256Digest(confirmation.apkSha256) }
    val source =
      confirmation.installedVia.takeIf { it != InstallSource.UNKNOWN }
        ?: resolveInstalledViaForRepo(appCtx, confirmation.repoSlug, confirmation.packageName, liveSha)
    val pkgRec = loadInstalledSourceForPackage(appCtx, confirmation.packageName)
    return InstalledViaRecord(
      displayName = confirmation.repoSlug.ifBlank { confirmation.packageName },
      packageName = confirmation.packageName,
      source = source,
      versionName = confirmation.versionName.ifBlank { liveInfo?.versionName.orEmpty() },
      versionCode = confirmation.versionCode.takeIf { it > 0L } ?: (liveInfo?.versionCode ?: 0L),
      installedAtMs = confirmation.installedAtMs.takeIf { it > 0L } ?: (liveInfo?.lastUpdateTime ?: 0L),
      runNumber = if (source == InstallSource.GITHUB) confirmation.runNumber else 0,
      apkSha256 = liveSha,
      apkFileName = confirmation.apkFileName.ifBlank { pkgRec?.apkFileName.orEmpty() },
      isUpdate = confirmation.isUpdate,
    )
  }

  internal fun loadInstalledRunPackageNames(context: Context): Set<String> {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val out = LinkedHashSet<String>()
    val keys = root.keys()
    while (keys.hasNext()) {
      val k = keys.next()
      val pkg = root.optJSONObject(k)?.optString("packageName").orEmpty().trim()
      if (pkg.isNotBlank()) out.add(pkg)
    }
    return out
  }

  internal fun resolvePackageHintForRepo(
    context: Context,
    repoSlug: String,
    explicitHint: String = "",
  ): String {
    if (explicitHint.isNotBlank()) return explicitHint
    if (repoSlug.isBlank()) return ""
    val appCtx = context.applicationContext
    val slugKey = repoSlug.lowercase(Locale.US)
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val savedPkg = root.optJSONObject(slugKey)?.optString("packageName").orEmpty()
    if (savedPkg.isNotBlank()) return savedPkg
    val savedSelfSlug = prefs.getString(KEY_SELF_REPO_SLUG, "").orEmpty()
    if (
      repoSlug.equals(DEFAULT_SELF_REPO_SLUG, ignoreCase = true) ||
      (savedSelfSlug.isNotBlank() && repoSlug.equals(savedSelfSlug, ignoreCase = true))
    ) {
      return appCtx.packageName
    }

    // Check cached discovered package (validating it is still installed)
    val cached = discoveredRepoPackageCache[slugKey]
    if (!cached.isNullOrBlank()) {
      if (ApkPackageInstaller.getInstalledAppInfo(appCtx, cached) != null) {
        return cached
      } else {
        discoveredRepoPackageCache.remove(slugKey)
      }
    }

    // Fallback 1: discover package name from any staged APK on disk for this repo
    val repoShortRaw = repoSlug.substringAfter("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
    if (repoShortRaw.isNotBlank()) {
      val diskPrefix = "${repoShortRaw}_"
      val diskPkg =
        runCatching {
          ZipExtractionEngine(appCtx).getCentralOutputDir()
            .listFiles()
            ?.filter { it.isFile && it.name.startsWith(diskPrefix, ignoreCase = true) && it.name.lowercase(Locale.US).endsWith(".apk") }
            ?.sortedByDescending { it.lastModified() }
            ?.firstNotNullOfOrNull { ApkPackageInstaller.inspectApkPackage(appCtx, it)?.packageName }
            .orEmpty()
        }.getOrDefault("")
      if (diskPkg.isNotBlank()) {
        discoveredRepoPackageCache[slugKey] = diskPkg
        return diskPkg
      }
    }

    // Fallback 2: discover matching installed launcher app via manifest <queries> (no extra permissions)
    val discoveredFromLauncher = discoverInstalledLauncherPackageForRepo(appCtx, repoSlug)
    if (discoveredFromLauncher.isNotBlank()) {
      discoveredRepoPackageCache[slugKey] = discoveredFromLauncher
      return discoveredFromLauncher
    }

    return ""
  }

  internal fun matchPackageFromCandidates(
    repoSlug: String,
    candidates: List<Pair<String, String>>,
  ): String {
    val repoToken = repoSlug.substringAfter("/").lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
    if (repoToken.length < 2 || candidates.isEmpty()) return ""

    // 1. Exact package-name segment match or exact normalized app label match
    val exactMatches =
      candidates.filter { (pkg, label) ->
        val segments = pkg.lowercase(Locale.US).split('.', '_', '-').map { it.replace(Regex("[^a-z0-9]"), "") }
        val normLabel = label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
        segments.any { it == repoToken } || (normLabel.isNotBlank() && normLabel == repoToken)
      }.map { it.first }.distinct()
    if (exactMatches.size == 1) return exactMatches.first()

    // 2. Unique substring match when repo token is sufficiently specific
    if (repoToken.length >= 4) {
      val partialMatches =
        candidates.filter { (pkg, label) ->
          val normPkg = pkg.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
          val normLabel = label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
          normPkg.contains(repoToken) || (normLabel.isNotBlank() && normLabel.contains(repoToken))
        }.map { it.first }.distinct()
      if (partialMatches.size == 1) return partialMatches.first()
    }
    return ""
  }

  private fun discoverInstalledLauncherPackageForRepo(context: Context, repoSlug: String): String {
    return runCatching {
      val pm = context.packageManager
      val categories =
        listOf(
          Intent.CATEGORY_LAUNCHER,
          Intent.CATEGORY_HOME,
          Intent.CATEGORY_INFO,
          Intent.CATEGORY_DEFAULT,
        )
      val candidates =
        categories.flatMap { category ->
          val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
          val resolveInfos =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
              @Suppress("DEPRECATION")
              pm.queryIntentActivities(intent, 0)
            }
          resolveInfos.mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm)?.toString().orEmpty() }.getOrDefault("")
            pkg to label
          }
        }.distinctBy { it.first }
      matchPackageFromCandidates(repoSlug, candidates)
    }.getOrDefault("")
  }

  internal fun resolvePreferredVariant(
    context: Context,
    repoSlug: String,
    existingAssetName: String = "",
    packageHint: String = "",
  ): String {
    val appCtx = context.applicationContext
    val explicitPref = loadRepoVariantPrefs(appCtx)[repoSlug.lowercase(Locale.US)].orEmpty()
    if (explicitPref == "debug" || explicitPref == "release") return explicitPref

    val pkg = resolvePackageHintForRepo(appCtx, repoSlug, packageHint)
    if (pkg.isNotBlank()) {
      val liveVariant = ApkPackageInstaller.getInstalledBuildVariant(appCtx, pkg)
      if (liveVariant == "debug" || liveVariant == "release") return liveVariant
    }
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val saved = root.optJSONObject(repoSlug.lowercase(Locale.US))?.optString("variant").orEmpty()
    if (saved == "debug" || saved == "release") return saved
    return extractArtifactVariant(existingAssetName)
  }

  fun resolveDeviceInstalledRun(
    context: Context,
    repoSlug: String,
    packageHint: String = "",
  ): DeviceInstallRunStatus {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_INSTALLED_RUNS, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val rec = root.optJSONObject(repoSlug.lowercase(Locale.US))
    val savedPkg = rec?.optString("packageName").orEmpty()
    val savedSha = normalizeSha256Digest(rec?.optString("sha256"))
    val savedRun = rec?.optInt("runNumber", 0) ?: 0

    val pkg = resolvePackageHintForRepo(appCtx, repoSlug, packageHint.ifBlank { savedPkg })
    if (pkg.isBlank()) {
      return DeviceInstallRunStatus(isInstalled = false, installedRunNumber = 0, packageName = "")
    }
    val installed = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkg)
      ?: return DeviceInstallRunStatus(isInstalled = false, installedRunNumber = 0, packageName = pkg)

    val liveSha = normalizeSha256Digest(installed.apkSha256)
    val shaMatched = savedSha.isNotBlank() && liveSha.isNotBlank() && savedSha == liveSha
    val resolvedRun = if (shaMatched && savedRun > 0) savedRun else 0
    val resolvedVia =
      resolveInstalledViaForRepo(
        context = appCtx,
        repoSlug = repoSlug,
        packageName = pkg,
        liveApkSha256 = liveSha,
      )
    return DeviceInstallRunStatus(
      isInstalled = true,
      installedRunNumber = resolvedRun,
      packageName = pkg,
      versionCode = installed.versionCode,
      versionName = installed.versionName,
      apkSha256 = liveSha,
      lastUpdateTime = installed.lastUpdateTime,
      installedVia = resolvedVia,
    )
  }

  fun formatInstalledDetail(
    runNumber: Int,
    installedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    versionName: String = "",
    versionCode: Long = 0L,
  ): String {
    val verLabel = formatShortVersion(versionName, versionCode)
    val prefixTag =
      when {
        verLabel.isNotBlank() -> "$verLabel · "
        runNumber > 0 -> "#$runNumber · "
        else -> ""
      }
    val ts = FormatUtils.formatInstallTimestamp(installedAtMs, nowMs)
    return if (ts.isNotBlank()) "${prefixTag}Installed $ts" else "${prefixTag}Installed on device"
  }

  fun formatUpdateAndInstallTimestamps(
    item: RepoWidgetItem,
    nowMs: Long = System.currentTimeMillis(),
    stagedApkModifiedMs: Long = 0L,
  ): String {
    val effectiveUpdateMs =
      item.runUpdatedAtMs.takeIf { it > 0L }
        ?: stagedApkModifiedMs.takeIf { it > 0L }
        ?: 0L
    val lastInstallMs =
      if (item.isInstalledOnDevice || item.stage == WidgetRepoStage.INSTALLED) {
        item.installedAtMs.takeIf { it > 0L } ?: 0L
      } else {
        0L
      }
    val updateTs = FormatUtils.formatInstallTimestamp(effectiveUpdateMs, nowMs)
    val installTs = FormatUtils.formatInstallTimestamp(lastInstallMs, nowMs)
    return buildList {
      if (updateTs.isNotBlank()) {
        val updateLabel =
          when {
            item.isEffectivelyInstalled -> "Build"
            item.stage == WidgetRepoStage.BUILDING || item.stage == WidgetRepoStage.QUEUED -> "Started"
            item.stage == WidgetRepoStage.FAILED -> "Failed"
            item.isInstalledOnDevice -> "Update"
            else -> "Built"
          }
        add("$updateLabel: $updateTs")
      }
      if (installTs.isNotBlank()) {
        add("Last install: $installTs")
      }
    }.joinToString(" · ")
  }

  private fun resolveInstalledTimestamp(
    context: Context,
    packageName: String,
    fallbackMs: Long = 0L,
  ): Long {
    val osTime =
      if (packageName.isNotBlank()) {
        ApkPackageInstaller.getInstalledAppInfo(context, packageName)?.lastUpdateTime ?: 0L
      } else {
        0L
      }
    return osTime.takeIf { it > 0L } ?: fallbackMs.takeIf { it > 0L } ?: System.currentTimeMillis()
  }

  fun formatApkVersionComparison(item: RepoWidgetItem): RunComparison? {
    val isActive =
      item.stage == WidgetRepoStage.BUILDING ||
        item.stage == WidgetRepoStage.QUEUED ||
        item.stage == WidgetRepoStage.DOWNLOADING
    val isFailed = item.stage == WidgetRepoStage.FAILED
    val hasCandidateMeta =
      item.runNumber > 0 ||
        item.apkVersionCode > 0L ||
        item.apkVersionName.isNotBlank() ||
        item.apkSha256.isNotBlank() ||
        item.downloadUrl.isNotBlank()
    if (!hasCandidateMeta && !item.isInstalledOnDevice) return null

    val installedVer =
      formatShortVersion(item.installedVersionName, item.installedVersionCode).ifBlank {
        if (item.stage == WidgetRepoStage.INSTALLED) formatShortVersion(item.apkVersionName, item.apkVersionCode)
        else ""
      }
    val apkVer = formatShortVersion(item.apkVersionName, item.apkVersionCode)
    val installedSha = shortShaTag(item.installedApkSha256)
    val candidateSha = shortShaTag(item.apkSha256.ifBlank { item.artifactDigestSha256 })
    val hasStagedApk =
      item.stagedApkPath.isNotBlank() ||
        item.apkVersionCode > 0L ||
        item.apkVersionName.isNotBlank() ||
        item.apkSha256.isNotBlank()

    // 1. Exact SHA-256 match or verified INSTALLED state
    if (item.stage == WidgetRepoStage.INSTALLED || (item.isSameApkAsInstalled && !isActive && !isFailed)) {
      val verPart = installedVer.ifBlank { apkVer }
      val shaPart = installedSha.ifBlank { shortShaTag(item.apkSha256) }
      val label =
        buildList {
          add(if (verPart.isNotBlank()) "Installed $verPart" else "Installed")
          if (shaPart.isNotBlank()) add("SHA $shaPart")
        }.joinToString(" · ")
      return RunComparison(
        label = label,
        deltaText = "Up to date",
        isUpToDate = true,
        isBehind = false,
      )
    }

    // 2. App is not installed on device yet
    if (!item.isInstalledOnDevice) {
      val targetLabel =
        apkVer.ifBlank {
          if (item.runUpdatedAtMs > 0L) "CI build (${FormatUtils.formatRelativeTime(item.runUpdatedAtMs)})"
          else "CI build"
        }
      val delta =
        when {
          isActive -> "Building"
          isFailed -> "Failed"
          else -> "New"
        }
      return RunComparison(
        label = "Not installed → $targetLabel",
        deltaText = delta,
        isUpToDate = false,
        isBehind = true,
      )
    }

    val instLabel = if (installedVer.isNotBlank()) "Installed $installedVer" else "Installed"

    // 3. Installed app while CI build is actively running or failed
    if (isActive || isFailed) {
      return RunComparison(
        label = "$instLabel → CI build",
        deltaText = if (isActive) "Building" else "Failed",
        isUpToDate = false,
        isBehind = true,
      )
    }

    // 4. Installed app vs local/staged APK (SHA-256 differs — compare real Android versionCode & SHA)
    if (hasStagedApk) {
      val candLabel = if (apkVer.isNotBlank()) "APK $apkVer" else "New APK"
      return when {
        item.apkVersionCode > 0L && item.installedVersionCode > 0L && item.apkVersionCode > item.installedVersionCode -> {
          val diff = item.apkVersionCode - item.installedVersionCode
          RunComparison(
            label = "$instLabel → $candLabel",
            deltaText = "Update (+$diff)",
            isUpToDate = false,
            isBehind = true,
          )
        }

        item.apkVersionCode > 0L && item.installedVersionCode > 0L && item.apkVersionCode < item.installedVersionCode -> {
          RunComparison(
            label = "$instLabel · $candLabel",
            deltaText = "Installed newer",
            isUpToDate = true,
            isBehind = false,
          )
        }

        item.apkVersionCode > 0L && item.installedVersionCode > 0L && item.apkVersionCode == item.installedVersionCode -> {
          val shaNote =
            if (installedSha.isNotBlank() && candidateSha.isNotBlank()) " ($installedSha ≠ $candidateSha)"
            else ""
          RunComparison(
            label = "$instLabel ≠ $candLabel$shaNote",
            deltaText = "Diff build",
            isUpToDate = false,
            isBehind = true,
          )
        }

        else -> {
          RunComparison(
            label = "$instLabel → $candLabel",
            deltaText = "Diff build",
            isUpToDate = false,
            isBehind = true,
          )
        }
      }
    }

    // 5. Installed app vs remote CI build (not downloaded yet, SHA did not match recorded CI install)
    if (item.installedAtMs > 0L && item.runUpdatedAtMs > 0L) {
      return when {
        item.installedAtMs > item.runUpdatedAtMs + 60_000L ->
          RunComparison(
            label = "$instLabel · Newer than CI",
            deltaText = "Installed newer",
            isUpToDate = true,
            isBehind = false,
          )

        item.runUpdatedAtMs > item.installedAtMs + 60_000L ->
          RunComparison(
            label = "$instLabel → Newer CI build",
            deltaText = "Update",
            isUpToDate = false,
            isBehind = true,
          )

        else ->
          RunComparison(
            label = "$instLabel → Different CI build",
            deltaText = "Diff build",
            isUpToDate = false,
            isBehind = true,
          )
      }
    }

    return RunComparison(
      label = "$instLabel → Different CI build",
      deltaText = "Update",
      isUpToDate = false,
      isBehind = true,
    )
  }

  fun formatRunComparison(item: RepoWidgetItem): RunComparison? = formatApkVersionComparison(item)

  fun saveTrackedRepos(context: Context, repos: List<String>) {
    val clean = repos.mapNotNull { extractRepoSlug(it) }.distinctBy { it.lowercase() }
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_REPOS, clean.joinToString("\n"))
      .putBoolean(KEY_REPOS_SEEDED, true)
      .commit()
    backupConfigAndToken(context)
  }

  fun recordPendingInstall(
    context: Context,
    apkFile: File,
    isReinstall: Boolean = false,
    installSource: InstallSource = InstallSource.UNKNOWN,
  ) {
    if (!apkFile.exists()) return
    val appCtx = context.applicationContext
    val pkgInfo = ApkPackageInstaller.inspectApkPackage(appCtx, apkFile) ?: return
    val sha = ApkPackageInstaller.computeFileSha256(apkFile).orEmpty()
    val prevInstalled = ApkPackageInstaller.getInstalledAppInfo(appCtx, pkgInfo.packageName)
    val snap = loadSnapshot(appCtx)
    val matchedRepo =
      snap.repos.firstOrNull {
        it.stagedApkPath.isNotBlank() && File(it.stagedApkPath).absolutePath == apkFile.absolutePath
      } ?: snap.repos.firstOrNull {
        it.apkPackageName.equals(pkgInfo.packageName, ignoreCase = true)
      } ?: snap.repos.firstOrNull {
        resolvePackageHintForRepo(appCtx, it.repoSlug, it.apkPackageName).equals(pkgInfo.packageName, ignoreCase = true)
      }
    val resolvedSource = detectInstallSourceForApk(appCtx, apkFile, installSource)
    val json =
      JSONObject().apply {
        put("repoSlug", matchedRepo?.repoSlug ?: pkgInfo.packageName)
        put("packageName", pkgInfo.packageName)
        put("runNumber", if (resolvedSource == InstallSource.GITHUB) (matchedRepo?.runNumber ?: 0) else 0)
        put("versionName", pkgInfo.versionName)
        put("expectedVersionCode", pkgInfo.versionCode)
        put("expectedSha256", sha)
        put("prevLastUpdateTime", prevInstalled?.lastUpdateTime ?: 0L)
        put("startedAtMs", System.currentTimeMillis())
        put("isReinstall", isReinstall)
        put("installSource", resolvedSource.wire)
        put("apkFileName", apkFile.name)
      }
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val mapObj =
      runCatching {
        JSONObject(prefs.getString(KEY_PENDING_INSTALLS_MAP, "{}") ?: "{}")
      }.getOrDefault(JSONObject())
    mapObj.put(pkgInfo.packageName, json)
    prefs.edit()
      .putString(KEY_PENDING_INSTALL, json.toString())
      .putString(KEY_PENDING_INSTALLS_MAP, mapObj.toString())
      .commit()
  }

  private fun parsePendingInstallJson(o: JSONObject): PendingInstall? {
    val pkg = o.optString("packageName").takeIf { it.isNotBlank() } ?: return null
    return PendingInstall(
      repoSlug = o.optString("repoSlug").ifBlank { pkg },
      packageName = pkg,
      runNumber = o.optInt("runNumber", 0),
      versionName = o.optString("versionName"),
      expectedSha256 = o.optString("expectedSha256"),
      prevLastUpdateTime = o.optLong("prevLastUpdateTime", 0L),
      startedAtMs = o.optLong("startedAtMs", 0L),
      expectedVersionCode = o.optLong("expectedVersionCode", 0L),
      isReinstall = o.optBoolean("isReinstall", false),
      installSource = InstallSource.fromWire(o.optString("installSource")),
      apkFileName = o.optString("apkFileName"),
    )
  }

  fun loadPendingInstall(context: Context, targetPackageName: String = ""): PendingInstall? {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val cleanPkg = targetPackageName.trim()
    if (cleanPkg.isNotBlank()) {
      val mapRaw = prefs.getString(KEY_PENDING_INSTALLS_MAP, null)
      if (!mapRaw.isNullOrBlank()) {
        val fromMap =
          runCatching {
            val mapObj = JSONObject(mapRaw)
            mapObj.optJSONObject(cleanPkg)?.let(::parsePendingInstallJson)
          }.getOrNull()
        if (fromMap != null) return fromMap
      }
    }
    val raw = prefs.getString(KEY_PENDING_INSTALL, null)
    if (!raw.isNullOrBlank()) {
      val single = runCatching { parsePendingInstallJson(JSONObject(raw)) }.getOrNull()
      if (single != null && (cleanPkg.isBlank() || single.packageName.equals(cleanPkg, ignoreCase = true))) {
        return single
      }
    }
    if (cleanPkg.isBlank()) {
      val mapRaw = prefs.getString(KEY_PENDING_INSTALLS_MAP, null)
      if (!mapRaw.isNullOrBlank()) {
        return runCatching {
          val mapObj = JSONObject(mapRaw)
          val keys = mapObj.keys()
          var latest: PendingInstall? = null
          while (keys.hasNext()) {
            val candidate = mapObj.optJSONObject(keys.next())?.let(::parsePendingInstallJson) ?: continue
            if (latest == null || candidate.startedAtMs >= latest.startedAtMs) {
              latest = candidate
            }
          }
          latest
        }.getOrNull()
      }
    }
    return null
  }

  fun clearPendingInstall(context: Context, targetPackageName: String = "") {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val cleanPkg = targetPackageName.trim()
    if (cleanPkg.isBlank()) {
      prefs.edit()
        .remove(KEY_PENDING_INSTALL)
        .remove(KEY_PENDING_INSTALLS_MAP)
        .commit()
      return
    }
    val editor = prefs.edit()
    val mapObj =
      runCatching {
        JSONObject(prefs.getString(KEY_PENDING_INSTALLS_MAP, "{}") ?: "{}")
      }.getOrDefault(JSONObject())
    val matchingKey = mapObj.keys().asSequence().firstOrNull { it.equals(cleanPkg, ignoreCase = true) }
    if (matchingKey != null) {
      mapObj.remove(matchingKey)
    }
    if (mapObj.length() == 0) {
      editor.remove(KEY_PENDING_INSTALLS_MAP)
    } else {
      editor.putString(KEY_PENDING_INSTALLS_MAP, mapObj.toString())
    }
    val singleRaw = prefs.getString(KEY_PENDING_INSTALL, null)
    val singlePkg = singleRaw?.let { runCatching { JSONObject(it).optString("packageName") }.getOrNull() }.orEmpty()
    if (singlePkg.isBlank() || singlePkg.equals(cleanPkg, ignoreCase = true)) {
      val replacement =
        runCatching {
          var latest: JSONObject? = null
          var latestTs = -1L
          val it = mapObj.keys()
          while (it.hasNext()) {
            val obj = mapObj.optJSONObject(it.next()) ?: continue
            val ts = obj.optLong("startedAtMs", 0L)
            if (ts >= latestTs) {
              latest = obj
              latestTs = ts
            }
          }
          latest
        }.getOrNull()
      if (replacement != null) editor.putString(KEY_PENDING_INSTALL, replacement.toString())
      else editor.remove(KEY_PENDING_INSTALL)
    }
    editor.commit()
  }

  suspend fun verifyPendingInstall(
    context: Context,
    clearOnUnverified: Boolean = true,
    targetPackageName: String = "",
  ): InstallConfirmation? = withContext(Dispatchers.IO) {
    pendingInstallMutex.withLock {
      val appCtx = context.applicationContext
      val pending = loadPendingInstall(appCtx, targetPackageName) ?: return@withLock null
      val isRecent = (System.currentTimeMillis() - pending.startedAtMs) in -5_000L..(30L * 60L * 1000L)
      if (clearOnUnverified || !isRecent) {
        clearPendingInstall(appCtx, pending.packageName)
      }

      var installed = ApkPackageInstaller.getInstalledAppInfo(appCtx, pending.packageName)
      var shaMatches = false
      var freshUpdate = false
      var versionMatchAfterStart = false
      val maxAttempts = if (clearOnUnverified) 5 else 1
      var attempts = 0
      while (attempts < maxAttempts) {
        shaMatches =
          installed != null &&
            pending.expectedSha256.isNotBlank() &&
            !installed.apkSha256.isNullOrBlank() &&
            installed.apkSha256 == pending.expectedSha256
        freshUpdate =
          installed != null &&
            installed.lastUpdateTime > pending.prevLastUpdateTime &&
            installed.lastUpdateTime >= (pending.startedAtMs - 5_000L)
        versionMatchAfterStart =
          installed != null &&
            pending.expectedVersionCode > 0L &&
            installed.versionCode == pending.expectedVersionCode &&
            installed.lastUpdateTime >= (pending.startedAtMs - 5_000L)
        if (installed != null && (shaMatches || freshUpdate || versionMatchAfterStart)) break
        if (!isRecent) break
        attempts++
        if (attempts < maxAttempts) {
          delay(200L)
          installed = ApkPackageInstaller.getInstalledAppInfo(appCtx, pending.packageName)
        }
      }

      if (installed != null && (shaMatches || freshUpdate || versionMatchAfterStart)) {
        clearPendingInstall(appCtx, pending.packageName)
        val wasUpdate = pending.prevLastUpdateTime > 0L || pending.isReinstall
        val confirmedAt = installed.lastUpdateTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val liveSha = installed.apkSha256.orEmpty().ifBlank { pending.expectedSha256 }
        val resolvedVersionName = installed.versionName.ifBlank { pending.versionName }
        val resolvedVersionCode = installed.versionCode.takeIf { it > 0L } ?: pending.expectedVersionCode
        val resolvedVia = pending.installSource
        val confirmation =
          InstallConfirmation(
            repoSlug = pending.repoSlug,
            packageName = pending.packageName,
            runNumber = pending.runNumber,
            versionName = resolvedVersionName,
            installedAtMs = confirmedAt,
            isUpdate = wasUpdate,
            installedVia = resolvedVia,
            apkFileName = pending.apkFileName,
            apkSha256 = liveSha,
            versionCode = resolvedVersionCode,
          )
        recordInstalledSource(
          context = appCtx,
          record =
            InstalledViaRecord(
              displayName = pending.repoSlug,
              packageName = pending.packageName,
              source = resolvedVia,
              versionName = resolvedVersionName,
              versionCode = resolvedVersionCode,
              installedAtMs = confirmedAt,
              runNumber = if (resolvedVia == InstallSource.GITHUB) pending.runNumber else 0,
              apkSha256 = liveSha,
              apkFileName = pending.apkFileName,
              isUpdate = wasUpdate,
            ),
        )
        val snap = loadSnapshot(appCtx)
        val updatedRepos =
          snap.repos.map { item ->
            if (item.repoSlug.equals(pending.repoSlug, ignoreCase = true) ||
              item.apkPackageName.equals(pending.packageName, ignoreCase = true) ||
              resolvePackageHintForRepo(appCtx, item.repoSlug, item.apkPackageName).equals(pending.packageName, ignoreCase = true)
            ) {
              val installedRun =
                if (resolvedVia == InstallSource.GITHUB) (item.runNumber.takeIf { it > 0 } ?: pending.runNumber)
                else 0
              val resolvedPkg = item.apkPackageName.ifBlank { pending.packageName }
              recordInstalledRun(
                context = appCtx,
                repoSlug = item.repoSlug,
                runNumber = installedRun,
                packageName = resolvedPkg,
                sha256 = liveSha,
                assetName = if (resolvedVia == InstallSource.GITHUB) item.assetName else pending.apkFileName,
                artifactId = if (resolvedVia == InstallSource.GITHUB) item.artifactId else 0L,
                artifactDigestSha256 = if (resolvedVia == InstallSource.GITHUB) item.artifactDigestSha256 else "",
                installSource = resolvedVia,
              )
              val installedCode = installed.versionCode.takeIf { it > 0L } ?: item.apkVersionCode
              val installedName = installed.versionName.ifBlank { item.apkVersionName }
              item.copy(
                stage = WidgetRepoStage.INSTALLED,
                progressPercent = 100,
                badgeText = "INSTALLED",
                detailText =
                  formatInstalledDetail(
                    runNumber = installedRun,
                    installedAtMs = confirmedAt,
                    versionName = installedName,
                    versionCode = installedCode,
                  ),
                apkPackageName = resolvedPkg,
                apkSha256 = liveSha.ifBlank { item.apkSha256 },
                apkVersionCode = installedCode,
                apkVersionName = installedName,
                installedAtMs = confirmedAt,
                installedRunNumber = installedRun,
                isInstalledOnDevice = true,
                installedVersionCode = installedCode,
                installedVersionName = installedName,
                installedApkSha256 = liveSha.ifBlank { item.installedApkSha256 },
                installedVia = resolvedVia,
              )
            } else {
              item
            }
          }
        saveAndBroadcast(appCtx, snap.copy(repos = sortReposForProductivity(updatedRepos)))
        WidgetNotificationHelper.syncAppBadgeDot(appCtx)
        val notifRunKey = confirmation.runNumber.toLong().takeIf { it > 0L } ?: confirmedAt
        val installedDetail =
          listOfNotNull(
            if (confirmation.runNumber > 0) "Run #${confirmation.runNumber}" else null,
            confirmation.versionName.takeIf { it.isNotBlank() }?.let { "v$it" },
            confirmation.packageName.takeIf { it.isNotBlank() },
          ).joinToString(" · ")
        BuildActivityStore.record(
          appCtx,
          BuildActivityEntry(
            id = "installed:${pending.repoSlug.lowercase()}:$notifRunKey",
            type = BuildActivityType.INSTALLED,
            title = pending.repoSlug,
            detail = installedDetail.ifBlank { pending.packageName },
            source = confirmation.installedVia,
            runNumber = confirmation.runNumber,
            timestampMs = confirmedAt,
          ),
        )
        if (loadConfig(appCtx).notificationsEnabled &&
          markRunIfNew(appCtx, KEY_NOTIFIED_INSTALLED_RUNS, pending.repoSlug, notifRunKey)
        ) {
          WidgetNotificationHelper.showInstalledNotification(
            context = appCtx,
            packageName = pending.packageName,
            repoSlug = pending.repoSlug,
            installedAtMs = confirmedAt,
            isUpdate = confirmation.isUpdate,
            versionName = confirmation.versionName,
          )
        }
        emitPackageInstalledDeduped(
          AssistantEvent.PackageInstalled(
            repoSlug = confirmation.repoSlug,
            packageName = confirmation.packageName,
            runNumber = confirmation.runNumber,
            versionName = confirmation.versionName,
            isUpdate = confirmation.isUpdate,
            installedVia = confirmation.installedVia,
            apkFileName = confirmation.apkFileName,
            apkSha256 = confirmation.apkSha256,
            versionCode = confirmation.versionCode,
          ),
        )
        confirmation
      } else if (!clearOnUnverified && isRecent) {
        null
      } else {
        val msg =
          if (installed != null && pending.expectedSha256.isNotBlank() && !installed.apkSha256.isNullOrBlank()) {
            "Update wasn't completed for ${pending.repoSlug} (signature mismatch or cancelled)."
          } else {
            "Install wasn't completed for ${pending.repoSlug}."
          }
        _events.tryEmit(AssistantEvent.InstallNotCompleted(pending.repoSlug, msg))
        null
      }
    }
  }

  fun notifyBuildStarted(
    context: Context,
    repoSlug: String,
    runNumber: Int = 0,
    branch: String = "",
    workflowTitle: String = "",
    startedAtMs: Long = System.currentTimeMillis(),
    progressPercent: Int = 0,
    htmlUrl: String = "",
    source: InstallSource = InstallSource.GITHUB,
    dedupeId: String = "",
  ): BuildActivityEntry {
    val appCtx = context.applicationContext
    val cleanLabel = repoSlug.trim().ifBlank { "Archive Watcher" }
    val resolvedTs = startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
    val detail =
      listOfNotNull(
        if (runNumber > 0) "Run #$runNumber" else null,
        branch.trim().ifBlank { null },
        workflowTitle.trim().ifBlank { null },
      ).joinToString(" · ").ifBlank {
        if (source == InstallSource.EXPORTS) "Compiling APK in Termux" else "Building on GitHub Actions"
      }
    val activityId =
      dedupeId.trim().ifBlank {
        "build_started:${cleanLabel.lowercase()}:${if (runNumber > 0) runNumber.toLong() else resolvedTs}"
      }
    val entry =
      BuildActivityEntry(
        id = activityId,
        type = BuildActivityType.BUILD_STARTED,
        title = cleanLabel,
        detail = detail,
        source = source,
        runNumber = runNumber,
        timestampMs = resolvedTs,
        htmlUrl = htmlUrl,
      )
    val isNew = BuildActivityStore.record(appCtx, entry)
    if (isNew && loadConfig(appCtx).notificationsEnabled) {
      WidgetNotificationHelper.showBuildStartedNotification(
        context = appCtx,
        titleLabel = cleanLabel,
        detail = detail,
        runNumber = runNumber,
        startedAtMs = resolvedTs,
        progressPercent = progressPercent,
        htmlUrl = htmlUrl,
      )
    }
    if (isNew) {
      _events.tryEmit(
        AssistantEvent.BuildStarted(
          repoSlug = cleanLabel,
          runNumber = runNumber,
          branch = branch,
          workflowTitle = workflowTitle,
          startedAtMs = resolvedTs,
          htmlUrl = htmlUrl,
          source = source,
          activityId = activityId,
        ),
      )
    }
    return entry
  }

  fun notifyInstalledFallback(context: Context, packageName: String, repoLabel: String) {
    val appCtx = context.applicationContext
    val cleanPkg = packageName.trim()
    if (cleanPkg.isBlank()) return
    val label = repoLabel.trim().ifBlank { cleanPkg }
    val installed = ApkPackageInstaller.getInstalledAppInfo(appCtx, cleanPkg)
    val installedAt = installed?.lastUpdateTime?.takeIf { it > 0L } ?: System.currentTimeMillis()
    val notifKey = installed?.versionCode?.takeIf { it > 0L } ?: installedAt
    BuildActivityStore.record(
      appCtx,
      BuildActivityEntry(
        id = "installed:${label.lowercase()}:$notifKey",
        type = BuildActivityType.INSTALLED,
        title = label,
        detail = listOfNotNull(installed?.versionName?.takeIf { it.isNotBlank() }?.let { "v$it" }, cleanPkg).joinToString(" · "),
        timestampMs = installedAt,
      ),
    )
    if (loadConfig(appCtx).notificationsEnabled &&
      markRunIfNew(appCtx, KEY_NOTIFIED_INSTALLED_RUNS, label, notifKey)
    ) {
      WidgetNotificationHelper.showInstalledNotification(
        context = appCtx,
        packageName = cleanPkg,
        repoSlug = label,
        installedAtMs = installedAt,
        isUpdate = true,
        versionName = installed?.versionName.orEmpty(),
      )
    }
    emitPackageInstalledDeduped(
      AssistantEvent.PackageInstalled(
        repoSlug = label,
        packageName = cleanPkg,
        versionName = installed?.versionName.orEmpty(),
        versionCode = installed?.versionCode ?: 0L,
        isUpdate = true,
      ),
    )
  }

  fun notifyInstallFailure(repoSlug: String, message: String) {
    _events.tryEmit(AssistantEvent.InstallNotCompleted(repoSlug, message))
  }

  fun notifySignatureMismatch(
    repoSlug: String,
    packageName: String,
    apkPath: String,
    installedCertPrefix: String,
    apkCertPrefix: String,
    message: String,
  ) {
    _events.tryEmit(
      AssistantEvent.InstallSignatureMismatch(
        repoSlug = repoSlug,
        packageName = packageName,
        apkPath = apkPath,
        installedCertPrefix = installedCertPrefix,
        apkCertPrefix = apkCertPrefix,
        message = message,
      ),
    )
  }

  fun saveToken(context: Context, rawToken: String) {
    val appCtx = context.applicationContext
    val clean = normalizeToken(rawToken)
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_TOKEN, clean)
      .commit()
    writeTokenMirror(appCtx, clean)
    backupConfigAndToken(appCtx)
  }

  fun saveNotificationsEnabled(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_NOTIFS, enabled)
      .apply()
    backupConfigAndToken(appCtx)
  }

  fun saveAutoWatchEnabled(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_WATCH, enabled)
      .commit()
    backupConfigAndToken(appCtx)
  }

  fun saveAutoDownloadEnabled(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_DOWNLOAD, enabled)
      .putBoolean(KEY_AUTO_PIPELINE_DEFAULTS_V2, true)
      .commit()
    backupConfigAndToken(appCtx)
  }

  fun saveAutoInstallEnabled(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_INSTALL, enabled)
      .putBoolean(KEY_AUTO_PIPELINE_DEFAULTS_V2, true)
      .commit()
    backupConfigAndToken(appCtx)
  }

  fun saveConfirmBeforeInstall(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_CONFIRM_BEFORE_INSTALL, enabled)
      .putBoolean(KEY_AUTO_PIPELINE_DEFAULTS_V2, true)
      .commit()
    backupConfigAndToken(appCtx)
  }

  fun savePollIntervalSeconds(context: Context, seconds: Int) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putInt(KEY_POLL_INTERVAL, seconds.coerceIn(15, 300))
      .apply()
    backupConfigAndToken(appCtx)
  }

  fun saveWebDashboardEnabled(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_WEB_DASHBOARD_ENABLED, enabled)
      .commit()
    backupConfigAndToken(appCtx)
  }

  fun loadSnapshot(context: Context): WidgetSnapshot {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_SNAPSHOT, null)
    val cfg = loadConfig(appCtx)
    val loaded =
      if (raw.isNullOrBlank()) {
        WidgetSnapshot(repos = cfg.trackedRepos.map { RepoWidgetItem(repoSlug = it) })
      } else {
        runCatching {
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
                    workflowTitle = o.optString("workflowTitle"),
                    stage = WidgetRepoStage.fromWire(o.optString("stage")),
                    progressPercent = o.optInt("progressPercent", 0).coerceIn(0, 100),
                    badgeText = o.optString("badgeText", "0%"),
                    detailText = o.optString("detailText"),
                    downloadUrl = o.optString("downloadUrl"),
                    assetName = o.optString("assetName"),
                    sizeBytes = o.optLong("sizeBytes", 0L),
                    htmlUrl = o.optString("htmlUrl"),
                    stagedFolderPath = o.optString("stagedFolderPath"),
                    stagedApkPath = o.optString("stagedApkPath"),
                    stagedApkCount = o.optInt("stagedApkCount", 0),
                    apkPackageName = o.optString("apkPackageName"),
                    apkVersionName = o.optString("apkVersionName"),
                    apkVersionCode = o.optLong("apkVersionCode", 0L),
                    artifactId = o.optLong("artifactId", 0L),
                    apkSha256 = o.optString("apkSha256"),
                    artifactDigestSha256 = o.optString("artifactDigestSha256"),
                    installedAtMs = o.optLong("installedAtMs", 0L),
                    installedRunNumber = o.optInt("installedRunNumber", 0),
                    isInstalledOnDevice = o.optBoolean("isInstalledOnDevice", false),
                    installedVersionCode = o.optLong("installedVersionCode", 0L),
                    installedVersionName = o.optString("installedVersionName"),
                    installedApkSha256 = o.optString("installedApkSha256"),
                    runUpdatedAtMs = o.optLong("runUpdatedAtMs", 0L),
                    installedVia = InstallSource.fromWire(o.optString("installedVia")),
                  ),
                )
              }
            }
          WidgetSnapshot(
            repos = sortReposForProductivity(items),
            isSyncing = root.optBoolean("isSyncing", false) && syncMutex.isLocked,
            updatedAt = root.optLong("updatedAt", 0L),
            lastError = root.optString("lastError").takeIf { it.isNotBlank() },
          )
        }.getOrDefault(WidgetSnapshot(repos = cfg.trackedRepos.map { RepoWidgetItem(repoSlug = it) }))
      }
    if (_liveSnapshot.value.updatedAt == 0L && _liveSnapshot.value.repos.isEmpty()) {
      _liveSnapshot.value = loaded
    }
    return loaded
  }

  fun saveSnapshot(context: Context, snapshot: WidgetSnapshot) {
    val appCtx = context.applicationContext
    val enrichedRepos =
      snapshot.repos.map { item ->
        if (item.isInstalledOnDevice) {
          val resolved =
            resolveInstalledViaForRepo(
              context = appCtx,
              repoSlug = item.repoSlug,
              packageName = item.apkPackageName,
              liveApkSha256 = item.installedApkSha256,
            )
          val finalSource = if (resolved != InstallSource.UNKNOWN) resolved else item.installedVia
          if (finalSource != item.installedVia) item.copy(installedVia = finalSource) else item
        } else {
          if (item.installedVia != InstallSource.UNKNOWN) item.copy(installedVia = InstallSource.UNKNOWN) else item
        }
      }
    val sortedSnap = snapshot.copy(repos = sortReposForProductivity(enrichedRepos))
    val root = JSONObject().apply {
      put("isSyncing", sortedSnap.isSyncing)
      put("updatedAt", sortedSnap.updatedAt)
      put("lastError", sortedSnap.lastError ?: "")
      val arr = JSONArray()
      sortedSnap.repos.forEach { item ->
        arr.put(
          JSONObject().apply {
            put("repoSlug", item.repoSlug)
            put("runId", item.runId)
            put("runNumber", item.runNumber)
            put("branch", item.branch)
            put("workflowTitle", item.workflowTitle)
            put("stage", item.stage.wire)
            put("progressPercent", item.progressPercent)
            put("badgeText", item.badgeText)
            put("detailText", item.detailText)
            put("downloadUrl", item.downloadUrl)
            put("assetName", item.assetName)
            put("sizeBytes", item.sizeBytes)
            put("htmlUrl", item.htmlUrl)
            put("stagedFolderPath", item.stagedFolderPath)
            put("stagedApkPath", item.stagedApkPath)
            put("stagedApkCount", item.stagedApkCount)
            put("apkPackageName", item.apkPackageName)
            put("apkVersionName", item.apkVersionName)
            put("apkVersionCode", item.apkVersionCode)
            put("artifactId", item.artifactId)
            put("apkSha256", item.apkSha256)
            put("artifactDigestSha256", item.artifactDigestSha256)
            put("installedAtMs", item.installedAtMs)
            put("installedRunNumber", item.installedRunNumber)
            put("isInstalledOnDevice", item.isInstalledOnDevice)
            put("installedVersionCode", item.installedVersionCode)
            put("installedVersionName", item.installedVersionName)
            put("installedApkSha256", item.installedApkSha256)
            put("runUpdatedAtMs", item.runUpdatedAtMs)
            if (item.installedVia != InstallSource.UNKNOWN) {
              put("installedVia", item.installedVia.wire)
            }
          },
        )
      }
      put("repos", arr)
    }
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_SNAPSHOT, root.toString())
      .apply()
    _liveSnapshot.value = sortedSnap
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

      val pipelineProvider = ComponentName(appCtx, AutoPipelineGlanceWidgetReceiver::class.java)
      val pipelinePreview = RemoteViews(appCtx.packageName, R.layout.widget_auto_pipeline_preview)
      mgr.setWidgetPreview(pipelineProvider, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN, pipelinePreview)
    }
  }

  private val NON_ANDROID_ARTIFACT_REGEX =
    Regex("""(\.(?:exe|msi|msix|bat|cmd|ps1|dmg|pkg|ipa|deb|rpm|appimage|nupkg)$|(?:^|[^a-z0-9])(?:exes?|executables?|windows|win(?:32|64|[-_ ]?(?:x64|x86|arm))?|desktop|macos|darwin|osx|linux|ubuntu|ios)(?:$|[^a-z0-9]))""")

  fun scoreArtifact(name: String, repoSlug: String = "", preferredVariant: String = ""): Int {
    val lower = name.trim().lowercase()
    val excluded = listOf(
      "log", "report", "result", "coverage", "metadata", "surefire",
      "lint", "checkstyle", "jacoco", "cache", "gradle", "trace", "bundle-tool",
      "mapping", "symbol", "proguard", "doc", "javadoc", "source", "pdb"
    )
    if (excluded.any { lower.contains(it) }) return -1
    if (lower.endsWith(".txt") || lower.endsWith(".json") || lower.endsWith(".xml") || lower.endsWith(".md")) {
      return -1
    }
    if (NON_ANDROID_ARTIFACT_REGEX.containsMatchIn(lower) && !lower.endsWith(".apk")) {
      return -1
    }

    var score = 0
    if (lower.endsWith(".apk")) score += 100
    else if (lower.contains("apk")) score += 80

    when (preferredVariant.lowercase()) {
      "debug" -> {
        if (lower.contains("debug")) score += 60
        if (lower.contains("release")) score += 10
      }
      "release" -> {
        if (lower.contains("release")) score += 60
        if (lower.contains("debug")) score += 10
      }
      else -> {
        if (lower.contains("release")) score += 30
        if (lower.contains("debug")) score += 20
      }
    }
    if (lower.contains("app")) score += 25
    if (lower.contains("launcher")) score += 35

    val repoName = repoSlug.substringAfter("/").lowercase().replace(Regex("[^a-z0-9]"), "")
    val cleanName = lower.replace(Regex("[^a-z0-9]"), "")
    if (repoName.isNotBlank() && cleanName.contains(repoName)) {
      score += 40
    }
    return score
  }

  fun isLikelyApkArtifact(name: String, repoSlug: String = ""): Boolean =
    scoreArtifact(name, repoSlug) > 0

  fun isApkArtifactName(name: String): Boolean =
    isLikelyApkArtifact(name)

  private fun artifactRunKey(repoSlug: String, runId: Long, artifactId: Long): String =
    if (artifactId > 0L) "${repoSlug.lowercase()}:$runId:$artifactId"
    else "${repoSlug.lowercase()}:$runId"

  fun hasRunBeenDownloaded(
    context: Context,
    repoSlug: String,
    runId: Long,
    artifactId: Long = 0L,
  ): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val set = prefs.getStringSet(KEY_AUTO_DOWNLOADED_RUNS, emptySet()) ?: return false
    val keyWithArtifact = artifactRunKey(repoSlug, runId, artifactId)
    if (set.contains(keyWithArtifact)) return true
    return artifactId == 0L && set.contains("${repoSlug.lowercase()}:$runId")
  }

  fun markRunDownloaded(
    context: Context,
    repoSlug: String,
    runId: Long,
    artifactId: Long = 0L,
  ) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = artifactRunKey(repoSlug, runId, artifactId)
    val existing = prefs.getStringSet(KEY_AUTO_DOWNLOADED_RUNS, emptySet())?.toMutableSet() ?: mutableSetOf()
    existing.add(key)
    val trimmed = if (existing.size > 150) existing.drop(existing.size - 150).toSet() else existing
    prefs.edit().putStringSet(KEY_AUTO_DOWNLOADED_RUNS, trimmed).apply()
  }

  private fun isNoApkRun(context: Context, repoSlug: String, runId: Long, artifactId: Long): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = artifactRunKey(repoSlug, runId, artifactId)
    return prefs.getStringSet(KEY_NO_APK_RUNS, emptySet())?.contains(key) == true
  }

  private fun markNoApkRun(context: Context, repoSlug: String, runId: Long, artifactId: Long) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = artifactRunKey(repoSlug, runId, artifactId)
    val existing = prefs.getStringSet(KEY_NO_APK_RUNS, emptySet())?.toMutableSet() ?: mutableSetOf()
    existing.add(key)
    val trimmed = if (existing.size > 150) existing.drop(existing.size - 150).toSet() else existing
    prefs.edit().putStringSet(KEY_NO_APK_RUNS, trimmed).apply()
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
      compareBy<RepoWidgetItem> {
        if (it.isEffectivelyInstalled) WidgetRepoStage.INSTALLED.sortRank else it.stage.sortRank
      }.thenBy { it.repoSlug.lowercase() },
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

  suspend fun discoverGitHubRepos(
    token: String,
    limit: Int = 50,
  ): Result<List<DiscoveredRepo>> = withContext(Dispatchers.IO) {
    val clean = normalizeToken(token)
    if (clean.isBlank()) {
      return@withContext Result.success(emptyList())
    }
    runCatching {
      val perPage = limit.coerceIn(10, 100)
      val body =
        getJson(
          "https://api.github.com/user/repos?per_page=$perPage&sort=pushed&direction=desc&affiliation=owner,collaborator,organization_member",
          clean,
        )
      val arr = JSONArray(body)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val slug = obj.optString("full_name").takeIf { it.isNotBlank() } ?: continue
          add(
            DiscoveredRepo(
              repoSlug = slug,
              pushedAt = obj.optString("pushed_at"),
              isPrivate = obj.optBoolean("private", false),
              defaultBranch = obj.optString("default_branch"),
              htmlUrl = obj.optString("html_url"),
            ),
          )
        }
      }
    }
  }

  suspend fun syncIfStale(
    context: Context,
    minIntervalMs: Long = 60_000L,
  ): WidgetSnapshot = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val cfg = loadConfig(appCtx)
    if (cfg.trackedRepos.isEmpty()) {
      return@withContext loadSnapshot(appCtx)
    }
    val snap = reconcileWithDevicePackages(appCtx)
    val ageMs = System.currentTimeMillis() - snap.updatedAt
    val now = System.currentTimeMillis()
    val hasPendingDownload =
      cfg.autoDownloadEnabled &&
        snap.repos.any {
          it.stage == WidgetRepoStage.READY &&
            it.downloadUrl.isNotBlank() &&
            !isNoApkRun(appCtx, it.repoSlug, it.runId, it.artifactId) &&
            !isInDownloadCooldown(it.repoSlug, it.runId, it.artifactId, now)
        }
    val hasPendingStagedInstall =
      cfg.autoInstallEnabled &&
        !cfg.confirmBeforeInstall &&
        snap.repos.any {
          !it.isEffectivelyInstalled &&
            it.stage == WidgetRepoStage.STAGED &&
            it.stagedApkPath.isNotBlank() &&
            File(it.stagedApkPath).exists()
        }
    if (snap.updatedAt == 0L || ageMs >= minIntervalMs || snap.activeCount > 0 || hasPendingDownload || hasPendingStagedInstall) {
      syncAllRepos(appCtx, allowAutoDownload = true)
    } else {
      snap
    }
  }

  private fun downloadCooldownKey(repoSlug: String, runId: Long, artifactId: Long): String =
    "${repoSlug.lowercase()}:$runId:$artifactId"

  private fun isInDownloadCooldown(
    repoSlug: String,
    runId: Long,
    artifactId: Long,
    nowMs: Long = System.currentTimeMillis(),
  ): Boolean {
    val failedAt = failedDownloadAtMs[downloadCooldownKey(repoSlug, runId, artifactId)] ?: return false
    return (nowMs - failedAt) < DOWNLOAD_RETRY_COOLDOWN_MS
  }

  suspend fun syncAllRepos(
    context: Context,
    allowAutoDownload: Boolean = true,
  ): WidgetSnapshot = withContext(Dispatchers.IO) {
    syncMutex.withLock {
      val appCtx = context.applicationContext
      val cfg = loadConfig(appCtx)
      val prev = loadSnapshot(appCtx)
      if (cfg.trackedRepos.isEmpty()) {
        val empty = WidgetSnapshot(repos = emptyList(), isSyncing = false, updatedAt = System.currentTimeMillis())
        saveAndBroadcast(appCtx, empty)
        return@withLock empty
      }

      saveAndBroadcast(appCtx, prev.copy(isSyncing = true, lastError = null))

      val prevBySlug = prev.repos.associateBy { it.repoSlug.lowercase() }
      val updatedItems = mutableListOf<RepoWidgetItem>()
      val toAutoDownload = mutableListOf<RepoWidgetItem>()
      var firstError: String? = null

      for (slug in cfg.trackedRepos) {
        val existing = prevBySlug[slug.lowercase()]
        val result = runCatching { fetchRepoItem(appCtx, slug, cfg.githubToken, existing) }
        result.onSuccess { item ->
          updatedItems.add(item)
          if (
            (item.stage == WidgetRepoStage.BUILDING || item.stage == WidgetRepoStage.QUEUED) &&
            item.runId > 0L &&
            markRunIfNew(appCtx, KEY_NOTIFIED_STARTED_RUNS, slug, item.runId)
          ) {
            notifyBuildStarted(
              context = appCtx,
              repoSlug = slug,
              runNumber = item.runNumber,
              branch = item.branch,
              workflowTitle = item.workflowTitle.ifBlank {
                if (item.stage == WidgetRepoStage.QUEUED) "Queued on GitHub" else "Building APK"
              },
              startedAtMs = item.runUpdatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
              progressPercent = item.progressPercent,
              htmlUrl = item.htmlUrl,
              source = InstallSource.GITHUB,
              dedupeId = "build_started:${slug.lowercase()}:${item.runId}",
            )
          } else if (item.stage == WidgetRepoStage.FAILED && item.runId > 0L) {
            BuildActivityStore.record(
              appCtx,
              BuildActivityEntry(
                id = "build_failed:${slug.lowercase()}:${item.runId}",
                type = BuildActivityType.BUILD_FAILED,
                title = slug,
                detail = listOfNotNull(
                  if (item.runNumber > 0) "Run #${item.runNumber}" else null,
                  item.branch.ifBlank { null },
                  item.detailText.ifBlank { "Build failed" },
                ).joinToString(" · "),
                source = InstallSource.GITHUB,
                runNumber = item.runNumber,
                timestampMs = item.runUpdatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                htmlUrl = item.htmlUrl,
              ),
            )
          }
          if (
            item.stage == WidgetRepoStage.READY &&
            item.downloadUrl.isNotBlank() &&
            item.runId > 0L &&
            !isNoApkRun(appCtx, slug, item.runId, item.artifactId)
          ) {
            val stagedExists = item.stagedApkPath.isNotBlank() && File(item.stagedApkPath).exists()
            val shouldDownload =
              (!hasRunBeenDownloaded(appCtx, slug, item.runId, item.artifactId) || !stagedExists) &&
                !isInDownloadCooldown(slug, item.runId, item.artifactId)
            BuildActivityStore.record(
              appCtx,
              BuildActivityEntry(
                id = "build_complete:${slug.lowercase()}:${item.runId}",
                type = BuildActivityType.BUILD_COMPLETE,
                title = slug,
                detail = listOfNotNull(
                  if (item.runNumber > 0) "Run #${item.runNumber}" else null,
                  item.branch.ifBlank { null },
                  "APK ready",
                ).joinToString(" · "),
                source = InstallSource.GITHUB,
                runNumber = item.runNumber,
                timestampMs = item.runUpdatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                htmlUrl = item.htmlUrl,
              ),
            )
            if (cfg.notificationsEnabled && markRunIfNew(appCtx, KEY_NOTIFIED_RUNS, slug, item.runId)) {
              WidgetNotificationHelper.showBuildSuccessfulNotification(appCtx, item)
            }
            if (allowAutoDownload && cfg.autoDownloadEnabled && shouldDownload) {
              toAutoDownload.add(item)
            }
          }
        }.onFailure { err ->
          if (firstError == null) firstError = "$slug: ${err.message ?: "Sync failed"}"
          updatedItems.add(
            existing?.copy(detailText = "Offline / sync error · Tap to retry")
              ?: RepoWidgetItem(repoSlug = slug, detailText = "Sync failed · Tap to retry"),
          )
        }
      }

      // Merge against the latest snapshot so installs completed while network calls were in flight aren't clobbered
      val latestSnap = loadSnapshot(appCtx)
      val latestBySlug = latestSnap.repos.associateBy { it.repoSlug.lowercase() }
      val mergedItems =
        updatedItems.map { fetched ->
          val slugKey = fetched.repoSlug.lowercase()
          val latest = latestBySlug[slugKey]
          val before = prevBySlug[slugKey]
          val installedDuringSync =
            latest != null &&
              latest.stage == WidgetRepoStage.INSTALLED &&
              (before == null ||
                before.stage != WidgetRepoStage.INSTALLED ||
                latest.installedAtMs > before.installedAtMs ||
                !latest.installedApkSha256.equals(before.installedApkSha256, ignoreCase = true))
          if (installedDuringSync && latest != null && fetched.stage != WidgetRepoStage.INSTALLED) {
            val sameCandidate =
              (latest.runId > 0L && latest.runId == fetched.runId) ||
                (latest.apkVersionCode > 0L && fetched.apkVersionCode > 0L && latest.apkVersionCode >= fetched.apkVersionCode) ||
                (latest.installedApkSha256.isNotBlank() &&
                  fetched.artifactDigestSha256.isNotBlank() &&
                  latest.installedApkSha256.equals(fetched.artifactDigestSha256, ignoreCase = true)) ||
                (fetched.runUpdatedAtMs > 0L && latest.installedAtMs >= fetched.runUpdatedAtMs)
            if (sameCandidate) latest else fetched
          } else {
            fetched
          }
        }
      val syncedSnap =
        WidgetSnapshot(
          repos = sortReposForProductivity(mergedItems),
          isSyncing = false,
          updatedAt = System.currentTimeMillis(),
          lastError = firstError,
        )
      saveAndBroadcast(appCtx, syncedSnap)

      // Process queued auto-downloads right after status refresh
      for (item in toAutoDownload) {
        downloadAndExtractRepo(appCtx, item.repoSlug, triggerAutoInstall = cfg.autoInstallEnabled)
      }

      // Also automatically install any already-staged APKs when hands-free auto-install is enabled
      if (cfg.autoInstallEnabled && !cfg.confirmBeforeInstall) {
        val currentSnap = loadSnapshot(appCtx)
        for (item in currentSnap.repos) {
          if (!item.isEffectivelyInstalled &&
            item.stage == WidgetRepoStage.STAGED &&
            item.stagedApkPath.isNotBlank()
          ) {
            val stagedFile = File(item.stagedApkPath)
            if (stagedFile.exists() && stagedFile.isFile) {
              attemptAutoInstall(
                context = appCtx,
                apkFile = stagedFile,
                displayLabel = item.repoSlug,
                installSource = InstallSource.GITHUB,
              )
            }
          }
        }
      }

      val finalSnap = reconcileWithDevicePackages(appCtx)
      WidgetNotificationHelper.syncAppBadgeDot(appCtx)
      finalSnap
    }
  }

  fun resetAutoInstallAttemptsForTest() {
    attemptedAutoInstallKeys.clear()
  }

  fun clearAutoInstallAttemptForPath(apkPath: String) {
    if (apkPath.isBlank()) return
    val canonical = runCatching { File(apkPath).canonicalPath }.getOrDefault(apkPath)
    attemptedAutoInstallKeys.removeIf { key ->
      key.startsWith("$canonical:") || key.startsWith("$apkPath:")
    }
  }

  /**
   * Automatically commits a PackageInstaller session with zero confirmation prompts when
   * hands-free auto-install is active. Deduplicates per unique APK file so a single build
   * is never launched twice in a loop.
   */
  fun attemptAutoInstall(
    context: Context,
    apkFile: File,
    displayLabel: String,
    installSource: InstallSource = InstallSource.UNKNOWN,
    forceInstall: Boolean = false,
  ): Boolean {
    if (!apkFile.exists() || !apkFile.isFile) return false
    val appCtx = context.applicationContext
    val dedupeKey =
      "${runCatching { apkFile.canonicalPath }.getOrDefault(apkFile.absolutePath)}:${apkFile.length()}:${apkFile.lastModified()}"
    if (!forceInstall && !attemptedAutoInstallKeys.add(dedupeKey)) {
      return false
    }
    if (forceInstall) {
      attemptedAutoInstallKeys.add(dedupeKey)
    }
    if (!ApkPackageInstaller.canInstallPackages(appCtx)) {
      attemptedAutoInstallKeys.remove(dedupeKey)
      return false
    }
    val parsed = ApkPackageInstaller.inspectApkPackage(appCtx, apkFile)
    if (parsed != null) {
      val stagedSha = ApkPackageInstaller.computeFileSha256(apkFile).orEmpty()
      if (ApkPackageInstaller.isStagedApkCurrentlyInstalled(
          context = appCtx,
          packageName = parsed.packageName,
          requiredVersionCode = parsed.versionCode,
          requiredVersionName = parsed.versionName,
          stagedApkSha256 = stagedSha,
          stagedApkFile = apkFile,
        )
      ) {
        return false
      }
    }
    val installed = parsed?.packageName?.let { ApkPackageInstaller.getInstalledAppInfo(appCtx, it) }
    val cleanLabel = displayLabel.trim().ifBlank { parsed?.packageName ?: apkFile.nameWithoutExtension }
    when (val compat = ApkPackageInstaller.checkInstallCompatibility(appCtx, apkFile)) {
      is com.example.engine.InstallCompatibility.SignatureMismatch -> {
        notifySignatureMismatch(
          repoSlug = cleanLabel,
          packageName = compat.packageName,
          apkPath = apkFile.absolutePath,
          installedCertPrefix = compat.installedCertPrefix,
          apkCertPrefix = compat.apkCertPrefix,
          message = compat.message,
        )
        WidgetNotificationHelper.showSignatureMismatchNotification(
          context = appCtx,
          apkFile = apkFile,
          displayLabel = cleanLabel,
          packageName = compat.packageName,
          message = compat.message,
        )
        return false
      }
      is com.example.engine.InstallCompatibility.VersionDowngrade -> {
        return false
      }
      com.example.engine.InstallCompatibility.Compatible -> Unit
    }

    val resolvedSource = detectInstallSourceForApk(appCtx, apkFile, installSource)
    recordPendingInstall(
      context = appCtx,
      apkFile = apkFile,
      isReinstall = installed != null,
      installSource = resolvedSource,
    )
    return when (
      val result =
        ApkPackageInstaller.launchPackageInstaller(
          context = appCtx,
          apkFile = apkFile,
          repoLabel = cleanLabel,
          allowViewFallback = false,
        )
    ) {
      com.example.engine.InstallLaunchResult.Launched -> true
      com.example.engine.InstallLaunchResult.PermissionRequired -> {
        clearPendingInstall(appCtx, parsed?.packageName.orEmpty())
        attemptedAutoInstallKeys.remove(dedupeKey)
        false
      }
      is com.example.engine.InstallLaunchResult.SignatureMismatch -> {
        clearPendingInstall(appCtx, result.packageName)
        notifySignatureMismatch(
          repoSlug = cleanLabel,
          packageName = result.packageName,
          apkPath = apkFile.absolutePath,
          installedCertPrefix = result.installedCertPrefix,
          apkCertPrefix = result.apkCertPrefix,
          message = result.message,
        )
        WidgetNotificationHelper.showSignatureMismatchNotification(
          context = appCtx,
          apkFile = apkFile,
          displayLabel = cleanLabel,
          packageName = result.packageName,
          message = result.message,
        )
        false
      }
      is com.example.engine.InstallLaunchResult.Error -> {
        clearPendingInstall(appCtx, parsed?.packageName.orEmpty())
        attemptedAutoInstallKeys.remove(dedupeKey)
        notifyInstallFailure(cleanLabel, result.message)
        false
      }
    }
  }

  fun cancelDownload(context: Context, repoSlug: String): Boolean {
    val appCtx = context.applicationContext
    val dlKey = repoSlug.lowercase(Locale.US)
    val wasActive = activeDownloads.remove(dlKey)
    val snap = loadSnapshot(appCtx)
    val updatedRepos = snap.repos.map { r ->
      if (r.repoSlug.equals(repoSlug, ignoreCase = true)) {
        r.copy(
          stage = WidgetRepoStage.IDLE,
          badgeText = "",
          progressPercent = 0,
          detailText = "Cancelled",
        )
      } else r
    }
    saveSnapshot(appCtx, snap.copy(repos = updatedRepos))
    WidgetNotificationHelper.cancelRepoNotification(appCtx, repoSlug)
    WidgetNotificationHelper.syncAppBadgeDot(appCtx)
    return wasActive
  }

  suspend fun downloadAndExtractRepo(
    context: Context,
    repoSlug: String,
    triggerAutoInstall: Boolean = loadConfig(context).autoInstallEnabled,
    forceInstall: Boolean = false,
    forceNotify: Boolean = false,
    onProgressText: ((String) -> Unit)? = null,
  ): RepoWidgetItem? = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val dlKey = repoSlug.lowercase()
    if (!activeDownloads.add(dlKey)) {
      return@withContext null
    }
    try {
      val cfg = loadConfig(appCtx)
      val snap = loadSnapshot(appCtx)
      val item =
        snap.repos.firstOrNull { it.repoSlug.equals(repoSlug, ignoreCase = true) }
          ?: return@withContext null
      if (item.stage == WidgetRepoStage.BUILDING || item.stage == WidgetRepoStage.QUEUED) {
        val msg = "Newer build in progress for $repoSlug — download paused"
        _events.tryEmit(AssistantEvent.DownloadFailed(repoSlug, msg))
        return@withContext null
      }
      if (item.downloadUrl.isBlank()) {
        val msg = "No downloadable artifact URL for $repoSlug"
        _events.tryEmit(AssistantEvent.DownloadFailed(repoSlug, msg))
        return@withContext null
      }

      val cooldownKey = downloadCooldownKey(item.repoSlug, item.runId, item.artifactId)
      if (forceInstall) {
        failedDownloadAtMs.remove(cooldownKey)
      }

      val engine = ZipExtractionEngine(appCtx)
      val repoShort = item.repoSlug.substringAfter("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
      val runPrefix = buildRunPrefix(repoShort, item.runNumber, item.artifactId)

      // Pre-download SHA-256 verification: never download if live installed APK already matches this build
      val localDiskApk =
        if (item.runNumber > 0 && item.artifactId > 0L) {
          val prefix = "${runPrefix}_"
          val existingApks =
            engine.getCentralOutputDir().listFiles()
              ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.lowercase(Locale.US).endsWith(".apk") }
              .orEmpty()
          ApkPackageInstaller.pickBestApkFromFiles(existingApks)
        } else {
          null
        }
      val candidateStagedPath =
        item.stagedApkPath.takeIf { it.isNotBlank() && File(it).isFile }
          ?: localDiskApk?.absolutePath.orEmpty()
      val preDownloadMatch =
        checkInstalledMatchBySha256(
          context = appCtx,
          repoSlug = item.repoSlug,
          packageHint = item.apkPackageName,
          artifactId = item.artifactId,
          artifactDigestSha256 = item.artifactDigestSha256,
          candidateApkSha256 =
            if (item.runNumber > 0 && item.artifactId > 0L) item.apkSha256 else "",
          stagedApkPath = candidateStagedPath,
        )
      if (preDownloadMatch.matched) {
        failedDownloadAtMs.remove(cooldownKey)
        val resolvedPkg = item.apkPackageName.ifBlank { preDownloadMatch.packageName }
        val resolvedInstalledAt =
          resolveInstalledTimestamp(appCtx, resolvedPkg, preDownloadMatch.installedAtMs.takeIf { it > 0L } ?: item.installedAtMs)
        recordInstalledRun(
          context = appCtx,
          repoSlug = item.repoSlug,
          runNumber = item.runNumber,
          packageName = resolvedPkg,
          sha256 = preDownloadMatch.installedApkSha256,
          assetName = item.assetName,
          artifactId = item.artifactId,
          artifactDigestSha256 = item.artifactDigestSha256,
        )
        val installedInfo = ApkPackageInstaller.getInstalledAppInfo(appCtx, resolvedPkg)
        val installedCode = installedInfo?.versionCode ?: item.installedVersionCode
        val installedName = installedInfo?.versionName.orEmpty().ifBlank { item.installedVersionName }
        val installedItem =
          item.copy(
            stage = WidgetRepoStage.INSTALLED,
            progressPercent = 100,
            badgeText = "INSTALLED",
            detailText =
              formatInstalledDetail(
                runNumber = item.runNumber,
                installedAtMs = resolvedInstalledAt,
                versionName = installedName,
                versionCode = installedCode,
              ),
            stagedApkPath = candidateStagedPath,
            apkPackageName = resolvedPkg,
            apkSha256 = preDownloadMatch.installedApkSha256.ifBlank { item.apkSha256 },
            installedAtMs = resolvedInstalledAt,
            installedRunNumber = item.runNumber.takeIf { it > 0 } ?: preDownloadMatch.matchedRunNumber,
            isInstalledOnDevice = true,
            installedVersionCode = installedCode,
            installedVersionName = installedName,
            installedApkSha256 = preDownloadMatch.installedApkSha256.ifBlank { item.installedApkSha256 },
          )
        updateRepoItem(appCtx, installedItem)
        markRunDownloaded(appCtx, item.repoSlug, item.runId, item.artifactId)
        onProgressText?.invoke("${item.repoSlug} already installed (SHA-256 verified)")
        return@withContext installedItem
      }

      updateRepoItem(
        appCtx,
        item.copy(
          stage = WidgetRepoStage.DOWNLOADING,
          progressPercent = 2,
          badgeText = "DL 2%",
          detailText = "Downloading ${item.assetName.ifBlank { "build artifact" }}…",
        ),
      )
      WidgetNotificationHelper.syncAppBadgeDot(appCtx)
      onProgressText?.invoke("Downloading ${item.repoSlug}…")

      val urlPath = item.downloadUrl.substringBefore('?')
      val isGitHubArtifactZip =
        item.downloadUrl.contains("/actions/artifacts/", ignoreCase = true) ||
          urlPath.endsWith("/zip", ignoreCase = true)
      val partFile = File(engine.getUsedZipsDir(), "${runPrefix}_${System.nanoTime()}.part")
      var targetFile: File? = null

      return@withContext runCatching {
        val conn = openDownloadConnection(item.downloadUrl, cfg.githubToken)
        try {
          val code = conn.responseCode
          if (code !in 200..299) {
            val detail = readHttpErrorMessage(conn, code)
            if (code == 410) {
              markNoApkRun(appCtx, item.repoSlug, item.runId, item.artifactId)
            }
            throw IllegalStateException(detail)
          }
          val total = conn.contentLengthLong.takeIf { it > 0L } ?: item.sizeBytes
          var downloaded = 0L
          var lastBucket = -1
          BufferedInputStream(conn.inputStream).use { input ->
            FileOutputStream(partFile).use { output ->
              val buf = ByteArray(16 * 1024)
              while (true) {
                if (dlKey !in activeDownloads) {
                  partFile.delete()
                  throw java.util.concurrent.CancellationException("Download cancelled for $repoSlug")
                }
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
                    WidgetNotificationHelper.syncAppBadgeDot(appCtx)
                  }
                }
              }
            }
          }
          if (downloaded <= 0L) {
            throw IllegalStateException("Downloaded file was empty")
          }
          if (conn.contentLengthLong > 0L && downloaded < conn.contentLengthLong) {
            throw IllegalStateException("Download interrupted (${FormatUtils.formatBytes(downloaded)} / ${FormatUtils.formatBytes(conn.contentLengthLong)})")
          }
        } finally {
          conn.disconnect()
        }

        // Determine whether downloaded payload is a ZIP wrapper containing APK(s) or a direct APK.
        // GitHub Actions artifact URLs are always ZIP archives even if the artifact name ends in .apk.
        val treatAsZipWrapper = isGitHubArtifactZip || zipContainsInnerApk(partFile)
        val savedFile =
          if (treatAsZipWrapper) {
            File(engine.getUsedZipsDir(), "${runPrefix}.zip".replace(Regex("[^A-Za-z0-9._-]"), "_"))
          } else {
            val apkName =
              item.assetName.ifBlank { "${runPrefix}.apk" }.let {
                if (it.lowercase().endsWith(".apk")) it else "$it.apk"
              }
            File(engine.getCentralOutputDir(), "${runPrefix}_${apkName}".replace(Regex("[^A-Za-z0-9._-]"), "_"))
          }
        targetFile = savedFile
        if (savedFile.exists()) savedFile.delete()
        if (!partFile.renameTo(savedFile)) {
          partFile.copyTo(savedFile, overwrite = true)
          partFile.delete()
        }

        val downloadedFileSha256 =
          normalizeSha256Digest(ApkPackageInstaller.computeFileSha256(savedFile))
        val expectedDigest = normalizeSha256Digest(item.artifactDigestSha256)
        if (expectedDigest.isNotBlank() && downloadedFileSha256.isNotBlank() && downloadedFileSha256 != expectedDigest) {
          savedFile.delete()
          throw IllegalStateException("SHA-256 mismatch with GitHub artifact digest")
        }

        updateRepoItem(
          appCtx,
          item.copy(
            stage = WidgetRepoStage.DOWNLOADING,
            progressPercent = 92,
            badgeText = if (treatAsZipWrapper) "UNZIP" else "VERIFY",
            detailText = if (treatAsZipWrapper) "Extracting APK…" else "Verifying APK…",
          ),
        )
        WidgetNotificationHelper.syncAppBadgeDot(appCtx)

        val savedTree =
          appCtx.getSharedPreferences("zip_extractor_prefs", Context.MODE_PRIVATE)
            .getString(KEY_SAF_TREE_URI, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

        val extractedFolderPath = engine.getCentralOutputDir().absolutePath
        val apkCount: Int
        val bestApk: File?

        if (!treatAsZipWrapper) {
          if (savedTree != null) {
            runCatching { engine.mirrorSingleFileToSafFolder(savedTree, savedFile) }
          }
          apkCount = 1
          bestApk = savedFile
        } else {
          val extracted =
            engine.extractArchive(
              sourceUri = Uri.fromFile(savedFile),
              zipFileName = savedFile.name,
              maxExtractSizeMb = MAX_EXTRACT_MB,
              safOutputTreeUri = savedTree,
              namePrefix = runPrefix,
              keepZipInTempFolder = true,
            )
          apkCount = extracted.apkArtifacts.size
          bestApk =
            ApkPackageInstaller.pickBestApkFromFiles(extracted.extractedApkPaths.map(::File))
        }

        val pkgInfo = bestApk?.let { ApkPackageInstaller.inspectApkPackage(appCtx, it) }
        val apkSha = bestApk?.let { ApkPackageInstaller.computeFileSha256(it) }.orEmpty()

        if (bestApk != null && pkgInfo == null) {
          bestApk.delete()
          throw IllegalStateException("Downloaded APK is invalid or corrupted")
        }

        // Remove superseded older run APKs and zips for this repo so storage stays clean
        if (bestApk != null && item.runNumber > 0) {
          val currentRunToken = runPrefix
          val legacyPrefix = "${repoShort}_r"
          engine.getCentralOutputDir().listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(legacyPrefix) && !f.name.startsWith("${currentRunToken}_") && f.absolutePath != bestApk.absolutePath) {
              runCatching { f.delete() }
            }
          }
          engine.getUsedZipsDir().listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(legacyPrefix) && f.absolutePath != savedFile.absolutePath) {
              runCatching { f.delete() }
            }
          }
        }

        failedDownloadAtMs.remove(cooldownKey)

        val isInstalled =
          bestApk != null &&
            ApkPackageInstaller.isStagedApkCurrentlyInstalled(
              context = appCtx,
              packageName = pkgInfo?.packageName,
              requiredVersionCode = pkgInfo?.versionCode,
              requiredVersionName = pkgInfo?.versionName,
              stagedApkSha256 = apkSha,
              stagedApkFile = bestApk,
              recordedInstalledAtMs = item.installedAtMs,
            )
        val resolvedPkg = pkgInfo?.packageName.orEmpty()
        val devStatus = resolveDeviceInstalledRun(appCtx, item.repoSlug, resolvedPkg)
        val installedIsNewer =
          devStatus.isInstalled &&
            pkgInfo != null &&
            pkgInfo.versionCode > 0L &&
            devStatus.versionCode > pkgInfo.versionCode
        val effectiveInstalled = isInstalled || installedIsNewer
        val resolvedInstalledAt =
          when {
            effectiveInstalled -> resolveInstalledTimestamp(appCtx, resolvedPkg.ifBlank { devStatus.packageName }, item.installedAtMs)
            devStatus.isInstalled -> devStatus.lastUpdateTime
            else -> 0L
          }
        val runTag = if (item.runNumber > 0) "#${item.runNumber} · " else ""
        val isUpdateOnDevice = devStatus.isInstalled
        val detail =
          when {
            bestApk == null -> "${runTag}No APK inside artifact"
            effectiveInstalled ->
              formatInstalledDetail(
                runNumber = if (isInstalled) item.runNumber else devStatus.installedRunNumber,
                installedAtMs = resolvedInstalledAt,
                versionName = devStatus.versionName.ifBlank { pkgInfo?.versionName.orEmpty() },
                versionCode = devStatus.versionCode.takeIf { it > 0L } ?: (pkgInfo?.versionCode ?: 0L),
              )
            isUpdateOnDevice -> "Update · ${runTag}Ready · Tap Update"
            else -> "NEW · ${runTag}Ready · Tap Install"
          }

        val finalStage =
          when {
            bestApk == null -> WidgetRepoStage.STAGED
            effectiveInstalled -> WidgetRepoStage.INSTALLED
            else -> WidgetRepoStage.STAGED
          }
        val finalBadge =
          when {
            bestApk == null -> "NO APK"
            effectiveInstalled -> "INSTALLED"
            isUpdateOnDevice -> "UPDATE"
            else -> "NEW"
          }

        val zipShaToSave = if (treatAsZipWrapper) downloadedFileSha256 else ""
        val effectiveDigest =
          expectedDigest.ifBlank { if (!treatAsZipWrapper) downloadedFileSha256 else "" }

        if (resolvedPkg.isNotBlank()) {
          if (isInstalled) {
            recordInstalledRun(
              context = appCtx,
              repoSlug = item.repoSlug,
              runNumber = item.runNumber,
              packageName = resolvedPkg,
              sha256 = apkSha,
              assetName = item.assetName,
              artifactId = item.artifactId,
              zipSha256 = zipShaToSave,
              artifactDigestSha256 = effectiveDigest,
            )
            // Remove redundant downloaded archive when it matches the already-installed APK
            if (treatAsZipWrapper) {
              runCatching { savedFile.delete() }
            }
          } else if (!installedIsNewer) {
            recordInstalledRun(appCtx, item.repoSlug, 0, resolvedPkg, "")
          }
        }
        val stagedItem =
          item.copy(
            stage = finalStage,
            progressPercent = 100,
            badgeText = finalBadge,
            detailText = detail,
            stagedFolderPath = extractedFolderPath,
            stagedApkPath = bestApk?.absolutePath.orEmpty(),
            stagedApkCount = apkCount,
            apkPackageName = resolvedPkg.ifBlank { devStatus.packageName },
            apkVersionName = pkgInfo?.versionName.orEmpty(),
            apkVersionCode = pkgInfo?.versionCode ?: 0L,
            apkSha256 = apkSha,
            artifactDigestSha256 = effectiveDigest,
            installedAtMs = resolvedInstalledAt,
            installedRunNumber = if (isInstalled) item.runNumber else devStatus.installedRunNumber,
            isInstalledOnDevice = effectiveInstalled || devStatus.isInstalled,
            installedVersionCode =
              if (devStatus.isInstalled) devStatus.versionCode
              else if (effectiveInstalled) (pkgInfo?.versionCode ?: 0L)
              else 0L,
            installedVersionName =
              if (devStatus.isInstalled) devStatus.versionName
              else if (effectiveInstalled) pkgInfo?.versionName.orEmpty()
              else "",
            installedApkSha256 =
              if (devStatus.isInstalled) devStatus.apkSha256.ifBlank { if (isInstalled) apkSha else "" }
              else if (isInstalled) apkSha
              else "",
            installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
          )
        updateRepoItem(appCtx, stagedItem)

        if (bestApk != null) {
          markRunDownloaded(appCtx, item.repoSlug, item.runId, item.artifactId)
          val handsFreeAutoInstall =
            !effectiveInstalled &&
              (triggerAutoInstall || forceInstall) &&
              (forceInstall || !cfg.confirmBeforeInstall)
          if (!effectiveInstalled && cfg.notificationsEnabled && markRunIfNew(appCtx, KEY_NOTIFIED_RUNS, item.repoSlug, item.runId)) {
            WidgetNotificationHelper.showBuildSuccessfulNotification(appCtx, stagedItem)
          }
          if (handsFreeAutoInstall) {
            markRunIfNew(appCtx, KEY_NOTIFIED_STAGED_RUNS, item.repoSlug, item.runId)
            attemptAutoInstall(
              context = appCtx,
              apkFile = bestApk,
              displayLabel = stagedItem.repoSlug,
              installSource = InstallSource.GITHUB,
              forceInstall = forceInstall,
            )
          } else {
            val shouldPostStagedNotif =
              !effectiveInstalled &&
                cfg.notificationsEnabled &&
                (forceNotify || markRunIfNew(appCtx, KEY_NOTIFIED_STAGED_RUNS, item.repoSlug, item.runId))
            if (shouldPostStagedNotif) {
              markRunIfNew(appCtx, KEY_NOTIFIED_RUNS, item.repoSlug, item.runId)
              WidgetNotificationHelper.showReadyToInstallNotification(appCtx, stagedItem)
            }
            if (!effectiveInstalled && (triggerAutoInstall || forceInstall)) {
              _events.tryEmit(
                AssistantEvent.ReadyForAutoInstall(
                  repoSlug = stagedItem.repoSlug,
                  apkPath = bestApk.absolutePath,
                  folderPath = extractedFolderPath,
                  runNumber = stagedItem.runNumber,
                  forceInstall = forceInstall,
                ),
              )
            }
          }
        } else {
          markNoApkRun(appCtx, item.repoSlug, item.runId, item.artifactId)
        }
        stagedItem
      }.getOrElse { err ->
        partFile.delete()
        targetFile?.takeIf { !it.name.endsWith(".zip", ignoreCase = true) }?.delete()
        failedDownloadAtMs[cooldownKey] = System.currentTimeMillis()
        val reason = err.message?.takeIf { it.isNotBlank() } ?: "network error"
        updateRepoItem(
          appCtx,
          item.copy(
            stage = WidgetRepoStage.READY,
            progressPercent = 100,
            badgeText = "RETRY",
            detailText = "Download failed: $reason",
          ),
        )
        _events.tryEmit(AssistantEvent.DownloadFailed(item.repoSlug, reason))
        null
      }
    } finally {
      activeDownloads.remove(dlKey)
      WidgetNotificationHelper.syncAppBadgeDot(appCtx)
    }
  }

  private fun zipContainsInnerApk(file: File): Boolean {
    return runCatching {
      ZipFile(file).use { zf ->
        val entries = zf.entries()
        while (entries.hasMoreElements()) {
          val e = entries.nextElement()
          if (!e.isDirectory && e.name.lowercase().endsWith(".apk")) return@use true
        }
        false
      }
    }.getOrDefault(false)
  }

  suspend fun reconcileWithDevicePackages(
    context: Context,
    installedPkgHint: String? = null,
  ): WidgetSnapshot = withContext(Dispatchers.IO) {
    val appCtx = context.applicationContext
    val snap = loadSnapshot(appCtx)
    if (snap.repos.isEmpty()) return@withContext snap

    var changed = false
    val updatedRepos =
      snap.repos.map { item ->
        val stagedFileForHint =
          item.stagedApkPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.isFile }
        val initialPkgHint =
          item.apkPackageName.ifBlank {
            stagedFileForHint?.let { ApkPackageInstaller.inspectApkPackage(appCtx, it)?.packageName }.orEmpty()
          }
        val devStatus = resolveDeviceInstalledRun(appCtx, item.repoSlug, initialPkgHint)
        val resolvedPkgHint = initialPkgHint.ifBlank { devStatus.packageName }
        // Never let an older installed package overwrite an active or failed build
        if (item.stage != WidgetRepoStage.STAGED && item.stage != WidgetRepoStage.INSTALLED) {
          if (item.stage == WidgetRepoStage.READY) {
            val shaMatch =
              if (devStatus.isInstalled) {
                checkInstalledMatchBySha256(
                  context = appCtx,
                  repoSlug = item.repoSlug,
                  packageHint = resolvedPkgHint,
                  artifactId = item.artifactId,
                  artifactDigestSha256 = item.artifactDigestSha256,
                  candidateApkSha256 = item.apkSha256,
                  stagedApkPath = item.stagedApkPath,
                )
              } else {
                Sha256InstallMatch(false, "", "", 0L, 0)
              }
            if (shaMatch.matched) {
              val resolvedPkg = resolvedPkgHint.ifBlank { shaMatch.packageName }
              val resolvedInstalledAt =
                resolveInstalledTimestamp(appCtx, resolvedPkg, shaMatch.installedAtMs.takeIf { it > 0L } ?: item.installedAtMs)
              val installedRun = item.runNumber.takeIf { it > 0 } ?: devStatus.installedRunNumber.takeIf { it > 0 } ?: shaMatch.matchedRunNumber
              val nextItem =
                item.copy(
                  stage = WidgetRepoStage.INSTALLED,
                  progressPercent = 100,
                  badgeText = "INSTALLED",
                  detailText =
                    formatInstalledDetail(
                      runNumber = installedRun,
                      installedAtMs = resolvedInstalledAt,
                      versionName = devStatus.versionName,
                      versionCode = devStatus.versionCode,
                    ),
                  apkPackageName = resolvedPkg,
                  apkSha256 = shaMatch.installedApkSha256.ifBlank { item.apkSha256 },
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = installedRun,
                  isInstalledOnDevice = true,
                  installedVersionCode = devStatus.versionCode,
                  installedVersionName = devStatus.versionName,
                  installedApkSha256 = shaMatch.installedApkSha256.ifBlank { devStatus.apkSha256 },
                )
              if (nextItem != item) changed = true
              return@map nextItem
            }
            val readyInstalledIsNewer =
              devStatus.isInstalled &&
                item.apkVersionCode > 0L &&
                devStatus.versionCode > item.apkVersionCode
            if (readyInstalledIsNewer) {
              val resolvedPkg = resolvedPkgHint.ifBlank { devStatus.packageName }
              val resolvedInstalledAt =
                devStatus.lastUpdateTime.takeIf { it > 0L } ?: item.installedAtMs
              val nextItem =
                item.copy(
                  stage = WidgetRepoStage.INSTALLED,
                  progressPercent = 100,
                  badgeText = "INSTALLED",
                  detailText =
                    formatInstalledDetail(
                      runNumber = devStatus.installedRunNumber.takeIf { it > 0 } ?: item.installedRunNumber,
                      installedAtMs = resolvedInstalledAt,
                      versionName = devStatus.versionName,
                      versionCode = devStatus.versionCode,
                    ),
                  apkPackageName = resolvedPkg,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = true,
                  installedVersionCode = devStatus.versionCode,
                  installedVersionName = devStatus.versionName,
                  installedApkSha256 = devStatus.apkSha256,
                  installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
                )
              if (nextItem != item) changed = true
              return@map nextItem
            }
          }
          val normalizedBadge =
            if (item.stage == WidgetRepoStage.READY && devStatus.isInstalled && item.badgeText.equals("NEW", ignoreCase = true)) {
              "UPDATE"
            } else {
              item.badgeText
            }
          val normalizedDetail =
            if (item.stage == WidgetRepoStage.READY && devStatus.isInstalled && item.detailText.startsWith("NEW · ")) {
              "Update · " + item.detailText.removePrefix("NEW · ")
            } else {
              item.detailText
            }
          val refreshed =
            item.copy(
              badgeText = normalizedBadge,
              detailText = normalizedDetail,
              installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
              installedRunNumber = devStatus.installedRunNumber,
              isInstalledOnDevice = devStatus.isInstalled,
              apkPackageName = resolvedPkgHint,
              installedVersionCode = if (devStatus.isInstalled) devStatus.versionCode else 0L,
              installedVersionName = if (devStatus.isInstalled) devStatus.versionName else "",
              installedApkSha256 = if (devStatus.isInstalled) devStatus.apkSha256 else "",
              installedVia =
                if (devStatus.isInstalled) {
                  devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia
                } else {
                  InstallSource.UNKNOWN
                },
            )
          if (refreshed != item) changed = true
          return@map refreshed
        }
        val stagedFile = item.stagedApkPath.takeIf { it.isNotBlank() }?.let(::File)
        val hasStagedFile = stagedFile != null && stagedFile.exists()
        val runTag = if (item.runNumber > 0) "#${item.runNumber} · " else ""
        val activeBadge = if (devStatus.isInstalled) "UPDATE" else "NEW"
        val installedIsNewer =
          devStatus.isInstalled &&
            item.apkVersionCode > 0L &&
            devStatus.versionCode > item.apkVersionCode

        when {
          (hasStagedFile || item.apkSha256.isNotBlank()) && resolvedPkgHint.isNotBlank() -> {
            val installedMatch =
              ApkPackageInstaller.isStagedApkCurrentlyInstalled(
                context = appCtx,
                packageName = resolvedPkgHint,
                requiredVersionCode = item.apkVersionCode,
                requiredVersionName = item.apkVersionName,
                stagedApkSha256 = item.apkSha256,
                stagedApkFile = if (hasStagedFile) stagedFile else null,
                recordedInstalledAtMs = item.installedAtMs,
              )
            if (installedMatch) {
              val resolvedInstalledAt =
                resolveInstalledTimestamp(appCtx, resolvedPkgHint, item.installedAtMs)
              recordInstalledRun(
                context = appCtx,
                repoSlug = item.repoSlug,
                runNumber = item.runNumber,
                packageName = resolvedPkgHint,
                sha256 = item.apkSha256.ifBlank { devStatus.apkSha256 },
                assetName = item.assetName,
                artifactId = item.artifactId,
                artifactDigestSha256 = item.artifactDigestSha256,
              )
              val nextItem =
                item.copy(
                  stage = WidgetRepoStage.INSTALLED,
                  progressPercent = 100,
                  badgeText = "INSTALLED",
                  detailText =
                    formatInstalledDetail(
                      runNumber = item.runNumber,
                      installedAtMs = resolvedInstalledAt,
                      versionName = devStatus.versionName.ifBlank { item.apkVersionName },
                      versionCode = devStatus.versionCode.takeIf { it > 0L } ?: item.apkVersionCode,
                    ),
                  stagedApkPath = if (hasStagedFile) item.stagedApkPath else "",
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = item.runNumber.takeIf { it > 0 } ?: devStatus.installedRunNumber,
                  isInstalledOnDevice = true,
                  installedVersionCode = devStatus.versionCode.takeIf { it > 0L } ?: item.apkVersionCode,
                  installedVersionName = devStatus.versionName.ifBlank { item.apkVersionName },
                  installedApkSha256 = devStatus.apkSha256.ifBlank { item.apkSha256 },
                  installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
                )
              if (nextItem != item) changed = true
              nextItem
            } else if (installedIsNewer) {
              val resolvedInstalledAt = devStatus.lastUpdateTime.takeIf { it > 0L } ?: item.installedAtMs
              val nextItem =
                item.copy(
                  stage = WidgetRepoStage.INSTALLED,
                  progressPercent = 100,
                  badgeText = "INSTALLED",
                  detailText =
                    formatInstalledDetail(
                      runNumber = devStatus.installedRunNumber.takeIf { it > 0 } ?: item.installedRunNumber,
                      installedAtMs = resolvedInstalledAt,
                      versionName = devStatus.versionName,
                      versionCode = devStatus.versionCode,
                    ),
                  stagedApkPath = if (hasStagedFile) item.stagedApkPath else "",
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = true,
                  installedVersionCode = devStatus.versionCode,
                  installedVersionName = devStatus.versionName,
                  installedApkSha256 = devStatus.apkSha256,
                  installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
                )
              if (nextItem != item) changed = true
              nextItem
            } else if (hasStagedFile && (item.stage == WidgetRepoStage.INSTALLED || item.stage == WidgetRepoStage.STAGED)) {
              val nextItem =
                item.copy(
                  stage = WidgetRepoStage.STAGED,
                  progressPercent = 100,
                  badgeText = activeBadge,
                  detailText =
                    if (devStatus.isInstalled) "Update · ${runTag}Ready · Tap to update"
                    else "NEW · ${runTag}Ready · Tap to install",
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = devStatus.isInstalled,
                  installedVersionCode = if (devStatus.isInstalled) devStatus.versionCode else 0L,
                  installedVersionName = if (devStatus.isInstalled) devStatus.versionName else "",
                  installedApkSha256 = if (devStatus.isInstalled) devStatus.apkSha256 else "",
                  installedVia =
                    if (devStatus.isInstalled) {
                      devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia
                    } else {
                      InstallSource.UNKNOWN
                    },
                )
              if (nextItem != item) changed = true
              nextItem
            } else if (!hasStagedFile && item.downloadUrl.isNotBlank() &&
              (item.stage == WidgetRepoStage.INSTALLED || item.stage == WidgetRepoStage.STAGED)
            ) {
              changed = true
              item.copy(
                stage = WidgetRepoStage.READY,
                progressPercent = 100,
                badgeText = activeBadge,
                detailText =
                  if (devStatus.isInstalled) "Update · ${runTag}Tap to download"
                  else "NEW · ${runTag}Not installed · Tap to download",
                stagedApkPath = "",
                apkPackageName = resolvedPkgHint,
                installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
                installedRunNumber = devStatus.installedRunNumber,
                isInstalledOnDevice = devStatus.isInstalled,
                installedVersionCode = if (devStatus.isInstalled) devStatus.versionCode else 0L,
                installedVersionName = if (devStatus.isInstalled) devStatus.versionName else "",
                installedApkSha256 = if (devStatus.isInstalled) devStatus.apkSha256 else "",
                installedVia =
                  if (devStatus.isInstalled) {
                    devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia
                  } else {
                    InstallSource.UNKNOWN
                  },
              )
            } else {
              val resolvedInstalledAt =
                if (devStatus.isInstalled) devStatus.lastUpdateTime.takeIf { it > 0L } ?: item.installedAtMs else 0L
              val nextItem =
                item.copy(
                  detailText =
                    if (item.stage == WidgetRepoStage.INSTALLED && devStatus.isInstalled) {
                      formatInstalledDetail(
                        runNumber = devStatus.installedRunNumber.takeIf { it > 0 } ?: item.installedRunNumber,
                        installedAtMs = resolvedInstalledAt,
                        versionName = devStatus.versionName,
                        versionCode = devStatus.versionCode,
                      )
                    } else {
                      item.detailText
                    },
                  stagedApkPath = if (hasStagedFile) item.stagedApkPath else "",
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = devStatus.isInstalled,
                  installedVersionCode = if (devStatus.isInstalled) devStatus.versionCode else 0L,
                  installedVersionName = if (devStatus.isInstalled) devStatus.versionName else "",
                  installedApkSha256 = if (devStatus.isInstalled) devStatus.apkSha256 else "",
                  installedVia =
                    if (devStatus.isInstalled) {
                      devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia
                    } else {
                      InstallSource.UNKNOWN
                    },
                )
              if (nextItem != item) changed = true
              nextItem
            }
          }

          item.stage == WidgetRepoStage.INSTALLED && resolvedPkgHint.isNotBlank() -> {
            val installedNow = ApkPackageInstaller.getInstalledAppInfo(appCtx, resolvedPkgHint)
            if (installedNow == null) {
              changed = true
              if (item.downloadUrl.isNotBlank()) {
                item.copy(
                  stage = WidgetRepoStage.READY,
                  progressPercent = 100,
                  badgeText = "NEW",
                  detailText = "NEW · ${runTag}Not installed · Tap to download",
                  stagedApkPath = "",
                  installedAtMs = 0L,
                  installedRunNumber = 0,
                  isInstalledOnDevice = false,
                  installedVersionCode = 0L,
                  installedVersionName = "",
                  installedApkSha256 = "",
                  installedVia = InstallSource.UNKNOWN,
                )
              } else {
                item.copy(
                  stage = WidgetRepoStage.IDLE,
                  progressPercent = 0,
                  badgeText = "NEW",
                  detailText = "App not installed · Sync to check builds",
                  stagedApkPath = "",
                  installedAtMs = 0L,
                  installedRunNumber = 0,
                  isInstalledOnDevice = false,
                  installedVersionCode = 0L,
                  installedVersionName = "",
                  installedApkSha256 = "",
                  installedVia = InstallSource.UNKNOWN,
                )
              }
            } else {
              val resolvedInstalledAt = installedNow.lastUpdateTime.takeIf { it > 0L } ?: item.installedAtMs
              val resolvedRun = item.installedRunNumber.takeIf { it > 0 } ?: item.runNumber
              val nextItem =
                item.copy(
                  detailText =
                    formatInstalledDetail(
                      runNumber = resolvedRun,
                      installedAtMs = resolvedInstalledAt,
                      versionName = installedNow.versionName,
                      versionCode = installedNow.versionCode,
                    ),
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = resolvedRun,
                  isInstalledOnDevice = true,
                  installedVersionCode = installedNow.versionCode,
                  installedVersionName = installedNow.versionName,
                  installedApkSha256 = normalizeSha256Digest(installedNow.apkSha256).ifBlank { item.installedApkSha256 },
                  installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
                )
              if (nextItem != item) changed = true
              nextItem
            }
          }

          item.stage == WidgetRepoStage.STAGED && !hasStagedFile && item.downloadUrl.isNotBlank() -> {
            val nextItem =
              if (installedIsNewer) {
                val resolvedInstalledAt = devStatus.lastUpdateTime.takeIf { it > 0L } ?: item.installedAtMs
                item.copy(
                  stage = WidgetRepoStage.INSTALLED,
                  progressPercent = 100,
                  badgeText = "INSTALLED",
                  detailText =
                    formatInstalledDetail(
                      runNumber = devStatus.installedRunNumber.takeIf { it > 0 } ?: item.installedRunNumber,
                      installedAtMs = resolvedInstalledAt,
                      versionName = devStatus.versionName,
                      versionCode = devStatus.versionCode,
                    ),
                  stagedApkPath = "",
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = true,
                  installedVersionCode = devStatus.versionCode,
                  installedVersionName = devStatus.versionName,
                  installedApkSha256 = devStatus.apkSha256,
                  installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
                )
              } else {
                item.copy(
                  stage = WidgetRepoStage.READY,
                  progressPercent = 100,
                  badgeText = activeBadge,
                  detailText =
                    if (devStatus.isInstalled) "Update · ${runTag}Tap to download"
                    else "NEW · ${runTag}Tap to download",
                  stagedApkPath = "",
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = devStatus.isInstalled,
                  installedVersionCode = if (devStatus.isInstalled) devStatus.versionCode else 0L,
                  installedVersionName = if (devStatus.isInstalled) devStatus.versionName else "",
                  installedApkSha256 = if (devStatus.isInstalled) devStatus.apkSha256 else "",
                  installedVia =
                    if (devStatus.isInstalled) {
                      devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia
                    } else {
                      InstallSource.UNKNOWN
                    },
                )
              }
            if (nextItem != item) changed = true
            nextItem
          }

          else -> {
            if (devStatus.isInstalled) {
              val resolvedInstalledAt = devStatus.lastUpdateTime.takeIf { it > 0L } ?: item.installedAtMs
              val nextItem =
                item.copy(
                  detailText =
                    if (item.stage == WidgetRepoStage.INSTALLED) {
                      formatInstalledDetail(
                        runNumber = devStatus.installedRunNumber.takeIf { it > 0 } ?: item.installedRunNumber,
                        installedAtMs = resolvedInstalledAt,
                        versionName = devStatus.versionName,
                        versionCode = devStatus.versionCode,
                      )
                    } else {
                      item.detailText
                    },
                  apkPackageName = resolvedPkgHint,
                  installedAtMs = resolvedInstalledAt,
                  installedRunNumber = devStatus.installedRunNumber,
                  isInstalledOnDevice = true,
                  installedVersionCode = devStatus.versionCode,
                  installedVersionName = devStatus.versionName,
                  installedApkSha256 = devStatus.apkSha256,
                  installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: item.installedVia,
                )
              if (nextItem != item) changed = true
              nextItem
            } else {
              item
            }
          }
        }
      }

    if (changed) {
      val updatedSnap = snap.copy(repos = sortReposForProductivity(updatedRepos))
      saveAndBroadcast(appCtx, updatedSnap)
      WidgetNotificationHelper.syncAppBadgeDot(appCtx)
      if (!installedPkgHint.isNullOrBlank()) {
        updatedSnap.repos.firstOrNull {
          it.stage == WidgetRepoStage.INSTALLED &&
            it.apkPackageName.equals(installedPkgHint, ignoreCase = true)
        }?.let { matched ->
          val notifKey = matched.runId.takeIf { it > 0L } ?: matched.installedVersionCode.takeIf { it > 0L } ?: matched.runNumber.toLong()
          if (loadConfig(appCtx).notificationsEnabled &&
            markRunIfNew(appCtx, KEY_NOTIFIED_INSTALLED_RUNS, matched.repoSlug, notifKey)
          ) {
            WidgetNotificationHelper.showInstalledNotification(
              context = appCtx,
              packageName = installedPkgHint,
              repoSlug = matched.repoSlug,
              installedAtMs = matched.installedAtMs,
              isUpdate = matched.isInstalledOnDevice,
              versionName = matched.installedVersionName.ifBlank { matched.apkVersionName },
            )
          }
          emitPackageInstalledDeduped(
            AssistantEvent.PackageInstalled(
              repoSlug = matched.repoSlug,
              packageName = installedPkgHint,
              runNumber = matched.installedRunNumber.takeIf { it > 0 } ?: matched.runNumber,
              versionName = matched.installedVersionName.ifBlank { matched.apkVersionName },
              isUpdate = matched.isInstalledOnDevice,
              installedVia = matched.installedVia,
              apkFileName = matched.assetName,
              apkSha256 = matched.installedApkSha256.ifBlank { matched.apkSha256 },
              versionCode = matched.installedVersionCode.takeIf { it > 0L } ?: matched.apkVersionCode,
            ),
          )
        }
      }
      updatedSnap
    } else {
      snap
    }
  }

  suspend fun markPackageInstalled(context: Context, packageName: String) {
    val appCtx = context.applicationContext
    val pendingBefore = loadPendingInstall(appCtx, targetPackageName = packageName)
    if (pendingBefore != null && pendingBefore.packageName.equals(packageName, ignoreCase = true)) {
      if (verifyPendingInstall(appCtx, targetPackageName = packageName) != null) return
    }
    val before = loadSnapshot(appCtx)
    val snap = reconcileWithDevicePackages(appCtx, installedPkgHint = packageName)
    if (snap != before) return

    val normPkg = packageName.lowercase().replace(Regex("[^a-z0-9]"), "")
    val matched =
      snap.repos.firstOrNull {
        it.apkPackageName.equals(packageName, ignoreCase = true)
      } ?: snap.repos.firstOrNull { item ->
        val token = item.repoSlug.substringAfter("/").lowercase().replace(Regex("[^a-z0-9]"), "")
        token.length >= 3 && normPkg.contains(token)
      } ?: return

    // Only auto-mark INSTALLED for STAGED/INSTALLED entries whose APK matches the installed package
    if (matched.stage != WidgetRepoStage.STAGED && matched.stage != WidgetRepoStage.INSTALLED) {
      return
    }
    val stagedFile = matched.stagedApkPath.takeIf { it.isNotBlank() }?.let(::File)
    if (stagedFile != null && stagedFile.exists()) {
      val matchesStaged =
        ApkPackageInstaller.isStagedApkCurrentlyInstalled(
          context = appCtx,
          packageName = packageName,
          requiredVersionCode = matched.apkVersionCode,
          requiredVersionName = matched.apkVersionName,
          stagedApkSha256 = matched.apkSha256,
          stagedApkFile = stagedFile,
        )
      if (!matchesStaged) return
    }

    val resolvedPkg = matched.apkPackageName.ifBlank { packageName }
    val installedNow = ApkPackageInstaller.getInstalledAppInfo(appCtx, resolvedPkg)
    val resolvedInstalledAt =
      resolveInstalledTimestamp(appCtx, resolvedPkg, matched.installedAtMs)
    val liveSha = normalizeSha256Digest(installedNow?.apkSha256).ifBlank { matched.apkSha256 }
    val installedCode = installedNow?.versionCode ?: matched.apkVersionCode
    val installedName = installedNow?.versionName.orEmpty().ifBlank { matched.apkVersionName }
    val resolvedVia =
      if (stagedFile != null && stagedFile.exists()) {
        detectInstallSourceForApk(appCtx, stagedFile, InstallSource.GITHUB)
      } else {
        InstallSource.GITHUB
      }
    recordInstalledSource(
      context = appCtx,
      record =
        InstalledViaRecord(
          displayName = matched.repoSlug,
          packageName = resolvedPkg,
          source = resolvedVia,
          versionName = installedName,
          versionCode = installedCode,
          installedAtMs = resolvedInstalledAt,
          runNumber = matched.runNumber,
          apkSha256 = liveSha,
          apkFileName = matched.assetName,
        ),
    )
    recordInstalledRun(
      context = appCtx,
      repoSlug = matched.repoSlug,
      runNumber = matched.runNumber,
      packageName = resolvedPkg,
      sha256 = liveSha,
      assetName = matched.assetName,
      artifactId = matched.artifactId,
      artifactDigestSha256 = matched.artifactDigestSha256,
      installSource = resolvedVia,
    )
    val updated =
      matched.copy(
        stage = WidgetRepoStage.INSTALLED,
        progressPercent = 100,
        badgeText = "INSTALLED",
        detailText =
          formatInstalledDetail(
            runNumber = matched.runNumber,
            installedAtMs = resolvedInstalledAt,
            versionName = installedName,
            versionCode = installedCode,
          ),
        apkPackageName = resolvedPkg,
        installedAtMs = resolvedInstalledAt,
        installedRunNumber = matched.runNumber,
        isInstalledOnDevice = true,
        installedVersionCode = installedCode,
        installedVersionName = installedName,
        installedApkSha256 = liveSha,
        installedVia = resolvedVia,
      )
    updateRepoItem(appCtx, updated)
    WidgetNotificationHelper.syncAppBadgeDot(appCtx)

    val notifKey = matched.runId.takeIf { it > 0L } ?: installedCode.takeIf { it > 0L } ?: resolvedInstalledAt
    BuildActivityStore.record(
      appCtx,
      BuildActivityEntry(
        id = "installed:${matched.repoSlug.lowercase()}:$notifKey",
        type = BuildActivityType.INSTALLED,
        title = matched.repoSlug,
        detail = listOfNotNull(
          if (matched.runNumber > 0) "Run #${matched.runNumber}" else null,
          installedName.takeIf { it.isNotBlank() }?.let { "v$it" },
          packageName.takeIf { it.isNotBlank() },
        ).joinToString(" · "),
        source = resolvedVia,
        runNumber = matched.runNumber,
        timestampMs = resolvedInstalledAt,
      ),
    )
    if (loadConfig(appCtx).notificationsEnabled &&
      markRunIfNew(appCtx, KEY_NOTIFIED_INSTALLED_RUNS, matched.repoSlug, notifKey)
    ) {
      WidgetNotificationHelper.showInstalledNotification(
        context = appCtx,
        packageName = packageName,
        repoSlug = matched.repoSlug,
        installedAtMs = resolvedInstalledAt,
        isUpdate = matched.isInstalledOnDevice,
        versionName = installedName,
      )
    }
    emitPackageInstalledDeduped(
      AssistantEvent.PackageInstalled(
        repoSlug = matched.repoSlug,
        packageName = packageName,
        runNumber = matched.runNumber,
        versionName = installedName,
        installedVia = resolvedVia,
        apkFileName = matched.assetName,
        apkSha256 = liveSha,
        versionCode = installedCode,
      ),
    )
  }

  private suspend fun updateRepoItem(context: Context, updated: RepoWidgetItem) {
    val snap = loadSnapshot(context)
    val merged =
      snap.repos.map { if (it.repoSlug.equals(updated.repoSlug, ignoreCase = true)) updated else it }
    saveAndBroadcast(context, snap.copy(repos = sortReposForProductivity(merged)))
  }

  private val NON_ANDROID_WORKFLOW_REGEX =
    Regex("""(?:^|[^a-z0-9])(?:windows|win32|win64|winx64|winx86|winarm|exes?|executables?|desktop|macos|darwin|osx|linux|ubuntu|ios|pages[-_ ]?build[-_ ]?deployment|codeql|dependabot)(?:$|[^a-z0-9])""")

  private val ANDROID_WORKFLOW_REGEX =
    Regex("""(?:^|[^a-z0-9])(?:android|apk)(?:$|[^a-z0-9])""")

  internal fun isNonAndroidWorkflow(workflowName: String, workflowPath: String): Boolean {
    val desc = "$workflowName $workflowPath".lowercase()
    if (ANDROID_WORKFLOW_REGEX.containsMatchIn(desc)) return false
    return NON_ANDROID_WORKFLOW_REGEX.containsMatchIn(desc)
  }

  internal fun isAndroidWorkflow(workflowName: String, workflowPath: String): Boolean {
    val desc = "$workflowName $workflowPath".lowercase()
    return ANDROID_WORKFLOW_REGEX.containsMatchIn(desc)
  }

  private fun buildRunPrefix(repoShort: String, runNumber: Int, artifactId: Long): String {
    return when {
      runNumber > 0 && artifactId > 0L -> "${repoShort}_r${runNumber}_a${artifactId}"
      runNumber > 0 -> "${repoShort}_r${runNumber}"
      artifactId > 0L -> "${repoShort}_a${artifactId}"
      else -> repoShort
    }
  }

  private data class ArtifactCandidate(
    val id: Long,
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val digestSha256: String = "",
  )

  private fun findBestApkArtifactInRun(
    slug: String,
    runId: Long,
    token: String,
    artifactsCache: MutableMap<Long, JSONArray>,
    preferredVariant: String = "",
  ): ArtifactCandidate? {
    if (runId <= 0L) return null
    val artifacts =
      artifactsCache.getOrPut(runId) {
        val artifactsJson =
          runCatching {
            getJson("https://api.github.com/repos/$slug/actions/runs/$runId/artifacts?per_page=30", token)
          }.getOrNull() ?: return@getOrPut JSONArray()
        JSONObject(artifactsJson).optJSONArray("artifacts") ?: JSONArray()
      }
    var highestScore = 0
    var best: ArtifactCandidate? = null
    for (i in 0 until artifacts.length()) {
      val art = artifacts.optJSONObject(i) ?: continue
      if (art.optBoolean("expired", false)) continue
      val name = art.optString("name")
      val url = art.optString("archive_download_url")
      if (url.isBlank()) continue
      val score = scoreArtifact(name, slug, preferredVariant)
      if (score > highestScore) {
        highestScore = score
        best =
          ArtifactCandidate(
            id = art.optLong("id", 0L),
            name = name,
            downloadUrl = url,
            sizeBytes = art.optLong("size_in_bytes", 0L),
            digestSha256 = normalizeSha256Digest(art.optString("digest")),
          )
      }
    }
    return best
  }

  private fun fetchRepoItem(
    context: Context,
    slug: String,
    token: String,
    existing: RepoWidgetItem?,
  ): RepoWidgetItem {
    val runsJson = getJson("https://api.github.com/repos/$slug/actions/runs?per_page=30", token)
    val runs = JSONObject(runsJson).optJSONArray("workflow_runs") ?: JSONArray()
    if (runs.length() == 0) {
      return RepoWidgetItem(repoSlug = slug, detailText = "No GitHub Actions runs found")
    }

    // Group runs by workflow_id (preserving newest-first order within each workflow)
    val workflowGroups = LinkedHashMap<Long, MutableList<JSONObject>>()
    for (i in 0 until runs.length()) {
      val run = runs.optJSONObject(i) ?: continue
      val wfId = run.optLong("workflow_id", -1L)
      val key = if (wfId > 0L) wfId else -(i.toLong() + 1L)
      workflowGroups.getOrPut(key) { mutableListOf() }.add(run)
    }

    val eligibleGroups =
      workflowGroups.values.filter { group ->
        val head = group.first()
        !isNonAndroidWorkflow(head.optString("name"), head.optString("path"))
      }

    if (eligibleGroups.isEmpty()) {
      return RepoWidgetItem(
        repoSlug = slug,
        stage = WidgetRepoStage.IDLE,
        badgeText = "NONE",
        detailText = "No Android APK workflow found",
      )
    }

    // Prefer explicitly Android-named workflows first, preserving newest-run order within ties
    val prioritizedGroups =
      eligibleGroups.sortedByDescending { group ->
        val head = group.first()
        if (isAndroidWorkflow(head.optString("name"), head.optString("path"))) 1 else 0
      }

    val preferredVariant =
      resolvePreferredVariant(
        context = context,
        repoSlug = slug,
        existingAssetName = existing?.assetName.orEmpty(),
        packageHint = existing?.apkPackageName.orEmpty(),
      )
    val artifactsCache = HashMap<Long, JSONArray>()
    var chosenGroup: List<JSONObject>? = null

    // 1) If an explicitly Android-named workflow exists, pick the newest one that produces APKs (or its newest run)
    // 2) Otherwise pick the first eligible workflow whose recent passing run produces an APK artifact
    for (group in prioritizedGroups) {
      val passingRuns =
        group.filter {
          it.optString("status") == "completed" && it.optString("conclusion") == "success"
        }.take(2)
      val hasApk =
        passingRuns.any { cand ->
          findBestApkArtifactInRun(slug, cand.optLong("id", 0L), token, artifactsCache, preferredVariant) != null
        }
      if (hasApk) {
        chosenGroup = group
        break
      }
    }

    if (chosenGroup == null) {
      chosenGroup = prioritizedGroups.first()
    }

    // Also check if another explicitly Android-named workflow is currently running a newer build
    val activeAndroidRun =
      prioritizedGroups
        .filter { g -> isAndroidWorkflow(g.first().optString("name"), g.first().optString("path")) }
        .map { it.first() }
        .firstOrNull {
          val st = it.optString("status")
          st.isNotBlank() && st != "completed"
        }

    val latest = activeAndroidRun ?: chosenGroup.first()
    val status = latest.optString("status")
    val conclusion = latest.optString("conclusion")

    if (status.isNotBlank() && status != "completed") {
      val runId = latest.optLong("id", 0L)
      val runNumber = latest.optInt("run_number", 0)
      val branch = latest.optString("head_branch")
      val displayTitle = latest.optString("display_title").ifBlank { latest.optString("name") }
      val htmlUrl = latest.optString("html_url")
      val runTag = if (runNumber > 0) "#$runNumber " else ""
      val branchTag = if (branch.isNotBlank()) "$branch · " else ""

      val (pct, stepLabel) =
        runCatching {
          val jobsJson = getJson("https://api.github.com/repos/$slug/actions/runs/$runId/jobs?per_page=20", token)
          computeProgressFromJobsJson(jobsJson, status)
        }.getOrElse { fallbackProgress(status) }
      val stage =
        if (status == "queued" || status == "waiting" || status == "pending" || status == "requested") {
          WidgetRepoStage.QUEUED
        } else {
          WidgetRepoStage.BUILDING
        }
      val devStatus = resolveDeviceInstalledRun(context, slug, existing?.apkPackageName.orEmpty())
      val runUpdatedMs =
        parseIsoTimestampMs(latest.optString("updated_at").ifBlank { latest.optString("created_at") })
      return RepoWidgetItem(
        repoSlug = slug,
        runId = runId,
        runNumber = runNumber,
        branch = branch,
        workflowTitle = displayTitle,
        stage = stage,
        progressPercent = pct,
        badgeText = "$pct%",
        detailText = "$runTag$branchTag$stepLabel",
        htmlUrl = htmlUrl,
        apkPackageName = devStatus.packageName,
        installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
        installedRunNumber = devStatus.installedRunNumber,
        isInstalledOnDevice = devStatus.isInstalled,
        installedVersionCode = devStatus.versionCode,
        installedVersionName = devStatus.versionName,
        installedApkSha256 = devStatus.apkSha256,
        runUpdatedAtMs = runUpdatedMs,
      )
    }

    if (conclusion == "failure" || conclusion == "cancelled" || conclusion == "timed_out" || conclusion == "action_required" || conclusion == "startup_failure") {
      val runId = latest.optLong("id", 0L)
      val runNumber = latest.optInt("run_number", 0)
      val branch = latest.optString("head_branch")
      val displayTitle = latest.optString("display_title").ifBlank { latest.optString("name") }
      val htmlUrl = latest.optString("html_url")
      val runTag = if (runNumber > 0) "#$runNumber " else ""
      val devStatus = resolveDeviceInstalledRun(context, slug, existing?.apkPackageName.orEmpty())
      val runUpdatedMs =
        parseIsoTimestampMs(latest.optString("updated_at").ifBlank { latest.optString("created_at") })
      return RepoWidgetItem(
        repoSlug = slug,
        runId = runId,
        runNumber = runNumber,
        branch = branch,
        workflowTitle = displayTitle,
        stage = WidgetRepoStage.FAILED,
        progressPercent = 0,
        badgeText = "FAIL",
        detailText = "${runTag}Build $conclusion · Tap for logs",
        htmlUrl = htmlUrl,
        apkPackageName = devStatus.packageName,
        installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
        installedRunNumber = devStatus.installedRunNumber,
        isInstalledOnDevice = devStatus.isInstalled,
        installedVersionCode = devStatus.versionCode,
        installedVersionName = devStatus.versionName,
        installedApkSha256 = devStatus.apkSha256,
        runUpdatedAtMs = runUpdatedMs,
      )
    }

    // Latest run of the Android workflow succeeded: prefer its own APK artifact,
    // falling back only within the SAME workflow if the latest run skipped artifact upload.
    var targetRun: JSONObject = latest
    var bestArtifact: ArtifactCandidate? = null

    for (candRun in chosenGroup) {
      if (candRun.optString("status") != "completed" || candRun.optString("conclusion") != "success") continue
      val found = findBestApkArtifactInRun(slug, candRun.optLong("id", 0L), token, artifactsCache, preferredVariant)
      if (found != null) {
        targetRun = candRun
        bestArtifact = found
        break
      }
    }

    val runId = targetRun.optLong("id", 0L)
    val runNumber = targetRun.optInt("run_number", 0)
    val runUpdatedMs =
      parseIsoTimestampMs(targetRun.optString("updated_at").ifBlank { targetRun.optString("created_at") })
    val branch = targetRun.optString("head_branch")
    val displayTitle = targetRun.optString("display_title").ifBlank { targetRun.optString("name") }
    val htmlUrl = targetRun.optString("html_url")
    val runTag = if (runNumber > 0) "#$runNumber " else ""
    val branchTag = if (branch.isNotBlank()) "$branch · " else ""
    val bestArtifactId = bestArtifact?.id ?: 0L
    val bestAssetName = bestArtifact?.name.orEmpty()
    val bestUrl = bestArtifact?.downloadUrl.orEmpty()
    val bestSize = bestArtifact?.sizeBytes ?: 0L
    val bestDigest = bestArtifact?.digestSha256.orEmpty()

    // Preserve STAGED or INSTALLED state only when BOTH runId and artifactId match AND device check agrees
    val sameRunAndArtifact =
      existing != null &&
        existing.runId == runId &&
        ((bestArtifactId > 0L && existing.artifactId == bestArtifactId) ||
          (bestArtifactId == 0L && existing.artifactId == 0L))
    if (sameRunAndArtifact) {
      val stagedFile = existing.stagedApkPath.takeIf { it.isNotBlank() }?.let(::File)
      val hasStagedFile = stagedFile != null && stagedFile.exists()
      val stagedRunTag = if (runNumber > 0) "#$runNumber · " else ""
      if (hasStagedFile) {
        val isInstalled =
          ApkPackageInstaller.isStagedApkCurrentlyInstalled(
            context = context,
            packageName = existing.apkPackageName,
            requiredVersionCode = existing.apkVersionCode,
            requiredVersionName = existing.apkVersionName,
            stagedApkSha256 = existing.apkSha256,
            stagedApkFile = stagedFile,
            recordedInstalledAtMs = existing.installedAtMs,
          )
        if (isInstalled && existing.apkPackageName.isNotBlank()) {
          recordInstalledRun(
            context = context,
            repoSlug = slug,
            runNumber = runNumber,
            packageName = existing.apkPackageName,
            sha256 = existing.apkSha256,
            assetName = bestAssetName.ifBlank { existing.assetName },
            artifactId = bestArtifactId.takeIf { it > 0L } ?: existing.artifactId,
            artifactDigestSha256 = bestDigest.ifBlank { existing.artifactDigestSha256 },
          )
        }
        val devStatus = resolveDeviceInstalledRun(context, slug, existing.apkPackageName)
        val installedIsNewer =
          devStatus.isInstalled &&
            existing.apkVersionCode > 0L &&
            devStatus.versionCode > existing.apkVersionCode
        val effectiveInstalled = isInstalled || installedIsNewer
        return if (effectiveInstalled) {
          val resolvedPkg = existing.apkPackageName.ifBlank { devStatus.packageName }
          val resolvedInstalledAt =
            resolveInstalledTimestamp(context, resolvedPkg, existing.installedAtMs)
          val instName = devStatus.versionName.ifBlank { existing.apkVersionName }
          val instCode = devStatus.versionCode.takeIf { it > 0L } ?: existing.apkVersionCode
          existing.copy(
            stage = WidgetRepoStage.INSTALLED,
            badgeText = "INSTALLED",
            detailText =
              formatInstalledDetail(
                runNumber = if (isInstalled) runNumber else devStatus.installedRunNumber,
                installedAtMs = resolvedInstalledAt,
                versionName = instName,
                versionCode = instCode,
              ),
            branch = branch.ifBlank { existing.branch },
            workflowTitle = displayTitle.ifBlank { existing.workflowTitle },
            htmlUrl = htmlUrl.ifBlank { existing.htmlUrl },
            downloadUrl = bestUrl.ifBlank { existing.downloadUrl },
            assetName = bestAssetName.ifBlank { existing.assetName },
            sizeBytes = bestSize.takeIf { it > 0L } ?: existing.sizeBytes,
            apkPackageName = resolvedPkg,
            artifactId = bestArtifactId.takeIf { it > 0L } ?: existing.artifactId,
            artifactDigestSha256 = bestDigest.ifBlank { existing.artifactDigestSha256 },
            installedAtMs = resolvedInstalledAt,
            installedRunNumber = if (isInstalled) runNumber else devStatus.installedRunNumber,
            isInstalledOnDevice = true,
            installedVersionCode = instCode,
            installedVersionName = instName,
            installedApkSha256 = devStatus.apkSha256.ifBlank { if (isInstalled) existing.apkSha256 else "" },
            installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: existing.installedVia,
            runUpdatedAtMs = runUpdatedMs.takeIf { it > 0L } ?: existing.runUpdatedAtMs,
          )
        } else {
          existing.copy(
            stage = WidgetRepoStage.STAGED,
            badgeText = if (devStatus.isInstalled) "UPDATE" else "NEW",
            detailText =
              if (devStatus.isInstalled) "Update · ${stagedRunTag}Ready · Tap to update"
              else "NEW · ${stagedRunTag}Ready · Tap to install",
            branch = branch.ifBlank { existing.branch },
            workflowTitle = displayTitle.ifBlank { existing.workflowTitle },
            htmlUrl = htmlUrl.ifBlank { existing.htmlUrl },
            downloadUrl = bestUrl.ifBlank { existing.downloadUrl },
            assetName = bestAssetName.ifBlank { existing.assetName },
            sizeBytes = bestSize.takeIf { it > 0L } ?: existing.sizeBytes,
            artifactId = bestArtifactId.takeIf { it > 0L } ?: existing.artifactId,
            artifactDigestSha256 = bestDigest.ifBlank { existing.artifactDigestSha256 },
            installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
            installedRunNumber = devStatus.installedRunNumber,
            isInstalledOnDevice = devStatus.isInstalled,
            installedVersionCode = devStatus.versionCode,
            installedVersionName = devStatus.versionName,
            installedApkSha256 = devStatus.apkSha256,
            installedVia =
              if (devStatus.isInstalled) {
                devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: existing.installedVia
              } else {
                InstallSource.UNKNOWN
              },
            runUpdatedAtMs = runUpdatedMs.takeIf { it > 0L } ?: existing.runUpdatedAtMs,
          )
        }
      } else if (existing.stage == WidgetRepoStage.INSTALLED && existing.apkPackageName.isNotBlank()) {
        val installedInfo = ApkPackageInstaller.getInstalledAppInfo(context, existing.apkPackageName)
        val liveSha = normalizeSha256Digest(installedInfo?.apkSha256)
        val shaMatches =
          existing.apkSha256.isNotBlank() &&
            liveSha.isNotBlank() &&
            normalizeSha256Digest(existing.apkSha256) == liveSha
        val presentFallback =
          installedInfo != null &&
            (existing.apkSha256.isBlank() || liveSha.isBlank())
        val installedIsNewer =
          installedInfo != null &&
            existing.apkVersionCode > 0L &&
            installedInfo.versionCode > existing.apkVersionCode
        if (shaMatches || presentFallback || installedIsNewer) {
          val devStatus = resolveDeviceInstalledRun(context, slug, existing.apkPackageName)
          if (shaMatches || presentFallback) {
            recordInstalledRun(
              context = context,
              repoSlug = slug,
              runNumber = runNumber,
              packageName = existing.apkPackageName,
              sha256 = liveSha.ifBlank { existing.apkSha256 },
              assetName = bestAssetName.ifBlank { existing.assetName },
              artifactId = bestArtifactId.takeIf { it > 0L } ?: existing.artifactId,
              artifactDigestSha256 = bestDigest.ifBlank { existing.artifactDigestSha256 },
            )
          }
          val resolvedInstalledAt =
            installedInfo?.lastUpdateTime?.takeIf { it > 0L } ?: existing.installedAtMs
          val instCode = installedInfo?.versionCode?.takeIf { it > 0L } ?: existing.installedVersionCode
          val instName = installedInfo?.versionName.orEmpty().ifBlank { existing.installedVersionName }
          val resolvedRun = if (shaMatches || presentFallback) runNumber else devStatus.installedRunNumber
          return existing.copy(
            detailText =
              formatInstalledDetail(
                runNumber = resolvedRun,
                installedAtMs = resolvedInstalledAt,
                versionName = instName,
                versionCode = instCode,
              ),
            branch = branch.ifBlank { existing.branch },
            workflowTitle = displayTitle.ifBlank { existing.workflowTitle },
            htmlUrl = htmlUrl.ifBlank { existing.htmlUrl },
            downloadUrl = bestUrl.ifBlank { existing.downloadUrl },
            assetName = bestAssetName.ifBlank { existing.assetName },
            sizeBytes = bestSize.takeIf { it > 0L } ?: existing.sizeBytes,
            artifactId = bestArtifactId.takeIf { it > 0L } ?: existing.artifactId,
            artifactDigestSha256 = bestDigest.ifBlank { existing.artifactDigestSha256 },
            installedAtMs = resolvedInstalledAt,
            installedRunNumber = resolvedRun,
            isInstalledOnDevice = true,
            installedVersionCode = instCode,
            installedVersionName = instName,
            installedApkSha256 = liveSha.ifBlank { existing.installedApkSha256 },
            installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: existing.installedVia,
            runUpdatedAtMs = runUpdatedMs.takeIf { it > 0L } ?: existing.runUpdatedAtMs,
          )
        }
      }
    }

    // Check if an APK for this exact repo, run, and artifact already exists in apks/
    if (runNumber > 0 && bestArtifactId > 0L) {
      val repoShort = slug.substringAfter("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
      val runPrefix = "${buildRunPrefix(repoShort, runNumber, bestArtifactId)}_"
      val apksDir = ZipExtractionEngine(context).getCentralOutputDir()
      val existingApks =
        apksDir.listFiles()
          ?.filter { it.isFile && it.name.startsWith(runPrefix) && it.name.lowercase().endsWith(".apk") }
          .orEmpty()
      val matchedDiskApk = ApkPackageInstaller.pickBestApkFromFiles(existingApks)
      if (matchedDiskApk != null) {
        val pkgInfo = ApkPackageInstaller.inspectApkPackage(context, matchedDiskApk)
        val apkSha = ApkPackageInstaller.computeFileSha256(matchedDiskApk).orEmpty()
        if (pkgInfo != null) {
          val isInstalled =
            ApkPackageInstaller.isStagedApkCurrentlyInstalled(
              context = context,
              packageName = pkgInfo.packageName,
              requiredVersionCode = pkgInfo.versionCode,
              requiredVersionName = pkgInfo.versionName,
              stagedApkSha256 = apkSha,
              stagedApkFile = matchedDiskApk,
            )
          val devStatus = resolveDeviceInstalledRun(context, slug, pkgInfo.packageName)
          val installedIsNewer =
            devStatus.isInstalled &&
              pkgInfo.versionCode > 0L &&
              devStatus.versionCode > pkgInfo.versionCode
          val effectiveInstalled = isInstalled || installedIsNewer
          if (isInstalled) {
            recordInstalledRun(
              context = context,
              repoSlug = slug,
              runNumber = runNumber,
              packageName = pkgInfo.packageName,
              sha256 = apkSha,
              assetName = bestAssetName,
              artifactId = bestArtifactId,
              artifactDigestSha256 = bestDigest,
            )
          } else if (!installedIsNewer) {
            recordInstalledRun(context, slug, 0, pkgInfo.packageName, "")
          }
          val stagedRunTag = "#$runNumber · "
          val resolvedInstalledAt =
            when {
              effectiveInstalled -> resolveInstalledTimestamp(context, pkgInfo.packageName, existing?.installedAtMs ?: 0L)
              devStatus.isInstalled -> devStatus.lastUpdateTime
              else -> 0L
            }
          return RepoWidgetItem(
            repoSlug = slug,
            runId = runId,
            runNumber = runNumber,
            branch = branch,
            workflowTitle = displayTitle,
            stage = if (effectiveInstalled) WidgetRepoStage.INSTALLED else WidgetRepoStage.STAGED,
            progressPercent = 100,
            badgeText =
              when {
                effectiveInstalled -> "INSTALLED"
                devStatus.isInstalled -> "UPDATE"
                else -> "NEW"
              },
            detailText =
              when {
                effectiveInstalled ->
                  formatInstalledDetail(
                    runNumber = if (isInstalled) runNumber else devStatus.installedRunNumber,
                    installedAtMs = resolvedInstalledAt,
                    versionName = devStatus.versionName.ifBlank { pkgInfo.versionName },
                    versionCode = devStatus.versionCode.takeIf { it > 0L } ?: pkgInfo.versionCode,
                  )
                devStatus.isInstalled -> "Update · ${stagedRunTag}Ready · Tap to update"
                else -> "NEW · ${stagedRunTag}Ready · Tap to install"
              },
            downloadUrl = bestUrl,
            assetName = bestAssetName,
            sizeBytes = bestSize,
            htmlUrl = htmlUrl,
            stagedFolderPath = apksDir.absolutePath,
            stagedApkPath = matchedDiskApk.absolutePath,
            stagedApkCount = existingApks.size,
            apkPackageName = pkgInfo.packageName,
            apkVersionName = pkgInfo.versionName,
            apkVersionCode = pkgInfo.versionCode,
            artifactId = bestArtifactId,
            apkSha256 = apkSha,
            artifactDigestSha256 = bestDigest,
            installedAtMs = resolvedInstalledAt,
            installedRunNumber = if (isInstalled) runNumber else devStatus.installedRunNumber,
            isInstalledOnDevice = effectiveInstalled || devStatus.isInstalled,
            installedVersionCode = if (devStatus.isInstalled) devStatus.versionCode else if (effectiveInstalled) pkgInfo.versionCode else 0L,
            installedVersionName = if (devStatus.isInstalled) devStatus.versionName else if (effectiveInstalled) pkgInfo.versionName else "",
            installedApkSha256 = if (devStatus.isInstalled) devStatus.apkSha256.ifBlank { if (isInstalled) apkSha else "" } else if (isInstalled) apkSha else "",
            installedVia = devStatus.installedVia.takeIf { it != InstallSource.UNKNOWN } ?: (existing?.installedVia ?: InstallSource.UNKNOWN),
            runUpdatedAtMs = runUpdatedMs,
          )
        }
      }
    }

    // Before marking READY for download, check if the live installed APK matches this artifact via SHA-256
    val shaMatch =
      checkInstalledMatchBySha256(
        context = context,
        repoSlug = slug,
        packageHint = existing?.apkPackageName.orEmpty(),
        artifactId = bestArtifactId,
        artifactDigestSha256 = bestDigest,
      )
    val devStatus = resolveDeviceInstalledRun(context, slug, shaMatch.packageName.ifBlank { existing?.apkPackageName.orEmpty() })
    if (shaMatch.matched) {
      val resolvedInstalledAt =
        resolveInstalledTimestamp(context, shaMatch.packageName, shaMatch.installedAtMs.takeIf { it > 0L } ?: (existing?.installedAtMs ?: 0L))
      recordInstalledRun(
        context = context,
        repoSlug = slug,
        runNumber = runNumber,
        packageName = shaMatch.packageName,
        sha256 = shaMatch.installedApkSha256,
        assetName = bestAssetName,
        artifactId = bestArtifactId,
        artifactDigestSha256 = bestDigest,
      )
      return RepoWidgetItem(
        repoSlug = slug,
        runId = runId,
        runNumber = runNumber,
        branch = branch,
        workflowTitle = displayTitle,
        stage = WidgetRepoStage.INSTALLED,
        progressPercent = 100,
        badgeText = "INSTALLED",
        detailText =
          formatInstalledDetail(
            runNumber = runNumber,
            installedAtMs = resolvedInstalledAt,
            versionName = devStatus.versionName,
            versionCode = devStatus.versionCode,
          ),
        downloadUrl = bestUrl,
        assetName = bestAssetName,
        sizeBytes = bestSize,
        htmlUrl = htmlUrl,
        apkPackageName = shaMatch.packageName,
        artifactId = bestArtifactId,
        apkSha256 = shaMatch.installedApkSha256,
        artifactDigestSha256 = bestDigest,
        installedAtMs = resolvedInstalledAt,
        installedRunNumber = runNumber.takeIf { it > 0 } ?: shaMatch.matchedRunNumber,
        isInstalledOnDevice = true,
        installedVersionCode = devStatus.versionCode,
        installedVersionName = devStatus.versionName,
        installedApkSha256 = shaMatch.installedApkSha256.ifBlank { devStatus.apkSha256 },
        runUpdatedAtMs = runUpdatedMs,
      )
    }

    val sizeTag = if (bestSize > 0L) " (${FormatUtils.formatBytes(bestSize)})" else ""
    val hasValidArtifact = bestUrl.isNotBlank()
    val pendingLabel = if (devStatus.isInstalled) "UPDATE" else "NEW"
    val pendingPrefix = if (devStatus.isInstalled) "Update" else "NEW"
    return RepoWidgetItem(
      repoSlug = slug,
      runId = runId,
      runNumber = runNumber,
      branch = branch,
      workflowTitle = displayTitle,
      stage = WidgetRepoStage.READY,
      progressPercent = 100,
      badgeText = if (hasValidArtifact) pendingLabel else "100%",
      detailText =
        if (hasValidArtifact) "$pendingPrefix · $runTag$branchTag$bestAssetName$sizeTag"
        else "${runTag}Passed · No artifact found",
      downloadUrl = bestUrl,
      assetName = bestAssetName,
      sizeBytes = bestSize,
      htmlUrl = htmlUrl,
      apkPackageName = devStatus.packageName,
      artifactId = bestArtifactId,
      artifactDigestSha256 = bestDigest,
      installedAtMs = if (devStatus.isInstalled) devStatus.lastUpdateTime else 0L,
      installedRunNumber = devStatus.installedRunNumber,
      isInstalledOnDevice = devStatus.isInstalled,
      installedVersionCode = devStatus.versionCode,
      installedVersionName = devStatus.versionName,
      installedApkSha256 = devStatus.apkSha256,
      runUpdatedAtMs = runUpdatedMs,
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
      useCaches = false
      connectTimeout = 15_000
      readTimeout = 20_000
      setRequestProperty("Accept", "application/vnd.github+json")
      setRequestProperty("Cache-Control", "no-cache")
      setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
      setRequestProperty("User-Agent", USER_AGENT)
      if (token.isNotBlank()) {
        setRequestProperty("Authorization", "Bearer $token")
      }
    }
  }

  private fun readHttpErrorMessage(conn: HttpURLConnection, code: Int): String {
    val apiMsg =
      runCatching {
        val body = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (body.isBlank()) ""
        else runCatching { JSONObject(body).optString("message") }.getOrDefault("").ifBlank { body.take(120) }
      }.getOrDefault("")
    return when (code) {
      401 -> "GitHub token rejected (401) — update token in Settings"
      403 -> if (apiMsg.isNotBlank()) "Access denied (403): $apiMsg" else "Access denied (403) — check token scope"
      404 -> "Artifact not found (404)"
      410 -> "Artifact expired (410) — run a new build"
      else -> if (apiMsg.isNotBlank()) "HTTP $code: $apiMsg" else "HTTP $code"
    }
  }

  private fun openDownloadConnection(url: String, token: String): HttpURLConnection {
    var currentUrl = url
    repeat(6) {
      val isGitHubApi = currentUrl.contains("api.github.com", ignoreCase = true)
      val conn =
        (URL(currentUrl).openConnection() as HttpURLConnection).apply {
          instanceFollowRedirects = false
          requestMethod = "GET"
          connectTimeout = 20_000
          readTimeout = 90_000
          setRequestProperty("User-Agent", USER_AGENT)
          setRequestProperty("Accept", if (isGitHubApi) "application/vnd.github+json" else "*/*")
          if (token.isNotBlank() && isGitHubApi) {
            setRequestProperty("Authorization", "Bearer $token")
          }
        }
      val code = conn.responseCode
      if (code in listOf(301, 302, 303, 307, 308)) {
        val next = conn.getHeaderField("Location")
        conn.disconnect()
        if (next.isNullOrBlank()) throw IllegalStateException("Empty redirect location")
        currentUrl = URL(URL(currentUrl), next).toString()
      } else {
        return conn
      }
    }
    throw IllegalStateException("Too many redirects")
  }

  private fun markRunIfNew(context: Context, keyName: String, repoSlug: String, runId: Long): Boolean {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val key = "${repoSlug.lowercase()}:$runId"
    val existing = prefs.getStringSet(keyName, emptySet())?.toMutableSet() ?: mutableSetOf()
    if (existing.contains(key)) return false
    existing.add(key)
    val trimmed = if (existing.size > 150) existing.drop(existing.size - 150).toSet() else existing
    prefs.edit().putStringSet(keyName, trimmed).apply()
    return true
  }
}
