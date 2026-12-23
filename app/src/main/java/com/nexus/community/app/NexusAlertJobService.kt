package com.nexus.community.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build

/**
 * v1.9.63 SWIPE-PROOF & ZERO-FGS ANDROID JOBSCHEDULER WORKER:
 * - Managed by Android System Server -> Survives swiping Nexus from Recent Apps & device reboot!
 * - NOT a Foreground Service -> NEVER shows "Nexus Eco Sync" & NEVER triggers Android "Active apps" warning!
 * - Checks Supabase apk_alert beacon, Incoming Calls, 1:1 DMs & Group Chats (0 Firestore reads!).
 */
class NexusAlertJobService : JobService() {

    companion object {
        private const val JOB_ID = 7963

        fun scheduleNext(ctx: Context, delayMs: Long = 120000L) {
            try {
                val prefs = ctx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
                val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
                if (savedUser.isBlank() || prefs.getBoolean("decoy_mode_active", false)) {
                    cancel(ctx)
                    return
                }
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val minDelay = delayMs.coerceAtLeast(60000L)
                val maxDelay = (minDelay + 90000L).coerceAtLeast(150000L)
                val comp = ComponentName(ctx.applicationContext, NexusAlertJobService::class.java)
                val b = JobInfo.Builder(JOB_ID, comp)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(minDelay)
                    .setOverrideDeadline(maxDelay)
                    .setPersisted(true)
                js.schedule(b.build())
            } catch (_: Exception) {}
        }

        fun cancel(ctx: Context) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                js?.cancel(JOB_ID)
            } catch (_: Exception) {}
        }
    }

    @Volatile private var workerThread: Thread? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        val prefs = appCtx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean("decoy_mode_active", false)) {
            jobFinished(params, false)
            return false
        }
        val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
        if (savedUser.isBlank()) {
            jobFinished(params, false)
            return false
        }
        if (MainActivity.isForeground) {
            jobFinished(params, false)
            return false
        }

        workerThread = Thread {
            try {
                MonitorWakeReceiver.runDirectCheck(appCtx, savedUser)
            } catch (_: Exception) {
            } finally {
                val eco = prefs.getBoolean(CallMonitorService.KEY_BATTERY_ECO, false)
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                val screenOn = try { pm?.isInteractive == true } catch (_: Exception) { false }
                // v1.9.65 ULTRA-LOW-BATTERY CADENCE: 2 min when phone active, 5 min when screen locked / Eco (Zero WakeLock, Zero AlarmManager!)
                val hasFcm = (prefs.getString(NexusFcmService.KEY_FCM_TOKEN, "") ?: "").length >= 20 &&
                    prefs.getBoolean(NexusFcmService.KEY_FCM_SERVER_READY, false)
                val nextDelay = when {
                    hasFcm -> 300000L
                    eco -> 180000L
                    screenOn -> 90000L
                    else -> 150000L
                }
                try { jobFinished(params, false) } catch (_: Exception) {}
                scheduleNext(appCtx, nextDelay)
            }
        }.also { it.start() }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        try { workerThread?.interrupt() } catch (_: Exception) {}
        workerThread = null
        return true
    }
}
