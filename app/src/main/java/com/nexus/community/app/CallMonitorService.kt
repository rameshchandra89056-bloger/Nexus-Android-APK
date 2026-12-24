package com.nexus.community.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * v1.9.66 ZERO-FGS / ZERO-BATTERY-DRAIN NOTIFICATION & CHANNEL HELPER:
 * - Zero Foreground Service -> NEVER shows "Nexus Eco Sync" & NEVER triggers Android "Active apps" warning!
 * - Zero AlarmManager wake loop & Zero PARTIAL_WAKE_LOCK -> 100% OS-batched Doze-safe JobScheduler only!
 * - 100% clean compile on Android compileSdk 34 / Kotlin 1.9.24 (removed API-35-only onTimeout override!).
 */
class CallMonitorService : Service() {

    companion object {
        const val CHANNEL_BG = "nexus_bg_service"
        const val CHANNEL_CALL = "nexus_incoming_call_v1989"
        const val CHANNEL_DM = "nexus_dm_alerts_v1928"
        const val ACTION_DOZE_HEARTBEAT = "com.nexus.community.app.ACTION_DOZE_HEARTBEAT"
        const val ACTION_RESTART_MONITOR = "com.nexus.community.app.ACTION_RESTART_MONITOR"
        const val NOTIF_BG_ID = 1001
        const val NOTIF_CALL_ID = 2002
        const val NOTIF_DM_ID = 3003
        const val NOTIF_GRP_ID = 4004
        const val PREFS_NAME = "nexus_native_prefs"
        const val KEY_USERNAME = "active_username"
        const val KEY_SB_TOKEN = "sb_access_token"
        const val KEY_BATTERY_ECO = "battery_eco_mode"
        const val KEY_LAST_DM_TS = "last_notified_dm_ts"
        const val KEY_LAST_GRP_TS = "last_notified_grp_ts"
        const val KEY_LAST_NTF_TS = "last_notified_ntf_ts"
        const val KEY_LAST_POST_TS = "last_notified_post_ts"
        const val KEY_LAST_BEACON_TS = "last_notified_beacon_ts"
        const val KEY_SB_PAUSED_UNTIL = "sb_paused_until_ms"
        const val FIRESTORE_BASE = "https://firestore.googleapis.com/v1/projects/nexus-community-bf99c/databases/(default)/documents"
        const val SB_DIRECT_BASE = "https://fegmtyoxijvktoxtealo.supabase.co/rest/v1"
        const val SB_PROXY_BASE = "https://nexus-community01.vercel.app/sb/rest/v1"
        const val SB_PUB_KEY = "sb_publishable_jpH6tVu1sCNSwLmgvRTxrw_w8xq5thV"

        @Volatile var lastAlertedCallId: String = ""
        @Volatile var sbQuotaPausedUntilMs: Long = 0L
        @Volatile private var cachedLargeIcon: Bitmap? = null
        private val notifDedupeMap = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private const val KEY_LAST_DEDUPE_SIG = "nx_last_notif_dedupe_sig"
        private const val KEY_LAST_DEDUPE_TS = "nx_last_notif_dedupe_ts"

        fun shouldSuppressDuplicateNotif(ctx: Context, type: String, fromOrTitle: String, body: String, windowMs: Long = 25000L): Boolean {
            return try {
                val cleanBody = body.lowercase().replace(Regex("\\s+"), " ").trim().take(55)
                val cleanFrom = fromOrTitle.lowercase().replace(Regex("[^a-z0-9_.-]"), "").take(32)
                val sig = "${type.lowercase().trim()}|$cleanFrom|$cleanBody"
                val now = System.currentTimeMillis()
                val prevMem = notifDedupeMap[sig] ?: 0L
                if (prevMem > 0L && (now - prevMem) in 0L..windowMs) return true
                val prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val prevSig = prefs.getString(KEY_LAST_DEDUPE_SIG, "") ?: ""
                val prevTs = prefs.getLong(KEY_LAST_DEDUPE_TS, 0L)
                if (prevSig == sig && (now - prevTs) in 0L..windowMs) {
                    notifDedupeMap[sig] = prevTs
                    return true
                }
                notifDedupeMap[sig] = now
                if (notifDedupeMap.size > 80) {
                    val cutoff = now - (windowMs * 2)
                    notifDedupeMap.entries.removeIf { it.value < cutoff }
                }
                prefs.edit().putString(KEY_LAST_DEDUPE_SIG, sig).putLong(KEY_LAST_DEDUPE_TS, now).apply()
                false
            } catch (_: Exception) {
                false
            }
        }

        fun getNexusLargeIcon(ctx: Context): Bitmap? {
            cachedLargeIcon?.let { if (!it.isRecycled) return it }
            return try {
                val rawBmp = BitmapFactory.decodeResource(ctx.resources, R.mipmap.ic_launcher)
                if (rawBmp != null) {
                    cachedLargeIcon = rawBmp
                    return rawBmp
                }
                val dr = ContextCompat.getDrawable(ctx, R.mipmap.ic_launcher)
                    ?: ContextCompat.getDrawable(ctx, R.drawable.ic_launcher_foreground)
                    ?: return null
                val sz = 192
                val outBmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(outBmp)
                dr.setBounds(0, 0, sz, sz)
                dr.draw(canvas)
                cachedLargeIcon = outBmp
                outBmp
            } catch (_: Exception) { null }
        }

        fun isSbPaused(ctx: Context): Boolean {
            val now = System.currentTimeMillis()
            if (now < sbQuotaPausedUntilMs) return true
            val pUntil = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getLong(KEY_SB_PAUSED_UNTIL, 0L)
            if (now < pUntil) { sbQuotaPausedUntilMs = pUntil; return true }
            return false
        }

        fun markSbPaused(ctx: Context, durationMs: Long = 180000L) {
            val until = System.currentTimeMillis() + durationMs
            sbQuotaPausedUntilMs = until
            ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putLong(KEY_SB_PAUSED_UNTIL, until).apply()
        }

        fun cancelLegacyWakeAlarm(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                for (pair in arrayOf(Pair(7101, ACTION_DOZE_HEARTBEAT), Pair(7102, ACTION_RESTART_MONITOR))) {
                    val i = Intent(ctx, MonitorWakeReceiver::class.java).apply { action = pair.second }
                    val pi = PendingIntent.getBroadcast(ctx, pair.first, i, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                    if (pi != null) {
                        am.cancel(pi)
                        pi.cancel()
                    }
                }
            } catch (_: Exception) {}
        }

        fun startForUser(ctx: Context, username: String) {
            val clean = username.trim().lowercase()
            if (clean.isEmpty()) return
            val prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val prevU = prefs.getString(KEY_USERNAME, "") ?: ""
            val ed = prefs.edit().putString(KEY_USERNAME, clean)
            if (prevU.isNotEmpty() && prevU != clean) {
                ed.remove(KEY_LAST_DM_TS).remove(KEY_LAST_GRP_TS).remove(KEY_LAST_NTF_TS).remove(KEY_LAST_POST_TS).remove(KEY_LAST_BEACON_TS)
            }
            val nowInit = System.currentTimeMillis()
            if (!prefs.contains(KEY_LAST_DM_TS) || prevU != clean) ed.putLong(KEY_LAST_DM_TS, nowInit - 600000L)
            if (!prefs.contains(KEY_LAST_GRP_TS) || prevU != clean) ed.putLong(KEY_LAST_GRP_TS, nowInit - 600000L)
            if (!prefs.contains(KEY_LAST_BEACON_TS) || prevU != clean) ed.putLong(KEY_LAST_BEACON_TS, nowInit - 600000L)
            ed.apply()
            ensureChannels(ctx)
            cancelLegacyWakeAlarm(ctx)
            NexusFcmService.syncTokenNow(ctx, clean)
            try { ctx.stopService(Intent(ctx, CallMonitorService::class.java)) } catch (_: Exception) {}
            if (!MainActivity.isForeground) {
                NexusAlertJobService.scheduleNext(ctx, 90000L)
            }
        }

        fun setBatteryEco(ctx: Context, ecoEnabled: Boolean) {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_BATTERY_ECO, ecoEnabled).apply()
            val u = prefs.getString(KEY_USERNAME, "") ?: ""
            if (u.isNotBlank() && !MainActivity.isForeground) {
                NexusAlertJobService.scheduleNext(ctx, if (ecoEnabled) 240000L else 90000L)
            }
        }

        fun onAppForegrounded(ctx: Context) {
            ensureChannels(ctx)
            cancelLegacyWakeAlarm(ctx)
            NexusAlertJobService.cancel(ctx)
            try { ctx.stopService(Intent(ctx, CallMonitorService::class.java)) } catch (_: Exception) {}
        }

        fun onAppBackgrounded(ctx: Context) {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val u = prefs.getString(KEY_USERNAME, "") ?: ""
            if (u.isBlank()) return
            cancelLegacyWakeAlarm(ctx)
            val eco = prefs.getBoolean(KEY_BATTERY_ECO, false)
            NexusAlertJobService.scheduleNext(ctx, if (eco) 240000L else 90000L)
        }

        fun stopAll(ctx: Context) {
            val prevU = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_USERNAME, "") ?: ""
            if (prevU.isNotBlank()) NexusFcmService.unregisterTokenNow(ctx, prevU)
            ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .remove(KEY_USERNAME)
                .remove(KEY_SB_TOKEN)
                .remove(KEY_LAST_DM_TS)
                .remove(KEY_LAST_GRP_TS)
                .remove(KEY_LAST_NTF_TS)
                .remove(KEY_LAST_POST_TS)
                .remove(KEY_LAST_BEACON_TS)
                .apply()
            cancelIncomingNotification(ctx)
            cancelLegacyWakeAlarm(ctx)
            NexusAlertJobService.cancel(ctx)
            try { ctx.stopService(Intent(ctx, CallMonitorService::class.java)) } catch (_: Exception) {}
        }

        fun cancelIncomingNotification(ctx: Context) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_CALL_ID)
            } catch (_: Exception) {}
        }

        fun ensureChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                // Permanently cancel & remove all legacy silent foreground-service channels!
                try { nm.cancel(NOTIF_BG_ID) } catch (_: Exception) {}
                try { nm.deleteNotificationChannel(CHANNEL_BG) } catch (_: Exception) {}
                try { nm.deleteNotificationChannel("nexus_eco_sync") } catch (_: Exception) {}
                try { nm.deleteNotificationChannel("nexus_sync_bg") } catch (_: Exception) {}

                val dmCh = NotificationChannel(CHANNEL_DM, "Nexus Messages & Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 180, 90, 180)
                    enableLights(true)
                    lightColor = Color.parseColor("#10B981")
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    val sndUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    setSound(sndUri, attrs)
                }
                nm.createNotificationChannel(dmCh)

                try { nm.deleteNotificationChannel("nexus_incoming_call_v140") } catch (_: Exception) {}
                val callCh = NotificationChannel(CHANNEL_CALL, "Nexus Incoming Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 500, 250, 500, 250, 500)
                    enableLights(true)
                    lightColor = Color.parseColor("#10B981")
                    setBypassDnd(true)
                    val ringUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    val ringAttrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    setSound(ringUri, ringAttrs)
                }
                nm.createNotificationChannel(callCh)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannels(applicationContext)
        cancelLegacyWakeAlarm(applicationContext)
        try { stopSelf() } catch (_: Exception) {}
        return START_NOT_STICKY
    }
}
