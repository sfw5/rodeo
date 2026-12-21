package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.GitHubWorkflowRun
import com.example.ui.BuildRunFilter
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
  allWorkflowRuns: List<GitHubWorkflowRun>,
  filteredWorkflowRuns: List<GitHubWorkflowRun>,
  selectedBuildFilter: BuildRunFilter,
  lastBuildsUpdatedAt: Long?,
  archives: List<ArchiveRecord>,
  logs: List<WatcherLog>,
  isSyncingArtifacts: Boolean,
  lastSyncError: String?,
  onSyncNow: () -> Unit,
  onSetBuildFilter: (BuildRunFilter) -> Unit,
  onAddTrackedRepo: (String) -> Unit,
  onRemoveTrackedRepo: (String) -> Unit,
  onToggleAutoDownload: (Boolean) -> Unit,
  onApproveAndStage: (PendingApproval) -> Unit,
  onDownloadOnly: (PendingApproval) -> Unit,
  onDismissApproval: (PendingApproval) -> Unit,
  onReviewApproval: (PendingApproval) -> Unit,
  onManualInstallDownload: (DownloadProgressState) -> Unit,
  onClearResolvedApprovals: () -> Unit,
  onClearDownloadHistory: () -> Unit,
  onOpenArchive: (Long) -> Unit,
  onOpenSettings: () -> Unit,
  onMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  var newRepoInput by remember { mutableStateOf("") }

  val pendingItems = remember(approvals) {
    approvals.filter { it.status == ApprovalStatus.PENDING.name }
  }
  val resolvedItems = remember(approvals) {
    approvals.filter { it.status != ApprovalStatus.PENDING.name }
  }
  val succeededRunsCount = remember(allWorkflowRuns) { allWorkflowRuns.count { it.isSucceeded } }
  val failedRunsCount = remember(allWorkflowRuns) { allWorkflowRuns.count { it.isFailed } }
  val activeDownloadsCount = remember(downloadHistory) {
    downloadHistory.count { !it.isComplete && !it.isFailed }
  }

  val openBrowser: (String) -> Unit = { url ->
    runCatching {
      context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }.onFailure { onMessage("No browser available to open link") }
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
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Box(
                modifier =
                  Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (isSyncingArtifacts) statusColors.active else statusColors.success)
              )
              Text(
                text = "LIVE WATCHER · EVERY ${config.pollIntervalSeconds}S",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            }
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
            Text("Refresh", maxLines = 1)
          }
        }
      }

      // Live summary metrics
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
            title = "PASSED",
            value = succeededRunsCount.toString(),
            subtitle = "Builds",
            accent = statusColors.success,
            modifier = Modifier.weight(1f),
          )
          MetricCard(
            title = "FAILED",
            value = failedRunsCount.toString(),
            subtitle = if (failedRunsCount == 0) "Clean" else "Check logs",
            accent = if (failedRunsCount == 0) statusColors.active else statusColors.error,
            modifier = Modifier.weight(1f),
          )
        }
      }

      // Tracked Repos & Auto-Download Controls
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.medium,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "TRACKED REPOS (${config.trackedRepos.size})",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.primary,
                )
                Text(
                  text = "Last live update: ${FormatUtils.formatRelativeTime(lastBuildsUpdatedAt)}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              TextButton(
                onClick = onOpenSettings,
                modifier = Modifier.height(48.dp).testTag("watcher_open_settings_button"),
              ) {
                Text(if (config.githubToken.isBlank()) "Add Token" else "Token Set", maxLines = 1)
              }
            }

            if (config.trackedRepos.isNotEmpty()) {
              Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                config.trackedRepos.forEach { repo ->
                  val label = GitHubArtifactFetcher.extractRepoSlug(repo) ?: repo
                  InputChip(
                    selected = true,
                    onClick = { onRemoveTrackedRepo(repo) },
                    label = { Text(label, maxLines = 1) },
                    trailingIcon = {
                      Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Remove $label",
                        modifier = Modifier.size(16.dp),
                      )
                    },
                    modifier = Modifier.testTag("tracked_repo_chip_$label"),
                  )
                }
              }
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedTextField(
                value = newRepoInput,
                onValueChange = { newRepoInput = it },
                placeholder = { Text("Add repo (owner/repo)") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("watcher_add_repo_input"),
              )
              FilledTonalButton(
                onClick = {
                  if (newRepoInput.isNotBlank()) {
                    onAddTrackedRepo(newRepoInput)
                    newRepoInput = ""
                  }
                },
                modifier = Modifier.height(52.dp).testTag("watcher_add_repo_button"),
              ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Add")
              }
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Auto-Download Successful Builds",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Notify Build Successful, download to downloaded_zips, and open Review prompt",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = config.autoDownloadBuilds,
                onCheckedChange = onToggleAutoDownload,
                modifier = Modifier.testTag("watcher_auto_download_switch"),
              )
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
                  modifier = Modifier.weight(1f),
                )
                if (lastSyncError.contains("403") || lastSyncError.contains("token", ignoreCase = true)) {
                  TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.height(48.dp).testTag("watcher_error_add_token_button"),
                  ) {
                    Text("Set Token")
                  }
                }
              }
            }
          }
        }
      }

      // Live All-Repos Completed / Failed Builds Feed
      item {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          SectionHeader(
            title = "All Repos Builds (${allWorkflowRuns.size})",
            trailing = {
              Text(
                text = if (isSyncingArtifacts) "Updating…" else "Live",
                style = MaterialTheme.typography.labelSmall,
                color = if (isSyncingArtifacts) statusColors.active else statusColors.success,
              )
            },
          )
          Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            BuildRunFilter.entries.forEach { filter ->
              val count =
                when (filter) {
                  BuildRunFilter.ALL -> allWorkflowRuns.size
                  BuildRunFilter.COMPLETED -> succeededRunsCount
                  BuildRunFilter.FAILED -> failedRunsCount
                  BuildRunFilter.RUNNING -> allWorkflowRuns.count { it.isRunning }
                }
              FilterChip(
                selected = selectedBuildFilter == filter,
                onClick = { onSetBuildFilter(filter) },
                label = { Text("${filter.label} ($count)", maxLines = 1) },
                modifier = Modifier.testTag("build_filter_${filter.name.lowercase()}"),
              )
            }
          }
        }
      }

      if (filteredWorkflowRuns.isEmpty()) {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Column(
              modifier = Modifier.padding(16.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              Text(
                text =
                  if (allWorkflowRuns.isEmpty()) "No workflow runs fetched yet"
                  else "No builds match '${selectedBuildFilter.label}'",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  if (allWorkflowRuns.isEmpty())
                    "Add your GitHub repositories above (and a token in Settings for private repos) to stream live completed and failed builds."
                  else "Switch filter above to view all recent builds across your tracked repos.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      } else {
        items(filteredWorkflowRuns.take(25), key = { "run_${it.repoSlug}_${it.id}" }) { run ->
          WorkflowRunCard(run = run, onOpenUrl = openBrowser)
        }
      }

      // Download Progress Section
      item {
        SectionHeader(
          title = "Download Progress",
          trailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
              OutlinedButton(
                onClick = {
                  val outDir = java.io.File(context.getExternalFilesDir(null) ?: context.filesDir, "downloaded_zips")
                  if (!outDir.exists()) outDir.mkdirs()
                  val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outDir)
                  val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "resource/folder")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                  }
                  runCatching { context.startActivity(intent) }.onFailure {
                    val fallback = Intent(Intent.ACTION_VIEW).apply {
                      setDataAndType(androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outDir), "*/*")
                      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { context.startActivity(fallback) }.onFailure {
                      onMessage("Downloads folder: ${outDir.absolutePath}")
                    }
                  }
                },
                modifier = Modifier.height(40.dp).testTag("open_downloads_folder_button"),
              ) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Open APKs Folder")
              }

              if (downloadHistory.isNotEmpty() && activeDownloadsCount == 0) {
                TextButton(
                  onClick = onClearDownloadHistory,
                  modifier = Modifier.height(40.dp).testTag("clear_download_history_button"),
                ) {
                  Text("Clear")
                }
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
                  text = "Successful builds auto-download here or start when you approve a notification below.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      } else {
        items(downloadHistory, key = { it.id }) { dl ->
          DownloadProgressCard(
            state = dl,
            showManualInstallFallback = config.manualInstallOnFailure,
            onManualInstall = onManualInstallDownload,
          )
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
                  text = "New GitHub builds and paused local ZIPs appear here for approval.",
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
            onOpenUrl = openBrowser,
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
          ResolvedApprovalRow(
            item = item,
            onReview = { onReviewApproval(item) },
          )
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
        items(logs.take(10), key = { "log_${it.id}" }) { log ->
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
private fun WorkflowRunCard(
  run: GitHubWorkflowRun,
  onOpenUrl: (String) -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val (accent, badgeLabel, icon) =
    when {
      run.isSucceeded -> Triple(statusColors.success, "COMPLETED", Icons.Outlined.CheckCircle)
      run.isFailed ->
        Triple(
          statusColors.error,
          run.conclusion.ifBlank { "FAILED" }.uppercase(),
          Icons.Outlined.Cancel,
        )
      else -> Triple(statusColors.active, run.status.replace("_", " ").uppercase(), Icons.Outlined.HourglassTop)
    }

  Surface(
    onClick = { if (run.htmlUrl.startsWith("https://")) onOpenUrl(run.htmlUrl) },
    modifier = Modifier.fillMaxWidth().testTag("workflow_run_card_${run.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = badgeLabel,
        tint = accent,
        modifier = Modifier.size(22.dp),
      )
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text(
            text = run.repoSlug,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          VersionBadge(label = run.versionLabel, color = accent)
        }
        Text(
          text = run.displayTitle,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "${run.workflowName} · ${run.updatedAt.take(16).replace("T", " ")}",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Surface(
        shape = RoundedCornerShape(4.dp),
        color = accent.copy(alpha = 0.15f),
      ) {
        Text(
          text = badgeLabel,
          style = MaterialTheme.typography.labelSmall,
          color = accent,
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
      }
    }
  }
}

@Composable
private fun DownloadProgressCard(
  state: DownloadProgressState,
  showManualInstallFallback: Boolean,
  onManualInstall: (DownloadProgressState) -> Unit,
) {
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

      if (state.isComplete) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
        ) {
          Button(
            onClick = { onManualInstall(state) },
            modifier = Modifier.height(48.dp).testTag("install_download_button_${state.id}"),
          ) {
            Icon(Icons.Outlined.Android, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Install Staged App")
          }
        }
      }

      if (state.isFailed && showManualInstallFallback) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
        ) {
          OutlinedButton(
            onClick = { onManualInstall(state) },
            modifier = Modifier.height(48.dp).testTag("manual_install_download_button_${state.id}"),
          ) {
            Icon(Icons.Outlined.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Manual Install")
          }
        }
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
private fun ResolvedApprovalRow(
  item: PendingApproval,
  onReview: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val statusColor =
    when (item.status) {
      ApprovalStatus.APPROVED.name -> statusColors.success
      ApprovalStatus.DOWNLOAD_ONLY.name -> statusColors.active
      ApprovalStatus.FAILED.name -> statusColors.error
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
  val canReview = true

  Surface(
    onClick = onReview,
    enabled = canReview,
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
            if (item.status == ApprovalStatus.FAILED.name) append(" · Tap for manual install")
            else append(" · Tap for Termux / review prompt")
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
