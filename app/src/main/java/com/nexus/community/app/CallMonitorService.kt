package com.nexus.community.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class CallMonitorService : Service() {

    companion object {
        const val CHANNEL_BG = "nexus_bg_service"
        const val CHANNEL_CALL = "nexus_incoming_call_v140"
        const val NOTIF_BG_ID = 1001
        const val NOTIF_CALL_ID = 2002
        const val PREFS_NAME = "nexus_native_prefs"
        const val KEY_USERNAME = "active_username"
        const val FIRESTORE_BASE = "https://firestore.googleapis.com/v1/projects/nexus-community-bf99c/databases/(default)/documents"

        @Volatile
        var lastAlertedCallId: String = ""

        fun startForUser(ctx: Context, username: String) {
            val clean = username.trim().lowercase()
            if (clean.isEmpty()) return
            ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_USERNAME, clean).apply()
            val intent = Intent(ctx, CallMonitorService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (_: Exception) {
            }
        }

        fun stopAll(ctx: Context) {
            ctx.getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().remove(KEY_USERNAME).apply()
            cancelIncomingNotification(ctx)
            try {
                ctx.stopService(Intent(ctx, CallMonitorService::class.java))
            } catch (_: Exception) {
            }
        }

        fun cancelIncomingNotification(ctx: Context) {
            try {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_CALL_ID)
            } catch (_: Exception) {
            }
        }
    }

    private var scheduler: ScheduledExecutorService? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val bgNotif = buildSilentServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_BG_ID, bgNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_BG_ID, bgNotif)
            }
        } catch (_: Exception) {
        }

        startPollingLoop()
        return START_STICKY
    }

    private fun startPollingLoop() {
        if (scheduler != null && !scheduler!!.isShutdown) return
        scheduler = Executors.newSingleThreadScheduledExecutor()
        scheduler?.scheduleWithFixedDelay({
            try {
                pollFirestoreForIncomingCall()
            } catch (_: Exception) {
            }
        }, 2, 4, TimeUnit.SECONDS)
    }

    private fun pollFirestoreForIncomingCall() {
        // When Nexus app is already visible in foreground, WebView's real-time SDK handles ringing at 0ms!
        if (MainActivity.isForeground) return

        val username = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_USERNAME, "") ?: ""
        if (username.isBlank()) return

        val url = URL("$FIRESTORE_BASE:runQuery")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
            readTimeout = 6000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }

        val queryJson = JSONObject().put(
            "structuredQuery",
            JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_calls")))
                .put(
                    "where",
                    JSONObject().put(
                        "fieldFilter",
                        JSONObject()
                            .put("field", JSONObject().put("fieldPath", "receiver"))
                            .put("op", "EQUAL")
                            .put("value", JSONObject().put("stringValue", username))
                    )
                )
                .put("limit", 8)
        )

        try {
            OutputStreamWriter(conn.outputStream).use { it.write(queryJson.toString()) }
            if (conn.responseCode !in 200..299) return
            val respText = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(respText)
            val nowMs = System.currentTimeMillis()

            for (i in 0 until arr.length()) {
                val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                val docName = doc.optString("name", "")
                val callDocId = docName.substringAfterLast("/")
                val fields = doc.optJSONObject("fields") ?: continue
                val status = fields.optJSONObject("status")?.optString("stringValue", "") ?: ""
                val updatedAtStr = fields.optJSONObject("updatedAt")?.optString("integerValue")
                    ?: fields.optJSONObject("createdAt")?.optString("integerValue")
                    ?: "0"
                val updatedAt = updatedAtStr.toLongOrNull() ?: 0L
                val ageMs = nowMs - updatedAt

                if (status == "ringing" && ageMs in 0..34000L && callDocId.isNotEmpty() && callDocId != lastAlertedCallId) {
                    lastAlertedCallId = callDocId
                    val caller = fields.optJSONObject("caller")?.optString("stringValue", "Friend") ?: "Friend"
                    val callerName = fields.optJSONObject("callerName")?.optString("stringValue", caller) ?: caller
                    val mode = fields.optJSONObject("mode")?.optString("stringValue", "audio") ?: "audio"

                    sendRingingAck(callDocId)
                    launchFullScreenCallAlert(callDocId, caller, callerName, mode)
                    break
                }
            }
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
        } catch (_: Exception) {
        }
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
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (isVid) "📹 Incoming Nexus Video Call" else "📞 Incoming Nexus Voice Call")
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

        try {
            startActivity(fullIntent)
        } catch (_: Exception) {
        }
    }

    private fun buildSilentServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_BG)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Nexus Official")
            .setContentText("Ready for instant lock-screen calls & messages")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val bgCh = NotificationChannel(CHANNEL_BG, "Nexus Background Sync", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(bgCh)

            val callCh = NotificationChannel(CHANNEL_CALL, "Nexus Incoming Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 450, 200, 450, 200, 450)
            }
            nm.createNotificationChannel(callCh)
        }
    }

    override fun onDestroy() {
        scheduler?.shutdownNow()
        scheduler = null
        super.onDestroy()
    }
}
