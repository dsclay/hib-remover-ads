package com.dex.adfree

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {

    private lateinit var state: BrowserState
    private lateinit var assetLoader: WebViewAssetLoader
    private val mainHandler = Handler(Looper.getMainLooper())
    private val blockedTotal = AtomicInteger()
    private val blockedHosts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val counterPending = AtomicBoolean(false)
    private lateinit var blocker: AdBlocker
    private lateinit var scripts: WebScripts
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var documentStartScripts = false
    private var mobileUa = ""
    private var desktopUa = ""
    private var privateSupported = false
    private var nextTabId = 0
    private lateinit var downloader: Downloader
    private lateinit var library: Library
    private var mediaTabId = -1
    private var lastCrashUrl = ""
    private var lastCrashAt = 0L
    private var modeListener: Any? = null // AudioManager.OnModeChangedListener (Android 12+)
    private val homeHtml by lazy { assets.open("home/home.html").bufferedReader().use { it.readText() } }

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        val data = result.data
        val picked = data?.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.toTypedArray() }
            ?: data?.data?.let { arrayOf(it) }
        callback.onReceiveValue(if (result.resultCode == Activity.RESULT_OK) picked else null)
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = pauseAll()
    }

    /** Runs the notification's script in the tab that is (or was last) making sound. */
    private val playbackBridge: (String, (String) -> Unit) -> Unit = { code, callback ->
        runOnUiThread { runOnMediaTab(code, callback) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        state = BrowserState(Settings(this))
        // Serves the built-in home page from assets over https, never file://.
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        blocker = AdBlocker(this)
        scripts = WebScripts(this)
        documentStartScripts = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        privateSupported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        deleteLeftoverPrivateProfiles()
        downloader = Downloader.get(this, state.settings)
        library = Library(this)
        PlaybackBridge.evaluate = playbackBridge
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)

        // Headphones pulled out, or a call starting: pause, and don't let the background resume undo it.
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = AudioManager.OnModeChangedListener { mode -> if (mode != AudioManager.MODE_NORMAL) pauseAll() }
            audioManager().addOnModeChangedListener(mainExecutor, listener)
            modeListener = listener
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    state.customView != null -> exitFullscreen()
                    state.showSettings -> state.showSettings = false
                    state.showLibrary -> state.showLibrary = false
                    state.showDownloads -> state.showDownloads = false
                    state.showTabs -> state.showTabs = false
                    state.current?.webView?.canGoBack() == true -> {
                        val wv = state.current!!.webView
                        val u = Uri.parse(wv.url ?: "")
                        val path = u.path.orEmpty()
                        val ytVideo = u.host?.endsWith("youtube.com") == true && (path.startsWith("/watch") || path.startsWith("/shorts"))
                        // On a YouTube video or Short, let the page handle Back itself (like its own app does) instead of reloading.
                        if (ytVideo) wv.evaluateJavascript("history.back()", null) else wv.goBack()
                    }
                    else -> finish()
                }
            }
        })

        // A link that started the app is opened once, not again when Android brings the app back with the same intent.
        val launchUrl = Urls.fromIntent(intent).takeIf {
            savedInstanceState == null && (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        }
        val restored = restoreTabs(showSaved = launchUrl == null)
        if (launchUrl != null) addTab(false, launchUrl) else if (!restored) addTab(false, Urls.HOME)

        setContent {
            AdFreeTheme {
                BrowserScreen(
                    state = state,
                    onGo = { load(it) },
                    onBack = { state.current?.webView?.takeIf { it.canGoBack() }?.goBack() },
                    onForward = { state.current?.webView?.takeIf { it.canGoForward() }?.goForward() },
                    onReload = { state.current?.webView?.reload() },
                    onSelectTab = {
                        select(it)
                        state.showTabs = false
                    },
                    onCloseTab = { closeTab(it) },
                    onNewTab = { addTab(it) },
                    onDownloads = { state.showDownloads = true },
                    downloader = downloader,
                    library = library,
                    onClearData = { clearData() },
                    onFindVideos = { findVideos() },
                    onToggleDesktop = { toggleDesktop() },
                    onShowBlocked = { showBlocked() },
                    onResetBlocked = { resetBlocked() },
                    onPickMedia = { pickMedia(it) },
                    onConfirmDownload = { startDownload(it) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Urls.fromIntent(intent)?.let {
            // Show the new page, not whatever was on top.
            exitFullscreen()
            state.showSettings = false
            state.showLibrary = false
            state.showDownloads = false
            addTab(false, it)
        }
    }

    override fun onPause() {
        super.onPause()
        saveTabs()
        state.tabs.forEach { runCatching { it.webView.evaluateJavascript("window.__adfreeBg=true", null) } }
        val music = audioManager().isMusicActive
        if (music || Downloader.ACTIVE.get() > 0) startKeepAlive(music)
    }

    override fun onStop() {
        super.onStop()
        state.tabs.forEach { runCatching { it.webView.resumeTimers() } } // keep page timers (and the player) running
    }

    override fun onResume() {
        super.onResume()
        state.tabs.forEach { runCatching { it.webView.evaluateJavascript("window.__adfreeBg=false", null) } }
    }

    private fun startKeepAlive(music: Boolean) {
        runCatching {
            androidx.core.content.ContextCompat.startForegroundService(
                this, Intent(this, PlaybackService::class.java).putExtra("music", music),
            )
        }
    }

    // ---- Blocked-requests popup ----

    private fun showBlocked() {
        val hosts = blockedHosts.entries.map { it.key to it.value.get() }.filter { it.first.isNotEmpty() }
        val cats = hosts.groupBy({ categoryOf(it.first) }, { it.second }).map { (k, v) -> k to v.sum() }.sortedByDescending { it.second }
        state.blockedReport = BlockedReport(cats, hosts.sortedByDescending { it.second }.take(12))
    }

    private fun resetBlocked() {
        blockedHosts.clear()
        blockedTotal.set(0)
        state.blocked = 0
        state.blockedReport = null
    }

    override fun onDestroy() {
        if (PlaybackBridge.evaluate === playbackBridge) { // a newer screen may already have taken over
            PlaybackBridge.evaluate = null
            PlaybackBridge.audible = false
        }
        runCatching { unregisterReceiver(noisyReceiver) }
        if (Build.VERSION.SDK_INT >= 31) {
            (modeListener as? AudioManager.OnModeChangedListener)?.let { audioManager().removeOnModeChangedListener(it) }
        }
        state.tabs.toList().forEach { destroyTab(it) }
        if (isFinishing) {
            downloader.forgetPrivate()
            // The pages are gone, so only running downloads still need the keep-alive.
            if (Downloader.ACTIVE.get() == 0) stopService(Intent(this, PlaybackService::class.java))
        }
        super.onDestroy()
    }

    // ---- Playback ----

    private fun audioManager() = getSystemService(AUDIO_SERVICE) as AudioManager

    private fun isYouTube(url: String) = Uri.parse(url).host?.contains("youtube.com") == true

    private fun pauseAll() {
        state.tabs.forEach { runCatching { it.webView.evaluateJavascript("window.__hhUserPause=true;$PAUSE_MEDIA", null) } }
    }

    private fun runOnMediaTab(code: String, callback: (String) -> Unit) {
        // Only the open tab and YouTube tabs are left running (see select), so only they can be playing.
        val tabs = state.tabs.filter { it.pendingUrl == null && (it.id == state.currentId || isYouTube(it.url)) }
        if (tabs.isEmpty()) {
            PlaybackBridge.audible = false
            callback("null")
            return
        }
        val scores = HashMap<Int, Int>()
        tabs.forEach { tab ->
            tab.webView.evaluateJavascript(PLAYING_JS) { raw ->
                scores[tab.id] = raw?.toIntOrNull() ?: 0
                if (scores.size < tabs.size) return@evaluateJavascript
                PlaybackBridge.audible = scores.values.any { it > 0 }
                val playing = tabs.firstOrNull { it.id == mediaTabId && scores[it.id] == 2 }
                    ?: tabs.firstOrNull { scores[it.id] == 2 }
                if (playing != null) mediaTabId = playing.id
                val target = playing
                    ?: tabs.firstOrNull { it.id == mediaTabId }
                    ?: tabs.firstOrNull { isYouTube(it.url) }
                    ?: tabs.first()
                target.webView.evaluateJavascript(code) { callback(it ?: "null") }
            }
        }
    }

    // ---- Tabs ----

    private fun load(input: String) {
        state.current?.webView?.loadUrl(prepare(input))
    }

    private fun addTab(isPrivate: Boolean, input: String = Urls.HOME): Tab? {
        if (isPrivate && !privateSupported) {
            Toast.makeText(this, "Private tabs need a newer Android System WebView", Toast.LENGTH_LONG).show()
            return null
        }
        val tab = createTab(isPrivate)
        state.tabs.add(tab)
        select(tab)
        state.showTabs = false
        tab.webView.loadUrl(prepare(input))
        return tab
    }

    private fun createTab(isPrivate: Boolean): Tab {
        val id = nextTabId++
        val wv = BgWebView(this)
        // Private tabs get their own WebView profile: separate cookies, storage and cache.
        // Must be set before the WebView is used for anything else.
        val profile = if (isPrivate) "$PRIVATE_PREFIX$id" else null
        if (profile != null) WebViewCompat.setProfile(wv, profile)
        val tab = Tab(id, isPrivate, profile, wv)
        configure(wv, tab)
        return tab
    }

    private fun select(tab: Tab) {
        val old = state.current
        if (old != null && old !== tab && Uri.parse(old.url).host?.contains("youtube.com") != true) {
            // Pause the tab we leave (YouTube tabs keep playing so music can continue).
            runCatching {
                old.webView.evaluateJavascript(PAUSE_MEDIA, null)
                old.webView.onPause()
            }
        }
        state.currentId = tab.id
        tab.webView.onResume()
        tab.pendingUrl?.let {
            tab.pendingUrl = null
            tab.webView.loadUrl(prepare(it))
        }
    }

    private fun closeTab(tab: Tab) {
        val index = state.tabs.indexOf(tab)
        if (index < 0) return
        state.tabs.removeAt(index)
        if (state.tabs.isEmpty()) {
            addTab(false)
        } else if (state.currentId == tab.id) {
            select(state.tabs[minOf(index, state.tabs.lastIndex)])
        }
        // Give Compose time to detach the WebView before it is destroyed.
        mainHandler.postDelayed({ destroyTab(tab) }, 400)
    }

    /** Used when a tab's renderer process dies: same page in a fresh WebView, loaded when the tab is (or is next) shown. */
    private fun replaceTab(tab: Tab) {
        if (tab !in state.tabs) return
        val wasCurrent = state.currentId == tab.id
        var url = tab.pendingUrl ?: tab.url.ifBlank { Urls.HOME }
        if (wasCurrent) {
            exitFullscreen()
            // A page that brings the renderer down again straight away would loop forever, so go home instead.
            val now = SystemClock.elapsedRealtime()
            if (url == lastCrashUrl && now - lastCrashAt < 30_000) url = Urls.HOME
            lastCrashUrl = url
            lastCrashAt = now
        }
        val fresh = createTab(tab.isPrivate)
        fresh.desktop = tab.desktop
        if (fresh.desktop) applyDesktop(fresh.webView, true)
        fresh.title = tab.title
        fresh.url = url
        fresh.pendingUrl = url
        state.tabs.add(state.tabs.indexOf(tab) + 1, fresh)
        if (wasCurrent) select(fresh)
        closeTab(tab)
    }

    private fun destroyTab(tab: Tab) {
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        tab.webView.destroy()
        tab.profile?.let { name ->
            // A profile that has been used can't be deleted until the app restarts, so empty it now.
            runCatching {
                ProfileStore.getInstance().getProfile(name)?.let {
                    it.cookieManager.removeAllCookies(null)
                    it.webStorage.deleteAllData()
                }
            }
            runCatching { ProfileStore.getInstance().deleteProfile(name) }
        }
    }

    /** Private profiles left behind by a crash or kill are wiped at startup. */
    private fun deleteLeftoverPrivateProfiles() {
        if (!privateSupported) return
        runCatching {
            val store = ProfileStore.getInstance()
            store.allProfileNames.filter { it.startsWith(PRIVATE_PREFIX) }.forEach { store.deleteProfile(it) }
        }
    }

    // ---- WebView setup ----

    private fun cookieManagerFor(tab: Tab): CookieManager =
        tab.profile?.let { ProfileStore.getInstance().getProfile(it)?.cookieManager } ?: CookieManager.getInstance()

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(wv: WebView, tab: Tab) {
        wv.setBackgroundColor(Color.BLACK)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            // Strict baseline: pages cannot read local files or content providers; no mixed content.
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Present as plain mobile Chrome; the "; wv" marker makes some sites serve app-style pages.
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex("Version/\\d+\\.\\d+ "), "")
        }
        if (mobileUa.isEmpty()) {
            mobileUa = wv.settings.userAgentString
            desktopUa = mobileUa.replace(Regex("\\(Linux; Android [^)]*\\)"), "(X11; Linux x86_64)").replace(" Mobile Safari", " Safari")
        }
        if (tab.desktop) applyDesktop(wv, true)
        // Do not announce this app to websites with an X-Requested-With header (Google refuses sign-in when it sees it).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
        }
        cookieManagerFor(tab).setAcceptThirdPartyCookies(wv, true)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(wv.settings, true)
        }
        wv.settings.blockNetworkImage = state.settings.blockImages
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        // Same injection points as the extension: cosmetic CSS everywhere, YouTube scripts on YouTube,
        // all before the page's own scripts run.
        if (documentStartScripts) {
            WebViewCompat.addDocumentStartJavaScript(wv, TRACK_MEDIA_JS, setOf("*"))
            if (state.settings.hideAdBoxes) WebViewCompat.addDocumentStartJavaScript(wv, scripts.cosmetic, setOf("*"))
            WebViewCompat.addDocumentStartJavaScript(wv, scripts.desktop, setOf("*"))
            WebViewCompat.addDocumentStartJavaScript(wv, REDDIT_CSS_JS, REDDIT_ORIGINS)
            WebViewCompat.addDocumentStartJavaScript(wv, scripts.ytMain, YOUTUBE_ORIGINS)
            WebViewCompat.addDocumentStartJavaScript(wv, scripts.ytHush, YOUTUBE_ORIGINS)
            WebViewCompat.addDocumentStartJavaScript(wv, scripts.ytFeed, YOUTUBE_ORIGINS)
            WebViewCompat.addDocumentStartJavaScript(wv, scripts.ytBackground, YOUTUBE_ORIGINS)
            WebViewCompat.addDocumentStartJavaScript(wv, extrasConfig() + scripts.ytExtras, YOUTUBE_ORIGINS)
            if (state.settings.fasterLoading) WebViewCompat.addDocumentStartJavaScript(wv, scripts.perf, setOf("*"))
        }

        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            state.pendingDownload = PendingDownload(url, userAgent, contentDisposition, mimeType, contentLength, tab)
        }

        wv.webViewClient = AdFreeWebViewClient(
            blocker = blocker,
            assetLoader = assetLoader,
            homePage = { homePage() },
            blockingEnabled = { host -> state.settings.blockAds && !state.settings.isPaused(host) },
            httpsOnly = { state.settings.httpsOnly },
            blockFonts = { state.settings.blockFonts },
            rewrite = { u -> redditLite(u).takeIf { it != u } },
            onBlocked = { blockedHost ->
                blockedHosts.getOrPut(blockedHost) { AtomicInteger() }.incrementAndGet()
                // Pages block hundreds of requests; update the counter at most every 300 ms.
                blockedTotal.incrementAndGet()
                if (counterPending.compareAndSet(false, true)) {
                    mainHandler.postDelayed({
                        counterPending.set(false)
                        state.blocked = blockedTotal.get()
                    }, 300)
                }
            },
            onMedia = { url, hdrs ->
                if (tab.media.size < 40 && url !in tab.media) {
                    tab.media.add(url)
                    tab.mediaHeaders[url] = hdrs
                }
            },
            onStarted = { view, url ->
                tab.media.clear()
                tab.mediaHeaders.clear()
                if (!documentStartScripts) injectFallback(view, url)
                sync(tab, url)
            },
            onNavigated = { view, url ->
                sync(tab, url)
                // The hiding style is added before the site's address is known, so take it out where blocking is off.
                if (!state.settings.blockAds || state.settings.isPaused(Uri.parse(url).host)) {
                    view.evaluateJavascript(UNHIDE_JS, null)
                }
            },
            onRenderGone = { replaceTab(tab) },
        )

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                tab.progress = newProgress
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                tab.title = title.orEmpty()
                if (!tab.isPrivate) view?.url?.let { library.titled(it, title.orEmpty()) }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view != null && callback != null) enterFullscreen(view, callback)
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                if (filePathCallback == null) return false
                pickFiles(filePathCallback, fileChooserParams)
                return true
            }

            // Some devices crash when the page asks for a video poster and gets null.
            override fun getDefaultVideoPoster(): Bitmap? =
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }
    }

    /** The built-in home page, with its search box pointed at the chosen engine. Runs on a WebView worker thread. */
    private fun homePage() =
        WebResourceResponse("text/html", "utf-8", Urls.homeSearch(homeHtml, state.settings.searchEngine).byteInputStream())

    /** File upload buttons on web pages: the system file picker. */
    private fun pickFiles(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams?) {
        fileCallback?.onReceiveValue(null) // only one picker at a time
        fileCallback = callback
        // The page lists what it accepts as MIME types or ".ext"; anything unrecognised means any file.
        val types = params?.acceptTypes.orEmpty()
            .flatMap { it.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .map {
                if (it.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1))
                else it.takeIf { type -> '/' in type }
            }
        val pick = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(types.singleOrNull() ?: "*/*")
        if (types.size > 1 && types.all { it != null }) pick.putExtra(Intent.EXTRA_MIME_TYPES, types.filterNotNull().toTypedArray())
        if (params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        runCatching { filePicker.launch(pick) }.onFailure {
            fileCallback = null
            callback.onReceiveValue(null)
            Toast.makeText(this, "No app can pick a file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sync(tab: Tab, url: String) {
        tab.url = url
        if (!tab.isPrivate) library.visit(url)
        tab.canGoBack = tab.webView.canGoBack()
        tab.canGoForward = tab.webView.canGoForward()
    }

    /** Older WebView builds without document-start scripts: inject once the load begins. */
    private fun injectFallback(view: WebView, url: String) {
        view.evaluateJavascript(scripts.cosmetic, null)
        val host = Uri.parse(url).host.orEmpty()
        if (host == "youtube.com" || host.endsWith(".youtube.com") || host.endsWith(".youtube-nocookie.com")) {
            view.evaluateJavascript(scripts.ytMain, null)
            view.evaluateJavascript(scripts.ytHush, null)
            view.evaluateJavascript(scripts.ytFeed, null)
            view.evaluateJavascript(extrasConfig() + scripts.ytExtras, null)
        }
    }

    private fun ytQualityCode(): String = when (state.settings.ytQuality) {
        "144p" -> "tiny"
        "240p" -> "small"
        "360p" -> "medium"
        "480p" -> "large"
        else -> ""
    }

    private fun extrasConfig(): String =
        "window.__hhCfg={sb:${state.settings.sponsorBlock},speed:false,q:'${ytQualityCode()}'};"

    /** reddit.com to old.reddit.com when "Lighter Reddit" is on; any other URL is unchanged. */
    private fun redditLite(url: String): String {
        if (!state.settings.lightReddit) return url
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return url
        if (host != "reddit.com" && host != "www.reddit.com" && host != "m.reddit.com" && host != "new.reddit.com") return url
        return uri.buildUpon().authority("old.reddit.com").build().toString()
    }

    /** Address-bar input to a loadable URL, applying HTTPS-only mode when it is on. */
    private fun prepare(input: String): String {
        val url = redditLite(Urls.normalize(input, state.settings.searchEngine))
        return if (state.settings.httpsOnly) Urls.upgrade(url) else url
    }

    // ---- Keep open tabs between launches (private tabs are never saved) ----

    private fun saveTabs() {
        val urls = JSONArray()
        val titles = JSONArray()
        var current = 0
        state.tabs.filter { !it.isPrivate && it.url.isNotBlank() }.forEachIndexed { i, t ->
            urls.put(t.url)
            titles.put(t.title)
            if (t.id == state.currentId) current = i
        }
        getSharedPreferences("session", MODE_PRIVATE).edit()
            .putString("tabs", urls.toString()).putString("titles", titles.toString()).putInt("current", current).apply()
    }

    /** Tabs come back unloaded and load when first shown, so they don't all start (and play) at once. */
    private fun restoreTabs(showSaved: Boolean): Boolean {
        val p = getSharedPreferences("session", MODE_PRIVATE)
        val urls = runCatching { JSONArray(p.getString("tabs", "[]")) }.getOrNull() ?: return false
        val titles = runCatching { JSONArray(p.getString("titles", "[]")) }.getOrNull()
        val current = p.getInt("current", 0)
        var selected: Tab? = null
        for (i in 0 until minOf(urls.length(), MAX_RESTORED)) {
            val tab = createTab(false)
            tab.url = urls.optString(i)
            tab.pendingUrl = tab.url
            titles?.optString(i)?.takeIf { it.isNotBlank() }?.let { tab.title = it }
            state.tabs.add(tab)
            if (i == current) selected = tab
        }
        if (state.tabs.isEmpty()) return false
        if (showSaved) select(selected ?: state.tabs.last())
        return true
    }

    private fun clearData() {
        library.clearHistory()
        getSharedPreferences("session", MODE_PRIVATE).edit().clear().apply()
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        state.tabs.filter { !it.isPrivate }.forEach { it.webView.clearCache(true) }
        // Open private tabs keep their data in their own profiles, which the calls above do not touch.
        state.tabs.filter { it.isPrivate }.forEach { t ->
            runCatching {
                t.profile?.let { name ->
                    ProfileStore.getInstance().getProfile(name)?.let { p ->
                        p.cookieManager.removeAllCookies(null)
                        p.webStorage.deleteAllData()
                    }
                }
                t.webView.clearCache(true)
            }
        }
        Toast.makeText(this, "Browsing data cleared", Toast.LENGTH_SHORT).show()
    }

    // ---- Video capture ----

    /** Lists videos the page has loaded (seen on the network) plus any in the page itself. */
    private fun findVideos() {
        val tab = state.current ?: return
        tab.webView.evaluateJavascript(FIND_MEDIA_JS) { raw ->
            val urls = LinkedHashSet<String>(tab.media)
            runCatching {
                val inner = JSONTokener(raw).nextValue() as? String
                if (inner != null) {
                    val arr = JSONArray(inner)
                    for (i in 0 until arr.length()) urls.add(arr.getString(i))
                }
            }
            state.mediaChoices = urls.take(20).map { MediaChoice(it, Media.fileName(tab.title, it)) }
        }
    }

    private fun applyDesktop(wv: WebView, on: Boolean) {
        wv.settings.apply {
            userAgentString = if (on) desktopUa else mobileUa
            useWideViewPort = on
            loadWithOverviewMode = on
        }
    }

    private fun toggleDesktop() {
        val tab = state.current ?: return
        tab.desktop = !tab.desktop
        applyDesktop(tab.webView, tab.desktop)
        tab.webView.clearCache(true) // the disk cache can hold the other layout
        val target = if (tab.desktop) desktopUrl(tab.url) else tab.url
        if (target.isBlank() || Urls.isHome(target)) tab.webView.reload() else tab.webView.loadUrl(target)
    }

    /** m.example.com / mobile.example.com / en.m.example.com to the desktop address; other URLs are unchanged. */
    private fun desktopUrl(url: String): String {
        val uri = Uri.parse(url)
        val host = uri.host ?: return url
        val desktop = when {
            host.startsWith("m.") -> host.removePrefix("m.")
            host.startsWith("mobile.") -> host.removePrefix("mobile.")
            host.contains(".m.") -> host.replaceFirst(".m.", ".")
            else -> return url
        }
        val authority = if (uri.port != -1) "$desktop:${uri.port}" else desktop
        return uri.buildUpon().authority(authority).build().toString()
    }

    private fun pickMedia(choice: MediaChoice) {
        val tab = state.current ?: return
        state.mediaChoices = null
        state.pendingDownload = PendingDownload(
            url = choice.url,
            userAgent = tab.webView.settings.userAgentString,
            contentDisposition = null,
            mimeType = null,
            length = -1,
            tab = tab,
            suggestedName = choice.label,
            referer = tab.url,
            headers = tab.mediaHeaders[choice.url] ?: emptyMap(),
        )
    }

    // ---- Downloads ----

    private fun startDownload(d: PendingDownload) {
        val scheme = Uri.parse(d.url).scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            Toast.makeText(this, "Can't download this file", Toast.LENGTH_LONG).show()
            return
        }
        // Android 8 and 9 need permission before anything can be saved to Downloads.
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
            Toast.makeText(this, "Allow storage, then download again", Toast.LENGTH_LONG).show()
            return
        }
        val headers = HashMap<String, String>()
        headers["User-Agent"] = d.userAgent
        cookieManagerFor(d.tab).getCookie(d.url)?.let { headers["Cookie"] = it }
        d.referer?.let { headers["Referer"] = it }
        // Replay what the page itself sent for this file (the real Referer/Origin often differ from the page URL).
        for ((k, v) in d.headers) if (k.lowercase() in REPLAY_HEADERS) headers[k.lowercase().replaceFirstChar { c -> c.uppercase() }] = v
        downloader.start(d.url, d.fileName, headers, persist = !d.tab.isPrivate)
        startKeepAlive(false)
        Toast.makeText(this, "Downloading ${d.fileName}", Toast.LENGTH_SHORT).show()
    }

    // ---- Fullscreen video ----

    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        customViewCallback?.onCustomViewHidden()
        customViewCallback = callback
        state.customView = view
        // Fullscreen video turns the screen sideways (Shorts stay upright).
        val path = Uri.parse(state.current?.webView?.url ?: "").path.orEmpty()
        if (!path.startsWith("/shorts")) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun exitFullscreen() {
        if (state.customView == null && customViewCallback == null) return
        state.customView = null
        val callback = customViewCallback
        customViewCallback = null
        callback?.onCustomViewHidden()
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private companion object {
        const val PRIVATE_PREFIX = "private_"
        val REPLAY_HEADERS = setOf("referer", "origin", "user-agent", "accept-language")
        const val FIND_MEDIA_JS =
            "(function(){var o=[];document.querySelectorAll('video,video source,audio,audio source').forEach(function(e){" +
                "var s=e.currentSrc||e.src;if(s&&/^https?:/.test(s))o.push(s)});return JSON.stringify(o)})()"
        private val POPUPS = Regex("popunder|popads|propeller|clickadu|exoclick|juicyads|trafficjunky|adcash|onclick|clickaine|redirect")
        private val ADS = Regex("(^|[.\\-])ads?([.\\-0-9]|$)|adserv|adsystem|doubleclick|adnxs|adform|pagead|banner|syndication|sponsor|promo|taboola|outbrain|criteo|pubmatic|rubicon|openx|smartad|adx|advert|monetiz|bidder|prebid")
        private val TRACKERS = Regex("analytic|metric|stat(s|istic)|telemetry|pixel|beacon|track|segment|mixpanel|amplitude|hotjar|clarity|sentry|crashlytics|collect|(^|[.\\-])logs?[.\\-]|insight")

        /** Rough label for a blocked host, from its name. */
        fun categoryOf(host: String): String {
            val h = host.lowercase()
            return when {
                POPUPS.containsMatchIn(h) -> "Popups & redirects"
                TRACKERS.containsMatchIn(h) -> "Trackers & analytics"
                ADS.containsMatchIn(h) -> "Advertising"
                else -> "Other ad & tracker requests"
            }
        }

        const val MAX_RESTORED = 30
        // Reddit skips the big rule set (it breaks the site), so its promoted posts are hidden by style instead.
        val REDDIT_ORIGINS = setOf("https://reddit.com", "https://*.reddit.com")
        const val REDDIT_CSS_JS =
            "(function(){var s=document.createElement('style');" +
                "s.textContent='shreddit-ad-post,shreddit-comments-page-ad,shreddit-sidebar-ad,a[href=\"#main-content\"]{display:none!important}html,body{overflow-y:auto!important;position:static!important}';" +
                "(document.head||document.documentElement).appendChild(s)})()"
        const val PAUSE_MEDIA =
            "[].slice.call(document.querySelectorAll('video,audio')).concat(window.__hhPlayed||[])" +
                ".forEach(function(m){try{m.pause()}catch(e){}})"
        // Keeps the last few players a page started, so ones that querySelectorAll can't see (new Audio(), players inside a
        // site's own components) can still be found and paused.
        const val TRACK_MEDIA_JS =
            "(function(){var p=HTMLMediaElement.prototype;p.play=new Proxy(p.play,{apply:function(t,el,args){" +
                "var a=window.__hhPlayed||(window.__hhPlayed=[]),i=a.indexOf(el);if(i>=0)a.splice(i,1);a.push(el);" +
                "if(a.length>6)a.shift();return Reflect.apply(t,el,args)}})})()"
        // 2 = playing with sound, 1 = has an embedded player (another site's frame, can't look inside), 0 = nothing.
        const val PLAYING_JS =
            "(function(){var l=[].slice.call(document.querySelectorAll('video,audio')).concat(window.__hhPlayed||[]);" +
                "if(l.some(function(m){return !m.paused&&!m.ended&&!m.muted}))return 2;" +
                "return [].some.call(document.querySelectorAll('iframe'),function(f){return f.offsetWidth>200&&f.offsetHeight>100&&" +
                "(f.hasAttribute('allowfullscreen')||/autoplay|fullscreen/.test(f.getAttribute('allow')||''))})?1:0})()"
        const val UNHIDE_JS = "(function(){var s=document.getElementById('hh-cosmetic');if(s)s.remove()})()"
        val YOUTUBE_ORIGINS = setOf(
            "https://youtube.com",
            "https://*.youtube.com",
            "https://*.youtube-nocookie.com",
        )
    }
}
