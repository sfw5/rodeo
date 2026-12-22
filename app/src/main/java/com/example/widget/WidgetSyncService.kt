package com.example.widget

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class WidgetSyncService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var activeTasks = 0
  private var packageReceiverRegistered = false

  private val packageInstallReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REPLACED) return
        val pkgName = intent.data?.schemeSpecificPart ?: return
        val cfg = WidgetSyncEngine.loadConfig(context)
        if (!cfg.notificationsEnabled) return
        val normPkg = pkgName.lowercase().replace(Regex("[^a-z0-9]"), "")
        val matchedRepo =
          cfg.trackedRepos.firstOrNull { slug ->
            val repoToken = slug.substringAfter("/").lowercase().replace(Regex("[^a-z0-9]"), "")
            repoToken.length >= 3 && normPkg.contains(repoToken)
          } ?: return
        WidgetNotificationHelper.showInstalledNotification(context, pkgName, matchedRepo)
      }
    }

  override fun onCreate() {
    super.onCreate()
    WidgetNotificationHelper.ensureChannels(this)
    registerInstallReceiver()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action ?: ACTION_REFRESH
    val initialText =
      when (action) {
        ACTION_DOWNLOAD_ALL -> "Downloading ready builds…"
        ACTION_DOWNLOAD_REPO -> "Downloading build ZIP…"
        else -> "Checking GitHub builds…"
      }
    startForegroundCompat(initialText)

    synchronized(this) { activeTasks++ }
    scope.launch {
      try {
        when (action) {
          ACTION_REFRESH -> {
            WidgetSyncEngine.syncAllRepos(applicationContext)
          }

          ACTION_DOWNLOAD_REPO -> {
            val slug = intent?.getStringExtra(EXTRA_REPO_SLUG).orEmpty()
            if (slug.isNotBlank()) {
              WidgetSyncEngine.downloadAndExtractRepo(applicationContext, slug)
            }
          }

          ACTION_DOWNLOAD_ALL -> {
            val readyRepos =
              WidgetSyncEngine.loadSnapshot(applicationContext)
                .repos
                .filter { it.stage == WidgetRepoStage.READY && it.downloadUrl.isNotBlank() }
                .map { it.repoSlug }
            for (slug in readyRepos) {
              WidgetSyncEngine.downloadAndExtractRepo(applicationContext, slug)
            }
          }
        }
      } finally {
        finishOneTask()
      }
    }
    return START_NOT_STICKY
  }

  private fun finishOneTask() {
    val shouldStop =
      synchronized(this) {
        activeTasks = (activeTasks - 1).coerceAtLeast(0)
        activeTasks == 0
      }
    if (shouldStop) {
      stopSelf()
    }
  }

  private fun startForegroundCompat(text: String) {
    val notif = WidgetNotificationHelper.buildSyncNotification(this, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        WidgetNotificationHelper.SYNC_NOTIF_ID,
        notif,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
      )
    } else {
      startForeground(WidgetNotificationHelper.SYNC_NOTIF_ID, notif)
    }
  }

  private fun registerInstallReceiver() {
    if (packageReceiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction(Intent.ACTION_PACKAGE_ADDED)
        addAction(Intent.ACTION_PACKAGE_REPLACED)
        addDataScheme("package")
      }
    runCatching {
      ContextCompat.registerReceiver(
        this,
        packageInstallReceiver,
        filter,
        ContextCompat.RECEIVER_EXPORTED,
      )
      packageReceiverRegistered = true
    }
  }

  override fun onDestroy() {
    if (packageReceiverRegistered) {
      runCatching { unregisterReceiver(packageInstallReceiver) }
      packageReceiverRegistered = false
    }
    scope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    const val ACTION_REFRESH = "com.example.widget.ACTION_REFRESH"
    const val ACTION_DOWNLOAD_REPO = "com.example.widget.ACTION_DOWNLOAD_REPO"
    const val ACTION_DOWNLOAD_ALL = "com.example.widget.ACTION_DOWNLOAD_ALL"
    const val EXTRA_REPO_SLUG = "extra_repo_slug"

    fun start(context: Context, action: String, repoSlug: String? = null) {
      val intent =
        Intent(context, WidgetSyncService::class.java).apply {
          this.action = action
          if (!repoSlug.isNullOrBlank()) putExtra(EXTRA_REPO_SLUG, repoSlug)
        }
      ContextCompat.startForegroundService(context, intent)
    }
  }
}
