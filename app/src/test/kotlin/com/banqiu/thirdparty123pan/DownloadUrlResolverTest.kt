package com.banqiu.thirdparty123pan

import com.banqiu.thirdparty123pan.data.model.DownloadInfoData
import com.banqiu.thirdparty123pan.data.transfer.DownloadUrlRewriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DownloadUrlResolverTest {
    private class Fixture : AutoCloseable {
        val server = MockWebServer().apply { start() }
        val bodyReads = AtomicInteger()
        val bodyCloses = AtomicInteger()
        val bodyStarted = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder()
            .readTimeout(30, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) { calls.incrementAndGet() }
                override fun canceled(call: Call) { cancelled.countDown() }
            })
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val original = response.body ?: return@addNetworkInterceptor response
                val source = object : ForwardingSource(original.source()) {
                    override fun read(sink: okio.Buffer, byteCount: Long): Long {
                        bodyReads.incrementAndGet()
                        bodyStarted.countDown()
                        return super.read(sink, byteCount)
                    }
                    override fun close() {
                        bodyCloses.incrementAndGet()
                        super.close()
                    }
                }.buffer()
                response.newBuilder().body(object : ResponseBody() {
                    override fun contentType() = original.contentType()
                    override fun contentLength() = original.contentLength()
                    override fun source(): BufferedSource = source
                }).build()
            }.build()

        fun binary() = MockResponse().setHeader("Content-Type", "application/octet-stream").setBody("binary")
        // 声明大响应但不发送完整内容；错误地读 body 会阻塞，不需要休眠服务器线程。
        fun blockedBody(mime: String) = MockResponse().setHeader("Content-Type", mime)
            .setBody("").setHeader("Content-Length", 5_000_000_000L)
        fun takeRequest(): RecordedRequest = server.takeRequest(3, TimeUnit.SECONDS)
            ?: throw AssertionError("未收到预期请求")
        suspend fun resolve(url: String) = DownloadUrlRewriter.resolve(url, client)

        override fun close() {
            client.dispatcher.cancelAll()
            server.shutdown()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private suspend fun expectFailure(vararg parts: String, block: suspend () -> Unit) {
        try { block() } catch (e: IOException) {
            parts.forEach { assertTrue("Missing $it in ${e.message}", e.message.orEmpty().contains(it)) }
            assertFalse(e.message.orEmpty().contains("secret-signature"))
            assertFalse(e.message.orEmpty().contains("http://"))
            assertFalse(e.message.orEmpty().contains("https://"))
            assertNull("异常链不能暴露包含签名 URL 的底层异常", e.cause)
            return
        }
        throw AssertionError("Expected an explicit resolver failure")
    }

    @Test fun binaryIgnoringRangeReturnsFinalRequestUrlWithoutReadingDelayedBody() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/binary?signature=secret-signature%2B%2F%3D&part=2"))
            f.server.enqueue(f.blockedBody("application/octet-stream"))
            val expected = f.server.url("/binary?signature=secret-signature%2B%2F%3D&part=2").toString()
            assertEquals(expected, withTimeout(2500) { f.resolve(f.server.url("/start").toString()) })
            assertEquals(0, f.bodyReads.get())
            assertEquals(2, f.bodyCloses.get())
            assertEquals("bytes=0-0", f.takeRequest().getHeader("Range"))
            assertEquals("bytes=0-0", f.takeRequest().getHeader("Range"))
        }
    }

    @Test fun attachmentWinsOverHtmlAndJsonMimeTypes() = runBlocking {
        Fixture().use { f ->
            for (mime in listOf("text/html", "application/json")) {
                f.server.enqueue(f.blockedBody(mime)
                    .setHeader("Content-Disposition", "ATTACHMENT; filename=payload.bin"))
                val url = f.server.url("/attachment?mime=${mime.substringAfter('/')}").toString()
                assertEquals(url, withTimeout(2500) { f.resolve(url) })
            }
            assertEquals(0, f.bodyReads.get())
        }
    }

    @Test fun plainTextFilesWithoutAttachmentHeaderNeverReadBodyOrParseWrappers() = runBlocking {
        Fixture().use { f ->
            for (code in listOf(200, 206)) {
                f.server.enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type", "text/plain")
                    .setBody("{\"url\":\"https://not-a-redirect.example.test/file\"}")
                    .setHeader("Content-Length", 5_000_000_000L))
                val url = f.server.url("/notes.txt?code=$code").toString()
                assertEquals(url, withTimeout(2500) { f.resolve(url) })
            }
            assertEquals(0, f.bodyReads.get())
            assertEquals(2, f.server.requestCount)
        }
    }

    @Test fun explicitHtmlFilesWithoutAttachmentHeaderNeverReadOrFollowTheirLinks() = runBlocking {
        Fixture().use { f ->
            for (path in listOf("/document.html", "/document.HTM", "/document.xhtml", "/named-file")) {
                val response = MockResponse().setHeader("Content-Type", "text/html")
                    .setBody("<a href='https://ordinary-link.example.test/'>页面链接</a>")
                    .setHeader("Content-Length", 5_000_000_000L)
                if (path == "/named-file") response.setHeader("Content-Disposition", "inline; filename*=UTF-8''document.html")
                f.server.enqueue(response)
                val url = f.server.url(path).toString()
                assertEquals(url, withTimeout(2500) { f.resolve(url) })
            }
            assertEquals(0, f.bodyReads.get())
        }
    }

    @Test fun htmlWithoutRecognizableDownloadHrefReturnsFinalRequestUrl() = runBlocking {
        Fixture().use { f ->
            for (html in listOf("<!doctype html><h1>页面内容</h1>", "<a href='/relative'>相对链接</a>",
                "<a href='file:///local'>文件链接</a>", "<a href='javascript:void(0)'>操作</a>")) {
                f.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/actual-page?signature=a%2B%3D&part=2"))
                f.server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody(html))
                assertEquals(f.server.url("/actual-page?signature=a%2B%3D&part=2").toString(), f.resolve(f.server.url("/page").toString()))
            }
        }
    }

    @Test fun missingMimeIsTreatedAsBinaryWithoutSniffing() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setBody("").setHeader("Content-Length", 5_000_000_000L))
            val url = f.server.url("/unknown").toString()
            assertEquals(url, withTimeout(2500) { f.resolve(url) })
            assertEquals(0, f.bodyReads.get())
        }
    }

    @Test fun jsonRedirectAliasesPreserveEncodedAmpersandsAndSignatures() = runBlocking {
        Fixture().use { f ->
            val target = f.server.url("/file?token=a%26b%2Bc%2F%3D&part=2&part=3").toString()
            for (key in listOf("url", "DownloadUrl", "downloadUrl", "RedirectUrl", "redirectUrl", "redirect")) {
                val payload = JsonObject(mapOf("data" to JsonObject(mapOf(key to JsonPrimitive(target))))).toString()
                    .replace("/", "\\/").replace("&", "\\u0026")
                f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(payload))
                f.server.enqueue(f.binary())
                assertEquals(target, f.resolve(f.server.url("/wrapper").toString()))
            }
        }
    }

    @Test fun htmlHrefHandlesJsonEscapesAndHtmlEntitiesWithoutLosingSignedQuery() = runBlocking {
        Fixture().use { f ->
            val target = f.server.url("/file?signature=a%2Bb%26c%3D&part=2").toString()
            val escaped = target.replace("/", "\\/").replace("&", "&amp;")
            val html = "<a href='javascript:alert(1)'>ignore</a><A HREF=\\\"$escaped\\\">download</A>"
            f.server.enqueue(MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(html))
            f.server.enqueue(f.binary())
            assertEquals(target, f.resolve(f.server.url("/html").toString()))
        }
    }

    @Test fun jsonEmbeddedHtmlHrefIsDecoded() = runBlocking {
        Fixture().use { f ->
            val target = f.server.url("/file?a=1&signature=a%2B%3D").toString()
            val html = "<a href=\"${target.replace("&", "&amp;")}\">download</a>"
            val payload = JsonObject(mapOf("html" to JsonPrimitive(html))).toString()
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(payload))
            f.server.enqueue(f.binary())
            assertEquals(target, f.resolve(f.server.url("/html-json").toString()))
        }
    }

    @Test fun partialTextRetriesOnceWithoutRangeBeforeParsing() = runBlocking {
        Fixture().use { f ->
            val target = f.server.url("/file?signature=a%2B%3D&x=1").toString()
            f.server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Type", "application/json")
                .setHeader("Content-Range", "bytes 0-0/100").setBody("{"))
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody(JsonObject(mapOf("url" to JsonPrimitive(target))).toString()))
            f.server.enqueue(f.binary())
            assertEquals(target, f.resolve(f.server.url("/partial").toString()))
            assertEquals("bytes=0-0", f.takeRequest().getHeader("Range"))
            assertNull(f.takeRequest().getHeader("Range"))
            assertEquals("bytes=0-0", f.takeRequest().getHeader("Range"))
        }
    }

    @Test fun repeatedPartialTextFailsInsteadOfLooping() = runBlocking {
        Fixture().use { f ->
            repeat(2) { f.server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Type", "text/html").setBody("<")) }
            expectFailure("文本解析", "206") { f.resolve(f.server.url("/partial").toString()) }
            assertEquals(2, f.server.requestCount)
            assertEquals(0, f.bodyReads.get())
        }
    }

    @Test fun declaredOversizedTextIsRejectedBeforeReadingBody() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("")
                .setHeader("Content-Length", 65_537))
            withTimeout(2500) {
                expectFailure("文本解析", "64 KiB", "200") { f.resolve(f.server.url("/big?signature=secret-signature").toString()) }
            }
            assertEquals(0, f.bodyReads.get())
        }
    }

    @Test fun chunkedTextOverLimitFailsButExactLimitIsAccepted() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setChunkedBody("x".repeat(65_537), 1024))
            expectFailure("文本解析", "64 KiB") { f.resolve(f.server.url("/big").toString()) }
            val target = f.server.url("/file").toString()
            val html = "<a href='$target'>download</a>".padEnd(65_536, ' ')
            f.server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setChunkedBody(html, 1024))
            f.server.enqueue(f.binary())
            assertEquals(target, f.resolve(f.server.url("/exact").toString()))
        }
    }

    @Test fun cancellationCancelsCallWhileWaitingForHeaders() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch { f.resolve(f.server.url("/blocked").toString()) }
            withContext(Dispatchers.IO) { assertNotNull(f.server.takeRequest(3, TimeUnit.SECONDS)) }
            withTimeout(2500) { job.cancelAndJoin() }
            assertTrue(f.cancelled.await(1, TimeUnit.SECONDS))
            assertTrue(job.isCancelled)
        }
    }

    @Test fun cancellationCancelsCallWhileReadingTextBody() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("").setHeader("Content-Length", 2))
            val job = launch { f.resolve(f.server.url("/slow-text").toString()) }
            withContext(Dispatchers.IO) { assertTrue(f.bodyStarted.await(3, TimeUnit.SECONDS)) }
            withTimeout(2500) { job.cancelAndJoin() }
            assertTrue(f.cancelled.await(1, TimeUnit.SECONDS))
            assertTrue(job.isCancelled)
        }
    }

    @Test fun httpErrorsIncludeStageAndStatusWithoutSignedUrl() = runBlocking {
        Fixture().use { f ->
            for (code in listOf(403, 416, 500)) {
                f.server.enqueue(MockResponse().setResponseCode(code).setBody("secret-signature"))
                expectFailure("HTTP 请求", "$code") { f.resolve(f.server.url("/error?signature=secret-signature").toString()) }
            }
            assertEquals(0, f.bodyReads.get())
        }
    }

    @Test fun malformedTextAndNonHttpRedirectsFailExplicitly() = runBlocking {
        Fixture().use { f ->
            for (body in listOf("{broken secret-signature", "{\"url\":\"javascript:secret-signature\"}", "{}")) {
                f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body))
                expectFailure("JSON 解析", "200") { f.resolve(f.server.url("/invalid").toString()) }
            }
            f.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "javascript:secret-signature"))
            expectFailure("HTTP 跳转", "302") { f.resolve(f.server.url("/invalid-location").toString()) }
        }
    }

    @Test fun httpAndTextRedirectLoopsAreDetected() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop"))
            expectFailure("循环") { f.resolve(f.server.url("/loop").toString()) }
            assertEquals(1, f.server.requestCount)
            val first = f.server.url("/first").toString()
            val second = f.server.url("/second").toString()
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"url\":\"$second\"}"))
            f.server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<a href='$first'>again</a>"))
            expectFailure("循环") { f.resolve(first) }
            assertEquals(3, f.server.requestCount)
        }
    }

    @Test fun hopLimitBoundsNonRepeatingRedirects() = runBlocking {
        Fixture().use { f ->
            f.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val next = request.requestUrl!!.encodedPath.removePrefix("/").toInt() + 1
                    return MockResponse().setResponseCode(302).setHeader("Location", "/$next")
                }
            }
            expectFailure("最大跳数") { f.resolve(f.server.url("/0").toString()) }
            assertEquals(8, f.server.requestCount)
        }
    }

    @Test fun downloadV2UsesParsedPercentEncodedParamsAndSupportsNestedWrappers() = runBlocking {
        Fixture().use { f ->
            val target = f.server.url("/file?signature=a%2B%2F%3D%26b&part=2").toString()
            val inner = DownloadUrlRewriter.rewrite(target)
            val wrapper = f.server.url("/download-v2/").newBuilder()
                .addQueryParameter("other", "before&params=wrong")
                .addQueryParameter("params", Base64.getEncoder().encodeToString(inner.toByteArray(Charsets.UTF_8)))
                .addQueryParameter("is_s3", "0").build().toString()
            f.server.enqueue(f.binary())
            assertEquals(target, f.resolve(wrapper))
            assertEquals(1, f.server.requestCount)
            assertEquals("/file?signature=a%2B%2F%3D%26b&part=2", f.takeRequest().path)
        }
    }

    @Test fun rewriteUsesJvmBase64AndPreservesOriginalUrlBytes() {
        val target = "https://cdn.example.test/file?a=a%26b%2B%2F%3D&signature=secret-signature&x=1"
        val rewritten = DownloadUrlRewriter.rewrite(target).toHttpUrl()
        assertEquals(target, String(Base64.getUrlDecoder().decode(rewritten.queryParameter("params")), Charsets.UTF_8))
        assertEquals("0", rewritten.queryParameter("is_s3"))
    }

    @Test fun invalidInputsAndDownloadV2ParamsNeverReachNetwork() = runBlocking {
        Fixture().use { f ->
            for (url in listOf("", " ", "file:///tmp/secret-signature", "ftp://example.test/file", "https://", "http:///path", "https://example.test/a b")) {
                expectFailure("输入") { f.resolve(url) }
            }
            for (suffix in listOf("", "?params=", "?params=***", "?params=YQ&params=Yg", "?params=${"x".repeat(65_537)}")) {
                expectFailure("download-v2") { f.resolve("https://example.test/download-v2/$suffix") }
            }
            for (target in listOf("", "javascript:secret-signature", "file:///tmp/data")) {
                val encoded = Base64.getUrlEncoder().encodeToString(target.toByteArray(Charsets.UTF_8))
                expectFailure("download-v2") { f.resolve("https://example.test/download-v2/?params=$encoded") }
            }
            assertEquals(0, f.calls.get())
        }
    }

    @Test fun nestedDownloadV2HopLimitAndMixedWrapperLoopAreDetected() = runBlocking {
        Fixture().use { f ->
            var nested = f.server.url("/file").toString()
            repeat(9) { nested = DownloadUrlRewriter.rewrite(nested) }
            expectFailure("最大跳数") { f.resolve(nested) }
            assertEquals(0, f.calls.get())
            val endpoint = f.server.url("/loop-v2").toString()
            val wrapper = DownloadUrlRewriter.rewrite(endpoint)
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody(JsonObject(mapOf("RedirectUrl" to JsonPrimitive(wrapper))).toString()))
            expectFailure("循环") { f.resolve(endpoint) }
            assertEquals(1, f.server.requestCount)
        }
    }

    @Test fun downloadV2ModelConcatenatesFirstValidDispatchWithoutDroppingSignature() {
        val model = Json.decodeFromString<DownloadInfoData>("""
            {
              "dispatchList": [null, {}, {"prefix":""}, {"prefix":"ftp://bad.test/"}, {"prefix":"https://cdn.example.test/?signature=a%2B%2F%3D&path="}],
              "downloadPath": "folder/file?token=x%26y&part=2",
              "DownloadUrl": "https://legacy.example.test/file"
            }
        """.trimIndent())
        assertEquals("https://cdn.example.test/?signature=a%2B%2F%3D&path=folder/file?token=x%26y&part=2", model.resolvedUrl())
    }

    @Test fun downloadV2ModelRetainsPathLeadingSlashAndEncodedBytes() {
        val model = Json.decodeFromString<DownloadInfoData>("""
            {"dispatchList":[{"prefix":"https://cdn.example.test/base"}],"downloadPath":"/file%2Fname?signature=a%2B%3D&x=1&x=2"}
        """.trimIndent())
        assertEquals("https://cdn.example.test/base/file%2Fname?signature=a%2B%3D&x=1&x=2", model.resolvedUrl())
    }

    @Test fun downloadModelLegacyFallbackSkipsBlankAndInvalidUrls() {
        val download = "https://legacy.example.test/file?signature=a%2B%3D&x=1"
        val redirect = "https://redirect.example.test/file"
        assertEquals(redirect, DownloadInfoData(downloadUrl = download, redirectUrl = redirect).resolvedUrl())
        for (invalid in listOf(null, "", " ", "ftp://bad.test/file", "https://", "https://example.test/a b")) {
            assertEquals(download, DownloadInfoData(downloadUrl = download, redirectUrl = invalid).resolvedUrl())
            assertNull(DownloadInfoData(downloadUrl = invalid, redirectUrl = invalid).resolvedUrl())
        }
        val invalidV2 = Json.decodeFromString<DownloadInfoData>("""
            {"dispatchList":[{"prefix":"javascript:bad"},{"prefix":""}],"downloadPath":"file","DownloadUrl":"$download"}
        """.trimIndent())
        assertEquals(download, invalidV2.resolvedUrl())
        assertNull(DownloadInfoData(downloadPath = "/file").resolvedUrl())
        assertNull(Json.decodeFromString<DownloadInfoData>("""{"dispatchList":[{"prefix":"https://cdn.example.test/"}],"downloadPath":" "}""").resolvedUrl())
    }

    @Test fun jsonV2DispatchResponseIsResolvedUsingModel() = runBlocking {
        Fixture().use { f ->
            val prefix = f.server.url("/signed?token=a%2B%3D&path=").toString()
            val path = "file%2Fname&part=2"
            val data = JsonObject(mapOf("dispatchList" to kotlinx.serialization.json.JsonArray(listOf(
                JsonObject(mapOf("prefix" to JsonPrimitive(prefix)))
            )), "downloadPath" to JsonPrimitive(path)))
            f.server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody(JsonObject(mapOf("data" to data)).toString()))
            f.server.enqueue(f.binary())
            assertEquals(prefix + path, f.resolve(f.server.url("/v2-info").toString()))
        }
    }
}
