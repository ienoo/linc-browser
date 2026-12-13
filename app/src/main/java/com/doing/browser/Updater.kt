package com.doing.browser

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 在线更新：拉一份 version.json，比 versionCode，大了就下载 apk 交给系统安装器。
 *
 * 为什么不用第三方更新库：这点逻辑一共两百行，引一个库反而要跟着它升级、
 * 还要担心它偷偷上报。自己写可控。
 *
 * 清单格式（放在任意静态托管上，纯文本文件即可）：
 * {
 *   "versionCode": 9,
 *   "versionName": "0.5.0",
 *   "apkUrl": "https://example.com/linc-0.5.0.apk",
 *   "size": 8281000,
 *   "sha256": "…",
 *   "notes": "· 支持在线更新\n· 修了书签丢失",
 *   "minVersionCode": 0
 * }
 *
 * minVersionCode 是「低于这个版本必须更新」的下限，正常发版填 0 就行；
 * 哪天出了必须让所有人升级的严重问题，把它设成新版本号即可强制。
 */
object Updater {

    /** 服务端声明的一个版本 */
    data class Release(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val size: Long,
        val sha256: String,
        val notes: String,
        val minVersionCode: Int
    ) {
        /** 当前版本低于下限 → 不给「稍后」，只能装 */
        fun isForced(currentVersionCode: Int): Boolean = currentVersionCode < minVersionCode
    }

    /** 检查结果，四种情况穷举掉，调用方不用猜 null 是什么意思 */
    sealed interface Check {
        /** 没配更新源（开发期常态） */
        data object NoSource : Check

        /** 已是最新 */
        data object UpToDate : Check

        data class Available(val release: Release) : Check

        /** 网络错误、DNS 挂了、返回的不是 JSON 等等，统一收在这里 */
        data class Failed(val reason: String) : Check
    }

    /** 清单地址；空串表示没配，检查时直接返回 NoSource，不发请求 */
    fun manifestUrl(): String = BuildConfig.UPDATE_MANIFEST_URL.trim()

    /**
     * 拉清单并比对。阻塞调用，必须放在后台线程。
     *
     * @param currentVersionCode 当前安装包的 versionCode
     */
    fun check(currentVersionCode: Int): Check {
        val endpoint = manifestUrl()
        if (endpoint.isEmpty()) return Check.NoSource

        val body = try {
            httpGet(endpoint)
        } catch (e: Exception) {
            return Check.Failed(e.message ?: "网络请求失败")
        }

        val release = try {
            parse(body)
        } catch (e: Exception) {
            return Check.Failed("更新信息格式不对")
        } ?: return Check.Failed("更新信息格式不对")

        return if (release.versionCode > currentVersionCode) {
            Check.Available(release)
        } else {
            Check.UpToDate
        }
    }

    /** 解析清单；字段缺失或不合理返回 null，不抛异常给上层 */
    fun parse(body: String): Release? = try {
        val json = JSONObject(body)
        val code = json.optInt("versionCode", 0)
        val url = json.optString("apkUrl", "").trim()
        if (code <= 0 || url.isEmpty()) {
            null
        } else {
            Release(
                versionCode = code,
                versionName = json.optString("versionName", code.toString()).trim(),
                apkUrl = url,
                size = json.optLong("size", 0L),
                sha256 = json.optString("sha256", "").trim().lowercase(),
                notes = json.optString("notes", "").trim(),
                minVersionCode = json.optInt("minVersionCode", 0)
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * 下载到 cache/update/，返回落地文件。
     *
     * @param onProgress 已下载字节 / 总字节（总数未知时传 -1）
     * @throws Exception 网络中断、写盘失败、校验不通过都往外抛，由调用方转成提示
     */
    fun download(
        context: Context,
        release: Release,
        onProgress: (done: Long, total: Long) -> Unit
    ): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        // 文件名带上版本号，避免新旧包互相覆盖
        val target = File(dir, "linc-${release.versionName}-${release.versionCode}.apk")

        // 上次下过同一个包（比如用户点过一次安装又退回来）就不重复下
        if (target.exists() && target.length() > 0 &&
            (release.size <= 0 || target.length() == release.size) &&
            (release.sha256.isEmpty() || sha256Matches(target, release.sha256))
        ) {
            return target
        }

        val temp = File(dir, "${target.name}.part")
        temp.delete()

        val conn = connect(release.apkUrl)
        try {
            val total = if (release.size > 0) release.size else conn.contentLengthLong
            var done = 0L

            conn.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        // 用户退出页面时线程被中断，别把半截文件留在那
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("下载已取消")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        done += read
                        onProgress(done, total)
                    }
                    output.flush()
                }
            }

            if (total > 0 && done != total) {
                throw IllegalStateException("下载不完整（$done/$total）")
            }
            if (release.sha256.isNotEmpty() && !sha256Matches(temp, release.sha256)) {
                throw IllegalStateException("安装包校验失败，可能下载时被改动过")
            }

            target.delete()
            if (!temp.renameTo(target)) {
                // 个别机型 rename 跨失败，退化成复制
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            // 只留这一次的包：旧版本和半截文件在 cache 里白占几 MB
            dir.listFiles()?.forEach { f ->
                if (f.absolutePath != target.absolutePath) f.delete()
            }
            return target
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    /** 流式算 sha256，不把整个 apk 读进内存 */
    private fun sha256Matches(file: File, expected: String): Boolean = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) } == expected.lowercase()
    } catch (_: Exception) {
        false
    }

    private fun httpGet(url: String): String = connect(url).let { conn ->
        try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 发请求并自己处理跳转。
     *
     * HttpURLConnection 的 instanceFollowRedirects 不会跟 http → https 这种跨协议跳转，
     * 而这恰好是最常见的一种：图省事配了个 http 地址，服务器 301 到 https。
     * 自己跟一遍，最多 4 跳，防止环形跳转把线程卡死。
     */
    private fun connect(url: String, redirects: Int = 0): HttpURLConnection {
        val conn = openConnection(url)
        val code = conn.responseCode
        if (code in REDIRECT_CODES) {
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (location.isNullOrBlank() || redirects >= 4) {
                throw IllegalStateException("更新地址跳转异常")
            }
            return connect(URL(URL(url), location).toString(), redirects + 1)
        }
        if (code !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("HTTP $code")
        }
        return conn
    }

    /**
     * 统一的连接配置。
     *
     * 更新清单最怕拿到缓存里的旧版本，所以清单请求显式 no-cache；
     * apk 是带版本号的新地址，允许走缓存也无所谓。
     */
    private fun openConnection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", userAgent())
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Accept", "application/json, application/octet-stream, */*")
        }

    /** 有些 CDN 会对空 UA 直接 403，带上自己的标识也方便在服务器日志里认出是谁在更新 */
    private fun userAgent(): String = "LincBrowser/${BuildConfig.VERSION_NAME}"

    /** 需要手动跟着走的跳转码；300/304 不在此列，那两个不是重定向 */
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
}
