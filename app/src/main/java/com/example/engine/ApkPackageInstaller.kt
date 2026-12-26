package com.example.engine

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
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
import java.util.concurrent.atomic.AtomicInteger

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

sealed interface InstallCompatibility {
  data object Compatible : InstallCompatibility
  data class SignatureMismatch(
    val packageName: String,
    val installedCertPrefix: String = "",
    val apkCertPrefix: String = "",
    val message: String,
  ) : InstallCompatibility
  data class VersionDowngrade(
    val packageName: String,
    val installedVersionCode: Long,
    val apkVersionCode: Long,
    val message: String,
  ) : InstallCompatibility
}

sealed interface InstallLaunchResult {
  data object Launched : InstallLaunchResult
  data object PermissionRequired : InstallLaunchResult
  data class SignatureMismatch(
    val packageName: String,
    val apkFile: File,
    val repoLabel: String,
    val installedCertPrefix: String,
    val apkCertPrefix: String,
    val message: String,
  ) : InstallLaunchResult
  data class Error(val message: String) : InstallLaunchResult
}

data class InstallConfirmationInfo(
  val apkFile: File,
  val displayLabel: String,
  val packageName: String,
  val newVersionName: String,
  val newVersionCode: Long,
  val installedVersionName: String,
  val installedVersionCode: Long,
  val isUpdate: Boolean,
  val fileSizeBytes: Long,
  val apkCertPrefix: String,
  val installedCertPrefix: String,
  val signaturesMatch: Boolean,
  val apkSha256Prefix: String = "",
  val installedSha256Prefix: String = "",
  val apkBuiltAtMs: Long = 0L,
  val installedAtMs: Long = 0L,
)

object ApkPackageInstaller {
  private val ABI_TOKENS = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86")
  private val shaCache = ConcurrentHashMap<String, String>()
  private val requestCodeCounter = AtomicInteger(5200)
  private const val REPEAT_TAP_FALLBACK_WINDOW_MS = 12_000L

  @Volatile private var activeHostRef: java.lang.ref.WeakReference<android.app.Activity>? = null
  @Volatile private var activeHostOnDispatched: (() -> Unit)? = null
  @Volatile private var lastSessionApkPath: String = ""
  @Volatile private var lastSessionCommittedAtMs: Long = 0L

  fun setActiveHost(activity: android.app.Activity?, onDispatched: (() -> Unit)? = null) {
    activeHostRef = activity?.let { java.lang.ref.WeakReference(it) }
    activeHostOnDispatched = onDispatched
  }

  fun clearActiveHost(activity: android.app.Activity) {
    if (activeHostRef?.get() === activity) {
      activeHostRef = null
      activeHostOnDispatched = null
    }
  }

  fun hasActiveHost(): Boolean =
    activeHostRef?.get()?.let { !it.isFinishing && !it.isDestroyed } == true

  fun onSessionFinished(apkPath: String = "") {
    if (apkPath.isBlank() || apkPath == lastSessionApkPath) {
      lastSessionApkPath = ""
      lastSessionCommittedAtMs = 0L
    }
    val cb = activeHostOnDispatched
    activeHostOnDispatched = null
    if (cb != null) {
      android.os.Handler(android.os.Looper.getMainLooper()).post { cb() }
    }
  }

  fun shouldFallbackToViewIntent(apkPath: String, nowMs: Long = System.currentTimeMillis()): Boolean {
    return apkPath.isNotBlank() &&
      apkPath == lastSessionApkPath &&
      lastSessionCommittedAtMs > 0L &&
      (nowMs - lastSessionCommittedAtMs) in 0L..REPEAT_TAP_FALLBACK_WINDOW_MS
  }

  fun dispatchUserActionIntent(
    context: Context,
    confirmIntent: Intent,
  ): Result<Unit> {
    val host = activeHostRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
    val onDispatched = activeHostOnDispatched
    activeHostOnDispatched = null
    val result =
      runCatching {
        if (host != null) {
          host.startActivity(confirmIntent)
        } else {
          confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          context.applicationContext.startActivity(confirmIntent)
        }
      }
    if (onDispatched != null) {
      android.os.Handler(android.os.Looper.getMainLooper()).post { onDispatched() }
    }
    return result
  }

  private fun abandonStaleSessionsForPackage(
    installer: PackageInstaller,
    packageName: String?,
  ) {
    val cleanTarget = packageName?.trim().orEmpty()
    if (cleanTarget.isBlank()) return
    runCatching {
      installer.mySessions.forEach { info ->
        val sessionPkg = info.appPackageName?.trim().orEmpty()
        if (sessionPkg.isNotBlank() && sessionPkg == cleanTarget) {
          runCatching { installer.abandonSession(info.sessionId) }
        }
      }
    }
  }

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

  fun pickBestApk(
    folderPath: String,
    supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
    preferredVariant: String = "",
  ): File? {
    return pickBestApkFromFiles(listApksInFolder(folderPath), supportedAbis, preferredVariant)
  }

  private val AUXILIARY_APK_TOKEN_REGEX =
    Regex("""(^|[^a-z0-9])(bridge|companion|helper|plugin|stub|proxy|wear|androidtest)([^a-z0-9]|$)""")

  internal fun scoreApkCandidateFile(
    file: File,
    supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
    preferredVariant: String = "",
  ): Int {
    val lower = file.name.lowercase(Locale.US)
    var score = 0

    if (lower.contains("androidtest") || lower.endsWith("-test.apk")) score -= 500
    if (lower.contains("-unsigned") || lower.contains("_unsigned")) score -= 300
    if (AUXILIARY_APK_TOKEN_REGEX.containsMatchIn(lower)) score -= 180

    val isMainAppApkName =
      Regex("""(^|[_-])app([-_](debug|release|universal|arm|x86)|\.apk$)""").containsMatchIn(lower)
    if (isMainAppApkName) score += 140
    if (lower.endsWith("-debug.apk") || lower.endsWith("_debug.apk") ||
      lower.endsWith("-release.apk") || lower.endsWith("_release.apk")
    ) {
      score += 70
    }

    when (preferredVariant.trim().lowercase(Locale.US)) {
      "debug" -> {
        if (lower.contains("debug")) score += 45
        if (lower.contains("release")) score += 10
      }
      "release" -> {
        if (lower.contains("release")) score += 45
        if (lower.contains("debug")) score += 10
      }
      else -> {
        if (lower.contains("debug") || lower.contains("release")) score += 20
      }
    }

    val preferredAbi = supportedAbis.firstOrNull()?.lowercase(Locale.US)
    when {
      !preferredAbi.isNullOrBlank() && lower.contains(preferredAbi) -> score += 35
      lower.contains("universal") -> score += 30
      ABI_TOKENS.none { lower.contains(it) } -> score += 20
      supportedAbis.any { lower.contains(it.lowercase(Locale.US)) } -> score += 10
    }
    return score
  }

  fun pickBestApkFromFiles(
    apks: List<File>,
    supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
    preferredVariant: String = "",
  ): File? {
    if (apks.isEmpty()) return null
    if (apks.size == 1) return apks.first()
    return apks.maxWithOrNull(
      compareBy<File> { scoreApkCandidateFile(it, supportedAbis, preferredVariant) }
        .thenBy { it.lastModified() },
    ) ?: apks.first()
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

  fun shortCertFingerprint(hexDigest: String?): String =
    hexDigest?.trim()?.take(8)?.uppercase(Locale.US).orEmpty()

  fun buildUninstallIntent(packageName: String, addNewTaskFlag: Boolean = true): Intent =
    Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
      if (addNewTaskFlag) {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    }

  fun buildAppDetailsIntent(packageName: String, addNewTaskFlag: Boolean = true): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).apply {
      if (addNewTaskFlag) {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    }

  /**
   * Launches the system uninstall prompt using the live foreground [android.app.Activity] when
   * available. Returns `Result.success(true)` when ACTION_DELETE started, `Result.success(false)`
   * when falling back to App Info Settings, or `Result.failure` if neither could launch.
   */
  fun launchUninstall(context: Context, packageName: String): Result<Boolean> {
    if (packageName.isBlank()) {
      return Result.failure(IllegalArgumentException("Missing package name to uninstall"))
    }
    val host = activeHostRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: context
    val needsNewTask = host !is android.app.Activity
    val deleteIntent = buildUninstallIntent(packageName, addNewTaskFlag = needsNewTask)
    val deleteResult = runCatching {
      host.startActivity(deleteIntent)
      true
    }
    if (deleteResult.isSuccess) return deleteResult

    val detailsIntent = buildAppDetailsIntent(packageName, addNewTaskFlag = needsNewTask)
    return runCatching {
      host.startActivity(detailsIntent)
      false
    }
  }

  internal data class SigningDigestSet(
    val current: Set<String>,
    val history: Set<String> = emptySet(),
  ) {
    val all: Set<String> get() = current + history
  }

  internal fun areSigningDigestSetsCompatible(
    installed: SigningDigestSet,
    archive: SigningDigestSet,
  ): Boolean {
    if (installed.current.isEmpty() || archive.current.isEmpty()) return true
    if (installed.current == archive.current) return true
    if (installed.current.size == archive.current.size && installed.current.intersect(archive.current).isNotEmpty()) {
      return true
    }
    // APK Signature Scheme v3 key rotation: installed key must appear in new APK's certificate history
    if (installed.current.size == 1 && archive.history.containsAll(installed.current)) {
      return true
    }
    return false
  }

  private fun signaturesToDigests(sigs: Array<out android.content.pm.Signature>?): Set<String> {
    if (sigs.isNullOrEmpty()) return emptySet()
    return sigs.mapNotNull { sig ->
      runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
      }.getOrNull()
    }.toSet()
  }

  private fun extractSigningDigestSet(info: PackageInfo?): SigningDigestSet {
    if (info == null) return SigningDigestSet(emptySet())
    val current = linkedSetOf<String>()
    val history = linkedSetOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val signingInfo = info.signingInfo
      if (signingInfo != null) {
        current.addAll(signaturesToDigests(signingInfo.apkContentsSigners))
        if (!signingInfo.hasMultipleSigners()) {
          history.addAll(signaturesToDigests(signingInfo.signingCertificateHistory))
        }
      }
    }
    if (current.isEmpty()) {
      @Suppress("DEPRECATION")
      current.addAll(signaturesToDigests(info.signatures))
    }
    if (history.isEmpty() && current.isNotEmpty()) {
      history.addAll(current)
    }
    return SigningDigestSet(current = current, history = history)
  }

  private fun loadSigningDigestsForArchive(pm: PackageManager, apkFile: File): SigningDigestSet {
    val flags =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES.toLong()
      } else {
        @Suppress("DEPRECATION")
        PackageManager.GET_SIGNATURES.toLong()
      }
    val archiveInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageArchiveInfo(apkFile.absolutePath, flags.toInt())
        }
      }.getOrNull()
    val primary = extractSigningDigestSet(archiveInfo)
    if (primary.current.isNotEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return primary
    }
    @Suppress("DEPRECATION")
    val legacyInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageArchiveInfo(
            apkFile.absolutePath,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNATURES.toLong()),
          )
        } else {
          pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
        }
      }.getOrNull()
    return extractSigningDigestSet(legacyInfo)
  }

  private fun loadSigningDigestsForInstalled(pm: PackageManager, pkgName: String): SigningDigestSet {
    val flags =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES.toLong()
      } else {
        @Suppress("DEPRECATION")
        PackageManager.GET_SIGNATURES.toLong()
      }
    val info =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(flags))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(pkgName, flags.toInt())
        }
      }.getOrNull()
    val primary = extractSigningDigestSet(info)
    if (primary.current.isNotEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return primary
    }
    @Suppress("DEPRECATION")
    val legacyInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(
            pkgName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNATURES.toLong()),
          )
        } else {
          pm.getPackageInfo(pkgName, PackageManager.GET_SIGNATURES)
        }
      }.getOrNull()
    return extractSigningDigestSet(legacyInfo)
  }

  fun checkInstallCompatibility(context: Context, apkFile: File): InstallCompatibility {
    if (!apkFile.exists() || !apkFile.isFile) return InstallCompatibility.Compatible
    val pm = context.packageManager

    val archiveInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }
      }.getOrNull() ?: return InstallCompatibility.Compatible

    val pkgName = archiveInfo.packageName?.takeIf { it.isNotBlank() } ?: return InstallCompatibility.Compatible
    val installedInfo =
      runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(0))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(pkgName, 0)
        }
      }.getOrNull() ?: return InstallCompatibility.Compatible

    val installedSigs = loadSigningDigestsForInstalled(pm, pkgName)
    val archiveSigs = loadSigningDigestsForArchive(pm, apkFile)
    if (!areSigningDigestSetsCompatible(installedSigs, archiveSigs)) {
      val installedPrefix = shortCertFingerprint(installedSigs.current.firstOrNull())
      val apkPrefix = shortCertFingerprint(archiveSigs.current.firstOrNull())
      val fpDetail =
        if (installedPrefix.isNotBlank() && apkPrefix.isNotBlank()) {
          " (installed $installedPrefix vs APK $apkPrefix)"
        } else {
          ""
        }
      return InstallCompatibility.SignatureMismatch(
        packageName = pkgName,
        installedCertPrefix = installedPrefix,
        apkCertPrefix = apkPrefix,
        message =
          "Signing key mismatch for $pkgName$fpDetail. Uninstall the old app once to switch keys so future updates overwrite in place.",
      )
    }

    val installedCode =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installedInfo.longVersionCode
      else {
        @Suppress("DEPRECATION")
        installedInfo.versionCode.toLong()
      }
    val archiveCode =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archiveInfo.longVersionCode
      else {
        @Suppress("DEPRECATION")
        archiveInfo.versionCode.toLong()
      }
    if (installedCode > 0L && archiveCode > 0L && archiveCode < installedCode) {
      return InstallCompatibility.VersionDowngrade(
        packageName = pkgName,
        installedVersionCode = installedCode,
        apkVersionCode = archiveCode,
        message =
          "Cannot overwrite $pkgName (installed v$installedCode is newer than APK v$archiveCode).",
      )
    }

    return InstallCompatibility.Compatible
  }

  fun inspectInstallConfirmation(
    context: Context,
    apkFile: File,
    displayLabel: String = "",
  ): InstallConfirmationInfo {
    val pm = context.packageManager
    val parsed = inspectApkPackage(context, apkFile)
    val pkgName = parsed?.packageName.orEmpty()
    val installed = if (pkgName.isNotBlank()) getInstalledAppInfo(context, pkgName) else null
    val archiveSigs = loadSigningDigestsForArchive(pm, apkFile)
    val installedSigs =
      if (installed != null && pkgName.isNotBlank()) loadSigningDigestsForInstalled(pm, pkgName)
      else SigningDigestSet(emptySet())
    val sigMatch =
      installed == null || areSigningDigestSetsCompatible(installedSigs, archiveSigs)
    val resolvedLabel =
      displayLabel.trim().ifBlank {
        apkFile.nameWithoutExtension.ifBlank { pkgName.ifBlank { apkFile.name } }
      }
    val apkShaPrefix = shortCertFingerprint(computeFileSha256(apkFile))
    val installedShaPrefix = shortCertFingerprint(installed?.apkSha256)
    return InstallConfirmationInfo(
      apkFile = apkFile,
      displayLabel = resolvedLabel,
      packageName = pkgName,
      newVersionName = parsed?.versionName.orEmpty(),
      newVersionCode = parsed?.versionCode ?: 0L,
      installedVersionName = installed?.versionName.orEmpty(),
      installedVersionCode = installed?.versionCode ?: 0L,
      isUpdate = installed != null,
      fileSizeBytes = apkFile.length().coerceAtLeast(0L),
      apkCertPrefix = shortCertFingerprint(archiveSigs.current.firstOrNull()),
      installedCertPrefix = shortCertFingerprint(installedSigs.current.firstOrNull()),
      signaturesMatch = sigMatch,
      apkSha256Prefix = apkShaPrefix,
      installedSha256Prefix = installedShaPrefix,
      apkBuiltAtMs = apkFile.lastModified().coerceAtLeast(0L),
      installedAtMs = installed?.lastUpdateTime ?: 0L,
    )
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

  /**
   * Returns `"debug"` if the installed package has [android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE],
   * `"release"` if it is installed without that flag, or `""` if not installed.
   */
  fun getInstalledBuildVariant(context: Context, packageName: String?): String {
    if (packageName.isNullOrBlank()) return ""
    return runCatching {
      val pm = context.packageManager
      val info: PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(packageName, 0)
        }
      val appInfo = info.applicationInfo ?: return@runCatching ""
      if ((appInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) "debug" else "release"
    }.getOrDefault("")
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
    val stagedHash = stagedApkSha256?.takeIf { it.isNotBlank() } ?: computeFileSha256(stagedApkFile)
    val installedHash = installed.apkSha256
    if (!stagedHash.isNullOrBlank() && !installedHash.isNullOrBlank()) {
      return stagedHash == installedHash
    }
    // Fallback only when sourceDir SHA-256 is unreadable by the OS AND we have an explicit install record:
    if (recordedInstalledAtMs <= 0L) {
      return false
    }
    if (requiredVersionCode != null && requiredVersionCode > 0L && installed.versionCode != requiredVersionCode) {
      return false
    }
    if (!requiredVersionName.isNullOrBlank() && installed.versionName != requiredVersionName) {
      return false
    }
    return installed.lastUpdateTime >= recordedInstalledAtMs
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

  /**
   * Returns true when an exported APK predates the currently installed copy of the same package:
   * - strictly older versionCode than what is installed, OR
   * - same (or missing) versionCode with an export timestamp earlier than the installed app's lastUpdateTime.
   * Returns false when the package is not installed or when the export is strictly newer.
   */
  fun doesExportPredateInstall(
    installed: InstalledAppInfo?,
    apkVersionCode: Long,
    exportTimestampMs: Long,
  ): Boolean {
    if (installed == null) return false
    if (apkVersionCode > 0L && installed.versionCode > 0L) {
      if (apkVersionCode < installed.versionCode) return true
      if (apkVersionCode > installed.versionCode) return false
    }
    if (exportTimestampMs > 0L && installed.lastUpdateTime > 0L) {
      return exportTimestampMs < installed.lastUpdateTime
    }
    return false
  }

  fun doesExportApkPredateInstall(
    context: Context,
    apkFile: File,
    exportTimestampMs: Long = apkFile.lastModified(),
  ): Boolean {
    if (!apkFile.exists() || !apkFile.isFile) return false
    val pkgInfo = inspectApkPackage(context, apkFile) ?: return false
    val installed = getInstalledAppInfo(context, pkgInfo.packageName) ?: return false
    return doesExportPredateInstall(
      installed = installed,
      apkVersionCode = pkgInfo.versionCode,
      exportTimestampMs = exportTimestampMs,
    )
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

  private fun installViaPackageInstallerSession(
    context: Context,
    apkFile: File,
    repoLabel: String = "",
  ): InstallLaunchResult {
    val appCtx = context.applicationContext
    val parsed = inspectApkPackage(appCtx, apkFile)
    val installer = appCtx.packageManager.packageInstaller
    abandonStaleSessionsForPackage(installer, parsed?.packageName)
    val params =
      PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setSize(apkFile.length())
        if (parsed != null && parsed.packageName.isNotBlank()) {
          setAppPackageName(parsed.packageName)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          setInstallReason(PackageManager.INSTALL_REASON_USER)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
          setInstallScenario(PackageManager.INSTALL_SCENARIO_FAST)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
        }
      }

    var sessionId = -1
    var session: PackageInstaller.Session? = null
    return try {
      sessionId = installer.createSession(params)
      session = installer.openSession(sessionId)
      FileInputStream(apkFile).use { input ->
        session.openWrite("base.apk", 0, apkFile.length()).use { output ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
          }
          session.fsync(output)
        }
      }

      val callbackIntent =
        Intent(appCtx, ApkInstallResultReceiver::class.java).apply {
          action = ApkInstallResultReceiver.ACTION_INSTALL_RESULT
          data = Uri.parse("archivewatcher://install/$sessionId")
          putExtra(ApkInstallResultReceiver.EXTRA_APK_PATH, apkFile.absolutePath)
          putExtra(ApkInstallResultReceiver.EXTRA_SESSION_ID, sessionId)
          if (parsed != null && parsed.packageName.isNotBlank()) {
            putExtra(ApkInstallResultReceiver.EXTRA_TARGET_PACKAGE, parsed.packageName)
          }
          putExtra(
            ApkInstallResultReceiver.EXTRA_REPO_LABEL,
            repoLabel.ifBlank { parsed?.packageName ?: apkFile.name },
          )
        }
      val piFlags =
        PendingIntent.FLAG_UPDATE_CURRENT or
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
      val pendingIntent =
        PendingIntent.getBroadcast(
          appCtx,
          requestCodeCounter.incrementAndGet(),
          callbackIntent,
          piFlags,
        )
      lastSessionApkPath = apkFile.absolutePath
      lastSessionCommittedAtMs = System.currentTimeMillis()
      session.commit(pendingIntent.intentSender)
      session.close()
      session = null
      InstallLaunchResult.Launched
    } catch (err: Throwable) {
      lastSessionApkPath = ""
      lastSessionCommittedAtMs = 0L
      runCatching { session?.abandon() }
      runCatching { session?.close() }
      if (sessionId >= 0) {
        runCatching { installer.abandonSession(sessionId) }
      }
      InstallLaunchResult.Error(err.message ?: "PackageInstaller session failed")
    }
  }

  fun launchPackageInstaller(
    context: Context,
    apkFile: File,
    repoLabel: String = "",
    forceViewIntent: Boolean = false,
    allowViewFallback: Boolean = true,
  ): InstallLaunchResult {
    if (!apkFile.exists() || !apkFile.isFile) {
      return InstallLaunchResult.Error("APK file not found: ${apkFile.name}")
    }
    if (!canInstallPackages(context)) {
      return InstallLaunchResult.PermissionRequired
    }

    when (val compat = checkInstallCompatibility(context, apkFile)) {
      is InstallCompatibility.SignatureMismatch -> {
        abandonStaleSessionsForPackage(context.applicationContext.packageManager.packageInstaller, compat.packageName)
        lastSessionApkPath = ""
        lastSessionCommittedAtMs = 0L
        return InstallLaunchResult.SignatureMismatch(
          packageName = compat.packageName,
          apkFile = apkFile,
          repoLabel = repoLabel.ifBlank { compat.packageName },
          installedCertPrefix = compat.installedCertPrefix,
          apkCertPrefix = compat.apkCertPrefix,
          message = compat.message,
        )
      }
      is InstallCompatibility.VersionDowngrade -> return InstallLaunchResult.Error(compat.message)
      InstallCompatibility.Compatible -> Unit
    }

    val canUseViewFallback = allowViewFallback && hasActiveHost()
    val useViewFallback =
      forceViewIntent || (canUseViewFallback && shouldFallbackToViewIntent(apkFile.absolutePath))
    if (useViewFallback) {
      val parsed = inspectApkPackage(context.applicationContext, apkFile)
      abandonStaleSessionsForPackage(context.applicationContext.packageManager.packageInstaller, parsed?.packageName)
      lastSessionApkPath = ""
      lastSessionCommittedAtMs = 0L
      val host = activeHostRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: context
      return runCatching {
        host.startActivity(buildInstallerViewIntent(host, apkFile, addNewTaskFlag = host !is android.app.Activity))
        val cb = activeHostOnDispatched
        activeHostOnDispatched = null
        if (cb != null) {
          android.os.Handler(android.os.Looper.getMainLooper()).post { cb() }
        }
        InstallLaunchResult.Launched
      }.getOrElse { err ->
        InstallLaunchResult.Error(err.message ?: "Failed to launch Android Package Installer")
      }
    }

    val sessionResult = installViaPackageInstallerSession(context, apkFile, repoLabel)
    if (sessionResult is InstallLaunchResult.Launched) {
      return sessionResult
    }

    if (!allowViewFallback || !hasActiveHost()) {
      return sessionResult
    }

    // Fallback to ACTION_VIEW only when an active Activity host can present it
    val host = activeHostRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return sessionResult
    return runCatching {
      host.startActivity(buildInstallerViewIntent(host, apkFile, addNewTaskFlag = false))
      val cb = activeHostOnDispatched
      activeHostOnDispatched = null
      if (cb != null) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { cb() }
      }
      InstallLaunchResult.Launched
    }.getOrElse { err ->
      InstallLaunchResult.Error(err.message ?: "Failed to launch Android Package Installer")
    }
  }

  private const val SEEN_CERTS_PREFS = "seen_apk_cert_prefixes_prefs"

  /**
   * Records [apkCertPrefix] for [packageName] and returns the previously seen different prefix if
   * consecutive APK builds for the same package arrived with different signing certificates
   * (strong signal that CI is generating an ephemeral keystore per run).
   */
  fun recordAndDetectChangingApkCert(
    context: Context,
    packageName: String,
    apkCertPrefix: String,
  ): String {
    val pkg = packageName.trim().lowercase(Locale.US)
    val cert = apkCertPrefix.trim().uppercase(Locale.US)
    if (pkg.isBlank() || cert.isBlank()) return ""
    val prefs = context.applicationContext.getSharedPreferences(SEEN_CERTS_PREFS, Context.MODE_PRIVATE)
    val key = "cert_$pkg"
    val previous = prefs.getString(key, "").orEmpty().trim().uppercase(Locale.US)
    prefs.edit().putString(key, cert).commit()
    return if (previous.isNotBlank() && previous != cert) previous else ""
  }
}
