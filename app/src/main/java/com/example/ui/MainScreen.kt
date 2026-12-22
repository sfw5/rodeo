package com.example.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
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
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Widgets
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.engine.FormatUtils
import com.example.engine.GitHubArtifactFetcher
import com.example.ui.components.BuildReadyPromptDialog
import com.example.ui.components.DownloadProgressBarOverlay
import com.example.ui.theme.LocalStatusColors
import com.example.widget.BuildProgressGlanceWidgetReceiver
import com.example.widget.RepoWidgetProgressItem
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetStateStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val POLL_INTERVAL_OPTIONS = listOf(5, 15, 30, 60)

@Composable
fun MainScreen(
  viewModel: WatcherViewModel,
  initialArchiveId: Long? = null,
  openWatcherTab: Boolean = false,
  promptApprovalId: Long? = null,
  onDeepLinkConsumed: () -> Unit = {},
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  val snackbarHostState = remember { SnackbarHostState() }

  var hasNotifPerm by remember { mutableStateOf(viewModel.hasNotificationPermission()) }
  var newRepoInput by remember { mutableStateOf("") }
  var showToken by remember { mutableStateOf(false) }

  val config by viewModel.config.collectAsStateWithLifecycle()
  val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()
  val archives by viewModel.archives.collectAsStateWithLifecycle()
  val approvals by viewModel.approvals.collectAsStateWithLifecycle()
  val workflowRuns by viewModel.workflowRuns.collectAsStateWithLifecycle()
  val githubArtifacts by viewModel.githubArtifacts.collectAsStateWithLifecycle()
  val downloadHistory by viewModel.downloadHistory.collectAsStateWithLifecycle()
  val lastBuildsUpdatedAt by viewModel.lastBuildsUpdatedAt.collectAsStateWithLifecycle()
  val isSyncing by viewModel.isSyncingArtifacts.collectAsStateWithLifecycle()
  val lastSyncError by viewModel.lastSyncError.collectAsStateWithLifecycle()
  val isVerifyingToken by viewModel.isVerifyingToken.collectAsStateWithLifecycle()
  val tokenCheckResult by viewModel.tokenCheckResult.collectAsStateWithLifecycle()
  val activeDownload by viewModel.activeDownload.collectAsStateWithLifecycle()
  val buildReadyPrompt by viewModel.buildReadyPrompt.collectAsStateWithLifecycle()

  var tokenInput by remember(config.githubToken) { mutableStateOf(config.githubToken) }

  val trackedSlugs =
    remember(config.trackedRepos, config.repoUrl) {
      (config.trackedRepos + listOf(config.repoUrl))
        .mapNotNull { GitHubArtifactFetcher.extractRepoSlug(it) }
        .distinctBy { it.lowercase() }
    }

  val previewSnapshot =
    remember(trackedSlugs, workflowRuns, githubArtifacts, downloadHistory, archives, approvals, isSyncing) {
      WidgetStateStore.buildSnapshot(
        trackedSlugs = trackedSlugs,
        runs = workflowRuns,
        artifacts = githubArtifacts,
        downloads = downloadHistory,
        archives = archives,
        approvals = approvals,
        previousSnapshot = WidgetStateStore.loadSnapshot(context),
        isSyncing = isSyncing,
      )
    }

  LaunchedEffect(config.trackedRepos, config.pollIntervalSeconds) {
    if (trackedSlugs.isNotEmpty()) {
      while (isActive) {
        viewModel.refreshBuildsSilently()
        delay(config.pollIntervalSeconds.coerceAtLeast(15) * 1000L)
      }
    }
  }

  LaunchedEffect(openWatcherTab, promptApprovalId, initialArchiveId) {
    if (promptApprovalId != null && promptApprovalId > 0L) {
      viewModel.openPromptForApproval(promptApprovalId)
      onDeepLinkConsumed()
    } else if (openWatcherTab || (initialArchiveId != null && initialArchiveId > 0L)) {
      onDeepLinkConsumed()
    }
  }

  LaunchedEffect(Unit) {
    viewModel.snackbarEvents.collect { msg -> snackbarHostState.showSnackbar(msg) }
  }

  val notifPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      hasNotifPerm = granted || viewModel.hasNotificationPermission()
      viewModel.emitMessage(
        if (granted) "Notifications enabled"
        else "Notifications denied — enable in Android Settings for alerts",
      )
    }

  val requestNotifPermission: () -> Unit = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
  }

  val pinWidget: () -> Unit = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val mgr = AppWidgetManager.getInstance(context)
      val provider = ComponentName(context, BuildProgressGlanceWidgetReceiver::class.java)
      if (mgr.isRequestPinAppWidgetSupported) {
        mgr.requestPinAppWidget(provider, null, null)
      } else {
        viewModel.emitMessage("Long-press your home screen → Widgets → Build Progress")
      }
    } else {
      viewModel.emitMessage("Long-press your home screen → Widgets → Build Progress")
    }
  }

  Scaffold(
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(snackbarHostState) },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      LazyColumn(
        modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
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
                    Modifier
                      .size(8.dp)
                      .clip(CircleShape)
                      .background(
                        when {
                          isSyncing -> statusColors.active
                          serviceState.isRunning -> statusColors.success
                          else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                      ),
                )
                Text(
                  text = if (serviceState.isRunning) "WIDGET & ALERTS ACTIVE" else "WIDGET COMPANION",
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.primary,
                )
              }
              Spacer(modifier = Modifier.height(2.dp))
              Text(
                text = "Build Progress",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onBackground,
              )
            }
            FilledTonalButton(
              onClick = viewModel::syncGitHubArtifacts,
              enabled = !isSyncing,
              modifier = Modifier.height(48.dp).testTag("widget_sync_button"),
            ) {
              if (isSyncing) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
              } else {
                Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text("Refresh", maxLines = 1)
            }
          }
        }

        // Home Screen Widget & Background Monitor Card
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Icon(
                  imageVector = Icons.Outlined.Widgets,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = "Home Screen Widget",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  Text(
                    text = "Updated ${FormatUtils.formatRelativeTime(lastBuildsUpdatedAt)} · ${previewSnapshot.summaryText}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }

              Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                  onClick = pinWidget,
                  modifier = Modifier.weight(1f).height(48.dp).testTag("pin_widget_button"),
                ) {
                  Icon(Icons.Outlined.Widgets, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Add Widget", maxLines = 1)
                }
                if (serviceState.isRunning) {
                  OutlinedButton(
                    onClick = viewModel::toggleWatcher,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
                    modifier = Modifier.weight(1f).height(48.dp).testTag("toggle_monitor_button"),
                  ) {
                    Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Stop Monitor", maxLines = 1)
                  }
                } else {
                  FilledTonalButton(
                    onClick = {
                      if (!hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        requestNotifPermission()
                      }
                      viewModel.toggleWatcher()
                    },
                    modifier = Modifier.weight(1f).height(48.dp).testTag("toggle_monitor_button"),
                  ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Start Monitor", maxLines = 1)
                  }
                }
              }

              Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                  text = "AUTO-CHECK INTERVAL",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                  modifier = Modifier.horizontalScroll(rememberScrollState()),
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  POLL_INTERVAL_OPTIONS.forEach { sec ->
                    FilterChip(
                      selected = config.pollIntervalSeconds == sec,
                      onClick = { viewModel.setPollInterval(sec) },
                      label = { Text("${sec}s") },
                      modifier = Modifier.testTag("poll_interval_$sec"),
                    )
                  }
                }
              }
            }
          }
        }

        // Tracked Repos & Live Progress Preview
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
              Text(
                text = "TRACKED REPOS (${trackedSlugs.size})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
              )
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                OutlinedTextField(
                  value = newRepoInput,
                  onValueChange = { newRepoInput = it },
                  label = { Text("owner/repo or GitHub URL") },
                  singleLine = true,
                  modifier = Modifier.weight(1f).testTag("add_repo_input"),
                )
                FilledTonalButton(
                  onClick = {
                    val trimmed = newRepoInput.trim()
                    if (trimmed.isNotEmpty()) {
                      viewModel.addTrackedRepo(trimmed)
                      newRepoInput = ""
                    }
                  },
                  modifier = Modifier.height(52.dp).testTag("add_repo_button"),
                ) {
                  Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(4.dp))
                  Text("Add")
                }
              }

              if (!lastSyncError.isNullOrBlank()) {
                Surface(
                  shape = MaterialTheme.shapes.small,
                  color = statusColors.errorContainer,
                  modifier = Modifier.fillMaxWidth(),
                ) {
                  Text(
                    text = lastSyncError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColors.error,
                    modifier = Modifier.padding(10.dp),
                  )
                }
              }
            }
          }
        }

        if (previewSnapshot.repos.isEmpty()) {
          item {
            Surface(
              modifier = Modifier.fillMaxWidth(),
              shape = MaterialTheme.shapes.medium,
              color = MaterialTheme.colorScheme.surface,
              border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
              Text(
                text = "Add a GitHub repo above to see live build progress % here and in your home screen widget.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(18.dp),
              )
            }
          }
        } else {
          items(previewSnapshot.repos, key = { it.repoSlug }) { item ->
            RepoProgressPreviewCard(
              item = item,
              onDownload = {
                val art =
                  githubArtifacts.firstOrNull {
                    it.repoSlug.equals(item.repoSlug, ignoreCase = true) && it.downloadUrl == item.downloadUrl
                  }
                if (art != null) {
                  viewModel.downloadAndImportArtifact(art)
                } else {
                  viewModel.syncGitHubArtifacts()
                }
              },
              onRemove = { viewModel.removeTrackedRepo(item.repoSlug) },
            )
          }
        }

        // Notifications Card
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Icon(
                  imageVector = Icons.Outlined.NotificationsActive,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(20.dp),
                )
                Text(
                  text = "Notifications",
                  style = MaterialTheme.typography.titleMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                  modifier = Modifier.weight(1f),
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                  Text(
                    text = "Build Successful & Installed",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  Text(
                    text = "Alerts when a tracked build passes or finishes installing on this device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
                Switch(
                  checked = config.notificationsEnabled,
                  onCheckedChange = viewModel::setNotificationsEnabled,
                  modifier = Modifier.testTag("notifications_toggle"),
                )
              }

              Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                if (!hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                  Button(
                    onClick = requestNotifPermission,
                    modifier = Modifier.weight(1f).height(48.dp).testTag("allow_notifications_button"),
                  ) {
                    Text("Allow Alerts", maxLines = 1)
                  }
                }
                OutlinedButton(
                  onClick = viewModel::sendTestNotification,
                  modifier = Modifier.weight(1f).height(48.dp).testTag("test_notification_button"),
                ) {
                  Text("Test Alert", maxLines = 1)
                }
              }
            }
          }
        }

        // GitHub Token Card
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                  )
                  Text(
                    text = "GitHub Token",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                }
                TextButton(
                  onClick = {
                    runCatching {
                      context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(GitHubArtifactFetcher.GITHUB_CREATE_TOKEN_URL)),
                      )
                    }.onFailure { viewModel.emitMessage("No browser available") }
                  },
                  modifier = Modifier.testTag("create_token_link"),
                ) {
                  Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                  Spacer(modifier = Modifier.width(4.dp))
                  Text("Create")
                }
              }

              OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                label = { Text("PAT (repo / actions read)") },
                singleLine = true,
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                  IconButton(
                    onClick = { showToken = !showToken },
                    modifier = Modifier.testTag("toggle_token_visibility"),
                  ) {
                    Icon(
                      imageVector = if (showToken) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                      contentDescription = if (showToken) "Hide token" else "Show token",
                    )
                  }
                },
                modifier = Modifier.fillMaxWidth().testTag("github_token_input"),
              )

              Button(
                onClick = { viewModel.setGithubToken(tokenInput) },
                enabled = !isVerifyingToken,
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("save_token_button"),
              ) {
                if (isVerifyingToken) {
                  CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                  Spacer(modifier = Modifier.width(8.dp))
                }
                Text(if (isVerifyingToken) "Verifying…" else "Save & Verify Token")
              }

              tokenCheckResult?.let { res ->
                val color = if (res.isValid) statusColors.success else statusColors.error
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  Icon(
                    imageVector = if (res.isValid) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(16.dp),
                  )
                  Text(text = res.summary, style = MaterialTheme.typography.labelMedium, color = color)
                }
              }
            }
          }
        }

        // Compliance Note
        item {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Shield,
              contentDescription = null,
              tint = statusColors.success,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = "Tapping a ready build downloads and stages it cleanly with a Termux handoff command. Direct in-app APK installation is omitted for Google Play Creator Program compliance.",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      DownloadProgressBarOverlay(
        downloadState = activeDownload,
        onOpenWatcher = viewModel::dismissDownloadPopup,
        onDismiss = viewModel::dismissDownloadPopup,
        modifier = Modifier.align(Alignment.BottomCenter),
      )

      buildReadyPrompt?.let { prompt ->
        BuildReadyPromptDialog(
          prompt = prompt,
          onInspectArchive = { viewModel.dismissBuildReadyPrompt() },
          onDismiss = viewModel::dismissBuildReadyPrompt,
          onMessage = viewModel::emitMessage,
        )
      }
    }
  }
}

@Composable
private fun RepoProgressPreviewCard(
  item: RepoWidgetProgressItem,
  onDownload: () -> Unit,
  onRemove: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val accent =
    when (item.stage) {
      WidgetRepoStage.STAGED, WidgetRepoStage.READY -> statusColors.success
      WidgetRepoStage.BUILDING, WidgetRepoStage.DOWNLOADING -> statusColors.active
      WidgetRepoStage.QUEUED -> statusColors.warning
      WidgetRepoStage.FAILED -> statusColors.error
      WidgetRepoStage.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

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
      ) {
        Text(
          text = item.displayName,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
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
            contentDescription = "Remove ${item.displayName}",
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
        if (item.stage == WidgetRepoStage.READY && item.downloadUrl.isNotBlank()) {
          FilledTonalButton(
            onClick = onDownload,
            modifier = Modifier.height(48.dp).testTag("download_repo_${item.repoSlug}"),
          ) {
            Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Download", maxLines = 1)
          }
        }
      }
    }
  }
}
