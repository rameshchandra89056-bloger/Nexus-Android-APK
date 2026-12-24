package com.nexus.community.app

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.9.84 WHATSAPP-GRADE LOCK-SCREEN INLINE QUICK REPLY RECEIVER:
 * - Lets user reply directly from Android notification shade / lock screen without opening the app!
 * - Writes exact dm.js schema into Supabase `nexus_dms` (Direct + Vercel Proxy failover) and triggers `/api/send-push`!
 */
class NotificationReplyReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_INLINE_REPLY = "com.nexus.community.app.ACTION_INLINE_REPLY"
        const val KEY_TEXT_REPLY = "nx_key_inline_reply"
        const val EXTRA_PARTNER = "nx_reply_partner"
        const val EXTRA_NOTIF_ID = "nx_reply_notif_id"
        private const val PUSH_ENDPOINT = "https://nexus-community01.vercel.app/api/send-push"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val remoteInput = RemoteInput.getResultsFromIntent(intent) ?: return
        val replyText = (remoteInput.getCharSequence(KEY_TEXT_REPLY)?.toString() ?: "").trim().take(1200)
        val partner = (intent.getStringExtra(EXTRA_PARTNER) ?: "").trim().lowercase()
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, CallMonitorService.NOTIF_DM_ID)
        if (replyText.isBlank() || partner.isBlank()) return

        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val myUser = (prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: "").trim().lowercase()
        val sbToken = (prefs.getString(CallMonitorService.KEY_SB_TOKEN, "") ?: "").trim()
        if (myUser.isBlank() || myUser == "member" || myUser == partner) return

        val pendingResult = goAsync()
        Thread {
            var sentOk = false
            try {
                val nowTs = System.currentTimeMillis()
                val revKey = (9999999999999L - nowTs).coerceAtLeast(0L).toString().padStart(13, '0')
                val msgId = "0_${revKey}_qr${(nowTs % 10000L)}"
                val pair = listOf(myUser, partner).sorted()
                val roomKey = "${pair[0]}__${pair[1]}"
                val timeLbl = SimpleDateFormat("hh:mm a", Locale.US).format(Date(nowTs))

                val payloadObj = JSONObject().apply {
                    put("roomKey", roomKey)
                    put("participants", JSONArray().put(myUser).put(partner))
                    put("fromUser", myUser)
                    put("fromName", "@$myUser")
                    put("toUser", partner)
                    put("text", replyText)
                    put("imgUrl", "")
                    put("imgUrls", JSONArray())
                    put("likes", JSONArray())
                    put("seen", false)
                    put("edited", false)
                    put("time", timeLbl)
                    put("createdAt", nowTs)
                }
                val rowBody = JSONObject().apply {
                    put("id", msgId)
                    put("room_key", roomKey)
                    put("from_user", myUser)
                    put("to_user", partner)
                    put("payload", payloadObj)
                    put("created_at", nowTs)
                }.toString()

                val bearers = if (sbToken.length >= 20) arrayOf(sbToken, CallMonitorService.SB_PUB_KEY) else arrayOf(CallMonitorService.SB_PUB_KEY)
                for (base in arrayOf(CallMonitorService.SB_DIRECT_BASE, CallMonitorService.SB_PROXY_BASE)) {
                    if (sentOk) break
                    for (bearer in bearers) {
                        if (sentOk) break
                        try {
                            val c = (URL("$base/nexus_dms?on_conflict=id").openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                doOutput = true
                                connectTimeout = 6000
                                readTimeout = 7000
                                setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                                setRequestProperty("Authorization", "Bearer $bearer")
                                setRequestProperty("Content-Type", "application/json")
                                setRequestProperty("Prefer", "resolution=merge-duplicates,return=minimal")
                            }
                            try {
                                OutputStreamWriter(c.outputStream, Charsets.UTF_8).use { w -> w.write(rowBody); w.flush() }
                                val code = c.responseCode
                                sentOk = code in 200..299
                                // Only retry with pub key on 401/403 (expired 1h JWT); skip duplicate network errors on same base
                                if (!sentOk && code != 401 && code != 403) break
                            } finally {
                                c.disconnect()
                            }
                        } catch (_: Exception) { break }
                    }
                }

                if (sentOk) {
                    val pushJson = JSONObject().apply {
                        put("action", "send")
                        put("fromUser", myUser)
                        put("toUser", partner)
                        put("type", "dm")
                        put("title", "@$myUser")
                        put("body", replyText.take(120))
                        put("url", "/dm/$myUser")
                        put("tag", "dm_$myUser")
                    }.toString()
                    var pushSent = false
                    for (useTok in (if (sbToken.length >= 20) booleanArrayOf(true, false) else booleanArrayOf(false))) {
                        if (pushSent) break
                        try {
                            val pConn = (URL(PUSH_ENDPOINT).openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                doOutput = true
                                connectTimeout = 5000
                                readTimeout = 5000
                                setRequestProperty("Content-Type", "application/json")
                                setRequestProperty("Origin", MainActivity.HOME_URL)
                                if (useTok) setRequestProperty("Authorization", "Bearer $sbToken")
                            }
                            try {
                                OutputStreamWriter(pConn.outputStream, Charsets.UTF_8).use { w -> w.write(pushJson); w.flush() }
                                val pCode = pConn.responseCode
                                pushSent = pCode in 200..299
                                if (!pushSent && pCode != 401 && pCode != 403) break
                            } finally {
                                pConn.disconnect()
                            }
                        } catch (_: Exception) { break }
                    }
                }

                CallMonitorService.ensureChannels(appCtx)
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val doneNotif = NotificationCompat.Builder(appCtx, CallMonitorService.CHANNEL_DM)
                    .setSmallIcon(R.drawable.ic_stat_nexus)
                    .setColor(Color.parseColor("#10B981"))
                    .setContentTitle(if (sentOk) "Replied to @$partner" else "Reply failed (check network)")
                    .setContentText(if (sentOk) "You: ${replyText.take(90)}" else "Tap Nexus to retry sending.")
                    .setSilent(true)
                    .setAutoCancel(true)
                    .build()
                nm.notify(notifId, doneNotif)
                if (sentOk) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { nm.cancel(notifId) } catch (_: Exception) {}
                    }, 1600L)
                }
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
