package com.doing.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.doing.browser.databinding.ActivityDownloadsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 下载列表。
 *
 * 刷新策略分两层：
 *  - 状态（下载中 / 已暂停 / 完成 / 失败）来自数据库，只在发生跃变时重读；
 *  - 实时进度来自内存里的 [DownloadProgress]，每 600ms 覆盖到列表上。
 *
 * 这样列表滚动时不会被数据库拖住，进度也能跟得上。
 */
class DownloadsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDownloadsBinding
    private lateinit var adapter: DownloadAdapter

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "downloads-ui").apply { isDaemon = true }
    }

    private val ui = Handler(Looper.getMainLooper())

    private var lastReloadAt = 0L
    private var pendingOpenId = -1L
    private var destroyed = false

    private val dateFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.CHINA)

    private val ticker = object : Runnable {
        override fun run() {
            if (destroyed) return
            tickProgress()
            ui.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDownloadsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pendingOpenId = intent?.getLongExtra(EXTRA_OPEN_ID, -1L) ?: -1L

        adapter = DownloadAdapter()
        binding.downloadList.adapter = adapter
        binding.downloadList.setOnItemClickListener { _, _, position, _ ->
            onItemClick(adapter.items[position])
        }
        binding.downloadList.setOnItemLongClickListener { _, view, position, _ ->
            showItemMenu(view, adapter.items[position])
            true
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_clear_done -> {
                    confirmClearFinished()
                    true
                }
                else -> false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        destroyed = false
        refresh()
        ui.removeCallbacks(ticker)
        ui.postDelayed(ticker, TICK_MS)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        ui.removeCallbacks(ticker)
        io.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 数据

    private fun refresh() {
        lastReloadAt = System.currentTimeMillis()
        try {
            io.execute {
                val entries = DownloadStore.load(this)
                ui.post {
                    if (destroyed) return@post
                    adapter.submit(entries)
                    updateChrome(entries)
                    maybeOpenPending()
                }
            }
        } catch (_: Exception) {
            // 线程池已关闭，说明页面正在退出
        }
    }

    /** 用内存进度覆盖列表，并判断是否有记录已经悄悄结束（需要回数据库取最终状态） */
    private fun tickProgress() {
        val items = adapter.items
        if (items.isEmpty()) return

        var dirty = false
        var needReload = false

        for (index in items.indices) {
            val entry = items[index]
            val snapshot = DownloadProgress.get(entry.id)
            if (snapshot != null) {
                val total = if (snapshot.totalBytes > 0) snapshot.totalBytes else entry.totalBytes
                if (entry.downloadedBytes != snapshot.downloadedBytes || entry.totalBytes != total) {
                    items[index] = entry.copy(
                        downloadedBytes = snapshot.downloadedBytes,
                        totalBytes = total
                    )
                    dirty = true
                }
            } else if (entry.isRunning || entry.isPending) {
                needReload = true
            }
        }

        if (dirty) adapter.notifyDataSetChanged()

        val now = System.currentTimeMillis()
        if (needReload && now - lastReloadAt > RELOAD_GUARD_MS) refresh()
    }

    private fun updateChrome(entries: List<DownloadEntry>) {
        val empty = entries.isEmpty()
        binding.downloadList.visibility = if (empty) View.GONE else View.VISIBLE
        binding.emptyGroup.visibility = if (empty) View.VISIBLE else View.GONE

        val running = entries.count { it.isRunning || it.isPending }
        val done = entries.count { it.isDone }
        binding.summary.text = when {
            empty -> getString(R.string.downloads_summary_empty)
            running > 0 -> getString(R.string.downloads_summary_running, running, done)
            else -> getString(R.string.downloads_summary, entries.size, done)
        }

        val hasFinished = entries.any { it.isDone || it.isFailed || it.isCanceled }
        binding.toolbar.menu.findItem(R.id.action_clear_done)?.isEnabled = hasFinished
    }

    private fun maybeOpenPending() {
        val id = pendingOpenId
        if (id <= 0L) return
        val entry = adapter.items.firstOrNull { it.id == id } ?: return
        pendingOpenId = -1L
        if (entry.isDone) openEntry(entry)
    }

    // ---------------------------------------------------------------- 交互

    private fun onItemClick(entry: DownloadEntry) {
        when {
            entry.isDone -> openEntry(entry)
            entry.isRunning -> DownloadService.pause(this, entry.id)
            entry.isPaused || entry.isFailed -> DownloadService.start(this, entry.id)
            entry.isPending -> toast(R.string.download_toast_waiting)
            else -> Unit
        }
    }

    private fun openEntry(entry: DownloadEntry) {
        if (!DownloadOpener.exists(this, entry)) {
            toast(R.string.download_toast_missing)
            return
        }
        when (DownloadOpener.installOrOpen(this, entry)) {
            DownloadOpener.Result.OPENED -> Unit
            DownloadOpener.Result.NEED_INSTALL_PERMISSION ->
                toast(R.string.download_toast_install_permission)
            DownloadOpener.Result.FAILED ->
                toast(R.string.download_toast_no_app)
        }
    }

    private fun showItemMenu(anchor: View, entry: DownloadEntry) {
        val popup = PopupMenu(this, anchor)
        if (entry.isDone) {
            popup.menu.add(0, MENU_OPEN, 0, R.string.download_action_open)
            popup.menu.add(0, MENU_SHARE, 1, R.string.download_action_share)
        }
        if (entry.isDone || entry.isPaused || entry.isFailed) {
            popup.menu.add(0, MENU_RETRY, 2, R.string.download_action_retry)
        }
        popup.menu.add(0, MENU_COPY, 3, R.string.download_action_copy)
        popup.menu.add(0, MENU_DELETE, 4, R.string.download_action_delete)

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_OPEN -> openEntry(entry)
                MENU_SHARE -> {
                    if (!DownloadOpener.share(this, entry)) {
                        toast(R.string.download_toast_no_app)
                    }
                }
                MENU_RETRY -> retry(entry)
                MENU_COPY -> copyLink(entry)
                MENU_DELETE -> confirmDelete(entry)
            }
            true
        }
        popup.show()
    }

    private fun retry(entry: DownloadEntry) {
        try {
            io.execute {
                DownloadStore.resetForRetry(this, entry.id)
                DownloadService.partFile(this, entry.id).delete()
                ui.post {
                    if (destroyed) return@post
                    refresh()
                    DownloadService.start(this, entry.id)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun copyLink(entry: DownloadEntry) {
        val manager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText(getString(R.string.download_link_label), entry.url))
        toast(R.string.download_toast_copied)
    }

    private fun confirmDelete(entry: DownloadEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.download_delete_title)
            .setMessage(
                if (entry.isDone) {
                    getString(R.string.download_delete_message_file, entry.fileName)
                } else {
                    getString(R.string.download_delete_message_record, entry.fileName)
                }
            )
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                try {
                    io.execute {
                        if (entry.isRunning || entry.isPending) {
                            DownloadService.cancel(this, entry.id)
                            Thread.sleep(120)
                        }
                        DownloadService.partFile(this, entry.id).delete()
                        DownloadOpener.deleteFile(this, entry)
                        DownloadStore.delete(this, entry.id)
                        DownloadProgress.remove(entry.id)
                        ui.post {
                            if (destroyed) return@post
                            refresh()
                            toast(R.string.download_toast_deleted)
                        }
                    }
                } catch (_: Exception) {
                }
            }
            .show()
    }

    private fun confirmClearFinished() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.download_clear_title)
            .setMessage(R.string.download_clear_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.download_clear_confirm) { _, _ ->
                try {
                    io.execute {
                        val removed = DownloadStore.deleteFinished(this)
                        ui.post {
                            if (destroyed) return@post
                            refresh()
                            toast(getString(R.string.download_toast_cleared, removed))
                        }
                    }
                } catch (_: Exception) {
                }
            }
            .show()
    }

    // ---------------------------------------------------------------- 列表

    private fun metaText(entry: DownloadEntry): String {
        val size = if (entry.totalBytes > 0) {
            getString(
                R.string.download_size_pair,
                DownloadService.formatSize(entry.downloadedBytes),
                DownloadService.formatSize(entry.totalBytes)
            )
        } else {
            DownloadService.formatSize(entry.downloadedBytes)
        }

        return when (entry.status) {
            DownloadStore.STATUS_RUNNING -> {
                val speed = DownloadProgress.get(entry.id)?.bytesPerSecond ?: 0L
                if (speed > 0) {
                    getString(R.string.download_meta_running, size, DownloadService.formatSpeed(speed))
                } else {
                    getString(R.string.download_meta_running_nospeed, size)
                }
            }
            DownloadStore.STATUS_PENDING -> getString(R.string.download_meta_pending)
            DownloadStore.STATUS_PAUSED -> getString(R.string.download_meta_paused, size)
            DownloadStore.STATUS_DONE -> getString(
                R.string.download_meta_done,
                DownloadService.formatSize(entry.totalBytes),
                formatTime(entry.finishedAt)
            )
            DownloadStore.STATUS_FAILED ->
                getString(R.string.download_meta_failed, entry.error.ifBlank { getString(R.string.download_error_unknown) })
            DownloadStore.STATUS_CANCELED -> getString(R.string.download_meta_canceled)
            else -> size
        }
    }

    private fun formatTime(timestamp: Long): String {
        if (timestamp <= 0L) return ""
        return Instant.ofEpochMilli(timestamp)
            .atZone(ZoneId.systemDefault())
            .format(dateFormatter)
    }

    private inner class DownloadAdapter : BaseAdapter() {

        val items = mutableListOf<DownloadEntry>()

        fun submit(entries: List<DownloadEntry>) {
            items.clear()
            items.addAll(entries)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): DownloadEntry = items[position]

        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View
            val holder: RowHolder
            if (convertView == null) {
                view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_download, parent, false)
                holder = RowHolder(
                    title = view.findViewById(R.id.itemTitle),
                    meta = view.findViewById(R.id.itemMeta),
                    progress = view.findViewById(R.id.itemProgress),
                    action = view.findViewById(R.id.itemAction)
                )
                view.tag = holder
            } else {
                view = convertView
                holder = view.tag as RowHolder
            }

            val entry = getItem(position)
            holder.title.text = entry.fileName.ifBlank { getString(R.string.download_unknown_name) }
            holder.meta.text = metaText(entry)

            val showProgress = entry.isRunning || entry.isPaused || (entry.isPending && entry.totalBytes > 0)
            holder.progress.visibility = if (showProgress) View.VISIBLE else View.GONE
            holder.progress.progress = entry.progress
            holder.progress.isIndeterminate = entry.isPending && entry.totalBytes <= 0

            when {
                entry.isRunning -> {
                    holder.action.visibility = View.VISIBLE
                    holder.action.setImageResource(R.drawable.ic_pause)
                    holder.action.contentDescription = getString(R.string.download_pause)
                    holder.action.setOnClickListener { DownloadService.pause(this@DownloadsActivity, entry.id) }
                }
                entry.isPaused || entry.isFailed -> {
                    holder.action.visibility = View.VISIBLE
                    holder.action.setImageResource(R.drawable.ic_play)
                    holder.action.contentDescription = getString(R.string.download_resume)
                    holder.action.setOnClickListener { DownloadService.start(this@DownloadsActivity, entry.id) }
                }
                entry.isPending -> {
                    holder.action.visibility = View.GONE
                }
                else -> {
                    holder.action.visibility = View.GONE
                }
            }

            return view
        }
    }

    private data class RowHolder(
        val title: TextView,
        val meta: TextView,
        val progress: ProgressBar,
        val action: ImageButton
    )

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val EXTRA_OPEN_ID = "open_download_id"
        private const val TICK_MS = 600L
        private const val RELOAD_GUARD_MS = 900L

        private const val MENU_OPEN = 1
        private const val MENU_SHARE = 2
        private const val MENU_RETRY = 3
        private const val MENU_COPY = 4
        private const val MENU_DELETE = 5

        /** 通知点击进来，直接打开刚下完的那个文件 */
        fun intentFor(context: Context, id: Long): Intent =
            Intent(context, DownloadsActivity::class.java)
                .putExtra(EXTRA_OPEN_ID, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}
