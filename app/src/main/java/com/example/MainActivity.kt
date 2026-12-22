package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.ui.MainScreen
import com.example.ui.ZipAppViewModel
import com.example.ui.theme.ArchiveWatcherTheme
import com.example.widget.WidgetNotificationHelper

class MainActivity : ComponentActivity() {
  private val viewModel: ZipAppViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    handleIncomingIntent(intent)

    setContent {
      ArchiveWatcherTheme {
        MainScreen(viewModel = viewModel)
      }
    }
  }

  override fun onResume() {
    super.onResume()
    viewModel.refreshWidgetStateFromDisk()
    viewModel.refreshFolders()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleIncomingIntent(intent)
  }

  private fun handleIncomingIntent(intent: Intent?) {
    if (intent == null) return
    val stagedFolder = intent.getStringExtra(WidgetNotificationHelper.EXTRA_STAGED_FOLDER_PATH)
    if (!stagedFolder.isNullOrBlank()) {
      viewModel.focusExtractedFolder(stagedFolder)
      return
    }
    if (intent.action == Intent.ACTION_VIEW) {
      val uri = intent.data ?: return
      viewModel.extractZip(uri)
    }
  }
}
