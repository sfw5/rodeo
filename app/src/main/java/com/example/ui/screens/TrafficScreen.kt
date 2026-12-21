package com.example.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.ArchiveRecord
import com.example.data.ArchiveStatus
import com.example.data.WatcherLog
import com.example.engine.FormatUtils
import com.example.ui.components.ComplianceNoticeStrip
import com.example.ui.components.StatusPill
import com.example.ui.theme.LocalStatusColors

@Composable
fun TrafficScreen(
  archives: List<ArchiveRecord>,
  logs: List<WatcherLog>,
  modifier: Modifier = Modifier,
) {
  val statusColors = LocalStatusColors.current

  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      item {
        Column {
          Text(
            text = "TRAFFIC & PIPELINE MONITOR",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
          )
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = "Incoming Traffic",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
          )
        }
      }

      item {
        ComplianceNoticeStrip(
          text =
            "Real-time pipeline monitor tracking incoming ZIP archives across stages: Queued (Detected) -> Extracting -> Staged / Error.",
        )
      }

      item {
        Text(
          text = "Active & Recent Inbound Traffic (${archives.size})",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onBackground,
        )
      }

      if (archives.isEmpty()) {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          ) {
            Column(
              modifier = Modifier.padding(24.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                text = "No incoming traffic recorded",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text = "Start the background watcher or import a .zip archive to watch live pipeline stages.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      } else {
        items(archives, key = { it.id }) { record ->
          TrafficPipelineCard(record = record)
        }
      }

      item {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = "Live Traffic Feed & Log Stream",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onBackground,
        )
      }

      items(logs.take(40), key = { it.id }) { log ->
        val tagColor =
          when (log.level) {
            "SUCCESS" -> statusColors.success
            "ERROR" -> statusColors.error
            "WARN" -> statusColors.warning
            else -> statusColors.active
          }
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.small,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
          ) {
            Text(
              text = FormatUtils.formatClockTime(log.timestamp),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
              shape = RoundedCornerShape(4.dp),
              color = tagColor.copy(alpha = 0.15f),
            ) {
              Text(
                text = log.tag,
                style = MaterialTheme.typography.labelSmall,
                color = tagColor,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
            Text(
              text = log.message,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun TrafficPipelineCard(record: ArchiveRecord) {
  val statusColors = LocalStatusColors.current

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("traffic_card_${record.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = record.zipFileName,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${record.sourceLabel} · ${FormatUtils.formatBytes(record.zipSizeBytes)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        StatusPill(status = record.status)
      }

      // Visual Pipeline Stepper
      val currentStep =
        when (record.status) {
          ArchiveStatus.DETECTED.name -> 1
          ArchiveStatus.EXTRACTING.name -> 2
          ArchiveStatus.STAGED.name -> 3
          ArchiveStatus.ERROR.name -> 2
          else -> 1
        }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        PipelineStepNode(
          stepNumber = 1,
          title = "Detected",
          isActive = currentStep >= 1,
          isCompleted = currentStep > 1,
        )
        PipelineConnector(isCompleted = currentStep > 1)
        PipelineStepNode(
          stepNumber = 2,
          title = "Extracting",
          isActive = currentStep >= 2,
          isCompleted = currentStep > 2,
        )
        PipelineConnector(isCompleted = currentStep > 2)
        PipelineStepNode(
          stepNumber = 3,
          title = if (record.status == ArchiveStatus.ERROR.name) "Failed" else "Staged",
          isActive = currentStep >= 3,
          isCompleted = record.status == ArchiveStatus.STAGED.name,
          isError = record.status == ArchiveStatus.ERROR.name,
        )
      }

      if (record.apkCount > 0) {
        Text(
          text = "Inspected: ${record.apkNamesCsv}",
          style = MaterialTheme.typography.labelSmall,
          color = statusColors.success,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      if (!record.errorMessage.isNullOrBlank()) {
        Text(
          text = record.errorMessage,
          style = MaterialTheme.typography.labelSmall,
          color = statusColors.error,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun PipelineStepNode(
  stepNumber: Int,
  title: String,
  isActive: Boolean,
  isCompleted: Boolean,
  isError: Boolean = false,
) {
  val statusColors = LocalStatusColors.current
  val color =
    when {
      isError -> statusColors.error
      isCompleted -> statusColors.success
      isActive -> MaterialTheme.colorScheme.primary
      else -> MaterialTheme.colorScheme.outlineVariant
    }

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Box(
      modifier =
        Modifier
          .size(28.dp)
          .clip(CircleShape)
          .background(color.copy(alpha = if (isActive || isCompleted || isError) 0.2f else 0.08f)),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        text = stepNumber.toString(),
        style = MaterialTheme.typography.labelMedium,
        color = color,
      )
    }
    Text(
      text = title,
      style = MaterialTheme.typography.labelSmall,
      color = if (isActive || isCompleted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun PipelineConnector(isCompleted: Boolean) {
  val color =
    if (isCompleted) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.outlineVariant
  Box(
    modifier =
      Modifier
        .height(2.dp)
        .width(48.dp)
        .background(color)
  )
}
