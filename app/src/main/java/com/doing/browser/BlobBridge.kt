package com.doing.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import java.io.File
import java.util.concurrent.Executors

/**
 * 页面自己造出来的下载（`blob:` / `data:` URL）。
 *
 * 这类下载**不会**触发 `DownloadListener`，因为字节根本不在网络上，
 * 是页面用 `URL.createObjectURL` 或 `a[download]` 造出来的。
 * 唯一能接住的地方就是脚本层：
 *
 *  - 覆写 `HTMLAnchorElement.prototype.click`，抓脚本主动触发的；
 *  - 在 document 上做捕获阶段监听，抓手指真实点击的；
 *  - 两种情况都把内容读成 data URL，交给原生解码落盘。
 *
 * 阈值定在 16MB：整块内容要过一遍 base64 字符串，再大的文件会把 WebView 的内存顶穿。
 * 超过时明确告诉用户「换系统浏览器下载」，不做假装成功的假下载。
 */
object BlobBridge {

    /** 单次 blob 下载的上限；超过就交回用户 */
    const val MAX_BYTES: Long = 16L * 1024 * 1024

    /** 注入到页面里的桥接脚本；与防跳转脚本互不影响 */
    val JS: String = """
(function () {
  'use strict';
  if (window.__doingBlobHook) { return; }
  window.__doingBlobHook = true;

  var MAX_BYTES = $MAX_BYTES;

  function bridge() { return window.DoingDownload || null; }

  function cleanName(raw) {
    var name = String(raw || '').replace(/[\/\\:*?"<>|]+/g, '_').replace(/\s+/g, ' ').trim();
    if (name.length > 120) { name = name.substring(0, 120); }
    return name;
  }

  function deliver(name, mime, dataUrl) {
    var b = bridge();
    if (!b) { return false; }
    var comma = dataUrl.indexOf(',');
    if (comma < 0) { return false; }
    var head = dataUrl.substring(0, comma);
    var body = dataUrl.substring(comma + 1);
    var finalName = cleanName(name);
    try {
      if (head.indexOf(';base64') >= 0) {
        b.saveBase64(finalName, mime || '', body);
      } else {
        b.saveText(finalName, mime || '', decodeURIComponent(body));
      }
      return true;
    } catch (e) {
      return false;
    }
  }

  function handleBlob(href, name) {
    var b = bridge();
    if (!b) { return false; }
    fetch(href).then(function (resp) {
      return resp.blob();
    }).then(function (blob) {
      if (blob.size > MAX_BYTES) {
        b.tooLarge(cleanName(name), blob.size);
        return;
      }
      var reader = new FileReader();
      reader.onload = function () {
        deliver(name, blob.type, String(reader.result));
      };
      reader.onerror = function () {
        b.failed(cleanName(name), 'read');
      };
      reader.readAsDataURL(blob);
    }).catch(function () {
      b.failed(cleanName(name), 'fetch');
    });
    return true;
  }

  function tryHandle(href, downloadAttr) {
    if (!href) { return false; }
    if (href.indexOf('blob:') === 0) {
      return handleBlob(href, downloadAttr);
    }
    if (href.indexOf('data:') === 0) {
      var comma = href.indexOf(',');
      var semi = href.indexOf(';');
      var mime = '';
      if (semi > 5 && (comma < 0 || semi < comma)) {
        mime = href.substring(5, semi);
      }
      return deliver(downloadAttr, mime, href);
    }
    return false;
  }

  // 1. 脚本触发的下载：a.click() 不产生真实事件，只能改原型方法
  try {
    var rawClick = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
      try {
        if (tryHandle(this.href, this.getAttribute('download'))) { return; }
      } catch (e) {}
      return rawClick.apply(this, arguments);
    };
  } catch (e) {}

  // 2. 手指点的下载：捕获阶段先接住，别让页面再走一遍默认行为
  try {
    document.addEventListener('click', function (ev) {
      var el = ev.target;
      while (el && el.tagName !== 'A' && el !== document) { el = el.parentNode; }
      if (!el || el.tagName !== 'A') { return; }
      if (!el.hasAttribute('download')) { return; }
      try {
        if (tryHandle(el.href, el.getAttribute('download'))) {
          ev.preventDefault();
          ev.stopPropagation();
        }
      } catch (e) {}
    }, true);
  } catch (e) {}
})();
"""

    /**
     * 暴露给页面的对象，注入名固定为 `DoingDownload`。
     *
     * 只放三个「把字节交给本机保存」的方法，不接受任意反射调用；
     * 文件名在这里再清洗一次，页面传什么都落不到目录之外。
     */
    class Bridge(
        private val context: Context,
        private val referer: () -> String,
        private val onMessage: (String) -> Unit
    ) {

        private val io = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "blob-save").apply { isDaemon = true }
        }

        private val main = Handler(Looper.getMainLooper())

        @JavascriptInterface
        fun saveBase64(name: String, mime: String, base64: String) {
            io.execute {
                try {
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    save(name, mime, bytes)
                } catch (_: Exception) {
                    warn(context.getString(R.string.download_blob_failed))
                }
            }
        }

        @JavascriptInterface
        fun saveText(name: String, mime: String, text: String) {
            io.execute {
                try {
                    save(name, mime, text.toByteArray(Charsets.UTF_8))
                } catch (_: Exception) {
                    warn(context.getString(R.string.download_blob_failed))
                }
            }
        }

        @JavascriptInterface
        fun tooLarge(name: String, size: Long) {
            warn(
                context.getString(
                    R.string.download_blob_too_large,
                    DownloadService.formatSize(size)
                )
            )
        }

        @JavascriptInterface
        fun failed(name: String, reason: String) {
            warn(context.getString(R.string.download_blob_failed))
        }

        private fun save(rawName: String, rawMime: String, bytes: ByteArray) {
            if (bytes.isEmpty()) {
                warn(context.getString(R.string.download_blob_failed))
                return
            }
            if (bytes.size > MAX_BYTES) {
                warn(
                    context.getString(
                        R.string.download_blob_too_large,
                        DownloadService.formatSize(bytes.size.toLong())
                    )
                )
                return
            }
            val saved = saveBytes(context, rawName, rawMime, bytes, referer())
            if (saved == null) {
                warn(context.getString(R.string.download_blob_failed))
            } else {
                warn(context.getString(R.string.download_blob_saved, saved))
            }
        }

        private fun warn(message: String) {
            main.post { onMessage(message) }
        }
    }

    /**
     * 把一段字节直接落成下载记录。blob 桥和 data: URL 都走这里，
     * 保证「页面自己生成的文件」和「网络下载的文件」最终落在同一个位置、同一套命名规则。
     *
     * @return 保存后的真实文件名；失败返回 null
     */
    fun saveBytes(
        context: Context,
        rawName: String,
        rawMime: String,
        bytes: ByteArray,
        referer: String
    ): String? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        val mime = rawMime.ifBlank { "application/octet-stream" }
        val fileName = sanitizeName(rawName, mime)
        val size = bytes.size.toLong()

        val tempDir = File(context.cacheDir, "blob").apply { mkdirs() }
        val temp = File(tempDir, "blob-" + System.nanoTime() + ".tmp")
        return try {
            temp.writeBytes(bytes)
            val published = DownloadService.publishToStorage(context, temp, fileName, mime)
            val id = DownloadStore.create(context, "blob:local", published.name, mime, size, referer)
            DownloadStore.finish(context, id, published.uri, published.name, mime, size, size)
            published.name
        } catch (_: Exception) {
            temp.delete()
            null
        }
    }

    /** 文件名清洗 + 缺扩展名时按 mime 补一个，避免出现「没有后缀打不开」的文件 */
    private fun sanitizeName(rawName: String, mime: String): String {
        var name = rawName
            .replace(ILLEGAL, "_")
            .replace(WHITESPACE, " ")
            .trim()
            .take(120)
        if (name.isEmpty()) name = "download"
        if (!name.contains('.')) {
            val ext = MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(mime)
                ?.takeIf { it.isNotBlank() }
            if (ext != null) name = "$name.$ext"
        }
        return name
    }

    private val ILLEGAL = Regex("""[\\/:*?"<>|]+""")
    private val WHITESPACE = Regex("\\s+")
}
