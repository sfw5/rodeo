package com.example.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import com.example.InstallTrampolineActivity
import com.example.MainActivity
import com.example.R
import com.example.engine.FormatUtils

class BuildProgressGlanceWidget : GlanceAppWidget() {

  override val sizeMode: SizeMode = SizeMode.Single

  override suspend fun provideGlance(context: Context, id: GlanceId) {
    WidgetPeriodicSyncJobService.ensureScheduled(context)
    val snapshot = WidgetSyncEngine.reconcileWithDevicePackages(context)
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
  snapshot: WidgetSnapshot,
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
  val primaryBtnBg = ColorProvider(day = Color(0xFF047857), night = Color(0xFF10B981))
  val onPrimary = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF0A1114))

  val orderedRepos = WidgetSyncEngine.sortReposForProductivity(snapshot.repos)
  val readyDownloadCount = snapshot.readyToDownloadCount

  Column(
    modifier =
      GlanceModifier.fillMaxSize()
        .appWidgetBackground()
        .background(bgColor)
        .widgetContainerCorner()
        .padding(12.dp),
  ) {
    Row(
      modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(
        modifier =
          GlanceModifier.defaultWeight()
            .clickable(actionStartActivity(openAppIntent(context))),
      ) {
        Text(
          text = "GITHUB ASSISTANT",
          style = TextStyle(color = emerald, fontSize = 11.sp, fontWeight = FontWeight.Bold),
          maxLines = 1,
        )
        val subText =
          if (snapshot.isSyncing) "Syncing repos…"
          else if (snapshot.updatedAt > 0L) {
            "${snapshot.summaryText} · ${FormatUtils.formatRelativeTime(snapshot.updatedAt)}"
          } else {
            snapshot.summaryText
          }
        Text(
          text = subText,
          style = TextStyle(color = textMuted, fontSize = 11.sp),
          maxLines = 1,
        )
      }

      if (readyDownloadCount > 0) {
        Spacer(modifier = GlanceModifier.width(6.dp))
        Row(
          modifier =
            GlanceModifier.cornerRadius(10.dp)
              .background(primaryBtnBg)
              .clickable(
                actionStartService(
                  intent = serviceIntent(context, WidgetSyncService.ACTION_DOWNLOAD_ALL),
                  isForegroundService = true,
                ),
              )
              .padding(horizontal = 8.dp, vertical = 7.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Image(
            provider = ImageProvider(R.drawable.ic_widget_download),
            contentDescription = context.getString(R.string.cd_widget_download),
            colorFilter = ColorFilter.tint(onPrimary),
            modifier = GlanceModifier.size(14.dp),
          )
          Spacer(modifier = GlanceModifier.width(4.dp))
          Text(
            text = if (readyDownloadCount == 1) "Get" else "All ($readyDownloadCount)",
            style = TextStyle(color = onPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
          )
        }
      }

      Spacer(modifier = GlanceModifier.width(6.dp))

      Box(
        modifier =
          GlanceModifier.size(34.dp)
            .cornerRadius(10.dp)
            .background(chipBg)
            .clickable(
              actionStartService(
                intent = serviceIntent(context, WidgetSyncService.ACTION_REFRESH),
                isForegroundService = true,
              ),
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

    if (orderedRepos.isEmpty()) {
      Box(
        modifier =
          GlanceModifier.fillMaxSize()
            .cornerRadius(14.dp)
            .background(cardColor)
            .clickable(actionStartActivity(openAppIntent(context)))
            .padding(14.dp),
        contentAlignment = Alignment.Center,
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Text(
            text = "No repos tracked",
            style = TextStyle(color = textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
          )
          Spacer(modifier = GlanceModifier.height(4.dp))
          Text(
            text = "Tap to add GitHub repos",
            style = TextStyle(color = textMuted, fontSize = 11.sp),
            maxLines = 1,
          )
        }
      }
    } else {
      LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
        items(orderedRepos, itemId = { it.repoSlug.hashCode().toLong() }) { item ->
          val accent =
            when (item.stage) {
              WidgetRepoStage.STAGED, WidgetRepoStage.READY, WidgetRepoStage.INSTALLED -> emerald
              WidgetRepoStage.BUILDING, WidgetRepoStage.DOWNLOADING -> cyan
              WidgetRepoStage.QUEUED -> amber
              WidgetRepoStage.FAILED -> errorColor
              WidgetRepoStage.IDLE -> textMuted
            }

          val isEffectivelyInstalled = item.isEffectivelyInstalled
          val displayProgress =
            WidgetSyncEngine.resolveSimulatedProgressFloat(
              item = item,
              snapshotUpdatedAtMs = snapshot.updatedAt,
            )
          val displayPercent = (displayProgress * 100f).toInt().coerceIn(0, 100)
          val isActiveBuild =
            item.stage == WidgetRepoStage.BUILDING ||
              item.stage == WidgetRepoStage.QUEUED ||
              item.stage == WidgetRepoStage.DOWNLOADING
          val cardClickAction =
            when {
              !isEffectivelyInstalled && item.stage == WidgetRepoStage.STAGED && item.stagedApkPath.isNotBlank() ->
                actionStartActivity(installApkIntent(context, item.stagedApkPath, item.stagedFolderPath))
              isEffectivelyInstalled && item.apkPackageName.isNotBlank() -> {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(item.apkPackageName)
                if (launchIntent != null) {
                  actionStartActivity(launchIntent.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                } else {
                  actionStartActivity(openAppIntent(context))
                }
              }
              !isEffectivelyInstalled && item.stage == WidgetRepoStage.READY && item.downloadUrl.isNotBlank() ->
                actionStartService(
                  intent =
                    serviceIntent(
                      context = context,
                      action = WidgetSyncService.ACTION_DOWNLOAD_REPO,
                      repoSlug = item.repoSlug,
                    ),
                  isForegroundService = true,
                )
              item.stage == WidgetRepoStage.FAILED && item.htmlUrl.isNotBlank() ->
                actionStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl)))
              else ->
                actionStartActivity(openAppIntent(context))
            }

          Column(modifier = GlanceModifier.fillMaxWidth().padding(bottom = 7.dp)) {
            Column(
              modifier =
                GlanceModifier.fillMaxWidth()
                  .cornerRadius(14.dp)
                  .background(cardColor)
                  .clickable(cardClickAction)
                  .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
              Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = item.repoSlug,
                  style =
                    TextStyle(color = textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold),
                  maxLines = 1,
                  modifier = GlanceModifier.defaultWeight(),
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                if (!isEffectivelyInstalled && item.stage == WidgetRepoStage.STAGED && item.stagedApkPath.isNotBlank()) {
                  Box(
                    modifier =
                      GlanceModifier.cornerRadius(8.dp)
                        .background(chipBg)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                  ) {
                    Text(
                      text = if (item.isInstalledOnDevice) "UPDATE" else "NEW",
                      style = TextStyle(color = amber, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                      maxLines = 1,
                    )
                  }
                  Spacer(modifier = GlanceModifier.width(4.dp))
                  Box(
                    modifier =
                      GlanceModifier.cornerRadius(8.dp)
                        .background(primaryBtnBg)
                        .clickable(
                          actionStartActivity(
                            installApkIntent(context, item.stagedApkPath, item.stagedFolderPath),
                          ),
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                  ) {
                    Text(
                      text = if (item.isInstalledOnDevice) "Update" else "Install",
                      style = TextStyle(color = onPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                      maxLines = 1,
                    )
                  }
                } else if (!isEffectivelyInstalled && item.stage == WidgetRepoStage.READY && item.downloadUrl.isNotBlank()) {
                  Box(
                    modifier =
                      GlanceModifier.cornerRadius(8.dp)
                        .background(chipBg)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                  ) {
                    Text(
                      text = if (item.isInstalledOnDevice) "UPDATE" else "NEW",
                      style = TextStyle(color = amber, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                      maxLines = 1,
                    )
                  }
                  Spacer(modifier = GlanceModifier.width(4.dp))
                  Box(
                    modifier =
                      GlanceModifier.cornerRadius(8.dp)
                        .background(primaryBtnBg)
                        .clickable(
                          actionStartService(
                            intent =
                              serviceIntent(
                                context = context,
                                action = WidgetSyncService.ACTION_DOWNLOAD_REPO,
                                repoSlug = item.repoSlug,
                              ),
                            isForegroundService = true,
                          ),
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                  ) {
                    Text(
                      text = "Get",
                      style = TextStyle(color = onPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                      maxLines = 1,
                    )
                  }
                } else {
                  Box(
                    modifier =
                      GlanceModifier.cornerRadius(8.dp)
                        .background(chipBg)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                  ) {
                    Text(
                      text =
                        when {
                          isEffectivelyInstalled -> "INSTALLED"
                          isActiveBuild && item.badgeText.endsWith("%") -> "$displayPercent%"
                          else -> item.badgeText
                        },
                      style = TextStyle(color = accent, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                      maxLines = 1,
                    )
                  }
                }
              }

              Spacer(modifier = GlanceModifier.height(5.dp))

              if (item.stage == WidgetRepoStage.BUILDING || item.stage == WidgetRepoStage.QUEUED) {
                Row(
                  modifier = GlanceModifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = "Building",
                    style = TextStyle(color = accent, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    maxLines = 1,
                  )
                  Spacer(modifier = GlanceModifier.width(6.dp))
                  LinearProgressIndicator(
                    progress = displayProgress,
                    modifier = GlanceModifier.defaultWeight().height(5.dp).cornerRadius(4.dp),
                    color = accent,
                    backgroundColor = trackColor,
                  )
                }
              } else {
                LinearProgressIndicator(
                  progress = displayProgress,
                  modifier = GlanceModifier.fillMaxWidth().height(5.dp).cornerRadius(4.dp),
                  color = accent,
                  backgroundColor = trackColor,
                )
              }

              Spacer(modifier = GlanceModifier.height(4.dp))

              Text(
                text =
                  if (isEffectivelyInstalled) {
                    WidgetSyncEngine.formatInstalledDetail(item.runNumber, item.installedAtMs)
                  } else {
                    item.detailText
                  },
                style = TextStyle(color = textMuted, fontSize = 10.sp),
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

private fun openAppIntent(context: Context): Intent =
  Intent(context, MainActivity::class.java).apply {
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
  }

private fun installApkIntent(context: Context, apkPath: String, folderPath: String): Intent =
  Intent(context, InstallTrampolineActivity::class.java).apply {
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    putExtra(WidgetNotificationHelper.EXTRA_INSTALL_APK_PATH, apkPath)
    if (folderPath.isNotBlank()) {
      putExtra(WidgetNotificationHelper.EXTRA_STAGED_FOLDER_PATH, folderPath)
    }
  }

private fun serviceIntent(
  context: Context,
  action: String,
  repoSlug: String? = null,
): Intent =
  Intent(context, WidgetSyncService::class.java).apply {
    this.action = action
    if (!repoSlug.isNullOrBlank()) putExtra(WidgetSyncService.EXTRA_REPO_SLUG, repoSlug)
  }
