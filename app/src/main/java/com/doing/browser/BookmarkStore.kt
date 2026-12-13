package com.doing.browser

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import java.util.Locale
import java.util.concurrent.Executors

data class BookmarkEntry(
    val id: Long,
    val url: String,
    val title: String,
    val createdAt: Long
)

/**
 * 首页宫格里的书签。只存本机，不上传。
 *
 * 和 [HistoryStore] 一样把所有写操作排队到单线程，读写不会互相踩。
 * 首次建库时塞入 6 个默认站点——这样首页开箱有内容，同时用户又能自己删改，
 * 不像原来那样写死在 HTML 里、想删都删不掉。
 */
object BookmarkStore {

    private const val DB_NAME = "bookmarks.db"
    private const val DB_VERSION = 1

    /** 宫格上限：再多首页就变成导航站了，和「极简」的定位不符 */
    const val MAX_ENTRIES = 24

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bookmark-db").apply { isDaemon = true }
    }

    @Volatile
    private var dbHelper: Helper? = null

    fun load(context: Context): List<BookmarkEntry> {
        val appContext = context.applicationContext
        return try {
            worker.submit<List<BookmarkEntry>> {
                helper(appContext).readableDatabase.rawQuery(
                    "SELECT id, url, title, created_at FROM bookmarks " +
                        "ORDER BY created_at ASC, id ASC",
                    null
                ).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            add(
                                BookmarkEntry(
                                    id = cursor.getLong(0),
                                    url = cursor.getString(1),
                                    title = cursor.getString(2),
                                    createdAt = cursor.getLong(3)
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

    /** @return true 表示新加了一条；false 表示已存在或已满 */
    fun add(context: Context, url: String, title: String): AddResult {
        val normalized = normalize(url) ?: return AddResult.INVALID
        val safeTitle = cleanTitle(title, normalized)
        val appContext = context.applicationContext
        return try {
            worker.submit<AddResult> {
                val db = helper(appContext).writableDatabase
                val exists = db.rawQuery(
                    "SELECT 1 FROM bookmarks WHERE url = ? LIMIT 1",
                    arrayOf(normalized)
                ).use { it.moveToFirst() }

                val count = db.rawQuery("SELECT COUNT(*) FROM bookmarks", null).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }

                when {
                    exists -> AddResult.EXISTS
                    count >= MAX_ENTRIES -> AddResult.FULL
                    else -> {
                        val values = ContentValues().apply {
                            put("url", normalized)
                            put("title", safeTitle)
                            put("created_at", System.currentTimeMillis())
                        }
                        if (db.insert("bookmarks", null, values) > 0) {
                            AddResult.ADDED
                        } else {
                            AddResult.INVALID
                        }
                    }
                }
            }.get()
        } catch (_: Exception) {
            AddResult.INVALID
        }
    }

    fun remove(context: Context, id: Long): Boolean = try {
        // 显式 Int：lambda 同时符合 Runnable 与 Callable，不写类型参数会选到 Runnable
        worker.submit<Int> {
            helper(context.applicationContext).writableDatabase
                .delete("bookmarks", "id = ?", arrayOf(id.toString()))
        }.get() > 0
    } catch (_: Exception) {
        false
    }

    /** 菜单里判断「这个页面是不是已经收藏过」 */
    fun contains(context: Context, url: String?): Boolean {
        val normalized = normalize(url) ?: return false
        return try {
            worker.submit<Boolean> {
                helper(context.applicationContext).readableDatabase.rawQuery(
                    "SELECT 1 FROM bookmarks WHERE url = ? LIMIT 1",
                    arrayOf(normalized)
                ).use { it.moveToFirst() }
            }.get()
        } catch (_: Exception) {
            false
        }
    }

    enum class AddResult { ADDED, EXISTS, FULL, INVALID }

    private fun normalize(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        // 去掉 #fragment，并把站点根地址的结尾斜杠抹平：
        // 内核给的常是 https://github.com/，而书签里存的是 https://github.com，
        // 不归一的话同一个站点会被当成两条。
        val path = uri.path.orEmpty()
        val builder = uri.buildUpon().fragment(null)
        if ((path.isEmpty() || path == "/") && uri.query == null) builder.path("")
        return builder.build().toString()
    }

    private fun cleanTitle(title: String?, url: String): String {
        val normalized = title?.replace(WHITESPACE, " ")?.trim().orEmpty()
        return when {
            normalized.isNotEmpty() -> normalized.take(40)
            else -> Uri.parse(url).host ?: url
        }.ifBlank { url }
    }

    private fun helper(context: Context): Helper =
        dbHelper ?: synchronized(this) {
            dbHelper ?: Helper(context).also { dbHelper = it }
        }

    private val WHITESPACE = Regex("\\s+")

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE bookmarks (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "url TEXT NOT NULL," +
                    "title TEXT NOT NULL DEFAULT ''," +
                    "created_at INTEGER NOT NULL)"
            )
            db.execSQL("CREATE UNIQUE INDEX idx_bookmarks_url ON bookmarks(url)")

            // 开箱内容；时间戳递增，保证首页顺序和这份列表一致
            val now = System.currentTimeMillis()
            DEFAULT_SITES.forEachIndexed { index, (title, url) ->
                db.execSQL(
                    "INSERT INTO bookmarks (url, title, created_at) VALUES (?, ?, ?)",
                    arrayOf(url, title, now + index)
                )
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 目前只有 v1，后续升级在这里做迁移
        }
    }

    private val DEFAULT_SITES = listOf(
        "必应" to "https://www.bing.com",
        "知乎" to "https://www.zhihu.com",
        "哔哩哔哩" to "https://www.bilibili.com",
        "微博" to "https://weibo.com",
        "GitHub" to "https://github.com",
        "百度" to "https://www.baidu.com"
    )
}
