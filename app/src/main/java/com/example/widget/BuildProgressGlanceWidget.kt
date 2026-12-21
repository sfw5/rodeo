package com.example.widget

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.action.actionStartService
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.example.MainActivity
import com.example.R
import com.example.engine.FormatUtils
import com.example.engine.NotificationHelper
import com.example.service.ArchiveWatcherService

class BuildProgressGlanceWidget : GlanceAppWidget() {

  override val sizeMode: SizeMode = SizeMode.Single

  override suspend fun provideGlance(context: Context, id: GlanceId) {
    val snapshot = WidgetStateStore.loadSnapshot(context)
    provideContent {
      GlanceTheme {
        BuildProgressWidgetContent(context = context, snapshot = snapshot)
      }
    }
  }
}

@Composable
private fun BuildProgressWidgetContent(
  context: Context,
  snapshot: WidgetStateSnapshot,
) {
  val bgColor = ColorProvider(day = Color(0xFFF2F7F6), night = Color(0xFF0A1114))
  val cardColor = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF111C21))
  val trackColor = ColorProvider(day = Color(0xFFD6E5E1), night = Color(0xFF21343D))
  val textPrimary = ColorProvider(day = Color(0xFF0F2026), night = Color(0xFFEAF6F3))
  val textMuted = ColorProvider(day = Color(0xFF4B646D), night = Color(0xFF91AAB2))
  val emerald = ColorProvider(day = Color(0xFF047857), night = Color(0xFF34D399))
  val cyan = ColorProvider(day = Color(0xFF0369A1), night = Color(0xFF38BDF8))
  val amber = ColorProvider(day = Color(0xFFB45309), night = Color(0xFFFBBF24))
  val errorColor = ColorProvider(day = Color(0xFFBE123C), night = Color(0xFFFB7185))
  val chipBg = ColorProvider(day = Color(0xFFE5EFEC), night = Color(0xFF18272E))

  Column(
    modifier =
      GlanceModifier
        .fillMaxSize()
        .appWidgetBackground()
        .background(bgColor)
        .widgetContainerCorner()
        .padding(12.dp),
  ) {
    // Header Row
    Row(
      modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(
        modifier =
          GlanceModifier
            .defaultWeight()
            .clickable(actionStartActivity(openWatcherIntent(context))),
      ) {
        Text(
          text = "BUILD PROGRESS",
          style =
            TextStyle(
              color = emerald,
              fontSize = 11.sp,
              fontWeight = FontWeight.Bold,
            ),
          maxLines = 1,
        )
        val subLine =
          if (snapshot.isSyncing) "Syncing chosen repos…"
          else if (snapshot.updatedAt > 0L) {
            "${snapshot.summaryText} · ${FormatUtils.formatRelativeTime(snapshot.updatedAt)}"
          } else {
            snapshot.summaryText
          }
        Text(
          text = subLine,
          style = TextStyle(color = textMuted, fontSize = 11.sp),
          maxLines = 1,
        )
      }

      Spacer(modifier = GlanceModifier.width(8.dp))

      Box(
        modifier =
          GlanceModifier
            .size(36.dp)
            .cornerRadius(10.dp)
            .background(chipBg)
            .clickable(
              actionStartService(
                intent = refreshServiceIntent(context),
                isForegroundService = true,
              )
            ),
        contentAlignment = Alignment.Center,
      ) {
        Image(
          provider = ImageProvider(R.drawable.ic_widget_refresh),
          contentDescription = context.getString(R.string.cd_widget_refresh),
          colorFilter = ColorFilter.tint(emerald),
          modifier = GlanceModifier.size(18.dp),
        )
      }
    }

    if (snapshot.repos.isEmpty()) {
      Box(
        modifier =
          GlanceModifier
            .fillMaxSize()
            .cornerRadius(14.dp)
            .background(cardColor)
            .clickable(actionStartActivity(openWatcherIntent(context)))
            .padding(14.dp),
        contentAlignment = Alignment.Center,
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Text(
            text = "No repos chosen",
            style = TextStyle(color = textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
          )
          Spacer(modifier = GlanceModifier.height(4.dp))
          Text(
            text = "Tap to select GitHub repos in Watcher",
            style = TextStyle(color = textMuted, fontSize = 11.sp),
            maxLines = 1,
          )
        }
      }
    } else {
      LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
        items(snapshot.repos, itemId = { it.repoSlug.hashCode().toLong() }) { item ->
          val accent =
            when (item.stage) {
              WidgetRepoStage.STAGED, WidgetRepoStage.READY -> emerald
              WidgetRepoStage.BUILDING, WidgetRepoStage.DOWNLOADING -> cyan
              WidgetRepoStage.QUEUED -> amber
              WidgetRepoStage.FAILED -> errorColor
              WidgetRepoStage.IDLE -> textMuted
            }

          val clickAction =
            when {
              item.stage == WidgetRepoStage.STAGED ->
                actionStartActivity(openStagedIntent(context, item))
              item.stage == WidgetRepoStage.DOWNLOADING ->
                actionStartActivity(openWatcherIntent(context))
              item.downloadUrl.isNotBlank() && item.stage == WidgetRepoStage.READY ->
                actionStartService(
                  intent = downloadRepoServiceIntent(context, item.repoSlug),
                  isForegroundService = true,
                )
              else ->
                actionStartService(
                  intent = refreshServiceIntent(context),
                  isForegroundService = true,
                )
            }

          Column(modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Column(
              modifier =
                GlanceModifier
                  .fillMaxWidth()
                  .cornerRadius(14.dp)
                  .background(cardColor)
                  .clickable(clickAction)
                  .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
              Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = item.displayName,
                  style =
                    TextStyle(
                      color = textPrimary,
                      fontSize = 13.sp,
                      fontWeight = FontWeight.Bold,
                    ),
                  maxLines = 1,
                  modifier = GlanceModifier.defaultWeight(),
                )
                Spacer(modifier = GlanceModifier.width(8.dp))
                Box(
                  modifier =
                    GlanceModifier
                      .cornerRadius(8.dp)
                      .background(chipBg)
                      .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                  Text(
                    text = item.badgeText,
                    style =
                      TextStyle(
                        color = accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                      ),
                    maxLines = 1,
                  )
                }
              }

              Spacer(modifier = GlanceModifier.height(6.dp))

              LinearProgressIndicator(
                progress = (item.progressPercent / 100f).coerceIn(0f, 1f),
                modifier = GlanceModifier.fillMaxWidth().height(6.dp).cornerRadius(4.dp),
                color = accent,
                backgroundColor = trackColor,
              )

              Spacer(modifier = GlanceModifier.height(5.dp))

              Text(
                text = item.detailText,
                style = TextStyle(color = textMuted, fontSize = 11.sp),
                maxLines = 1,
              )
            }
          }
        }
      }
    }
  }
}

private fun GlanceModifier.widgetContainerCorner(): GlanceModifier =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    this.cornerRadius(android.R.dimen.system_app_widget_background_radius)
  } else {
    this.cornerRadius(16.dp)
  }

private fun openWatcherIntent(context: Context): Intent =
  Intent(context, MainActivity::class.java).apply {
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    putExtra(NotificationHelper.EXTRA_OPEN_WATCHER, true)
  }

private fun openStagedIntent(context: Context, item: RepoWidgetProgressItem): Intent =
  Intent(context, MainActivity::class.java).apply {
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    putExtra(NotificationHelper.EXTRA_OPEN_WATCHER, true)
    item.approvalId?.let { putExtra(NotificationHelper.EXTRA_PROMPT_APPROVAL_ID, it) }
    item.stagedArchiveId?.let { putExtra(NotificationHelper.EXTRA_ARCHIVE_ID, it) }
  }

private fun refreshServiceIntent(context: Context): Intent =
  Intent(context, ArchiveWatcherService::class.java).apply {
    action = ArchiveWatcherService.ACTION_WIDGET_REFRESH
  }

private fun downloadRepoServiceIntent(context: Context, repoSlug: String): Intent =
  Intent(context, ArchiveWatcherService::class.java).apply {
    action = ArchiveWatcherService.ACTION_WIDGET_DOWNLOAD_REPO
    putExtra(ArchiveWatcherService.EXTRA_WIDGET_REPO_SLUG, repoSlug)
  }
