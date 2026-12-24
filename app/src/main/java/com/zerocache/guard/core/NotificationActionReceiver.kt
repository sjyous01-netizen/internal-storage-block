package com.zerocache.guard.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zerocache.guard.cleaner.CacheAccessibilityService
import com.zerocache.guard.watchdog.StorageWatchdogService

/**
 * Broadcast sink for notification action buttons. Notifications cannot reliably
 * start services on Android 12+ when the app is backgrounded, so every action
 * button targets this exported=false receiver instead.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_CANCEL_ACCESSIBILITY -> CacheAccessibilityService.requestCancel()
            ACTION_STOP_WATCHDOG -> StorageWatchdogService.stop(context)
            else -> Unit
        }
    }

    companion object {
        const val ACTION_CANCEL_ACCESSIBILITY = "com.zerocache.guard.action.CANCEL_ACCESSIBILITY"
        const val ACTION_STOP_WATCHDOG = "com.zerocache.guard.action.STOP_WATCHDOG"
    }
}
