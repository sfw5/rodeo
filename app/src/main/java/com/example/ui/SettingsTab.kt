package com.example.ui

import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material.icons.outlined.LaptopWindows
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import com.example.widget.BuildProgressGlanceWidgetReceiver
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine

private const val GITHUB_CREATE_TOKEN_URL =
  "https://github.com/settings/tokens/new?description=GitHub+Assistant+Android&scopes=repo"

private val POLL_OPTIONS = listOf(15 to "15s", 30 to "30s", 60 to "1m", 300 to "5m")
private val VARIANT_OPTIONS = listOf("" to "Auto", "debug" to "Debug", "release" to "Release")
private val TERMUX_VARIANTS = listOf("debug" to "Debug", "release" to "Release")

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
  onSetAutoInstallExportZips: (Boolean) -> Unit,
  onSetMoveZipsBeforeInstall: (Boolean) -> Unit,
  onSelectMoveDestFolder: (Uri) -> Unit,
  onClearMoveDestFolder: () -> Unit,
  onScanExportFolderNow: () -> Unit,
  onSetAutoBuildSourceZips: (Boolean) -> Unit,
  onSetTermuxBuildVariant: (String) -> Unit,
  onOpenTermux: () -> Unit,
  onShareTermuxScript: () -> Unit,
  onSyncDownloadsViaTermux: (Boolean) -> Unit,
  onShareDownloadsWatcher: () -> Unit,
  onExtractAndBuildZip: (Uri) -> Unit,
  onToggleNotifications: (Boolean) -> Unit,
  onSendTestNotification: () -> Unit,
  onOpenInstallPermission: () -> Unit,
  onClearUsedZips: () -> Unit,
  onImportReposConf: (Uri) -> Unit,
  onExportReposConf: () -> Unit,
  onShareWindowsScript: () -> Unit,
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

  val pickBuildZipLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        onExtractAndBuildZip(uri)
      }
    }

  val exportFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) {
        onSelectExportFolder(uri)
      }
    }

  val moveDestFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) {
        onSelectMoveDestFolder(uri)
      }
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

    // Shared Repo Sync & Windows Companion Card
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
              imageVector = Icons.Outlined.LaptopWindows,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Repos Config & Windows",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Import or export repos.conf for Archive Watcher, Windows, and Termux.",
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

          OutlinedButton(
            onClick = onShareWindowsScript,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("share_windows_script_button"),
          ) {
            Icon(Icons.Outlined.LaptopWindows, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Share Windows-APK-Manager.ps1", maxLines = 1)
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

    // AI Studio Export Folder (.zip Auto-Install) Card
    item {
      val hasExportFolder = state.exportFolderConfig.treeUri.isNotBlank()
      Surface(
        modifier = Modifier.fillMaxWidth().testTag("export_folder_settings_card"),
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
                text = "AI Studio Export Folder",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  if (hasExportFolder) {
                    "Folder: ${state.exportFolderConfig.folderLabel}"
                  } else {
                    "Android blocks selecting the root Downloads folder directly. Tap Choose Subfolder, create a folder inside Downloads (e.g. 'ai-studio') and tap Use this folder—or use Build .zip directly on files in Downloads."
                  },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
              onClick = { exportFolderLauncher.launch(TermuxApkBuilder.buildDownloadsInitialTreeUri()) },
              modifier = Modifier.weight(1f).height(48.dp).testTag("choose_export_folder_button"),
            ) {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(if (hasExportFolder) "Change Folder" else "Choose Subfolder", maxLines = 1)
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

          if (hasExportFolder) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = "Auto-install new .zip exports",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
              )
              Switch(
                checked = state.exportFolderConfig.autoInstallEnabled,
                onCheckedChange = onSetAutoInstallExportZips,
                modifier = Modifier.testTag("auto_install_export_zips_toggle"),
              )
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                  text = "Move .zips before installing",
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Moves to: ${state.exportFolderConfig.moveDestFolderLabel}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              Switch(
                checked = state.exportFolderConfig.moveZipsBeforeInstall,
                onCheckedChange = onSetMoveZipsBeforeInstall,
                modifier = Modifier.testTag("move_export_zips_toggle"),
              )
            }

            if (state.exportFolderConfig.moveZipsBeforeInstall) {
              Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                  onClick = { moveDestFolderLauncher.launch(null) },
                  modifier = Modifier.weight(1f).height(48.dp).testTag("choose_move_dest_folder_button"),
                ) {
                  Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text(
                    text =
                      if (state.exportFolderConfig.moveDestTreeUri.isNotBlank()) "Change Move Folder"
                      else "Pick Custom Move Folder",
                    maxLines = 1,
                  )
                }
                if (state.exportFolderConfig.moveDestTreeUri.isNotBlank()) {
                  OutlinedButton(
                    onClick = onClearMoveDestFolder,
                    modifier = Modifier.height(48.dp).testTag("reset_move_dest_folder_button"),
                  ) {
                    Text("Default", maxLines = 1)
                  }
                }
              }
            }

            OutlinedButton(
              onClick = onScanExportFolderNow,
              enabled = !state.isScanningExportFolder,
              modifier = Modifier.fillMaxWidth().height(48.dp).testTag("scan_export_folder_button"),
            ) {
              if (state.isScanningExportFolder) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Scanning .zip files…", maxLines = 1)
              } else {
                Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Scan Export Folder Now", maxLines = 1)
              }
            }

            state.lastExportScanStatus?.let { status ->
              Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("export_folder_scan_status"),
              )
            }
          }
        }
      }
    }

    // Termux Auto-Build (Source .zips) Card
    item {
      val termuxCfg = state.termuxConfig
      val statusLine =
        when {
          !termuxCfg.isTermuxInstalled -> "Termux not installed · install Termux to auto-build source .zips"
          !termuxCfg.hasRunCommandPermission -> "Termux installed · RUN_COMMAND permission pending"
          else -> "Termux ready · reuses persistent keystore (~/.archivewatcher)"
        }
      Surface(
        modifier = Modifier.fillMaxWidth().testTag("termux_settings_card"),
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
              imageVector = Icons.Outlined.Terminal,
              contentDescription = null,
              tint =
                if (termuxCfg.isTermuxInstalled) MaterialTheme.colorScheme.primary
                else statusColors.warning,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Termux Auto-Build (Source .zips)",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = statusLine,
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
            Text(
              text = "Auto-build source .zips in Termux",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f),
            )
            Switch(
              checked = termuxCfg.autoBuildSourceZipsEnabled,
              onCheckedChange = onSetAutoBuildSourceZips,
              modifier = Modifier.testTag("termux_auto_build_toggle"),
            )
          }

          Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "BUILD:",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TERMUX_VARIANTS.forEach { (value, label) ->
              FilterChip(
                selected = termuxCfg.buildVariant == value,
                onClick = { onSetTermuxBuildVariant(value) },
                label = { Text(label) },
                modifier = Modifier.testTag("termux_variant_$value"),
              )
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
              onClick = {
                pickBuildZipLauncher.launch(
                  arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*"),
                )
              },
              enabled = !state.isExtractingPickedZip,
              modifier = Modifier.weight(1f).height(48.dp).testTag("termux_pick_zip_button"),
            ) {
              if (state.isExtractingPickedZip) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Extracting…", maxLines = 1)
              } else {
                Icon(Icons.Outlined.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Extract & Build .zip", maxLines = 1)
              }
            }
            OutlinedButton(
              onClick = onOpenTermux,
              modifier = Modifier.height(48.dp).testTag("open_termux_button"),
            ) {
              Icon(Icons.Outlined.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Termux", maxLines = 1)
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
              onClick = { onSyncDownloadsViaTermux(false) },
              modifier = Modifier.weight(1f).height(48.dp).testTag("sync_downloads_termux_button"),
            ) {
              Text("Move DL .zips", maxLines = 1)
            }
            OutlinedButton(
              onClick = { onSyncDownloadsViaTermux(true) },
              modifier = Modifier.weight(1f).height(48.dp).testTag("watch_downloads_termux_button"),
            ) {
              Text("Watch DL Loop", maxLines = 1)
            }
          }

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
              onClick = {
                val setupCmd = TermuxApkBuilder.buildSetupCommand()
                val mgr = context.getSystemService(ClipboardManager::class.java)
                mgr?.setPrimaryClip(ClipData.newPlainText("Termux setup command", setupCmd))
                onMessage("Copied Termux setup command — paste into Termux once")
              },
              modifier = Modifier.weight(1f).height(48.dp).testTag("copy_termux_setup_button"),
            ) {
              Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Copy Setup", maxLines = 1)
            }
            OutlinedButton(
              onClick = onShareTermuxScript,
              modifier = Modifier.weight(1f).height(48.dp).testTag("share_termux_script_button"),
            ) {
              Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Build Script", maxLines = 1)
            }
            OutlinedButton(
              onClick = onShareDownloadsWatcher,
              modifier = Modifier.weight(1f).height(48.dp).testTag("share_downloads_watcher_button"),
            ) {
              Text("DL Script", maxLines = 1)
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
              text = "Auto-launch Package Installer",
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
                text = "Build Successful, Ready & Installed",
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
            text = "Pin the Build Progress widget directly, or find it under Archive Watcher → Build Progress in your launcher's widget picker.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          FilledTonalButton(
            onClick = pinWidget,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("pin_widget_button"),
          ) {
            Icon(Icons.Outlined.Widgets, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Add Widget to Home Screen", maxLines = 1)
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
