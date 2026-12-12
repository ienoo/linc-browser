package com.doing.browser

import android.Manifest
import android.app.Activity
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.doing.browser.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView()
        setupToolbar()
        setupBackNavigation()

        if (!openIncomingIntent(intent)) {
            loadHome()
        }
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
        }

        // 下载：内核接不住的 blob:/data: 交给页面桥，其余交给自研下载服务
        web.setDownloadListener { url, _, contentDisposition, mimeType, contentLength ->
            handleDownload(url, contentDisposition, mimeType, contentLength)
        }

        blobBridge = BlobBridge.Bridge(
            context = this,
            referer = { binding.webView.url.orEmpty() },
            onMessage = { message ->
                if (!isFinishing && !isDestroyed) toast(message)
            }
        )
        web.addJavascriptInterface(blobBridge, BLOB_INTERFACE)

        // 长按图片：弹保存菜单；其他长按交回 WebView 自己（选字、拖选等）
        web.setOnLongClickListener { view ->
            val hit = (view as WebView).hitTestResult
            when (hit.type) {
                WebView.HitTestResult.IMAGE_TYPE,
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    hit.extra?.let { showImageMenu(it) }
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
            if (binding.webView.canGoBack()) binding.webView.goBack()
        }
        binding.btnReload.setOnClickListener { binding.webView.reload() }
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
        val text = input.trim()
        if (text.isEmpty()) return
        hideKeyboard()
        binding.urlBar.clearFocus()
        binding.webView.loadUrl(toUrl(text))
    }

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
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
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
                    R.id.action_reset_perms -> {
                        clearSitePermissions()
                        toast(getString(R.string.toast_perms_cleared))
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    /** 极简模式：关掉 JavaScript，专治不关 JS 就没法看的站 */
    private fun toggleJavaScript() {
        val next = !binding.webView.settings.javaScriptEnabled
        binding.webView.settings.javaScriptEnabled = next
        prefs.edit().putBoolean(KEY_JS_ENABLED, next).apply()
        binding.webView.reload()
        toast(if (next) R.string.toast_js_on else R.string.toast_js_off)
    }

    private fun clearSitePermissions() {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(PERM_PREFIX) }.forEach(editor::remove)
        editor.apply()
    }

    private fun loadHome() {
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

    override fun onDestroy() {
        binding.webView.apply {
            stopLoading()
            loadUrl("about:blank")
            clearHistory()
            removeAllViews()
            destroy()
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

        /** 手指抬起后多久内的跳转算「用户主动」 */
        private const val TOUCH_WINDOW_MS = 800L

        private const val HOME_URL = "file:///android_asset/home.html"

        /** 想换搜索引擎改这里：百度 https://www.baidu.com/s?wd= */
        private const val SEARCH_URL = "https://www.bing.com/search?q="

        /** 下载服务也要用同一个 UA，保证服务器给出的文件版本一致 */
        const val UA_SUFFIX = "LincBrowser/0.3.0"

        /** 注入给页面的下载桥名字；页面通过 window.DoingDownload 访问 */
        private const val BLOB_INTERFACE = "DoingDownload"

        private val URL_PATTERN = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

        /** 扫码可能给出 www.example.com 这种不带协议的地址；带 TLD 才当网址 */
        private val BARE_URL = Regex(
            """^([A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z]{2,}(?::\d{2,5})?(?:/[^\s]*)?$"""
        )
    }
}
