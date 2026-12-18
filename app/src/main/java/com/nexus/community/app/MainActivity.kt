package com.nexus.community.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import android.graphics.Color
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    companion object {
        const val HOME_URL = "https://nexus-community01.vercel.app"

        @Volatile
        var isForeground: Boolean = false

        @Volatile
        var isMediaActive: Boolean = false

        @Volatile
        var activeDmPartner: String = ""

        @Volatile
        var activeGroupRoom: String = ""
    }

    private lateinit var webView: NexusRichWebView
    private var nativeSplashOverlay: FrameLayout? = null
    private var pageCommittedVisible: Boolean = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebRtcPermission: PermissionRequest? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data!!
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val runtimePermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val req = pendingWebRtcPermission
        pendingWebRtcPermission = null
        if (req != null) {
            try {
                req.grant(req.resources)
            } catch (_: Exception) {
            }
        }
        if (grants[Manifest.permission.POST_NOTIFICATIONS] == true) {
            val savedU = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getString(CallMonitorService.KEY_USERNAME, "") ?: ""
            if (savedU.isNotBlank()) {
                CallMonitorService.startForUser(applicationContext, savedU)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050816"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = NexusRichWebView(this).apply {
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(webView)

        // v1.8.6 INSTANT 0ms NATIVE NEXUS SPLASH (ZERO BLANK WHITE SCREEN WHILE WEBVIEW BOOTS!)
        val splash = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            val col = android.widget.LinearLayout(this@MainActivity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.CENTER
                )
            }
            val badge = android.widget.TextView(this@MainActivity).apply {
                text = "N"
                textSize = 30f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#34D399"))
                gravity = android.view.Gravity.CENTER
                val gd = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#090D16"))
                    cornerRadius = 42f
                    setStroke(5, Color.parseColor("#10B981"))
                }
                background = gd
                val sz = (66 * resources.displayMetrics.density).toInt()
                layoutParams = android.widget.LinearLayout.LayoutParams(sz, sz)
            }
            val lbl = android.widget.TextView(this@MainActivity).apply {
                text = "Nexus"
                textSize = 18f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
                gravity = android.view.Gravity.CENTER
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = (10 * resources.displayMetrics.density).toInt()
                layoutParams = lp
            }
            val bar = android.widget.ProgressBar(this@MainActivity).apply {
                isIndeterminate = true
                val sz = (24 * resources.displayMetrics.density).toInt()
                val lp = android.widget.LinearLayout.LayoutParams(sz, sz)
                lp.topMargin = (14 * resources.displayMetrics.density).toInt()
                layoutParams = lp
            }
            col.addView(badge)
            col.addView(lbl)
            col.addView(bar)
            addView(col)
        }
        nativeSplashOverlay = splash
        container.addView(splash)
        setContentView(container)

        configureWebView()
        requestStartupPermissions()
        setupHardwareBackNavigation()

        checkBiometricAppLockIfEnabled()
        val initialUrl = extractTargetUrl(intent) ?: HOME_URL
        // v1.8.6 INSTANT CACHE-FIRST COLD BOOT (OPENS IMMEDIATELY EVEN ON 0.30 KB/s 5G!)
        val cmInit = try { getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager } catch (_: Exception) { null }
        val netCaps = try { cmInit?.getNetworkCapabilities(cmInit.activeNetwork) } catch (_: Exception) { null }
        val isNetUp = netCaps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        webView.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
        webView.loadUrl(initialUrl)
        // Safety fallback: if stalled network prevents commit in 2.2s, force instant cache reload & fade splash smoothly
        webView.postDelayed({
            if (!pageCommittedVisible) {
                try {
                    webView.stopLoading()
                    webView.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
                    webView.loadUrl(initialUrl)
                } catch (_: Exception) {}
            }
        }, 2200L)
        webView.postDelayed({ dismissNativeSplash() }, 3800L)
        if (isNetUp) {
            webView.postDelayed({
                try { webView.settings.cacheMode = WebSettings.LOAD_DEFAULT } catch (_: Exception) {}
            }, 4500L)
        }
    }

    private fun dismissNativeSplash() {
        val sp = nativeSplashOverlay ?: return
        nativeSplashOverlay = null
        runOnUiThread {
            try {
                sp.animate().alpha(0f).setDuration(180L).withEndAction {
                    try { (sp.parent as? ViewGroup)?.removeView(sp) } catch (_: Exception) {}
                }.start()
            } catch (_: Exception) {
                try { (sp.parent as? ViewGroup)?.removeView(sp) } catch (_: Exception) {}
            }
        }
    }

    private fun extractTargetUrl(intent: Intent?): String? {
        if (intent == null) return null
        val extraUrl = intent.getStringExtra("openUrl")
        if (!extraUrl.isNullOrBlank() && extraUrl.startsWith("https://")) return extraUrl
        val dataUri = intent.dataString
        if (!dataUri.isNullOrBlank()) {
            if (dataUri.startsWith("https://nexus-community01.vercel.app")) return dataUri
            if (dataUri.startsWith("nexusapp://")) {
                val u = Uri.parse(dataUri)
                val q = if (!u.encodedQuery.isNullOrBlank()) "?${u.encodedQuery}" else ""
                val frag = if (!u.encodedFragment.isNullOrBlank()) "#${u.encodedFragment}" else ""
                return "$HOME_URL/$q$frag"
            }
        }
        return null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = extractTargetUrl(intent)
        if (!url.isNullOrBlank()) {
            val cur = webView.url ?: ""
            if (cur.startsWith(HOME_URL) && url.startsWith(HOME_URL)) {
                val safeJsUrl = org.json.JSONObject.quote(url)
                webView.evaluateJavascript(
                    "(function(){if(window.__nxHandleNativeDeepLink&&window.__nxHandleNativeDeepLink($safeJsUrl))return;window.location.href=$safeJsUrl;})();",
                    null
                )
            } else {
                webView.loadUrl(url)
            }
        }
    }

    private var lastPausedAtMs: Long = 0L
    private val bgTimerPauseRunnable = Runnable {
        if (!isForeground && !isMediaActive) {
            try { webView.pauseTimers() } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        webView.removeCallbacks(bgTimerPauseRunnable)
        webView.resumeTimers()
        webView.onResume()
        CallMonitorService.onAppForegrounded(applicationContext)
        // v1.8.5: Auto-arm CallMonitorService cleanly while app IS in foreground (Android 14/15/16 FGS safe!)
        try {
            val savedU = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getString(CallMonitorService.KEY_USERNAME, "") ?: ""
            val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (savedU.isNotBlank() && notifOk && CallMonitorService.activeInstance == null) {
                CallMonitorService.startForUser(applicationContext, savedU)
            }
        } catch (_: Exception) {}
        // v1.7.0: Instantly flush & sync DM/Group messages when returning to Nexus App!
        webView.postDelayed({
            try { webView.evaluateJavascript("window.__nxForceInstantSync && window.__nxForceInstantSync();", null) } catch (_: Exception) {}
        }, 250)
        // Trigger seamless Zero-Logout OTA web update check whenever user resumes app after 90s+
        if (lastPausedAtMs > 0L && (System.currentTimeMillis() - lastPausedAtMs) > 90000L) {
            webView.postDelayed({
                try { webView.evaluateJavascript("window.__nxCheckLiveAutoUpdate && window.__nxCheckLiveAutoUpdate(false);", null) } catch (_: Exception) {}
            }, 900)
        }
    }

    override fun onPause() {
        isForeground = false
        lastPausedAtMs = System.currentTimeMillis()
        webView.onPause()
        // v1.7.0: 20s grace delay before pausing JS timers so switching to Gmail (for OTP) or quick chats never drops WebSockets!
        webView.removeCallbacks(bgTimerPauseRunnable)
        if (!isMediaActive) {
            webView.postDelayed(bgTimerPauseRunnable, 20000L)
        }
        CallMonitorService.onAppBackgrounded(applicationContext)
        super.onPause()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.cacheMode = WebSettings.LOAD_DEFAULT
        // Clean User-Agent so Google Sign-In & WebRTC work smoothly without WebView blocks
        s.userAgentString = s.userAgentString.replace("; wv", "")
        // Permanently block Android OS Dark Mode from force-darkening Nexus White Theme!
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, false)
            }
            @Suppress("DEPRECATION")
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                WebSettingsCompat.setForceDark(s, WebSettingsCompat.FORCE_DARK_OFF)
            }
        } catch (_: Exception) {}

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(NexusAndroidBridge(), "NexusAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val host = (uri.host ?: "").lowercase()
                // Open Google OAuth inside sleek In-App Chrome Custom Tabs (never leaves to external Chrome!)
                if (uri.scheme == "https" && (host == "accounts.google.com" || uri.toString().contains("/auth/v1/authorize"))) {
                    try {
                        val colorParams = CustomTabColorSchemeParams.Builder()
                            .setToolbarColor(Color.parseColor("#10B981"))
                            .build()
                        val customTabs = CustomTabsIntent.Builder()
                            .setDefaultColorSchemeParams(colorParams)
                            .setShowTitle(true)
                            .build()
                        customTabs.launchUrl(this@MainActivity, uri)
                        return true
                    } catch (_: Exception) {}
                }
                val inAppHosts = listOf(
                    "nexus-community01.vercel.app",
                    "challengers-live.github.io",
                    "supabase.co",
                    "firebaseapp.com",
                    "googleapis.com"
                )
                if (uri.scheme == "https" && inAppHosts.any { host == it || host.endsWith(".$it") }) {
                    return false
                }
                if (uri.scheme == "tel" || uri.scheme == "mailto" || uri.scheme == "whatsapp" || uri.scheme == "https" || uri.scheme == "http") {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        return true
                    } catch (_: Exception) {
                    }
                }
                return false
            }

            private var hasLoadedAppOnce = false
            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                pageCommittedVisible = true
                dismissNativeSplash()
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageCommittedVisible = true
                dismissNativeSplash()
                if (url != null && url.startsWith(HOME_URL)) {
                    hasLoadedAppOnce = true
                    mainFrameRetryCount = 0
                    try { view?.settings?.cacheMode = WebSettings.LOAD_DEFAULT } catch (_: Exception) {}
                }
                webView.evaluateJavascript("window.__nxSyncNativeAndroidUser && window.__nxSyncNativeAndroidUser();", null)
            }

            private var mainFrameRetryCount = 0
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame != true) return
                // v1.8.0 CRITICAL FIX: NEVER wipe an already-loaded Nexus screen on slow 4G hiccup!
                if (hasLoadedAppOnce) return
                val code = error?.errorCode ?: 0
                if (code == ERROR_UNKNOWN || code == ERROR_REDIRECT_LOOP) return
                if (mainFrameRetryCount < 3) {
                    mainFrameRetryCount++
                    view?.postDelayed({
                        try {
                            view.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
                            view.loadUrl(HOME_URL)
                            view.postDelayed({ view.settings.cacheMode = WebSettings.LOAD_DEFAULT }, 5000)
                        } catch (_: Exception) {}
                    }, if (mainFrameRetryCount == 1) 250L else 1200L * mainFrameRetryCount)
                    return
                }
                mainFrameRetryCount = 0
                val autoHealHtml = "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'></head><body style='margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#f8fafc;color:#0f172a;font-family:system-ui,sans-serif;text-align:center;padding:24px;'><div><div style='width:38px;height:38px;border:3px solid #cbd5e1;border-top-color:#10b981;border-radius:50%;margin:0 auto 12px;animation:s .8s linear infinite;'></div><style>@keyframes s{to{transform:rotate(360deg)}}</style><div style='font-size:15px;font-weight:800;margin-bottom:4px;'>Loading Nexus...</div><div style='font-size:12px;color:#64748b;'>Slow network — auto-opening cached app</div></div><script>setTimeout(function(){location.replace('$HOME_URL');},2200);window.addEventListener('online',function(){location.replace('$HOME_URL');});</script></body></html>"
                view?.loadDataWithBaseURL(HOME_URL, autoHealHtml, "text/html", "UTF-8", null)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // Permanently prevents Android WebView Black Screen on low-RAM renderer crash!
                runOnUiThread {
                    try {
                        recreate()
                    } catch (_: Exception) {
                        webView.loadUrl(HOME_URL)
                    }
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                wv: WebView?,
                filePathCb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = filePathCb

                val acceptTypes = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
                val mime = if (acceptTypes.size == 1) acceptTypes[0] else "*/*"

                val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mime
                    if (acceptTypes.size > 1) {
                        putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes.toTypedArray())
                    }
                    if (params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }

                return try {
                    fileChooserLauncher.launch(Intent.createChooser(pickIntent, "Select Media for Nexus"))
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    val needed = mutableListOf<String>()
                    if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    ) {
                        needed.add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                    ) {
                        needed.add(Manifest.permission.CAMERA)
                    }

                    if (needed.isEmpty()) {
                        try {
                            request.grant(request.resources)
                        } catch (_: Exception) {
                        }
                    } else {
                        pendingWebRtcPermission = request
                        runtimePermsLauncher.launch(needed.toTypedArray())
                    }
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (url.startsWith("data:", ignoreCase = true)) {
                saveDataUrlToDownloads(url, "Nexus_Official_${System.currentTimeMillis()}.jpg")
                return@setDownloadListener
            }
            if (url.startsWith("http://") || url.startsWith("https://")) {
                try {
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimetype)
                        addRequestHeader("User-Agent", userAgent)
                        setTitle(fileName)
                        setDescription("Downloading from Nexus Official")
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                    Toast.makeText(this, "Downloading $fileName", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                    Toast.makeText(this, "Unable to start download", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun setupHardwareBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.__nxHandleNativeBack ? window.__nxHandleNativeBack() : 'fallback'; })()"
                ) { raw ->
                    val res = (raw ?: "").trim().trim('"')
                    when (res) {
                        "handled", "warn" -> { /* Handled cleanly inside Nexus 1-Step Back Router! */ }
                        "exit" -> finish()
                        else -> {
                            if (webView.canGoBack()) webView.goBack()
                            else finish()
                        }
                    }
                }
            }
        })
    }

    private fun requestStartupPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isNotEmpty()) {
            runtimePermsLauncher.launch(perms.toTypedArray())
        }
    }

    private fun saveDataUrlToDownloads(dataUrl: String, fileName: String) {
        Thread {
            try {
                val commaIdx = dataUrl.indexOf(',')
                if (commaIdx < 0) return@Thread
                val meta = dataUrl.substring(5, commaIdx)
                val mime = meta.substringBefore(";").ifBlank { "image/jpeg" }
                val bytes = Base64.decode(dataUrl.substring(commaIdx + 1), Base64.DEFAULT)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!dir.exists()) dir.mkdirs()
                    FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
                }
                runOnUiThread {
                    Toast.makeText(this, "Saved to Downloads: $fileName", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Unable to save file", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    inner class NexusAndroidBridge {
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun getAppVersion(): String = "1.8.5"

        @JavascriptInterface
        fun setMediaActive(active: Boolean) {
            isMediaActive = active
        }

        @JavascriptInterface
        fun setActiveChat(partner: String) {
            activeDmPartner = partner.trim().lowercase()
        }

        @JavascriptInterface
        fun setActiveGroup(roomId: String) {
            activeGroupRoom = roomId.trim().lowercase()
        }

        @JavascriptInterface
        fun setBatteryEcoMode(ecoEnabled: Boolean) {
            CallMonitorService.setBatteryEco(applicationContext, ecoEnabled)
        }

        @JavascriptInterface
        fun clearHttpCacheOnly() {
            runOnUiThread {
                try { webView.clearCache(false) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun isBatteryEcoMode(): Boolean {
            return getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(CallMonitorService.KEY_BATTERY_ECO, false)
        }

        @JavascriptInterface
        fun saveSupabaseToken(token: String) {
            val cleanTok = token.trim()
            val ed = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE).edit()
            if (cleanTok.isNotEmpty()) ed.putString(CallMonitorService.KEY_SB_TOKEN, cleanTok)
            else ed.remove(CallMonitorService.KEY_SB_TOKEN)
            ed.apply()
        }

        @JavascriptInterface
        fun registerUser(username: String) {
            val clean = username.trim().lowercase()
            if (clean.isNotEmpty() && clean != "member") {
                CallMonitorService.startForUser(applicationContext, clean)
            }
        }

        @JavascriptInterface
        fun logoutUser() {
            CallMonitorService.stopAll(applicationContext)
        }

        @JavascriptInterface
        fun showNotification(title: String, body: String) {
            showNotificationWithUrl(title, body, "/")
        }

        @JavascriptInterface
        fun showNotificationWithUrl(title: String, body: String, targetPath: String) {
            try {
                // v1.8.5 Smart Same-Chat Suppression: Never fire OS banner if user is actively inside this exact DM/Group!
                if (isForeground) {
                    val pLow = targetPath.lowercase()
                    if (activeDmPartner.isNotBlank() && pLow.contains("/dm/$activeDmPartner")) return
                    if (activeGroupRoom.isNotBlank() && pLow.contains("/chat")) return
                }
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        CallMonitorService.CHANNEL_DM,
                        "Nexus Messages",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        enableVibration(true)
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    }
                    nm.createNotificationChannel(ch)
                }
                val resolvedUrl = if (targetPath.startsWith("https://")) targetPath else (HOME_URL + if (targetPath.startsWith("/")) targetPath else "/$targetPath")
                val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("openUrl", resolvedUrl)
                }
                val pi = PendingIntent.getActivity(
                    applicationContext,
                    (System.currentTimeMillis() and 0xFFFF).toInt(),
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(applicationContext, CallMonitorService.CHANNEL_DM)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title.ifBlank { "Nexus Community" })
                    .setContentText(body.ifBlank { "New update on Nexus" })
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body.ifBlank { "New update on Nexus" }))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                nm.notify(CallMonitorService.NOTIF_DM_ID + ((title.hashCode() and 0x7F)), notif)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun stopIncomingCall() {
            CallMonitorService.cancelIncomingNotification(applicationContext)
            IncomingCallActivity.currentInstance?.let { act ->
                act.runOnUiThread { act.finish() }
            }
        }

        @JavascriptInterface
        fun saveDataUrl(dataUrl: String, fileName: String) {
            saveDataUrlToDownloads(dataUrl, fileName.ifBlank { "Nexus_Official_${System.currentTimeMillis()}.jpg" })
        }

        @JavascriptInterface
        fun setBiometricLock(enabled: Boolean) {
            getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean("bio_lock_enabled", enabled).apply()
        }

        @JavascriptInterface
        fun isBiometricLockEnabled(): Boolean {
            return getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean("bio_lock_enabled", false)
        }

        @JavascriptInterface
        fun isIgnoringBatteryOptimizations(): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    pm.isIgnoringBatteryOptimizations(packageName)
                } else true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun openAppNotificationSettings() {
            runOnUiThread {
                try {
                    val i = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    }
                    startActivity(i)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun requestBatteryOptimizationExemption() {
            runOnUiThread {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                            val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:$packageName")
                            }
                            startActivity(i)
                        } else {
                            Toast.makeText(this@MainActivity, "Background notifications already unrestricted!", Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun checkBiometricAppLockIfEnabled() {
        val enabled = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean("bio_lock_enabled", false)
        if (!enabled) return
        try {
            val bm = BiometricManager.from(this)
            val canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) return
            val executor = ContextCompat.getMainExecutor(this)
            val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    finish()
                }
            })
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock Nexus Official")
                .setSubtitle("Verify your fingerprint, face, or device PIN")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build()
            prompt.authenticate(info)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
