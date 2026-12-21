package com.example.ui.screens

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ArchiveRecord
import com.example.data.ArchiveStatus
import com.example.engine.ApkArtifactInfo
import com.example.engine.FormatUtils
import com.example.ui.components.ComplianceNoticeStrip
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalStatusColors

@Composable
fun ArchiveDetailScreen(
  record: ArchiveRecord,
  onBack: () -> Unit,
  onRetry: () -> Unit,
  onDelete: () -> Unit,
  onMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  BackHandler(onBack = onBack)

  val context = LocalContext.current
  val clipboard = LocalClipboardManager.current
  val statusColors = LocalStatusColors.current
  val apkInfos = remember(record.apkDetailsJson) { FormatUtils.decodeApkInfos(record.apkDetailsJson) }

  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          IconButton(onClick = onBack, modifier = Modifier.testTag("detail_back_button")) {
            Icon(
              imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
              contentDescription = stringResource(R.string.cd_back),
            )
          }
          Text(
            text = "Archive Details",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f),
          )
          IconButton(
            onClick = {
              val report =
                buildString {
                  appendLine("Archive Watcher Report")
                  appendLine("File: ${record.zipFileName}")
                  appendLine("Status: ${record.status}")
                  appendLine("Size: ${FormatUtils.formatBytes(record.zipSizeBytes)}")
                  if (record.sha256.isNotBlank()) appendLine("SHA-256: ${record.sha256}")
                  appendLine("Extracted Files: ${record.extractedFileCount}")
                  appendLine("APK Count: ${record.apkCount}")
                  if (record.apkNamesCsv.isNotBlank()) appendLine("APKs: ${record.apkNamesCsv}")
                  if (record.extractedPath.isNotBlank()) appendLine("Path: ${record.extractedPath}")
                }
              val shareIntent =
                Intent(Intent.ACTION_SEND).apply {
                  type = "text/plain"
                  putExtra(Intent.EXTRA_SUBJECT, "Staging Report: ${record.zipFileName}")
                  putExtra(Intent.EXTRA_TEXT, report)
                }
              runCatching { context.startActivity(Intent.createChooser(shareIntent, "Share Report")) }
            },
            modifier = Modifier.testTag("detail_share_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Share,
              contentDescription = stringResource(R.string.cd_share_report),
            )
          }
          IconButton(onClick = onDelete, modifier = Modifier.testTag("detail_delete_button")) {
            Icon(
              imageVector = Icons.Outlined.DeleteOutline,
              contentDescription = stringResource(R.string.cd_delete_record),
              tint = statusColors.error,
            )
          }
        }
      }

      // Header metadata card
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = record.zipFileName,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
              Spacer(modifier = Modifier.width(8.dp))
              StatusPill(status = record.status)
            }

            DetailKeyValue("Source", record.sourceLabel)
            DetailKeyValue("Archive Size", FormatUtils.formatBytes(record.zipSizeBytes))
            DetailKeyValue("Extracted Files", "${record.extractedFileCount} (${FormatUtils.formatBytes(record.totalExtractedBytes)})")
            DetailKeyValue("Detected", FormatUtils.formatDateTime(record.detectedAt))
            record.completedAt?.let { DetailKeyValue("Completed", FormatUtils.formatDateTime(it)) }
            DetailKeyValue("Alert Sent", if (record.notificationSent) "Yes" else "No")

            if (record.sha256.isNotBlank()) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = "ARCHIVE SHA-256",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                  Text(
                    text = record.sha256,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                  )
                }
                IconButton(
                  onClick = {
                    clipboard.setText(AnnotatedString(record.sha256))
                    onMessage("SHA-256 copied")
                  },
                  modifier = Modifier.testTag("copy_sha256_button"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = stringResource(R.string.cd_copy_hash),
                    modifier = Modifier.size(18.dp),
                  )
                }
              }
            }

            if (record.extractedPath.isNotBlank()) {
              Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                  text = "CENTRALIZED STAGING PATH",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                  text = record.extractedPath,
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.primary,
                )
                OutlinedButton(
                  onClick = {
                    val file = java.io.File(record.extractedPath)
                    val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                      setDataAndType(uri, "resource/folder")
                      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching {
                      context.startActivity(intent)
                    }.onFailure {
                      val fallback = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file), "*/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                      }
                      runCatching { context.startActivity(fallback) }.onFailure {
                        onMessage("Staged at: ${file.absolutePath}")
                      }
                    }
                  },
                  modifier = Modifier.height(40.dp).testTag("open_extracted_folder_button"),
                ) {
                  Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Open Staging Folder")
                }
              }
            }

            if (!record.errorMessage.isNullOrBlank()) {
              Surface(
                shape = MaterialTheme.shapes.small,
                color = statusColors.errorContainer,
              ) {
                Text(
                  text = record.errorMessage,
                  style = MaterialTheme.typography.bodySmall,
                  color = statusColors.error,
                  modifier = Modifier.padding(12.dp),
                )
              }
            }
          }
        }
      }

      if (record.status == ArchiveStatus.ERROR.name || record.status == ArchiveStatus.DETECTED.name) {
        item {
          Button(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("retry_extract_button"),
          ) {
            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Extract Archive Now")
          }
        }
      }

      item {
        ComplianceNoticeStrip(
          text =
            "APKs are extracted and inspected read-only. Direct APK installation (REQUEST_INSTALL_PACKAGES / PackageInstaller) and silent Shizuku execution are omitted to stay Creator Program-compliant.",
        )
      }

      if (apkInfos.isNotEmpty()) {
        item {
          Text(
            text = "Inspected APK Artifacts (${apkInfos.size})",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
          )
        }
        items(apkInfos, key = { it.relativePath }) { apk ->
          ApkArtifactCard(
            apk = apk,
            onCopyHash = {
              clipboard.setText(AnnotatedString(apk.sha256))
              onMessage("APK SHA-256 copied")
            },
          )
        }
      }

      item {
        OutlinedButton(
          onClick = onDelete,
          colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
          modifier = Modifier.fillMaxWidth().height(48.dp).testTag("delete_staged_archive_button"),
        ) {
          Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(8.dp))
          Text("Remove Record & Staged Files")
        }
      }
    }
  }
}

@Composable
private fun DetailKeyValue(label: String, value: String) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.Top,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(end = 12.dp),
    )
    Text(
      text = value,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurface,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun ApkArtifactCard(
  apk: ApkArtifactInfo,
  onCopyHash: () -> Unit,
) {
  val statusColors = LocalStatusColors.current

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.Android,
          contentDescription = null,
          tint = statusColors.success,
          modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = apk.fileName,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${FormatUtils.formatBytes(apk.sizeBytes)} · ${apk.entryCount} entries",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        IconButton(onClick = onCopyHash, modifier = Modifier.testTag("copy_apk_hash_${apk.fileName}")) {
          Icon(
            imageVector = Icons.Outlined.ContentCopy,
            contentDescription = stringResource(R.string.cd_copy_hash),
            modifier = Modifier.size(18.dp),
          )
        }
      }

      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CheckTag("Manifest", apk.hasManifest)
        CheckTag("DEX", apk.hasDex)
        if (apk.abis.isNotEmpty()) {
          Text(
            text = "ABI: ${apk.abis.joinToString(", ")}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      Text(
        text = "SHA-256 ${FormatUtils.shortHash(apk.sha256, 24)}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun CheckTag(label: String, ok: Boolean) {
  val statusColors = LocalStatusColors.current
  val color = if (ok) statusColors.success else MaterialTheme.colorScheme.onSurfaceVariant
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
    Icon(
      imageVector = Icons.Outlined.CheckCircle,
      contentDescription = null,
      tint = color,
      modifier = Modifier.size(13.dp),
    )
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = color,
    )
  }
}
