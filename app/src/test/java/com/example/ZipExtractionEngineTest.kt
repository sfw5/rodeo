package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.ZipExtractionEngine
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ZipExtractionEngineTest {

  @Test
  fun `extracts valid zip and inspects embedded apk metadata`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)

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
      zos.putNextEntry(ZipEntry("builds/sample.apk"))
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

    assertEquals(2, result.extractedFileCount)
    assertEquals(1, result.apkArtifacts.size)
    assertTrue(result.sha256.length == 64)
    val apk = result.apkArtifacts.first()
    assertEquals("sample.apk", apk.fileName)
    assertTrue(apk.hasManifest)
    assertTrue(apk.hasDex)
    assertEquals(listOf("arm64-v8a"), apk.abis)
  }

  @Test(expected = SecurityException::class)
  fun `blocks zip slip path traversal entries`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)

    val evilZip = File(context.cacheDir, "evil.zip")
    ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
      zos.putNextEntry(ZipEntry("../escape.txt"))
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
  fun `lists and deletes extracted folders cleanly`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)

    val simpleZip = File(context.cacheDir, "notes_bundle.zip")
    ZipOutputStream(FileOutputStream(simpleZip)).use { zos ->
      zos.putNextEntry(ZipEntry("notes.txt"))
      zos.write("hello world".toByteArray())
      zos.closeEntry()
    }

    val result =
      engine.extractArchive(
        sourceUri = Uri.fromFile(simpleZip),
        zipFileName = simpleZip.name,
        maxExtractSizeMb = 10,
        safOutputTreeUri = null,
      )

    val listed = engine.listExtractedFolders()
    val match = listed.firstOrNull { it.folderPath == result.extractedDirPath }
    assertTrue(match != null)
    assertEquals(1, match!!.fileCount)
    assertEquals(0, match.apkCount)

    assertTrue(engine.deleteExtractedFolder(result.extractedDirPath))
    val afterDelete = engine.listExtractedFolders()
    assertTrue(afterDelete.none { it.folderPath == result.extractedDirPath })
  }

  @Test
  fun `widgetSyncEngine parses repo slugs calculates step progress and sorts by priority`() {
    assertEquals(
      "sfw5/Rodeo",
      com.example.widget.WidgetSyncEngine.extractRepoSlug("https://github.com/sfw5/Rodeo.git"),
    )
    assertEquals(
      "owner/app",
      com.example.widget.WidgetSyncEngine.extractRepoSlug("owner/app"),
    )
    assertEquals("ghp_123", com.example.widget.WidgetSyncEngine.normalizeToken("Bearer \"ghp_123\""))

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
    val (pct, detail) = com.example.widget.WidgetSyncEngine.computeProgressFromJobsJson(jobsJson, "in_progress")
    assertEquals(50, pct)
    assertTrue(detail.contains("2/4"))
    assertTrue(detail.contains("Build APK"))

    val sorted =
      com.example.widget.WidgetSyncEngine.sortReposForProductivity(
        listOf(
          com.example.widget.RepoWidgetItem(repoSlug = "a/idle", stage = com.example.widget.WidgetRepoStage.IDLE),
          com.example.widget.RepoWidgetItem(repoSlug = "b/ready", stage = com.example.widget.WidgetRepoStage.READY),
          com.example.widget.RepoWidgetItem(repoSlug = "c/failed", stage = com.example.widget.WidgetRepoStage.FAILED),
          com.example.widget.RepoWidgetItem(repoSlug = "d/staged", stage = com.example.widget.WidgetRepoStage.STAGED),
          com.example.widget.RepoWidgetItem(repoSlug = "e/dl", stage = com.example.widget.WidgetRepoStage.DOWNLOADING),
        ),
      )
    assertEquals(listOf("e/dl", "c/failed", "b/ready", "d/staged", "a/idle"), sorted.map { it.repoSlug })
  }
}
