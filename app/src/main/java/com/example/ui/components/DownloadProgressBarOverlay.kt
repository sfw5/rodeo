package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.engine.FormatUtils
import com.example.ui.DownloadProgressState
import com.example.ui.theme.LocalStatusColors

@Composable
fun DownloadProgressBarOverlay(
  downloadState: DownloadProgressState?,
  onOpenWatcher: () -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val statusColors = LocalStatusColors.current

  AnimatedVisibility(visible = downloadState != null, modifier = modifier) {
    if (downloadState == null) return@AnimatedVisibility
    val accentColor =
      when {
        downloadState.isFailed -> statusColors.error
        downloadState.isComplete -> statusColors.success
        else -> MaterialTheme.colorScheme.primary
      }

    Surface(
      modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("download_progress_card"),
      shape = MaterialTheme.shapes.large,
      color = MaterialTheme.colorScheme.surfaceContainerHighest,
      tonalElevation = 6.dp,
      border = BorderStroke(1.dp, accentColor.copy(alpha = 0.5f)),
    ) {
      Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Box(
            modifier =
              Modifier
                .size(36.dp)
                .background(
                  accentColor.copy(alpha = 0.16f),
                  MaterialTheme.shapes.small,
                ),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector =
                when {
                  downloadState.isFailed -> Icons.Outlined.ErrorOutline
                  downloadState.isComplete -> Icons.Outlined.CheckCircle
                  else -> Icons.Outlined.CloudDownload
                },
              contentDescription = null,
              tint = accentColor,
              modifier = Modifier.size(20.dp),
            )
          }

          Column(modifier = Modifier.weight(1f)) {
            Text(
              text =
                when {
                  downloadState.isFailed -> "Download Failed"
                  downloadState.isComplete -> downloadState.statusLabel
                  else -> "Downloading · ${downloadState.version}"
                },
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = "${downloadState.artifactName} · ${downloadState.version}",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          Text(
            text = if (downloadState.isFailed) "ERR" else "${(downloadState.progress * 100).toInt()}%",
            style = MaterialTheme.typography.titleMedium,
            color = accentColor,
          )
        }

        LinearProgressIndicator(
          progress = { downloadState.progress.coerceIn(0f, 1f) },
          modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
          color = accentColor,
        )

        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = "${FormatUtils.formatBytes(downloadState.downloadedBytes)} / ${FormatUtils.formatBytes(downloadState.totalBytes)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (downloadState.isComplete) {
              Button(
                onClick = onDismiss,
                modifier = Modifier.height(48.dp).testTag("dismiss_download_popup"),
              ) {
                Text("View Staged", maxLines = 1)
              }
            } else if (downloadState.isFailed) {
              TextButton(
                onClick = onDismiss,
                modifier = Modifier.height(48.dp).testTag("dismiss_download_popup"),
              ) {
                Text("Close")
              }
            } else {
              TextButton(
                onClick = onOpenWatcher,
                modifier = Modifier.height(48.dp).testTag("open_watcher_from_popup"),
              ) {
                Text("Open Watcher")
              }
            }
          }
        }
      }
    }
  }
}
