package com.banqiu.thirdparty123pan.data.transfer

import com.banqiu.thirdparty123pan.data.model.DownloadInfoData
import com.banqiu.thirdparty123pan.data.model.validDownloadUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** 解析下载包装链接；二进制和普通文本文件不读取响应体。 */
object DownloadUrlRewriter {
    private const val PROXY_HOST = "https://web-pro2.123952.com"
    private const val MAX_TEXT_BYTES = 64 * 1024L
    private const val MAX_HOPS = 8
    private const val TIMEOUT_MILLIS = 15_000L
    private val json = Json { ignoreUnknownKeys = true }
    private val hrefRegex = Regex("""\bhref\s*=\s*(['"])(.*?)\1""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val entityRegex = Regex("""&(?:amp|quot|apos|lt|gt|#\d+|#x[0-9a-f]+);""", RegexOption.IGNORE_CASE)

    fun rewrite(url: String): String {
        require(validDownloadUrl(url) != null) { "下载链接重写阶段：无效 HTTP(S) URL" }
        val encoded = Base64.getUrlEncoder().encodeToString(url.toByteArray(Charsets.UTF_8))
        return "$PROXY_HOST/download-v2/?params=$encoded&is_s3=0"
    }

    suspend fun resolve(rawUrl: String, client: OkHttpClient): String = withContext(Dispatchers.IO) {
        // 限制整条解析链耗时；每个阻塞 HTTP 调用也单独设置总超时。
        withTimeoutOrNull(TIMEOUT_MILLIS) {
            val resolverClient = client.newBuilder()
                .callTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            var current = checkedUrl(rawUrl, "输入")
            val visited = mutableSetOf<String>()
            repeat(MAX_HOPS) {
                currentCoroutineContext().ensureActive()
                val parsed = current.toHttpUrlOrNull() ?: fail("输入", "无效 HTTP(S) URL")
                if (!visited.add(parsed.toString())) fail("跳转", "检测到循环")
                if (parsed.encodedPath.trimEnd('/').endsWith("/download-v2")) {
                    current = decodeWrapper(parsed)
                } else {
                    var result = request(current, resolverClient, useRange = true)
                    if (result.retryWithoutRange) {
                        // 单字节 206 无法完整解析 HTML/JSON，只允许重试一次无 Range 请求。
                        // 不使用截断内容，避免返回丢失签名的 URL。
                        result = request(current, resolverClient, useRange = false)
                    }
                    if (result.isFinal) return@withTimeoutOrNull result.url
                    current = result.url
                }
            }
            fail("跳转", "超过最大跳数 $MAX_HOPS")
        } ?: fail("解析", "超过 15 秒，请检查网络后重试")
    }

    private fun decodeWrapper(url: HttpUrl): String {
        val params = url.queryParameterValues("params")
        if (params.size != 1) fail("download-v2", "params 缺失或重复")
        val encoded = params.single()?.takeIf { it.isNotBlank() && it.length <= MAX_TEXT_BYTES }
            ?: fail("download-v2", "params 为空或超限")
        val decoded = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                fail("download-v2", "params 不是有效 Base64")
            }
        }
        return checkedUrl(String(decoded, Charsets.UTF_8), "download-v2")
    }

    private data class Result(val url: String, val isFinal: Boolean = false, val retryWithoutRange: Boolean = false)

    private suspend fun request(url: String, client: OkHttpClient, useRange: Boolean): Result = coroutineScope {
        val request = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            .apply { if (useRange) header("Range", "bytes=0-0") }
            .get().build()
        val call = client.newCall(request)
        // 即使当前 IO 线程阻塞在请求或读取中，子协程也能响应取消并关闭连接。
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        var status: Int? = null
        var phase = "HTTP 请求"
        try {
            val response = call.execute()
            try {
                status = response.code
                val finalUrl = checkedUrl(response.request.url.toString(), "HTTP 响应")
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    val location = response.header("Location") ?: fail("HTTP 跳转", "缺少 Location (HTTP $status)")
                    val target = response.request.url.resolve(location) ?: fail("HTTP 跳转", "无效 Location (HTTP $status)")
                    return@coroutineScope Result(checkedUrl(target.toString(), "HTTP 跳转"))
                }
                if (!response.isSuccessful) fail(phase, "HTTP $status")
                // 附件优先于 MIME；普通文本和明确命名的 HTML 文件直接返回地址。
                if (isAttachment(response) || !isTextWrapper(response) || isHtmlFile(response)) {
                    return@coroutineScope Result(finalUrl, isFinal = true)
                }
                phase = "文本解析"
                if (response.code == 206) {
                    if (useRange) return@coroutineScope Result(finalUrl, retryWithoutRange = true)
                    fail(phase, "无 Range 重试仍返回不完整文本 (HTTP $status)")
                }
                val body = response.body ?: fail(phase, "响应体为空 (HTTP $status)")
                if (body.contentLength() > MAX_TEXT_BYTES) fail(phase, "文本超过 64 KiB (HTTP $status)")
                val source = body.source()
                val buffer = Buffer()
                while (buffer.size <= MAX_TEXT_BYTES) {
                    currentCoroutineContext().ensureActive()
                    if (source.read(buffer, MAX_TEXT_BYTES + 1 - buffer.size) == -1L) break
                }
                if (buffer.size > MAX_TEXT_BYTES) fail(phase, "文本超过 64 KiB (HTTP $status)")
                val text = buffer.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                return@coroutineScope parseText(text, response.code, finalUrl, isJson(response))
            } finally {
                // 先取消再关闭，防止 OkHttp 关闭时尝试排空巨大或延迟发送的响应体。
                call.cancel()
                response.close()
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (e is ResolutionException) throw e
            // 底层异常可能含签名 URL，不向上透传原消息或异常链。
            fail(phase, status?.let { "网络读取失败 (HTTP $it)" } ?: "网络请求失败")
        } finally {
            call.cancel()
            cancellation.cancel()
        }
    }

    private fun isAttachment(response: Response): Boolean = response.headers.values("Content-Disposition").any {
        it.substringBefore(';').trim().equals("attachment", ignoreCase = true)
    }

    private fun isJson(response: Response): Boolean {
        val type = response.body?.contentType() ?: return false
        return (type.type == "application" && (type.subtype == "json" || type.subtype.endsWith("+json"))) ||
            (type.type == "text" && type.subtype == "json")
    }

    private fun isTextWrapper(response: Response): Boolean {
        val type = response.body?.contentType() ?: return false
        // text/plain 可能是无附件头的真实 txt 文件，不能根据内容猜测为包装页。
        return isJson(response) || (type.type == "text" && type.subtype == "html") ||
            (type.type == "application" && type.subtype == "xhtml+xml")
    }

    private fun isHtmlFile(response: Response): Boolean {
        if (isJson(response)) return false
        val path = response.request.url.encodedPath.lowercase()
        return path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".xhtml") ||
            response.headers.values("Content-Disposition").any {
                Regex("""(?:^|;)\s*filename\*?\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(it)
            }
    }

    private fun parseText(text: String, status: Int, finalUrl: String, jsonMime: Boolean): Result {
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (jsonMime || trimmed.startsWith("{")) {
            val obj = try { json.parseToJsonElement(trimmed) as? JsonObject } catch (_: IllegalArgumentException) {
                fail("JSON 解析", "无效 JSON (HTTP $status)")
            } ?: fail("JSON 解析", "无效对象 (HTTP $status)")
            return Result(jsonRedirect(obj, 0) ?: fail("JSON 解析", "缺少有效 HTTP(S) 下载链接 (HTTP $status)"))
        }
        // 没有可识别下载链接的 HTML 也可能是文件本身，保留最终请求地址供下载。
        return htmlRedirect(trimmed)?.let { Result(it) } ?: Result(finalUrl, isFinal = true)
    }

    private fun jsonRedirect(obj: JsonObject, depth: Int): String? {
        if (depth >= MAX_HOPS) return null
        if ("dispatchList" in obj || "downloadPath" in obj) {
            val model = try { json.decodeFromJsonElement<DownloadInfoData>(obj) } catch (_: IllegalArgumentException) { null }
            model?.resolvedUrl()?.let { return it }
        }
        for (key in listOf("RedirectUrl", "redirectUrl", "DownloadUrl", "downloadUrl", "url", "redirect", "location")) {
            val candidate = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            validDownloadUrl(candidate)?.let { return it }
        }
        for (key in listOf("data", "result")) {
            (obj[key] as? JsonObject)?.let { jsonRedirect(it, depth + 1) }?.let { return it }
        }
        return (obj["html"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::htmlRedirect)
    }

    private fun htmlRedirect(text: String): String? {
        // 兼容包装页中经过 JSON 转义的 href，仅还原已知转义，不重编查询参数。
        val html = text.replace("\\/", "/").replace("\\\"", "\"").replace("\\'", "'")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003d", "=", ignoreCase = true)
        for (match in hrefRegex.findAll(html)) {
            val candidate = entityRegex.replace(match.groupValues[2]) { entity ->
                when (val value = entity.value.lowercase()) {
                    "&amp;" -> "&"
                    "&quot;" -> "\""
                    "&apos;" -> "'"
                    "&lt;" -> "<"
                    "&gt;" -> ">"
                    else -> {
                        val number = if (value.startsWith("&#x")) value.drop(3).dropLast(1).toIntOrNull(16)
                            else value.drop(2).dropLast(1).toIntOrNull()
                        number?.takeIf { it in 1..0xffff }?.toChar()?.toString() ?: entity.value
                    }
                }
            }
            validDownloadUrl(candidate)?.let { return it }
        }
        return null
    }

    private fun checkedUrl(url: String, phase: String): String = validDownloadUrl(url) ?: fail(phase, "无效 HTTP(S) URL")
    private class ResolutionException(message: String) : IOException(message)
    private fun fail(phase: String, reason: String): Nothing = throw ResolutionException("下载链接$phase 阶段：$reason")
}
