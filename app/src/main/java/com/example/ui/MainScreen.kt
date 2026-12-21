package com.example.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.example.ui.components.BuildReadyPromptDialog
import com.example.ui.components.DownloadProgressBarOverlay
import com.example.ui.screens.ArchiveDetailScreen
import com.example.ui.screens.ArchivesScreen
import com.example.ui.screens.MonitorScreen
import com.example.ui.screens.ScriptsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.WatcherScreen

enum class AppTab(
  val label: String,
  val activeIcon: ImageVector,
  val inactiveIcon: ImageVector,
) {
  MONITOR("Monitor", Icons.Filled.Radar, Icons.Outlined.Radar),
  WATCHER("Watcher", Icons.Filled.NotificationsActive, Icons.Outlined.Notifications),
  ARCHIVES("Archives", Icons.Filled.Inventory2, Icons.Outlined.Inventory2),
  SCRIPTS("Scripts", Icons.Filled.Code, Icons.Outlined.Code),
  SETTINGS("Settings", Icons.Filled.Settings, Icons.Outlined.Settings),
}

@Composable
fun MainScreen(
  viewModel: WatcherViewModel,
  initialArchiveId: Long? = null,
  openWatcherTab: Boolean = false,
  promptApprovalId: Long? = null,
  onDeepLinkConsumed: () -> Unit = {},
) {
  var currentTab by remember { mutableStateOf(AppTab.MONITOR) }
  var hasNotifPerm by remember { mutableStateOf(viewModel.hasNotificationPermission()) }
  val snackbarHostState = remember { SnackbarHostState() }

  val config by viewModel.config.collectAsStateWithLifecycle()
  val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()
  val stats by viewModel.stats.collectAsStateWithLifecycle()
  val archives by viewModel.archives.collectAsStateWithLifecycle()
  val filteredArchives by viewModel.filteredArchives.collectAsStateWithLifecycle()
  val logs by viewModel.logs.collectAsStateWithLifecycle()
  val scripts by viewModel.scripts.collectAsStateWithLifecycle()
  val approvals by viewModel.approvals.collectAsStateWithLifecycle()
  val pendingCount by viewModel.pendingApprovalCount.collectAsStateWithLifecycle()
  val downloadHistory by viewModel.downloadHistory.collectAsStateWithLifecycle()
  val allWorkflowRuns by viewModel.workflowRuns.collectAsStateWithLifecycle()
  val filteredWorkflowRuns by viewModel.filteredWorkflowRuns.collectAsStateWithLifecycle()
  val buildFilter by viewModel.buildFilter.collectAsStateWithLifecycle()
  val lastBuildsUpdatedAt by viewModel.lastBuildsUpdatedAt.collectAsStateWithLifecycle()
  val syncingArtifacts by viewModel.isSyncingArtifacts.collectAsStateWithLifecycle()
  val isVerifyingToken by viewModel.isVerifyingToken.collectAsStateWithLifecycle()
  val tokenCheckResult by viewModel.tokenCheckResult.collectAsStateWithLifecycle()
  val lastSyncError by viewModel.lastSyncError.collectAsStateWithLifecycle()
  val filter by viewModel.archiveFilter.collectAsStateWithLifecycle()
  val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
  val selectedArchiveId by viewModel.selectedArchiveId.collectAsStateWithLifecycle()
  val isBusyImporting by viewModel.isBusyImporting.collectAsStateWithLifecycle()
  val activeDownload by viewModel.activeDownload.collectAsStateWithLifecycle()
  val buildReadyPrompt by viewModel.buildReadyPrompt.collectAsStateWithLifecycle()

  // Live-update all tracked repos' completed/failed builds while viewing Watcher
  LaunchedEffect(currentTab, config.trackedRepos, config.pollIntervalSeconds) {
    if (currentTab == AppTab.WATCHER && config.trackedRepos.isNotEmpty()) {
      while (isActive) {
        viewModel.refreshBuildsSilently()
        delay(config.pollIntervalSeconds.coerceAtLeast(10) * 1000L)
      }
    }
  }

  LaunchedEffect(initialArchiveId) {
    if (initialArchiveId != null && initialArchiveId > 0L) {
      viewModel.selectArchive(initialArchiveId)
      currentTab = AppTab.ARCHIVES
    }
  }

  LaunchedEffect(openWatcherTab, promptApprovalId) {
    if (openWatcherTab || promptApprovalId != null) {
      viewModel.selectArchive(null)
      currentTab = AppTab.WATCHER
      if (promptApprovalId != null && promptApprovalId > 0L) {
        viewModel.openPromptForApproval(promptApprovalId)
      }
      onDeepLinkConsumed()
    }
  }

  LaunchedEffect(Unit) {
    viewModel.snackbarEvents.collect { msg -> snackbarHostState.showSnackbar(msg) }
  }

  val notifPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      hasNotifPerm = granted || viewModel.hasNotificationPermission()
      if (granted) {
        viewModel.emitMessage("Notifications enabled")
      } else {
        viewModel.emitMessage("Notifications denied — enable in Android Settings for alerts")
      }
    }

  val requestNotifPermission: () -> Unit = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
  }

  val watchFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) viewModel.onWatchFolderPicked(uri)
    }

  val outputFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) viewModel.onOutputFolderPicked(uri)
    }

  val importZipLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) viewModel.importZip(uri)
    }

  val launchImportZip: () -> Unit = {
    importZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
  }

  val selectedArchive = remember(archives, selectedArchiveId) {
    archives.firstOrNull { it.id == selectedArchiveId }
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val useRail = maxWidth >= 600.dp

    Scaffold(
      contentWindowInsets = WindowInsets.safeDrawing,
      snackbarHost = { SnackbarHost(snackbarHostState) },
      bottomBar = {
        if (!useRail && selectedArchive == null) {
          NavigationBar {
            AppTab.entries.forEach { tab ->
              val selected = currentTab == tab
              NavigationBarItem(
                selected = selected,
                onClick = {
                  viewModel.selectArchive(null)
                  currentTab = tab
                },
                icon = {
                  TabIconWithBadge(
                    tab = tab,
                    selected = selected,
                    pendingCount = pendingCount,
                  )
                },
                label = { Text(tab.label, maxLines = 1) },
                modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}"),
              )
            }
          }
        }
      },
    ) { innerPadding ->
      Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
        Row(modifier = Modifier.fillMaxSize()) {
          if (useRail) {
            NavigationRail {
              AppTab.entries.forEach { tab ->
                val selected = currentTab == tab
                NavigationRailItem(
                  selected = selected,
                  onClick = {
                    viewModel.selectArchive(null)
                    currentTab = tab
                  },
                  icon = {
                    TabIconWithBadge(
                      tab = tab,
                      selected = selected,
                      pendingCount = pendingCount,
                    )
                  },
                  label = { Text(tab.label, maxLines = 1) },
                  modifier = Modifier.testTag("rail_tab_${tab.name.lowercase()}"),
                )
              }
            }
          }

          Box(modifier = Modifier.weight(1f).fillMaxSize()) {
            if (selectedArchive != null) {
              ArchiveDetailScreen(
                record = selectedArchive,
                onBack = { viewModel.selectArchive(null) },
                onRetry = { viewModel.retryArchive(selectedArchive) },
                onDelete = { viewModel.deleteArchive(selectedArchive) },
                onMessage = viewModel::emitMessage,
              )
            } else {
              Crossfade(targetState = currentTab, label = "tab_crossfade") { tab ->
                when (tab) {
                  AppTab.MONITOR ->
                    MonitorScreen(
                      config = config,
                      serviceState = serviceState,
                      stats = stats,
                      recentArchives = archives,
                      recentLogs = logs,
                      isBusyImporting = isBusyImporting,
                      onToggleWatcher = {
                        if (!serviceState.isRunning && !hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                          requestNotifPermission()
                        }
                        viewModel.toggleWatcher()
                      },
                      onScanNow = viewModel::scanNow,
                      onImportZip = launchImportZip,
                      onPickWatchFolder = { watchFolderLauncher.launch(null) },
                      onOpenArchive = { id ->
                        viewModel.selectArchive(id)
                        currentTab = AppTab.ARCHIVES
                      },
                      onViewAllArchives = { currentTab = AppTab.ARCHIVES },
                      onOpenSettings = { currentTab = AppTab.SETTINGS },
                    )

                  AppTab.WATCHER ->
                    WatcherScreen(
                      config = config,
                      approvals = approvals,
                      downloadHistory = downloadHistory,
                      allWorkflowRuns = allWorkflowRuns,
                      filteredWorkflowRuns = filteredWorkflowRuns,
                      selectedBuildFilter = buildFilter,
                      lastBuildsUpdatedAt = lastBuildsUpdatedAt,
                      archives = archives,
                      logs = logs,
                      isSyncingArtifacts = syncingArtifacts,
                      lastSyncError = lastSyncError,
                      onSyncNow = viewModel::syncGitHubArtifacts,
                      onSetBuildFilter = viewModel::setBuildFilter,
                      onAddTrackedRepo = viewModel::addTrackedRepo,
                      onRemoveTrackedRepo = viewModel::removeTrackedRepo,
                      onToggleAutoDownload = viewModel::setAutoDownloadBuilds,
                      onApproveAndStage = viewModel::approveAndStage,
                      onDownloadOnly = viewModel::downloadOnlyApproval,
                      onDismissApproval = viewModel::dismissApproval,
                      onReviewApproval = { item -> viewModel.openPromptForApproval(item.id) },
                      onManualInstallDownload = viewModel::triggerManualInstallForDownload,
                      onClearResolvedApprovals = viewModel::clearResolvedApprovals,
                      onClearDownloadHistory = viewModel::clearDownloadHistory,
                      onOpenArchive = { id ->
                        viewModel.selectArchive(id)
                        currentTab = AppTab.ARCHIVES
                      },
                      onOpenSettings = { currentTab = AppTab.SETTINGS },
                      onMessage = viewModel::emitMessage,
                    )

                  AppTab.ARCHIVES ->
                    ArchivesScreen(
                      archives = filteredArchives,
                      selectedFilter = filter,
                      searchQuery = searchQuery,
                      onSelectFilter = viewModel::setFilter,
                      onSearchQueryChange = viewModel::setSearchQuery,
                      onOpenArchive = { id -> viewModel.selectArchive(id) },
                      onImportZip = launchImportZip,
                    )

                  AppTab.SCRIPTS -> {
                    val ghArtifacts by viewModel.githubArtifacts.collectAsStateWithLifecycle()
                    ScriptsScreen(
                      repoUrl = config.repoUrl,
                      scripts = scripts,
                      githubArtifacts = ghArtifacts,
                      isSyncingArtifacts = syncingArtifacts,
                      onSaveRepoUrl = viewModel::setRepoUrl,
                      onSyncGitHubArtifacts = viewModel::syncGitHubArtifacts,
                      onDownloadAndImportArtifact = viewModel::downloadAndImportArtifact,
                      onSaveScript = viewModel::saveScript,
                      onToggleScript = viewModel::toggleScriptEnabled,
                      onDeleteScript = viewModel::deleteScript,
                      onLoadStarterTemplate = viewModel::loadStarterScriptTemplate,
                      onMessage = viewModel::emitMessage,
                    )
                  }

                  AppTab.SETTINGS ->
                    SettingsScreen(
                      config = config,
                      centralFolderPath = viewModel.centralFolderPath,
                      watchInboxPath = viewModel.watchInboxPath,
                      hasNotificationPermission = hasNotifPerm,
                      isVerifyingToken = isVerifyingToken,
                      tokenCheckResult = tokenCheckResult,
                      onPickWatchFolder = { watchFolderLauncher.launch(null) },
                      onClearWatchFolder = viewModel::clearWatchFolder,
                      onPickOutputFolder = { outputFolderLauncher.launch(null) },
                      onSetUseAppCentral = viewModel::setUseAppCentralFolder,
                      onSetPollInterval = viewModel::setPollInterval,
                      onSetAutoExtract = viewModel::setAutoExtract,
                      onSetAutoDownloadBuilds = viewModel::setAutoDownloadBuilds,
                      onSetManualInstallOnFailure = viewModel::setManualInstallOnFailure,
                      onSetNotificationsEnabled = viewModel::setNotificationsEnabled,
                      onRequestNotificationPermission = requestNotifPermission,
                      onSendTestNotification = viewModel::sendTestNotification,
                      onSetMaxExtractSize = viewModel::setMaxExtractSizeMb,
                      onSetGithubToken = viewModel::setGithubToken,
                      onVerifyGithubToken = viewModel::verifyGithubToken,
                      onClearArchives = viewModel::clearAllArchives,
                      onClearLogs = viewModel::clearLogs,
                    )
                }
              }
            }
          }
        }

        // In-app floating Download Progress popup when outside the Watcher window
        if (currentTab != AppTab.WATCHER) {
          DownloadProgressBarOverlay(
            downloadState = activeDownload,
            onOpenWatcher = {
              viewModel.selectArchive(null)
              currentTab = AppTab.WATCHER
            },
            onDismiss = {
              val wasComplete = activeDownload?.isComplete == true
              viewModel.dismissDownloadPopup()
              if (wasComplete) currentTab = AppTab.ARCHIVES
            },
            modifier = Modifier.align(Alignment.BottomCenter),
          )
        }

        // Build Successful & Ready Handoff Prompt dialog
        buildReadyPrompt?.let { prompt ->
          BuildReadyPromptDialog(
            prompt = prompt,
            onInspectArchive = { archiveId ->
              viewModel.selectArchive(archiveId)
              currentTab = AppTab.ARCHIVES
            },
            onDismiss = viewModel::dismissBuildReadyPrompt,
            onMessage = viewModel::emitMessage,
          )
        }
      }
    }
  }
}

@Composable
private fun TabIconWithBadge(
  tab: AppTab,
  selected: Boolean,
  pendingCount: Int,
) {
  val iconVector = if (selected) tab.activeIcon else tab.inactiveIcon
  if (tab == AppTab.WATCHER && pendingCount > 0) {
    BadgedBox(
      badge = {
        Badge {
          Text(if (pendingCount > 99) "99+" else pendingCount.toString())
        }
      }
    ) {
      Icon(imageVector = iconVector, contentDescription = tab.label)
    }
  } else {
    Icon(imageVector = iconVector, contentDescription = tab.label)
  }
}
