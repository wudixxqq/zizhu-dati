package com.local.quizassist.engine

import android.util.Log
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.engine.model.ScreenSnapshot
import com.local.quizassist.ocr.OcrRecognizer
import com.local.quizassist.ocr.ScreenCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.math.roundToInt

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

        /** 节点路径连续失败多少次后熔断（本次任务全程改用 OCR） */
        const val NODE_FAIL_LIMIT = 3
    }

    interface FatalErrorListener {
        fun onFatalError(message: String)
    }

    /** 统计：OCR 兜底触发次数（用于诊断节点路径是否失效） */
    @Volatile
    var ocrFallbackCount: Int = 0
        private set

    /**
     * ocr_v1.1 节点路径熔断：连续失败计数（解析不出题目/退化快照各记 1 次，
     * 成功一次即清零）。达到 [NODE_FAIL_LIMIT] → 本次任务全程禁用节点路径，
     * 不再做无效的节点树遍历与「仅采集到 0 个文本节点」告警（canvas 渲染的
     * 小程序节点树恒为空，每轮白付一次遍历成本 + 一条日志噪音）。
     */
    @Volatile
    var nodeFailStreak: Int = 0
        private set

    /** 节点路径是否已熔断禁用；任务重新启动（[resetNodePathState]）后恢复节点优先 */
    @Volatile
    var nodePathDisabled: Boolean = false
        private set

    /** 任务启动时复位：恢复「节点优先 + OCR 兜底」初始策略 */
    fun resetNodePathState() {
        nodeFailStreak = 0
        nodePathDisabled = false
    }

    /** 最近一次 capture 的采集来源（诊断升级 P3，报告第 11 节「来源」字段） */
    @Volatile
    var lastSource: String = ""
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

    /**
     * 采集当前题目快照；节点路径失败时自动走 OCR。
     * ocr_v1.0 项1：anchorStemTopY=已学习的题干首行顶部 y（null=未学习，行为同旧）。
     */
    suspend fun capture(anchorStemTopY: Int? = null): ScreenSnapshot? {
        // 1) 节点路径（熔断后跳过：不再遍历空节点树、不再刷「仅采集到 0 个文本节点」）
        val lines: List<String>
        val fromNodes: ScreenSnapshot?
        if (nodePathDisabled) {
            lines = emptyList()
            fromNodes = null
        } else {
            lines = withContext(Dispatchers.Main) { service.collectTextLines() }
            fromNodes = NodeScreenParser.parse(lines)
        }
        // 退化快照判定：解析"成功"但没有选项且不是提交页——多为 WebView 未暴露题目文本、
        // 仅采到页面装饰节点被误当题干（Android 17 新机实测：[更多, 关闭] 空转 32 轮，
        // OCR 兜底被"节点解析成功"挡住从未触发）。此时不能采信，继续走 OCR。
        val nodeDegenerate = fromNodes != null &&
            fromNodes.options.isEmpty() && !fromNodes.isSubmitScreen
        if (fromNodes != null && !nodeDegenerate) {
            nodeFailStreak = 0
            if (ocrFallbackCount > 0) {
                RunLog.i("节点路径恢复（此前 OCR 兜底 $ocrFallbackCount 次）")
                ocrFallbackCount = 0
            }
            lastSource = "节点"
            return fromNodes
        }

        // 节点路径失败/退化 → 计入连续失败；达到阈值即熔断（本任务全程 OCR）
        if (!nodePathDisabled) {
            nodeFailStreak++
            if (nodeFailStreak >= NODE_FAIL_LIMIT) {
                nodePathDisabled = true
                RunLog.i(
                    "节点路径连续 $nodeFailStreak 次未解析出题目，本次任务熔断：全程改用 OCR" +
                        "（重新开始后自动恢复节点优先）"
                )
            }
        }

        // 2) OCR 兜底
        // 注意：微信小程序的 WebView 通常**不暴露**无障碍文本节点（实测节点数为 0），
        // 因此 OCR 兜底不是"备选"，而是这类页面的**主路径**。
        RunLog.i(
            when {
                nodePathDisabled && lines.isEmpty() && nodeFailStreak >= NODE_FAIL_LIMIT ->
                    "OCR 识别（节点路径已熔断）"
                nodeDegenerate -> "节点快照退化（文本 ${lines.size} 行、选项=0），尝试 OCR"
                else -> "节点路径未解析出题目（原始文本 ${lines.size} 行），尝试 OCR"
            }
        )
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
            // OCR 不可用时回吐节点快照（可能为退化快照），保持主循环原有停滞保护行为
            return fromNodes
        }
        screenshotUnavailableLogged = false

        // 调试：把 OCR 实际拿到的位图落盘（每次覆盖），供 adb run-as 拉取比对。
        // ocr_v1.0 优化项5.3：PNG(100) 全屏编码同步耗时 30~80ms，压在采集热路径上
        // 直接拖慢翻页响应——改为「同步浅拷贝（毫秒级 memcpy）+ IO 协程异步编码」。
        // 必须拷贝：位图所有权在 ScreenCapture 缓存（新帧到达即 recycle 旧帧），
        // 异步线程直接压缩原图会撞上 recycle。文件名与路径保持不变，取证流程零改动。
        debugDumpFrame(bitmap)

        // OCR 识别加超时保护：引擎异常时不能把主循环卡死
        var roiHit = false
        var rowBandHit = false
        val snap = try {
            withTimeout(OcrTimeoutMs) {
                // 手动识别区域（RecognitionRegion）：框外内容不参与识别。
                // 在裁剪位图上跑 OCR，再把行坐标平移回全屏坐标系——
                // 下游（选项中心/翻页按钮/选中校验扫描带）全部按全屏像素工作，无需改动。
                val region = if (RecognitionRegion.isActive()) RecognitionRegion.rect else null
                val crop = region?.let {
                    runCatching {
                        android.graphics.Bitmap.createBitmap(
                            bitmap, it.left, it.top,
                            (it.right - it.left).coerceAtMost(bitmap.width - it.left),
                            (it.bottom - it.top).coerceAtMost(bitmap.height - it.top)
                        )
                    }.getOrNull()
                }
                val srcBmp = crop ?: bitmap
                val dx = if (crop != null) region!!.left else 0
                val dy = if (crop != null) region!!.top else 0
                val ocrLines = ocr.recognizeLines(srcBmp).let { ls ->
                    if (dx == 0 && dy == 0) ls
                    else ls.map { OcrScreenParser.OcrLine(it.text, com.local.quizassist.engine.model.Point(it.center.x + dx, it.center.y + dy), it.left?.let { l -> l + dx }, it.height) }
                }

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
                var snap = OcrScreenParser.parse(filtered, anchorStemTopY)

                // P0（docs/stall-loop-investigation.md）：题干正常但选项为 0——
                // 超短选项（「一」「二」）/灰色低对比选项被主档 DB 漏检 →
                // 裁剪「题干底边 ~ 导航行顶边」放大 2 倍 + 降阈值档二次识别。
                // 扩展（真机 q7 数字6漏找 2026-11-29）：部分漏检（选项里有 ≤2 字短项）同样触发——
                // 单字符数字/笔画稀疏项是 det 弱区，「选项=2:[长文,5]」丢 6/7 就是这种半漏状态。
                val cur = snap
                if (cur != null && cur.stem.isNotBlank() && !cur.isSubmitScreen &&
                    FlowPolicy.needsRoiRecovery(cur.options.map { it.text }, cur.options.map { it.label })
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
                    val yTop = (stemBottom ?: srcBmp.height / 3 + dy) + 30
                    val yBottom = (navTop ?: srcBmp.height + dy) - 30
                    if (yBottom - yTop >= 100) {
                        // ROI 同样只在识别区域内进行（全屏坐标 → 区域本地坐标）
                        val roiTop = (yTop - dy).coerceIn(0, srcBmp.height - 40)
                        val roiBottom = (yBottom - dy).coerceIn(roiTop + 40, srcBmp.height)
                        val extra = PanelMask.filterOut(
                            ocr.recognizeOptionsRegion(srcBmp, roiTop, roiBottom).let { ls ->
                                if (dx == 0 && dy == 0) ls
                                else ls.map { OcrScreenParser.OcrLine(it.text, com.local.quizassist.engine.model.Point(it.center.x + dx, it.center.y + dy), it.left?.let { l -> l + dx }, it.height) }
                            }, PanelMask.activeBounds
                        )
                        val retry = OcrScreenParser.parse(filtered + extra, anchorStemTopY)
                        // 采纳条件：选项集只增不减（防 ROI 半程渲染帧反而给出更差结果覆盖主档）
                        if (retry != null && retry.options.isNotEmpty() &&
                            retry.options.size >= cur.options.size
                        ) {
                            if (retry.options.size > cur.options.size) {
                                RunLog.i("选项区放大二次识别补齐 ${retry.options.size - cur.options.size} 个漏项（共 ${retry.options.size} 项，区域 y $yTop-$yBottom）")
                                DefenseCounters.roiRestored.incrementAndGet()
                                roiHit = true
                                snap = retry
                            } else if (cur.options.isEmpty()) {
                                RunLog.i("选项区放大二次识别恢复 ${retry.options.size} 个选项（区域 y $yTop-$yBottom）")
                                DefenseCounters.roiRestored.incrementAndGet()
                                roiHit = true
                                snap = retry
                            }
                        }
                    }
                }
                // 行级直识修复（真机 q41 13:10：C 行正文被 DB 整行漏框，只剩「C.」标签/「—」标点）：
                // 正文归一化为空的选项行，跳过检测直接按行带 rec（含对比度拉伸），读出即回填。
                val cur2 = snap
                if (cur2 != null) {
                    val bad = cur2.options.indices.filter { i ->
                        com.local.quizassist.core.TextNormalizer.normalizeOption(cur2.options[i].text).isEmpty()
                    }
                    if (bad.isNotEmpty()) {
                        val fixed = cur2.options.toMutableList()
                        var n = 0
                        for (i in bad) {
                            val c = cur2.options[i].center ?: continue
                            // 实验定参：竖向 ±30（±45 会把「一、二」的「一」读成「-」）、
                            // 横向含字母标签起 x-30（排除勾选圈）、右至 520px
                            val bx0 = (c.x - 30 - dx).coerceIn(0, srcBmp.width - 100)
                            val by0 = (c.y - 30 - dy).coerceIn(0, srcBmp.height - 50)
                            val by1 = (c.y + 30 - dy).coerceAtMost(srcBmp.height - 1)
                            val bx1 = (bx0 + 520).coerceAtMost(srcBmp.width - 40)
                            val res = runCatching { ocr.recognizeRowBand(srcBmp, bx0, by0, bx1, by1) }.getOrNull()
                            if (res != null) {
                                val body = res.first
                                    .replace(Regex("^\\s*[A-Fa-f]\\s*[.、．:：]?\\s*"), "").trim()
                                if (com.local.quizassist.core.TextNormalizer.normalizeOption(body).isNotEmpty()) {
                                    RunLog.i("行级直识修复：idx=$i「${cur2.options[i].text}」→「$body」(${String.format(java.util.Locale.US, "%.2f", res.second)})")
                                    fixed[i] = cur2.options[i].copy(text = body)
                                    n++
                                }
                            }
                        }
                        if (n > 0) snap = cur2.copy(options = fixed)
                    }
                }
                // 投影行带兜底（真机 q41 13:10 帧：A/C 行**连标签框都没生成**——
                // box 驱动的行级直识覆盖不到整行丢失）。不依赖检测框：
                // 对选项区做像素行投影找文本带 → 逐带直识（含对比度拉伸）→ 替换主档破行重解析。
                val cur3 = snap
                if (cur3 != null && cur3.stem.isNotBlank() && !cur3.isSubmitScreen &&
                    FlowPolicy.needsRoiRecovery(cur3.options.map { it.text }, cur3.options.map { it.label })
                ) {
                    val navTop3 = filtered
                        .filter { it.text.contains("试卷") || it.text.contains("上一") || it.text.contains("下一") }
                        .minOfOrNull { it.center.y }
                    val stemBottom3 = filtered
                        .filter {
                            it.center.y < (navTop3 ?: bitmap.height) &&
                                it.text.length >= 4 && cur3.stem.contains(it.text.take(4))
                        }
                        .maxOfOrNull { it.center.y }
                    val yTop3 = (stemBottom3 ?: srcBmp.height / 3 + dy) + 30
                    val yBottom3 = (navTop3 ?: srcBmp.height + dy) - 30
                    if (yBottom3 - yTop3 >= 100) {
                        val scanTop = (yTop3 - dy).coerceIn(0, srcBmp.height - 40)
                        val scanBottom = (yBottom3 - dy).coerceIn(scanTop + 40, srcBmp.height - 1)
                        // 实验最优几何：含字母标签、排除勾选圈、右至内容区。
                        // ocr_v1.0 项2：横区比例化——140/700 为 1080p 实测值，按屏宽等比
                        // （roundToInt 在 1080p 逐位复现 140/700），任意分辨率自适应。
                        val projL = (bitmap.width * 140f / 1080f).roundToInt()
                        val projR = (bitmap.width * 700f / 1080f).roundToInt()
                        val sx0 = (projL - dx).coerceIn(0, srcBmp.width - 100)
                        val sx1 = (projR - dx).coerceIn(sx0 + 100, srcBmp.width - 20)
                        val proj = PanelMask.filterOut(
                            runCatching { ocr.recognizeTextRowBands(srcBmp, sx0, scanTop, sx1, scanBottom) }
                                .getOrDefault(emptyList()).let { ls ->
                                    if (dx == 0 && dy == 0) ls
                                    else ls.map { OcrScreenParser.OcrLine(it.text, com.local.quizassist.engine.model.Point(it.center.x + dx, it.center.y + dy), it.left?.let { l -> l + dx }, it.height) }
                                }, PanelMask.activeBounds
                        )
                        if (proj.isNotEmpty()) {
                            val labelRe = Regex("^\\s*[A-Fa-f]\\s*[.、．:：]?\\s*")
                            val bodyOf = fun(l: OcrScreenParser.OcrLine): String =
                                com.local.quizassist.core.TextNormalizer.normalizeOption(l.text.replace(labelRe, ""))
                            // 主档行仅当「正文不短于投影行」时保留（投影几何更稳，优先采纳）
                            val kept = filtered.filter { l ->
                                if (l.center.y !in yTop3..yBottom3) return@filter true
                                val p = proj.firstOrNull { kotlin.math.abs(it.center.y - l.center.y) <= 30 }
                                    ?: return@filter true
                                bodyOf(l).isNotEmpty() && bodyOf(l).length >= bodyOf(p).length
                            }
                            val added = proj.filter { p -> kept.none { kotlin.math.abs(it.center.y - p.center.y) <= 30 } }
                            val retry = OcrScreenParser.parse(kept + added, anchorStemTopY)
                            val goodBefore = cur3.options.count { com.local.quizassist.core.TextNormalizer.normalizeOption(it.text).isNotEmpty() }
                            val goodAfter = retry?.options?.count { com.local.quizassist.core.TextNormalizer.normalizeOption(it.text).isNotEmpty() } ?: 0
                            if (retry != null && goodAfter > goodBefore) {
                                RunLog.i("投影行带兜底恢复 ${added.size} 行：${(added + proj).map { it.text }.distinct()}")
                                DefenseCounters.rowBandRestored.incrementAndGet()
                                rowBandHit = true
                                snap = retry
                            }
                        }
                    }
                }
                // 翻页按钮贴区域底边漏检修复（新设备 2026-11-29 14:42 q5：按钮行底边距
                // 区域框底边仅 21px，DB 边缘截断效应使主档对按钮行时检时漏（14:42:10 帧整行
                // 漏检 → 快照无翻页坐标；重采两帧坐标抖动/缺失 → BUTTON_NOT_FOUND）。
                // 放大 ROI 档探针实测稳定读出「下一题@801,1688」→ 缺翻页坐标时补识别底带。
                val cur4 = snap
                if (cur4 != null && cur4.stem.isNotBlank() && !cur4.isSubmitScreen &&
                    cur4.nextButtonCenter == null && srcBmp.height >= 400
                ) {
                    val bandTop = srcBmp.height - 400
                    val extra = PanelMask.filterOut(
                        ocr.recognizeOptionsRegion(srcBmp, bandTop, srcBmp.height).let { ls ->
                            if (dx == 0 && dy == 0) ls
                            else ls.map { OcrScreenParser.OcrLine(it.text, com.local.quizassist.engine.model.Point(it.center.x + dx, it.center.y + dy), it.left?.let { l -> l + dx }, it.height) }
                        }, PanelMask.activeBounds
                    )
                    if (extra.isNotEmpty()) {
                        val retry = OcrScreenParser.parse(filtered + extra, anchorStemTopY)
                        if (retry != null && retry.nextButtonCenter != null &&
                            retry.options.size >= cur4.options.size
                        ) {
                            RunLog.i("区域底带放大补识别恢复翻页坐标 (${retry.nextButtonCenter.x},${retry.nextButtonCenter.y})")
                            DefenseCounters.navBandRestored.incrementAndGet()
                            snap = retry
                        }
                    }
                }
                // 裁剪位图用完即回收（全屏位图由 ScreenCapture 缓存持有，不可回收）
                runCatching { crop?.recycle() }
                snap
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // withTimeout 的 TimeoutCancellationException 也属此类——任务仍活跃则是**真超时**，
            // 记 E 并返回 null 让主循环继续；任务已失活才是外部主动取消（停止/解绑），透传不误记
            // （新设备 13:50 实锤：取消被误报「OCR 识别异常/超时」E 级）
            if (currentCoroutineContext().isActive) {
                RunLog.e("OCR 识别异常/超时", ce)
                null
            } else throw ce
        } catch (t: Throwable) {
            RunLog.e("OCR 识别异常/超时", t)
            null
        }
        if (snap != null) {
            lastSource = when {
                roiHit -> "OCR+ROI补齐"
                rowBandHit -> "OCR+投影行带"
                else -> "OCR"
            }
            ocrFallbackCount++
            DefenseCounters.ocrFallback.incrementAndGet()
            RunLog.i("OCR 兜底成功：题干=${snap.stem.take(20)} 选项=${snap.options.size}")
        } else {
            RunLog.w("OCR 兜底未解析出题目结构")
        }
        return snap ?: fromNodes
    }

    /**
     * ocr_v1.0 优化项5.3：调试帧异步落盘。
     * 采集线程只做 copy（memcpy，毫秒级）；PNG 编码在 IO 协程完成。
     * 上一帧还在编码时直接跳过本帧（帧循环 1~2s，编码 30~80ms，实际几乎不重叠），
     * 保证任何时刻至多一个写盘任务与一份拷贝驻留。
     */
    private val debugScope = kotlinx.coroutines.CoroutineScope(
        Dispatchers.IO + kotlinx.coroutines.SupervisorJob()
    )
    private val debugDumpInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun debugDumpFrame(bitmap: android.graphics.Bitmap) {
        if (!debugDumpInFlight.compareAndSet(false, true)) return
        val copy = runCatching {
            bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        }.getOrNull()
        if (copy == null) {
            debugDumpInFlight.set(false)
            return
        }
        val file = java.io.File(service.filesDir, "debug_capture.png")
        debugScope.launch {
            try {
                runCatching {
                    file.outputStream().use { out ->
                        copy.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    }
                }
            } finally {
                runCatching { copy.recycle() }
                debugDumpInFlight.set(false)
            }
        }
    }

    fun close() {
        debugScope.cancel()
        ocr.close()
    }
}
