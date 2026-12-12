import UIKit
import WebKit

/// 主界面：顶栏（后退 / 地址栏 / 扫码 / 刷新 / 菜单）+ 进度条 + WKWebView。
/// 对应 Android 版 MainActivity + activity_main.xml 的布局。
final class BrowserViewController: UIViewController {

    private enum Keys {
        static let javaScriptEnabled = "java_script_enabled"
        static let allowedHosts = "allowed_external_hosts"
    }

    // MARK: - 视图

    private let webView: WKWebView
    private let topBar = UIStackView()
    private let urlBarBox = UIView()
    private let urlBar = UITextField()
    private let progressBar = UIProgressView(progressViewStyle: .bar)
    private let backButton = UIButton(type: .system)
    private let scanButton = UIButton(type: .system)
    private let reloadButton = UIButton(type: .system)
    private let menuButton = UIButton(type: .system)

    // MARK: - 状态

    private var observations: [NSKeyValueObservation] = []
    private var allowedHosts: Set<String>
    /// 冷启动时从其它 App 带进来的地址，等视图加载完再消费
    private var pendingURL: URL?

    // MARK: - 生命周期

    init() {
        let configuration = WKWebViewConfiguration()
        configuration.allowsInlineMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = []
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        configuration.applicationNameForUserAgent = "LincBrowser/0.3.0"
        webView = WKWebView(frame: .zero, configuration: configuration)

        let saved = UserDefaults.standard.stringArray(forKey: Keys.allowedHosts) ?? []
        allowedHosts = Set(saved)

        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        setUpWebView()
        setUpTopBar()
        observeWebView()
        configureMenu()

        if let pending = pendingURL {
            pendingURL = nil
            load(pending)
        } else {
            loadHome()
        }
    }

    // MARK: - 对外

    /// 供 SceneDelegate 从其它 App 打开链接
    func open(_ url: URL) {
        if isViewLoaded {
            load(url)
        } else {
            pendingURL = url
        }
    }

    // MARK: - 布局

    private func setUpWebView() {
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.allowsLinkPreview = true
        webView.translatesAutoresizingMaskIntoConstraints = false
    }

    private func setUpTopBar() {
        configureButton(backButton, symbol: "chevron.left", label: "后退", action: #selector(goBack))
        configureButton(scanButton, symbol: "qrcode.viewfinder", label: "扫一扫", action: #selector(startScan))
        configureButton(reloadButton, symbol: "arrow.clockwise", label: "刷新", action: #selector(reloadOrStop))
        configureButton(menuButton, symbol: "ellipsis", label: "菜单", action: nil)
        backButton.isEnabled = false
        backButton.alpha = 0.3

        urlBarBox.backgroundColor = .secondarySystemBackground
        urlBarBox.layer.cornerRadius = 19
        urlBarBox.translatesAutoresizingMaskIntoConstraints = false

        urlBar.backgroundColor = .clear
        urlBar.borderStyle = .none
        urlBar.font = .systemFont(ofSize: 14)
        urlBar.placeholder = "输入网址或搜索"
        urlBar.textColor = .label
        urlBar.keyboardType = .URL
        urlBar.returnKeyType = .go
        urlBar.autocapitalizationType = .none
        urlBar.autocorrectionType = .no
        urlBar.spellCheckingType = .no
        urlBar.clearButtonMode = .whileEditing
        urlBar.delegate = self
        urlBar.translatesAutoresizingMaskIntoConstraints = false

        urlBarBox.addSubview(urlBar)

        topBar.axis = .horizontal
        topBar.alignment = .center
        topBar.spacing = 2
        topBar.translatesAutoresizingMaskIntoConstraints = false
        [backButton, urlBarBox, scanButton, reloadButton, menuButton].forEach(topBar.addArrangedSubview)

        progressBar.progressTintColor = .systemBlue
        progressBar.trackTintColor = .clear
        progressBar.progress = 0
        progressBar.alpha = 0
        progressBar.translatesAutoresizingMaskIntoConstraints = false

        view.addSubview(topBar)
        view.addSubview(progressBar)
        view.addSubview(webView)

        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            urlBar.leadingAnchor.constraint(equalTo: urlBarBox.leadingAnchor, constant: 14),
            urlBar.trailingAnchor.constraint(equalTo: urlBarBox.trailingAnchor, constant: -6),
            urlBar.centerYAnchor.constraint(equalTo: urlBarBox.centerYAnchor),
            urlBarBox.heightAnchor.constraint(equalToConstant: 38),

            topBar.topAnchor.constraint(equalTo: safe.topAnchor),
            topBar.leadingAnchor.constraint(equalTo: safe.leadingAnchor, constant: 4),
            topBar.trailingAnchor.constraint(equalTo: safe.trailingAnchor, constant: -4),
            topBar.heightAnchor.constraint(equalToConstant: 48),

            progressBar.topAnchor.constraint(equalTo: topBar.bottomAnchor),
            progressBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            progressBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            progressBar.heightAnchor.constraint(equalToConstant: 2),

            webView.topAnchor.constraint(equalTo: progressBar.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            webView.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])
    }

    private func configureButton(_ button: UIButton, symbol: String, label: String, action: Selector?) {
        let configuration = UIImage.SymbolConfiguration(pointSize: 18, weight: .regular)
        button.setImage(UIImage(systemName: symbol, withConfiguration: configuration), for: .normal)
        button.tintColor = .label
        button.accessibilityLabel = label
        button.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            button.widthAnchor.constraint(equalToConstant: 40),
            button.heightAnchor.constraint(equalToConstant: 40)
        ])
        if let action = action {
            button.addTarget(self, action: action, for: .touchUpInside)
        }
    }

    // MARK: - 观察

    private func observeWebView() {
        observations.append(webView.observe(\.estimatedProgress, options: [.new]) { [weak self] webView, _ in
            guard let self = self else { return }
            let progress = Float(webView.estimatedProgress)
            self.progressBar.setProgress(progress, animated: true)
            UIView.animate(withDuration: 0.15) {
                self.progressBar.alpha = progress >= 1.0 ? 0 : 1
            }
        })

        observations.append(webView.observe(\.canGoBack, options: [.initial, .new]) { [weak self] webView, _ in
            guard let self = self else { return }
            self.backButton.isEnabled = webView.canGoBack
            self.backButton.alpha = webView.canGoBack ? 1 : 0.3
        })

        observations.append(webView.observe(\.url, options: [.new]) { [weak self] _, _ in
            self?.syncAddressBar()
        })
    }

    // MARK: - 导航

    private func loadHome() {
        urlBar.text = ""
        guard let home = Bundle.main.url(
            forResource: "home", withExtension: "html", subdirectory: "web"
        ) else {
            let fallback = "<html><body style='font-family:-apple-system;padding:48px 24px'>"
                + "<p>首页资源缺失，直接输入网址开始浏览。</p></body></html>"
            webView.loadHTMLString(fallback, baseURL: nil)
            return
        }
        webView.loadFileURL(home, allowingReadAccessTo: home.deletingLastPathComponent())
    }

    private func load(_ url: URL) {
        webView.load(URLRequest(url: url))
    }

    private func syncAddressBar() {
        guard !urlBar.isFirstResponder else { return }
        guard let url = webView.url else { return }
        urlBar.text = url.isFileURL ? "" : url.absoluteString
    }

    // MARK: - 动作

    @objc private func goBack() {
        if webView.canGoBack {
            webView.goBack()
        }
    }

    @objc private func reloadOrStop() {
        if webView.isLoading {
            webView.stopLoading()
            updateReloadButton(isLoading: false)
            return
        }
        if webView.url == nil {
            loadHome()
        } else {
            webView.reload()
        }
    }

    @objc private func submitAddress() {
        let text = (urlBar.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        urlBar.resignFirstResponder()
        if let url = webURL(from: text) {
            load(url)
        } else {
            load(searchURL(text))
        }
    }

    private func updateReloadButton(isLoading: Bool) {
        let symbol = isLoading ? "xmark" : "arrow.clockwise"
        let configuration = UIImage.SymbolConfiguration(pointSize: 18, weight: .regular)
        reloadButton.setImage(UIImage(systemName: symbol, withConfiguration: configuration), for: .normal)
    }

    // MARK: - 菜单

    private var isJavaScriptEnabled: Bool {
        if let saved = UserDefaults.standard.object(forKey: Keys.javaScriptEnabled) as? Bool {
            return saved
        }
        return true
    }

    private func configureMenu() {
        let home = UIAction(title: "回到首页", image: UIImage(systemName: "house")) { [weak self] _ in
            self?.loadHome()
        }
        let downloads = UIAction(
            title: "下载（下一版）",
            image: UIImage(systemName: "arrow.down.circle"),
            attributes: .disabled
        ) { _ in }
        let history = UIAction(
            title: "历史记录（下一版）",
            image: UIImage(systemName: "clock"),
            attributes: .disabled
        ) { _ in }
        let javaScript = UIAction(
            title: "JavaScript",
            image: UIImage(systemName: "curlybraces"),
            state: isJavaScriptEnabled ? .on : .off
        ) { [weak self] _ in
            self?.toggleJavaScript()
        }
        let reset = UIAction(
            title: "清除网站跳转权限",
            image: UIImage(systemName: "arrow.counterclockwise")
        ) { [weak self] _ in
            self?.resetPermissions()
        }

        menuButton.menu = UIMenu(children: [
            home,
            downloads,
            history,
            UIMenu(options: .displayInline, children: [javaScript]),
            UIMenu(options: .displayInline, children: [reset])
        ])
        menuButton.showsMenuAsPrimaryAction = true
    }

    /// 极简模式：关掉 JavaScript，专治不关 JS 就没法看的站。
    /// 开关通过 decidePolicyFor 的 WKWebpagePreferences 逐次下发，比改
    /// webView.configuration 可靠（configuration 在 webView 创建后基本只读）。
    private func toggleJavaScript() {
        let next = !isJavaScriptEnabled
        UserDefaults.standard.set(next, forKey: Keys.javaScriptEnabled)

        configureMenu()
        webView.reload()
        Toast.show(next ? "JavaScript 已开启" : "JavaScript 已关闭（极简模式）", in: view)
    }

    private func resetPermissions() {
        allowedHosts.removeAll()
        UserDefaults.standard.removeObject(forKey: Keys.allowedHosts)
        Toast.show("跳转权限已清除", in: view)
    }

    // MARK: - 外部应用

    private func confirmExternal(_ url: URL) {
        let host = url.host ?? url.absoluteString
        if allowedHosts.contains(host) {
            openExternal(url)
            return
        }
        let alert = UIAlertController(
            title: "网页要打开外部应用",
            message: url.absoluteString,
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: "拒绝", style: .cancel))
        alert.addAction(UIAlertAction(title: "允许", style: .default) { [weak self] _ in
            guard let self = self else { return }
            self.allowedHosts.insert(host)
            UserDefaults.standard.set(Array(self.allowedHosts), forKey: Keys.allowedHosts)
            self.openExternal(url)
        })
        present(alert, animated: true)
    }

    private func openExternal(_ url: URL) {
        UIApplication.shared.open(url, options: [:]) { [weak self] opened in
            guard let self = self, !opened else { return }
            Toast.show("没有应用能打开这个链接", in: self.view)
        }
    }

    // MARK: - 扫一扫

    @objc private func startScan() {
        let scanner = ScannerViewController()
        scanner.onResult = { [weak self] text in
            guard let self = self else { return }
            self.dismiss(animated: true) {
                self.handleScanResult(text)
            }
        }
        scanner.modalPresentationStyle = .fullScreen
        present(scanner, animated: true)
    }

    private func handleScanResult(_ raw: String) {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }

        if let url = webURL(from: text) {
            load(url)
            return
        }

        let alert = UIAlertController(title: "扫描结果", message: text, preferredStyle: .actionSheet)
        alert.addAction(UIAlertAction(title: "搜索", style: .default) { [weak self] _ in
            guard let self = self else { return }
            self.load(self.searchURL(text))
        })
        alert.addAction(UIAlertAction(title: "复制", style: .default) { [weak self] _ in
            UIPasteboard.general.string = text
            if let self = self {
                Toast.show("已复制到剪贴板", in: self.view)
            }
        })
        alert.addAction(UIAlertAction(title: "取消", style: .cancel))
        if let popover = alert.popoverPresentationController {
            popover.sourceView = view
            popover.sourceRect = CGRect(
                x: view.bounds.midX, y: view.bounds.midY, width: 0, height: 0
            )
            popover.permittedArrowDirections = []
        }
        present(alert, animated: true)
    }

    // MARK: - 输入解析

    private func webURL(from text: String) -> URL? {
        let lower = text.lowercased()
        if lower.hasPrefix("http://") || lower.hasPrefix("https://") {
            return URL(string: text)
        }
        if !text.contains(" "), text.contains(".") {
            return URL(string: "https://" + text)
        }
        return nil
    }

    private func searchURL(_ query: String) -> URL {
        var components = URLComponents(string: "https://www.bing.com/search")
        components?.queryItems = [URLQueryItem(name: "q", value: query)]
        return components?.url ?? URL(string: "https://www.bing.com")!
    }

    private func report(_ error: Error) {
        let nsError = error as NSError
        if nsError.domain == NSURLErrorDomain, nsError.code == NSURLErrorCancelled { return }
        // 102: frame load interrupted，网页自己跳转时的正常中断
        if nsError.domain == "WebKitErrorDomain", nsError.code == 102 { return }
        Toast.show("加载失败：" + nsError.localizedDescription, in: view)
    }
}

// MARK: - WKNavigationDelegate

extension BrowserViewController: WKNavigationDelegate {

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        preferences: WKWebpagePreferences,
        decisionHandler: @escaping (WKNavigationActionPolicy, WKWebpagePreferences) -> Void
    ) {
        // 每次导航都按当前开关下发 JS 策略，切「极简模式」立刻生效
        preferences.allowsContentJavaScript = isJavaScriptEnabled

        guard let url = navigationAction.request.url else {
            decisionHandler(.allow, preferences)
            return
        }

        let scheme = (url.scheme ?? "").lowercased()
        let isWeb = scheme == "http" || scheme == "https"
        let isInternal = isWeb
            || scheme == "file" || scheme == "about"
            || scheme == "data" || scheme == "blob"

        if isInternal {
            // targetFrame 为空表示网页想开新窗口；本 App 只有一个 webView，就地打开
            if navigationAction.targetFrame == nil, isWeb {
                decisionHandler(.cancel, preferences)
                load(url)
                return
            }
            decisionHandler(.allow, preferences)
            return
        }

        decisionHandler(.cancel, preferences)
        confirmExternal(url)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        updateReloadButton(isLoading: true)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        updateReloadButton(isLoading: false)
        syncAddressBar()
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        updateReloadButton(isLoading: false)
        report(error)
    }

    func webView(
        _ webView: WKWebView,
        didFailProvisionalNavigation navigation: WKNavigation!,
        withError error: Error
    ) {
        updateReloadButton(isLoading: false)
        report(error)
    }

    /// 网页进程被系统回收（内存紧张）时会白屏，这里直接重载让它自己恢复
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        Toast.show("页面被系统回收，已重新加载", in: view)
        webView.reload()
    }
}

// MARK: - WKUIDelegate

extension BrowserViewController: WKUIDelegate {

    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        if let url = navigationAction.request.url {
            load(url)
        }
        return nil
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptAlertPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping () -> Void
    ) {
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "好", style: .default) { _ in
            completionHandler()
        })
        present(alert, animated: true)
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptConfirmPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping (Bool) -> Void
    ) {
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "取消", style: .cancel) { _ in
            completionHandler(false)
        })
        alert.addAction(UIAlertAction(title: "好", style: .default) { _ in
            completionHandler(true)
        })
        present(alert, animated: true)
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptTextInputPanelWithPrompt prompt: String,
        defaultText: String?,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping (String?) -> Void
    ) {
        let alert = UIAlertController(title: nil, message: prompt, preferredStyle: .alert)
        alert.addTextField { field in
            field.text = defaultText
        }
        alert.addAction(UIAlertAction(title: "取消", style: .cancel) { _ in
            completionHandler(nil)
        })
        alert.addAction(UIAlertAction(title: "好", style: .default) { [weak alert] _ in
            completionHandler(alert?.textFields?.first?.text)
        })
        present(alert, animated: true)
    }
}

// MARK: - UITextFieldDelegate

extension BrowserViewController: UITextFieldDelegate {

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        submitAddress()
        return true
    }

    func textFieldDidBeginEditing(_ textField: UITextField) {
        // 进编辑就全选，改地址时不用先删
        DispatchQueue.main.async {
            textField.selectAll(nil)
        }
    }
}
