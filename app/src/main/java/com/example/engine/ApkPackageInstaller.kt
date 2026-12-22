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
import java.util.Locale

data class ParsedApkPackageInfo(
  val packageName: String,
  val versionName: String,
  val versionCode: Long,
)

sealed interface InstallLaunchResult {
  data object Launched : InstallLaunchResult
  data object PermissionRequired : InstallLaunchResult
  data class Error(val message: String) : InstallLaunchResult
}

object ApkPackageInstaller {
  private val ABI_TOKENS = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86")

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

  fun isPackageInstalledAndUpdated(
    context: Context,
    packageName: String?,
    requiredVersionCode: Long? = null,
  ): Boolean {
    if (packageName.isNullOrBlank()) return false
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
      if (requiredVersionCode != null && requiredVersionCode > 0L) {
        installedVersionCode >= requiredVersionCode
      } else {
        true
      }
    }.getOrDefault(false)
  }

  fun launchPackageInstaller(context: Context, apkFile: File): InstallLaunchResult {
    if (!apkFile.exists() || !apkFile.isFile) {
      return InstallLaunchResult.Error("APK file not found: ${apkFile.name}")
    }
    if (!canInstallPackages(context)) {
      return InstallLaunchResult.PermissionRequired
    }
    return runCatching {
      val uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
      val intent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(uri, "application/vnd.android.package-archive")
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      context.startActivity(intent)
      InstallLaunchResult.Launched
    }.getOrElse { err ->
      InstallLaunchResult.Error(err.message ?: "Failed to launch Android Package Installer")
    }
  }
}
