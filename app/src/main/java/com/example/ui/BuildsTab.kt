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
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors
import com.example.widget.BuildActivityEntry
import com.example.widget.BuildActivityType
import com.example.widget.InstallConfirmation
import com.example.widget.InstallSource
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetNotificationHelper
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
  onDismissBuildStarted: () -> Unit,
  onClearBuildActivities: () -> Unit,
  onOpenInstalledVia: (RepoWidgetItem) -> Unit,
  onOpenInstalledViaConfirmation: (InstallConfirmation) -> Unit,
  onExtractAndBuildZip: (Uri) -> Unit,
  onInstallPickedApk: (Uri) -> Unit,
  onTermuxPermissionResult: (Boolean) -> Unit,
  onOpenTermux: () -> Unit,
  onOpenDownloadsAccess: () -> Unit,
  onOpenSettings: () -> Unit,
  onMessage: (String) -> Unit,
  onCancelBuildOrDownload: (String) -> Unit = {},
  onCancelTermuxBuild: () -> Unit = {},
  onDeleteTermuxJob: (String) -> Unit = {},
  onCancelInstallAll: () -> Unit = {},
  onDeleteArtificialZipInstalls: () -> Unit = {},
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current

  val termuxPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      onTermuxPermissionResult(granted)
    }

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

  val headerBadgeSummary =
    remember(repoItems, state.termuxRecentJobs, state.queuedTermuxBuildCount) {
      WidgetNotificationHelper.computeBadgeSummary(
        repos = repoItems,
        termuxRecentJobs = state.termuxRecentJobs,
        queuedTermuxBuildCount = state.queuedTermuxBuildCount,
      )
    }

  val activeDownloadingRepos =
    remember(repoItems) {
      repoItems.filter { it.stage == WidgetRepoStage.DOWNLOADING }
    }
  val activeBuildingRepos =
    remember(repoItems) {
      repoItems.filter { it.stage == WidgetRepoStage.BUILDING || it.stage == WidgetRepoStage.QUEUED }
    }
  val latestTermuxJob = state.termuxRecentJobs.firstOrNull()
  val termuxBuiltApkFile =
    remember(latestTermuxJob?.builtApkPath) {
      latestTermuxJob?.builtApkPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.isFile }
    }
  val isTermuxFailed =
    latestTermuxJob?.let {
      it.statusText.startsWith("Failed", ignoreCase = true) ||
        it.statusText.startsWith("Cancelled", ignoreCase = true) ||
        it.statusText.startsWith("Error", ignoreCase = true)
    } == true
  val isTermuxReady =
    latestTermuxJob?.let {
      it.statusText.contains("APK ready", ignoreCase = true) ||
        it.statusText.startsWith("Built", ignoreCase = true) ||
        it.statusText.startsWith("Installed", ignoreCase = true)
    } == true
  val isTermuxTerminal =
    latestTermuxJob?.let {
      isTermuxFailed ||
        isTermuxReady ||
        it.statusText.startsWith("Finished", ignoreCase = true) ||
        it.statusText.startsWith("Cleaned", ignoreCase = true)
    } == true
  val isTermuxRunning =
    latestTermuxJob != null &&
      !isTermuxTerminal &&
      termuxBuiltApkFile == null

  val hasActiveWork =
    state.widgetSnapshot.isSyncing ||
      activeDownloadingRepos.isNotEmpty() ||
      activeBuildingRepos.isNotEmpty() ||
      isTermuxRunning ||
      state.activeBuildStartedBanner != null ||
      state.isInstallingAll

  val showDownloadsBanner =
    state.exportFolderConfig.autoPipelineEnabled &&
      (state.exportFolderConfig.isPipelineReady ||
        (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && !state.exportFolderConfig.hasDownloadsAccess))

  val topAccentColor =
    when {
      !state.widgetSnapshot.lastError.isNullOrBlank() || isTermuxFailed -> statusColors.error
      hasActiveWork -> statusColors.active
      readyCount > 0 || !state.canInstallPackages -> statusColors.warning
      headerBadgeSummary.totalCount == 0 && repoItems.isNotEmpty() -> statusColors.success
      else -> MaterialTheme.colorScheme.primary
    }

  LazyColumn(
    modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // Unified Top Progress Hub Backdrop (Header + Active Progress + Contextual Banners + Export Controls)
    item {
      val backdropTopTint =
        when {
          hasActiveWork -> statusColors.activeContainer.copy(alpha = 0.72f)
          readyCount > 0 -> statusColors.warningContainer.copy(alpha = 0.42f)
          else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f)
        }
      val backdropBottomTint = MaterialTheme.colorScheme.surfaceContainerLow
      val hubBorderColor =
        when {
          hasActiveWork -> statusColors.active.copy(alpha = 0.42f)
          readyCount > 0 -> statusColors.warning.copy(alpha = 0.35f)
          else -> MaterialTheme.colorScheme.outlineVariant
        }

      Surface(
        modifier = Modifier.fillMaxWidth().testTag("builds_top_progress_backdrop"),
        shape = MaterialTheme.shapes.extraLarge,
        color = Color.Transparent,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, hubBorderColor),
      ) {
        Box(
          modifier =
            Modifier.fillMaxWidth()
              .background(
                Brush.verticalGradient(
                  colors = listOf(backdropTopTint, backdropBottomTint),
                ),
              )
              .drawBehind {
                drawCircle(
                  brush =
                    Brush.radialGradient(
                      colors = listOf(
                        topAccentColor.copy(alpha = if (hasActiveWork) 0.22f else 0.12f),
                        Color.Transparent,
                      ),
                      center = Offset(size.width * 0.88f, size.height * 0.08f),
                      radius = size.maxDimension * 0.72f,
                    ),
                )
              },
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            // Header row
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
                            hasActiveWork -> statusColors.active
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
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Text(
                    text = "Builds",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground,
                  )
                  if (headerBadgeSummary.totalCount > 0) {
                    val badgeLabel =
                      if (headerBadgeSummary.totalCount > 99) "99+" else "${headerBadgeSummary.totalCount}"
                    val badgeDesc =
                      buildList {
                        if (headerBadgeSummary.newBuildsCount > 0) add("${headerBadgeSummary.newBuildsCount} new builds")
                        if (headerBadgeSummary.downloadsCount > 0) add("${headerBadgeSummary.downloadsCount} downloads")
                        if (headerBadgeSummary.installsCount > 0) add("${headerBadgeSummary.installsCount} installs")
                      }.joinToString(", ")
                    Badge(
                      containerColor =
                        if (headerBadgeSummary.readyCount > 0) MaterialTheme.colorScheme.error
                        else statusColors.active,
                      contentColor =
                        if (headerBadgeSummary.readyCount > 0) MaterialTheme.colorScheme.onError
                        else MaterialTheme.colorScheme.onPrimary,
                      modifier =
                        Modifier.testTag("builds_header_notification_dot")
                          .semantics { contentDescription = badgeDesc },
                    ) {
                      Text(badgeLabel)
                    }
                  }
                }
              }

              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                if (state.exportFolderConfig.autoPipelineEnabled) {
                  OutlinedButton(
                    onClick = {
                      pickZipLauncher.launch(arrayOf("*/*"))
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

            // Live Build Started Banner
            AnimatedVisibility(visible = state.activeBuildStartedBanner != null) {
              state.activeBuildStartedBanner?.let { started ->
                BuildStartedBanner(
                  entry = started,
                  onOpenAction = {
                    when {
                      started.htmlUrl.isNotBlank() -> {
                        runCatching {
                          context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(started.htmlUrl)))
                        }.onFailure { onMessage("No browser available") }
                      }
                      started.source == InstallSource.EXPORTS -> onOpenTermux()
                    }
                  },
                  onDismiss = onDismissBuildStarted,
                )
              }
            }

            // Fresh Install Confirmation Banner
            AnimatedVisibility(visible = state.lastInstallConfirmation != null) {
              state.lastInstallConfirmation?.let { confirmation ->
                InstallSuccessBanner(
                  confirmation = confirmation,
                  onOpenDetails = { onOpenInstalledViaConfirmation(confirmation) },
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

            // Unknown Sources Permission Banner (only when not granted yet)
            if (!state.canInstallPackages) {
              Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = statusColors.warningContainer.copy(alpha = 0.9f),
                border = BorderStroke(1.dp, statusColors.warning.copy(alpha = 0.45f)),
              ) {
                Row(
                  modifier = Modifier.padding(12.dp),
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

            // Inset Active Progress & Summary Panel
            if (repoItems.isNotEmpty() || headerBadgeSummary.totalCount > 0 || state.widgetSnapshot.isSyncing) {
              val pendingSummaryParts =
                buildList {
                  if (headerBadgeSummary.installsCount > 0) add("${headerBadgeSummary.installsCount} to install")
                  if (headerBadgeSummary.downloadsCount > 0) add("${headerBadgeSummary.downloadsCount} to download")
                  if (headerBadgeSummary.newBuildsCount > 0) add("${headerBadgeSummary.newBuildsCount} building")
                  if (state.widgetSnapshot.failedCount > 0) add("${state.widgetSnapshot.failedCount} failed")
                }
              val displaySummary =
                when {
                  state.widgetSnapshot.isSyncing -> state.widgetSnapshot.summaryText.ifBlank { "Syncing builds…" }
                  pendingSummaryParts.isNotEmpty() -> pendingSummaryParts.joinToString(" · ")
                  else -> state.widgetSnapshot.summaryText.ifBlank { "All tracked apps up to date" }
                }

              Surface(
                modifier = Modifier.fillMaxWidth().testTag("builds_active_progress_panel"),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                border =
                  BorderStroke(
                    width = 1.dp,
                    color =
                      if (hasActiveWork) statusColors.active.copy(alpha = 0.35f)
                      else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f),
                  ),
              ) {
                Column(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                  verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                  ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                      Text(
                        text = displaySummary,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (hasActiveWork) statusColors.active else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                      val updated =
                        when {
                          state.widgetSnapshot.isSyncing -> "Syncing latest build status…"
                          state.widgetSnapshot.updatedAt > 0L ->
                            "Synced ${FormatUtils.formatInstallTimestamp(state.widgetSnapshot.updatedAt)} (${FormatUtils.formatRelativeTime(state.widgetSnapshot.updatedAt)})"
                          else -> "Tap Sync to fetch latest build status"
                        }
                      Text(
                        text = updated,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                    }

                    if (readyCount > 0 || state.isInstallingAll) {
                      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                          val buttonText =
                            if (state.isInstallingAll) {
                              if (state.installAllRemainingCount > 0) "Installing (${state.installAllRemainingCount})…"
                              else "Installing…"
                            } else {
                              "Install All ($readyCount)"
                            }
                          Text(buttonText, maxLines = 1)
                        }

                        if (state.isInstallingAll) {
                          OutlinedButton(
                            onClick = onCancelInstallAll,
                            modifier = Modifier.height(48.dp).testTag("cancel_install_all_button"),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
                          ) {
                            Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Cancel", maxLines = 1)
                          }
                        }
                      }
                    }
                  }

                  // Live active task detail + progress indicator directly in the backdrop panel
                  val primaryDownload = activeDownloadingRepos.firstOrNull()
                  val primaryBuild = activeBuildingRepos.firstOrNull()
                  when {
                    primaryDownload != null -> {
                      val pct = primaryDownload.progressPercent.coerceIn(0, 100)
                      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.SpaceBetween,
                          verticalAlignment = Alignment.CenterVertically,
                        ) {
                          Text(
                            text = "Downloading ${primaryDownload.repoSlug}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                          )
                          Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                          ) {
                            Text(
                              text = "$pct%",
                              style = MaterialTheme.typography.labelSmall,
                              color = statusColors.active,
                            )
                            IconButton(
                              onClick = { onCancelBuildOrDownload(primaryDownload.repoSlug) },
                              modifier = Modifier.testTag("cancel_top_download_button"),
                            ) {
                              Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Cancel download",
                                tint = statusColors.error,
                                modifier = Modifier.size(18.dp),
                              )
                            }
                          }
                        }
                        LinearProgressIndicator(
                          progress = { pct / 100f },
                          color = statusColors.active,
                          trackColor = MaterialTheme.colorScheme.surfaceVariant,
                          modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                        )
                      }
                    }
                    state.widgetSnapshot.isSyncing -> {
                      LinearProgressIndicator(
                        color = statusColors.active,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                      )
                    }
                    primaryBuild != null -> {
                      val pct = primaryBuild.progressPercent.coerceIn(0, 100)
                      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.SpaceBetween,
                          verticalAlignment = Alignment.CenterVertically,
                        ) {
                          Text(
                            text =
                              if (primaryBuild.stage == WidgetRepoStage.QUEUED) "Queued · ${primaryBuild.repoSlug}"
                              else "Building · ${primaryBuild.repoSlug}" +
                                (if (primaryBuild.runNumber > 0) " #${primaryBuild.runNumber}" else ""),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                          )
                          IconButton(
                            onClick = { onCancelBuildOrDownload(primaryBuild.repoSlug) },
                            modifier = Modifier.testTag("cancel_top_build_button"),
                          ) {
                            Icon(
                              imageVector = Icons.Outlined.Close,
                              contentDescription = "Cancel build",
                              tint = statusColors.error,
                              modifier = Modifier.size(18.dp),
                            )
                          }
                        }
                        if (pct > 0) {
                          LinearProgressIndicator(
                            progress = { pct / 100f },
                            color = statusColors.active,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                          )
                        } else {
                          LinearProgressIndicator(
                            color = statusColors.active,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                          )
                        }
                      }
                    }
                  }
                }
              }
            }

            // Automated Export & /Download Pipeline Strip
            if (showDownloadsBanner) {
              val termuxNeedsPerm =
                state.termuxConfig.isTermuxInstalled && !state.termuxConfig.hasRunCommandPermission
              val needsDownloadsAccess =
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && !state.exportFolderConfig.hasDownloadsAccess
              Surface(
                modifier = Modifier.fillMaxWidth().testTag("builds_export_folder_card"),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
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
                    val label =
                      state.exportFolderConfig.folderLabel.ifBlank {
                        if (state.exportFolderConfig.hasDownloadsAccess) "Download/" else "Download/*.zip"
                      }
                    Text(
                      text = "Auto Pipeline · $label",
                      style = MaterialTheme.typography.titleSmall,
                      color = MaterialTheme.colorScheme.onSurface,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                      text =
                        when {
                          needsDownloadsAccess ->
                            "Grant All-Files access to catch .zips saved directly in Download/"
                          else ->
                            state.lastExportScanStatus ?: "Auto-moving, building & installing Download .zips"
                        },
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      maxLines = 2,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                  if (needsDownloadsAccess) {
                    FilledTonalButton(
                      onClick = onOpenDownloadsAccess,
                      modifier = Modifier.height(48.dp).testTag("builds_allow_downloads_button"),
                    ) {
                      Text("Allow", maxLines = 1)
                    }
                  } else if (termuxNeedsPerm) {
                    FilledTonalButton(
                      onClick = { termuxPermissionLauncher.launch(com.example.engine.TermuxApkBuilder.PERMISSION_RUN_COMMAND) },
                      modifier = Modifier.height(48.dp).testTag("builds_allow_termux_button"),
                    ) {
                      Text("Allow", maxLines = 1)
                    }
                  } else {
                    TextButton(
                      onClick = onDeleteArtificialZipInstalls,
                      modifier = Modifier.height(48.dp).testTag("builds_clean_artificial_button"),
                    ) {
                      Text("Clean Stale", maxLines = 1)
                    }
                  }
                }
              }
            }

            // Recent Termux Build Status Card
            if (latestTermuxJob != null) {
              Surface(
                modifier = Modifier.fillMaxWidth().testTag("builds_termux_job_card"),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                border =
                  BorderStroke(
                    width = 1.dp,
                    color =
                      when {
                        isTermuxFailed -> statusColors.error.copy(alpha = 0.45f)
                        isTermuxRunning -> statusColors.active.copy(alpha = 0.45f)
                        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)
                      },
                  ),
              ) {
                Column(
                  modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                  verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                  ) {
                    val jobTint =
                      when {
                        isTermuxFailed -> statusColors.error
                        isTermuxReady -> statusColors.success
                        else -> statusColors.active
                      }
                    Icon(
                      imageVector = Icons.Outlined.Terminal,
                      contentDescription = null,
                      tint = jobTint,
                      modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                      val queueSuffix =
                        if (state.queuedTermuxBuildCount > 0) " (+${state.queuedTermuxBuildCount} queued)"
                        else ""
                      Text(
                        text = "Termux · ${latestTermuxJob.projectName}$queueSuffix",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                      val whenText =
                        if (latestTermuxJob.triggeredAtMs > 0L) FormatUtils.formatInstallTimestamp(latestTermuxJob.triggeredAtMs)
                        else ""
                      Text(
                        text = listOf(latestTermuxJob.statusText, whenText).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isTermuxFailed) statusColors.error else if (isTermuxReady) statusColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                      )
                    }
                    if (isTermuxRunning) {
                      Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                      ) {
                        OutlinedButton(
                          onClick = onCancelTermuxBuild,
                          modifier = Modifier.height(48.dp).testTag("builds_cancel_termux_button"),
                          colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
                        ) {
                          Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                          Spacer(modifier = Modifier.width(4.dp))
                          Text("Cancel", maxLines = 1)
                        }
                        IconButton(
                          onClick = onOpenTermux,
                          modifier = Modifier.testTag("builds_open_termux_button"),
                        ) {
                          Icon(
                            imageVector = Icons.Outlined.Terminal,
                            contentDescription = "Open Termux window",
                            modifier = Modifier.size(20.dp),
                          )
                        }
                      }
                    } else if (termuxBuiltApkFile != null) {
                      Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                      ) {
                        IconButton(
                          onClick = { onDeleteTermuxJob(latestTermuxJob.id) },
                          modifier = Modifier.testTag("builds_delete_termux_job_button"),
                        ) {
                          Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Delete job",
                            modifier = Modifier.size(18.dp),
                          )
                        }
                        IconButton(
                          onClick = onOpenTermux,
                          modifier = Modifier.testTag("builds_open_termux_button"),
                        ) {
                          Icon(
                            imageVector = Icons.Outlined.Terminal,
                            contentDescription = "Open Termux window",
                            modifier = Modifier.size(20.dp),
                          )
                        }
                        Button(
                          onClick = { onInstallApk(termuxBuiltApkFile) },
                          modifier = Modifier.height(48.dp).testTag("builds_install_termux_apk_button"),
                        ) {
                          Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                          Spacer(modifier = Modifier.width(6.dp))
                          Text("Install", maxLines = 1)
                        }
                      }
                    } else {
                      Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                      ) {
                        IconButton(
                          onClick = { onDeleteTermuxJob(latestTermuxJob.id) },
                          modifier = Modifier.testTag("builds_delete_termux_job_button"),
                        ) {
                          Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Delete job",
                            modifier = Modifier.size(18.dp),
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
                  if (isTermuxRunning) {
                    LinearProgressIndicator(
                      color = statusColors.active,
                      trackColor = MaterialTheme.colorScheme.surfaceVariant,
                      modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).testTag("termux_progress_bar"),
                    )
                  }
                }
              }
            }

            // Sync Error Banner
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
                  modifier = Modifier.padding(12.dp),
                )
              }
            }
          }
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
          onCancel = { onCancelBuildOrDownload(item.repoSlug) },
          onOpenLogs = {
            if (item.htmlUrl.isNotBlank()) {
              runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)))
              }.onFailure { onMessage("No browser available") }
            }
          },
          onOpenInstalledVia = { onOpenInstalledVia(item) },
        )
      }
    }

    // Recent Build Activity Feed (Build Started, Build Complete, Installed, Build Failed)
    if (state.buildActivities.isNotEmpty()) {
      item {
        BuildActivityCard(
          activities = state.buildActivities,
          onOpenUrl = { url ->
            if (url.isNotBlank()) {
              runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
              }.onFailure { onMessage("No browser available") }
            }
          },
          onClear = onClearBuildActivities,
        )
      }
    }
  }
}

@Composable
private fun BuildStartedBanner(
  entry: BuildActivityEntry,
  onOpenAction: () -> Unit,
  onDismiss: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val hasAction = entry.htmlUrl.isNotBlank() || entry.source == InstallSource.EXPORTS
  val actionLabel = if (entry.htmlUrl.isNotBlank()) "View Run" else "Termux"

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("build_started_banner"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
    border = BorderStroke(1.dp, statusColors.active.copy(alpha = 0.55f)),
  ) {
    Column(
      modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.PlayCircleOutline,
          contentDescription = "Build started",
          tint = statusColors.active,
          modifier = Modifier.size(24.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = "Build Started",
            style = MaterialTheme.typography.titleSmall,
            color = statusColors.active,
          )
          Text(
            text = listOf(entry.title, entry.detail).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          if (entry.timestampMs > 0L) {
            Text(
              text = "Started ${FormatUtils.formatInstallTimestamp(entry.timestampMs)}",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.testTag("build_started_timestamp"),
            )
          }
        }
        if (hasAction) {
          TextButton(
            onClick = onOpenAction,
            modifier = Modifier.height(48.dp).testTag("build_started_action_button"),
          ) {
            Text(actionLabel, maxLines = 1)
          }
        }
        IconButton(
          onClick = onDismiss,
          modifier = Modifier.testTag("build_started_dismiss_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = "Dismiss build started banner",
            modifier = Modifier.size(18.dp),
          )
        }
      }
      LinearProgressIndicator(
        color = statusColors.active,
        trackColor = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(end = 10.dp).height(4.dp).clip(CircleShape),
      )
    }
  }
}

@Composable
private fun BuildActivityCard(
  activities: List<BuildActivityEntry>,
  onOpenUrl: (String) -> Unit,
  onClear: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  var expanded by remember { mutableStateOf(false) }
  val visibleEntries = if (expanded) activities else activities.take(5)

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("build_activity_card"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.History,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = "Build Activity",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
        TextButton(
          onClick = onClear,
          modifier = Modifier.height(48.dp).testTag("clear_build_activity_button"),
        ) {
          Text("Clear", maxLines = 1)
        }
      }

      visibleEntries.forEachIndexed { index, entry ->
        if (index > 0) {
          HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        val (icon, tint, pillBg) =
          when (entry.type) {
            BuildActivityType.BUILD_STARTED ->
              Triple(Icons.Outlined.PlayCircleOutline, statusColors.active, MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
            BuildActivityType.BUILD_COMPLETE ->
              Triple(Icons.Outlined.Build, statusColors.warning, statusColors.warningContainer)
            BuildActivityType.INSTALLED ->
              Triple(Icons.Outlined.CheckCircle, statusColors.success, statusColors.successContainer)
            BuildActivityType.BUILD_FAILED ->
              Triple(Icons.Outlined.ErrorOutline, statusColors.error, statusColors.errorContainer)
          }
        Row(
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("build_activity_item_${entry.id}"),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Icon(
            imageVector = icon,
            contentDescription = entry.type.label,
            tint = tint,
            modifier = Modifier.size(20.dp),
          )
          Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Surface(shape = MaterialTheme.shapes.small, color = pillBg) {
                Text(
                  text = entry.type.label,
                  style = MaterialTheme.typography.labelSmall,
                  color = tint,
                  modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
              }
              Text(
                text = entry.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            if (entry.detail.isNotBlank()) {
              Text(
                text = entry.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            if (entry.timestampMs > 0L) {
              Text(
                text = "${FormatUtils.formatInstallTimestamp(entry.timestampMs)} (${FormatUtils.formatRelativeTime(entry.timestampMs)})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
          if (entry.htmlUrl.isNotBlank()) {
            IconButton(
              onClick = { onOpenUrl(entry.htmlUrl) },
              modifier = Modifier.testTag("build_activity_open_${entry.id}"),
            ) {
              Icon(
                imageVector = Icons.Outlined.OpenInBrowser,
                contentDescription = "Open build run for ${entry.title}",
                modifier = Modifier.size(18.dp),
              )
            }
          }
        }
      }

      if (activities.size > 5) {
        TextButton(
          onClick = { expanded = !expanded },
          modifier = Modifier.align(Alignment.End).height(48.dp).testTag("toggle_build_activity_expand"),
        ) {
          Text(if (expanded) "Show less" else "Show all (${activities.size})")
        }
      }
    }
  }
}

@Composable
private fun InstallSuccessBanner(
  confirmation: InstallConfirmation,
  onOpenDetails: () -> Unit,
  onOpenApp: () -> Unit,
  onDismiss: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val verb = if (confirmation.isUpdate) "Updated" else "Installed"
  val viaPart =
    if (confirmation.installedVia != InstallSource.UNKNOWN) " via ${confirmation.installedVia.label}"
    else ""
  val runPart = if (confirmation.runNumber > 0) " #${confirmation.runNumber}" else ""
  val verPart = if (confirmation.versionName.isNotBlank()) " (v${confirmation.versionName})" else ""

  Surface(
    onClick = onOpenDetails,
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
          text = "$verb$viaPart",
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
            text = "Completed ${FormatUtils.formatInstallTimestamp(confirmation.installedAtMs)} · Tap for details",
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
        Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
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
  onCancel: () -> Unit,
  onOpenLogs: () -> Unit,
  onOpenInstalledVia: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val comparison = remember(item) { WidgetSyncEngine.formatApkVersionComparison(item) }
  val isEffectivelyInstalled =
    item.isEffectivelyInstalled ||
      (item.isInstalledOnDevice && comparison?.isUpToDate == true &&
        item.stage != WidgetRepoStage.BUILDING &&
        item.stage != WidgetRepoStage.QUEUED &&
        item.stage != WidgetRepoStage.DOWNLOADING &&
        item.stage != WidgetRepoStage.FAILED)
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

  val realProgress = (item.progressPercent.coerceIn(0, 100) / 100f)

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

      val stagedApkModifiedMs =
        remember(item.stagedApkPath, item.runUpdatedAtMs) {
          if (item.runUpdatedAtMs <= 0L && item.stagedApkPath.isNotBlank()) {
            runCatching { File(item.stagedApkPath).lastModified().coerceAtLeast(0L) }.getOrDefault(0L)
          } else {
            0L
          }
        }
      val timestampSummary =
        remember(
          item.runUpdatedAtMs,
          item.installedAtMs,
          item.isInstalledOnDevice,
          item.stage,
          item.isEffectivelyInstalled,
          stagedApkModifiedMs,
        ) {
          WidgetSyncEngine.formatUpdateAndInstallTimestamps(
            item = item,
            stagedApkModifiedMs = stagedApkModifiedMs,
          )
        }
      if (timestampSummary.isNotBlank()) {
        Row(
          modifier = Modifier.fillMaxWidth().testTag("repo_timestamps_${item.repoSlug}"),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.Schedule,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
          )
          Text(
            text = timestampSummary,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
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
            progress = { realProgress },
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
              WidgetSyncEngine.formatInstalledDetail(
                runNumber = item.runNumber,
                installedAtMs = item.installedAtMs,
                versionName = item.installedVersionName.ifBlank { item.apkVersionName },
                versionCode = item.installedVersionCode.takeIf { it > 0L } ?: item.apkVersionCode,
              )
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
          if (item.isInstalledOnDevice && (isStagedApk || isReadyDownload)) {
            IconButton(
              onClick = onOpenInstalledVia,
              modifier = Modifier.testTag("installed_via_repo_${item.repoSlug}"),
            ) {
              Icon(
                imageVector =
                  when (item.installedVia) {
                    InstallSource.GITHUB -> Icons.Outlined.CloudDownload
                    InstallSource.EXPORTS -> Icons.Outlined.FolderZip
                    InstallSource.UNKNOWN -> Icons.Outlined.Info
                  },
                contentDescription = "Installed via details for ${item.repoSlug}",
                modifier = Modifier.size(20.dp),
              )
            }
          }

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
            showProgress -> {
              OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.height(48.dp).testTag("cancel_repo_${item.repoSlug}"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
              ) {
                Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Cancel", maxLines = 1)
              }
            }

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

            item.isInstalledOnDevice -> {
              val viaLabel =
                when (item.installedVia) {
                  InstallSource.GITHUB -> "Via GitHub"
                  InstallSource.EXPORTS -> "Via Exports"
                  InstallSource.UNKNOWN -> "Installed Via"
                }
              val viaIcon =
                when (item.installedVia) {
                  InstallSource.GITHUB -> Icons.Outlined.CloudDownload
                  InstallSource.EXPORTS -> Icons.Outlined.FolderZip
                  InstallSource.UNKNOWN -> Icons.Outlined.Info
                }
              OutlinedButton(
                onClick = onOpenInstalledVia,
                modifier = Modifier.height(48.dp).testTag("installed_via_repo_${item.repoSlug}"),
              ) {
                Icon(viaIcon, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(viaLabel, maxLines = 1)
              }
            }
          }
        }
      }
    }
  }
}
