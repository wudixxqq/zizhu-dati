package com.local.quizassist.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.engine.RunLog
import java.io.File

/**
 * 一键诊断：把排查「点了开始练习没反应 / 自动退出 / 无障碍无法运行」
 * 所需的全部信息汇总成一个文件，可用
 *   adb shell run-as com.local.quizassist cat files/diagnose.txt
 * 拉取（debug 包无需 root）。
 */
object Diagnostics {

    private const val FILE_NAME = "diagnose.txt"

    fun export(context: Context): File {
        val sb = StringBuilder()

        sb.appendLine("======== QuizAssist 诊断报告 ========")
        sb.appendLine("生成时间: ${java.util.Date()}")
        sb.appendLine("包名: ${context.packageName}")
        sb.appendLine()

        // 1. 系统信息
        sb.appendLine("---- 1. 系统信息 ----")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("ROM: ${Build.DISPLAY}")
        sb.appendLine()

        // 2. 安装来源（决定是否触发 Android 14 侧载无障碍限制）
        sb.appendLine("---- 2. 安装信息 ----")
        val pm = context.packageManager
        val installer = try {
            pm.getInstallSourceInfo(context.packageName).installingPackageName
        } catch (e: Throwable) { "未知" }
        sb.appendLine("安装来源(installer): $installer")
        sb.appendLine("是否为侧载(非商店): ${installer !in TRUSTED_INSTALLERS}")
        sb.appendLine("versionCode: ${pm.getPackageInfo(context.packageName, 0).versionName}")
        sb.appendLine()

        // 3. 无障碍状态（核心）
        sb.appendLine("---- 3. 无障碍服务状态 ----")
        val diag = AccessibilityDiagnosis.diagnose(context)
        sb.appendLine("诊断状态: ${diag.state}")
        sb.appendLine("是否侧载: ${diag.isSideloaded}")
        sb.appendLine("说明: ${AccessibilityDiagnosis.explain(diag)}")
        val enabledSvcs = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        sb.appendLine("enabled_accessibility_services: ${enabledSvcs.ifEmpty { "<空>" }}")
        sb.appendLine("accessibility_enabled: ${Settings.Secure.getString(context.contentResolver, "accessibility_enabled")}")
        val svc = QuizAccessibilityService.instance
        sb.appendLine("服务单例是否存活: ${svc != null}")
        sb.appendLine("服务 isReady: ${svc?.isReady?.get()}")
        sb.appendLine()

        // 4. 权限
        sb.appendLine("---- 4. 关键权限 ----")
        sb.appendLine("SYSTEM_ALERT_WINDOW: ${canDrawOverlays(context)}")
        sb.appendLine("包已安装: ${isInstalled(context)}")
        sb.appendLine()

        // 5. 前台服务
        sb.appendLine("---- 5. 前台服务 ----")
        sb.appendLine("前台服务运行中: ${isForegroundServiceRunning(context)}")
        sb.appendLine()

        // 6. 运行日志（最关键）
        sb.appendLine("---- 6. 运行日志 RunLog ----")
        val runLog = RunLog.read()
        sb.appendLine(if (runLog.isBlank()) "<空：尚未运行过练习>" else runLog)
        sb.appendLine()

        // 7. 崩溃日志
        sb.appendLine("---- 7. 崩溃日志 crash_log.txt ----")
        val crash = readFile(context, "crash_log.txt")
        sb.appendLine(if (crash.isBlank()) "<空>" else crash)
        sb.appendLine()

        // 8. 节点快照
        sb.appendLine("---- 8. 节点快照 node_dump.txt ----")
        val nodes = readFile(context, "node_dump.txt")
        sb.appendLine(if (nodes.isBlank()) "<空：未执行节点抓取>" else nodes)
        sb.appendLine()
        sb.appendLine("======== 诊断结束 ========")

        val file = File(context.filesDir, FILE_NAME)
        file.writeText(sb.toString())
        return file
    }

    private fun canDrawOverlays(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    private fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(context.packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun isForegroundServiceRunning(context: Context): Boolean = try {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        manager.getRunningServices(100)
            .any { it.service.className == "com.local.quizassist.ui.PracticeService" }
    } catch (e: Throwable) {
        false
    }

    private fun readFile(context: Context, name: String): String = try {
        File(context.filesDir, name).readText()
    } catch (e: Throwable) {
        ""
    }

    private val TRUSTED_INSTALLERS = setOf(
        "com.android.vending", "com.xiaomi.market", "com.huawei.appmarket",
        "com.oppo.market", "com.vivo.store", "com.tencent.qqpimsecure",
        "com.coolapk.market", "com.baidu.appstore"
    )
}
