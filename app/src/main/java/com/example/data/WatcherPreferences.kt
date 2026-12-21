package com.example.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WatcherConfig(
  val watchFolderUri: String? = null,
  val watchFolderLabel: String = "Downloaded Zips (downloaded_zips)",
  val outputFolderUri: String? = null,
  val outputFolderLabel: String = "Extracted APKs (extracted_apks)",
  val useAppCentralFolder: Boolean = true,
  val pollIntervalSeconds: Int = 15,
  val autoExtract: Boolean = true,
  val autoDownloadBuilds: Boolean = true,
  val manualInstallOnFailure: Boolean = true,
  val notificationsEnabled: Boolean = true,
  val maxExtractSizeMb: Int = 250,
  val repoUrl: String = "https://github.com/sfw5/gh-android-watcher",
  val trackedRepos: List<String> = listOf("https://github.com/sfw5/gh-android-watcher"),
  val githubToken: String = "",
  val lastScanAt: Long? = null,
)

class WatcherPreferences(context: Context) {
  private val appContext = context.applicationContext
  private val prefs: SharedPreferences =
    appContext.getSharedPreferences("watcher_prefs", Context.MODE_PRIVATE)

  private val _config: MutableStateFlow<WatcherConfig> = getOrCreateFlow(prefs)
  val config: StateFlow<WatcherConfig> = _config.asStateFlow()

  fun update(transform: (WatcherConfig) -> WatcherConfig) {
    synchronized(flowLock) {
      val nextRaw = transform(_config.value)
      val normalizedToken =
        com.example.engine.GitHubArtifactFetcher.normalizeToken(nextRaw.githubToken)
      val next = nextRaw.copy(githubToken = normalizedToken)
      prefs.edit().apply {
        if (next.watchFolderUri != null) putString(KEY_WATCH_URI, next.watchFolderUri)
        else remove(KEY_WATCH_URI)
        putString(KEY_WATCH_LABEL, next.watchFolderLabel)
        if (next.outputFolderUri != null) putString(KEY_OUTPUT_URI, next.outputFolderUri)
        else remove(KEY_OUTPUT_URI)
        putString(KEY_OUTPUT_LABEL, next.outputFolderLabel)
        putBoolean(KEY_USE_APP_CENTRAL, next.useAppCentralFolder)
        putInt(KEY_POLL_INTERVAL, next.pollIntervalSeconds)
        putBoolean(KEY_AUTO_EXTRACT, next.autoExtract)
        putBoolean(KEY_AUTO_DOWNLOAD, next.autoDownloadBuilds)
        putBoolean(KEY_MANUAL_INSTALL_ON_FAILURE, next.manualInstallOnFailure)
        putBoolean(KEY_NOTIFICATIONS, next.notificationsEnabled)
        putInt(KEY_MAX_EXTRACT_MB, next.maxExtractSizeMb)
        putString(KEY_REPO_URL, next.repoUrl)
        putString(KEY_TRACKED_REPOS, next.trackedRepos.distinct().joinToString("\n"))
        if (normalizedToken.isNotBlank()) putString(KEY_GITHUB_TOKEN, normalizedToken)
        else remove(KEY_GITHUB_TOKEN)
        if (next.lastScanAt != null) putLong(KEY_LAST_SCAN_AT, next.lastScanAt)
        else remove(KEY_LAST_SCAN_AT)
        apply()
      }
      _config.value = next
    }
  }

  companion object {
    private val flowLock = Any()

    @Volatile
    private var sharedFlow: MutableStateFlow<WatcherConfig>? = null

    private fun getOrCreateFlow(prefs: SharedPreferences): MutableStateFlow<WatcherConfig> {
      return sharedFlow ?: synchronized(flowLock) {
        sharedFlow ?: MutableStateFlow(readConfigFromPrefs(prefs)).also { sharedFlow = it }
      }
    }

    private fun readConfigFromPrefs(prefs: SharedPreferences): WatcherConfig {
      val lastScan = prefs.getLong(KEY_LAST_SCAN_AT, 0L).takeIf { it > 0L }
      val primaryRepo =
        prefs.getString(KEY_REPO_URL, "https://github.com/sfw5/gh-android-watcher")
          ?: "https://github.com/sfw5/gh-android-watcher"
      val savedReposRaw = prefs.getString(KEY_TRACKED_REPOS, null)
      val trackedRepos =
        if (savedReposRaw != null) {
          savedReposRaw.lines().map { it.trim() }.filter { it.isNotBlank() }.distinct()
        } else {
          listOf(primaryRepo).filter { it.isNotBlank() }
        }
      return WatcherConfig(
        watchFolderUri = prefs.getString(KEY_WATCH_URI, null),
        watchFolderLabel =
          prefs.getString(KEY_WATCH_LABEL, "Downloaded Zips (downloaded_zips)")
            ?: "Downloaded Zips (downloaded_zips)",
        outputFolderUri = prefs.getString(KEY_OUTPUT_URI, null),
        outputFolderLabel =
          prefs.getString(KEY_OUTPUT_LABEL, "Extracted APKs (extracted_apks)")
            ?: "Extracted APKs (extracted_apks)",
        useAppCentralFolder = prefs.getBoolean(KEY_USE_APP_CENTRAL, true),
        pollIntervalSeconds = prefs.getInt(KEY_POLL_INTERVAL, 15).coerceIn(5, 300),
        autoExtract = prefs.getBoolean(KEY_AUTO_EXTRACT, true),
        autoDownloadBuilds = prefs.getBoolean(KEY_AUTO_DOWNLOAD, true),
        manualInstallOnFailure = prefs.getBoolean(KEY_MANUAL_INSTALL_ON_FAILURE, true),
        notificationsEnabled = prefs.getBoolean(KEY_NOTIFICATIONS, true),
        maxExtractSizeMb = prefs.getInt(KEY_MAX_EXTRACT_MB, 250).coerceIn(10, 1024),
        repoUrl = primaryRepo,
        trackedRepos = trackedRepos,
        githubToken =
          com.example.engine.GitHubArtifactFetcher.normalizeToken(
            prefs.getString(KEY_GITHUB_TOKEN, "") ?: ""
          ),
        lastScanAt = lastScan,
      )
    }

    private const val KEY_WATCH_URI = "watch_uri"
    private const val KEY_WATCH_LABEL = "watch_label"
    private const val KEY_OUTPUT_URI = "output_uri"
    private const val KEY_OUTPUT_LABEL = "output_label"
    private const val KEY_USE_APP_CENTRAL = "use_app_central"
    private const val KEY_POLL_INTERVAL = "poll_interval"
    private const val KEY_AUTO_EXTRACT = "auto_extract"
    private const val KEY_AUTO_DOWNLOAD = "auto_download_builds"
    private const val KEY_MANUAL_INSTALL_ON_FAILURE = "manual_install_on_failure"
    private const val KEY_NOTIFICATIONS = "notifications_enabled"
    private const val KEY_MAX_EXTRACT_MB = "max_extract_mb"
    private const val KEY_REPO_URL = "repo_url"
    private const val KEY_TRACKED_REPOS = "tracked_repos"
    private const val KEY_GITHUB_TOKEN = "github_token"
    private const val KEY_LAST_SCAN_AT = "last_scan_at"
  }
}
