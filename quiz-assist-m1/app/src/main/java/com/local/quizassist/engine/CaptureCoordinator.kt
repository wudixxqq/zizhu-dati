package com.local.quizassist.engine

import android.util.Log
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.engine.model.ScreenSnapshot
import com.local.quizassist.ocr.OcrRecognizer
import com.local.quizassist.ocr.ScreenCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * M3 组合采集器：节点路径优先，失败则回退 OCR。
 *
 * 策略：微信小程序多数情况下 WebView 文本可被无障碍读到（零误差、免截屏）；
 * 只有节点路径解析不出题目结构时，才启动截图 + OCR，避免无谓的性能与耗电开销。
 */
class CaptureCoordinator(
    private val service: QuizAccessibilityService,
    private val ocr: OcrRecognizer = OcrRecognizer(),
    /** 致命错误回调（如截屏能力不可用） */
    private val listener: FatalErrorListener? = null
) {
    companion object {
        private const val TAG = "QuizCapture"

        /** OCR 单次识别超时（毫秒）——防止引擎异常把主循环卡死 */
        const val OcrTimeoutMs = 8000L
    }

    interface FatalErrorListener {
        fun onFatalError(message: String)
    }

    /** 统计：OCR 兜底触发次数（用于诊断节点路径是否失效） */
    @Volatile
    var ocrFallbackCount: Int = 0
        private set

    /** 截屏不可用是否已提示过（避免每轮刷屏） */
    private var screenshotUnavailableLogged = false

    /**
     * 当前是否疑似 MIUI 小窗/分屏模式。
     * 此模式下注入点击会错位（实测点 B 选了 A），主循环必须暂停一切点击。
     */
    @Volatile
    var freeformSuspected: Boolean = false
        private set

    /** 采集当前题目快照；节点路径失败时自动走 OCR */
    suspend fun capture(): ScreenSnapshot? {
        // 1) 节点路径
        val lines = withContext(Dispatchers.Main) { service.collectTextLines() }
        val fromNodes = NodeScreenParser.parse(lines)
        if (fromNodes != null) {
            if (ocrFallbackCount > 0) {
                RunLog.i("节点路径恢复（此前 OCR 兜底 $ocrFallbackCount 次）")
                ocrFallbackCount = 0
            }
            return fromNodes
        }

        // 2) OCR 兜底
        // 注意：微信小程序的 WebView 通常**不暴露**无障碍文本节点（实测节点数为 0），
        // 因此 OCR 兜底不是"备选"，而是这类页面的**主路径**。
        RunLog.i("节点路径未解析出题目（原始文本 ${lines.size} 行），尝试 OCR")
        // ScreenCapture 返回的已是软件位图（内部完成 HARDWARE→ARGB_8888 转换与缓存）
        val bitmap = withContext(Dispatchers.Main) { ScreenCapture.captureByAccessibility() }
        if (bitmap == null) {
            // 截屏能力不可用是**配置性错误**，不是临时故障 → 只提示一次，避免刷屏
            if (!screenshotUnavailableLogged) {
                screenshotUnavailableLogged = true
                RunLog.e(
                    "截屏不可用：服务配置需含 android:canTakeScreenshot=\"true\"（Android 11+），" +
                        "或改用 MediaProjection 授权。OCR 兜底路径当前无法工作。"
                )
                listener?.onFatalError(
                    "截屏能力不可用，无法使用 OCR 识别。请重新安装应用以更新无障碍服务配置，" +
                        "或在系统设置中重新开启无障碍服务。"
                )
            }
            return null
        }
        screenshotUnavailableLogged = false

        // 调试：把 OCR 实际拿到的位图落盘（每次覆盖），供 adb run-as 拉取比对。
        runCatching {
            java.io.File(service.filesDir, "debug_capture.png").outputStream().use { out ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
        }

        // OCR 识别加超时保护：引擎异常时不能把主循环卡死
        val snap = try {
            withTimeout(OcrTimeoutMs) {
                val ocrLines = ocr.recognizeLines(bitmap)

                // MIUI 小窗/分屏检测：此模式下注入点击会错位（实测点 B 选了 A），必须暂停点击。
                // 信号一：截屏左右边缘出现桌面暗条（深色壁纸时有效）
                val darkStrip = runCatching { ScreenCapture.hasDarkSideStrip(bitmap) }.getOrDefault(false)
                // 信号二：小程序标题「在线练习」偏离屏幕中心（浅色壁纸时暗条失效，此信号更可靠）
                // 必须限定为**页面顶部的短标题**：自家 App 的说明文字里也含「在线练习」
                // （「打开微信小程序『在线练习』页面…」），不加限定会误报小窗（真机踩坑）。
                val titleLine = ocrLines.firstOrNull {
                    val t = it.text.replace(" ", "").replace("‹", "").replace("›", "")
                    t == "在线练习" && it.center.y < bitmap.height * 0.15
                }
                val offsetTitle = titleLine != null && WindowMode.isOffsetTitle(titleLine.center.x, bitmap.width)
                val suspected = darkStrip || offsetTitle
                if (suspected != freeformSuspected) {
                    freeformSuspected = suspected
                    if (suspected) {
                        RunLog.w(
                            "检测到小程序疑似处于 MIUI 小窗/分屏模式" +
                                (if (darkStrip) "（边缘暗条）" else "") +
                                (if (offsetTitle) "（标题偏移 x=${titleLine?.center?.x}）" else "")
                        )
                    } else RunLog.i("小程序已恢复全屏")
                }

                // 根因修复：悬浮窗上显示着「上一题的题干」，不剔除会被解析器当成当前题干，
                // 导致翻页判定永远「页面未变化」（真机实测）。
                val filtered = PanelMask.filterOut(ocrLines, PanelMask.activeBounds)
                if (filtered.size < ocrLines.size) {
                    RunLog.i("已剔除悬浮窗区域识别行 ${ocrLines.size - filtered.size} 条")
                }
                var snap = OcrScreenParser.parse(filtered)

                // P0（docs/stall-loop-investigation.md）：题干正常但选项为 0——
                // 超短选项（「一」「二」）/灰色低对比选项被主档 DB 漏检 →
                // 裁剪「题干底边 ~ 导航行顶边」放大 2 倍 + 降阈值档二次识别
                val cur = snap
                if (cur != null && cur.options.isEmpty() &&
                    cur.stem.isNotBlank() && !cur.isSubmitScreen
                ) {
                    val navTop = filtered
                        .filter { it.text.contains("试卷") || it.text.contains("上一") || it.text.contains("下一") }
                        .minOfOrNull { it.center.y }
                    val stemBottom = filtered
                        .filter {
                            it.center.y < (navTop ?: bitmap.height) &&
                                it.text.length >= 4 && cur.stem.contains(it.text.take(4))
                        }
                        .maxOfOrNull { it.center.y }
                    val yTop = (stemBottom ?: bitmap.height / 3) + 30
                    val yBottom = (navTop ?: bitmap.height) - 30
                    if (yBottom - yTop >= 100) {
                        val extra = PanelMask.filterOut(
                            ocr.recognizeOptionsRegion(bitmap, yTop, yBottom), PanelMask.activeBounds
                        )
                        val retry = OcrScreenParser.parse(filtered + extra)
                        if (retry != null && retry.options.isNotEmpty()) {
                            RunLog.i("选项区放大二次识别恢复 ${retry.options.size} 个选项（区域 y $yTop-$yBottom）")
                            snap = retry
                        }
                    }
                }
                snap
            }
        } catch (t: Throwable) {
            RunLog.e("OCR 识别异常/超时", t)
            null
        }
        if (snap != null) {
            ocrFallbackCount++
            RunLog.i("OCR 兜底成功：题干=${snap.stem.take(20)} 选项=${snap.options.size}")
        } else {
            RunLog.w("OCR 兜底未解析出题目结构")
        }
        return snap
    }

    fun close() = ocr.close()
}
