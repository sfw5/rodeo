package com.example.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ParsedApkPackageInfo(
  val packageName: String,
  val versionName: String,
  val versionCode: Long,
)

data class InstalledAppInfo(
  val packageName: String,
  val versionName: String,
  val versionCode: Long,
  val lastUpdateTime: Long,
  val apkSha256: String?,
)

sealed interface InstallLaunchResult {
  data object Launched : InstallLaunchResult
  data object PermissionRequired : InstallLaunchResult
  data class Error(val message: String) : InstallLaunchResult
}

object ApkPackageInstaller {
  private val ABI_TOKENS = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86")
  private val shaCache = ConcurrentHashMap<String, String>()

  fun canInstallPackages(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    } else {
      true
    }
  }

  fun openUnknownSourcesSettings(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    return runCatching {
      val intent =
        Intent(
          Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
          Uri.parse("package:${context.packageName}"),
        ).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      context.startActivity(intent)
      true
    }.getOrDefault(false)
  }

  fun listApksInFolder(folderPath: String): List<File> {
    if (folderPath.isBlank()) return emptyList()
    val dir = File(folderPath)
    if (!dir.exists() || !dir.isDirectory) return emptyList()
    return dir.walkTopDown()
      .filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".apk") }
      .sortedBy { it.name.lowercase(Locale.US) }
      .toList()
  }

  fun pickBestApk(folderPath: String, supportedAbis: Array<String> = Build.SUPPORTED_ABIS): File? {
    return pickBestApkFromFiles(listApksInFolder(folderPath), supportedAbis)
  }

  fun pickBestApkFromFiles(
    apks: List<File>,
    supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
  ): File? {
    if (apks.isEmpty()) return null
    if (apks.size == 1) return apks.first()

    val preferredAbi = supportedAbis.firstOrNull()?.lowercase(Locale.US)
    if (!preferredAbi.isNullOrBlank()) {
      apks.firstOrNull { it.name.lowercase(Locale.US).contains(preferredAbi) }?.let { return it }
    }
    apks.firstOrNull { it.name.lowercase(Locale.US).contains("universal") }?.let { return it }
    apks.firstOrNull { file ->
      val lower = file.name.lowercase(Locale.US)
      ABI_TOKENS.none { lower.contains(it) }
    }?.let { return it }

    for (abi in supportedAbis) {
      val lowerAbi = abi.lowercase(Locale.US)
      apks.firstOrNull { it.name.lowercase(Locale.US).contains(lowerAbi) }?.let { return it }
    }
    return apks.first()
  }

  fun computeFileSha256(file: File?): String? {
    if (file == null || !file.exists() || !file.isFile || !file.canRead()) return null
    val cacheKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
    shaCache[cacheKey]?.let { return it }
    return runCatching {
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(16 * 1024)
      FileInputStream(file).use { input ->
        while (true) {
          val read = input.read(buffer)
          if (read <= 0) break
          digest.update(buffer, 0, read)
        }
      }
      val hex = digest.digest().joinToString("") { "%02x".format(it) }
      if (shaCache.size > 64) shaCache.clear()
      shaCache[cacheKey] = hex
      hex
    }.getOrNull()
  }

  fun inspectApkPackage(context: Context, apkFile: File): ParsedApkPackageInfo? {
    if (!apkFile.exists() || !apkFile.isFile) return null
    return runCatching {
      val pm = context.packageManager
      val info: PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
      if (info == null || info.packageName.isNullOrBlank()) return null
      val versionCode =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else {
          @Suppress("DEPRECATION")
          info.versionCode.toLong()
        }
      ParsedApkPackageInfo(
        packageName = info.packageName,
        versionName = info.versionName.orEmpty(),
        versionCode = versionCode,
      )
    }.getOrNull()
  }

  fun getInstalledAppInfo(context: Context, packageName: String?): InstalledAppInfo? {
    if (packageName.isNullOrBlank()) return null
    return runCatching {
      val pm = context.packageManager
      val info: PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(packageName, 0)
        }
      val installedVersionCode =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          info.longVersionCode
        } else {
          @Suppress("DEPRECATION")
          info.versionCode.toLong()
        }
      val sourceApk = info.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let(::File)
      val sourceSha = computeFileSha256(sourceApk)
      InstalledAppInfo(
        packageName = info.packageName,
        versionName = info.versionName.orEmpty(),
        versionCode = installedVersionCode,
        lastUpdateTime = info.lastUpdateTime,
        apkSha256 = sourceSha,
      )
    }.getOrNull()
  }

  fun isStagedApkCurrentlyInstalled(
    context: Context,
    packageName: String?,
    requiredVersionCode: Long? = null,
    requiredVersionName: String? = null,
    stagedApkSha256: String? = null,
    stagedApkFile: File? = null,
    recordedInstalledAtMs: Long = 0L,
  ): Boolean {
    val installed = getInstalledAppInfo(context, packageName) ?: return false
    if (requiredVersionCode != null && requiredVersionCode > 0L && installed.versionCode != requiredVersionCode) {
      return false
    }
    if (!requiredVersionName.isNullOrBlank() && installed.versionName != requiredVersionName) {
      return false
    }
    val stagedHash = stagedApkSha256?.takeIf { it.isNotBlank() } ?: computeFileSha256(stagedApkFile)
    val installedHash = installed.apkSha256
    if (!stagedHash.isNullOrBlank() && !installedHash.isNullOrBlank()) {
      return stagedHash == installedHash
    }
    // Fallback if sourceDir hash is unavailable: only consider installed if device package update
    // timestamp is at or after the staged APK was created (or explicit recorded install time)
    if (stagedApkFile != null && stagedApkFile.exists()) {
      val stagedTime = stagedApkFile.lastModified()
      if (installed.lastUpdateTime > 0L && stagedTime > 0L) {
        return installed.lastUpdateTime >= stagedTime
      }
    }
    return recordedInstalledAtMs > 0L && installed.lastUpdateTime >= recordedInstalledAtMs
  }

  fun isPackageInstalledAndUpdated(
    context: Context,
    packageName: String?,
    requiredVersionCode: Long? = null,
  ): Boolean {
    val installed = getInstalledAppInfo(context, packageName) ?: return false
    return if (requiredVersionCode != null && requiredVersionCode > 0L) {
      installed.versionCode >= requiredVersionCode
    } else {
      true
    }
  }

  fun buildInstallerViewIntent(
    context: Context,
    apkFile: File,
    addNewTaskFlag: Boolean = true,
  ): Intent {
    val uri =
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
    return Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "application/vnd.android.package-archive")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      if (addNewTaskFlag) {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    }
  }

  fun launchPackageInstaller(context: Context, apkFile: File): InstallLaunchResult {
    if (!apkFile.exists() || !apkFile.isFile) {
      return InstallLaunchResult.Error("APK file not found: ${apkFile.name}")
    }
    if (!canInstallPackages(context)) {
      return InstallLaunchResult.PermissionRequired
    }
    return runCatching {
      context.startActivity(buildInstallerViewIntent(context, apkFile, addNewTaskFlag = true))
      InstallLaunchResult.Launched
    }.getOrElse { err ->
      InstallLaunchResult.Error(err.message ?: "Failed to launch Android Package Installer")
    }
  }
}
