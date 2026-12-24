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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
            onDownloadRepo = viewModel::downloadRepo,
            onInstallAllReady = viewModel::installAllReadyBuilds,
            onInstallApk = { file -> viewModel.installApkFile(file) },
            onOpenInstallPermission = viewModel::openInstallPermissionSettings,
            onDismissInstallConfirmation = viewModel::dismissInstallConfirmation,
            onScanExportFolderNow = { viewModel.scanExportFolderNow(forceRescan = true) },
            onOpenSettings = { currentTab = AssistantTab.SETTINGS },
            onMessage = viewModel::emitMessage,
          )

        AssistantTab.SETTINGS ->
          SettingsTab(
            state = state,
            onSaveToken = viewModel::saveAndVerifyToken,
            onToggleMonitor = viewModel::toggleMonitor,
            onSetAutoDownload = viewModel::setAutoDownload,
            onSetAutoInstall = viewModel::setAutoInstall,
            onSetPollInterval = viewModel::setPollInterval,
            onAddRepo = viewModel::addTrackedRepo,
            onRemoveRepo = viewModel::removeTrackedRepo,
            onSetRepoVariant = viewModel::setRepoVariantPreference,
            onSelectExportFolder = viewModel::selectExportFolder,
            onClearExportFolder = viewModel::clearExportFolder,
            onSetAutoInstallExportZips = viewModel::setAutoInstallExportZips,
            onSetMoveZipsBeforeInstall = viewModel::setMoveZipsBeforeInstall,
            onSelectMoveDestFolder = viewModel::selectMoveDestFolder,
            onClearMoveDestFolder = viewModel::clearMoveDestFolder,
            onScanExportFolderNow = { viewModel.scanExportFolderNow(forceRescan = true) },
            onToggleNotifications = viewModel::setNotificationsEnabled,
            onSendTestNotification = viewModel::sendTestNotification,
            onOpenInstallPermission = viewModel::openInstallPermissionSettings,
            onClearUsedZips = viewModel::clearUsedZips,
            onImportReposConf = viewModel::importReposConf,
            onExportReposConf = viewModel::exportReposConf,
            onShareWindowsScript = viewModel::shareWindowsScript,
            onMessage = viewModel::emitMessage,
          )
      }
    }

    state.pendingSignatureMismatch?.let { mismatch ->
      val isSelf = mismatch.packageName == context.packageName
      val keySummary =
        if (mismatch.installedCertPrefix.isNotBlank() && mismatch.apkCertPrefix.isNotBlank()) {
          "\n\nInstalled key: ${mismatch.installedCertPrefix}\nNew APK key: ${mismatch.apkCertPrefix}"
        } else {
          ""
        }
      val selfWarning =
        if (isSelf) {
          "\n\nNote: This is Archive Watcher itself. Android stops this app and clears its data on uninstall, so copy your GitHub token first and reinstall the new APK manually."
        } else {
          "\n\nAndroid requires uninstalling the old copy once to switch signing keys (its old app data will be cleared). Afterward, Archive Watcher will install the new APK automatically. If the new APK key keeps changing on every build, pin a fixed keystore in that repo's CI workflow."
        }
      AlertDialog(
        onDismissRequest = viewModel::dismissSignatureMismatch,
        title = { Text("Different Signing Key") },
        text = {
          Text(
            "${mismatch.repoSlug} (${mismatch.packageName}) is currently installed with a different signing certificate.$keySummary$selfWarning",
          )
        },
        dismissButton = {
          TextButton(
            onClick = viewModel::dismissSignatureMismatch,
            modifier = Modifier.testTag("signature_mismatch_cancel_button"),
          ) {
            Text("Cancel")
          }
        },
        confirmButton = {
          Button(
            onClick = viewModel::confirmUninstallAndReinstall,
            modifier = Modifier.testTag("signature_mismatch_uninstall_button"),
          ) {
            Text(if (isSelf) "Uninstall" else "Uninstall & Reinstall")
          }
        },
      )
    }
  }
}
