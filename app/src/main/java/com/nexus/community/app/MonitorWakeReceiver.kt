package com.nexus.community.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * v1.7.5 Doze-Safe & Swipe-Safe Lock-Screen Wake Receiver
 * Ensures background notifications (1:1 DM, Group Chat, Calls & Activity) keep arriving
 * even when the screen is locked in Android Doze mode or the user swipes Nexus from Recents!
 */
class MonitorWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
        if (savedUser.isBlank()) return

        val action = intent?.action ?: ""
        val inst = CallMonitorService.activeInstance
        if (action == CallMonitorService.ACTION_DOZE_HEARTBEAT && inst != null) {
            inst.triggerImmediateDozeCheck()
            return
        }

        val svcIntent = Intent(context, CallMonitorService::class.java).apply {
            putExtra("fromWakeAlarm", true)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
        } catch (_: Exception) {
            try { context.startService(svcIntent) } catch (_: Exception) {}
        }
    }
}
