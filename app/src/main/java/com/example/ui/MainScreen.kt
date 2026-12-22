package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.widget.WidgetSyncEngine

private enum class AssistantTab(val label: String) {
  BUILDS("Builds"),
  SETTINGS("Settings"),
}

@Composable
fun MainScreen(viewModel: ZipAppViewModel) {
  val context = LocalContext.current
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val snackbarHostState = remember { SnackbarHostState() }
  var currentTab by rememberSaveable { mutableStateOf(AssistantTab.BUILDS) }

  BackHandler(enabled = currentTab != AssistantTab.BUILDS) {
    currentTab = AssistantTab.BUILDS
  }

  LaunchedEffect(Unit) {
    WidgetSyncEngine.registerGeneratedPreview(context)
    viewModel.snackbarEvents.collect { msg -> snackbarHostState.showSnackbar(msg) }
  }

  Scaffold(
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(snackbarHostState) },
    bottomBar = {
      NavigationBar(windowInsets = WindowInsets.navigationBars) {
        AssistantTab.entries.forEach { tab ->
          val selected = currentTab == tab
          NavigationBarItem(
            selected = selected,
            onClick = { currentTab = tab },
            modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}"),
            icon = {
              val iconVector =
                when (tab) {
                  AssistantTab.BUILDS -> if (selected) Icons.Filled.Build else Icons.Outlined.Build
                  AssistantTab.SETTINGS ->
                    if (selected) Icons.Filled.Settings else Icons.Outlined.Settings
                }
              val pendingCount =
                state.widgetSnapshot.readyToInstallCount + state.widgetSnapshot.readyToDownloadCount
              if (tab == AssistantTab.BUILDS && pendingCount > 0) {
                BadgedBox(
                  badge = {
                    Badge { Text("$pendingCount") }
                  },
                ) {
                  Icon(iconVector, contentDescription = tab.label)
                }
              } else {
                Icon(iconVector, contentDescription = tab.label)
              }
            },
            label = { Text(tab.label, maxLines = 1) },
          )
        }
      }
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      when (currentTab) {
        AssistantTab.BUILDS ->
          BuildsTab(
            state = state,
            onSyncNow = viewModel::refreshBuilds,
            onToggleMonitor = viewModel::toggleMonitor,
            onSetAutoDownload = viewModel::setAutoDownload,
            onSetAutoInstall = viewModel::setAutoInstall,
            onSetPollInterval = viewModel::setPollInterval,
            onAddRepo = viewModel::addTrackedRepo,
            onRemoveRepo = viewModel::removeTrackedRepo,
            onDownloadRepo = viewModel::downloadRepo,
            onInstallAllReady = viewModel::installAllReadyBuilds,
            onInstallApk = { file -> viewModel.installApkFile(file) },
            onOpenInstallPermission = viewModel::openInstallPermissionSettings,
            onRefreshLatestRepos = viewModel::loadLatestGitHubRepos,
            onMessage = viewModel::emitMessage,
          )

        AssistantTab.SETTINGS ->
          SettingsTab(
            state = state,
            onSaveToken = viewModel::saveAndVerifyToken,
            onToggleNotifications = viewModel::setNotificationsEnabled,
            onSendTestNotification = viewModel::sendTestNotification,
            onOpenInstallPermission = viewModel::openInstallPermissionSettings,
            onClearUsedZips = viewModel::clearUsedZips,
            onPullSharedRepos = viewModel::pullSharedRepos,
            onPushSharedRepos = viewModel::pushSharedRepos,
            onImportReposConf = viewModel::importReposConf,
            onExportReposConf = viewModel::exportReposConf,
            onShareWindowsScript = viewModel::shareWindowsScript,
            onMessage = viewModel::emitMessage,
          )
      }
    }
  }
}
