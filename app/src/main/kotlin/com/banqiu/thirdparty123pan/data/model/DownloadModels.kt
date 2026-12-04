package com.banqiu.thirdparty123pan.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// ---------- 单文件下载 ----------
@Serializable
data class DownloadInfoRequest(
    @SerialName("driveId") val driveId: Int = 0,
    @SerialName("etag") val etag: String? = null,
    @SerialName("fileId") val fileId: Long,
    @SerialName("s3keyFlag") val s3keyFlag: String? = null,
    @SerialName("type") val type: Int = 0,
    @SerialName("fileName") val fileName: String,
    @SerialName("size") val size: Long
)

// ---------- 文件夹批量下载 ----------
@Serializable
data class BatchDownloadRequest(
    @SerialName("fileIdList") val fileIdList: List<FileIdLower>
)

@Serializable
data class DownloadInfoData(
    @SerialName("DownloadUrl") val downloadUrl: String? = null,
    @SerialName("RedirectUrl") val redirectUrl: String? = null,
    @SerialName("dispatchList") val dispatchList: List<DownloadDispatch?>? = null,
    @SerialName("downloadPath") val downloadPath: String? = null
) {
    /** v2 按原字符串拼接 prefix + path，避免路径解析丢失签名查询参数。 */
    fun resolvedUrl(): String? {
        val path = downloadPath
        if (!path.isNullOrBlank()) {
            for (dispatch in dispatchList.orEmpty()) {
                val prefix = validDownloadUrl(dispatch?.prefix) ?: continue
                validDownloadUrl(prefix + path)?.let { return it }
            }
        }
        return validDownloadUrl(redirectUrl) ?: validDownloadUrl(downloadUrl)
    }
}

@Serializable
data class DownloadDispatch(
    @SerialName("prefix") val prefix: String? = null
)

/** 仅验证地址，不规范化、裁剪、解码或重新拼装签名 URL。 */
internal fun validDownloadUrl(value: String?): String? {
    if (value.isNullOrBlank() || value.any { it.isWhitespace() || it <= ' ' || it == '\u007f' || it == '\\' }) return null
    if (!value.startsWith("http://", ignoreCase = true) &&
        !value.startsWith("https://", ignoreCase = true)
    ) return null
    if (value.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').isEmpty()) return null
    return value.takeIf { it.toHttpUrlOrNull() != null }
}

// 下载流量受限的业务码；是否可获取有效下载地址由实际响应和解析结果决定。
const val CODE_DOWNLOAD_LIMIT_1 = 5113
const val CODE_DOWNLOAD_LIMIT_2 = 5114
