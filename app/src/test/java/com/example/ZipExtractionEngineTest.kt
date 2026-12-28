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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

  @Test
  fun `apk version comparison uses sha256 versionCode and timestamps across github and local exports`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testPkg = "com.example.runcompare.app"
    val installedApk = File(context.cacheDir, "installed_v54.apk").apply { writeText("apk-run-54-bytes") }
    val installedSha = ApkPackageInstaller.computeFileSha256(installedApk).orEmpty()
    val otherSha = "b".repeat(64)

    val appInfo =
      android.content.pm.ApplicationInfo().apply {
        packageName = testPkg
        sourceDir = installedApk.absolutePath
      }
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = testPkg
        versionName = "1.0.54"
        @Suppress("DEPRECATION")
        versionCode = 54
        longVersionCode = 54L
        lastUpdateTime = 1_735_005_000_000L
        applicationInfo = appInfo
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

    // Resolves real Android versionCode, versionName, and live SHA-256 without guessing runNumber from versionCode
    val statusFromDevice = WidgetSyncEngine.resolveDeviceInstalledRun(context, "owner/demo", testPkg)
    assertTrue(statusFromDevice.isInstalled)
    assertEquals(54L, statusFromDevice.versionCode)
    assertEquals("1.0.54", statusFromDevice.versionName)
    assertEquals(installedSha, statusFromDevice.apkSha256)
    assertEquals(0, statusFromDevice.installedRunNumber)

    // Resolves recorded GitHub runNumber ONLY when live device SHA-256 matches recorded SHA-256
    val legacyPkg = "com.example.runcompare.legacy"
    val legacyPkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = legacyPkg
        versionName = "1.0"
        @Suppress("DEPRECATION")
        versionCode = 1
        longVersionCode = 1L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = legacyPkg
            sourceDir = installedApk.absolutePath
          }
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(legacyPkgInfo)
    WidgetSyncEngine.recordInstalledRun(context, "owner/legacy", 48, legacyPkg, installedSha)
    val statusFromSha = WidgetSyncEngine.resolveDeviceInstalledRun(context, "owner/legacy", legacyPkg)
    assertTrue(statusFromSha.isInstalled)
    assertEquals(48, statusFromSha.installedRunNumber)
    assertEquals(installedSha, statusFromSha.apkSha256)

    // 1. Newer staged APK versionCode -> Update (+2)
    val behind =
      requireNotNull(
        WidgetSyncEngine.formatApkVersionComparison(
          RepoWidgetItem(
            repoSlug = "owner/demo",
            runNumber = 56,
            stage = WidgetRepoStage.STAGED,
            stagedApkPath = "/tmp/demo_v56.apk",
            apkVersionName = "1.0.56",
            apkVersionCode = 56L,
            apkSha256 = otherSha,
            installedVersionName = "1.0.54",
            installedVersionCode = 54L,
            installedApkSha256 = installedSha,
            isInstalledOnDevice = true,
          ),
        ),
      )
    assertEquals("Installed v1.0.54 (54) → APK v1.0.56 (56)", behind.label)
    assertEquals("Update (+2)", behind.deltaText)
    assertTrue(behind.isBehind)
    assertFalse(behind.isUpToDate)

    // 2. Same versionCode (e.g. local export vs GitHub) with DIFFERENT SHA-256 -> Diff build (never falsely Up to date)
    val sameCodeDiffSha =
      requireNotNull(
        WidgetSyncEngine.formatApkVersionComparison(
          RepoWidgetItem(
            repoSlug = "owner/demo",
            runNumber = 54,
            stage = WidgetRepoStage.STAGED,
            stagedApkPath = "/tmp/demo_v54_ci.apk",
            apkVersionName = "1.0.54",
            apkVersionCode = 54L,
            apkSha256 = otherSha,
            installedVersionName = "1.0.54",
            installedVersionCode = 54L,
            installedApkSha256 = installedSha,
            isInstalledOnDevice = true,
          ),
        ),
      )
    assertEquals("Diff build", sameCodeDiffSha.deltaText)
    assertTrue(sameCodeDiffSha.label.contains("≠"))
    assertTrue(sameCodeDiffSha.isBehind)
    assertFalse(sameCodeDiffSha.isUpToDate)

    // 3. Exact SHA-256 match -> Up to date
    val upToDate =
      requireNotNull(
        WidgetSyncEngine.formatApkVersionComparison(
          RepoWidgetItem(
            repoSlug = "owner/demo",
            runNumber = 56,
            stage = WidgetRepoStage.INSTALLED,
            apkVersionName = "1.0.56",
            apkVersionCode = 56L,
            apkSha256 = installedSha,
            installedVersionName = "1.0.56",
            installedVersionCode = 56L,
            installedApkSha256 = installedSha,
            isInstalledOnDevice = true,
          ),
        ),
      )
    assertTrue(upToDate.label.startsWith("Installed v1.0.56 (56) · SHA "))
    assertEquals("Up to date", upToDate.deltaText)
    assertTrue(upToDate.isUpToDate)

    // 4. Local export installed AFTER older GitHub CI build -> Installed newer (cross-method safe)
    val localNewerThanCi =
      requireNotNull(
        WidgetSyncEngine.formatApkVersionComparison(
          RepoWidgetItem(
            repoSlug = "owner/demo",
            runNumber = 20,
            stage = WidgetRepoStage.READY,
            installedVersionName = "1.0.54",
            installedVersionCode = 54L,
            installedApkSha256 = installedSha,
            installedAtMs = 1_735_010_000_000L,
            runUpdatedAtMs = 1_735_000_000_000L,
            isInstalledOnDevice = true,
          ),
        ),
      )
    assertEquals("Installed v1.0.54 (54) · Newer than CI", localNewerThanCi.label)
    assertEquals("Installed newer", localNewerThanCi.deltaText)
    assertTrue(localNewerThanCi.isUpToDate)

    // 5. Building state
    val building =
      requireNotNull(
        WidgetSyncEngine.formatApkVersionComparison(
          RepoWidgetItem(
            repoSlug = "owner/demo",
            runNumber = 57,
            stage = WidgetRepoStage.BUILDING,
            installedVersionName = "1.0.56",
            installedVersionCode = 56L,
            isInstalledOnDevice = true,
          ),
        ),
      )
    assertEquals("Installed v1.0.56 (56) → CI build", building.label)
    assertEquals("Building", building.deltaText)

    // 6. Not installed
    val fresh =
      requireNotNull(
        WidgetSyncEngine.formatApkVersionComparison(
          RepoWidgetItem(
            repoSlug = "owner/newapp",
            runNumber = 12,
            stage = WidgetRepoStage.READY,
            isInstalledOnDevice = false,
          ),
        ),
      )
    assertTrue(fresh.label.startsWith("Not installed → "))
    assertEquals("New", fresh.deltaText)

    installedApk.delete()
  }

  @Test
  fun `autoWatch is enabled by default and notifications are muted while app is open`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    // Auto-watch must default to ON and schedule periodic JobScheduler sync once a repo is tracked
    val defaultCfg = WidgetSyncEngine.loadConfig(context)
    assertTrue(defaultCfg.autoWatchEnabled)
    WidgetSyncEngine.saveTrackedRepos(context, listOf("owner/demo"))
    com.example.widget.WidgetPeriodicSyncJobService.ensureScheduled(context)
    val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
    assertTrue(scheduler.allPendingJobs.any { it.id == 7010 })

    // Disabling auto-watch cancels the periodic job; re-enabling schedules it again
    WidgetSyncEngine.saveAutoWatchEnabled(context, false)
    assertFalse(WidgetSyncEngine.loadConfig(context).autoWatchEnabled)
    com.example.widget.WidgetPeriodicSyncJobService.ensureScheduled(context)
    assertTrue(scheduler.allPendingJobs.none { it.id == 7010 })
    WidgetSyncEngine.saveAutoWatchEnabled(context, true)
    assertTrue(WidgetSyncEngine.loadConfig(context).autoWatchEnabled)
    com.example.widget.WidgetPeriodicSyncJobService.ensureScheduled(context)
    assertTrue(scheduler.allPendingJobs.any { it.id == 7010 })

    // Notifications must NOT post while the app is open in the foreground
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()

    val stagedApk = File(context.cacheDir, "notif_test.apk").apply { writeText("apk") }
    val item =
      RepoWidgetItem(
        repoSlug = "owner/demo",
        runNumber = 99,
        stage = WidgetRepoStage.STAGED,
        downloadUrl = "https://api.github.com/repos/owner/demo/actions/artifacts/1/zip",
        stagedApkPath = stagedApk.absolutePath,
      )

    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(true)
    assertTrue(com.example.widget.WidgetNotificationHelper.isAppInForeground())
    com.example.widget.WidgetNotificationHelper.showBuildSuccessfulNotification(context, item)
    com.example.widget.WidgetNotificationHelper.showReadyToInstallNotification(context, item)
    com.example.widget.WidgetNotificationHelper.showInstalledNotification(context, "com.example.demo", "owner/demo")
    assertEquals(0, shadowNotifMgr.allNotifications.size)

    // When app is in the background, Build Complete notifications omit Download & Install action buttons and coalesce cleanly
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    assertFalse(com.example.widget.WidgetNotificationHelper.isAppInForeground())
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    val readyItem = item.copy(stage = WidgetRepoStage.READY, stagedApkPath = "")
    com.example.widget.WidgetNotificationHelper.showBuildSuccessfulNotification(context, readyItem)
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    val buildNotif = shadowNotifMgr.allNotifications.first()
    assertEquals(
      "Build Complete · owner/demo",
      buildNotif.extras.getString(android.app.Notification.EXTRA_TITLE),
    )
    assertTrue(
      "Expected no Download or Install action buttons on build notification",
      buildNotif.actions.orEmpty().none {
        val title = it.title.toString()
        title == "Download" || title == "Install"
      },
    )

    com.example.widget.WidgetNotificationHelper.showReadyToInstallNotification(context, item)
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    val stagedNotif = shadowNotifMgr.allNotifications.first()
    assertEquals(
      "Build Complete · owner/demo",
      stagedNotif.extras.getString(android.app.Notification.EXTRA_TITLE),
    )
    assertTrue(
      "Expected no Download or Install action buttons on staged notification",
      stagedNotif.actions.orEmpty().none {
        val title = it.title.toString()
        title == "Download" || title == "Install"
      },
    )

    com.example.widget.WidgetNotificationHelper.cancelRepoNotification(context, "owner/demo")
    assertEquals(0, shadowNotifMgr.allNotifications.size)

    stagedApk.delete()
  }

  @Test
  fun `token persists and recovers across updates and uninstalls`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    WidgetSyncEngine.saveToken(context, "ghp_testToken12345")
    assertEquals("ghp_testToken12345", WidgetSyncEngine.loadConfig(context).githubToken)

    // Clear internal prefs and mirror to simulate data wipe / uninstall
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    File(context.filesDir, ".gh_token_store").delete()

    // Config load should recover token from external backup with hands-free pipeline defaults enabled
    val recoveredCfg = WidgetSyncEngine.loadConfig(context)
    assertEquals("ghp_testToken12345", recoveredCfg.githubToken)
    assertTrue(recoveredCfg.autoDownloadEnabled)
    assertTrue(recoveredCfg.autoInstallEnabled)
    assertFalse(recoveredCfg.confirmBeforeInstall)
  }

  @Test
  fun `artifact scoring preserves installed debug or release variant and formats cert fingerprints`() {
    // Default prefers release over debug
    assertTrue(
      WidgetSyncEngine.scoreArtifact("release-apk", "owner/demo") >
        WidgetSyncEngine.scoreArtifact("debug-apk", "owner/demo"),
    )
    // When user already installed debug-apk, keep picking debug-apk to avoid signing key mismatch
    assertTrue(
      WidgetSyncEngine.scoreArtifact("debug-apk", "owner/demo", preferredVariant = "debug") >
        WidgetSyncEngine.scoreArtifact("release-apk", "owner/demo", preferredVariant = "debug"),
    )
    // When user already installed release-apk, keep picking release-apk
    assertTrue(
      WidgetSyncEngine.scoreArtifact("release-apk", "owner/demo", preferredVariant = "release") >
        WidgetSyncEngine.scoreArtifact("debug-apk", "owner/demo", preferredVariant = "release"),
    )
    assertEquals("debug", WidgetSyncEngine.extractArtifactVariant("app-debug-apk"))
    assertEquals("release", WidgetSyncEngine.extractArtifactVariant("app-release-apk"))
    assertEquals("", WidgetSyncEngine.extractArtifactVariant("app-universal-apk"))

    assertEquals("86D2E72E", ApkPackageInstaller.shortCertFingerprint("86d2e72e50c0999b"))
    assertEquals("", ApkPackageInstaller.shortCertFingerprint(null))

    val uninstallIntent = ApkPackageInstaller.buildUninstallIntent("com.example.demo")
    assertEquals(android.content.Intent.ACTION_DELETE, uninstallIntent.action)
    assertEquals("package:com.example.demo", uninstallIntent.dataString)
    assertTrue((uninstallIntent.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

    val activityUninstallIntent = ApkPackageInstaller.buildUninstallIntent("com.example.demo", addNewTaskFlag = false)
    assertEquals(0, activityUninstallIntent.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK)

    val detailsIntent = ApkPackageInstaller.buildAppDetailsIntent("com.example.demo", addNewTaskFlag = false)
    assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, detailsIntent.action)
    assertEquals("package:com.example.demo", detailsIntent.dataString)
  }

  @Test
  fun `completed install timestamps format cleanly for today, earlier this year, and previous years`() {
    assertEquals("", com.example.engine.FormatUtils.formatInstallTimestamp(0L))
    assertEquals("#56 · Installed on device", WidgetSyncEngine.formatInstalledDetail(56, 0L))

    val now = java.util.Calendar.getInstance().apply {
      set(2026, java.util.Calendar.DECEMBER, 23, 14, 30, 0)
    }.timeInMillis
    val earlierToday = java.util.Calendar.getInstance().apply {
      set(2026, java.util.Calendar.DECEMBER, 23, 9, 5, 0)
    }.timeInMillis
    val earlierThisYear = java.util.Calendar.getInstance().apply {
      set(2026, java.util.Calendar.MARCH, 4, 18, 45, 0)
    }.timeInMillis
    val lastYear = java.util.Calendar.getInstance().apply {
      set(2025, java.util.Calendar.NOVEMBER, 12, 8, 15, 0)
    }.timeInMillis

    assertEquals(
      "Today, 09:05",
      com.example.engine.FormatUtils.formatInstallTimestamp(earlierToday, now),
    )
    assertEquals(
      "#56 · Installed Today, 09:05",
      WidgetSyncEngine.formatInstalledDetail(56, earlierToday, now),
    )
    assertEquals(
      "Mar 4, 18:45",
      com.example.engine.FormatUtils.formatInstallTimestamp(earlierThisYear, now),
    )
    assertEquals(
      "Nov 12, 2025 · 08:15",
      com.example.engine.FormatUtils.formatInstallTimestamp(lastYear, now),
    )
  }

  @Test
  fun `sha256 digest normalization and pre-download skip match only when live installed APK matches`() {
    val apkShaA = "a".repeat(64)
    val apkShaB = "b".repeat(64)
    val zipShaA = "c".repeat(64)
    val zipShaB = "d".repeat(64)

    assertEquals(apkShaA, WidgetSyncEngine.normalizeSha256Digest("SHA256:${apkShaA.uppercase()}"))
    assertEquals(apkShaA, WidgetSyncEngine.normalizeSha256Digest(apkShaA))
    assertEquals("", WidgetSyncEngine.normalizeSha256Digest("sha1:${apkShaA}"))
    assertEquals("", WidgetSyncEngine.normalizeSha256Digest("not-a-hash"))
    assertEquals("", WidgetSyncEngine.normalizeSha256Digest(null))

    val recorded =
      WidgetSyncEngine.InstalledRecord(
        runNumber = 42,
        packageName = "com.example.sha.skip",
        apkSha256 = apkShaA,
        variant = "release",
        artifactId = 9001L,
        zipSha256 = zipShaA,
        artifactDigestSha256 = zipShaA,
        updatedAtMs = 1_000L,
      )

    // Matching remote artifact digest + live installed APK matches recorded APK -> skip download
    assertTrue(
      WidgetSyncEngine.matchesInstalledBySha256(
        liveInstalledApkSha256 = apkShaA,
        recorded = recorded,
        candidateArtifactId = 9002L,
        candidateDigestSha256 = "sha256:$zipShaA",
      ),
    )

    // Different remote artifact digest -> must download
    assertFalse(
      WidgetSyncEngine.matchesInstalledBySha256(
        liveInstalledApkSha256 = apkShaA,
        recorded = recorded,
        candidateArtifactId = 9001L,
        candidateDigestSha256 = "sha256:$zipShaB",
      ),
    )

    // Live installed APK changed externally -> must download even if digest/artifactId matched old record
    assertFalse(
      WidgetSyncEngine.matchesInstalledBySha256(
        liveInstalledApkSha256 = apkShaB,
        recorded = recorded,
        candidateArtifactId = 9001L,
        candidateDigestSha256 = "sha256:$zipShaA",
      ),
    )

    // App uninstalled (no live SHA) -> must download
    assertFalse(
      WidgetSyncEngine.matchesInstalledBySha256(
        liveInstalledApkSha256 = null,
        recorded = recorded,
        candidateArtifactId = 9001L,
        candidateDigestSha256 = "sha256:$zipShaA",
      ),
    )

    // Direct APK digest matches live installed APK even with no recorded history -> skip download
    assertTrue(
      WidgetSyncEngine.matchesInstalledBySha256(
        liveInstalledApkSha256 = apkShaB,
        recorded = null,
        candidateArtifactId = 9999L,
        candidateDigestSha256 = "sha256:$apkShaB",
      ),
    )

    // End-to-end check with recorded installed build & device PackageManager
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testPkg = "com.example.sha.predownload"
    val installedApk = File(context.cacheDir, "installed_predownload.apk").apply { writeText("predownload-bytes-v1") }
    val liveSha = ApkPackageInstaller.computeFileSha256(installedApk).orEmpty()
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = testPkg
        versionName = "1.0"
        @Suppress("DEPRECATION")
        versionCode = 1
        longVersionCode = 1L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = testPkg
            sourceDir = installedApk.absolutePath
          }
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

    WidgetSyncEngine.recordInstalledRun(
      context = context,
      repoSlug = "owner/sha-skip",
      runNumber = 12,
      packageName = testPkg,
      sha256 = liveSha,
      assetName = "release-apk",
      artifactId = 555L,
      zipSha256 = zipShaA,
      artifactDigestSha256 = zipShaA,
    )

    assertTrue(
      WidgetSyncEngine.checkInstalledMatchBySha256(
        context = context,
        repoSlug = "owner/sha-skip",
        packageHint = testPkg,
        artifactId = 556L,
        artifactDigestSha256 = zipShaA,
      ).matched,
    )
    assertFalse(
      WidgetSyncEngine.checkInstalledMatchBySha256(
        context = context,
        repoSlug = "owner/sha-skip",
        packageHint = testPkg,
        artifactId = 556L,
        artifactDigestSha256 = zipShaB,
      ).matched,
    )

    // Changing installed APK bytes invalidates the old record immediately
    installedApk.writeText("predownload-bytes-v2-different")
    installedApk.setLastModified(System.currentTimeMillis() + 5_000L)
    assertFalse(
      WidgetSyncEngine.checkInstalledMatchBySha256(
        context = context,
        repoSlug = "owner/sha-skip",
        packageHint = testPkg,
        artifactId = 555L,
        artifactDigestSha256 = zipShaA,
      ).matched,
    )

    installedApk.delete()
  }

  @Test
  fun selfRepoResolutionAndLiveBuildVariantDetection() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = context.getSharedPreferences("archive_watcher_widget", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()

    // sfw5/rodeo resolves to this app's package name even with cleared preferences
    assertEquals(
      context.packageName,
      WidgetSyncEngine.resolvePackageHintForRepo(context, "sfw5/rodeo"),
    )

    // Live FLAG_DEBUGGABLE flag drives variant detection over stale/empty preferences
    val debugPkg = "com.example.variant.debug"
    val releasePkg = "com.example.variant.release"
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)

    shadowPm.installPackage(
      android.content.pm.PackageInfo().apply {
        packageName = debugPkg
        versionName = "1.0-debug"
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = debugPkg
            flags = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
          }
      },
    )
    shadowPm.installPackage(
      android.content.pm.PackageInfo().apply {
        packageName = releasePkg
        versionName = "1.0"
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = releasePkg
            flags = 0
          }
      },
    )

    assertEquals("debug", ApkPackageInstaller.getInstalledBuildVariant(context, debugPkg))
    assertEquals("release", ApkPackageInstaller.getInstalledBuildVariant(context, releasePkg))
    assertEquals("", ApkPackageInstaller.getInstalledBuildVariant(context, "com.example.not.installed"))

    // Even if an old release asset name was passed, live FLAG_DEBUGGABLE wins
    assertEquals(
      "debug",
      WidgetSyncEngine.resolvePreferredVariant(
        context = context,
        repoSlug = "owner/debug-app",
        existingAssetName = "app-release.apk",
        packageHint = debugPkg,
      ),
    )
    assertEquals(
      "release",
      WidgetSyncEngine.resolvePreferredVariant(
        context = context,
        repoSlug = "owner/release-app",
        existingAssetName = "app-debug.apk",
        packageHint = releasePkg,
      ),
    )

    // Recording a custom self-repo slug persists it so future lookups resolve back to this app's package
    WidgetSyncEngine.recordInstalledRun(
      context = context,
      repoSlug = "fork-owner/custom-rodeo",
      runNumber = 42,
      packageName = context.packageName,
      assetName = "release-apk",
    )
    // Clear installed_runs while retaining self_repo_slug to verify fallback lookup
    prefs.edit().remove("installed_runs_v1").commit()
    assertEquals(
      context.packageName,
      WidgetSyncEngine.resolvePackageHintForRepo(context, "fork-owner/custom-rodeo"),
    )
  }

  @Test
  fun sameApkShaAsInstalledHidesNewAndInstallButDifferentShaWithSameRunStillUpdates() {
    val shaA = "a".repeat(64)
    val shaB = "b".repeat(64)
    val stagedSameSha =
      RepoWidgetItem(
        repoSlug = "owner/demo",
        runNumber = 56,
        stage = WidgetRepoStage.STAGED,
        badgeText = "NEW",
        stagedApkPath = "/tmp/demo_r56.apk",
        apkVersionName = "1.0.56",
        apkVersionCode = 56L,
        apkSha256 = shaA,
        installedVersionName = "1.0.56",
        installedVersionCode = 56L,
        installedApkSha256 = shaA,
        isInstalledOnDevice = true,
      )
    val readySameSha =
      RepoWidgetItem(
        repoSlug = "owner/other",
        runNumber = 18,
        stage = WidgetRepoStage.READY,
        badgeText = "NEW",
        downloadUrl = "https://example.com/18.zip",
        apkSha256 = shaA,
        installedApkSha256 = shaA,
        isInstalledOnDevice = true,
      )
    // Same runNumber=56, different SHA-256 (e.g. GitHub vs local Termux export) -> MUST NOT be treated as installed
    val sameRunDiffSha =
      RepoWidgetItem(
        repoSlug = "owner/crossmethod",
        runNumber = 56,
        stage = WidgetRepoStage.STAGED,
        badgeText = "UPDATE",
        stagedApkPath = "/tmp/cross_r56.apk",
        apkVersionName = "1.0.56",
        apkVersionCode = 56L,
        apkSha256 = shaB,
        installedRunNumber = 56,
        installedVersionName = "1.0.56",
        installedVersionCode = 56L,
        installedApkSha256 = shaA,
        isInstalledOnDevice = true,
      )
    val buildingSameSha =
      RepoWidgetItem(
        repoSlug = "owner/building",
        runNumber = 56,
        stage = WidgetRepoStage.BUILDING,
        apkSha256 = shaA,
        installedApkSha256 = shaA,
        isInstalledOnDevice = true,
      )

    assertTrue(stagedSameSha.isSameApkAsInstalled)
    assertTrue(stagedSameSha.isEffectivelyInstalled)
    assertTrue(readySameSha.isSameApkAsInstalled)
    assertTrue(readySameSha.isEffectivelyInstalled)
    assertFalse(sameRunDiffSha.isSameApkAsInstalled)
    assertFalse(sameRunDiffSha.isEffectivelyInstalled)
    assertTrue(buildingSameSha.isSameApkAsInstalled)
    assertFalse(buildingSameSha.isEffectivelyInstalled)

    val snap =
      com.example.widget.WidgetSnapshot(
        repos = listOf(stagedSameSha, readySameSha, sameRunDiffSha, buildingSameSha),
      )
    assertEquals(1, snap.readyToInstallCount)
    assertEquals(0, snap.readyToDownloadCount)
    assertEquals(2, snap.installedCount)

    val cmpSame = requireNotNull(WidgetSyncEngine.formatApkVersionComparison(stagedSameSha))
    assertTrue(cmpSame.label.startsWith("Installed v1.0.56 (56) · SHA AAAAAAAA"))
    assertEquals("Up to date", cmpSame.deltaText)
    assertTrue(cmpSame.isUpToDate)
    assertFalse(cmpSame.isBehind)

    val cmpCross = requireNotNull(WidgetSyncEngine.formatApkVersionComparison(sameRunDiffSha))
    assertEquals("Diff build", cmpCross.deltaText)
    assertFalse(cmpCross.isUpToDate)
    assertTrue(cmpCross.isBehind)

    val cmpBuilding = requireNotNull(WidgetSyncEngine.formatApkVersionComparison(buildingSameSha))
    assertEquals("Building", cmpBuilding.deltaText)
    assertFalse(cmpBuilding.isUpToDate)
  }

  @Test
  fun reinstallReconcilesReadyToInstalledByShaAndShowsUpdateWhenShaDiffers() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testPkg = "com.aistudio.mycoolapp.abc123"
    val apkFile = File(context.cacheDir, "reinstalled_r30.apk").apply { writeText("reinstalled-apk-bytes") }
    val apkSha = ApkPackageInstaller.computeFileSha256(apkFile).orEmpty()

    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = testPkg
        versionName = "1.0.30"
        @Suppress("DEPRECATION")
        versionCode = 30
        longVersionCode = 30L
        lastUpdateTime = 1_735_000_000_000L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = testPkg
            sourceDir = apkFile.absolutePath
          }
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

    // Package candidate matching finds exact package segment or label after fresh reinstall
    assertEquals(
      testPkg,
      WidgetSyncEngine.matchPackageFromCandidates(
        repoSlug = "sfw5/my-cool-app",
        candidates = listOf(testPkg to "My Cool App", "com.other.app" to "Other"),
      ),
    )

    // Reconciling a READY item whose SHA-256 matches live installed APK transitions to INSTALLED;
    // a READY item with a different SHA-256 stays READY/UPDATE even when runNumber <= installed versionCode!
    WidgetSyncEngine.saveTrackedRepos(context, listOf("sfw5/my-cool-app", "sfw5/diff-build-same-code"))
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/my-cool-app",
              runId = 7001L,
              runNumber = 30,
              stage = WidgetRepoStage.READY,
              progressPercent = 100,
              badgeText = "NEW",
              detailText = "NEW · #30 · app-debug.apk",
              downloadUrl = "https://example.com/30.zip",
              apkPackageName = testPkg,
              apkSha256 = apkSha,
            ),
            RepoWidgetItem(
              repoSlug = "sfw5/diff-build-same-code",
              runId = 7002L,
              runNumber = 25,
              stage = WidgetRepoStage.READY,
              progressPercent = 100,
              badgeText = "NEW",
              detailText = "NEW · #25 · app-debug.apk",
              downloadUrl = "https://example.com/25.zip",
              apkPackageName = testPkg,
              artifactDigestSha256 = "f".repeat(64),
            ),
          ),
      ),
    )

    val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(context)
    val sameShaItem = reconciled.repos.first { it.repoSlug == "sfw5/my-cool-app" }
    assertEquals(WidgetRepoStage.INSTALLED, sameShaItem.stage)
    assertEquals("INSTALLED", sameShaItem.badgeText)
    assertEquals(30L, sameShaItem.installedVersionCode)
    assertEquals("1.0.30", sameShaItem.installedVersionName)
    assertEquals(apkSha, sameShaItem.installedApkSha256)
    assertTrue(sameShaItem.isInstalledOnDevice)
    assertTrue(sameShaItem.isEffectivelyInstalled)

    val diffBuildItem = reconciled.repos.first { it.repoSlug == "sfw5/diff-build-same-code" }
    assertEquals(WidgetRepoStage.READY, diffBuildItem.stage)
    assertEquals("UPDATE", diffBuildItem.badgeText)
    assertTrue(diffBuildItem.detailText.startsWith("Update · "))
    assertTrue(diffBuildItem.isInstalledOnDevice)
    assertEquals(30L, diffBuildItem.installedVersionCode)

    apkFile.delete()
  }

  @Test
  fun perRepoVariantPreferenceOverridesAutoDetection() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val debugPkg = "com.example.pref.debug"
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(
      android.content.pm.PackageInfo().apply {
        packageName = debugPkg
        versionName = "1.0"
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = debugPkg
            flags = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
          }
      },
    )

    // Without explicit override, live FLAG_DEBUGGABLE chooses debug
    WidgetSyncEngine.saveRepoVariantPref(context, "owner/pref-app", "")
    assertEquals(
      "debug",
      WidgetSyncEngine.resolvePreferredVariant(context, "owner/pref-app", packageHint = debugPkg),
    )

    // Pinning repo to release overrides live debug flag
    WidgetSyncEngine.saveRepoVariantPref(context, "owner/pref-app", "release")
    assertEquals("release", WidgetSyncEngine.loadConfig(context).repoVariantPrefs["owner/pref-app"])
    assertEquals(
      "release",
      WidgetSyncEngine.resolvePreferredVariant(context, "owner/pref-app", packageHint = debugPkg),
    )

    // Clearing back to Auto resumes live detection
    WidgetSyncEngine.saveRepoVariantPref(context, "owner/pref-app", "")
    assertFalse(WidgetSyncEngine.loadConfig(context).repoVariantPrefs.containsKey("owner/pref-app"))
    assertEquals(
      "debug",
      WidgetSyncEngine.resolvePreferredVariant(context, "owner/pref-app", packageHint = debugPkg),
    )
  }

  @Test
  fun exportFolderWatcherFiltersZipsFormatsLabelsAndDetectsInnerApks() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    assertTrue(com.example.engine.ExportFolderWatcher.isZipDocument("ai-studio-export.zip", null))
    assertTrue(com.example.engine.ExportFolderWatcher.isZipDocument("archive", "application/zip"))
    assertFalse(com.example.engine.ExportFolderWatcher.isZipDocument("notes.txt", "text/plain"))

    assertEquals(
      "Download/ai-studio",
      com.example.engine.ExportFolderWatcher.formatTreeUriLabel(
        rawUriString = "content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fai-studio",
        docId = "primary:Download/ai-studio",
      ),
    )

    val fp = com.example.engine.ExportFolderWatcher.buildZipEntryFingerprint("doc-42", 123456L, 9999L)
    assertFalse(com.example.engine.ExportFolderWatcher.isZipProcessed(context, fp))
    com.example.engine.ExportFolderWatcher.markZipProcessed(context, fp)
    assertTrue(com.example.engine.ExportFolderWatcher.isZipProcessed(context, fp))

    val apkZip = File(context.cacheDir, "export_with_apk.zip")
    ZipOutputStream(FileOutputStream(apkZip)).use { zos ->
      zos.putNextEntry(ZipEntry("out/app-debug.apk"))
      zos.write("fake-apk".toByteArray())
      zos.closeEntry()
    }
    val sourceOnlyZip = File(context.cacheDir, "export_source_only.zip")
    ZipOutputStream(FileOutputStream(sourceOnlyZip)).use { zos ->
      zos.putNextEntry(ZipEntry("app/build.gradle.kts"))
      zos.write("plugins {}".toByteArray())
      zos.closeEntry()
    }

    assertTrue(apkZip.inputStream().use { com.example.engine.ExportFolderWatcher.zipStreamContainsApk(it) })
    assertFalse(sourceOnlyZip.inputStream().use { com.example.engine.ExportFolderWatcher.zipStreamContainsApk(it) })

    // Auto-install and move-before-install are always ON with ArchiveWatcher_Processed excluded from re-scanning
    val exportUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fai-studio")
    val savedCfg = com.example.engine.ExportFolderWatcher.saveExportFolder(context, exportUri)
    assertTrue(savedCfg.autoInstallEnabled)
    assertTrue(savedCfg.moveZipsBeforeInstall)
    assertEquals(
      "Download/ai-studio/${com.example.engine.ExportFolderWatcher.DEFAULT_PROCESSED_SUBFOLDER}",
      savedCfg.moveDestFolderLabel,
    )
    assertTrue(
      com.example.engine.ExportFolderWatcher.shouldSkipSubdirForScan(
        dirName = com.example.engine.ExportFolderWatcher.DEFAULT_PROCESSED_SUBFOLDER,
        dirDocId = "primary:Download/ai-studio/ArchiveWatcher_Processed",
      ),
    )
    assertTrue(
      com.example.engine.ExportFolderWatcher.shouldSkipSubdirForScan(
        dirName = "InstalledApps",
        dirDocId = "primary:Download/ai-studio/InstalledApps",
        excludedDestDocId = "primary:Download/ai-studio/InstalledApps",
      ),
    )
    assertFalse(
      com.example.engine.ExportFolderWatcher.shouldSkipSubdirForScan(
        dirName = "nested",
        dirDocId = "primary:Download/ai-studio/nested",
        excludedDestDocId = "primary:Download/ai-studio/InstalledApps",
      ),
    )

    apkZip.delete()
    sourceOnlyZip.delete()
  }

  @Test
  fun signingCompatibilityHandlesRotationMultiSignerAndTermuxSourceBuildHelpers() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()

    // Signing digest compatibility: identical, multi-signer mismatch/match, v3 key rotation, missing certs
    val sigA = "11".repeat(32)
    val sigB = "22".repeat(32)
    val sigC = "33".repeat(32)
    assertTrue(
      ApkPackageInstaller.areSigningDigestSetsCompatible(
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigA)),
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigA)),
      ),
    )
    assertFalse(
      ApkPackageInstaller.areSigningDigestSetsCompatible(
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigA)),
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigB)),
      ),
    )
    assertFalse(
      ApkPackageInstaller.areSigningDigestSetsCompatible(
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigA, sigB)),
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigA)),
      ),
    )
    assertTrue(
      ApkPackageInstaller.areSigningDigestSetsCompatible(
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigA)),
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigB), history = setOf(sigA, sigB)),
      ),
    )
    assertTrue(
      ApkPackageInstaller.areSigningDigestSetsCompatible(
        ApkPackageInstaller.SigningDigestSet(current = setOf(sigC)),
        ApkPackageInstaller.SigningDigestSet(current = emptySet()),
      ),
    )

    // ExportFolderWatcher skips Termux built & sources subfolders when scanning for incoming .zips
    assertTrue(
      com.example.engine.ExportFolderWatcher.shouldSkipSubdirForScan(
        dirName = com.example.engine.TermuxApkBuilder.BUILT_APK_SUBFOLDER,
        dirDocId = "primary:Download/ai-studio/ArchiveWatcher_Built",
      ),
    )
    assertTrue(
      com.example.engine.ExportFolderWatcher.shouldSkipSubdirForScan(
        dirName = com.example.engine.TermuxApkBuilder.SHARED_SOURCES_SUBFOLDER,
        dirDocId = "primary:Download/ai-studio/ArchiveWatcher_Sources",
      ),
    )

    // TermuxApkBuilder path conversion, quoting, and persistent keystore command generation
    assertEquals(
      "/storage/emulated/0/Download/ai-studio",
      com.example.engine.TermuxApkBuilder.resolveSharedStoragePathFromDocId("primary:Download/ai-studio"),
    )
    assertEquals(
      "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
      com.example.engine.TermuxApkBuilder.resolveOutputBuiltApkDir(
        "content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fai-studio",
      ),
    )
    assertEquals("'it'\"'\"'s.zip'", com.example.engine.TermuxApkBuilder.shellSingleQuote("it's.zip"))
    val buildCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/ai-studio/my-app.zip",
        outputDir = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
        variant = "release",
        returnPackageName = context.packageName,
        projectSlug = "My Cool App",
      )
    assertTrue(buildCmd.contains("assembleRelease"))
    assertTrue(buildCmd.contains("shared-debug.keystore"))
    assertTrue(buildCmd.contains("ArchiveWatcher_Built"))
    assertTrue(buildCmd.contains("trigger_export_scan"))

    // ZipExtractionEngine detects Gradle source .zips, unwraps single top folder, and reads metadata.json name
    val sourceZip = File(context.cacheDir, "aistudio_sample_src.zip")
    ZipOutputStream(FileOutputStream(sourceZip)).use { zos ->
      zos.putNextEntry(ZipEntry("my-project/metadata.json"))
      zos.write("""{"name":"Pulse Deck"}""".toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("my-project/settings.gradle.kts"))
      zos.write("""rootProject.name = "IgnoredName"""".toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("my-project/app/build.gradle.kts"))
      zos.write("plugins {}".toByteArray())
      zos.closeEntry()
    }
    assertTrue(sourceZip.inputStream().use { ZipExtractionEngine.zipStreamContainsGradleProject(it) })

    val engine = ZipExtractionEngine(context)
    val extractedSource =
      engine.extractSourceProject(
        sourceUri = Uri.fromFile(sourceZip),
        zipFileName = sourceZip.name,
        projectStem = "pulse_deck",
        maxExtractSizeMb = 50,
      )
    assertTrue(extractedSource.hasGradleBuild)
    assertEquals("Pulse Deck", extractedSource.projectName)
    assertEquals(3, extractedSource.extractedFileCount)
    assertTrue(File(extractedSource.extractedProjectDir, "app/build.gradle.kts").exists())

    // raw: Downloads URI resolution and Download initial tree URI
    assertEquals(
      "/storage/emulated/0/Download/custom-launcher.zip",
      com.example.engine.TermuxApkBuilder.resolveSharedStoragePathFromDocId(
        "raw:/storage/emulated/0/Download/custom-launcher.zip",
      ),
    )
    assertTrue(
      com.example.engine.TermuxApkBuilder.buildDownloadsInitialTreeUri().toString().contains("primary%3ADownload"),
    )

    // Rotating CI cert prefix detection & snippet generation
    assertEquals(
      "",
      ApkPackageInstaller.recordAndDetectChangingApkCert(context, "com.example.rotating", "11223344"),
    )
    assertEquals(
      "11223344",
      ApkPackageInstaller.recordAndDetectChangingApkCert(context, "com.example.rotating", "AABBCCDD"),
    )
    val fixSnippet = com.example.engine.TermuxApkBuilder.buildCiKeystoreFixSnippet("sfw5/custom-launcher")
    assertTrue(fixSnippet.contains("sfw5/custom-launcher"))
    assertTrue(fixSnippet.contains("DEBUG_KEYSTORE_BASE64"))

    // Unified Downloads -> move -> extract -> build -> install pipeline command generation
    assertEquals(
      com.example.engine.TermuxApkBuilder.DEFAULT_AI_STUDIO_FOLDER,
      com.example.engine.TermuxApkBuilder.resolveExportTargetDir(
        "content://com.android.externalstorage.documents/tree/primary%3ADownload",
      ),
    )
    assertEquals(
      "/storage/emulated/0/Download/ai-studio",
      com.example.engine.TermuxApkBuilder.resolveExportTargetDir(
        "content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fai-studio",
      ),
    )
    val oneShotDlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
        continuousWatch = false,
      )
    assertTrue(oneShotDlCmd.contains("/storage/emulated/0/Download"))
    assertTrue(oneShotDlCmd.contains("ArchiveWatcher_Processed"))
    assertTrue(oneShotDlCmd.contains("ArchiveWatcher_Built"))
    assertTrue(oneShotDlCmd.contains("assembleDebug"))
    assertTrue(oneShotDlCmd.contains("shared-debug.keystore"))
    assertTrue(oneShotDlCmd.contains("trigger_export_scan"))
    val watchDlCmd =
      com.example.engine.TermuxApkBuilder.buildMoveDownloadsZipsCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
        continuousWatch = true,
      )
    assertTrue(watchDlCmd.contains("sleep 3"))

    sourceZip.delete()
  }

  @Test
  fun autoPipelineWidgetEngineTracksStatesResetsStaleRunningAndIsRegisteredInManifest() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("auto_pipeline_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    // With Termux not installed and no export subfolder chosen, widget prompts setup
    com.example.engine.ExportFolderWatcher.clearExportFolder(context)
    val initialState = com.example.widget.AutoPipelineWidgetEngine.loadState(context)
    assertEquals(com.example.widget.AutoPipelineStatus.SETUP, initialState.status)
    assertEquals("SETUP", initialState.status.shortLabel)

    // Saving an export subfolder clears SETUP back to READY
    val exportUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fai-studio")
    com.example.engine.ExportFolderWatcher.saveExportFolder(context, exportUri)
    assertEquals(
      com.example.widget.AutoPipelineStatus.READY,
      com.example.widget.AutoPipelineWidgetEngine.loadState(context).status,
    )

    // Saving RUNNING updates state and falls back to READY after 90s stale timeout
    com.example.widget.AutoPipelineWidgetEngine.saveAndUpdateWidget(
      context,
      com.example.widget.AutoPipelineStatus.RUNNING,
      "Sweeping…",
    )
    val running = com.example.widget.AutoPipelineWidgetEngine.loadState(context)
    assertEquals(com.example.widget.AutoPipelineStatus.RUNNING, running.status)
    assertEquals("RUN…", running.status.shortLabel)
    val expired = com.example.widget.AutoPipelineWidgetEngine.loadState(context, nowMs = running.updatedAtMs + 95_000L)
    assertEquals(com.example.widget.AutoPipelineStatus.READY, expired.status)

    // DONE state transitions cleanly
    com.example.widget.AutoPipelineWidgetEngine.saveAndUpdateWidget(
      context,
      com.example.widget.AutoPipelineStatus.DONE,
      "1 APK",
    )
    val done = com.example.widget.AutoPipelineWidgetEngine.loadState(context)
    assertEquals(com.example.widget.AutoPipelineStatus.DONE, done.status)
    assertEquals("DONE", done.status.shortLabel)

    // Verify receiver, trampoline activity, and widget metadata XML exist in the app package
    val pm = context.packageManager
    val receiverCn = android.content.ComponentName(context, com.example.widget.AutoPipelineGlanceWidgetReceiver::class.java)
    val activityCn = android.content.ComponentName(context, com.example.AutoPipelineTrampolineActivity::class.java)
    assertEquals(
      "AutoPipelineGlanceWidgetReceiver",
      pm.getReceiverInfo(receiverCn, 0).name.substringAfterLast('.'),
    )
    assertEquals(
      "AutoPipelineTrampolineActivity",
      pm.getActivityInfo(activityCn, 0).name.substringAfterLast('.'),
    )
    assertTrue(
      runCatching { context.resources.getXml(R.xml.auto_pipeline_widget_info).eventType >= 0 }.getOrDefault(false),
    )
  }

  @Test
  fun rootDownloadZipFilteringAapt2OverrideAndCommandPersistenceWorkCorrectly() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testDir = File(context.cacheDir, "dl_filter_test_${System.currentTimeMillis()}").apply { mkdirs() }
    File(testDir, "export-one.zip").apply { writeText("zip1") }
    File(testDir, "EXPORT-TWO.ZIP").apply { writeText("zip2") }
    File(testDir, "partial.zip").apply { writeText("part") }
    File(testDir, "partial.zip.crdownload").apply { writeText("dl") }
    File(testDir, "partial2.zip").apply { writeText("part2") }
    File(testDir, "partial2.zip.tmp").apply { writeText("tmp") }
    File(testDir, "folder.zip").apply { mkdirs() }
    File(testDir, "notes.apk").apply { writeText("apk") }

    val filtered =
      com.example.engine.ExportFolderWatcher.filterRootDownloadZipFiles(
        testDir.listFiles(),
      )
    assertEquals(setOf("export-one.zip", "EXPORT-TWO.ZIP"), filtered.map { it.name }.toSet())
    testDir.deleteRecursively()

    // ExportFolderConfig.isPipelineReady supports root Download access even with no SAF treeUri
    assertFalse(com.example.engine.ExportFolderConfig(treeUri = "", hasDownloadsAccess = false).isPipelineReady)
    assertTrue(com.example.engine.ExportFolderConfig(treeUri = "", hasDownloadsAccess = true).isPipelineReady)
    assertTrue(com.example.engine.ExportFolderConfig(treeUri = "content://tree/abc", hasDownloadsAccess = false).isPipelineReady)

    // Termux commands inject ARM64 aapt2 override, build log, and error reporting
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/ArchiveWatcher_Sources/demo.zip",
        outputDir = "/storage/emulated/0/Download/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "DemoApp",
      )
    assertTrue(singleCmd.contains("aapt2FromMavenOverride"))
    assertTrue(singleCmd.contains("last_build.log"))
    assertTrue(singleCmd.contains("termux_build_error"))

    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
      )
    assertTrue(dlCmd.contains("aapt2FromMavenOverride"))
    assertTrue(dlCmd.contains("last_build.log"))
    assertTrue(dlCmd.contains("termux_build_error"))

    // TermuxBuildJob persists command across loadRecentJobs
    val job =
      com.example.engine.TermuxBuildJob(
        id = "test_job_cmd",
        projectName = "DemoApp",
        zipName = "demo.zip",
        extractedSourceDir = "/tmp/demo",
        sharedInputPath = "/storage/emulated/0/Download/demo.zip",
        sharedOutputDir = "/storage/emulated/0/Download/ArchiveWatcher_Built",
        variant = "debug",
        statusText = "Building debug APK in Termux…",
        triggeredAtMs = 1234567L,
        command = singleCmd,
      )
    val saved = com.example.engine.TermuxApkBuilder.recordJob(context, job)
    assertEquals(singleCmd, saved.first { it.id == "test_job_cmd" }.command)
    val reloaded = com.example.engine.TermuxApkBuilder.loadRecentJobs(context)
    assertEquals(singleCmd, reloaded.first { it.id == "test_job_cmd" }.command)
  }

  @Test
  fun installConfirmationPreferenceNotificationAndDismissReceiverWorkCorrectly() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    // Defaults to OFF for hands-free installs and persists cleanly when toggled
    assertFalse(WidgetSyncEngine.loadConfig(context).confirmBeforeInstall)
    WidgetSyncEngine.saveConfirmBeforeInstall(context, true)
    assertTrue(WidgetSyncEngine.loadConfig(context).confirmBeforeInstall)
    WidgetSyncEngine.saveConfirmBeforeInstall(context, false)
    assertFalse(WidgetSyncEngine.loadConfig(context).confirmBeforeInstall)

    // Confirmation info inspects APK metadata and size accurately
    val tempApk = File(context.cacheDir, "confirm_sample.apk").apply { writeText("apk-payload-bytes") }
    val info = ApkPackageInstaller.inspectInstallConfirmation(context, tempApk, "Demo App")
    assertEquals("Demo App", info.displayLabel)
    assertFalse(info.isUpdate)
    assertTrue(info.signaturesMatch)
    assertEquals(tempApk.length(), info.fileSizeBytes)

    // Notification shows Confirm Update / Cancel actions and receiver dismisses it
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    com.example.widget.WidgetNotificationHelper.showInstallConfirmationNotification(
      context = context,
      apkFile = tempApk,
      displayLabel = "Demo App",
      isUpdate = true,
      packageName = "com.example.demo",
      versionName = "2.1.0",
      fileSizeBytes = tempApk.length(),
    )
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    val notif = shadowNotifMgr.allNotifications.first()
    assertEquals("Confirm Update · Demo App", notif.extras.getString(android.app.Notification.EXTRA_TITLE))
    assertEquals(listOf("Cancel"), notif.actions.map { it.title.toString() })

    val notifId = com.example.widget.WidgetNotificationHelper.installConfirmNotifId(tempApk)
    com.example.engine.ApkInstallConfirmReceiver().onReceive(
      context,
      android.content.Intent(context, com.example.engine.ApkInstallConfirmReceiver::class.java).apply {
        action = com.example.engine.ApkInstallConfirmReceiver.ACTION_DISMISS_CONFIRM
        putExtra(com.example.engine.ApkInstallConfirmReceiver.EXTRA_NOTIF_ID, notifId)
      },
    )
    assertEquals(0, shadowNotifMgr.allNotifications.size)
    tempApk.delete()
  }

  @Test
  fun unreadableInstalledShaDoesNotFalselyMarkNewApkAlreadyInstalledAndTermuxBumpsVersions() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testPkg = "com.example.unreadable.sha"
    val newApk = File(context.cacheDir, "brand_new_build.apk").apply { writeText("brand-new-bytes") }
    newApk.setLastModified(1_000_000L)

    // Installed package has no readable sourceDir SHA-256 and lastUpdateTime > staged APK lastModified
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(
      android.content.pm.PackageInfo().apply {
        packageName = testPkg
        versionName = "1.0"
        @Suppress("DEPRECATION")
        versionCode = 1
        longVersionCode = 1L
        lastUpdateTime = 9_000_000L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = testPkg
            sourceDir = "/nonexistent/base.apk"
          }
      },
    )

    // Must NOT falsely return true without an explicit recordedInstalledAtMs match
    assertFalse(
      ApkPackageInstaller.isStagedApkCurrentlyInstalled(
        context = context,
        packageName = testPkg,
        requiredVersionCode = 1L,
        requiredVersionName = "1.0",
        stagedApkSha256 = ApkPackageInstaller.computeFileSha256(newApk),
        stagedApkFile = newApk,
        recordedInstalledAtMs = 0L,
      ),
    )

    // Termux commands bump versionCode, versionName, GITHUB_RUN_NUMBER, and APK filename
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/demo.zip",
        outputDir = "/storage/emulated/0/Download/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "DemoApp",
      )
    assertTrue(singleCmd.contains("AW_VERSION_CODE"))
    assertTrue(singleCmd.contains("AW_VERSION_NAME"))
    assertTrue(singleCmd.contains("GITHUB_RUN_NUMBER"))
    assertTrue(singleCmd.contains("versionCode"))
    assertTrue(singleCmd.contains("versionName"))
    assertTrue(singleCmd.contains("-v\$NEXT_VN-"))

    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
      )
    assertTrue(dlCmd.contains("bump_project_version"))
    assertTrue(dlCmd.contains("AW_VERSION_CODE"))
    assertTrue(dlCmd.contains("GITHUB_RUN_NUMBER"))
    assertTrue(dlCmd.contains("-v\$NEXT_VN-debug.apk"))
    newApk.delete()
  }

  @Test
  fun termuxKeystoreVisibleMirrorAndCheckCommandWorkCorrectly() {
    val setupCmd = com.example.engine.TermuxApkBuilder.buildSetupCommand()
    assertTrue(setupCmd.contains("ArchiveWatcher_Keystore/debug.keystore"))
    assertTrue(setupCmd.contains("keytool -genkeypair"))
    assertTrue(setupCmd.contains("shared-debug.keystore"))

    val checkCmd = com.example.engine.TermuxApkBuilder.buildKeystoreCheckCommand("/storage/emulated/0/Download/ai-studio")
    assertTrue(checkCmd.contains("ArchiveWatcher_Keystore"))
    assertTrue(checkCmd.contains("shared-debug.keystore"))
    assertTrue(checkCmd.contains("/storage/emulated/0/Download/debug.keystore"))
    assertTrue(checkCmd.contains("keytool -list -v"))

    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = "com.aistudio.archivewatcher.zpvktm",
      )
    assertTrue(dlCmd.contains("ArchiveWatcher_Keystore"))
    assertTrue(dlCmd.contains("HOME/debug.keystore"))

    assertTrue(
      com.example.engine.ExportFolderWatcher.shouldSkipSubdirForScan(
        dirName = com.example.engine.TermuxApkBuilder.KEYSTORE_VISIBLE_SUBFOLDER,
        dirDocId = "primary:Download/ai-studio/ArchiveWatcher_Keystore",
      ),
    )
  }

  @Test
  fun pipelineMismatchFixesWorkCorrectly() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()

    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/ai-studio/demo.zip",
        outputDir = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "DemoApp",
        minVersionCode = 57L,
      )
    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
      )
    val checkCmd =
      com.example.engine.TermuxApkBuilder.buildKeystoreCheckCommand("/storage/emulated/0/Download/ai-studio")
    val setupCmd = com.example.engine.TermuxApkBuilder.buildSetupCommand()

    // Keystore isolation & project injection, shared lock, clean version bump, atomic .tmp->mv
    assertTrue(singleCmd.contains("FLOOR_VC=57"))
    assertTrue(singleCmd.contains("pipeline.lock"))
    assertTrue(singleCmd.contains("active_src=\"project\""))
    assertTrue(singleCmd.contains("active_src=\"shared\""))
    assertTrue(singleCmd.contains("cp -f \"\$shared_ks\" \"\$sroot/debug.keystore\""))
    assertTrue(singleCmd.contains("\$DEST_APK.tmp"))
    assertFalse(singleCmd.contains("1000000 + (OFFSET"))
    assertFalse(dlCmd.contains("1000000 + (offset"))
    assertTrue(dlCmd.contains(".apk.tmp"))

    // Verify all generated shell scripts pass `bash -n` syntax validation when bash is installed
    val bashBin = File("/usr/bin/bash").takeIf { it.exists() } ?: File("/bin/bash").takeIf { it.exists() }
    if (bashBin != null) {
      listOf("setup" to setupCmd, "check" to checkCmd, "single" to singleCmd, "dl" to dlCmd).forEach { (label, script) ->
        val proc = ProcessBuilder(bashBin.absolutePath, "-n").start()
        proc.outputStream.bufferedWriter().use { it.write(script) }
        val stderr = proc.errorStream.bufferedReader().readText()
        val exit = proc.waitFor()
        assertEquals("bash -n failed for $label script: $stderr", 0, exit)
      }
    }

    // Source extraction parses applicationId from app/build.gradle.kts
    val srcZip = File(context.cacheDir, "app_id_parse_src.zip")
    ZipOutputStream(FileOutputStream(srcZip)).use { zos ->
      zos.putNextEntry(ZipEntry("proj/app/build.gradle.kts"))
      zos.write(
        """
        android {
          defaultConfig {
            applicationId = "com.example.parsed.app"
            versionCode = 12
          }
        }
        """.trimIndent().toByteArray(),
      )
      zos.closeEntry()
    }
    val extracted =
      ZipExtractionEngine(context).extractSourceProject(
        sourceUri = Uri.fromFile(srcZip),
        zipFileName = srcZip.name,
        projectStem = "app_id_parse",
        maxExtractSizeMb = 50,
      )
    assertEquals("com.example.parsed.app", extracted.applicationId)
    srcZip.delete()

    // Background mismatch & install error notifications work, and respect foreground muting
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    com.example.widget.WidgetNotificationHelper.cancelAllNotifications(context)
    WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot())
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    val sampleApk = File(context.cacheDir, "mismatch_sample.apk").apply { writeText("apk") }

    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(true)
    com.example.widget.WidgetNotificationHelper.showSignatureMismatchNotification(
      context,
      sampleApk,
      "DemoApp",
      "com.example.demo",
      "Different signing key",
    )
    com.example.widget.WidgetNotificationHelper.showInstallErrorNotification(
      context,
      "Install Failed",
      "Version downgrade",
    )
    assertEquals(0, shadowNotifMgr.allNotifications.size)

    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    com.example.widget.WidgetNotificationHelper.showInstallConfirmationNotification(
      context = context,
      apkFile = sampleApk,
      displayLabel = "DemoApp",
      isUpdate = true,
      packageName = "com.example.demo",
      hasSignatureMismatch = true,
    )
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    val mismatchConfirmNotif = shadowNotifMgr.allNotifications.first()
    assertEquals("Key Mismatch · DemoApp", mismatchConfirmNotif.extras.getString(android.app.Notification.EXTRA_TITLE))
    assertEquals(listOf("Review Key", "Cancel"), mismatchConfirmNotif.actions.map { it.title.toString() })

    com.example.widget.WidgetNotificationHelper.showInstallErrorNotification(
      context = context,
      title = "Termux Build Needed",
      message = "Termux is not installed",
      uniqueKey = "termux_needed_test",
    )
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    val unifiedAlert = shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID)
    assertNotNull(unifiedAlert)
    assertEquals("Termux Build Needed", unifiedAlert!!.extras.getString(android.app.Notification.EXTRA_TITLE))
    val bigText = unifiedAlert.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
    assertTrue("Expected consolidated alert history to keep key mismatch line: $bigText", bigText.contains("Key Mismatch · DemoApp"))
    assertTrue("Expected consolidated alert history to include Termux error: $bigText", bigText.contains("Termux Build Needed"))
    sampleApk.delete()
  }

  @Test
  fun termuxBackgroundCallbackAndLiveStatusWorkCorrectly() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals(
      "com.termux.RUN_COMMAND_PENDING_INTENT",
      com.example.engine.TermuxApkBuilder.EXTRA_PENDING_INTENT,
    )

    // parseBuildStatusLine handles seconds and milliseconds timestamps, rejects invalid lines
    val parsedSec =
      com.example.engine.TermuxApkBuilder.parseBuildStatusLine("BUILDING|demo_app|Compiling v3 (debug APK)…|1735000000")
    assertNotNull(parsedSec)
    assertEquals("BUILDING", parsedSec!!.state)
    assertEquals("demo_app", parsedSec.slug)
    assertEquals("Compiling v3 (debug APK)…", parsedSec.detail)
    assertEquals(1_735_000_000_000L, parsedSec.updatedAtMs)
    assertNull(com.example.engine.TermuxApkBuilder.parseBuildStatusLine("invalid_line"))

    // readLiveBuildStatus and readLastBuildErrorLine read files accurately
    val outDir = File(context.cacheDir, "termux_live_status_${System.currentTimeMillis()}").apply { mkdirs() }
    File(outDir, com.example.engine.TermuxApkBuilder.BUILD_STATUS_FILENAME)
      .writeText("ERROR|demo_app|Java not installed — run Copy Setup (openjdk-17)|1735000010\n")
    val live = com.example.engine.TermuxApkBuilder.readLiveBuildStatus(outDir.absolutePath)
    assertNotNull(live)
    assertEquals("ERROR", live!!.state)
    assertTrue(live.detail.contains("openjdk-17"))

    File(outDir, com.example.engine.TermuxApkBuilder.BUILD_LOG_FILENAME)
      .writeText(
        "Starting Gradle...\n" +
          "FAILURE: Build failed with an exception.\n" +
          "SDK location not found. Define a valid SDK location.\n" +
          "Some trailing noise\n",
      )
    val errLine = com.example.engine.TermuxApkBuilder.readLastBuildErrorLine(outDir.absolutePath)
    assertTrue(errLine.contains("SDK location"))

    // Verify TermuxResultReceiver is registered in AndroidManifest with exported=false
    val receiverCn = android.content.ComponentName(context, com.example.engine.TermuxResultReceiver::class.java)
    val receiverInfo = context.packageManager.getReceiverInfo(receiverCn, 0)
    assertFalse(receiverInfo.exported)

    // updateJobStatus updates matching job without losing its saved command
    val jobId = "bg_job_123"
    com.example.engine.TermuxApkBuilder.recordJob(
      context,
      com.example.engine.TermuxBuildJob(
        id = jobId,
        projectName = "DemoBg",
        zipName = "demo-bg.zip",
        extractedSourceDir = "/tmp/demo-bg",
        sharedInputPath = "/storage/emulated/0/Download/demo-bg.zip",
        sharedOutputDir = outDir.absolutePath,
        variant = "debug",
        statusText = "Starting background build in Termux…",
        triggeredAtMs = 1_735_000_000_000L,
        command = "echo build",
      ),
    )
    com.example.engine.TermuxApkBuilder.updateJobStatus(context, jobId, "DemoBg", "Compiling v2…")
    val updatedJob = com.example.engine.TermuxApkBuilder.loadRecentJobs(context).first { it.id == jobId }
    assertEquals("Compiling v2…", updatedJob.statusText)
    assertEquals("echo build", updatedJob.command)

    // Build scripts include live status hooks, preflight checks, and pass bash -n
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/demo.zip",
        outputDir = outDir.absolutePath,
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "DemoBg",
      )
    assertTrue(singleCmd.contains("write_status"))
    assertTrue(singleCmd.contains("on_exit"))
    assertTrue(singleCmd.contains("command -v java"))
    assertTrue(singleCmd.contains("ANDROID_SDK_ROOT"))
    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
      )
    assertTrue(dlCmd.contains("write_status"))
    assertTrue(dlCmd.contains(com.example.engine.TermuxApkBuilder.BUILD_STATUS_FILENAME))

    val bashBin = File("/usr/bin/bash").takeIf { it.exists() } ?: File("/bin/bash").takeIf { it.exists() }
    if (bashBin != null) {
      listOf("single_bg" to singleCmd, "dl_bg" to dlCmd).forEach { (label, script) ->
        val proc = ProcessBuilder(bashBin.absolutePath, "-n").start()
        proc.outputStream.bufferedWriter().use { it.write(script) }
        val stderr = proc.errorStream.bufferedReader().readText()
        assertEquals("bash -n failed for $label script: $stderr", 0, proc.waitFor())
      }
    }

    // TermuxResultReceiver handles failure callback bundle, updates job status, and notifies when backgrounded
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    val beforeMs = System.currentTimeMillis()
    val resultBundle =
      android.os.Bundle().apply {
        putInt("exitCode", -1)
        putInt("err", 1)
        putString("errmsg", "allow-external-apps = true required")
      }
    val cbIntent =
      android.content.Intent(context, com.example.engine.TermuxResultReceiver::class.java).apply {
        action = com.example.engine.TermuxResultReceiver.ACTION_TERMUX_RESULT
        putExtra(com.example.engine.TermuxResultReceiver.EXTRA_JOB_ID, jobId)
        putExtra(com.example.engine.TermuxResultReceiver.EXTRA_PROJECT_NAME, "DemoBg")
        putExtra(com.example.engine.TermuxResultReceiver.EXTRA_OUTPUT_DIR, outDir.absolutePath)
        putExtra("result", resultBundle)
      }
    com.example.engine.TermuxResultReceiver().onReceive(context, cbIntent)

    // Wait briefly for the IO coroutine in TermuxResultReceiver
    val deadline = System.currentTimeMillis() + 3_000L
    while (System.currentTimeMillis() < deadline && shadowNotifMgr.allNotifications.isEmpty()) {
      Thread.sleep(50L)
    }
    assertTrue(com.example.engine.TermuxApkBuilder.isWatchFinishedSince(outDir.absolutePath, beforeMs))
    val failedJob = com.example.engine.TermuxApkBuilder.loadRecentJobs(context).first { it.id == jobId }
    assertTrue(failedJob.statusText.startsWith("Failed:"))
    assertTrue(failedJob.statusText.contains("allow-external-apps"))
    assertEquals(1, shadowNotifMgr.allNotifications.size)

    outDir.deleteRecursively()
  }

  @Test
  fun termuxTargetsRightExportZipUnifiesBuiltDirAndParsesTimestamps() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    // Unified ArchiveWatcher_Built path matches resolveExportTargetDir even when exportTreeUri is blank
    assertEquals(
      "${com.example.engine.TermuxApkBuilder.resolveExportTargetDir("")}/${com.example.engine.TermuxApkBuilder.BUILT_APK_SUBFOLDER}",
      com.example.engine.TermuxApkBuilder.resolveOutputBuiltApkDir(""),
    )

    // Downloads pipeline sorts newest-first (ls -1t) and isolates per-run work_dir so prior builds are never reused
    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
      )
    assertTrue(dlCmd.contains("ls -1t"))
    assertTrue(dlCmd.contains("work_dir=\"\$HOME/aw_builds/\${stem}_\$\$\""))
    assertTrue(dlCmd.contains("rm -rf \"\$work_dir\""))

    // Single-zip build script isolates WORK_DIR per PID and removes it in on_exit
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Sources/my_new_app.zip",
        outputDir = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "MyNewApp",
      )
    assertTrue(singleCmd.contains("WORK_DIR=\"\$HOME/aw_builds/\${SLUG}_\$\$\""))
    assertTrue(singleCmd.contains("rm -rf \"\$WORK_DIR\""))
    assertTrue(singleCmd.contains("[ArchiveWatcher] Input:"))

    // ISO-8601 timestamp parsing for GitHub Actions runs
    val parsedUtc = WidgetSyncEngine.parseIsoTimestampMs("2026-06-15T12:30:00Z")
    val parsedFrac = WidgetSyncEngine.parseIsoTimestampMs("2026-06-15T12:30:00.123Z")
    assertTrue(parsedUtc > 0L)
    assertEquals(parsedUtc, parsedFrac)
    assertEquals(0L, WidgetSyncEngine.parseIsoTimestampMs("not-a-timestamp"))

    // Install confirmation info includes 8-char APK SHA-256 prefix
    val tmpApk = File(context.cacheDir, "confirm_sha_test.apk").apply { writeText("sha-test-payload") }
    val confirmInfo = ApkPackageInstaller.inspectInstallConfirmation(context, tmpApk, "TestApp")
    assertEquals(8, confirmInfo.apkSha256Prefix.length)
    tmpApk.delete()
  }

  @Test
  fun exportBuildPipelineQueuesSequentiallyStagesApksAndHardensTermuxScript() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    com.example.engine.ExportBuildPipeline.clearForTest(context)

    val outDir = File(context.cacheDir, "pipeline_out_${System.currentTimeMillis()}").apply { mkdirs() }
    val launchedNames = mutableListOf<String>()
    val fakeLauncher: (Context, com.example.engine.QueuedTermuxBuild) -> com.example.engine.TermuxLaunchResult =
      { ctx, build ->
        launchedNames.add(build.projectName)
        val jobId = "${com.example.engine.TermuxApkBuilder.sanitizeProjectSlug(build.projectName)}_${launchedNames.size}"
        val job =
          com.example.engine.TermuxBuildJob(
            id = jobId,
            projectName = build.projectName,
            zipName = build.zipName,
            extractedSourceDir = build.extractedSourceDir,
            sharedInputPath = build.sharedInputPath,
            sharedOutputDir = build.sharedOutputDir,
            variant = build.variant,
            statusText = "Starting background build in Termux…",
            triggeredAtMs = System.currentTimeMillis(),
          )
        com.example.engine.TermuxApkBuilder.recordJob(ctx, job)
        com.example.engine.TermuxLaunchResult.Started(job, "echo ok")
      }

    // 1. Enqueue 2 source zips: only the 1st launches immediately; 2nd waits in FIFO queue
    val first =
      com.example.engine.QueuedTermuxBuild(
        projectName = "FirstApp",
        zipName = "first_app.zip",
        extractedSourceDir = "/tmp/first",
        sharedInputPath = "/storage/emulated/0/Download/first_app.zip",
        sharedOutputDir = outDir.absolutePath,
      )
    val second =
      com.example.engine.QueuedTermuxBuild(
        projectName = "SecondApp",
        zipName = "second_app.zip",
        extractedSourceDir = "/tmp/second",
        sharedInputPath = "/storage/emulated/0/Download/second_app.zip",
        sharedOutputDir = outDir.absolutePath,
      )
    val summary =
      com.example.engine.ExportBuildPipeline.enqueueSourceBuilds(
        context = context,
        builds = listOf(first, second),
        launcher = fakeLauncher,
      )
    assertEquals(2, summary.enqueuedCount)
    assertEquals(listOf("FirstApp"), launchedNames)
    assertEquals(1, summary.queuedRemaining)
    val active1 = com.example.engine.ExportBuildPipeline.loadActiveBuild(context)
    assertNotNull(active1)
    assertEquals("FirstApp", active1!!.projectName)

    // 2. Complete FirstApp: APK is copied into app-internal staging, job records builtApkPath,
    //    background notification fires, and SecondApp launches automatically
    val builtApk = File(outDir, "FirstApp-v2-debug.apk").apply { writeText("fake-apk-bytes") }
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    val staged =
      com.example.engine.ExportBuildPipeline.onTermuxBuildCompleted(
        context = context,
        jobId = active1.jobId,
        projectName = "FirstApp",
        outputDir = outDir.absolutePath,
        success = true,
        doneApkPath = builtApk.absolutePath,
        launcher = fakeLauncher,
      )
    assertNotNull(staged)
    val centralDir = ZipExtractionEngine(context).getCentralOutputDir()
    assertTrue(staged!!.apkFile.canonicalPath.startsWith(centralDir.canonicalPath))
    assertTrue(staged.apkFile.exists())
    val recordedJob = com.example.engine.TermuxApkBuilder.loadRecentJobs(context).first { it.id == active1.jobId }
    assertEquals(staged.apkFile.absolutePath, recordedJob.builtApkPath)
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))

    // Duplicate callback for same jobId is ignored (no duplicate notifications)
    val dup =
      com.example.engine.ExportBuildPipeline.onTermuxBuildCompleted(
        context = context,
        jobId = active1.jobId,
        projectName = "FirstApp",
        outputDir = outDir.absolutePath,
        success = true,
        doneApkPath = builtApk.absolutePath,
        launcher = fakeLauncher,
      )
    assertEquals(null, dup)
    assertEquals(1, shadowNotifMgr.allNotifications.size)

    // SecondApp was automatically dequeued and started
    assertEquals(listOf("FirstApp", "SecondApp"), launchedNames)
    assertEquals(0, com.example.engine.ExportBuildPipeline.getQueuedCount(context))
    val active2 = com.example.engine.ExportBuildPipeline.loadActiveBuild(context)
    assertNotNull(active2)
    assertEquals("SecondApp", active2!!.projectName)

    // 3. Hardened Termux script checks + per-job status file + bash -n syntax validation
    val jobId = "SecondApp_99"
    val jobStatusFile = File(outDir, com.example.engine.TermuxApkBuilder.jobStatusFileName(jobId))
    jobStatusFile.writeText("BUILDING|SecondApp|Compiling v2…|${System.currentTimeMillis() / 1000L}\n")
    val parsedJobStatus = com.example.engine.TermuxApkBuilder.readLiveBuildStatus(outDir.absolutePath, jobId)
    assertNotNull(parsedJobStatus)
    assertEquals("BUILDING", parsedJobStatus!!.state)
    assertEquals("SecondApp", parsedJobStatus.slug)

    val hardenedCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/second_app.zip",
        outputDir = outDir.absolutePath,
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "SecondApp",
        jobId = jobId,
      )
    assertTrue(hardenedCmd.contains("setup_termux_toolchain_env"))
    assertTrue(hardenedCmd.contains("JAVA_HOME"))
    assertTrue(hardenedCmd.contains("JOB_STATUS_FILE"))
    assertTrue(hardenedCmd.contains(com.example.engine.TermuxApkBuilder.jobStatusFileName(jobId)))
    assertTrue(hardenedCmd.contains("sed -i 's/\\r\$//' ./gradlew"))

    val bashBin = File("/usr/bin/bash").takeIf { it.exists() } ?: File("/bin/bash").takeIf { it.exists() }
    if (bashBin != null) {
      val proc = ProcessBuilder(bashBin.absolutePath, "-n").start()
      proc.outputStream.bufferedWriter().use { it.write(hardenedCmd) }
      val stderr = proc.errorStream.bufferedReader().readText()
      assertEquals("bash -n failed for hardened Termux script: $stderr", 0, proc.waitFor())
    }

    com.example.engine.ExportBuildPipeline.clearForTest(context)
    staged.apkFile.delete()
    outDir.deleteRecursively()
  }

  @Test
  fun bridgeApkInRootDoesNotOverrideAppDebugOrGradleBuild() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    // 1. Pre-built zip containing bridge.apk in root FIRST and app-debug.apk second -> picks app-debug.apk
    val bridgeFile = File(context.cacheDir, "picked_demo_bridge.apk")
    val appDebugFile = File(context.cacheDir, "picked_demo_app-debug.apk")
    val picked =
      ApkPackageInstaller.pickBestApkFromFiles(
        apks = listOf(bridgeFile, appDebugFile),
        supportedAbis = arrayOf("arm64-v8a"),
      )
    assertEquals(appDebugFile.name, picked?.name)

    // 2. Gradle source export zip that bundles a root bridge.apk (no app-debug.apk yet) -> builds source in Termux!
    val sourceWithBridgeZip = File(context.cacheDir, "src_with_bridge_${System.currentTimeMillis()}.zip")
    ZipOutputStream(FileOutputStream(sourceWithBridgeZip)).use { zos ->
      zos.putNextEntry(ZipEntry("bridge.apk"))
      zos.write("fake-bridge-apk".toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("settings.gradle.kts"))
      zos.write("rootProject.name = \"MyApp\"".toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("app/build.gradle.kts"))
      zos.write("android { defaultConfig { applicationId = \"com.example.myapp\" } }".toByteArray())
      zos.closeEntry()
    }
    val srcClass =
      sourceWithBridgeZip.inputStream().use { com.example.engine.ExportFolderWatcher.inspectZipArchiveContents(it) }
    assertTrue(srcClass.hasGradleProject)
    assertTrue(srcClass.shouldBuildSourceProject)
    assertFalse(srcClass.shouldExtractApk)
    sourceWithBridgeZip.delete()

    // 3. Zip containing BOTH bridge.apk in root AND app/build/outputs/apk/debug/app-debug.apk -> extracts app-debug.apk
    val bothApksZip = File(context.cacheDir, "both_apks_${System.currentTimeMillis()}.zip")
    ZipOutputStream(FileOutputStream(bothApksZip)).use { zos ->
      zos.putNextEntry(ZipEntry("bridge.apk"))
      zos.write("fake-bridge-apk".toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("app/build/outputs/apk/debug/app-debug.apk"))
      zos.write("fake-app-debug".toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("settings.gradle.kts"))
      zos.write("rootProject.name = \"MyApp\"".toByteArray())
      zos.closeEntry()
    }
    val bothClass =
      bothApksZip.inputStream().use { com.example.engine.ExportFolderWatcher.inspectZipArchiveContents(it) }
    assertTrue(bothClass.shouldExtractApk)
    assertFalse(bothClass.shouldBuildSourceProject)
    bothApksZip.delete()

    // 4. Verify updated Termux downloads auto-pipeline bash script still passes bash -n
    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
      )
    val bashBin = File("/usr/bin/bash").takeIf { it.exists() } ?: File("/bin/bash").takeIf { it.exists() }
    if (bashBin != null) {
      val proc = ProcessBuilder(bashBin.absolutePath, "-n").start()
      proc.outputStream.bufferedWriter().use { it.write(dlCmd) }
      val stderr = proc.errorStream.bufferedReader().readText()
      assertEquals("bash -n failed for downloads pipeline script: $stderr", 0, proc.waitFor())
    }
  }

  @Test
  fun `installed via tracks GitHub vs Exports accurately and switches when reinstalled from other source`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    val ghStagedApk = File(context.cacheDir, "rodeo_run55_app-debug.apk").apply { writeText("gh-apk") }
    val exportBuiltDir = File(context.cacheDir, "ai-studio/built_apks").apply { mkdirs() }
    val exportApk = File(exportBuiltDir, "MyApp_app-debug.apk").apply { writeText("export-apk") }

    // Stage GitHub repo in snapshot
    WidgetSyncEngine.saveTrackedRepos(context, listOf("sfw5/rodeo"))
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/rodeo",
              runNumber = 55,
              stage = WidgetRepoStage.STAGED,
              stagedApkPath = ghStagedApk.absolutePath,
              apkPackageName = "com.example.demoapp",
            ),
          ),
      ),
    )

    // 1. Source detection classifies GitHub staged APK vs Export Termux APK
    assertEquals(
      com.example.widget.InstallSource.GITHUB,
      WidgetSyncEngine.detectInstallSourceForApk(context, ghStagedApk),
    )
    assertEquals(
      com.example.widget.InstallSource.EXPORTS,
      WidgetSyncEngine.detectInstallSourceForApk(context, exportApk),
    )

    // 2. Recording a GitHub install resolves as GITHUB and persists through snapshot round-trip
    val ghSha = "a".repeat(64)
    WidgetSyncEngine.recordInstalledSource(
      context,
      com.example.widget.InstalledViaRecord(
        displayName = "sfw5/rodeo",
        packageName = "com.example.demoapp",
        source = com.example.widget.InstallSource.GITHUB,
        versionName = "1.0.55",
        versionCode = 55L,
        installedAtMs = 1_735_000_000_000L,
        runNumber = 55,
        apkSha256 = ghSha,
        apkFileName = ghStagedApk.name,
      ),
    )
    assertEquals(
      com.example.widget.InstallSource.GITHUB,
      WidgetSyncEngine.resolveInstalledViaForRepo(
        context = context,
        repoSlug = "sfw5/rodeo",
        packageName = "com.example.demoapp",
        liveApkSha256 = ghSha,
      ),
    )

    // 3. Reinstalling same app from Exports with a new SHA switches source to EXPORTS
    val expSha = "b".repeat(64)
    WidgetSyncEngine.recordInstalledSource(
      context,
      com.example.widget.InstalledViaRecord(
        displayName = "sfw5/rodeo",
        packageName = "com.example.demoapp",
        source = com.example.widget.InstallSource.EXPORTS,
        versionName = "1.0.56",
        versionCode = 56L,
        installedAtMs = 1_735_010_000_000L,
        apkSha256 = expSha,
        apkFileName = exportApk.name,
      ),
    )
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/rodeo",
              stage = WidgetRepoStage.INSTALLED,
              apkPackageName = "com.example.demoapp",
              isInstalledOnDevice = true,
              installedApkSha256 = expSha,
            ),
          ),
      ),
    )
    val loaded = WidgetSyncEngine.loadSnapshot(context).repos.first()
    assertEquals(com.example.widget.InstallSource.EXPORTS, loaded.installedVia)
    val details = WidgetSyncEngine.resolveInstalledViaDetails(context, loaded)
    assertEquals(com.example.widget.InstallSource.EXPORTS, details.source)
    assertEquals(exportApk.name, details.apkFileName)

    ghStagedApk.delete()
    exportApk.delete()
  }

  @Test
  fun `unified version code system and foreground Termux window command work without pipe subshell loss`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/ai-studio/rodeo.zip",
        outputDir = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "rodeo",
        minVersionCode = 83L,
      )

    // 1. Must NOT run bump_project_version inside a pipe subshell (which previously dropped NEXT_VC & env exports)
    assertFalse(
      "bump_project_version must not be piped into tee",
      singleCmd.contains("bump_project_version \"\$SRC_ROOT\" \"\$SLUG\" \"\$FLOOR_VC\" | tee"),
    )
    assertTrue(singleCmd.contains("1704067200"))
    assertTrue(singleCmd.contains("export AW_VERSION_CODE=\"\$NEXT_VC\""))
    assertTrue(singleCmd.contains("export AW_VERSION_NAME=\"\$NEXT_VN\""))
    assertTrue(singleCmd.contains("aw_version.init.gradle"))
    assertTrue(singleCmd.contains("finalizeDsl"))

    // 2. Foreground Termux window command tails live log and passes bash -n
    val windowCmd =
      com.example.engine.TermuxApkBuilder.buildOpenTermuxWindowCommand(
        "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
      )
    assertTrue(windowCmd.contains("last_build.log"))
    assertTrue(windowCmd.contains(".build_status"))
    assertTrue(windowCmd.contains("pipeline.lock/pid"))
    assertTrue(windowCmd.contains("exec bash -l"))

    val bashBin = File("/usr/bin/bash").takeIf { it.exists() } ?: File("/bin/bash").takeIf { it.exists() }
    if (bashBin != null) {
      // Syntax check both scripts
      for ((label, script) in listOf("build" to singleCmd, "window" to windowCmd)) {
        val proc = ProcessBuilder(bashBin.absolutePath, "-n").start()
        proc.outputStream.bufferedWriter().use { it.write(script) }
        val stderr = proc.errorStream.bufferedReader().readText()
        assertEquals("bash -n failed for $label script: $stderr", 0, proc.waitFor())
      }

      // 3. Execute bump_project_version in real bash against a project with the legacy if/else versionName
      val tempHome = File(context.cacheDir, "aw_ver_home_${System.currentTimeMillis()}").apply { mkdirs() }
      File(tempHome, ".archivewatcher").mkdirs()
      val fakeProj = File(tempHome, "proj").apply { mkdirs() }
      val fakeApp = File(fakeProj, "app").apply { mkdirs() }
      File(fakeApp, "build.gradle.kts").writeText(
        """
        android {
          defaultConfig {
            applicationId = "com.aistudio.archivewatcher.zpvktm"
            val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
            versionCode = if (ciRunNumber != null && ciRunNumber > 1) ciRunNumber else 2
            versionName = if (ciRunNumber != null && ciRunNumber > 1) "1.1.${'$'}ciRunNumber" else "1.1.0"
          }
        }
        """.trimIndent(),
      )

      val fnStart = singleCmd.indexOf("bump_project_version() {")
      val fnEnd = singleCmd.indexOf("\n      sync_keystore", fnStart).takeIf { it > fnStart }
        ?: singleCmd.indexOf("\nsync_keystore", fnStart)
      assertTrue("Could not locate bump_project_version in script", fnStart >= 0 && fnEnd > fnStart)
      val fnBody = singleCmd.substring(fnStart, fnEnd)
      val testScript =
        """
        export HOME="${tempHome.absolutePath}"
        $fnBody
        bump_project_version "${fakeProj.absolutePath}" "rodeo" 83
        printf 'RESULT|%s|%s|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME" "${'$'}GITHUB_RUN_NUMBER" "${'$'}AW_VERSION_INIT_SCRIPT"
        """.trimIndent()

      val runProc = ProcessBuilder(bashBin.absolutePath, "-c", testScript).start()
      val stdout = runProc.inputStream.bufferedReader().readText()
      val stderr = runProc.errorStream.bufferedReader().readText()
      assertEquals("bump_project_version bash test failed: $stderr", 0, runProc.waitFor())
      val resultLine = stdout.lines().firstOrNull { it.startsWith("RESULT|") }.orEmpty()
      assertTrue("Expected RESULT line, got: $stdout", resultLine.isNotBlank())
      val parts = resultLine.split("|")
      val vc = parts[1].toLong()
      val vn = parts[2]
      val ghRun = parts[3].toLong()
      val initScript = File(parts[4])
      assertTrue("Expected unified epoch-offset versionCode > 83, got $vc", vc > 83L)
      assertEquals(vc, ghRun)
      assertTrue("Expected unified versionName 1.1.yyMMdd.HHmmss, got $vn", Regex("""^1\.1\.\d{6}\.\d{6}$""").matches(vn))
      assertTrue("Expected aw_version.init.gradle to be created", initScript.exists() && initScript.readText().contains("finalizeDsl"))

      tempHome.deleteRecursively()
    }
  }

  @Test
  fun `app icon notification dot posts on new build or compile and clears when opened or installed`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    com.example.widget.WidgetNotificationHelper.cancelAllNotifications(context)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    // 1. Channels configure launcher badge dots explicitly (off for background sync, on for builds & badge dot)
    com.example.widget.WidgetNotificationHelper.ensureChannels(context)
    val syncChannel = notifMgr.getNotificationChannel(com.example.widget.WidgetNotificationHelper.CHANNEL_SYNC)
    val buildsChannel = notifMgr.getNotificationChannel(com.example.widget.WidgetNotificationHelper.CHANNEL_BUILDS)
    val badgeChannel = notifMgr.getNotificationChannel(com.example.widget.WidgetNotificationHelper.CHANNEL_BUILD_BADGE)
    assertNotNull(syncChannel)
    assertNotNull(buildsChannel)
    assertNotNull(badgeChannel)
    assertFalse(syncChannel!!.canShowBadge())
    assertTrue(buildsChannel!!.canShowBadge())
    assertTrue(badgeChannel!!.canShowBadge())

    // 2. While backgrounded with an active compiling build, syncAppBadgeDot posts the unified progress notification
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/rodeo",
              runNumber = 90,
              stage = WidgetRepoStage.BUILDING,
              progressPercent = 45,
            ),
          ),
      ),
    )
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)
    val compilingNotif = shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID)
    assertNotNull("Expected unified notification for active build", compilingNotif)
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    assertEquals(1, compilingNotif!!.number)
    assertTrue(
      compilingNotif.extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty().contains("Compiling"),
    )

    // 3. When a new build is READY and a Termux compile is also running, unified notification reflects both
    com.example.engine.TermuxApkBuilder.recordJob(
      context,
      com.example.engine.TermuxBuildJob(
        id = "dot_test_job",
        projectName = "ExportApp",
        zipName = "export.zip",
        extractedSourceDir = "",
        sharedInputPath = "/tmp/export.zip",
        sharedOutputDir = "/tmp/out",
        variant = "debug",
        statusText = "Compiling v1.1.261224.1439 (debug APK)…",
        triggeredAtMs = System.currentTimeMillis(),
      ),
    )
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/rodeo",
              runNumber = 90,
              stage = WidgetRepoStage.READY,
              progressPercent = 100,
              downloadUrl = "https://example.com/90.zip",
            ),
          ),
      ),
    )
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)
    val combinedNotif = shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID)
    assertNotNull(combinedNotif)
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    assertEquals(2, combinedNotif!!.number)
    assertTrue(
      combinedNotif.extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty().contains("1 new build ready"),
    )

    // 4. Opening the app clears the unified notification when no monitor or approval is active
    com.example.widget.WidgetNotificationHelper.onActivityStarted(context)
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID))
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))

    // 5. Returning to background after everything is installed keeps the notification cleared
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/rodeo",
              runNumber = 90,
              stage = WidgetRepoStage.INSTALLED,
              isInstalledOnDevice = true,
            ),
          ),
      ),
    )
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID))
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
  }

  @Test
  fun `doesExportPredateInstall flags older versions and earlier timestamps without hiding updates`() {
    val installed =
      com.example.engine.InstalledAppInfo(
        packageName = "com.example.app",
        versionName = "1.2.0",
        versionCode = 100L,
        lastUpdateTime = 5_000L,
        apkSha256 = "abc",
      )

    // Not installed -> never predates
    assertFalse(ApkPackageInstaller.doesExportPredateInstall(null, 50L, 1_000L))
    // Older versionCode -> always predates even if copied later
    assertTrue(ApkPackageInstaller.doesExportPredateInstall(installed, 99L, 9_000L))
    // Newer versionCode -> never predates even if timestamp is older
    assertFalse(ApkPackageInstaller.doesExportPredateInstall(installed, 101L, 1_000L))
    // Same versionCode with older export timestamp -> predates
    assertTrue(ApkPackageInstaller.doesExportPredateInstall(installed, 100L, 4_000L))
    // Same versionCode with newer export timestamp -> keep as update candidate
    assertFalse(ApkPackageInstaller.doesExportPredateInstall(installed, 100L, 6_000L))
    // Missing versionCode falls back to timestamp comparison
    assertTrue(ApkPackageInstaller.doesExportPredateInstall(installed, 0L, 4_999L))
    assertFalse(ApkPackageInstaller.doesExportPredateInstall(installed, 0L, 5_000L))
  }

  @Test
  fun `newer installed version is never shown as an update and termux disables configuration cache`() = kotlinx.coroutines.test.runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    val pkg = "com.example.newer.installed"
    val installedApk = File(context.cacheDir, "installed_v200.apk").apply { writeText("installed-v200-bytes") }
    val olderStagedApk = File(context.cacheDir, "staged_v150.apk").apply { writeText("staged-v150-bytes") }
    val appInfo =
      android.content.pm.ApplicationInfo().apply {
        packageName = pkg
        sourceDir = installedApk.absolutePath
      }
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = pkg
        versionName = "2.0.0"
        @Suppress("DEPRECATION")
        versionCode = 200
        longVersionCode = 200L
        lastUpdateTime = 1_750_000_000_000L
        applicationInfo = appInfo
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

    val stagedItem =
      RepoWidgetItem(
        repoSlug = "owner/newerapp",
        runNumber = 15,
        stage = WidgetRepoStage.STAGED,
        badgeText = "UPDATE",
        stagedApkPath = olderStagedApk.absolutePath,
        apkPackageName = pkg,
        apkVersionName = "1.5.0",
        apkVersionCode = 150L,
        apkSha256 = ApkPackageInstaller.computeFileSha256(olderStagedApk).orEmpty(),
        installedVersionName = "2.0.0",
        installedVersionCode = 200L,
        installedApkSha256 = ApkPackageInstaller.computeFileSha256(installedApk).orEmpty(),
        isInstalledOnDevice = true,
      )
    assertTrue(stagedItem.isInstalledNewerThanCandidate)
    assertTrue(stagedItem.isEffectivelyInstalled)
    assertEquals(0, com.example.widget.WidgetSnapshot(repos = listOf(stagedItem)).readyToInstallCount)

    WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot(repos = listOf(stagedItem)))
    val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(context)
    val updated = reconciled.repos.first()
    assertEquals(WidgetRepoStage.INSTALLED, updated.stage)
    assertEquals("INSTALLED", updated.badgeText)

    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/demo.zip",
        outputDir = "/storage/emulated/0/Download/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "demo",
      )
    assertTrue(singleCmd.contains("--no-configuration-cache"))
    assertTrue(singleCmd.contains("onVariants"))

    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download",
        returnPackageName = context.packageName,
      )
    assertTrue(dlCmd.contains("--no-configuration-cache"))
    assertTrue(dlCmd.contains("onVariants"))

    installedApk.delete()
    olderStagedApk.delete()
  }

  @Test
  fun `reconcile updates installed version and detailText without staged file and matches two-char repos`(): Unit = kotlinx.coroutines.runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    val pkg = "com.example.xx"
    val installedApk = File(context.cacheDir, "installed_xx_v250.apk").apply { writeText("installed-xx-v250") }
    val appInfo =
      android.content.pm.ApplicationInfo().apply {
        packageName = pkg
        sourceDir = installedApk.absolutePath
      }
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = pkg
        versionName = "1.1.261225.1600"
        @Suppress("DEPRECATION")
        versionCode = 250
        longVersionCode = 250L
        lastUpdateTime = 1_760_000_000_000L
        applicationInfo = appInfo
      }
    org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

    // 1. Two-character repo token ("sfw5/xx") matches exact package segment without false partial matches
    assertEquals(
      pkg,
      WidgetSyncEngine.matchPackageFromCandidates(
        repoSlug = "sfw5/xx",
        candidates = listOf(pkg to "XX", "com.example.maxx" to "Maxx"),
      ),
    )

    // 2. Installed item whose staged file was cleared and device was updated to a newer version
    val staleInstalledItem =
      RepoWidgetItem(
        repoSlug = "sfw5/xx",
        runNumber = 10,
        stage = WidgetRepoStage.INSTALLED,
        badgeText = "INSTALLED",
        detailText = "v1.1.261224.1000 · Installed yesterday",
        downloadUrl = "https://api.github.com/repos/sfw5/xx/actions/artifacts/10/zip",
        stagedApkPath = "",
        apkPackageName = pkg,
        apkVersionName = "1.1.261224.1000",
        apkVersionCode = 120L,
        apkSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
        installedVersionName = "1.1.261224.1000",
        installedVersionCode = 120L,
        isInstalledOnDevice = true,
      )
    // 3. Installed item with blank sha and no staged file still refreshes detailText with live version
    val noShaInstalledItem =
      RepoWidgetItem(
        repoSlug = "sfw5/xx-nosha",
        runNumber = 11,
        stage = WidgetRepoStage.INSTALLED,
        badgeText = "INSTALLED",
        detailText = "v1.0.0 · Installed yesterday",
        apkPackageName = pkg,
        installedVersionName = "1.0.0",
        installedVersionCode = 100L,
        isInstalledOnDevice = true,
      )
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(repos = listOf(staleInstalledItem, noShaInstalledItem)),
    )

    val reconciled = WidgetSyncEngine.reconcileWithDevicePackages(context)
    val updatedPrimary = reconciled.repos.first { it.repoSlug == "sfw5/xx" }
    assertEquals(WidgetRepoStage.INSTALLED, updatedPrimary.stage)
    assertEquals("INSTALLED", updatedPrimary.badgeText)
    assertEquals(250L, updatedPrimary.installedVersionCode)
    assertEquals("1.1.261225.1600", updatedPrimary.installedVersionName)
    assertTrue("Expected updated version in detailText, got: ${updatedPrimary.detailText}", updatedPrimary.detailText.contains("1.1.261225.1600"))

    val updatedNoSha = reconciled.repos.first { it.repoSlug == "sfw5/xx-nosha" }
    assertEquals(250L, updatedNoSha.installedVersionCode)
    assertEquals("1.1.261225.1600", updatedNoSha.installedVersionName)
    assertTrue("Expected updated version in detailText, got: ${updatedNoSha.detailText}", updatedNoSha.detailText.contains("1.1.261225.1600"))

    installedApk.delete()
  }

  @Test
  fun `Termux version bump passes Gradle properties and handles multiline and single-quoted versionName`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/demo.zip",
        outputDir = "/storage/emulated/0/Download/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "demo",
      )
    assertTrue(singleCmd.contains("-PawVersionCode=\"\$NEXT_VC\""))
    assertTrue(singleCmd.contains("-PawVersionName=\"\$NEXT_VN\""))
    assertTrue(singleCmd.contains("proj.findProperty(\"awVersionCode\")"))
    assertTrue(singleCmd.contains("proj.afterEvaluate"))

    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download",
        returnPackageName = context.packageName,
      )
    assertTrue(dlCmd.contains("-PawVersionCode=\"\$NEXT_VC\""))
    assertTrue(dlCmd.contains("-PawVersionName=\"\$NEXT_VN\""))

    val bashBin = File("/usr/bin/bash").takeIf { it.exists() } ?: File("/bin/bash").takeIf { it.exists() }
    if (bashBin != null) {
      val syntaxProc = ProcessBuilder(bashBin.absolutePath, "-n").start()
      syntaxProc.outputStream.bufferedWriter().use { it.write(dlCmd) }
      assertEquals("bash -n failed for downloads pipeline", 0, syntaxProc.waitFor())

      val tempHome = File(context.cacheDir, "aw_ver_multi_${System.currentTimeMillis()}").apply { mkdirs() }
      File(tempHome, ".archivewatcher").mkdirs()

      // Case A: multiline Kotlin DSL versionName (like app/build.gradle.kts)
      val multiProj = File(tempHome, "multi/app").apply { mkdirs() }
      File(multiProj, "build.gradle.kts").writeText(
        """
        android {
          defaultConfig {
            applicationId = "com.example.multiline"
            versionCode = 10
            versionName =
              providers.environmentVariable("AW_VERSION_NAME").orNull
                ?.takeIf { it.isNotBlank() }
                ?: "1.1.260101.0000"
          }
        }
        """.trimIndent(),
      )

      // Case B: single-quoted Groovy versionName
      val groovyProj = File(tempHome, "groovy/app").apply { mkdirs() }
      val groovyGradle =
        File(groovyProj, "build.gradle").apply {
          writeText(
            """
            android {
              defaultConfig {
                applicationId 'com.example.groovy'
                versionCode 12
                versionName '2.3.0'
              }
            }
            """.trimIndent(),
          )
        }

      val fnStart = singleCmd.indexOf("bump_project_version() {")
      val fnEnd = singleCmd.indexOf("\n      sync_keystore", fnStart).takeIf { it > fnStart }
        ?: singleCmd.indexOf("\nsync_keystore", fnStart)
      val fnBody = singleCmd.substring(fnStart, fnEnd)
      val testScript =
        """
        export HOME="${tempHome.absolutePath}"
        $fnBody
        bump_project_version "${multiProj.parentFile!!.absolutePath}" "multi" 0
        printf 'MULTI|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        bump_project_version "${groovyProj.parentFile!!.absolutePath}" "groovy" 0
        printf 'GROOVY|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        """.trimIndent()

      val runProc = ProcessBuilder(bashBin.absolutePath, "-c", testScript).start()
      val stdout = runProc.inputStream.bufferedReader().readText()
      val stderr = runProc.errorStream.bufferedReader().readText()
      assertEquals("multiline/groovy bash test failed: $stderr", 0, runProc.waitFor())

      val multiLine = stdout.lines().first { it.startsWith("MULTI|") }.split("|")
      assertTrue("Expected 1.1.yyMMdd.HHmmss for multiline versionName, got ${multiLine[2]}", Regex("""^1\.1\.\d{6}\.\d{6}$""").matches(multiLine[2]))

      val groovyLine = stdout.lines().first { it.startsWith("GROOVY|") }.split("|")
      assertTrue("Expected 2.3.yyMMdd.HHmmss for groovy versionName, got ${groovyLine[2]}", Regex("""^2\.3\.\d{6}\.\d{6}$""").matches(groovyLine[2]))
      val rewrittenGroovy = groovyGradle.readText()
      assertTrue("Expected Groovy single-quoted versionName to be rewritten, got:\n$rewrittenGroovy", rewrittenGroovy.contains("versionName '${groovyLine[2]}'"))

      tempHome.deleteRecursively()
    }
  }

  @Test
  fun `notification badge counts new builds downloads and pending installs accurately`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

    val stagedApk = File(context.cacheDir, "badge_staged_demo.apk").apply { writeText("staged-apk-bytes") }
    val termuxApk = File(context.cacheDir, "badge_termux_demo.apk").apply { writeText("termux-apk-bytes") }

    val repos =
      listOf(
        RepoWidgetItem(repoSlug = "owner/building", stage = WidgetRepoStage.BUILDING),
        RepoWidgetItem(repoSlug = "owner/queued", stage = WidgetRepoStage.QUEUED),
        RepoWidgetItem(
          repoSlug = "owner/download-ready",
          stage = WidgetRepoStage.READY,
          downloadUrl = "https://example.com/a.zip",
        ),
        RepoWidgetItem(
          repoSlug = "owner/downloading",
          stage = WidgetRepoStage.DOWNLOADING,
          downloadUrl = "https://example.com/b.zip",
        ),
        RepoWidgetItem(
          repoSlug = "owner/staged-install",
          stage = WidgetRepoStage.STAGED,
          stagedApkPath = stagedApk.absolutePath,
        ),
        RepoWidgetItem(
          repoSlug = "owner/already-installed",
          stage = WidgetRepoStage.INSTALLED,
          isInstalledOnDevice = true,
        ),
      )

    val readyTermuxJob =
      com.example.engine.TermuxBuildJob(
        id = "termux_ready_badge",
        projectName = "ExportReady",
        zipName = "export.zip",
        extractedSourceDir = "",
        sharedInputPath = "/tmp/export.zip",
        sharedOutputDir = "/tmp/out",
        variant = "debug",
        statusText = "APK ready — tap Install",
        triggeredAtMs = System.currentTimeMillis(),
        builtApkPath = termuxApk.absolutePath,
      )

    // 2 CI building/queued + 1 queued Termux build = 3 newBuilds
    // 1 READY + 1 DOWNLOADING = 2 downloads
    // 1 STAGED APK + 1 distinct ready Termux APK = 2 installs -> total 7
    val summary =
      com.example.widget.WidgetNotificationHelper.computeBadgeSummary(
        repos = repos,
        termuxRecentJobs = listOf(readyTermuxJob),
        queuedTermuxBuildCount = 1,
      )
    assertEquals(3, summary.newBuildsCount)
    assertEquals(2, summary.downloadsCount)
    assertEquals(2, summary.installsCount)
    assertEquals(4, summary.readyCount)
    assertEquals(7, summary.totalCount)

    // Unified notification reflects totalCount and breakdown when backgrounded
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    WidgetSyncEngine.saveTrackedRepos(context, repos.map { it.repoSlug })
    WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot(repos = repos))
    com.example.engine.TermuxApkBuilder.recordJob(context, readyTermuxJob)
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)

    val badgeNotif = shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID)
    assertNotNull(badgeNotif)
    assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    // Persisted snapshot + 1 recorded Termux job (queued count = 0 in prefs) -> 2 + 2 + 2 = 6
    assertEquals(6, badgeNotif!!.number)
    val bodyText = badgeNotif.extras.getString(android.app.Notification.EXTRA_TEXT).orEmpty()
    assertTrue("Expected breakdown in notification text, got: $bodyText", bodyText.contains("2 building"))
    assertTrue("Expected downloads in notification text, got: $bodyText", bodyText.contains("2 to download"))
    assertTrue("Expected installs in notification text, got: $bodyText", bodyText.contains("2 to install"))

    stagedApk.delete()
    termuxApk.delete()
  }

  @Test
  fun `ai studio export zip with stale build-outputs apks builds from source and bumps above installed floor`() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    // 1. Stale .build-outputs/app-release.apk & app-debug.apk inside a Gradle source zip MUST NOT
    // bypass Termux compilation/version bumping
    val zipBytes = java.io.ByteArrayOutputStream().use { baos ->
      java.util.zip.ZipOutputStream(baos).use { zos ->
        fun addEntry(name: String, content: String) {
          zos.putNextEntry(java.util.zip.ZipEntry(name))
          zos.write(content.toByteArray(Charsets.UTF_8))
          zos.closeEntry()
        }
        addEntry("archive-watcher/settings.gradle.kts", "rootProject.name = \"Archive Watcher\"")
        addEntry("archive-watcher/app/build.gradle.kts", "android { defaultConfig { applicationId = \"com.aistudio.archivewatcher.zpvktm\"; versionCode = 2; versionName = \"1.1.0\" } }")
        addEntry("archive-watcher/.build-outputs/app-release.apk", "stale-publish-apk-v1.1.0")
        addEntry("archive-watcher/.build-outputs/app-debug.apk", "stale-debug-apk")
      }
      baos.toByteArray()
    }
    val classification =
      com.example.engine.ExportFolderWatcher.inspectZipArchiveContents(java.io.ByteArrayInputStream(zipBytes))
    assertTrue("Expected Gradle project to be detected", classification.hasGradleProject)
    assertFalse("Stale .build-outputs APKs must not count as primary built APK", classification.hasDirectInstallableAppApk)
    assertTrue("AI Studio export zip must build from source in Termux", classification.shouldBuildSourceProject)
    assertFalse("Must not directly extract stale .build-outputs APK", classification.shouldExtractApk)

    // Genuine Gradle output under app/build/outputs/apk/ still counts as direct APK
    assertTrue(com.example.engine.ExportFolderWatcher.isPrimaryBuiltApkZipEntry("app/build/outputs/apk/debug/app-debug.apk"))
    assertFalse(com.example.engine.ExportFolderWatcher.isPrimaryBuiltApkZipEntry(".build-outputs/app-release.apk"))
    assertFalse(com.example.engine.ExportFolderWatcher.isPrimaryBuiltApkZipEntry("my-app/.build-outputs/app-debug.apk"))

    // 2. pickBestApkFromFiles breaks equal-score ties by newest lastModified
    val staleRel = File(context.cacheDir, "app-release.apk").apply {
      writeText("old-release")
      setLastModified(1_700_000_000_000L)
    }
    val newerDbg = File(context.cacheDir, "app-debug.apk").apply {
      writeText("new-debug")
      setLastModified(1_800_000_000_000L)
    }
    val picked = ApkPackageInstaller.pickBestApkFromFiles(listOf(staleRel, newerDbg))
    assertEquals(newerDbg.absolutePath, picked?.absolutePath)
    staleRel.delete()
    newerDbg.delete()

    // 3. Termux scripts exclude .build-outputs/, clean stale .build-outputs/, and bump above installed floor
    val floors = mapOf("com.aistudio.archivewatcher.zpvktm" to 120_000_000L)
    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = context.packageName,
        installedVersionFloors = floors,
      )
    assertTrue(dlCmd.contains(".build-outputs"))
    assertTrue(dlCmd.contains("com.aistudio.archivewatcher.zpvktm=120000000"))

    val bashBin = File("/bin/bash").takeIf { it.exists() } ?: File("/usr/bin/bash")
    if (bashBin.exists()) {
      val tempHome = File(context.cacheDir, "bump_floor_test_${System.nanoTime()}").apply { mkdirs() }
      File(tempHome, ".archivewatcher").mkdirs()
      val fakeProj = File(tempHome, "proj").apply { mkdirs() }
      File(fakeProj, "app").mkdirs()
      File(fakeProj, "app/build.gradle.kts").writeText(
        """
        android {
          defaultConfig {
            applicationId = "com.aistudio.archivewatcher.zpvktm"
            versionCode = 2
            versionName = "1.1.0"
          }
        }
        """.trimIndent(),
      )
      val singleCmd =
        com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
          inputPath = "/tmp/fake.zip",
          outputDir = "/tmp/out",
          variant = "debug",
          returnPackageName = context.packageName,
          projectSlug = "rodeo",
          installedVersionFloors = floors,
        )
      val fnStart = singleCmd.indexOf("bump_project_version() {")
      val fnEnd = singleCmd.indexOf("\n      sync_keystore", fnStart).takeIf { it > fnStart }
        ?: singleCmd.indexOf("\nsync_keystore", fnStart)
      assertTrue("Could not locate bump_project_version", fnStart >= 0 && fnEnd > fnStart)
      val fnBody = singleCmd.substring(fnStart, fnEnd)
      val testScript =
        """
        export HOME="${tempHome.absolutePath}"
        $fnBody
        FLOORS='com.aistudio.archivewatcher.zpvktm=120000000'
        bump_project_version "${fakeProj.absolutePath}" "rodeo" 0 "${'$'}FLOORS"
        printf 'RUN1|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        bump_project_version "${fakeProj.absolutePath}" "rodeo" 0 "${'$'}FLOORS"
        printf 'RUN2|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        """.trimIndent()
      val proc = ProcessBuilder(bashBin.absolutePath, "-c", testScript).start()
      val stdout = proc.inputStream.bufferedReader().readText()
      val stderr = proc.errorStream.bufferedReader().readText()
      assertEquals("bump_project_version floor test failed: $stderr", 0, proc.waitFor())
      val run1 = stdout.lines().first { it.startsWith("RUN1|") }.split("|")
      val run2 = stdout.lines().first { it.startsWith("RUN2|") }.split("|")
      val vc1 = run1[1].toLong()
      val vn1 = run1[2]
      val vc2 = run2[1].toLong()
      val vn2 = run2[2]
      assertTrue("First build must exceed installed floor 120000000, got $vc1", vc1 >= 120_000_001L)
      assertTrue("Second build must strictly increment versionCode ($vc1 -> $vc2)", vc2 > vc1)
      assertTrue("Back-to-back builds must never produce duplicate versionName ($vn1 == $vn2)", vn1 != vn2)
      tempHome.deleteRecursively()
    }
  }

  @Test
  fun `update and last install timestamps format clearly across repo states`() {
    val cal = java.util.Calendar.getInstance()
    cal.set(2026, java.util.Calendar.DECEMBER, 25, 17, 45, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    val nowMs = cal.timeInMillis

    cal.set(2026, java.util.Calendar.DECEMBER, 25, 17, 30, 0)
    val updateMs = cal.timeInMillis

    cal.set(2026, java.util.Calendar.DECEMBER, 25, 14, 10, 0)
    val lastInstallMs = cal.timeInMillis

    val updateItem =
      RepoWidgetItem(
        repoSlug = "owner/movement",
        stage = WidgetRepoStage.STAGED,
        isInstalledOnDevice = true,
        runUpdatedAtMs = updateMs,
        installedAtMs = lastInstallMs,
      )
    assertEquals(
      "Update: Today, 17:30 · Last install: Today, 14:10",
      WidgetSyncEngine.formatUpdateAndInstallTimestamps(updateItem, nowMs = nowMs),
    )

    val installedItem =
      RepoWidgetItem(
        repoSlug = "owner/movement",
        stage = WidgetRepoStage.INSTALLED,
        isInstalledOnDevice = true,
        runUpdatedAtMs = updateMs,
        installedAtMs = lastInstallMs,
      )
    assertEquals(
      "Build: Today, 17:30 · Last install: Today, 14:10",
      WidgetSyncEngine.formatUpdateAndInstallTimestamps(installedItem, nowMs = nowMs),
    )

    val freshItem =
      RepoWidgetItem(
        repoSlug = "owner/movement",
        stage = WidgetRepoStage.READY,
        isInstalledOnDevice = false,
        runUpdatedAtMs = 0L,
      )
    assertEquals(
      "Built: Today, 17:30",
      WidgetSyncEngine.formatUpdateAndInstallTimestamps(
        freshItem,
        nowMs = nowMs,
        stagedApkModifiedMs = updateMs,
      ),
    )

    val buildingItem =
      RepoWidgetItem(
        repoSlug = "owner/movement",
        stage = WidgetRepoStage.BUILDING,
        isInstalledOnDevice = true,
        runUpdatedAtMs = updateMs,
        installedAtMs = lastInstallMs,
      )
    assertEquals(
      "Started: Today, 17:30 · Last install: Today, 14:10",
      WidgetSyncEngine.formatUpdateAndInstallTimestamps(buildingItem, nowMs = nowMs),
    )
  }

  @Test
  fun `hands-free auto pipeline upgrades legacy defaults and notifies built without confirm prompt`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE)
    // Simulate legacy saved settings from an earlier install before hands-free defaults
    prefs.edit().clear()
      .putBoolean("auto_download_enabled", false)
      .putBoolean("auto_install_enabled", false)
      .putBoolean("confirm_before_install", true)
      .commit()

    val migrated = WidgetSyncEngine.loadConfig(context)
    assertTrue(migrated.autoWatchEnabled)
    assertTrue(migrated.autoDownloadEnabled)
    assertTrue(migrated.autoInstallEnabled)
    assertFalse(migrated.confirmBeforeInstall)

    // Subsequent explicit user changes are preserved across reloads
    WidgetSyncEngine.saveConfirmBeforeInstall(context, true)
    assertTrue(WidgetSyncEngine.loadConfig(context).confirmBeforeInstall)
    WidgetSyncEngine.saveConfirmBeforeInstall(context, false)
    assertFalse(WidgetSyncEngine.loadConfig(context).confirmBeforeInstall)

    // Built notification in hands-free mode says installing automatically (not Confirm Update)
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    val tempApk = File(context.cacheDir, "hands_free_movement.apk").apply { writeText("fake-apk-bytes") }
    com.example.widget.WidgetNotificationHelper.showExportBuiltNotification(
      context = context,
      apkFile = tempApk,
      displayLabel = "movement",
      versionName = "1.1.261226.020000",
      autoInstalling = true,
    )
    assertEquals(1, shadowNotifMgr.allNotifications.size)
    val builtNotif = shadowNotifMgr.allNotifications.first()
    assertEquals("Build Complete · movement", builtNotif.extras.getString(android.app.Notification.EXTRA_TITLE))
    val builtText = builtNotif.extras.getString(android.app.Notification.EXTRA_TEXT).orEmpty()
    assertTrue("Expected auto-install status in built notification, got: $builtText", builtText.contains("installing automatically"))
    assertTrue("Built notification should not ask to confirm", builtNotif.actions == null || builtNotif.actions.isEmpty())

    tempApk.delete()
  }

  @Test
  fun `pending install map isolates concurrent packages and preserves pending approval notifications`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()

    val pkgA = "com.example.alpha"
    val pkgB = "com.example.beta"
    val now = System.currentTimeMillis()
    val entryA =
      org.json.JSONObject().apply {
        put("repoSlug", "owner/alpha")
        put("packageName", pkgA)
        put("versionName", "1.1.261226.100001")
        put("expectedVersionCode", 101L)
        put("startedAtMs", now - 2_000L)
        put("installSource", "github")
      }
    val entryB =
      org.json.JSONObject().apply {
        put("repoSlug", "owner/beta")
        put("packageName", pkgB)
        put("versionName", "1.1.261226.100002")
        put("expectedVersionCode", 202L)
        put("startedAtMs", now)
        put("installSource", "termux")
      }
    prefs.edit()
      .putString("pending_install_json", entryB.toString())
      .putString(
        "pending_installs_map_json",
        org.json.JSONObject().apply {
          put(pkgA, entryA)
          put(pkgB, entryB)
        }.toString(),
      )
      .commit()

    assertEquals("owner/alpha", WidgetSyncEngine.loadPendingInstall(context, pkgA)?.repoSlug)
    assertEquals("owner/beta", WidgetSyncEngine.loadPendingInstall(context, pkgB)?.repoSlug)

    // Clearing B must leave A intact and promote A back as the fallback single entry
    WidgetSyncEngine.clearPendingInstall(context, pkgB)
    assertNull(WidgetSyncEngine.loadPendingInstall(context, pkgB))
    assertEquals("owner/alpha", WidgetSyncEngine.loadPendingInstall(context, pkgA)?.repoSlug)
    assertEquals("owner/alpha", WidgetSyncEngine.loadPendingInstall(context)?.repoSlug)

    // Pending system-install approval notification survives cancelBuildAlertNotifications and clears explicitly
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    org.robolectric.Shadows.shadowOf(context as android.app.Application)
      .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    com.example.widget.WidgetNotificationHelper.showPendingSystemInstallNotification(
      context = context,
      repoLabel = "movement",
      apkPath = "/tmp/movement.apk",
      confirmIntent = android.content.Intent("com.example.CONFIRM_TEST"),
    )
    val sysId = com.example.widget.WidgetNotificationHelper.pendingSystemInstallNotifId("movement")
    assertNotNull(shadowNotifMgr.getNotification(sysId))
    com.example.widget.WidgetNotificationHelper.cancelBuildAlertNotifications(context)
    assertNotNull(
      "Pending system-install notification must survive foreground alert cleanup",
      shadowNotifMgr.getNotification(sysId),
    )
    com.example.widget.WidgetNotificationHelper.cancelPendingSystemInstallNotification(context, "movement")
    assertNull(shadowNotifMgr.getNotification(sysId))
  }

  @Test
  fun `Termux version bump ignores commented applicationId and handles underscores and stale build-outputs`() {
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/movement.zip",
        outputDir = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = "com.aistudio.archivewatcher.zpvktm",
        projectSlug = "movement",
      )
    assertTrue(
      "applicationId grep must anchor start of line to ignore comments",
      singleCmd.contains("grep -E '^[[:space:]]*applicationId[[:space:]]*(=|[[:space:]])'"),
    )
    assertTrue(
      "init script must hook finalizeDsl and onVariants independently with logging",
      singleCmd.contains("finalizeDsl hook failed") && singleCmd.contains("onVariants hook failed"),
    )

    val dlCmd =
      com.example.engine.TermuxApkBuilder.buildDownloadsAutoPipelineCommand(
        targetDir = "/storage/emulated/0/Download/ai-studio",
        returnPackageName = "com.aistudio.archivewatcher.zpvktm",
      )
    assertTrue(
      "Downloads pipeline must remove/exclude .build-outputs before picking APKs",
      dlCmd.contains("-name \".build-outputs\"") && dlCmd.contains("! -path \"*/.build-outputs/*\""),
    )

    val tempDir = kotlin.io.path.createTempDirectory("aw_ver_comment_test").toFile()
    try {
      val fakeProj = File(tempDir, "proj").apply { mkdirs() }
      val appDir = File(fakeProj, "app").apply { mkdirs() }
      File(appDir, "build.gradle.kts").writeText(
        """
        android {
          defaultConfig {
            // applicationId = "com.old.commented"
            applicationId = "com.real.movement"
            versionCode = 1_000
            versionName = "1.2.0"
          }
        }
        """.trimIndent(),
      )
      val fnStart = singleCmd.indexOf("bump_project_version() {")
      val fnEnd = singleCmd.indexOf("\n      sync_keystore", fnStart).takeIf { it > fnStart }
        ?: singleCmd.indexOf("\n      }\n", fnStart) + 9
      val bumpFn = singleCmd.substring(fnStart, fnEnd)
      val fakeHome = File(tempDir, "home").apply { mkdirs() }
      File(fakeHome, ".archivewatcher").mkdirs()
      val script = File(tempDir, "test_bump.sh")
      script.writeText(
        """
        #!/usr/bin/env bash
        set -e
        export HOME="${fakeHome.absolutePath}"
        $bumpFn
        bump_project_version "${fakeProj.absolutePath}" "movement" 0 "com.real.movement=5000"
        printf 'RESULT|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        """.trimIndent(),
      )
      val proc = ProcessBuilder("bash", script.absolutePath).start()
      val stdout = proc.inputStream.bufferedReader().readText()
      val stderr = proc.errorStream.bufferedReader().readText()
      assertEquals("bash test failed: $stderr", 0, proc.waitFor())
      val resultLine = stdout.lineSequence().firstOrNull { it.startsWith("RESULT|") }.orEmpty().split("|")
      assertTrue("Expected versionCode > 5000 from real package floor, got $stdout", resultLine.getOrNull(1)?.toLongOrNull() ?: 0L > 5000L)
      assertTrue("Expected v1.2.yyMMdd.HHmmss, got $stdout", Regex("""^1\.2\.\d{6}\.\d{6}$""").matches(resultLine.getOrNull(2).orEmpty()))
      val verFile = File(fakeHome, ".archivewatcher/ver_com.real.movement")
      assertTrue("Expected version tracker keyed by real applicationId, not commented id", verFile.exists())
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun `closed app background resumption schedules periodic and followup jobs and survives service restart`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
    scheduler.cancelAll()

    WidgetSyncEngine.saveTrackedRepos(context, listOf("owner/demo-app"))
    WidgetSyncEngine.saveAutoWatchEnabled(context, true)

    // 1. BOOT_COMPLETED and MY_PACKAGE_REPLACED schedule both periodic and follow-up jobs
    val receiver = com.example.widget.BackgroundResumeReceiver()
    receiver.onReceive(context, android.content.Intent(android.content.Intent.ACTION_BOOT_COMPLETED))
    val afterBootIds = scheduler.allPendingJobs.map { it.id }.toSet()
    assertTrue("Expected periodic job scheduled after boot", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID in afterBootIds)
    assertTrue("Expected follow-up job scheduled after boot", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID_FOLLOWUP in afterBootIds)

    // 2. Canceling follow-up removes JOB_ID_FOLLOWUP without clearing JOB_ID
    com.example.widget.WidgetPeriodicSyncJobService.cancelFollowUpCheck(context)
    val afterCancelIds = scheduler.allPendingJobs.map { it.id }.toSet()
    assertTrue("Periodic job should remain scheduled", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID in afterCancelIds)
    assertFalse("Follow-up job should be canceled", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID_FOLLOWUP in afterCancelIds)

    receiver.onReceive(context, android.content.Intent(android.content.Intent.ACTION_MY_PACKAGE_REPLACED))
    val afterUpdateIds = scheduler.allPendingJobs.map { it.id }.toSet()
    assertTrue("Expected follow-up job rescheduled after app self-update", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID_FOLLOWUP in afterUpdateIds)

    // 3. WidgetSyncService START_STICKY null-intent restart resumes monitor and onTaskRemoved/onTimeout hand off cleanly
    scheduler.cancelAll()
    val service = org.robolectric.Robolectric.buildService(com.example.widget.WidgetSyncService::class.java).create().get()
    val startMode = service.onStartCommand(null, 0, 1)
    assertEquals(android.app.Service.START_STICKY, startMode)

    service.onTaskRemoved(null)
    val afterTaskRemovedIds = scheduler.allPendingJobs.map { it.id }.toSet()
    assertTrue("Expected periodic job after task removal", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID in afterTaskRemovedIds)
    assertTrue("Expected follow-up job after task removal", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID_FOLLOWUP in afterTaskRemovedIds)

    scheduler.cancelAll()
    service.onTimeout(1, 0)
    val afterTimeoutIds = scheduler.allPendingJobs.map { it.id }.toSet()
    assertTrue("Expected periodic job after FGS timeout", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID in afterTimeoutIds)
    assertTrue("Expected follow-up job after FGS timeout", com.example.widget.WidgetPeriodicSyncJobService.JOB_ID_FOLLOWUP in afterTimeoutIds)
    service.onDestroy()

    // 4. Delayed background install verification still succeeds within 30-minute window (e.g., 10 min after launch)
    val pkgName = "com.example.delayedbg"
    val tenMinAgo = System.currentTimeMillis() - (10L * 60L * 1000L)
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = pkgName
        versionName = "2.1.0"
        longVersionCode = 21L
        lastUpdateTime = tenMinAgo + 120_000L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = pkgName
            sourceDir = ""
          }
      }
    shadowPm.installPackage(pkgInfo)

    val pendingJson =
      org.json.JSONObject().apply {
        put("repoSlug", "owner/demo-app")
        put("packageName", pkgName)
        put("runNumber", 42)
        put("versionName", "2.1.0")
        put("expectedVersionCode", 21L)
        put("expectedSha256", "")
        put("prevLastUpdateTime", tenMinAgo - 60_000L)
        put("startedAtMs", tenMinAgo)
        put("isReinstall", false)
        put("installSource", "github")
        put("apkFileName", "demo-app.apk")
      }
    val mapObj = org.json.JSONObject().apply { put(pkgName, pendingJson) }
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE)
      .edit()
      .putString("pending_install_json", pendingJson.toString())
      .putString("pending_installs_map_json", mapObj.toString())
      .commit()

    val verified =
      WidgetSyncEngine.verifyPendingInstall(
        context = context,
        clearOnUnverified = false,
        targetPackageName = pkgName,
      )
    assertNotNull("Pending install 10 minutes old should still verify cleanly", verified)
    assertEquals(42, verified?.runNumber)
    assertEquals(pkgName, verified?.packageName)
  }

  @Test
  fun `build started records activity and posts background notification once per run`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    com.example.widget.BuildActivityStore.clear(context)
    WidgetSyncEngine.saveNotificationsEnabled(context, true)

    val app = context as android.app.Application
    org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()

    // Backgrounded: should record Build Started activity and post notification
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    val startedAt = System.currentTimeMillis()
    val entry =
      WidgetSyncEngine.notifyBuildStarted(
        context = context,
        repoSlug = "owner/movement",
        runNumber = 77,
        branch = "main",
        workflowTitle = "Android CI",
        startedAtMs = startedAt,
        progressPercent = 25,
        htmlUrl = "https://github.com/owner/movement/actions/runs/77",
        source = com.example.widget.InstallSource.GITHUB,
        dedupeId = "build_started:owner/movement:77",
      )
    assertEquals(com.example.widget.BuildActivityType.BUILD_STARTED, entry.type)

    val persisted = com.example.widget.BuildActivityStore.load(context)
    assertEquals(1, persisted.size)
    assertEquals("owner/movement", persisted.first().title)
    assertEquals(77, persisted.first().runNumber)
    assertTrue(persisted.first().detail.contains("Run #77"))

    val posted = shadowNotifMgr.allNotifications
    assertEquals("Expected one Build Started notification", 1, posted.size)
    val title = posted.first().extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty()
    val text = posted.first().extras.getString(android.app.Notification.EXTRA_TEXT).orEmpty()
    assertTrue("Expected Build Started title, got: $title", title.contains("Build Started") && title.contains("owner/movement"))
    assertTrue("Expected run detail in notification body, got: $text", text.contains("Run #77"))

    // Duplicate call with same dedupeId must NOT duplicate activity or repost notification
    notifMgr.cancelAll()
    WidgetSyncEngine.notifyBuildStarted(
      context = context,
      repoSlug = "owner/movement",
      runNumber = 77,
      branch = "main",
      workflowTitle = "Android CI",
      startedAtMs = startedAt,
      dedupeId = "build_started:owner/movement:77",
    )
    assertEquals(1, com.example.widget.BuildActivityStore.load(context).size)
    assertEquals(0, shadowNotifMgr.allNotifications.size)

    // Foreground: records new Build Started activity for Termux build without posting background notification
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(true)
    WidgetSyncEngine.notifyBuildStarted(
      context = context,
      repoSlug = "movement-local",
      branch = "debug",
      workflowTitle = "Termux build",
      source = com.example.widget.InstallSource.EXPORTS,
      dedupeId = "build_started:termux:job_1",
    )
    assertEquals(2, com.example.widget.BuildActivityStore.load(context).size)
    assertEquals("movement-local", com.example.widget.BuildActivityStore.load(context).first().title)
    assertEquals(0, shadowNotifMgr.allNotifications.size)

    com.example.widget.BuildActivityStore.clear(context)
    assertTrue(com.example.widget.BuildActivityStore.load(context).isEmpty())
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
  }

  @Test
  fun `xx and custom-launcher version floors and gradle bumping increment cleanly across builds`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)

    // 1. custom-launcher registered as CATEGORY_HOME only (no CATEGORY_LAUNCHER)
    val launcherPkg = "com.sfw5.customlauncher"
    val launcherInfo =
      android.content.pm.PackageInfo().apply {
        packageName = launcherPkg
        versionName = "1.0.1"
        longVersionCode = 140_000_000L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = launcherPkg
            nonLocalizedLabel = "Custom Launcher"
          }
      }
    shadowPm.installPackage(launcherInfo)
    val homeComponent = android.content.ComponentName(launcherPkg, "$launcherPkg.HomeActivity")
    val homeIntent = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
    shadowPm.addActivityIfNotPresent(homeComponent)
    shadowPm.addIntentFilterForActivity(
      homeComponent,
      android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply {
        addCategory(android.content.Intent.CATEGORY_HOME)
      },
    )
    assertTrue(
      "Expected HOME query to resolve custom-launcher",
      context.packageManager.queryIntentActivities(homeIntent, 0).any { it.activityInfo?.packageName == launcherPkg },
    )

    // 2. sfw5/xx recorded in KEY_INSTALLED_RUNS (even without launcher/home intent)
    val xxPkg = "com.sfw5.xx"
    val xxInfo =
      android.content.pm.PackageInfo().apply {
        packageName = xxPkg
        versionName = "1.5.2"
        longVersionCode = 150_000_000L
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = xxPkg
            nonLocalizedLabel = "XX"
          }
      }
    shadowPm.installPackage(xxInfo)
    val installedRunsJson =
      org.json.JSONObject().apply {
        put("sfw5/xx", org.json.JSONObject().put("packageName", xxPkg).put("versionCode", 150_000_000L))
      }
    context.getSharedPreferences("build_progress_widget_prefs", Context.MODE_PRIVATE)
      .edit()
      .putString("installed_runs_json", installedRunsJson.toString())
      .commit()

    val floors = com.example.engine.TermuxApkBuilder.collectInstalledVersionFloors(context)
    assertEquals("Expected HOME custom-launcher floor", 140_000_000L, floors[launcherPkg])
    assertEquals("Expected recorded xx floor", 150_000_000L, floors[xxPkg])

    // 3. Test Termux asset scripts syntax and version bumping markers
    val watchScript = File("src/main/assets/termux-watch-downloads.sh")
    val buildScript = File("src/main/assets/termux-build-apk.sh")
    listOf(watchScript, buildScript).forEach { f ->
      assertTrue("Missing asset script ${f.path}", f.exists())
      val content = f.readText()
      assertTrue("${f.name} must write aw_version.init.gradle", content.contains("aw_version.init.gradle"))
      assertTrue("${f.name} must override productFlavors", content.contains("productFlavors"))
      val chk = ProcessBuilder("bash", "-n", f.absolutePath).start()
      val err = chk.errorStream.bufferedReader().readText()
      assertEquals("bash -n failed for ${f.name}: $err", 0, chk.waitFor())
    }

    // 4. Real bash bump_project_version test for custom-launcher (underscore versionCode) and xx (function-call DSL)
    val singleCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/storage/emulated/0/Download/xx.zip",
        outputDir = "/storage/emulated/0/Download/ai-studio/ArchiveWatcher_Built",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "xx",
        installedVersionFloors = floors,
      )
    val fnStart = singleCmd.indexOf("bump_project_version() {")
    val fnEnd = singleCmd.indexOf("\n      sync_keystore", fnStart).takeIf { it > fnStart }
      ?: singleCmd.indexOf("\n      }\n", fnStart) + 9
    val bumpFn = singleCmd.substring(fnStart, fnEnd)

    val tempDir = kotlin.io.path.createTempDirectory("aw_xx_launcher_ver_test").toFile()
    try {
      val fakeHome = File(tempDir, "home").apply { mkdirs() }
      File(fakeHome, ".archivewatcher").mkdirs()

      val launcherProj = File(tempDir, "custom-launcher/app").apply { mkdirs() }
      val launcherGradle = File(launcherProj, "build.gradle.kts")
      launcherGradle.writeText(
        """
        android {
          defaultConfig {
            applicationId = "$launcherPkg"
            versionCode = 1_000
            versionName = "1.0.1"
          }
        }
        """.trimIndent(),
      )

      val xxProj = File(tempDir, "xx/app").apply { mkdirs() }
      val xxGradle = File(xxProj, "build.gradle.kts")
      xxGradle.writeText(
        """
        android {
          defaultConfig {
            applicationId("$xxPkg")
            versionCode(10)
            versionName("1.5.0")
          }
        }
        """.trimIndent(),
      )

      val script = File(tempDir, "run_test.sh")
      val floorsBlob = "$launcherPkg=140000000\n$xxPkg=150000000"
      script.writeText(
        """
        #!/usr/bin/env bash
        set -e
        export HOME="${fakeHome.absolutePath}"
        $bumpFn
        FLOORS='$floorsBlob'
        bump_project_version "${launcherProj.parentFile!!.absolutePath}" "custom-launcher" 0 "${'$'}FLOORS"
        printf 'CL1|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        bump_project_version "${launcherProj.parentFile!!.absolutePath}" "custom-launcher" 0 "${'$'}FLOORS"
        printf 'CL2|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        bump_project_version "${xxProj.parentFile!!.absolutePath}" "xx" 0 "${'$'}FLOORS"
        printf 'XX1|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        bump_project_version "${xxProj.parentFile!!.absolutePath}" "xx" 0 "${'$'}FLOORS"
        printf 'XX2|%s|%s\n' "${'$'}AW_VERSION_CODE" "${'$'}AW_VERSION_NAME"
        """.trimIndent(),
      )
      val proc = ProcessBuilder("bash", script.absolutePath).start()
      val stdout = proc.inputStream.bufferedReader().readText()
      val stderr = proc.errorStream.bufferedReader().readText()
      assertEquals("bash test failed: $stderr", 0, proc.waitFor())

      val cl1 = stdout.lines().first { it.startsWith("CL1|") }.split("|")
      val cl2 = stdout.lines().first { it.startsWith("CL2|") }.split("|")
      val xx1 = stdout.lines().first { it.startsWith("XX1|") }.split("|")
      val xx2 = stdout.lines().first { it.startsWith("XX2|") }.split("|")

      assertTrue("custom-launcher CL1 must exceed floor 140000000, got ${cl1[1]}", cl1[1].toLong() >= 140_000_001L)
      assertTrue("custom-launcher CL2 must strictly increment (${cl1[1]} -> ${cl2[1]})", cl2[1].toLong() > cl1[1].toLong())
      assertTrue("custom-launcher versionName must change (${cl1[2]} vs ${cl2[2]})", cl1[2] != cl2[2])

      val rewrittenLauncher = launcherGradle.readText()
      assertFalse("Underscore versionCode sed must not leave trailing _000:\n$rewrittenLauncher", rewrittenLauncher.contains("_000"))
      assertTrue("Expected rewritten custom-launcher versionCode = ${cl2[1]}:\n$rewrittenLauncher", rewrittenLauncher.contains("versionCode = ${cl2[1]}"))

      assertTrue("xx XX1 must exceed floor 150000000, got ${xx1[1]}", xx1[1].toLong() >= 150_000_001L)
      assertTrue("xx XX2 must strictly increment (${xx1[1]} -> ${xx2[1]})", xx2[1].toLong() > xx1[1].toLong())
      assertTrue("xx versionName must change (${xx1[2]} vs ${xx2[2]})", xx1[2] != xx2[2])
      val rewrittenXx = xxGradle.readText()
      assertTrue("Expected rewritten xx versionCode(${xx2[1]}):\n$rewrittenXx", rewrittenXx.contains("versionCode(${xx2[1]})"))
      assertTrue("Expected rewritten xx versionName(\"${xx2[2]}\"):\n$rewrittenXx", rewrittenXx.contains("versionName(\"${xx2[2]}\")"))

      val initGradle = File(fakeHome, ".archivewatcher/aw_version.init.gradle").readText()
      assertTrue("Init script must include productFlavors override", initGradle.contains("productFlavors"))
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun `installAllQueue includes staged and ready builds puts self last and advances through every item`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val apkA = File(context.cacheDir, "queue_a.apk").apply { writeText("apk-a") }
    val apkB = File(context.cacheDir, "queue_b.apk").apply { writeText("apk-b") }
    val apkSelf = File(context.cacheDir, "queue_self.apk").apply { writeText("apk-self") }
    try {
      val snapshot =
        com.example.widget.WidgetSnapshot(
          repos =
            listOf(
              RepoWidgetItem(
                repoSlug = "sfw5/rodeo",
                stage = WidgetRepoStage.STAGED,
                stagedApkPath = apkSelf.absolutePath,
                apkPackageName = context.packageName,
              ),
              RepoWidgetItem(
                repoSlug = "sfw5/app-a",
                stage = WidgetRepoStage.STAGED,
                stagedApkPath = apkA.absolutePath,
                apkPackageName = "com.example.appa",
              ),
              RepoWidgetItem(
                repoSlug = "sfw5/app-a", // duplicate slug should be ignored
                stage = WidgetRepoStage.STAGED,
                stagedApkPath = apkA.absolutePath,
                apkPackageName = "com.example.appa",
              ),
              RepoWidgetItem(
                repoSlug = "sfw5/app-b",
                stage = WidgetRepoStage.STAGED,
                stagedApkPath = apkB.absolutePath,
                apkPackageName = "com.example.appb",
              ),
              RepoWidgetItem(
                repoSlug = "sfw5/app-ready",
                stage = WidgetRepoStage.READY,
                downloadUrl = "https://example.com/ready.zip",
                apkPackageName = "com.example.appready",
              ),
              RepoWidgetItem(
                repoSlug = "sfw5/installed",
                stage = WidgetRepoStage.INSTALLED,
                isInstalledOnDevice = true,
                apkPackageName = "com.example.installed",
              ),
              RepoWidgetItem(
                repoSlug = "sfw5/missing-apk",
                stage = WidgetRepoStage.STAGED,
                stagedApkPath = File(context.cacheDir, "does_not_exist.apk").absolutePath,
                apkPackageName = "com.example.missing",
              ),
            ),
        )

      val queue =
        com.example.ui.buildInstallAllQueue(
          snapshot = snapshot,
          trackedRepos = listOf("sfw5/rodeo", "sfw5/app-a", "sfw5/app-b", "sfw5/app-ready", "sfw5/installed", "sfw5/missing-apk"),
          selfPackageName = context.packageName,
        )
      assertEquals(
        listOf("sfw5/app-a", "sfw5/app-b", "sfw5/app-ready", "sfw5/rodeo"),
        queue.map { it.repoSlug },
      )
      assertTrue(queue[2].needsDownload)
      assertTrue(queue.last().isSelfUpdate)

      val coord = com.example.ui.InstallAllQueueCoordinator()
      assertEquals(4, coord.start(queue))

      val (first, s1) = coord.next()
      assertEquals("sfw5/app-a", first?.repoSlug)
      assertEquals(null, s1)
      assertEquals(3, coord.remainingAfterActive())
      coord.markAwaitingResult("com.example.appa")
      assertTrue(coord.matchesActive("sfw5/app-a", "com.example.appa"))
      coord.recordActiveSucceeded()

      val (second, _) = coord.next()
      assertEquals("sfw5/app-b", second?.repoSlug)
      coord.markAwaitingResult("com.example.appb")
      coord.recordActiveFailedOrSkipped()

      val (third, _) = coord.next()
      assertEquals("sfw5/app-ready", third?.repoSlug)
      coord.markAwaitingResult("com.example.appready")
      coord.recordActiveSucceeded()

      val (fourth, _) = coord.next()
      assertEquals("sfw5/rodeo", fourth?.repoSlug)
      coord.markAwaitingResult(context.packageName)
      coord.recordActiveSucceeded()

      val (doneItem, summary) = coord.next()
      assertEquals(null, doneItem)
      assertNotNull(summary)
      assertEquals(4, summary!!.total)
      assertEquals(3, summary.succeeded)
      assertEquals(1, summary.failedOrSkipped)
    } finally {
      apkA.delete()
      apkB.delete()
      apkSelf.delete()
    }
  }

  @Test
  fun `notifyInstalledFallback emits PackageInstalled event`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val pkg = "com.example.fallback.test"
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
    shadowPm.installPackage(
      android.content.pm.PackageInfo().apply {
        packageName = pkg
        versionName = "2.0.1"
        longVersionCode = 200L
      },
    )
    var received: com.example.widget.AssistantEvent.PackageInstalled? = null
    val collector =
      backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) {
        WidgetSyncEngine.events.collect { ev ->
          if (ev is com.example.widget.AssistantEvent.PackageInstalled && ev.packageName == pkg) {
            received = ev
          }
        }
      }
    try {
      WidgetSyncEngine.notifyInstalledFallback(context, pkg, "sfw5/fallback-app")
      assertNotNull("Expected PackageInstalled event from notifyInstalledFallback", received)
      assertEquals("sfw5/fallback-app", received!!.repoSlug)
      assertEquals(200L, received!!.versionCode)
    } finally {
      collector.cancel()
    }
  }

  @Test
  fun `building and active notifications deduplicate to single current building notification`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val app = context as android.app.Application
    org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    notifMgr.cancelAll()
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    WidgetSyncEngine.saveNotificationsEnabled(context, true)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    // 1. Idle sync notification should NOT say "GitHub Assistant Active"
    WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot(repos = emptyList()))
    val idleNotif = com.example.widget.WidgetNotificationHelper.buildSyncNotification(context, "Watching", isMonitorMode = true)
    val idleTitle = idleNotif.extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty()
    assertFalse("Idle notification must not show duplicate 'Active' title: $idleTitle", idleTitle.contains("Active"))

    // 2. Active build makes sync notification render the current Building notification directly
    WidgetSyncEngine.saveSnapshot(
      context,
      com.example.widget.WidgetSnapshot(
        repos =
          listOf(
            RepoWidgetItem(
              repoSlug = "sfw5/xx",
              runNumber = 12,
              stage = WidgetRepoStage.BUILDING,
              progressPercent = 40,
            ),
          ),
      ),
    )
    val buildingSync = com.example.widget.WidgetNotificationHelper.buildSyncNotification(context, "1 active", isMonitorMode = true)
    notifMgr.notify(com.example.widget.WidgetNotificationHelper.SYNC_NOTIF_ID, buildingSync)
    val buildingTitle = buildingSync.extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty()
    assertTrue("Expected Building notification title, got: $buildingTitle", buildingTitle.contains("Build Started") && buildingTitle.contains("sfw5/xx"))
    assertTrue(buildingSync.extras.getBoolean(com.example.widget.WidgetNotificationHelper.EXTRA_IS_BUILDING_NOTIF, false))

    // 3. New build started updates the SAME single notification slot and suppresses badge duplicate
    com.example.widget.WidgetNotificationHelper.showBuildStartedNotification(
      context = context,
      titleLabel = "sfw5/custom-launcher",
      detail = "Run #15",
      runNumber = 15,
    )
    com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)
    val active = shadowNotifMgr.allNotifications
    assertEquals("Expected only one current Building notification, found ${active.size}", 1, active.size)
    val latestTitle = active.first().extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty()
    assertTrue("Expected latest build custom-launcher, got: $latestTitle", latestTitle.contains("sfw5/custom-launcher"))
    assertEquals(null, shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
  }

  @Test
  fun `toast and PackageInstalled deduplication prevents update spam`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    com.example.widget.WidgetNotificationHelper.clearToastCooldownsForTest()
    WidgetSyncEngine.clearPackageInstalledCooldownsForTest()
    org.robolectric.shadows.ShadowToast.reset()

    // 1. Suppress in foreground when suppressInForeground = true
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(true)
    val shownFg =
      com.example.widget.WidgetNotificationHelper.showDeduplicatedToast(
        context = context,
        dedupeKey = "installed:com.example.demo:1",
        message = "Installed Demo",
        suppressInForeground = true,
      )
    assertFalse("Foreground update toast should be suppressed", shownFg)
    assertEquals(0, org.robolectric.shadows.ShadowToast.shownToastCount())

    // 2. Background shows first toast and deduplicates rapid repeats for the same key
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)
    val shownFirst =
      com.example.widget.WidgetNotificationHelper.showDeduplicatedToast(
        context = context,
        dedupeKey = "installed:com.example.demo:1",
        message = "Installed Demo",
        cooldownMs = 20_000L,
        suppressInForeground = true,
      )
    val shownDuplicate =
      com.example.widget.WidgetNotificationHelper.showDeduplicatedToast(
        context = context,
        dedupeKey = "installed:com.example.demo:1",
        message = "Installed Demo",
        cooldownMs = 20_000L,
        suppressInForeground = true,
      )
    assertTrue("First background toast should show", shownFirst)
    assertFalse("Duplicate toast within cooldown must be dropped", shownDuplicate)
    assertEquals(1, org.robolectric.shadows.ShadowToast.shownToastCount())
    assertEquals("Installed Demo", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())

    // 3. Distinct key still shows cleanly
    val shownSecondKey =
      com.example.widget.WidgetNotificationHelper.showDeduplicatedToast(
        context = context,
        dedupeKey = "installed:com.example.other:2",
        message = "Installed Other",
        cooldownMs = 20_000L,
        suppressInForeground = true,
      )
    assertTrue("Distinct dedupe key should be allowed", shownSecondKey)
    assertEquals(2, org.robolectric.shadows.ShadowToast.shownToastCount())
    assertEquals("Installed Other", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())

    // 4. Rapid duplicate PackageInstalled events for the same package/version only emit once
    val pkg = "com.example.dedup.event"
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
    shadowPm.installPackage(
      android.content.pm.PackageInfo().apply {
        packageName = pkg
        versionName = "3.0.0"
        longVersionCode = 300L
      },
    )
    var count = 0
    val collector =
      backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) {
        WidgetSyncEngine.events.collect { ev ->
          if (ev is com.example.widget.AssistantEvent.PackageInstalled && ev.packageName == pkg) {
            count++
          }
        }
      }
    try {
      WidgetSyncEngine.notifyInstalledFallback(context, pkg, "sfw5/dedup-app")
      WidgetSyncEngine.notifyInstalledFallback(context, pkg, "sfw5/dedup-app")
      WidgetSyncEngine.notifyInstalledFallback(context, pkg, "sfw5/dedup-app")
      assertEquals("Rapid duplicate PackageInstalled events should deduplicate to 1", 1, count)
    } finally {
      collector.cancel()
    }
  }

  @Test
  fun `unified notification combines download progress, active build, and ready installs into single notification`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val app = context as android.app.Application
    org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    com.example.widget.WidgetNotificationHelper.cancelAllNotifications(context)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    WidgetSyncEngine.saveNotificationsEnabled(context, true)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    val readyApk = File(context.cacheDir, "unified_ready.apk").apply { writeText("apk-bytes") }
    try {
      val repos =
        listOf(
          RepoWidgetItem(
            repoSlug = "sfw5/still",
            runNumber = 566,
            stage = WidgetRepoStage.DOWNLOADING,
            progressPercent = 55,
            detailText = "Downloading APK",
          ),
          RepoWidgetItem(
            repoSlug = "sfw5/custom-launcher",
            runNumber = 42,
            stage = WidgetRepoStage.BUILDING,
            progressPercent = 30,
          ),
          RepoWidgetItem(
            repoSlug = "sfw5/rodeo",
            runNumber = 88,
            stage = WidgetRepoStage.STAGED,
            stagedApkPath = readyApk.absolutePath,
            progressPercent = 100,
          ),
        )
      WidgetSyncEngine.saveTrackedRepos(context, repos.map { it.repoSlug })
      WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot(repos = repos))

      com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)

      assertEquals(1, shadowNotifMgr.allNotifications.size)
      val unified = shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID)
      assertNotNull(unified)
      assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
      assertEquals(55, unified!!.extras.getInt(android.app.Notification.EXTRA_PROGRESS))
      assertEquals(100, unified.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX))
      assertFalse(unified.extras.getBoolean(android.app.Notification.EXTRA_PROGRESS_INDETERMINATE, true))

      val bigText = unified!!.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
      assertTrue("Expected download line in unified BigText: $bigText", bigText.contains("sfw5/still") && bigText.contains("55%"))
      assertTrue("Expected active build line in unified BigText: $bigText", bigText.contains("sfw5/custom-launcher"))
      assertTrue("Expected staged install line in unified BigText: $bigText", bigText.contains("sfw5/rodeo"))
      assertTrue(
        "Unified notification must not expose Download/Install action buttons",
        unified.actions.orEmpty().none {
          val t = it.title.toString()
          t == "Download" || t == "Install"
        },
      )

      com.example.widget.WidgetNotificationHelper.onActivityStarted(context)
      assertEquals(0, shadowNotifMgr.allNotifications.size)
    } finally {
      readyApk.delete()
    }
  }

  @Test
  fun `repair_termux_aidl heals failing build-tools 36_0_0 aidl and compiles ILauncherOverlay aidl`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val buildCmd =
      com.example.engine.TermuxApkBuilder.buildTermuxBuildCommand(
        inputPath = "/tmp/Still_566.zip",
        outputDir = "/tmp/out",
        variant = "debug",
        returnPackageName = context.packageName,
        projectSlug = "Still_566",
      )

    // Verify helper functions & bash syntax of bundled asset scripts
    assertTrue(buildCmd.contains("repair_termux_aidl()"))
    assertTrue(buildCmd.contains("aw_ensure_java_aidl()"))
    assertTrue(buildCmd.contains("AwAidl"))
    assertTrue(buildCmd.contains("repair_termux_aidl >>"))

    val assetsDir =
      listOf(
        File("app/src/main/assets"),
        File("src/main/assets"),
      ).firstOrNull { it.isDirectory }
    if (assetsDir != null) {
      listOf("termux-build-apk.sh", "termux-watch-downloads.sh").forEach { name ->
        val f = File(assetsDir, name)
        assertTrue("Expected asset $name to exist", f.exists())
        val check = ProcessBuilder("bash", "-n", f.absolutePath).redirectErrorStream(true).start()
        val out = check.inputStream.bufferedReader().readText()
        assertEquals("bash -n failed for $name: $out", 0, check.waitFor())
      }
    }

    // Extract helper block (extract_short_err .. repair_termux_aidl) directly from buildTermuxBuildCommand
    val fnStart = buildCmd.indexOf("extract_short_err()")
    val fnEnd = buildCmd.indexOf("setup_termux_toolchain_env()")
    assertTrue("Could not locate helper functions in TermuxApkBuilder script", fnStart >= 0 && fnEnd > fnStart)
    val helperScript = buildCmd.substring(fnStart, fnEnd)

    val sandbox = File(context.cacheDir, "aidl_repair_test_${System.currentTimeMillis()}").apply { mkdirs() }
    try {
      val fakeHome = File(sandbox, "home").apply { mkdirs() }
      val sdkDir = File(sandbox, "android-sdk").apply { mkdirs() }
      val bt36 = File(sdkDir, "build-tools/36.0.0").apply { mkdirs() }
      val p35 = File(sdkDir, "platforms/android-35").apply { mkdirs() }
      val p361 = File(sdkDir, "platforms/android-36.1").apply { mkdirs() }

      // Valid framework.aidl in 35, missing in 36.1
      File(p35, "framework.aidl").writeText("parcelable android.view.WindowManager.LayoutParams;\n")

      // Broken build-tools/36.0.0/aidl binary (always exits 1 with stderr, matching Termux issue)
      val brokenAidl =
        File(bt36, "aidl").apply {
          writeText("#!/usr/bin/env sh\necho 'CANNOT LINK EXECUTABLE \"aidl\": library \"libc++.so\" not found' >&2\nexit 1\n")
          setExecutable(true)
        }

      // Sample Launcher3 AIDL sources (ILauncherOverlay + ILauncherOverlayCallback)
      val aidlRoot = File(sandbox, "proj/app/src/main/aidl")
      val launcherPkgDir = File(aidlRoot, "com/android/launcher3").apply { mkdirs() }
      File(launcherPkgDir, "ILauncherOverlayCallback.aidl").writeText(
        """
        package com.android.launcher3;
        oneway interface ILauncherOverlayCallback {
          void overlayScrollChanged(float progress);
          void overlayStatusChanged(int status);
        }
        """.trimIndent(),
      )
      val overlayAidl =
        File(launcherPkgDir, "ILauncherOverlay.aidl").apply {
          writeText(
            """
            package com.android.launcher3;
            import android.view.WindowManager;
            import com.android.launcher3.ILauncherOverlayCallback;
            oneway interface ILauncherOverlay {
              void startScroll();
              void windowAttached(in WindowManager.LayoutParams lp, in ILauncherOverlayCallback callback, int flags);
              void windowDetached(boolean isChangingConfigurations);
            }
            """.trimIndent(),
          )
        }
      val outDir = File(sandbox, "gen_out").apply { mkdirs() }
      val depFile = File(sandbox, "aidl.d")
      val sampleLog =
        File(sandbox, "build.log").apply {
          writeText(
            """
            > Task :app:compileDebugAidl FAILED
            Caused by: org.gradle.process.ProcessExecutionException: Process 'command '/data/data/com.termux/files/home/android-sdk/build-tools/36.0.0/aidl'' finished with non-zero exit value 1

            * What went wrong:
            Execution failed for task ':app:compileDebugAidl'.
            """.trimIndent(),
          )
        }

      // Run repair_termux_aidl in isolated HOME/ANDROID_SDK_ROOT, then invoke repaired build-tools/36.0.0/aidl
      val driver =
        File(sandbox, "run_test.sh").apply {
          writeText(
            """
            #!/usr/bin/env bash
            set -e
            export HOME="${fakeHome.absolutePath}"
            export ANDROID_SDK_ROOT="${sdkDir.absolutePath}"
            export ANDROID_HOME="${sdkDir.absolutePath}"
            export PREFIX="${File(sandbox, "empty_prefix").absolutePath}"
            $helperScript
            ERR_LINE="${'$'}(extract_short_err "${sampleLog.absolutePath}")"
            echo "EXTRACTED_ERR=${'$'}ERR_LINE"
            repair_termux_aidl
            "${brokenAidl.absolutePath}" -p"${File(p361, "framework.aidl").absolutePath}" -o"${outDir.absolutePath}" -I"${aidlRoot.absolutePath}" -d"${depFile.absolutePath}" "${overlayAidl.absolutePath}"
            "${brokenAidl.absolutePath}" -p"${File(p361, "framework.aidl").absolutePath}" -o"${outDir.absolutePath}" -I"${aidlRoot.absolutePath}" "${File(launcherPkgDir, "ILauncherOverlayCallback.aidl").absolutePath}"
            """.trimIndent(),
          )
          setExecutable(true)
        }

      val proc = ProcessBuilder("bash", driver.absolutePath).redirectErrorStream(true).start()
      val output = proc.inputStream.bufferedReader().readText()
      val exit = proc.waitFor()
      assertEquals("AIDL repair driver failed (exit=$exit):\n$output", 0, exit)

      // 1. framework.aidl copied to android-36.1
      assertTrue("Expected framework.aidl synced to android-36.1", File(p361, "framework.aidl").length() > 0L)
      // 2. extract_short_err surfaces actual task/process error rather than bare '* What went wrong:'
      assertTrue("Expected actionable short error, got:\n$output", output.contains("EXTRACTED_ERR=Execution failed for task ':app:compileDebugAidl'.") || output.contains("finished with non-zero exit value 1"))
      // 3. Generated Java Stub/Proxy compiles against ILauncherOverlayCallback
      val genOverlay = File(outDir, "com/android/launcher3/ILauncherOverlay.java")
      val genCallback = File(outDir, "com/android/launcher3/ILauncherOverlayCallback.java")
      assertTrue("Expected generated ILauncherOverlay.java", genOverlay.exists())
      assertTrue("Expected generated ILauncherOverlayCallback.java", genCallback.exists())
      val overlaySrc = genOverlay.readText()
      assertTrue(overlaySrc.contains("public interface ILauncherOverlay extends android.os.IInterface"))
      assertTrue(overlaySrc.contains("TRANSACTION_windowAttached"))
      assertTrue(overlaySrc.contains("android.os.IBinder.FLAG_ONEWAY"))
      assertTrue(overlaySrc.contains("com.android.launcher3.ILauncherOverlayCallback.Stub.asInterface"))
      assertTrue("Expected depfile generated", depFile.exists() && depFile.readText().contains("ILauncherOverlay.java"))
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun `autoPipelineEnabled persists across loadConfig and gates runFullExportSweep`() = kotlinx.coroutines.runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()

    val defaultCfg = com.example.engine.ExportFolderWatcher.loadConfig(context)
    assertTrue("Expected Auto Pipeline enabled by default", defaultCfg.autoPipelineEnabled)

    val readyCfg =
      com.example.engine.ExportFolderConfig(
        treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
        autoPipelineEnabled = false,
      )
    assertTrue("isPipelineReady must stay true for configured folder", readyCfg.isPipelineReady)
    assertFalse("isPipelineActive must be false when Auto Pipeline is disabled", readyCfg.isPipelineActive)

    val savedOff = com.example.engine.ExportFolderWatcher.saveAutoPipelineEnabled(context, false)
    assertFalse(savedOff.autoPipelineEnabled)
    assertFalse(com.example.engine.ExportFolderWatcher.loadConfig(context).autoPipelineEnabled)

    val sweepWhileOff =
      com.example.engine.ExportBuildPipeline.runFullExportSweep(
        context = context,
        ignoreProcessed = false,
        dispatchReadyToUiOrNotify = false,
      )
    assertTrue("Expected no ready APKs when Auto Pipeline is disabled", sweepWhileOff.readyApks.isEmpty())
    assertEquals("Expected no newly queued builds when Auto Pipeline is disabled", 0, sweepWhileOff.enqueuedCount)
    assertNull("Expected no started Termux job when Auto Pipeline is disabled", sweepWhileOff.startedJob)

    val savedOn = com.example.engine.ExportFolderWatcher.saveAutoPipelineEnabled(context, true)
    assertTrue(savedOn.autoPipelineEnabled)
    assertTrue(com.example.engine.ExportFolderWatcher.loadConfig(context).autoPipelineEnabled)
  }

  @Test
  fun `LocalWebMirrorServer serves state HTML validates Host and toggles Auto Pipeline`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    WidgetSyncEngine.saveTrackedRepos(context, listOf("owner/web-mirror-demo"))
    com.example.engine.ExportFolderWatcher.saveAutoPipelineEnabled(context, true)

    assertTrue(com.example.web.LocalWebMirrorServer.start(context, port = 0))
    try {
      val port = com.example.web.LocalWebMirrorServer.activePort.value
      assertTrue("Expected bound port > 0, got $port", port > 0)

      // 1. GET / returns web dashboard HTML
      val htmlConn = java.net.URL("http://127.0.0.1:$port/").openConnection() as java.net.HttpURLConnection
      assertEquals(200, htmlConn.responseCode)
      val html = htmlConn.inputStream.bufferedReader().readText()
      assertTrue(html.contains("Archive Watcher"))
      assertTrue(html.contains("/api/state"))

      // 2. GET /api/state returns live JSON state
      val stateConn = java.net.URL("http://127.0.0.1:$port/api/state").openConnection() as java.net.HttpURLConnection
      assertEquals(200, stateConn.responseCode)
      val stateJson = org.json.JSONObject(stateConn.inputStream.bufferedReader().readText())
      assertEquals(port, stateJson.getInt("serverPort"))
      assertTrue(stateJson.getJSONObject("autoPipeline").getBoolean("enabled"))

      // 2b. GET /api/shortcut returns one-click launcher scripts for PC
      val winConn = java.net.URL("http://127.0.0.1:$port/api/shortcut?os=win").openConnection() as java.net.HttpURLConnection
      assertEquals(200, winConn.responseCode)
      val winScript = winConn.inputStream.bufferedReader().readText()
      assertTrue(winScript.contains("set \"PORT=$port\""))
      assertTrue(winScript.contains("adb -s \"%SERIAL%\" forward tcp:%PORT% tcp:%PORT%"))
      assertTrue(winScript.contains("http://localhost:%PORT%"))

      val macSpec = com.example.web.WebShortcutScripts.forOs("mac", port)
      assertEquals("ArchiveWatcher.command", macSpec.fileName)
      assertTrue(macSpec.content.contains("PORT=\"$port\""))

      // 3. POST /api/actions/toggle-auto-pipeline toggles preference on device
      val toggleConn =
        (java.net.URL("http://127.0.0.1:$port/api/actions/toggle-auto-pipeline").openConnection() as java.net.HttpURLConnection).apply {
          requestMethod = "POST"
          doOutput = true
          setRequestProperty("Content-Type", "application/json")
          outputStream.use { it.write("""{"enabled":false}""".toByteArray(Charsets.UTF_8)) }
        }
      assertEquals(200, toggleConn.responseCode)
      val toggleResp = org.json.JSONObject(toggleConn.inputStream.bufferedReader().readText())
      assertTrue(toggleResp.getBoolean("ok"))
      assertFalse(com.example.engine.ExportFolderWatcher.loadConfig(context).autoPipelineEnabled)

      // 4. Rejects non-localhost Host header (DNS-rebinding protection)
      val rawResponse =
        java.net.Socket("127.0.0.1", port).use { sock ->
          sock.soTimeout = 3000
          sock.getOutputStream().write(
            "GET /api/state HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
          )
          sock.getOutputStream().flush()
          sock.getInputStream().bufferedReader().readText()
        }
      assertTrue("Expected 403 Forbidden for non-localhost Host, got: $rawResponse", rawResponse.startsWith("HTTP/1.1 403"))
    } finally {
      com.example.web.LocalWebMirrorServer.stop()
      com.example.engine.ExportFolderWatcher.saveAutoPipelineEnabled(context, true)
    }
  }

  @Test
  fun `showInstalledNotification pops up high-priority Open App notification for updated launchable app`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val app = context as android.app.Application
    org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)
    com.example.widget.WidgetNotificationHelper.cancelAllNotifications(context)
    WidgetSyncEngine.saveNotificationsEnabled(context, true)

    val targetPkg = "com.example.updated_launchable_app"
    val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
    val pkgInfo =
      android.content.pm.PackageInfo().apply {
        packageName = targetPkg
        versionName = "2.4.0"
        @Suppress("DEPRECATION")
        versionCode = 240
        applicationInfo =
          android.content.pm.ApplicationInfo().apply {
            packageName = targetPkg
            name = "Still Launcher"
            nonLocalizedLabel = "Still Launcher"
          }
      }
    shadowPm.installPackage(pkgInfo)
    val launchComp = android.content.ComponentName(targetPkg, "$targetPkg.MainActivity")
    val activityInfo =
      android.content.pm.ActivityInfo().apply {
        packageName = targetPkg
        name = launchComp.className
        exported = true
        applicationInfo = pkgInfo.applicationInfo
      }
    val resolveInfo =
      android.content.pm.ResolveInfo().apply {
        this.activityInfo = activityInfo
      }
    val mainIntent =
      android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
        addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        `package` = targetPkg
      }
    @Suppress("DEPRECATION")
    shadowPm.addResolveInfoForIntent(mainIntent, resolveInfo)

    // Even when Archive Watcher is foregrounded, an updated launchable app gets a heads-up Open App popup
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(true)
    com.example.widget.WidgetNotificationHelper.showInstalledNotification(
      context = context,
      packageName = targetPkg,
      repoSlug = "sfw5/still",
      installedAtMs = System.currentTimeMillis(),
      isUpdate = true,
      versionName = "2.4.0",
    )

    val openNotifId = com.example.widget.WidgetNotificationHelper.openAppNotifId(targetPkg)
    val openNotif = shadowNotifMgr.getNotification(openNotifId)
    assertNotNull("Expected Open App notification popup on id $openNotifId", openNotif)
    assertEquals(
      "Still Launcher Updated",
      openNotif.extras.getString(android.app.Notification.EXTRA_TITLE),
    )
    assertTrue(
      "Expected Open App action button on notification",
      openNotif.actions.orEmpty().any { it.title.toString() == "Open App" },
    )
    val startedLaunch = org.robolectric.Shadows.shadowOf(openNotif.contentIntent).savedIntent
    assertEquals(targetPkg, startedLaunch.`package` ?: startedLaunch.component?.packageName)
  }

  @Test
  fun `termux pipeline reads AI Studio export unzips builds and hands off to regular APK installer without adb`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val assetsDir =
      listOf(
        File("app/src/main/assets"),
        File("src/main/assets"),
      ).firstOrNull { it.isDirectory }
    assertNotNull("Expected assets directory", assetsDir)
    val watchScript = File(assetsDir!!, "termux-watch-downloads.sh")
    val buildScript = File(assetsDir, "termux-build-apk.sh")
    assertTrue(watchScript.exists())
    assertTrue(buildScript.exists())
    assertFalse("termux-watch-downloads.sh must not invoke adb", watchScript.readText().contains("adb "))
    assertFalse("termux-build-apk.sh must not invoke adb", buildScript.readText().contains("adb "))

    val sandbox = File(context.cacheDir, "termux_regular_pipeline_${System.currentTimeMillis()}").apply { mkdirs() }
    try {
      val fakeHome = File(sandbox, "home").apply { mkdirs() }
      val fakeBin = File(sandbox, "bin").apply { mkdirs() }
      val dlDir = File(sandbox, "Download").apply { mkdirs() }
      val targetDir = File(dlDir, "ai-studio").apply { mkdirs() }
      val callLog = File(sandbox, "calls.log")

      // Mock adb executable to ensure it is NEVER called by the on-device script
      File(fakeBin, "adb").apply {
        writeText(
          """
          #!/usr/bin/env bash
          printf 'ADB:%s\n' "$*" >> "${callLog.absolutePath}"
          exit 99
          """.trimIndent(),
        )
        setExecutable(true)
      }

      // Mock am so wake-up intent for regular APK installation is recorded
      File(fakeBin, "am").apply {
        writeText("#!/usr/bin/env bash\nprintf 'AM:%s\\n' \"$*\" >> \"${callLog.absolutePath}\"\n")
        setExecutable(true)
      }

      // Create an AI Studio export zip with top-level folder, metadata.json, app/build.gradle.kts, and gradlew
      val exportZip = File(dlDir, "ai_studio_demo.zip")
      java.util.zip.ZipOutputStream(exportZip.outputStream()).use { zos ->
        zos.putNextEntry(java.util.zip.ZipEntry("ai_studio_demo/metadata.json"))
        zos.write("""{"name":"Demo Launcher"}""".toByteArray(Charsets.UTF_8))
        zos.closeEntry()

        zos.putNextEntry(java.util.zip.ZipEntry("ai_studio_demo/settings.gradle.kts"))
        zos.write("""rootProject.name = "DemoLauncher"""".toByteArray(Charsets.UTF_8))
        zos.closeEntry()

        zos.putNextEntry(java.util.zip.ZipEntry("ai_studio_demo/app/build.gradle.kts"))
        zos.write(
          """
          android {
            namespace = "com.example.demolauncher"
            defaultConfig {
              applicationId = "com.example.demolauncher"
              versionCode = 1
              versionName = "1.0"
            }
          }
          """.trimIndent().toByteArray(Charsets.UTF_8),
        )
        zos.closeEntry()

        zos.putNextEntry(java.util.zip.ZipEntry("ai_studio_demo/gradlew"))
        zos.write(
          """
          #!/usr/bin/env bash
          mkdir -p app/build/outputs/apk/debug
          printf 'PK\003\004FAKE_APK' > app/build/outputs/apk/debug/app-debug.apk
          exit 0
          """.trimIndent().toByteArray(Charsets.UTF_8),
        )
        zos.closeEntry()
      }

      val systemPath = System.getenv("PATH") ?: "/usr/bin:/bin"
      val pb =
        ProcessBuilder("bash", watchScript.absolutePath, targetDir.absolutePath).apply {
          environment()["HOME"] = fakeHome.absolutePath
          environment()["DOWNLOADS_DIR"] = dlDir.absolutePath
          environment()["PATH"] = "${fakeBin.absolutePath}:$systemPath"
          redirectErrorStream(true)
        }
      val proc = pb.start()
      val out = proc.inputStream.bufferedReader().readText()
      val exitCode = proc.waitFor()
      assertEquals("Pipeline failed (exit=$exitCode):\n$out", 0, exitCode)

      assertTrue("Expected processed zip moved into ArchiveWatcher_Processed", File(targetDir, "ArchiveWatcher_Processed/ai_studio_demo.zip").exists())
      val statusText = File(targetDir, "ArchiveWatcher_Built/.build_status").readText()
      assertTrue("Expected DONE|ai_studio_demo|<dest_apk> status, got: $statusText", statusText.startsWith("DONE|ai_studio_demo|"))
      assertFalse("Must not contain ADB_INSTALLED marker: $statusText", statusText.contains("ADB_INSTALLED:"))
      val calls = callLog.readText()
      assertFalse("Must never run adb commands on-device, got:\n$calls", calls.contains("ADB:"))
      assertTrue("Expected am start to wake Archive Watcher for regular APK install:\n$calls", calls.contains("--ez trigger_export_scan true"))
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun `ExportBuildPipeline routes completed Termux build to regular ApkReady install flow without ADB`(): Unit = kotlinx.coroutines.runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    com.example.widget.BuildActivityStore.clear(context)

    val sandbox = File(context.cacheDir, "regular_complete_${System.currentTimeMillis()}").apply { mkdirs() }
    try {
      val fakeApk = File(sandbox, "demo-v1.0-debug.apk").apply { writeText("fake-apk-bytes") }
      val jobId = "demo_job_${System.currentTimeMillis()}"
      com.example.engine.TermuxApkBuilder.recordJob(
        context,
        com.example.engine.TermuxBuildJob(
          id = jobId,
          projectName = "Demo App",
          zipName = "demo.zip",
          extractedSourceDir = sandbox.absolutePath,
          sharedInputPath = File(sandbox, "demo.zip").absolutePath,
          sharedOutputDir = sandbox.absolutePath,
          variant = "debug",
          statusText = "Compiling…",
          triggeredAtMs = System.currentTimeMillis(),
        ),
      )

      val events = mutableListOf<com.example.engine.TermuxStatusEvent>()
      val collectJob =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
          com.example.engine.TermuxApkBuilder.statusEvents.collect { events.add(it) }
        }
      try {
        com.example.engine.ExportBuildPipeline.onTermuxBuildCompleted(
          context = context,
          jobId = jobId,
          projectName = "Demo App",
          outputDir = sandbox.absolutePath,
          success = true,
          doneApkPath = fakeApk.absolutePath,
        )
      } finally {
        collectJob.cancel()
      }

      val updatedJob = com.example.engine.TermuxApkBuilder.loadRecentJobs(context).firstOrNull { it.id == jobId }
      assertNotNull(updatedJob)
      assertFalse("Job status must not mention ADB, got: ${updatedJob!!.statusText}", updatedJob.statusText.contains("ADB", ignoreCase = true))
      assertTrue("Job builtApkPath must be populated for regular APK install", updatedJob.builtApkPath.isNotBlank())
      assertTrue("Expected ApkReady event emitted", events.any { it is com.example.engine.TermuxStatusEvent.ApkReady && it.jobId == jobId })
    } finally {
      com.example.engine.ExportBuildPipeline.clearForTest(context)
      com.example.engine.TermuxApkBuilder.clearJobs(context)
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun `clicking Install on web app shows single notification with only Install button and no downloads or extra notifications`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val app = context as android.app.Application
    org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    val notifMgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    val shadowNotifMgr = org.robolectric.Shadows.shadowOf(notifMgr)

    com.example.widget.WidgetNotificationHelper.cancelAllNotifications(context)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    WidgetSyncEngine.saveNotificationsEnabled(context, true)
    com.example.widget.WidgetNotificationHelper.setAppInForegroundForTest(false)

    val sandbox = File(context.cacheDir, "web_install_notif_${System.currentTimeMillis()}").apply { mkdirs() }
    val stagedApk = File(sandbox, "my_app.apk").apply { writeText("apk-bytes") }
    try {
      // Seed active download, ready-to-download repo, and extra notifications
      val repos =
        listOf(
          RepoWidgetItem(
            repoSlug = "owner/my-app",
            runNumber = 10,
            stage = WidgetRepoStage.STAGED,
            stagedApkPath = stagedApk.absolutePath,
            progressPercent = 100,
          ),
          RepoWidgetItem(
            repoSlug = "owner/downloading-repo",
            runNumber = 11,
            stage = WidgetRepoStage.DOWNLOADING,
            progressPercent = 55,
            detailText = "Downloading APK",
          ),
          RepoWidgetItem(
            repoSlug = "owner/download-ready",
            runNumber = 12,
            stage = WidgetRepoStage.READY,
            downloadUrl = "https://example.invalid/app.apk",
          ),
        )
      WidgetSyncEngine.saveTrackedRepos(context, repos.map { it.repoSlug })
      WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot(repos = repos))

      val extraBadge =
        android.app.Notification.Builder(context)
          .setSmallIcon(android.R.drawable.stat_sys_download)
          .setContentTitle("Extra Download")
          .build()
      notifMgr.notify(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID, extraBadge)
      notifMgr.notify(com.example.widget.WidgetNotificationHelper.OPEN_APP_NOTIF_BASE + 7, extraBadge)
      assertTrue(shadowNotifMgr.allNotifications.size >= 2)

      // 1. Direct POST /api/actions/install from web dashboard triggers install-only notification cleanly
      // Allow PackageInstaller permission in Robolectric shadow if supported
      runCatching {
        val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
        val method = shadowPm.javaClass.methods.firstOrNull { it.name == "setCanRequestPackageInstalls" }
        method?.invoke(shadowPm, true)
      }
      assertTrue(com.example.web.LocalWebMirrorServer.start(context, port = 0))
      try {
        val port = com.example.web.LocalWebMirrorServer.activePort.value
        val conn =
          (java.net.URL("http://127.0.0.1:$port/api/actions/install").openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            outputStream.use {
              it.write("""{"slug":"owner/my-app","apkPath":"${stagedApk.absolutePath}"}""".toByteArray(Charsets.UTF_8))
            }
          }
        assertEquals(200, conn.responseCode)
      } finally {
        com.example.web.LocalWebMirrorServer.stop()
      }

      // Simulate Android PackageInstaller returning STATUS_PENDING_USER_ACTION to ApkInstallResultReceiver
      // after showWebInstallNotification (whether canRequestPackageInstalls shadow is enabled or not)
      com.example.widget.WidgetNotificationHelper.showWebInstallNotification(
        context = context,
        repoLabel = "owner/my-app",
        apkPath = stagedApk.absolutePath,
        confirmIntent = android.content.Intent("com.example.FALLBACK_TRAMPOLINE"),
      )
      val receiver = com.example.engine.ApkInstallResultReceiver()
      val sysConfirmIntent = android.content.Intent("android.content.pm.action.CONFIRM_INSTALL")
      val pendingActionIntent =
        android.content.Intent(com.example.engine.ApkInstallResultReceiver.ACTION_INSTALL_RESULT).apply {
          putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION)
          putExtra(android.content.Intent.EXTRA_INTENT, sysConfirmIntent)
          putExtra(com.example.engine.ApkInstallResultReceiver.EXTRA_APK_PATH, stagedApk.absolutePath)
          putExtra(com.example.engine.ApkInstallResultReceiver.EXTRA_REPO_LABEL, "owner/my-app")
        }
      receiver.onReceive(context, pendingActionIntent)

      // Even if syncAppBadgeDot runs afterward, only the single Install notification must appear
      com.example.widget.WidgetNotificationHelper.syncAppBadgeDot(context)

      assertEquals(1, shadowNotifMgr.allNotifications.size)
      assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.BADGE_NOTIF_ID))
      assertNull(shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.OPEN_APP_NOTIF_BASE + 7))

      val notif = shadowNotifMgr.getNotification(com.example.widget.WidgetNotificationHelper.UNIFIED_NOTIF_ID)
      assertNotNull(notif)
      val actions = notif!!.actions.orEmpty().map { it.title.toString() }
      assertEquals("Expected strictly one Install action button, got: $actions", listOf("Install"), actions)

      val title = notif.extras.getString(android.app.Notification.EXTRA_TITLE).orEmpty()
      val body = notif.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
      val bigText = notif.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
      assertEquals("Install · owner/my-app", title)
      assertFalse("Must not include download text: $bigText", bigText.contains("download", ignoreCase = true))
      assertFalse("Must not include progress percentage: $bigText", bigText.contains("55%"))
      assertFalse("Body must not mention downloads: $body", body.contains("download", ignoreCase = true))
      assertEquals(0, notif.extras.getInt(android.app.Notification.EXTRA_PROGRESS))
      assertEquals(0, notif.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX))

      val installActionIntent = org.robolectric.Shadows.shadowOf(notif.actions[0].actionIntent).savedIntent
      assertEquals("android.content.pm.action.CONFIRM_INSTALL", installActionIntent.action)
    } finally {
      com.example.widget.WidgetNotificationHelper.cancelAllNotifications(context)
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun `ArchiveWatcher bat is packaged in project root, APK assets, local web server, and CI workflow`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val expected = com.example.web.WebShortcutScripts.forOs("win", com.example.web.LocalWebMirrorServer.DEFAULT_PORT)
    assertEquals("ArchiveWatcher.bat", expected.fileName)
    assertTrue("Generated script should use CRLF line endings", expected.content.contains("\r\n"))

    val rootDir =
      listOf(File("."), File("..")).firstOrNull { File(it, "ArchiveWatcher.bat").isFile }
    assertNotNull("Expected packaged ArchiveWatcher.bat in project root", rootDir)
    val rootBat = File(rootDir!!, "ArchiveWatcher.bat").readText()
    assertEquals(
      "Root ArchiveWatcher.bat must stay synced with WebShortcutScripts",
      expected.content.replace("\r\n", "\n"),
      rootBat.replace("\r\n", "\n"),
    )

    val assetBat = context.assets.open("ArchiveWatcher.bat").bufferedReader().use { it.readText() }
    assertEquals(
      "Bundled asset ArchiveWatcher.bat must stay synced with WebShortcutScripts",
      expected.content.replace("\r\n", "\n"),
      assetBat.replace("\r\n", "\n"),
    )

    val workflowFile = File(rootDir, ".github/workflows/build-apk.yml")
    assertTrue("Expected CI workflow file", workflowFile.exists())
    val workflowText = workflowFile.readText()
    assertTrue("CI workflow should upload ArchiveWatcher.bat artifact", workflowText.contains("path: ArchiveWatcher.bat"))
    assertTrue("CI release should attach ArchiveWatcher.bat", workflowText.contains("ArchiveWatcher.bat"))

    assertTrue(com.example.web.LocalWebMirrorServer.start(context, port = 0))
    try {
      val port = com.example.web.LocalWebMirrorServer.activePort.value
      val conn = java.net.URL("http://127.0.0.1:$port/ArchiveWatcher.bat").openConnection() as java.net.HttpURLConnection
      assertEquals(200, conn.responseCode)
      val downloaded = conn.inputStream.bufferedReader().readText()
      assertTrue(downloaded.contains("set \"PORT=$port\""))
      assertTrue(downloaded.contains("winget install -e --id Google.PlatformTools"))
    } finally {
      com.example.web.LocalWebMirrorServer.stop()
    }
  }

  @Test
  fun `cancelDownload and cancelActiveBuild cancel in-progress work via engine and Web Mirror API`(): Unit = kotlinx.coroutines.runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    val engine = ZipExtractionEngine(context)
    engine.getCentralOutputDir().listFiles()?.forEach { it.delete() }

    val sandbox = File(context.cacheDir, "cancel_test_${System.currentTimeMillis()}").apply { mkdirs() }
    try {
      val dlRepo =
        RepoWidgetItem(
          repoSlug = "owner/active-dl",
          runNumber = 42,
          stage = WidgetRepoStage.DOWNLOADING,
          progressPercent = 48,
          detailText = "Downloading APK…",
          downloadUrl = "https://example.invalid/artifact.zip",
        )
      WidgetSyncEngine.saveTrackedRepos(context, listOf(dlRepo.repoSlug))
      WidgetSyncEngine.saveSnapshot(context, com.example.widget.WidgetSnapshot(repos = listOf(dlRepo)))

      val jobId = "active_job_${System.currentTimeMillis()}"
      com.example.engine.TermuxApkBuilder.recordJob(
        context,
        com.example.engine.TermuxBuildJob(
          id = jobId,
          projectName = "Active Build",
          zipName = "active.zip",
          extractedSourceDir = sandbox.absolutePath,
          sharedInputPath = File(sandbox, "active.zip").absolutePath,
          sharedOutputDir = sandbox.absolutePath,
          variant = "debug",
          statusText = "Compiling…",
          triggeredAtMs = System.currentTimeMillis(),
        ),
      )

      assertTrue(com.example.web.LocalWebMirrorServer.start(context, port = 0))
      try {
        val port = com.example.web.LocalWebMirrorServer.activePort.value
        fun post(path: String, json: String): Int {
          val conn = (java.net.URL("http://127.0.0.1:$port$path").openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
          }
          return conn.responseCode
        }

        assertEquals(200, post("/api/actions/cancel", """{"slug":"owner/active-dl"}"""))
        val updatedRepo = WidgetSyncEngine.loadSnapshot(context).repos.firstOrNull { it.repoSlug == "owner/active-dl" }
        assertNotNull(updatedRepo)
        assertEquals(WidgetRepoStage.IDLE, updatedRepo!!.stage)
        assertTrue(updatedRepo.detailText.contains("Cancelled", ignoreCase = true))

        assertEquals(200, post("/api/actions/cancel-termux", """{"clearQueue":true}"""))
        assertNull(com.example.engine.ExportBuildPipeline.loadActiveBuild(context))
        assertEquals(0, com.example.engine.ExportBuildPipeline.getQueuedCount(context))

        assertEquals(200, post("/api/actions/clear-termux-job", """{"jobId":"$jobId"}"""))
        assertTrue(com.example.engine.TermuxApkBuilder.loadRecentJobs(context).none { it.id == jobId })
      } finally {
        com.example.web.LocalWebMirrorServer.stop()
      }
    } finally {
      com.example.engine.ExportBuildPipeline.clearForTest(context)
      com.example.engine.TermuxApkBuilder.clearJobs(context)
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun `cleanArtificialZipInstalls deletes leftover zip installs when no new zips exist while protecting fresh uninstalled Termux build`(): Unit = kotlinx.coroutines.runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    com.example.engine.ExportBuildPipeline.clearForTest(context)
    com.example.engine.TermuxApkBuilder.clearJobs(context)
    val engine = ZipExtractionEngine(context)
    val apksDir = engine.getCentralOutputDir()
    apksDir.listFiles()?.forEach { it.delete() }

    try {
      val leftoverExportApk = File(apksDir, "export_old_artificial.apk").apply { writeText("old-artificial-bytes") }
      val freshTermuxApk = File(apksDir, "termux_fresh_app.apk").apply { writeText("fresh-apk-bytes") }
      val githubStagedApk = File(apksDir, "github_repo_app.apk").apply { writeText("github-apk-bytes") }

      WidgetSyncEngine.saveTrackedRepos(context, listOf("owner/gh-app"))
      WidgetSyncEngine.saveSnapshot(
        context,
        com.example.widget.WidgetSnapshot(
          repos =
            listOf(
              RepoWidgetItem(
                repoSlug = "owner/gh-app",
                stage = WidgetRepoStage.STAGED,
                stagedApkPath = githubStagedApk.absolutePath,
              ),
            ),
        ),
      )

      val freshJobId = "fresh_job_${System.currentTimeMillis()}"
      com.example.engine.TermuxApkBuilder.recordJob(
        context,
        com.example.engine.TermuxBuildJob(
          id = freshJobId,
          projectName = "Fresh App",
          zipName = "fresh.zip",
          extractedSourceDir = apksDir.absolutePath,
          sharedInputPath = File(context.cacheDir, "fresh.zip").absolutePath,
          sharedOutputDir = apksDir.absolutePath,
          variant = "debug",
          statusText = "APK ready — tap Install",
          triggeredAtMs = System.currentTimeMillis(),
          builtApkPath = freshTermuxApk.absolutePath,
        ),
      )

      // Automatic sweep (force = false): deletes leftover artificial APK, keeps fresh uninstalled Termux APK & GitHub APK
      val autoRemoved = engine.cleanArtificialZipInstalls(force = false)
      assertTrue("Expected leftover artificial export APK deleted", autoRemoved >= 1)
      assertFalse("Leftover export APK should be deleted", leftoverExportApk.exists())
      assertTrue("Fresh uninstalled Termux APK should be protected during automatic sweep", freshTermuxApk.exists())
      assertTrue("GitHub staged APK must remain untouched", githubStagedApk.exists())

      // Manual / Web API force cleanup: clears remaining Termux APK & job prompt too
      assertTrue(com.example.web.LocalWebMirrorServer.start(context, port = 0))
      try {
        val port = com.example.web.LocalWebMirrorServer.activePort.value
        val conn =
          (java.net.URL("http://127.0.0.1:$port/api/actions/clean-artificial-zips").openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
          }
        assertEquals(200, conn.responseCode)
      } finally {
        com.example.web.LocalWebMirrorServer.stop()
      }

      assertFalse("Forced clean should delete export/Termux staged APKs", freshTermuxApk.exists())
      assertTrue("Forced clean must still keep tracked GitHub staged APKs", githubStagedApk.exists())
      val updatedJob = com.example.engine.TermuxApkBuilder.loadRecentJobs(context).firstOrNull { it.id == freshJobId }
      assertNotNull(updatedJob)
      assertEquals("", updatedJob!!.builtApkPath)
      assertEquals("Cleaned", updatedJob.statusText)
    } finally {
      com.example.engine.ExportBuildPipeline.clearForTest(context)
      com.example.engine.TermuxApkBuilder.clearJobs(context)
      apksDir.listFiles()?.forEach { it.delete() }
    }
  }
}



