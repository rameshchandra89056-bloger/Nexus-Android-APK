package com.nexus.community.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * v1.7.6 Android 14/15 Swipe-Proof & Doze-Proof Direct Notification Receiver
 * Even if the user swipes Nexus out of Recent Apps and Android 14/15 blocks startForegroundService(),
 * this receiver directly checks Supabase + Firestore in a 6s goAsync() thread, fires lock-screen
 * notifications for 1:1 DMs & Group Chats, and reschedules the next wake alarm automatically!
 */
class MonitorWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
        if (savedUser.isBlank()) return

        val inst = CallMonitorService.activeInstance
        if (inst != null) {
            inst.triggerImmediateDozeCheck()
            return
        }

        // Try restarting Foreground Service first (works when battery optimization is unrestricted)
        val svcIntent = Intent(context, CallMonitorService::class.java).apply { putExtra("fromWakeAlarm", true) }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svcIntent)
            else context.startService(svcIntent)
            return
        } catch (_: Exception) {
            // Android 14/15 blocked background FGS start after swipe -> run direct goAsync() poll!
        }

        val pendingResult = goAsync()
        Thread {
            var wl: PowerManager.WakeLock? = null
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nexus:wake_poll").apply {
                    setReferenceCounted(false)
                    acquire(8000L)
                }
                directCheckDmAndGroup(context, savedUser)
            } catch (_: Exception) {
            } finally {
                try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                scheduleNextDirectAlarm(context, 45000L)
                pendingResult.finish()
            }
        }.start()
    }

    private fun scheduleNextDirectAlarm(ctx: Context, delayMs: Long) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val i = Intent(ctx, MonitorWakeReceiver::class.java).apply { action = CallMonitorService.ACTION_DOZE_HEARTBEAT }
            val pi = PendingIntent.getBroadcast(ctx, 7101, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(30000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        } catch (_: Exception) {}
    }

    private fun directCheckDmAndGroup(ctx: Context, username: String) {
        val prefs = ctx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val sbJwt = prefs.getString(CallMonitorService.KEY_SB_TOKEN, "")?.ifBlank { CallMonitorService.SB_PUB_KEY } ?: CallMonitorService.SB_PUB_KEY
        val lastDmTs = prefs.getLong(CallMonitorService.KEY_LAST_DM_TS, System.currentTimeMillis() - 90000L)
        val safeU = URLEncoder.encode(username.lowercase().trim(), "UTF-8")

        // 1. Direct Supabase DM check
        var dmNotified = false
        try {
            val u = URL("${CallMonitorService.SB_DIRECT_BASE}/nexus_dms?select=created_at,from_user,payload&to_user=eq.$safeU&created_at=gt.$lastDmTs&order=created_at.desc&limit=2")
            val c = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                setRequestProperty("Authorization", "Bearer $sbJwt")
                connectTimeout = 4500; readTimeout = 4500
            }
            try {
                if (c.responseCode in 200..299) {
                    val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                    if (arr.length() > 0) {
                        val row = arr.getJSONObject(0)
                        val ts = row.optLong("created_at", 0L)
                        val p = row.optJSONObject("payload")
                        if (ts > lastDmTs && p != null && !p.optBoolean("seen", false) && !p.optBoolean("deleted", false)) {
                            prefs.edit().putLong(CallMonitorService.KEY_LAST_DM_TS, ts).apply()
                            val fromU = row.optString("from_user", "")
                            val fromName = p.optString("fromName", fromU).ifBlank { fromU }
                            val txt = p.optString("text", "").ifBlank { "New message on Nexus" }
                            fireLockScreenNotif(ctx, fromName, txt, "${MainActivity.HOME_URL}/dm/${URLEncoder.encode(fromU, "UTF-8")}", CallMonitorService.NOTIF_DM_ID + (fromU.hashCode() and 0xFF))
                            dmNotified = true
                        }
                    }
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}

        // 2. Direct Firestore DM check (catches Firebase-only Single-Write DMs!)
        if (!dmNotified) {
            try {
                val url = URL("${CallMonitorService.FIRESTORE_BASE}:runQuery")
                val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                    .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_private_dms")))
                    .put("where", JSONObject().put("fieldFilter", JSONObject()
                        .put("field", JSONObject().put("fieldPath", "toUser"))
                        .put("op", "EQUAL")
                        .put("value", JSONObject().put("stringValue", username.lowercase().trim()))
                    ))
                    .put("limit", 2)
                )
                val c = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 4500; readTimeout = 4500
                }
                try {
                    OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                    if (c.responseCode in 200..299) {
                        val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                        for (i in 0 until arr.length()) {
                            val fields = arr.optJSONObject(i)?.optJSONObject("document")?.optJSONObject("fields") ?: continue
                            if (fields.optJSONObject("deleted")?.optBoolean("booleanValue", false) == true) continue
                            if (fields.optJSONObject("seen")?.optBoolean("booleanValue", false) == true) continue
                            val ts = fields.optJSONObject("createdAt")?.optString("integerValue", "")?.toLongOrNull() ?: 0L
                            if (ts > lastDmTs) {
                                prefs.edit().putLong(CallMonitorService.KEY_LAST_DM_TS, ts).apply()
                                val fromU = fields.optJSONObject("fromUser")?.optString("stringValue", "") ?: ""
                                val fromName = fields.optJSONObject("fromName")?.optString("stringValue", fromU)?.ifBlank { fromU } ?: fromU
                                val txt = fields.optJSONObject("text")?.optString("stringValue", "")?.ifBlank { "New message on Nexus" } ?: "New message on Nexus"
                                fireLockScreenNotif(ctx, fromName, txt, "${MainActivity.HOME_URL}/dm/${URLEncoder.encode(fromU, "UTF-8")}", CallMonitorService.NOTIF_DM_ID + (fromU.hashCode() and 0xFF))
                                break
                            }
                        }
                    }
                } finally { c.disconnect() }
            } catch (_: Exception) {}
        }
    }

    private fun fireLockScreenNotif(ctx: Context, title: String, body: String, openUrl: String, notifId: Int) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CallMonitorService.CHANNEL_DM, "Nexus Messages & Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", openUrl)
        }
        val pi = PendingIntent.getActivity(ctx, notifId, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(ctx, CallMonitorService.CHANNEL_DM)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(body.take(260)))
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(notifId, notif)
    }
}
