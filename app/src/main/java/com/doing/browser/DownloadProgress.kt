package com.doing.browser

import java.util.concurrent.ConcurrentHashMap

/**
 * 正在下载的实时进度。
 *
 * 走内存而不是数据库：进度每秒要更新两三次，写 SQLite 纯属浪费 IO。
 * 数据库只在「开始 / 暂停 / 完成 / 失败」这些状态跃变时才落一次。
 *
 * 下载页每 600ms 读一次这里覆盖到列表上；Service 结束时把对应的 key 移除，
 * 页面据此判断某条记录已经从「下载中」变成结束态，再去数据库取最终结果。
 */
object DownloadProgress {

    data class Snapshot(
        val id: Long,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val bytesPerSecond: Long
    )

    private val map = ConcurrentHashMap<Long, Snapshot>()

    fun update(id: Long, downloaded: Long, total: Long, speed: Long = 0L) {
        map[id] = Snapshot(id, downloaded, total, speed)
    }

    fun get(id: Long): Snapshot? = map[id]

    fun remove(id: Long) {
        map.remove(id)
    }

    fun activeIds(): Set<Long> = map.keys.toSet()
}
