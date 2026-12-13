package com.doing.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * 下载完成后的三件事：打开、安装、分享，以及删除。
 *
 * 两条落点要分别处理：
 *  - API 29+ 是 MediaStore 的 content:// 地址，系统应用本来就能读，直接带 grant 交给它；
 *  - API 26~28 是应用专属目录里的普通文件，必须先过 FileProvider 换成 content://
 *    （直接给 file:// 会触发 FileUriExposedException）。
 *
 * apk 例外：安装器对来源很挑剔，MediaStore 的地址经常被拒，
 * 所以安装前统一复制一份到 cacheDir 再用 FileProvider 交出去。
 */
object DownloadOpener {

    enum class InstallResult { STARTED, NEED_PERMISSION, FAILED }

    /** 给页面用的统一结果：不用关心它是「打开」还是「安装」 */
    enum class Result { OPENED, NEED_INSTALL_PERMISSION, FAILED }

    fun isApk(entry: DownloadEntry): Boolean =
        entry.mimeType.equals(APK_MIME, ignoreCase = true) ||
            entry.fileName.endsWith(".apk", ignoreCase = true)

    fun mimeOf(entry: DownloadEntry): String =
        entry.mimeType.ifBlank { if (isApk(entry)) APK_MIME else "application/octet-stream" }

    fun installOrOpen(context: Context, entry: DownloadEntry): Result {
        if (isApk(entry)) {
            return when (install(context, entry)) {
                InstallResult.STARTED -> Result.OPENED
                InstallResult.NEED_PERMISSION -> Result.NEED_INSTALL_PERMISSION
                InstallResult.FAILED -> Result.FAILED
            }
        }
        return if (openFile(context, entry)) Result.OPENED else Result.FAILED
    }

    /** 用系统里能处理这种类型的应用打开；没有就返回 false */
    fun openFile(context: Context, entry: DownloadEntry): Boolean {
        val uri = uriFor(context, entry) ?: return false
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeOf(entry))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun install(context: Context, entry: DownloadEntry): InstallResult {
        if (!canInstall(context)) return InstallResult.NEED_PERMISSION
        val apk = materializeApk(context, entry) ?: return InstallResult.FAILED
        return installApkFile(context, apk)
    }

    /**
     * 直接安装缓存里已就绪的 apk 文件 —— 在线更新下载完之后走这里。
     *
     * 前提是文件已经在本应用私有目录里（cache/update 之类），
     * 经过 FileProvider 换成 content:// 再交给系统安装器。
     */
    fun installApkFile(context: Context, apk: File): InstallResult {
        if (!canInstall(context)) return InstallResult.NEED_PERMISSION
        val uri = fileUri(context, apk) ?: return InstallResult.FAILED
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, APK_MIME)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            InstallResult.STARTED
        } catch (_: Exception) {
            InstallResult.FAILED
        }
    }

    /**
     * 有没有「安装未知应用」的资格；没有就顺手把设置页顶到用户脸上。
     *
     * 安装器的权限归系统管，给不了就只能引导 —— 用户回来后还得再点一次安装。
     */
    private fun canInstall(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (context.packageManager.canRequestPackageInstalls()) return true
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.packageName)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
        return false
    }

    fun share(context: Context, entry: DownloadEntry): Boolean {
        val uri = uriFor(context, entry) ?: return false
        return try {
            context.startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = mimeOf(entry)
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    context.getString(R.string.download_share_title)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun deleteFile(context: Context, entry: DownloadEntry) {
        val raw = entry.fileUri
        if (raw.isBlank()) return
        try {
            if (raw.startsWith("content://")) {
                context.contentResolver.delete(Uri.parse(raw), null, null)
            } else {
                File(raw).delete()
            }
        } catch (_: Exception) {
        }
    }

    fun exists(context: Context, entry: DownloadEntry): Boolean {
        val raw = entry.fileUri
        if (raw.isBlank()) return false
        if (!raw.startsWith("content://")) return File(raw).exists()
        return try {
            context.contentResolver.query(
                Uri.parse(raw), arrayOf(android.provider.MediaStore.MediaColumns._ID),
                null, null, null
            )?.use { it.moveToFirst() } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun uriFor(context: Context, entry: DownloadEntry): Uri? {
        val raw = entry.fileUri
        if (raw.isBlank()) return null
        if (raw.startsWith("content://")) return Uri.parse(raw)
        val file = File(raw)
        if (!file.exists()) return null
        return fileUri(context, file)
    }

    /** 把内容复制到 cache/apk 下，供安装器读取 */
    private fun materializeApk(context: Context, entry: DownloadEntry): File? = try {
        val dir = File(context.cacheDir, "apk").apply { mkdirs() }
        val name = entry.fileName.ifBlank { "download.apk" }
        val dest = File(dir, if (name.endsWith(".apk", true)) name else "$name.apk")

        val sourceSize = sourceLength(context, entry)
        // 同一个 apk 重新下载过之后，缓存里那份可能是旧版本 —— 大小不一致就必须重抄
        if (!dest.exists() || dest.length() == 0L || (sourceSize > 0 && dest.length() != sourceSize)) {
            val input = (if (entry.fileUri.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(entry.fileUri))
            } else {
                File(entry.fileUri).takeIf { it.exists() }?.inputStream()
            }) ?: return null
            input.use { source ->
                dest.outputStream().use { target -> source.copyTo(target, 128 * 1024) }
            }
        }
        dest
    } catch (_: Exception) {
        null
    }

    /** 读源文件大小；读不到返回 -1，此时按「每次都重抄」处理是安全的 */
    private fun sourceLength(context: Context, entry: DownloadEntry): Long = try {
        if (entry.fileUri.startsWith("content://")) {
            context.contentResolver.openAssetFileDescriptor(Uri.parse(entry.fileUri), "r")
                ?.use { it.length } ?: -1L
        } else {
            File(entry.fileUri).length()
        }
    } catch (_: Exception) {
        -1L
    }

    private fun fileUri(context: Context, file: File): Uri? = try {
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    } catch (_: Exception) {
        null
    }

    private const val APK_MIME = "application/vnd.android.package-archive"
}
