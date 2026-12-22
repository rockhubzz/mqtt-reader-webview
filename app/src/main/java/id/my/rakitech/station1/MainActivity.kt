package id.my.rakitech.station1

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator

// Set this to false to stop keeping the screen on while the dashboard is visible.
private const val KEEP_SCREEN_ON_WHILE_DASHBOARD_VISIBLE = true

class MainActivity : AppCompatActivity() {

    private lateinit var rootView: FrameLayout
    private lateinit var swipeRefreshLayout: SwipeRefreshLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var errorContainer: View
    private lateinit var retryButton: MaterialButton

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var backgroundedAtElapsedRealtime: Long? = null
    private var pageFailed = false
    private var isLoading = false
    private var isActivityStarted = false
    private var isActivityResumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Must run before the first WebView is created. Release builds keep debugging off.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        setContentView(R.layout.activity_main)

        rootView = findViewById(R.id.root)
        swipeRefreshLayout = findViewById(R.id.swipe_refresh)
        progressBar = findViewById(R.id.progress_bar)
        errorContainer = findViewById(R.id.error_container)
        retryButton = findViewById(R.id.retry_button)
        webView = findViewById(R.id.web_view)

        configureWebView(webView)
        applySystemBarInsets()
        configureSwipeRefresh()
        configureBackNavigation()
        retryButton.setOnClickListener { loadDashboard() }

        connectivityManager = getSystemService(ConnectivityManager::class.java)

        val state = savedInstanceState
        if (state != null) {
            val restoredWebView = restoreWebViewState(state)
            val failedBefore = state.getBoolean(KEY_PAGE_FAILED, false)
            if (restoredWebView || failedBefore) {
                pageFailed = failedBefore
                if (pageFailed) {
                    showErrorScreen()
                } else {
                    showDashboard()
                    if (state.getBoolean(KEY_LOADING, false)) showLoading() else hideLoading()
                }
                swipeRefreshLayout.isRefreshing = false
                return
            }
        }

        showDashboard()
        loadDashboard(forceHome = true)
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true

        val now = SystemClock.elapsedRealtime()
        val awayMillis = backgroundedAtElapsedRealtime?.let { now - it }
        backgroundedAtElapsedRealtime = null

        if (pageFailed || (awayMillis != null && awayMillis > RELOAD_AFTER_BACKGROUND_MS)) {
            loadDashboard()
        }
        registerNetworkCallback()
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        webView.onResume()
        updateKeepScreenOn()
    }

    override fun onPause() {
        webView.onPause()
        isActivityResumed = false
        updateKeepScreenOn()
        super.onPause()
    }

    override fun onStop() {
        unregisterNetworkCallback()
        isActivityStarted = false
        backgroundedAtElapsedRealtime = SystemClock.elapsedRealtime()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_PAGE_FAILED, pageFailed)
        outState.putBoolean(KEY_LOADING, isLoading)
        if (::webView.isInitialized) {
            val webViewState = Bundle()
            webView.saveState(webViewState)
            outState.putBundle(KEY_WEBVIEW_STATE, webViewState)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ViewCompat.requestApplyInsets(rootView)
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        isActivityStarted = false
        isActivityResumed = false
        if (::webView.isInitialized) {
            webView.stopLoading()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun configureWebView(target: WebView) {
        target.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        target.setBackgroundColor(ContextCompat.getColor(this, R.color.window_background))

        target.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
        }

        target.webViewClient = createWebViewClient()
        target.webChromeClient = WebChromeClient()
    }

    private fun createWebViewClient(): WebViewClient = object : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            if (view !== webView) return true
            val uri = request?.url ?: return true
            if (isInAppUrl(uri.toString())) return false

            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                openExternally(uri)
            }
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (view !== webView) return
            pageFailed = false
            isLoading = true
            showDashboard()
            showLoading()
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (view !== webView) return
            isLoading = false
            hideLoading()
            swipeRefreshLayout.isRefreshing = false
            if (!pageFailed) showDashboard()
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            super.onReceivedError(view, request, error)
            if (view !== webView || request?.isForMainFrame != true) return
            Log.w(TAG, "Main-frame load error ${error?.errorCode}: ${error?.description}")
            showErrorScreen()
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?,
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (view !== webView || request?.isForMainFrame != true) return
            if ((errorResponse?.statusCode ?: 0) >= 400) {
                Log.w(TAG, "Main-frame HTTP error ${errorResponse?.statusCode}")
                showErrorScreen()
            }
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            // Never call proceed() on an SSL error.
            handler?.cancel()
            val failedUrl = error?.url
            if (view === webView && failedUrl != null && failedUrl == webView.url) {
                showErrorScreen()
            }
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            if (view !== webView) return true
            Log.w(TAG, "WebView renderer gone; crashed=${detail?.didCrash()}")
            if (Looper.myLooper() == Looper.getMainLooper()) {
                recreateWebViewAfterRendererGone()
            } else {
                runOnUiThread { recreateWebViewAfterRendererGone() }
            }
            return true
        }
    }

    private fun recreateWebViewAfterRendererGone() {
        if (isFinishing || isDestroyed || !::webView.isInitialized) return
        val previous = webView
        val targetUrl = previous.url?.takeIf(::isInAppUrl) ?: HOME_URL
        val container = swipeRefreshLayout

        (previous.parent as? ViewGroup)?.removeView(previous)
        previous.stopLoading()
        previous.destroy()

        val replacement = WebView(this)
        configureWebView(replacement)
        container.addView(replacement, 0)
        webView = replacement

        pageFailed = false
        isLoading = true
        showDashboard()
        showLoading()
        replacement.loadUrl(targetUrl)
    }

    private fun loadDashboard(forceHome: Boolean = false) {
        val currentUrl = webView.url
        val targetUrl =
            if (!forceHome && currentUrl != null && isInAppUrl(currentUrl)) currentUrl else HOME_URL

        pageFailed = false
        isLoading = true
        showDashboard()
        showLoading()
        webView.loadUrl(targetUrl)
    }

    private fun showDashboard() {
        errorContainer.visibility = View.GONE
        swipeRefreshLayout.visibility = View.VISIBLE
        webView.visibility = View.VISIBLE
        updateKeepScreenOn()
    }

    private fun showErrorScreen() {
        pageFailed = true
        isLoading = false
        hideLoading()
        swipeRefreshLayout.isRefreshing = false
        swipeRefreshLayout.visibility = View.GONE
        errorContainer.visibility = View.VISIBLE
        updateKeepScreenOn()
    }

    private fun showLoading() {
        progressBar.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        progressBar.visibility = View.INVISIBLE
    }

    private fun updateKeepScreenOn() {
        val keepScreenOn = KEEP_SCREEN_ON_WHILE_DASHBOARD_VISIBLE &&
            isActivityResumed &&
            swipeRefreshLayout.visibility == View.VISIBLE &&
            errorContainer.visibility != View.VISIBLE

        if (keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    private fun configureSwipeRefresh() {
        swipeRefreshLayout.setOnRefreshListener { loadDashboard() }
        swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            webView.canScrollVertically(-1)
        }
        swipeRefreshLayout.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.brand_primary),
        )
        swipeRefreshLayout.setProgressBackgroundColorSchemeColor(
            ContextCompat.getColor(this, R.color.swipe_background),
        )
    }

    private fun configureBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val historyIndex = webView.copyBackForwardList().currentIndex
                    Log.d(TAG, "back: canGoBack=${webView.canGoBack()} index=$historyIndex url=${webView.url}")
                    if (webView.canGoBack() || historyIndex > 0) {
                        if (webView.canGoBack()) {
                            webView.goBack()
                        } else {
                            // WebView can report canGoBack() as false for a history entry
                            // that Chromium treats as skippable. JS history still works.
                            webView.evaluateJavascript(HISTORY_BACK_JS, null)
                        }
                        return
                    }

                    val currentUrl = webView.url
                    if (pageFailed || errorContainer.visibility == View.VISIBLE ||
                        currentUrl == null || !isInAppUrl(currentUrl)
                    ) {
                        exitApp()
                        return
                    }

                    // Overlays such as the live feed do not add a history entry.
                    // Close an open overlay first, so Back returns to the dashboard.
                    webView.evaluateJavascript(CLOSE_OVERLAY_JS) { result ->
                        Log.d(TAG, "back: overlay result=$result")
                        if (result != "1") exitApp()
                    }
                }

                private fun exitApp() {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            },
        )
    }

    private fun isInAppUrl(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(SITE_HOST, ignoreCase = true)
    }

    private fun openExternally(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_browser_found, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.no_browser_found, Toast.LENGTH_SHORT).show()
        }
    }

    private fun restoreWebViewState(state: Bundle): Boolean {
        val webViewState = state.getBundle(KEY_WEBVIEW_STATE) ?: return false
        return webView.restoreState(webViewState) != null
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val manager = connectivityManager ?: return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    if (isActivityStarted && !isFinishing && !isDestroyed && pageFailed) {
                        loadDashboard()
                    }
                }
            }
        }

        try {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Could not register network callback", exception)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            connectivityManager?.unregisterNetworkCallback(callback)
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Network callback was already unregistered", exception)
        }
    }

    companion object {
        private const val TAG = "Station1"
        private const val HOME_URL = "https://station-1.rakitech.my.id/"
        private const val SITE_HOST = "station-1.rakitech.my.id"
        private const val RELOAD_AFTER_BACKGROUND_MS = 60_000L
        private const val HISTORY_BACK_JS = "history.go(-1)"
        private const val CLOSE_OVERLAY_JS =
            "(function(){try{" +
                "var d=document.querySelector('[role=\"dialog\"][data-state=\"open\"],[role=\"alertdialog\"][data-state=\"open\"]');" +
                "if(!d)return 0;" +
                "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',code:'Escape',bubbles:true,cancelable:true}));" +
                "return 1;" +
                "}catch(e){return 0}})()"

        private const val KEY_PAGE_FAILED = "page_failed"
        private const val KEY_LOADING = "loading"
        private const val KEY_WEBVIEW_STATE = "webview_state"
    }
}
