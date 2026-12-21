package com.example.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import com.example.data.WatcherConfig
import com.example.engine.ApkInstaller
import com.example.engine.GitHubArtifactFetcher
import com.example.engine.TokenVerificationResult
import com.example.ui.theme.LocalStatusColors

private val INTERVAL_OPTIONS = listOf(5, 15, 30, 60)
private val MAX_SIZE_OPTIONS = listOf(100, 250, 500)

@Composable
fun SettingsScreen(
  config: WatcherConfig,
  centralFolderPath: String,
  watchInboxPath: String,
  hasNotificationPermission: Boolean,
  isVerifyingToken: Boolean = false,
  tokenCheckResult: TokenVerificationResult? = null,
  onPickWatchFolder: () -> Unit,
  onClearWatchFolder: () -> Unit,
  onPickOutputFolder: () -> Unit,
  onSetUseAppCentral: (Boolean) -> Unit,
  onSetPollInterval: (Int) -> Unit,
  onSetAutoExtract: (Boolean) -> Unit,
  onSetAutoDownloadBuilds: (Boolean) -> Unit,
  onSetManualInstallOnFailure: (Boolean) -> Unit,
  onSetNotificationsEnabled: (Boolean) -> Unit,
  onRequestNotificationPermission: () -> Unit,
  onSendTestNotification: () -> Unit,
  onSetMaxExtractSize: (Int) -> Unit,
  onSetGithubToken: (String) -> Unit,
  onVerifyGithubToken: (String) -> Unit = {},
  onClearArchives: () -> Unit,
  onClearLogs: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  var tokenInput by remember(config.githubToken) { mutableStateOf(config.githubToken) }
  var showToken by remember { mutableStateOf(false) }

  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      item {
        Column {
          Text(
            text = "CONFIGURATION",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
          )
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = "Settings",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
          )
        }
      }

      // Folders section
      item {
        SettingsCard(title = "Folders (Storage Access Framework)") {
          Text(
            text = "WATCH FOLDER",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = config.watchFolderLabel,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Downloaded zips folder: $watchInboxPath",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
              onClick = onPickWatchFolder,
              modifier = Modifier.height(48.dp).testTag("settings_pick_watch_folder"),
            ) {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Choose Folder")
            }
            if (config.watchFolderUri != null) {
              TextButton(
                onClick = onClearWatchFolder,
                modifier = Modifier.height(48.dp).testTag("settings_clear_watch_folder"),
              ) {
                Text("Use Default")
              }
            }
          }

          Spacer(modifier = Modifier.height(6.dp))

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Centralized App Storage",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Keep extracted files inside app-specific storage (no extra permissions)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = config.useAppCentralFolder,
              onCheckedChange = onSetUseAppCentral,
              modifier = Modifier.testTag("toggle_app_central_storage"),
            )
          }
          Text(
            text = centralFolderPath,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          if (!config.useAppCentralFolder) {
            OutlinedButton(
              onClick = onPickOutputFolder,
              modifier = Modifier.height(48.dp).testTag("settings_pick_output_folder"),
            ) {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Choose Mirror Folder")
            }
          }
        }
      }

      // Watcher behavior
      item {
        SettingsCard(title = "Background Watcher") {
          Text(
            text = "POLL INTERVAL",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            INTERVAL_OPTIONS.forEach { sec ->
              FilterChip(
                selected = config.pollIntervalSeconds == sec,
                onClick = { onSetPollInterval(sec) },
                label = { Text("${sec}s") },
                modifier = Modifier.testTag("interval_chip_$sec"),
              )
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Auto-Extract .zip Files", style = MaterialTheme.typography.titleSmall)
              Text(
                text = "Extract immediately when detected during background scans",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = config.autoExtract,
              onCheckedChange = onSetAutoExtract,
              modifier = Modifier.testTag("toggle_auto_extract"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Auto-Download Successful Builds", style = MaterialTheme.typography.titleSmall)
              Text(
                text = "Notify on build success, download automatically, and show the Review prompt",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = config.autoDownloadBuilds,
              onCheckedChange = onSetAutoDownloadBuilds,
              modifier = Modifier.testTag("toggle_auto_download_builds"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Manual Install on Failure", style = MaterialTheme.typography.titleSmall)
              Text(
                text = "Show manual install prompt and Termux commands when automatic install or extraction fails",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = config.manualInstallOnFailure,
              onCheckedChange = onSetManualInstallOnFailure,
              modifier = Modifier.testTag("toggle_manual_install_on_failure"),
            )
          }

          Text(
            text = "MAX UNCOMPRESSED SIZE CAP",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MAX_SIZE_OPTIONS.forEach { mb ->
              FilterChip(
                selected = config.maxExtractSizeMb == mb,
                onClick = { onSetMaxExtractSize(mb) },
                label = { Text("${mb} MB") },
                modifier = Modifier.testTag("max_size_chip_$mb"),
              )
            }
          }
        }
      }

      // Notifications
      item {
        SettingsCard(title = "Notifications") {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Stage Completion Alerts", style = MaterialTheme.typography.titleSmall)
              Text(
                text = "Pop up notification when archives finish extracting",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = config.notificationsEnabled,
              onCheckedChange = onSetNotificationsEnabled,
              modifier = Modifier.testTag("toggle_notifications"),
            )
          }

          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!hasNotificationPermission) {
              OutlinedButton(
                onClick = onRequestNotificationPermission,
                modifier = Modifier.height(48.dp).testTag("grant_notifications_button"),
              ) {
                Text("Allow Alerts")
              }
            }
            OutlinedButton(
              onClick = onSendTestNotification,
              modifier = Modifier.height(48.dp).testTag("send_test_notification_button"),
            ) {
              Icon(
                Icons.Outlined.NotificationsActive,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text("Test Alert")
            }
          }
        }
      }

      // GitHub Auth (Required for Actions artifacts)
      item {
        SettingsCard(title = "GitHub Auth (Actions Artifacts)") {
          Text(
            text =
              "GitHub requires a Personal Access Token (repo or actions:read) to download Actions artifacts (HTTP 403 otherwise) and raises the API limit from 60 to 5,000 req/hr. Stored locally on this device only.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = "Tip: Tap 'Create Token on GitHub' below, or run `gh auth token` in Termux and tap Paste.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          OutlinedButton(
            onClick = {
              runCatching {
                context.startActivity(
                  Intent(Intent.ACTION_VIEW, Uri.parse(GitHubArtifactFetcher.GITHUB_CREATE_TOKEN_URL))
                )
              }
            },
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_create_github_token_button"),
          ) {
            Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Create Token on GitHub")
          }
          OutlinedTextField(
            value = tokenInput,
            onValueChange = { tokenInput = it },
            label = { Text("Personal Access Token") },
            placeholder = { Text("ghp_... or github_pat_...") },
            leadingIcon = { Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp)) },
            trailingIcon = {
              IconButton(onClick = { showToken = !showToken }) {
                Icon(
                  imageVector = if (showToken) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                  contentDescription = if (showToken) "Hide token" else "Show token",
                  modifier = Modifier.size(18.dp),
                )
              }
            },
            visualTransformation =
              if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("settings_github_token_input"),
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
              onClick = { onSetGithubToken(tokenInput) },
              modifier = Modifier.height(48.dp).testTag("settings_save_token_button"),
            ) {
              Text("Save Token")
            }
            OutlinedButton(
              onClick = { onVerifyGithubToken(tokenInput.ifBlank { config.githubToken }) },
              enabled = !isVerifyingToken && (tokenInput.isNotBlank() || config.githubToken.isNotBlank()),
              modifier = Modifier.height(48.dp).testTag("settings_verify_token_button"),
            ) {
              if (isVerifyingToken) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(6.dp))
              }
              Text("Verify")
            }
            OutlinedButton(
              onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                val cleaned = GitHubArtifactFetcher.normalizeToken(clip)
                if (cleaned.isNotBlank()) {
                  tokenInput = cleaned
                }
              },
              modifier = Modifier.height(48.dp).testTag("settings_paste_token_button"),
            ) {
              Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Paste")
            }
          }
          if (config.githubToken.isNotBlank()) {
            val isUnsavedEdit =
              GitHubArtifactFetcher.normalizeToken(tokenInput) != config.githubToken
            Text(
              text =
                if (isUnsavedEdit) "Unsaved token edit — tap Save Token to apply across all repos"
                else "Active token applied to all ${config.trackedRepos.size} tracked repo(s)",
              style = MaterialTheme.typography.labelSmall,
              color = if (isUnsavedEdit) statusColors.warning else statusColors.success,
            )
            TextButton(
              onClick = {
                tokenInput = ""
                onSetGithubToken("")
              },
              modifier = Modifier.height(48.dp).testTag("settings_clear_token_button"),
            ) {
              Text("Clear Saved Token")
            }
          }
          if (tokenCheckResult != null) {
            val resColor = if (tokenCheckResult.isValid) statusColors.success else statusColors.error
            val containerColor =
              if (tokenCheckResult.isValid) statusColors.successContainer else statusColors.errorContainer
            Surface(
              shape = MaterialTheme.shapes.small,
              color = containerColor,
              modifier = Modifier.fillMaxWidth().testTag("settings_token_check_result"),
            ) {
              Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  Icon(
                    imageVector =
                      if (tokenCheckResult.isValid) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = resColor,
                    modifier = Modifier.size(16.dp),
                  )
                  Text(
                    text = tokenCheckResult.summary,
                    style = MaterialTheme.typography.labelMedium,
                    color = resColor,
                  )
                }
                tokenCheckResult.repoChecks.forEach { repoCheck ->
                  Text(
                    text = "${repoCheck.repoSlug}: ${repoCheck.detail}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (repoCheck.ok) statusColors.success else statusColors.error,
                  )
                }
              }
            }
          }
        }
      }

      // App Installation Permission
      item {
        val hasInstallPermission = ApkInstaller.canRequestPackageInstalls(context)
        SettingsCard(title = "App Installation Permission") {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Android,
              contentDescription = null,
              tint = if (hasInstallPermission) statusColors.success else statusColors.warning,
              modifier = Modifier.size(24.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = if (hasInstallPermission) "Unknown App Installation Allowed" else "Install Permission Needed",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  if (hasInstallPermission)
                    "Archive Watcher has permission to launch Android's system package installer for staged APKs."
                  else
                    "Android requires permission to install apps from Archive Watcher. Tap below to enable in Settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          OutlinedButton(
            onClick = { ApkInstaller.openInstallPermissionSettings(context) },
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("settings_install_permission_button"),
          ) {
            Icon(Icons.Outlined.Android, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (hasInstallPermission) "Manage Install Permission" else "Allow Installing Apps in Settings")
          }
        }
      }

      // Compliance & Staging Architecture
      item {
        SettingsCard(title = "Staged App Installation") {
          Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Shield,
              contentDescription = null,
              tint = statusColors.success,
              modifier = Modifier.size(20.dp),
            )
            Text(
              text =
                "Staged app installation is enabled via Android's native package installer and secure FileProvider content URIs. APK files are verified, extracted to app staging, and passed with READ URI grants for user confirmation before installing.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      // Cleanup actions
      item {
        SettingsCard(title = "Storage & Logs") {
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
              onClick = onClearLogs,
              modifier = Modifier.weight(1f).height(48.dp).testTag("clear_logs_button"),
            ) {
              Text("Clear Logs")
            }
            OutlinedButton(
              onClick = onClearArchives,
              colors = ButtonDefaults.outlinedButtonColors(contentColor = statusColors.error),
              modifier = Modifier.weight(1f).height(48.dp).testTag("clear_archives_button"),
            ) {
              Icon(Icons.Outlined.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Clear Staged")
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SettingsCard(
  title: String,
  content: @Composable () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
      )
      content()
    }
  }
}
