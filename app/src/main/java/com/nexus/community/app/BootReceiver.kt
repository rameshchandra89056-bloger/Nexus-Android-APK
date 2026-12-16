package com.nexus.community.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_BOOT_COMPLETED == intent.action || Intent.ACTION_MY_PACKAGE_REPLACED == intent.action) {
            val prefs = context.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
            val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
            if (savedUser.isNotBlank()) {
                CallMonitorService.startForUser(context, savedUser)
            }
        }
    }
}
