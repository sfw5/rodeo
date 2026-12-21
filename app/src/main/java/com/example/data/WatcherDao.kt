package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface WatcherDao {
  @Query("SELECT * FROM archive_records ORDER BY detectedAt DESC")
  fun observeArchives(): Flow<List<ArchiveRecord>>

  @Query("SELECT * FROM archive_records ORDER BY detectedAt DESC")
  suspend fun getAllArchives(): List<ArchiveRecord>

  @Query("SELECT * FROM archive_records WHERE id = :id LIMIT 1")
  fun observeArchiveById(id: Long): Flow<ArchiveRecord?>

  @Query("SELECT * FROM archive_records WHERE zipFileName = :fileName AND zipSizeBytes = :sizeBytes AND status = :status LIMIT 1")
  suspend fun findArchive(fileName: String, sizeBytes: Long, status: String): ArchiveRecord?

  @Query("SELECT * FROM archive_records WHERE sha256 = :sha256 AND status = :status LIMIT 1")
  suspend fun findBySha256(sha256: String, status: String): ArchiveRecord?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertArchive(record: ArchiveRecord): Long

  @Update
  suspend fun updateArchive(record: ArchiveRecord)

  @Query("DELETE FROM archive_records WHERE id = :id")
  suspend fun deleteArchiveById(id: Long)

  @Query("DELETE FROM archive_records")
  suspend fun clearArchives()

  @Query("SELECT * FROM watcher_logs ORDER BY timestamp DESC LIMIT 150")
  fun observeLogs(): Flow<List<WatcherLog>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertLog(log: WatcherLog)

  @Query("DELETE FROM watcher_logs")
  suspend fun clearLogs()

  @Query("SELECT * FROM script_entries ORDER BY updatedAt DESC")
  fun observeScripts(): Flow<List<ScriptEntry>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertScript(entry: ScriptEntry): Long

  @Update
  suspend fun updateScript(entry: ScriptEntry)

  @Query("DELETE FROM script_entries WHERE id = :id")
  suspend fun deleteScriptById(id: Long)

  @Query("SELECT * FROM pending_approvals ORDER BY detectedAt DESC")
  fun observeApprovals(): Flow<List<PendingApproval>>

  @Query("SELECT * FROM pending_approvals WHERE dedupKey = :dedupKey LIMIT 1")
  suspend fun findApprovalByDedupKey(dedupKey: String): PendingApproval?

  @Query("SELECT * FROM pending_approvals WHERE id = :id LIMIT 1")
  suspend fun findApprovalById(id: Long): PendingApproval?

  @Query("SELECT * FROM archive_records WHERE id = :id LIMIT 1")
  suspend fun findArchiveById(id: Long): ArchiveRecord?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertApproval(item: PendingApproval): Long

  @Update
  suspend fun updateApproval(item: PendingApproval)

  @Query("SELECT * FROM pending_approvals ORDER BY detectedAt DESC, id DESC")
  suspend fun getAllApprovals(): List<PendingApproval>

  @Query("DELETE FROM pending_approvals WHERE id = :id")
  suspend fun deleteApprovalById(id: Long)

  @Query("DELETE FROM pending_approvals WHERE id IN (:ids)")
  suspend fun deleteApprovalsByIds(ids: List<Long>)

  @Query("DELETE FROM pending_approvals WHERE status != :keepStatus")
  suspend fun clearResolvedApprovals(keepStatus: String = ApprovalStatus.PENDING.name)
}
