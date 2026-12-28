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
  val installViaAdbEnabled: Boolean = true,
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

  data class AdbInstalled(
    val jobId: String,
    val projectName: String,
    val apkPath: String,
    val displayLabel: String,
    val packageName: String,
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
  const val ADB_INSTALLED_PREFIX = "ADB_INSTALLED:"

  const val BUILT_APK_SUBFOLDER = "ArchiveWatcher_Built"
  const val SHARED_SOURCES_SUBFOLDER = "ArchiveWatcher_Sources"
  const val KEYSTORE_VISIBLE_SUBFOLDER = "ArchiveWatcher_Keystore"
  const val DEFAULT_AI_STUDIO_FOLDER = "/storage/emulated/0/Download/ai-studio"

  private const val PREFS_NAME = "termux_apk_builder_prefs"
  private const val KEY_RECENT_JOBS = "termux_recent_jobs_json"
  private const val KEY_INSTALL_VIA_ADB = "termux_install_via_adb_enabled"
  private const val MAX_RECENT_JOBS = 8

  fun loadConfig(context: Context): TermuxConfig {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return TermuxConfig(
      autoBuildSourceZipsEnabled = true,
      buildVariant = "debug",
      installViaAdbEnabled = prefs.getBoolean(KEY_INSTALL_VIA_ADB, true),
      isTermuxInstalled = isTermuxInstalled(appCtx),
      hasRunCommandPermission = hasRunCommandPermission(appCtx),
    )
  }

  fun setInstallViaAdbEnabled(context: Context, enabled: Boolean): TermuxConfig {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_INSTALL_VIA_ADB, enabled)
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
        dt="${'$'}(printf '%s' "${'$'}dt" | tr '\r\n|' '   ' | cut -c1-240)"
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
          local line=""
          line="${'$'}(grep -E '(CANNOT LINK EXECUTABLE|syntax error|couldn'\''t find import|AidlCompileRunnable|process .*aidl.*finished with non-zero|Execution failed for task|SDK location not found|Permission denied|command not found|Could not find|\[ERROR\]|^e: |error: )' "${'$'}lf" | grep -vE '^\* What went wrong:' | tail -n1 | tr '\r\n|' '   ' | cut -c1-160 || true)"
          if [ -z "${'$'}line" ]; then
            line="${'$'}(grep -E '(FAILURE:|What went wrong)' "${'$'}lf" | tail -n1 | tr '\r\n|' '   ' | cut -c1-160 || true)"
          fi
          printf '%s' "${'$'}line"
        fi
      }
      ${buildRepairAidlFunction()}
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

  private fun buildRepairAidlFunction(): String {
    return """
      aw_smoke_test_aidl() {
        local bin_path="${'$'}{1:-}"
        local fw_file="${'$'}{2:-}"
        local ld_override="${'$'}{3:-}"
        [ -n "${'$'}bin_path" ] && [ -x "${'$'}bin_path" ] || return 1
        local tmp_d="${'$'}HOME/.archivewatcher/aidl_smoke_${'$'}${'$'}"
        rm -rf "${'$'}tmp_d" 2>/dev/null || true
        mkdir -p "${'$'}tmp_d/in/com/aw/test" "${'$'}tmp_d/out"
        printf 'package com.aw.test;\ninterface IPing {\n  void ping(in String msg);\n  int getVersion();\n}\n' > "${'$'}tmp_d/in/com/aw/test/IPing.aidl"
        local fw_arg=""
        [ -n "${'$'}fw_file" ] && [ -s "${'$'}fw_file" ] && fw_arg="-p${'$'}fw_file"
        local ok=1
        (
          [ -n "${'$'}ld_override" ] && export LD_LIBRARY_PATH="${'$'}ld_override"
          "${'$'}bin_path" ${'$'}fw_arg -o"${'$'}tmp_d/out" -I"${'$'}tmp_d/in" "${'$'}tmp_d/in/com/aw/test/IPing.aidl"
        ) >/dev/null 2>&1 && [ -s "${'$'}tmp_d/out/com/aw/test/IPing.java" ] && ok=0 || ok=1
        rm -rf "${'$'}tmp_d" 2>/dev/null || true
        return "${'$'}ok"
      }
      aw_ensure_java_aidl() {
        local cls_dir="${'$'}HOME/.archivewatcher/aw_aidl"
        if [ -f "${'$'}cls_dir/AwAidl.class" ]; then
          return 0
        fi
        command -v javac >/dev/null 2>&1 || return 1
        command -v java >/dev/null 2>&1 || return 1
        mkdir -p "${'$'}cls_dir"
        cat > "${'$'}cls_dir/AwAidl.java" <<'AW_AIDL_JAVA_EOF'
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

public class AwAidl {
  static class Param {
    String dir;
    String rawType;
    String javaType;
    String name;
    boolean isInterface;
  }
  static class MethodSig {
    boolean oneway;
    String rawRet;
    String javaRet;
    boolean retIsInterface;
    String name;
    String txConst;
    List<Param> params = new ArrayList<>();
  }
  static class ConstDef {
    String type;
    String name;
    String value;
  }

  private static String stripComments(String src) {
    StringBuilder out = new StringBuilder(src.length());
    int n = src.length();
    boolean inStr = false, inChar = false, inLine = false, inBlock = false;
    for (int i = 0; i < n; i++) {
      char c = src.charAt(i);
      char next = (i + 1 < n) ? src.charAt(i + 1) : '\0';
      if (inLine) {
        if (c == '\n') { inLine = false; out.append('\n'); }
        continue;
      }
      if (inBlock) {
        if (c == '*' && next == '/') { inBlock = false; i++; }
        else if (c == '\n') out.append('\n');
        continue;
      }
      if (inStr) {
        out.append(c);
        if (c == '\\' && i + 1 < n) { out.append(next); i++; }
        else if (c == '"') inStr = false;
        continue;
      }
      if (inChar) {
        out.append(c);
        if (c == '\\' && i + 1 < n) { out.append(next); i++; }
        else if (c == '\'') inChar = false;
        continue;
      }
      if (c == '/' && next == '/') { inLine = true; i++; continue; }
      if (c == '/' && next == '*') { inBlock = true; i++; continue; }
      if (c == '"') inStr = true;
      if (c == '\'') inChar = true;
      out.append(c);
    }
    return out.toString();
  }

  private static String stripAnnotations(String s) {
    StringBuilder out = new StringBuilder();
    int i = 0, n = s.length();
    while (i < n) {
      char c = s.charAt(i);
      if (c == '@') {
        i++;
        while (i < n && (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '.')) i++;
        while (i < n && Character.isWhitespace(s.charAt(i))) i++;
        if (i < n && s.charAt(i) == '(') {
          int depth = 0;
          while (i < n) {
            char pc = s.charAt(i++);
            if (pc == '(') depth++;
            else if (pc == ')' && --depth <= 0) break;
          }
        }
        out.append(' ');
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static List<String> splitTopLevel(String s, char sep) {
    List<String> parts = new ArrayList<>();
    int depthParen = 0, depthAngle = 0, depthBrace = 0;
    boolean inStr = false;
    int start = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) inStr = !inStr;
      if (inStr) continue;
      if (c == '(') depthParen++;
      else if (c == ')') depthParen--;
      else if (c == '<') depthAngle++;
      else if (c == '>') depthAngle--;
      else if (c == '{') depthBrace++;
      else if (c == '}') depthBrace--;
      else if (c == sep && depthParen == 0 && depthAngle == 0 && depthBrace == 0) {
        parts.add(s.substring(start, i));
        start = i + 1;
      }
    }
    if (start < s.length()) parts.add(s.substring(start));
    return parts;
  }

  private static String resolveType(String raw, String pkg, Map<String, String> imports, List<String> incDirs) {
    String t = raw.trim().replaceAll("\\s+", " ");
    if (t.endsWith("[]")) {
      return resolveType(t.substring(0, t.length() - 2), pkg, imports, incDirs) + "[]";
    }
    int lt = t.indexOf('<');
    if (lt > 0 && t.endsWith(">")) {
      String base = t.substring(0, lt).trim();
      String inner = t.substring(lt + 1, t.length() - 1);
      List<String> args = splitTopLevel(inner, ',');
      StringBuilder sb = new StringBuilder();
      sb.append(resolveType(base, pkg, imports, incDirs)).append("<");
      for (int i = 0; i < args.size(); i++) {
        if (i > 0) sb.append(", ");
        sb.append(resolveType(args.get(i), pkg, imports, incDirs));
      }
      sb.append(">");
      return sb.toString();
    }
    switch (t) {
      case "void": case "boolean": case "byte": case "short":
      case "int": case "long": case "float": case "double": case "char":
        return t;
      case "String": case "java.lang.String": return "java.lang.String";
      case "CharSequence": case "java.lang.CharSequence": return "java.lang.CharSequence";
      case "IBinder": case "android.os.IBinder": return "android.os.IBinder";
      case "FileDescriptor": case "java.io.FileDescriptor": return "java.io.FileDescriptor";
      case "List": case "java.util.List": return "java.util.List";
      case "Map": case "java.util.Map": return "java.util.Map";
      default: break;
    }
    if (imports.containsKey(t)) return imports.get(t);
    int dot = t.indexOf('.');
    if (dot > 0) {
      String first = t.substring(0, dot);
      if (imports.containsKey(first)) return imports.get(first) + t.substring(dot);
      return t;
    }
    for (String imp : imports.values()) {
      if (imp.endsWith("." + t)) return imp;
    }
    if (pkg != null && !pkg.isEmpty()) {
      String rel = pkg.replace('.', '/') + "/" + t + ".aidl";
      for (String inc : incDirs) {
        if (Files.exists(Paths.get(inc, rel))) return pkg + "." + t;
      }
    }
    return (pkg == null || pkg.isEmpty()) ? t : (pkg + "." + t);
  }

  private static boolean isAidlInterface(String fqcn, List<String> incDirs) {
    if (fqcn.endsWith("[]") || fqcn.contains("<")) return false;
    String rel = fqcn.replace('.', '/') + ".aidl";
    for (String inc : incDirs) {
      Path p = Paths.get(inc, rel);
      if (Files.isRegularFile(p)) {
        try {
          String c = stripComments(Files.readString(p, StandardCharsets.UTF_8));
          if (Pattern.compile("\\binterface\\s+\\w+").matcher(c).find()) return true;
        } catch (IOException ignored) {}
      }
    }
    return false;
  }

  private static String baseName(String type) {
    int lt = type.indexOf('<');
    return (lt >= 0) ? type.substring(0, lt).trim() : type.trim();
  }

  private static void emitWriteParam(StringBuilder sb, String indent, String parcelVar, String valExpr, String javaType, boolean isIfc, String writeFlags) {
    String bt = baseName(javaType);
    if (bt.equals("boolean")) { sb.append(indent).append(parcelVar).append(".writeInt(((").append(valExpr).append(")?(1):(0)));\n"); return; }
    if (bt.equals("byte")) { sb.append(indent).append(parcelVar).append(".writeByte(").append(valExpr).append(");\n"); return; }
    if (bt.equals("short") || bt.equals("char")) { sb.append(indent).append(parcelVar).append(".writeInt(").append(valExpr).append(");\n"); return; }
    if (bt.equals("int")) { sb.append(indent).append(parcelVar).append(".writeInt(").append(valExpr).append(");\n"); return; }
    if (bt.equals("long")) { sb.append(indent).append(parcelVar).append(".writeLong(").append(valExpr).append(");\n"); return; }
    if (bt.equals("float")) { sb.append(indent).append(parcelVar).append(".writeFloat(").append(valExpr).append(");\n"); return; }
    if (bt.equals("double")) { sb.append(indent).append(parcelVar).append(".writeDouble(").append(valExpr).append(");\n"); return; }
    if (bt.equals("java.lang.String")) { sb.append(indent).append(parcelVar).append(".writeString(").append(valExpr).append(");\n"); return; }
    if (bt.equals("java.lang.CharSequence")) { sb.append(indent).append("android.text.TextUtils.writeToParcel(").append(valExpr).append(", ").append(parcelVar).append(", ").append(writeFlags).append(");\n"); return; }
    if (bt.equals("android.os.IBinder")) { sb.append(indent).append(parcelVar).append(".writeStrongBinder(").append(valExpr).append(");\n"); return; }
    if (bt.equals("java.io.FileDescriptor")) { sb.append(indent).append(parcelVar).append(".writeFileDescriptor(").append(valExpr).append(");\n"); return; }
    if (bt.equals("int[]")) { sb.append(indent).append(parcelVar).append(".writeIntArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("long[]")) { sb.append(indent).append(parcelVar).append(".writeLongArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("boolean[]")) { sb.append(indent).append(parcelVar).append(".writeBooleanArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("byte[]")) { sb.append(indent).append(parcelVar).append(".writeByteArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("float[]")) { sb.append(indent).append(parcelVar).append(".writeFloatArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("double[]")) { sb.append(indent).append(parcelVar).append(".writeDoubleArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("java.lang.String[]")) { sb.append(indent).append(parcelVar).append(".writeStringArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("android.os.IBinder[]")) { sb.append(indent).append(parcelVar).append(".writeBinderArray(").append(valExpr).append(");\n"); return; }
    if (bt.equals("java.util.List")) { sb.append(indent).append(parcelVar).append(".writeList(").append(valExpr).append(");\n"); return; }
    if (bt.equals("java.util.Map")) { sb.append(indent).append(parcelVar).append(".writeMap(").append(valExpr).append(");\n"); return; }
    if (isIfc) {
      sb.append(indent).append(parcelVar).append(".writeStrongBinder((((").append(valExpr).append(")!=null))?(").append(valExpr).append(".asBinder()):(null));\n");
      return;
    }
    if (bt.endsWith("[]")) {
      sb.append(indent).append(parcelVar).append(".writeTypedArray(").append(valExpr).append(", ").append(writeFlags).append(");\n");
      return;
    }
    sb.append(indent).append("if ((").append(valExpr).append("!=null)) {\n");
    sb.append(indent).append("  ").append(parcelVar).append(".writeInt(1);\n");
    sb.append(indent).append("  ").append(valExpr).append(".writeToParcel(").append(parcelVar).append(", ").append(writeFlags).append(");\n");
    sb.append(indent).append("} else {\n");
    sb.append(indent).append("  ").append(parcelVar).append(".writeInt(0);\n");
    sb.append(indent).append("}\n");
  }

  private static String readExpr(String parcelVar, String javaType, boolean isIfc) {
    String bt = baseName(javaType);
    switch (bt) {
      case "boolean": return "(0!=" + parcelVar + ".readInt())";
      case "byte": return parcelVar + ".readByte()";
      case "short": return "(short)" + parcelVar + ".readInt()";
      case "char": return "(char)" + parcelVar + ".readInt()";
      case "int": return parcelVar + ".readInt()";
      case "long": return parcelVar + ".readLong()";
      case "float": return parcelVar + ".readFloat()";
      case "double": return parcelVar + ".readDouble()";
      case "java.lang.String": return parcelVar + ".readString()";
      case "java.lang.CharSequence": return "((0!=" + parcelVar + ".readInt())?(android.text.TextUtils.CHAR_SEQUENCE_CREATOR.createFromParcel(" + parcelVar + ")):(null))";
      case "android.os.IBinder": return parcelVar + ".readStrongBinder()";
      case "java.io.FileDescriptor": return parcelVar + ".readRawFileDescriptor()";
      case "int[]": return parcelVar + ".createIntArray()";
      case "long[]": return parcelVar + ".createLongArray()";
      case "boolean[]": return parcelVar + ".createBooleanArray()";
      case "byte[]": return parcelVar + ".createByteArray()";
      case "float[]": return parcelVar + ".createFloatArray()";
      case "double[]": return parcelVar + ".createDoubleArray()";
      case "java.lang.String[]": return parcelVar + ".createStringArray()";
      case "android.os.IBinder[]": return parcelVar + ".createBinderArray()";
      case "java.util.List": return parcelVar + ".readArrayList(this.getClass().getClassLoader())";
      case "java.util.Map": return parcelVar + ".readHashMap(this.getClass().getClassLoader())";
      default: break;
    }
    if (isIfc) return bt + ".Stub.asInterface(" + parcelVar + ".readStrongBinder())";
    if (bt.endsWith("[]")) {
      String comp = bt.substring(0, bt.length() - 2);
      return parcelVar + ".createTypedArray(" + comp + ".CREATOR)";
    }
    return "((0!=" + parcelVar + ".readInt())?(" + bt + ".CREATOR.createFromParcel(" + parcelVar + ")):(null))";
  }

  private static String defaultVal(String javaType) {
    switch (baseName(javaType)) {
      case "boolean": return "false";
      case "byte": case "short": case "int": case "long": case "float": case "double": case "char": return "0";
      default: return "null";
    }
  }

  public static void main(String[] args) throws Exception {
    String outDir = null, depFile = null, inputFile = null;
    List<String> incDirs = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      if (a.equals("--help") || a.equals("-h") || a.equals("--version")) {
        System.out.println("AwAidl compat 1.0");
        return;
      } else if (a.startsWith("-o")) {
        outDir = a.length() > 2 ? a.substring(2) : args[++i];
      } else if (a.startsWith("-I")) {
        incDirs.add(a.length() > 2 ? a.substring(2) : args[++i]);
      } else if (a.startsWith("-p")) {
        if (a.length() == 2) i++;
      } else if (a.startsWith("-d")) {
        depFile = a.length() > 2 ? a.substring(2) : args[++i];
      } else if (a.startsWith("-")) {
        continue;
      } else {
        inputFile = a;
      }
    }
    if (inputFile == null) {
      System.err.println("AwAidl: no input aidl file");
      System.exit(1);
    }
    Path inPath = Paths.get(inputFile).toAbsolutePath().normalize();
    String clean = stripComments(Files.readString(inPath, StandardCharsets.UTF_8));
    Matcher pkgM = Pattern.compile("\\bpackage\\s+([A-Za-z0-9_.]+)\\s*;").matcher(clean);
    String pkg = pkgM.find() ? pkgM.group(1) : "";
    if (!pkg.isEmpty()) {
      int segs = pkg.split("\\.").length + 1;
      Path cur = inPath;
      for (int s = 0; s < segs && cur.getParent() != null; s++) cur = cur.getParent();
      if (cur != null) incDirs.add(cur.toString());
    }
    Map<String, String> imports = new LinkedHashMap<>();
    Matcher impM = Pattern.compile("\\bimport\\s+([A-Za-z0-9_.]+)\\s*;").matcher(clean);
    while (impM.find()) {
      String fq = impM.group(1);
      int lastDot = fq.lastIndexOf('.');
      if (lastDot > 0) imports.put(fq.substring(lastDot + 1), fq);
      imports.put(fq, fq);
    }
    Matcher ifcM = Pattern.compile("\\b(oneway\\s+)?interface\\s+(\\w+)\\s*\\{").matcher(clean);
    if (!ifcM.find()) {
      if (depFile != null) {
        Path dp = Paths.get(depFile);
        if (dp.getParent() != null) Files.createDirectories(dp.getParent());
        Files.writeString(dp, "", StandardCharsets.UTF_8);
      }
      return;
    }
    boolean ifcOneway = ifcM.group(1) != null;
    String ifcName = ifcM.group(2);
    int openIdx = ifcM.end() - 1;
    int closeIdx = clean.lastIndexOf('}');
    String body = (closeIdx > openIdx) ? clean.substring(openIdx + 1, closeIdx) : "";
    body = stripAnnotations(body);

    List<ConstDef> consts = new ArrayList<>();
    List<MethodSig> methods = new ArrayList<>();
    Map<String, Integer> nameCounts = new HashMap<>();
    for (String stmtRaw : splitTopLevel(body, ';')) {
      String stmt = stmtRaw.trim();
      if (stmt.isEmpty()) continue;
      Matcher cm = Pattern.compile("^const\\s+([A-Za-z0-9_.<>\\[\\]]+)\\s+(\\w+)\\s*=\\s*(.+)$", Pattern.DOTALL).matcher(stmt);
      if (cm.matches()) {
        ConstDef cd = new ConstDef();
        cd.type = resolveType(cm.group(1), pkg, imports, incDirs);
        cd.name = cm.group(2);
        cd.value = cm.group(3).trim();
        consts.add(cd);
        continue;
      }
      Matcher mm = Pattern.compile("^(?:(oneway)\\s+)?(.+?)\\s+(\\w+)\\s*\\((.*)\\)$", Pattern.DOTALL).matcher(stmt);
      if (!mm.matches()) continue;
      MethodSig ms = new MethodSig();
      ms.oneway = ifcOneway || (mm.group(1) != null);
      ms.rawRet = mm.group(2).trim();
      ms.javaRet = resolveType(ms.rawRet, pkg, imports, incDirs);
      ms.retIsInterface = !ms.javaRet.equals("void") && isAidlInterface(ms.javaRet, incDirs);
      ms.name = mm.group(3).trim();
      nameCounts.put(ms.name, nameCounts.getOrDefault(ms.name, 0) + 1);
      String pStr = mm.group(4).trim();
      if (!pStr.isEmpty()) {
        int pidx = 0;
        for (String prRaw : splitTopLevel(pStr, ',')) {
          String pr = prRaw.trim();
          if (pr.isEmpty()) continue;
          String dir = "in";
          if (pr.startsWith("in ") || pr.startsWith("in\t")) { dir = "in"; pr = pr.substring(2).trim(); }
          else if (pr.startsWith("out ") || pr.startsWith("out\t")) { dir = "out"; pr = pr.substring(3).trim(); }
          else if (pr.startsWith("inout ") || pr.startsWith("inout\t")) { dir = "inout"; pr = pr.substring(5).trim(); }
          int sp = pr.lastIndexOf(' ');
          String rType = (sp > 0) ? pr.substring(0, sp).trim() : pr;
          String pName = (sp > 0) ? pr.substring(sp + 1).trim() : ("arg" + pidx);
          Param p = new Param();
          p.dir = dir;
          p.rawType = rType;
          p.javaType = resolveType(rType, pkg, imports, incDirs);
          p.isInterface = isAidlInterface(p.javaType, incDirs);
          p.name = pName;
          ms.params.add(p);
          pidx++;
        }
      }
      methods.add(ms);
    }
    Map<String, Integer> seen = new HashMap<>();
    for (MethodSig ms : methods) {
      int total = nameCounts.getOrDefault(ms.name, 1);
      int idx = seen.getOrDefault(ms.name, 0);
      seen.put(ms.name, idx + 1);
      ms.txConst = total > 1 ? ("TRANSACTION_" + ms.name + "_" + idx) : ("TRANSACTION_" + ms.name);
    }

    String fqIfc = pkg.isEmpty() ? ifcName : (pkg + "." + ifcName);
    StringBuilder java = new StringBuilder();
    java.append("/* Auto-generated by AwAidl compat */\n");
    if (!pkg.isEmpty()) java.append("package ").append(pkg).append(";\n\n");
    java.append("@SuppressWarnings({\"unchecked\", \"deprecation\", \"rawtypes\"})\n");
    java.append("public interface ").append(ifcName).append(" extends android.os.IInterface {\n");
    for (ConstDef cd : consts) {
      java.append("  public static final ").append(cd.type).append(" ").append(cd.name).append(" = ").append(cd.value).append(";\n");
    }
    // Default class
    java.append("  public static class Default implements ").append(fqIfc).append(" {\n");
    for (MethodSig ms : methods) {
      java.append("    @Override public ").append(ms.javaRet).append(" ").append(ms.name).append("(");
      for (int i = 0; i < ms.params.size(); i++) {
        if (i > 0) java.append(", ");
        Param p = ms.params.get(i);
        java.append(p.javaType).append(" ").append(p.name);
      }
      java.append(") throws android.os.RemoteException {\n");
      if (!ms.javaRet.equals("void")) java.append("      return ").append(defaultVal(ms.javaRet)).append(";\n");
      java.append("    }\n");
    }
    java.append("    @Override public android.os.IBinder asBinder() { return null; }\n  }\n\n");

    // Stub class
    java.append("  public static abstract class Stub extends android.os.Binder implements ").append(fqIfc).append(" {\n");
    java.append("    private static final java.lang.String DESCRIPTOR = \"").append(fqIfc).append("\";\n");
    java.append("    public Stub() { this.attachInterface(this, DESCRIPTOR); }\n");
    java.append("    public static ").append(fqIfc).append(" asInterface(android.os.IBinder obj) {\n");
    java.append("      if ((obj==null)) return null;\n");
    java.append("      android.os.IInterface iin = obj.queryLocalInterface(DESCRIPTOR);\n");
    java.append("      if (((iin!=null)&&(iin instanceof ").append(fqIfc).append("))) return ((").append(fqIfc).append(")iin);\n");
    java.append("      return new ").append(fqIfc).append(".Stub.Proxy(obj);\n");
    java.append("    }\n");
    java.append("    @Override public android.os.IBinder asBinder() { return this; }\n");
    java.append("    @Override public boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {\n");
    java.append("      java.lang.String descriptor = DESCRIPTOR;\n");
    java.append("      if (code >= android.os.IBinder.FIRST_CALL_TRANSACTION && code <= android.os.IBinder.LAST_CALL_TRANSACTION) {\n");
    java.append("        data.enforceInterface(descriptor);\n      }\n");
    java.append("      switch (code) {\n");
    java.append("        case INTERFACE_TRANSACTION: { reply.writeString(descriptor); return true; }\n");
    for (MethodSig ms : methods) {
      java.append("        case ").append(ms.txConst).append(": {\n");
      for (int i = 0; i < ms.params.size(); i++) {
        Param p = ms.params.get(i);
        if (p.dir.equals("out")) {
          java.append("          ").append(p.javaType).append(" _arg").append(i).append(" = new ").append(baseName(p.javaType)).append("();\n");
        } else {
          java.append("          ").append(p.javaType).append(" _arg").append(i).append(" = ").append(readExpr("data", p.javaType, p.isInterface)).append(";\n");
        }
      }
      if (!ms.javaRet.equals("void")) {
        java.append("          ").append(ms.javaRet).append(" _result = this.").append(ms.name).append("(");
      } else {
        java.append("          this.").append(ms.name).append("(");
      }
      for (int i = 0; i < ms.params.size(); i++) {
        if (i > 0) java.append(", ");
        java.append("_arg").append(i);
      }
      java.append(");\n");
      if (!ms.oneway) {
        java.append("          reply.writeNoException();\n");
        if (!ms.javaRet.equals("void")) {
          emitWriteParam(java, "          ", "reply", "_result", ms.javaRet, ms.retIsInterface, "android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE");
        }
        for (int i = 0; i < ms.params.size(); i++) {
          Param p = ms.params.get(i);
          if (p.dir.equals("out") || p.dir.equals("inout")) {
            emitWriteParam(java, "          ", "reply", "_arg" + i, p.javaType, p.isInterface, "android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE");
          }
        }
      }
      java.append("          return true;\n        }\n");
    }
    java.append("        default: return super.onTransact(code, data, reply, flags);\n");
    java.append("      }\n    }\n\n");

    // Proxy class
    java.append("    private static class Proxy implements ").append(fqIfc).append(" {\n");
    java.append("      private android.os.IBinder mRemote;\n");
    java.append("      Proxy(android.os.IBinder remote) { mRemote = remote; }\n");
    java.append("      @Override public android.os.IBinder asBinder() { return mRemote; }\n");
    java.append("      public java.lang.String getInterfaceDescriptor() { return DESCRIPTOR; }\n");
    for (MethodSig ms : methods) {
      java.append("      @Override public ").append(ms.javaRet).append(" ").append(ms.name).append("(");
      for (int i = 0; i < ms.params.size(); i++) {
        if (i > 0) java.append(", ");
        Param p = ms.params.get(i);
        java.append(p.javaType).append(" ").append(p.name);
      }
      java.append(") throws android.os.RemoteException {\n");
      java.append("        android.os.Parcel _data = android.os.Parcel.obtain();\n");
      if (!ms.oneway) java.append("        android.os.Parcel _reply = android.os.Parcel.obtain();\n");
      if (!ms.javaRet.equals("void")) java.append("        ").append(ms.javaRet).append(" _result;\n");
      java.append("        try {\n");
      java.append("          _data.writeInterfaceToken(DESCRIPTOR);\n");
      for (Param p : ms.params) {
        if (!p.dir.equals("out")) {
          emitWriteParam(java, "          ", "_data", p.name, p.javaType, p.isInterface, "0");
        }
      }
      String replyArg = ms.oneway ? "null" : "_reply";
      String flagArg = ms.oneway ? "android.os.IBinder.FLAG_ONEWAY" : "0";
      java.append("          mRemote.transact(Stub.").append(ms.txConst).append(", _data, ").append(replyArg).append(", ").append(flagArg).append(");\n");
      if (!ms.oneway) {
        java.append("          _reply.readException();\n");
        if (!ms.javaRet.equals("void")) {
          java.append("          _result = ").append(readExpr("_reply", ms.javaRet, ms.retIsInterface)).append(";\n");
        }
        for (Param p : ms.params) {
          if ((p.dir.equals("out") || p.dir.equals("inout")) && !p.isInterface && !p.javaType.endsWith("[]")) {
            java.append("          if ((0!=_reply.readInt())) { ").append(p.name).append(".readFromParcel(_reply); }\n");
          }
        }
      }
      java.append("        } finally {\n");
      if (!ms.oneway) java.append("          _reply.recycle();\n");
      java.append("          _data.recycle();\n        }\n");
      if (!ms.javaRet.equals("void")) java.append("        return _result;\n");
      java.append("      }\n");
    }
    java.append("    }\n");
    int txIdx = 0;
    for (MethodSig ms : methods) {
      java.append("    static final int ").append(ms.txConst).append(" = (android.os.IBinder.FIRST_CALL_TRANSACTION + ").append(txIdx++).append(");\n");
    }
    java.append("  }\n\n");
    for (MethodSig ms : methods) {
      java.append("  public ").append(ms.javaRet).append(" ").append(ms.name).append("(");
      for (int i = 0; i < ms.params.size(); i++) {
        if (i > 0) java.append(", ");
        Param p = ms.params.get(i);
        java.append(p.javaType).append(" ").append(p.name);
      }
      java.append(") throws android.os.RemoteException;\n");
    }
    java.append("}\n");

    if (outDir == null || outDir.isEmpty()) outDir = ".";
    String relJava = pkg.isEmpty() ? (ifcName + ".java") : (pkg.replace('.', '/') + "/" + ifcName + ".java");
    Path outJava = Paths.get(outDir, relJava);
    if (outJava.getParent() != null) Files.createDirectories(outJava.getParent());
    Files.writeString(outJava, java.toString(), StandardCharsets.UTF_8);
    if (depFile != null && !depFile.isEmpty()) {
      Path dp = Paths.get(depFile);
      if (dp.getParent() != null) Files.createDirectories(dp.getParent());
      Files.writeString(dp, outJava.toString() + " : \\\n  " + inPath.toString() + "\n", StandardCharsets.UTF_8);
    }
  }
}
AW_AIDL_JAVA_EOF
        javac -d "${'$'}cls_dir" "${'$'}cls_dir/AwAidl.java" >/dev/null 2>&1
      }
      repair_termux_aidl() {
        local sdk="${'$'}{ANDROID_SDK_ROOT:-${'$'}{ANDROID_HOME:-}}"
        [ -n "${'$'}sdk" ] && [ -d "${'$'}sdk" ] || return 0
        local good_fw=""
        for fw in "${'$'}sdk"/platforms/android-*/framework.aidl; do
          if [ -s "${'$'}fw" ]; then
            good_fw="${'$'}fw"
            break
          fi
        done
        if [ -n "${'$'}good_fw" ]; then
          for pdir in "${'$'}sdk"/platforms/android-*; do
            [ -d "${'$'}pdir" ] || continue
            if [ ! -s "${'$'}pdir/framework.aidl" ]; then
              cp -f "${'$'}good_fw" "${'$'}pdir/framework.aidl" 2>/dev/null || true
            fi
          done
        fi
        [ -d "${'$'}sdk/build-tools" ] || return 0
        local working_native=""
        local sys_aidl="${'$'}(command -v aidl 2>/dev/null || true)"
        [ -z "${'$'}sys_aidl" ] && [ -x "${'$'}{PREFIX:-/data/data/com.termux/files/usr}/bin/aidl" ] && sys_aidl="${'$'}{PREFIX:-/data/data/com.termux/files/usr}/bin/aidl"
        if [ -n "${'$'}sys_aidl" ] && ! head -n 3 "${'$'}sys_aidl" 2>/dev/null | grep -q "AwAidl" && aw_smoke_test_aidl "${'$'}sys_aidl" "${'$'}good_fw"; then
          working_native="${'$'}sys_aidl"
        fi
        if [ -z "${'$'}working_native" ]; then
          for cand in "${'$'}sdk"/build-tools/*/aidl.aw.orig "${'$'}sdk"/build-tools/*/aidl; do
            [ -x "${'$'}cand" ] || continue
            head -n 3 "${'$'}cand" 2>/dev/null | grep -q "AwAidl" && continue
            local c_dir="${'$'}(dirname "${'$'}cand")"
            local c_ld="${'$'}c_dir/lib64:${'$'}{PREFIX:-/data/data/com.termux/files/usr}/lib:${'$'}{LD_LIBRARY_PATH:-}"
            if aw_smoke_test_aidl "${'$'}cand" "${'$'}good_fw" "${'$'}c_ld"; then
              working_native="${'$'}cand"
              break
            fi
          done
        fi
        for bt_dir in "${'$'}sdk"/build-tools/*; do
          [ -d "${'$'}bt_dir" ] || continue
          local aidl_bin="${'$'}bt_dir/aidl"
          local bt_ld="${'$'}bt_dir/lib64:${'$'}{PREFIX:-/data/data/com.termux/files/usr}/lib:${'$'}{LD_LIBRARY_PATH:-}"
          if [ -x "${'$'}aidl_bin" ] && [ ! -e "${'$'}bt_dir/aidl.aw.orig" ] && ! head -n 3 "${'$'}aidl_bin" 2>/dev/null | grep -q "AwAidl" && aw_smoke_test_aidl "${'$'}aidl_bin" "${'$'}good_fw"; then
            continue
          fi
          local orig_bin="${'$'}bt_dir/aidl.aw.orig"
          if [ -x "${'$'}aidl_bin" ] && [ ! -e "${'$'}orig_bin" ]; then
            if [ -f "${'$'}aidl_bin" ] && ! head -c 80 "${'$'}aidl_bin" 2>/dev/null | grep -q "AwAidl"; then
              mv -f "${'$'}aidl_bin" "${'$'}orig_bin" 2>/dev/null || true
            fi
          fi
          if [ -x "${'$'}orig_bin" ] && aw_smoke_test_aidl "${'$'}orig_bin" "${'$'}good_fw" "${'$'}bt_ld"; then
            printf '#!/usr/bin/env sh\nexport LD_LIBRARY_PATH="%s:%s:${'$'}{LD_LIBRARY_PATH:-}"\nexec "%s" "$@"\n' "${'$'}bt_dir/lib64" "${'$'}{PREFIX:-/data/data/com.termux/files/usr}/lib" "${'$'}orig_bin" > "${'$'}aidl_bin"
            chmod +x "${'$'}aidl_bin" 2>/dev/null || true
            echo "[ArchiveWatcher] Repaired AIDL LD_LIBRARY_PATH wrapper in ${'$'}bt_dir"
            continue
          fi
          if [ -z "${'$'}working_native" ] && command -v pkg >/dev/null 2>&1; then
            pkg install -y aidl >/dev/null 2>&1 || true
            local pkg_aidl="${'$'}(command -v aidl 2>/dev/null || true)"
            [ -n "${'$'}pkg_aidl" ] && ! head -n 3 "${'$'}pkg_aidl" 2>/dev/null | grep -q "AwAidl" && aw_smoke_test_aidl "${'$'}pkg_aidl" "${'$'}good_fw" && working_native="${'$'}pkg_aidl"
          fi
          if [ -n "${'$'}working_native" ] && [ "${'$'}working_native" != "${'$'}aidl_bin" ]; then
            local w_dir="${'$'}(dirname "${'$'}working_native")"
            printf '#!/usr/bin/env sh\nexport LD_LIBRARY_PATH="%s:%s:${'$'}{LD_LIBRARY_PATH:-}"\nexec "%s" "$@"\n' "${'$'}w_dir/lib64" "${'$'}{PREFIX:-/data/data/com.termux/files/usr}/lib" "${'$'}working_native" > "${'$'}aidl_bin"
            chmod +x "${'$'}aidl_bin" 2>/dev/null || true
            echo "[ArchiveWatcher] Linked working AIDL (${'$'}working_native) into ${'$'}bt_dir"
            continue
          fi
          if aw_ensure_java_aidl; then
            local jbin="${'$'}(command -v java 2>/dev/null || echo java)"
            printf '#!/usr/bin/env sh\n# AwAidl compat wrapper\nexec "%s" -cp "%s" AwAidl "$@"\n' "${'$'}jbin" "${'$'}HOME/.archivewatcher/aw_aidl" > "${'$'}aidl_bin"
            chmod +x "${'$'}aidl_bin" 2>/dev/null || true
            echo "[ArchiveWatcher] Installed pure-Java AIDL fallback wrapper in ${'$'}bt_dir"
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
      "pkg update -y && pkg install -y openjdk-17 unzip aapt2 android-tools && " +
      "if [ ! -f ~/.archivewatcher/shared-debug.keystore ]; then " +
      "keytool -genkeypair -noprompt -keystore ~/.archivewatcher/shared-debug.keystore " +
      "-storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 " +
      "-dname \"CN=Android Debug,O=Android,C=US\"; fi && " +
      "cp -f ~/.archivewatcher/shared-debug.keystore ~/.android/debug.keystore && " +
      "cp -f ~/.archivewatcher/shared-debug.keystore ~/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore && " +
      "ls -la ~/$KEYSTORE_VISIBLE_SUBFOLDER/debug.keystore ~/.archivewatcher/shared-debug.keystore"
  }

  /**
   * One-time Termux command to install `android-tools` (`adb`) and pair/connect local Wireless
   * Debugging so Termux builds can run `adb install -r -d -t` automatically.
   */
  fun buildTermuxAdbSetupCommand(): String {
    return """
      pkg install -y android-tools && mkdir -p ~/.archivewatcher && \
      if adb devices | awk 'NR>1 && ${'$'}2=="device" {found=1} END {exit !found}'; then
        adb devices -l
        echo "[ArchiveWatcher] Termux ADB is connected and ready."
      else
        echo "Enable Developer options -> Wireless debugging -> Pair device with pairing code:"
        read -r -p "Pairing port (127.0.0.1:PORT): " PAIR_PORT
        read -r -p "6-digit pairing code: " PAIR_CODE
        adb pair "127.0.0.1:${'$'}PAIR_PORT" "${'$'}PAIR_CODE"
        read -r -p "Wireless debugging connect port (shown on main screen): " CONN_PORT
        adb connect "127.0.0.1:${'$'}CONN_PORT" && \
        printf '127.0.0.1:%s\n' "${'$'}CONN_PORT" > ~/.archivewatcher/adb_target && \
        adb devices -l
      fi
    """.trimIndent()
  }

  private fun buildAdbInstallHelperFunction(): String {
    return """
      resolve_adb_serial() {
        if ! command -v adb >/dev/null 2>&1; then
          command -v pkg >/dev/null 2>&1 && pkg install -y android-tools >/dev/null 2>&1 || true
        fi
        command -v adb >/dev/null 2>&1 || return 1
        local serial=""
        serial="${'$'}(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}' || true)"
        if [ -z "${'$'}serial" ] && [ -f "${'$'}HOME/.archivewatcher/adb_target" ]; then
          local saved_target
          saved_target="${'$'}(tr -d '[:space:]' < "${'$'}HOME/.archivewatcher/adb_target" 2>/dev/null || true)"
          if [ -n "${'$'}saved_target" ]; then
            if command -v timeout >/dev/null 2>&1; then
              timeout 5 adb connect "${'$'}saved_target" >/dev/null 2>&1 || true
            else
              adb connect "${'$'}saved_target" >/dev/null 2>&1 || true
            fi
            serial="${'$'}(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1; exit}' || true)"
          fi
        fi
        [ -n "${'$'}serial" ] || return 1
        printf '%s' "${'$'}serial"
      }

      install_apk_via_adb() {
        local apk_path="${'$'}{1:-}"
        local slug="${'$'}{2:-app}"
        local log_file="${'$'}{3:-}"
        [ "${'$'}{AW_INSTALL_VIA_ADB:-1}" = "1" ] || return 1
        [ -n "${'$'}apk_path" ] && [ -f "${'$'}apk_path" ] || return 1
        local serial=""
        serial="${'$'}(resolve_adb_serial || true)"
        if [ -z "${'$'}serial" ]; then
          [ -n "${'$'}log_file" ] && echo "[ArchiveWatcher] No online ADB device; falling back to Archive Watcher installer." >>"${'$'}log_file"
          return 1
        fi
        write_status INSTALLING "${'$'}slug" "Installing via ADB (${'$'}serial)…"
        local adb_out="" adb_rc=0
        adb_out="${'$'}(adb -s "${'$'}serial" install -r -d -t "${'$'}apk_path" 2>&1)" || adb_rc=${'$'}?
        [ -n "${'$'}log_file" ] && printf '[ArchiveWatcher] adb -s %s install -r -d -t %s\n%s\n' "${'$'}serial" "${'$'}apk_path" "${'$'}adb_out" >>"${'$'}log_file"
        if [ "${'$'}adb_rc" -eq 0 ] && ! printf '%s\n' "${'$'}adb_out" | grep -qE '^Failure \['; then
          ADB_SERIAL_USED="${'$'}serial"
          case "${'$'}serial" in
            *:*) printf '%s\n' "${'$'}serial" > "${'$'}HOME/.archivewatcher/adb_target" 2>/dev/null || true ;;
          esac
          return 0
        fi
        return 1
      }
    """.trimIndent()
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
    installViaAdb: Boolean = true,
  ): String {
    val qTarget = shellSingleQuote(targetDir)
    val qPkg = shellSingleQuote(returnPackageName)
    val qFloors = shellSingleQuote(formatInstalledFloorsForShell(installedVersionFloors))
    val adbFlag = if (installViaAdb) "1" else "0"
    val watchBlock =
      if (continuousWatch) {
        """
          echo "[ArchiveWatcher] Auto pipeline watching /storage/emulated/0/Download (and ${'$'}TARGET_DIR) every 3s (Ctrl+C to stop)..."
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
      export AW_INSTALL_VIA_ADB="${'$'}{AW_INSTALL_VIA_ADB:-$adbFlag}"
      PROCESSED_DIR="${'$'}TARGET_DIR/ArchiveWatcher_Processed"
      BUILT_DIR="${'$'}TARGET_DIR/$BUILT_APK_SUBFOLDER"
      DL_DIR="/storage/emulated/0/Download"
      STATUS_FILE="${'$'}BUILT_DIR/$BUILD_STATUS_FILENAME"
      mkdir -p "${'$'}TARGET_DIR" "${'$'}PROCESSED_DIR" "${'$'}BUILT_DIR" "${'$'}HOME/aw_builds" "${'$'}HOME/.archivewatcher" "${'$'}HOME/.android"
      ${buildStatusHelperFunction()}
      setup_termux_toolchain_env
      ${buildAdbInstallHelperFunction()}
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
      write_status STARTED "pipeline" "Scanning AI Studio exports…"
      SEEN_FILE="${'$'}HOME/.archivewatcher/seen_downloads.txt"
      touch "${'$'}SEEN_FILE"
      command -v unzip >/dev/null 2>&1 || pkg install -y unzip >/dev/null 2>&1 || true
      command -v aapt2 >/dev/null 2>&1 || pkg install -y aapt2 >/dev/null 2>&1 || true
      AAPT2_BIN="${'$'}(command -v aapt2 2>/dev/null || true)"
      ${buildSyncKeystoreFunction()}
      ${buildBumpVersionFunction()}
      sweep_once() {
        local fallback_wake=0
        local zip_list=""
        if [ -d "${'$'}TARGET_DIR" ] && [ "${'$'}{TARGET_DIR%/}" != "${'$'}{DL_DIR%/}" ]; then
          zip_list="${'$'}(ls -1t "${'$'}DL_DIR"/*.zip "${'$'}DL_DIR"/*.ZIP "${'$'}TARGET_DIR"/*.zip "${'$'}TARGET_DIR"/*.ZIP 2>/dev/null || true)"
        else
          zip_list="${'$'}(ls -1t "${'$'}DL_DIR"/*.zip "${'$'}DL_DIR"/*.ZIP 2>/dev/null || true)"
        fi
        while IFS= read -r z; do
          [ -n "${'$'}z" ] && [ -f "${'$'}z" ] || continue
          [ -f "${'$'}{z}.crdownload" ] || [ -f "${'$'}{z}.part" ] || [ -f "${'$'}{z}.tmp" ] || [ -f "${'$'}{z}.download" ] && continue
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
            echo "[ArchiveWatcher] AI Studio export: ${'$'}base -> ${'$'}dest"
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
            local log_file="${'$'}BUILT_DIR/$BUILD_LOG_FILENAME"
            if [ "${'$'}has_primary_apk" -eq 1 ]; then
              local tmp_apk="${'$'}HOME/aw_builds/apk_${'$'}{stem}_${'$'}${'$'}"
              rm -rf "${'$'}tmp_apk" && mkdir -p "${'$'}tmp_apk"
              write_status UNZIPPING "${'$'}stem" "Unzipping AI Studio export…"
              unzip -q -o "${'$'}dest" "*.apk" "*.APK" -d "${'$'}tmp_apk" >/dev/null 2>&1 || unzip -q -o "${'$'}dest" -d "${'$'}tmp_apk" >/dev/null 2>&1 || true
              find "${'$'}tmp_apk" -type d \( -name ".build-outputs" -o -name ".gradle" \) -exec rm -rf {} + 2>/dev/null || true
              local best_apk="${'$'}(find "${'$'}tmp_apk" -type f \( -iname "*app*debug*.apk" -o -iname "*app*release*.apk" \) ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" | grep -viE '(androidTest|-unsigned|bridge|companion|helper|plugin|stub)' | sort | head -n1 || true)"
              [ -z "${'$'}best_apk" ] && best_apk="${'$'}(find "${'$'}tmp_apk" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" ! -iname "*bridge*" ! -iname "*companion*" ! -iname "*helper*" | sort | head -n1 || true)"
              [ -z "${'$'}best_apk" ] && best_apk="${'$'}(find "${'$'}tmp_apk" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" | sort | head -n1 || true)"
              if [ -n "${'$'}best_apk" ] && [ -f "${'$'}best_apk" ]; then
                local ready_apk="${'$'}BUILT_DIR/${'$'}stem.apk"
                cp -f "${'$'}best_apk" "${'$'}BUILT_DIR/${'$'}stem.apk.tmp" && mv -f "${'$'}BUILT_DIR/${'$'}stem.apk.tmp" "${'$'}ready_apk"
                ADB_SERIAL_USED=""
                if install_apk_via_adb "${'$'}ready_apk" "${'$'}stem" "${'$'}log_file"; then
                  write_status DONE "${'$'}stem" "${ADB_INSTALLED_PREFIX}${'$'}ready_apk"
                else
                  write_status DONE "${'$'}stem" "${'$'}ready_apk"
                  fallback_wake=${'$'}((fallback_wake + 1))
                fi
                printf '%s\n' "${'$'}fp" >> "${'$'}SEEN_FILE"
              fi
              rm -rf "${'$'}tmp_apk"
            elif [ "${'$'}has_gradle" -eq 1 ]; then
              local work_dir="${'$'}HOME/aw_builds/${'$'}{stem}_${'$'}${'$'}"
              rm -rf "${'$'}work_dir" && mkdir -p "${'$'}work_dir"
              write_status UNZIPPING "${'$'}stem" "Unzipping AI Studio export…"
              if unzip -q -o "${'$'}dest" -d "${'$'}work_dir"; then
                local top_items="${'$'}(find "${'$'}work_dir" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
                local src_root="${'$'}work_dir"
                [ "${'$'}(printf '%s\n' "${'$'}top_items" | wc -l)" -eq 1 ] && [ -d "${'$'}top_items" ] && src_root="${'$'}top_items"
                rm -rf "${'$'}src_root/.build-outputs" 2>/dev/null || true
                : > "${'$'}log_file"
                echo "[ArchiveWatcher] AI Studio zip: ${'$'}dest" >>"${'$'}log_file"
                if [ -f "${'$'}src_root/metadata.json" ]; then
                  local meta_name="${'$'}(grep -m1 '"name"' "${'$'}src_root/metadata.json" 2>/dev/null | sed -E 's/.*"name"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
                  [ -n "${'$'}meta_name" ] && echo "[ArchiveWatcher] Project: ${'$'}meta_name" >>"${'$'}log_file"
                fi
                sync_keystore "${'$'}src_root" "${'$'}TARGET_DIR/$KEYSTORE_VISIBLE_SUBFOLDER" >>"${'$'}log_file" 2>&1 || true
                NEXT_SEQ=2
                NEXT_VC=2
                NEXT_VN="1.0"
                AW_VERSION_INIT_SCRIPT=""
                bump_project_version "${'$'}src_root" "${'$'}stem" 0 "${'$'}INSTALLED_FLOORS" || true
                echo "[ArchiveWatcher] Build version: v${'$'}NEXT_VN (code=${'$'}NEXT_VC)" >>"${'$'}log_file"
                [ -n "${'$'}{ANDROID_SDK_ROOT:-}" ] && printf 'sdk.dir=%s\n' "${'$'}ANDROID_SDK_ROOT" > "${'$'}src_root/local.properties"
                repair_termux_aidl >>"${'$'}log_file" 2>&1 || true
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
                    local ready_apk="${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk"
                    rm -f "${'$'}BUILT_DIR/${'$'}stem-"*"-debug.apk" "${'$'}BUILT_DIR/${'$'}stem-debug.apk" "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk.tmp" 2>/dev/null || true
                    cp -f "${'$'}built_apk" "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk.tmp" && mv -f "${'$'}BUILT_DIR/${'$'}stem-v${'$'}NEXT_VN-debug.apk.tmp" "${'$'}ready_apk"
                    ADB_SERIAL_USED=""
                    if install_apk_via_adb "${'$'}ready_apk" "${'$'}stem" "${'$'}log_file"; then
                      write_status DONE "${'$'}stem" "${ADB_INSTALLED_PREFIX}${'$'}ready_apk"
                    else
                      write_status DONE "${'$'}stem" "${'$'}ready_apk"
                      fallback_wake=${'$'}((fallback_wake + 1))
                    fi
                    printf '%s\n' "${'$'}fp" >> "${'$'}SEEN_FILE"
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
        if [ "${'$'}fallback_wake" -gt 0 ] && command -v am >/dev/null 2>&1; then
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
    installViaAdb: Boolean = true,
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
    val adbFlag = if (installViaAdb) "1" else "0"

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
      export AW_INSTALL_VIA_ADB="${'$'}{AW_INSTALL_VIA_ADB:-$adbFlag}"
      STATUS_FILE="${'$'}OUT_DIR/$BUILD_STATUS_FILENAME"
      JOB_STATUS_NAME=$qJobStatusName
      JOB_STATUS_FILE=""
      [ -n "${'$'}JOB_STATUS_NAME" ] && JOB_STATUS_FILE="${'$'}OUT_DIR/${'$'}JOB_STATUS_NAME"
      LOG_FILE="${'$'}OUT_DIR/$BUILD_LOG_FILENAME"
      WORK_DIR="${'$'}HOME/aw_builds/${'$'}{SLUG}_${'$'}${'$'}"
      BUILD_FINISHED=0
      ${buildStatusHelperFunction()}
      setup_termux_toolchain_env
      ${buildAdbInstallHelperFunction()}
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
      write_status UNZIPPING "${'$'}SLUG" "Unzipping AI Studio export…"
      rm -rf "${'$'}WORK_DIR" && mkdir -p "${'$'}WORK_DIR"
      if [ -d "${'$'}IN_PATH" ]; then
        cp -a "${'$'}IN_PATH/." "${'$'}WORK_DIR/"
      else
        if ! command -v unzip >/dev/null 2>&1; then
          pkg install -y unzip >>"${'$'}LOG_FILE" 2>&1 || true
        fi
        command -v unzip >/dev/null 2>&1 || { write_status ERROR "${'$'}SLUG" "unzip missing — run Copy Setup in Termux"; exit 1; }
        ZIP_ENTRIES="${'$'}(unzip -Z1 "${'$'}IN_PATH" 2>/dev/null || true)"
        if [ -z "${'$'}ZIP_ENTRIES" ] || printf '%s\n' "${'$'}ZIP_ENTRIES" | grep -qE '(^/|(^|/)\.\.(/|$))'; then
          write_status ERROR "${'$'}SLUG" "Unsafe or unreadable AI Studio zip archive"
          exit 1
        fi
        unzip -q -o "${'$'}IN_PATH" -d "${'$'}WORK_DIR"
      fi
      TOP_ITEMS="${'$'}(find "${'$'}WORK_DIR" -mindepth 1 -maxdepth 1 ! -name '__MACOSX')"
      if [ "${'$'}(printf '%s\n' "${'$'}TOP_ITEMS" | wc -l)" -eq 1 ] && [ -d "${'$'}TOP_ITEMS" ]; then
        SRC_ROOT="${'$'}TOP_ITEMS"
      else
        SRC_ROOT="${'$'}WORK_DIR"
      fi
      rm -rf "${'$'}SRC_ROOT/.build-outputs" 2>/dev/null || true
      if [ -f "${'$'}SRC_ROOT/metadata.json" ]; then
        META_NAME="${'$'}(grep -m1 '"name"' "${'$'}SRC_ROOT/metadata.json" 2>/dev/null | sed -E 's/.*"name"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/' || true)"
        [ -n "${'$'}META_NAME" ] && echo "[ArchiveWatcher] AI Studio export: ${'$'}META_NAME" | tee -a "${'$'}LOG_FILE"
      fi
      if [ ! -f "${'$'}SRC_ROOT/build.gradle.kts" ] && [ ! -f "${'$'}SRC_ROOT/build.gradle" ] && [ ! -f "${'$'}SRC_ROOT/settings.gradle.kts" ] && [ ! -f "${'$'}SRC_ROOT/settings.gradle" ] && [ ! -f "${'$'}SRC_ROOT/gradlew" ]; then
        PREBUILT_APK="${'$'}(find "${'$'}WORK_DIR" -type f -iname "*.apk" ! -path "*/.build-outputs/*" ! -path "*/.gradle/*" ! -path "*/build/intermediates/*" ! -iname "*androidTest*" ! -iname "*-unsigned.apk" | sort | head -n1 || true)"
        [ -z "${'$'}PREBUILT_APK" ] && PREBUILT_APK="${'$'}(find "${'$'}WORK_DIR" -type f -iname "*.apk" ! -iname "*androidTest*" | sort | head -n1 || true)"
        if [ -n "${'$'}PREBUILT_APK" ] && [ -f "${'$'}PREBUILT_APK" ]; then
          DEST_APK="${'$'}OUT_DIR/${'$'}SLUG-${'$'}VARIANT.apk"
          cp -f "${'$'}PREBUILT_APK" "${'$'}DEST_APK.tmp" && mv -f "${'$'}DEST_APK.tmp" "${'$'}DEST_APK"
          ADB_SERIAL_USED=""
          if install_apk_via_adb "${'$'}DEST_APK" "${'$'}SLUG" "${'$'}LOG_FILE"; then
            BUILD_FINISHED=1
            write_status DONE "${'$'}SLUG" "${ADB_INSTALLED_PREFIX}${'$'}DEST_APK"
            echo "[ArchiveWatcher] Installed via ADB (${'$'}ADB_SERIAL_USED): ${'$'}DEST_APK"
          else
            BUILD_FINISHED=1
            write_status DONE "${'$'}SLUG" "${'$'}DEST_APK"
            am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --ez trigger_export_scan true >/dev/null 2>&1 || true
          fi
          exit 0
        fi
      fi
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
      repair_termux_aidl >>"${'$'}LOG_FILE" 2>&1 || true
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
      ADB_SERIAL_USED=""
      if install_apk_via_adb "${'$'}DEST_APK" "${'$'}SLUG" "${'$'}LOG_FILE"; then
        BUILD_FINISHED=1
        write_status DONE "${'$'}SLUG" "${ADB_INSTALLED_PREFIX}${'$'}DEST_APK"
        echo "[ArchiveWatcher] Installed via ADB (${'$'}ADB_SERIAL_USED): ${'$'}DEST_APK"
      else
        BUILD_FINISHED=1
        write_status DONE "${'$'}SLUG" "${'$'}DEST_APK"
        echo "[ArchiveWatcher] APK ready: ${'$'}DEST_APK"
        am start -a android.intent.action.MAIN -n "${'$'}RETURN_PKG/com.example.MainActivity" --ez trigger_export_scan true >/dev/null 2>&1 || true
      fi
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
    val installViaAdb = loadConfig(appCtx).installViaAdbEnabled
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
        installViaAdb = installViaAdb,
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
    val installViaAdb = loadConfig(appCtx).installViaAdbEnabled
    val cmd =
      buildDownloadsAutoPipelineCommand(
        targetDir = targetDir,
        returnPackageName = appCtx.packageName,
        continuousWatch = continuousWatch,
        installedVersionFloors = installedFloors,
        installViaAdb = installViaAdb,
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
