package com.banqiu.thirdparty123pan

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.banqiu.thirdparty123pan.data.db.dao.TransferTaskDao
import com.banqiu.thirdparty123pan.data.transfer.TransferResumeWorker
import com.banqiu.thirdparty123pan.util.UploadCache
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class CloudApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var transferTaskDao: TransferTaskDao

    /** 启动期的清理不跟随界面生命周期，也不需要重试。 */
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // 进程刚启动时不可能有正在复制中的上传文件，正好是清理残留 cache 的安全时机：
        // 上次被杀时留在 cache 里的源文件副本不再被任何任务引用，保留只会白占空间。
        startupScope.launch { pruneUploadCache() }
        // 应用启动时调度恢复中断的传输任务（WorkManager 管理后台传输）
        val resumeRequest = OneTimeWorkRequestBuilder<TransferResumeWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(this)
            .enqueueUniqueWork("transfer_resume", ExistingWorkPolicy.KEEP, resumeRequest)
    }

    private suspend fun pruneUploadCache() {
        runCatching {
            // 0/1/2 可继续上传，4 失败仍允许用户点重试，这几种任务的源文件不能删。
            val retained = transferTaskDao.getByStatuses(listOf(0, 1, 2, 4))
                .filter { it.type == 0 }
                .mapNotNull { it.localPath }
                .toSet()
            UploadCache.pruneOrphans(this, retained)
        }
    }
}
