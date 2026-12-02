package com.lmcamera.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlin.concurrent.thread

/**
 * 画质任务前台服务：提升进程优先级保证后台不被打断；实时进度通知。
 * 任务本体在各自单例执行，服务只负责锚定生命周期与通知更新。
 * 三种模式共用本服务：
 *   - 超分（pendingPerfect=false）：光学/快速超分 ×2，完成后自动导出
 *   - 完美（pendingPerfect=true）：OffLineM9 后段全量，PERFECT_M9 完成即自动保存
 *     （保存失败才提示手动导出，见 [buildDoneNotification] 的三态文案）
 *   - 全像素导出（[ACTION_EXPORT]）：200MP 条带导出，任务在 MainActivity 线程池，
 *     服务额外持 PARTIAL_WAKE_LOCK，息屏/切后台后 CPU 不被挂起
 */
class SuperResService : Service() {

    companion object {
        private const val CHANNEL_ID = "super_res"
        private const val CHANNEL_ID_PERFECT = "m9_perfect"
        private const val CHANNEL_ID_EXPORT = "full_export"
        private const val FG_ID = 2001
        private const val DONE_ID = 2002
        private const val FG_ID_EXPORT = 2011
        private const val DONE_ID_EXPORT = 2012

        /** 全像素导出模式：只需要前台优先级 + 进度通知 + 唤醒锁 */
        const val ACTION_EXPORT = "com.lmcamera.app.action.FULL_EXPORT"

        /** 极致一瞬模式：前台优先级 + 进度通知 + 唤醒锁，任务本体在 ExtremeMomentProcessor */
        const val ACTION_EXTREME = "com.lmcamera.app.action.EXTREME"

        private const val CHANNEL_ID_EXTREME = "extreme_moment"
        private const val FG_ID_EXTREME = 2021
        private const val DONE_ID_EXTREME = 2022
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXPORT) return startExportMode()
        if (intent?.action == ACTION_EXTREME) return startExtremeMode()

        val perfect = SuperResTask.pendingPerfect
        createChannel(perfect)
        startForegroundWith(buildProgressNotification(0, perfect), FG_ID)

        if (SuperResTask.pendingInput == null || SuperResTask.state is SuperResTask.State.Running) {
            // startForeground 之后才能 stopSelf，否则触发系统 ForegroundServiceDidNotStartInTime 闪退
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        SuperResTask.start(applicationContext)

        var lastProgress = -1
        var lastUpdateMs = 0L
        thread(name = "sr-watch") {
            while (true) {
                when (val s = SuperResTask.state) {
                    is SuperResTask.State.Running -> {
                        val now = System.currentTimeMillis()
                        if (s.progress != lastProgress && now - lastUpdateMs >= 500) {
                            lastProgress = s.progress
                            lastUpdateMs = now
                            notify(buildProgressNotification(s.progress, perfect), FG_ID)
                        }
                        Thread.sleep(300)
                    }
                    is SuperResTask.State.Done -> {
                        notify(buildDoneNotification(s.width, s.height, perfect, s.savedName,
                            s.style?.label), DONE_ID)
                        ServiceCompat.stopForeground(this@SuperResService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@thread
                    }
                    is SuperResTask.State.Failed -> {
                        ServiceCompat.stopForeground(this@SuperResService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@thread
                    }
                    SuperResTask.State.Idle -> {
                        stopSelf()
                        return@thread
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    // ---- 全像素导出模式 ----

    private fun startExportMode(): Int {
        createExportChannel()
        startForegroundWith(buildExportNotification(), FG_ID_EXPORT)
        acquireWakeLock()

        if (!ExportProgress.running) {
            // 极快收尾 / 任务已被取消：startForeground 后立即退出
            finishExport()
            return START_NOT_STICKY
        }

        thread(name = "full-export-watch") {
            // 刷新判据要带上阶段文案：批量时"第 3/12 张"变了、百分比可能没变
            var last = ""
            while (ExportProgress.running) {
                val key = "${ExportProgress.title}|${ExportProgress.stage}|" +
                    (if (ExportProgress.indeterminate) -1 else ExportProgress.percent)
                if (key != last) {
                    notify(buildExportNotification(), FG_ID_EXPORT)
                    last = key
                }
                Thread.sleep(400)
            }
            notify(buildExportDoneNotification(), DONE_ID_EXPORT)
            finishExport()
        }
        return START_NOT_STICKY
    }

    private fun finishExport() {
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- 极致一瞬模式 ----

    private fun startExtremeMode(): Int {
        createExtremeChannel()
        startForegroundWith(buildExtremeNotification(0), FG_ID_EXTREME)
        acquireWakeLock()

        if (ExtremeMomentProcessor.state !is ExtremeMomentProcessor.State.Running) {
            finishExtreme()
            return START_NOT_STICKY
        }

        thread(name = "extreme-watch") {
            var lastProgress = -1
            var lastUpdateMs = 0L
            while (true) {
                when (val s = ExtremeMomentProcessor.state) {
                    is ExtremeMomentProcessor.State.Running -> {
                        val now = System.currentTimeMillis()
                        if (s.totalProgress != lastProgress && now - lastUpdateMs >= 500) {
                            lastProgress = s.totalProgress
                            lastUpdateMs = now
                            notify(buildExtremeNotification(s.totalProgress), FG_ID_EXTREME)
                        }
                        Thread.sleep(300)
                    }
                    is ExtremeMomentProcessor.State.Done -> {
                        notify(buildExtremeDoneNotification(s.width, s.height), DONE_ID_EXTREME)
                        finishExtreme()
                        return@thread
                    }
                    is ExtremeMomentProcessor.State.Failed -> {
                        notify(buildExtremeFailedNotification(s.message), DONE_ID_EXTREME)
                        finishExtreme()
                        return@thread
                    }
                    else -> {
                        finishExtreme()
                        return@thread
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun finishExtreme() {
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createExtremeChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(
                CHANNEL_ID_EXTREME, "极致一瞬", NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "极致一瞬显影进度"
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildExtremeNotification(progress: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID_EXTREME)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("极致一瞬")
            .setContentText("显影中 $progress%")
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .build()

    private fun buildExtremeDoneNotification(w: Int, h: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID_EXTREME)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("极致一瞬完成")
            .setContentText("已保存到相册 · ${w}×${h}")
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()

    private fun buildExtremeFailedNotification(msg: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID_EXTREME)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("极致一瞬失败")
            .setContentText(msg.take(80))
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()

    /**
     * 部分唤醒锁：前台服务只保进程优先级，不保 CPU；屏幕熄灭后设备可能进入挂起，
     * 条带编码会被拉长到不可接受的时长。
     *
     * 上限：单张 30 分钟（200MP 实测约 4 分钟）；批量按 30 张 200MP 的最坏情况给 120 分钟，
     * 否则锁屏后中途 CPU 被挂起，表现为"卡在某一张不动"。
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val minutes = if (ExportProgress.longTask) 120L else 30L
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "L-Moment:fullResExport")
            wl.setReferenceCounted(false)
            wl.acquire(minutes * 60 * 1000L)
            wakeLock = wl
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startForegroundWith(n: Notification, id: Int) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(id, n)
        }
    }

    private fun createChannel(perfect: Boolean) {
        if (Build.VERSION.SDK_INT >= 26) {
            val id = if (perfect) CHANNEL_ID_PERFECT else CHANNEL_ID
            val name = if (perfect) "完美处理" else "超分辨率放大"
            val ch = NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT)
            ch.description = if (perfect) "完美档处理进度" else "超分处理进度"
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    /** 导出通道用 IMPORTANCE_LOW：长任务的进度刷新不该反复打扰（不响铃、不弹横幅） */
    private fun createExportChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(
                CHANNEL_ID_EXPORT, "全像素导出", NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "200MP 全像素导出的进度"
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun contentIntent(): PendingIntent =
        PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildProgressNotification(progress: Int, perfect: Boolean): Notification =
        NotificationCompat.Builder(this, if (perfect) CHANNEL_ID_PERFECT else CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (perfect) "完美处理" else "超分辨率放大")
            .setContentText("处理中 $progress%")
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .build()

    /**
     * 完成通知：文案必须与实际落盘行为一致。
     *
     * 完美 M9（PERFECT_M9）在任务内已自动保存到相册（[SuperResTask] 的 savePerfect），
     * 旧文案「请手动导出保存」会误导用户重复导出。savedName 非空 = 已保存；
     * 为空 = 保存失败（权限/存储异常），此时才提示手动导出。
     */
    private fun buildDoneNotification(w: Int, h: Int, perfect: Boolean, savedName: String?,
                                      label: String? = null): Notification =
        NotificationCompat.Builder(this, if (perfect) CHANNEL_ID_PERFECT else CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(
                if (perfect) "${label ?: "完美"} 完成" else "超分完成")
            .setContentText(
                when {
                    !perfect -> "已放大至 ${w}×${h}，点击查看"
                    savedName != null -> "已自动保存到相册 · ${w}×${h}"
                    else -> "已生成成片，但保存失败，请手动导出"
                }
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()

    /**
     * 进度通知：标题与阶段都由 [ExportProgress] 给（单张=「全像素导出」，
     * 批量=「批量导出 · 第 3/12 张 · L-M9」），服务只负责排版。
     */
    private fun buildExportNotification(): Notification {
        val stage = ExportProgress.stage
        val percent = ExportProgress.percent
        val text = when {
            stage.isEmpty() ->
                if (ExportProgress.indeterminate) "处理中…" else "处理中 $percent%"
            ExportProgress.indeterminate -> stage
            else -> "$stage · $percent%"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID_EXPORT)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(ExportProgress.title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
        if (ExportProgress.indeterminate) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, percent, false)
        }
        return builder.build()
    }

    private fun buildExportDoneNotification(): Notification {
        val title = ExportProgress.title
        return NotificationCompat.Builder(this, CHANNEL_ID_EXPORT)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (ExportProgress.success) "${title}完成" else "${title}已结束")
            .setContentText(
                ExportProgress.summary.ifEmpty {
                    if (ExportProgress.success) "已保存到相册" else "本次未生成文件（详情见应用日志）"
                }
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
    }

    private fun notify(n: Notification, id: Int) {
        try {
            getSystemService(NotificationManager::class.java).notify(id, n)
        } catch (_: Exception) {}
    }
}
