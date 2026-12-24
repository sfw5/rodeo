package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.engine.FormatUtils
import com.example.engine.TermuxApkBuilder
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

  val termuxPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      viewModel.onTermuxPermissionResult(granted)
    }

  BackHandler(enabled = currentTab != AssistantTab.BUILDS) {
    currentTab = AssistantTab.BUILDS
  }

  LaunchedEffect(Unit) {
    WidgetSyncEngine.registerGeneratedPreview(context)
    viewModel.snackbarEvents.collect { msg -> snackbarHostState.showSnackbar(msg) }
  }

  LaunchedEffect(Unit) {
    viewModel.requestTermuxPermissionEvents.collect {
      termuxPermissionLauncher.launch(TermuxApkBuilder.PERMISSION_RUN_COMMAND)
    }
  }

  LaunchedEffect(Unit) {
    viewModel.openSettingsTabEvents.collect {
      currentTab = AssistantTab.SETTINGS
    }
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
            onExtractAndBuildZip = viewModel::extractAndBuildPickedZip,
            onInstallPickedApk = viewModel::installPickedApkUri,
            onTermuxPermissionResult = viewModel::onTermuxPermissionResult,
            onOpenTermux = viewModel::openTermuxApp,
            onOpenDownloadsAccess = viewModel::openDownloadsAllFilesAccess,
            onShowTermuxCommand = viewModel::showTermuxJobCommand,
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
            onOpenDownloadsAccess = viewModel::openDownloadsAllFilesAccess,
            onTermuxPermissionResult = viewModel::onTermuxPermissionResult,
            onToggleNotifications = viewModel::setNotificationsEnabled,
            onSendTestNotification = viewModel::sendTestNotification,
            onOpenInstallPermission = viewModel::openInstallPermissionSettings,
            onSetConfirmBeforeInstall = viewModel::setConfirmBeforeInstall,
            onClearUsedZips = viewModel::clearUsedZips,
            onImportReposConf = viewModel::importReposConf,
            onExportReposConf = viewModel::exportReposConf,
            onShareWindowsScript = viewModel::shareWindowsScript,
            onMessage = viewModel::emitMessage,
          )
      }
    }

    state.pendingInstallConfirmation?.let { pending ->
      val info = pending.info
      val sizeLabel = if (info.fileSizeBytes > 0L) FormatUtils.formatBytes(info.fileSizeBytes) else ""
      val versionLine =
        when {
          info.isUpdate && info.installedVersionName.isNotBlank() && info.newVersionName.isNotBlank() ->
            "Installed v${info.installedVersionName} (${info.installedVersionCode}) → New v${info.newVersionName} (${info.newVersionCode})"
          info.newVersionName.isNotBlank() ->
            "Version v${info.newVersionName} (${info.newVersionCode})"
          info.newVersionCode > 0L ->
            "Version code ${info.newVersionCode}"
          else -> ""
        }
      val certStatusLine =
        when {
          info.isUpdate && !info.signaturesMatch ->
            "Warning: Signing certificate differs (${info.installedCertPrefix} vs ${info.apkCertPrefix}) — uninstalling the existing app may be required."
          info.isUpdate && info.apkCertPrefix.isNotBlank() ->
            "Signing key matches installed app (${info.apkCertPrefix})"
          info.apkCertPrefix.isNotBlank() ->
            "Signing key ${info.apkCertPrefix}"
          else -> ""
        }
      AlertDialog(
        onDismissRequest = viewModel::dismissPendingInstallConfirmation,
        modifier = Modifier.testTag("install_confirm_dialog"),
        title = {
          Text(if (info.isUpdate) "Confirm App Update" else "Confirm App Install")
        },
        text = {
          Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = info.displayLabel,
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            if (info.packageName.isNotBlank()) {
              Text(
                text = info.packageName,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            if (versionLine.isNotBlank()) {
              Text(
                text = versionLine,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
            val metaLine = listOfNotNull(sizeLabel.takeIf { it.isNotBlank() }, info.apkFile.name).joinToString(" · ")
            if (metaLine.isNotBlank()) {
              Text(
                text = metaLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            if (certStatusLine.isNotBlank()) {
              Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
                color =
                  if (info.isUpdate && !info.signaturesMatch) MaterialTheme.colorScheme.errorContainer
                  else MaterialTheme.colorScheme.surfaceVariant,
              ) {
                Text(
                  text = certStatusLine,
                  style = MaterialTheme.typography.bodySmall,
                  color =
                    if (info.isUpdate && !info.signaturesMatch) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.padding(10.dp),
                )
              }
            }
            if (pending.queuedRemainingCount > 0) {
              Text(
                text = "${pending.queuedRemainingCount} more APK(s) queued after this one",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            }
          }
        },
        dismissButton = {
          TextButton(
            onClick = viewModel::dismissPendingInstallConfirmation,
            modifier = Modifier.height(48.dp).testTag("install_confirm_cancel_button"),
          ) {
            Text(if (pending.queuedRemainingCount > 0) "Skip" else "Cancel")
          }
        },
        confirmButton = {
          Button(
            onClick = viewModel::confirmPendingInstall,
            modifier = Modifier.height(48.dp).testTag("install_confirm_proceed_button"),
          ) {
            Text(if (info.isUpdate) "Confirm & Update" else "Confirm & Install")
          }
        },
      )
    }

    state.pendingSignatureMismatch?.let { mismatch ->
      val isSelf = mismatch.packageName == context.packageName
      val switchTargetLabel =
        mismatch.variantSwitchTarget?.replaceFirstChar { it.uppercase() }
      val keySummary =
        if (mismatch.installedCertPrefix.isNotBlank() && mismatch.apkCertPrefix.isNotBlank()) {
          "\n\nInstalled key: ${mismatch.installedCertPrefix}\nNew APK key: ${mismatch.apkCertPrefix}"
        } else {
          ""
        }
      val rotatingKeyWarning =
        if (mismatch.previousSeenApkCertPrefix.isNotBlank()) {
          "\n\nConfirmed: CI builds for ${mismatch.repoSlug} are getting a different signing key each run (previous build: ${mismatch.previousSeenApkCertPrefix} → latest: ${mismatch.apkCertPrefix}). Commit debug.keystore.base64 or add a DEBUG_KEYSTORE_BASE64 secret in that repo."
        } else {
          ""
        }
      val retryNote =
        if (mismatch.previousAttemptFailed) {
          "\n\nA previous uninstall/reinstall attempt still collided (often caused by another user/Work Profile copy, or switching between Debug and Release builds). Check App Info or switch build variant."
        } else {
          ""
        }
      val selfWarning =
        if (isSelf) {
          "\n\nNote: This is Archive Watcher itself. Android stops this app and clears its data on uninstall, so copy your GitHub token first and reinstall the new APK manually."
        } else {
          "\n\nAndroid requires uninstalling the old copy once to switch signing keys (its old app data will be cleared). Afterward, Archive Watcher will install the new APK automatically."
        }
      AlertDialog(
        onDismissRequest = viewModel::dismissSignatureMismatch,
        title = { Text("Different Signing Key") },
        text = {
          Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              "${mismatch.repoSlug} (${mismatch.packageName}) is currently installed with a different signing certificate.$keySummary$rotatingKeyWarning$retryNote$selfWarning",
              style = MaterialTheme.typography.bodyMedium,
            )
            if (!isSelf) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                if (switchTargetLabel != null) {
                  OutlinedButton(
                    onClick = viewModel::switchVariantFromMismatch,
                    modifier = Modifier.weight(1f).height(48.dp).testTag("signature_mismatch_switch_variant_button"),
                  ) {
                    Text("Switch to $switchTargetLabel", maxLines = 1)
                  }
                }
                OutlinedButton(
                  onClick = viewModel::openMismatchAppInfo,
                  modifier = Modifier.weight(1f).height(48.dp).testTag("signature_mismatch_app_info_button"),
                ) {
                  Text("App Info", maxLines = 1)
                }
              }
              OutlinedButton(
                onClick = {
                  val snippet = TermuxApkBuilder.buildCiKeystoreFixSnippet(mismatch.repoSlug)
                  val mgr = context.getSystemService(ClipboardManager::class.java)
                  mgr?.setPrimaryClip(ClipData.newPlainText("CI keystore fix", snippet))
                  viewModel.emitMessage("Copied keystore setup & CI workflow fix for ${mismatch.repoSlug}")
                },
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("signature_mismatch_copy_key_fix_button"),
              ) {
                Text("Copy CI Keystore Fix", maxLines = 1)
              }
            }
          }
        },
        dismissButton = {
          TextButton(
            onClick = viewModel::dismissSignatureMismatch,
            modifier = Modifier.height(48.dp).testTag("signature_mismatch_cancel_button"),
          ) {
            Text("Cancel")
          }
        },
        confirmButton = {
          Button(
            onClick = viewModel::confirmUninstallAndReinstall,
            modifier = Modifier.height(48.dp).testTag("signature_mismatch_uninstall_button"),
          ) {
            Text(if (isSelf) "Uninstall" else "Uninstall & Reinstall")
          }
        },
      )
    }

    state.pendingTermuxPrompt?.let { prompt ->
      AlertDialog(
        onDismissRequest = viewModel::dismissTermuxPrompt,
        title = { Text(prompt.title) },
        text = {
          Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
              text = prompt.message,
              style = MaterialTheme.typography.bodyMedium,
            )
            Surface(
              modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
              shape = MaterialTheme.shapes.small,
              color = MaterialTheme.colorScheme.surfaceVariant,
              border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
              Text(
                text = prompt.command,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                  Modifier
                    .padding(10.dp)
                    .horizontalScroll(rememberScrollState()),
              )
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedButton(
                onClick = {
                  val mgr = context.getSystemService(ClipboardManager::class.java)
                  mgr?.setPrimaryClip(ClipData.newPlainText("Termux command", prompt.command))
                  viewModel.emitMessage("Copied Termux command")
                },
                modifier = Modifier.weight(1f).height(48.dp).testTag("termux_prompt_copy_button"),
              ) {
                Text("Copy Cmd", maxLines = 1)
              }
              OutlinedButton(
                onClick = {
                  val mgr = context.getSystemService(ClipboardManager::class.java)
                  mgr?.setPrimaryClip(
                    ClipData.newPlainText("Termux setup", TermuxApkBuilder.buildSetupCommand()),
                  )
                  viewModel.emitMessage("Copied one-time Termux setup command")
                },
                modifier = Modifier.weight(1f).height(48.dp).testTag("termux_prompt_copy_setup_button"),
              ) {
                Text("Copy Setup", maxLines = 1)
              }
              if (prompt.needsPermissionRequest) {
                OutlinedButton(
                  onClick = { termuxPermissionLauncher.launch(TermuxApkBuilder.PERMISSION_RUN_COMMAND) },
                  modifier = Modifier.weight(1f).height(48.dp).testTag("termux_prompt_permission_button"),
                ) {
                  Text("Allow", maxLines = 1)
                }
              }
            }
          }
        },
        dismissButton = {
          TextButton(
            onClick = viewModel::dismissTermuxPrompt,
            modifier = Modifier.height(48.dp).testTag("termux_prompt_close_button"),
          ) {
            Text("Close")
          }
        },
        confirmButton = {
          Button(
            onClick = {
              viewModel.dismissTermuxPrompt()
              viewModel.openTermuxApp()
            },
            modifier = Modifier.height(48.dp).testTag("termux_prompt_open_button"),
          ) {
            Text("Open Termux", maxLines = 1)
          }
        },
      )
    }
  }
}
