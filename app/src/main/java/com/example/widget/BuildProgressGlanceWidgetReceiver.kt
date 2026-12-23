package com.example.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BuildProgressGlanceWidgetReceiver : GlanceAppWidgetReceiver() {
  override val glanceAppWidget: GlanceAppWidget = BuildProgressGlanceWidget()

  override fun onEnabled(context: Context) {
    super.onEnabled(context)
    WidgetPeriodicSyncJobService.ensureScheduled(context)
  }

  override fun onUpdate(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetIds: IntArray,
  ) {
    super.onUpdate(context, appWidgetManager, appWidgetIds)
    WidgetPeriodicSyncJobService.ensureScheduled(context)
    val appCtx = context.applicationContext
    if (!WidgetSyncEngine.loadConfig(appCtx).autoWatchEnabled) return
    val pendingResult = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
      try {
        WidgetSyncEngine.syncIfStale(appCtx, minIntervalMs = 60_000L)
      } finally {
        pendingResult.finish()
      }
    }
  }
}
