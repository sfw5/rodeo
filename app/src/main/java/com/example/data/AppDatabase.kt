package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
  entities = [ArchiveRecord::class, WatcherLog::class, ScriptEntry::class, PendingApproval::class],
  version = 2,
  exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
  abstract fun watcherDao(): WatcherDao

  companion object {
    @Volatile private var instance: AppDatabase? = null

    val MIGRATION_1_2 =
      object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `pending_approvals` (
              `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
              `dedupKey` TEXT NOT NULL,
              `title` TEXT NOT NULL,
              `assetName` TEXT NOT NULL,
              `version` TEXT NOT NULL,
              `sourceType` TEXT NOT NULL,
              `downloadUrl` TEXT NOT NULL,
              `localUri` TEXT NOT NULL,
              `sizeBytes` INTEGER NOT NULL,
              `branch` TEXT NOT NULL,
              `commitSha` TEXT NOT NULL,
              `htmlUrl` TEXT NOT NULL,
              `status` TEXT NOT NULL,
              `errorMessage` TEXT,
              `detectedAt` INTEGER NOT NULL,
              `resolvedAt` INTEGER
            )
            """.trimIndent()
          )
        }
      }

    fun getInstance(context: Context): AppDatabase {
      return instance ?: synchronized(this) {
        instance ?: Room.databaseBuilder(
          context.applicationContext,
          AppDatabase::class.java,
          "archive_watcher.db",
        ).addMigrations(MIGRATION_1_2).build().also { instance = it }
      }
    }
  }
}
