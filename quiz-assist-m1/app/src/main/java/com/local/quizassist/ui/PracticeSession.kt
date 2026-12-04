package com.local.quizassist.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.local.quizassist.R
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.data.db.QuestionBankDatabase
import com.local.quizassist.engine.CaptureCoordinator
import com.local.quizassist.engine.QuizFlowController
import com.local.quizassist.engine.RunLog
import com.local.quizassist.engine.model.FlowState
import com.local.quizassist.engine.model.QuizStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers

/**
 * M4 练习会话控制器：把「无障碍服务 ↔ 主循环 ↔ 悬浮窗 ↔ 前台通知」串成一条链。
 *
 * 生命周期：练习期间启动前台服务保持进程存活；悬浮窗显示状态与统计。
 * 合规：所有控制按钮（开始/暂停/停止）即时生效，不自动提交试卷。
 */
class PracticeSession(private val context: Context) {

    init {
        // 尽早初始化文件日志（无障碍服务可能还没连接）
        RunLog.init(context.applicationContext)
    }

    /** PracticeService 显式引用（startForeground/stopForeground 需要 Service 上下文） */
    private var serviceContext: android.app.Service? = null

    fun attachService(svc: android.app.Service) {
        serviceContext = svc
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "quiz_assist_foreground"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var controller: QuizFlowController? = null
    private var capture: CaptureCoordinator? = null
    private var panel: FloatingPanel? = null
    private var service: QuizAccessibilityService? = null
    private var regionOverlay: RegionOverlay? = null

    /** 最近一次错误原因，供悬浮窗/诊断展示 */
    @Volatile
    var lastError: String? = null
        private set

    /** 最近一次统计快照：暂停/等待等展示路径必须沿用真实统计，
     *  旧实现传 QuizStats() 空对象 → 面板「总题0|已答0」清零（真机 12:07/12:11 对照实锤） */
    @Volatile
    private var lastStats: QuizStats = QuizStats()

    /** 悬浮窗回调 */
    private val panelCallbacks = object : FloatingPanel.Callbacks {
        override fun onStart() = startPractice()
        override fun onPause() { controller?.pause(); updatePanelState(FlowState.PAUSED) }
        override fun onResume() { controller?.resume(); updatePanelState(FlowState.IDLE) }
        override fun onStop() = stopPractice()
        override fun onRegionToggle() = toggleRegion()
        override fun onClose() {
            // 「关闭」= 退出程序：先停主循环（幂等）→ 收起悬浮窗/区域层（removeView 同步完成）
            // → 停前台服务 → 杀进程。顺序保证面板不会成为无主残留窗口。
            RunLog.i("悬浮窗「关闭」被点击：停止练习、收起面板并退出程序")
            stopPractice()
            hidePanel()
            (serviceContext as? android.app.Service)?.stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
            kotlin.system.exitProcess(0)
        }
    }

    /**
     * 识别区域三态切换（面板「区域」按钮）：
     * 关 → 调（弹出全屏可拖拽/缩放矩形，实时按框内识别，✔ 确认锁定）；
     * 调 → 关（编辑中再点按钮 = 取消，恢复全屏识别）；
     * 开 → 关（恢复全屏自动识别）。两种模式互不干扰。
     */
    private fun toggleRegion() {
        val mode = com.local.quizassist.engine.RecognitionRegion.mode
        if (mode == com.local.quizassist.engine.RecognitionRegion.Mode.OFF) {
            val dm = context.resources.displayMetrics
            com.local.quizassist.engine.RecognitionRegion.beginEdit(dm.widthPixels, dm.heightPixels)
            regionOverlay().showEdit()
        } else {
            com.local.quizassist.engine.RecognitionRegion.clear()
            regionOverlay().hide()
        }
        panel?.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.mode)
    }

    /** ✔ 确认：EDIT → LOCK，遮罩转透传，仅保留边框提示 */
    private fun regionConfirmed() {
        com.local.quizassist.engine.RecognitionRegion.lock()
        regionOverlay()?.showLocked()
        panel?.updateRegionMode(com.local.quizassist.engine.RecognitionRegion.Mode.LOCK)
    }

    private fun regionOverlay(): RegionOverlay {
        return regionOverlay ?: RegionOverlay(context) { regionConfirmed() }.also { regionOverlay = it }
    }

    /** 主循环回调 */
    private val flowListener = object : QuizFlowController.Listener {
        override fun onState(state: FlowState) {
            updatePanelState(state)
            updateNotification(state)
        }

        override fun onProgress(stats: QuizStats, currentStem: String, answer: String) {
            lastStats = stats
            // 运行态第二行 = 当前题干预览（30 字截断，与异常提示区同规格）+ 答案预览（绿色段）。
            // 答案与题干严格同轮配对：翻页/新题识别期显示「识别中…」，决策产出一瞬填充（AnswerPreview）。
            panel?.updateStatsWithAnswer(stats, currentStem, answer)
        }

        override fun onPause(reason: String) {
            panel?.updateStats(lastStats, reason)
            // 所有「自动暂停」都经过本回调（含未确认选中/歧义/未收录/停滞/翻页失败/连续失败/小窗）
            // → 统一触发 8 秒提示音；8 秒窗口内的重复触发由播放器去重
            panel?.playAlertTone()
        }

        override fun onAlert(stem: String, answers: List<String>, letters: String, reason: String) {
            panel?.showAlert(stem, answers, letters, reason)
        }

        override fun onUnmatched(stem: String) {
            // 未收录题：写入本地日志，供人工补充题库
            UnmatchedLog.record(context, stem)
        }

        override fun onFinished(reason: String, stats: QuizStats) {
            panel?.updateStats(stats, reason)
            updatePanelState(FlowState.STOPPED)
            stopForeground()
        }

        override fun onWaitingForTarget(foregroundPackage: String) {
            // 用户还没切到小程序——明确提示，不静默等待
            panel?.updateStats(lastStats, "等待切换到微信小程序页面（当前：$foregroundPackage）")
            updatePanelState(FlowState.WAITING_TARGET)
        }

        override fun onTargetEntered() {
            panel?.updateStats(lastStats, "已进入小程序，开始答题")
            updatePanelState(FlowState.CAPTURING)
        }
    }

    /** 开始练习（幂等） */
    fun startPractice() {
        RunLog.init(context)
        if (controller?.isRunning == true) {
            RunLog.i("练习已在运行，忽略重复启动")
            return
        }
        val a11y = QuizAccessibilityService.instance
        if (a11y == null || !a11y.isReady.get()) {
            RunLog.e("无障碍服务未开启或未连接，无法开始练习（instance=${a11y != null}, ready=${a11y?.isReady?.get()}）")
            lastError = "无障碍服务未开启或未连接"
            panel?.updateStats(lastStats, lastError!!)
            panel?.playAlertTone()
            // 拉起主界面弹引导框（含侧载受限解锁路径），用户不用自己找设置入口
            runCatching {
                context.startActivity(
                    Intent(context, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_A11Y_GUIDE, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        service = a11y
        lastError = null
        lastStats = QuizStats()   // 新一轮练习从零开始计

        val captureCoordinator = CaptureCoordinator(
            a11y,
            listener = object : CaptureCoordinator.FatalErrorListener {
                override fun onFatalError(message: String) {
                    lastError = message
                    panel?.updateStats(lastStats, message)
                    panel?.playAlertTone()   // 致命错误（如截屏不可用）同样出声
                }
            }
        ).also { capture = it }
        controller = QuizFlowController(
            dao = QuestionBankDatabase.get(context).questionDao(),
            scope = scope,
            listener = flowListener,
            captureCoordinator = captureCoordinator
        )

        // 注意：startForeground 已由 PracticeService.onStartCommand 完成，
        // 这里不能也不应再次调用（Android 14+ 重复调用带 type 的版本会抛异常）。
        ensurePanel()
        RunLog.i("启动主循环")
        controller?.start()
        RunLog.i("主循环已调度，isRunning=${controller?.isRunning}")
    }

    fun stopPractice() {
        controller?.stop()
        controller = null
        capture?.close()
        capture = null
        // 区域编辑层随会话回收；识别区域状态保留（重开练习可继续使用）
        regionOverlay?.hide()
        regionOverlay = null
        stopForeground()
    }

    fun showPanel() {
        ensurePanel()
    }

    fun hidePanel() {
        panel?.hide()
        panel = null
        regionOverlay?.hide()
        regionOverlay = null
        com.local.quizassist.engine.RecognitionRegion.clear()
    }

    private fun ensurePanel() {
        if (panel == null) {
            panel = FloatingPanel(context, panelCallbacks).also { it.show() }
        }
    }

    private fun updatePanelState(state: FlowState) {
        panel?.updateState(state)
    }

    // ---------------- 前台服务通知 ----------------

    /**
     * 构建前台通知。由 PracticeService 统一调用 startForeground，避免两处逻辑分裂。
     */
    fun buildNotification(text: String): Notification {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.floating_title),
                    NotificationManager.IMPORTANCE_LOW
                )
                manager.createNotificationChannel(channel)
            }
        }
        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.floating_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun updateNotification(state: FlowState) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val label = when (state) {
            FlowState.PAUSED -> "已暂停"
            FlowState.STOPPED -> "已停止"
            else -> "练习中"
        }
        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.floating_title))
            .setContentText(label)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(state != FlowState.STOPPED)
            .setContentIntent(pending)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun stopForeground() {
        // context 实际是 PracticeService；显式持有 Service 引用避免强转失败
        val svc = serviceContext ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                svc.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                svc.stopForeground(true)
            }
        }
    }
}

private const val TAG = "PracticeSession"
