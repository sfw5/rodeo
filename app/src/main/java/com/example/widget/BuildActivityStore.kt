package com.example.widget

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class BuildActivityType(val wire: String, val label: String) {
  BUILD_STARTED("build_started", "Build Started"),
  BUILD_COMPLETE("build_complete", "Build Complete"),
  INSTALLED("installed", "Installed"),
  BUILD_FAILED("build_failed", "Build Failed");

  companion object {
    fun fromWire(value: String?): BuildActivityType =
      entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: BUILD_STARTED
  }
}

data class BuildActivityEntry(
  val id: String,
  val type: BuildActivityType,
  val title: String,
  val detail: String = "",
  val source: InstallSource = InstallSource.UNKNOWN,
  val runNumber: Int = 0,
  val timestampMs: Long = System.currentTimeMillis(),
  val htmlUrl: String = "",
)

object BuildActivityStore {
  private const val PREFS_NAME = "build_progress_widget_prefs"
  private const val KEY_BUILD_ACTIVITY = "build_activity_log_json"
  private const val MAX_ENTRIES = 30

  private val lock = Any()
  private val _liveActivity = MutableStateFlow<List<BuildActivityEntry>>(emptyList())
  val liveActivity: StateFlow<List<BuildActivityEntry>> = _liveActivity.asStateFlow()

  fun load(context: Context): List<BuildActivityEntry> {
    val appCtx = context.applicationContext
    val entries =
      synchronized(lock) {
        readLocked(appCtx)
      }
    _liveActivity.value = entries
    return entries
  }

  /**
   * Records a build lifecycle activity (e.g., Build Started, Build Complete, Installed, Build Failed).
   * Returns true if newly recorded, or false if an entry with the same [BuildActivityEntry.id] already exists.
   */
  fun record(context: Context, entry: BuildActivityEntry): Boolean {
    val appCtx = context.applicationContext
    val cleanTitle = entry.title.trim()
    if (cleanTitle.isBlank()) return false
    val normalizedId =
      entry.id.trim().ifBlank {
        "${entry.type.wire}:${cleanTitle.lowercase()}:${entry.timestampMs}"
      }
    val normalized =
      entry.copy(
        id = normalizedId,
        title = cleanTitle,
        detail = entry.detail.trim(),
        timestampMs = entry.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
      )
    val updated: List<BuildActivityEntry>? =
      synchronized(lock) {
        val current = readLocked(appCtx)
        if (current.any { it.id == normalized.id }) {
          null
        } else {
          val next = (listOf(normalized) + current).take(MAX_ENTRIES)
          writeLocked(appCtx, next)
          next
        }
      }
    return if (updated != null) {
      _liveActivity.value = updated
      true
    } else {
      false
    }
  }

  fun clear(context: Context) {
    val appCtx = context.applicationContext
    synchronized(lock) {
      appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .remove(KEY_BUILD_ACTIVITY)
        .commit()
    }
    _liveActivity.value = emptyList()
  }

  private fun readLocked(appCtx: Context): List<BuildActivityEntry> {
    val raw =
      appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getString(KEY_BUILD_ACTIVITY, null)
        .orEmpty()
    if (raw.isBlank()) return emptyList()
    return runCatching {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val title = obj.optString("title", "").trim()
          if (title.isBlank()) continue
          val type = BuildActivityType.fromWire(obj.optString("type"))
          val ts = obj.optLong("timestampMs", 0L)
          val id = obj.optString("id", "").ifBlank { "${type.wire}:${title.lowercase()}:$ts" }
          add(
            BuildActivityEntry(
              id = id,
              type = type,
              title = title,
              detail = obj.optString("detail", ""),
              source = InstallSource.fromWire(obj.optString("source")),
              runNumber = obj.optInt("runNumber", 0),
              timestampMs = ts,
              htmlUrl = obj.optString("htmlUrl", ""),
            ),
          )
        }
      }
    }.getOrDefault(emptyList())
  }

  private fun writeLocked(appCtx: Context, entries: List<BuildActivityEntry>) {
    val arr = JSONArray()
    entries.forEach { entry ->
      arr.put(
        JSONObject().apply {
          put("id", entry.id)
          put("type", entry.type.wire)
          put("title", entry.title)
          put("detail", entry.detail)
          put("source", entry.source.wire)
          put("runNumber", entry.runNumber)
          put("timestampMs", entry.timestampMs)
          put("htmlUrl", entry.htmlUrl)
        },
      )
    }
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_BUILD_ACTIVITY, arr.toString())
      .commit()
  }
}
