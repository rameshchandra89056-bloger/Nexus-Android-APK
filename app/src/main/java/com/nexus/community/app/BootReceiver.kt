package com.nexus.community.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val act = intent.action
        if (Intent.ACTION_BOOT_COMPLETED == act ||
            Intent.ACTION_MY_PACKAGE_REPLACED == act ||
            "android.intent.action.QUICKBOOT_POWERON" == act ||
            "com.htc.intent.action.QUICKBOOT_POWERON" == act
        ) {
            val prefs = context.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
            val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
            if (savedUser.isNotBlank()) {
                NexusAlertJobService.scheduleNext(context, 25000L)
                CallMonitorService.scheduleFailsafeWakeAlarm(context, 40000L)
            }
        }
    }
}
