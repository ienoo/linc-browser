package com.doing.browser

import android.Manifest
import android.app.Activity
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebSettingsCompat
import com.doing.browser.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * 单 Activity 浏览器。
 *
 * 设计上刻意保持极简：
 *  - 启动链路只有 onCreate -> 地址栏 + WebView，中间没有任何广告位，所以不存在开屏广告；
 *  - 不引入任何广告/推荐/统计 SDK，所以不存在开屏摇一摇；
 *  - 所有「离开浏览器去开别的 App」的动作都必须过 handleNavigation 这一关。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    /** 扫一扫返回的结果；放在字段位置，保证在 onCreate 之前完成注册 */
    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val text = result.data?.getStringExtra(ScanActivity.EXTRA_RESULT)
                if (!text.isNullOrBlank()) handleScanResult(text)
            }
        }

    /** 下载要落数据库，放后台线程；没授权通知权限也照常下载，只是看不到进度条 */
    private val downloadPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /**
     * 网页「选择文件」的回调。
     *
     * WebView 只给一次机会：拿到回调后必须回一次 onReceiveValue（回 null 也算），
     * 否则这个页面的上传按钮会永久卡死。
     */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    /** 拍照上传时相机写入的目标；部分相机不返回 data，靠它兜底 */
    private var captureUri: Uri? = null

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback
            fileChooserCallback = null
            if (callback != null) {
                val data = result.data
                val picked: Array<Uri>? = when {
                    result.resultCode != Activity.RESULT_OK -> null
                    data?.clipData != null -> {
                        val clip = data.clipData!!
                        Array(clip.itemCount) { clip.getItemAt(it).uri }
                    }
                    data?.data != null -> arrayOf(data.data!!)
                    else -> captureUri?.let { arrayOf(it) }
                }
                callback.onReceiveValue(picked)
            }
            captureUri = null
        }

    /** 网页请求摄像头/麦克风：等系统权限回来，再决定放行还是拒绝 */
    private var pendingMediaRequest: PermissionRequest? = null
    private var pendingMediaKey: String? = null

    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            val request = pendingMediaRequest
            val key = pendingMediaKey
            pendingMediaRequest = null
            pendingMediaKey = null
            if (request == null) return@registerForActivityResult

            if (granted.isNotEmpty() && granted.values.all { it }) {
                if (key != null) prefs.edit().putString(key, PERM_ALLOW).apply()
                runCatching { request.grant(request.resources) }
            } else {
                runCatching { request.deny() }
                toast(R.string.media_permission_system_denied)
            }
        }

    /** 网页请求定位：站点级放行之后，还得过系统运行时权限这一关 */
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoKey: String? = null
    private var geoDialog: AlertDialog? = null

    private val geoPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            val key = pendingGeoKey
            pendingGeoKey = null
            // 精确被拒但给了「大致位置」也算可用，网页拿得到城市级定位
            if (granted.values.any { it }) {
                if (key != null) prefs.edit().putString(key, PERM_ALLOW).apply()
                finishGeoPrompt(true, true)
            } else {
                finishGeoPrompt(false, false)
                toast(R.string.geo_system_denied)
            }
        }

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "browser-io").apply { isDaemon = true }
    }
    /** 页面自己造 blob 下载时，由这个对象把字节接回来 */
    private lateinit var blobBridge: BlobBridge.Bridge

    /** 最后一次手指抬起的时间，用于区分「用户点的」和「脚本自己跳的」 */
    private var lastTouchUpAt = 0L

    /** document-start 注入是否可用；不支持时退回 onPageStarted 注入 */
    private var documentStartReady = false

    /** 当前页标题；onReceivedTitle 可能晚于 onPageFinished */
    private var pageTitle: String? = null

    private var blockedAutoJump = 0

    /** 网页视频全屏时，内核交过来的 SurfaceView */
    private var fullscreenView: View? = null

    /** 渲染进程崩溃后 WebView 已被销毁，onDestroy 不能再碰它 */
    private var webViewDestroyed = false

    /** 崩溃前正在看的页面，重建后接着打开 */
    private var restoreUrl: String? = null

    /** 当前显示的是哪个网址的错误页，用于去重 */
    private var errorPageUrl: String? = null
    private var errorPageShownAt = 0L

    /** 查找条是否展开；返回键要先关它，再退网页历史 */
    private var finding = false

    /** 上一次提交给内核的查找词，用来判断是「改词重查」还是「下一条」 */
    private var findQuery = ""

    /** 网页夜间是否开启；老内核要逐页补 CSS 反色 */
    private var nightEnabled = false
    private var nightCssFallback = false

    /** 等着用户裁决的证书错误；必须且只能结一次，否则那个请求会一直挂着 */
    private var pendingSslHandler: SslErrorHandler? = null

    /** 等着用户回话的 JS 弹窗；漏结会让页面脚本永久卡住 */
    private var pendingJsResult: JsResult? = null
    private var activeJsDialog: AlertDialog? = null

    /** 检查更新走的线程；同一时刻只允许一处在查，避免连点菜单发一串请求 */
    private var updateThread: Thread? = null

    /** 下载新版本的线程；离开页面时要能中断，否则半截 apk 会留在缓存里 */
    private var updateDownloadThread: Thread? = null
    private val updateUi = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView()
        applyNightMode(prefs.getBoolean(KEY_NIGHT, false))
        setupToolbar()
        setupFindBar()
        setupSwipeRefresh()
        setupBackNavigation()

        if (!openIncomingIntent(intent)) {
            // 渲染进程崩溃重建、或系统回收后恢复，接着打开原来的页面
            val resume = savedInstanceState?.getString(KEY_RESUME_URL)
            if (!resume.isNullOrBlank()) binding.webView.loadUrl(resume) else loadHome()
        }

        maybeCheckUpdateOnLaunch()
    }

    /**
     * 处理其他应用把链接、搜索词或分享文本送进来的情况。
     *
     * @return true 表示已经消费掉这个 Intent
     */
    private fun openIncomingIntent(intent: Intent?): Boolean {
        when (intent?.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return false
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
                // 外部应用只允许送网页链接进来，避免被 file://、javascript: 等 URI 利用
                if (scheme != "http" && scheme != "https") {
                    toast(R.string.toast_only_web_links)
                    return false
                }
                binding.webView.loadUrl(uri.toString())
                return true
            }

            Intent.ACTION_WEB_SEARCH -> {
                val query = intent.getStringExtra(SearchManager.QUERY)
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)
                if (query.isNullOrBlank()) return false
                binding.webView.loadUrl(searchUrl(query))
                return true
            }

            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (text.isNullOrBlank()) return false
                val url = extractUrl(text)
                if (url != null) {
                    binding.webView.loadUrl(url)
                } else {
                    binding.webView.loadUrl(searchUrl(text))
                }
                return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------- WebView

    private fun setupWebView() {
        val web = binding.webView

        with(web.settings) {
            javaScriptEnabled = prefs.getBoolean(KEY_JS_ENABLED, true)
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgentString + " " + UA_SUFFIX
        }

        web.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean = handleNavigation(request.url, request.hasGesture())

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                pageTitle = null
                if (url != errorPageUrl) errorPageUrl = null
                syncAddressBar(url)
                // 老 WebView 不支持 document-start 注入时的兜底
                if (!documentStartReady) {
                    view.evaluateJavascript(JsInjector.DOCUMENT_START, null)
                    view.evaluateJavascript(BlobBridge.JS, null)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                syncAddressBar(url)
                pageTitle = view.title?.takeIf { it.isNotBlank() } ?: pageTitle
                HistoryStore.record(this@MainActivity, url, pageTitle)
                updateNavState()
                binding.swipeRefresh.isRefreshing = false
                // 首页宫格的内容来自本机书签，页面画完后灌进去
                if (url != null && url.startsWith(HOME_URL)) pushBookmarks()
                // 老内核没有算法暗化，逐页补一次反色样式
                if (nightEnabled && nightCssFallback) evaluateNightCss(true)
            }

            /** 主框架没打开：换成自己画的错误页，别让用户对着 net::ERR_xxx 发愣 */
            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                val failed = request.url?.toString() ?: return
                if (failed.startsWith("linc-action:")) return
                binding.swipeRefresh.isRefreshing = false
                // 回调里直接 load 会被内核吞掉，挪到下一帧
                view.post { showErrorPage(view, failed, error.errorCode) }
            }

            /**
             * 证书有问题。
             *
             * 默认行为是静默取消：用户只会看到一个打不开的页面，不知道是证书过期还是被劫持。
             * 这里把原因说清楚，默认也让用户退回去 —— 「继续」只是给自建服务用旧证书的情形留条路。
             */
            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError
            ) {
                binding.swipeRefresh.isRefreshing = false
                if (isFinishing || isDestroyed) {
                    runCatching { handler.cancel() }
                    return
                }
                // 同时只处理一个证书错误，旧的先结掉
                pendingSslHandler?.let { runCatching { it.cancel() } }
                pendingSslHandler = handler

                val host = error.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()
                val reason = when (error.primaryError) {
                    SslError.SSL_EXPIRED -> R.string.ssl_reason_expired
                    SslError.SSL_IDMISMATCH -> R.string.ssl_reason_mismatch
                    SslError.SSL_UNTRUSTED -> R.string.ssl_reason_untrusted
                    SslError.SSL_DATE_INVALID -> R.string.ssl_reason_date_invalid
                    SslError.SSL_NOTYETVALID -> R.string.ssl_reason_not_yet_valid
                    else -> R.string.ssl_reason_generic
                }

                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(R.string.ssl_title)
                    .setMessage(
                        getString(
                            R.string.ssl_message,
                            host.ifBlank { getString(R.string.ssl_unknown_host) },
                            getString(reason)
                        )
                    )
                    .setPositiveButton(R.string.ssl_cancel) { _, _ ->
                        rejectSsl(view, handler, error)
                    }
                    .setNegativeButton(R.string.ssl_proceed) { _, _ ->
                        pendingSslHandler = null
                        runCatching { handler.proceed() }
                    }
                    .setOnCancelListener {
                        rejectSsl(view, handler, error)
                    }
                    .show()
            }

            /**
             * 渲染进程被系统回收（页面太重、内存不足）。
             *
             * 不接管的话整个浏览器会跟着闪退；接管后重建 Activity，接着打开原页面。
             */
            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                restoreUrl = view.url
                webViewDestroyed = true
                (view.parent as? ViewGroup)?.removeView(view)
                runCatching { view.destroy() }
                toast(R.string.renderer_gone)
                recreate()
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                pageTitle = title
                HistoryStore.updateTitle(this@MainActivity, view.url, title)
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progress.progress = newProgress
                binding.progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
            }

            // 不开新窗口：target=_blank 一律在当前页面打开，避免页面偷偷开后台窗口
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message
            ): Boolean = false

            // 网页里点「上传图片 / 选择文件」
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                // 上一回调还没消费就来了新的：先把旧的结掉，避免悬挂
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = callback
                captureUri = null
                return try {
                    fileChooserLauncher.launch(buildFileChooserIntent(params))
                    true
                } catch (e: Exception) {
                    // 回 false 之前也要结掉回调，否则页面永远等在那里
                    fileChooserCallback = null
                    runCatching { callback.onReceiveValue(null) }
                    toast(R.string.file_chooser_unavailable)
                    false
                }
            }

            // 网页要摄像头 / 麦克风（扫码、语音输入、视频通话）
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { askMediaPermission(request) }
            }

            // 网页要定位（地图、找店、外卖、附近的人）
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback
            ) {
                runOnUiThread { askGeolocation(origin, callback) }
            }

            // 页面已经离开：弹窗收掉，回调结掉，别让脚本一直等
            override fun onGeolocationPermissionsHidePrompt() {
                runOnUiThread { hideGeoPrompt() }
            }

            // 网页视频全屏
            override fun onShowCustomView(
                view: View,
                callback: WebChromeClient.CustomViewCallback
            ) {
                if (fullscreenView != null) {
                    // 已经有一个全屏了，后来的这个直接退掉，避免互相顶
                    callback.onCustomViewHidden()
                    return
                }
                fullscreenView = view
                binding.fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                binding.fullscreenContainer.visibility = View.VISIBLE
                setSystemBarsHidden(true)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }

            // 网页弹窗：alert / confirm / prompt
            override fun onJsAlert(
                view: WebView,
                url: String?,
                message: String?,
                result: JsResult
            ): Boolean = handleJsDialog(
                url, message.orEmpty(), null, result, confirmable = false, editable = false
            )

            override fun onJsConfirm(
                view: WebView,
                url: String?,
                message: String?,
                result: JsResult
            ): Boolean = handleJsDialog(
                url, message.orEmpty(), null, result, confirmable = true, editable = false
            )

            override fun onJsPrompt(
                view: WebView,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult
            ): Boolean = handleJsDialog(
                url, message.orEmpty(), defaultValue, result, confirmable = true, editable = true
            )
        }

        // 下载：内核接不住的 blob:/data: 交给页面桥，其余交给自研下载服务
        web.setDownloadListener { url, _, contentDisposition, mimeType, contentLength ->
            handleDownload(url, contentDisposition, mimeType, contentLength)
        }

        // 页内查找的命中计数
        web.setFindListener { active, total, _ -> updateFindCount(active, total) }

        blobBridge = BlobBridge.Bridge(
            context = this,
            referer = { binding.webView.url.orEmpty() },
            onMessage = { message ->
                if (!isFinishing && !isDestroyed) toast(message)
            }
        )
        web.addJavascriptInterface(blobBridge, BLOB_INTERFACE)
        web.addJavascriptInterface(HomeBridge(), HOME_INTERFACE)

        // 长按：图片给保存菜单，普通链接给打开/复制/分享菜单；其余交回 WebView（选字等）
        web.setOnLongClickListener { view ->
            val hit = (view as WebView).hitTestResult
            when (hit.type) {
                WebView.HitTestResult.IMAGE_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    hit.extra?.let { showImageMenu(it) }
                    true
                }
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    hit.extra?.let { showLinkMenu(it) }
                    true
                }
                else -> false
            }
        }

        documentStartReady = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (documentStartReady) {
            WebViewCompat.addDocumentStartJavaScript(web, JsInjector.DOCUMENT_START, setOf("*"))
            WebViewCompat.addDocumentStartJavaScript(web, BlobBridge.JS, setOf("*"))
        }
    }

    /**
     * 所有跳转的总闸门。
     *
     * @param hasGesture WebView 自己判断的「这次跳转是否由用户手势触发」
     * @return true 表示拦下，false 表示放行
     */
    private fun handleNavigation(uri: Uri, hasGesture: Boolean): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false

        // 错误页上的按钮：不是真链接，别走「唤起外部应用」那一套
        if (scheme == "linc-action") {
            handleErrorAction(uri)
            return true
        }

        // 页面内部导航，正常放行
        if (scheme == "about" || scheme == "data" || scheme == "blob" || scheme == "javascript") {
            return false
        }

        val userIntent = hasGesture ||
            (System.currentTimeMillis() - lastTouchUpAt < TOUCH_WINDOW_MS)

        if (scheme == "http" || scheme == "https") {
            // http(s) 的脚本跳转一律放行。
            // 登录重定向、SPA 路由、支付回跳全走这条路，拦了会把正常网站搞坏；
            // 真正要挡的是下面那些非 http 的 scheme —— 那才是「打开别的软件」。
            return false
        }

        // 从这里往下，都是要离开浏览器、去唤起别的 App
        if (!userIntent) {
            // 脚本自己跳的：直接掐，不弹窗打扰
            blockedAutoJump++
            toast(getString(R.string.toast_blocked_jump, blockedAutoJump))
            return true
        }

        // 用户点的：问一次，选择记住
        confirmOpenExternal(uri)
        return true
    }

    private fun confirmOpenExternal(uri: Uri) {
        val key = permissionKey(uri)
        when (prefs.getString(key, null)) {
            PERM_ALLOW -> {
                openExternal(uri)
                return
            }
            PERM_DENY -> return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_external_title)
            .setMessage(externalLabel(uri))
            .setPositiveButton(R.string.dialog_allow) { _, _ ->
                prefs.edit().putString(key, PERM_ALLOW).apply()
                openExternal(uri)
            }
            .setNegativeButton(R.string.dialog_deny) { _, _ ->
                prefs.edit().putString(key, PERM_DENY).apply()
            }
            .show()
    }

    private fun openExternal(uri: Uri) {
        try {
            val target = if ("intent".equals(uri.scheme, ignoreCase = true)) {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }.apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(target)
        } catch (e: Exception) {
            toast(getString(R.string.toast_no_app))
        }
    }

    // ---------------------------------------------------------------- 工具栏

    private fun setupToolbar() {
        binding.btnBack.setOnClickListener {
            if (webViewDestroyed) return@setOnClickListener
            if (binding.webView.canGoBack()) binding.webView.goBack()
        }
        binding.btnReload.setOnClickListener {
            if (webViewDestroyed) return@setOnClickListener
            binding.webView.reload()
        }
        binding.btnScan.setOnClickListener { startScan() }
        binding.btnMenu.setOnClickListener { showMenu(it) }

        binding.urlBar.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submitAddress(binding.urlBar.text.toString())
                true
            } else {
                false
            }
        }

        binding.urlBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) binding.urlBar.selectAll()
        }

        updateNavState()
    }

    private fun submitAddress(input: String) {
        if (webViewDestroyed) return
        val text = input.trim()
        if (text.isEmpty()) return
        hideKeyboard()
        binding.urlBar.clearFocus()
        binding.webView.loadUrl(toUrl(text))
    }

    // ---------------------------------------------------------------- 网页能力

    /**
     * 用户选了「返回」：结掉这次请求。
     *
     * 光 cancel 会留下一个白屏，所以主文档失败时顺手换成自己的错误页；
     * 子资源（图片、脚本）证书坏了不能把本来好好的页面顶掉，所以要比一下是不是同一个地址。
     */
    private fun rejectSsl(view: WebView, handler: SslErrorHandler, error: SslError) {
        pendingSslHandler = null
        runCatching { handler.cancel() }
        val failed = error.url ?: return
        val current = binding.webView.url ?: return
        if (failed.substringBefore('#') == current.substringBefore('#')) {
            view.post { showErrorPage(view, failed, ERROR_SSL) }
        }
    }

    /**
     * 网页里 alert / confirm / prompt 的落点。
     *
     * 内核自己也会弹，但标题是「网页位于 xxx 的内容」，样式和这个浏览器不搭，而且没有「别再弹了」
     * 的出口 —— 广告页能连着弹十几个。这里统一成 Material 弹窗，勾上「这个网站不再弹窗」之后
     * 按浏览器惯例直接回：alert 放行、confirm 返回 false、prompt 返回 null。
     */
    private fun handleJsDialog(
        url: String?,
        message: String,
        defaultValue: String?,
        result: JsResult,
        confirmable: Boolean,
        editable: Boolean
    ): Boolean {
        if (isFinishing || isDestroyed) {
            runCatching { result.cancel() }
            return true
        }

        // 上一个还没结就来了新的：先结掉，否则前一个页面的脚本永远等在那里
        pendingJsResult?.let { runCatching { it.cancel() } }
        pendingJsResult = result

        // 上一轮的弹窗收掉，屏幕上不叠框
        activeJsDialog?.let { runCatching { it.dismiss() } }
        activeJsDialog = null

        val key = jsMuteKey(url)
        if (prefs.getBoolean(key, false)) {
            pendingJsResult = null
            // 屏蔽后不能把脚本卡住：alert 当已读，confirm / prompt 当用户拒绝
            runCatching { if (confirmable || editable) result.cancel() else result.confirm() }
            return true
        }

        val content = layoutInflater.inflate(R.layout.dialog_js, null)
        content.findViewById<TextView>(R.id.jsMessage).text = message

        // ScrollView 不认 android:maxHeight，量完再夹：消息太长时弹窗不顶出屏幕
        val scroller = content.findViewById<ScrollView>(R.id.jsScroll)
        scroller.post {
            val max = (240 * resources.displayMetrics.density).toInt()
            if (scroller.height > max) {
                scroller.layoutParams = scroller.layoutParams.apply { height = max }
            }
        }

        val input = content.findViewById<EditText>(R.id.jsInput)
        if (editable) {
            input.visibility = View.VISIBLE
            input.setText(defaultValue.orEmpty())
            input.setSelection(input.text.length)
        }
        val mute = content.findViewById<CheckBox>(R.id.jsMute)

        // 一次弹窗只允许结一次；重复结会让内核抛 "result already used"
        var settled = false
        fun settle(ok: Boolean, text: String?) {
            if (settled) return
            settled = true
            if (pendingJsResult === result) pendingJsResult = null
            if (mute.isChecked) {
                prefs.edit().putBoolean(key, true).apply()
                toast(R.string.js_dialog_muted)
            }
            runCatching {
                when {
                    !ok -> result.cancel()
                    editable && result is JsPromptResult -> result.confirm(text.orEmpty())
                    else -> result.confirm()
                }
            }
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(jsHostLabel(url))
            .setView(content)
            .setPositiveButton(
                if (editable) R.string.js_dialog_prompt
                else if (confirmable) R.string.js_dialog_confirm
                else R.string.js_dialog_ok
            ) { _, _ -> settle(true, if (editable) input.text.toString() else null) }
            .setOnCancelListener { settle(false, null) }

        // alert 只有一个「知道了」；confirm / prompt 才给取消
        if (confirmable || editable) {
            builder.setNegativeButton(R.string.cancel) { _, _ -> settle(false, null) }
        }
        builder.show().also { activeJsDialog = it }
        return true
    }

    /** 弹窗标题用页面域名，让用户知道是谁在说话 */
    private fun jsHostLabel(url: String?): String {
        val host = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
        return host?.takeIf { it.isNotBlank() } ?: getString(R.string.js_dialog_title)
    }

    /** 按站点记住「不再弹窗」，与跳转权限、媒体权限各用各的前缀 */
    private fun jsMuteKey(url: String?): String {
        val host = url?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()
        return JS_MUTE_PREFIX + host.lowercase(Locale.ROOT)
    }

    /**
     * 网页「上传文件」的选择面板。
     *
     * 普通情况交给系统文件选择器；网页要求拍照时，把相机和文件选择并排放进同一个面板，
     * 让用户自己决定是拍一张还是从相册挑，而不是只给相机。
     */
    private fun buildFileChooserIntent(params: WebChromeClient.FileChooserParams): Intent {
        val pick = params.createIntent()
        if (!params.isCaptureEnabled) return pick

        val acceptsImage = params.acceptTypes.isEmpty() ||
            params.acceptTypes.any { it.startsWith("image/") || it == "*/*" }
        if (!acceptsImage) return pick

        val target = createCaptureUri() ?: return pick
        val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, target)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // 有些 ROM 只认 clipData 里带的授权
            clipData = ClipData.newRawUri("capture", target)
        }
        return Intent.createChooser(pick, getString(R.string.file_chooser_title)).apply {
            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
        }
    }

    /** 相机拍照的落点；走 FileProvider，不暴露 file:// 路径 */
    private fun createCaptureUri(): Uri? = try {
        val dir = File(cacheDir, "capture").apply { mkdirs() }
        val file = File(dir, "capture_" + System.currentTimeMillis() + ".jpg")
        FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            .also { captureUri = it }
    } catch (e: Exception) {
        null
    }

    /**
     * 网页要摄像头 / 麦克风时的总闸门。
     *
     * 两步走：先问用户「这个网站要不要放行」，再向系统要运行时权限。
     * 站点选择会被记住，和「打开外部应用」共用同一套偏好键前缀。
     */
    private fun askMediaPermission(request: PermissionRequest) {
        val resources = request.resources
        val wantsVideo = resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        val wantsAudio = resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (!wantsVideo && !wantsAudio) {
            runCatching { request.deny() }
            return
        }

        // 同一时刻只处理一个；旧的必须结掉，否则那个网页的请求会一直挂着
        pendingMediaRequest?.let { runCatching { it.deny() } }
        pendingMediaRequest = null
        pendingMediaKey = null

        // 只给真正的网页授予设备权限；本地资产页、注入页面一律不给
        val origin = request.origin
        val originScheme = origin?.scheme?.lowercase(Locale.ROOT)
        if (originScheme != "http" && originScheme != "https") {
            runCatching { request.deny() }
            return
        }

        val key = MEDIA_PERM_PREFIX + (origin?.toString() ?: "unknown").lowercase(Locale.ROOT)

        when (prefs.getString(key, null)) {
            PERM_ALLOW -> {
                grantMedia(request, wantsVideo, wantsAudio, key)
                return
            }
            PERM_DENY -> {
                runCatching { request.deny() }
                return
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.media_permission_title)
            .setMessage(
                getString(
                    R.string.media_permission_message,
                    originLabel(origin),
                    mediaLabel(wantsVideo, wantsAudio)
                )
            )
            .setPositiveButton(R.string.dialog_allow) { _, _ ->
                grantMedia(request, wantsVideo, wantsAudio, key)
            }
            .setNegativeButton(R.string.dialog_deny) { _, _ ->
                prefs.edit().putString(key, PERM_DENY).apply()
                runCatching { request.deny() }
            }
            .setOnCancelListener { runCatching { request.deny() } }
            .show()
    }

    private fun grantMedia(
        request: PermissionRequest,
        wantsVideo: Boolean,
        wantsAudio: Boolean,
        key: String
    ) {
        val needed = mutableListOf<String>()
        if (wantsVideo) needed += Manifest.permission.CAMERA
        if (wantsAudio) needed += Manifest.permission.RECORD_AUDIO
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            prefs.edit().putString(key, PERM_ALLOW).apply()
            runCatching { request.grant(request.resources) }
            return
        }

        pendingMediaRequest = request
        pendingMediaKey = key
        runCatching { mediaPermissionLauncher.launch(missing.toTypedArray()) }
    }

    private fun mediaLabel(video: Boolean, audio: Boolean): String = when {
        video && audio -> getString(R.string.media_permission_both)
        audio -> getString(R.string.media_permission_mic)
        else -> getString(R.string.media_permission_camera)
    }

    private fun originLabel(origin: Uri?): String {
        val host = origin?.host
        return if (host.isNullOrBlank()) {
            getString(R.string.media_permission_unknown_origin)
        } else {
            host
        }
    }

    // ---------------------------------------------------------------- 定位

    /**
     * 网页要定位。
     *
     * 两级走：先问站点（记住选择，和摄像头一套思路但用独立前缀），再要系统权限。
     * 回调必须且只能结一次 —— 漏结的话网页的 getCurrentPosition 既不成功也不失败，一直挂着。
     */
    private fun askGeolocation(origin: String?, callback: GeolocationPermissions.Callback) {
        if (isFinishing || isDestroyed) {
            runCatching { callback.invoke(origin, false, false) }
            return
        }

        // 上一个还没结就来了新的：旧的按拒绝结掉，避免两个页面互相等
        pendingGeoCallback?.let { runCatching { it.invoke(pendingGeoOrigin, false, false) } }
        pendingGeoCallback = callback
        pendingGeoOrigin = origin
        pendingGeoKey = null

        val uri = origin?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val scheme = uri?.scheme?.lowercase(Locale.ROOT)
        // 只给真正的网页；本地资产页、about:blank 的定位请求一律拒
        if (scheme != "http" && scheme != "https") {
            finishGeoPrompt(false, false)
            return
        }

        val key = GEO_PERM_PREFIX + origin.orEmpty().lowercase(Locale.ROOT)
        when (prefs.getString(key, null)) {
            PERM_ALLOW -> {
                requestGeoPermission(key)
                return
            }
            PERM_DENY -> {
                finishGeoPrompt(false, false)
                return
            }
        }

        geoDialog?.let { runCatching { it.dismiss() } }
        geoDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.geo_title)
            .setMessage(getString(R.string.geo_message, originLabel(uri)))
            .setPositiveButton(R.string.dialog_allow) { _, _ -> requestGeoPermission(key) }
            .setNegativeButton(R.string.dialog_deny) { _, _ ->
                prefs.edit().putString(key, PERM_DENY).apply()
                finishGeoPrompt(false, false)
            }
            .setOnCancelListener { finishGeoPrompt(false, false) }
            .show()
    }

    /** 站点放行了，再看系统给没给；给过就直接放行，没给过才弹系统框 */
    private fun requestGeoPermission(key: String) {
        val needed = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        val already = needed.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (already) {
            prefs.edit().putString(key, PERM_ALLOW).apply()
            finishGeoPrompt(true, true)
            return
        }

        pendingGeoKey = key
        try {
            geoPermissionLauncher.launch(needed)
        } catch (e: Exception) {
            pendingGeoKey = null
            finishGeoPrompt(false, false)
        }
    }

    /** 把结果交回给网页；retain 决定要不要让内核自己记住这次选择 */
    private fun finishGeoPrompt(allow: Boolean, retain: Boolean) {
        val callback = pendingGeoCallback ?: return
        val origin = pendingGeoOrigin
        pendingGeoCallback = null
        pendingGeoOrigin = null
        pendingGeoKey = null
        runCatching { callback.invoke(origin, allow, retain) }
    }

    /** 页面已经跳走：弹窗收掉，回调按拒绝结掉 */
    private fun hideGeoPrompt() {
        geoDialog?.let { dialog ->
            geoDialog = null
            runCatching { dialog.dismiss() }
        }
        finishGeoPrompt(false, false)
    }

    // ---------------------------------------------------------------- 视频全屏

    private fun setSystemBarsHidden(hidden: Boolean) {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hidden) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun exitFullscreen() {
        val view = fullscreenView ?: return
        fullscreenView = null
        binding.fullscreenContainer.removeView(view)
        binding.fullscreenContainer.visibility = View.GONE
        setSystemBarsHidden(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    // ---------------------------------------------------------------- 错误页

    private fun handleErrorAction(uri: Uri) {
        when (uri.host) {
            "retry" -> binding.webView.reload()
            "home" -> {
                restoreUrl = null
                loadHome()
            }
        }
    }

    /**
     * 主框架没打开时顶上来的一页。
     *
     * baseUrl 用原网址：这样工具栏的刷新会重新请求真网址，而不是刷这张错误页。
     */
    private fun showErrorPage(view: WebView, failedUrl: String, errorCode: Int) {
        if (isFinishing || isDestroyed || webViewDestroyed) return
        // 一次导航可能连报几个错：短时间内同一网址只画一次；
        // 但用户点「重试」后再失败要能重新画，所以只压 500ms
        val now = System.currentTimeMillis()
        if (errorPageUrl == failedUrl && now - errorPageShownAt < 500L) return
        errorPageUrl = failedUrl
        errorPageShownAt = now

        val baseUrl = if (failedUrl.startsWith("http://") || failedUrl.startsWith("https://")) {
            failedUrl
        } else {
            "about:blank"
        }
        val html = """
            <!doctype html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              html,body{margin:0;height:100%}
              body{display:flex;align-items:center;justify-content:center;padding:32px;
                   box-sizing:border-box;background:#F2F6F5;color:#26333A;
                   font-family:system-ui,-apple-system,"Segoe UI",sans-serif}
              .box{max-width:420px;width:100%;text-align:center}
              h1{font-size:19px;font-weight:500;margin:0 0 12px}
              p{font-size:14px;line-height:1.7;margin:0;color:#5A6A67}
              .url{font-size:12px;word-break:break-all;margin:14px 0 26px;color:#8C9A96}
              a{display:inline-block;text-decoration:none;font-size:14px;border-radius:22px;
                padding:11px 24px;margin:0 5px}
              .btn{background:#10B3A3;color:#04100E}
              .ghost{border:1px solid #CBD8D4;color:#26333A}
              @media (prefers-color-scheme:dark){
                body{background:#151A1C;color:#E4EAE8}
                p{color:#9BAAA6}
                .url{color:#7C8A86}
                .ghost{border-color:#394643;color:#E4EAE8}
              }
            </style></head><body><div class="box">
              <h1>${escapeHtml(getString(R.string.error_page_title))}</h1>
              <p>${escapeHtml(errorReason(errorCode))}</p>
              <div class="url">${escapeHtml(failedUrl)}</div>
              <a class="btn" href="linc-action://retry">${escapeHtml(getString(R.string.error_page_retry))}</a>
              <a class="ghost" href="linc-action://home">${escapeHtml(getString(R.string.error_page_home))}</a>
            </div></body></html>
        """.trimIndent()

        view.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
    }

    private fun errorReason(code: Int): String = when {
        // 证书问题优先说清楚：这时网络其实是通的，报「断网」会误导
        code == ERROR_SSL -> getString(R.string.error_reason_cert)
        !isNetworkAvailable() -> getString(R.string.error_reason_offline)
        code == WebViewClient.ERROR_HOST_LOOKUP -> getString(R.string.error_reason_host)
        code == WebViewClient.ERROR_TIMEOUT -> getString(R.string.error_reason_timeout)
        code == WebViewClient.ERROR_CONNECT -> getString(R.string.error_reason_connect)
        else -> getString(R.string.error_reason_generic)
    }

    private fun isNetworkAvailable(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return true
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    // ---------------------------------------------------------------- 扫一扫

    private fun startScan() {
        hideKeyboard()
        binding.urlBar.clearFocus()
        scanLauncher.launch(Intent(this, ScanActivity::class.java))
    }

    /**
     * 扫码结果分两种：网页链接直接打开；其它内容（纯文本、WIFI 配置、付款串等）
     * 一律不自动跳转，先让用户看着办。这样扫码不会变成新的「自动打开别的 App」的入口。
     */
    private fun handleScanResult(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return

        val url = scannedUrl(text)
        if (url != null) {
            binding.webView.loadUrl(url)
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.scan_result_title)
            .setMessage(if (text.length > 600) text.take(600) + "…" else text)
            .setPositiveButton(R.string.scan_search) { _, _ ->
                binding.webView.loadUrl(searchUrl(text))
            }
            .setNeutralButton(R.string.scan_copy) { _, _ -> copyToClipboard(text) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 只认 http(s)，以及像域名的裸链接；其它 scheme 不碰 */
    private fun scannedUrl(text: String): String? {
        val lower = text.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://")) return text
        val bare = text.substringBefore(' ').trim()
        return if (BARE_URL.matches(bare)) "https://$bare" else null
    }

    private fun copyToClipboard(text: String) {
        val manager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.scan_clipboard_label), text)
        )
        // Android 13 起系统自己会弹「已复制」，不必重复提示
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast(getString(R.string.scan_copied))
        }
    }

    // ---------------------------------------------------------------- 下载

    /**
     * 网页里所有下载需求的总入口。
     *
     * 分三种：
     *  - `http(s)`：正常走下载服务，支持暂停和续传；
     *  - `data:`：内容是内联在 URL 里的，直接解码落盘；
     *  - `blob:`：内核不会把 URL 给到这里（内容在页面内存里），
     *    实际由 [BlobBridge] 在脚本层接走，这里只做兜底提示。
     */
    private fun handleDownload(
        url: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long
    ) {
        if (url.isNullOrBlank()) return
        val referer = binding.webView.url.orEmpty()
        val lower = url.lowercase(Locale.ROOT)

        when {
            lower.startsWith("blob:") -> toast(R.string.download_blob_failed)

            lower.startsWith("data:") -> saveDataUrl(url, referer)

            lower.startsWith("http://") || lower.startsWith("https://") -> {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                startHttpDownload(url, name, resolveMime(mimeType, name), contentLength, referer)
            }

            else -> Unit
        }
    }

    /**
     * MIME 兜底。
     *
     * 很多服务器只给 `application/octet-stream` 或者干脆不给，
     * 这时按扩展名反推——不然文件会被存成 .bin，装也装不了、开也开不开。
     */
    private fun resolveMime(given: String?, fileName: String): String {
        if (!given.isNullOrBlank() && !given.equals("application/octet-stream", true)) {
            return given
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return given?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    }

    private fun startHttpDownload(
        url: String,
        fileName: String,
        mime: String,
        contentLength: Long,
        referer: String
    ) {
        ensureNotificationPermission()
        io.execute {
            val id = DownloadStore.create(this, url, fileName, mime, contentLength, referer)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (id > 0L) {
                    toast(getString(R.string.download_started, fileName))
                    DownloadService.start(this, id)
                } else {
                    toast(R.string.download_error_unknown)
                }
            }
        }
    }

    private fun saveDataUrl(url: String, referer: String) {
        ensureNotificationPermission()
        io.execute {
            val saved = try {
                val comma = url.indexOf(',')
                if (comma < 0) {
                    null
                } else {
                    val head = url.substring(5, comma)
                    val isBase64 = head.contains("base64", true)
                    val mime = head.substringBefore(';').ifBlank { "text/plain" }
                    val payload = url.substring(comma + 1)
                    val bytes = if (isBase64) {
                        Base64.decode(payload, Base64.DEFAULT)
                    } else {
                        Uri.decode(payload).toByteArray(Charsets.UTF_8)
                    }
                    BlobBridge.saveBytes(this, "data-url", mime, bytes, referer)
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (saved != null) {
                    toast(getString(R.string.download_blob_saved, saved))
                } else {
                    toast(R.string.download_blob_failed)
                }
            }
        }
    }

    private fun showImageMenu(imageUrl: String) {
        if (!imageUrl.startsWith("http://") && !imageUrl.startsWith("https://")) {
            toast(R.string.download_error_http_unsupported)
            return
        }
        val options = arrayOf(
            getString(R.string.image_menu_save),
            getString(R.string.image_menu_copy)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.image_menu_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val name = URLUtil.guessFileName(imageUrl, null, null)
                        startHttpDownload(
                            imageUrl,
                            name,
                            resolveMime(null, name),
                            -1L,
                            binding.webView.url.orEmpty()
                        )
                    }
                    1 -> copyToClipboard(imageUrl)
                }
            }
            .show()
    }

    /** 长按链接：打开 / 复制 / 分享 / 加书签 */
    private fun showLinkMenu(linkUrl: String) {
        if (!linkUrl.startsWith("http://") && !linkUrl.startsWith("https://")) {
            toast(R.string.download_error_http_unsupported)
            return
        }
        val options = arrayOf(
            getString(R.string.link_menu_open),
            getString(R.string.link_menu_copy),
            getString(R.string.link_menu_share),
            getString(R.string.menu_bookmark)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.link_menu_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> binding.webView.loadUrl(linkUrl)
                    1 -> copyToClipboard(linkUrl)
                    2 -> shareUrl(linkUrl, pageTitle)
                    3 -> addBookmark(linkUrl, pageTitle)
                }
            }
            .show()
    }

    // ---------------------------------------------------------------- 分享 / 书签

    private fun shareUrl(url: String?, title: String?) {
        val target = url?.takeIf { it.isNotBlank() } ?: return
        val text = buildString {
            if (!title.isNullOrBlank() && title != target) {
                append(title)
                append('\n')
            }
            append(target)
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            putExtra(Intent.EXTRA_SUBJECT, title ?: target)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.share_chooser_title)))
        } catch (e: Exception) {
            toast(R.string.toast_share_failed)
        }
    }

    /** 把当前页（或长按的链接）加进首页宫格 */
    private fun addBookmark(url: String?, title: String?) {
        val target = url ?: binding.webView.url
        if (target.isNullOrBlank() ||
            (!target.startsWith("http://") && !target.startsWith("https://"))
        ) {
            toast(R.string.toast_bookmark_invalid)
            return
        }
        val label = title ?: pageTitle ?: binding.webView.title ?: target
        io.execute {
            val result = BookmarkStore.add(this, target, label)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    BookmarkStore.AddResult.ADDED -> {
                        toast(R.string.toast_bookmark_added)
                        pushBookmarks()
                    }
                    BookmarkStore.AddResult.EXISTS -> toast(R.string.toast_bookmark_exists)
                    BookmarkStore.AddResult.FULL ->
                        toast(getString(R.string.toast_bookmark_full, BookmarkStore.MAX_ENTRIES))
                    BookmarkStore.AddResult.INVALID -> toast(R.string.toast_bookmark_invalid)
                }
            }
        }
    }

    /** 首页读的是本机书签，画完页面后灌一次数据 */
    private fun pushBookmarks() {
        if (webViewDestroyed) return
        io.execute {
            val entries = BookmarkStore.load(this)
            val array = JSONArray()
            entries.forEach { entry ->
                array.put(
                    JSONObject().apply {
                        put("id", entry.id)
                        put("url", entry.url)
                        put("title", entry.title)
                    }
                )
            }
            val js = "window.LincBookmarks && window.LincBookmarks($array)"
            runOnUiThread {
                if (isFinishing || isDestroyed || webViewDestroyed) return@runOnUiThread
                binding.webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun isHomePage(): Boolean =
        binding.webView.url?.startsWith(HOME_URL) == true

    /**
     * 首页专用脚本桥。
     *
     * addJavascriptInterface 是全局注册的：任何网页都能调到这些方法，
     * 所以每个入口都先确认当前页面就是首页，不是就静默忽略。
     *
     * 桥方法跑在内核的 JavaBridge 线程，碰 WebView 的一切操作都挪回主线程。
     */
    private inner class HomeBridge {

        @JavascriptInterface
        fun removeBookmark(id: Long) {
            runOnUiThread {
                if (isFinishing || isDestroyed || !isHomePage()) return@runOnUiThread
                io.execute {
                    val target = BookmarkStore.load(this@MainActivity)
                        .firstOrNull { it.id == id } ?: return@execute
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle(R.string.bookmark_remove_title)
                            .setMessage(
                                getString(R.string.bookmark_remove_message, target.title)
                            )
                            .setPositiveButton(R.string.bookmark_remove_ok) { _, _ ->
                                BookmarkStore.remove(this@MainActivity, id)
                                pushBookmarks()
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun addHint() {
            runOnUiThread {
                if (isFinishing || isDestroyed || !isHomePage()) return@runOnUiThread
                toast(R.string.bookmark_add_hint)
            }
        }
    }

    // ---------------------------------------------------------------- 页内查找

    private fun setupFindBar() {
        binding.btnFindClose.setOnClickListener { hideFindBar() }
        binding.btnFindNext.setOnClickListener { binding.webView.findNext(true) }
        binding.btnFindPrev.setOnClickListener { binding.webView.findNext(false) }
        binding.findInput.doAfterTextChanged { text ->
            val query = text?.toString().orEmpty()
            if (webViewDestroyed) return@doAfterTextChanged
            if (query.isEmpty()) {
                findQuery = ""
                binding.webView.clearMatches()
                binding.findCount.visibility = View.GONE
            } else if (query != findQuery) {
                findQuery = query
                binding.webView.findAllAsync(query)
            }
        }
    }

    private fun showFindBar() {
        if (webViewDestroyed) return
        finding = true
        binding.findBar.visibility = View.VISIBLE
        binding.findInput.requestFocus()
        binding.findInput.selectAll()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(binding.findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideFindBar() {
        finding = false
        findQuery = ""
        binding.findInput.setText("")
        binding.findBar.visibility = View.GONE
        binding.findCount.visibility = View.GONE
        if (!webViewDestroyed) binding.webView.clearMatches()
        hideKeyboard()
    }

    private fun updateFindCount(active: Int, total: Int) {
        if (!finding) return
        binding.findCount.visibility = if (total > 0 || findQuery.isNotEmpty()) {
            View.VISIBLE
        } else {
            View.GONE
        }
        binding.findCount.text = if (total <= 0) {
            getString(R.string.find_no_match)
        } else {
            getString(R.string.find_matches, active.coerceAtLeast(1), total)
        }
    }

    // ---------------------------------------------------------------- 下拉刷新 / 夜间

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            if (webViewDestroyed) {
                binding.swipeRefresh.isRefreshing = false
            } else {
                binding.webView.reload()
            }
        }
        // 下拉时不要把整块白色拉到工具栏上，进度条离远一点更好看
        binding.swipeRefresh.setProgressViewOffset(false, 0, 24)
    }

    /**
     * 网页夜间压暗。
     *
     * 只是把网页内容压暗，不改用户看的内容；图片由内核按策略保留原样。
     * 系统组件够新时交给 WebView 自己做（算法暗化），太老的才退回 CSS 反色。
     */
    private fun applyNightMode(enabled: Boolean) {
        nightEnabled = enabled
        nightCssFallback = false
        if (webViewDestroyed) return

        val settings = binding.webView.settings
        // FORCE_DARK 是「强制压暗」，和系统主题无关；ALGORITHMIC_DARKENING 只在
        // App 自身是暗色主题时才生效，用户手动开关会失灵，所以这里仍用前者
        @Suppress("DEPRECATION")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(
                settings,
                if (enabled) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
            )
            runCatching {
                WebSettingsCompat.setForceDarkStrategy(
                    settings,
                    WebSettingsCompat.DARK_STRATEGY_USER_AGENT_DARKENING_ONLY
                )
            }
        } else {
            // 内核太老，只能靠 CSS 反色
            nightCssFallback = true
            evaluateNightCss(enabled)
        }
    }

    private fun toggleNight() {
        val next = !nightEnabled
        prefs.edit().putBoolean(KEY_NIGHT, next).apply()
        applyNightMode(next)
        binding.webView.reload()
        toast(if (next) R.string.toast_night_on else R.string.toast_night_off)
    }

    private fun evaluateNightCss(on: Boolean) {
        if (webViewDestroyed) return
        binding.webView.evaluateJavascript(if (on) NIGHT_CSS_ON else NIGHT_CSS_OFF, null)
    }

    /** Android 13 起通知要单独授权；不给也能下载，只是通知栏看不到进度 */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching { downloadPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    /**
     * 判断输入的是网址还是搜索词。
     * 含点且没有空格、或者带协议头，就当网址；其余一律交给搜索引擎。
     */
    private fun toUrl(text: String): String {
        val lower = text.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("file://")) {
            return text
        }
        val looksLikeHost = !text.contains(' ') && (text.contains('.') || text.contains(':'))
        return if (looksLikeHost) "https://$text" else searchUrl(text)
    }

    private fun searchUrl(query: String): String =
        SEARCH_URL + URLEncoder.encode(query, "UTF-8")

    /** 分享文本里通常带标题和链接，优先把链接抽出来 */
    private fun extractUrl(text: String): String? {
        val matched = URL_PATTERN.find(text)?.value ?: return null
        return matched.trimEnd(
            '.', ',', ';', ':', ')', ']', '}',
            '，', '。', '；', '：', '）', '】', '》'
        )
    }

    private fun syncAddressBar(url: String?) {
        if (binding.urlBar.hasFocus()) return
        val display = when {
            url == null -> ""
            url.startsWith("file:///android_asset/") -> ""
            else -> url
        }
        binding.urlBar.setText(display)
        binding.urlBar.setSelection(display.length)
    }

    private fun updateNavState() {
        val canGoBack = binding.webView.canGoBack()
        binding.btnBack.isEnabled = canGoBack
        binding.btnBack.alpha = if (canGoBack) 1f else 0.35f
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menuInflater.inflate(R.menu.main, menu)
            menu.findItem(R.id.action_js)?.isChecked =
                binding.webView.settings.javaScriptEnabled
            menu.findItem(R.id.action_night)?.isChecked = nightEnabled
            // 菜单里顺手把当前版本带上，用户想报问题时报的就是这个号
            menu.findItem(R.id.action_check_update)?.title = getString(
                R.string.menu_check_update_version,
                BuildConfig.VERSION_NAME.removeSuffix("-debug")
            )
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_find -> {
                        showFindBar()
                        true
                    }
                    R.id.action_bookmark -> {
                        addBookmark(null, pageTitle)
                        true
                    }
                    R.id.action_share -> {
                        val url = currentPageUrl()
                        if (url == null) toast(R.string.toast_need_page) else shareUrl(url, pageTitle)
                        true
                    }
                    R.id.action_copy_link -> {
                        val url = currentPageUrl()
                        if (url == null) {
                            toast(R.string.toast_need_page)
                        } else {
                            copyToClipboard(url)
                            toast(R.string.toast_link_copied)
                        }
                        true
                    }
                    R.id.action_night -> {
                        toggleNight()
                        true
                    }
                    R.id.action_home -> {
                        loadHome()
                        true
                    }
                    R.id.action_downloads -> {
                        startActivity(Intent(this@MainActivity, DownloadsActivity::class.java))
                        true
                    }
                    R.id.action_history -> {
                        startActivity(Intent(this@MainActivity, HistoryActivity::class.java))
                        true
                    }
                    R.id.action_js -> {
                        toggleJavaScript()
                        true
                    }
                    R.id.action_clear_data -> {
                        showClearDataDialog()
                        true
                    }
                    R.id.action_reset_perms -> {
                        clearSitePermissions()
                        toast(getString(R.string.toast_perms_cleared))
                        true
                    }
                    R.id.action_check_update -> {
                        checkUpdate(manual = true)
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    // ------------------------------------------------------------------ 在线更新

    /**
     * 查一次新版本。
     *
     * @param manual 用户主动点的。主动检查的每种结果都要给反馈；
     *               启动后的静默检查只在真的发现新版本时才吭声，失败了就当没查过。
     */
    private fun checkUpdate(manual: Boolean) {
        if (updateThread?.isAlive == true) return
        if (Updater.manifestUrl().isEmpty()) {
            if (manual) toast(R.string.update_no_source)
            return
        }
        if (manual) toast(R.string.update_checking)

        val current = BuildConfig.VERSION_CODE
        updateThread = Thread({
            val result = Updater.check(current)
            updateUi.post {
                if (isFinishing || isDestroyed) return@post
                when (result) {
                    is Updater.Check.NoSource ->
                        if (manual) toast(R.string.update_no_source)

                    is Updater.Check.UpToDate ->
                        if (manual) toast(getString(R.string.update_latest, BuildConfig.VERSION_NAME))

                    is Updater.Check.Failed ->
                        if (manual) toast(getString(R.string.update_failed, result.reason))

                    is Updater.Check.Available -> promptUpdate(result.release)
                }
            }
        }, "update-check").apply {
            isDaemon = true
            start()
        }
        // 不管查成没查成，都记一次时间：静默检查按这个节流，免得每次打开都发请求
        prefs.edit().putLong(KEY_UPDATE_CHECKED_AT, System.currentTimeMillis()).apply()
    }

    /**
     * 启动后的静默检查。
     *
     * 延迟一会儿再发：冷启动那几百毫秒要留给 WebView 起内核，
     * 抢在前面只会让首屏更慢，用户还看不出来在干嘛。
     */
    private fun maybeCheckUpdateOnLaunch() {
        if (Updater.manifestUrl().isEmpty()) return
        val last = prefs.getLong(KEY_UPDATE_CHECKED_AT, 0L)
        if (System.currentTimeMillis() - last < UPDATE_CHECK_INTERVAL) return
        binding.root.postDelayed({
            if (!isFinishing && !isDestroyed) checkUpdate(manual = false)
        }, 1_500L)
    }

    /** 有新版本：说清楚更新了什么、多大，再让用户决定 */
    private fun promptUpdate(release: Updater.Release) {
        val forced = release.isForced(BuildConfig.VERSION_CODE)
        val notes = release.notes.ifBlank { getString(R.string.update_notes_empty) }
        val sizeLine = if (release.size > 0) {
            "\n\n" + getString(R.string.update_size, formatBytes(release.size))
        } else {
            ""
        }

        val title = if (forced) {
            getString(R.string.update_forced_title)
        } else {
            getString(R.string.update_title_new, release.versionName)
        }
        val message = if (forced) {
            getString(
                R.string.update_forced_message,
                BuildConfig.VERSION_NAME,
                release.versionName
            ) + "\n\n" + notes + sizeLine
        } else {
            notes + sizeLine
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.update_now) { _, _ -> startUpdateDownload(release) }

        if (forced) {
            // 强制更新：不给「稍后」，但也不能把人锁死在里面 —— 想退出就退出
            builder.setCancelable(false)
                .setNegativeButton(R.string.update_exit) { _, _ -> finish() }
        } else {
            builder.setNegativeButton(R.string.update_later, null)
        }
        builder.show()
    }

    /**
     * 下载并安装。
     *
     * 下载放在本 Activity 的线程里而不是 DownloadService：
     * 更新包不该进用户的下载列表，用户也不该去下载页里找它；
     * 代价是切后台被系统杀掉会中断 —— 但 apk 不大，重来一次成本可接受。
     */
    private fun startUpdateDownload(release: Updater.Release) {
        if (updateDownloadThread?.isAlive == true) return

        val view = layoutInflater.inflate(R.layout.dialog_update_progress, null)
        val tvState = view.findViewById<TextView>(R.id.tvUpdateState)
        val progress = view.findViewById<ProgressBar>(R.id.pbUpdate)
        tvState.text = getString(R.string.update_download_wait)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_downloading)
            .setView(view)
            .setCancelable(false)
            .create()
        dialog.show()

        updateDownloadThread = Thread({
            try {
                val apk = Updater.download(this@MainActivity, release) { done, total ->
                    updateUi.post {
                        if (!dialog.isShowing) return@post
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                            progress.progress = percent
                            tvState.text = getString(R.string.update_download_percent, percent)
                        } else {
                            tvState.text = getString(R.string.update_download_unknown, formatBytes(done))
                        }
                    }
                }
                updateUi.post {
                    if (isFinishing || isDestroyed) return@post
                    // 窗口可能已被系统收走，dismiss 不是永远安全的
                    runCatching { dialog.dismiss() }
                    when (DownloadOpener.installApkFile(this@MainActivity, apk)) {
                        DownloadOpener.InstallResult.STARTED -> Unit
                        DownloadOpener.InstallResult.NEED_PERMISSION ->
                            toast(R.string.update_need_permission)

                        DownloadOpener.InstallResult.FAILED ->
                            toast(R.string.update_install_failed)
                    }
                }
            } catch (e: Exception) {
                updateUi.post {
                    if (isFinishing || isDestroyed) return@post
                    runCatching { dialog.dismiss() }
                    toast(getString(R.string.update_download_failed, e.message ?: "网络错误"))
                }
            }
        }, "update-download").apply {
            isDaemon = true
            start()
        }
    }

    /** 给用户看的体积，别甩一串字节数 */
    private fun formatBytes(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        }
    }

    /** 当前页的真实网址；首页、错误页这些不算 */
    private fun currentPageUrl(): String? =
        binding.webView.url?.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }

    /** 极简模式：关掉 JavaScript，专治不关 JS 就没法看的站 */
    private fun toggleJavaScript() {
        val next = !binding.webView.settings.javaScriptEnabled
        binding.webView.settings.javaScriptEnabled = next
        prefs.edit().putBoolean(KEY_JS_ENABLED, next).apply()
        binding.webView.reload()
        toast(if (next) R.string.toast_js_on else R.string.toast_js_off)
    }

    /** 站点级授权：跳转、摄像头/麦克风、弹窗屏蔽，三处一起清 */
    private fun clearSitePermissions() {
        val editor = prefs.edit()
        prefs.all.keys
            .filter {
                it.startsWith(PERM_PREFIX) ||
                    it.startsWith(MEDIA_PERM_PREFIX) ||
                    it.startsWith(GEO_PERM_PREFIX) ||
                    it.startsWith(JS_MUTE_PREFIX)
            }
            .forEach(editor::remove)
        editor.apply()
        blockedAutoJump = 0
    }

    /**
     * 菜单里的「清除浏览数据」。
     *
     * 勾选式而不是一键全清：历史记录是用户资产，误清很恼人；
     * Cookie 清掉会让所有网站退出登录，也得让用户看清楚再点。
     */
    private fun showClearDataDialog() {
        val items = arrayOf(
            getString(R.string.clear_data_cookies),
            getString(R.string.clear_data_cache),
            getString(R.string.clear_data_history)
        )
        val checked = booleanArrayOf(true, true, false)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.clear_data_title)
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.clear_data_ok) { _, _ ->
                if (checked.none { it }) {
                    toast(R.string.clear_data_none)
                } else {
                    clearBrowsingData(checked[0], checked[1], checked[2])
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun clearBrowsingData(cookies: Boolean, cache: Boolean, history: Boolean) {
        // 崩溃重建期间 WebView 已销毁，碰它会抛错
        if (cache && !webViewDestroyed) {
            runCatching { binding.webView.clearCache(true) }
        }
        if (cookies) {
            // Cookie 归 CookieManager，localStorage / sessionStorage 归 WebStorage，两边都得清
            runCatching { CookieManager.getInstance().removeAllCookies(null) }
            runCatching { CookieManager.getInstance().flush() }
            runCatching { WebStorage.getInstance().deleteAllData() }
            // 数据都没了，站点授权留着也没意义 —— 和桌面浏览器一致
            runCatching { clearSitePermissions() }
        }
        if (history) {
            runCatching { HistoryStore.clear(this) }
        }
        toast(R.string.clear_data_done)
    }

    private fun loadHome() {
        if (webViewDestroyed) return
        binding.urlBar.setText("")
        binding.webView.loadUrl(HOME_URL)
    }

    // ---------------------------------------------------------------- 生命周期

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP) {
            lastTouchUpAt = System.currentTimeMillis()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 全屏视频优先：先退全屏，再退网页历史
                if (fullscreenView != null) {
                    binding.webView.evaluateJavascript(
                        "(function(){" +
                            "if(document.fullscreenElement){document.exitFullscreen();}" +
                            "else if(document.webkitFullscreenElement){document.webkitExitFullscreen();}" +
                            "})()",
                        null
                    )
                    exitFullscreen()
                    return
                }
                // 查找条开着时，返回键先收查找条
                if (finding) {
                    hideFindBar()
                    return
                }
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 从桌面图标回到已有任务时 action=MAIN，此时不应打断当前网页
        openIncomingIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 渲染进程崩溃后要重建，先记住用户正在看的页面
        val url = restoreUrl ?: binding.webView.url
        if (!url.isNullOrBlank() && !url.startsWith("file:///android_asset/")) {
            outState.putString(KEY_RESUME_URL, url)
        }
    }

    override fun onPause() {
        // 不加这段，切到别的 App 后网页里的视频会接着出声、JS 定时器接着跑。
        // pauseTimers 是进程级的，这里只有一个 WebView，不影响别处。
        if (!webViewDestroyed) {
            runCatching {
                binding.webView.onPause()
                binding.webView.pauseTimers()
            }
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!webViewDestroyed) {
            runCatching {
                binding.webView.resumeTimers()
                binding.webView.onResume()
            }
        }
    }

    override fun onDestroy() {
        // 正在下新版本就停掉：半截 apk 留在缓存里没意义，下次进来重新下
        updateDownloadThread?.interrupt()
        updateDownloadThread = null
        updateUi.removeCallbacksAndMessages(null)

        // 悬挂的回调必须结掉，否则页面或相机一直等在那里
        pendingSslHandler?.let { runCatching { it.cancel() } }
        pendingSslHandler = null
        pendingJsResult?.let { runCatching { it.cancel() } }
        pendingJsResult = null
        activeJsDialog?.let { runCatching { it.dismiss() } }
        activeJsDialog = null
        geoDialog?.let { runCatching { it.dismiss() } }
        geoDialog = null
        finishGeoPrompt(false, false)
        fullscreenView?.let { binding.fullscreenContainer.removeView(it) }
        fullscreenView = null
        pendingMediaRequest?.let { runCatching { it.deny() } }
        pendingMediaRequest = null
        fileChooserCallback?.let { runCatching { it.onReceiveValue(null) } }
        fileChooserCallback = null

        // 渲染进程崩溃后 WebView 已经 destroy 过，再碰它会抛错
        if (!webViewDestroyed) {
            binding.webView.apply {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                removeAllViews()
                destroy()
            }
        }
        io.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 工具

    private fun permissionKey(uri: Uri): String {
        val host = uri.host ?: uri.authority ?: "unknown"
        val scheme = (uri.scheme ?: "unknown").lowercase(Locale.ROOT)
        return PERM_PREFIX + scheme + "://" + host.lowercase(Locale.ROOT)
    }

    private fun externalLabel(uri: Uri): String {
        val raw = uri.toString()
        return if (raw.length > 140) raw.take(137) + "..." else raw
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.urlBar.windowToken, 0)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val PREFS = "doing_browser"
        private const val KEY_JS_ENABLED = "js_enabled"
        private const val PERM_PREFIX = "perm:"
        private const val PERM_ALLOW = "allow"
        private const val PERM_DENY = "deny"

        /** 网页要摄像头/麦克风的站点级授权，和跳转权限分开记，方便用户只清一种 */
        private const val MEDIA_PERM_PREFIX = "media:"

        /** 用户勾了「这个网站不再弹窗」的站点 */
        private const val JS_MUTE_PREFIX = "jsmute:"

        /** 网页定位的站点级授权 */
        private const val GEO_PERM_PREFIX = "geo:"

        /** 自造的证书错误码，只为让错误页说人话（内核的错误码里没有这一档） */
        private const val ERROR_SSL = -1001

        /** 崩溃重建后接着打开的页面 */
        private const val KEY_RESUME_URL = "resume_url"

        /** 上次检查更新的时间戳，静默检查靠它节流 */
        private const val KEY_UPDATE_CHECKED_AT = "update_checked_at"

        /** 启动时自动查更新的间隔：一天一次，够用又不折腾服务器 */
        private const val UPDATE_CHECK_INTERVAL = 24 * 60 * 60 * 1000L

        /** 手指抬起后多久内的跳转算「用户主动」 */
        private const val TOUCH_WINDOW_MS = 800L

        private const val HOME_URL = "file:///android_asset/home.html"

        /** 想换搜索引擎改这里：百度 https://www.baidu.com/s?wd= */
        private const val SEARCH_URL = "https://www.bing.com/search?q="

        /**
         * 下载服务也要用同一个 UA，保证服务器给出的文件版本一致。
         * 从 BuildConfig 派生，省得每次升版本还要记着改这里。
         */
        val UA_SUFFIX = "LincBrowser/" + BuildConfig.VERSION_NAME.removeSuffix("-debug")

        /** 注入给页面的下载桥名字；页面通过 window.DoingDownload 访问 */
        private const val BLOB_INTERFACE = "DoingDownload"

        /** 首页专用桥名字；只认首页，其它页面调不动 */
        private const val HOME_INTERFACE = "LincHome"

        /** 网页夜间开关 */
        private const val KEY_NIGHT = "night_enabled"

        /**
         * 老内核的夜间兜底：整体反色，再把图片、视频二次反色还原。
         * 新内核走 FORCE_DARK，不会用到这两段。
         */
        private const val NIGHT_CSS_ON = """(function(){
  if (document.getElementById('linc-night')) { return; }
  var s = document.createElement('style');
  s.id = 'linc-night';
  s.textContent = 'html{filter:invert(1) hue-rotate(180deg);background:#0f1113!important}'
    + 'img,video,picture,canvas,svg,iframe{filter:invert(1) hue-rotate(180deg)}';
  (document.head || document.documentElement).appendChild(s);
})()"""

        private const val NIGHT_CSS_OFF = """(function(){
  var el = document.getElementById('linc-night');
  if (el && el.parentNode) { el.parentNode.removeChild(el); }
})()"""

        private val URL_PATTERN = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

        /** 扫码可能给出 www.example.com 这种不带协议的地址；带 TLD 才当网址 */
        private val BARE_URL = Regex(
            """^([A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z]{2,}(?::\d{2,5})?(?:/[^\s]*)?$"""
        )
    }
}
