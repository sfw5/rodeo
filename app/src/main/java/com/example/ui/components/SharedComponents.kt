package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.ArchiveStatus
import com.example.ui.theme.LocalStatusColors

@Composable
fun RadarPulseBackground(
  isActive: Boolean,
  isScanning: Boolean,
  modifier: Modifier = Modifier,
) {
  val primary = MaterialTheme.colorScheme.primary
  val secondary = MaterialTheme.colorScheme.secondary
  val surfaceHigh = MaterialTheme.colorScheme.surfaceContainer

  val transition = rememberInfiniteTransition(label = "radar_pulse")
  val pulse by
    transition.animateFloat(
      initialValue = 0f,
      targetValue = 1f,
      animationSpec =
        infiniteRepeatable(
          animation = tween(durationMillis = if (isScanning) 1400 else 2800, easing = LinearEasing),
          repeatMode = RepeatMode.Restart,
        ),
      label = "pulse_progress",
    )

  Canvas(modifier = modifier.fillMaxSize()) {
    drawRect(
      brush =
        Brush.linearGradient(
          colors =
            if (isActive) {
              listOf(primary.copy(alpha = 0.22f), secondary.copy(alpha = 0.08f), surfaceHigh)
            } else {
              listOf(surfaceHigh, surfaceHigh.copy(alpha = 0.85f))
            },
          start = Offset.Zero,
          end = Offset(size.width, size.height),
        )
    )

    val center = Offset(size.width * 0.86f, size.height * 0.35f)
    val maxR = size.maxDimension * 0.58f

    if (isActive) {
      for (i in 0..2) {
        val phase = (pulse + i / 3f) % 1f
        val radius = maxR * phase
        val alpha = (1f - phase) * 0.35f
        drawCircle(
          color = (if (isScanning) secondary else primary).copy(alpha = alpha),
          radius = radius,
          center = center,
          style = Stroke(width = 2.dp.toPx()),
        )
      }
      drawCircle(
        color = primary.copy(alpha = 0.16f),
        radius = maxR * 0.22f,
        center = center,
      )
    } else {
      drawCircle(
        color = primary.copy(alpha = 0.08f),
        radius = maxR * 0.35f,
        center = center,
        style = Stroke(width = 1.5.dp.toPx()),
      )
      drawCircle(
        color = primary.copy(alpha = 0.05f),
        radius = maxR * 0.55f,
        center = center,
        style = Stroke(width = 1.5.dp.toPx()),
      )
    }
  }
}

@Composable
fun StatusPill(
  status: String,
  modifier: Modifier = Modifier,
) {
  val statusColors = LocalStatusColors.current
  val (label, color, bgColor, icon) =
    when (status) {
      ArchiveStatus.STAGED.name ->
        StatusVisual("STAGED", statusColors.success, statusColors.successContainer, Icons.Outlined.CheckCircle)
      ArchiveStatus.EXTRACTING.name ->
        StatusVisual("EXTRACTING", statusColors.active, statusColors.activeContainer, Icons.Outlined.Sync)
      ArchiveStatus.ERROR.name ->
        StatusVisual("ERROR", statusColors.error, statusColors.errorContainer, Icons.Outlined.ErrorOutline)
      ArchiveStatus.DETECTED.name ->
        StatusVisual("QUEUED", statusColors.warning, statusColors.warningContainer, Icons.Outlined.HourglassTop)
      else ->
        StatusVisual(status, statusColors.warning, statusColors.warningContainer, Icons.Outlined.HourglassTop)
    }

  Row(
    modifier =
      modifier
        .clip(RoundedCornerShape(50))
        .background(bgColor)
        .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(50))
        .padding(horizontal = 10.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Icon(
      imageVector = icon,
      contentDescription = label,
      tint = color,
      modifier = Modifier.size(13.dp),
    )
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = color,
      maxLines = 1,
    )
  }
}

private data class StatusVisual(
  val label: String,
  val color: Color,
  val bgColor: Color,
  val icon: ImageVector,
)

@Composable
fun MetricCard(
  title: String,
  value: String,
  subtitle: String,
  accent: Color,
  modifier: Modifier = Modifier,
) {
  Surface(
    modifier = modifier,
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    tonalElevation = 1.dp,
    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(14.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Box(
          modifier =
            Modifier
              .size(8.dp)
              .clip(CircleShape)
              .background(accent)
        )
        Text(
          text = title,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Spacer(modifier = Modifier.height(8.dp))
      Text(
        text = value,
        style = MaterialTheme.typography.headlineMedium,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
      )
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun SectionHeader(
  title: String,
  trailing: (@Composable () -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium,
      color = MaterialTheme.colorScheme.onBackground,
    )
    if (trailing != null) {
      trailing()
    }
  }
}

@Composable
fun ComplianceNoticeStrip(
  text: String,
  onLearnMore: (() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val statusColors = LocalStatusColors.current
  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = statusColors.activeContainer.copy(alpha = 0.55f),
    border = androidx.compose.foundation.BorderStroke(1.dp, statusColors.active.copy(alpha = 0.25f)),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.Top,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Box(
        modifier =
          Modifier
            .padding(top = 4.dp)
            .size(8.dp)
            .clip(CircleShape)
            .background(statusColors.active)
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = text,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface,
        )
        if (onLearnMore != null) {
          Spacer(modifier = Modifier.width(4.dp))
        }
      }
    }
  }
}
