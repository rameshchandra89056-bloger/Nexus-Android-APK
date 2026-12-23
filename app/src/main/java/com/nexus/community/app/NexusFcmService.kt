package com.nexus.community.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * v1.9.69 NATIVE FIREBASE CLOUD MESSAGING (WHATSAPP-LEVEL 1-SECOND CLOSED-APP PUSH):
 * - Zero Foreground Service & Zero battery drain!
 * - Delivers instant heads-up notifications & full-screen Incoming Call ringing even when swiped closed / screen locked on Realme/Xiaomi/Vivo!
 * - Respects Decoy PIN Stealth Mode & Same-Chat Suppression automatically!
 */
class NexusFcmService : FirebaseMessagingService() {

    companion object {
        const val KEY_FCM_TOKEN = "native_fcm_token"
        const val KEY_FCM_SERVER_READY = "native_fcm_server_ready"
        private const val PUSH_ENDPOINT = "https://nexus-community01.vercel.app/api/send-push"

        fun syncTokenNow(ctx: Context, usernameOverride: String = "") {
            try {
                val appCtx = ctx.applicationContext
                val prefs = appCtx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
                val targetU = usernameOverride.trim().lowercase().ifBlank {
                    (prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: "").trim().lowercase()
                }
                if (targetU.isBlank() || targetU == "member") return
                FirebaseMessaging.getInstance().token.addOnSuccessListener { tok ->
                    val cleanTok = (tok ?: "").trim()
                    if (cleanTok.length < 20) return@addOnSuccessListener
                    prefs.edit().putString(KEY_FCM_TOKEN, cleanTok).apply()
                    sendTokenActionAsync(appCtx, targetU, cleanTok, "register_fcm")
                }
            } catch (_: Exception) {}
        }

        fun unregisterTokenNow(ctx: Context, username: String = "") {
            try {
                val appCtx = ctx.applicationContext
                val prefs = appCtx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
                val tok = (prefs.getString(KEY_FCM_TOKEN, "") ?: "").trim()
                val targetU = username.trim().lowercase().ifBlank {
                    (prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: "").trim().lowercase()
                }
                if (tok.isNotBlank() && targetU.isNotBlank()) {
                    sendTokenActionAsync(appCtx, targetU, tok, "unregister_fcm")
                }
            } catch (_: Exception) {}
        }

        private fun sendTokenActionAsync(ctx: Context, username: String, token: String, actionName: String) {
            Thread {
                try {
                    val conn = (URL(PUSH_ENDPOINT).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 7000
                        readTimeout = 7000
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Origin", MainActivity.HOME_URL)
                    }
                    val payload = JSONObject().apply {
                        put("action", actionName)
                        put("username", username)
                        put("token", token)
                        put("platform", "android_apk_v1981")
                    }
                    try {
                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                            w.write(payload.toString())
                            w.flush()
                        }
                        val code = conn.responseCode
                        if (actionName == "register_fcm" && code in 200..299) {
                            val respTxt = try { conn.inputStream.bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
                            val srvReady = try { JSONObject(respTxt).optBoolean("fcmServerReady", false) } catch (_: Exception) { false }
                            ctx.applicationContext.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
                                .edit().putBoolean(KEY_FCM_SERVER_READY, srvReady).apply()
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Exception) {}
            }.start()
        }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val cleanTok = token.trim()
        if (cleanTok.length < 20) return
        val prefs = applicationContext.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_FCM_TOKEN, cleanTok).apply()
        val savedU = (prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: "").trim().lowercase()
        if (savedU.isNotBlank() && savedU != "member") {
            sendTokenActionAsync(applicationContext, savedU, cleanTok, "register_fcm")
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean("decoy_mode_active", false)) return

        val data = remoteMessage.data
        val nObj = remoteMessage.notification
        val type = (data["type"] ?: "dm").lowercase().trim()
        val title = (data["title"] ?: nObj?.title ?: "Nexus Community").ifBlank { "Nexus Community" }
        val body = (data["body"] ?: nObj?.body ?: "New update on Nexus").ifBlank { "New update on Nexus" }
        val rawUrl = (data["url"] ?: "/").ifBlank { "/" }
        val fromUser = (data["fromUser"] ?: "").lowercase().trim()
        val roomId = (data["roomId"] ?: "").lowercase().trim()
        val nowTs = System.currentTimeMillis()

        // Advance JobScheduler high-watermarks so backup poll never duplicates this instant FCM alert!
        try {
            val ed = prefs.edit().putLong(CallMonitorService.KEY_LAST_BEACON_TS, nowTs)
            if (type == "dm") ed.putLong(CallMonitorService.KEY_LAST_DM_TS, nowTs)
            else if (type == "group" || type == "mention") ed.putLong(CallMonitorService.KEY_LAST_GRP_TS, nowTs)
            ed.apply()
        } catch (_: Exception) {}

        if (type == "call") {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            val isLocked = try { km?.isKeyguardLocked == true } catch (_: Exception) { false }
            if (MainActivity.isForeground && !isLocked) return
            val callDocId = (data["callDocId"] ?: Regex("nx_call_accept=([^&]+)").find(rawUrl)?.groupValues?.getOrNull(1)?.let {
                try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it }
            } ?: "fcm_call_$nowTs").ifBlank { "fcm_call_$nowTs" }
            if (callDocId == CallMonitorService.lastAlertedCallId) return
            CallMonitorService.lastAlertedCallId = callDocId
            val caller = (data["caller"] ?: fromUser).ifBlank { "friend" }
            val rawCn = (data["callerName"] ?: "").trim()
            val parsedBodyName = if (body.contains(" is calling")) body.substringBefore(" is calling").trim() else ""
            val callerName = when {
                rawCn.isNotBlank() && !rawCn.equals("Nexus Voice Call", true) && !rawCn.equals("Nexus Video Call", true) -> rawCn
                parsedBodyName.isNotBlank() -> parsedBodyName
                else -> caller
            }
            val callerDp = (data["callerDp"] ?: "").trim()
            val mode = (data["mode"] ?: if (title.contains("video", ignoreCase = true)) "video" else "audio").lowercase()
            fireFullScreenCall(ctx, callDocId, caller, callerName, mode, callerDp)
            return
        }

        // Smart Same-Chat Suppression: Never pop status-bar banner if user is actively inside that exact DM/Group!
        if (MainActivity.isForeground) {
            val uLow = rawUrl.lowercase()
            if (MainActivity.activeDmPartner.isNotBlank() && (fromUser == MainActivity.activeDmPartner || uLow.contains("/dm/${MainActivity.activeDmPartner}"))) return
            if (MainActivity.activeGroupRoom.isNotBlank() && ((roomId.isNotBlank() && roomId == MainActivity.activeGroupRoom) || uLow.contains("/chat/${MainActivity.activeGroupRoom}"))) return
        }

        val resolvedUrl = if (rawUrl.startsWith("https://")) rawUrl else (MainActivity.HOME_URL + if (rawUrl.startsWith("/")) rawUrl else "/$rawUrl")
        val notifId = CallMonitorService.NOTIF_DM_ID + (((fromUser + roomId + title + type).hashCode() and 0x1FF))
        fireHeadsUpNotif(ctx, title, body, resolvedUrl, notifId)
    }

    private fun fireFullScreenCall(ctx: Context, callDocId: String, caller: String, callerName: String, mode: String, callerDp: String = "") {
        CallMonitorService.ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val callIntent = Intent(ctx, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("callDocId", callDocId)
            putExtra("caller", caller)
            putExtra("callerName", callerName)
            putExtra("mode", mode)
            if (callerDp.startsWith("http")) putExtra("callerDp", callerDp)
        }
        val fullPi = PendingIntent.getActivity(ctx, callDocId.hashCode(), callIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val isVid = mode == "video" || mode == "screen"
        val notif = NotificationCompat.Builder(ctx, CallMonitorService.CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(CallMonitorService.getNexusLargeIcon(ctx))
            .setColor(Color.parseColor("#10B981"))
            .setContentTitle(if (isVid) "Nexus Video Call" else "Nexus Voice Call")
            .setContentText("$callerName (@$caller) is calling you...")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullPi, true)
            .setContentIntent(fullPi)
            .build()
        nm.notify(CallMonitorService.NOTIF_CALL_ID, notif)
        try { ctx.startActivity(callIntent) } catch (_: Exception) {}
    }

    private fun fireHeadsUpNotif(ctx: Context, title: String, body: String, openUrl: String, notifId: Int) {
        CallMonitorService.ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", openUrl)
        }
        val pi = PendingIntent.getActivity(ctx, notifId, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(ctx, CallMonitorService.CHANNEL_DM)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(CallMonitorService.getNexusLargeIcon(ctx))
            .setColor(Color.parseColor("#10B981"))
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
