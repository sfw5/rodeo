package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ArchiveRecord
import com.example.data.WatcherConfig
import com.example.data.WatcherLog
import com.example.engine.FormatUtils
import com.example.service.ServiceRuntimeState
import com.example.ui.DashboardStats
import com.example.ui.components.ComplianceNoticeStrip
import com.example.ui.components.MetricCard
import com.example.ui.components.RadarPulseBackground
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalStatusColors

@Composable
fun MonitorScreen(
  config: WatcherConfig,
  serviceState: ServiceRuntimeState,
  stats: DashboardStats,
  recentArchives: List<ArchiveRecord>,
  recentLogs: List<WatcherLog>,
  isBusyImporting: Boolean,
  onToggleWatcher: () -> Unit,
  onScanNow: () -> Unit,
  onImportZip: () -> Unit,
  onPickWatchFolder: () -> Unit,
  onOpenArchive: (Long) -> Unit,
  onViewAllArchives: () -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val statusColors = LocalStatusColors.current

  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      item {
        Column(modifier = Modifier.padding(bottom = 2.dp)) {
          Text(
            text = "ARCHIVE WATCHER",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
          )
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = "Staging Monitor",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
          )
        }
      }

      // Hero Watcher Card with Live Radar Canvas
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surfaceContainer,
          border =
            BorderStroke(
              1.dp,
              if (serviceState.isRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
              else MaterialTheme.colorScheme.outlineVariant,
            ),
        ) {
          Box(modifier = Modifier.fillMaxWidth()) {
            RadarPulseBackground(
              isActive = serviceState.isRunning,
              isScanning = serviceState.isScanning,
              modifier = Modifier.matchParentSize(),
            )

            Column(modifier = Modifier.padding(20.dp)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Box(
                  modifier =
                    Modifier
                      .size(40.dp)
                      .clip(CircleShape)
                      .background(
                        if (serviceState.isRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                      ),
                  contentAlignment = Alignment.Center,
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Radar,
                    contentDescription = stringResource(R.string.cd_app_status_icon),
                    tint =
                      if (serviceState.isRunning) MaterialTheme.colorScheme.primary
                      else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                  )
                }

                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = if (serviceState.isRunning) "Service Active" else "Service Idle",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  Text(
                    text = serviceState.statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                }

                if (serviceState.isScanning || isBusyImporting) {
                  CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                  )
                }
              }

              Spacer(modifier = Modifier.height(16.dp))

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Button(
                  onClick = onToggleWatcher,
                  modifier = Modifier.weight(1f).height(48.dp).testTag("toggle_watcher_button"),
                  colors =
                    if (serviceState.isRunning) {
                      ButtonDefaults.buttonColors(
                        containerColor = statusColors.errorContainer,
                        contentColor = statusColors.error,
                      )
                    } else {
                      ButtonDefaults.buttonColors()
                    },
                ) {
                  Icon(
                    imageVector = if (serviceState.isRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(modifier = Modifier.width(6.dp))
                  Text(
                    text = if (serviceState.isRunning) "Stop" else "Start Watcher",
                    maxLines = 1,
                  )
                }

                FilledTonalButton(
                  onClick = onScanNow,
                  modifier = Modifier.height(48.dp).testTag("scan_now_button"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Scan", maxLines = 1)
                }
              }

              Spacer(modifier = Modifier.height(14.dp))

              Row(
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.45f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Text(
                  text = "POLL ${config.pollIntervalSeconds}s · AUTO-EXTRACT ${if (config.autoExtract) "ON" else "OFF"}",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                  text = "Last: ${FormatUtils.formatRelativeTime(config.lastScanAt)}",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      }

      // Metrics row
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          MetricCard(
            title = "STAGED",
            value = stats.stagedCount.toString(),
            subtitle = FormatUtils.formatBytes(stats.totalExtractedBytes),
            accent = statusColors.success,
            modifier = Modifier.weight(1f),
          )
          MetricCard(
            title = "APKS",
            value = stats.totalApksDetected.toString(),
            subtitle = "Inspected",
            accent = statusColors.active,
            modifier = Modifier.weight(1f),
          )
          MetricCard(
            title = "ERRORS",
            value = stats.errorCount.toString(),
            subtitle = if (stats.errorCount == 0) "Healthy" else "Review",
            accent = if (stats.errorCount == 0) statusColors.success else statusColors.error,
            modifier = Modifier.weight(1f),
          )
        }
      }

      // Quick Actions (SAF folder picker + Import ZIP)
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          OutlinedButton(
            onClick = onImportZip,
            enabled = !isBusyImporting,
            modifier = Modifier.weight(1f).height(48.dp).testTag("import_zip_button"),
          ) {
            Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Import .zip", maxLines = 1)
          }
          OutlinedButton(
            onClick = onPickWatchFolder,
            modifier = Modifier.weight(1f).height(48.dp).testTag("pick_watch_folder_button"),
          ) {
            Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Watch Folder", maxLines = 1)
          }
        }
      }

      // Folder Pipeline Summary Card
      item {
        Surface(
          modifier = Modifier.fillMaxWidth().clickable { onOpenSettings() }.testTag("pipeline_summary_card"),
          shape = MaterialTheme.shapes.medium,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = "Active Pipeline Paths",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = "Configure folders",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
              )
            }
            PathRow(label = "WATCH", value = config.watchFolderLabel, icon = Icons.Outlined.FolderOpen)
            PathRow(label = "STAGE", value = config.outputFolderLabel, icon = Icons.Outlined.Inventory2)
          }
        }
      }

      // Compliance Banner (Transparent staging mode)
      item {
        ComplianceNoticeStrip(
          text =
            "Compliant staging mode: extracts .zip archives, verifies SHA-256 checksums, inspects APK metadata, and sends staged alerts without direct APK installation or Shizuku execution.",
        )
      }

      // Recent Staged Archives
      item {
        SectionHeader(
          title = "Recent Archives",
          trailing = {
            if (recentArchives.isNotEmpty()) {
              TextButton(
                onClick = onViewAllArchives,
                modifier = Modifier.testTag("view_all_archives_button"),
              ) {
                Text("View all")
              }
            }
          },
        )
      }

      if (recentArchives.isEmpty()) {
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
                imageVector = Icons.Outlined.Archive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
              )
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "No archives staged yet",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Import a .zip file or select a watch folder, then tap Start Watcher.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      } else {
        items(recentArchives.take(3), key = { it.id }) { record ->
          CompactArchiveRow(record = record, onClick = { onOpenArchive(record.id) })
        }
      }

      // Activity Log Feed
      item {
        AnimatedVisibility(visible = recentLogs.isNotEmpty()) {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(title = "Activity Log")
            Surface(
              modifier = Modifier.fillMaxWidth(),
              shape = MaterialTheme.shapes.medium,
              color = MaterialTheme.colorScheme.surface,
              border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
              Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                recentLogs.take(6).forEach { entry ->
                  val tagColor =
                    when (entry.level) {
                      "SUCCESS" -> statusColors.success
                      "ERROR" -> statusColors.error
                      "WARN" -> statusColors.warning
                      else -> statusColors.active
                    }
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                  ) {
                    Text(
                      text = FormatUtils.formatClockTime(entry.timestamp),
                      style = MaterialTheme.typography.labelSmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                      text = entry.tag,
                      style = MaterialTheme.typography.labelSmall,
                      color = tagColor,
                    )
                    Text(
                      text = entry.message,
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurface,
                      maxLines = 2,
                      overflow = TextOverflow.Ellipsis,
                      modifier = Modifier.weight(1f),
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun PathRow(
  label: String,
  value: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Icon(
      imageVector = icon,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(18.dp),
    )
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.width(46.dp),
    )
    Text(
      text = value,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurface,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )
  }
}

@Composable
private fun CompactArchiveRow(
  record: ArchiveRecord,
  onClick: () -> Unit,
) {
  Surface(
    modifier =
      Modifier
        .fillMaxWidth()
        .clickable(onClick = onClick)
        .testTag("recent_archive_${record.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
          text = record.zipFileName,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text =
            "${record.apkCount} APK(s) · ${FormatUtils.formatBytes(record.zipSizeBytes)} · ${FormatUtils.formatRelativeTime(record.detectedAt)}",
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
