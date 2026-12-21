package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class ArchiveStatus {
  DETECTED,
  EXTRACTING,
  STAGED,
  SKIPPED,
  ERROR,
}

@Entity(tableName = "archive_records")
data class ArchiveRecord(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val zipFileName: String,
  val zipUri: String,
  val zipSizeBytes: Long,
  val sha256: String,
  val extractedPath: String,
  val apkCount: Int,
  val apkNamesCsv: String,
  val apkDetailsJson: String,
  val extractedFileCount: Int,
  val totalExtractedBytes: Long,
  val status: String,
  val errorMessage: String? = null,
  val sourceLabel: String,
  val detectedAt: Long,
  val completedAt: Long? = null,
  val notificationSent: Boolean = false,
)

@Entity(tableName = "watcher_logs")
data class WatcherLog(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val level: String,
  val tag: String,
  val message: String,
  val timestamp: Long = System.currentTimeMillis(),
)

@Entity(tableName = "script_entries")
data class ScriptEntry(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val name: String,
  val repoReference: String,
  val triggerEvent: String,
  val content: String,
  val isEnabled: Boolean = true,
  val updatedAt: Long = System.currentTimeMillis(),
)

enum class ApprovalStatus {
  PENDING,
  APPROVED,
  DOWNLOAD_ONLY,
  DISMISSED,
  FAILED,
}

@Entity(tableName = "pending_approvals")
data class PendingApproval(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val dedupKey: String,
  val title: String,
  val assetName: String,
  val version: String,
  val sourceType: String, // "artifact", "release", or "local_zip"
  val downloadUrl: String = "",
  val localUri: String = "",
  val sizeBytes: Long = 0L,
  val branch: String = "",
  val commitSha: String = "",
  val htmlUrl: String = "",
  val status: String = ApprovalStatus.PENDING.name,
  val errorMessage: String? = null,
  val detectedAt: Long = System.currentTimeMillis(),
  val resolvedAt: Long? = null,
)
