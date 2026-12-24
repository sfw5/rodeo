package com.example.engine

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles lightweight notification confirmation actions (such as "Skip / Cancel" on an install
 * confirmation notification) without forcing an Activity to open.
 */
class ApkInstallConfirmReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action == ACTION_DISMISS_CONFIRM) {
      val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
      if (notifId > 0) {
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        mgr?.cancel(notifId)
      }
    }
  }

  companion object {
    const val ACTION_DISMISS_CONFIRM = "com.example.action.DISMISS_INSTALL_CONFIRM"
    const val EXTRA_NOTIF_ID = "extra_notif_id"
  }
}
