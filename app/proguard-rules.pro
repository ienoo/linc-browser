# WebView 通过反射调用的 JS 接口需要保留
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# 保留注入脚本常量
-keep class com.doing.browser.JsInjector { *; }
