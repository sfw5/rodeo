package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.HelpOutline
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
import androidx.compose.material3.SnackbarDuration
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.engine.FormatUtils
import com.example.engine.TermuxApkBuilder
import com.example.ui.theme.LocalStatusColors
import com.example.widget.InstallSource
import com.example.widget.WidgetNotificationHelper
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
    viewModel.snackbarEvents.collect { msg ->
      snackbarHostState.currentSnackbarData?.dismiss()
      snackbarHostState.showSnackbar(message = msg, duration = SnackbarDuration.Short)
    }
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

  LaunchedEffect(Unit) {
    viewModel.openBuildsTabEvents.collect {
      currentTab = AssistantTab.BUILDS
    }
  }

  Scaffold(
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(snackbarHostState) },
    bottomBar = {
      val trackedSet =
        remember(state.widgetConfig.trackedRepos) {
          state.widgetConfig.trackedRepos.map { it.lowercase() }.toSet()
        }
      val scopedRepos =
        remember(state.widgetSnapshot.repos, trackedSet) {
          if (trackedSet.isNotEmpty()) {
            state.widgetSnapshot.repos.filter { it.repoSlug.lowercase() in trackedSet }
          } else {
            state.widgetSnapshot.repos
          }
        }
      val badgeSummary =
        remember(scopedRepos, state.termuxRecentJobs, state.queuedTermuxBuildCount) {
          WidgetNotificationHelper.computeBadgeSummary(
            repos = scopedRepos,
            termuxRecentJobs = state.termuxRecentJobs,
            queuedTermuxBuildCount = state.queuedTermuxBuildCount,
          )
        }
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
              if (tab == AssistantTab.BUILDS && badgeSummary.totalCount > 0) {
                val badgeLabel =
                  if (badgeSummary.totalCount > 99) "99+" else "${badgeSummary.totalCount}"
                val badgeDesc =
                  buildList {
                    if (badgeSummary.newBuildsCount > 0) add("${badgeSummary.newBuildsCount} new builds")
                    if (badgeSummary.downloadsCount > 0) add("${badgeSummary.downloadsCount} downloads")
                    if (badgeSummary.installsCount > 0) add("${badgeSummary.installsCount} installs")
                  }.joinToString(", ")
                BadgedBox(
                  badge = {
                    Badge(
                      containerColor =
                        if (badgeSummary.readyCount > 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary,
                      contentColor =
                        if (badgeSummary.readyCount > 0) MaterialTheme.colorScheme.onError
                        else MaterialTheme.colorScheme.onPrimary,
                      modifier =
                        Modifier.testTag("builds_tab_notification_dot")
                          .semantics { contentDescription = badgeDesc },
                    ) {
                      Text(badgeLabel)
                    }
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
            onDismissBuildStarted = viewModel::dismissBuildStartedBanner,
            onClearBuildActivities = viewModel::clearBuildActivities,
            onOpenInstalledVia = viewModel::openInstalledViaDialog,
            onOpenInstalledViaConfirmation = viewModel::openInstalledViaConfirmationDialog,
            onExtractAndBuildZip = viewModel::extractAndBuildPickedZip,
            onInstallPickedApk = viewModel::installPickedApkUri,
            onTermuxPermissionResult = viewModel::onTermuxPermissionResult,
            onOpenTermux = { viewModel.openTermuxApp(context) },
            onOpenDownloadsAccess = viewModel::openDownloadsAllFilesAccess,
            onOpenSettings = { currentTab = AssistantTab.SETTINGS },
            onMessage = viewModel::emitMessage,
            onCancelBuildOrDownload = viewModel::cancelBuildOrDownload,
            onCancelTermuxBuild = { viewModel.cancelActiveTermuxBuild(false) },
            onDeleteTermuxJob = viewModel::deleteTermuxJob,
            onCancelInstallAll = viewModel::cancelInstallAll,
            onDeleteArtificialZipInstalls = viewModel::deleteArtificialZipInstalls,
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
            onSetAutoPipelineEnabled = viewModel::setAutoPipelineEnabled,
            onOpenDownloadsAccess = viewModel::openDownloadsAllFilesAccess,
            onTermuxPermissionResult = viewModel::onTermuxPermissionResult,
            onToggleNotifications = viewModel::setNotificationsEnabled,
            onSendTestNotification = viewModel::sendTestNotification,
            onOpenInstallPermission = viewModel::openInstallPermissionSettings,
            onSetConfirmBeforeInstall = viewModel::setConfirmBeforeInstall,
            onSetWebDashboardEnabled = viewModel::setWebDashboardEnabled,
            onShareWebShortcut = viewModel::shareWebShortcut,
            onClearUsedZips = viewModel::clearUsedZips,
            onDeleteArtificialZipInstalls = viewModel::deleteArtificialZipInstalls,
            onImportReposConf = viewModel::importReposConf,
            onExportReposConf = viewModel::exportReposConf,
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
            if (pending.installSource != InstallSource.UNKNOWN) {
              Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.testTag("install_confirm_source_badge"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  Icon(
                    imageVector =
                      if (pending.installSource == InstallSource.GITHUB) Icons.Outlined.CloudDownload
                      else Icons.Outlined.FolderZip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(16.dp),
                  )
                  Text(
                    text = "Source: ${pending.installSource.label}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                  )
                }
              }
            }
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
            val confirmTimestamps =
              buildList {
                if (info.apkBuiltAtMs > 0L) {
                  val builtLabel = if (info.isUpdate) "Update built" else "Built"
                  add("$builtLabel: ${FormatUtils.formatInstallTimestamp(info.apkBuiltAtMs)}")
                }
                if (info.isUpdate && info.installedAtMs > 0L) {
                  add("Last install: ${FormatUtils.formatInstallTimestamp(info.installedAtMs)}")
                }
              }.joinToString(" · ")
            if (confirmTimestamps.isNotBlank()) {
              Text(
                text = confirmTimestamps,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("install_confirm_timestamps"),
              )
            }
            val shaLine =
              when {
                info.isUpdate && info.installedSha256Prefix.isNotBlank() && info.apkSha256Prefix.isNotBlank() ->
                  "APK SHA-256: ${info.installedSha256Prefix} → ${info.apkSha256Prefix}"
                info.apkSha256Prefix.isNotBlank() ->
                  "APK SHA-256: ${info.apkSha256Prefix}"
                else -> ""
              }
            if (shaLine.isNotBlank()) {
              Text(
                text = shaLine,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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

    state.installedViaDialog?.let { via ->
      val statusColors = LocalStatusColors.current
      val sourceIcon =
        when (via.source) {
          InstallSource.GITHUB -> Icons.Outlined.CloudDownload
          InstallSource.EXPORTS -> Icons.Outlined.FolderZip
          InstallSource.UNKNOWN -> Icons.Outlined.HelpOutline
        }
      val sourceBg =
        when (via.source) {
          InstallSource.GITHUB -> MaterialTheme.colorScheme.primaryContainer
          InstallSource.EXPORTS -> statusColors.successContainer
          InstallSource.UNKNOWN -> MaterialTheme.colorScheme.surfaceVariant
        }
      val sourceFg =
        when (via.source) {
          InstallSource.GITHUB -> MaterialTheme.colorScheme.onPrimaryContainer
          InstallSource.EXPORTS -> statusColors.success
          InstallSource.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
        }
      val sourceSubtitle =
        when (via.source) {
          InstallSource.GITHUB -> "Installed from a GitHub Actions workflow artifact"
          InstallSource.EXPORTS -> "Installed from an AI Studio export .zip / Termux build"
          InstallSource.UNKNOWN -> "Installed outside Archive Watcher or before source tracking"
        }
      val launchIntent =
        remember(via.packageName) {
          via.packageName.takeIf { it.isNotBlank() }?.let { pkg ->
            runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
          }
        }
      AlertDialog(
        onDismissRequest = viewModel::dismissInstalledViaDialog,
        modifier = Modifier.testTag("installed_via_dialog"),
        title = { Text("Installed Via") },
        text = {
          Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Surface(
              modifier = Modifier.fillMaxWidth().testTag("installed_via_source_badge"),
              shape = MaterialTheme.shapes.medium,
              color = sourceBg,
            ) {
              Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Icon(
                  imageVector = sourceIcon,
                  contentDescription = null,
                  tint = sourceFg,
                  modifier = Modifier.size(26.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                  Text(
                    text = via.source.label,
                    style = MaterialTheme.typography.titleMedium,
                    color = sourceFg,
                  )
                  Text(
                    text = sourceSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                text = via.displayName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              if (via.packageName.isNotBlank()) {
                Text(
                  text = via.packageName,
                  style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              val versionSummary =
                when {
                  via.versionName.isNotBlank() && via.versionCode > 0L -> "Version v${via.versionName} (${via.versionCode})"
                  via.versionName.isNotBlank() -> "Version v${via.versionName}"
                  via.versionCode > 0L -> "Version code ${via.versionCode}"
                  else -> ""
                }
              if (versionSummary.isNotBlank()) {
                Text(
                  text = versionSummary,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                )
              }
              if (via.source == InstallSource.GITHUB && via.runNumber > 0) {
                Text(
                  text = "GitHub Workflow Run #${via.runNumber}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              if (via.apkFileName.isNotBlank()) {
                Text(
                  text = "APK: ${via.apkFileName}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              if (via.installedAtMs > 0L) {
                Text(
                  text = "Installed ${FormatUtils.formatInstallTimestamp(via.installedAtMs)}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              if (via.apkSha256.length >= 12) {
                Text(
                  text = "SHA-256: ${via.apkSha256.take(12).uppercase()}",
                  style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        },
        dismissButton =
          if (launchIntent != null) {
            {
              TextButton(
                onClick = {
                  viewModel.dismissInstalledViaDialog()
                  runCatching { context.startActivity(launchIntent) }
                    .onFailure { viewModel.emitMessage("Could not open ${via.packageName}") }
                },
                modifier = Modifier.height(48.dp).testTag("installed_via_open_button"),
              ) {
                Text("Open App")
              }
            }
          } else {
            null
          },
        confirmButton = {
          Button(
            onClick = viewModel::dismissInstalledViaDialog,
            modifier = Modifier.height(48.dp).testTag("installed_via_done_button"),
          ) {
            Text("Done")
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
  }
}
