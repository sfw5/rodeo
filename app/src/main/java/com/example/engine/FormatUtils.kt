package com.example.engine

import android.net.Uri
import android.provider.DocumentsContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

data class ApkArtifactInfo(
  val fileName: String,
  val relativePath: String,
  val sizeBytes: Long,
  val sha256: String,
  val hasManifest: Boolean,
  val hasDex: Boolean,
  val abis: List<String>,
  val entryCount: Int,
)

object FormatUtils {
  fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var unitIdx = 0
    while (value >= 1024.0 && unitIdx < units.lastIndex) {
      value /= 1024.0
      unitIdx++
    }
    return if (unitIdx == 0) "$bytes B"
    else String.format(Locale.US, "%.1f %s", value, units[unitIdx])
  }

  fun formatRelativeTime(timestamp: Long?): String {
    if (timestamp == null || timestamp <= 0L) return "Never"
    val diff = System.currentTimeMillis() - timestamp
    val seconds = abs(diff) / 1000L
    return when {
      seconds < 5 -> "Just now"
      seconds < 60 -> "${seconds}s ago"
      seconds < 3600 -> "${seconds / 60}m ago"
      seconds < 86400 -> "${seconds / 3600}h ago"
      else -> SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(timestamp))
    }
  }

  fun formatClockTime(timestamp: Long): String {
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestamp))
  }

  fun formatDateTime(timestamp: Long): String {
    return SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.US).format(Date(timestamp))
  }

  fun formatInstallTimestamp(timestamp: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (timestamp <= 0L) return ""
    val targetCal = java.util.Calendar.getInstance().apply { timeInMillis = timestamp }
    val nowCal = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
    val sameYear = targetCal.get(java.util.Calendar.YEAR) == nowCal.get(java.util.Calendar.YEAR)
    val sameDay =
      sameYear &&
        targetCal.get(java.util.Calendar.DAY_OF_YEAR) == nowCal.get(java.util.Calendar.DAY_OF_YEAR)
    return when {
      sameDay -> "Today, ${SimpleDateFormat("HH:mm", Locale.US).format(Date(timestamp))}"
      sameYear -> SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(timestamp))
      else -> formatDateTime(timestamp)
    }
  }

  fun shortHash(hash: String, prefixLength: Int = 12): String {
    if (hash.isBlank()) return "Pending"
    return if (hash.length <= prefixLength) hash else "${hash.take(prefixLength)}…"
  }

  fun friendlyTreeLabel(treeUri: Uri): String {
    return try {
      val docId = DocumentsContract.getTreeDocumentId(treeUri)
      val clean = docId.substringAfter(":", docId).trim('/')
      if (clean.isBlank()) "Selected Folder" else clean.replace("/", " / ")
    } catch (_: Exception) {
      treeUri.lastPathSegment?.substringAfter(":", treeUri.lastPathSegment ?: "Selected Folder")
        ?: "Selected Folder"
    }
  }

  fun sanitizeFolderName(fileName: String): String {
    val stem = fileName.substringBeforeLast(".zip").ifBlank { fileName }
    val sanitized = stem.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_', '.')
    return sanitized.ifBlank { "archive_${System.currentTimeMillis()}" }.take(64)
  }

  fun encodeApkInfos(items: List<ApkArtifactInfo>): String {
    val array = JSONArray()
    items.forEach { info ->
      val obj = JSONObject()
      obj.put("fileName", info.fileName)
      obj.put("relativePath", info.relativePath)
      obj.put("sizeBytes", info.sizeBytes)
      obj.put("sha256", info.sha256)
      obj.put("hasManifest", info.hasManifest)
      obj.put("hasDex", info.hasDex)
      obj.put("entryCount", info.entryCount)
      val abiArr = JSONArray()
      info.abis.forEach { abiArr.put(it) }
      obj.put("abis", abiArr)
      array.put(obj)
    }
    return array.toString()
  }

  fun decodeApkInfos(json: String): List<ApkArtifactInfo> {
    if (json.isBlank()) return emptyList()
    return try {
      val array = JSONArray(json)
      buildList {
        for (i in 0 until array.length()) {
          val obj = array.optJSONObject(i) ?: continue
          val abiArr = obj.optJSONArray("abis")
          val abis = buildList {
            if (abiArr != null) {
              for (j in 0 until abiArr.length()) {
                abiArr.optString(j).takeIf { it.isNotBlank() }?.let(::add)
              }
            }
          }
          add(
            ApkArtifactInfo(
              fileName = obj.optString("fileName"),
              relativePath = obj.optString("relativePath"),
              sizeBytes = obj.optLong("sizeBytes"),
              sha256 = obj.optString("sha256"),
              hasManifest = obj.optBoolean("hasManifest"),
              hasDex = obj.optBoolean("hasDex"),
              abis = abis,
              entryCount = obj.optInt("entryCount"),
            )
          )
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }
}
