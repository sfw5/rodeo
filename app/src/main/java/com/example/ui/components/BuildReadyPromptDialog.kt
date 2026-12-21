package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.BuildReadyPromptState
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors

@Composable
fun BuildReadyPromptDialog(
  prompt: BuildReadyPromptState,
  onInspectArchive: (Long) -> Unit,
  onDismiss: () -> Unit,
  onMessage: (String) -> Unit,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  val termuxCommand = prompt.buildTermuxCommand()
  val isFailure = prompt.isFailureFallback

  AlertDialog(
    onDismissRequest = onDismiss,
    modifier = Modifier.testTag("build_ready_prompt_dialog"),
    icon = {
      Icon(
        imageVector = if (isFailure) Icons.Outlined.WarningAmber else Icons.Outlined.CheckCircle,
        contentDescription = null,
        tint = if (isFailure) statusColors.warning else statusColors.success,
        modifier = Modifier.size(32.dp),
      )
    },
    title = {
      Text(
        text = if (isFailure) "Auto-Install Failed · Manual Install" else "Build Successful · Ready",
        style = MaterialTheme.typography.titleLarge,
      )
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(
          shape = MaterialTheme.shapes.small,
          color = if (isFailure) statusColors.warningContainer else statusColors.successContainer,
          border =
            BorderStroke(
              1.dp,
              if (isFailure) statusColors.warning.copy(alpha = 0.45f)
              else statusColors.success.copy(alpha = 0.35f),
            ),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
              text = prompt.assetName,
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = "${prompt.version} · ${prompt.repoTitle} · ${FormatUtils.formatBytes(prompt.sizeBytes)}",
              style = MaterialTheme.typography.labelSmall,
              color = if (isFailure) statusColors.warning else statusColors.success,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            if (isFailure && !prompt.failureReason.isNullOrBlank()) {
              Text(
                text = "Reason: ${prompt.failureReason}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }

        if (prompt.apkNamesSummary.isNotBlank()) {
          Text(
            text = "Staged APKs: ${prompt.apkNamesSummary}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }

        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(8.dp))
              .background(MaterialTheme.colorScheme.surfaceContainerLowest)
              .padding(10.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Terminal,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = if (isFailure) "MANUAL TERMUX INSTALL" else "TERMUX INSTALL HANDOFF",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.primary,
            )
          }
          Text(
            text = termuxCommand,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Text(
          text =
            if (isFailure)
              "Automatic install encountered an issue. Copy the Termux command above to install via Termux, or inspect the file below."
            else
              "Saved to downloaded_zips${if (prompt.extractedDirPath.isNotBlank()) " and extracted to extracted_apks" else ""}. Direct in-app APK installation is omitted for Creator Program compliance — use Termux handoff or inspect the staged build.",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
          if (prompt.archiveRecordId != null && prompt.archiveRecordId > 0L) {
            Button(
              onClick = {
                onInspectArchive(prompt.archiveRecordId)
                onDismiss()
              },
              modifier = Modifier.fillMaxWidth().height(48.dp).testTag("prompt_inspect_staged_button"),
            ) {
              Icon(Icons.Outlined.Inventory2, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Inspect Staged APKs")
            }
          }

          OutlinedButton(
            onClick = {
              val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
              clipboard.setPrimaryClip(ClipData.newPlainText("Termux Install Command", termuxCommand))
              onMessage("Copied Termux command to clipboard")
            },
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("prompt_copy_termux_button"),
          ) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Copy Termux Command")
          }

          if (prompt.htmlUrl.startsWith("https://")) {
            OutlinedButton(
              onClick = {
                runCatching {
                  context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prompt.htmlUrl)))
                }.onFailure { onMessage("No browser available to open link") }
              },
              modifier = Modifier.fillMaxWidth().height(48.dp).testTag("prompt_open_browser_button"),
            ) {
              Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Open Build on GitHub")
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.height(48.dp).testTag("prompt_dismiss_button"),
      ) {
        Text("Done")
      }
    },
  )
}
