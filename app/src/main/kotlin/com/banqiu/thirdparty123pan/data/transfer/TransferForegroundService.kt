package com.banqiu.thirdparty123pan.data.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.banqiu.thirdparty123pan.R
import com.banqiu.thirdparty123pan.domain.model.TransferTask
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 完成/失败通知与前台服务共用一个渠道，避免通知栏出现两组「传输」分组。 */
internal const val TRANSFER_CHANNEL_ID = "transfer_progress"

internal fun ensureTransferChannel(context: Context) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(TRANSFER_CHANNEL_ID) != null) return
    manager.createNotificationChannel(
        NotificationChannel(TRANSFER_CHANNEL_ID, "传输进度", NotificationManager.IMPORTANCE_LOW).apply {
            description = "上传下载任务进度通知"
            setShowBadge(false)
        }
    )
}

/**
 * 传输前台服务。
 *
 * 为什么需要：传输引擎跑在 [TransferManager] 的进程内协程里，没有前台服务时，
 * 退到后台的进程随时可能被系统回收，下载会直接断掉（只能在下次启动时靠 WorkManager 续传）。
 * 声明了 FOREGROUND_SERVICE 权限却不实现服务，等于承诺了无法兑现的后台能力。
 *
 * 服务只做「保活 + 展示进度」，真正的任务调度仍在 TransferManager：
 * 观察到没有等待/进行中的任务就自行退出，不会常驻。
 */
@AndroidEntryPoint
class TransferForegroundService : Service() {

    @Inject
    lateinit var transferManager: TransferManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var seenActiveTask = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureTransferChannel(this)
        val foregroundStarted = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("正在传输…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        }.isSuccess
        if (!foregroundStarted) {
            // 例如后台启动被系统限制。不能让服务卡在“未 startForeground”状态。
            stopSelf()
            return
        }

        observer = scope.launch {
            transferManager.tasks.collect { tasks ->
                val active = tasks.filter { it.isActive }
                if (active.isEmpty()) {
                    if (seenActiveTask) stopSelf()
                } else {
                    seenActiveTask = true
                    postNotification(buildNotification(describe(active)))
                }
            }
        }
        // 启动瞬间 Room 可能还没发出第一帧：给一个宽限期，避免服务闪退或长期挂着。
        scope.launch {
            delay(START_GRACE_MS)
            if (!seenActiveTask) stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        observer?.cancel()
        scope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun describe(tasks: List<TransferTask>): String {
        val progress = tasks.map { it.progress.coerceIn(0f, 1f) }.average()
        val label = if (tasks.size == 1) tasks.first().name else "${tasks.size} 个任务"
        return "$label · ${(progress * 100).toInt()}%"
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, TRANSFER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle("Cloud123Lite 正在传输")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()

    private fun postNotification(notification: Notification) {
        // 未授予 POST_NOTIFICATIONS 时通知会被系统忽略，但前台服务本身不受影响。
        runCatching { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification) }
    }

    companion object {
        private const val NOTIFICATION_ID = 0x1234
        private const val START_GRACE_MS = 10_000L

        /**
         * 在有任务开始执行时调用。
         * Android 12+ 禁止从后台启动前台服务，此时会抛异常；这里静默降级为
         * 「没有保活，但进程还在就继续传」，绝不让一次传输因为启动服务失败而中断。
         */
        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TransferForegroundService::class.java)
                )
            }
        }
    }
}
