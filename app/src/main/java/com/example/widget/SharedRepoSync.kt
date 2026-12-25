package com.example.widget

import android.content.Context
import android.content.Intent
import android.util.Base64
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class SharedSyncConfig(
  val repoSlug: String = "",
  val filePath: String = SharedRepoSync.DEFAULT_SYNC_PATH,
  val lastSyncedAt: Long = 0L,
)

object SharedRepoSync {
  const val DEFAULT_SYNC_PATH = "repos.conf"
  private const val PREFS_NAME = "build_progress_widget_prefs"
  private const val KEY_SYNC_REPO = "shared_sync_repo"
  private const val KEY_SYNC_PATH = "shared_sync_path"
  private const val KEY_SYNC_UPDATED_AT = "shared_sync_updated_at"
  private const val USER_AGENT = "GitHubAssistant-Android/1.0"
  private const val WINDOWS_SCRIPT_ASSET = "windows-apk-manager.ps1"

  fun loadConfig(context: Context): SharedSyncConfig {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val repo = prefs.getString(KEY_SYNC_REPO, "") ?: ""
    val path = sanitizePath(prefs.getString(KEY_SYNC_PATH, DEFAULT_SYNC_PATH) ?: DEFAULT_SYNC_PATH)
    val updatedAt = prefs.getLong(KEY_SYNC_UPDATED_AT, 0L)
    return SharedSyncConfig(repoSlug = repo, filePath = path, lastSyncedAt = updatedAt)
  }

  fun saveConfig(context: Context, repoSlug: String, filePath: String) {
    val cleanRepo = WidgetSyncEngine.extractRepoSlug(repoSlug) ?: repoSlug.trim()
    val cleanPath = sanitizePath(filePath)
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_SYNC_REPO, cleanRepo)
      .putString(KEY_SYNC_PATH, cleanPath)
      .apply()
  }

  private fun markSynced(context: Context) {
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putLong(KEY_SYNC_UPDATED_AT, System.currentTimeMillis())
      .apply()
  }

  fun sanitizePath(raw: String): String {
    val cleaned =
      raw.trim()
        .replace('\\', '/')
        .trimStart('/')
        .split('/')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .joinToString("/")
    return cleaned.ifBlank { DEFAULT_SYNC_PATH }
  }

  fun formatReposConf(repos: List<String>): String {
    val clean = repos.mapNotNull { WidgetSyncEngine.extractRepoSlug(it) }.distinctBy { it.lowercase() }
    return buildString {
      appendLine("# Shared Archive Watcher repository list")
      appendLine("# Used by Android (Archive Watcher), Windows (Windows-APK-Manager.ps1), and Termux")
      clean.forEach { appendLine(it) }
    }
  }

  fun parseReposConf(content: String): List<String> {
    return content.lineSequence()
      .map { it.substringBefore('#').trim() }
      .filter { it.isNotBlank() }
      .map { it.substringBefore('|').trim() }
      .mapNotNull { WidgetSyncEngine.extractRepoSlug(it) }
      .distinctBy { it.lowercase() }
      .toList()
  }

  private fun encodePathSegments(path: String): String {
    return sanitizePath(path)
      .split('/')
      .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
  }

  suspend fun pullReposFromGitHub(
    context: Context,
    token: String,
    rawRepoSlug: String,
    rawPath: String,
  ): Result<List<String>> = withContext(Dispatchers.IO) {
    val cleanToken = WidgetSyncEngine.normalizeToken(token)
    val repoSlug = WidgetSyncEngine.extractRepoSlug(rawRepoSlug)
      ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid shared owner/repo"))
    if (cleanToken.isBlank()) {
      return@withContext Result.failure(IllegalStateException("Save a GitHub token first"))
    }
    val path = sanitizePath(rawPath)
    val apiUrl = "https://api.github.com/repos/$repoSlug/contents/${encodePathSegments(path)}"
    runCatching {
      val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 15_000
        readTimeout = 20_000
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("Authorization", "Bearer $cleanToken")
        setRequestProperty("User-Agent", USER_AGENT)
      }
      try {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code == 404) {
          throw IllegalStateException("$path not found in $repoSlug — Push first to create it")
        }
        if (code !in 200..299) {
          throw IllegalStateException("GitHub API $code pulling $path")
        }
        val json = JSONObject(body)
        val encoded = json.optString("content").replace("\n", "").replace("\r", "")
        val decoded = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        val repos = parseReposConf(decoded)
        saveConfig(context, repoSlug, path)
        markSynced(context)
        repos
      } finally {
        conn.disconnect()
      }
    }
  }

  suspend fun pushReposToGitHub(
    context: Context,
    token: String,
    rawRepoSlug: String,
    rawPath: String,
    repos: List<String>,
  ): Result<Int> = withContext(Dispatchers.IO) {
    val cleanToken = WidgetSyncEngine.normalizeToken(token)
    val repoSlug = WidgetSyncEngine.extractRepoSlug(rawRepoSlug)
      ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid shared owner/repo"))
    if (cleanToken.isBlank()) {
      return@withContext Result.failure(IllegalStateException("Save a GitHub token first"))
    }
    val path = sanitizePath(rawPath)
    val apiUrl = "https://api.github.com/repos/$repoSlug/contents/${encodePathSegments(path)}"
    runCatching {
      val existingSha = fetchExistingSha(apiUrl, cleanToken)
      val confText = formatReposConf(repos)
      val contentB64 = Base64.encodeToString(confText.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
      val payload =
        JSONObject().apply {
          put("message", "Update shared repos.conf from Archive Watcher")
          put("content", contentB64)
          if (!existingSha.isNullOrBlank()) {
            put("sha", existingSha)
          }
        }.toString()

      val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
        requestMethod = "PUT"
        doOutput = true
        connectTimeout = 15_000
        readTimeout = 20_000
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("Authorization", "Bearer $cleanToken")
        setRequestProperty("User-Agent", USER_AGENT)
      }
      try {
        conn.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload) }
        val code = conn.responseCode
        if (code !in 200..299) {
          val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
          throw IllegalStateException("GitHub API $code pushing $path${if (err.isNotBlank()) ": ${err.take(120)}" else ""}")
        }
        saveConfig(context, repoSlug, path)
        markSynced(context)
        parseReposConf(confText).size
      } finally {
        conn.disconnect()
      }
    }
  }

  private fun fetchExistingSha(apiUrl: String, token: String): String? {
    val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      connectTimeout = 15_000
      readTimeout = 15_000
      setRequestProperty("Accept", "application/vnd.github+json")
      setRequestProperty("Authorization", "Bearer $token")
      setRequestProperty("User-Agent", USER_AGENT)
    }
    return try {
      if (conn.responseCode in 200..299) {
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        JSONObject(body).optString("sha").takeIf { it.isNotBlank() }
      } else {
        null
      }
    } catch (_: Exception) {
      null
    } finally {
      conn.disconnect()
    }
  }

  fun shareReposConf(context: Context, repos: List<String>) {
    val text = formatReposConf(repos)
    val intent =
      Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "repos.conf")
        putExtra(Intent.EXTRA_TEXT, text)
      }
    context.startActivity(Intent.createChooser(intent, "Export shared repos.conf"))
  }

  fun shareWindowsCompanionScript(context: Context): Result<Unit> = runCatching {
    val outFile = File(context.cacheDir, "Windows-APK-Manager.ps1")
    context.assets.open(WINDOWS_SCRIPT_ASSET).use { input ->
      outFile.outputStream().use { output -> input.copyTo(output) }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
    val intent =
      Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Windows-APK-Manager.ps1")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    val chooser =
      Intent.createChooser(intent, "Share Windows APK Manager script").apply {
        if (context !is android.app.Activity) {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      }
    context.startActivity(chooser)
  }
}
