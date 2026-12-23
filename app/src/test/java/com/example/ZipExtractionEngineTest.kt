package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.ApkPackageInstaller
import com.example.engine.ZipExtractionEngine
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetSyncEngine
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ZipExtractionEngineTest {

  @Test
  fun `extracts only apk flat into apks dir and keeps used zip in temp folder`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)
    engine.clearUsedZips()
    engine.getCentralOutputDir().listFiles()?.forEach { it.deleteRecursively() }

    val tempApk = File(context.cacheDir, "sample.apk")
    ZipOutputStream(FileOutputStream(tempApk)).use { apkZip ->
      apkZip.putNextEntry(ZipEntry("AndroidManifest.xml"))
      apkZip.write("manifest-bytes".toByteArray())
      apkZip.closeEntry()
      apkZip.putNextEntry(ZipEntry("classes.dex"))
      apkZip.write("dex-bytes".toByteArray())
      apkZip.closeEntry()
      apkZip.putNextEntry(ZipEntry("lib/arm64-v8a/libcore.so"))
      apkZip.write("so-bytes".toByteArray())
      apkZip.closeEntry()
    }

    val bundleZip = File(context.cacheDir, "release_bundle.zip")
    ZipOutputStream(FileOutputStream(bundleZip)).use { zos ->
      zos.putNextEntry(ZipEntry("builds/nested/sample.apk"))
      zos.write(tempApk.readBytes())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("README.txt"))
      zos.write("hello".toByteArray())
      zos.closeEntry()
    }

    val result =
      engine.extractArchive(
        sourceUri = Uri.fromFile(bundleZip),
        zipFileName = bundleZip.name,
        maxExtractSizeMb = 50,
        safOutputTreeUri = null,
      )

    // Only the .apk is extracted, directly into apks/ with no nested folders and no README.txt
    assertEquals(1, result.extractedFileCount)
    assertEquals(1, result.apkArtifacts.size)
    assertEquals(1, result.extractedApkPaths.size)
    assertTrue(result.sha256.length == 64)

    val apksDir = engine.getCentralOutputDir()
    val extractedApkFile = File(result.extractedApkPaths.first())
    assertEquals(apksDir.canonicalPath, extractedApkFile.parentFile?.canonicalPath)
    assertEquals("sample.apk", extractedApkFile.name)
    assertFalse(File(apksDir, "README.txt").exists())
    assertTrue(apksDir.listFiles()?.none { it.isDirectory } == true)

    val apk = result.apkArtifacts.first()
    assertEquals("sample.apk", apk.fileName)
    assertTrue(apk.hasManifest)
    assertTrue(apk.hasDex)
    assertEquals(listOf("arm64-v8a"), apk.abis)

    // Source .zip is stored in the accessible used_zips temp folder
    val usedZipPath = result.usedZipPath
    assertTrue(usedZipPath != null && File(usedZipPath).exists())
    assertEquals(engine.getUsedZipsDir().canonicalPath, File(usedZipPath!!).parentFile?.canonicalPath)

    // Listing & deleting extracted APKs and clearing used .zips
    val listedApks = engine.listExtractedApks()
    assertTrue(listedApks.any { it.filePath == extractedApkFile.absolutePath })
    assertTrue(engine.deleteExtractedApk(extractedApkFile.absolutePath))
    assertTrue(engine.listExtractedApks().none { it.filePath == extractedApkFile.absolutePath })

    val listedZips = engine.listUsedZips()
    assertEquals(1, listedZips.size)
    assertEquals("release_bundle.zip", listedZips.first().fileName)

    val cleared = engine.clearUsedZips()
    assertEquals(1, cleared)
    assertTrue(engine.listUsedZips().isEmpty())
  }

  @Test(expected = SecurityException::class)
  fun `blocks zip slip path traversal entries`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)

    val evilZip = File(context.cacheDir, "evil.zip")
    ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
      zos.putNextEntry(ZipEntry("../escape.apk"))
      zos.write("blocked".toByteArray())
      zos.closeEntry()
    }

    engine.extractArchive(
      sourceUri = Uri.fromFile(evilZip),
      zipFileName = evilZip.name,
      maxExtractSizeMb = 50,
      safOutputTreeUri = null,
    )
  }

  @Test
  fun `widgetSyncEngine filters only apk artifacts parses slugs calculates progress and sorts`() {
    assertTrue(WidgetSyncEngine.isApkArtifactName("app-debug-apk"))
    assertTrue(WidgetSyncEngine.isApkArtifactName("Release APK"))
    assertTrue(WidgetSyncEngine.isApkArtifactName("my-app.apk"))
    assertTrue(WidgetSyncEngine.isLikelyApkArtifact("custom-launcher", "myorg/custom-launcher"))
    assertTrue(WidgetSyncEngine.isLikelyApkArtifact("app-release"))
    assertTrue(WidgetSyncEngine.scoreArtifact("custom-launcher", "myorg/custom-launcher") > 0)
    assertFalse(WidgetSyncEngine.isApkArtifactName("build-logs"))
    assertFalse(WidgetSyncEngine.isApkArtifactName("lint-report"))
    assertFalse(WidgetSyncEngine.isApkArtifactName("mapping-txt"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("unit-test-results"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("windows-executables", "sfw5/rodeo"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("ArchiveWatcher-Desktop.exe", "sfw5/rodeo"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("rodeo-win64-release", "sfw5/rodeo"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("app-windows-desktop"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("app-macos-release"))
    assertFalse(WidgetSyncEngine.isLikelyApkArtifact("app-linux-x64"))

    assertEquals(
      "sfw5/Rodeo",
      WidgetSyncEngine.extractRepoSlug("https://github.com/sfw5/Rodeo.git"),
    )
    assertEquals(
      "owner/app",
      WidgetSyncEngine.extractRepoSlug("owner/app"),
    )
    assertEquals("ghp_123", WidgetSyncEngine.normalizeToken("Bearer \"ghp_123\""))

    val jobsJson =
      """
      {
        "jobs": [
          {
            "steps": [
              { "name": "Checkout", "status": "completed" },
              { "name": "Setup JDK", "status": "completed" },
              { "name": "Build APK", "status": "in_progress" },
              { "name": "Upload", "status": "queued" }
            ]
          }
        ]
      }
      """.trimIndent()
    val (pct, detail) = WidgetSyncEngine.computeProgressFromJobsJson(jobsJson, "in_progress")
    assertEquals(50, pct)
    assertTrue(detail.contains("2/4"))
    assertTrue(detail.contains("Build APK"))

    val sorted =
      WidgetSyncEngine.sortReposForProductivity(
        listOf(
          RepoWidgetItem(repoSlug = "a/idle", stage = WidgetRepoStage.IDLE),
          RepoWidgetItem(repoSlug = "b/ready", stage = WidgetRepoStage.READY),
          RepoWidgetItem(repoSlug = "c/failed", stage = WidgetRepoStage.FAILED),
          RepoWidgetItem(repoSlug = "d/staged", stage = WidgetRepoStage.STAGED),
          RepoWidgetItem(repoSlug = "e/dl", stage = WidgetRepoStage.DOWNLOADING),
        ),
      )
    assertEquals(listOf("e/dl", "d/staged", "b/ready", "c/failed", "a/idle"), sorted.map { it.repoSlug })
  }

  @Test
  fun `apkPackageInstaller selects matching device ABI apk`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dir = File(context.cacheDir, "abi_test_${System.currentTimeMillis()}").apply { mkdirs() }
    val v7 = File(dir, "app-armeabi-v7a-debug.apk").apply { writeText("v7") }
    val v8 = File(dir, "app-arm64-v8a-debug.apk").apply { writeText("v8") }
    val x64 = File(dir, "app-x86_64-debug.apk").apply { writeText("x64") }

    val picked =
      ApkPackageInstaller.pickBestApk(
        folderPath = dir.absolutePath,
        supportedAbis = arrayOf("arm64-v8a", "armeabi-v7a"),
      )
    assertEquals("app-arm64-v8a-debug.apk", picked?.name)

    val pickedFromList =
      ApkPackageInstaller.pickBestApkFromFiles(
        apks = listOf(v7, x64, v8),
        supportedAbis = arrayOf("arm64-v8a", "armeabi-v7a"),
      )
    assertEquals("app-arm64-v8a-debug.apk", pickedFromList?.name)
    dir.deleteRecursively()
  }

  @Test
  fun `isPackageInstalledAndUpdated returns false when app not installed`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val result = ApkPackageInstaller.isPackageInstalledAndUpdated(
      context = context,
      packageName = "com.nonexistent.app.pkg",
      requiredVersionCode = 1L,
    )
    assertFalse(result)

    val itemReady = RepoWidgetItem(
      repoSlug = "owner/custom-launcher",
      runNumber = 42,
      stage = WidgetRepoStage.READY,
      badgeText = "NEW",
      detailText = "NEW · #42 custom-launcher (15 MB)",
    )
    assertEquals("NEW", itemReady.badgeText)
    assertTrue(itemReady.detailText.startsWith("NEW"))
  }

  @Test
  fun `reconcileWithDevicePackages marks staged non-installed APK as NEW and tracks artifactId`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val stagedApk = File(context.cacheDir, "custom_launcher_r99.apk").apply { writeText("apk-bytes-99") }
    val sha = ApkPackageInstaller.computeFileSha256(stagedApk).orEmpty()
    assertTrue(sha.length == 64)

    // Same versionCode/versionName as host app, but different package/hash -> NOT installed
    assertFalse(
      ApkPackageInstaller.isStagedApkCurrentlyInstalled(
        context = context,
        packageName = context.packageName,
        requiredVersionCode = 1L,
        requiredVersionName = "1.0",
        stagedApkSha256 = sha,
        stagedApkFile = stagedApk,
      ),
    )

    // Tracking includes artifactId so workflow re-runs are detected as new
    WidgetSyncEngine.markRunDownloaded(context, "owner/custom-launcher", runId = 1001L, artifactId = 2001L)
    assertTrue(WidgetSyncEngine.hasRunBeenDownloaded(context, "owner/custom-launcher", runId = 1001L, artifactId = 2001L))
    assertFalse(WidgetSyncEngine.hasRunBeenDownloaded(context, "owner/custom-launcher", runId = 1001L, artifactId = 2002L))

    // Even if item was marked INSTALLED, reconciling against missing package flips it back to STAGED + NEW
    WidgetSyncEngine.saveTrackedRepos(context, listOf("owner/custom-launcher"))
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "owner/custom-launcher",
              runId = 1001L,
              runNumber = 99,
              artifactId = 2002L,
              stage = WidgetRepoStage.INSTALLED,
              progressPercent = 100,
              badgeText = "INSTALLED",
              stagedApkPath = stagedApk.absolutePath,
              apkPackageName = "com.custom.launcher.test",
              apkVersionName = "1.0",
              apkVersionCode = 1L,
              apkSha256 = sha,
            ),
          ),
      ),
    )

    val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(context)
    val item = reconciled.repos.first()
    assertEquals(WidgetRepoStage.STAGED, item.stage)
    assertEquals("NEW", item.badgeText)
    assertTrue(item.detailText.startsWith("NEW"))
    assertFalse(item.detailText.contains("v1.0"))
    stagedApk.delete()
  }

  @Test
  fun `isStagedApkCurrentlyInstalled compares SHA256 bytes before versionCode and versionName`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testPkg = "com.example.sha.compare"
    val installedApk = File(context.cacheDir, "installed_base.apk").apply { writeText("old-ci-build-bytes") }
    val newBuildApk = File(context.cacheDir, "new_ci_build.apk").apply { writeText("new-ci-build-bytes") }
    val sameBuildApk = File(context.cacheDir, "same_ci_build.apk").apply { writeText("old-ci-build-bytes") }

    val appInfo =
      android.content.pm.ApplicationInfo().apply {
        packageName = testPkg
        sourceDir = installedApk.absolutePath
      }
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = testPkg
        versionName = "1.0"
        @Suppress("DEPRECATION")
        versionCode = 1
        longVersionCode = 1L
        applicationInfo = appInfo
      }
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
    shadowPm.installPackage(pkgInfo)

    val newSha = ApkPackageInstaller.computeFileSha256(newBuildApk).orEmpty()
    val sameSha = ApkPackageInstaller.computeFileSha256(sameBuildApk).orEmpty()

    // Identical versionCode=1 and versionName="1.0", but different bytes -> NOT installed (must trigger install)
    assertFalse(
      ApkPackageInstaller.isStagedApkCurrentlyInstalled(
        context = context,
        packageName = testPkg,
        requiredVersionCode = 1L,
        requiredVersionName = "1.0",
        stagedApkSha256 = newSha,
        stagedApkFile = newBuildApk,
      ),
    )

    // Identical bytes -> IS installed
    assertTrue(
      ApkPackageInstaller.isStagedApkCurrentlyInstalled(
        context = context,
        packageName = testPkg,
        requiredVersionCode = 1L,
        requiredVersionName = "1.0",
        stagedApkSha256 = sameSha,
        stagedApkFile = sameBuildApk,
      ),
    )

    installedApk.delete()
    newBuildApk.delete()
    sameBuildApk.delete()
  }

  @Test
  fun `sharedRepoSync parses formats and sanitizes repos conf paths`() {
    val raw =
      """
      # Shared config
      owner/alpha
      owner/alpha|com.example.alpha
      https://github.com/myorg/beta.git # comment
        
      """.trimIndent()
    val parsed = com.example.widget.SharedRepoSync.parseReposConf(raw)
    assertEquals(listOf("owner/alpha", "myorg/beta"), parsed)

    val formatted = com.example.widget.SharedRepoSync.formatReposConf(parsed)
    assertTrue(formatted.contains("owner/alpha"))
    assertTrue(formatted.contains("myorg/beta"))
    assertEquals(parsed, com.example.widget.SharedRepoSync.parseReposConf(formatted))

    assertEquals("config/repos.conf", com.example.widget.SharedRepoSync.sanitizePath("/../config\\repos.conf"))
    assertEquals("repos.conf", com.example.widget.SharedRepoSync.sanitizePath("   "))
  }

  @Test
  fun `workflow classification separates Android workflows from Windows and Pages workflows`() {
    assertTrue(WidgetSyncEngine.isAndroidWorkflow("Build Android APK", ".github/workflows/build-apk.yml"))
    assertFalse(WidgetSyncEngine.isNonAndroidWorkflow("Build Android APK", ".github/workflows/build-apk.yml"))

    assertTrue(WidgetSyncEngine.isNonAndroidWorkflow("Build Windows Executables", ".github/workflows/build-windows-exe.yml"))
    assertFalse(WidgetSyncEngine.isAndroidWorkflow("Build Windows Executables", ".github/workflows/build-windows-exe.yml"))

    assertTrue(WidgetSyncEngine.isNonAndroidWorkflow("pages-build-deployment", "dynamic/pages/pages-build-deployment"))
    assertFalse(WidgetSyncEngine.isNonAndroidWorkflow("CI", ".github/workflows/ci.yml"))
    assertFalse(WidgetSyncEngine.isAndroidWorkflow("CI", ".github/workflows/ci.yml"))
  }

  @Test
  fun `reconcileWithDevicePackages preserves BUILDING and FAILED stages even when old package is installed`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testPkg = "com.example.preserve.stage"
    val installedApk = File(context.cacheDir, "installed_preserve.apk").apply { writeText("installed-bytes") }
    val installedSha = ApkPackageInstaller.computeFileSha256(installedApk).orEmpty()

    val appInfo =
      android.content.pm.ApplicationInfo().apply {
        packageName = testPkg
        sourceDir = installedApk.absolutePath
      }
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = testPkg
        versionName = "1.0"
        @Suppress("DEPRECATION")
        versionCode = 1
        longVersionCode = 1L
        applicationInfo = appInfo
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

    WidgetSyncEngine.saveTrackedRepos(context, listOf("owner/building-app", "owner/failed-app"))
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "owner/building-app",
              runId = 5001L,
              runNumber = 42,
              stage = WidgetRepoStage.BUILDING,
              progressPercent = 40,
              badgeText = "40%",
              detailText = "main · Building APK",
              stagedApkPath = installedApk.absolutePath,
              apkPackageName = testPkg,
              apkSha256 = installedSha,
            ),
            RepoWidgetItem(
              repoSlug = "owner/failed-app",
              runId = 5002L,
              runNumber = 43,
              stage = WidgetRepoStage.FAILED,
              progressPercent = 100,
              badgeText = "FAIL",
              detailText = "main · failure",
              stagedApkPath = installedApk.absolutePath,
              apkPackageName = testPkg,
              apkSha256 = installedSha,
            ),
          ),
      ),
    )

    val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(context)
    val buildingItem = reconciled.repos.first { it.repoSlug == "owner/building-app" }
    val failedItem = reconciled.repos.first { it.repoSlug == "owner/failed-app" }

    assertEquals(WidgetRepoStage.BUILDING, buildingItem.stage)
    assertEquals("40%", buildingItem.badgeText)
    assertEquals(WidgetRepoStage.FAILED, failedItem.stage)
    assertEquals("FAIL", failedItem.badgeText)
    installedApk.delete()
  }

  @Test
  fun `token persists synchronously and recovers from private mirror if prefs key is cleared`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    WidgetSyncEngine.saveToken(context, "ghp_persist_test_123456")
    assertEquals("ghp_persist_test_123456", WidgetSyncEngine.loadConfig(context).githubToken)

    // Simulate interrupted prefs write leaving KEY_TOKEN blank while app filesDir remains intact
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE)
      .edit()
      .remove("github_token")
      .commit()

    val recovered = WidgetSyncEngine.loadConfig(context).githubToken
    assertEquals("ghp_persist_test_123456", recovered)

    // Explicit clear removes both SharedPreferences and private mirror
    WidgetSyncEngine.saveToken(context, "")
    assertEquals("", WidgetSyncEngine.loadConfig(context).githubToken)
  }
}
