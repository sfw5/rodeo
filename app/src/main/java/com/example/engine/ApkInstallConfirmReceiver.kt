package com.example.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.widget.WidgetNotificationHelper

/**
 * Handles lightweight notification confirmation actions (such as "Skip / Cancel" on an install
 * confirmation notification) without forcing an Activity to open.
 */
class ApkInstallConfirmReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action == ACTION_DISMISS_CONFIRM) {
      val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
      WidgetNotificationHelper.onDismissConfirmNotification(context, notifId)
    }
  }

  companion object {
    const val ACTION_DISMISS_CONFIRM = "com.example.action.DISMISS_INSTALL_CONFIRM"
    const val EXTRA_NOTIF_ID = "extra_notif_id"
  }
}
