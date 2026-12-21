package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.engine.NotificationHelper
import com.example.ui.MainScreen
import com.example.ui.WatcherViewModel
import com.example.ui.theme.ArchiveWatcherTheme

class MainActivity : ComponentActivity() {
  private val viewModel: WatcherViewModel by viewModels()
  private var deepLinkArchiveId by mutableStateOf<Long?>(null)
  private var deepLinkOpenWatcher by mutableStateOf(false)
  private var deepLinkApprovalId by mutableStateOf<Long?>(null)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    consumeIntent(intent)

    setContent {
      ArchiveWatcherTheme {
        MainScreen(
          viewModel = viewModel,
          initialArchiveId = deepLinkArchiveId,
          openWatcherTab = deepLinkOpenWatcher,
          promptApprovalId = deepLinkApprovalId,
          onDeepLinkConsumed = {
            deepLinkOpenWatcher = false
            deepLinkApprovalId = null
          },
        )
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    consumeIntent(intent)
  }

  private fun consumeIntent(intent: Intent?) {
    if (intent == null) return
    val openWatcher = intent.getBooleanExtra(NotificationHelper.EXTRA_OPEN_WATCHER, false)
    val approvalId =
      intent.getLongExtra(NotificationHelper.EXTRA_PROMPT_APPROVAL_ID, -1L).takeIf { it > 0L }
    val archiveId =
      intent.getLongExtra(NotificationHelper.EXTRA_ARCHIVE_ID, -1L).takeIf { it > 0L }

    if (approvalId != null) {
      deepLinkOpenWatcher = true
      deepLinkApprovalId = approvalId
      deepLinkArchiveId = null
    } else if (archiveId != null) {
      deepLinkOpenWatcher = false
      deepLinkApprovalId = null
      deepLinkArchiveId = archiveId
    } else if (openWatcher) {
      deepLinkOpenWatcher = true
      deepLinkApprovalId = null
      deepLinkArchiveId = null
    }
  }
}
