package com.example.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Terminal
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors
import com.example.widget.InstallConfirmation
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetSyncEngine
import java.io.File

@Composable
fun BuildsTab(
  state: ZipUiState,
  onSyncNow: () -> Unit,
  onDownloadRepo: (String) -> Unit,
  onInstallAllReady: () -> Unit,
  onInstallApk: (File) -> Unit,
  onOpenInstallPermission: () -> Unit,
  onDismissInstallConfirmation: () -> Unit,
  onScanExportFolderNow: () -> Unit,
  onExtractAndBuildZip: (Uri) -> Unit,
  onInstallPickedApk: (Uri) -> Unit,
  onSyncDownloadsViaTermux: () -> Unit,
  onOpenTermux: () -> Unit,
  onOpenSettings: () -> Unit,
  onMessage: (String) -> Unit,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current

  val pickZipLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        onExtractAndBuildZip(uri)
      }
    }

  val pickApkLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        onInstallPickedApk(uri)
      }
    }

  val trackedSet =
    remember(state.widgetConfig.trackedRepos) {
      state.widgetConfig.trackedRepos.map { it.lowercase() }.toSet()
    }

  val repoItems =
    remember(state.widgetSnapshot.repos, state.widgetConfig.trackedRepos, trackedSet) {
      val bySlug = state.widgetSnapshot.repos.associateBy { it.repoSlug.lowercase() }
      state.widgetConfig.trackedRepos
        .filter { it.lowercase() in trackedSet }
        .map { slug -> bySlug[slug.lowercase()] ?: RepoWidgetItem(repoSlug = slug) }
    }

  val readyCount =
    remember(repoItems) {
      repoItems.count {
        !it.isEffectivelyInstalled &&
          ((it.stage == WidgetRepoStage.STAGED && it.stagedApkPath.isNotBlank()) ||
            (it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank()))
      }
    }

  LazyColumn(
    modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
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
            val isAutoWatching = state.isMonitorRunning || state.widgetConfig.autoWatchEnabled
            val hasRepos = state.widgetConfig.trackedRepos.isNotEmpty()
            Box(
              modifier =
                Modifier.size(8.dp)
                  .clip(CircleShape)
                  .background(
                    when {
                      state.widgetSnapshot.isSyncing -> statusColors.active
                      isAutoWatching || hasRepos -> statusColors.success
                      else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                  ),
            )
            Text(
              text =
                when {
                  isAutoWatching -> "REPOS.CONF · WATCHING"
                  hasRepos -> "REPOS.CONF · LIVE SYNC (${state.widgetConfig.trackedRepos.size})"
                  else -> "REPOS.CONF · 0 REPOS"
                },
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

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          OutlinedButton(
            onClick = {
              pickZipLauncher.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*"),
              )
            },
            enabled = !state.isExtractingPickedZip,
            modifier = Modifier.height(48.dp).testTag("builds_pick_zip_button"),
          ) {
            if (state.isExtractingPickedZip) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
              Icon(Icons.Outlined.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text("Build .zip", maxLines = 1)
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
    }

    // Fresh Install Confirmation Banner
    item {
      AnimatedVisibility(visible = state.lastInstallConfirmation != null) {
        state.lastInstallConfirmation?.let { confirmation ->
          InstallSuccessBanner(
            confirmation = confirmation,
            onOpenApp = {
              val launchIntent =
                context.packageManager.getLaunchIntentForPackage(confirmation.packageName)
              if (launchIntent != null) {
                runCatching { context.startActivity(launchIntent) }
                  .onFailure { onMessage("Could not open ${confirmation.packageName}") }
              } else {
                onMessage("${confirmation.packageName} has no launch screen")
              }
            },
            onDismiss = onDismissInstallConfirmation,
          )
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
                text = "Enable 'Install unknown apps' once to install builds directly.",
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

    // Compact Summary + Install All Strip
    if (repoItems.isNotEmpty()) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
              text = state.widgetSnapshot.summaryText,
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            val updated =
              when {
                state.widgetSnapshot.isSyncing -> "Syncing latest build status…"
                state.widgetSnapshot.updatedAt > 0L ->
                  "Updated ${FormatUtils.formatRelativeTime(state.widgetSnapshot.updatedAt)}"
                else -> "Tap Sync to fetch latest build status"
              }
            Text(
              text = updated,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          if (readyCount > 0) {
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
                Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text("Install All ($readyCount)", maxLines = 1)
            }
          }
        }
      }
    }

    // AI Studio Export Folder & Downloads Sync Quick Bar
    if (state.exportFolderConfig.treeUri.isNotBlank()) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth().testTag("builds_export_folder_card"),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Icon(
                imageVector = Icons.Outlined.FolderZip,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
              )
              Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  text = "AI Studio Export · ${state.exportFolderConfig.folderLabel}",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text =
                    state.lastExportScanStatus
                      ?: if (state.exportFolderConfig.autoInstallEnabled) {
                        "Auto-installing new .zip builds"
                      } else {
                        "Auto-install paused · tap Scan to check .zip files"
                      },
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedButton(
                onClick = onSyncDownloadsViaTermux,
                modifier = Modifier.weight(1f).height(48.dp).testTag("builds_sync_downloads_button"),
              ) {
                Text("Move DL .zips", maxLines = 1)
              }
              FilledTonalButton(
                onClick = onScanExportFolderNow,
                enabled = !state.isScanningExportFolder,
                modifier = Modifier.weight(1f).height(48.dp).testTag("builds_scan_export_folder_button"),
              ) {
                if (state.isScanningExportFolder) {
                  CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                  Text("Scan .zip", maxLines = 1)
                }
              }
            }
          }
        }
      }
    } else if (state.termuxConfig.isTermuxInstalled) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth().testTag("builds_sync_downloads_card"),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.FolderZip,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(
                text = "AI Studio Downloads Bridge",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = "Move Download/*.zip into Download/ai-studio via Termux",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            FilledTonalButton(
              onClick = onSyncDownloadsViaTermux,
              modifier = Modifier.height(48.dp).testTag("builds_sync_downloads_button"),
            ) {
              Text("Sync DL", maxLines = 1)
            }
          }
        }
      }
    }

    // Recent Termux Build Status Card (when at least one Termux build has been triggered)
    state.termuxRecentJobs.firstOrNull()?.let { latestJob ->
      item {
        Surface(
          modifier = Modifier.fillMaxWidth().testTag("builds_termux_job_card"),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Icon(
                imageVector = Icons.Outlined.Terminal,
                contentDescription = null,
                tint = statusColors.active,
                modifier = Modifier.size(20.dp),
              )
              Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  text = "Termux · ${latestJob.projectName} (${latestJob.variant})",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                val whenText =
                  if (latestJob.triggeredAtMs > 0L) FormatUtils.formatRelativeTime(latestJob.triggeredAtMs)
                  else ""
                Text(
                  text = listOf(latestJob.statusText, whenText).filter { it.isNotBlank() }.joinToString(" · "),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              FilledTonalButton(
                onClick = {
                  if (state.exportFolderConfig.treeUri.isNotBlank()) {
                    onScanExportFolderNow()
                  } else {
                    pickApkLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
                  }
                },
                modifier = Modifier.weight(1f).height(48.dp).testTag("builds_install_termux_apk_button"),
              ) {
                Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = if (state.exportFolderConfig.treeUri.isNotBlank()) "Scan & Install" else "Install Built APK",
                  maxLines = 1,
                )
              }
              OutlinedButton(
                onClick = onOpenTermux,
                modifier = Modifier.height(48.dp).testTag("builds_open_termux_button"),
              ) {
                Text("Termux", maxLines = 1)
              }
            }
          }
        }
      }
    }

    if (!state.widgetSnapshot.lastError.isNullOrBlank()) {
      item {
        Surface(
          shape = MaterialTheme.shapes.small,
          color = statusColors.errorContainer,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text = state.widgetSnapshot.lastError,
            style = MaterialTheme.typography.bodySmall,
            color = statusColors.error,
            modifier = Modifier.padding(12.dp),
          )
        }
      }
    }

    // Only repos from repos.conf with latest build/status
    if (repoItems.isEmpty()) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              text = "No repos in repos.conf yet",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = "Import your repos.conf or add repositories in Settings to see each repo's latest build status here.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(
              onClick = onOpenSettings,
              modifier = Modifier.height(48.dp).testTag("empty_open_settings_button"),
            ) {
              Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Open Settings")
            }
          }
        }
      }
    } else {
      items(repoItems, key = { it.repoSlug }) { item ->
        RepoBuildCard(
          item = item,
          onInstall = {
            if (item.stage == WidgetRepoStage.STAGED && item.stagedApkPath.isNotBlank()) {
              onInstallApk(File(item.stagedApkPath))
            } else {
              onDownloadRepo(item.repoSlug)
            }
          },
          onDownloadOrRetry = { onDownloadRepo(item.repoSlug) },
          onOpenLogs = {
            if (item.htmlUrl.isNotBlank()) {
              runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)))
              }.onFailure { onMessage("No browser available") }
            }
          },
        )
      }
    }
  }
}

@Composable
private fun InstallSuccessBanner(
  confirmation: InstallConfirmation,
  onOpenApp: () -> Unit,
  onDismiss: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val verb = if (confirmation.isUpdate) "Updated" else "Installed"
  val runPart = if (confirmation.runNumber > 0) " #${confirmation.runNumber}" else ""
  val verPart = if (confirmation.versionName.isNotBlank()) " (v${confirmation.versionName})" else ""

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("install_success_banner"),
    shape = MaterialTheme.shapes.large,
    color = statusColors.successContainer,
    border = BorderStroke(1.dp, statusColors.success.copy(alpha = 0.55f)),
  ) {
    Row(
      modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Icon(
        imageVector = Icons.Outlined.CheckCircle,
        contentDescription = "Install succeeded",
        tint = statusColors.success,
        modifier = Modifier.size(24.dp),
      )
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = "$verb successfully",
          style = MaterialTheme.typography.titleSmall,
          color = statusColors.success,
        )
        Text(
          text = "${confirmation.repoSlug}$runPart$verPart is now on this device.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        if (confirmation.installedAtMs > 0L) {
          Text(
            text = "Completed ${FormatUtils.formatInstallTimestamp(confirmation.installedAtMs)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("install_success_timestamp"),
          )
        }
      }
      TextButton(
        onClick = onOpenApp,
        modifier = Modifier.height(48.dp).testTag("install_success_open_button"),
      ) {
        Icon(Icons.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(4.dp))
        Text("Open", maxLines = 1)
      }
      IconButton(
        onClick = onDismiss,
        modifier = Modifier.testTag("install_success_dismiss_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Close,
          contentDescription = "Dismiss install confirmation",
          modifier = Modifier.size(18.dp),
        )
      }
    }
  }
}

@Composable
private fun RepoBuildCard(
  item: RepoWidgetItem,
  onInstall: () -> Unit,
  onDownloadOrRetry: () -> Unit,
  onOpenLogs: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val isEffectivelyInstalled = item.isEffectivelyInstalled
  val isStagedApk = !isEffectivelyInstalled && item.stage == WidgetRepoStage.STAGED && item.stagedApkPath.isNotBlank()
  val isReadyDownload = !isEffectivelyInstalled && item.stage == WidgetRepoStage.READY && item.downloadUrl.isNotBlank()
  val isFailedDownload = isReadyDownload && item.badgeText.equals("RETRY", ignoreCase = true)

  val accent =
    when {
      isFailedDownload -> statusColors.error
      isEffectivelyInstalled -> statusColors.success
      isStagedApk || isReadyDownload -> statusColors.warning
      item.stage == WidgetRepoStage.BUILDING || item.stage == WidgetRepoStage.DOWNLOADING -> statusColors.active
      item.stage == WidgetRepoStage.QUEUED -> statusColors.warning
      item.stage == WidgetRepoStage.FAILED -> statusColors.error
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

  val badgeBg =
    when {
      isFailedDownload -> statusColors.errorContainer
      isEffectivelyInstalled -> statusColors.successContainer
      isStagedApk || isReadyDownload -> statusColors.warningContainer
      item.stage == WidgetRepoStage.FAILED -> statusColors.errorContainer
      else -> MaterialTheme.colorScheme.surfaceVariant
    }

  val showProgress =
    item.stage == WidgetRepoStage.BUILDING ||
      item.stage == WidgetRepoStage.QUEUED ||
      item.stage == WidgetRepoStage.DOWNLOADING

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("repo_card_${item.repoSlug}"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border =
      BorderStroke(
        width = 1.dp,
        color =
          if (isStagedApk || isFailedDownload) accent.copy(alpha = 0.4f)
          else MaterialTheme.colorScheme.outlineVariant,
      ),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = item.repoSlug,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          val meta =
            buildList {
              if (item.runNumber > 0) add("#${item.runNumber}")
              if (item.branch.isNotBlank()) add(item.branch)
              if (item.workflowTitle.isNotBlank()) add(item.workflowTitle)
            }.joinToString(" · ")
          if (meta.isNotBlank()) {
            Text(
              text = meta,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        Surface(shape = MaterialTheme.shapes.small, color = badgeBg) {
          val displayBadge =
            when {
              isEffectivelyInstalled -> "INSTALLED"
              item.isInstalledOnDevice && item.badgeText.equals("NEW", ignoreCase = true) -> "UPDATE"
              else -> item.badgeText
            }
          Text(
            text = displayBadge,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
          )
        }
      }

      val comparison = remember(item) { WidgetSyncEngine.formatRunComparison(item) }
      if (comparison != null) {
        val cmpColor =
          when {
            comparison.isUpToDate -> statusColors.success
            item.stage == WidgetRepoStage.FAILED -> statusColors.error
            showProgress -> statusColors.active
            else -> statusColors.warning
          }
        val cmpBg =
          when {
            comparison.isUpToDate -> statusColors.successContainer
            item.stage == WidgetRepoStage.FAILED -> statusColors.errorContainer
            showProgress -> MaterialTheme.colorScheme.surfaceVariant
            else -> statusColors.warningContainer
          }
        Surface(
          modifier = Modifier.fillMaxWidth().testTag("run_compare_${item.repoSlug}"),
          shape = MaterialTheme.shapes.small,
          color = cmpBg,
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = comparison.label,
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Text(
              text = comparison.deltaText,
              style = MaterialTheme.typography.labelSmall,
              color = cmpColor,
              maxLines = 1,
            )
          }
        }
      }

      if (showProgress) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          if (item.stage == WidgetRepoStage.BUILDING || item.stage == WidgetRepoStage.QUEUED) {
            Text(
              text = "Building",
              style = MaterialTheme.typography.labelSmall,
              color = accent,
              maxLines = 1,
              modifier = Modifier.testTag("building_label_${item.repoSlug}"),
            )
          }
          LinearProgressIndicator(
            progress = { (item.progressPercent / 100f).coerceIn(0f, 1f) },
            color = accent,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.weight(1f).height(6.dp).clip(CircleShape),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          if (isEffectivelyInstalled) {
            Icon(
              imageVector = Icons.Outlined.CheckCircle,
              contentDescription = null,
              tint = statusColors.success,
              modifier = Modifier.size(16.dp),
            )
          }
          val footerText =
            if (isEffectivelyInstalled) {
              WidgetSyncEngine.formatInstalledDetail(item.runNumber, item.installedAtMs)
            } else {
              item.detailText.ifBlank { "Tap Sync to check latest build" }
            }
          Text(
            text = footerText,
            style = MaterialTheme.typography.bodySmall,
            color = if (isFailedDownload || item.stage == WidgetRepoStage.FAILED) statusColors.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier =
              if (isEffectivelyInstalled && item.installedAtMs > 0L) {
                Modifier.testTag("installed_timestamp_${item.repoSlug}")
              } else {
                Modifier
              },
          )
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          if (item.htmlUrl.isNotBlank()) {
            IconButton(
              onClick = onOpenLogs,
              modifier = Modifier.testTag("logs_repo_${item.repoSlug}"),
            ) {
              Icon(
                imageVector = Icons.Outlined.OpenInBrowser,
                contentDescription = "Open build logs for ${item.repoSlug}",
                modifier = Modifier.size(20.dp),
              )
            }
          }

          when {
            isStagedApk -> {
              Button(
                onClick = onInstall,
                modifier = Modifier.height(48.dp).testTag("install_repo_${item.repoSlug}"),
              ) {
                Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (item.isInstalledOnDevice) "Update" else "Install", maxLines = 1)
              }
            }

            isReadyDownload -> {
              FilledTonalButton(
                onClick = onDownloadOrRetry,
                modifier = Modifier.height(48.dp).testTag("download_repo_${item.repoSlug}"),
              ) {
                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (isFailedDownload) "Retry" else "Download", maxLines = 1)
              }
            }
          }
        }
      }
    }
  }
}
