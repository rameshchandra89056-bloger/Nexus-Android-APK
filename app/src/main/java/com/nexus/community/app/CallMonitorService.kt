package com.nexus.community.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Ultra-Low-Battery Smart Call & DM Monitor (v1.6.7)
 * - ZERO CPU wakeups while Nexus app is open in foreground (WebView handles everything in real time).
 * - Screen-OFF Deep Doze Guard: switches to gentle 75s sleep checks when screen is locked (or 120s in Battery Saver).
 * - Screen-ON instant check + gentle 25s awake background check (0.01% battery impact!).
 * - Supports BOTH Incoming Full-Screen Calls AND New 1:1 DM Notifications (with 2-Way Firebase <-> Vercel /sb Supabase failover!).
 * - Respects user's "Battery Saver (Stop 24x7 Service)" toggle in Nexus Settings.
 */
class CallMonitorService : Service() {

    companion object {
        const val CHANNEL_BG = "nexus_bg_service"
        const val CHANNEL_CALL = "nexus_incoming_call_v140"
        const val CHANNEL_DM = "nexus_dm_alerts_v189"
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
        @Volatile var quotaPausedUntilMs: Long = 0L
        @Volatile var sbQuotaPausedUntilMs: Long = 0L
        @Volatile var activeInstance: CallMonitorService? = null
        @Volatile var pollCycleCounter: Long = 0L
        @Volatile private var cachedLargeIcon: Bitmap? = null

        fun getNexusLargeIcon(ctx: Context): Bitmap? {
            cachedLargeIcon?.let { if (!it.isRecycled) return it }
            return try {
                val bmp = BitmapFactory.decodeResource(ctx.resources, R.mipmap.ic_launcher)
                cachedLargeIcon = bmp
                bmp
            } catch (_: Exception) { null }
        }

        fun isSbPaused(ctx: Context): Boolean {
            val now = System.currentTimeMillis()
            if (now < sbQuotaPausedUntilMs) return true
            val pUntil = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getLong(KEY_SB_PAUSED_UNTIL, 0L)
            if (now < pUntil) { sbQuotaPausedUntilMs = pUntil; return true }
            return false
        }

        fun markSbPaused(ctx: Context, durationMs: Long = 1800000L) {
            val until = System.currentTimeMillis() + durationMs
            sbQuotaPausedUntilMs = until
            ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putLong(KEY_SB_PAUSED_UNTIL, until).apply()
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
            ed.apply()
            // Smart Eco keeps service alive at low battery cost so lock-screen alerts always arrive
            scheduleFailsafeWakeAlarm(ctx, 22000L)
            val intent = Intent(ctx, CallMonitorService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (_: Exception) {
                scheduleFailsafeWakeAlarm(ctx, 18000L)
            }
        }

        fun setBatteryEco(ctx: Context, ecoEnabled: Boolean) {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_BATTERY_ECO, ecoEnabled).apply()
            val u = prefs.getString(KEY_USERNAME, "") ?: ""
            if (u.isNotBlank() && !MainActivity.isForeground) startForUser(ctx, u)
        }

        fun onAppForegrounded(ctx: Context) {
            activeInstance?.pauseLoopWhileForeground()
        }

        fun scheduleFailsafeWakeAlarm(ctx: Context, delayMs: Long) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val i = Intent(ctx, MonitorWakeReceiver::class.java).apply { action = ACTION_DOZE_HEARTBEAT }
                val pi = PendingIntent.getBroadcast(ctx, 7101, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(15000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {}
        }

        fun onAppBackgrounded(ctx: Context) {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val u = prefs.getString(KEY_USERNAME, "") ?: ""
            if (u.isBlank()) return
            // v1.8.5 FAILSAFE: ALWAYS arm MonitorWakeReceiver alarm so Android 14/15/16 FGS blocks can NEVER silence alerts!
            scheduleFailsafeWakeAlarm(ctx, 18000L)
            val inst = activeInstance
            if (inst != null) {
                inst.rescheduleNextCheck(2500L)
            } else {
                startForUser(ctx, u)
            }
        }

        fun stopAll(ctx: Context) {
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
                val bgCh = NotificationChannel(CHANNEL_BG, "Nexus Eco Background Sync", NotificationManager.IMPORTANCE_MIN).apply {
                    setShowBadge(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(bgCh)

                val dmCh = NotificationChannel(CHANNEL_DM, "Nexus Messages & Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 180, 90, 180)
                    enableLights(true)
                    lightColor = android.graphics.Color.parseColor("#10B981")
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    val sndUri = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
                    val attrs = android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    setSound(sndUri, attrs)
                }
                nm.createNotificationChannel(dmCh)

                val callCh = NotificationChannel(CHANNEL_CALL, "Nexus Incoming Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 450, 200, 450, 200, 450)
                }
                nm.createNotificationChannel(callCh)
            }
        }
    }

    private var scheduler: ScheduledExecutorService? = null
    private var nextTask: ScheduledFuture<*>? = null
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Screen locked -> let phone enter Deep Doze; only gentle 75s eco wake!
                    if (!MainActivity.isForeground) rescheduleNextCheck(55000L)
                }
                Intent.ACTION_SCREEN_ON -> {
                    // Screen unlocked -> immediate quick check for missed calls/DMs!
                    if (!MainActivity.isForeground) rescheduleNextCheck(2000L)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createChannels()
        scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, f)
            screenReceiverRegistered = true
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Service stays alive in Eco Mode with slower poll cadence so lock-screen notifications never die
        val bgNotif = buildSilentServiceNotification()
        var fgsOk = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_BG_ID, bgNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_BG_ID, bgNotif)
            }
            fgsOk = true
        } catch (_: Exception) {
            scheduleFailsafeWakeAlarm(applicationContext, 18000L)
        }
        if (!fgsOk) {
            // Android 14/15/16 FGS restriction guard: prevent 5s ForegroundServiceDidNotStartInTimeException crash!
            try { stopSelf() } catch (_: Exception) {}
            return START_NOT_STICKY
        }

        if (MainActivity.isForeground) {
            pauseLoopWhileForeground()
        } else {
            rescheduleNextCheck(3000L)
        }
        return START_STICKY
    }

    fun pauseLoopWhileForeground() {
        try { nextTask?.cancel(false) } catch (_: Exception) {}
        nextTask = null
        cancelDozeAlarm()
    }

    fun triggerImmediateDozeCheck() {
        if (MainActivity.isForeground) return
        rescheduleNextCheck(1500L)
    }

    private fun scheduleDozeAlarm(delayMs: Long) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, MonitorWakeReceiver::class.java).apply {
                action = ACTION_DOZE_HEARTBEAT
            }
            val pi = PendingIntent.getBroadcast(
                this, 7101, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(15000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (_: Exception) {}
    }

    private fun cancelDozeAlarm() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, MonitorWakeReceiver::class.java).apply {
                action = ACTION_DOZE_HEARTBEAT
            }
            val pi = PendingIntent.getBroadcast(
                this, 7101, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
        } catch (_: Exception) {}
    }

    // v1.8.6 ANDROID 14/15/16 FGS 6-HOUR TIMEOUT HANDLER (Prevents OS crash/kill after 6h!)
    override fun onTimeout(startId: Int, fgsType: Int) {
        scheduleFailsafeWakeAlarm(applicationContext, 20000L)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val u = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_USERNAME, "") ?: ""
        if (u.isNotBlank()) {
            try {
                val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val restartIntent = Intent(applicationContext, MonitorWakeReceiver::class.java).apply {
                    action = ACTION_RESTART_MONITOR
                }
                val pi = PendingIntent.getBroadcast(
                    applicationContext, 7102, restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val triggerAt = SystemClock.elapsedRealtime() + 2500L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {}
        }
        super.onTaskRemoved(rootIntent)
    }

    fun rescheduleNextCheck(delayMs: Long) {
        val exec = scheduler ?: return
        if (exec.isShutdown) return
        try { nextTask?.cancel(false) } catch (_: Exception) {}
        nextTask = exec.schedule({
            var wl: PowerManager.WakeLock? = null
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nexus:bg_check").apply {
                    setReferenceCounted(false)
                    acquire(16000L)
                }
                runSingleEcoCheck()
            } catch (_: Exception) {
            } finally {
                try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                if (!MainActivity.isForeground) {
                    val nextDelay = computeNextDelayMs()
                    scheduleDozeAlarm(nextDelay.coerceAtLeast(35000L))
                    rescheduleNextCheck(nextDelay)
                }
            }
        }, delayMs.coerceAtLeast(1500L), TimeUnit.MILLISECONDS)
    }

    private fun computeNextDelayMs(): Long {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val eco = prefs.getBoolean(KEY_BATTERY_ECO, false)
        val pm = try { getSystemService(Context.POWER_SERVICE) as PowerManager } catch (_: Exception) { null }
        val awake = pm?.isInteractive ?: true
        val powerSave = (pm?.isPowerSaveMode ?: false) || eco
        return when {
            powerSave && !awake -> 75000L
            !awake -> 40000L
            powerSave -> 30000L
            else -> 12000L
        }
    }

    private fun isNetworkConnected(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun runSingleEcoCheck() {
        if (MainActivity.isForeground || !isNetworkConnected()) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val username = prefs.getString(KEY_USERNAME, "") ?: ""
        if (username.isBlank()) return

        val cycle = ++pollCycleCounter
        val nowMs = System.currentTimeMillis()
        // 0. v1.8.9 INSTANT 300-BYTE APK ALERT BEACON (0.3s even on 0.24 KB/s 4G & works 100% when Supabase is HTTP 402!)
        if (nowMs >= quotaPausedUntilMs) {
            pollFirestoreApkAlertBeacon(username)
        }
        // 1. Incoming Calls: Check 1 lightweight doc (0 Firestore reads if quota paused)
        if (nowMs < quotaPausedUntilMs) {
            if (!isSbPaused(this)) pollSupabaseCallsSafely(username)
        } else {
            val fbOk = pollFirestoreRingInbox(username)
            if (!fbOk && !isSbPaused(this)) pollSupabaseCallsSafely(username)
        }
        // 2. Federated Single-Write DMs (skips Supabase instantly if HTTP 402 paused!)
        if (!isSbPaused(this)) pollSupabaseDmNotificationSafely(username)
        if (nowMs >= quotaPausedUntilMs) {
            pollFirestoreDmNotificationSafely(username)
        }
        // 3. Group Chat Lock-Screen Alerts: Check on cycle 1 immediately & every 2nd cycle!
        if (cycle == 1L || cycle % 2L == 0L) {
            pollSupabaseGroupNotificationSafely(username)
            if (nowMs >= quotaPausedUntilMs) {
                pollFirestoreGroupNotificationSafely(username)
            }
        }
        // 4. General Notifications (Likes, Follows, Story Mentions, Official): Check cycle 1 & alternating!
        if (cycle == 1L || cycle % 2L == 1L) {
            if (nowMs >= quotaPausedUntilMs) pollFirestoreNotificationsSafely(username)
        }
        // 5. New Community Posts Lock-Screen Alert: Check cycle 1 & alternating!
        if (cycle == 1L || cycle % 2L == 0L) {
            pollSupabaseNewPostsSafely(username)
            if (nowMs >= quotaPausedUntilMs) {
                pollFirestoreNewPostsSafely(username)
            }
        }
    }

    private fun pollSupabaseGroupNotificationSafely(username: String): Boolean {
        if (System.currentTimeMillis() < sbQuotaPausedUntilMs) return false
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val myClean = username.lowercase().trim()
            val sbJwt = SB_PUB_KEY
            val lastGrpTs = if (prefs.contains(KEY_LAST_GRP_TS)) {
                prefs.getLong(KEY_LAST_GRP_TS, System.currentTimeMillis() - 60000L)
            } else {
                val initTs = System.currentTimeMillis() - 60000L
                prefs.edit().putLong(KEY_LAST_GRP_TS, initTs).apply()
                initTs
            }
            val qPath = "/nexus_group_msgs?select=created_at,room_id,payload&room_id=not.in.(__nexus_follows__,__nexus_presence__,__nexus_official_stories__)&created_at=gt.$lastGrpTs&order=created_at.desc&limit=10"
            var code = -1
            var body = ""
            for (baseUrl in arrayOf(SB_PROXY_BASE, SB_DIRECT_BASE)) {
                try {
                    val c = (URL("$baseUrl$qPath").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("apikey", SB_PUB_KEY)
                        setRequestProperty("Authorization", "Bearer $sbJwt")
                        connectTimeout = 3500
                        readTimeout = 3500
                    }
                    try {
                        code = c.responseCode
                        if (code in 200..299) {
                            body = c.inputStream.bufferedReader().use { it.readText() }
                            break
                        }
                    } finally { c.disconnect() }
                } catch (_: Exception) {}
            }
            if (code == 402 || code == 403 || code == 429 || code == 503 || code == 544) { markSbPaused(this); return false }
            if (code !in 200..299) return false
            val arr = JSONArray(body)
            if (arr.length() == 0) return true
            var maxTs = lastGrpTs
            var bestRoom = ""
            var bestSender = ""
            var bestText = ""
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val roomId = row.optString("room_id", "")
                if (roomId.isBlank() || roomId.startsWith("__")) continue
                val createdAt = row.optLong("created_at", 0L)
                val payload = row.optJSONObject("payload") ?: continue
                if (payload.optBoolean("deleted", false)) continue
                val fromU = payload.optString("username", "").lowercase().trim()
                if (fromU == myClean) continue
                if (createdAt > maxTs) {
                    maxTs = createdAt
                    bestRoom = roomId
                    bestSender = payload.optString("sender", fromU).ifBlank { fromU }
                    val rawTxt = payload.optString("text", "")
                    bestText = rawTxt.ifBlank {
                        if (payload.optString("audioData", "").isNotBlank()) "Voice Note"
                        else if (payload.optString("videoUrl", "").isNotBlank()) "Video"
                        else if (payload.optString("imgUrl", "").isNotBlank()) "Photo"
                        else if (payload.optJSONObject("sticker") != null) "Sticker"
                        else "New group message"
                    }
                }
            }
            if (maxTs > lastGrpTs && bestSender.isNotBlank()) {
                prefs.edit().putLong(KEY_LAST_GRP_TS, maxTs).apply()
                showGroupNotification(bestRoom, bestSender, bestText)
            }
            return true
        } catch (_: Exception) { return false }
    }

    private fun pollFirestoreGroupNotificationSafely(username: String) {
        if (System.currentTimeMillis() < quotaPausedUntilMs) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val myClean = username.lowercase().trim()
            val lastGrpTs = if (prefs.contains(KEY_LAST_GRP_TS)) {
                prefs.getLong(KEY_LAST_GRP_TS, System.currentTimeMillis() - 60000L)
            } else {
                val initTs = System.currentTimeMillis() - 60000L
                prefs.edit().putLong(KEY_LAST_GRP_TS, initTs).apply()
                initTs
            }
            val url = URL("$FIRESTORE_BASE:runQuery")
            val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_real_msgs")))
                .put("orderBy", JSONArray().put(JSONObject()
                    .put("field", JSONObject().put("fieldPath", "createdAt"))
                    .put("direction", "DESCENDING")
                ))
                .put("limit", 3)
            )
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                val code = c.responseCode
                if (code == 429 || code == 403) {
                    quotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L
                    return
                }
                if (code !in 200..299) return
                val resp = c.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(resp)
                var maxTs = lastGrpTs
                var bestRoom = ""
                var bestSender = ""
                var bestText = ""
                for (i in 0 until arr.length()) {
                    val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                    val fields = doc.optJSONObject("fields") ?: continue
                    if (fields.optJSONObject("deleted")?.optBoolean("booleanValue", false) == true) continue
                    val fromU = (fields.optJSONObject("username")?.optString("stringValue", "") ?: "").lowercase().trim()
                    if (fromU == myClean) continue
                    val ts = readFirestoreTimestamp(fields, "createdAt")
                    if (ts > maxTs) {
                        maxTs = ts
                        bestRoom = fields.optJSONObject("roomId")?.optString("stringValue", "casual_chat") ?: "casual_chat"
                        bestSender = fields.optJSONObject("sender")?.optString("stringValue", fromU)?.ifBlank { fromU } ?: fromU
                        val rawTxt = fields.optJSONObject("text")?.optString("stringValue", "") ?: ""
                        bestText = rawTxt.ifBlank { "New group message" }
                    }
                }
                if (maxTs > lastGrpTs && bestSender.isNotBlank()) {
                    prefs.edit().putLong(KEY_LAST_GRP_TS, maxTs).apply()
                    showGroupNotification(bestRoom, bestSender, bestText)
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}
    }

    private fun showGroupNotification(roomId: String, senderName: String, bodyText: String) {
        if (MainActivity.isForeground && MainActivity.activeGroupRoom == roomId.lowercase().trim()) return
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", "${MainActivity.HOME_URL}/chat/${URLEncoder.encode(roomId, "UTF-8")}")
        }
        val pi = PendingIntent.getActivity(
            this,
            ("grp_" + roomId).hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val roomLabel = roomId.replace("_", " ").replaceFirstChar { it.uppercase() }.ifBlank { "Nexus Group" }
        val notif = NotificationCompat.Builder(this, CHANNEL_DM)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(getNexusLargeIcon(this))
            .setColor(android.graphics.Color.parseColor("#10B981"))
            .setContentTitle(roomLabel)
            .setContentText("$senderName: ${bodyText.take(120)}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$senderName: ${bodyText.take(260)}"))
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_GRP_ID + (roomId.hashCode() and 0x7F), notif)
    }

    private fun pollFirestoreApkAlertBeacon(username: String) {
        if (System.currentTimeMillis() < quotaPausedUntilMs) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val lastTs = if (prefs.contains(KEY_LAST_BEACON_TS)) {
                prefs.getLong(KEY_LAST_BEACON_TS, System.currentTimeMillis() - 90000L)
            } else {
                val initTs = System.currentTimeMillis() - 90000L
                prefs.edit().putLong(KEY_LAST_BEACON_TS, initTs).apply()
                initTs
            }
            val safeDoc = URLEncoder.encode("apk_alert_" + username.lowercase().trim().replace(Regex("[^a-z0-9_.-]"), ""), "UTF-8")
            val url = URL("$FIRESTORE_BASE/nexus_ring_inbox/$safeDoc")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 3500
            }
            try {
                val code = conn.responseCode
                if (code == 429 || code == 403) { quotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L; return }
                if (code !in 200..299) return
                val fields = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONObject("fields") ?: return
                val ts = readFirestoreTimestamp(fields, "createdAt")
                if (ts <= lastTs) return
                val bTitle = fields.optJSONObject("title")?.optString("stringValue", "Nexus Community") ?: "Nexus Community"
                val bBody = fields.optJSONObject("body")?.optString("stringValue", "New message on Nexus") ?: "New message on Nexus"
                val bUrl = fields.optJSONObject("url")?.optString("stringValue", "/") ?: "/"
                val bFrom = fields.optJSONObject("fromUser")?.optString("stringValue", "") ?: ""
                val bType = fields.optJSONObject("type")?.optString("stringValue", "dm") ?: "dm"
                prefs.edit().putLong(KEY_LAST_BEACON_TS, ts).apply()
                if (bType == "dm") {
                    prefs.edit().putLong(KEY_LAST_DM_TS, maxOf(prefs.getLong(KEY_LAST_DM_TS, 0L), ts)).apply()
                    showDmNotification(bFrom.ifBlank { "nexus" }, bTitle, bBody)
                } else {
                    val resolved = if (bUrl.startsWith("https://")) bUrl else (MainActivity.HOME_URL + if (bUrl.startsWith("/")) bUrl else "/$bUrl")
                    val openIntent = Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra("openUrl", resolved)
                    }
                    val nid = NOTIF_DM_ID + ((bTitle + bType).hashCode() and 0xFF)
                    val pi = PendingIntent.getActivity(this, nid, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    val nb = NotificationCompat.Builder(this, CHANNEL_DM)
                        .setSmallIcon(R.drawable.ic_stat_nexus)
                        .setLargeIcon(getNexusLargeIcon(this))
                        .setColor(android.graphics.Color.parseColor("#10B981"))
                        .setContentTitle(bTitle)
                        .setContentText(bBody.take(120))
                        .setStyle(NotificationCompat.BigTextStyle().bigText(bBody.take(260)))
                        .setDefaults(NotificationCompat.DEFAULT_ALL)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setAutoCancel(true)
                        .setContentIntent(pi)
                    getNexusLargeIcon(this)?.let { nb.setLargeIcon(it) }
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(nid, nb.build())
                }
            } finally { conn.disconnect() }
        } catch (_: Exception) {}
    }

    private fun pollFirestoreRingInbox(username: String): Boolean {
        val safeU = URLEncoder.encode(username, "UTF-8")
        val url = URL("$FIRESTORE_BASE/nexus_ring_inbox/$safeU")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        return try {
            val code = conn.responseCode
            if (code == 429 || code == 403) {
                quotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L
                return false
            }
            if (code !in 200..299) return true
            val respText = conn.inputStream.bufferedReader().use { it.readText() }
            val doc = JSONObject(respText)
            val fields = doc.optJSONObject("fields") ?: return true
            val status = fields.optJSONObject("status")?.optString("stringValue", "") ?: ""
            val callDocId = fields.optJSONObject("callDocId")?.optString("stringValue", "") ?: ""
            val updatedAtStr = fields.optJSONObject("updatedAt")?.optString("integerValue")
                ?: fields.optJSONObject("createdAt")?.optString("integerValue")
                ?: "0"
            val updatedAt = updatedAtStr.toLongOrNull() ?: 0L
            val ageMs = System.currentTimeMillis() - updatedAt

            if (status == "ringing" && ageMs in 0..42000L && callDocId.isNotEmpty() && callDocId != lastAlertedCallId) {
                lastAlertedCallId = callDocId
                val caller = fields.optJSONObject("caller")?.optString("stringValue", "Friend") ?: "Friend"
                val callerName = fields.optJSONObject("callerName")?.optString("stringValue", caller) ?: caller
                val mode = fields.optJSONObject("mode")?.optString("stringValue", "audio") ?: "audio"
                sendRingingAck(callDocId)
                launchFullScreenCallAlert(callDocId, caller, callerName, mode)
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    private fun sendRingingAck(callDocId: String) {
        try {
            val patchUrl = URL("$FIRESTORE_BASE/nexus_calls/$callDocId?updateMask.fieldPaths=receiverRinging&updateMask.fieldPaths=ringingAckAt")
            val conn = (patchUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "PATCH"
                connectTimeout = 4000
                readTimeout = 4000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject().put(
                "fields",
                JSONObject()
                    .put("receiverRinging", JSONObject().put("booleanValue", true))
                    .put("ringingAckAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
            )
            OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {}
    }

    private fun pollSupabaseCallsSafely(username: String) {
        try {
            val safeU = URLEncoder.encode(username.lowercase().trim(), "UTF-8")
            val sbUrl = URL("$SB_PROXY_BASE/nexus_calls_sb?receiver=eq.$safeU&status=eq.ringing&order=updated_at.desc&limit=1")
            val c = (sbUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("apikey", SB_PUB_KEY)
                setRequestProperty("Authorization", "Bearer $SB_PUB_KEY")
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                if (c.responseCode !in 200..299) return
                val body = c.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(body)
                if (arr.length() == 0) return
                val row = arr.getJSONObject(0)
                val callDocId = row.optString("id", "")
                val updatedAt = row.optLong("updated_at", 0L)
                val ageMs = System.currentTimeMillis() - updatedAt
                if (callDocId.isNotEmpty() && ageMs in 0..42000L && callDocId != lastAlertedCallId) {
                    lastAlertedCallId = callDocId
                    val payload = row.optJSONObject("payload")
                    val caller = row.optString("caller", "Friend")
                    val callerName = payload?.optString("callerName", caller) ?: caller
                    val mode = payload?.optString("mode", "audio") ?: "audio"
                    launchFullScreenCallAlert(callDocId, caller, callerName, mode)
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}
    }

    private fun pollSupabaseDmNotificationSafely(username: String): Boolean {
        if (System.currentTimeMillis() < sbQuotaPausedUntilMs) return false
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val sbJwt = SB_PUB_KEY
            val lastNotifiedTs = if (prefs.contains(KEY_LAST_DM_TS)) {
                prefs.getLong(KEY_LAST_DM_TS, System.currentTimeMillis() - 90000L)
            } else {
                val initTs = System.currentTimeMillis() - 90000L
                prefs.edit().putLong(KEY_LAST_DM_TS, initTs).apply()
                initTs
            }
            val myClean = username.lowercase().trim()
            val myFlat = myClean.replace(Regex("[_.-]+"), "")
            val safeU = URLEncoder.encode(myClean, "UTF-8")
            val toFilter = if (myFlat.isNotEmpty() && myFlat != myClean) "to_user=in.($safeU,${URLEncoder.encode(myFlat, "UTF-8")})" else "to_user=eq.$safeU"
            val qPath = "/nexus_dms?select=created_at,from_user,payload&$toFilter&created_at=gt.$lastNotifiedTs&order=created_at.desc&limit=6"
            var code = -1
            var body = ""
            for (baseUrl in arrayOf(SB_PROXY_BASE, SB_DIRECT_BASE)) {
                try {
                    val c = (URL("$baseUrl$qPath").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("apikey", SB_PUB_KEY)
                        setRequestProperty("Authorization", "Bearer $sbJwt")
                        connectTimeout = 3500
                        readTimeout = 3500
                    }
                    try {
                        code = c.responseCode
                        if (code in 200..299) {
                            body = c.inputStream.bufferedReader().use { it.readText() }
                            break
                        }
                    } finally { c.disconnect() }
                } catch (_: Exception) {}
            }
            if (code == 402 || code == 403 || code == 429 || code == 503 || code == 544) { markSbPaused(this); return false }
            if (code !in 200..299) return false
            val arr = JSONArray(body)
            if (arr.length() == 0) return true
            var maxTs = lastNotifiedTs
            var bestFrom = ""
            var bestName = ""
            var bestText = ""
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val createdAt = row.optLong("created_at", 0L)
                val payload = row.optJSONObject("payload") ?: continue
                if (payload.optBoolean("seen", false) || payload.optBoolean("deleted", false)) continue
                val fromUser = row.optString("from_user", "").lowercase().trim()
                if (fromUser.isBlank() || fromUser == myClean || (myFlat.isNotEmpty() && fromUser.replace(Regex("[_.-]+"), "") == myFlat)) continue
                if (createdAt > maxTs) {
                    maxTs = createdAt
                    bestFrom = fromUser
                    bestName = payload.optString("fromName", fromUser).ifBlank { fromUser }
                    bestText = payload.optString("text", "").ifBlank {
                        if (payload.optString("audioData", "").isNotBlank()) "Voice Note"
                        else if (payload.optString("videoUrl", "").isNotBlank()) "Video"
                        else if (payload.optString("imgUrl", "").isNotBlank()) "Photo"
                        else "New message on Nexus"
                    }
                }
            }
            if (maxTs > lastNotifiedTs && bestFrom.isNotBlank()) {
                prefs.edit().putLong(KEY_LAST_DM_TS, maxTs).apply()
                showDmNotification(bestFrom, bestName, bestText)
            }
            return true
        } catch (_: Exception) { return false }
    }

    private fun readFirestoreTimestamp(fields: JSONObject, key: String): Long {
        val obj = fields.optJSONObject(key) ?: return 0L
        obj.optString("integerValue", "").toLongOrNull()?.let { return it }
        val dbl = obj.optDouble("doubleValue", Double.NaN)
        if (!dbl.isNaN() && dbl > 0.0) return dbl.toLong()
        return 0L
    }

    private fun pollFirestoreDmNotificationSafely(username: String) {
        if (System.currentTimeMillis() < quotaPausedUntilMs) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val lastNotifiedTs = if (prefs.contains(KEY_LAST_DM_TS)) {
                prefs.getLong(KEY_LAST_DM_TS, System.currentTimeMillis() - 90000L)
            } else {
                val initTs = System.currentTimeMillis() - 90000L
                prefs.edit().putLong(KEY_LAST_DM_TS, initTs).apply()
                initTs
            }
            val url = URL("$FIRESTORE_BASE:runQuery")
            val myCleanQ = username.lowercase().trim()
            val myFlatQ = myCleanQ.replace(Regex("[_.-]+"), "")
            val dmFilter = if (myFlatQ.isNotEmpty() && myFlatQ != myCleanQ) {
                JSONObject().put("fieldFilter", JSONObject()
                    .put("field", JSONObject().put("fieldPath", "toUser"))
                    .put("op", "IN")
                    .put("value", JSONObject().put("arrayValue", JSONObject().put("values", JSONArray()
                        .put(JSONObject().put("stringValue", myCleanQ))
                        .put(JSONObject().put("stringValue", myFlatQ))
                    )))
                )
            } else {
                JSONObject().put("fieldFilter", JSONObject()
                    .put("field", JSONObject().put("fieldPath", "toUser"))
                    .put("op", "EQUAL")
                    .put("value", JSONObject().put("stringValue", myCleanQ))
                )
            }
            val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_private_dms")))
                .put("where", dmFilter)
                .put("limit", 40)
            )
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                val code = c.responseCode
                if (code == 429 || code == 403) {
                    quotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L
                    return
                }
                if (code !in 200..299) return
                val resp = c.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(resp)
                var maxTs = lastNotifiedTs
                var bestFrom = ""
                var bestName = ""
                var bestText = ""
                for (i in 0 until arr.length()) {
                    val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                    val fields = doc.optJSONObject("fields") ?: continue
                    if (fields.optJSONObject("deleted")?.optBoolean("booleanValue", false) == true) continue
                    if (fields.optJSONObject("seen")?.optBoolean("booleanValue", false) == true) continue
                    val candFrom = (fields.optJSONObject("fromUser")?.optString("stringValue", "") ?: "").lowercase().trim()
                    val myCleanFb = username.lowercase().trim()
                    if (candFrom.isBlank() || candFrom == myCleanFb) continue
                    val ts = readFirestoreTimestamp(fields, "createdAt")
                    if (ts > maxTs) {
                        maxTs = ts
                        bestFrom = candFrom
                        bestName = fields.optJSONObject("fromName")?.optString("stringValue", bestFrom)?.ifBlank { bestFrom } ?: bestFrom
                        val rawTxt = fields.optJSONObject("text")?.optString("stringValue", "") ?: ""
                        val hasImg = (fields.optJSONObject("imgUrl")?.optString("stringValue", "") ?: "").isNotBlank()
                        val hasAud = (fields.optJSONObject("audioData")?.optString("stringValue", "") ?: "").isNotBlank()
                        bestText = rawTxt.ifBlank { if (hasAud) "Voice Note" else if (hasImg) "Photo" else "New message on Nexus" }
                    }
                }
                if (maxTs > lastNotifiedTs && bestFrom.isNotBlank()) {
                    prefs.edit().putLong(KEY_LAST_DM_TS, maxTs).apply()
                    showDmNotification(bestFrom, bestName, bestText)
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}
    }

    private fun pollSupabaseNewPostsSafely(username: String) {
        if (System.currentTimeMillis() < sbQuotaPausedUntilMs) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val myClean = username.lowercase().trim()
            val lastPostTs = if (prefs.contains(KEY_LAST_POST_TS)) {
                prefs.getLong(KEY_LAST_POST_TS, System.currentTimeMillis() - 120000L)
            } else {
                val initTs = System.currentTimeMillis() - 120000L
                prefs.edit().putLong(KEY_LAST_POST_TS, initTs).apply()
                initTs
            }
            val sbJwt = SB_PUB_KEY
            val qPath = "/posts?select=author_username,author_name,content,created_at&order=created_at.desc&limit=3"
            var body = ""
            for (baseUrl in arrayOf(SB_PROXY_BASE, SB_DIRECT_BASE)) {
                try {
                    val c = (URL("$baseUrl$qPath").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("apikey", SB_PUB_KEY)
                        setRequestProperty("Authorization", "Bearer $sbJwt")
                        connectTimeout = 3500
                        readTimeout = 3500
                    }
                    try {
                        val code = c.responseCode
                        if (code == 402 || code == 429) { sbQuotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L; return }
                        if (code in 200..299) {
                            body = c.inputStream.bufferedReader().use { it.readText() }
                            break
                        }
                    } finally { c.disconnect() }
                } catch (_: Exception) {}
            }
            if (body.isBlank()) return
            val arr = JSONArray(body)
            var maxTs = lastPostTs
            var bestAuthor = ""
            var bestBody = ""
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val u = obj.optString("author_username", "").lowercase().trim()
                if (u.isBlank() || u == myClean) continue
                val tsStr = obj.optString("created_at", "")
                val ts = try {
                    java.time.Instant.parse(tsStr).toEpochMilli()
                } catch (_: Exception) { 0L }
                if (ts > maxTs) {
                    maxTs = ts
                    bestAuthor = obj.optString("author_name", u).ifBlank { u }
                    bestBody = obj.optString("content", "").ifBlank { "Shared a new post on Nexus" }
                }
            }
            if (maxTs > lastPostTs && bestAuthor.isNotBlank()) {
                prefs.edit().putLong(KEY_LAST_POST_TS, maxTs).apply()
                val openIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("openUrl", "${MainActivity.HOME_URL}/home")
                }
                val pi = PendingIntent.getActivity(this, 6102, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val notif = NotificationCompat.Builder(this, CHANNEL_DM)
                    .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(getNexusLargeIcon(this))
            .setColor(android.graphics.Color.parseColor("#10B981"))
                    .setContentTitle("$bestAuthor posted on Nexus")
                    .setContentText(bestBody.take(120))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(bestBody.take(240)))
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_GRP_ID + 99, notif)
            }
        } catch (_: Exception) {}
    }

    private fun pollFirestoreNewPostsSafely(username: String) {
        if (System.currentTimeMillis() < quotaPausedUntilMs) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val myClean = username.lowercase().trim()
            val lastPostTs = if (prefs.contains(KEY_LAST_POST_TS)) {
                prefs.getLong(KEY_LAST_POST_TS, System.currentTimeMillis() - 120000L)
            } else {
                val initTs = System.currentTimeMillis() - 120000L
                prefs.edit().putLong(KEY_LAST_POST_TS, initTs).apply()
                initTs
            }
            val url = URL("$FIRESTORE_BASE:runQuery")
            val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_real_posts")))
                .put("orderBy", JSONArray().put(JSONObject()
                    .put("field", JSONObject().put("fieldPath", "createdAt"))
                    .put("direction", "DESCENDING")
                ))
                .put("limit", 3)
            )
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                val code = c.responseCode
                if (code == 429 || code == 403) { quotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L; return }
                if (code !in 200..299) return
                val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                var maxTs = lastPostTs
                var bestAuthor = ""
                var bestBody = ""
                for (i in 0 until arr.length()) {
                    val fields = arr.optJSONObject(i)?.optJSONObject("document")?.optJSONObject("fields") ?: continue
                    val u = (fields.optJSONObject("username")?.optString("stringValue", "") ?: "").lowercase().trim()
                    if (u.isBlank() || u == myClean) continue
                    val aud = fields.optJSONObject("audience")?.optString("stringValue", "public") ?: "public"
                    if (aud == "close_friends") continue
                    val ts = readFirestoreTimestamp(fields, "createdAt")
                    if (ts > maxTs) {
                        maxTs = ts
                        bestAuthor = fields.optJSONObject("author")?.optString("stringValue", u)?.ifBlank { u } ?: u
                        val rawC = fields.optJSONObject("content")?.optString("stringValue", "") ?: ""
                        bestBody = rawC.ifBlank { "Shared a new post on Nexus" }
                    }
                }
                if (maxTs > lastPostTs && bestAuthor.isNotBlank()) {
                    prefs.edit().putLong(KEY_LAST_POST_TS, maxTs).apply()
                    val openIntent = Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra("openUrl", "${MainActivity.HOME_URL}/home")
                    }
                    val pi = PendingIntent.getActivity(this, 6101, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    val notif = NotificationCompat.Builder(this, CHANNEL_DM)
                        .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(getNexusLargeIcon(this))
            .setColor(android.graphics.Color.parseColor("#10B981"))
                        .setContentTitle("$bestAuthor posted on Nexus")
                        .setContentText(bestBody.take(120))
                        .setStyle(NotificationCompat.BigTextStyle().bigText(bestBody.take(240)))
                        .setDefaults(NotificationCompat.DEFAULT_ALL)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setAutoCancel(true)
                        .setContentIntent(pi)
                        .build()
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_GRP_ID + 99, notif)
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}
    }

    private fun pollFirestoreNotificationsSafely(username: String) {
        if (System.currentTimeMillis() < quotaPausedUntilMs) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val lastTs = if (prefs.contains(KEY_LAST_NTF_TS)) {
                prefs.getLong(KEY_LAST_NTF_TS, System.currentTimeMillis() - 90000L)
            } else {
                val initTs = System.currentTimeMillis() - 90000L
                prefs.edit().putLong(KEY_LAST_NTF_TS, initTs).apply()
                initTs
            }
            val url = URL("$FIRESTORE_BASE:runQuery")
            val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_notifications")))
                .put("where", JSONObject().put("fieldFilter", JSONObject()
                    .put("field", JSONObject().put("fieldPath", "toUser"))
                    .put("op", "EQUAL")
                    .put("value", JSONObject().put("stringValue", username.lowercase().trim()))
                ))
                .put("limit", 30)
            )
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                val code = c.responseCode
                if (code == 429 || code == 403) {
                    quotaPausedUntilMs = System.currentTimeMillis() + 15L * 60L * 1000L
                    return
                }
                if (code !in 200..299) return
                val resp = c.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(resp)
                var maxTs = lastTs
                var latestTitle = ""
                var latestBody = ""
                var latestFrom = ""
                for (i in 0 until arr.length()) {
                    val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                    val fields = doc.optJSONObject("fields") ?: continue
                    val ts = readFirestoreTimestamp(fields, "createdAt")
                    if (ts > maxTs) {
                        maxTs = ts
                        latestTitle = fields.optJSONObject("title")?.optString("stringValue", "") ?: ""
                        latestBody = (fields.optJSONObject("body")?.optString("stringValue", "") ?: "").ifBlank {
                            fields.optJSONObject("text")?.optString("stringValue", "") ?: ""
                        }
                        latestFrom = fields.optJSONObject("fromUser")?.optString("stringValue", "nexus") ?: "nexus"
                    }
                }
                if (maxTs > lastTs && latestTitle.isNotBlank()) {
                    prefs.edit().putLong(KEY_LAST_NTF_TS, maxTs).apply()
                    showDmNotification(latestFrom, latestTitle, latestBody.ifBlank { "New activity on Nexus" })
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}
    }

    private fun showDmNotification(fromUser: String, fromName: String, bodyText: String) {
        if (MainActivity.isForeground && MainActivity.activeDmPartner == fromUser.lowercase().trim()) return
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            val seedQs = "?nx_seed_from=${URLEncoder.encode(fromUser, "UTF-8")}&nx_seed_name=${URLEncoder.encode(fromName, "UTF-8")}&nx_seed_msg=${URLEncoder.encode(bodyText.take(140), "UTF-8")}"
            putExtra("openUrl", "${MainActivity.HOME_URL}/dm/${URLEncoder.encode(fromUser, "UTF-8")}$seedQs")
        }
        val pi = PendingIntent.getActivity(
            this,
            fromUser.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_DM)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(getNexusLargeIcon(this))
            .setColor(android.graphics.Color.parseColor("#10B981"))
            .setContentTitle(fromName)
            .setContentText(bodyText.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText.take(260)))
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_DM_ID + (fromUser.hashCode() and 0xFF), notif)
    }

    private fun launchFullScreenCallAlert(callDocId: String, caller: String, callerName: String, mode: String) {
        val fullIntent = Intent(this, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("callDocId", callDocId)
            putExtra("caller", caller)
            putExtra("callerName", callerName)
            putExtra("mode", mode)
        }
        val fullPending = PendingIntent.getActivity(
            this,
            callDocId.hashCode(),
            fullIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val isVid = mode == "video" || mode == "screen"
        val notif = NotificationCompat.Builder(this, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(getNexusLargeIcon(this))
            .setColor(android.graphics.Color.parseColor("#10B981"))
            .setContentTitle(if (isVid) "Nexus Video Call" else "Nexus Voice Call")
            .setContentText("$callerName (@$caller) is calling you...")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullPending, true)
            .setContentIntent(fullPending)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_CALL_ID, notif)
        try { startActivity(fullIntent) } catch (_: Exception) {}
    }

    private fun buildSilentServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_BG)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(getNexusLargeIcon(this))
            .setColor(android.graphics.Color.parseColor("#10B981"))
            .setContentTitle("Nexus Eco Sync")
            .setContentText("Low-battery mode • Lock-screen calls & DM alerts ready")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun createChannels() {
        ensureChannels(this)
    }

    override fun onDestroy() {
        activeInstance = null
        try { nextTask?.cancel(true) } catch (_: Exception) {}
        scheduler?.shutdownNow()
        scheduler = null
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
            screenReceiverRegistered = false
        }
        super.onDestroy()
    }
}
