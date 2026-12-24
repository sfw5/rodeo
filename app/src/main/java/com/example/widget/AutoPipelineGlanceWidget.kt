package com.example.widget

import android.appwidget.AppWidgetManager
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
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.example.AutoPipelineTrampolineActivity
import com.example.R
import com.example.engine.ExportFolderWatcher
import com.example.engine.TermuxApkBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class AutoPipelineStatus(val wire: String, val shortLabel: String) {
  READY("ready", "AUTO"),
  RUNNING("running", "RUN…"),
  DONE("done", "DONE"),
  SETUP("setup", "SETUP");

  companion object {
    fun fromWire(value: String?): AutoPipelineStatus =
      entries.firstOrNull { it.wire == value } ?: READY
  }
}

data class AutoPipelineWidgetState(
  val status: AutoPipelineStatus = AutoPipelineStatus.READY,
  val detail: String = "",
  val updatedAtMs: Long = 0L,
)

object AutoPipelineWidgetEngine {
  private const val PREFS_NAME = "auto_pipeline_widget_prefs"
  private const val KEY_STATUS = "pipeline_status"
  private const val KEY_DETAIL = "pipeline_detail"
  private const val KEY_UPDATED_AT = "pipeline_updated_at"
  private const val STALE_RUNNING_TIMEOUT_MS = 90_000L

  fun loadState(context: Context, nowMs: Long = System.currentTimeMillis()): AutoPipelineWidgetState {
    val appCtx = context.applicationContext
    val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    var status = AutoPipelineStatus.fromWire(prefs.getString(KEY_STATUS, AutoPipelineStatus.READY.wire))
    val detail = prefs.getString(KEY_DETAIL, "").orEmpty()
    val updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L)

    if (status == AutoPipelineStatus.RUNNING && updatedAt > 0L && (nowMs - updatedAt) > STALE_RUNNING_TIMEOUT_MS) {
      status = AutoPipelineStatus.READY
    }

    val termuxCfg = TermuxApkBuilder.loadConfig(appCtx)
    val exportCfg = ExportFolderWatcher.loadConfig(appCtx)
    val needsSetup =
      (termuxCfg.isTermuxInstalled && !termuxCfg.hasRunCommandPermission) ||
        (!termuxCfg.isTermuxInstalled && exportCfg.treeUri.isBlank())
    if (needsSetup && status == AutoPipelineStatus.READY) {
      status = AutoPipelineStatus.SETUP
    } else if (!needsSetup && status == AutoPipelineStatus.SETUP) {
      status = AutoPipelineStatus.READY
    }

    return AutoPipelineWidgetState(
      status = status,
      detail = detail,
      updatedAtMs = updatedAt,
    )
  }

  suspend fun saveAndUpdateWidget(
    context: Context,
    status: AutoPipelineStatus,
    detail: String = "",
  ) {
    val appCtx = context.applicationContext
    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_STATUS, status.wire)
      .putString(KEY_DETAIL, detail)
      .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
      .commit()
    runCatching { AutoPipelineGlanceWidget().updateAll(appCtx) }
  }
}

class AutoPipelineGlanceWidget : GlanceAppWidget() {

  override val sizeMode: SizeMode = SizeMode.Single

  override suspend fun provideGlance(context: Context, id: GlanceId) {
    val state = AutoPipelineWidgetEngine.loadState(context)
    provideContent {
      GlanceTheme {
        AutoPipelineWidgetContent(context = context, state = state)
      }
    }
  }
}

@Composable
private fun AutoPipelineWidgetContent(
  context: Context,
  state: AutoPipelineWidgetState,
) {
  val bgColor = ColorProvider(day = Color(0xFFF2F7F6), night = Color(0xFF0A1114))
  val chipBg = ColorProvider(day = Color(0xFFE5EFEC), night = Color(0xFF18272E))
  val textPrimary = ColorProvider(day = Color(0xFF0F2026), night = Color(0xFFEAF6F3))
  val emerald = ColorProvider(day = Color(0xFF047857), night = Color(0xFF34D399))
  val cyan = ColorProvider(day = Color(0xFF0369A1), night = Color(0xFF38BDF8))
  val amber = ColorProvider(day = Color(0xFFB45309), night = Color(0xFFFBBF24))

  val accent =
    when (state.status) {
      AutoPipelineStatus.READY, AutoPipelineStatus.DONE -> emerald
      AutoPipelineStatus.RUNNING -> cyan
      AutoPipelineStatus.SETUP -> amber
    }

  val tapIntent =
    Intent(context, AutoPipelineTrampolineActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }

  Box(
    modifier =
      GlanceModifier.fillMaxSize()
        .appWidgetBackground()
        .background(bgColor)
        .pipelineWidgetCorner()
        .clickable(actionStartActivity(tapIntent))
        .padding(6.dp),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier =
          GlanceModifier.size(28.dp)
            .cornerRadius(10.dp)
            .background(chipBg),
        contentAlignment = Alignment.Center,
      ) {
        Image(
          provider = ImageProvider(R.drawable.ic_widget_pipeline),
          contentDescription = context.getString(R.string.cd_widget_auto_pipeline),
          colorFilter = ColorFilter.tint(accent),
          modifier = GlanceModifier.size(18.dp),
        )
      }
      Spacer(modifier = GlanceModifier.height(3.dp))
      Text(
        text = state.status.shortLabel,
        style =
          TextStyle(
            color = if (state.status == AutoPipelineStatus.READY) textPrimary else accent,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
          ),
        maxLines = 1,
      )
    }
  }
}

private fun GlanceModifier.pipelineWidgetCorner(): GlanceModifier =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    this.cornerRadius(android.R.dimen.system_app_widget_background_radius)
  } else {
    this.cornerRadius(16.dp)
  }

class AutoPipelineGlanceWidgetReceiver : GlanceAppWidgetReceiver() {
  override val glanceAppWidget: GlanceAppWidget = AutoPipelineGlanceWidget()

  override fun onUpdate(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetIds: IntArray,
  ) {
    super.onUpdate(context, appWidgetManager, appWidgetIds)
    val appCtx = context.applicationContext
    val pendingResult = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
      try {
        AutoPipelineGlanceWidget().updateAll(appCtx)
      } finally {
        pendingResult.finish()
      }
    }
  }
}
