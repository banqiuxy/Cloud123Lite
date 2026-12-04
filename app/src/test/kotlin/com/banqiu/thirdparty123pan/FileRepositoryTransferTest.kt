package com.banqiu.thirdparty123pan

import com.banqiu.thirdparty123pan.data.api.ApiService
import com.banqiu.thirdparty123pan.data.model.*
import com.banqiu.thirdparty123pan.data.repository.FileRepositoryImpl
import com.banqiu.thirdparty123pan.domain.model.FileItem
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class FileRepositoryTransferTest {
    private fun api(answer: (String, Array<out Any?>) -> Any?): ApiService =
        Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as ApiService

    @Test fun metadataLookupUsesFileIdInsteadOfScanningTheFirstDirectoryPage() = runBlocking {
        val repository = FileRepositoryImpl(api { method, args ->
            assertEquals("fileInfo", method)
            assertEquals(900L, (args[0] as FileInfoRequest).fileIdList.single().fileId)
            ApiResponse(data = FileInfoData(infoList = listOf(RemoteFileInfo(
                fileId = 900, fileName = "beyond-first-page.bin", size = 300, etag = "md5", s3KeyFlag = "node"
            ))))
        }, OkHttpClient())
        val file = repository.getFile(900)
        assertEquals("beyond-first-page.bin", file.name)
        assertEquals("md5", file.etag)
        assertEquals("node", file.s3KeyFlag)
    }

    @Test fun missingFileFailsExplicitly() = runBlocking {
        val repository = FileRepositoryImpl(api { _, _ -> ApiResponse(data = FileInfoData()) }, OkHttpClient())
        try {
            repository.getFile(900)
            fail("missing file silently accepted")
        } catch (e: ApiException) {
            assertTrue(e.message!!.contains("文件不存在"))
        }
    }

    @Test fun blankStorageFlagDoesNotRejectARealFileOrTriggerMetadataReload() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (flag in listOf(null, "")) {
                server.enqueue(MockResponse().setHeader("Content-Type", "application/octet-stream"))
                val calls = mutableListOf<String>()
                val repository = FileRepositoryImpl(api { method, args ->
                    calls.add(method)
                    assertEquals("downloadInfo", method)
                    val request = args[0] as DownloadInfoRequest
                    assertEquals(flag, request.s3keyFlag)
                    assertEquals("md5", request.etag)
                    ApiResponse(data = DownloadInfoData(downloadUrl = server.url("/file").toString()))
                }, OkHttpClient())
                val item = FileItem.fromRemote(Json.decodeFromString<RemoteFileInfo>(
                    """{"FileId":900,"FileName":"file.bin","Size":3,"Etag":"md5"}"""
                ).copy(s3KeyFlag = flag))
                assertEquals(server.url("/file").toString(), repository.resolveDownloadUrl(item))
                assertEquals(listOf("downloadInfo"), calls)
            }
        }
    }

    @Test fun metadataResponseWithBlankStorageFlagStillReachesDownloadApi() = runBlocking {
        val calls = mutableListOf<String>()
        val repository = FileRepositoryImpl(api { method, args ->
            calls.add(method)
            when (method) {
                "fileInfo" -> ApiResponse(data = FileInfoData(infoList = listOf(RemoteFileInfo(
                    fileId = 900, fileName = "file.bin", size = 3, etag = "md5", s3KeyFlag = ""
                ))))
                "downloadInfo" -> {
                    assertEquals("", (args[0] as DownloadInfoRequest).s3keyFlag)
                    ApiResponse<DownloadInfoData>(code = 5120)
                }
                else -> error("Unexpected API: $method")
            }
        }, OkHttpClient())
        try {
            repository.resolveDownloadUrl(FileItem.fromRemote(RemoteFileInfo(fileId = 900)))
            fail("server rejection must remain visible")
        } catch (e: ApiException) {
            assertEquals(5120, e.code)
        }
        assertEquals(listOf("fileInfo", "downloadInfo"), calls)
    }

    @Test fun downloadRejectionKeepsTheBusinessCode() = runBlocking {
        val repository = FileRepositoryImpl(api { method, _ ->
            assertEquals("batchDownloadInfo", method)
            ApiResponse<DownloadInfoData>(code = 5120, message = "download denied")
        }, OkHttpClient())
        try {
            repository.resolveBatchDownloadUrl(900)
            fail("business rejection silently accepted")
        } catch (e: ApiException) {
            assertEquals(5120, e.code)
            assertTrue(e.message!!.contains("5120"))
        }
    }
}
