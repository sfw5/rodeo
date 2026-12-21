package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.DownloadProgressState
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors

@Composable
fun DownloadProgressBarOverlay(
  downloadState: DownloadProgressState?,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val statusColors = LocalStatusColors.current

  AnimatedVisibility(visible = downloadState != null, modifier = modifier) {
    if (downloadState == null) return@AnimatedVisibility

    Surface(
      modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("download_progress_card"),
      shape = MaterialTheme.shapes.large,
      color = MaterialTheme.colorScheme.surfaceContainerHighest,
      tonalElevation = 6.dp,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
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
                  if (downloadState.isComplete) statusColors.successContainer
                  else MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                  MaterialTheme.shapes.small,
                ),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = if (downloadState.isComplete) Icons.Outlined.CheckCircle else Icons.Outlined.CloudDownload,
              contentDescription = null,
              tint = if (downloadState.isComplete) statusColors.success else MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
          }

          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = if (downloadState.isComplete) "Build Download Finished" else "Downloading Artifact...",
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = downloadState.artifactName,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          Text(
            text = "${(downloadState.progress * 100).toInt()}%",
            style = MaterialTheme.typography.titleMedium,
            color = if (downloadState.isComplete) statusColors.success else MaterialTheme.colorScheme.primary,
          )
        }

        LinearProgressIndicator(
          progress = { downloadState.progress },
          modifier = Modifier.fillMaxWidth().height(8.dp),
          color = if (downloadState.isComplete) statusColors.success else MaterialTheme.colorScheme.primary,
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

          if (downloadState.isComplete) {
            Button(
              onClick = onDismiss,
              modifier = Modifier.height(36.dp).testTag("dismiss_download_popup"),
            ) {
              Text("View Staged APKs", maxLines = 1)
            }
          } else {
            TextButton(onClick = onDismiss) {
              Text("Run in Background")
            }
          }
        }
      }
    }
  }
}
