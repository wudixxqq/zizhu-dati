package com.local.quizassist.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import com.local.quizassist.R
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.engine.PanelMask
import com.local.quizassist.engine.RecognitionRegion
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
        // P1 修正：旧实现标签写 versionCode、值打印 versionName，两者都要真值
        val pi = pm.getPackageInfo(context.packageName, 0)
        sb.appendLine("versionName: ${pi.versionName}")
        sb.appendLine(
            "versionCode: " +
                androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)
        )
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

        // 5. 前台服务（P1：改读服务自持存活标志，弃用过时 getRunningServices）
        sb.appendLine("---- 5. 前台服务 ----")
        sb.appendLine("前台服务运行中: ${PracticeService.isAlive()}")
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

        // 9. 应用运行时状态（升级计划 P1：识别链路的环境侧全部关键参数，报告可独立定因）
        sb.appendLine("---- 9. 应用运行时状态 ----")
        val debuggable = (context.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        sb.appendLine("构建类型: ${if (debuggable) "debug" else "release"}")
        val dm = context.resources.displayMetrics
        sb.appendLine("屏幕: ${dm.widthPixels}x${dm.heightPixels} density=${dm.density} dpi=${dm.densityDpi}")
        sb.appendLine(
            "识别区域模式: ${RecognitionRegion.mode}" +
                if (RecognitionRegion.isActive()) " rect=${RecognitionRegion.rect}" else ""
        )
        sb.appendLine("悬浮窗边界(PanelMask): ${PanelMask.activeBounds ?: "<隐藏/未上报>"}")
        sb.appendLine(
            "顶部带策略: ${PanelMask.topBandPolicy.javaClass.simpleName}" +
                "(固定带底边=${PanelMask.TOP_BAND_BOTTOM_INCLUSIVE})"
        )
        sb.appendLine(
            "调试入口开关(show_debug_tools): " +
                context.resources.getBoolean(R.bool.show_debug_tools)
        )
        val fg = runCatching { QuizAccessibilityService.instance?.foregroundPackage() }.getOrNull()
        sb.appendLine("前台包名: ${fg ?: "<无障碍服务未连接>"}")
        val wechat = runCatching {
            pm.getPackageInfo("com.tencent.mm", 0).versionName
        }.getOrNull()
        sb.appendLine("微信版本: ${wechat ?: "<未安装>"}")
        sb.appendLine()

        // 10. 防御与救援统计（升级计划 P2：各通道触发累计，量化救援成功率）
        sb.appendLine("---- 10. 防御与救援统计（进程启动以来累计）----")
        com.local.quizassist.engine.DefenseCounters.snapshot().forEach { (k, v) ->
            sb.appendLine("$k = $v")
        }
        sb.appendLine()

        // 11. 最近一次采集快照（升级计划 P3：报告时刻的屏幕解析结果）
        sb.appendLine("---- 11. 最近一次采集快照 ----")
        val ds = com.local.quizassist.engine.DiagnosticsSnapshot
        if (ds.updatedAt.isEmpty()) {
            sb.appendLine("<本进程尚未成功采集>")
        } else {
            sb.appendLine("时间=${ds.updatedAt} 来源=${ds.source}")
            sb.appendLine("题干=${ds.stem}")
            sb.appendLine("题型=${ds.type}")
            sb.appendLine("选项=${ds.optionsSummary}")
            sb.appendLine("翻页按钮=${ds.nextButton}")
        }
        sb.appendLine()

        // 12. 最近一帧 OCR 原始框清单（升级计划 P3：清洗前证据，漏行/并框文本层可判）
        sb.appendLine("---- 12. 最近一帧 OCR 原始框（last_ocr_boxes.txt，清洗前）----")
        val rawBoxes = readFile(context, "last_ocr_boxes.txt")
        sb.appendLine(if (rawBoxes.isBlank()) "<空：本进程尚未跑过 OCR>" else rawBoxes)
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
