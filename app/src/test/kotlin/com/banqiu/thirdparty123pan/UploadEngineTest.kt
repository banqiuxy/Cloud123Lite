package com.banqiu.thirdparty123pan

import com.banqiu.thirdparty123pan.data.api.ApiService
import com.banqiu.thirdparty123pan.data.db.dao.TransferTaskDao
import com.banqiu.thirdparty123pan.data.db.entity.TransferTaskEntity
import com.banqiu.thirdparty123pan.data.model.*
import com.banqiu.thirdparty123pan.data.transfer.UploadEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class UploadEngineTest {
    private class Fixture(content: String = "abcdefg", slice: Long? = 3) : AutoCloseable {
        val folder = Files.createTempDirectory("cloud123-upload-test").toFile()
        val file = File(folder, "upload.bin").apply { writeText(content) }
        val dao = UploadMemoryDao(TransferTaskEntity(id = 1, name = file.name, size = file.length(), localPath = file.absolutePath))
        val server = MockWebServer().apply { start() }
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        val methods = Collections.synchronizedList(mutableListOf<String>())
        val signatures = Collections.synchronizedList(mutableListOf<S3PartRequest>())
        val puts = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        val uploaded = ConcurrentHashMap<Int, Pair<Long, String>>()
        var initialParts = emptyList<S3PartInfo>()
        var session = UploadRequestData(fileId = 10, bucket = "bucket", key = "key", uploadId = "upload",
            storageNode = "node", rawSliceSize = slice?.let { JsonPrimitive(it) })
        var completeInfo: UploadFileInfoV2? = UploadFileInfoV2(fileId = 20, size = file.length(), etag = md5(file.readBytes()))
        var completeRequest: UploadCompleteV2Request? = null
        var pollMultipart: Boolean? = null
        var failureMethod: String? = null
        var failureCode = 4012
        var listCalls = 0
        var corruptListSize = false
        var corruptListEtag = false
        var omitListEtag = false
        var hideLastPart = false
        var hideLastPartThroughListCall = 0
        var omitPutEtag = false
        var putEtagOverride: String? = null
        var putStatus = 200
        var blockPut = false
        var progress = 0f
        var pollReadyAfter = 1
        var postReturnsPending = false
        var pollCalls = 0
        var conflictOnce = false
        val uploadRequests = mutableListOf<UploadRequest>()
        var apiHttpFailure: String? = null
        val api = proxyApi { method, args ->
            methods.add(method)
            when {
                method == apiHttpFailure -> throw retrofit2.HttpException(
                    retrofit2.Response.error<Any>(403, "secret".toResponseBody()))
                method == failureMethod -> ApiResponse<Any>(failureCode, "secret https://signed.invalid/?token=secret")
                else -> when (method) {
                    "uploadRequest" -> {
                        uploadRequests.add(args[0] as UploadRequest)
                        if (conflictOnce && uploadRequests.size == 1) ApiResponse<UploadRequestData>(CODE_FILE_CONFLICT)
                        else ApiResponse(data = session)
                    }
                    "s3PrepareSingle", "s3PrepareParts" -> {
                        val request = args[0] as S3PartRequest
                        signatures.add(request)
                        ApiResponse(data = S3PartData(presignedUrls =
                            (request.partNumberStart until request.partNumberEnd).associate {
                                it.toString() to server.url("/part/$it?signature=secret").toString()
                            }, headers = mapOf("x-upload-token" to "signed-header", "Content-Type" to "application/octet-stream")))
                    }
                    "s3ListParts" -> {
                        val parts = if (listCalls++ == 0) initialParts else uploaded.entries
                            .filterNot { (hideLastPart || listCalls <= hideLastPartThroughListCall) &&
                                it.key == uploaded.keys.maxOrNull() }
                            .map { (number, value) -> part(number,
                                if (corruptListSize) value.first + 1 else value.first,
                                if (omitListEtag) null else if (corruptListEtag) "wrong-etag" else value.second) }
                        ApiResponse(data = S3ListPartsData(upperParts = parts))
                    }
                    "uploadCompleteV2" -> {
                        completeRequest = args[0] as UploadCompleteV2Request
                        ApiResponse(data = UploadCompleteV2Data(fileInfo = if (postReturnsPending) null else completeInfo))
                    }
                    "uploadCompleteResult" -> {
                        pollMultipart = args[4] as Boolean
                        pollCalls++
                        ApiResponse(data = UploadCompleteV2Data(fileInfo = if (pollCalls >= pollReadyAfter) completeInfo else null,
                            duration = 0))
                    }
                    else -> error("Unexpected call: $method")
                }
            }
        }
        val engine = UploadEngine(api, client, dao)
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    puts.add(request)
                    if (blockPut) return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    val number = request.requestUrl!!.pathSegments.last().toInt()
                    val body = request.body.readByteArray()
                    val etag = putEtagOverride ?: md5(body)
                    if (putStatus in 200..299 && !omitPutEtag) uploaded[number] = body.size.toLong() to etag
                    return MockResponse().setResponseCode(putStatus).apply {
                        if (!omitPutEtag) setHeader("ETag", "\"$etag\"")
                    }
                }
            }
        }
        suspend fun upload() = engine.upload(1) { value, _ -> progress = value }
        override fun close() {
            server.shutdown()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            folder.deleteRecursively()
        }
    }

    @Test fun instantReuseWithoutFileIdOrUploadSessionDoesNotEnterPutOrMerge() = runBlocking {
        Fixture().use { f ->
            f.session = Json.decodeFromString<UploadRequestData>("""{"Reuse":true}""")
            f.upload()
            assertEquals(listOf("uploadRequest"), f.methods.toList())
            assertEquals(0, f.server.requestCount)
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun missingInitialFileIdIsOmittedUntilCompleteReturnsTheRealFile() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.session = f.session.copy(fileId = 0)
            f.upload()
            assertNull(f.completeRequest!!.fileId)
            val json = Json { encodeDefaults = true; explicitNulls = false }
            assertFalse(json.parseToJsonElement(json.encodeToString(f.completeRequest!!)).jsonObject.containsKey("fileId"))
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun missingInitialFileIdDoesNotTurnMissingSessionIntoSuccess() = runBlocking {
        Fixture().use { f ->
            f.session = UploadRequestData()
            assertEquals("上传初始化：缺少 Bucket", expectFailure { f.upload() }.message)
            assertEquals(0, f.server.requestCount)
            assertTrue(f.progress < 1f)
        }
    }

    @Test fun serverSliceSizeDefinesExactBodiesAndHalfOpenRanges() = runBlocking {
        Fixture().use { f ->
            f.upload()
            assertEquals(listOf(3L, 3L, 1L), (1..3).map { f.uploaded[it]!!.first })
            assertEquals(listOf(md5("abc".toByteArray()), md5("def".toByteArray()), md5("g".toByteArray())),
                (1..3).map { f.uploaded[it]!!.second })
            assertEquals(1, f.signatures.single().partNumberStart)
            assertEquals(4, f.signatures.single().partNumberEnd)
            assertTrue(f.completeRequest!!.isMultipart)
            assertEquals(1f, f.progress, 0f)
            assertTrue(f.puts.all { it.method == "PUT" && it.getHeader("x-upload-token") == "signed-header" &&
                it.getHeader("Content-Type") == "application/octet-stream" })
        }
    }

    @Test fun multipartBatchesCoverAllHalfOpenRanges() = runBlocking {
        Fixture(slice = 1).use { f ->
            f.upload()
            assertEquals(listOf(1 to 5, 5 to 8), f.signatures.map { it.partNumberStart to it.partNumberEnd })
            assertEquals(7, f.puts.size)
            assertEquals((1..7).toSet(), f.uploaded.keys.toSet())
        }
    }

    @Test fun veryLargeSliceDoesNotAllocateSliceSizedArray() = runBlocking {
        Fixture(slice = Long.MAX_VALUE).use { f ->
            f.upload()
            assertEquals(7L, f.uploaded[1]!!.first)
            assertFalse(f.completeRequest!!.isMultipart)
        }
    }

    @Test fun singlePartUsesAuthAndCompletesWithoutMultipart() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.upload()
            assertTrue("s3PrepareSingle" in f.methods)
            assertFalse("s3PrepareParts" in f.methods)
            assertFalse("s3ListParts" in f.methods)
            assertFalse(f.completeRequest!!.isMultipart)
            assertEquals(1, f.signatures.single().partNumberStart)
            assertEquals(2, f.signatures.single().partNumberEnd)
            assertEquals(7L, f.uploaded[1]!!.first)
        }
    }

    @Test fun missingOrZeroSliceUsesOneWholeFilePartButRemainsMultipart() = runBlocking {
        for (slice in listOf(null, 0L)) Fixture(slice = slice).use { f ->
            f.upload()
            assertTrue(f.completeRequest!!.isMultipart)
            assertEquals(7L, f.uploaded[1]!!.first)
            assertTrue("s3PrepareParts" in f.methods)
            assertTrue("s3ListParts" in f.methods)
            assertFalse("s3PrepareSingle" in f.methods)
            assertEquals(1, f.signatures.single().partNumberStart)
            assertEquals(2, f.signatures.single().partNumberEnd)
        }
    }

    @Test fun status255OnlyPollsAndKeepsSessionMultipartFlag() = runBlocking {
        for (slice in listOf(3L, 100L, null)) Fixture(slice = slice).use { f ->
            f.session = f.session.copy(rawUploadFileStatus = JsonPrimitive("255"))
            f.upload()
            assertEquals(listOf("uploadRequest", "uploadCompleteResult"), f.methods.toList())
            assertEquals(slice == null || slice < 7L, f.pollMultipart)
            assertEquals(0, f.server.requestCount)
            assertNull(f.completeRequest)
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun pendingCompletePollsAndValidatesReturnedFileInfo() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.postReturnsPending = true
            f.upload()
            assertEquals(1, f.pollCalls)
            assertEquals(false, f.pollMultipart)
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun matchingExistingPartSkipsPutAndNormalizesQuotedEtag() = runBlocking {
        Fixture().use { f ->
            val etag = md5("abc".toByteArray())
            f.initialParts = listOf(part(1, 3, "\"${etag.uppercase()}\""))
            f.uploaded[1] = 3L to etag
            f.upload()
            assertEquals(2, f.puts.size)
            assertFalse(f.puts.any { it.requestUrl!!.pathSegments.last() == "1" })
        }
    }

    @Test fun staleSizeMissingEtagAndWrongEtagCannotSkipExistingPart() = runBlocking {
        for (invalid in listOf(part(1, 2, md5("abc".toByteArray())), part(1, 3, null), part(1, 3, "bad"))) {
            Fixture().use { f ->
                f.initialParts = listOf(invalid)
                f.upload()
                assertTrue(f.puts.any { it.requestUrl!!.pathSegments.last() == "1" })
            }
        }
    }

    @Test fun lastPartMustHaveExactSizeBeforeSkipping() = runBlocking {
        Fixture().use { f ->
            f.initialParts = listOf(part(3, 2, md5("g".toByteArray())))
            f.upload()
            assertTrue(f.puts.any { it.requestUrl!!.pathSegments.last() == "3" })
        }
    }

    @Test fun incompleteOrMismatchedConfirmationNeverCompletesAndRetriesAreBounded() = runBlocking {
        for (mode in 0..3) Fixture().use { f ->
            f.hideLastPart = mode == 0
            f.corruptListSize = mode == 1
            f.corruptListEtag = mode == 2
            f.omitListEtag = mode == 3
            val error = expectFailure { f.upload() }
            assertTrue(error.message!!.contains("确认上传分片"))
            assertFalse("uploadCompleteV2" in f.methods)
            assertTrue(f.listCalls <= 11)
            assertTrue(f.puts.size <= 6)
            assertTrue(f.progress < 1f)
        }
    }

    @Test fun missingPartCanBeRepairedOnceBeforeComplete() = runBlocking {
        Fixture().use { f ->
            f.hideLastPartThroughListCall = 6
            f.upload()
            assertEquals(4, f.puts.size)
            assertEquals(7, f.listCalls)
            assertNotNull(f.completeRequest)
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun successfulPutWithoutEtagIsRejected() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.omitPutEtag = true
            val error = expectFailure { f.upload() }
            assertTrue(error.message!!.contains("ETag"))
            assertFalse("uploadCompleteV2" in f.methods)
            assertEquals(3, f.puts.size)
        }
    }

    @Test fun md5ShapedPutEtagMustMatchLocalContentForSingleAndMultipart() = runBlocking {
        for (slice in listOf(3L, 100L, null)) Fixture(slice = slice).use { f ->
            f.putEtagOverride = "0".repeat(32)
            val error = expectFailure { f.upload() }
            assertTrue(error.message!!.contains("ETag 与本地 MD5 不一致"))
            assertNull(f.completeRequest)
            assertTrue(f.progress < 1f)
        }
    }

    @Test fun opaqueProviderEtagIsAcceptedAndUsedForConfirmation() = runBlocking {
        for (slice in listOf(3L, 100L)) Fixture(slice = slice).use { f ->
            f.putEtagOverride = "provider-object-tag"
            f.upload()
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun apiErrorsIncludeStageAndBusinessCodeWithoutResponseSecrets() = runBlocking {
        val stages = mapOf("uploadRequest" to "上传初始化", "s3PrepareSingle" to "获取单片签名",
            "s3PrepareParts" to "获取分片签名", "s3ListParts" to "查询已有分片",
            "uploadCompleteV2" to "合并上传", "uploadCompleteResult" to "查询上传结果")
        for ((method, stage) in stages) Fixture(slice = if (method == "s3PrepareSingle") 100 else 3).use { f ->
            f.failureMethod = method
            if (method == "uploadCompleteResult") f.session = f.session.copy(rawUploadFileStatus = JsonPrimitive(255))
            val error = expectFailure { f.upload() }
            assertTrue(error is ApiException)
            assertEquals(4012, (error as ApiException).code)
            assertTrue(error.message!!.contains(stage))
            assertTrue(error.message!!.contains("4012"))
            assertFalse(error.message!!.contains("secret"))
            assertFalse(error.message!!.contains("https://"))
        }
    }

    @Test fun putHttpFailureDoesNotExposeSignedUrl() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.putStatus = 403
            val error = expectFailure { f.upload() }
            assertEquals("上传分片 PUT：HTTP 403", error.message)
            assertNull(f.completeRequest)
        }
    }

    @Test fun apiHttpFailureIncludesStageAndStatusOnly() = runBlocking {
        Fixture().use { f ->
            f.apiHttpFailure = "uploadRequest"
            assertEquals("上传初始化：HTTP 403", expectFailure { f.upload() }.message)
        }
    }

    @Test fun conflictUsesOverwriteRequest() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.conflictOnce = true
            f.upload()
            assertEquals(listOf(0, 1), f.uploadRequests.map { it.duplicate })
        }
    }

    @Test fun finalSizeAndEtagMustMatchWhenPresent() = runBlocking {
        for (info in listOf(UploadFileInfoV2(fileId = 20, size = 6),
            UploadFileInfoV2(fileId = 20, etag = "wrong"))) Fixture(slice = 100).use { f ->
            f.completeInfo = info
            assertTrue(expectFailure { f.upload() }.message!!.contains("上传完成校验"))
            assertTrue(f.progress < 1f)
        }
    }

    @Test fun absentFinalSizeAndEtagAreAllowed() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.completeInfo = UploadFileInfoV2(fileId = 20)
            f.upload()
            assertEquals(1f, f.progress, 0f)
        }
    }

    @Test fun pauseCancelsBlockedSynchronousPut() = runBlocking {
        Fixture(slice = 100).use { f ->
            f.blockPut = true
            val job = launch(Dispatchers.IO) { f.upload() }
            withContext(Dispatchers.IO) { assertNotNull(f.server.takeRequest(2, TimeUnit.SECONDS)) }
            withTimeout(2000) { job.cancelAndJoin() }
            assertNull(f.completeRequest)
            assertTrue(f.progress < 1f)
        }
    }

    @Test fun serializationMatchesWebsiteFieldsAndAcceptsNumericStrings() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val session = json.decodeFromString<UploadRequestData>("""{"SliceSize":"3","UploadFileStatus":"255"}""")
        assertEquals(3L, session.sliceSize ?: -1L)
        assertEquals(255, session.uploadFileStatus ?: -1)
        assertNull(json.decodeFromString<UploadRequestData>("""{"SliceSize":null}""").sliceSize)
        val part = json.decodeFromString<S3PartInfo>("""{"PartNumber":"2","Size":"3","ETag":"abc"}""")
        assertEquals(2, part.partNumber)
        assertEquals(3L, part.size ?: -1L)
        assertEquals("abc", part.effectiveEtag)
        val requests = listOf(
            json.encodeToString(S3ListPartsRequest("b", "k", "u", "n")),
            json.encodeToString(S3PartRequest("b", "k", 1, 2, "u", "n")),
            json.encodeToString(UploadCompleteV2Request(1, "b", 3, "k", false, "u", "n")))
        for (request in requests) {
            val body = json.parseToJsonElement(request).jsonObject
            assertEquals("n", body["StorageNode"]!!.jsonPrimitive.content)
            assertFalse(body.containsKey("storageNode"))
        }
        val signature = json.decodeFromString<S3PartData>("""{"presignedUrls":{"1":"https://example.invalid"},"headers":{"x-token":"value"}}""")
        assertEquals("value", signature.headers["x-token"])
        assertNotNull(signature.allUrls["1"])
        assertNull(json.decodeFromString<UploadFileInfoV2>("""{"FileId":20}""").size)
    }

    companion object {
        private fun md5(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        private fun part(number: Int, size: Long, etag: String?) = S3PartInfo(
            rawPartNumber = JsonPrimitive(number), rawSize = JsonPrimitive(size), etag = etag)
        private fun proxyApi(handler: (String, Array<out Any?>) -> Any): ApiService = Proxy.newProxyInstance(
            ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
            handler(method.name, args ?: emptyArray())
        } as ApiService
        private suspend fun expectFailure(block: suspend () -> Unit): Exception {
            try { block() } catch (e: Exception) { return e }
            throw AssertionError("Expected upload failure")
        }
    }
}

private class UploadMemoryDao(var task: TransferTaskEntity) : TransferTaskDao {
    override fun observeAll(): Flow<List<TransferTaskEntity>> = flowOf(listOf(task))
    override suspend fun getById(id: Long) = task.takeIf { it.id == id }
    override suspend fun getByStatuses(statuses: List<Int>) = listOf(task).filter { it.status in statuses }
    override suspend fun insert(task: TransferTaskEntity): Long { this.task = task; return task.id }
    override suspend fun update(task: TransferTaskEntity) { this.task = task }
    override suspend fun updateStatus(id: Long, status: Int) { task = task.copy(status = status) }
    override suspend fun updateProgress(id: Long, progress: Float, speed: Long) { task = task.copy(progress = progress, speed = speed) }
    override suspend fun finish(id: Long, status: Int, finishTime: Long) { task = task.copy(status = status, finishTime = finishTime) }
    override suspend fun updateError(id: Long, error: String?) { task = task.copy(error = error) }
    override suspend fun updateUrl(id: Long, url: String?) { task = task.copy(url = url) }
    override suspend fun delete(id: Long) {}
    override suspend fun clearFinished() {}
}
