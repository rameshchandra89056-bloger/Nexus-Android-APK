package com.nexus.community.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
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
                val payloadStr = JSONObject().apply {
                    put("action", actionName)
                    put("username", username)
                    put("token", token)
                    put("platform", "android_apk_v1989")
                }.toString()
                for (attempt in 1..2) {
                    var ok = false
                    try {
                        val conn = (URL(PUSH_ENDPOINT).openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 8000
                            readTimeout = 8000
                            setRequestProperty("Content-Type", "application/json")
                            setRequestProperty("Origin", MainActivity.HOME_URL)
                        }
                        try {
                            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                                w.write(payloadStr)
                                w.flush()
                            }
                            val code = conn.responseCode
                            if (code in 200..299) {
                                ok = true
                                if (actionName == "register_fcm") {
                                    val respTxt = try { conn.inputStream.bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
                                    val srvReady = try { JSONObject(respTxt).optBoolean("fcmServerReady", false) } catch (_: Exception) { false }
                                    ctx.applicationContext.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
                                        .edit().putBoolean(KEY_FCM_SERVER_READY, srvReady).apply()
                                }
                            }
                        } finally {
                            conn.disconnect()
                        }
                    } catch (_: Exception) {}
                    if (ok) break
                    if (attempt == 1) {
                        try { Thread.sleep(3500L) } catch (_: Exception) {}
                    }
                }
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

        // v1.9.87 Clock-skew safe watermark (+3s buffer) so JobScheduler backup poll NEVER duplicates this instant FCM alert!
        val safeMarkTs = nowTs + 3000L
        try {
            val ed = prefs.edit().putLong(CallMonitorService.KEY_LAST_BEACON_TS, maxOf(prefs.getLong(CallMonitorService.KEY_LAST_BEACON_TS, 0L), safeMarkTs))
            if (type == "dm") ed.putLong(CallMonitorService.KEY_LAST_DM_TS, maxOf(prefs.getLong(CallMonitorService.KEY_LAST_DM_TS, 0L), safeMarkTs))
            else if (type == "group" || type == "mention") ed.putLong(CallMonitorService.KEY_LAST_GRP_TS, maxOf(prefs.getLong(CallMonitorService.KEY_LAST_GRP_TS, 0L), safeMarkTs))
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

        val kmMsg = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val isScreenLocked = try { kmMsg?.isKeyguardLocked == true } catch (_: Exception) { false }

        // v1.9.87 INSTANT FOREGROUND BRIDGE + ZERO DOUBLE BANNER:
        // When user is actively inside Nexus (screen unlocked), forward directly to open WebView in <0.2s (no duplicate OS shade banner!)
        if (MainActivity.isForeground && !isScreenLocked) {
            val uLow = rawUrl.lowercase()
            if (MainActivity.activeDmPartner.isNotBlank() && (fromUser == MainActivity.activeDmPartner || uLow.contains("/dm/${MainActivity.activeDmPartner}"))) return
            if (MainActivity.activeGroupRoom.isNotBlank() && ((roomId.isNotBlank() && roomId == MainActivity.activeGroupRoom) || uLow.contains("/chat/${MainActivity.activeGroupRoom}"))) return
            if (MainActivity.deliverInstantFcmToWeb(type, fromUser, roomId, title, body, rawUrl)) return
        }

        if (CallMonitorService.shouldSuppressDuplicateNotif(ctx, type, fromUser.ifBlank { title }, body)) return

        val resolvedUrl = if (rawUrl.startsWith("https://")) rawUrl else (MainActivity.HOME_URL + if (rawUrl.startsWith("/")) rawUrl else "/$rawUrl")
        val notifId = CallMonitorService.NOTIF_DM_ID + (((fromUser + roomId + type).hashCode() and 0x1FF))
        val senderDp = (data["senderDp"] ?: data["callerDp"] ?: "").trim()
        fireHeadsUpNotif(ctx, title, body, resolvedUrl, notifId, type, fromUser, senderDp)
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
        val acceptIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", "${MainActivity.HOME_URL}/?nx_call_accept=${java.net.URLEncoder.encode(callDocId, "UTF-8")}")
        }
        val acceptPi = PendingIntent.getActivity(ctx, (callDocId + "_acc").hashCode(), acceptIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val isVid = mode == "video" || mode == "screen"
        val notif = NotificationCompat.Builder(ctx, CallMonitorService.CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(fetchCircularAvatar(callerDp) ?: CallMonitorService.getNexusLargeIcon(ctx))
            .setColor(Color.parseColor("#10B981"))
            .setContentTitle(if (isVid) "Nexus Video Call" else "Nexus Voice Call")
            .setContentText("$callerName is calling you...")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setGroup("nexus_calls_dedicated_v2")
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
            .setTimeoutAfter(45000L)
            .setOngoing(true)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullPi, true)
            .setContentIntent(fullPi)
            .addAction(0, "Answer", acceptPi)
            .addAction(0, "Open", fullPi)
            .build()
        nm.notify(CallMonitorService.NOTIF_CALL_ID, notif)
        try { ctx.startActivity(callIntent) } catch (_: Exception) {}
    }

    private val avatarBmpCache = java.util.concurrent.ConcurrentHashMap<String, Bitmap>()

    private fun optimizeAvatarThumbUrl(urlStr: String): String {
        if (urlStr.contains("res.cloudinary.com/") && urlStr.contains("/image/upload/") && !urlStr.contains("/w_96")) {
            return urlStr.replace("/image/upload/", "/image/upload/w_96,h_96,c_fill,g_face,q_auto:low,f_jpg/")
        }
        return urlStr
    }

    private fun fetchCircularAvatar(urlStr: String): Bitmap? {
        if (!urlStr.startsWith("http")) return null
        val fastUrl = optimizeAvatarThumbUrl(urlStr)
        avatarBmpCache[fastUrl]?.let { if (!it.isRecycled) return it }
        return try {
            val conn = (URL(fastUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 1100
                readTimeout = 1100
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val raw = BitmapFactory.decodeStream(conn.inputStream) ?: return null
                val minSide = minOf(raw.width, raw.height)
                val sz = minSide.coerceAtMost(192)
                val xOff = (raw.width - minSide) / 2
                val yOff = (raw.height - minSide) / 2
                val sq = Bitmap.createBitmap(raw, xOff, yOff, minSide, minSide)
                val scaled = if (sq.width != sz) Bitmap.createScaledBitmap(sq, sz, sz, true) else sq
                val out = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val p = Paint(Paint.ANTI_ALIAS_FLAG)
                val r = sz / 2f
                c.drawCircle(r, r, r, p)
                p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
                c.drawBitmap(scaled, Rect(0, 0, sz, sz), Rect(0, 0, sz, sz), p)
                if (avatarBmpCache.size > 40) avatarBmpCache.clear()
                avatarBmpCache[fastUrl] = out
                out
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fireHeadsUpNotif(
        ctx: Context,
        title: String,
        body: String,
        openUrl: String,
        notifId: Int,
        type: String = "dm",
        fromUser: String = "",
        senderDp: String = ""
    ) {
        CallMonitorService.ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", openUrl)
        }
        val pi = PendingIntent.getActivity(ctx, notifId, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val largeIco = fetchCircularAvatar(senderDp) ?: CallMonitorService.getNexusLargeIcon(ctx)
        val builder = NotificationCompat.Builder(ctx, CallMonitorService.CHANNEL_DM)
            .setSmallIcon(R.drawable.ic_stat_nexus)
            .setLargeIcon(largeIco)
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

        if ((type == "dm" || type == "mention") && fromUser.isNotBlank() && fromUser != "nexus_official" && openUrl.contains("/dm/")) {
            try {
                val remoteInput = RemoteInput.Builder(NotificationReplyReceiver.KEY_TEXT_REPLY)
                    .setLabel("Reply to @$fromUser...")
                    .build()
                val replyIntent = Intent(ctx, NotificationReplyReceiver::class.java).apply {
                    action = NotificationReplyReceiver.ACTION_INLINE_REPLY
                    putExtra(NotificationReplyReceiver.EXTRA_PARTNER, fromUser)
                    putExtra(NotificationReplyReceiver.EXTRA_NOTIF_ID, notifId)
                }
                val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val replyPi = PendingIntent.getBroadcast(ctx, notifId + 5000, replyIntent, replyFlags)
                val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_stat_nexus, "Reply", replyPi)
                    .addRemoteInput(remoteInput)
                    .setAllowGeneratedReplies(true)
                    .build()
                builder.addAction(replyAction)
            } catch (_: Exception) {}
        }

        nm.notify(notifId, builder.build())
    }
}
