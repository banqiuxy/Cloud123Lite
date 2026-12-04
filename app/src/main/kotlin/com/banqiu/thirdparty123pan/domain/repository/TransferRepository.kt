package com.banqiu.thirdparty123pan.domain.repository

import com.banqiu.thirdparty123pan.domain.model.FileItem
import com.banqiu.thirdparty123pan.domain.model.TransferTask
import kotlinx.coroutines.flow.Flow

interface TransferRepository {
    val tasks: Flow<List<TransferTask>>
    /** 返回已持久化的任务 ID；读取设置或插入失败时向调用方抛出异常。 */
    suspend fun addDownload(fileItem: FileItem): Long
    fun resolveConflict(id: Long, overwrite: Boolean, newName: String? = null)
    fun addUpload(localPath: String, remoteDirId: Long, name: String)
    fun pause(id: Long)
    fun resume(id: Long)
    fun cancel(id: Long)
    fun retry(id: Long)
    fun clearFinished()
    fun remove(id: Long)
}