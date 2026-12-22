package com.example.ui

import android.Manifest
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors
import com.example.widget.BuildProgressGlanceWidgetReceiver
import com.example.widget.RepoWidgetItem
import com.example.widget.WidgetNotificationHelper
import com.example.widget.WidgetRepoStage
import com.example.widget.WidgetSyncEngine

private const val GITHUB_CREATE_TOKEN_URL =
  "https://github.com/settings/tokens/new?description=Archive+Watcher+Widget&scopes=repo"

@Composable
fun BuildWidgetCard(
  state: ZipUiState,
  onAddRepo: (String) -> Unit,
  onRemoveRepo: (String) -> Unit,
  onRefresh: () -> Unit,
  onDownloadRepo: (String) -> Unit,
  onDownloadAllReady: () -> Unit,
  onSaveToken: (String) -> Unit,
  onToggleNotifications: (Boolean) -> Unit,
  onOpenStagedFolder: (String) -> Unit,
  onMessage: (String) -> Unit,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current

  var repoInput by remember { mutableStateOf("") }
  var tokenInput by remember(state.widgetConfig.githubToken) {
    mutableStateOf(state.widgetConfig.githubToken)
  }
  var showToken by remember { mutableStateOf(false) }
  var hasNotifPerm by remember { mutableStateOf(WidgetNotificationHelper.hasPermission(context)) }
  var showTokenSection by remember { mutableStateOf(state.widgetConfig.githubToken.isBlank()) }

  val notifLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      hasNotifPerm = granted || WidgetNotificationHelper.hasPermission(context)
      onMessage(
        if (granted) "Build & install alerts enabled"
        else "Notifications denied — enable in Android Settings for alerts",
      )
    }

  val pinWidget: () -> Unit = {
    WidgetSyncEngine.registerGeneratedPreview(context)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val mgr = AppWidgetManager.getInstance(context)
      val provider = ComponentName(context, BuildProgressGlanceWidgetReceiver::class.java)
      val installed =
        runCatching { mgr.getInstalledProvidersForPackage(context.packageName, null) }
          .getOrDefault(emptyList())
      val isRegistered = installed.any { it.provider == provider }
      if (!isRegistered) {
        onMessage("Widget not registered in this installed APK — reinstall latest build")
      } else if (mgr.isRequestPinAppWidgetSupported) {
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

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      // Header
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.Widgets,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Build Progress Widget",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          val updatedText =
            if (state.widgetSnapshot.updatedAt > 0L) {
              " · ${FormatUtils.formatRelativeTime(state.widgetSnapshot.updatedAt)}"
            } else {
              ""
            }
          Text(
            text = "${state.widgetSnapshot.summaryText}$updatedText",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      // Primary Widget Actions
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
          onClick = pinWidget,
          modifier = Modifier.weight(1f).height(48.dp).testTag("pin_widget_button"),
        ) {
          Icon(Icons.Outlined.Widgets, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("Add Widget", maxLines = 1)
        }
        FilledTonalButton(
          onClick = onRefresh,
          enabled = !state.widgetSnapshot.isSyncing,
          modifier = Modifier.weight(1f).height(48.dp).testTag("widget_refresh_button"),
        ) {
          if (state.widgetSnapshot.isSyncing) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
          } else {
            Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
          }
          Spacer(modifier = Modifier.width(6.dp))
          Text("Sync Builds", maxLines = 1)
        }
      }

      if (state.widgetSnapshot.readyCount > 0) {
        FilledTonalButton(
          onClick = onDownloadAllReady,
          modifier = Modifier.fillMaxWidth().height(48.dp).testTag("download_all_ready_button"),
        ) {
          Icon(
            Icons.Outlined.CloudDownload,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text =
              if (state.widgetSnapshot.readyCount == 1) "Download & Extract Ready Build"
              else "Download All Ready (${state.widgetSnapshot.readyCount})",
            maxLines = 1,
          )
        }
      }

      // Tracked Repos input
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedTextField(
          value = repoInput,
          onValueChange = { repoInput = it },
          label = { Text("owner/repo or GitHub URL") },
          singleLine = true,
          modifier = Modifier.weight(1f).testTag("widget_repo_input"),
        )
        FilledTonalButton(
          onClick = {
            if (repoInput.isNotBlank()) {
              onAddRepo(repoInput.trim())
              repoInput = ""
            }
          },
          modifier = Modifier.height(52.dp).testTag("widget_add_repo_button"),
        ) {
          Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text("Add")
        }
      }

      if (state.widgetSnapshot.repos.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          state.widgetSnapshot.repos.forEach { item ->
            WidgetRepoPreviewRow(
              item = item,
              onDownload = { onDownloadRepo(item.repoSlug) },
              onOpenStaged = {
                if (item.stagedFolderPath.isNotBlank()) onOpenStagedFolder(item.stagedFolderPath)
              },
              onOpenLogs = {
                if (item.htmlUrl.isNotBlank()) {
                  runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)))
                  }.onFailure { onMessage("No browser available") }
                }
              },
              onRemove = { onRemoveRepo(item.repoSlug) },
            )
          }
        }
      }

      // Alerts Toggle
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.NotificationsActive,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
          )
          Column {
            Text(
              text = "Build Successful & Installed alerts",
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = "Includes a Download ZIP action button",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        Switch(
          checked = state.widgetConfig.notificationsEnabled,
          onCheckedChange = { enabled ->
            onToggleNotifications(enabled)
            if (enabled && !hasNotifPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
          },
          modifier = Modifier.testTag("widget_notifications_toggle"),
        )
      }

      // Collapsible GitHub Token row
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        TextButton(
          onClick = { showTokenSection = !showTokenSection },
          modifier = Modifier.height(48.dp).testTag("toggle_token_section_button"),
        ) {
          Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            if (state.widgetConfig.githubToken.isNotBlank()) "GitHub Token (Saved)"
            else "GitHub Token (Optional for public repos)",
          )
        }
        TextButton(
          onClick = {
            runCatching {
              context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_CREATE_TOKEN_URL)))
            }.onFailure { onMessage("No browser available") }
          },
          modifier = Modifier.height(48.dp).testTag("widget_create_token_link"),
        ) {
          Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text("Create")
        }
      }

      if (showTokenSection) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedTextField(
            value = tokenInput,
            onValueChange = { tokenInput = it },
            label = { Text("PAT (repo / actions read)") },
            singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
              IconButton(
                onClick = { showToken = !showToken },
                modifier = Modifier.testTag("widget_toggle_token_visibility"),
              ) {
                Icon(
                  imageVector = if (showToken) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                  contentDescription = if (showToken) "Hide token" else "Show token",
                )
              }
            },
            modifier = Modifier.fillMaxWidth().testTag("widget_token_input"),
          )
          OutlinedButton(
            onClick = { onSaveToken(tokenInput) },
            enabled = !state.isVerifyingToken,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("widget_save_token_button"),
          ) {
            if (state.isVerifyingToken) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
              Spacer(modifier = Modifier.width(6.dp))
            }
            Text(if (state.isVerifyingToken) "Verifying…" else "Save & Verify Token")
          }
          state.tokenStatusMessage?.let { msg ->
            val ok = state.tokenStatusValid == true
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Icon(
                imageVector = if (ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = if (ok) statusColors.success else statusColors.error,
                modifier = Modifier.size(16.dp),
              )
              Text(
                text = msg,
                style = MaterialTheme.typography.labelSmall,
                color = if (ok) statusColors.success else statusColors.error,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun WidgetRepoPreviewRow(
  item: RepoWidgetItem,
  onDownload: () -> Unit,
  onOpenStaged: () -> Unit,
  onOpenLogs: () -> Unit,
  onRemove: () -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val accent =
    when (item.stage) {
      WidgetRepoStage.STAGED, WidgetRepoStage.READY -> statusColors.success
      WidgetRepoStage.BUILDING, WidgetRepoStage.DOWNLOADING -> statusColors.active
      WidgetRepoStage.QUEUED -> statusColors.warning
      WidgetRepoStage.FAILED -> statusColors.error
      WidgetRepoStage.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = item.repoSlug,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Surface(
          shape = MaterialTheme.shapes.small,
          color = MaterialTheme.colorScheme.surface,
        ) {
          Text(
            text = item.badgeText,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
          )
        }
        IconButton(
          onClick = onRemove,
          modifier = Modifier.testTag("remove_widget_repo_${item.repoSlug}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = "Remove ${item.repoSlug}",
            modifier = Modifier.size(18.dp),
          )
        }
      }

      LinearProgressIndicator(
        progress = { (item.progressPercent / 100f).coerceIn(0f, 1f) },
        color = accent,
        trackColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = item.detailText,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f).padding(end = 6.dp),
        )
        when {
          item.stage == WidgetRepoStage.READY && item.downloadUrl.isNotBlank() ->
            TextButton(
              onClick = onDownload,
              modifier = Modifier.height(48.dp).testTag("widget_dl_${item.repoSlug}"),
            ) {
              Text("Download")
            }
          item.stage == WidgetRepoStage.STAGED && item.stagedFolderPath.isNotBlank() ->
            TextButton(
              onClick = onOpenStaged,
              modifier = Modifier.height(48.dp).testTag("widget_inspect_${item.repoSlug}"),
            ) {
              Text("Hand Off")
            }
          item.stage == WidgetRepoStage.FAILED && item.htmlUrl.isNotBlank() ->
            TextButton(
              onClick = onOpenLogs,
              modifier = Modifier.height(48.dp).testTag("widget_logs_${item.repoSlug}"),
            ) {
              Text("Logs")
            }
        }
      }
    }
  }
}
