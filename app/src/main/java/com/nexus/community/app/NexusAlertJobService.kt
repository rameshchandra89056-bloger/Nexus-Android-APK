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

        fun scheduleNext(ctx: Context, delayMs: Long = 35000L) {
            try {
                val prefs = ctx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
                val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
                if (savedUser.isBlank() || prefs.getBoolean("decoy_mode_active", false)) {
                    cancel(ctx)
                    return
                }
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val minDelay = delayMs.coerceAtLeast(20000L)
                val maxDelay = (minDelay + 55000L).coerceAtLeast(75000L)
                val comp = ComponentName(ctx.applicationContext, NexusAlertJobService::class.java)
                val b = JobInfo.Builder(JOB_ID, comp)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(minDelay)
                    .setOverrideDeadline(maxDelay)
                    .setPersisted(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    b.setRequiresBatteryNotLow(false)
                }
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
            val eco = prefs.getBoolean(CallMonitorService.KEY_BATTERY_ECO, false)
            scheduleNext(appCtx, if (eco) 90000L else 45000L)
            jobFinished(params, false)
            return false
        }

        workerThread = Thread {
            try {
                MonitorWakeReceiver.runDirectCheck(appCtx, savedUser)
            } catch (_: Exception) {
            } finally {
                val eco = prefs.getBoolean(CallMonitorService.KEY_BATTERY_ECO, false)
                val nextDelay = if (eco) 90000L else 35000L
                // v1.9.64 OEM FIX: Finish active job FIRST so Realme/ColorOS/MIUI JobScheduler never drops the same-ID reschedule!
                try { jobFinished(params, false) } catch (_: Exception) {}
                scheduleNext(appCtx, nextDelay)
                CallMonitorService.scheduleFailsafeWakeAlarm(appCtx, nextDelay + 15000L)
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
