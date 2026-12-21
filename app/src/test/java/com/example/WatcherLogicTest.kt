package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ApprovalStatus
import com.example.data.PendingApproval
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.ZipExtractionEngine
import kotlinx.coroutines.flow.first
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
class WatcherLogicTest {

  @Test
  fun `extractRepoSlug parses github urls and shorthand`() {
    assertEquals(
      "sfw5/gh-android-watcher",
      GitHubArtifactFetcher.extractRepoSlug("https://github.com/sfw5/gh-android-watcher/"),
    )
    assertEquals(
      "sfw5/gh-android-watcher",
      GitHubArtifactFetcher.extractRepoSlug("https://github.com/sfw5/gh-android-watcher.git"),
    )
    assertEquals(
      "owner/repo",
      GitHubArtifactFetcher.extractRepoSlug("owner/repo"),
    )
    assertNull(GitHubArtifactFetcher.extractRepoSlug("not-a-repo"))
  }

  @Test
  fun `parseArtifactsJson extracts version metadata and skips expired`() {
    val json =
      """
      {
        "artifacts": [
          {
            "id": 101,
            "name": "debug-apk",
            "size_in_bytes": 4096,
            "archive_download_url": "https://api.github.com/repos/owner/repo/actions/artifacts/101/zip",
            "created_at": "2026-12-20T12:00:00Z",
            "expired": false,
            "workflow_run": {
              "id": 9001,
              "run_number": 42,
              "head_branch": "main",
              "head_sha": "abcdef1234567890",
              "status": "completed",
              "conclusion": "success"
            }
          },
          {
            "id": 102,
            "name": "old-apk",
            "size_in_bytes": 2048,
            "archive_download_url": "https://api.github.com/repos/owner/repo/actions/artifacts/102/zip",
            "created_at": "2026-01-01T00:00:00Z",
            "expired": true
          }
        ]
      }
      """.trimIndent()

    val parsed = GitHubArtifactFetcher.parseArtifactsJson(json, "owner/repo")
    assertEquals(1, parsed.size)
    val item = parsed.first()
    assertEquals("artifact", item.sourceType)
    assertEquals("run #42 (main@abcdef1)", item.version)
    assertEquals("https://github.com/owner/repo/actions/runs/9001", item.htmlUrl)
  }

  @Test
  fun `parseReleasesJson filters apk and zip assets and skips drafts`() {
    val json =
      """
      [
        {
          "tag_name": "v1.4.0",
          "draft": false,
          "published_at": "2026-12-20T10:00:00Z",
          "html_url": "https://github.com/owner/repo/releases/tag/v1.4.0",
          "assets": [
            {
              "id": 501,
              "name": "app-release.apk",
              "size": 10240,
              "browser_download_url": "https://github.com/owner/repo/releases/download/v1.4.0/app-release.apk"
            },
            {
              "id": 502,
              "name": "checksums.txt",
              "size": 128,
              "browser_download_url": "https://github.com/owner/repo/releases/download/v1.4.0/checksums.txt"
            }
          ]
        },
        {
          "tag_name": "v2.0.0-draft",
          "draft": true,
          "assets": [
            {
              "id": 503,
              "name": "draft.zip",
              "size": 1024,
              "browser_download_url": "https://example.com/draft.zip"
            }
          ]
        }
      ]
      """.trimIndent()

    val parsed = GitHubArtifactFetcher.parseReleasesJson(json)
    assertEquals(1, parsed.size)
    assertEquals("release", parsed.first().sourceType)
    assertEquals("v1.4.0", parsed.first().version)
    assertEquals("app-release.apk", parsed.first().name)
  }

  @Test
  fun `engine uses downloaded_zips and extracted_apks directories`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)
    assertEquals("downloaded_zips", engine.getWatchInboxDir().name)
    assertEquals("extracted_apks", engine.getCentralOutputDir().name)
  }

  @Test
  fun `pending approvals dao persists updates and clears resolved rows`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val db =
      Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    try {
      val dao = db.watcherDao()
      val insertedId =
        dao.insertApproval(
          PendingApproval(
            dedupKey = "release:501:v1.4.0",
            title = "owner/repo",
            assetName = "app-release.apk",
            version = "v1.4.0",
            sourceType = "release",
            downloadUrl = "https://example.com/app-release.apk",
            sizeBytes = 10240L,
          )
        )
      assertTrue(insertedId > 0L)
      val found = dao.findApprovalByDedupKey("release:501:v1.4.0")
      assertNotNull(found)
      assertEquals(ApprovalStatus.PENDING.name, found?.status)

      dao.updateApproval(found!!.copy(status = ApprovalStatus.APPROVED.name, resolvedAt = 123L))
      val afterUpdate = dao.observeApprovals().first()
      assertEquals(ApprovalStatus.APPROVED.name, afterUpdate.first().status)

      dao.clearResolvedApprovals()
      val afterClear = dao.observeApprovals().first()
      assertFalse(afterClear.any { it.id == insertedId })
    } finally {
      db.close()
    }
  }

  @Test
  fun `parseWorkflowRunsJson classifies completed, failed, and in-progress builds`() {
    val json =
      """
      {
        "workflow_runs": [
          {
            "id": 2001,
            "name": "Build APK",
            "display_title": "Add Watcher tab",
            "run_number": 12,
            "head_branch": "main",
            "head_sha": "112233445566",
            "status": "completed",
            "conclusion": "success",
            "updated_at": "2026-12-21T07:40:00Z",
            "html_url": "https://github.com/sfw5/app-one/actions/runs/2001"
          },
          {
            "id": 2002,
            "name": "Build APK",
            "display_title": "Broken keystore",
            "run_number": 11,
            "head_branch": "main",
            "head_sha": "998877665544",
            "status": "completed",
            "conclusion": "failure",
            "updated_at": "2026-12-21T07:30:00Z",
            "html_url": "https://github.com/sfw5/app-one/actions/runs/2002"
          },
          {
            "id": 2003,
            "name": "Build APK",
            "display_title": "Running now",
            "run_number": 13,
            "head_branch": "dev",
            "head_sha": "aabbccddeeff",
            "status": "in_progress",
            "conclusion": null,
            "updated_at": "2026-12-21T07:45:00Z",
            "html_url": "https://github.com/sfw5/app-one/actions/runs/2003"
          }
        ]
      }
      """.trimIndent()

    val runs = GitHubArtifactFetcher.parseWorkflowRunsJson(json, "sfw5/app-one")
    assertEquals(3, runs.size)
    assertTrue(runs[0].isSucceeded)
    assertEquals("run #12 (main@1122334)", runs[0].versionLabel)
    assertTrue(runs[1].isFailed)
    assertTrue(runs[2].isRunning)
    assertFalse(runs[2].isFailed)
  }

  @Test
  fun `BuildReadyPromptState formats termux handoff command`() {
    val prompt =
      com.example.engine.BuildReadyPromptState(
        repoTitle = "sfw5/gh-android-watcher",
        assetName = "debug-apk.zip",
        version = "run #42 (main@abcdef1)",
        savedFilePath = "/storage/downloaded_zips/debug-apk.zip",
        extractedDirPath = "/storage/extracted_apks/debug-apk",
      )
    assertEquals("termux-open \"/storage/extracted_apks/debug-apk/*.apk\"", prompt.buildTermuxCommand())

    val fallbackPrompt =
      com.example.engine.BuildReadyPromptState(
        repoTitle = "sfw5/gh-android-watcher",
        assetName = "app-debug.apk",
        version = "run #43 (main@1234567)",
        savedFilePath = "/sdcard/Download/app-debug.apk",
        extractedDirPath = "",
        isFailureFallback = true,
        failureReason = "Extraction failed",
      )
    assertTrue(fallbackPrompt.isFailureFallback)
    assertEquals("Extraction failed", fallbackPrompt.failureReason)
    assertEquals("termux-open \"/sdcard/Download/app-debug.apk\"", fallbackPrompt.buildTermuxCommand())
  }

  @Test
  fun `WatcherPreferences persists and reads manualInstallOnFailure setting`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = com.example.data.WatcherPreferences(context)
    assertTrue(prefs.config.value.manualInstallOnFailure)

    prefs.update { it.copy(manualInstallOnFailure = false) }
    assertFalse(prefs.config.value.manualInstallOnFailure)

    prefs.update { it.copy(manualInstallOnFailure = true) }
    assertTrue(prefs.config.value.manualInstallOnFailure)
  }

  @Test
  fun `findDuplicateApprovalIds removes exact duplicates and superseded older pending builds`() {
    val rows =
      listOf(
        // Exact duplicate via legacy vs new dedupKey (same downloadUrl)
        PendingApproval(
          id = 1L,
          dedupKey = "artifact:101:run #40 (main@aaa1111)",
          title = "https://github.com/sfw5/app",
          assetName = "debug-apk",
          version = "run #40 (main@aaa1111)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/101/zip",
          status = ApprovalStatus.PENDING.name,
          detectedAt = 1000L,
        ),
        PendingApproval(
          id = 2L,
          dedupKey = "sfw5/app:artifact:101:run #40 (main@aaa1111)",
          title = "sfw5/app",
          assetName = "debug-apk",
          version = "run #40 (main@aaa1111)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/101/zip",
          status = ApprovalStatus.PENDING.name,
          detectedAt = 1500L,
        ),
        // Newer PENDING build of the same artifact (should supersede id=1 and id=2)
        PendingApproval(
          id = 3L,
          dedupKey = "sfw5/app:artifact:102:run #41 (main@bbb2222)",
          title = "sfw5/app",
          assetName = "debug-apk",
          version = "run #41 (main@bbb2222)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/102/zip",
          status = ApprovalStatus.PENDING.name,
          detectedAt = 2000L,
        ),
        // Distinct artifact name in the same repo (must be kept!)
        PendingApproval(
          id = 4L,
          dedupKey = "sfw5/app:artifact:103:run #41 (main@bbb2222)",
          title = "sfw5/app",
          assetName = "release-apk",
          version = "run #41 (main@bbb2222)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/103/zip",
          status = ApprovalStatus.PENDING.name,
          detectedAt = 2000L,
        ),
        // Already APPROVED duplicate vs PENDING duplicate -> keep APPROVED (id=5), delete PENDING (id=6)
        PendingApproval(
          id = 5L,
          dedupKey = "sfw5/other:release:500:v1.0.0",
          title = "sfw5/other",
          assetName = "app-release.apk",
          version = "v1.0.0",
          sourceType = "release",
          downloadUrl = "https://github.com/sfw5/other/releases/download/v1.0.0/app-release.apk",
          status = ApprovalStatus.APPROVED.name,
          detectedAt = 900L,
        ),
        PendingApproval(
          id = 6L,
          dedupKey = "release:500:v1.0.0",
          title = "sfw5/other",
          assetName = "app-release.apk",
          version = "v1.0.0",
          sourceType = "release",
          downloadUrl = "https://github.com/sfw5/other/releases/download/v1.0.0/app-release.apk",
          status = ApprovalStatus.PENDING.name,
          detectedAt = 2500L,
        ),
      )

    val toDelete = com.example.data.ArchiveRepository.findDuplicateApprovalIds(rows).toSet()
    assertEquals(setOf(1L, 2L, 6L), toDelete)
  }

  @Test
  fun `enqueuePendingApprovalReturningId blocks duplicates and supersedes older pending builds`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = com.example.data.ArchiveRepository(context)
    val db = AppDatabase.getInstance(context)
    db.watcherDao().clearResolvedApprovals(keepStatus = "__none__")

    val firstId =
      repo.enqueuePendingApprovalReturningId(
        PendingApproval(
          dedupKey = "sfw5/app:artifact:201:run #10 (main@1111111)",
          title = "sfw5/app",
          assetName = "debug-apk",
          version = "run #10 (main@1111111)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/201/zip",
          detectedAt = 1000L,
        )
      )
    assertNotNull(firstId)

    // Duplicate with different dedupKey format but same downloadUrl must be ignored
    val dupId =
      repo.enqueuePendingApprovalReturningId(
        PendingApproval(
          dedupKey = "artifact:201:run #10 (main@1111111)",
          title = "https://github.com/sfw5/app",
          assetName = "debug-apk",
          version = "run #10 (main@1111111)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/201/zip",
          detectedAt = 1100L,
        )
      )
    assertNull(dupId)

    // Newer run for the same artifact track should supersede the old PENDING entry
    val newerId =
      repo.enqueuePendingApprovalReturningId(
        PendingApproval(
          dedupKey = "sfw5/app:artifact:202:run #11 (main@2222222)",
          title = "sfw5/app",
          assetName = "debug-apk",
          version = "run #11 (main@2222222)",
          sourceType = "artifact",
          downloadUrl = "https://api.github.com/repos/sfw5/app/actions/artifacts/202/zip",
          detectedAt = 2000L,
        )
      )
    assertNotNull(newerId)

    val remaining = db.watcherDao().getAllApprovals()
    assertEquals(1, remaining.size)
    assertEquals(newerId, remaining.first().id)
  }
}
