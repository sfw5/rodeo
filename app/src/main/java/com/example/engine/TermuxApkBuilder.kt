package com.example.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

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
)

sealed interface TermuxLaunchResult {
  data class Started(val job: TermuxBuildJob, val command: String) : TermuxLaunchResult
  data class TermuxNotInstalled(val command: String) : TermuxLaunchResult
  data class PermissionRequired(val command: String) : TermuxLaunchResult
  data class LaunchFailed(val reason: String, val fallbackCommand: String) : TermuxLaunchResult
}

/**
 * Coordinates automatic APK builds via Termux (`com.termux`) whenever a `.zip`
 * containing an Android Gradle source project is extracted. Uses a persistent
 * shared keystore (`~/.archivewatcher/shared-debug.keystore` or repo keystore)
 * so repeated Termux builds match signing certificates without mismatch loops.
 */
object TermuxApkBuilder {
  const val TERMUX_PACKAGE = "com.termux"
  const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
  const val ACTION_TERMUX_RUN_COMMAND = "com.termux.RUN_COMMAND"
  const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

  const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
  const val EXTRA_COMMAND_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
  const val EXTRA_COMMAND_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
  const val EXTRA_COMMAND_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
  const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

  const val BUILT_APK_SUBFOLDER = "ArchiveWatcher_Built"
  const val SHARED_SOURCES_SUBFOLDER = "ArchiveWatcher_Sources"
  private const val TERMUX_SCRIPT_ASSET = "termux-build-apk.sh"

  private const val PREFS_NAME = "termux_apk_builder_prefs"
  private const val KEY_AUTO_BUILD = "auto_build_source_zips_enabled"
  private const val KEY_BUILD_VARIANT = "termux_build_variant"
  private const val KEY_RECENT_JOBS = "termux_recent_jobs_json"
  private const val MAX_RECENT_JOBS = 8

  fun loadConfig(context: Context): TermuxConfig {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val rawVariant = prefs.getString(KEY_BUILD_VARIANT, "debug").orEmpty().trim().lowercase(Locale.US)
    val variant = if (rawVariant == "release") "release" else "debug"
    return TermuxConfig(
      autoBuildSourceZipsEnabled = prefs.getBoolean(KEY_AUTO_BUILD, true),
      buildVariant = variant,
      isTermuxInstalled = isTermuxInstalled(appCtx),
      hasRunCommandPermission = hasRunCommandPermission(appCtx),
    )
  }

  fun setAutoBuildEnabled(context: Context, enabled: Boolean): TermuxConfig {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_BUILD, enabled)
      .commit()
    return loadConfig(appCtx)
  }

  fun setBuildVariant(context: Context, variant: String): TermuxConfig {
    val appCtx = context.applicationContext
    val norm = if (variant.trim().lowercase(Locale.US) == "release") "release" else "debug"
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_BUILD_VARIANT, norm)
      .commit()
    return loadConfig(appCtx)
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
        },
      )
    }
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_RECENT_JOBS, arr.toString())
      .commit()
    return updated
  }

  fun resolveSharedStoragePathFromDocId(docId: String?): String? {
    val trimmed = docId?.trim()?.takeIf { it.isNotBlank() } ?: return null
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
    val docId =
      runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull()
        ?: runCatching { Uri.decode(docUri.toString()).substringAfterLast("/document/", "") }.getOrNull()
    return resolveSharedStoragePathFromDocId(docId)
  }

  fun resolveOutputBuiltApkDir(exportTreeUri: String): String {
    val exportPath = resolveSharedStoragePathFromTreeUri(exportTreeUri)
    return if (!exportPath.isNullOrBlank()) {
      "${exportPath.trimEnd('/')}/$BUILT_APK_SUBFOLDER"
    } else {
      "/storage/emulated/0/Download/$BUILT_APK_SUBFOLDER"
    }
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
    return "termux-setup-storage && mkdir -p ~/.termux ~/.archivewatcher && " +
      "(grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null || " +
      "echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && " +
      "pkg update -y && pkg install -y openjdk-17 unzip"
  }

  fun buildTermuxBuildCommand(
    inputPath: String,
    outputDir: String,
    variant: String,
    returnPackageName: String,
    projectSlug: String = "",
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

    return """
      set -e
      IN_PATH=$qIn
      OUT_DIR=$qOut
      SLUG=$qSlug
      VARIANT=$qVar
      TASK=$qTask
      RETURN_PKG=$qPkg
      echo "[ArchiveWatcher] Building ${'$'}SLUG (${'$'}VARIANT)..."
      for cand in "${'$'}{ANDROID_SDK_ROOT:-}" "${'$'}{ANDROID_HOME:-}" "${'$'}HOME/android-sdk" "${'$'}HOME/Android/Sdk" "${'$'}{PREFIX:-/data/data/com.termux/files/usr}/opt/android-sdk" "${'$'}{PREFIX:-/data/data/com.termux/files/usr}/share/android-sdk"; do
        if [ -n "${'$'}cand" ] && [ -d "${'$'}cand" ]; then
          export ANDROID_HOME="${'$'}cand"
          export ANDROID_SDK_ROOT="${'$'}cand"
          break
        fi
      done
      mkdir -p "${'$'}HOME/aw_builds" "${'$'}HOME/.archivewatcher" "${'$'}HOME/.android"
      WORK_DIR="${'$'}HOME/aw_builds/${'$'}SLUG"
      rm -rf "${'$'}WORK_DIR" && mkdir -p "${'$'}WORK_DIR"
      if [ -d "${'$'}IN_PATH" ]; then
        cp -a "${'$'}IN_PATH/." "${'$'}WORK_DIR/"
      else
        command -v unzip >/dev/null 2>&1 || pkg install -y unzip
        unzip -q -o "${'$'}IN_PATH" -d "${'$'}WORK_DIR"
      fi
      TOP_ITEMS="${'$'}(find "${'$'}WORK_DIR" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
      if [ "${'$'}(printf '%s\n' "${'$'}TOP_ITEMS" | wc -l)" -eq 1 ] && [ -d "${'$'}TOP_ITEMS" ]; then
        SRC_ROOT="${'$'}TOP_ITEMS"
      else
        SRC_ROOT="${'$'}WORK_DIR"
      fi
      SHARED_KS="${'$'}HOME/.archivewatcher/shared-debug.keystore"
      [ -f "${'$'}SRC_ROOT/debug.keystore.base64" ] && tr -d '[:space:]' < "${'$'}SRC_ROOT/debug.keystore.base64" | base64 -d > "${'$'}SRC_ROOT/debug.keystore" 2>/dev/null || true
      if [ -f "${'$'}SRC_ROOT/debug.keystore" ]; then
        cp -f "${'$'}SRC_ROOT/debug.keystore" "${'$'}HOME/.android/debug.keystore"
      elif [ -f "${'$'}SHARED_KS" ]; then
        cp -f "${'$'}SHARED_KS" "${'$'}HOME/.android/debug.keystore"
      elif [ -f "${'$'}HOME/.android/debug.keystore" ]; then
        cp -f "${'$'}HOME/.android/debug.keystore" "${'$'}SHARED_KS"
      elif command -v keytool >/dev/null 2>&1; then
        keytool -genkeypair -noprompt -keystore "${'$'}SHARED_KS" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1 || true
        [ -f "${'$'}SHARED_KS" ] && cp -f "${'$'}SHARED_KS" "${'$'}HOME/.android/debug.keystore"
      fi
      if [ -n "${'$'}{ANDROID_SDK_ROOT:-}" ] && [ ! -f "${'$'}SRC_ROOT/local.properties" ]; then
        printf 'sdk.dir=%s\n' "${'$'}ANDROID_SDK_ROOT" > "${'$'}SRC_ROOT/local.properties"
      fi
      cd "${'$'}SRC_ROOT"
      if [ -f "./gradlew" ]; then
        chmod +x ./gradlew && ./gradlew "${'$'}TASK" --no-daemon --stacktrace
      elif command -v gradle >/dev/null 2>&1; then
        gradle "${'$'}TASK" --no-daemon --stacktrace
      else
        echo "[ERROR] No ./gradlew or gradle found" >&2; exit 1
      fi
      BUILT_APK="${'$'}(find "${'$'}SRC_ROOT" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
      [ -z "${'$'}BUILT_APK" ] && BUILT_APK="${'$'}(find "${'$'}SRC_ROOT" -path "*/outputs/apk/*" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
      [ -n "${'$'}BUILT_APK" ] && [ -f "${'$'}BUILT_APK" ] || { echo "[ERROR] APK output not found" >&2; exit 1; }
      mkdir -p "${'$'}OUT_DIR"
      DEST_APK="${'$'}OUT_DIR/${'$'}SLUG-${'$'}VARIANT.apk"
      cp -f "${'$'}BUILT_APK" "${'$'}DEST_APK"
      echo "[ArchiveWatcher] APK ready: ${'$'}DEST_APK"
      am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" >/dev/null 2>&1 || true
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
    background: Boolean = false,
  ): TermuxLaunchResult {
    val appCtx = context.applicationContext
    val slug = sanitizeProjectSlug(projectName.ifBlank { zipName })
    val cmd =
      buildTermuxBuildCommand(
        inputPath = sharedInputPath,
        outputDir = sharedOutputDir,
        variant = variant,
        returnPackageName = appCtx.packageName,
        projectSlug = slug,
      )
    if (!isTermuxInstalled(appCtx)) {
      return TermuxLaunchResult.TermuxNotInstalled(cmd)
    }
    if (!hasRunCommandPermission(appCtx)) {
      return TermuxLaunchResult.PermissionRequired(cmd)
    }

    val intent =
      Intent(ACTION_TERMUX_RUN_COMMAND).apply {
        component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
        putExtra(EXTRA_COMMAND_PATH, "/data/data/com.termux/files/usr/bin/bash")
        putExtra(EXTRA_COMMAND_ARGUMENTS, arrayOf("-lc", cmd))
        putExtra(EXTRA_COMMAND_WORKDIR, "/data/data/com.termux/files/home")
        putExtra(EXTRA_COMMAND_BACKGROUND, background)
        putExtra(EXTRA_SESSION_ACTION, "0")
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
        val job =
          TermuxBuildJob(
            id = "${slug}_${System.currentTimeMillis()}",
            projectName = projectName.ifBlank { slug },
            zipName = zipName,
            extractedSourceDir = extractedSourceDir,
            sharedInputPath = sharedInputPath,
            sharedOutputDir = sharedOutputDir,
            variant = variant,
            statusText = "Building $variant APK in Termux…",
            triggeredAtMs = System.currentTimeMillis(),
          )
        recordJob(appCtx, job)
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

  fun openTermuxApp(context: Context): Boolean {
    val launchIntent = context.packageManager.getLaunchIntentForPackage(TERMUX_PACKAGE) ?: return false
    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching {
      context.startActivity(launchIntent)
      true
    }.getOrDefault(false)
  }

  fun shareTermuxBuildScript(context: Context): Result<Unit> = runCatching {
    val outFile = File(context.cacheDir, "termux-build-apk.sh")
    context.assets.open(TERMUX_SCRIPT_ASSET).use { input ->
      outFile.outputStream().use { output -> input.copyTo(output) }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
    val intent =
      Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "termux-build-apk.sh")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    context.startActivity(Intent.createChooser(intent, "Share Termux APK builder script"))
  }
}
