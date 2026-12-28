package com.example.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.engine.FormatUtils
import com.example.engine.TermuxApkBuilder
import com.example.ui.theme.LocalStatusColors
import com.example.web.LocalWebMirrorServer
import com.example.widget.AutoPipelineGlanceWidgetReceiver
import com.example.widget.BuildProgressGlanceWidgetReceiver
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine

private const val GITHUB_CREATE_TOKEN_URL =
  "https://github.com/settings/tokens/new?description=GitHub+Assistant+Android&scopes=repo"

private val POLL_OPTIONS = listOf(15 to "15s", 30 to "30s", 60 to "1m", 300 to "5m")
private val VARIANT_OPTIONS = listOf("" to "Auto", "debug" to "Debug", "release" to "Release")

@Composable
fun SettingsTab(
  state: ZipUiState,
  onSaveToken: (String) -> Unit,
  onToggleMonitor: () -> Unit,
  onSetAutoDownload: (Boolean) -> Unit,
  onSetAutoInstall: (Boolean) -> Unit,
  onSetPollInterval: (Int) -> Unit,
  onAddRepo: (String) -> Unit,
  onRemoveRepo: (String) -> Unit,
  onSetRepoVariant: (String, String) -> Unit,
  onSelectExportFolder: (Uri) -> Unit,
  onClearExportFolder: () -> Unit,
  onSetAutoPipelineEnabled: (Boolean) -> Unit,
  onOpenDownloadsAccess: () -> Unit,
  onTermuxPermissionResult: (Boolean) -> Unit,
  onSetTermuxInstallViaAdbEnabled: (Boolean) -> Unit = {},
  onToggleNotifications: (Boolean) -> Unit,
  onSendTestNotification: () -> Unit,
  onOpenInstallPermission: () -> Unit,
  onSetConfirmBeforeInstall: (Boolean) -> Unit,
  onSetWebDashboardEnabled: (Boolean) -> Unit,
  onShareWebShortcut: (String) -> Unit,
  onClearUsedZips: () -> Unit,
  onImportReposConf: (Uri) -> Unit,
  onExportReposConf: () -> Unit,
  onMessage: (String) -> Unit,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current

  var tokenInput by remember(state.widgetConfig.githubToken) {
    mutableStateOf(state.widgetConfig.githubToken)
  }
  var repoInput by remember { mutableStateOf("") }
  var showToken by remember { mutableStateOf(false) }
  var hasNotifPerm by remember { mutableStateOf(WidgetNotificationHelper.hasPermission(context)) }

  val importConfLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        onImportReposConf(uri)
      }
    }

  val exportFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) {
        onSelectExportFolder(uri)
      }
    }

  val termuxPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      onTermuxPermissionResult(granted)
    }

  val notifLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      hasNotifPerm = granted || WidgetNotificationHelper.hasPermission(context)
      onMessage(
        if (granted) "Notifications enabled"
        else "Notifications denied — enable in Android Settings",
      )
    }

  val pinWidget: () -> Unit = {
    WidgetSyncEngine.registerGeneratedPreview(context)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val mgr = AppWidgetManager.getInstance(context)
      val provider = ComponentName(context, BuildProgressGlanceWidgetReceiver::class.java)
      if (mgr.isRequestPinAppWidgetSupported) {
        val accepted = mgr.requestPinAppWidget(provider, null, null)
        if (!accepted) {
          onMessage("Long-press home screen → Widgets → Archive Watcher → Build Progress")
        }
      } else {
        onMessage("Long-press home screen → Widgets → Archive Watcher → Build Progress")
      }
    } else {
      onMessage("Long-press home screen → Widgets → Archive Watcher → Build Progress")
    }
  }

  val pinAutoPipelineWidget: () -> Unit = {
    WidgetSyncEngine.registerGeneratedPreview(context)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val mgr = AppWidgetManager.getInstance(context)
      val provider = ComponentName(context, AutoPipelineGlanceWidgetReceiver::class.java)
      if (mgr.isRequestPinAppWidgetSupported) {
        val accepted = mgr.requestPinAppWidget(provider, null, null)
        if (!accepted) {
          onMessage("Long-press home screen → Widgets → Archive Watcher → Auto Pipeline (1×1)")
        }
      } else {
        onMessage("Long-press home screen → Widgets → Archive Watcher → Auto Pipeline (1×1)")
      }
    } else {
      onMessage("Long-press home screen → Widgets → Archive Watcher → Auto Pipeline (1×1)")
    }
  }

  LazyColumn(
    modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = "CONFIGURATION",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = "Settings",
          style = MaterialTheme.typography.displaySmall,
          color = MaterialTheme.colorScheme.onBackground,
        )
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
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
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
                  context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_CREATE_TOKEN_URL)))
                }.onFailure { onMessage("No browser available") }
              },
              modifier = Modifier.height(48.dp).testTag("create_token_link"),
            ) {
              Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
              Spacer(modifier = Modifier.width(4.dp))
              Text("Create")
            }
          }

          Text(
            text = "Required by GitHub to download Actions APK artifacts and access private repos.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          OutlinedTextField(
            value = tokenInput,
            onValueChange = { tokenInput = it },
            label = { Text("Personal Access Token (repo / actions)") },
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
            onClick = { onSaveToken(tokenInput) },
            enabled = !state.isVerifyingToken,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("save_token_button"),
          ) {
            if (state.isVerifyingToken) {
              CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
              Spacer(modifier = Modifier.width(8.dp))
            }
            Text(if (state.isVerifyingToken) "Verifying…" else "Save & Verify Token")
          }

          state.tokenStatusMessage?.let { msg ->
            val ok = state.tokenStatusValid == true
            val color = if (ok) statusColors.success else statusColors.error
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Icon(
                imageVector = if (ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(16.dp),
              )
              Text(text = msg, style = MaterialTheme.typography.labelMedium, color = color)
            }
          }
        }
      }
    }

    // Shared Repo Sync Card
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
              imageVector = Icons.Outlined.FolderOpen,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Repos Config",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Import or export repos.conf for Archive Watcher and Termux.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
              onClick = { importConfLauncher.launch(arrayOf("*/*")) },
              modifier = Modifier.weight(1f).height(48.dp).testTag("import_repos_conf_button"),
            ) {
              Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Import", maxLines = 1)
            }
            OutlinedButton(
              onClick = onExportReposConf,
              modifier = Modifier.weight(1f).height(48.dp).testTag("export_repos_conf_button"),
            ) {
              Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Export", maxLines = 1)
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = repoInput,
              onValueChange = { repoInput = it },
              label = { Text("Add owner/repo") },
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

          state.widgetConfig.trackedRepos.forEach { slug ->
            val currentVariant = state.widgetConfig.repoVariantPrefs[slug.lowercase()].orEmpty()
            Column(
              modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Text(
                  text = slug,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                  modifier = Modifier.weight(1f),
                )
                IconButton(
                  onClick = { onRemoveRepo(slug) },
                  modifier = Modifier.testTag("remove_repo_$slug"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Remove $slug",
                    modifier = Modifier.size(18.dp),
                  )
                }
              }
              Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = "APK:",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                VARIANT_OPTIONS.forEach { (value, label) ->
                  val chipTagValue = value.ifBlank { "auto" }
                  FilterChip(
                    selected = currentVariant == value,
                    onClick = { onSetRepoVariant(slug, value) },
                    label = { Text(label) },
                    modifier = Modifier.testTag("repo_variant_${slug}_$chipTagValue"),
                  )
                }
              }
            }
          }
        }
      }
    }

    // Downloads & Auto Pipeline (Root /Download All-Files access + optional SAF subfolder)
    item {
      val autoPipelineEnabled = state.exportFolderConfig.autoPipelineEnabled
      val hasExportFolder = state.exportFolderConfig.treeUri.isNotBlank()
      val hasDownloadsAccess = state.exportFolderConfig.hasDownloadsAccess
      val termuxCfg = state.termuxConfig
      Surface(
        modifier = Modifier.fillMaxWidth().testTag("export_folder_settings_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.FolderZip,
              contentDescription = null,
              tint =
                if (autoPipelineEnabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "Downloads & Auto Pipeline",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  when {
                    !autoPipelineEnabled ->
                      "Paused — automatic .zip scanning & Termux builds are turned off"
                    hasDownloadsAccess && hasExportFolder ->
                      "Root /Download access granted + ${state.exportFolderConfig.folderLabel} · Catching Download/*.zip & subfolder .zips automatically"
                    hasDownloadsAccess ->
                      "Root /Download access granted · Catching Download/*.zip directly"
                    hasExportFolder ->
                      "${state.exportFolderConfig.folderLabel} · Grant All-Files access below to also catch .zips saved directly in Download/"
                    else ->
                      "Grant All-Files access to catch .zips saved directly in Download/, or choose an export subfolder (e.g. 'ai-studio')."
                  },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = autoPipelineEnabled,
              onCheckedChange = onSetAutoPipelineEnabled,
              modifier = Modifier.testTag("auto_pipeline_toggle"),
            )
          }

          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!hasDownloadsAccess) {
              Button(
                onClick = onOpenDownloadsAccess,
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("grant_downloads_access_button"),
              ) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Allow Root /Download Access", maxLines = 1)
              }
            } else {
              OutlinedButton(
                onClick = onOpenDownloadsAccess,
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("grant_downloads_access_button"),
              ) {
                Icon(Icons.Outlined.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Root /Download Access Granted", maxLines = 1)
              }
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
              onClick = { exportFolderLauncher.launch(TermuxApkBuilder.buildDownloadsInitialTreeUri()) },
              modifier = Modifier.weight(1f).height(48.dp).testTag("choose_export_folder_button"),
            ) {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(if (hasExportFolder) "Change Subfolder" else "Choose Subfolder", maxLines = 1)
            }
            if (hasExportFolder) {
              OutlinedButton(
                onClick = onClearExportFolder,
                modifier = Modifier.height(48.dp).testTag("clear_export_folder_button"),
              ) {
                Text("Clear", maxLines = 1)
              }
            }
          }

          if (termuxCfg.isTermuxInstalled && !termuxCfg.hasRunCommandPermission) {
            Button(
              onClick = { termuxPermissionLauncher.launch(TermuxApkBuilder.PERMISSION_RUN_COMMAND) },
              modifier = Modifier.fillMaxWidth().height(48.dp).testTag("allow_termux_automation_button"),
            ) {
              Text("Allow Termux Auto-Build", maxLines = 1)
            }
          } else if (!termuxCfg.isTermuxInstalled) {
            Text(
              text = "Install Termux to automatically build source-only .zips from Download.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (termuxCfg.isTermuxInstalled) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                  text = "Install via ADB (Termux)",
                  style = MaterialTheme.typography.titleSmall,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text =
                    if (termuxCfg.installViaAdbEnabled) {
                      "Reads & unzips AI Studio .zips, then runs adb install -r -d -t automatically (falls back if offline)"
                    } else {
                      "Disabled — hands built APK to Archive Watcher installer instead of ADB"
                    },
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = termuxCfg.installViaAdbEnabled,
                onCheckedChange = onSetTermuxInstallViaAdbEnabled,
                modifier = Modifier.testTag("termux_adb_install_toggle"),
              )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedButton(
                onClick = {
                  val cmd = TermuxApkBuilder.buildTermuxAdbSetupCommand()
                  val mgr = context.getSystemService(android.content.ClipboardManager::class.java)
                  mgr?.setPrimaryClip(android.content.ClipData.newPlainText("Termux ADB setup", cmd))
                  onMessage("Copied Termux ADB setup command — paste into Termux to pair Wireless Debugging")
                },
                modifier = Modifier.weight(1f).height(48.dp).testTag("copy_termux_adb_setup_button"),
              ) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Termux ADB Setup", maxLines = 1)
              }
              OutlinedButton(
                onClick = {
                  val targetDir = TermuxApkBuilder.resolveExportTargetDir(state.exportFolderConfig.treeUri)
                  val cmd = TermuxApkBuilder.buildKeystoreCheckCommand(targetDir)
                  val mgr = context.getSystemService(android.content.ClipboardManager::class.java)
                  mgr?.setPrimaryClip(android.content.ClipData.newPlainText("Termux keystore check", cmd))
                  onMessage("Copied Termux keystore check command (mirrors to ~/ArchiveWatcher_Keystore)")
                },
                modifier = Modifier.weight(1f).height(48.dp).testTag("copy_termux_keystore_cmd_button"),
              ) {
                Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Keystore Check", maxLines = 1)
              }
            }
          }
        }
      }
    }

    // Background Auto-Watch Card
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          val isAutoWatchActive = state.isMonitorRunning || state.widgetConfig.autoWatchEnabled
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Auto-Watch & Downloads",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  if (isAutoWatchActive) "Background auto-watch active"
                  else "Auto-watch off — syncs on open or tap",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            if (isAutoWatchActive) {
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
                Text("Start", maxLines = 1)
              }
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "Auto-download passing builds",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f),
            )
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
            Text(
              text = "Auto-install downloaded & built APKs",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f),
            )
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

    // Install Permission Card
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
              imageVector = Icons.Outlined.Security,
              contentDescription = null,
              tint = if (state.canInstallPackages) statusColors.success else statusColors.warning,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Package Installation",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  if (state.canInstallPackages) "Allowed — APKs open directly in Android Package Installer"
                  else "Not yet allowed — tap below to enable 'Install unknown apps'",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "Confirm before installing",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Off by default for hands-free updates; you only get notified when built and installed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = state.widgetConfig.confirmBeforeInstall,
              onCheckedChange = onSetConfirmBeforeInstall,
              modifier = Modifier.testTag("confirm_before_install_toggle"),
            )
          }
          OutlinedButton(
            onClick = onOpenInstallPermission,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_install_permission_button"),
          ) {
            Text(if (state.canInstallPackages) "Manage Install Permission" else "Allow Unknown App Installs")
          }
        }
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
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "Build Started, Complete & Installed",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Only sent while the app is closed (muted while open).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = state.widgetConfig.notificationsEnabled,
              onCheckedChange = onToggleNotifications,
              modifier = Modifier.testTag("notifications_toggle"),
            )
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              Button(
                onClick = { notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) },
                modifier = Modifier.weight(1f).height(48.dp).testTag("allow_notifications_button"),
              ) {
                Text("Allow Alerts", maxLines = 1)
              }
            }
            OutlinedButton(
              onClick = onSendTestNotification,
              modifier = Modifier.weight(1f).height(48.dp).testTag("test_notification_button"),
            ) {
              Text("Test Alert", maxLines = 1)
            }
          }
        }
      }
    }

    // Home Screen Widget Card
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
              imageVector = Icons.Outlined.Widgets,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
            Text(
              text = "Home Screen Widget",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
          }
          Text(
            text = "Pin the compact 1×1 Auto Pipeline button to move, build, and install new Download .zips in one tap, or add the Build Progress widget.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Button(
            onClick = pinAutoPipelineWidget,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("pin_auto_pipeline_widget_button"),
          ) {
            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Pin Auto Pipeline (1×1)", maxLines = 1)
          }
          FilledTonalButton(
            onClick = pinWidget,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("pin_widget_button"),
          ) {
            Icon(Icons.Outlined.Widgets, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Add Build Progress Widget", maxLines = 1)
          }
        }
      }
    }

    // PC Web Dashboard (ADB) Card
    item {
      val webEnabled = state.widgetConfig.webDashboardEnabled
      val port = state.webDashboardPort.takeIf { it > 0 } ?: LocalWebMirrorServer.DEFAULT_PORT
      val adbCmd = LocalWebMirrorServer.adbForwardCommand(port)
      val webUrl = LocalWebMirrorServer.dashboardUrl(port)
      Surface(
        modifier = Modifier.fillMaxWidth().testTag("web_dashboard_settings_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Laptop,
              contentDescription = null,
              tint =
                if (state.isWebDashboardRunning) statusColors.success
                else if (webEnabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "PC Web Dashboard (ADB)",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  when {
                    state.isWebDashboardRunning ->
                      "Listening on 127.0.0.1:$port · Open $webUrl on PC after forwarding"
                    webEnabled ->
                      "Starting local ADB mirror server on port $port…"
                    else ->
                      "Mirror live builds, Auto Pipeline & install controls in a PC browser via ADB"
                  },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = webEnabled,
              onCheckedChange = onSetWebDashboardEnabled,
              modifier = Modifier.testTag("web_dashboard_toggle"),
            )
          }

          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
          ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                text = adbCmd,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Stays forwarded while the ADB connection stays active; re-run after unplugging or rebooting, then open $webUrl.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }

          OutlinedButton(
            onClick = {
              val mgr = context.getSystemService(android.content.ClipboardManager::class.java)
              mgr?.setPrimaryClip(android.content.ClipData.newPlainText("ADB forward command", adbCmd))
              onMessage("Copied: $adbCmd")
            },
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("copy_adb_forward_button"),
          ) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Copy ADB Forward Command", maxLines = 1)
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            FilledTonalButton(
              onClick = { onShareWebShortcut("win") },
              modifier = Modifier.weight(1f).height(48.dp).testTag("share_win_shortcut_button"),
            ) {
              Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Windows .bat", maxLines = 1)
            }
            FilledTonalButton(
              onClick = { onShareWebShortcut("mac") },
              modifier = Modifier.weight(1f).height(48.dp).testTag("share_mac_shortcut_button"),
            ) {
              Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Mac .command", maxLines = 1)
            }
          }
        }
      }
    }

    // Cached Build Archives Card
    item {
      val totalZipBytes = remember(state.usedZips) { state.usedZips.sumOf { it.sizeBytes } }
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
              imageVector = Icons.Outlined.FolderZip,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Cached Artifact Archives",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  if (state.usedZips.isEmpty()) "0 cached archive(s) · Empty"
                  else "${state.usedZips.size} cached archive(s) · ${FormatUtils.formatBytes(totalZipBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          OutlinedButton(
            onClick = onClearUsedZips,
            enabled = state.usedZips.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_clear_used_zips_button"),
          ) {
            Icon(Icons.Outlined.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text =
                if (state.usedZips.isEmpty()) "No Cached Archives"
                else "Clear Cache (${FormatUtils.formatBytes(totalZipBytes)})",
              maxLines = 1,
            )
          }
        }
      }
    }
  }
}
