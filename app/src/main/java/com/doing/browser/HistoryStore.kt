package com.doing.browser

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import java.util.Locale
import java.util.concurrent.Executors

data class HistoryEntry(
    val id: Long,
    val url: String,
    val title: String,
    val visitedAt: Long
)

/**
 * 本机浏览历史。只在 http/https 页面加载完成后记录，不向任何服务上传。
 *
 * 所有写操作排队到单线程执行，读取也从同一线程提交，避免读到尚未落库的那一条。
 */
object HistoryStore {

    private const val DB_NAME = "history.db"
    private const val DB_VERSION = 1
    private const val MAX_ENTRIES = 2_000
    private const val DEDUPE_WINDOW_MS = 5_000L

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "history-db").apply { isDaemon = true }
    }

    @Volatile
    private var dbHelper: Helper? = null

    fun record(context: Context, url: String?, title: String?) {
        val normalized = normalize(url) ?: return
        val safeTitle = cleanTitle(title, normalized)
        val appContext = context.applicationContext

        worker.execute {
            try {
                val db = helper(appContext).writableDatabase
                val now = System.currentTimeMillis()
                db.beginTransaction()
                try {
                    val latest = db.rawQuery(
                        "SELECT id, visited_at FROM history WHERE url = ? " +
                            "ORDER BY visited_at DESC, id DESC LIMIT 1",
                        arrayOf(normalized)
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            cursor.getLong(0) to cursor.getLong(1)
                        } else {
                            null
                        }
                    }

                    if (latest != null && now - latest.second < DEDUPE_WINDOW_MS) {
                        val values = ContentValues().apply {
                            put("visited_at", now)
                            if (safeTitle.isNotBlank()) put("title", safeTitle)
                        }
                        db.update("history", values, "id = ?", arrayOf(latest.first.toString()))
                    } else {
                        val values = ContentValues().apply {
                            put("url", normalized)
                            put("title", safeTitle)
                            put("visited_at", now)
                        }
                        db.insert("history", null, values)
                        db.execSQL(
                            "DELETE FROM history WHERE id NOT IN " +
                                "(SELECT id FROM history ORDER BY visited_at DESC, id DESC LIMIT $MAX_ENTRIES)"
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } catch (_: Exception) {
                // 历史记录失败不能影响网页浏览
            }
        }
    }

    /** 标题经常晚于 onPageFinished 才回调，补写最近一条同 URL 记录 */
    fun updateTitle(context: Context, url: String?, title: String?) {
        val normalized = normalize(url) ?: return
        val safeTitle = cleanTitle(title, normalized)
        if (safeTitle.isBlank()) return
        val appContext = context.applicationContext

        worker.execute {
            try {
                val db = helper(appContext).writableDatabase
                val id = db.rawQuery(
                    "SELECT id FROM history WHERE url = ? ORDER BY visited_at DESC, id DESC LIMIT 1",
                    arrayOf(normalized)
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else null
                }
                if (id != null) {
                    val values = ContentValues().apply { put("title", safeTitle) }
                    db.update("history", values, "id = ?", arrayOf(id.toString()))
                }
            } catch (_: Exception) {
            }
        }
    }

    fun load(context: Context, limit: Int = 500): List<HistoryEntry> {
        val appContext = context.applicationContext
        return try {
            worker.submit<List<HistoryEntry>> {
                val db = helper(appContext).readableDatabase
                db.rawQuery(
                    "SELECT id, url, title, visited_at FROM history " +
                        "ORDER BY visited_at DESC, id DESC LIMIT ?",
                    arrayOf(limit.toString())
                ).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            add(
                                HistoryEntry(
                                    id = cursor.getLong(0),
                                    url = cursor.getString(1),
                                    title = cursor.getString(2),
                                    visitedAt = cursor.getLong(3)
                                )
                            )
                        }
                    }
                }
            }.get()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun delete(context: Context, id: Long): Boolean = runSync {
        helper(context.applicationContext).writableDatabase
            .delete("history", "id = ?", arrayOf(id.toString()))
    }

    fun clear(context: Context): Boolean = runSync {
        helper(context.applicationContext).writableDatabase
            .delete("history", null, null)
    }

    private fun runSync(block: () -> Unit): Boolean = try {
        worker.submit(block).get()
        true
    } catch (_: Exception) {
        false
    }

    private fun normalize(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri.toString()
    }

    private fun cleanTitle(title: String?, url: String): String {
        val normalized = title
            ?.replace(WHITESPACE, " ")
            ?.trim()
            .orEmpty()
        return when {
            normalized.isNotEmpty() -> normalized.take(180)
            else -> Uri.parse(url).host ?: url
        }
    }

    private fun helper(context: Context): Helper =
        dbHelper ?: synchronized(this) {
            dbHelper ?: Helper(context).also { dbHelper = it }
        }

    private val WHITESPACE = Regex("\\s+")

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE history (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "url TEXT NOT NULL," +
                    "title TEXT NOT NULL DEFAULT ''," +
                    "visited_at INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX idx_history_visited ON history(visited_at DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 目前只有 v1，后续升级在这里做迁移
        }
    }
}
