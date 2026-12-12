package com.doing.browser

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 一条下载记录。
 *
 * @param fileUri 下载完成后的落点：API 29+ 是 MediaStore 的 content:// 地址，
 *                更低版本是应用专属目录里的绝对路径。下载中为空。
 * @param downloadedBytes 已完成字节数；暂停状态下它等于 .part 文件大小，用于续传。
 */
data class DownloadEntry(
    val id: Long,
    val url: String,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val status: Int,
    val error: String,
    val fileUri: String,
    val referer: String,
    val createdAt: Long,
    val finishedAt: Long
) {
    val isPending: Boolean get() = status == DownloadStore.STATUS_PENDING
    val isRunning: Boolean get() = status == DownloadStore.STATUS_RUNNING
    val isPaused: Boolean get() = status == DownloadStore.STATUS_PAUSED
    val isDone: Boolean get() = status == DownloadStore.STATUS_DONE
    val isFailed: Boolean get() = status == DownloadStore.STATUS_FAILED
    val isCanceled: Boolean get() = status == DownloadStore.STATUS_CANCELED
    val isActive: Boolean get() = isPending || isRunning

    val progress: Int
        get() = when {
            isDone -> 100
            totalBytes <= 0L -> 0
            else -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }
}

/**
 * 下载记录的本地存储。
 *
 * 设计上有意做成「全同步 API」：SQLite 的单条写入很快，但谁也不想在主线程碰它，
 * 所以线程责任交给调用方（Service 用自己的工作线程，页面用自己的单线程池）。
 * 这里只用一个锁保护 helper 的初始化，读写本身交给 SQLite 自己的并发控制。
 */
object DownloadStore {

    const val STATUS_PENDING = 0
    const val STATUS_RUNNING = 1
    const val STATUS_PAUSED = 2
    const val STATUS_DONE = 3
    const val STATUS_FAILED = 4
    const val STATUS_CANCELED = 5

    private const val DB_NAME = "downloads.db"
    private const val DB_VERSION = 1

    /** 列表上限：超出后删掉最旧的已结束记录（文件不动，只清记录） */
    private const val MAX_ENTRIES = 500

    private val lock = Any()

    @Volatile
    private var dbHelper: Helper? = null

    fun create(
        context: Context,
        url: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        referer: String
    ): Long = try {
        val db = helper(context).writableDatabase
        val values = ContentValues().apply {
            put("url", url)
            put("file_name", fileName)
            put("mime_type", mimeType)
            put("total_bytes", totalBytes)
            put("downloaded_bytes", 0L)
            put("status", STATUS_PENDING)
            put("error", "")
            put("file_uri", "")
            put("referer", referer)
            put("created_at", System.currentTimeMillis())
            put("finished_at", 0L)
        }
        val id = db.insert("downloads", null, values)
        trim(context, db)
        id
    } catch (_: Exception) {
        -1L
    }

    fun get(context: Context, id: Long): DownloadEntry? = try {
        helper(context).readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM downloads WHERE id = ?",
            arrayOf(id.toString())
        ).use { cursor ->
            if (cursor.moveToFirst()) readEntry(cursor) else null
        }
    } catch (_: Exception) {
        null
    }

    /** 下载页用：进行中的排前面，其余按创建时间倒序 */
    fun load(context: Context, limit: Int = 300): List<DownloadEntry> = try {
        helper(context).readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM downloads " +
                "ORDER BY CASE status " +
                "WHEN $STATUS_RUNNING THEN 0 WHEN $STATUS_PENDING THEN 1 " +
                "WHEN $STATUS_PAUSED THEN 2 WHEN $STATUS_FAILED THEN 3 " +
                "WHEN $STATUS_DONE THEN 4 ELSE 5 END, created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(readEntry(cursor))
            }
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** 服务启动时把「上次没跑完的」挑出来，让用户能一键续上 */
    fun unfinished(context: Context): List<DownloadEntry> = try {
        helper(context).readableDatabase.rawQuery(
            "SELECT $COLUMNS FROM downloads WHERE status IN (?, ?) ORDER BY created_at ASC",
            arrayOf(STATUS_PENDING.toString(), STATUS_PAUSED.toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(readEntry(cursor))
            }
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun markRunning(context: Context, id: Long, totalBytes: Long): Boolean =
        update(context, id, ContentValues().apply {
            put("status", STATUS_RUNNING)
            put("error", "")
            if (totalBytes > 0) put("total_bytes", totalBytes)
        })

    fun updateProgress(context: Context, id: Long, downloadedBytes: Long) {
        update(context, id, ContentValues().apply {
            put("downloaded_bytes", downloadedBytes)
        })
    }

    fun setTotal(context: Context, id: Long, totalBytes: Long) {
        if (totalBytes <= 0) return
        update(context, id, ContentValues().apply { put("total_bytes", totalBytes) })
    }

    fun setPaused(context: Context, id: Long, downloadedBytes: Long): Boolean =
        update(context, id, ContentValues().apply {
            put("status", STATUS_PAUSED)
            put("downloaded_bytes", downloadedBytes)
            put("error", "")
        })

    fun setPending(context: Context, id: Long): Boolean =
        update(context, id, ContentValues().apply {
            put("status", STATUS_PENDING)
            put("error", "")
        })

    /** 重新下载：清掉进度和落点，旧的已下载文件不主动删（那是用户的东西） */
    fun resetForRetry(context: Context, id: Long): Boolean =
        update(context, id, ContentValues().apply {
            put("status", STATUS_PENDING)
            put("downloaded_bytes", 0L)
            put("total_bytes", 0L)
            put("error", "")
            put("file_uri", "")
            put("finished_at", 0L)
        })

    fun setFailed(context: Context, id: Long, error: String): Boolean =
        update(context, id, ContentValues().apply {
            put("status", STATUS_FAILED)
            put("error", error.take(200))
            put("finished_at", System.currentTimeMillis())
        })

    fun setCanceled(context: Context, id: Long): Boolean =
        update(context, id, ContentValues().apply {
            put("status", STATUS_CANCELED)
            put("downloaded_bytes", 0L)
            put("finished_at", System.currentTimeMillis())
        })

    /** 完成：写入落点、真实文件名（系统可能改名去重）和最终大小 */
    fun finish(
        context: Context,
        id: Long,
        fileUri: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        downloadedBytes: Long
    ): Boolean = update(context, id, ContentValues().apply {
        put("status", STATUS_DONE)
        put("file_uri", fileUri)
        put("file_name", fileName)
        put("mime_type", mimeType)
        put("total_bytes", totalBytes)
        put("downloaded_bytes", downloadedBytes)
        put("error", "")
        put("finished_at", System.currentTimeMillis())
    })

    /** 只删记录，调用方负责先删文件 */
    fun delete(context: Context, id: Long): Boolean = try {
        helper(context).writableDatabase.delete("downloads", "id = ?", arrayOf(id.toString())) > 0
    } catch (_: Exception) {
        false
    }

    fun deleteFinished(context: Context): Int = try {
        helper(context).writableDatabase.delete(
            "downloads",
            "status IN (?, ?, ?)",
            arrayOf(
                STATUS_DONE.toString(),
                STATUS_FAILED.toString(),
                STATUS_CANCELED.toString()
            )
        )
    } catch (_: Exception) {
        0
    }

    fun hasActive(context: Context): Boolean = try {
        helper(context).readableDatabase.rawQuery(
            "SELECT 1 FROM downloads WHERE status IN (?, ?) LIMIT 1",
            arrayOf(STATUS_PENDING.toString(), STATUS_RUNNING.toString())
        ).use { it.moveToFirst() }
    } catch (_: Exception) {
        false
    }

    private fun update(context: Context, id: Long, values: ContentValues): Boolean = try {
        helper(context).writableDatabase
            .update("downloads", values, "id = ?", arrayOf(id.toString())) > 0
    } catch (_: Exception) {
        false
    }

    /** 记录太多时丢掉最旧的已结束条目，避免这个库无限增长 */
    private fun trim(context: Context, db: SQLiteDatabase) {
        try {
            db.execSQL(
                "DELETE FROM downloads WHERE status IN (?, ?, ?) AND id NOT IN (" +
                    "SELECT id FROM downloads WHERE status IN (?, ?, ?) " +
                    "ORDER BY created_at DESC LIMIT $MAX_ENTRIES)",
                arrayOf(
                    STATUS_DONE, STATUS_FAILED, STATUS_CANCELED,
                    STATUS_DONE, STATUS_FAILED, STATUS_CANCELED
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun readEntry(cursor: android.database.Cursor): DownloadEntry = DownloadEntry(
        id = cursor.getLong(0),
        url = cursor.getString(1).orEmpty(),
        fileName = cursor.getString(2).orEmpty(),
        mimeType = cursor.getString(3).orEmpty(),
        totalBytes = cursor.getLong(4),
        downloadedBytes = cursor.getLong(5),
        status = cursor.getInt(6),
        error = cursor.getString(7).orEmpty(),
        fileUri = cursor.getString(8).orEmpty(),
        referer = cursor.getString(9).orEmpty(),
        createdAt = cursor.getLong(10),
        finishedAt = cursor.getLong(11)
    )

    private const val COLUMNS =
        "id, url, file_name, mime_type, total_bytes, downloaded_bytes, status, " +
            "error, file_uri, referer, created_at, finished_at"

    private fun helper(context: Context): Helper =
        dbHelper ?: synchronized(lock) {
            dbHelper ?: Helper(context.applicationContext).also { dbHelper = it }
        }

    fun resetHelperForTest() {
        synchronized(lock) { dbHelper = null }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE downloads (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "url TEXT NOT NULL," +
                    "file_name TEXT NOT NULL DEFAULT ''," +
                    "mime_type TEXT NOT NULL DEFAULT ''," +
                    "total_bytes INTEGER NOT NULL DEFAULT 0," +
                    "downloaded_bytes INTEGER NOT NULL DEFAULT 0," +
                    "status INTEGER NOT NULL DEFAULT 0," +
                    "error TEXT NOT NULL DEFAULT ''," +
                    "file_uri TEXT NOT NULL DEFAULT ''," +
                    "referer TEXT NOT NULL DEFAULT ''," +
                    "created_at INTEGER NOT NULL," +
                    "finished_at INTEGER NOT NULL DEFAULT 0)"
            )
            db.execSQL("CREATE INDEX idx_downloads_status ON downloads(status)")
            db.execSQL("CREATE INDEX idx_downloads_created ON downloads(created_at DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 目前只有 v1
        }
    }
}
