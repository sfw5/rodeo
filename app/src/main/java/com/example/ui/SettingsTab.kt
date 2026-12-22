package com.example.ui

import android.appwidget.AppWidgetManager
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
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.LaptopWindows
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Widgets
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
import com.example.ui.theme.LocalStatusColors
import com.example.widget.BuildProgressGlanceWidgetReceiver
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetSyncEngine

private const val GITHUB_CREATE_TOKEN_URL =
  "https://github.com/settings/tokens/new?description=GitHub+Assistant+Android&scopes=repo"

@Composable
fun SettingsTab(
  state: ZipUiState,
  onSaveToken: (String) -> Unit,
  onToggleNotifications: (Boolean) -> Unit,
  onSendTestNotification: () -> Unit,
  onOpenInstallPermission: () -> Unit,
  onClearUsedZips: () -> Unit,
  onPullSharedRepos: (String, String) -> Unit,
  onPushSharedRepos: (String, String) -> Unit,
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
  var showToken by remember { mutableStateOf(false) }
  var hasNotifPerm by remember { mutableStateOf(WidgetNotificationHelper.hasPermission(context)) }
  var syncRepoInput by remember(state.sharedSyncConfig.repoSlug) {
    mutableStateOf(state.sharedSyncConfig.repoSlug)
  }
  var syncPathInput by remember(state.sharedSyncConfig.filePath) {
    mutableStateOf(state.sharedSyncConfig.filePath)
  }

  val importConfLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        onImportReposConf(uri)
      }
    }

  val notifLauncher =
    rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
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
                text = "Shared Repo Sync & Windows",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Share one repos.conf across Android, Windows ADB Manager, and Termux.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }

          OutlinedTextField(
            value = syncRepoInput,
            onValueChange = { syncRepoInput = it },
            label = { Text("Shared GitHub repo (owner/repo)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("shared_sync_repo_input"),
          )

          OutlinedTextField(
            value = syncPathInput,
            onValueChange = { syncPathInput = it },
            label = { Text("Config path (default: repos.conf)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("shared_sync_path_input"),
          )

          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
              onClick = { onPullSharedRepos(syncRepoInput, syncPathInput) },
              enabled = !state.isSyncingSharedRepos,
              modifier = Modifier.weight(1f).height(48.dp).testTag("shared_sync_pull_button"),
            ) {
              Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Pull", maxLines = 1)
            }
            Button(
              onClick = { onPushSharedRepos(syncRepoInput, syncPathInput) },
              enabled = !state.isSyncingSharedRepos,
              modifier = Modifier.weight(1f).height(48.dp).testTag("shared_sync_push_button"),
            ) {
              Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Push", maxLines = 1)
            }
          }

          state.sharedSyncMessage?.let { msg ->
            val ok = state.sharedSyncSuccess == true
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
                text = "Includes one-tap Install Now actions when downloads finish.",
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
