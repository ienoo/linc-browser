# 灵雀浏览器 · iOS 版

Android 版是 WebView + Kotlin 原生，iOS 版用 Swift + WKWebView 重写，功能对位，
不引入任何第三方依赖（Android 的 CameraX / ZXing 在这里换成系统的
AVCaptureMetadataOutput 和 Vision）。

## 为什么用 XcodeGen 而不是提交 .xcodeproj

`project.pbxproj` 是几千行、有大量内部 ID 的格式，手写或合并极易出错。
这里把工程定义写成 `project.yml`（唯一事实来源），由 XcodeGen 生成 `.xcodeproj`：

- CI 里每次生成，保证可编译
- 换 Mac、多人协作不会出现 pbxproj 冲突
- `.xcodeproj` 已进 `.gitignore`

Mac 本地开发时先装一次：

```bash
brew install xcodegen
cd ios && xcodegen generate && open Linc.xcodeproj
```

## 目录

```
ios/
  project.yml                       工程定义（改这个，不要改 xcodeproj）
  Linc/
    Info.plist                      权限文案、ATS、Scene 配置
    Sources/
      AppDelegate.swift             App/Scene 入口，处理外部 URL
      BrowserViewController.swift   主界面：顶栏 + 进度条 + WKWebView + 菜单 + 扫一扫入口
      ScannerViewController.swift   扫一扫：相机识别 + 相册识别
      Toast.swift                   底部提示条
    Resources/
      Assets.xcassets/AppIcon.appiconset/icon-1024.png
      web/home.html                 首页（与 Android 的 assets/home.html 同一份）
```

## 版本号

与 Android 对齐，改 `project.yml` 里这两个值：

| 键 | 当前 | 说明 |
|---|---|---|
| `MARKETING_VERSION` | 0.3.0 | 用户可见版本 |
| `CURRENT_PROJECT_VERSION` | 5 | 构建号，**每次出包必须+1**，否则 iOS 会判定为同一个包拒绝覆盖安装 |

## 与 Android 版的功能对位

| 功能 | Android | iOS |
|---|---|---|
| 网页渲染 | `WebView` + `WebViewClient` | `WKWebView` + `WKNavigationDelegate` |
| 新窗口 | `onCreateWindow` | `WKUIDelegate.createWebViewWith`（就地打开，不做多标签） |
| JS alert/confirm/prompt | WebChromeClient | `WKUIDelegate` 三个 panel 方法 |
| 外部 scheme 询问 | `handleNavigation` + PopupMenu | `confirmExternal` + UIAlertController |
| 跳转权限记忆 | SharedPreferences | UserDefaults（按 host 记） |
| 极简模式（关 JS） | `settings.javaScriptEnabled` | `WKWebpagePreferences.allowsContentJavaScript` 逐次下发 |
| 扫一扫 | CameraX + ZXing | AVCaptureMetadataOutput（系统） |
| 相册识别 | ZXing 解 bitmap | Vision `VNDetectBarcodesRequest`（系统） |
| 首页 | `assets/home.html` | bundle 内 `web/home.html`（folder reference 原样打包） |
| 下载 | 前台 Service + 通知栏 | **待做**：URLSession 后台下载 + 本地通知 |
| 历史 | Room/JSON Store | **待做**：Codable + FileManager |
| 分享进来 | `ACTION_SEND` intent-filter | **待做**：NSExtension（需 Share Extension） |

## 状态

第一版（本次）目标：能编译、能装、能浏览、能扫码。
下载/历史/分享扩展为第二版，菜单里已留占位项（灰显）。

## 构建产物

CI 出的是**未签名 ipa**，装机流程见 `出包与装机指南.md`。

## 仓库与 CI

仓库 `ienoo/linc-browser` 是 public：仓库内已不含内网主机名、IP 与对外域名
（真实部署参数在本地 `deploy/local/`，已忽略），公开无泄露风险；
public 仓的 macOS runner 不计费，构建额度不再受限。

`.github/workflows/ios.yml` 在改动 `ios/**` 或 workflow 本身时触发，也可手动
`Run workflow`。产物在 Actions 页面的 Artifacts 里下载。
