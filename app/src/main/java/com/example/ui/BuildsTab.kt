package com.example.ui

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors
import com.example.widget.DiscoveredRepo
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetRepoStage
import java.io.File

private val POLL_OPTIONS = listOf(15 to "15s", 30 to "30s", 60 to "1m", 300 to "5m")

@Composable
fun BuildsTab(
  state: ZipUiState,
  onSyncNow: () -> Unit,
  onToggleMonitor: () -> Unit,
  onSetAutoDownload: (Boolean) -> Unit,
  onSetAutoInstall: (Boolean) -> Unit,
  onSetPollInterval: (Int) -> Unit,
  onAddRepo: (String) -> Unit,
  onRemoveRepo: (String) -> Unit,
  onDownloadRepo: (String) -> Unit,
  onInstallAllReady: () -> Unit,
  onInstallApk: (File) -> Unit,
  onOpenInstallPermission: () -> Unit,
  onRefreshLatestRepos: () -> Unit,
  onMessage: (String) -> Unit,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  var repoInput by remember { mutableStateOf("") }

  // Ready to Install contains only builds that are NOT yet installed on the device.
  // Once installed, stage becomes INSTALLED and the item is removed from this section.
  val readyToInstallItems =
    remember(state.widgetSnapshot.repos) {
      state.widgetSnapshot.repos.filter {
        (it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank()) ||
          (it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank())
      }
    }

  LazyColumn(
    modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    // Header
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
                Modifier.size(8.dp)
                  .clip(CircleShape)
                  .background(
                    when {
                      state.widgetSnapshot.isSyncing -> statusColors.active
                      state.isMonitorRunning -> statusColors.success
                      else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                  ),
            )
            Text(
              text = if (state.isMonitorRunning) "AUTO-MONITOR LIVE" else "GITHUB ASSISTANT",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
            )
          }
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = "Builds",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
          )
        }

        FilledTonalButton(
          onClick = onSyncNow,
          enabled = !state.widgetSnapshot.isSyncing,
          modifier = Modifier.height(48.dp).testTag("sync_builds_button"),
        ) {
          if (state.widgetSnapshot.isSyncing) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          } else {
            Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
          }
          Spacer(modifier = Modifier.width(6.dp))
          Text("Sync", maxLines = 1)
        }
      }
    }

    // Unknown Sources Permission Banner (only when not granted yet)
    if (!state.canInstallPackages) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          color = statusColors.warningContainer,
          border = BorderStroke(1.dp, statusColors.warning.copy(alpha = 0.45f)),
        ) {
          Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Security,
              contentDescription = null,
              tint = statusColors.warning,
              modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Allow Package Installs",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Enable 'Install unknown apps' once so ready builds install with one tap.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            FilledTonalButton(
              onClick = onOpenInstallPermission,
              modifier = Modifier.height(48.dp).testTag("allow_installs_banner_button"),
            ) {
              Text("Allow", maxLines = 1)
            }
          }
        }
      }
    }

    // Automation Control Card
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 2.dp,
      ) {
        Box(
          modifier =
            Modifier.fillMaxWidth()
              .background(
                Brush.linearGradient(
                  listOf(
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                    MaterialTheme.colorScheme.surface,
                  ),
                ),
              )
              .padding(16.dp),
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Text(
                  text = state.widgetSnapshot.summaryText,
                  style = MaterialTheme.typography.titleMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                val updated =
                  if (state.widgetSnapshot.updatedAt > 0L) {
                    "Last synced ${FormatUtils.formatRelativeTime(state.widgetSnapshot.updatedAt)}"
                  } else {
                    "Add repos below to track GitHub Actions"
                  }
                Text(
                  text = updated,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }

              if (state.isMonitorRunning) {
                OutlinedButton(
                  onClick = onToggleMonitor,
                  colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
                  modifier = Modifier.height(48.dp).testTag("toggle_monitor_button"),
                ) {
                  Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Stop", maxLines = 1)
                }
              } else {
                Button(
                  onClick = onToggleMonitor,
                  modifier = Modifier.height(48.dp).testTag("toggle_monitor_button"),
                ) {
                  Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Auto-Watch", maxLines = 1)
                }
              }
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Auto-download passing builds",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Automatically fetch & prepare APK artifacts",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = state.widgetConfig.autoDownloadEnabled,
                onCheckedChange = onSetAutoDownload,
                modifier = Modifier.testTag("auto_download_toggle"),
              )
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Auto-launch Package Installer",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Prompt install immediately when an APK finishes preparing",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = state.widgetConfig.autoInstallEnabled,
                onCheckedChange = onSetAutoInstall,
                modifier = Modifier.testTag("auto_install_toggle"),
              )
            }

            Row(
              modifier = Modifier.horizontalScroll(rememberScrollState()),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "CHECK:",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              POLL_OPTIONS.forEach { (sec, label) ->
                FilterChip(
                  selected = state.widgetConfig.pollIntervalSeconds == sec,
                  onClick = { onSetPollInterval(sec) },
                  label = { Text(label) },
                  modifier = Modifier.testTag("poll_chip_$sec"),
                )
              }
            }
          }
        }
      }
    }

    // Ready to Install Section (removed automatically once installed)
    if (readyToInstallItems.isNotEmpty()) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = "READY TO INSTALL (${readyToInstallItems.size})",
            style = MaterialTheme.typography.labelSmall,
            color = statusColors.success,
          )
          Button(
            onClick = onInstallAllReady,
            enabled = !state.isInstallingAll,
            modifier = Modifier.height(48.dp).testTag("install_all_ready_button"),
          ) {
            if (state.isInstallingAll) {
              CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
            } else {
              Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text("Install All (${readyToInstallItems.size})", maxLines = 1)
          }
        }
      }
      items(readyToInstallItems, key = { "ready_${it.repoSlug}" }) { item ->
        ReadyToInstallCard(
          item = item,
          onInstall = {
            if (item.stage == WidgetRepoStage.STAGED && item.stagedApkPath.isNotBlank()) {
              onInstallApk(File(item.stagedApkPath))
            } else {
              onDownloadRepo(item.repoSlug)
            }
          },
        )
      }
    }

    // Live Repos Section + Add Repo Box
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(
            text = "LIVE REPOS (${state.widgetConfig.trackedRepos.size})",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = repoInput,
              onValueChange = { repoInput = it },
              label = { Text("owner/repo or GitHub URL") },
              singleLine = true,
              modifier = Modifier.weight(1f).testTag("add_repo_input"),
            )
            FilledTonalButton(
              onClick = {
                val trimmed = repoInput.trim()
                if (trimmed.isNotEmpty()) {
                  onAddRepo(trimmed)
                  repoInput = ""
                }
              },
              modifier = Modifier.height(52.dp).testTag("add_repo_button"),
            ) {
              Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(4.dp))
              Text("Add")
            }
          }

          if (!state.widgetSnapshot.lastError.isNullOrBlank()) {
            Surface(
              shape = MaterialTheme.shapes.small,
              color = statusColors.errorContainer,
              modifier = Modifier.fillMaxWidth(),
            ) {
              Text(
                text = state.widgetSnapshot.lastError,
                style = MaterialTheme.typography.bodySmall,
                color = statusColors.error,
                modifier = Modifier.padding(10.dp),
              )
            }
          }
        }
      }
    }

    if (state.widgetSnapshot.repos.isEmpty()) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.medium,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Text(
            text = "Add any GitHub repository above (e.g. owner/app). Archive Watcher tracks live Actions progress and lets you install passing APK builds directly.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(18.dp),
          )
        }
      }
    } else {
      items(state.widgetSnapshot.repos, key = { it.repoSlug }) { item ->
        LiveRepoCard(
          item = item,
          onOpenLogs = {
            if (item.htmlUrl.isNotBlank()) {
              runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)))
              }.onFailure { onMessage("No browser available") }
            }
          },
          onRemove = { onRemoveRepo(item.repoSlug) },
        )
      }
    }

    // Latest on GitHub Section
    item {
      Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text =
            if (state.latestGitHubRepos.isNotEmpty()) {
              "LATEST ON GITHUB (${state.latestGitHubRepos.size})"
            } else {
              "LATEST ON GITHUB"
            },
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.primary,
        )
        IconButton(
          onClick = onRefreshLatestRepos,
          enabled = !state.isLoadingGitHubRepos && state.widgetConfig.githubToken.isNotBlank(),
          modifier = Modifier.testTag("refresh_latest_github_button"),
        ) {
          if (state.isLoadingGitHubRepos) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          } else {
            Icon(
              imageVector = Icons.Outlined.Sync,
              contentDescription = "Refresh latest GitHub repositories",
              modifier = Modifier.size(20.dp),
            )
          }
        }
      }
    }

    if (state.widgetConfig.githubToken.isBlank()) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.medium,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Text(
            text = "Save a GitHub token in Settings to list your latest repositories here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
          )
        }
      }
    } else {
      if (state.isLoadingGitHubRepos) {
        item {
          LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
          )
        }
      }

      if (!state.gitHubReposError.isNullOrBlank()) {
        item {
          Surface(
            shape = MaterialTheme.shapes.small,
            color = statusColors.errorContainer,
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(
              text = state.gitHubReposError,
              style = MaterialTheme.typography.bodySmall,
              color = statusColors.error,
              modifier = Modifier.padding(12.dp),
            )
          }
        }
      }

      if (state.latestGitHubRepos.isEmpty() && !state.isLoadingGitHubRepos && state.gitHubReposError.isNullOrBlank()) {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Text(
              text = "No recently pushed repositories found for this token.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(16.dp),
            )
          }
        }
      } else {
        items(state.latestGitHubRepos, key = { "gh_${it.repoSlug}" }) { repo ->
          val isTracked =
            state.widgetConfig.trackedRepos.any { it.equals(repo.repoSlug, ignoreCase = true) }
          LatestGitHubRepoCard(
            repo = repo,
            isTracked = isTracked,
            onTrack = { onAddRepo(repo.repoSlug) },
          )
        }
      }
    }
  }
}

@Composable
private fun LatestGitHubRepoCard(
  repo: DiscoveredRepo,
  isTracked: Boolean,
  onTrack: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  Surface(
    modifier = Modifier.fillMaxWidth().testTag("github_repo_card_${repo.repoSlug}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = repo.repoSlug,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          if (repo.defaultBranch.isNotBlank()) {
            Text(
              text = repo.defaultBranch,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          if (repo.isPrivate) {
            Surface(
              shape = MaterialTheme.shapes.small,
              color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
              Text(
                text = "Private",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
              )
            }
          }
        }
      }
      if (isTracked) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.padding(horizontal = 8.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.CheckCircle,
            contentDescription = "Already tracked",
            tint = statusColors.success,
            modifier = Modifier.size(16.dp),
          )
          Text(
            text = "Added",
            style = MaterialTheme.typography.labelMedium,
            color = statusColors.success,
          )
        }
      } else {
        FilledTonalButton(
          onClick = onTrack,
          modifier = Modifier.height(48.dp).testTag("track_repo_${repo.repoSlug}"),
        ) {
          Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text("Track", maxLines = 1)
        }
      }
    }
  }
}

@Composable
private fun ReadyToInstallCard(
  item: RepoWidgetItem,
  onInstall: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  Surface(
    modifier = Modifier.fillMaxWidth().testTag("ready_card_${item.repoSlug}"),
    shape = MaterialTheme.shapes.large,
    color = statusColors.successContainer,
    border = BorderStroke(1.dp, statusColors.success.copy(alpha = 0.45f)),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Surface(
            shape = MaterialTheme.shapes.small,
            color = statusColors.warningContainer,
          ) {
            Text(
              text = "NEW",
              style = MaterialTheme.typography.labelSmall,
              color = statusColors.warning,
              modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
          }
          Text(
            text = item.repoSlug,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        val subtitle =
          buildList {
            if (item.runNumber > 0) add("#${item.runNumber}")
            if (item.branch.isNotBlank()) add(item.branch)
            add("Not installed on device")
          }.joinToString(" · ")
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Button(
        onClick = onInstall,
        modifier = Modifier.height(48.dp).testTag("ready_install_${item.repoSlug}"),
      ) {
        Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text("Install", maxLines = 1)
      }
    }
  }
}

@Composable
private fun LiveRepoCard(
  item: RepoWidgetItem,
  onOpenLogs: () -> Unit,
  onRemove: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val accent =
    when (item.stage) {
      WidgetRepoStage.STAGED, WidgetRepoStage.READY, WidgetRepoStage.INSTALLED -> statusColors.success
      WidgetRepoStage.BUILDING, WidgetRepoStage.DOWNLOADING -> statusColors.active
      WidgetRepoStage.QUEUED -> statusColors.warning
      WidgetRepoStage.FAILED -> statusColors.error
      WidgetRepoStage.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

  val deviceStatusLabel =
    when (item.stage) {
      WidgetRepoStage.INSTALLED -> "Latest GitHub artifact is installed on device"
      WidgetRepoStage.STAGED -> "Not installed on device · Ready to install above"
      WidgetRepoStage.READY ->
        if (item.downloadUrl.isNotBlank()) "Not installed on device · Ready to install above"
        else "No APK artifact found for latest build"
      WidgetRepoStage.BUILDING, WidgetRepoStage.QUEUED -> "Building latest GitHub artifact…"
      WidgetRepoStage.DOWNLOADING -> "Downloading & preparing APK to install…"
      WidgetRepoStage.FAILED -> "Latest GitHub build failed"
      WidgetRepoStage.IDLE -> "Tap Sync to check latest GitHub artifact"
    }

  val deviceStatusBg =
    when (item.stage) {
      WidgetRepoStage.INSTALLED -> statusColors.successContainer
      WidgetRepoStage.STAGED, WidgetRepoStage.READY ->
        if (item.downloadUrl.isNotBlank() || item.stagedApkPath.isNotBlank()) statusColors.warningContainer
        else MaterialTheme.colorScheme.surfaceVariant
      WidgetRepoStage.FAILED -> statusColors.errorContainer
      else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
    }

  val deviceStatusColor =
    when (item.stage) {
      WidgetRepoStage.INSTALLED -> statusColors.success
      WidgetRepoStage.STAGED, WidgetRepoStage.READY ->
        if (item.downloadUrl.isNotBlank() || item.stagedApkPath.isNotBlank()) statusColors.warning
        else MaterialTheme.colorScheme.onSurfaceVariant
      WidgetRepoStage.FAILED -> statusColors.error
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("repo_card_${item.repoSlug}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = item.repoSlug,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (item.workflowTitle.isNotBlank()) {
            Text(
              text = item.workflowTitle,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        Surface(
          shape = MaterialTheme.shapes.small,
          color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
          Text(
            text = item.badgeText,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
          )
        }
        IconButton(
          onClick = onRemove,
          modifier = Modifier.testTag("remove_repo_${item.repoSlug}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = "Remove ${item.repoSlug}",
            modifier = Modifier.size(18.dp),
          )
        }
      }

      LinearProgressIndicator(
        progress = { (item.progressPercent / 100f).coerceIn(0f, 1f) },
        color = accent,
        trackColor = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
      )

      Surface(
        shape = MaterialTheme.shapes.small,
        color = deviceStatusBg,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          if (item.stage == WidgetRepoStage.INSTALLED) {
            Icon(
              imageVector = Icons.Outlined.CheckCircle,
              contentDescription = null,
              tint = deviceStatusColor,
              modifier = Modifier.size(15.dp),
            )
          }
          Text(
            text = deviceStatusLabel,
            style = MaterialTheme.typography.labelSmall,
            color = deviceStatusColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = item.detailText,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        if (item.htmlUrl.isNotBlank()) {
          TextButton(
            onClick = onOpenLogs,
            modifier = Modifier.height(48.dp).testTag("logs_repo_${item.repoSlug}"),
          ) {
            Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text("Logs", maxLines = 1)
          }
        }
      }
    }
  }
}
