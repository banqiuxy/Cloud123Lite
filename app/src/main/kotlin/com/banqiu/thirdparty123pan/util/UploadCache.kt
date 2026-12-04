package com.banqiu.thirdparty123pan.util

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/**
 * 上传源文件的本地缓存。
 *
 * 为什么必须有这一层：系统文件选择器只返回 content:// URI，而上传引擎要按分片做
 * 随机读取（RandomAccessFile）并计算整个文件的 MD5，必须先落盘成普通文件。
 *
 * 为什么不直接用 provider 的 DISPLAY_NAME 当文件名：DISPLAY_NAME 由第三方 provider
 * 提供，可能含 "/"、".."、控制字符或与已有文件重名。旧实现直接 File(cacheDir, name)，
 * 既可被构造出路径穿越，同名文件之间也会互相覆盖（传上去的是别人的内容）。
 * 云端文件名由调用方单独传入（TransferRepository.addUpload 的 name 参数），
 * 所以这里只生成不会冲突的临时名。
 */
object UploadCache {

    private const val DIR_NAME = "uploads"
    private const val MAX_SUFFIX_LENGTH = 12

    fun directory(context: Context): File =
        File(context.cacheDir, DIR_NAME).apply { if (!isDirectory) mkdirs() }

    /** 读取 provider 的展示名；读不到时退化成路径末段。仅用于云端文件名，不参与本地路径拼接。 */
    fun displayName(context: Context, uri: Uri): String {
        var name: String? = null
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) {
                    cursor.getString(index)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        }
        return name ?: (uri.lastPathSegment ?: "upload_${System.currentTimeMillis()}")
    }

    /**
     * 把 content:// 复制成可随机读取的缓存文件。
     * 失败时删除半成品并抛出 [IOException]，由调用方提示用户，绝不返回一个空壳路径。
     */
    fun import(context: Context, uri: Uri): File {
        if (!directory(context).isDirectory) {
            throw IOException("无法创建上传缓存目录，请清理应用缓存后重试")
        }
        val dest = File.createTempFile("upload-", suffixOf(displayName(context, uri)), directory(context))
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法读取所选文件，请重新选择")
            input.use { source ->
                dest.outputStream().use { target ->
                    val copied = source.copyTo(target, DEFAULT_BUFFER_SIZE * 4)
                    if (copied == 0L) throw IOException("所选文件为空")
                }
            }
        } catch (e: Exception) {
            dest.delete()
            throw when (e) {
                is IOException -> e
                is SecurityException -> IOException("没有读取所选文件的权限，请重新选择", e)
                else -> IOException("读取所选文件失败：${e.message ?: e.javaClass.simpleName}", e)
            }
        }
        return dest
    }

    /** 任务结束后删除对应的缓存副本；只删本对象创建的文件，不碰用户原有文件。 */
    fun cleanup(context: Context, localPath: String?) {
        val path = localPath?.takeIf { it.isNotBlank() } ?: return
        val cacheDir = directory(context)
        val file = File(path)
        if (!file.parentFile?.canonicalPath.equals(cacheDir.canonicalPath)) return
        if (file.isFile) file.delete()
    }

    /**
     * 清理被中断/被手动清空列表后残留的缓存文件。
     *
     * [retainedPaths] 是仍可能被继续上传的任务源文件（等待/进行中/暂停），必须保留；
     * 其余文件不会有任何任务再引用，直接删除。目录是 cacheDir 子目录，删除不影响用户数据。
     */
    fun pruneOrphans(context: Context, retainedPaths: Set<String>) {
        val cacheDir = directory(context)
        val retained = retainedPaths.mapNotNull { path ->
            runCatching { File(path).canonicalPath }.getOrNull()
        }.toSet()
        cacheDir.listFiles()?.forEach { file ->
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (canonical !in retained) {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }
    }

    /** 只保留短小的字母数字扩展名，其余一律丢弃，避免把怪异字符带进文件名。 */
    private fun suffixOf(displayName: String): String? {
        val extension = displayName.substringAfterLast('.', "")
        if (extension.isEmpty() || extension.length > MAX_SUFFIX_LENGTH) return null
        if (!extension.all { it.isLetterOrDigit() }) return null
        return ".$extension"
    }
}
