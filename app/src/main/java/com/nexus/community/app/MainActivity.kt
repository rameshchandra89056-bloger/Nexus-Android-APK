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
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import androidx.core.view.WindowCompat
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

        @Volatile
        private var activeRef: java.lang.ref.WeakReference<MainActivity>? = null

        fun deliverInstantFcmToWeb(type: String, fromUser: String, roomId: String, title: String, body: String, url: String): Boolean {
            val act = activeRef?.get() ?: return false
            if (act.isFinishing || act.isDestroyed) return false
            return try {
                val payload = JSONObject().apply {
                    put("type", type)
                    put("fromUser", fromUser)
                    put("roomId", roomId)
                    put("title", title)
                    put("body", body)
                    put("url", url)
                }.toString()
                act.runOnUiThread {
                    try {
                        if (act::webView.isInitialized) {
                            act.webView.evaluateJavascript("window.__nxOnNativeFcmForeground && window.__nxOnNativeFcmForeground($payload);", null)
                        }
                    } catch (_: Exception) {}
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private lateinit var webView: NexusRichWebView
    private lateinit var rootContainer: FrameLayout
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebRtcPermission: PermissionRequest? = null
    private var callAudioFocusReq: AudioFocusRequest? = null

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

        val data = result.data ?: run { cb.onReceiveValue(null); return@registerForActivityResult }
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
                val anyDenied = grants.entries.any { (k, v) -> (k == Manifest.permission.CAMERA || k == Manifest.permission.RECORD_AUDIO) && !v }
                if (anyDenied) req.deny() else req.grant(req.resources)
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
        try { CallMonitorService.ensureChannels(applicationContext); CallMonitorService.cancelLegacyWakeAlarm(applicationContext) } catch (_: Exception) {}

        val savedTheme = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
            .getString("app_theme_mode", "light") ?: "light"
        val initBgHex = when (savedTheme) {
            "dark" -> "#090D16"
            "ocean" -> "#071428"
            else -> "#F8FAFC"
        }
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(initBgHex))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = NexusRichWebView(this).apply {
            setBackgroundColor(Color.parseColor(initBgHex))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (_: Exception) {}
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer.addView(webView)
        rootContainer.addView(fullscreenContainer)
        setContentView(rootContainer)
        applyNativeSystemBars(savedTheme)

        configureWebView()
        requestStartupPermissions()
        try { NexusFcmService.syncTokenNow(applicationContext) } catch (_: Exception) {}
        setupHardwareBackNavigation()

        checkBiometricAppLockIfEnabled()
        val rawInitUrl = extractTargetUrl(intent)
        val initialUrl = if (!rawInitUrl.isNullOrBlank() && isApkDownloadUrl(rawInitUrl)) {
            triggerExternalApkDownload(rawInitUrl)
            HOME_URL
        } else {
            rawInitUrl ?: HOME_URL
        }
        // v1.8.0 ZERO-RECONNECT-SCREEN BOOT: If network is offline/weak on launch, open cached app immediately!
        val cmInit = try { getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager } catch (_: Exception) { null }
        val netCaps = try { cmInit?.getNetworkCapabilities(cmInit.activeNetwork) } catch (_: Exception) { null }
        val isNetUp = netCaps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!isNetUp) {
            webView.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
        }
        webView.loadUrl(initialUrl)
    }

    private fun extractTargetUrl(intent: Intent?): String? {
        if (intent == null) return null
        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedTxt = (intent.getStringExtra(Intent.EXTRA_TEXT) ?: "").trim().take(900)
            val sharedSub = (intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: "").trim().take(160)
            if (sharedTxt.isNotBlank() || sharedSub.isNotBlank()) {
                return "$HOME_URL/share?title=${Uri.encode(sharedSub)}&text=${Uri.encode(sharedTxt)}"
            }
        }
        val extraUrl = intent.getStringExtra("openUrl") ?: intent.getStringExtra("url")
        if (!extraUrl.isNullOrBlank()) {
            if (extraUrl.startsWith("https://")) return extraUrl
            if (extraUrl.startsWith("/")) return HOME_URL + extraUrl
        }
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

    private fun isApkDownloadUrl(rawUrl: String): Boolean {
        val low = rawUrl.lowercase().trim()
        return low.contains("/download-apk") || low.contains("/latest-apk") || low.contains("/api/download-apk") || low.endsWith(".apk")
    }

    private fun triggerExternalApkDownload(rawUrl: String) {
        val directApk = if (rawUrl.lowercase().endsWith(".apk")) {
            rawUrl
        } else {
            "https://github.com/rameshchandra89056-bloger/Nexus-Android-APK/releases/latest/download/Nexus-Official-Latest.apk"
        }
        try {
            val req = DownloadManager.Request(Uri.parse(directApk)).apply {
                setMimeType("application/vnd.android.package-archive")
                setTitle("Nexus-Official-Latest.apk")
                setDescription("Downloading Nexus Official Update...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Nexus-Official-Latest.apk")
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(this, "Downloading Nexus Official APK update...", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(directApk)))
            } catch (_: Exception) {}
        }
    }

    private fun applyNativeSystemBars(themeMode: String) {
        try {
            val clean = themeMode.lowercase().trim()
            val isLight = (clean != "dark" && clean != "ocean")
            val barHex = when (clean) {
                "dark" -> "#0F172A"
                "ocean" -> "#0A1B33"
                else -> "#FFFFFF"
            }
            val bgHex = when (clean) {
                "dark" -> "#090D16"
                "ocean" -> "#071428"
                else -> "#F8FAFC"
            }
            window.statusBarColor = Color.parseColor(barHex)
            window.navigationBarColor = Color.parseColor(barHex)
            if (::webView.isInitialized) webView.setBackgroundColor(Color.parseColor(bgHex))
            val ctrl = WindowCompat.getInsetsController(window, window.decorView)
            ctrl.isAppearanceLightStatusBars = isLight
            ctrl.isAppearanceLightNavigationBars = isLight
        } catch (_: Exception) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = extractTargetUrl(intent)
        if (!url.isNullOrBlank()) {
            if (isApkDownloadUrl(url)) {
                triggerExternalApkDownload(url)
                return
            }
            val cur = webView.url ?: ""
            if (cur.startsWith(HOME_URL) && url.startsWith(HOME_URL)) {
                val safeJsUrl = org.json.JSONObject.quote(url)
                // v1.9.57 INSTANT APK OAUTH HANDOFF: Pass access_token/refresh_token/token_hash directly to running WebView with ZERO reload!
                val isAuthReturn = url.contains("access_token=") || url.contains("nx_handoff_at=") || url.contains("token_hash=") || url.contains("code=")
                if (isAuthReturn) {
                    webView.evaluateJavascript(
                        "(function(){try{if(window.__nxHandleNativeDeepLink&&window.__nxHandleNativeDeepLink($safeJsUrl))return;}catch(e){}window.location.href=$safeJsUrl;})();",
                        null
                    )
                } else {
                    webView.evaluateJavascript(
                        "(function(){if(window.__nxHandleNativeDeepLink&&window.__nxHandleNativeDeepLink($safeJsUrl))return;window.location.href=$safeJsUrl;})();",
                        null
                    )
                }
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
        activeRef = java.lang.ref.WeakReference(this)
        webView.removeCallbacks(bgTimerPauseRunnable)
        webView.resumeTimers()
        webView.onResume()
        // v1.9.44 FIX: Auto-restore LOAD_DEFAULT cacheMode once internet returns (fixes permanent offline-cache lock!)
        try {
            val cmRes = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val capsRes = cmRes.getNetworkCapabilities(cmRes.activeNetwork)
            if (capsRes?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) {
                if (webView.settings.cacheMode != WebSettings.LOAD_DEFAULT) {
                    webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
                }
            }
        } catch (_: Exception) {}
        CallMonitorService.onAppForegrounded(applicationContext)
        // v1.9.61: Clean old Eco Sync channel & stop any leftover background service (Zero Active apps warning!)
        try { CallMonitorService.ensureChannels(applicationContext) } catch (_: Exception) {}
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
        try { webView.evaluateJavascript("window.__nxOnAppBackground && window.__nxOnAppBackground();", null) } catch (_: Exception) {}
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
        try { WebView.setWebContentsDebuggingEnabled(false) } catch (_: Exception) {}
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        @Suppress("DEPRECATION")
        run {
            s.allowFileAccessFromFileURLs = false
            s.allowUniversalAccessFromFileURLs = false
        }
        s.mediaPlaybackRequiresUserGesture = false
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(true)
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.loadsImagesAutomatically = true
        // v1.9.72 NATIVE SPEED BOOST: Hardware GPU Compositing + High Renderer Priority (0ms instant resume after switching apps!)
        try { webView.setLayerType(View.LAYER_TYPE_HARDWARE, null) } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (_: Exception) {}
        }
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
                            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                            .build()
                        customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
                        customTabs.launchUrl(this@MainActivity, uri)
                        return true
                    } catch (_: Exception) {}
                }
                val inAppHosts = listOf(
                    "nexus-community01.vercel.app",
                    "nexus-community01.pages.dev",
                    "challengers-live.github.io",
                    "supabase.co",
                    "firebaseapp.com",
                    "googleapis.com",
                    "cloudinary.com",
                    "youtube.com",
                    "youtu.be",
                    "youtube-nocookie.com",
                    "workers.dev"
                )
                if (isApkDownloadUrl(uri.toString())) {
                    triggerExternalApkDownload(uri.toString())
                    return true
                }
                if (uri.scheme == "https" && inAppHosts.any { host == it || host.endsWith(".$it") }) {
                    return false
                }
                // v1.9.68 ZERO-HIJACK GUARD: NEVER open Chrome/YouTube/other apps on automatic background redirects!
                val userTappedMain = request?.isForMainFrame == true && request.hasGesture()
                if (userTappedMain && (uri.scheme == "tel" || uri.scheme == "mailto" || uri.scheme == "whatsapp" || uri.scheme == "https" || uri.scheme == "http")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        return true
                    } catch (_: Exception) {
                    }
                }
                if (!userTappedMain) return true
                return false
            }

            private var hasLoadedAppOnce = false
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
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
            override fun getDefaultVideoPoster(): android.graphics.Bitmap {
                return try {
                    android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888).apply {
                        eraseColor(Color.parseColor("#020617"))
                    }
                } catch (_: Exception) {
                    super.getDefaultVideoPoster() ?: android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
                }
            }
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val tempWv = WebView(this@MainActivity)
                var tempDestroyed = false
                val destroyTemp = {
                    if (!tempDestroyed) {
                        tempDestroyed = true
                        try { tempWv.stopLoading(); tempWv.destroy() } catch (_: Exception) {}
                    }
                }
                tempWv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                        val u = req?.url ?: return true
                        val uStr = u.toString()
                        val h = (u.host ?: "").lowercase()
                        try {
                            when {
                                isApkDownloadUrl(uStr) -> triggerExternalApkDownload(uStr)
                                u.scheme == "https" && (h == "accounts.google.com" || uStr.contains("/auth/v1/authorize")) -> {
                                    val cp = CustomTabColorSchemeParams.Builder().setToolbarColor(Color.parseColor("#10B981")).build()
                                    val cti = CustomTabsIntent.Builder().setDefaultColorSchemeParams(cp).setShowTitle(true).setShareState(CustomTabsIntent.SHARE_STATE_OFF).build()
                                    cti.intent.addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
                                    cti.launchUrl(this@MainActivity, u)
                                }
                                uStr.startsWith(HOME_URL) -> webView.loadUrl(uStr)
                                u.scheme == "https" || u.scheme == "http" || u.scheme == "tel" || u.scheme == "mailto" || u.scheme == "whatsapp" -> {
                                    startActivity(Intent(Intent.ACTION_VIEW, u))
                                }
                            }
                        } catch (_: Exception) {}
                        destroyTemp()
                        return true
                    }
                }
                webView.postDelayed({ destroyTemp() }, 12000L)
                transport.webView = tempWv
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                runOnUiThread {
                    try {
                        if (customView != null) {
                            onHideCustomView()
                        }
                        customView = view
                        customViewCallback = callback
                        fullscreenContainer.removeAllViews()
                        fullscreenContainer.addView(
                            view,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                        fullscreenContainer.visibility = View.VISIBLE
                        webView.visibility = View.GONE
                        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        ctrl.hide(WindowInsetsCompat.Type.systemBars())
                    } catch (_: Exception) {}
                }
            }

            override fun onHideCustomView() {
                runOnUiThread { exitFullscreenVideo() }
            }

            override fun onShowFileChooser(
                wv: WebView?,
                filePathCb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = filePathCb

                val rawAccept = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
                val validMimes = rawAccept.filter { it.contains("/") && !it.startsWith(".") }
                val isMulti = params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val wantsDoc = rawAccept.any { it.contains("pdf", true) || it.contains("zip", true) || it.contains("doc", true) || it.contains("text", true) || it.contains("audio", true) || it.startsWith(".") }
                val wantsImage = validMimes.any { it.startsWith("image/", true) }
                val wantsVideo = validMimes.any { it.startsWith("video/", true) }
                val isPureVisualMedia = !wantsDoc && (wantsImage || wantsVideo)

                // v1.9.46 WHATSAPP-STYLE NATIVE RECENTS GALLERY GRID (Android Photo Picker — Zero ugly File Manager!)
                if (isPureVisualMedia) {
                    try {
                        val photoPickerIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                                if (wantsImage && !wantsVideo) type = "image/*"
                                else if (wantsVideo && !wantsImage) type = "video/*"
                                if (isMulti) {
                                    putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10)
                                }
                            }
                        } else {
                            Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                                type = if (wantsImage && !wantsVideo) "image/*" else if (wantsVideo && !wantsImage) "video/*" else "image/*"
                                if (wantsImage && wantsVideo) {
                                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                                }
                                if (isMulti) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            }
                        }
                        fileChooserLauncher.launch(photoPickerIntent)
                        return true
                    } catch (_: Exception) {
                        // Clean fallback below if OEM lacks Photo Picker
                    }
                }

                val mime = if (validMimes.size == 1 && rawAccept.size == 1) validMimes[0] else "*/*"
                val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mime
                    if (validMimes.size > 1 && validMimes.size == rawAccept.size) {
                        putExtra(Intent.EXTRA_MIME_TYPES, validMimes.toTypedArray())
                    }
                    if (isMulti) {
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
            if (url.startsWith("blob:", ignoreCase = true)) {
                val guessed = try {
                    URLUtil.guessFileName(url, contentDisposition, mimetype)
                } catch (_: Exception) {
                    "Nexus_File_${System.currentTimeMillis()}"
                }
                val safeBlobUrl = org.json.JSONObject.quote(url)
                val safeName = org.json.JSONObject.quote(guessed)
                webView.evaluateJavascript(
                    "(function(){fetch($safeBlobUrl).then(function(r){return r.blob();}).then(function(b){var fr=new FileReader();fr.onload=function(){if(window.NexusAndroid&&window.NexusAndroid.saveDataUrl){window.NexusAndroid.saveDataUrl(String(fr.result||''),$safeName);}};fr.readAsDataURL(b);}).catch(function(){});})();",
                    null
                )
                return@setDownloadListener
            }
            if (url.startsWith("data:", ignoreCase = true)) {
                val guessed = try {
                    URLUtil.guessFileName("https://nexus.local/file", contentDisposition, mimetype)
                } catch (_: Exception) {
                    "Nexus_Official_${System.currentTimeMillis()}"
                }
                saveDataUrlToDownloads(url, guessed)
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

    private fun exitFullscreenVideo() {
        try {
            val cv = customView
            customView = null
            if (cv != null && ::fullscreenContainer.isInitialized) {
                fullscreenContainer.removeView(cv)
                fullscreenContainer.visibility = View.GONE
            }
            if (::webView.isInitialized) {
                webView.visibility = View.VISIBLE
            }
            val cb = customViewCallback
            customViewCallback = null
            cb?.onCustomViewHidden()
            val ctrl = WindowCompat.getInsetsController(window, window.decorView)
            ctrl.show(WindowInsetsCompat.Type.systemBars())
            val savedTheme = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getString("app_theme_mode", "light") ?: "light"
            applyNativeSystemBars(savedTheme)
        } catch (_: Exception) {}
    }

    private fun setupHardwareBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    exitFullscreenVideo()
                    return
                }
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
                val mime = meta.substringBefore(";").ifBlank { "application/octet-stream" }.lowercase()
                val rawBody = dataUrl.substring(commaIdx + 1)
                val bytes = if (meta.contains(";base64", ignoreCase = true)) {
                    Base64.decode(rawBody, Base64.DEFAULT)
                } else {
                    java.net.URLDecoder.decode(rawBody, "UTF-8").toByteArray(Charsets.UTF_8)
                }
                val safeBase = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "Nexus_File_${System.currentTimeMillis()}" }
                val extFromMime = when {
                    mime.contains("png") -> ".png"
                    mime.contains("webp") -> ".webp"
                    mime.contains("jpeg") || mime.contains("jpg") -> ".jpg"
                    mime.contains("mp4") -> ".mp4"
                    mime.contains("webm") -> ".webm"
                    mime.contains("mpeg") || mime.contains("mp3") -> ".mp3"
                    mime.contains("pdf") -> ".pdf"
                    mime.contains("json") -> ".json"
                    else -> ""
                }
                val finalName = if (safeBase.contains('.') && !safeBase.endsWith(".bin", ignoreCase = true)) {
                    safeBase
                } else {
                    safeBase.removeSuffix(".bin") + (extFromMime.ifBlank { ".jpg" })
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, finalName)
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
                    FileOutputStream(File(dir, finalName)).use { it.write(bytes) }
                }
                runOnUiThread {
                    Toast.makeText(this, "Saved to Downloads: $finalName", Toast.LENGTH_SHORT).show()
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
        fun getAppVersion(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.9.89" } catch (_: Exception) { "1.9.89" }

        @JavascriptInterface
        fun areNotificationsEnabled(): Boolean {
            return try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val permOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                permOk && nm.areNotificationsEnabled()
            } catch (_: Exception) { true }
        }

        @JavascriptInterface
        fun requestNotificationPermission() {
            runOnUiThread {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        runtimePermsLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                    } else {
                        openAppNotificationSettings()
                    }
                } catch (_: Exception) { openAppNotificationSettings() }
            }
        }

        @JavascriptInterface
        fun setMediaActive(active: Boolean) {
            isMediaActive = active
            // v1.9.45 YOUTUBE/WHATSAPP KEEP-SCREEN-ON: Never dim or lock screen during Watch Party or Video Calls!
            runOnUiThread {
                try {
                    if (active) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } catch (_: Exception) {}
            }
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
        fun isFcmReady(): Boolean {
            val tok = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getString(NexusFcmService.KEY_FCM_TOKEN, "") ?: ""
            return tok.length >= 20
        }

        @JavascriptInterface
        fun syncFcmNow(username: String) {
            NexusFcmService.syncTokenNow(applicationContext, username)
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            val clean = url.trim()
            if (clean.startsWith("https://") || clean.startsWith("http://")) {
                runOnUiThread {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(clean))) } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun showNotification(title: String, body: String) {
            showNotificationWithUrl(title, body, "/")
        }

        @JavascriptInterface
        fun showNotificationWithUrl(title: String, body: String, targetPath: String) {
            try {
                val decoyOn = getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE).getBoolean("decoy_mode_active", false)
                if (decoyOn) return
                // v1.9.87 ZERO DUPLICATE: When app is open in foreground, in-app floating banner handles alerts cleanly!
                if (isForeground) return
                if (CallMonitorService.shouldSuppressDuplicateNotif(applicationContext, "web", title, body)) return
                CallMonitorService.ensureChannels(applicationContext)
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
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
                    .setSmallIcon(R.drawable.ic_stat_nexus)
                    .setLargeIcon(CallMonitorService.getNexusLargeIcon(applicationContext))
                    .setColor(Color.parseColor("#10B981"))
                    .setContentTitle(title.ifBlank { "Nexus Community" })
                    .setContentText(body.ifBlank { "New update on Nexus" })
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body.ifBlank { "New update on Nexus" }))
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread { try { runtimePermsLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) } catch (_: Exception) {} }
                    return
                }
                val uniqId = CallMonitorService.NOTIF_DM_ID + (((title + targetPath.substringBefore("?")).hashCode() and 0x1FF))
                nm.notify(uniqId, notif)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun stopIncomingCall() {
            runOnUiThread { applyCallAudioMode(false, false) }
            CallMonitorService.cancelIncomingNotification(applicationContext)
            IncomingCallActivity.currentInstance?.let { act ->
                act.runOnUiThread { act.finish() }
            }
        }
        @JavascriptInterface
        fun setCallAudioMode(active: Boolean, speakerOn: Boolean) {
            runOnUiThread {
                applyCallAudioMode(active, speakerOn)
            }
        }


        @JavascriptInterface
        fun saveDataUrl(dataUrl: String, fileName: String) {
            saveDataUrlToDownloads(dataUrl, fileName.ifBlank { "Nexus_Official_${System.currentTimeMillis()}.jpg" })
        }

        @JavascriptInterface
        fun setSystemBarsTheme(themeMode: String) {
            val clean = themeMode.lowercase().trim().let { if (it == "dark" || it == "ocean") it else "light" }
            try {
                getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString("app_theme_mode", clean).apply()
            } catch (_: Exception) {}
            runOnUiThread { applyNativeSystemBars(clean) }
        }

        @JavascriptInterface
        fun setDecoyMode(active: Boolean) {
            try {
                getSharedPreferences(CallMonitorService.PREFS_NAME, MODE_PRIVATE)
                    .edit().putBoolean("decoy_mode_active", active).apply()
                if (active) {
                    CallMonitorService.cancelIncomingNotification(applicationContext)
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancelAll()
                    IncomingCallActivity.currentInstance?.let { act ->
                        act.runOnUiThread { act.finish() }
                    }
                }
            } catch (_: Exception) {}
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
            webView.visibility = View.INVISIBLE
            val executor = ContextCompat.getMainExecutor(this)
            val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    runOnUiThread {
                        if (::webView.isInitialized) webView.visibility = View.VISIBLE
                    }
                }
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
        } catch (_: Exception) {
            if (::webView.isInitialized) webView.visibility = View.VISIBLE
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            try {
                if (::webView.isInitialized) {
                    webView.post {
                        try { webView.evaluateJavascript("window.__nxOnLowMemory && window.__nxOnLowMemory();", null) } catch (_: Exception) {}
                        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                            try { webView.freeMemory() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    override fun onStop() {
        isForeground = false
        CallMonitorService.onAppBackgrounded(applicationContext)
        super.onStop()
    }

    @Suppress("DEPRECATION")
    private fun applyCallAudioMode(active: Boolean, speakerOn: Boolean) {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (active) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setWillPauseWhenDucked(false)
                        .build()
                    callAudioFocusReq = req
                    am.requestAudioFocus(req)
                } else {
                    am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                }
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val targetType = if (speakerOn) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    val dev = am.availableCommunicationDevices.firstOrNull { it.type == targetType }
                    if (dev != null) am.setCommunicationDevice(dev)
                    else am.isSpeakerphoneOn = speakerOn
                } else {
                    am.isSpeakerphoneOn = speakerOn
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try { am.clearCommunicationDevice() } catch (_: Exception) {}
                }
                am.isSpeakerphoneOn = false
                am.mode = AudioManager.MODE_NORMAL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    callAudioFocusReq?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Exception) {} }
                    callAudioFocusReq = null
                } else {
                    try { am.abandonAudioFocus(null) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isForeground = false
        if (activeRef?.get() === this) activeRef = null
        try { applyCallAudioMode(false, false) } catch (_: Exception) {}
        try { CallMonitorService.onAppBackgrounded(applicationContext) } catch (_: Exception) {}
        try {
            if (customView != null) exitFullscreenVideo()
            if (::webView.isInitialized) {
                webView.removeCallbacks(bgTimerPauseRunnable)
                webView.destroy()
            }
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
