package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ApprovalStatus
import com.example.data.ArchiveRecord
import com.example.data.PendingApproval
import com.example.data.WatcherConfig
import com.example.data.WatcherLog
import com.example.engine.FormatUtils
import com.example.ui.DownloadProgressState
import com.example.ui.components.ComplianceNoticeStrip
import com.example.ui.components.MetricCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalStatusColors

@Composable
fun WatcherScreen(
  config: WatcherConfig,
  approvals: List<PendingApproval>,
  downloadHistory: List<DownloadProgressState>,
  archives: List<ArchiveRecord>,
  logs: List<WatcherLog>,
  isSyncingArtifacts: Boolean,
  lastSyncError: String?,
  onSyncNow: () -> Unit,
  onApproveAndStage: (PendingApproval) -> Unit,
  onDownloadOnly: (PendingApproval) -> Unit,
  onDismissApproval: (PendingApproval) -> Unit,
  onClearResolvedApprovals: () -> Unit,
  onClearDownloadHistory: () -> Unit,
  onOpenArchive: (Long) -> Unit,
  onOpenSettings: () -> Unit,
  onMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current

  val pendingItems = remember(approvals) {
    approvals.filter { it.status == ApprovalStatus.PENDING.name }
  }
  val resolvedItems = remember(approvals) {
    approvals.filter { it.status != ApprovalStatus.PENDING.name }
  }
  val activeDownloadsCount = remember(downloadHistory) {
    downloadHistory.count { !it.isComplete && !it.isFailed }
  }

  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.Bottom,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "BUILD & APPROVAL WATCHER",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
              text = "Watcher",
              style = MaterialTheme.typography.displaySmall,
              color = MaterialTheme.colorScheme.onBackground,
            )
          }
          FilledTonalButton(
            onClick = onSyncNow,
            enabled = !isSyncingArtifacts,
            modifier = Modifier.height(48.dp).testTag("watcher_sync_button"),
          ) {
            if (isSyncingArtifacts) {
              CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
              Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text("Check Builds", maxLines = 1)
          }
        }
      }

      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          MetricCard(
            title = "WAITING",
            value = pendingItems.size.toString(),
            subtitle = "Approval",
            accent = if (pendingItems.isNotEmpty()) statusColors.warning else statusColors.success,
            modifier = Modifier.weight(1f),
          )
          MetricCard(
            title = "ACTIVE DL",
            value = activeDownloadsCount.toString(),
            subtitle = if (downloadHistory.isEmpty()) "Idle" else "${downloadHistory.size} tracked",
            accent = statusColors.active,
            modifier = Modifier.weight(1f),
          )
          MetricCard(
            title = "STAGED",
            value = archives.count { it.status == "STAGED" }.toString(),
            subtitle = "Ready",
            accent = statusColors.success,
            modifier = Modifier.weight(1f),
          )
        }
      }

      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.medium,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "TRACKED SOURCE",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.primary,
                )
                Text(
                  text = config.repoUrl.ifBlank { "No GitHub repo configured" },
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
              TextButton(
                onClick = onOpenSettings,
                modifier = Modifier.height(48.dp).testTag("watcher_open_settings_button"),
              ) {
                Text(if (config.githubToken.isBlank()) "Add Token" else "Token Set", maxLines = 1)
              }
            }

            if (!lastSyncError.isNullOrBlank()) {
              Row(
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(statusColors.errorContainer)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Icon(
                  imageVector = Icons.Outlined.ErrorOutline,
                  contentDescription = null,
                  tint = statusColors.error,
                  modifier = Modifier.size(16.dp),
                )
                Text(
                  text = lastSyncError,
                  style = MaterialTheme.typography.labelSmall,
                  color = statusColors.error,
                )
              }
            }
          }
        }
      }

      // Download Progress Section
      item {
        SectionHeader(
          title = "Download Progress",
          trailing = {
            if (downloadHistory.isNotEmpty() && activeDownloadsCount == 0) {
              TextButton(
                onClick = onClearDownloadHistory,
                modifier = Modifier.height(48.dp).testTag("clear_download_history_button"),
              ) {
                Text("Clear")
              }
            }
          },
        )
      }

      if (downloadHistory.isEmpty()) {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Row(
              modifier = Modifier.padding(16.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Icon(
                imageVector = Icons.Outlined.CloudDownload,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp),
              )
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "No active downloads",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Approve a build notification below to track version, bytes, and extraction progress here.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      } else {
        items(downloadHistory, key = { it.id }) { dl ->
          DownloadProgressCard(state = dl)
        }
      }

      // Notifications Waiting on Approval
      item {
        SectionHeader(
          title = "Waiting on Approval (${pendingItems.size})",
        )
      }

      if (pendingItems.isEmpty()) {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Row(
              modifier = Modifier.padding(16.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Icon(
                imageVector = Icons.Outlined.NotificationsNone,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp),
              )
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Queue is clear",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Tap Check Builds to pull GitHub Releases and Actions artifacts, or turn off Auto-Extract in Settings to hold local ZIPs here.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      } else {
        items(pendingItems, key = { "pending_${it.id}" }) { item ->
          PendingApprovalCard(
            item = item,
            onApprove = { onApproveAndStage(item) },
            onDownloadOnly = { onDownloadOnly(item) },
            onDismiss = { onDismissApproval(item) },
            onOpenUrl = { url ->
              runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
              }.onFailure { onMessage("No browser available to open link") }
            },
          )
        }
      }

      // Compliance note
      item {
        ComplianceNoticeStrip(
          text =
            "Approve & Stage saves archives to downloaded_zips and extracts inspected APKs into extracted_apks. Direct APK installation and Shizuku execution are omitted for Creator Program compliance.",
        )
      }

      // Resolved Approval History
      if (resolvedItems.isNotEmpty()) {
        item {
          SectionHeader(
            title = "Resolved Notifications (${resolvedItems.size})",
            trailing = {
              TextButton(
                onClick = onClearResolvedApprovals,
                modifier = Modifier.height(48.dp).testTag("clear_resolved_approvals_button"),
              ) {
                Text("Clear")
              }
            },
          )
        }
        items(resolvedItems.take(8), key = { "resolved_${it.id}" }) { item ->
          ResolvedApprovalRow(item = item)
        }
      }

      // Recent Pipeline Activity
      if (archives.isNotEmpty()) {
        item {
          SectionHeader(title = "Recent Pipeline Archives")
        }
        items(archives.take(5), key = { "pipeline_${it.id}" }) { record ->
          Surface(
            onClick = { onOpenArchive(record.id) },
            modifier = Modifier.fillMaxWidth().testTag("watcher_archive_${record.id}"),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Row(
              modifier = Modifier.padding(14.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  text = record.zipFileName,
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text = "${record.sourceLabel} · ${record.apkCount} APK(s) · ${FormatUtils.formatBytes(record.zipSizeBytes)}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
              StatusPill(status = record.status)
            }
          }
        }
      }

      if (logs.isNotEmpty()) {
        item {
          SectionHeader(title = "Watcher Log Stream")
        }
        items(logs.take(12), key = { "log_${it.id}" }) { log ->
          val tagColor =
            when (log.level) {
              "SUCCESS" -> statusColors.success
              "ERROR" -> statusColors.error
              "WARN" -> statusColors.warning
              else -> statusColors.active
            }
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Row(
              modifier = Modifier.padding(10.dp),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.Top,
            ) {
              Text(
                text = FormatUtils.formatClockTime(log.timestamp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              Surface(
                shape = RoundedCornerShape(4.dp),
                color = tagColor.copy(alpha = 0.15f),
              ) {
                Text(
                  text = log.tag,
                  style = MaterialTheme.typography.labelSmall,
                  color = tagColor,
                  modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
              }
              Text(
                text = log.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun DownloadProgressCard(state: DownloadProgressState) {
  val statusColors = LocalStatusColors.current
  val accentColor =
    when {
      state.isFailed -> statusColors.error
      state.isComplete -> statusColors.success
      else -> MaterialTheme.colorScheme.primary
    }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("watcher_download_card_${state.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector =
            when {
              state.isFailed -> Icons.Outlined.ErrorOutline
              state.isComplete -> Icons.Outlined.CheckCircle
              else -> Icons.Outlined.CloudDownload
            },
          contentDescription = null,
          tint = accentColor,
          modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = state.artifactName,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            VersionBadge(label = state.version, color = accentColor)
            Text(
              text = state.statusLabel,
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        Text(
          text = if (state.isFailed) "ERR" else "${(state.progress * 100).toInt()}%",
          style = MaterialTheme.typography.titleSmall,
          color = accentColor,
        )
      }

      LinearProgressIndicator(
        progress = { state.progress.coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
        color = accentColor,
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = "${FormatUtils.formatBytes(state.downloadedBytes)} / ${FormatUtils.formatBytes(state.totalBytes)}",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          text = FormatUtils.formatRelativeTime(state.updatedAt),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      if (!state.errorMessage.isNullOrBlank()) {
        Text(
          text = state.errorMessage,
          style = MaterialTheme.typography.labelSmall,
          color = statusColors.error,
        )
      }
    }
  }
}

@Composable
private fun PendingApprovalCard(
  item: PendingApproval,
  onApprove: () -> Unit,
  onDownloadOnly: () -> Unit,
  onDismiss: () -> Unit,
  onOpenUrl: (String) -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val sourceLabel =
    when (item.sourceType) {
      "release" -> "RELEASE"
      "local_zip" -> "LOCAL ZIP"
      else -> "ARTIFACT"
    }
  val sourceColor =
    when (item.sourceType) {
      "release" -> statusColors.success
      "local_zip" -> statusColors.warning
      else -> statusColors.active
    }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("approval_card_${item.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, statusColors.warning.copy(alpha = 0.5f)),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Surface(
              shape = RoundedCornerShape(4.dp),
              color = sourceColor.copy(alpha = 0.16f),
            ) {
              Text(
                text = sourceLabel,
                style = MaterialTheme.typography.labelSmall,
                color = sourceColor,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
            VersionBadge(label = item.version, color = MaterialTheme.colorScheme.primary)
          }
          Text(
            text = item.assetName,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${item.title} · ${FormatUtils.formatBytes(item.sizeBytes)} · ${FormatUtils.formatRelativeTime(item.detectedAt)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        if (item.htmlUrl.startsWith("https://")) {
          IconButton(
            onClick = { onOpenUrl(item.htmlUrl) },
            modifier = Modifier.testTag("approval_open_url_${item.id}"),
          ) {
            Icon(
              imageVector = Icons.Outlined.OpenInBrowser,
              contentDescription = stringResource(R.string.cd_open_build_page),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(20.dp),
            )
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Button(
          onClick = onApprove,
          modifier = Modifier.weight(1f).height(48.dp).testTag("approval_approve_${item.id}"),
        ) {
          Icon(Icons.Outlined.DownloadDone, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("Approve & Stage", maxLines = 1)
        }
        OutlinedButton(
          onClick = onDownloadOnly,
          modifier = Modifier.height(48.dp).testTag("approval_zip_only_${item.id}"),
        ) {
          Icon(Icons.Outlined.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text("Zip Only", maxLines = 1)
        }
        IconButton(
          onClick = onDismiss,
          modifier = Modifier.testTag("approval_dismiss_${item.id}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = stringResource(R.string.cd_dismiss_approval),
            tint = statusColors.error,
            modifier = Modifier.size(20.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun ResolvedApprovalRow(item: PendingApproval) {
  val statusColors = LocalStatusColors.current
  val statusColor =
    when (item.status) {
      ApprovalStatus.APPROVED.name -> statusColors.success
      ApprovalStatus.DOWNLOAD_ONLY.name -> statusColors.active
      ApprovalStatus.FAILED.name -> statusColors.error
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("resolved_approval_${item.id}"),
    shape = MaterialTheme.shapes.small,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Row(
      modifier = Modifier.padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = item.assetName,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = buildString {
            append(item.version)
            item.errorMessage?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
          },
          style = MaterialTheme.typography.labelSmall,
          color = if (item.status == ApprovalStatus.FAILED.name) statusColors.error else MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Surface(
        shape = RoundedCornerShape(4.dp),
        color = statusColor.copy(alpha = 0.14f),
      ) {
        Text(
          text = item.status.replace("_", " "),
          style = MaterialTheme.typography.labelSmall,
          color = statusColor,
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
      }
    }
  }
}

@Composable
private fun VersionBadge(label: String, color: Color) {
  Surface(
    shape = RoundedCornerShape(4.dp),
    color = color.copy(alpha = 0.14f),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      Icon(
        imageVector = Icons.Outlined.Tag,
        contentDescription = null,
        tint = color,
        modifier = Modifier.size(12.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}
