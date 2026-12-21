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

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    deepLinkArchiveId = extractArchiveId(intent)

    setContent {
      ArchiveWatcherTheme {
        MainScreen(viewModel = viewModel, initialArchiveId = deepLinkArchiveId)
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    deepLinkArchiveId = extractArchiveId(intent)
  }

  private fun extractArchiveId(intent: Intent?): Long? {
    val id = intent?.getLongExtra(NotificationHelper.EXTRA_ARCHIVE_ID, -1L) ?: -1L
    return id.takeIf { it > 0L }
  }
}
