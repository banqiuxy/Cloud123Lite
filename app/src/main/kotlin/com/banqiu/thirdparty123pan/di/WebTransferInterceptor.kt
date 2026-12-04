package com.banqiu.thirdparty123pan.di

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import kotlin.random.Random

/** 只为显式标记为 Web 的接口签名，避免影响原有 Android 登录链路。 */
class WebTransferInterceptor : Interceptor {
    private val timeClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    @Volatile private var serverOffsetSeconds: Long? = null
    private val json = Json { ignoreUnknownKeys = true }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("platform") != "web" || request.url.host != "api.123278.com") {
            return chain.proceed(request)
        }
        val original = request.newBuilder().header("Referer", "https://yun.123pan.cn/")
            .header("Origin", "https://yun.123pan.cn").build()
        var response = chain.proceed(signed(original))
        // 官网遇到时间校验失败后同步服务器时间，只重试明确被拒绝的请求一次。
        if (response.header("Content-Type")?.contains("json", true) == true) {
            val rejected = runCatching {
                val body = json.parseToJsonElement(response.peekBody(16 * 1024).string()).jsonObject
                body["code"]?.jsonPrimitive?.content == "-3" &&
                    body["message"]?.jsonPrimitive?.content?.contains("dykey illegality") == true
            }.getOrDefault(false)
            if (rejected) {
                response.close()
                syncTime(force = true)
                response = chain.proceed(signed(original))
            }
        }
        return response
    }

    private fun signed(request: Request): Request {
        syncTime()
        val timestamp = System.currentTimeMillis() / 1000 + (serverOffsetSeconds ?: 0)
        val (name, value) = webTransferSignature(request.url.encodedPath, timestamp, Random.nextInt(10_000_001))
        return request.newBuilder().url(request.url.newBuilder().addQueryParameter(name, value).build()).build()
    }

    @Synchronized
    private fun syncTime(force: Boolean = false) {
        if (!force && serverOffsetSeconds != null) return
        val request = Request.Builder().url("https://api.123278.com/b/api/get/server/time").build()
        try {
            timeClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val root = json.parseToJsonElement(response.peekBody(16 * 1024).string()).jsonObject
                val timestamp = root["data"]?.jsonObject?.get("timestamp")?.jsonPrimitive?.longOrNull
                    ?: throw IOException("响应缺少 timestamp")
                serverOffsetSeconds = timestamp - System.currentTimeMillis() / 1000
            }
        } catch (_: Exception) {
            throw IOException("同步服务器时间失败，请检查网络后重试")
        }
    }
}

/** 对照官网 app 模块 33755：分钟键和请求路径分别参与 CRC32，日期固定使用 UTC+8。 */
internal fun webTransferSignature(path: String, timestamp: Long, nonce: Int): Pair<String, String> {
    val minute = DateTimeFormatter.ofPattern("yyyyMMddHHmm", Locale.US).withZone(ZoneOffset.ofHours(8))
        .format(Instant.ofEpochSecond(timestamp))
    val alphabet = "adefghlmyi"
    fun crc(text: String): String = CRC32().apply { update(text.toByteArray(Charsets.UTF_8)) }.value.toString()
    val name = crc(minute.map { alphabet[it.digitToInt()] }.joinToString(""))
    return name to "$timestamp-$nonce-${crc("$timestamp|$nonce|$path|web|3|$name")}"
}
