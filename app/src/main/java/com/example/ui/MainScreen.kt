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
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapVert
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
import com.example.ui.components.DownloadProgressBarOverlay
import com.example.ui.screens.ArchiveDetailScreen
import com.example.ui.screens.ArchivesScreen
import com.example.ui.screens.MonitorScreen
import com.example.ui.screens.ScriptsScreen
import com.example.ui.screens.SettingsScreen

enum class AppTab(
  val label: String,
  val activeIcon: ImageVector,
  val inactiveIcon: ImageVector,
) {
  MONITOR("Monitor", Icons.Filled.Radar, Icons.Outlined.Radar),
  TRAFFIC("Traffic", Icons.Filled.SwapVert, Icons.Outlined.SwapVert),
  ARCHIVES("Archives", Icons.Filled.Inventory2, Icons.Outlined.Inventory2),
  SCRIPTS("Scripts", Icons.Filled.Code, Icons.Outlined.Code),
  SETTINGS("Settings", Icons.Filled.Settings, Icons.Outlined.Settings),
}

@Composable
fun MainScreen(
  viewModel: WatcherViewModel,
  initialArchiveId: Long? = null,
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
  val filter by viewModel.archiveFilter.collectAsStateWithLifecycle()
  val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
  val selectedArchiveId by viewModel.selectedArchiveId.collectAsStateWithLifecycle()
  val isBusyImporting by viewModel.isBusyImporting.collectAsStateWithLifecycle()
  val activeDownload by viewModel.activeDownload.collectAsStateWithLifecycle()

  LaunchedEffect(initialArchiveId) {
    if (initialArchiveId != null && initialArchiveId > 0L) {
      viewModel.selectArchive(initialArchiveId)
      currentTab = AppTab.ARCHIVES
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
                  Icon(
                    imageVector = if (selected) tab.activeIcon else tab.inactiveIcon,
                    contentDescription = tab.label,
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
                    Icon(
                      imageVector = if (selected) tab.activeIcon else tab.inactiveIcon,
                      contentDescription = tab.label,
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

                  AppTab.TRAFFIC ->
                    com.example.ui.screens.TrafficScreen(
                      archives = archives,
                      logs = logs,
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
                    val syncingArtifacts by viewModel.isSyncingArtifacts.collectAsStateWithLifecycle()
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
                      onPickWatchFolder = { watchFolderLauncher.launch(null) },
                      onClearWatchFolder = viewModel::clearWatchFolder,
                      onPickOutputFolder = { outputFolderLauncher.launch(null) },
                      onSetUseAppCentral = viewModel::setUseAppCentralFolder,
                      onSetPollInterval = viewModel::setPollInterval,
                      onSetAutoExtract = viewModel::setAutoExtract,
                      onSetNotificationsEnabled = viewModel::setNotificationsEnabled,
                      onRequestNotificationPermission = requestNotifPermission,
                      onSendTestNotification = viewModel::sendTestNotification,
                      onSetMaxExtractSize = viewModel::setMaxExtractSizeMb,
                      onClearArchives = viewModel::clearAllArchives,
                      onClearLogs = viewModel::clearLogs,
                    )
                }
              }
            }
          }
        }

        // In-app floating Download Progress & Build Finished Install Confirmation popup
        DownloadProgressBarOverlay(
          downloadState = activeDownload,
          onDismiss = {
            viewModel.dismissDownloadPopup()
            currentTab = AppTab.ARCHIVES
          },
          modifier = Modifier.align(Alignment.BottomCenter),
        )
      }
    }
  }
}
