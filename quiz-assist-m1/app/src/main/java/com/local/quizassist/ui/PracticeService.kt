package com.local.quizassist.ui

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Binder
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import com.local.quizassist.R

/**
 * 练习期间的前台服务：保持进程存活并承载悬浮窗控制面板。
 * 无障碍服务负责真正的节点读取与点击，本服务只做「会话外壳」。
 *
 * ── 关键约束（曾导致「点击开始练习即崩溃」）────────────────────────────
 * Android 要求：由 `startForegroundService()` 启动的服务，必须在 5 秒内调用
 * `startForeground()`，否则系统抛 `ForegroundServiceDidNotStartInTimeException`
 * 并杀掉进程（连带导致无障碍服务绑定断开、提示"无法运行"）。
 *
 * 因此本类在 `onStartCommand()` 的**第一行**就调用 `startForeground()`，
 * 不做任何可能抛异常或耗时的操作；后续逻辑（含权限校验失败）都在其后执行。
 */
class PracticeService : Service() {

    inner class LocalBinder : Binder() {
        val session: PracticeSession get() = practiceSession
    }

    private val binder = LocalBinder()
    private lateinit var practiceSession: PracticeSession

    override fun onCreate() {
        super.onCreate()
        instance = this
        practiceSession = PracticeSession(this).also { it.attachService(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // ⚠️ 必须最先执行：满足 Android 的 5 秒前台服务契约
        promoteToForeground()

        try {
            when (intent?.action) {
                ACTION_START -> {
                    // 2026-11-30 移除自动开始答题：主界面入口只负责唤出控制面板，
                    // 答题必须由用户在面板上手动点「开始」触发（panelCallbacks.onStart）。
                    // EXTRA_AUTO 仅供 adb 无人值守回归（am start ... --ez auto true）保留直启通道。
                    if (Settings.canDrawOverlays(this)) {
                        practiceSession.showPanel()
                    } else {
                        Log.w(TAG, "缺少悬浮窗权限，控制面板不可用")
                    }
                    if (intent?.getBooleanExtra(EXTRA_AUTO, false) == true) {
                        practiceSession.startPractice()
                    }
                }
                ACTION_SHOW_PANEL -> {
                    if (Settings.canDrawOverlays(this)) {
                        practiceSession.showPanel()
                    } else {
                        Log.w(TAG, "缺少悬浮窗权限，无法显示控制面板")
                    }
                }
                ACTION_STOP -> {
                    practiceSession.stopPractice()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        } catch (t: Throwable) {
            // 兜底：Service 内任何未捕获异常都会导致进程被杀，
            // 进而让无障碍服务断开。必须在这里吃掉并记录。
            Log.e(TAG, "onStartCommand 处理异常: ${t.message}", t)
            crashLog("onStartCommand: ${t.javaClass.simpleName}: ${t.message}")
        }
        return START_STICKY
    }

    /** 进入前台：带明确的服务类型，避免 Android 14+ 的类型校验失败 */
    private fun promoteToForeground() {
        try {
            val notification = practiceSession.buildNotification(getString(R.string.state_idle))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    PracticeSession.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(PracticeSession.NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground 失败: ${t.message}", t)
            crashLog("startForeground: ${t.javaClass.simpleName}: ${t.message}")
            // 失败也不能让服务裸奔——退化为普通 startForeground 再试一次
            runCatching {
                startForeground(PracticeSession.NOTIFICATION_ID, practiceSession.buildNotification("启动中"))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        instance = null
        runCatching { practiceSession.stopPractice() }
        super.onDestroy()
    }

    /** 写本地崩溃日志（环形上限，与 RunLog 同策略防无限膨胀），供 adb 拉取排查 */
    private fun crashLog(message: String) {
        runCatching {
            val f = java.io.File(filesDir, "crash_log.txt")
            f.appendText("${System.currentTimeMillis()} $message\n")
            val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
            if (lines.size > CRASH_LOG_MAX_LINES) {
                f.writeText(lines.takeLast(CRASH_LOG_MAX_LINES).joinToString("\n") + "\n")
            }
        }
    }

    companion object {
        private const val TAG = "PracticeService"
        const val ACTION_SHOW_PANEL = "com.local.quizassist.action.SHOW_PANEL"
        /** 启动练习：仅显示面板；答题由面板「开始」按钮手动触发 */
        const val ACTION_START = "com.local.quizassist.action.START"
        const val ACTION_STOP = "com.local.quizassist.action.STOP"
        /** adb 回归专用：唤出面板的同时直接启动主循环（跳过手动「开始」） */
        const val EXTRA_AUTO = "auto"

        /**
         * 服务存活标志（诊断报告 P1）：替代已过时的 ActivityManager.getRunningServices
         * ——API 26+ 起该 API 只保证返回本进程服务且逐步失效，自持标志最可靠。
         */
        @Volatile
        private var instance: PracticeService? = null
        fun isAlive(): Boolean = instance != null

        /** 崩溃日志环形上限（行）：只追加会无限膨胀，超限裁剪保留末尾 */
        private const val CRASH_LOG_MAX_LINES = 500
    }
}
