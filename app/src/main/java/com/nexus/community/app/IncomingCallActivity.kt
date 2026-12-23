package com.nexus.community.app

import android.app.KeyguardManager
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
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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
    private var avatarImgView: ImageView? = null
    private var avatarInitTv: TextView? = null
    private var callerNameTv: TextView? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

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
        try {
            window.statusBarColor = Color.parseColor("#050811")
            window.navigationBarColor = Color.parseColor("#050811")
            val ctrl = WindowCompat.getInsetsController(window, window.decorView)
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
        } catch (_: Exception) {}

        callDocId = intent.getStringExtra("callDocId") ?: ""
        val caller = (intent.getStringExtra("caller") ?: "nexus").trim().lowercase()
        val rawName = (intent.getStringExtra("callerName") ?: "").trim()
        val callerName = if (rawName.isNotBlank() && !rawName.equals("Nexus Voice Call", true) && !rawName.equals("Nexus Video Call", true)) rawName else caller
        val callerDp = (intent.getStringExtra("callerDp") ?: "").trim()
        val mode = (intent.getStringExtra("mode") ?: "audio").lowercase()
        val isVid = mode == "video" || mode == "screen"

        buildBrandedCallUi(callerName, caller, isVid)
        hydrateCallerProfileAsync(caller, callerDp)
        startNativeRingAndVibration()
        startAutoDismissWatcher()
    }

    private fun buildBrandedCallUi(callerName: String, caller: String, isVid: Boolean) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0D1B33"), Color.parseColor("#050811"), Color.parseColor("#03060D"))
            )
            setPadding(dp(24), dp(46), dp(24), dp(46))
        }

        val badge = TextView(this).apply {
            text = if (isVid) "●  Nexus Video Call" else "●  Nexus Voice Call"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(7), dp(18), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER_HORIZONTAL }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#142D26"))
                setStroke(dp(1), Color.parseColor("#10B981"))
                cornerRadius = dp(99).toFloat()
            }
        }
        root.addView(badge)

        val encTxt = TextView(this).apply {
            text = "Encrypted P2P Connection"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(8)
            }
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

        val avSize = dp(124)
        val avFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(avSize, avSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0F172A"))
                setStroke(dp(3), Color.parseColor("#10B981"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }

        val initial = callerName.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString()
            ?: caller.firstOrNull()?.uppercaseChar()?.toString() ?: "N"
        avatarInitTv = TextView(this).apply {
            text = initial
            gravity = Gravity.CENTER
            textSize = 42f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#10B981"), Color.parseColor("#0284C7"))
            ).apply { shape = GradientDrawable.OVAL }
        }
        avFrame.addView(avatarInitTv)

        avatarImgView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        avFrame.addView(avatarImgView)
        centerBox.addView(avFrame)

        callerNameTv = TextView(this).apply {
            text = callerName
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 25f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        centerBox.addView(callerNameTv)

        val handleTv = TextView(this).apply {
            text = "@$caller is calling you"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 14f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(6)
            }
        }
        centerBox.addView(handleTv)
        root.addView(centerBox)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        fun makeCircleAction(symbol: String, label: String, bgHex: String, lblHex: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                val circle = TextView(this@IncomingCallActivity).apply {
                    text = symbol
                    gravity = Gravity.CENTER
                    textSize = 26f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(dp(70), dp(70))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(bgHex))
                    }
                    elevation = dp(8).toFloat()
                    setOnClickListener { onClick() }
                }
                val lbl = TextView(this@IncomingCallActivity).apply {
                    text = label
                    setTextColor(Color.parseColor(lblHex))
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                addView(circle)
                addView(lbl)
            }
        }

        val declineCol = makeCircleAction("✕", "Decline", "#E11D48", "#FDA4AF") { onDeclineTapped() }
        val spacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(64), dp(1)) }
        val answerCol = makeCircleAction(if (isVid) "▶" else "✓", "Answer", "#10B981", "#34D399") { onAnswerTapped() }

        btnRow.addView(declineCol)
        btnRow.addView(spacer)
        btnRow.addView(answerCol)
        root.addView(btnRow)

        setContentView(root)
    }

    private fun toCircleBitmap(src: Bitmap): Bitmap {
        val sz = minOf(src.width, src.height)
        val xOff = (src.width - sz) / 2
        val yOff = (src.height - sz) / 2
        val sq = Bitmap.createBitmap(src, xOff, yOff, sz, sz)
        val out = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = sz / 2f
        c.drawCircle(r, r, r, p)
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        c.drawBitmap(sq, Rect(0, 0, sz, sz), Rect(0, 0, sz, sz), p)
        return out
    }

    private fun hydrateCallerProfileAsync(caller: String, initialDp: String) {
        Thread {
            try {
                var dpUrl = initialDp
                var realName = ""
                if (dpUrl.isBlank() && caller.isNotBlank() && caller != "friend" && caller != "nexus") {
                    val encU = URLEncoder.encode(caller, "UTF-8")
                    for (baseUrl in arrayOf(CallMonitorService.SB_DIRECT_BASE, CallMonitorService.SB_PROXY_BASE)) {
                        try {
                            val c = (URL("$baseUrl/profiles?select=display_name,avatar_url&username=eq.$encU&limit=1").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                                setRequestProperty("Authorization", "Bearer ${CallMonitorService.SB_PUB_KEY}")
                                connectTimeout = 3000; readTimeout = 3000
                            }
                            try {
                                if (c.responseCode in 200..299) {
                                    val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                                    if (arr.length() > 0) {
                                        val row = arr.getJSONObject(0)
                                        realName = row.optString("display_name", "").trim()
                                        dpUrl = row.optString("avatar_url", "").trim()
                                    }
                                    break
                                }
                            } finally { c.disconnect() }
                        } catch (_: Exception) {}
                    }
                }
                if (realName.isNotBlank()) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            callerNameTv?.text = realName
                            val ch = realName.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString()
                            if (ch != null) avatarInitTv?.text = ch
                        }
                    }
                }
                if (dpUrl.startsWith("http")) {
                    val conn = (URL(dpUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4000; readTimeout = 4000; instanceFollowRedirects = true
                    }
                    try {
                        if (conn.responseCode in 200..299) {
                            val bmp = BitmapFactory.decodeStream(conn.inputStream)
                            if (bmp != null) {
                                val circ = toCircleBitmap(bmp)
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        avatarImgView?.setImageBitmap(circ)
                                        avatarImgView?.visibility = View.VISIBLE
                                        avatarInitTv?.visibility = View.GONE
                                    }
                                }
                            }
                        }
                    } finally { conn.disconnect() }
                }
            } catch (_: Exception) {}
        }.start()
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
        } catch (_: Exception) {}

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
        } catch (_: Exception) {}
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
                    runOnUiThread { stopRingAndVibration(); finish() }
                    return@scheduleWithFixedDelay
                }
                var dismissed = false
                var sbChecked = false
                if (!CallMonitorService.isSbPaused(this@IncomingCallActivity)) {
                    val encId = URLEncoder.encode(callDocId, "UTF-8")
                    for (baseUrl in arrayOf(CallMonitorService.SB_DIRECT_BASE, CallMonitorService.SB_PROXY_BASE)) {
                        if (sbChecked) break
                        try {
                            val c2 = (URL("$baseUrl/nexus_calls_sb?id=eq.$encId&select=status&limit=1").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                setRequestProperty("apikey", CallMonitorService.SB_PUB_KEY)
                                setRequestProperty("Authorization", "Bearer ${CallMonitorService.SB_PUB_KEY}")
                                connectTimeout = 3500; readTimeout = 3500
                            }
                            try {
                                if (c2.responseCode in 200..299) {
                                    sbChecked = true
                                    val arr = JSONArray(c2.inputStream.bufferedReader().use { it.readText() })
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
                            requestMethod = "GET"; connectTimeout = 4000; readTimeout = 4000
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
                    runOnUiThread { stopRingAndVibration(); finish() }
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
            } catch (_: Exception) {}
        }
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("openUrl", "https://nexus-community01.vercel.app/?nx_call_accept=${URLEncoder.encode(callDocId, "UTF-8")}")
        }
        startActivity(mainIntent)
        finish()
    }

    private fun onDeclineTapped() {
        stopRingAndVibration()
        if (callDocId.isNotBlank()) {
            Thread {
                var sbDeclined = false
                val encId = URLEncoder.encode(callDocId, "UTF-8")
                val sbBodyStr = JSONObject().put("status", "declined").put("updated_at", System.currentTimeMillis()).toString()
                for (baseUrl in arrayOf(CallMonitorService.SB_DIRECT_BASE, CallMonitorService.SB_PROXY_BASE)) {
                    if (sbDeclined) break
                    try {
                        val c2 = (URL("$baseUrl/nexus_calls_sb?id=eq.$encId").openConnection() as HttpURLConnection).apply {
                            try { requestMethod = "PATCH" } catch (_: Exception) {
                                requestMethod = "POST"
                                setRequestProperty("X-HTTP-Method-Override", "PATCH")
                            }
                            connectTimeout = 4000; readTimeout = 4000; doOutput = true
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
                            requestMethod = "PATCH"; connectTimeout = 5000; readTimeout = 5000; doOutput = true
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
