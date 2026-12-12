package com.doing.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/**
 * 下载服务。
 *
 * 为什么不用系统 DownloadManager：
 *  - 它拿不到我们想给的 Referer、也没法把 Cookie 稳稳带上；
 *  - 它不支持 blob: / data: 这类页面自己造出来的下载；
 *  - 进度、重试、文件落点都不可控，出了问题只能猜。
 *
 * 这里自己实现的关键取舍：
 *  1. **先写 .part 临时文件，完成后再发布**。.part 是普通文件，可以随机定位，暂停/续传都稳；
 *  2. **串行下载**。手机场景下并发下载只会互相抢带宽，还更容易被 OOM/流量策略打断；
 *  3. **进度走内存，状态跃变才落数据库**。每秒三次写 SQLite 是没有意义的 IO；
 *  4. **落点分版本**：API 29+ 复制进公共「下载/灵雀」目录（文件管理器可见、无需任何存储权限），
 *     API 26~28 留在应用专属目录并由 FileProvider 打开。
 */
class DownloadService : Service() {

    private val queue = LinkedBlockingQueue<Long>()
    private val pendingTasks = AtomicInteger(0)

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var activeId = -1L

    @Volatile
    private var activeConn: HttpURLConnection? = null

    @Volatile
    private var pauseRequested = false

    @Volatile
    private var cancelRequested = false

    private var isForeground = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val stopRunnable = Runnable { stopIfIdle() }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        worker = Thread({ workerLoop() }, "download-worker").apply {
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        val id = intent.getLongExtra(EXTRA_ID, -1L)

        when (action) {
            ACTION_START -> {
                if (id <= 0L) return START_NOT_STICKY
                ensureForeground()
                enqueue(id)
            }

            ACTION_PAUSE -> requestPause(id)

            ACTION_CANCEL -> requestCancel(id)

            else -> return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        queue.clear()
        try {
            activeConn?.disconnect()
        } catch (_: Exception) {
        }
        worker?.interrupt()
        worker = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 调度

    private fun enqueue(id: Long) {
        pendingTasks.incrementAndGet()
        if (!queue.contains(id)) queue.offer(id)
    }

    private fun workerLoop() {
        while (true) {
            val id = try {
                queue.take()
            } catch (_: InterruptedException) {
                return
            }
            if (id <= 0L) continue
            // 先认领再干活：否则 perform 里查库的那几毫秒会被收尾检查误判成「空闲」而把服务停掉
            activeId = id
            try {
                perform(id)
            } catch (_: Throwable) {
                // perform 内部已落状态，这里兜住任何漏网异常，避免线程直接死掉
                DownloadProgress.remove(id)
            } finally {
                activeId = -1L
                pendingTasks.decrementAndGet()
                scheduleStopCheck()
            }
        }
    }

    private fun scheduleStopCheck() {
        mainHandler.removeCallbacks(stopRunnable)
        mainHandler.postDelayed(stopRunnable, 900L)
    }

    private fun stopIfIdle() {
        if (activeId != -1L || !queue.isEmpty() || pendingTasks.get() > 0) return
        isForeground = false
        // REMOVE：只清掉「进行中」那条前台通知；完成 / 失败 / 已暂停的结果通知另用 id，会留在通知栏
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun requestPause(id: Long) {
        if (activeId != id) {
            // 还没轮到它，直接从队列里摘掉并标记暂停
            queue.remove(id)
            val entry = DownloadStore.get(this, id)
            // 只把「排队中」改成暂停；已完成的记录不能被一条迟到的指令改回去
            if (entry != null && entry.isPending) {
                DownloadStore.setPaused(this, id, entry.downloadedBytes)
            }
            scheduleStopCheck()
            return
        }
        pauseRequested = true
        try {
            activeConn?.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun requestCancel(id: Long) {
        queue.remove(id)
        if (activeId == id) {
            cancelRequested = true
            try {
                activeConn?.disconnect()
            } catch (_: Exception) {
            }
            return
        }
        val entry = DownloadStore.get(this, id) ?: return
        // 已完成的下载由「删除」流程负责，这里不碰
        if (entry.isDone || entry.isCanceled) return
        partFile(this, id).delete()
        DownloadStore.setCanceled(this, id)
        DownloadProgress.remove(id)
        scheduleStopCheck()
    }

    // ---------------------------------------------------------------- 下载主体

    private fun perform(id: Long) {
        val entry = DownloadStore.get(this, id) ?: return
        if (entry.isDone || entry.isCanceled) return

        activeId = id
        pauseRequested = false
        cancelRequested = false

        val part = partFile(this, id)
        var existing = if (part.exists()) part.length() else 0L

        // 上一轮已经下满但没来得及发布（进程被杀等），直接收尾
        if (existing > 0 && entry.totalBytes > 0 && existing >= entry.totalBytes) {
            publishAndFinish(id, entry, part, existing, entry.totalBytes)
            return
        }

        var conn: HttpURLConnection? = null
        var input: InputStream? = null
        var output: FileOutputStream? = null

        try {
            conn = openConnection(entry, existing)
            activeConn = conn

            val code = conn.responseCode
            var total = entry.totalBytes
            var append = false

            when {
                code == HttpURLConnection.HTTP_PARTIAL -> {
                    // 服务器接受了 Range，继续往后写
                    append = true
                    val ranged = totalFromContentRange(conn.getHeaderField("Content-Range"))
                    if (ranged > 0) total = ranged
                    if (total <= 0) total = existing + conn.contentLengthLong.coerceAtLeast(0L)
                }

                code in 200..299 -> {
                    // 200 说明服务器忽略了 Range（或者本来就没有已下载内容），只能从头写
                    append = false
                    existing = 0
                    val len = conn.contentLengthLong
                    total = if (len > 0) len else 0L
                }

                else -> throw HttpStatusException(code)
            }

            // 少数服务器会无视 Accept-Encoding: identity 照样 gzip。那种情况下收到的是压缩字节，
            // 直接落盘就是坏文件，必须先解压；解压后的长度事先不可知，进度条只能走不确定态。
            val gzipped = "gzip".equals(
                conn.getHeaderField("Content-Encoding")?.trim(), ignoreCase = true
            )
            if (gzipped) total = 0L

            DownloadStore.markRunning(this, id, total)
            val current = entry.copy(
                status = DownloadStore.STATUS_RUNNING,
                totalBytes = total,
                downloadedBytes = existing
            )
            DownloadProgress.update(id, existing, total)
            pushNotification(current, existing, total, 0L)

            input = if (gzipped) GZIPInputStream(conn.inputStream) else conn.inputStream
            output = FileOutputStream(part, append)

            val buffer = ByteArray(BUFFER_SIZE)
            var downloaded = existing
            var lastTickAt = System.currentTimeMillis()
            var lastTickBytes = existing
            var lastDbAt = 0L

            while (true) {
                if (pauseRequested || cancelRequested) throw StopSignal()
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                downloaded += read

                val now = System.currentTimeMillis()
                if (now - lastTickAt >= TICK_MS) {
                    val elapsed = (now - lastTickAt).coerceAtLeast(1L)
                    val speed = (downloaded - lastTickBytes) * 1000L / elapsed
                    DownloadProgress.update(id, downloaded, total, speed)
                    pushNotification(current, downloaded, total, speed)
                    // 数据库只在跨度较大时落一笔，保证进程被杀后还能大致续传
                    if (now - lastDbAt >= DB_TICK_MS) {
                        DownloadStore.updateProgress(this, id, downloaded)
                        lastDbAt = now
                    }
                    lastTickAt = now
                    lastTickBytes = downloaded
                }
            }

            output.flush()
            output.fd.sync()
            output.close()
            output = null
            input.close()
            input = null

            DownloadProgress.update(id, downloaded, total, 0L)
            publishAndFinish(id, entry, part, downloaded, total)

        } catch (_: StopSignal) {
            closeQuietly(output, input, conn)
            val size = if (part.exists()) part.length() else 0L
            if (cancelRequested) {
                part.delete()
                DownloadStore.setCanceled(this, id)
                DownloadProgress.remove(id)
                cancelNotification(id)
            } else {
                DownloadStore.setPaused(this, id, size)
                DownloadProgress.remove(id)
                pushPausedNotification(entry, size)
            }
        } catch (e: Exception) {
            closeQuietly(output, input, conn)

            // 被 disconnect 打断时通常表现为 IOException，先判断是不是用户主动停的
            if (cancelRequested) {
                part.delete()
                DownloadStore.setCanceled(this, id)
                DownloadProgress.remove(id)
                cancelNotification(id)
                return
            }
            if (pauseRequested) {
                val size = if (part.exists()) part.length() else 0L
                DownloadStore.setPaused(this, id, size)
                DownloadProgress.remove(id)
                pushPausedNotification(entry, size)
                return
            }

            val message = friendlyError(e)
            DownloadStore.setFailed(this, id, message)
            DownloadProgress.remove(id)
            pushFailedNotification(entry, message)
        } finally {
            activeConn = null
        }
    }

    private fun openConnection(entry: DownloadEntry, existing: Long): HttpURLConnection {
        val conn = (URL(entry.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", userAgent())
            // 不要 gzip：压缩后的字节数和文件字节数对不上，续传会算错位置
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Accept", "*/*")
        }
        entry.referer.takeIf { it.isNotBlank() }?.let {
            conn.setRequestProperty("Referer", it)
        }
        CookieManager.getInstance().getCookie(entry.url)?.takeIf { it.isNotBlank() }?.let {
            conn.setRequestProperty("Cookie", it)
        }
        if (existing > 0) {
            conn.setRequestProperty("Range", "bytes=$existing-")
        }
        return conn
    }

    /** 把 .part 发布到最终位置，再写库、发完成通知 */
    private fun publishAndFinish(
        id: Long,
        entry: DownloadEntry,
        part: File,
        downloaded: Long,
        total: Long
    ) {
        val name = entry.fileName.ifBlank { "download" }
        val mime = entry.mimeType.ifBlank { "application/octet-stream" }
        try {
            val published = publish(part, name, mime)
            DownloadStore.finish(
                this, id, published.uri, published.name, mime,
                if (total > 0) total else downloaded, downloaded
            )
            DownloadProgress.remove(id)
            pushDoneNotification(id, published.name)
        } catch (e: Exception) {
            DownloadStore.setFailed(this, id, "保存失败：" + friendlyError(e))
            DownloadProgress.remove(id)
            pushFailedNotification(entry, "保存失败：" + friendlyError(e))
        }
    }

    private fun publish(part: File, name: String, mime: String): Published =
        publishToStorage(this, part, name, mime)

    // ---------------------------------------------------------------- 通知

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.download_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun ensureForeground() {
        if (isForeground) return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_download)
            .setContentTitle(getString(R.string.download_preparing))
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ONGOING,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ONGOING, notification)
        }
        isForeground = true
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, DownloadsActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun serviceIntent(action: String, id: Long, salt: Int): PendingIntent = PendingIntent.getService(
        this,
        (id.toInt() * 31) + salt,
        Intent(this, DownloadService::class.java).setAction(action).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun pushNotification(entry: DownloadEntry, downloaded: Long, total: Long, speed: Long) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_download)
            .setContentTitle(entry.fileName.ifBlank { getString(R.string.download_unknown_name) })
            .setContentText(progressText(downloaded, total, speed))
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0, getString(R.string.download_pause),
                serviceIntent(ACTION_PAUSE, entry.id, 1)
            )
            .addAction(
                0, getString(R.string.download_cancel),
                serviceIntent(ACTION_CANCEL, entry.id, 2)
            )

        if (total > 0) {
            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false)
        } else {
            builder.setProgress(0, 0, true)
        }

        postNotification(NOTIF_ONGOING, builder.build())
    }

    private fun pushPausedNotification(entry: DownloadEntry, downloaded: Long) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_download)
            .setContentTitle(entry.fileName.ifBlank { getString(R.string.download_unknown_name) })
            .setContentText(getString(R.string.download_paused_notif))
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                0, getString(R.string.download_resume),
                serviceIntent(ACTION_START, entry.id, 3)
            )
        if (entry.totalBytes > 0) {
            val pct = ((downloaded * 100L) / entry.totalBytes).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false)
        }
        postNotification(NOTIF_RESULT, builder.build())
    }

    /** 下载完成：点通知直接去下载页打开这个文件 */
    private fun pushDoneNotification(id: Long, name: String) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_download)
            .setContentTitle(getString(R.string.download_done_notif))
            .setContentText(name)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    (id.toInt() * 31) + 7,
                    DownloadsActivity.intentFor(this, id),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)

        postNotification(NOTIF_RESULT, builder.build())
    }

    private fun pushFailedNotification(entry: DownloadEntry, message: String) {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_download)
            .setContentTitle(getString(R.string.download_failed_notif))
            .setContentText("${entry.fileName.ifBlank { getString(R.string.download_unknown_name) }} · $message")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "${entry.fileName.ifBlank { getString(R.string.download_unknown_name) }}\n$message"
                )
            )
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        postNotification(NOTIF_RESULT, builder.build())
    }

    private fun cancelNotification(id: Long) {
        if (activeId != id) return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_download)
            .setContentTitle(getString(R.string.download_canceled_notif))
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        postNotification(NOTIF_RESULT, notification)
    }

    private fun postNotification(id: Int, notification: Notification) {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // Android 13+ 用户没给通知权限：前台服务照常跑，只是不显示进度
        } catch (_: Exception) {
        }
    }

    private fun progressText(downloaded: Long, total: Long, speed: Long): String {
        val size = if (total > 0) {
            getString(R.string.download_progress_known, formatSize(downloaded), formatSize(total))
        } else {
            formatSize(downloaded)
        }
        return if (speed > 0) {
            getString(R.string.download_progress_speed, size, formatSpeed(speed))
        } else {
            size
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun userAgent(): String {
        val base = android.webkit.WebSettings.getDefaultUserAgent(this)
        return "$base ${MainActivity.UA_SUFFIX}"
    }

    private fun totalFromContentRange(value: String?): Long {
        if (value.isNullOrBlank()) return -1L
        val slash = value.lastIndexOf('/')
        if (slash < 0 || slash == value.lastIndex) return -1L
        return value.substring(slash + 1).trim().toLongOrNull() ?: -1L
    }

    private fun friendlyError(e: Exception): String = when (e) {
        is UnknownHostException -> getString(R.string.download_error_dns)
        is SocketTimeoutException -> getString(R.string.download_error_timeout)
        is HttpStatusException -> getString(R.string.download_error_http, e.code)
        else -> {
            val raw = e.message.orEmpty()
            when {
                raw.contains("ENOSPC", true) || raw.contains("No space", true) ->
                    getString(R.string.download_error_space)
                raw.contains("Permission denied", true) ->
                    getString(R.string.download_error_permission)
                else -> raw.take(80).ifBlank { getString(R.string.download_error_unknown) }
            }
        }
    }

    private fun closeQuietly(out: FileOutputStream?, input: InputStream?, conn: HttpURLConnection?) {
        try {
            out?.close()
        } catch (_: Exception) {
        }
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
    }

    private class StopSignal : Exception()

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    companion object {
        const val ACTION_START = "com.doing.browser.download.START"
        const val ACTION_PAUSE = "com.doing.browser.download.PAUSE"
        const val ACTION_CANCEL = "com.doing.browser.download.CANCEL"
        const val EXTRA_ID = "download_id"

        data class Published(val uri: String, val name: String)

        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ONGOING = 4101
        private const val NOTIF_RESULT = 4102
        private const val SUB_DIR = "灵雀"

        private const val BUFFER_SIZE = 64 * 1024
        private const val TICK_MS = 400L
        private const val DB_TICK_MS = 3_000L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 25_000

        fun start(context: Context, id: Long) {
            val intent = Intent(context, DownloadService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_ID, id)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Android 12+ 在严格的省电策略下可能拒绝后台启动前台服务，
                // 这时退回普通启动，服务仍会跑但通知挂不上。
                runCatching { context.startService(intent) }
            }
        }

        fun pause(context: Context, id: Long) {
            send(context, ACTION_PAUSE, id)
        }

        fun cancel(context: Context, id: Long) {
            send(context, ACTION_CANCEL, id)
        }

        private fun send(context: Context, action: String, id: Long) {
            val intent = Intent(context, DownloadService::class.java)
                .setAction(action)
                .putExtra(EXTRA_ID, id)
            runCatching { context.startService(intent) }
        }

        /** 下载中的临时目录：放在应用专属外部目录，卸载即清，且不需要任何存储权限 */
        fun partDir(context: Context): File {
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.filesDir, "downloads")
            return File(base, ".part").apply { if (!exists()) mkdirs() }
        }

        /** API 26~28 的最终落盘目录 */
        fun downloadDir(context: Context): File {
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.filesDir, "downloads")
            return base.apply { if (!exists()) mkdirs() }
        }

        fun partFile(context: Context, id: Long): File = File(partDir(context), "$id.part")

        /**
         * 把已经下载好的临时文件发布到最终位置。Service 与页面内 blob 下载共用这一套规则，
         * 保证「文件到底存哪」只有一个答案。
         */
        fun publishToStorage(context: Context, source: File, name: String, mime: String): Published {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + File.separator + SUB_DIR
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("系统拒绝创建下载文件")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        source.inputStream().use { input -> input.copyTo(out, BUFFER_SIZE) }
                    } ?: throw IOException("无法写入下载文件")
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null, null
                    )
                    source.delete()
                    // 系统可能会给同名文件加「(1)」，回读真实文件名
                    val actual = try {
                        resolver.query(
                            uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
                        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    } catch (_: Exception) {
                        null
                    } ?: name
                    return Published(uri.toString(), actual)
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            }

            val dir = downloadDir(context)
            val dest = File(dir, uniqueName(dir, name))
            if (!source.renameTo(dest)) {
                source.inputStream().use { input ->
                    dest.outputStream().use { input.copyTo(it, BUFFER_SIZE) }
                }
                source.delete()
            }
            return Published(dest.absolutePath, dest.name)
        }

        private fun uniqueName(dir: File, name: String): String {
            if (!File(dir, name).exists()) return name
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var index = 1
            while (true) {
                val candidate = "$stem($index)$ext"
                if (!File(dir, candidate).exists()) return candidate
                index++
            }
        }

        fun formatSize(bytes: Long): String {
            if (bytes <= 0) return "0 B"
            val kb = 1024.0
            val units = arrayOf("B", "KB", "MB", "GB")
            var value = bytes.toDouble()
            var unit = 0
            while (value >= kb && unit < units.lastIndex) {
                value /= kb
                unit++
            }
            return if (unit == 0) "${value.toLong()} ${units[unit]}"
            else String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
        }

        fun formatSpeed(bytesPerSecond: Long): String {
            if (bytesPerSecond <= 0) return ""
            return formatSize(bytesPerSecond) + "/s"
        }
    }
}
