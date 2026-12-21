package com.nexus.community.app

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class IncomingCallActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var currentInstance: IncomingCallActivity? = null
    }

    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var statusPoller: ScheduledExecutorService? = null
    private var callDocId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentInstance = this

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        callDocId = intent.getStringExtra("callDocId") ?: ""
        val caller = intent.getStringExtra("caller") ?: "nexus"
        val callerName = intent.getStringExtra("callerName") ?: caller
        val mode = intent.getStringExtra("mode") ?: "audio"
        val isVid = mode == "video" || mode == "screen"

        buildBrandedCallUi(callerName, caller, isVid)
        startNativeRingAndVibration()
        startAutoDismissWatcher()
    }

    private fun buildBrandedCallUi(callerName: String, caller: String, isVid: Boolean) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#050811"))
            setPadding(56, 120, 56, 110)
        }

        val badge = TextView(this).apply {
            text = if (isVid) "Nexus Video Call" else "Nexus Voice Call"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(36, 16, 36, 16)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#142D26"))
                setStroke(2, Color.parseColor("#10B981"))
                cornerRadius = 99f
            }
        }
        root.addView(badge)

        val encTxt = TextView(this).apply {
            text = "Encrypted P2P Connection"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(0, 18, 0, 0)
        }
        root.addView(encTxt)

        val centerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val initial = callerName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "N"
        val avatar = TextView(this).apply {
            text = initial
            gravity = Gravity.CENTER
            textSize = 44f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#020617"))
            layoutParams = LinearLayout.LayoutParams(280, 280)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#10B981"), Color.parseColor("#38BDF8"))
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(6, Color.WHITE)
            }
        }
        centerBox.addView(avatar)

        val nameTv = TextView(this).apply {
            text = callerName
            setTextColor(Color.WHITE)
            textSize = 27f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 42, 0, 10)
        }
        centerBox.addView(nameTv)

        val handleTv = TextView(this).apply {
            text = "@$caller is calling you on Nexus..."
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 14.5f
            gravity = Gravity.CENTER
        }
        centerBox.addView(handleTv)
        root.addView(centerBox)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val declineBtn = Button(this).apply {
            text = "Decline"
            setTextColor(Color.WHITE)
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            isAllCaps = false
            setPadding(52, 34, 52, 34)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E11D48"))
                cornerRadius = 99f
            }
            setOnClickListener { onDeclineTapped() }
        }

        val spacer = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(42, 1)
        }

        val answerBtn = Button(this).apply {
            text = "Answer"
            setTextColor(Color.parseColor("#020617"))
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            isAllCaps = false
            setPadding(52, 34, 52, 34)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#10B981"))
                cornerRadius = 99f
            }
            setOnClickListener { onAnswerTapped() }
        }

        btnRow.addView(declineBtn)
        btnRow.addView(spacer)
        btnRow.addView(answerBtn)
        root.addView(btnRow)

        setContentView(root)
    }

    private fun startNativeRingAndVibration() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(applicationContext, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isLooping = true
                }
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                play()
            }
        } catch (_: Exception) {
        }

        try {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val pattern = longArrayOf(0, 500, 300, 500, 700)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopRingAndVibration() {
        try { ringtone?.stop() } catch (_: Exception) {}
        ringtone = null
        try { vibrator?.cancel() } catch (_: Exception) {}
        CallMonitorService.cancelIncomingNotification(this)
    }

    private fun startAutoDismissWatcher() {
        if (callDocId.isBlank()) return
        val startedAt = System.currentTimeMillis()
        statusPoller = Executors.newSingleThreadScheduledExecutor()
        statusPoller?.scheduleWithFixedDelay({
            try {
                if (System.currentTimeMillis() - startedAt > 50000L) {
                    runOnUiThread {
                        stopRingAndVibration()
                        finish()
                    }
                    return@scheduleWithFixedDelay
                }
                var dismissed = false
                var sbChecked = false
                if (!CallMonitorService.isSbPaused(this@IncomingCallActivity)) {
                    val encId = java.net.URLEncoder.encode(callDocId, "UTF-8")
                    for (baseUrl in arrayOf(CallMonitorService.SB_PROXY_BASE, CallMonitorService.SB_DIRECT_BASE)) {
                        if (sbChecked) break
                        try {
                            val c2 = (URL("$baseUrl/nexus_calls_sb?id=eq.$encId&select=status&limit=1").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                                setRequestProperty("Authorization", "Bearer ${CallMonitorService.SB_PUB_KEY}")
                                connectTimeout = 3500
                                readTimeout = 3500
                            }
                            try {
                                if (c2.responseCode in 200..299) {
                                    sbChecked = true
                                    val arr = org.json.JSONArray(c2.inputStream.bufferedReader().use { it.readText() })
                                    if (arr.length() > 0) {
                                        val st2 = arr.getJSONObject(0).optString("status", "")
                                        if (st2 == "ended" || st2 == "declined" || st2 == "connected") dismissed = true
                                    }
                                }
                            } finally { c2.disconnect() }
                        } catch (_: Exception) {}
                    }
                }
                if (!dismissed && !sbChecked) {
                    try {
                        val u = URL("${CallMonitorService.FIRESTORE_BASE}/nexus_calls/$callDocId")
                        val c = (u.openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 4000
                            readTimeout = 4000
                        }
                        try {
                            if (c.responseCode in 200..299) {
                                val txt = c.inputStream.bufferedReader().use { it.readText() }
                                val st = JSONObject(txt).optJSONObject("fields")?.optJSONObject("status")?.optString("stringValue", "") ?: ""
                                if (st == "ended" || st == "declined" || st == "connected") dismissed = true
                            }
                        } finally { c.disconnect() }
                    } catch (_: Exception) {}
                }
                if (dismissed) {
                    runOnUiThread {
                        stopRingAndVibration()
                        finish()
                    }
                }
            } catch (_: Exception) {}
        }, 2, 2, TimeUnit.SECONDS)
    }

    private fun onAnswerTapped() {
        stopRingAndVibration()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                km.requestDismissKeyguard(this, null)
            } catch (_: Exception) {
            }
        }
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", "https://nexus-community01.vercel.app/?nx_call_accept=${java.net.URLEncoder.encode(callDocId, "UTF-8")}")
        }
        startActivity(mainIntent)
        finish()
    }

    private fun onDeclineTapped() {
        stopRingAndVibration()
        if (callDocId.isNotBlank()) {
            Thread {
                // v1.9.45 SUPABASE-PRIMARY DECLINE (Proxy + Direct fallback + Android-safe POST upsert fallback for strict JVMs!)
                var sbDeclined = false
                val encId = java.net.URLEncoder.encode(callDocId, "UTF-8")
                val sbBodyStr = JSONObject().put("status", "declined").put("updated_at", System.currentTimeMillis()).toString()
                for (baseUrl in arrayOf(CallMonitorService.SB_PROXY_BASE, CallMonitorService.SB_DIRECT_BASE)) {
                    if (sbDeclined) break
                    try {
                        val c2 = (URL("$baseUrl/nexus_calls_sb?id=eq.$encId").openConnection() as HttpURLConnection).apply {
                            try { requestMethod = "PATCH" } catch (_: Exception) {
                                requestMethod = "POST"
                                setRequestProperty("X-HTTP-Method-Override", "PATCH")
                            }
                            connectTimeout = 4000
                            readTimeout = 4000
                            doOutput = true
                            setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                            setRequestProperty("Authorization", "Bearer ${CallMonitorService.SB_PUB_KEY}")
                            setRequestProperty("Content-Type", "application/json")
                            setRequestProperty("Prefer", "return=minimal")
                        }
                        try {
                            OutputStreamWriter(c2.outputStream).use { it.write(sbBodyStr) }
                            sbDeclined = c2.responseCode in 200..299
                        } finally { c2.disconnect() }
                    } catch (_: Exception) {}
                }
                if (!sbDeclined) {
                    try {
                        val patchUrl = URL("${CallMonitorService.FIRESTORE_BASE}/nexus_calls/$callDocId?updateMask.fieldPaths=status&updateMask.fieldPaths=updatedAt")
                        val conn = (patchUrl.openConnection() as HttpURLConnection).apply {
                            requestMethod = "PATCH"
                            connectTimeout = 5000
                            readTimeout = 5000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json")
                        }
                        try {
                            val body = JSONObject().put(
                                "fields",
                                JSONObject()
                                    .put("status", JSONObject().put("stringValue", "declined"))
                                    .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
                            )
                            OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                            conn.responseCode
                        } finally { conn.disconnect() }
                    } catch (_: Exception) {}
                }
            }.start()
        }
        finish()
    }

    override fun onDestroy() {
        statusPoller?.shutdownNow()
        statusPoller = null
        stopRingAndVibration()
        if (currentInstance === this) currentInstance = null
        super.onDestroy()
    }
}
