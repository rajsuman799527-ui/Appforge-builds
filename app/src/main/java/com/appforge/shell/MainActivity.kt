package com.appforge.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import java.net.HttpURLConnection
import java.net.URL
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.webkit.WebViewAssetLoader
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import android.os.Message
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    companion object { var pendingUrl: String? = null }

    private lateinit var cfg: JSONObject
    private lateinit var web: WebView
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var progress: ProgressBar
    private var startUrl = ""
    private var lastUrl = ""
    private var showingError = false
    private var lastBack = 0L
    private var injectStart = ""
    private var injectEnd = ""
    private var bundleFiles: JSONObject? = null
    private var bundleMeta: JSONObject? = null
    private var ownOn = false
    private var splash: View? = null
    private var splashMinUntil = 0L
    private var splashFade = true
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var geoCallback: GeolocationPermissions.Callback? = null
    private var geoOrigin: String? = null
    private var pendingPermission: PermissionRequest? = null
    private var customView: View? = null
    private var authFlow = false
    private var popup: WebView? = null
    private var popupFrame: View? = null
    private lateinit var rootView: FrameLayout
    private var offlineCache: OfflineCache? = null
    private lateinit var banner: TextView
    private var stale = false
    private var precacheStarted = false
    private var pre: WebView? = null
    // True only while the top-level page belongs to the app's own site; AppBridge calls are refused otherwise.
    @Volatile private var bridgeTrusted = false

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        var uris: Array<Uri>? = null
        if (res.resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            uris = if (clip != null) Array(clip.itemCount) { clip.getItemAt(it).uri } else data.data?.let { arrayOf(it) }
        }
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val cb = geoCallback
        if (cb != null) {
            cb.invoke(geoOrigin, result[Manifest.permission.ACCESS_FINE_LOCATION] == true || has(Manifest.permission.ACCESS_FINE_LOCATION), false)
            geoCallback = null
        }
        val req = pendingPermission
        if (req != null) {
            val granted = req.resources.filter { r ->
                (r == PermissionRequest.RESOURCE_VIDEO_CAPTURE && has(Manifest.permission.CAMERA)) ||
                    (r == PermissionRequest.RESOURCE_AUDIO_CAPTURE && has(Manifest.permission.RECORD_AUDIO))
            }
            if (granted.isEmpty()) req.deny() else req.grant(granted.toTypedArray())
            pendingPermission = null
        }
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun asset(path: String): String = try { assets.open(path).bufferedReader().use { it.readText() } } catch (e: Exception) { "" }
    private fun color(v: String?, fallback: Int): Int = try { if (v.isNullOrBlank()) fallback else Color.parseColor(v) } catch (e: Exception) { fallback }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun sec(name: String): JSONObject = cfg.optJSONObject(name) ?: JSONObject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = try { JSONObject(asset("appforge/config.json")) } catch (e: Exception) { JSONObject() }
        injectStart = asset("appforge/inject_start.js")
        injectEnd = asset("appforge/inject_end.js")
        try { NativeScheduler.applyConfig(this, cfg) } catch (e: Throwable) { android.util.Log.e("AppForge", "Background task not started", e) }
        loadBundle()
        startUrl = cfg.optString("url", "https://example.com")
        val branding = sec("branding")
        val nav = sec("navigation")
        val feat = sec("features")
        applyWindow(branding, feat)

        val root = FrameLayout(this)
        rootView = root
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        val toolbarCfg = nav.optJSONObject("toolbar") ?: JSONObject()
        if (toolbarCfg.optBoolean("show", false)) column.addView(buildToolbar(toolbarCfg, nav), LinearLayout.LayoutParams(-1, dp(56)))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.visibility = View.GONE
        progress.progressTintList = ColorStateList.valueOf(color(nav.optString("progressColor"), Color.BLUE))
        if (nav.optBoolean("progressBar", true)) column.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
        banner = TextView(this)
        banner.visibility = View.GONE
        banner.gravity = Gravity.CENTER
        banner.textSize = 13f
        banner.setTextColor(Color.WHITE)
        banner.setPadding(dp(12), dp(7), dp(12), dp(7))
        column.addView(banner, LinearLayout.LayoutParams(-1, -2))
        swipe = SwipeRefreshLayout(this)
        web = WebView(this)
        swipe.addView(web, ViewGroup.LayoutParams(-1, -1))
        swipe.isEnabled = nav.optBoolean("pullToRefresh", true)
        swipe.setOnRefreshListener { web.reload() }
        column.addView(swipe, LinearLayout.LayoutParams(-1, 0, 1f))
        val tabs = nav.optJSONArray("tabs") ?: JSONArray()
        if (tabs.length() > 0) column.addView(buildTabs(tabs, nav), LinearLayout.LayoutParams(-1, dp(58)))
        val fab = nav.optJSONObject("fab")
        if (fab != null && fab.optBoolean("show") && fab.optString("url").isNotBlank()) {
            val lp = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END)
            lp.setMargins(0, 0, dp(20), dp(if (tabs.length() > 0) 80 else 24))
            root.addView(buildFab(fab, branding), lp)
        }
        setContentView(root)
        setupWeb(feat)
        showSplash(root, branding)
        setupBack(nav)
        watchNetwork()
        maybeRate(feat)
        if (Build.VERSION.SDK_INT >= 33 && sec("push").optBoolean("enabled")) {
            ActivityCompat.requestPermissions(this, arrayOf("android.permission.POST_NOTIFICATIONS"), 7)
        }
        val deep = intent?.data?.let { callbackUrl(it) } ?: pushTarget(intent)
        web.loadUrl(deep ?: startUrl, headers())
    }

    // Notification taps: Beams/FCM put "target_url" from the data payload into the launch intent.
    private fun pushTarget(i: Intent?): String? {
        val u = i?.getStringExtra("target_url") ?: return null
        i.removeExtra("target_url")
        return if (u.startsWith("https://") || u.startsWith("http://")) u else null
    }

    override fun onResume() {
        super.onResume()
        val p = pendingUrl
        if (p != null) { pendingUrl = null; web.loadUrl(p, headers()) }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val u = intent.data?.let { callbackUrl(it) } ?: pushTarget(intent) ?: return
        closePopup()
        web.loadUrl(u, headers())
    }

    // Turns an incoming link into a page to load: https deep links load as-is; the
    // <packageName>://path?query callback (used when OAuth ran in a secure browser tab)
    // maps back onto the website so the provider's code/state reach the site's callback.
    private fun callbackUrl(uri: Uri): String? {
        val s = uri.scheme ?: return null
        if (s == "http" || s == "https") return uri.toString()
        if (!s.equals(packageName, true)) return null
        val base = Uri.parse(startUrl)
        val path = ((uri.host ?: "") + (uri.path ?: "")).let { if (it.isBlank() || it == "callback") "" else it }
        val b = base.buildUpon().path(if (path.isBlank()) base.path else "/" + path.trimStart('/'))
        b.encodedQuery(uri.encodedQuery).encodedFragment(uri.encodedFragment)
        return b.build().toString()
    }

    private fun applyWindow(b: JSONObject, f: JSONObject) {
        window.statusBarColor = color(b.optString("statusBarColor"), Color.BLACK)
        window.navigationBarColor = color(b.optString("navBarColor"), Color.BLACK)
        val ctl = WindowInsetsControllerCompat(window, window.decorView)
        ctl.isAppearanceLightStatusBars = b.optString("statusBarStyle") == "dark"
        if (f.optBoolean("fullscreen")) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            ctl.hide(WindowInsetsCompat.Type.systemBars())
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (f.optBoolean("keepAwake")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (f.optBoolean("secure")) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        requestedOrientation = when (f.optString("orientation")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun buildToolbar(t: JSONObject, nav: JSONObject): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(16), 0, dp(8), 0)
        bar.setBackgroundColor(color(t.optString("color"), Color.DKGRAY))
        val fg = color(t.optString("textColor"), Color.WHITE)
        val title = TextView(this)
        title.text = t.optString("title").ifBlank { getString(R.string.app_name) }
        title.setTextColor(fg)
        title.textSize = 18f
        title.maxLines = 1
        bar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val items = nav.optJSONArray("drawer") ?: JSONArray()
        if (items.length() > 0) {
            val btn = TextView(this)
            btn.text = "\u2630"
            btn.textSize = 22f
            btn.setTextColor(fg)
            btn.setPadding(dp(12), dp(8), dp(12), dp(8))
            btn.setOnClickListener { v ->
                val menu = PopupMenu(this, v)
                for (i in 0 until items.length()) menu.menu.add(0, i, i, items.getJSONObject(i).optString("label"))
                menu.setOnMenuItemClickListener { mi -> handleMenu(items.getJSONObject(mi.itemId)); true }
                menu.show()
            }
            bar.addView(btn)
        }
        return bar
    }

    private fun handleMenu(item: JSONObject) {
        val url = item.optString("url")
        when (item.optString("type", "link")) {
            "external" -> openExternal(url)
            "share" -> share(sec("extras").optString("shareText"), if (url.isBlank()) startUrl else url)
            "rate" -> openExternal("market://details?id=" + packageName)
            "clearcache" -> clearOfflineData()
            else -> web.loadUrl(url, headers())
        }
    }

    private fun buildTabs(tabs: JSONArray, nav: JSONObject): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(color(nav.optString("tabBg"), Color.WHITE))
        val active = color(nav.optString("tabActive"), Color.BLUE)
        val inactive = color(nav.optString("tabInactive"), Color.GRAY)
        val views = mutableListOf<TextView>()
        for (i in 0 until minOf(tabs.length(), 5)) {
            val t = tabs.getJSONObject(i)
            val tv = TextView(this)
            tv.text = t.optString("label")
            tv.gravity = Gravity.CENTER
            tv.textSize = 13f
            tv.setTextColor(if (i == 0) active else inactive)
            tv.setOnClickListener {
                views.forEach { it.setTextColor(inactive) }
                tv.setTextColor(active)
                web.loadUrl(t.optString("url"), headers())
            }
            views.add(tv)
            bar.addView(tv, LinearLayout.LayoutParams(0, -1, 1f))
        }
        return bar
    }

    private fun buildFab(f: JSONObject, b: JSONObject): View {
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(color(f.optString("color"), color(b.optString("themeColor"), Color.BLUE)))
        val tv = TextView(this)
        tv.text = f.optString("label", "+").take(2)
        tv.gravity = Gravity.CENTER
        tv.textSize = 20f
        tv.setTextColor(Color.WHITE)
        tv.background = bg
        tv.elevation = dp(6).toFloat()
        tv.setOnClickListener {
            val u = f.optString("url")
            if (isInternal(Uri.parse(u))) web.loadUrl(u, headers()) else openExternal(u)
        }
        return tv
    }

    private fun headers(): Map<String, String> {
        val m = HashMap<String, String>()
        val arr = sec("code").optJSONArray("headers") ?: return m
        for (i in 0 until arr.length()) {
            val h = arr.getJSONObject(i)
            val k = h.optString("key")
            if (k.isNotBlank()) m[k] = h.optString("value")
        }
        return m
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb(f: JSONObject) {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        val zoomOn = f.optBoolean("zoom", false)
        s.loadWithOverviewMode = zoomOn
        s.useWideViewPort = true
        s.setSupportZoom(zoomOn)
        s.builtInZoomControls = zoomOn
        s.textZoom = 100
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = !f.optBoolean("autoplay", false)
        s.setGeolocationEnabled(f.optBoolean("location", false))
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(true)
        if (f.optBoolean("mixedContent", false)) s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.cacheMode = defaultCacheMode()
        val code = sec("code")
        val ua = code.optString("userAgent")
        val base = if (code.optString("userAgentMode") == "replace" && ua.isNotBlank()) ua else s.userAgentString + (if (ua.isNotBlank()) " " + ua else "")
        val cleanBase = if (f.optBoolean("inAppLogin", true)) base.replace("; wv)", ")").replace(Regex("Version/\\d+\\.\\d+ "), "") else base
        s.userAgentString = cleanBase + " AppForge/" + BuildConfig.VERSION_NAME
        val oc = sec("offline")
        if (oc.optString("mode") == "cache" && oc.optBoolean("smartCache", true)) {
            val oca = OfflineCache(
                this,
                oc.optInt("cacheMaxMb", 100).coerceIn(10, 2000) * 1024L * 1024L,
                oc.optString("cacheMode") == "cache-first",
                oc.optBoolean("saveNoStore", false),
                stringList(oc.optJSONArray("neverCache")),
                s.userAgentString
            ) { online() }
            oca.onStale = { runOnUiThread { setStale(true) } }
            oca.onFresh = { runOnUiThread { markFresh() } }
            offlineCache = oca
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, f.optBoolean("thirdPartyCookies", true))
        web.isVerticalScrollBarEnabled = f.optBoolean("scrollbars", true)
        web.overScrollMode = if (f.optBoolean("overscroll", true)) View.OVER_SCROLL_IF_CONTENT_SCROLLS else View.OVER_SCROLL_NEVER
        if (!f.optBoolean("textSelection", true)) {
            web.setOnLongClickListener { true }
            web.isLongClickable = false
            web.isHapticFeedbackEnabled = false
        }
        web.addJavascriptInterface(Bridge(), "AppForgeNative")
        // Phase 2 secure bridge: only bundled app files (appassets origin) can call native modules.
        if (sec("offline").optString("mode") == "html") SecureBridge.install(this, web, sec("native"))
        if (sec("native").optBoolean("bridge", false)) web.addJavascriptInterface(AppBridgeNative(this, cfg) { bridgeTrusted }, "AppBridgeNative")
        val docStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (docStart && injectStart.isNotBlank()) WebViewCompat.addDocumentStartJavaScript(web, injectStart, setOf("*"))

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (ownOn) ownLoader?.shouldInterceptRequest(request.url)?.let { return it }
                if (bundleFiles != null && request.method == "GET") return bundledResponse(request.url)
                return offlineCache?.intercept(request, false)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = route(request.url, request.isRedirect)
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                bridgeTrusted = trustedForBridge(url)
                if (!docStart && injectStart.isNotBlank()) view.evaluateJavascript(injectStart, null)
            }
            override fun onPageFinished(view: WebView, url: String) {
                bridgeTrusted = trustedForBridge(url)
                swipe.isRefreshing = false
                progress.visibility = View.GONE
                if (!f.optBoolean("zoom", false)) view.evaluateJavascript("(function(){var m=document.querySelector('meta[name=viewport]');if(!m){m=document.createElement('meta');m.name='viewport';(document.head||document.documentElement).appendChild(m);}m.content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no';document.documentElement.style.touchAction='pan-x pan-y';})();", null)
                if (!url.startsWith("file:")) { lastUrl = url; showingError = false }
                if (!url.startsWith("file:")) {
                    offlineCache?.setTitle(url, view.title ?: "")
                    if (!precacheStarted && online()) {
                        precacheStarted = true
                        Handler(Looper.getMainLooper()).postDelayed({ precache() }, 4000)
                    }
                }
                if (isInternal(Uri.parse(url))) authFlow = false
                CookieManager.getInstance().flush()
                if (!docStart && injectStart.isNotBlank()) view.evaluateJavascript(injectStart, null)
                if (injectEnd.isNotBlank() && !url.startsWith("file:")) view.evaluateJavascript(injectEnd, null)
                if (sec("branding").optJSONObject("splash")?.optBoolean("hideOnLoad", true) != false) hideSplash()
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                if (offlineCache?.forceOffline == true) Toast.makeText(this@MainActivity, "This page is not saved on your phone yet", Toast.LENGTH_SHORT).show()
                if (!online() && sec("offline").optString("mode") == "cache" && view.settings.cacheMode != WebSettings.LOAD_CACHE_ONLY) {
                    view.settings.cacheMode = WebSettings.LOAD_CACHE_ONLY
                    view.loadUrl(request.url.toString())
                    return
                }
                val type = if (!online()) "offline" else if (error.errorCode == ERROR_TIMEOUT) "timeout" else "offline"
                showError(type, request.url.toString())
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, resp: WebResourceResponse) {
                if (!request.isForMainFrame || !sec("offline").optBoolean("httpErrors", true)) return
                val c = resp.statusCode
                if (c == 404) showError("404", request.url.toString()) else if (c >= 500) showError("5xx", request.url.toString())
            }
            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                if (sec("features").optBoolean("ignoreSsl", false)) handler.proceed() else { handler.cancel(); showError("ssl", error.url) }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            // window.open / target=_blank: sign-in popups (Google, Facebook, Apple JS SDKs) run in an
            // overlay WebView that shares cookies and window.opener with the page, so postMessage-based
            // logins complete in-app. Ordinary links opened in a new tab are routed normally.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val child = WebView(this@MainActivity)
                child.settings.javaScriptEnabled = true
                child.settings.domStorageEnabled = true
                child.settings.javaScriptCanOpenWindowsAutomatically = true
                child.settings.userAgentString = web.settings.userAgentString
                CookieManager.getInstance().setAcceptThirdPartyCookies(child, true)
                var decided = false
                child.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        val u = r.url
                        if (!decided) {
                            decided = true
                            val authish = isAuthHost(u.host ?: "") || looksLikeAuth(u)
                            if (!authish) {
                                closePopup()
                                if (!route(u, false)) web.loadUrl(u.toString(), headers())
                                return true
                            }
                            if (needsSecureBrowser(u.toString())) { closePopup(); openSecure(u.toString()); return true }
                            showPopup(child)
                        }
                        val s = u.scheme ?: ""
                        if (s != "http" && s != "https") { closePopup(); return route(u, false) }
                        return false
                    }
                    override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                        if (!decided && url != "about:blank") { decided = true; showPopup(child) }
                    }
                    override fun onPageFinished(v: WebView, url: String) { CookieManager.getInstance().flush() }
                }
                child.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView) { closePopup() }
                }
                popup?.destroy()
                popup = child
                (resultMsg.obj as WebView.WebViewTransport).webView = child
                resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) { closePopup() }
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p < 100) View.VISIBLE else View.GONE
            }
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                if (!sec("features").optBoolean("fileUpload", true)) return false
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                val i = params.createIntent()
                if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                return try { fileLauncher.launch(i); true } catch (e: ActivityNotFoundException) { fileCallback = null; false }
            }
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (has(Manifest.permission.ACCESS_FINE_LOCATION)) callback.invoke(origin, true, false)
                else {
                    geoOrigin = origin
                    geoCallback = callback
                    permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            }
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val need = mutableListOf<String>()
                    if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) && !has(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA)
                    if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) && !has(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
                    if (need.isEmpty()) request.grant(request.resources) else { pendingPermission = request; permLauncher.launch(need.toTypedArray()) }
                }
            }
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView = view
                (window.decorView as FrameLayout).addView(view, FrameLayout.LayoutParams(-1, -1))
            }
            override fun onHideCustomView() {
                customView?.let { (window.decorView as FrameLayout).removeView(it) }
                customView = null
            }
        }

        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!sec("features").optBoolean("downloads", true)) openExternal(url)
            else download(url, URLUtil.guessFileName(url, contentDisposition, mimeType), mimeType, userAgent)
        }
    }

    private fun defaultCacheMode(): Int = if (sec("offline").optString("cacheMode") == "cache-first") WebSettings.LOAD_CACHE_ELSE_NETWORK else WebSettings.LOAD_DEFAULT

    // Bundled site: the whole website was crawled at build time and packed in assets/appforge/site.
    private fun loadBundle() {
        ownOn = sec("offline").optString("mode") == "html"
        if (ownOn) ownLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/", WebViewAssetLoader.PathHandler { path -> wwwResponse(path) })
            .build()
        if (sec("offline").optString("mode") != "bundled") return
        try {
            val root = JSONObject(asset("appforge/site/manifest.json"))
            bundleFiles = root.optJSONObject("files")
            bundleMeta = root
        } catch (e: Exception) { bundleFiles = null }
        checkBundleUpdate()
    }

    // When the phone is online, ask the live site if it changed since the build (ETag / Last-Modified) and offer the newer version.
    private fun checkBundleUpdate() {
        val meta = bundleMeta ?: return
        val bcfg = sec("offline").optJSONObject("bundled")
        if (bcfg != null && !bcfg.optBoolean("updateCheck", true)) return
        val start = meta.optString("start")
        val etag = meta.optString("etag")
        val lm = meta.optString("lm")
        if (start.isBlank() || (etag.isBlank() && lm.isBlank())) return
        Thread {
            try {
                Thread.sleep(4000)
                if (!online()) return@Thread
                val c = URL(start).openConnection() as HttpURLConnection
                c.requestMethod = "HEAD"
                c.connectTimeout = 6000
                c.readTimeout = 6000
                c.setRequestProperty("User-Agent", "AppForge")
                c.setRequestProperty("Accept-Encoding", "identity")
                val nowEtag = c.getHeaderField("ETag") ?: ""
                val nowLm = c.getHeaderField("Last-Modified") ?: ""
                c.disconnect()
                val changed = if (etag.isNotBlank()) (nowEtag.isNotBlank() && nowEtag.removePrefix("W/") != etag.removePrefix("W/")) else (nowLm.isNotBlank() && nowLm != lm)
                if (changed) runOnUiThread { showBundleUpdate() }
            } catch (e: Exception) { }
        }.start()
    }

    private fun showBundleUpdate() {
        if (isFinishing) return
        AlertDialog.Builder(this).setTitle("Update available")
            .setMessage("A newer version of this site is online. Load it now? The saved copy stays on your phone for offline use.")
            .setPositiveButton("Load latest") { _, _ ->
                bundleFiles = null
                web.reload()
            }
            .setNegativeButton("Later", null).show()
    }

    // App files: bundled in assets/www and served by AndroidX WebViewAssetLoader from https://appassets.androidplatform.net/
    // (a real https origin, so localStorage/IndexedDB work, root-relative paths resolve and data survives app updates).
    private var ownLoader: WebViewAssetLoader? = null

    private fun mimeFor(ext: String): String {
        return when (ext) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "text/javascript"
            "json", "map" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "txt" -> "text/plain"
            "xml" -> "application/xml"
            "wasm" -> "application/wasm"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private fun wwwOpen(rel: String): java.io.InputStream? = try { assets.open("www/" + rel) } catch (e: Exception) { null }

    private fun wwwResponse(path: String): WebResourceResponse {
        val own = sec("offline").optJSONObject("own") ?: JSONObject()
        val start = own.optString("startPage", "index.html").ifBlank { "index.html" }
        val spa = own.optBoolean("spa", true)
        var rel = path.trimStart('/')
        if (rel.isEmpty() || rel.endsWith("/")) rel += if (rel.isEmpty()) start else "index.html"
        val headers = mapOf("Cache-Control" to "no-cache")
        if (rel.split('/').any { it == ".." }) return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", headers, java.io.ByteArrayInputStream(ByteArray(0)))
        val last = rel.substringAfterLast('/')
        val candidates = mutableListOf(rel)
        if (!last.contains('.')) { candidates.add("$rel/index.html"); candidates.add("$rel.html") }
        // SPA routing: an unknown route like /settings/profile opens the start page and the JS router takes over.
        if (spa && !last.contains('.')) candidates.add(start)
        for (c in candidates) {
            val stream = wwwOpen(c) ?: continue
            val mime = mimeFor(c.substringAfterLast('.', "").lowercase())
            val textual = mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") || mime.contains("javascript") || mime.contains("svg")
            return WebResourceResponse(mime, if (textual) "utf-8" else null, 200, "OK", headers, stream)
        }
        return WebResourceResponse("text/html", "utf-8", 404, "Not Found", headers,
            java.io.ByteArrayInputStream(("<h3 style=\"font-family:sans-serif\">File not found in the app: /" + rel + "</h3>").toByteArray()))
    }

    private fun bundledResponse(uri: Uri): WebResourceResponse? {
        val files = bundleFiles ?: return null
        val k = uri.toString().substringBefore("#").substringAfter("://")
        var entry = files.optJSONObject(k)
        if (entry == null && k.contains("?")) entry = files.optJSONObject(k.substringBefore("?"))
        if (entry == null) return null
        return try {
            val mime = entry.optString("m", "application/octet-stream")
            val textual = mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("xml")
            val charset = entry.optString("c", "")
            val enc: String? = if (textual) (if (charset.isBlank()) "utf-8" else charset) else null
            val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache")
            WebResourceResponse(mime, enc, 200, "OK", headers, assets.open("appforge/site/" + entry.getString("f")))
        } catch (e: Exception) { null }
    }

    private fun download(url: String, name: String, mime: String?, ua: String?) {
        try {
            val req = DownloadManager.Request(Uri.parse(url))
            if (mime != null) req.setMimeType(mime)
            req.addRequestHeader("User-Agent", ua ?: web.settings.userAgentString)
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            Toast.makeText(this, "Downloading " + name, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            openExternal(url)
        }
    }

    private fun showError(type: String, failed: String) {
        if (failed.isNotBlank() && !failed.startsWith("file:")) lastUrl = failed
        showingError = true
        stale = false
        banner.visibility = View.GONE
        swipe.isRefreshing = false
        hideSplash()
        web.loadUrl("file:///android_asset/appforge/offline.html?type=" + type)
    }

    private fun retry() {
        showingError = false
        offlineCache?.forceOffline = false
        web.settings.cacheMode = defaultCacheMode()
        web.loadUrl(if (lastUrl.isBlank()) startUrl else lastUrl, headers())
    }

    private fun glob(pattern: String, value: String): Boolean {
        if (pattern.isBlank()) return false
        val rx = Regex("^" + pattern.split("*").joinToString(".*") { Regex.escape(it) } + "$", RegexOption.IGNORE_CASE)
        return rx.matches(value)
    }

    private fun trustedForBridge(url: String?): Boolean {
        if (url == null) return false
        val u = Uri.parse(url)
        return u.scheme == "https" && isInternal(u)
    }

    private fun isInternal(uri: Uri): Boolean {
        val host = uri.host ?: return false
        val startHost = (Uri.parse(startUrl).host ?: "").removePrefix("www.")
        if (host.equals(startHost, true) || host.endsWith("." + startHost, true)) return true
        val arr = sec("navigation").optJSONArray("internalDomains") ?: return false
        for (i in 0 until arr.length()) if (glob(arr.optString(i).trim(), host)) return true
        return false
    }

    private val authHosts = listOf(
        "accounts.google.com", "accounts.youtube.com", "*.facebook.com", "facebook.com", "appleid.apple.com",
        "login.microsoftonline.com", "login.live.com", "github.com", "*.github.com", "twitter.com", "x.com", "api.twitter.com",
        "*.linkedin.com", "*.firebaseapp.com", "*.auth0.com", "*.clerk.accounts.dev", "accounts.*", "*.clerk.com",
        "*.supabase.co", "*.okta.com", "*.amazoncognito.com", "*.zite.so", "*.zite.com", "*.fillout.com",
        "auth.*", "login.*", "sso.*", "*.onelogin.com", "discord.com", "*.wordpress.com", "*.shopify.com"
    )

    private fun isAuthHost(host: String): Boolean = authHosts.any { glob(it, host) }

    private fun looksLikeAuth(uri: Uri): Boolean {
        val p = ((uri.path ?: "") + "?" + (uri.query ?: "")).lowercase()
        return listOf("login", "log-in", "signin", "sign-in", "signup", "sign-up", "register", "oauth", "openid", "authorize",
            "/auth", "sso", "saml", "forgot", "reset-password", "password/reset", "verify", "account", "logout", "callback").any { p.contains(it) }
    }

    private fun needsSecureBrowser(url: String): Boolean {
        val arr = sec("navigation").optJSONArray("secureBrowserPatterns") ?: return false
        for (i in 0 until arr.length()) if (glob(arr.optString(i).trim(), url)) return true
        return false
    }

    // Secure browser tab (Chrome Custom Tab) for providers that refuse embedded WebViews. The provider
    // redirects back to https://<site> (App Link) or <packageName>://..., which reopens this same activity.
    private fun openSecure(url: String) {
        try {
            val tab = CustomTabsIntent.Builder().setShowTitle(true).setUrlBarHidingEnabled(false).build()
            tab.launchUrl(this, Uri.parse(url))
        } catch (e: Exception) { openExternal(url) }
    }

    private fun showPopup(child: WebView) {
        if (popupFrame != null) return
        val frame = FrameLayout(this)
        frame.setBackgroundColor(Color.WHITE)
        frame.addView(child, FrameLayout.LayoutParams(-1, -1))
        val close = TextView(this)
        close.text = "\u2715"
        close.textSize = 20f
        close.setTextColor(Color.DKGRAY)
        close.gravity = Gravity.CENTER
        val bg = GradientDrawable(); bg.shape = GradientDrawable.OVAL; bg.setColor(Color.argb(230, 245, 245, 245))
        close.background = bg
        close.elevation = dp(4).toFloat()
        close.setOnClickListener { closePopup() }
        frame.addView(close, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(10), dp(10), 0) })
        rootView.addView(frame, FrameLayout.LayoutParams(-1, -1))
        popupFrame = frame
    }

    private fun closePopup() {
        popupFrame?.let { rootView.removeView(it) }
        popupFrame = null
        popup?.let { it.stopLoading(); it.destroy() }
        popup = null
        CookieManager.getInstance().flush()
    }

    private fun route(uri: Uri, isRedirect: Boolean = false): Boolean {
        val url = uri.toString()
        val scheme = uri.scheme ?: ""
        if (scheme == "file") return false
        if (scheme == "intent") {
            try {
                val i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                try { startActivity(i) } catch (e: ActivityNotFoundException) {
                    val fb = i.getStringExtra("browser_fallback_url")
                    if (fb != null) web.loadUrl(fb)
                }
            } catch (e: Exception) {
            }
            return true
        }
        if (scheme.equals(packageName, true)) { callbackUrl(uri)?.let { web.loadUrl(it, headers()) }; closePopup(); return true }
        if (scheme != "http" && scheme != "https") { openExternal(url); return true }
        val inApp = sec("features").optBoolean("inAppLogin", true)
        if (inApp && needsSecureBrowser(url)) { openSecure(url); return true }
        val ext = sec("navigation").optJSONArray("externalPatterns")
        if (ext != null) for (i in 0 until ext.length()) if (glob(ext.optString(i).trim(), url)) { openExternal(url); return true }
        if (url.contains("play.google.com/store") || uri.host == "wa.me" || uri.host == "api.whatsapp.com") { openExternal(url); return true }
        if (isInternal(uri)) return false
        if (inApp && isAuthHost(uri.host ?: "")) { authFlow = true; return false }
        // Mid sign-in, server redirects (and pages of the provider/SSO chain) stay in the WebView so the
        // session cookies set along the way land in the app instead of a separate browser.
        if (inApp && (authFlow || isRedirect) && (authFlow || looksLikeAuth(uri))) return false
        openExternal(url)
        return true
    }

    private fun openExternal(url: String) {
        val u = Uri.parse(url)
        if ((u.scheme == "http" || u.scheme == "https") && !online()) {
            AlertDialog.Builder(this).setTitle("You're offline")
                .setMessage("This link opens in your browser and needs an internet connection.")
                .setPositiveButton("Open anyway") { _, _ -> launchExternal(url) }
                .setNegativeButton("Cancel", null).show()
            return
        }
        launchExternal(url)
    }

    private fun launchExternal(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) {
            Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun share(text: String, url: String) {
        val i = Intent(Intent.ACTION_SEND)
        i.type = "text/plain"
        i.putExtra(Intent.EXTRA_TEXT, (text + " " + url).trim())
        startActivity(Intent.createChooser(i, "Share"))
    }

    private fun showSplash(root: FrameLayout, b: JSONObject) {
        val s = b.optJSONObject("splash") ?: return
        val dur = s.optDouble("duration", 1.5)
        val hideOnLoad = s.optBoolean("hideOnLoad", true)
        if (dur <= 0 && !hideOnLoad) return
        val box = FrameLayout(this)
        box.setBackgroundColor(color(s.optString("bg"), Color.WHITE))
        box.isClickable = true
        splashFade = s.optBoolean("fadeOut", true)
        val lottieSplash = s.optString("type") == "lottie" && asset("appforge/splash.html").isNotEmpty()
        if (lottieSplash) {
            val wv = WebView(this)
            wv.settings.javaScriptEnabled = true
            wv.setBackgroundColor(color(s.optString("bg"), Color.WHITE))
            wv.isVerticalScrollBarEnabled = false
            wv.loadUrl("file:///android_asset/appforge/splash.html")
            box.addView(wv, FrameLayout.LayoutParams(-1, -1))
        } else try {
            val bmp = assets.open("appforge/splash.png").use { BitmapFactory.decodeStream(it) }
            val img = ImageView(this)
            img.setImageBitmap(bmp)
            box.addView(img, FrameLayout.LayoutParams(dp(140), dp(140), Gravity.CENTER))
            when (s.optString("animation")) {
                "zoom" -> { img.scaleX = 0.6f; img.scaleY = 0.6f; img.animate().scaleX(1f).scaleY(1f).setDuration(600).start() }
                "fade" -> { img.alpha = 0f; img.animate().alpha(1f).setDuration(600).start() }
                else -> {}
            }
        } catch (e: Exception) {
        }
        if (cfg.optBoolean("showBranding", false)) {
            val tag = TextView(this)
            tag.text = "Made with AppForge"
            tag.textSize = 12f
            tag.setTextColor(Color.GRAY)
            tag.gravity = Gravity.CENTER
            box.addView(tag, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(0, 0, 0, dp(28)) })
        }
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        splash = box
        val min = (dur * 1000).toLong()
        splashMinUntil = System.currentTimeMillis() + min
        Handler(Looper.getMainLooper()).postDelayed({ removeSplash() }, if (hideOnLoad) maxOf(min, 8000L) else min)
    }

    private fun hideSplash() {
        val wait = splashMinUntil - System.currentTimeMillis()
        if (wait > 0) Handler(Looper.getMainLooper()).postDelayed({ removeSplash() }, wait) else removeSplash()
    }

    private fun removeSplash() {
        val v = splash ?: return
        splash = null
        if (!splashFade) { (v.parent as? ViewGroup)?.removeView(v); return }
        v.animate().alpha(0f).setDuration(350).withEndAction { (v.parent as? ViewGroup)?.removeView(v) }.start()
    }

    private fun setupBack(nav: JSONObject) {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val cv = customView
                if (cv != null) { (window.decorView as FrameLayout).removeView(cv); customView = null; return }
                val pw = popup
                if (pw != null && popupFrame != null) { if (pw.canGoBack()) pw.goBack() else closePopup(); return }
                if (web.canGoBack() && !showingError) { web.goBack(); return }
                // As the home app, back on the first page must never leave the home screen.
                if (sec("offline").optString("mode") == "html" && sec("native").optJSONObject("modules")?.optBoolean("launcher") == true) return
                when (nav.optString("backBehavior", "history")) {
                    "doubleExit" -> {
                        val now = System.currentTimeMillis()
                        if (now - lastBack < 2000) finish() else {
                            lastBack = now
                            Toast.makeText(this@MainActivity, "Press back again to exit", Toast.LENGTH_SHORT).show()
                        }
                    }
                    "confirm" -> {
                        AlertDialog.Builder(this@MainActivity).setMessage("Exit the app?")
                            .setPositiveButton("Exit") { _, _ -> finish() }
                            .setNegativeButton("Cancel", null).show()
                    }
                    else -> finish()
                }
            }
        })
    }

    private fun stringList(a: JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (a != null) for (i in 0 until a.length()) { val v = a.optString(i).trim(); if (v.isNotBlank()) out.add(v) }
        return out
    }

    override fun onDestroy() {
        pre?.destroy()
        pre = null
        super.onDestroy()
    }

    // ---- Offline banner (shown above a saved page) ----
    private fun bannerOn(): Boolean = offlineCache != null && sec("offline").optBoolean("banner", true)

    private fun setStale(on: Boolean) {
        if (!on || !bannerOn()) return
        stale = true
        banner.text = sec("offline").optString("bannerText").ifBlank { "You're offline. Showing the saved version." }
        banner.setBackgroundColor(Color.parseColor("#B45309"))
        banner.setOnClickListener(null)
        banner.visibility = View.VISIBLE
    }

    private fun markFresh() {
        if (!stale) return
        stale = false
        if (!bannerOn()) return
        banner.text = sec("offline").optString("bannerBackText").ifBlank { "Back online" }
        banner.setBackgroundColor(Color.parseColor("#15803D"))
        banner.setOnClickListener(null)
        banner.visibility = View.VISIBLE
        banner.postDelayed({ if (!stale) banner.visibility = View.GONE }, 2500)
    }

    private fun offerRefresh() {
        if (!bannerOn()) return
        banner.text = sec("offline").optString("bannerBackText").ifBlank { "Back online" } + " - tap to refresh"
        banner.setBackgroundColor(Color.parseColor("#15803D"))
        banner.setOnClickListener { retry() }
        banner.visibility = View.VISIBLE
    }

    // ---- Saved pages ----
    private fun openSavedPage(u: String?) {
        val oc = offlineCache
        var target: String = if (!u.isNullOrBlank()) u else if (lastUrl.isBlank()) startUrl else lastUrl
        if (oc == null) {
            showingError = false
            web.settings.cacheMode = WebSettings.LOAD_CACHE_ONLY
            web.loadUrl(target)
            return
        }
        if (!oc.has(target)) {
            val list = oc.savedPages()
            if (list.length() == 0) { Toast.makeText(this, "No saved pages yet", Toast.LENGTH_SHORT).show(); return }
            target = list.getJSONObject(0).optString("url")
        }
        showingError = false
        oc.forceOffline = true
        web.loadUrl(target)
    }

    private fun clearOfflineData() {
        val n = offlineCache?.size() ?: 0L
        offlineCache?.clear()
        web.clearCache(true)
        Toast.makeText(this, "Saved pages cleared" + (if (n > 0L) " (" + (n / 1048576L) + " MB)" else ""), Toast.LENGTH_SHORT).show()
    }

    // Downloads the pages listed in the builder in the background (a hidden WebView) so they work offline even if never opened.
    private fun precache() {
        val oc = sec("offline")
        val cache = offlineCache ?: return
        val list = stringList(oc.optJSONArray("precache"))
        if (list.isEmpty() || !online() || pre != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (oc.optBoolean("precacheWifiOnly", true) && cm.isActiveNetworkMetered) return
        val prefs = getSharedPreferences("appforge_offline", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("precache_at", 0L) < 6L * 3600L * 1000L) return
        prefs.edit().putLong("precache_at", now).apply()
        val queue = ArrayList<String>()
        for (p in list) {
            try {
                val u = java.net.URL(java.net.URL(startUrl), p).toString()
                if (u.startsWith("http")) queue.add(u)
            } catch (e: Exception) { }
        }
        if (queue.isEmpty()) return
        val w = WebView(this)
        pre = w
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.userAgentString = web.settings.userAgentString
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        val main = Handler(Looper.getMainLooper())
        var index = 0
        var token = 0
        fun done() { if (pre === w) { w.stopLoading(); w.destroy(); pre = null } }
        fun next() {
            if (pre !== w) return
            if (index >= queue.size) { done(); return }
            val u = queue[index]
            index += 1
            token += 1
            val mine = token
            w.loadUrl(u)
            main.postDelayed({ if (token == mine) next() }, 25000)
        }
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = cache.intercept(r, true)
            override fun onPageFinished(v: WebView, url: String) {
                cache.setTitle(url, v.title ?: "")
                val mine = token
                main.postDelayed({ if (token == mine) next() }, 2500)
            }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) {
                    val mine = token
                    main.postDelayed({ if (token == mine) next() }, 300)
                }
            }
        }
        next()
    }

    private fun online(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.activeNetwork != null
    }

    private fun watchNetwork() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    val auto = sec("offline").optBoolean("autoReload", true)
                    if (showingError && auto) retry()
                    else if (stale) { if (auto) retry() else offerRefresh() }
                }
            }
            override fun onLost(network: Network) {
                // Wait a moment: switching between Wi-Fi and mobile data also reports a lost network.
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!online() && !showingError && lastUrl.isNotBlank()) setStale(true)
                }, 1500)
            }
        })
    }

    private fun maybeRate(f: JSONObject) {
        val n = f.optInt("rateAfter", 0)
        if (n <= 0) return
        val p = getSharedPreferences("appforge", MODE_PRIVATE)
        val c = p.getInt("launches", 0) + 1
        p.edit().putInt("launches", c).apply()
        if (c == n) {
            AlertDialog.Builder(this).setTitle("Enjoying the app?").setMessage("Please take a moment to rate us.")
                .setPositiveButton("Rate") { _, _ -> openExternal("market://details?id=" + packageName) }
                .setNegativeButton("Later", null).show()
        }
    }

    inner class Bridge {
        @JavascriptInterface fun share(text: String?, url: String?) { runOnUiThread { this@MainActivity.share(text ?: "", url ?: "") } }
        @JavascriptInterface fun toast(msg: String?) { runOnUiThread { Toast.makeText(this@MainActivity, msg ?: "", Toast.LENGTH_SHORT).show() } }
        @JavascriptInterface fun vibrate(ms: Int) {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(maxOf(1, ms).toLong(), VibrationEffect.DEFAULT_AMPLITUDE)) else v.vibrate(ms.toLong())
        }
        @JavascriptInterface fun openExternal(url: String?) { runOnUiThread { this@MainActivity.openExternal(url ?: "") } }
        @JavascriptInterface fun getDeviceInfo(): String = JSONObject()
            .put("model", Build.MANUFACTURER + " " + Build.MODEL)
            .put("osVersion", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("packageName", packageName)
            .put("online", online()).toString()
        @JavascriptInterface fun setStatusBarColor(c: String?) { runOnUiThread { window.statusBarColor = color(c, window.statusBarColor) } }
        @JavascriptInterface fun requestPermission(name: String?) {
            val p = when (name) {
                "camera" -> Manifest.permission.CAMERA
                "microphone" -> Manifest.permission.RECORD_AUDIO
                "location" -> Manifest.permission.ACCESS_FINE_LOCATION
                "notifications" -> "android.permission.POST_NOTIFICATIONS"
                else -> null
            }
            if (p != null) runOnUiThread { ActivityCompat.requestPermissions(this@MainActivity, arrayOf(p), 9) }
        }
        @JavascriptInterface fun hasPermission(name: String?): Boolean = when (name) {
            "camera" -> has(Manifest.permission.CAMERA)
            "microphone" -> has(Manifest.permission.RECORD_AUDIO)
            "location" -> has(Manifest.permission.ACCESS_FINE_LOCATION)
            else -> false
        }
        @JavascriptInterface fun saveFile(url: String?, name: String?) {
            if (url.isNullOrBlank()) return
            runOnUiThread { download(url, if (name.isNullOrBlank()) URLUtil.guessFileName(url, null, null) else name, null, null) }
        }
        @JavascriptInterface fun getPushToken(): String = Push.token()
        @JavascriptInterface fun pushAddInterest(name: String?): Boolean = if (name.isNullOrBlank()) false else Push.addInterest(name)
        @JavascriptInterface fun pushRemoveInterest(name: String?): Boolean = if (name.isNullOrBlank()) false else Push.removeInterest(name)
        @JavascriptInterface fun pushGetInterests(): String = Push.interests()
        @JavascriptInterface fun pushClearUser() { Push.clearUser() }
        @JavascriptInterface fun pushStatus(): String {
            val p = getSharedPreferences("appforge_safety", MODE_PRIVATE)
            val o = JSONObject(Push.status())
            o.put("disabledAfterCrash", p.getBoolean("pushDisabled", false))
            o.put("notificationsAllowed", androidx.core.app.NotificationManagerCompat.from(this@MainActivity).areNotificationsEnabled())
            o.put("lastCrash", (p.getString("lastCrash", "") ?: "").take(600))
            return o.toString()
        }
        @JavascriptInterface fun pushSetUserId(userId: String?, key: String?) {
            val k = JSONObject.quote(key ?: "")
            Push.setUserId(userId ?: "") { ok, err ->
                runOnUiThread { web.evaluateJavascript("window.__afCb&&window.__afCb[" + k + "]&&window.__afCb[" + k + "](" + ok + "," + JSONObject.quote(err) + ")", null) }
            }
        }
        @JavascriptInterface fun retry() { runOnUiThread { this@MainActivity.retry() } }
        @JavascriptInterface fun openSaved(url: String?) { runOnUiThread { openSavedPage(url) } }
        @JavascriptInterface fun savedPages(): String = (offlineCache?.savedPages() ?: JSONArray()).toString()
        @JavascriptInterface fun cacheSize(): Long = offlineCache?.size() ?: 0L
        @JavascriptInterface fun cacheClear() { runOnUiThread { clearOfflineData() } }
    }
}
