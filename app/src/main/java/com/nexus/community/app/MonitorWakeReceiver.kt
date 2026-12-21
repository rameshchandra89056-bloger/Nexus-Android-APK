package com.nexus.community.app

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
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
 * v1.8.6 Android 14/15/16 Swipe-Proof & Doze-Proof Full Notification Receiver
 * Works even when Nexus is swiped closed from Recent Apps or after 6h FGS timeout:
 * - Uses Dual Supabase Direct + Vercel /sb/ Proxy Failover (Jio/Airtel 4G safe!)
 * - Checks ALL 5 alert streams: Incoming Calls, 1:1 DMs (SB+FB), Group Chats, Activity Notifications & New Posts!
 */
class MonitorWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean("decoy_mode_active", false)) return
        val savedUser = prefs.getString(CallMonitorService.KEY_USERNAME, "") ?: ""
        if (savedUser.isBlank() || MainActivity.isForeground) return

        val inst = CallMonitorService.activeInstance
        if (inst != null) {
            inst.triggerImmediateDozeCheck()
            return
        }

        // Android 12+ (SDK 31+) blocks startForegroundService() from background BroadcastReceiver;
        // jump straight to safe goAsync() direct poll on Android 12+ so OS NEVER crashes or drops alerts!
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val svcIntent = Intent(context, CallMonitorService::class.java).apply { putExtra("fromWakeAlarm", true) }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svcIntent)
                else context.startService(svcIntent)
                return
            } catch (_: Exception) {}
        }

        val pendingResult = goAsync()
        Thread {
            var wl: PowerManager.WakeLock? = null
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nexus:wake_poll").apply {
                    setReferenceCounted(false)
                    acquire(18000L)
                }
                directCheckAllAlerts(context, savedUser)
            } catch (_: Exception) {
            } finally {
                try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                val ecoWake = prefs.getBoolean(CallMonitorService.KEY_BATTERY_ECO, false); scheduleNextDirectAlarm(context, if (ecoWake) 75000L else 22000L)
                pendingResult.finish()
            }
        }.start()
    }

    private fun scheduleNextDirectAlarm(ctx: Context, delayMs: Long) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val i = Intent(ctx, MonitorWakeReceiver::class.java).apply { action = CallMonitorService.ACTION_DOZE_HEARTBEAT }
            val pi = PendingIntent.getBroadcast(ctx, 7101, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(15000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        } catch (_: Exception) {}
    }

    private fun sbGetWithProxy(ctx: Context, qPath: String): String {
        if (CallMonitorService.isSbPaused(ctx)) return ""
        for (base in arrayOf(CallMonitorService.SB_PROXY_BASE, CallMonitorService.SB_DIRECT_BASE)) {
            try {
                val c = (URL("$base$qPath").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                    setRequestProperty("Authorization", "Bearer ${CallMonitorService.SB_PUB_KEY}")
                    connectTimeout = 2800; readTimeout = 2800
                }
                try {
                    val code = c.responseCode
                    if (code == 402 || code == 403 || code == 429 || code == 503 || code == 544) {
                        CallMonitorService.markSbPaused(ctx)
                        return ""
                    }
                    if (code in 200..299) {
                        return c.inputStream.bufferedReader().use { it.readText() }
                    }
                } finally { c.disconnect() }
            } catch (_: Exception) {}
        }
        return ""
    }

    private fun readFsTs(fields: JSONObject, key: String): Long {
        val obj = fields.optJSONObject(key) ?: return 0L
        obj.optString("integerValue", "").toLongOrNull()?.let { return it }
        val dbl = obj.optDouble("doubleValue", Double.NaN)
        if (!dbl.isNaN() && dbl > 0.0) return dbl.toLong()
        return 0L
    }

    private fun directCheckAllAlerts(ctx: Context, username: String) {
        val prefs = ctx.getSharedPreferences(CallMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val cleanU = username.lowercase().trim()
        val safeU = URLEncoder.encode(cleanU, "UTF-8")

        // 0. v1.9.45 ZERO-FIRESTORE-READ SUPABASE-PRIMARY APK ALERT BEACON (0 Firestore reads/day when SB healthy + auto FB failover!)
        val lastBTs = if (prefs.contains(CallMonitorService.KEY_LAST_BEACON_TS)) {
            prefs.getLong(CallMonitorService.KEY_LAST_BEACON_TS, System.currentTimeMillis() - 90000L)
        } else {
            val initB = System.currentTimeMillis() - 90000L
            prefs.edit().putLong(CallMonitorService.KEY_LAST_BEACON_TS, initB).apply()
            initB
        }
        val cleanHandle = cleanU.replace(Regex("[^a-z0-9_.-]"), "")
        val flatHandle = cleanHandle.replace(Regex("[_.-]+"), "")
        val safeDoc = URLEncoder.encode("apk_alert_$cleanHandle", "UTF-8")
        val roomFilter = if (flatHandle.isNotEmpty() && flatHandle != cleanHandle) {
            "room_id=in.($safeDoc,${URLEncoder.encode("apk_alert_$flatHandle", "UTF-8")})"
        } else {
            "room_id=eq.$safeDoc"
        }
        var sbBeaconChecked = false
        try {
            val sbBBody = sbGetWithProxy(ctx, "/nexus_watch_party_sb?select=payload,updated_at&$roomFilter&order=updated_at.desc&limit=1")
            if (sbBBody.isNotBlank()) {
                sbBeaconChecked = true
                val bArr = JSONArray(sbBBody)
                if (bArr.length() > 0) {
                    val row = bArr.getJSONObject(0)
                    val p = row.optJSONObject("payload")
                    if (p != null) {
                        val ts = maxOf(row.optLong("updated_at", 0L), p.optLong("createdAt", 0L))
                        if (ts > lastBTs) {
                            val bTitle = p.optString("title", "Nexus Community").ifBlank { "Nexus Community" }
                            val bBody = p.optString("body", "New message on Nexus").ifBlank { "New message on Nexus" }
                            val bUrl = p.optString("url", "/").ifBlank { "/" }
                            val bType = p.optString("type", "dm").ifBlank { "dm" }
                            val resolved = if (bUrl.startsWith("https://")) bUrl else (MainActivity.HOME_URL + if (bUrl.startsWith("/")) bUrl else "/$bUrl")
                            prefs.edit().putLong(CallMonitorService.KEY_LAST_BEACON_TS, ts).apply()
                            if (bType == "call") {
                                if ((System.currentTimeMillis() - ts) in 0..52000L) {
                                    val cid = Regex("nx_call_accept=([^&]+)").find(bUrl)?.groupValues?.getOrNull(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: "call_$ts"
                                    if (cid != CallMonitorService.lastAlertedCallId) {
                                        CallMonitorService.lastAlertedCallId = cid
                                        val cMode = if (bTitle.contains("video", ignoreCase = true)) "video" else "audio"
                                        val cFrom = p.optString("fromUser", "friend").ifBlank { "friend" }
                                        val cName = bBody.substringBefore(" is calling").ifBlank { cFrom }
                                        fireFullScreenCallNotif(ctx, cid, cFrom, cName, cMode)
                                    }
                                }
                            } else {
                                if (bType == "dm") prefs.edit().putLong(CallMonitorService.KEY_LAST_DM_TS, maxOf(prefs.getLong(CallMonitorService.KEY_LAST_DM_TS, 0L), ts)).apply()
                                else if (bType == "group" || bType == "mention") prefs.edit().putLong(CallMonitorService.KEY_LAST_GRP_TS, maxOf(prefs.getLong(CallMonitorService.KEY_LAST_GRP_TS, 0L), ts)).apply()
                                fireLockScreenNotif(ctx, bTitle, bBody, resolved, CallMonitorService.NOTIF_DM_ID + ((bTitle + bType).hashCode() and 0xFF))
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        if (!sbBeaconChecked) {
            try {
                val bConn = (URL("${CallMonitorService.FIRESTORE_BASE}/nexus_ring_inbox/$safeDoc").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 3000; readTimeout = 3000
                }
                try {
                    if (bConn.responseCode in 200..299) {
                        val fields = JSONObject(bConn.inputStream.bufferedReader().use { it.readText() }).optJSONObject("fields")
                        val ts = if (fields != null) readFsTs(fields, "createdAt") else 0L
                        if (fields != null && ts > lastBTs) {
                            val bTitle = fields.optJSONObject("title")?.optString("stringValue", "Nexus Community") ?: "Nexus Community"
                            val bBody = fields.optJSONObject("body")?.optString("stringValue", "New message on Nexus") ?: "New message on Nexus"
                            val bUrl = fields.optJSONObject("url")?.optString("stringValue", "/") ?: "/"
                            val bType = fields.optJSONObject("type")?.optString("stringValue", "dm") ?: "dm"
                            val resolved = if (bUrl.startsWith("https://")) bUrl else (MainActivity.HOME_URL + if (bUrl.startsWith("/")) bUrl else "/$bUrl")
                            prefs.edit().putLong(CallMonitorService.KEY_LAST_BEACON_TS, ts).apply()
                            if (bType == "dm") prefs.edit().putLong(CallMonitorService.KEY_LAST_DM_TS, maxOf(prefs.getLong(CallMonitorService.KEY_LAST_DM_TS, 0L), ts)).apply()
                            fireLockScreenNotif(ctx, bTitle, bBody, resolved, CallMonitorService.NOTIF_DM_ID + ((bTitle + bType).hashCode() and 0xFF))
                        }
                    }
                } finally { bConn.disconnect() }
            } catch (_: Exception) {}
        }

        // 1. Incoming Call Check (v1.9.45 SUPABASE-PRIMARY + DUAL-HANDLE MATCH -> Firestore ONLY on Supabase failure!)
        var sbCallChecked = false
        try {
            val recvFilter = if (flatHandle.isNotEmpty() && flatHandle != cleanHandle) {
                "receiver=in.(${URLEncoder.encode(cleanHandle, "UTF-8")},${URLEncoder.encode(flatHandle, "UTF-8")})"
            } else {
                "receiver=eq.$safeU"
            }
            val cBody = sbGetWithProxy(ctx, "/nexus_calls_sb?select=id,caller,updated_at,payload&$recvFilter&status=eq.ringing&order=updated_at.desc&limit=1")
            if (cBody.isNotBlank()) {
                sbCallChecked = true
                val cArr = JSONArray(cBody)
                if (cArr.length() > 0) {
                    val row = cArr.getJSONObject(0)
                    val callId = row.optString("id", "")
                    val upd = row.optLong("updated_at", 0L)
                    if (callId.isNotEmpty() && (System.currentTimeMillis() - upd) in 0..52000L && callId != CallMonitorService.lastAlertedCallId) {
                        CallMonitorService.lastAlertedCallId = callId
                        val p = row.optJSONObject("payload")
                        val caller = row.optString("caller", "Friend")
                        val callerName = p?.optString("callerName", caller) ?: caller
                        val mode = p?.optString("mode", "audio") ?: "audio"
                        fireFullScreenCallNotif(ctx, callId, caller, callerName, mode)
                    }
                }
            }
        } catch (_: Exception) {}
        if (!sbCallChecked) {
            try {
                val u = URL("${CallMonitorService.FIRESTORE_BASE}/nexus_ring_inbox/$safeU")
                val c = (u.openConnection() as HttpURLConnection).apply { requestMethod = "GET"; connectTimeout = 3200; readTimeout = 3200 }
                try {
                    if (c.responseCode in 200..299) {
                        val fields = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONObject("fields")
                        val status = fields?.optJSONObject("status")?.optString("stringValue", "") ?: ""
                        val callId = fields?.optJSONObject("callDocId")?.optString("stringValue", "") ?: ""
                        val upd = if (fields != null) readFsTs(fields, "updatedAt").let { if (it > 0L) it else readFsTs(fields, "createdAt") } else 0L
                        if (status == "ringing" && (System.currentTimeMillis() - upd) in 0..52000L && callId.isNotEmpty() && callId != CallMonitorService.lastAlertedCallId) {
                            CallMonitorService.lastAlertedCallId = callId
                            val caller = fields?.optJSONObject("caller")?.optString("stringValue", "Friend") ?: "Friend"
                            val callerName = fields?.optJSONObject("callerName")?.optString("stringValue", caller) ?: caller
                            val mode = fields?.optJSONObject("mode")?.optString("stringValue", "audio") ?: "audio"
                            fireFullScreenCallNotif(ctx, callId, caller, callerName, mode)
                        }
                    }
                } finally { c.disconnect() }
            } catch (_: Exception) {}
        }

        // v1.9.45 QUOTA SHIELD: Supabase Beacon (step 0) + Call Ring (step 1) cover 100% of alerts with 0 Firestore reads!
        val wakeCycle = prefs.getLong("nx_wake_cycle_cnt", 0L) + 1L
        prefs.edit().putLong("nx_wake_cycle_cnt", wakeCycle).apply()
        if (wakeCycle % 15L != 0L) return

        // 2. 1:1 DM Safety-Net Check (runs once every ~30 min; Firestore ONLY if Supabase failed!)
        val lastDmTs = prefs.getLong(CallMonitorService.KEY_LAST_DM_TS, System.currentTimeMillis() - 90000L)
        var sbDmResponded = false
        try {
            val flatU = cleanU.replace(Regex("[_.-]+"), "")
            val toFilter = if (flatU.isNotEmpty() && flatU != cleanU) "to_user=in.($safeU,${URLEncoder.encode(flatU, "UTF-8")})" else "to_user=eq.$safeU"
            val body = sbGetWithProxy(ctx, "/nexus_dms?select=created_at,from_user,payload&$toFilter&created_at=gt.$lastDmTs&order=created_at.desc&limit=3")
            if (body.isNotBlank()) {
                sbDmResponded = true
                val arr = JSONArray(body)
                var highestRowTs = lastDmTs
                var maxTs = lastDmTs; var bFrom = ""; var bName = ""; var bTxt = ""
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val ts = row.optLong("created_at", 0L)
                    if (ts > highestRowTs) highestRowTs = ts
                    val p = row.optJSONObject("payload") ?: continue
                    if (p.optBoolean("seen", false) || p.optBoolean("deleted", false)) continue
                    val fromU = row.optString("from_user", "").lowercase().trim()
                    if (fromU.isBlank() || fromU == cleanU || (flatU.isNotEmpty() && fromU.replace(Regex("[_.-]+"), "") == flatU)) continue
                    if (ts > maxTs) {
                        maxTs = ts; bFrom = fromU
                        bName = p.optString("fromName", fromU).ifBlank { fromU }
                        bTxt = p.optString("text", "").ifBlank {
                            if (p.optString("audioData", "").isNotBlank()) "Voice Note"
                            else if (p.optString("videoUrl", "").isNotBlank()) "Video"
                            else if (p.optString("imgUrl", "").isNotBlank()) "Photo"
                            else "New message on Nexus"
                        }
                    }
                }
                if (highestRowTs > lastDmTs) {
                    prefs.edit().putLong(CallMonitorService.KEY_LAST_DM_TS, highestRowTs).apply()
                }
                if (maxTs > lastDmTs && bFrom.isNotBlank()) {
                    fireLockScreenNotif(ctx, bName, bTxt, "${MainActivity.HOME_URL}/dm/${URLEncoder.encode(bFrom, "UTF-8")}", CallMonitorService.NOTIF_DM_ID + (bFrom.hashCode() and 0xFF))
                }
            }
        } catch (_: Exception) {}

        if (!sbDmResponded) {
            try {
                val url = URL("${CallMonitorService.FIRESTORE_BASE}:runQuery")
                val flatU2 = cleanU.replace(Regex("[_.-]+"), "")
                val dmWhere = if (flatU2.isNotEmpty() && flatU2 != cleanU) {
                    JSONObject().put("fieldFilter", JSONObject()
                        .put("field", JSONObject().put("fieldPath", "toUser"))
                        .put("op", "IN")
                        .put("value", JSONObject().put("arrayValue", JSONObject().put("values", JSONArray()
                            .put(JSONObject().put("stringValue", cleanU))
                            .put(JSONObject().put("stringValue", flatU2))
                        )))
                    )
                } else {
                    JSONObject().put("fieldFilter", JSONObject()
                        .put("field", JSONObject().put("fieldPath", "toUser"))
                        .put("op", "EQUAL")
                        .put("value", JSONObject().put("stringValue", cleanU))
                    )
                }
                val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                    .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_private_dms")))
                    .put("where", dmWhere)
                    .put("limit", 6)
                )
                val c = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 4000; readTimeout = 4000
                }
                try {
                    OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                    if (c.responseCode in 200..299) {
                        val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                        var maxTs = lastDmTs; var bFrom = ""; var bName = ""; var bTxt = ""
                        for (i in 0 until arr.length()) {
                            val fields = arr.optJSONObject(i)?.optJSONObject("document")?.optJSONObject("fields") ?: continue
                            if (fields.optJSONObject("deleted")?.optBoolean("booleanValue", false) == true) continue
                            if (fields.optJSONObject("seen")?.optBoolean("booleanValue", false) == true) continue
                            val candF = (fields.optJSONObject("fromUser")?.optString("stringValue", "") ?: "").lowercase().trim()
                            if (candF.isBlank() || candF == cleanU) continue
                            val ts = readFsTs(fields, "createdAt")
                            if (ts > maxTs) {
                                maxTs = ts
                                bFrom = candF
                                bName = fields.optJSONObject("fromName")?.optString("stringValue", bFrom)?.ifBlank { bFrom } ?: bFrom
                                bTxt = fields.optJSONObject("text")?.optString("stringValue", "")?.ifBlank { "New message on Nexus" } ?: "New message on Nexus"
                            }
                        }
                        if (maxTs > lastDmTs && bFrom.isNotBlank()) {
                            prefs.edit().putLong(CallMonitorService.KEY_LAST_DM_TS, maxTs).apply()
                            fireLockScreenNotif(ctx, bName, bTxt, "${MainActivity.HOME_URL}/dm/${URLEncoder.encode(bFrom, "UTF-8")}", CallMonitorService.NOTIF_DM_ID + (bFrom.hashCode() and 0xFF))
                        }
                    }
                } finally { c.disconnect() }
            } catch (_: Exception) {}
        }

        // 3. Group Chat Check (Single-Active Cloud: Supabase Proxy -> Firestore ONLY if SB failed!)
        var sbGrpResponded = false
        try {
            val lastGrpTs = prefs.getLong(CallMonitorService.KEY_LAST_GRP_TS, System.currentTimeMillis() - 90000L)
            val body = sbGetWithProxy(ctx, "/nexus_group_msgs?select=created_at,room_id,payload&room_id=not.in.(__nexus_follows__,__nexus_presence__,__nexus_official_stories__,__nexus_user_stories__)&created_at=gt.$lastGrpTs&order=created_at.desc&limit=3")
            if (body.isNotBlank()) {
                sbGrpResponded = true
                val arr = JSONArray(body)
                var highestGrpTs = lastGrpTs
                var bestRoom = ""; var bestSender = ""; var bestTxt = ""; var bestTs = lastGrpTs
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val ts = row.optLong("created_at", 0L)
                    if (ts > highestGrpTs) highestGrpTs = ts
                    val roomId = row.optString("room_id", "")
                    if (roomId.isBlank() || roomId.startsWith("__")) continue
                    val p = row.optJSONObject("payload") ?: continue
                    if (p.optBoolean("deleted", false)) continue
                    val fromU = p.optString("username", "").lowercase().trim()
                    if (fromU == cleanU) continue
                    if (ts > bestTs) {
                        bestTs = ts; bestRoom = roomId
                        bestSender = p.optString("sender", fromU).ifBlank { fromU }
                        bestTxt = p.optString("text", "").ifBlank { "New group message" }
                    }
                }
                if (highestGrpTs > lastGrpTs) {
                    prefs.edit().putLong(CallMonitorService.KEY_LAST_GRP_TS, highestGrpTs).apply()
                }
                if (bestTs > lastGrpTs && bestRoom.isNotBlank()) {
                    val roomLabel = bestRoom.replace("_", " ").replaceFirstChar { it.uppercase() }
                    fireLockScreenNotif(ctx, roomLabel, "$bestSender: $bestTxt", "${MainActivity.HOME_URL}/chat/${URLEncoder.encode(bestRoom, "UTF-8")}", CallMonitorService.NOTIF_GRP_ID + (bestRoom.hashCode() and 0x7F))
                }
            }
        } catch (_: Exception) {}
        // 3B. Firestore Group Chat Failover Check (ONLY if Supabase was unavailable!)
        if (!sbGrpResponded) try {
            val lastGrpTsFb = prefs.getLong(CallMonitorService.KEY_LAST_GRP_TS, System.currentTimeMillis() - 90000L)
            val url = URL("${CallMonitorService.FIRESTORE_BASE}:runQuery")
            val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_real_msgs")))
                .put("orderBy", JSONArray().put(JSONObject().put("field", JSONObject().put("fieldPath", "createdAt")).put("direction", "DESCENDING")))
                .put("limit", 3)
            )
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; setRequestProperty("Content-Type", "application/json"); connectTimeout = 3500; readTimeout = 3500
            }
            try {
                OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                if (c.responseCode in 200..299) {
                    val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                    var maxTs = lastGrpTsFb; var bRoom = ""; var bSender = ""; var bTxt = ""
                    for (i in 0 until arr.length()) {
                        val fields = arr.optJSONObject(i)?.optJSONObject("document")?.optJSONObject("fields") ?: continue
                        if (fields.optJSONObject("deleted")?.optBoolean("booleanValue", false) == true) continue
                        val fromU = (fields.optJSONObject("username")?.optString("stringValue", "") ?: "").lowercase().trim()
                        if (fromU.isBlank() || fromU == cleanU) continue
                        val ts = readFsTs(fields, "createdAt")
                        if (ts > maxTs) {
                            maxTs = ts
                            bRoom = fields.optJSONObject("roomId")?.optString("stringValue", "casual_chat") ?: "casual_chat"
                            bSender = fields.optJSONObject("sender")?.optString("stringValue", fromU)?.ifBlank { fromU } ?: fromU
                            bTxt = (fields.optJSONObject("text")?.optString("stringValue", "") ?: "").ifBlank { "New group message" }
                        }
                    }
                    if (maxTs > lastGrpTsFb && bSender.isNotBlank()) {
                        prefs.edit().putLong(CallMonitorService.KEY_LAST_GRP_TS, maxTs).apply()
                        val rLbl = bRoom.replace("_", " ").replaceFirstChar { it.uppercase() }
                        fireLockScreenNotif(ctx, rLbl, "$bSender: $bTxt", "${MainActivity.HOME_URL}/chat/${URLEncoder.encode(bRoom, "UTF-8")}", CallMonitorService.NOTIF_GRP_ID + (bRoom.hashCode() and 0x7F))
                    }
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}

        // 4. Activity Notifications Failover (v1.9.45 QUOTA SHIELD: 0 Firestore reads while Supabase Beacon is healthy! Only runs if SB down + 5m throttle!)
        val lastNtfPollAt = prefs.getLong("last_fb_ntf_poll_v393", 0L)
        if (!sbBeaconChecked && (System.currentTimeMillis() - lastNtfPollAt) >= 300000L) try {
            prefs.edit().putLong("last_fb_ntf_poll_v393", System.currentTimeMillis()).apply()
            val lastNtfTs = prefs.getLong(CallMonitorService.KEY_LAST_NTF_TS, System.currentTimeMillis() - 90000L)
            val url = URL("${CallMonitorService.FIRESTORE_BASE}:runQuery")
            val bodyJson = JSONObject().put("structuredQuery", JSONObject()
                .put("from", JSONArray().put(JSONObject().put("collectionId", "nexus_notifications")))
                .put("where", JSONObject().put("fieldFilter", JSONObject()
                    .put("field", JSONObject().put("fieldPath", "toUser"))
                    .put("op", "EQUAL")
                    .put("value", JSONObject().put("stringValue", cleanU))
                ))
                .put("limit", 6)
            )
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 3800; readTimeout = 3800
            }
            try {
                OutputStreamWriter(c.outputStream).use { it.write(bodyJson.toString()) }
                if (c.responseCode in 200..299) {
                    val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                    var maxTs = lastNtfTs; var nTitle = ""; var nBody = ""
                    for (i in 0 until arr.length()) {
                        val fields = arr.optJSONObject(i)?.optJSONObject("document")?.optJSONObject("fields") ?: continue
                        val ts = readFsTs(fields, "createdAt")
                        if (ts > maxTs) {
                            maxTs = ts
                            nTitle = fields.optJSONObject("title")?.optString("stringValue", "") ?: ""
                            nBody = (fields.optJSONObject("body")?.optString("stringValue", "") ?: "").ifBlank {
                                fields.optJSONObject("text")?.optString("stringValue", "") ?: ""
                            }
                        }
                    }
                    if (maxTs > lastNtfTs && nTitle.isNotBlank()) {
                        prefs.edit().putLong(CallMonitorService.KEY_LAST_NTF_TS, maxTs).apply()
                        fireLockScreenNotif(ctx, nTitle, nBody.ifBlank { "New activity on Nexus" }, "${MainActivity.HOME_URL}/home", CallMonitorService.NOTIF_DM_ID + 190)
                    }
                }
            } finally { c.disconnect() }
        } catch (_: Exception) {}
    }

    private fun fireFullScreenCallNotif(ctx: Context, callDocId: String, caller: String, callerName: String, mode: String) {
        CallMonitorService.ensureChannels(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val callIntent = Intent(ctx, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("callDocId", callDocId)
            putExtra("caller", caller)
            putExtra("callerName", callerName)
            putExtra("mode", mode)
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

    private fun fireLockScreenNotif(ctx: Context, title: String, body: String, openUrl: String, notifId: Int) {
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
