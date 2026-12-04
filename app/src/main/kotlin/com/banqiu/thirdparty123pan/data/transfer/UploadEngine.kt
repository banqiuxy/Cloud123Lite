package com.banqiu.thirdparty123pan.data.transfer

import com.banqiu.thirdparty123pan.data.api.ApiService
import com.banqiu.thirdparty123pan.data.db.dao.TransferTaskDao
import com.banqiu.thirdparty123pan.data.model.*
import com.banqiu.thirdparty123pan.di.TransferHttpClient
import com.banqiu.thirdparty123pan.util.Md5Utils
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonNull
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import retrofit2.HttpException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/** 对齐官网 Web：服务端 SliceSize、单片签名、分片确认与 v2 完成轮询。 */
@Singleton
class UploadEngine @Inject constructor(
    private val api: ApiService,
    @TransferHttpClient private val transferClient: OkHttpClient,
    private val dao: TransferTaskDao
) {
    suspend fun upload(taskId: Long, onProgress: (Float, Long) -> Unit) = withContext(Dispatchers.IO) {
        val task = dao.getById(taskId) ?: return@withContext
        val file = File(task.localPath ?: throw IOException("本地文件不存在"))
        if (!file.isFile || file.length() == 0L) throw IOException("本地文件不存在或为空")
        val fileSize = file.length()
        val context = currentCoroutineContext()
        var lastMd5ReportAt = 0L
        var lastMd5Progress = -1f
        val md5 = Md5Utils.md5(file) { p ->
            context.ensureActive()
            val now = System.currentTimeMillis()
            if (p >= 1f || now - lastMd5ReportAt >= 150L || p - lastMd5Progress >= 0.02f) {
                lastMd5ReportAt = now
                lastMd5Progress = p
                onProgress(0.01f + p * 0.09f, 0L)
            }
        }
        val request = UploadRequest(etag = md5, fileName = task.name,
            parentFileId = task.remoteDirId, size = fileSize)
        var response = apiCall("上传初始化") { api.uploadRequest(request) }
        if (response.code == CODE_FILE_CONFLICT) {
            response = apiCall("同名覆盖初始化") { api.uploadRequest(request.copy(duplicate = 1)) }
        }
        val data = checked("上传初始化", response) ?: throw IOException("上传初始化：响应为空")
        // 官网先处理 Reuse；秒传成功并不依赖后续分片会话的 FileId/Bucket/UploadId。
        if (data.reuse) {
            onProgress(1f, 0L)
            return@withContext
        }
        val fileId = data.effectiveFileId.takeIf { it > 0L }
        val bucket = data.bucket.required("Bucket")
        val key = data.key.required("Key")
        val uploadId = data.uploadId.required("UploadId")
        val storageNode = data.storageNode.required("StorageNode")
        val declaredSliceSize = data.sliceSize ?: 0L
        if (declaredSliceSize < 0L ||
            (data.rawSliceSize != null && data.rawSliceSize != JsonNull && data.sliceSize == null)) {
            throw IOException("上传初始化：SliceSize 无效")
        }
        // 官网缺失/零 SliceSize 时以文件大小切一片；255 在切片前直接进入轮询。
        val partSize = declaredSliceSize.takeIf { it > 0L } ?: fileSize
        val isOnePart = declaredSliceSize > 0L && fileSize <= declaredSliceSize
        val completeRequest = UploadCompleteV2Request(fileId, bucket, fileSize, key,
            !isOnePart, uploadId, storageNode)
        if (data.uploadFileStatus != 255) {
            if (isOnePart) {
                val signed = prepare(S3PartRequest(bucket, key, 1, 2, uploadId, storageNode), true)
                putWithRetry(file, 0, fileSize, signed, 1, md5)
                onProgress(0.94f, 0L)
            } else {
                val count = (fileSize - 1L) / partSize + 1L
                if (count > Int.MAX_VALUE - 4L) throw IOException("上传初始化：分片数量超出支持范围")
                uploadMultipart(file, fileSize, partSize, count.toInt(),
                    S3ListPartsRequest(bucket, key, uploadId, storageNode), onProgress)
            }
        }
        onProgress(0.96f, 0L)
        val complete = if (data.uploadFileStatus == 255) null else {
            checked("合并上传", apiCall("合并上传") { api.uploadCompleteV2(completeRequest) })
        }
        val fileInfo = awaitComplete(completeRequest, complete)
        if (fileInfo.size != null && fileInfo.size != fileSize) {
            throw IOException("上传完成校验：云端 Size 与本地文件不一致")
        }
        if (fileInfo.etag != null && normalizeEtag(fileInfo.etag) != normalizeEtag(md5)) {
            throw IOException("上传完成校验：云端 Etag 与本地文件不一致")
        }
        currentCoroutineContext().ensureActive()
        onProgress(1f, 0L)
    }

    private suspend fun uploadMultipart(
        file: File,
        fileSize: Long,
        partSize: Long,
        totalParts: Int,
        session: S3ListPartsRequest,
        onProgress: (Float, Long) -> Unit
    ) {
        fun length(part: Int) = minOf(partSize, fileSize - (part - 1L) * partSize)
        val etags = java.util.concurrent.ConcurrentHashMap<Int, String>()
        // 已有分片必须长度正确，且 ETag 与本地对应区段 MD5 一致才可跳过。
        val existing = listParts(session, "查询已有分片").groupBy { it.partNumber }
        for ((number, entries) in existing) {
            if (number !in 1..totalParts || entries.size != 1) continue
            val part = entries.single()
            val etag = normalizeEtag(part.effectiveEtag)
            if (part.size == length(number) && etag.isNotEmpty() &&
                etag == partMd5(file, (number - 1L) * partSize, length(number))) {
                etags[number] = etag
            }
        }
        val reporter = UploadProgressReporter(fileSize, etags.keys.sumOf { length(it) }, onProgress)
        reporter.report(force = true)
        for (start in 1..totalParts step 4) {
            currentCoroutineContext().ensureActive()
            val end = minOf(start + 3, totalParts)
            val pending = (start..end).filter { !etags.containsKey(it) }
            if (pending.isEmpty()) continue
            val signed = prepare(session.partRequest(pending.first(), pending.last() + 1), false)
            coroutineScope {
                for (number in pending) launch {
                    val signature = if (signed.allUrls[number.toString()].isNullOrBlank()) {
                        prepare(session.partRequest(number, number + 1), false)
                    } else signed
                    val offset = (number - 1L) * partSize
                    val localMd5 = partMd5(file, offset, length(number))
                    etags[number] = putWithRetry(file, offset, length(number), signature, number, localMd5)
                    reporter.addUploaded(length(number))
                }
            }
            reporter.report(force = true)
        }

        // 缺失、长度错误或 ETag 不一致都不能进入合并；仅补传一轮，避免无界等待。
        suspend fun missingParts(): List<Int> {
            val listed = listParts(session, "确认上传分片").groupBy { it.partNumber }
            return (1..totalParts).filter { number ->
                val entries = listed[number]
                val part = entries?.singleOrNull()
                part == null || part.size != length(number) ||
                    normalizeEtag(part.effectiveEtag).isEmpty() ||
                    normalizeEtag(part.effectiveEtag) != etags[number]
            }
        }
        suspend fun confirm(): List<Int> {
            var missing = missingParts()
            repeat(4) {
                if (missing.isEmpty()) return missing
                delay(1000L)
                missing = missingParts()
            }
            return missing
        }
        var missing = confirm()
        if (missing.isNotEmpty()) {
            for (number in missing) {
                val signed = prepare(session.partRequest(number, number + 1), false)
                val offset = (number - 1L) * partSize
                val localMd5 = partMd5(file, offset, length(number))
                etags[number] = putWithRetry(file, offset, length(number), signed, number, localMd5)
            }
            missing = confirm()
        }
        if (missing.isNotEmpty()) {
            throw IOException("确认上传分片：分片缺失或 Size/ETag 不匹配（${missing.size}/$totalParts），已中止合并")
        }
    }

    private suspend fun prepare(request: S3PartRequest, single: Boolean): S3PartData {
        val stage = if (single) "获取单片签名" else "获取分片签名"
        val response = apiCall(stage) {
            if (single) api.s3PrepareSingle(request) else api.s3PrepareParts(request)
        }
        return checked(stage, response) ?: throw IOException("$stage：响应为空")
    }

    private suspend fun listParts(request: S3ListPartsRequest, stage: String): List<S3PartInfo> =
        checked(stage, apiCall(stage) { api.s3ListParts(request) })?.allParts
            ?: throw IOException("$stage：响应为空")

    private suspend fun awaitComplete(
        request: UploadCompleteV2Request,
        initial: UploadCompleteV2Data?
    ): UploadFileInfoV2 {
        var result = initial
        repeat(30) { attempt ->
            result?.fileInfo?.takeIf { it.fileId > 0L }?.let { return it }
            // 255 或 POST 未返回信息时先立即 GET，再按响应间隔有限轮询。
            if (attempt > 0) delay((result?.duration ?: 2).coerceIn(1, 10) * 1000L)
            result = checked("查询上传结果", apiCall("查询上传结果") {
                api.uploadCompleteResult(request.fileId, request.bucket, request.fileSize,
                    request.key, request.isMultipart, request.uploadId, request.storageNode)
            })
        }
        return result?.fileInfo?.takeIf { it.fileId > 0L }
            ?: throw IOException("查询上传结果：确认超时，服务端未返回有效文件信息")
    }

    private suspend fun putWithRetry(
        file: File, offset: Long, length: Long, signed: S3PartData, number: Int, localMd5: String
    ): String {
        val url = signed.allUrls[number.toString()]?.takeIf { it.isNotBlank() }
            ?: throw IOException("获取上传签名：缺少分片 $number 地址")
        var lastError: IOException? = null
        repeat(3) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                val etag = put(file, offset, length, url, signed.headers)
                // MD5 格式校验内容；其他格式仅要求存在，并用于后续列表确认。
                if (Regex("[0-9a-f]{32}").matches(etag) && etag != localMd5) {
                    throw IOException("上传分片 PUT：ETag 与本地 MD5 不一致")
                }
                return etag
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                lastError = e
                if (attempt < 2) delay((attempt + 1) * 250L)
            }
        }
        throw lastError ?: IOException("上传分片 PUT：失败")
    }

    private suspend fun put(
        file: File, offset: Long, length: Long, url: String, headers: Map<String, String>
    ): String = coroutineScope {
        val context = currentCoroutineContext()
        val request = try {
            Request.Builder().url(url).apply {
                headers.forEach { (name, value) -> header(name, value) }
            }.put(FileRangeBody(file, offset, length, context)).build()
        } catch (_: IllegalArgumentException) {
            throw IOException("上传分片 PUT：签名地址或请求头无效")
        }
        val call = transferClient.newCall(request)
        // 独立子协程在取消开始时关闭同步 execute 的阻塞 socket。
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("上传分片 PUT：HTTP ${response.code}")
                normalizeEtag(response.header("ETag")).takeIf { it.isNotEmpty() }
                    ?: throw IOException("上传分片 PUT：成功响应缺少 ETag")
            }
        } catch (e: IOException) {
            context.ensureActive()
            // OkHttp 异常可能携带完整签名 URL，提示只保留本阶段安全信息。
            if (e.message?.startsWith("上传分片 PUT：") == true) throw e
            throw IOException("上传分片 PUT：网络或本地读取失败")
        } finally {
            cancellation.cancel()
        }
    }

    private suspend fun partMd5(file: File, offset: Long, length: Long): String {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(64 * 1024)
        RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            var remaining = length
            while (remaining > 0L) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IOException("校验已有分片：本地文件长度发生变化")
                digest.update(buffer, 0, count)
                remaining -= count
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun <T> apiCall(stage: String, block: suspend () -> ApiResponse<T>): ApiResponse<T> =
        try {
            block()
        } catch (e: HttpException) {
            throw IOException("$stage：HTTP ${e.code()}")
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw IOException("$stage：网络请求失败")
        }

    private fun <T> checked(stage: String, response: ApiResponse<T>): T? {
        if (!response.isSuccess) throw ApiException(response.code, "${stage}失败（业务码 ${response.code}）")
        return response.data
    }

    private fun String?.required(field: String): String =
        this?.takeIf { it.isNotBlank() } ?: throw IOException("上传初始化：缺少 $field")

    private fun S3ListPartsRequest.partRequest(start: Int, end: Int) =
        S3PartRequest(bucket, key, start, end, uploadId, storageNode)
}

private fun normalizeEtag(value: String?): String = value?.trim()?.removeSurrounding("\"")?.trim()?.lowercase().orEmpty()

/** 固定缓冲区流式读取区段，重试时重新打开文件，不按 SliceSize 分配内存。 */
private class FileRangeBody(
    private val file: File,
    private val offset: Long,
    private val length: Long,
    private val context: CoroutineContext
) : RequestBody() {
    override fun contentType(): MediaType? = null
    override fun contentLength(): Long = length
    override fun writeTo(sink: BufferedSink) {
        val buffer = ByteArray(64 * 1024)
        RandomAccessFile(file, "r").use { input ->
            if (offset < 0L || length < 0L || offset > input.length() || length > input.length() - offset) {
                throw IOException("上传分片 PUT：本地文件长度发生变化")
            }
            input.seek(offset)
            var remaining = length
            while (remaining > 0L) {
                context.ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IOException("上传分片 PUT：本地文件读取不完整")
                sink.write(buffer, 0, count)
                remaining -= count
            }
        }
    }
}
