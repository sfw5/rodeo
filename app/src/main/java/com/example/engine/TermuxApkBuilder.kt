package com.example.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap

data class TermuxConfig(
  val autoBuildSourceZipsEnabled: Boolean = true,
  val buildVariant: String = "debug",
  val isTermuxInstalled: Boolean = false,
  val hasRunCommandPermission: Boolean = false,
)

data class TermuxBuildJob(
  val id: String,
  val projectName: String,
  val zipName: String,
  val extractedSourceDir: String,
  val sharedInputPath: String,
  val sharedOutputDir: String,
  val variant: String,
  val statusText: String,
  val triggeredAtMs: Long,
  val command: String = "",
  val builtApkPath: String = "",
)

data class TermuxLiveBuildStatus(
  val state: String,
  val slug: String,
  val detail: String,
  val updatedAtMs: Long,
)

sealed interface TermuxStatusEvent {
  data class Progress(
    val jobId: String,
    val projectName: String,
    val statusText: String,
  ) : TermuxStatusEvent

  data class ApkReady(
    val jobId: String,
    val projectName: String,
    val apkPath: String,
    val displayLabel: String,
  ) : TermuxStatusEvent

  data class Failed(
    val jobId: String,
    val projectName: String,
    val outputDir: String,
    val message: String,
    val needsSetup: Boolean = false,
  ) : TermuxStatusEvent
}

sealed interface TermuxLaunchResult {
  data class Started(val job: TermuxBuildJob, val command: String) : TermuxLaunchResult
  data class TermuxNotInstalled(val command: String) : TermuxLaunchResult
  data class PermissionRequired(val command: String) : TermuxLaunchResult
  data class LaunchFailed(val reason: String, val fallbackCommand: String) : TermuxLaunchResult
}

/**
 * Coordinates automatic APK builds via Termux (`com.termux`) whenever new `.zip` exports appear
 * in `/storage/emulated/0/Download` or an export subfolder. Uses a persistent shared keystore
 * (`~/.archivewatcher/shared-debug.keystore` or repo keystore) so repeated builds match signing
 * certificates without mismatch loops.
 */
object TermuxApkBuilder {
  const val TERMUX_PACKAGE = "com.termux"
  const val TERMUX_ACTIVITY = "com.termux.app.TermuxActivity"
  const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
  const val ACTION_TERMUX_RUN_COMMAND = "com.termux.RUN_COMMAND"
  const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

  const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
  const val EXTRA_COMMAND_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
  const val EXTRA_COMMAND_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
  const val EXTRA_COMMAND_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
  const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
  const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

  const val UNIFIED_VERSION_EPOCH_BASE_SEC = 1_704_067_200L

  const val BUILD_STATUS_FILENAME = ".build_status"
  const val BUILD_LOG_FILENAME = "last_build.log"
  const val INSTALLED_VERSIONS_FILENAME = ".installed_versions"

  const val BUILT_APK_SUBFOLDER = "ArchiveWatcher_Built"
  const val SHARED_SOURCES_SUBFOLDER = "ArchiveWatcher_Sources"
  const val KEYSTORE_VISIBLE_SUBFOLDER = "ArchiveWatcher_Keystore"
  const val DEFAULT_AI_STUDIO_FOLDER = "/storage/emulated/0/Download/ai-studio"

  private const val PREFS_NAME = "termux_apk_builder_prefs"
  private const val KEY_RECENT_JOBS = "termux_recent_jobs_json"
  private const val MAX_RECENT_JOBS = 8

  fun loadConfig(context: Context): TermuxConfig {
    val appCtx = context.applicationContext
    return TermuxConfig(
      autoBuildSourceZipsEnabled = true,
      buildVariant = "debug",
      isTermuxInstalled = isTermuxInstalled(appCtx),
      hasRunCommandPermission = hasRunCommandPermission(appCtx),
    )
  }

  fun isTermuxInstalled(context: Context): Boolean {
    return runCatching {
      val pm = context.packageManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(TERMUX_PACKAGE, 0)
      }
      true
    }.getOrDefault(false)
  }

  fun hasRunCommandPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(context, PERMISSION_RUN_COMMAND) ==
      PackageManager.PERMISSION_GRANTED
  }

  fun isRunCommandPermissionRuntimeDeclared(context: Context): Boolean {
    return runCatching {
      val pm = context.packageManager
      val permInfo = pm.getPermissionInfo(PERMISSION_RUN_COMMAND, 0)
      val protection =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) permInfo.protection
        else @Suppress("DEPRECATION") (permInfo.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE)
      protection == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
    }.getOrDefault(false)
  }

  fun loadRecentJobs(context: Context): List<TermuxBuildJob> {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_RECENT_JOBS, "[]") ?: "[]"
    return runCatching {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val o = arr.optJSONObject(i) ?: continue
          add(
            TermuxBuildJob(
              id = o.optString("id"),
              projectName = o.optString("projectName"),
              zipName = o.optString("zipName"),
              extractedSourceDir = o.optString("extractedSourceDir"),
              sharedInputPath = o.optString("sharedInputPath"),
              sharedOutputDir = o.optString("sharedOutputDir"),
              variant = o.optString("variant", "debug"),
              statusText = o.optString("statusText"),
              triggeredAtMs = o.optLong("triggeredAtMs", 0L),
              command = o.optString("command", ""),
              builtApkPath = o.optString("builtApkPath", ""),
            ),
          )
        }
      }
    }.getOrDefault(emptyList())
  }

  fun recordJob(context: Context, job: TermuxBuildJob): List<TermuxBuildJob> {
    val appCtx = context.applicationContext
    val updated = (listOf(job) + loadRecentJobs(appCtx).filterNot { it.id == job.id }).take(MAX_RECENT_JOBS)
    val arr = JSONArray()
    updated.forEach { item ->
      arr.put(
        JSONObject().apply {
          put("id", item.id)
          put("projectName", item.projectName)
          put("zipName", item.zipName)
          put("extractedSourceDir", item.extractedSourceDir)
          put("sharedInputPath", item.sharedInputPath)
          put("sharedOutputDir", item.sharedOutputDir)
          put("variant", item.variant)
          put("statusText", item.statusText)
          put("triggeredAtMs", item.triggeredAtMs)
          if (item.command.isNotBlank()) put("command", item.command)
          if (item.builtApkPath.isNotBlank()) put("builtApkPath", item.builtApkPath)
        },
      )
    }
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_RECENT_JOBS, arr.toString())
      .commit()
    return updated
  }

  fun clearJob(context: Context, jobId: String): List<TermuxBuildJob> {
    val appCtx = context.applicationContext
    val jobs = loadRecentJobs(appCtx)
    val updated = jobs.filterNot { it.id == jobId }
    val arr = JSONArray()
    updated.forEach { item ->
      arr.put(
        JSONObject().apply {
          put("id", item.id)
          put("projectName", item.projectName)
          put("zipName", item.zipName)
          put("extractedSourceDir", item.extractedSourceDir)
          put("sharedInputPath", item.sharedInputPath)
          put("sharedOutputDir", item.sharedOutputDir)
          put("variant", item.variant)
          put("statusText", item.statusText)
          put("triggeredAtMs", item.triggeredAtMs)
          if (item.command.isNotBlank()) put("command", item.command)
          if (item.builtApkPath.isNotBlank()) put("builtApkPath", item.builtApkPath)
        },
      )
    }
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_RECENT_JOBS, arr.toString())
      .commit()
    return updated
  }

  fun clearJobs(context: Context) {
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .remove(KEY_RECENT_JOBS)
      .commit()
  }

  private val _statusEvents = MutableSharedFlow<TermuxStatusEvent>(extraBufferCapacity = 24)
  val statusEvents: SharedFlow<TermuxStatusEvent> = _statusEvents.asSharedFlow()
  private val finishedWatchDirs = ConcurrentHashMap<String, Long>()

  fun emitStatusEvent(event: TermuxStatusEvent) {
    _statusEvents.tryEmit(event)
  }

  fun markWatchFinished(outputDir: String, jobId: String = "") {
    val now = System.currentTimeMillis()
    if (outputDir.isNotBlank()) {
      finishedWatchDirs[outputDir] = now
    }
    if (jobId.isNotBlank()) {
      finishedWatchDirs["job:$jobId"] = now
    }
  }

  fun isWatchFinishedSince(outputDir: String, startedAtMs: Long, jobId: String = ""): Boolean {
    if (jobId.isNotBlank()) {
      val jobFinishedAt = finishedWatchDirs["job:$jobId"]
      if (jobFinishedAt != null && jobFinishedAt >= startedAtMs) return true
    }
    val finishedAt = finishedWatchDirs[outputDir] ?: return false
    return finishedAt >= startedAtMs
  }

  fun jobStatusFileName(jobId: String): String {
    val clean = jobId.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').take(48)
    return if (clean.isNotBlank()) "${BUILD_STATUS_FILENAME}_$clean" else BUILD_STATUS_FILENAME
  }

  fun updateJobStatus(
    context: Context,
    jobId: String,
    projectName: String,
    statusText: String,
    builtApkPath: String? = null,
  ): List<TermuxBuildJob> {
    val appCtx = context.applicationContext
    val jobs = loadRecentJobs(appCtx)
    if (jobs.isEmpty()) return jobs
    var matched = false
    val updated =
      jobs.map { item ->
        val isMatch =
          (jobId.isNotBlank() && item.id == jobId) ||
            (!matched && jobId.isBlank() && projectName.isNotBlank() && item.projectName.equals(projectName, ignoreCase = true))
        if (isMatch) {
          matched = true
          item.copy(
            statusText = statusText,
            builtApkPath = builtApkPath ?: item.builtApkPath,
          )
        } else {
          item
        }
      }
    if (!matched) return jobs
    val arr = JSONArray()
    updated.forEach { item ->
      arr.put(
        JSONObject().apply {
          put("id", item.id)
          put("projectName", item.projectName)
          put("zipName", item.zipName)
          put("extractedSourceDir", item.extractedSourceDir)
          put("sharedInputPath", item.sharedInputPath)
          put("sharedOutputDir", item.sharedOutputDir)
          put("variant", item.variant)
          put("statusText", item.statusText)
          put("triggeredAtMs", item.triggeredAtMs)
          if (item.command.isNotBlank()) put("command", item.command)
          if (item.builtApkPath.isNotBlank()) put("builtApkPath", item.builtApkPath)
        },
      )
    }
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_RECENT_JOBS, arr.toString())
      .commit()
    return updated
  }

  fun parseBuildStatusLine(raw: String?): TermuxLiveBuildStatus? {
    val line = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val parts = line.split("|", limit = 4)
    if (parts.size < 3) return null
    val state = parts[0].trim().uppercase(Locale.US)
    val slug = parts[1].trim()
    val detail = parts[2].trim()
    val tsSec = parts.getOrNull(3)?.trim()?.toLongOrNull() ?: 0L
    val tsMs = if (tsSec in 1L..9_999_999_999L) tsSec * 1000L else tsSec
    return TermuxLiveBuildStatus(state = state, slug = slug, detail = detail, updatedAtMs = tsMs)
  }

  fun readLiveBuildStatus(outputDir: String, jobId: String = ""): TermuxLiveBuildStatus? {
    if (outputDir.isBlank()) return null
    val candidates =
      buildList {
        if (jobId.isNotBlank()) add(File(outputDir, jobStatusFileName(jobId)))
        add(File(outputDir, BUILD_STATUS_FILENAME))
      }
    for (statusFile in candidates) {
      val parsed =
        runCatching {
          if (!statusFile.exists() || !statusFile.isFile) return@runCatching null
          val line = statusFile.readText(Charsets.UTF_8)
          val status = parseBuildStatusLine(line) ?: return@runCatching null
          if (status.updatedAtMs > 0L) status else status.copy(updatedAtMs = statusFile.lastModified())
        }.getOrNull()
      if (parsed != null) return parsed
    }
    return null
  }

  fun readLastBuildErrorLine(outputDir: String): String {
    if (outputDir.isBlank()) return ""
    val logFile = File(outputDir, BUILD_LOG_FILENAME)
    return runCatching {
      if (!logFile.exists() || !logFile.isFile) return@runCatching ""
      val lines = logFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
      val interesting =
        lines.lastOrNull {
          it.contains("What went wrong", ignoreCase = true) ||
            it.contains("ERROR:", ignoreCase = true) ||
            it.contains("FAILURE:", ignoreCase = true) ||
            it.contains("not found", ignoreCase = true) ||
            it.contains("Permission denied", ignoreCase = true) ||
            it.contains("SDK location", ignoreCase = true)
        }
      (interesting ?: lines.lastOrNull().orEmpty()).trim().take(180)
    }.getOrDefault("")
  }

  private fun buildStatusHelperFunction(): String {
    return """
      write_status() {
        local st="${'$'}{1:-BUILDING}"
        local sl="${'$'}{2:-app}"
        local dt="${'$'}{3:-}"
        dt="${'$'}(printf '%s' "${'$'}dt" | tr '\r\n|' '   ' | cut -c1-180)"
        local ts="${'$'}(date +%s 2>/dev/null || echo 0)"
        local payload="${'$'}st|${'$'}sl|${'$'}dt|${'$'}ts"
        if [ -n "${'$'}{JOB_STATUS_FILE:-}" ]; then
          printf '%s\n' "${'$'}payload" > "${'$'}JOB_STATUS_FILE.tmp" 2>/dev/null && mv -f "${'$'}JOB_STATUS_FILE.tmp" "${'$'}JOB_STATUS_FILE" 2>/dev/null || true
        fi
        if [ -n "${'$'}{STATUS_FILE:-}" ]; then
          printf '%s\n' "${'$'}payload" > "${'$'}STATUS_FILE.tmp" 2>/dev/null && mv -f "${'$'}STATUS_FILE.tmp" "${'$'}STATUS_FILE" 2>/dev/null || true
        fi
      }
      extract_short_err() {
        local lf="${'$'}{1:-}"
        if [ -n "${'$'}lf" ] && [ -f "${'$'}lf" ]; then
          grep -E '(\[ERROR\]|FAILURE:|What went wrong|SDK location not found|Permission denied|command not found|Could not find)' "${'$'}lf" | tail -n1 | tr '\r\n|' '   ' | cut -c1-160 || true
        fi
      }
      setup_termux_toolchain_env() {
        export PREFIX="${'$'}{PREFIX:-/data/data/com.termux/files/usr}"
        export PATH="${'$'}PREFIX/bin:${'$'}HOME/.local/bin:${'$'}PATH"
        if [ -z "${'$'}{JAVA_HOME:-}" ] || [ ! -x "${'$'}{JAVA_HOME}/bin/java" ]; then
          for jcand in "${'$'}PREFIX/lib/jvm/java-17-openjdk" "${'$'}PREFIX/lib/jvm/java-21-openjdk" "${'$'}PREFIX/opt/openjdk" "${'$'}PREFIX/share/jdk"; do
            if [ -x "${'$'}jcand/bin/java" ]; then
              export JAVA_HOME="${'$'}jcand"
              export PATH="${'$'}JAVA_HOME/bin:${'$'}PATH"
              break
            fi
          done
          if [ -z "${'$'}{JAVA_HOME:-}" ] && command -v java >/dev/null 2>&1; then
            local jbin="${'$'}(readlink -f "${'$'}(command -v java)" 2>/dev/null || command -v java)"
            export JAVA_HOME="${'$'}(dirname "${'$'}(dirname "${'$'}jbin")")"
          fi
        fi
        for cand in "${'$'}{ANDROID_SDK_ROOT:-}" "${'$'}{ANDROID_HOME:-}" "${'$'}HOME/android-sdk" "${'$'}HOME/Android/Sdk" "${'$'}PREFIX/opt/android-sdk" "${'$'}PREFIX/share/android-sdk"; do
          if [ -n "${'$'}cand" ] && [ -d "${'$'}cand" ]; then
            export ANDROID_HOME="${'$'}cand"
            export ANDROID_SDK_ROOT="${'$'}cand"
            break
          fi
        done
      }
    """.trimIndent()
  }

  private fun createTermuxResultPendingIntent(
    context: Context,
    jobId: String,
    projectName: String,
    outputDir: String,
  ): android.app.PendingIntent {
    val cbIntent =
      Intent(context, TermuxResultReceiver::class.java).apply {
        action = TermuxResultReceiver.ACTION_TERMUX_RESULT
        data = Uri.parse("archivewatcher://termux/$jobId")
        putExtra(TermuxResultReceiver.EXTRA_JOB_ID, jobId)
        putExtra(TermuxResultReceiver.EXTRA_PROJECT_NAME, projectName)
        putExtra(TermuxResultReceiver.EXTRA_OUTPUT_DIR, outputDir)
      }
    val flags =
      android.app.PendingIntent.FLAG_UPDATE_CURRENT or
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) android.app.PendingIntent.FLAG_MUTABLE else 0
    return android.app.PendingIntent.getBroadcast(
      context,
      (jobId.hashCode() and 0x7FFF) + 9100,
      cbIntent,
      flags,
    )
  }

  fun buildDownloadsInitialTreeUri(): Uri =
    Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload")

  fun buildBuiltApksInitialDocUri(): Uri =
    Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2F$BUILT_APK_SUBFOLDER")

  fun resolveSharedStoragePathFromDocId(docId: String?): String? {
    val trimmed = docId?.trim()?.takeIf { it.isNotBlank() } ?: return null
    if (trimmed.startsWith("raw:", ignoreCase = true)) {
      val rawPath = trimmed.substringAfter(":").trim().replace('\\', '/')
      if (rawPath.startsWith("/")) return rawPath
    }
    if (!trimmed.startsWith("primary:", ignoreCase = true)) return null
    val rel = trimmed.substringAfter(":").trim('/').replace('\\', '/')
    return if (rel.isBlank()) "/storage/emulated/0" else "/storage/emulated/0/$rel"
  }

  fun resolveSharedStoragePathFromTreeUri(treeUriString: String?): String? {
    val raw = treeUriString?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val docId =
      runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(raw)) }.getOrNull()
        ?: runCatching { Uri.decode(raw).substringAfter("/tree/", "") }.getOrNull()
    return resolveSharedStoragePathFromDocId(docId)
  }

  fun resolveSharedStoragePathFromDocUri(docUri: Uri?): String? {
    if (docUri == null) return null
    if (docUri.scheme == "file") {
      return docUri.path?.takeIf { it.isNotBlank() }
    }
    val docId =
      runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull()
        ?: runCatching { Uri.decode(docUri.toString()).substringAfterLast("/document/", "") }.getOrNull()
    return resolveSharedStoragePathFromDocId(docId)
  }

  /**
   * Resolves a SAF/Downloads/MediaStore URI to a shared storage path (`/storage/emulated/0/...`)
   * without requesting any storage permissions, handling `primary:`, `raw:`, and MediaStore
   * `RELATIVE_PATH` + `DISPLAY_NAME` / `_data` columns on Downloads URIs.
   */
  fun resolveSharedStoragePathFromDocUri(context: Context, docUri: Uri?): String? {
    resolveSharedStoragePathFromDocUri(docUri)?.let { return it }
    if (docUri == null) return null
    val resolver = context.contentResolver
    val candidates = linkedSetOf<String>()
    val projection =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        arrayOf(
          MediaStore.MediaColumns.DATA,
          MediaStore.MediaColumns.RELATIVE_PATH,
          MediaStore.MediaColumns.DISPLAY_NAME,
        )
      } else {
        arrayOf(
          MediaStore.MediaColumns.DATA,
          MediaStore.MediaColumns.DISPLAY_NAME,
        )
      }
    runCatching {
      resolver.query(docUri, projection, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idxData = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
          if (idxData >= 0) {
            cursor.getString(idxData)?.takeIf { it.startsWith("/") }?.let { candidates.add(it) }
          }
          val idxName = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
          val displayName = if (idxName >= 0) cursor.getString(idxName).orEmpty().trim() else ""
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val idxRel = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val relPath = if (idxRel >= 0) cursor.getString(idxRel).orEmpty().trim('/') else ""
            if (relPath.isNotBlank() && displayName.isNotBlank()) {
              candidates.add("/storage/emulated/0/$relPath/$displayName")
            }
          }
          if (displayName.isNotBlank() && docUri.authority?.contains("downloads", ignoreCase = true) == true) {
            candidates.add("/storage/emulated/0/Download/$displayName")
          }
        }
      }
    }
    return candidates.firstOrNull { path -> runCatching { File(path).exists() }.getOrDefault(false) }
  }

  fun resolveOutputBuiltApkDir(exportTreeUri: String): String {
    return "${resolveExportTargetDir(exportTreeUri).trimEnd('/')}/$BUILT_APK_SUBFOLDER"
  }

  /**
   * Resolves the subfolder inside shared storage where `.zip` exports from `/Download` should be
   * moved so Archive Watcher's SAF picker can watch them cleanly.
   */
  fun resolveExportTargetDir(exportTreeUri: String): String {
    val exportPath = resolveSharedStoragePathFromTreeUri(exportTreeUri)
    if (!exportPath.isNullOrBlank() &&
      !exportPath.trimEnd('/').equals("/storage/emulated/0/Download", ignoreCase = true)
    ) {
      return exportPath.trimEnd('/')
    }
    return DEFAULT_AI_STUDIO_FOLDER
  }

  fun sanitizeProjectSlug(raw: String): String {
    return raw
      .substringBeforeLast('.')
      .replace(Regex("[^A-Za-z0-9._-]"), "_")
      .trim('_')
      .take(40)
      .ifBlank { "project" }
  }

  fun shellSingleQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"

  fun buildSetupCommand(): String {
    return "termux-setup-storage && mkdir -p ~/.termux ~/.archivewatcher ~/.android ~/$KEYSTORE_VISIBLE_SUBFOLDER && " +
      "(grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null || " +
      "echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && " +
      "pkg update -y && pkg install -y openjdk-17 unzip aapt2 && " +
      "if [ ! -f ~/.archivewatcher/shared-debug.keystore ]; then " +
      "keytool -genkeypair -noprompt -keystore ~/.archivewatcher/shared-debug.keystore " +
      "-storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 " +
      "-dname \"CN=Android Debug,O=Android,C=US\"; fi && " +
      "cp -f ~/.archivewatcher/shared-debug.keystore ~/.android/debug.keystore && " +
      "cp -f ~/.archivewatcher/shared-debug.keystore ~/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore && " +
      "ls -la ~/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore ~/.archivewatcher/shared-debug.keystore"
  }

  /**
   * Short Termux command to reveal, locate, or create the persistent shared debug keystore
   * in a visible folder (`~/ArchiveWatcher_Keystore/debug.keystore`).
   */
  fun buildKeystoreCheckCommand(targetDir: String = DEFAULT_AI_STUDIO_FOLDER): String {
    val qTarget = shellSingleQuote(targetDir)
    return """
      TARGET_KS_DIR=$qTarget/$KEYSTORE_VISIBLE_SUBFOLDER
      mkdir -p "${'$'}HOME/.archivewatcher" "${'$'}HOME/.android" "${'$'}HOME/$KEYSTORE_VISIBLE_SUBFOLDER"
      ${buildSyncKeystoreFunction()}
      sync_keystore "" "${'$'}TARGET_KS_DIR"
      echo "--- Keystore locations ---"
      ls -la "${'$'}HOME/$KEYSTORE_VISIBLE_SUBFOLDER" "${'$'}HOME/.archivewatcher/shared-debug.keystore" "${'$'}HOME/.android/debug.keystore" 2>/dev/null || true
      if command -v keytool >/dev/null 2>&1 && [ -f "${'$'}HOME/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore" ]; then
        keytool -list -v -keystore "${'$'}HOME/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore" -storepass android -alias androiddebugkey 2>/dev/null | grep -E 'SHA256:' | head -n1 || true
      fi
    """.trimIndent()
  }

  private fun buildSyncKeystoreFunction(): String {
    return """
      sync_keystore() {
        local sroot="${'$'}{1:-}"
        local mirror_dir="${'$'}{2:-}"
        local shared_ks="${'$'}HOME/.archivewatcher/shared-debug.keystore"
        local visible_dir="${'$'}HOME/$KEYSTORE_VISIBLE_SUBFOLDER"
        local visible_ks="${'$'}visible_dir/debug.keystore"
        mkdir -p "${'$'}HOME/.archivewatcher" "${'$'}HOME/.android" "${'$'}visible_dir"
        if [ -n "${'$'}sroot" ] && [ -f "${'$'}sroot/debug.keystore.base64" ] && [ ! -f "${'$'}sroot/debug.keystore" ]; then
          tr -d '[:space:]' < "${'$'}sroot/debug.keystore.base64" | base64 -d > "${'$'}sroot/debug.keystore" 2>/dev/null || rm -f "${'$'}sroot/debug.keystore"
        fi
        local shared_chosen=""
        for ks in \
          "${'$'}shared_ks" \
          "${'$'}visible_ks" \
          "${'$'}HOME/.android/debug.keystore" \
          "${'$'}HOME/debug.keystore" \
          "${'$'}HOME/shared-debug.keystore" \
          "${'$'}{mirror_dir:+${'$'}mirror_dir/debug.keystore}" \
          "/storage/emulated/0/Download/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore" \
          "/storage/emulated/0/Download/ai-studio/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore" \
          "/storage/emulated/0/Download/debug.keystore"; do
          if [ -n "${'$'}ks" ] && [ -f "${'$'}ks" ] && [ -s "${'$'}ks" ]; then
            shared_chosen="${'$'}ks"
            break
          fi
        done
        if [ -z "${'$'}shared_chosen" ] && [ -n "${'$'}sroot" ] && [ -f "${'$'}sroot/debug.keystore" ] && [ -s "${'$'}sroot/debug.keystore" ]; then
          shared_chosen="${'$'}sroot/debug.keystore"
        fi
        if [ -z "${'$'}shared_chosen" ]; then
          if command -v keytool >/dev/null 2>&1; then
            if keytool -genkeypair -noprompt -keystore "${'$'}shared_ks" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"; then
              shared_chosen="${'$'}shared_ks"
            else
              echo "[ArchiveWatcher] Failed to generate keystore at ${'$'}shared_ks" >&2
            fi
          else
            echo "[ArchiveWatcher] keytool not found — run: pkg install -y openjdk-17" >&2
          fi
        fi
        if [ -n "${'$'}shared_chosen" ]; then
          [ "${'$'}shared_chosen" != "${'$'}shared_ks" ] && cp -f "${'$'}shared_chosen" "${'$'}shared_ks" 2>/dev/null || true
          [ "${'$'}shared_chosen" != "${'$'}HOME/.android/debug.keystore" ] && cp -f "${'$'}shared_chosen" "${'$'}HOME/.android/debug.keystore" 2>/dev/null || true
          [ "${'$'}shared_chosen" != "${'$'}visible_ks" ] && cp -f "${'$'}shared_chosen" "${'$'}visible_ks" 2>/dev/null || true
          if [ -n "${'$'}mirror_dir" ]; then
            mkdir -p "${'$'}mirror_dir" 2>/dev/null || true
            [ "${'$'}shared_chosen" != "${'$'}mirror_dir/debug.keystore" ] && cp -f "${'$'}shared_chosen" "${'$'}mirror_dir/debug.keystore" 2>/dev/null || true
          fi
        fi
        local active_ks=""
        local active_src="shared"
        if [ -n "${'$'}sroot" ] && [ -d "${'$'}sroot" ]; then
          if [ -f "${'$'}sroot/debug.keystore" ] && [ -s "${'$'}sroot/debug.keystore" ]; then
            active_ks="${'$'}sroot/debug.keystore"
            active_src="project"
          elif [ -f "${'$'}shared_ks" ] && [ -s "${'$'}shared_ks" ]; then
            cp -f "${'$'}shared_ks" "${'$'}sroot/debug.keystore" 2>/dev/null || true
            active_ks="${'$'}sroot/debug.keystore"
            active_src="shared"
          fi
        elif [ -f "${'$'}shared_ks" ] && [ -s "${'$'}shared_ks" ]; then
          active_ks="${'$'}shared_ks"
        fi
        if [ -n "${'$'}active_ks" ] && command -v keytool >/dev/null 2>&1; then
          local ks_fp="${'$'}(keytool -list -v -keystore "${'$'}active_ks" -storepass android -alias androiddebugkey 2>/dev/null | grep -m1 'SHA256:' | sed -E 's/.*SHA256:[[:space:]]*//; s/://g' | cut -c1-8 || true)"
          [ -n "${'$'}ks_fp" ] && echo "[ArchiveWatcher] Signing key (${'$'}active_src): ${'$'}ks_fp"
        fi
      }
    """.trimIndent()
  }

  fun collectInstalledVersionFloors(context: Context): Map<String, Long> {
    val appCtx = context.applicationContext
    val out = LinkedHashMap<String, Long>()
    fun record(pkg: String) {
      val clean = pkg.trim()
      if (clean.isBlank() || out.containsKey(clean)) return
      val vc = ApkPackageInstaller.getInstalledAppInfo(appCtx, clean)?.versionCode ?: 0L
      if (vc > 0L) out[clean] = vc
    }
    record(appCtx.packageName)
    runCatching {
      com.example.widget.WidgetSyncEngine.loadInstalledRunPackageNames(appCtx).forEach(::record)
      com.example.widget.WidgetSyncEngine.loadSnapshot(appCtx).repos.forEach { repo ->
        if (repo.apkPackageName.isNotBlank()) record(repo.apkPackageName)
      }
    }
    runCatching {
      val pm = appCtx.packageManager
      val categories =
        listOf(
          Intent.CATEGORY_LAUNCHER,
          Intent.CATEGORY_HOME,
          Intent.CATEGORY_INFO,
          Intent.CATEGORY_DEFAULT,
        )
      categories.forEach { category ->
        val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
        val infos =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
          } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
          }
        infos.forEach { ri ->
          val pkg = ri.activityInfo?.packageName.orEmpty()
          if (pkg.isNotBlank()) record(pkg)
        }
      }
    }
    return out
  }

  private fun formatInstalledFloorsForShell(floors: Map<String, Long>): String {
    if (floors.isEmpty()) return ""
    return floors.entries
      .filter { (pkg, vc) -> pkg.isNotBlank() && vc > 0L && !pkg.contains('\n') && !pkg.contains('=') }
      .joinToString("\n") { (pkg, vc) -> "$pkg=$vc" }
  }

  private fun buildBumpVersionFunction(): String {
    return """
      bump_project_version() {
        local sroot="${'$'}{1:-}"
        local slug="${'$'}{2:-app}"
        local floor_vc="${'$'}{3:-0}"
        local floors_blob="${'$'}{4:-}"
        case "${'$'}floor_vc" in ''|*[!0-9]*) floor_vc=0 ;; esac
        local gf=""
        for cand in "${'$'}sroot/app/build.gradle.kts" "${'$'}sroot/app/build.gradle"; do
          if [ -f "${'$'}cand" ]; then
            gf="${'$'}cand"
            break
          fi
        done
        [ -z "${'$'}gf" ] && gf="${'$'}(find "${'$'}sroot" -maxdepth 4 \( -name "build.gradle.kts" -o -name "build.gradle" \) -exec grep -l "applicationId" {} + 2>/dev/null | head -n1 || true)"
        local app_id=""
        if [ -n "${'$'}gf" ]; then
          app_id="${'$'}(grep -E '^[[:space:]]*applicationId[[:space:]]*(=|[[:space:]])' "${'$'}gf" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
          [ -z "${'$'}app_id" ] && app_id="${'$'}(grep -E '^[[:space:]]*(defaultConfig\.)?applicationId[[:space:]]*([(=]|[[:space:]])' "${'$'}gf" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
          [ -z "${'$'}app_id" ] && app_id="${'$'}(grep -E '^[[:space:]]*(android\.)?namespace[[:space:]]*([(=]|[[:space:]])' "${'$'}gf" | head -n1 | tr "'" '"' | awk -F'"' '{print $2}' || true)"
        fi
        if [ -n "${'$'}app_id" ] && [ -n "${'$'}floors_blob" ]; then
          local map_vc="${'$'}(printf '%s\n' "${'$'}floors_blob" | awk -F= -v pkg="${'$'}app_id" '$1 == pkg {print $2; exit}' 2>/dev/null || true)"
          case "${'$'}map_vc" in
            ''|*[!0-9]*) ;;
            *)
              local map_floor=${'$'}((map_vc + 1))
              [ "${'$'}map_floor" -gt "${'$'}floor_vc" ] && floor_vc="${'$'}map_floor"
              ;;
          esac
        fi
        local vkey="${'$'}(printf '%s' "${'$'}{app_id:-${'$'}slug}" | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_${'$'}//')"
        [ -n "${'$'}vkey" ] || vkey="default"
        local vfile="${'$'}HOME/.archivewatcher/ver_${'$'}vkey"
        local prev_seq=1
        local prev_vc=1
        local prev_vn=""
        if [ -f "${'$'}vfile" ]; then
          prev_seq="${'$'}(awk -F: '{print $1}' "${'$'}vfile" 2>/dev/null || echo 1)"
          prev_vc="${'$'}(awk -F: '{print $2}' "${'$'}vfile" 2>/dev/null || echo 1)"
          prev_vn="${'$'}(awk -F: '{print $3}' "${'$'}vfile" 2>/dev/null || true)"
        fi
        case "${'$'}prev_seq" in ''|*[!0-9]*) prev_seq=1 ;; esac
        case "${'$'}prev_vc" in ''|*[!0-9]*) prev_vc=1 ;; esac
        local cur_vc=1
        if [ -n "${'$'}gf" ]; then
          cur_vc="${'$'}(grep -E '^[[:space:]]*(defaultConfig\.)?versionCode([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)[0-9_]+' "${'$'}gf" | head -n1 | sed -E 's/.*versionCode([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)([0-9_]+).*/\2/' | tr -d '_' || true)"
          case "${'$'}cur_vc" in ''|*[!0-9]*) cur_vc=1 ;; esac
        fi
        local now_sec="${'$'}(date -u +%s 2>/dev/null || echo 1704067202)"
        case "${'$'}now_sec" in ''|*[!0-9]*) now_sec=1704067202 ;; esac
        local ts_vc=${'$'}((now_sec - $UNIFIED_VERSION_EPOCH_BASE_SEC))
        [ "${'$'}ts_vc" -lt 2 ] && ts_vc=2
        local utc_stamp="${'$'}(date -u +%y%m%d.%H%M%S 2>/dev/null || echo 260101.000001)"
        NEXT_SEQ=${'$'}((prev_seq + 1))
        NEXT_VC="${'$'}ts_vc"
        [ "${'$'}prev_vc" -ge "${'$'}NEXT_VC" ] && NEXT_VC=${'$'}((prev_vc + 1))
        [ "${'$'}cur_vc" -ge "${'$'}NEXT_VC" ] && NEXT_VC=${'$'}((cur_vc + 1))
        [ "${'$'}floor_vc" -gt 0 ] && [ "${'$'}NEXT_VC" -lt "${'$'}floor_vc" ] && NEXT_VC="${'$'}floor_vc"
        [ "${'$'}NEXT_VC" -gt 2147000000 ] && NEXT_VC=2147000000
        local major_minor=""
        if [ -n "${'$'}gf" ]; then
          major_minor="${'$'}(grep -A 4 -E '^[[:space:]]*(defaultConfig\.)?versionName([[:space:]]*=|[[:space:]]*\(|[[:space:]]+)' "${'$'}gf" | head -n5 | grep -oE '[0-9]+\.[0-9]+' | head -n1 || true)"
        fi
        [ -n "${'$'}major_minor" ] || major_minor="1.0"
        NEXT_VN="${'$'}{major_minor}.${'$'}{utc_stamp}"
        [ -n "${'$'}prev_vn" ] && [ "${'$'}NEXT_VN" = "${'$'}prev_vn" ] && NEXT_VN="${'$'}{NEXT_VN}.${'$'}{NEXT_SEQ}"
        printf '%s:%s:%s\n' "${'$'}NEXT_SEQ" "${'$'}NEXT_VC" "${'$'}NEXT_VN" > "${'$'}vfile"
        export AW_VERSION_CODE="${'$'}NEXT_VC"
        export AW_VERSION_NAME="${'$'}NEXT_VN"
        export GITHUB_RUN_NUMBER="${'$'}NEXT_VC"
        AW_VERSION_INIT_SCRIPT="${'$'}HOME/.archivewatcher/aw_version.init.gradle"
        printf '%s\n' \
          'gradle.beforeProject { proj ->' \
          '  def vcStr = (proj.findProperty("awVersionCode") ?: System.getenv("AW_VERSION_CODE"))?.toString()?.trim()' \
          '  def vnStr = (proj.findProperty("awVersionName") ?: System.getenv("AW_VERSION_NAME"))?.toString()?.trim()' \
          '  if (!vcStr && !vnStr) return' \
          '  def vcInt = null' \
          '  if (vcStr) { try { vcInt = Integer.parseInt(vcStr) } catch (Throwable ignored) {} }' \
          '  proj.plugins.withId("com.android.application") {' \
          '    def comps = null' \
          '    try { comps = proj.extensions.findByName("androidComponents") } catch (Throwable ignored) {}' \
          '    def applied = false' \
          '    if (comps != null) {' \
          '      try {' \
          '        comps.finalizeDsl({ ext ->' \
          '          if (vcInt != null) {' \
          '            try { ext.defaultConfig.versionCode = vcInt } catch (Throwable e1) { try { ext.defaultConfig.setVersionCode(vcInt) } catch (Throwable e2) { proj.logger.warn("[ArchiveWatcher] finalizeDsl versionCode failed: " + e2) } }' \
          '          }' \
          '          if (vnStr) {' \
          '            try { ext.defaultConfig.versionName = vnStr } catch (Throwable e1) { try { ext.defaultConfig.setVersionName(vnStr) } catch (Throwable e2) { proj.logger.warn("[ArchiveWatcher] finalizeDsl versionName failed: " + e2) } }' \
          '          }' \
          '          try {' \
          '            if (ext.productFlavors != null) {' \
          '              ext.productFlavors.all { fl ->' \
          '                if (vcInt != null && fl.versionCode != null) { try { fl.versionCode = vcInt } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] flavor versionCode failed: " + e) } }' \
          '                if (vnStr && fl.versionName != null) { try { fl.versionName = vnStr } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] flavor versionName failed: " + e) } }' \
          '              }' \
          '            }' \
          '          } catch (Throwable ignored) {}' \
          '        } as org.gradle.api.Action)' \
          '        applied = true' \
          '      } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] finalizeDsl hook failed: " + e) }' \
          '      try {' \
          '        comps.onVariants(comps.selector().all(), { variant ->' \
          '          variant.outputs.each { out ->' \
          '            if (vcInt != null) { try { out.versionCode.set(vcInt) } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] variant versionCode failed: " + e) } }' \
          '            if (vnStr) { try { out.versionName.set(vnStr) } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] variant versionName failed: " + e) } }' \
          '          }' \
          '          proj.logger.lifecycle("[ArchiveWatcher] Applied version v" + (vnStr ?: "?") + " (code=" + (vcInt ?: "?") + ") to " + variant.name)' \
          '        } as org.gradle.api.Action)' \
          '        applied = true' \
          '      } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] onVariants hook failed: " + e) }' \
          '    }' \
          '    if (!applied) {' \
          '      proj.afterEvaluate {' \
          '        try {' \
          '          def androidExt = proj.extensions.findByName("android")' \
          '          if (androidExt != null && androidExt.defaultConfig != null) {' \
          '            if (vcInt != null) { androidExt.defaultConfig.versionCode = vcInt }' \
          '            if (vnStr) { androidExt.defaultConfig.versionName = vnStr }' \
          '          }' \
          '          if (androidExt != null && androidExt.hasProperty("applicationVariants")) {' \
          '            androidExt.applicationVariants.all { v ->' \
          '              v.outputs.all { o ->' \
          '                if (vcInt != null && o.respondsTo("setVersionCodeOverride")) { o.setVersionCodeOverride(vcInt) }' \
          '                if (vnStr && o.respondsTo("setVersionNameOverride")) { o.setVersionNameOverride(vnStr) }' \
          '              }' \
          '            }' \
          '          }' \
          '        } catch (Throwable e) { proj.logger.warn("[ArchiveWatcher] afterEvaluate version override failed: " + e) }' \
          '      }' \
          '    }' \
          '    proj.logger.lifecycle("[ArchiveWatcher] Version override queued: v" + (vnStr ?: "?") + " (code=" + (vcInt ?: "?") + ")")' \
          '  }' \
          '}' > "${'$'}AW_VERSION_INIT_SCRIPT" 2>/dev/null || AW_VERSION_INIT_SCRIPT=""
        if [ -n "${'$'}gf" ]; then
          sed -i -E "s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]*=[[:space:]]*)[0-9_]+/\1${'$'}{NEXT_VC}/; s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]*\([[:space:]]*)[0-9_]+/\1${'$'}{NEXT_VC}/; s/^([[:space:]]*(defaultConfig\.)?versionCode[[:space:]]+)[0-9_]+/\1${'$'}{NEXT_VC}/" "${'$'}gf" 2>/dev/null || true
          sed -i -E "s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*=[[:space:]]*\")[^\"]+(\")/\1${'$'}{NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*\([[:space:]]*\")[^\"]+(\")/\1${'$'}{NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]+\")[^\"]+(\")/\1${'$'}{NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*=[[:space:]]*')[^']+(')/\1${'$'}{NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]*\([[:space:]]*')[^']+(')/\1${'$'}{NEXT_VN}\3/; s/^([[:space:]]*(defaultConfig\.)?versionName[[:space:]]+')[^']+(')/\1${'$'}{NEXT_VN}\3/" "${'$'}gf" 2>/dev/null || true
        fi
      }
    """.trimIndent()
  }

  fun buildDownloadsAutoPipelineCommand(
    targetDir: String,
    returnPackageName: String,
    continuousWatch: Boolean = false,
    installedVersionFloors: Map<String, Long> = emptyMap(),
  ): String {
    val qTarget = shellSingleQuote(targetDir)
    val qPkg = shellSingleQuote(returnPackageName)
    val qFloors = shellSingleQuote(formatInstalledFloorsForShell(installedVersionFloors))
    val watchBlock =
      if (continuousWatch) {
        """
          echo "[ArchiveWatcher] Auto pipeline watching /storage/emulated/0/Download every 3s (Ctrl+C to stop)..."
          while true; do
            sweep_once || true
            sleep 3
          done
        """.trimIndent()
      } else {
        "sweep_once"
      }

    return """
      TARGET_DIR=$qTarget
      RETURN_PKG=$qPkg
      INSTALLED_FLOORS=$qFloors
      PROCESSED_DIR="${'$'}TARGET_DIR/ArchiveWatcher_Processed"
      BUILT_DIR="${'$'}TARGET_DIR/$BUILT_APK_SUBFOLDER"
      DL_DIR="/storage/emulated/0/Download"
      STATUS_FILE="${'$'}BUILT_DIR/$BUILD_STATUS_FILENAME"
      mkdir -p "${'$'}TARGET_DIR" "${'$'}PROCESSED_DIR" "${'$'}BUILT_DIR" "${'$'}HOME/aw_builds" "${'$'}HOME/.archivewatcher" "${'$'}HOME/.android"
      ${buildStatusHelperFunction()}
      setup_termux_toolchain_env
      LOCK_DIR="${'$'}HOME/.archivewatcher/pipeline.lock"
      if [ -d "${'$'}LOCK_DIR" ]; then
        OLD_PID="${'$'}(cat "${'$'}LOCK_DIR/pid" 2>/dev/null || true)"
        if [ -z "${'$'}OLD_PID" ] || ! kill -0 "${'$'}OLD_PID" 2>/dev/null; then
          rm -rf "${'$'}LOCK_DIR" 2>/dev/null || true
        fi
      fi
      mkdir "${'$'}LOCK_DIR" 2>/dev/null || exit 0
      printf '%s' "${'$'}${'$'}" > "${'$'}LOCK_DIR/pid" 2>/dev/null || true
      trap 'rm -rf "${'$'}LOCK_DIR" 2>/dev/null || true' EXIT
      write_status STARTED "pipeline" "Scanning Download/*.zip…"
      SEEN_FILE="${'$'}HOME/.archivewatcher/seen_downloads.txt"
      touch "${'$'}SEEN_FILE"
      command -v unzip >/dev/null 2>&1 || pkg install -y unzip >/dev/null 2>&1 || true
      command -v aapt2 >/dev/null 2>&1 || pkg install -y aapt2 >/dev/null 2>&1 || true
      AAPT2_BIN="${'$'}(command -v aapt2 2>/dev/null || true)"
      ${buildSyncKeystoreFunction()}
      ${buildBumpVersionFunction()}
      sweep_once() {
        local produced=0
        local zip_list="${'$'}(ls -1t "${'$'}DL_DIR"/*.zip "${'$'}DL_DIR"/*.ZIP 2>/dev/null || true)"
        while IFS= read -r z; do
          [ -n "${'$'}z" ] && [ -f "${'$'}z" ] || continue
          [ -f "${'$'}{z}.crdownload" ] || [ -f "${'$'}{z}.part" ] || [ -f "${'$'}{z}.tmp" ] && continue
          local base="${'$'}(basename "${'$'}z")"
          local meta="${'$'}(stat -c '%s:%Y' "${'$'}z" 2>/dev/null || wc -c < "${'$'}z")"
          local fp="${'$'}{base}|${'$'}{meta}"
          grep -Fxq "${'$'}fp" "${'$'}SEEN_FILE" 2>/dev/null && continue
          local entries="${'$'}(unzip -Z1 "${'$'}z" 2>/dev/null || true)"
          if [ -z "${'$'}entries" ] || printf '%s\n' "${'$'}entries" | grep -qE '(^/|(^|/)\.\.(/|$))'; then
            printf '%s\n' "${'$'}fp" >> "${'$'}SEEN_FILE"
            continue
          fi
          if ! printf '%s\n' "${'$'}entries" | grep -qiE '(\.apk$|build\.gradle(\.kts)?$|settings\.gradle(\.kts)?$|(^|/)gradlew$|(^|/)metadata\.json$)'; then
            printf '%s\n' "${'$'}fp" >> "${'$'}SEEN_FILE"
            continue
          fi
          local stem="${'$'}(basename "${'$'}base" .zip | sed 's/\.ZIP${'$'}//' | tr -cs 'A-Za-z0-9._-' '_' | sed 's/^_//;s/_${'$'}//')"
          [ -n "${'$'}stem" ] || stem="export_${'$'}(date +%s)"
          local dest="${'$'}PROCESSED_DIR/${'$'}base"
          [ -e "${'$'}dest" ] && dest="${'$'}PROCESSED_DIR/${'$'}(date +%s)_${'$'}base"
          if mv -f "${'$'}z" "${'$'}dest"; then
            echo "[ArchiveWatcher] Moved ${'$'}base -> ${'$'}dest"
            local has_gradle=0
            printf '%s\n' "${'$'}entries" | grep -qiE '(build\.gradle(\.kts)?$|settings\.gradle(\.kts)?$|(^|/)gradlew$)' && has_gradle=1
            local has_primary_apk=0
            if [ "${'$'}has_gradle" -eq 1 ]; then
              printf '%s\n' "${'$'}entries" | grep -viE '(^|/)\.build-outputs/|(^|/)build/intermediates/|(^|/)\.gradle/' | \
                grep -qiE '(/outputs/apk/.*\.apk$|(^|/|[_-])app[-_](debug|release|universal).*\.apk$)' && \
                printf '%s\n' "${'$'}entries" | grep -viE '(^|/)\.build-outputs/|(^|/)build/intermediates/|(^|/)\.gradle/|(bridge|companion|helper|plugin|stub|androidTest|-unsigned)' | grep -qiE '\.apk$' && has_primary_apk=1
            elif printf '%s\n' "${'$'}entries" | grep -qiE '\.apk$'; then
              has_primary_apk=1
            fi
            if [ "${'$'}has_primary_apk" -eq 1 ]; then
              local tmp_apk="${'$'}HOME/aw_builds/apk_${'$'}{stem}_${'$'}${'$'}"
              rm -rf "${'$'}tmp_apk" && mkdir -p "${'$'}tmp_apk"
              unzip -q -o "${'$'}dest" "*.apk" "*.APK" -d "${'$'}tmp_apk" >/dev/null 2>&1 || unzip -q -o "${'$'}dest" -d "${'$'}tmp_apk" >/dev/null 2>&1 || true
              find "${'$'}tmp_apk" -type d \( -name ".build-outputs" -o -name ".gradle" \) -exec rm -rf {} + 2>/dev/null || true
              local best_apk="${'$'}(find "${'$'}tmp_apk" -type f \( -iname "*app*debug*.apk" -o -iname "*app*release*.apk" \) ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" | grep -viE '(androidTest|-unsigned|bridge|companion|helper|plugin|stub)' | sort | head -n1 || true)"
              [ -z "${'$'}best_apk" ] && best_apk="${'$'}(find "${'$'}tmp_apk" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" ! -iname "*bridge*" ! -iname "*companion*" ! -iname "*helper*" | sort | head -n1 || true)"
              [ -z "${'$'}best_apk" ] && best_apk="${'$'}(find "${'$'}tmp_apk" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" | sort | head -n1 || true)"
              if [ -n "${'$'}best_apk" ] && [ -f "${'$'}best_apk" ]; then
                cp -f "${'$'}best_apk" "${'$'}BUILT_DIR/${'$'}stem.apk.tmp" && mv -f "${'$'}BUILT_DIR/${'$'}stem.apk.tmp" "${'$'}BUILT_DIR/${'$'}stem.apk"
                printf '%s\n' "${'$'}fp" >> "${'$'}SEEN_FILE"
                produced=${'$'}((produced + 1))
              fi
              rm -rf "${'$'}tmp_apk"
            elif [ "${'$'}has_gradle" -eq 1 ]; then
              local work_dir="${'$'}HOME/aw_builds/${'$'}{stem}_${'$'}${'$'}"
              rm -rf "${'$'}work_dir" && mkdir -p "${'$'}work_dir"
              if unzip -q -o "${'$'}dest" -d "${'$'}work_dir"; then
                local top_items="${'$'}(find "${'$'}work_dir" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
                local src_root="${'$'}work_dir"
                [ "${'$'}(printf '%s\n' "${'$'}top_items" | wc -l)" -eq 1 ] && [ -d "${'$'}top_items" ] && src_root="${'$'}top_items"
                rm -rf "${'$'}src_root/.build-outputs" 2>/dev/null || true
                local log_file="${'$'}BUILT_DIR/last_build.log"
                : > "${'$'}log_file"
                echo "[ArchiveWatcher] Building zip: ${'$'}dest" >>"${'$'}log_file"
                sync_keystore "${'$'}src_root" "${'$'}TARGET_DIR/$KEYSTORE_VISIBLE_SUBFOLDER" >>"${'$'}log_file" 2>&1 || true
                NEXT_SEQ=2
                NEXT_VC=2
                NEXT_VN="1.0"
                AW_VERSION_INIT_SCRIPT=""
                bump_project_version "${'$'}src_root" "${'$'}stem" 0 "${'$'}INSTALLED_FLOORS" || true
                echo "[ArchiveWatcher] Build version: v${'$'}NEXT_VN (code=${'$'}NEXT_VC)" >>"${'$'}log_file"
                [ -n "${'$'}{ANDROID_SDK_ROOT:-}" ] && printf 'sdk.dir=%s\n' "${'$'}ANDROID_SDK_ROOT" > "${'$'}src_root/local.properties"
                local aapt_arg=""
                [ -n "${'$'}AAPT2_BIN" ] && aapt_arg="-Pandroid.aapt2FromMavenOverride=${'$'}AAPT2_BIN"
                local init_arg=""
                [ -n "${'$'}AW_VERSION_INIT_SCRIPT" ] && [ -f "${'$'}AW_VERSION_INIT_SCRIPT" ] && init_arg="-I ${'$'}AW_VERSION_INIT_SCRIPT"
                write_status BUILDING "${'$'}stem" "Compiling v${'$'}NEXT_VN (debug APK)…"
                (
                  cd "${'$'}src_root"
                  if [ -f "./gradlew" ]; then
                    sed -i 's/\r${'$'}//' ./gradlew 2>/dev/null || true
                    chmod +x ./gradlew && ./gradlew assembleDebug ${'$'}init_arg -PawVersionCode="${'$'}NEXT_VC" -PawVersionName="${'$'}NEXT_VN" ${'$'}aapt_arg --no-daemon --no-configuration-cache --stacktrace
                  elif command -v gradle >/dev/null 2>&1; then
                    gradle assembleDebug ${'$'}init_arg -PawVersionCode="${'$'}NEXT_VC" -PawVersionName="${'$'}NEXT_VN" ${'$'}aapt_arg --no-daemon --no-configuration-cache --stacktrace
                  else
                    echo "Neither ./gradlew nor gradle is available in Termux"
                    exit 1
                  fi
                ) >>"${'$'}log_file" 2>&1 && {
                  local built_apk="${'$'}(find "${'$'}src_root" -path "*/app/build/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
                  [ -z "${'$'}built_apk" ] && built_apk="${'$'}(find "${'$'}src_root" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" ! -iname "*bridge*" | sort | head -n1 || true)"
                  [ -z "${'$'}built_apk" ] && built_apk="${'$'}(find "${'$'}src_root" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
                  if [ -n "${'$'}built_apk" ] && [ -f "${'$'}built_apk" ]; then
                    rm -f "${'$'}BUILT_DIR/${'$'}stem-"*"-debug.apk" "${'$'}BUILT_DIR/${'$'}stem-debug.apk" "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk.tmp" 2>/dev/null || true
                    cp -f "${'$'}built_apk" "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk.tmp" && mv -f "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk.tmp" "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk"
                    write_status DONE "${'$'}stem" "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk"
                    printf '%s\n' "${'$'}fp" >> "${'$'}SEEN_FILE"
                    produced=${'$'}((produced + 1))
                  fi
                } || {
                  local short_err="${'$'}(extract_short_err "${'$'}log_file")"
                  [ -n "${'$'}short_err" ] || short_err="Termux Gradle build failed for ${'$'}base — check ArchiveWatcher_Built/last_build.log"
                  write_status ERROR "${'$'}stem" "${'$'}short_err"
                  if command -v am >/dev/null 2>&1; then
                    am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --es termux_build_error "Termux Gradle build failed for ${'$'}base — ${'$'}short_err" >/dev/null 2>&1 || true
                  fi
                }
              fi
              rm -rf "${'$'}work_dir" 2>/dev/null || true
            fi
          fi
        done <<< "${'$'}zip_list"
        if [ "${'$'}produced" -gt 0 ] && command -v am >/dev/null 2>&1; then
          am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --ez trigger_export_scan true >/dev/null 2>&1 || true
        fi
      }
      sync_keystore "" "${'$'}TARGET_DIR/$KEYSTORE_VISIBLE_SUBFOLDER"
      $watchBlock
    """.trimIndent()
  }

  fun buildMoveDownloadsZipsCommand(
    targetDir: String,
    returnPackageName: String,
    continuousWatch: Boolean = false,
  ): String =
    buildDownloadsAutoPipelineCommand(
      targetDir = targetDir,
      returnPackageName = returnPackageName,
      continuousWatch = continuousWatch,
    )

  /**
   * Ready-to-run command & GitHub Actions workflow step to stop a repo from generating a random
   * signing key on every CI run.
   */
  fun buildCiKeystoreFixSnippet(repoSlug: String = ""): String {
    val header = if (repoSlug.isNotBlank()) "# Fix changing signing key in $repoSlug" else "# Fix changing CI signing key"
    return """
      $header
      # 1) Generate one persistent debug.keystore.base64 (run in Termux or PC):
      keytool -genkeypair -noprompt -keystore debug.keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
      base64 -w0 debug.keystore > debug.keystore.base64
      # Commit debug.keystore.base64 to your repo OR paste it into GitHub Secrets as DEBUG_KEYSTORE_BASE64.

      # 2) In .github/workflows/*.yml before ./gradlew:
      - name: Restore fixed debug.keystore
        env:
          DEBUG_KEYSTORE_BASE64: ${'$'}{{ secrets.DEBUG_KEYSTORE_BASE64 }}
        run: |
          mkdir -p ~/.android
          if [ -n "${'$'}DEBUG_KEYSTORE_BASE64" ]; then
            printf '%s' "${'$'}DEBUG_KEYSTORE_BASE64" | tr -d '[:space:]' | base64 -d > debug.keystore
          elif [ -f debug.keystore.base64 ]; then
            tr -d '[:space:]' < debug.keystore.base64 | base64 -d > debug.keystore
          fi
          [ -f debug.keystore ] && cp -f debug.keystore ~/.android/debug.keystore
    """.trimIndent()
  }

  fun buildTermuxBuildCommand(
    inputPath: String,
    outputDir: String,
    variant: String,
    returnPackageName: String,
    projectSlug: String = "",
    minVersionCode: Long = 0L,
    jobId: String = "",
    installedVersionFloors: Map<String, Long> = emptyMap(),
  ): String {
    val normVariant = if (variant.trim().lowercase(Locale.US) == "release") "release" else "debug"
    val task = if (normVariant == "release") "assembleRelease" else "assembleDebug"
    val slug = sanitizeProjectSlug(projectSlug.ifBlank { File(inputPath).name })
    val qIn = shellSingleQuote(inputPath)
    val qOut = shellSingleQuote(outputDir)
    val qSlug = shellSingleQuote(slug)
    val qVar = shellSingleQuote(normVariant)
    val qTask = shellSingleQuote(task)
    val qPkg = shellSingleQuote(returnPackageName)
    val floorVc = minVersionCode.coerceAtLeast(0L)
    val jobStatusName = if (jobId.isNotBlank()) jobStatusFileName(jobId) else ""
    val qJobStatusName = shellSingleQuote(jobStatusName)
    val qFloors = shellSingleQuote(formatInstalledFloorsForShell(installedVersionFloors))

    return """
      set -e
      IN_PATH=$qIn
      OUT_DIR=$qOut
      SLUG=$qSlug
      VARIANT=$qVar
      TASK=$qTask
      RETURN_PKG=$qPkg
      FLOOR_VC=$floorVc
      INSTALLED_FLOORS=$qFloors
      STATUS_FILE="${'$'}OUT_DIR/$BUILD_STATUS_FILENAME"
      JOB_STATUS_NAME=$qJobStatusName
      JOB_STATUS_FILE=""
      [ -n "${'$'}JOB_STATUS_NAME" ] && JOB_STATUS_FILE="${'$'}OUT_DIR/${'$'}JOB_STATUS_NAME"
      LOG_FILE="${'$'}OUT_DIR/$BUILD_LOG_FILENAME"
      WORK_DIR="${'$'}HOME/aw_builds/${'$'}{SLUG}_${'$'}${'$'}"
      BUILD_FINISHED=0
      ${buildStatusHelperFunction()}
      setup_termux_toolchain_env
      mkdir -p "${'$'}HOME/aw_builds" "${'$'}HOME/.archivewatcher" "${'$'}HOME/.android" "${'$'}OUT_DIR"
      on_exit() {
        local rc=${'$'}?
        rm -rf "${'$'}WORK_DIR" "${'$'}HOME/.archivewatcher/pipeline.lock" 2>/dev/null || true
        if [ "${'$'}BUILD_FINISHED" -ne 1 ] && [ "${'$'}rc" -ne 0 ]; then
          local e="${'$'}(extract_short_err "${'$'}LOG_FILE")"
          [ -n "${'$'}e" ] || e="Build stopped (exit ${'$'}rc) — check ArchiveWatcher_Built/last_build.log"
          write_status ERROR "${'$'}SLUG" "${'$'}e"
        fi
      }
      trap on_exit EXIT
      write_status STARTED "${'$'}SLUG" "Preparing Termux build…"
      if [ ! -e "${'$'}IN_PATH" ]; then
        echo "[ERROR] Cannot read ${'$'}IN_PATH (run termux-setup-storage)" | tee -a "${'$'}LOG_FILE" >&2
        write_status ERROR "${'$'}SLUG" "Termux cannot read zip — run termux-setup-storage"
        exit 1
      fi
      LOCK_DIR="${'$'}HOME/.archivewatcher/pipeline.lock"
      WAITED=0
      while ! mkdir "${'$'}LOCK_DIR" 2>/dev/null; do
        OLD_PID="${'$'}(cat "${'$'}LOCK_DIR/pid" 2>/dev/null || true)"
        if [ -z "${'$'}OLD_PID" ] || ! kill -0 "${'$'}OLD_PID" 2>/dev/null; then
          rm -rf "${'$'}LOCK_DIR" 2>/dev/null || true
          continue
        fi
        write_status QUEUED "${'$'}SLUG" "Waiting for previous Termux build…"
        sleep 1
        WAITED=${'$'}((WAITED + 1))
        if [ "${'$'}WAITED" -ge 180 ]; then
          echo "[ERROR] Timed out waiting for another ArchiveWatcher Termux build" >&2
          write_status ERROR "${'$'}SLUG" "Timed out waiting for another Termux build"
          exit 1
        fi
      done
      printf '%s' "${'$'}${'$'}" > "${'$'}LOCK_DIR/pid" 2>/dev/null || true
      echo "[ArchiveWatcher] Building ${'$'}SLUG (${'$'}VARIANT) from ${'$'}IN_PATH..."
      : > "${'$'}LOG_FILE"
      echo "[ArchiveWatcher] Input: ${'$'}IN_PATH" >>"${'$'}LOG_FILE"
      write_status UNZIPPING "${'$'}SLUG" "Extracting source project…"
      rm -rf "${'$'}WORK_DIR" && mkdir -p "${'$'}WORK_DIR"
      if [ -d "${'$'}IN_PATH" ]; then
        cp -a "${'$'}IN_PATH/." "${'$'}WORK_DIR/"
      else
        if ! command -v unzip >/dev/null 2>&1; then
          pkg install -y unzip >>"${'$'}LOG_FILE" 2>&1 || true
        fi
        command -v unzip >/dev/null 2>&1 || { write_status ERROR "${'$'}SLUG" "unzip missing — run Copy Setup in Termux"; exit 1; }
        unzip -q -o "${'$'}IN_PATH" -d "${'$'}WORK_DIR"
      fi
      TOP_ITEMS="${'$'}(find "${'$'}WORK_DIR" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
      if [ "${'$'}(printf '%s\n' "${'$'}TOP_ITEMS" | wc -l)" -eq 1 ] && [ -d "${'$'}TOP_ITEMS" ]; then
        SRC_ROOT="${'$'}TOP_ITEMS"
      else
        SRC_ROOT="${'$'}WORK_DIR"
      fi
      rm -rf "${'$'}SRC_ROOT/.build-outputs" 2>/dev/null || true
      ${buildSyncKeystoreFunction()}
      ${buildBumpVersionFunction()}
      sync_keystore "${'$'}SRC_ROOT" "${'$'}(dirname "${'$'}OUT_DIR")/$KEYSTORE_VISIBLE_SUBFOLDER" | tee -a "${'$'}LOG_FILE"
      NEXT_SEQ=2
      NEXT_VC=2
      NEXT_VN="1.0"
      AW_VERSION_INIT_SCRIPT=""
      bump_project_version "${'$'}SRC_ROOT" "${'$'}SLUG" "${'$'}FLOOR_VC" "${'$'}INSTALLED_FLOORS"
      echo "[ArchiveWatcher] Build version: v${'$'}NEXT_VN (code=${'$'}NEXT_VC)" | tee -a "${'$'}LOG_FILE"
      if ! command -v java >/dev/null 2>&1; then
        echo "[ERROR] Java (openjdk-17) is not installed in Termux" | tee -a "${'$'}LOG_FILE" >&2
        write_status ERROR "${'$'}SLUG" "Java not installed — run Copy Setup (openjdk-17)"
        exit 1
      fi
      if [ -z "${'$'}{ANDROID_SDK_ROOT:-}" ] && [ ! -f "${'$'}SRC_ROOT/local.properties" ]; then
        echo "[ERROR] Android SDK not found in Termux (ANDROID_SDK_ROOT unset)" | tee -a "${'$'}LOG_FILE" >&2
        write_status ERROR "${'$'}SLUG" "Android SDK missing in Termux (set ANDROID_SDK_ROOT)"
        exit 1
      fi
      if [ -n "${'$'}{ANDROID_SDK_ROOT:-}" ]; then
        printf 'sdk.dir=%s\n' "${'$'}ANDROID_SDK_ROOT" > "${'$'}SRC_ROOT/local.properties"
      fi
      command -v aapt2 >/dev/null 2>&1 || pkg install -y aapt2 >/dev/null 2>&1 || true
      AAPT2_BIN="${'$'}(command -v aapt2 2>/dev/null || true)"
      AAPT_ARG=""
      [ -n "${'$'}AAPT2_BIN" ] && AAPT_ARG="-Pandroid.aapt2FromMavenOverride=${'$'}AAPT2_BIN"
      INIT_ARG=""
      [ -n "${'$'}AW_VERSION_INIT_SCRIPT" ] && [ -f "${'$'}AW_VERSION_INIT_SCRIPT" ] && INIT_ARG="-I ${'$'}AW_VERSION_INIT_SCRIPT"
      echo "[ArchiveWatcher] Building ${'$'}SLUG v${'$'}NEXT_VN (code=${'$'}NEXT_VC, ${'$'}VARIANT)..."
      write_status BUILDING "${'$'}SLUG" "Compiling v${'$'}NEXT_VN ($normVariant APK)…"
      BUILD_OK=0
      (
        cd "${'$'}SRC_ROOT"
        if [ -f "./gradlew" ]; then
          sed -i 's/\r${'$'}//' ./gradlew 2>/dev/null || true
          chmod +x ./gradlew && ./gradlew "${'$'}TASK" ${'$'}INIT_ARG -PawVersionCode="${'$'}NEXT_VC" -PawVersionName="${'$'}NEXT_VN" ${'$'}AAPT_ARG --no-daemon --no-configuration-cache --stacktrace
        elif command -v gradle >/dev/null 2>&1; then
          gradle "${'$'}TASK" ${'$'}INIT_ARG -PawVersionCode="${'$'}NEXT_VC" -PawVersionName="${'$'}NEXT_VN" ${'$'}AAPT_ARG --no-daemon --no-configuration-cache --stacktrace
        else
          echo "[ERROR] No ./gradlew or gradle found"
          exit 1
        fi
      ) >>"${'$'}LOG_FILE" 2>&1 && BUILD_OK=1 || BUILD_OK=0
      if [ "${'$'}BUILD_OK" -ne 1 ]; then
        SHORT_ERR="${'$'}(extract_short_err "${'$'}LOG_FILE")"
        [ -n "${'$'}SHORT_ERR" ] || SHORT_ERR="Gradle build failed — see ArchiveWatcher_Built/last_build.log"
        echo "[ERROR] Termux Gradle build failed (see ${'$'}LOG_FILE)" >&2
        write_status ERROR "${'$'}SLUG" "${'$'}SHORT_ERR"
        am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --es termux_build_error "Termux Gradle build failed for ${'$'}SLUG — ${'$'}SHORT_ERR" >/dev/null 2>&1 || true
        exit 1
      fi
      BUILT_APK="${'$'}(find "${'$'}SRC_ROOT" -path "*/app/build/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
      [ -z "${'$'}BUILT_APK" ] && BUILT_APK="${'$'}(find "${'$'}SRC_ROOT" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" ! -iname "*bridge*" | sort | head -n1 || true)"
      [ -z "${'$'}BUILT_APK" ] && BUILT_APK="${'$'}(find "${'$'}SRC_ROOT" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
      if [ -z "${'$'}BUILT_APK" ] || [ ! -f "${'$'}BUILT_APK" ]; then
        write_status ERROR "${'$'}SLUG" "Build finished but no APK output was found"
        am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --es termux_build_error "Build finished for ${'$'}SLUG but no APK output was found" >/dev/null 2>&1 || true
        exit 1
      fi
      DEST_APK="${'$'}OUT_DIR/${'$'}SLUG-v${'$'}NEXT_VN-${'$'}VARIANT.apk"
      rm -f "${'$'}OUT_DIR/${'$'}SLUG-"*"-${'$'}VARIANT.apk" "${'$'}OUT_DIR/${'$'}SLUG-${'$'}VARIANT.apk" "${'$'}DEST_APK.tmp" 2>/dev/null || true
      cp -f "${'$'}BUILT_APK" "${'$'}DEST_APK.tmp" && mv -f "${'$'}DEST_APK.tmp" "${'$'}DEST_APK"
      BUILD_FINISHED=1
      write_status DONE "${'$'}SLUG" "${'$'}DEST_APK"
      echo "[ArchiveWatcher] APK ready: ${'$'}DEST_APK"
      am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --ez trigger_export_scan true >/dev/null 2>&1 || true
    """.trimIndent()
  }

  fun launchBuild(
    context: Context,
    projectName: String,
    zipName: String,
    extractedSourceDir: String,
    sharedInputPath: String,
    sharedOutputDir: String,
    variant: String,
    background: Boolean = true,
    minVersionCode: Long = 0L,
  ): TermuxLaunchResult {
    val appCtx = context.applicationContext
    val slug = sanitizeProjectSlug(projectName.ifBlank { zipName })
    val jobId = "${slug}_${System.currentTimeMillis()}"
    val installedFloors = collectInstalledVersionFloors(appCtx)
    val cmd =
      buildTermuxBuildCommand(
        inputPath = sharedInputPath,
        outputDir = sharedOutputDir,
        variant = variant,
        returnPackageName = appCtx.packageName,
        projectSlug = slug,
        minVersionCode = minVersionCode,
        jobId = jobId,
        installedVersionFloors = installedFloors,
      )
    if (!isTermuxInstalled(appCtx)) {
      return TermuxLaunchResult.TermuxNotInstalled(cmd)
    }
    if (!hasRunCommandPermission(appCtx)) {
      return TermuxLaunchResult.PermissionRequired(cmd)
    }

    val resultPi =
      createTermuxResultPendingIntent(
        context = appCtx,
        jobId = jobId,
        projectName = projectName.ifBlank { slug },
        outputDir = sharedOutputDir,
      )
    val intent =
      Intent(ACTION_TERMUX_RUN_COMMAND).apply {
        component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
        putExtra(EXTRA_COMMAND_PATH, "/data/data/com.termux/files/usr/bin/bash")
        putExtra(EXTRA_COMMAND_ARGUMENTS, arrayOf("-lc", cmd))
        putExtra(EXTRA_COMMAND_WORKDIR, "/data/data/com.termux/files/home")
        putExtra(EXTRA_COMMAND_BACKGROUND, background)
        putExtra(EXTRA_SESSION_ACTION, "0")
        putExtra(EXTRA_PENDING_INTENT, resultPi)
      }

    val serviceInfo = runCatching { appCtx.packageManager.resolveService(intent, 0) }.getOrNull()
    if (serviceInfo == null) {
      return TermuxLaunchResult.LaunchFailed(
        reason = "Termux RunCommandService not found (update Termux from F-Droid / GitHub)",
        fallbackCommand = cmd,
      )
    }

    val launched =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          appCtx.startForegroundService(intent)
        } else {
          appCtx.startService(intent)
        }
      }
    return launched.fold(
      onSuccess = {
        val nowMs = System.currentTimeMillis()
        val job =
          TermuxBuildJob(
            id = jobId,
            projectName = projectName.ifBlank { slug },
            zipName = zipName,
            extractedSourceDir = extractedSourceDir,
            sharedInputPath = sharedInputPath,
            sharedOutputDir = sharedOutputDir,
            variant = variant,
            statusText = "Starting background build in Termux…",
            triggeredAtMs = nowMs,
            command = cmd,
          )
        recordJob(appCtx, job)
        com.example.widget.WidgetSyncEngine.notifyBuildStarted(
          context = appCtx,
          repoSlug = job.projectName,
          branch = variant.ifBlank { "debug" },
          workflowTitle = "Termux build",
          startedAtMs = nowMs,
          source = com.example.widget.InstallSource.EXPORTS,
          dedupeId = "build_started:termux:$jobId",
        )
        com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(appCtx)
        com.example.widget.WidgetSyncService.startWatchTermuxBuild(
          context = appCtx,
          jobId = jobId,
          projectName = job.projectName,
          outputDir = sharedOutputDir,
          startedAtMs = nowMs,
        )
        TermuxLaunchResult.Started(job, cmd)
      },
      onFailure = { err ->
        val raw = err.message.orEmpty()
        val friendly =
          if (err is SecurityException || raw.contains("allow-external-apps", ignoreCase = true)) {
            "Enable 'allow-external-apps = true' in ~/.termux/termux.properties, then run or copy the build command"
          } else {
            raw.ifBlank { "Could not start Termux RunCommandService" }
          }
        TermuxLaunchResult.LaunchFailed(friendly, cmd)
      },
    )
  }

  /**
   * Builds a foreground Termux shell command that attaches the actual Termux terminal window
   * to the live Archive Watcher build log while a background build is running, or shows the
   * most recent build log and drops into an interactive shell.
   */
  fun buildOpenTermuxWindowCommand(outputDir: String): String {
    val qOut = shellSingleQuote(outputDir.ifBlank { "$DEFAULT_AI_STUDIO_FOLDER/$BUILT_APK_SUBFOLDER" })
    return """
      OUT_DIR=$qOut
      LOG_FILE="${'$'}OUT_DIR/$BUILD_LOG_FILENAME"
      STATUS_FILE="${'$'}OUT_DIR/$BUILD_STATUS_FILENAME"
      LOCK_PID_FILE="${'$'}HOME/.archivewatcher/pipeline.lock/pid"
      clear 2>/dev/null || true
      echo "=== Archive Watcher · Live Termux Build Window ==="
      [ -f "${'$'}STATUS_FILE" ] && echo "Status: ${'$'}(cat "${'$'}STATUS_FILE" 2>/dev/null || true)"
      LOCK_PID="${'$'}(cat "${'$'}LOCK_PID_FILE" 2>/dev/null || true)"
      if [ -n "${'$'}LOCK_PID" ] && kill -0 "${'$'}LOCK_PID" 2>/dev/null; then
        echo "Following live build log (${'$'}LOG_FILE)..."
        echo "--------------------------------------------------"
        touch "${'$'}LOG_FILE" 2>/dev/null || true
        tail -n 60 -F "${'$'}LOG_FILE" &
        TAIL_PID=${'$'}!
        while kill -0 "${'$'}LOCK_PID" 2>/dev/null; do
          sleep 1
        done
        sleep 1
        kill "${'$'}TAIL_PID" 2>/dev/null || true
        wait "${'$'}TAIL_PID" 2>/dev/null || true
        echo "--------------------------------------------------"
        [ -f "${'$'}STATUS_FILE" ] && echo "Final status: ${'$'}(cat "${'$'}STATUS_FILE" 2>/dev/null || true)"
      elif [ -f "${'$'}LOG_FILE" ]; then
        echo "Latest build log (${'$'}LOG_FILE):"
        echo "--------------------------------------------------"
        tail -n 60 "${'$'}LOG_FILE" 2>/dev/null || true
        echo "--------------------------------------------------"
      else
        echo "No active build log yet in ${'$'}OUT_DIR"
      fi
      exec bash -l
    """.trimIndent()
  }

  fun openTermuxApp(context: Context, outputDir: String = ""): Boolean {
    if (!isTermuxInstalled(context)) return false
    val appCtx = context.applicationContext

    // When RUN_COMMAND permission is granted, open a foreground Termux session attached to the live build log.
    if (outputDir.isNotBlank() && hasRunCommandPermission(appCtx)) {
      val fgCmd = buildOpenTermuxWindowCommand(outputDir)
      val serviceIntent =
        Intent(ACTION_TERMUX_RUN_COMMAND).apply {
          component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
          putExtra(EXTRA_COMMAND_PATH, "/data/data/com.termux/files/usr/bin/bash")
          putExtra(EXTRA_COMMAND_ARGUMENTS, arrayOf("-lc", fgCmd))
          putExtra(EXTRA_COMMAND_WORKDIR, "/data/data/com.termux/files/home")
          putExtra(EXTRA_COMMAND_BACKGROUND, false)
          putExtra(EXTRA_SESSION_ACTION, "0")
        }
      runCatching {
        if (appCtx.packageManager.resolveService(serviceIntent, 0) != null) {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appCtx.startForegroundService(serviceIntent)
          } else {
            appCtx.startService(serviceIntent)
          }
        }
      }
    }

    // Explicitly bring the actual TermuxActivity window to the foreground from the active Activity context.
    val activityIntent =
      Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
        component = ComponentName(TERMUX_PACKAGE, TERMUX_ACTIVITY)
        addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        if (context !is android.app.Activity) {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      }
    val openedDirect =
      runCatching {
        context.startActivity(activityIntent)
        true
      }.getOrDefault(false)
    if (openedDirect) return true

    val launchIntent = context.packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE) ?: return false
    launchIntent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    if (context !is android.app.Activity) {
      launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching {
      context.startActivity(launchIntent)
      true
    }.getOrDefault(false)
  }

  fun launchDownloadsAutoPipeline(
    context: Context,
    exportTreeUri: String,
    background: Boolean = true,
    continuousWatch: Boolean = false,
  ): TermuxLaunchResult {
    val appCtx = context.applicationContext
    val targetDir = resolveExportTargetDir(exportTreeUri)
    val installedFloors = collectInstalledVersionFloors(appCtx)
    val cmd =
      buildDownloadsAutoPipelineCommand(
        targetDir = targetDir,
        returnPackageName = appCtx.packageName,
        continuousWatch = continuousWatch,
        installedVersionFloors = installedFloors,
      )
    if (!isTermuxInstalled(appCtx)) {
      return TermuxLaunchResult.TermuxNotInstalled(cmd)
    }
    if (!hasRunCommandPermission(appCtx)) {
      return TermuxLaunchResult.PermissionRequired(cmd)
    }

    val jobId = "dl_pipeline_${System.currentTimeMillis()}"
    val builtDir = "$targetDir/$BUILT_APK_SUBFOLDER"
    val resultPi =
      createTermuxResultPendingIntent(
        context = appCtx,
        jobId = jobId,
        projectName = "Downloads Auto-Pipeline",
        outputDir = builtDir,
      )
    val intent =
      Intent(ACTION_TERMUX_RUN_COMMAND).apply {
        component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
        putExtra(EXTRA_COMMAND_PATH, "/data/data/com.termux/files/usr/bin/bash")
        putExtra(EXTRA_COMMAND_ARGUMENTS, arrayOf("-lc", cmd))
        putExtra(EXTRA_COMMAND_WORKDIR, "/data/data/com.termux/files/home")
        putExtra(EXTRA_COMMAND_BACKGROUND, background)
        putExtra(EXTRA_SESSION_ACTION, "0")
        putExtra(EXTRA_PENDING_INTENT, resultPi)
      }

    val serviceInfo = runCatching { appCtx.packageManager.resolveService(intent, 0) }.getOrNull()
    if (serviceInfo == null) {
      return TermuxLaunchResult.LaunchFailed(
        reason = "Termux RunCommandService not found (update Termux from F-Droid / GitHub)",
        fallbackCommand = cmd,
      )
    }

    val launched =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          appCtx.startForegroundService(intent)
        } else {
          appCtx.startService(intent)
        }
      }
    return launched.fold(
      onSuccess = {
        val nowMs = System.currentTimeMillis()
        val job =
          TermuxBuildJob(
            id = jobId,
            projectName = "Downloads Auto-Pipeline",
            zipName = "Download/*.zip",
            extractedSourceDir = targetDir,
            sharedInputPath = "/storage/emulated/0/Download",
            sharedOutputDir = builtDir,
            variant = "debug",
            statusText = "Sweeping Download/*.zip → Build → Install",
            triggeredAtMs = nowMs,
            command = cmd,
          )
        recordJob(appCtx, job)
        if (!continuousWatch) {
          com.example.widget.WidgetSyncEngine.notifyBuildStarted(
            context = appCtx,
            repoSlug = job.projectName,
            branch = "debug",
            workflowTitle = "Download/*.zip auto-pipeline",
            startedAtMs = nowMs,
            source = com.example.widget.InstallSource.EXPORTS,
            dedupeId = "build_started:termux:$jobId",
          )
        }
        if (background && !continuousWatch) {
          com.example.widget.WidgetSyncService.startWatchTermuxBuild(
            context = appCtx,
            jobId = jobId,
            projectName = job.projectName,
            outputDir = builtDir,
            startedAtMs = nowMs,
          )
        }
        TermuxLaunchResult.Started(job, cmd)
      },
      onFailure = { err ->
        val raw = err.message.orEmpty()
        val friendly =
          if (err is SecurityException || raw.contains("allow-external-apps", ignoreCase = true)) {
            "Enable 'allow-external-apps = true' in ~/.termux/termux.properties, then run or copy the setup command"
          } else {
            raw.ifBlank { "Could not start Termux RunCommandService" }
          }
        TermuxLaunchResult.LaunchFailed(friendly, cmd)
      },
    )
  }
}
