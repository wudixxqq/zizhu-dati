package com.local.quizassist.engine

import android.util.Log
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.core.matcher.QuestionMatcher
import com.local.quizassist.data.db.QuestionDao
import com.local.quizassist.engine.model.FlowDecision
import com.local.quizassist.engine.model.FlowState
import com.local.quizassist.engine.model.QuizStats
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * M2 主循环控制器：识别 → 匹配 → 点选 → 翻页 → 循环。
 *
 * 线程模型：主循环运行在 Dispatchers.Default（后台），
 * 所有无障碍调用（读节点/点击）切到 Dispatchers.Main 执行，
 * 因为 AccessibilityService 的节点遍历与手势需在主线程完成。
 *
 * 合规约束（代码层硬性）：
 * - 检测到提交页（isSubmitScreen）立即 STOP，永不点击提交按钮。
 * - 暂停/停止标志每步检查，一键即时生效。
 * - OCR 兜底路径（M3）以 [captureFallback] 扩展点预留，M2 默认返回 null。
 */
class QuizFlowController(
    private val dao: QuestionDao,
    private val scope: CoroutineScope,
    private val listener: Listener? = null,
    /** M3 组合采集器（节点优先 + OCR 兜底）；为空时仅走节点路径 */
    private val captureCoordinator: CaptureCoordinator? = null,
    /** OCR 兜底采集扩展点（自定义实现时使用） */
    private val captureFallback: suspend () -> ScreenSnapshot? = { null },
    /**
     * 允许答题的目标应用包名白名单。
     * 空集合 = 不限制（任何前台应用都可答题）。
     * 默认只允许微信——避免在自己的 App 或其他界面上误点。
     */
    private val targetPackages: Set<String> = setOf("com.tencent.mm")
) {
    companion object {
        private const val TAG = "QuizFlow"
    }

    interface Listener {
        fun onState(state: FlowState) {}
        fun onProgress(stats: QuizStats, currentStem: String, answer: String) {}
        fun onPause(reason: String) {}
        /** 异常提示（声音+悬浮窗提示区）：题干已识别但答案无法确认/交互异常时回调 */
        fun onAlert(stem: String, answers: List<String>, letters: String, reason: String) {}
        fun onUnmatched(stem: String) {}
        fun onFinished(reason: String, stats: QuizStats) {}
        /** 当前前台不是目标应用，等待用户切换（不计入失败） */
        fun onWaitingForTarget(foregroundPackage: String) {}
        /** 已进入目标应用，开始答题 */
        fun onTargetEntered() {}
        /** 致命错误（如截屏能力不可用），需要用户处理 */
        fun onFatalError(message: String) {}
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isPaused: Boolean = false
        private set

    private var job: Job? = null
    private val stats = QuizStats()

    /** 启动练习主循环 */
    fun start() {
        if (isRunning) return
        val service = QuizAccessibilityService.instance
        if (service == null || !service.isReady.get()) {
            RunLog.e("无障碍服务未开启或未连接，无法启动主循环")
            listener?.onFinished("无障碍服务未开启", stats)
            return
        }
        isRunning = true
        isPaused = false
        stats.reset()
        // 任务启动复位节点路径熔断：恢复「节点优先 + OCR 兜底」初始策略
        captureCoordinator?.resetNodePathState()
        job = scope.launch(Dispatchers.Default) {
            try {
                runLoop(service)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // 用户点「停止」/服务解绑属主动取消：正常结束（finally 记「主循环结束」），
                // 不是异常——旧版记 E「主循环异常」误导诊断（新设备 14:26 实锤）；重抛保持取消语义
                throw ce
            } catch (t: Throwable) {
                // 兜底：主循环异常不能让进程崩掉（会连带断开无障碍服务）
                RunLog.e("主循环异常: ${t.message}", t)
                listener?.onFinished("异常：${t.message}", stats)
            } finally {
                isRunning = false
                setState(FlowState.STOPPED)
                RunLog.i("主循环结束：$stats")
            }
        }
    }

    /** 暂停（主循环每步检查，即时生效） */
    fun pause() {
        if (!isRunning) return
        isPaused = true
        setState(FlowState.PAUSED)
        listener?.onPause("用户暂停")
    }

    /** 继续 */
    fun resume() {
        if (!isRunning) return
        isPaused = false
        // 允许重新评估当前题：暂停期间用户可能已手动作答/翻页
        resumeToken.incrementAndGet()
    }

    /** 用户每次点「继续」+1，主循环据此清空「同一题去重」状态 */
    private val resumeToken = java.util.concurrent.atomic.AtomicInteger()

    /** 停止（终止循环） */
    fun stop() {
        isRunning = false
        isPaused = false
        job?.cancel()
        job = null
        setState(FlowState.STOPPED)
        listener?.onFinished("用户停止", stats)
    }

    private suspend fun runLoop(service: QuizAccessibilityService) {
        // 一次加载题库，构建匹配器（题库练习期间不变）
        val questions = withContext(Dispatchers.IO) { dao.getAll() }.map { it.toQuestion() }
        if (questions.isEmpty()) {
            RunLog.e("题库为空，请先导入题库")
            listener?.onFinished("题库为空，请先导入题库", stats)
            return
        }
        val decider = MatchDecider(QuestionMatcher(questions))
        RunLog.i("题库加载完成：${questions.size} 题，开始主循环")
        RunLog.i("无障碍服务就绪=${service.isReady.get()}，采集方式=${if (captureCoordinator != null) "节点+OCR兜底" else "仅节点"}")

        val failCounter = FlowPolicy.FailCounter()
        val noQuestionStall = FlowPolicy.NoQuestionStall()
        var lastStem = ""
        var lastSnapshot: ScreenSnapshot? = null
        var loopCount = 0
        var lastForeground: String? = null
        var seenResumeToken = resumeToken.get()
        // ocr_v1.0 项1：顶部动态锚点——首题有效点击后锁定题干顶部 y，
        // 后续帧屏蔽锚点之上的状态栏/标题栏噪声框（缓冲与放行回退在解析器内）。
        // 安全阀：start 重建循环即清空；手动识别区域/小窗模式变更 → 清空重学。
        var learnedStemTopY: Int? = null
        var lastRegionKey = ""
        var lastFreeform = false

        while (currentCoroutineContext().isActive && isRunning) {
            if (isPaused) {
                delay(FlowPolicy.LOOP_TICK_MS)
                continue
            }
            // 用户点过「继续」：清空去重，重新评估当前题
            if (resumeToken.get() != seenResumeToken) {
                seenResumeToken = resumeToken.get()
                lastStem = ""
                lastSnapshot = null
            }
            loopCount++

            // ocr_v1.0 项1 安全阀③：手动识别区域或小窗/分屏模式变更 → 锚点作废重学
            val regionKey = "${RecognitionRegion.mode}:${RecognitionRegion.rect}"
            if (regionKey != lastRegionKey) {
                if (lastRegionKey.isNotEmpty() && learnedStemTopY != null) {
                    RunLog.i("识别区域变更，顶部锚点作废重学")
                    learnedStemTopY = null
                }
                lastRegionKey = regionKey
            }
            val freeform = captureCoordinator?.freeformSuspected == true
            if (freeform != lastFreeform) {
                lastFreeform = freeform
                if (learnedStemTopY != null) {
                    RunLog.i("窗口模式变更，顶部锚点作废重学")
                    learnedStemTopY = null
                }
            }

            // ---- 前台校验：只在小程序页面答题，避免误点自己 App 界面 ----
            val fg = withContext(Dispatchers.Main) { service.foregroundPackage() }
            if (fg != null && !isTargetPackage(fg)) {
                if (lastForeground != fg) {
                    // 只在切换应用时记一次，避免刷屏
                    RunLog.w("前台应用为 $fg（非目标应用），等待切换到目标应用后自动开始")
                    listener?.onWaitingForTarget(fg)
                    lastForeground = fg
                }
                delay(FlowPolicy.LOOP_TICK_MS)
                continue
            }
            if (lastForeground != null) {
                RunLog.i("已进入目标应用 $fg，开始答题")
                lastForeground = null
                listener?.onTargetEntered()
            }

            // ---- CAPTURE：采集当前屏幕（节点优先，失败回退 OCR）----
            setState(FlowState.CAPTURING)
            val captured = try {
                captureCoordinator?.capture(learnedStemTopY)
                    ?: NodeScreenParser.parse(withContext(Dispatchers.Main) { service.collectTextLines() })
                    ?: captureFallback()
            } catch (t: Throwable) {
                // 采集异常不能中断整个循环（否则等于"自动退出"）
                RunLog.e("采集异常", t)
                null
            }

            if (captured == null) {
                RunLog.w("第 $loopCount 轮：未解析出题目结构（节点路径无文本），等待页面就绪")
                delay(FlowPolicy.LOOP_TICK_MS)
                if (failCounter.current() >= FlowPolicy.CONSECUTIVE_FAIL_LIMIT) {
                    autoPause("连续多轮未识别到题目，可能页面未就绪或小程序未暴露节点文本")
                    failCounter.reset()
                }
                continue
            }
            var snapshot: ScreenSnapshot = captured
            // ocr_v1.0 项1 安全阀②：题干顶部出现在锚点线上方（页面上滑/锚点误学）
            // → 屏蔽线切到了真题干，锚点作废重学（本帧解析器已放行全框，不丢题）
            val anchor = learnedStemTopY
            val sty = snapshot.stemTopY
            if (anchor != null && sty != null && sty < anchor - 60) {
                RunLog.i("顶部锚点重置：题干顶部 y=$sty 高于锚点线 $anchor，作废重学")
                learnedStemTopY = null
            }

            RunLog.i("第 $loopCount 轮：题干=${snapshot.stem.take(28)} | 选项=${snapshot.options.size} | 类型=${snapshot.type}")
            // 诊断升级 P3：报告第 11 节数据源——记录本轮实际采集来源与解析结果
            DiagnosticsSnapshot.update(
                snapshot,
                captureCoordinator?.lastSource ?: if (captureCoordinator == null) "仅节点" else ""
            )
            // 答案预览实时化：本轮快照到手 → 先清掉上一题答案（旧答案比无答案更具误导性），
            // 决策产出后立即填充（见下方 when 之前的 onProgress）
            listener?.onProgress(stats, snapshot.stem, AnswerPreview.PENDING)

            // ---- MIUI 小窗/分屏：点击会错位（实测点 B 选了 A），必须暂停一切点击 ----
            if (captureCoordinator?.freeformSuspected == true) {
                RunLog.w("疑似 MIUI 小窗/分屏模式：暂停点击")
                autoPause(
                    "检测到小程序疑似处于小窗/分屏模式：此模式下点击会错位，可能选错选项，已暂停。" +
                        "请把小程序切换为全屏（点小窗的展开图标），再点「继续」"
                )
                continue
            }

            // ---- 合规：提交页立即停止，绝不点击提交 ----
            if (snapshot.isSubmitScreen) {
                RunLog.w("检测到提交确认页，停止自动流程（合规硬约束）")
                listener?.onFinished("检测到提交试卷页，已停止（练习模式不自动交卷）", stats)
                isRunning = false
                return
            }

            // 同一题未翻页（上一轮点击后页面未更新）→ 等待，避免重复点击
            if (snapshot.stem == lastStem && lastSnapshot != null) {
                delay(FlowPolicy.LOOP_TICK_MS)
                continue
            }

            stats.total++

            // ---- MATCH：匹配决策 ----
            setState(FlowState.MATCHING)
            var decision = decider.decide(snapshot)

            // 渲染时序自愈（真机 q7 数字6漏找 2026-11-29 10:25；q93 冲突类 2026-12-02 扩展）：
            // 小程序翻页题干先渲染、选项区异步淡入（实测滞后 ~5s）。「屏幕未找到答案文字」
            // 「题干命中歧义」「答案文字命中多个屏幕选项（冲突）」大概率是读到了残缺帧——
            // 直接 PAUSE 属误报，窗口内重采同题新帧重判，补齐渲染后自然命中；仍异常才暂停。
            // 白名单见 FlowPolicy.isTransientRenderPause（其余 Pause 一律不重采）。
            var missRetry = 0
            while (decision is FlowDecision.Pause &&
                FlowPolicy.isTransientRenderPause(decision.reason) &&
                missRetry < FlowPolicy.ANSWER_MISS_RETRY_TIMES
            ) {
                missRetry++
                if (missRetry == 1) {
                    val kind = FlowPolicy.transientPauseKind(decision.reason)
                    if (kind == "冲突类") DefenseCounters.missRetryConflict.incrementAndGet()
                    else DefenseCounters.missRetryChar.incrementAndGet()
                    RunLog.i("渲染时序自愈启动（$kind）：${decision.reason.take(30)}")
                }
                delay(FlowPolicy.ANSWER_MISS_RETRY_INTERVAL_MS)
                if (!isRunning || isPaused) break
                val fresh = runCatching { captureCoordinator?.capture(learnedStemTopY) }.getOrNull() ?: break
                if (fresh.stem != snapshot.stem) break   // 题目变了就不再按旧题重试
                decision = decider.decide(fresh)
                val stillTransient = decision is FlowDecision.Pause &&
                    FlowPolicy.isTransientRenderPause(decision.reason)
                if (!stillTransient) {
                    DefenseCounters.missResolved.incrementAndGet()
                    RunLog.i("渲染时序自愈：第 $missRetry 次重采（选项=${fresh.options.size}）后判定已变化，按新帧处理")
                    snapshot = fresh
                }
            }
            if (decision !is FlowDecision.NoQuestion) noQuestionStall.reset()

            // ocr_v1.0 优化项3：Skip 半帧瞬时自愈——小程序翻页淡入动画下，
            // 首帧可能只渲染出半截题干/选项，下游直接判「题库未收录」→ 误 Skip 暂停。
            // 疑似半帧（FlowPolicy.isHalfRenderedFrame）时延迟 450ms 重采一次：
            // 判定变化（命中题库）→ 按新帧无缝继续；仍 Skip 但题干变长 → 用更完整的新帧
            // 落未收录记录；两帧完全一致 → 正式执行原 Skip 流程（保守语义零放宽）。
            if (decision is FlowDecision.Skip &&
                FlowPolicy.isHalfRenderedFrame(snapshot.stem, snapshot.options.size)
            ) {
                DefenseCounters.skipRetry.incrementAndGet()
                RunLog.i(
                    "Skip 半帧自愈：题干 ${snapshot.stem.length} 字/选项 ${snapshot.options.size} 个" +
                        "呈未渲染特征，${FlowPolicy.SKIP_RETRY_DELAY_MS}ms 后重采复核"
                )
                delay(FlowPolicy.SKIP_RETRY_DELAY_MS)
                if (isRunning && !isPaused) {
                    val fresh = runCatching { captureCoordinator?.capture(learnedStemTopY) }.getOrNull()
                    if (fresh != null) {
                        val d2 = decider.decide(fresh)
                        if (d2 !is FlowDecision.Skip) {
                            DefenseCounters.skipResolved.incrementAndGet()
                            RunLog.i(
                                "Skip 半帧自愈解开：重采后判定变为 ${d2::class.simpleName}" +
                                    "（题干 ${fresh.stem.length} 字/选项=${fresh.options.size}），按新帧处理"
                            )
                            snapshot = fresh
                            decision = d2
                        } else if (fresh.stem != snapshot.stem || fresh.options.size != snapshot.options.size) {
                            RunLog.i("Skip 复核仍未收录，题干已更新（${fresh.stem.length} 字），以新帧记录未收录")
                            snapshot = fresh
                            decision = d2
                        }
                    }
                }
            }

            // 决策一出立即填充答案预览（CLICK=答案 / SKIP=未收录 / Pause=待人工 / NoQuestion=识别中）
            listener?.onProgress(stats, snapshot.stem, AnswerPreview.from(decision))

            when (decision) {
                is FlowDecision.Click -> {
                    setState(FlowState.CLICKING)
                    RunLog.decision(
                        snapshot.stem, snapshot.optionTexts, "CLICK",
                        "下标=${decision.indices} 匹配分=${String.format(java.util.Locale.US, "%.2f", decision.score)}"
                    )
                    // 门禁：点选 → 截屏校验蓝点 → 未确认则补点；**只有确认选中才会走到下方的翻页**
                    val outcome = answerAndVerify(service, snapshot, decision.indices)
                    lastStem = snapshot.stem
                    lastSnapshot = snapshot

                    if (outcome.verified) {
                        stats.answered++
                        failCounter.recordSuccess()
                        RunLog.i("答案已确认选中（${outcome.detail}），允许翻页")
                        // ocr_v1.0 项1：首次「有效命中题库且完成点击」的帧才锁锚点
                        // （防首题半帧定锚——半帧的题干顶部可能偏高）
                        if (learnedStemTopY == null && snapshot.stemTopY != null) {
                            learnedStemTopY = snapshot.stemTopY
                            RunLog.i("顶部锚点已学习：stemTopY=${snapshot.stemTopY}（后续帧屏蔽其上方状态栏/标题栏噪声）")
                        }
                    } else {
                        stats.ambiguous++
                        failCounter.recordFail()
                        RunLog.w("答案未确认选中，不翻页：${outcome.detail}")
                        // 答案区域交互异常：声音提示 + 悬浮窗展示题干/答案（点选没生效，用户需要知道该选什么）
                        autoPause(
                            "答案未确认选中，已暂停且未翻页：${outcome.detail}。请手动检查后点「开始」继续",
                            AlertInfo(snapshot.stem, decision.answerTexts, decision.letters)
                        )
                        continue
                    }
                }

                is FlowDecision.Skip -> {
                    // 题库未收录 / 题干无法唯一匹配：不知道答案，**不翻页**，暂停等人工。
                    // （旧逻辑会自动翻页，导致「没作答就进下一题」连续失败）
                    stats.skipped++
                    failCounter.recordFail()
                    listener?.onUnmatched(snapshot.stem)
                    RunLog.decision(snapshot.stem, snapshot.optionTexts, "SKIP", "题库未收录或题干无法唯一匹配")
                    lastStem = snapshot.stem
                    lastSnapshot = snapshot
                    autoPause(
                        "本题题库未收录（或无法唯一匹配），已暂停：请手动作答并点「下一题」，再点「开始」继续",
                        AlertInfo(snapshot.stem, emptyList(), "")
                    )
                    continue
                }

                is FlowDecision.Pause -> {
                    stats.ambiguous++
                    failCounter.recordFail()
                    RunLog.decision(snapshot.stem, snapshot.optionTexts, "PAUSE", decision.reason + " " + decision.detail)
                    // 候选题干逐行展示，便于用户对照屏幕判断
                    listener?.onPause(decision.reason + "\n" + decision.detail.joinToString("\n"))
                    // 仅识别到题干但答案无法确认（未找到/歧义/冲突）：声音 + 题干/答案提示
                    autoPause(
                        decision.reason,
                        AlertInfo(
                            decision.stem.ifBlank { snapshot.stem },
                            decision.answerTexts, decision.letters
                        )
                    )
                    continue
                }

                is FlowDecision.StopAtSubmit -> {
                    RunLog.w("合规停止：检测到提交")
                    listener?.onFinished("合规停止：检测到提交", stats)
                    isRunning = false
                    return
                }

                is FlowDecision.NoQuestion -> {
                    // 停滞保护（真机 q28 死循环根因修复）：题干正常但选项为 0——
                    // 超短/低对比选项漏检或页面未加载完时旧逻辑静默 continue，
                    // 「识别中↔匹配中」无限空转 100+ 轮。同题连续计数达上限 → 明确告警并暂停。
                    val streak = noQuestionStall.record(
                        com.local.quizassist.core.TextNormalizer.normalize(snapshot.stem)
                    )
                    if (streak == 1) {
                        RunLog.w("题干正常但选项为 0（超短/低对比选项可能漏检，或页面未加载完）：${snapshot.stem.take(30)}")
                    }
                    if (noQuestionStall.reached()) {
                        noQuestionStall.reset()
                        failCounter.recordFail()
                        autoPause(
                            "当前题目连续 ${FlowPolicy.NO_QUESTION_STALL_LIMIT} 轮没有选项：「${snapshot.stem.take(24)}」。" +
                                "选项可能存在但未被识别（超短选项/低对比度），或页面未加载完成。" +
                                "请手动作答该题并点「下一题」翻页后，点「开始」继续",
                            AlertInfo(snapshot.stem, emptyList(), "")
                        )
                    }
                    // P2：NoQuestion 也要刷新面板统计（旧逻辑 continue 跳过 onProgress → 面板数字冻结）
                    listener?.onProgress(stats, snapshot.stem, AnswerPreview.PENDING)
                    delay(FlowPolicy.LOOP_TICK_MS)
                    continue
                }
            }

            listener?.onProgress(stats, snapshot.stem, AnswerPreview.from(decision))

            // ---- TURN：只有答案已确认选中才会到这里 ----
            setState(FlowState.TURNING)
            // 翻页派发 → 屏幕随时换新题，答案预览立即回到「识别中」（绝不带旧值进新页）
            listener?.onProgress(stats, snapshot.stem, AnswerPreview.PENDING)
            val outcome = turnPage(service, snapshot, lastStem)
            lastStem = ""
            when (outcome) {
                FlowPolicy.TurnOutcome.TURNED -> RunLog.i("翻页成功")
                else -> {
                    // 不再反复点击（每次点击都可能真实生效 → 跳题），直接暂停并给出准确原因
                    RunLog.w("翻页未确认：$outcome")
                    failCounter.recordFail()
                    autoPause(FlowPolicy.turnPauseReason(outcome))
                }
            }

            if (failCounter.shouldPause()) {
                autoPause("连续 ${failCounter.current()} 题失败，疑似页面改版或题库错位，已暂停")
                failCounter.reset()
            }

            delay(FlowPolicy.AFTER_CLICK_DELAY_MS)
        }
    }

    /** 选中校验结果 */
    private data class VerifyOutcome(val verified: Boolean, val detail: String)

    /** 错位证据下标 → 「idx=0「RB」」诊断文案（重复框幻影常带异常文字，直接展示便于排查） */
    private fun List<Int>.describeOptions(options: List<com.local.quizassist.engine.model.ScreenOption>): String =
        joinToString("、") { "idx=$it「${options.getOrNull(it)?.text?.take(14) ?: ""}」" }

    /**
     * 点选答案并校验是否真正选中（门禁核心）。
     *
     * 流程：
     * 1. 读取点前状态（**所有屏幕选项**）：目标已是选中态的**不再点击**（多选题重复点击会取消选择）；
     * 2. 逐个点击未选中的目标（随机停顿模拟人工）；
     * 3. 等待渲染后截屏，检测每个选项左侧的蓝色实心圆点；
     * 4. 通过标准：**目标全部选中 且 非目标全部未选中**——
     *    真机实测 MIUI 小窗下点击会错位（点 B 选了 A），只查目标会漏掉「选错选项」这种危险情况；
     * 5. 仍有目标未选中 → 补点再校验，最多 [FlowPolicy.VERIFY_MAX_RETRY] 轮；
     * 6. 出现非目标被点亮、或仍无法确认 → 返回 verified=false，调用方不得翻页。
     *
     * 节点路径（无像素坐标）无法读取选中态：以「点击全部成功派发」为准并在日志中注明。
     */
    private suspend fun answerAndVerify(
        service: QuizAccessibilityService,
        snapshot: ScreenSnapshot,
        indices: List<Int>
    ): VerifyOutcome {
        val targets = indices.mapNotNull { snapshot.options.getOrNull(it) }
        if (targets.size != indices.size) {
            return VerifyOutcome(false, "选项下标越界 下标=$indices 共=${snapshot.options.size}")
        }
        val canVerify = snapshot.options.all { it.center != null }
        val centers = snapshot.options.map { it.center }

        // 1) 点前状态（全部选项）
        val before = if (canVerify) readSelection(service, snapshot.options) else null
        if (before != null) {
            val targetsSelected = indices.all { before[it] == SelectionDetector.State.SELECTED }
            val wrongOnes = FlowPolicy.wrongSelectionEvidence(before, indices, centers)
            if (targetsSelected && wrongOnes.isEmpty()) {
                return VerifyOutcome(true, "点前已是选中态：${targets.map { it.text }}")
            }
            if (wrongOnes.isNotEmpty() &&
                FlowPolicy.preClickWrongSelectionPauses(snapshot.type, targetsSelected)
            ) {
                return VerifyOutcome(
                    false,
                    "点前已有非目标选项被选中(${wrongOnes.describeOptions(snapshot.options)})，" +
                        "疑似触摸错位，请人工修正后点「继续」"
                )
            }
            if (wrongOnes.isNotEmpty()) {
                // 单选题：旧选中会被目标点击替换，直接继续点选（点后校验兜底错位）
                RunLog.i("单选题点前已有非目标选中(${wrongOnes.describeOptions(snapshot.options)})，点目标自动替换选中")
            }
        }

        // 2) 首次点选：只点尚未选中的目标
        val targetStates = before?.let { indices.map { i -> before[i] } }
        val dispatched = clickTargets(service, targets, targetStates)
        if (!canVerify) {
            return if (dispatched) VerifyOutcome(true, "节点路径无法读取选中态，仅确认点击已派发")
            else VerifyOutcome(false, "节点路径点击派发失败")
        }

        // 3) 校验 + 补点
        repeat(FlowPolicy.VERIFY_MAX_RETRY) { attempt ->
            delay(if (attempt == 0) FlowPolicy.VERIFY_FIRST_DELAY_MS else FlowPolicy.VERIFY_RETRY_DELAY_MS)
            if (!isRunning || isPaused) return VerifyOutcome(false, "校验期间被暂停/停止")

            val current = readSelection(service, snapshot.options)
            RunLog.i(
                "选中校验第 ${attempt + 1} 次：" +
                    current.withIndex().joinToString(" ") { (i, s) -> "${snapshot.options.getOrNull(i)?.text ?: i}=$s" }
            )
            val targetsSelected = indices.all { current[it] == SelectionDetector.State.SELECTED }
            val wrongOnes = FlowPolicy.wrongSelectionEvidence(current, indices, centers)
            if (targetsSelected && wrongOnes.isEmpty()) {
                return VerifyOutcome(true, "第 ${attempt + 1} 次校验全部选中")
            }
            // 非目标被点亮 → 触摸错位（MIUI 小窗特征），不能继续盲点
            if (wrongOnes.isNotEmpty()) {
                return VerifyOutcome(
                    false,
                    "点击错位：非目标选项被选中(${wrongOnes.describeOptions(snapshot.options)})，" +
                        "疑似 MIUI 小窗/分屏，请切全屏后人工处理"
                )
            }
            // 未全部选中：对未选中的目标补点一次，进入下一轮校验
            clickTargets(service, targets, indices.map { current[it] })
        }
        val finalStates = readSelection(service, snapshot.options)
        val finalTargetsOk = indices.all { finalStates[it] == SelectionDetector.State.SELECTED }
        val finalWrong = FlowPolicy.wrongSelectionEvidence(finalStates, indices, centers).isNotEmpty()
        return if (finalTargetsOk && !finalWrong) VerifyOutcome(true, "最终校验全部选中")
        else VerifyOutcome(
            false,
            "重试 ${FlowPolicy.VERIFY_MAX_RETRY} 轮仍未确认：" +
                snapshot.options.mapIndexed { i, o -> "${o.text}=${finalStates[i]}" }.joinToString(" ")
        )
    }

    /** 点击状态不是 SELECTED 的目标；返回是否全部派发成功。states 为 null 时全部点击。 */
    private suspend fun clickTargets(
        service: QuizAccessibilityService,
        targets: List<ScreenOption>,
        states: List<SelectionDetector.State>?
    ): Boolean {
        var allOk = true
        for ((i, option) in targets.withIndex()) {
            if (!isRunning || isPaused) return false
            if (states != null && states[i] == SelectionDetector.State.SELECTED) {
                RunLog.i("已是选中态，跳过点击: ${option.text}")
                continue
            }
            delay((FlowPolicy.CLICK_JITTER_MIN_MS..FlowPolicy.CLICK_JITTER_MAX_MS).random())
            val ok = try {
                withContext(Dispatchers.Main) { service.clickOption(option) }
            } catch (t: Throwable) {
                RunLog.e("点击异常: ${option.text}", t)
                false
            }
            val coord = option.center?.let { " @(${it.x},${it.y})" } ?: " (节点路径)"
            RunLog.i(if (ok) "选项点击已派发: ${option.text}$coord" else "选项点击派发失败: ${option.text}$coord (有坐标=${option.center != null})")
            if (!ok) allOk = false
        }
        return allOk
    }

    /** 读取各目标的选中状态；读取失败返回全 UNKNOWN（按未确认处理） */
    private suspend fun readSelection(
        service: QuizAccessibilityService,
        targets: List<ScreenOption>
    ): List<SelectionDetector.State> = try {
        service.readSelection(targets)
    } catch (t: Throwable) {
        RunLog.e("读取选中状态异常", t)
        targets.map { SelectionDetector.State.UNKNOWN }
    }

    /**
     * 翻页：点「下一题」→ 轮询等待题目变化 → 超时未变化则交给调用方暂停（**不补点**）。
     *
     * 双通道（微信小程序的 WebView 不暴露节点，按钮只能靠 OCR 坐标）：
     * 1. OCR 坐标点击（快照里带了 nextButtonCenter）
     * 2. 节点文本点击（可点击应用走这条，更可靠）
     *
     * 关键：点击后页面有延迟，必须轮询等待。且绝不因「还没变」而补点——
     * 真机实测补点会造成连跳两题。
     */
    private suspend fun turnPage(
        service: QuizAccessibilityService,
        snapshot: ScreenSnapshot,
        oldStem: String
    ): FlowPolicy.TurnOutcome {
        val nextKeys = listOf("下一题", "下一道", "next", "下题")
        var anyDispatched = false

        // 答案刚点完，页面可能还在向服务端提交；立即点「下一题」偶尔会被页面吞掉
        // （真机实测：点击派发成功但 12 秒内页面无变化，稍后才翻页）。
        delay(FlowPolicy.BEFORE_NEXT_DELAY_MS)
        if (!isRunning || isPaused) return FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED

        // 快照里没识别到按钮：在总时限内轮询重采（隐式等待范式）。
        // 要求相邻两帧坐标一致才派发点击——两帧一致说明页面渲染已稳定，
        // 防止把转场中间帧的偏移坐标当按钮点错位置。
        var ocrCenter = snapshot.nextButtonCenter
        if (ocrCenter == null) {
            val deadline = System.currentTimeMillis() + FlowPolicy.NAV_WAIT_TIMEOUT_MS
            var last: com.local.quizassist.engine.model.Point? = null
            while (System.currentTimeMillis() < deadline) {
                delay(FlowPolicy.NAV_POLL_INTERVAL_MS)
                if (!isRunning || isPaused) return FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED
                val fresh = recapture(service) ?: continue
                if (FlowPolicy.pageTurned(snapshot.stem, fresh.stem)) {
                    RunLog.i("等待期间页面已翻页（重采检测到新题「${fresh.stem.take(20)}」）")
                    return FlowPolicy.TurnOutcome.TURNED
                }
                val c = fresh.nextButtonCenter
                when {
                    c == null -> last = null
                    last != null && c == last -> {
                        ocrCenter = c
                        RunLog.i("重采得到稳定「下一题」坐标 (${c.x},${c.y})")
                        break
                    }
                    else -> last = c
                }
            }
            if (ocrCenter == null) {
                // N76 22:13 实锤的时序死锁：单帧全屏 OCR 实测 ≈1.1s，1500ms 窗口内最多
                // 采到 1 帧——「相邻两帧一致」永远不可达，即便重采帧坐标完全正确
                // （现场帧离线复现 parse 输出 (845,1240)）也被判 BUTTON_NOT_FOUND 连续暂停。
                // 兜底：窗口到期时只要末帧有坐标就直接采纳。安全性：循环内已做
                // pageTurned 校验（题干一致才走到这里，排除转场中间帧），且点歪仍有
                // 轮询观察+重试兜底，不会错点。
                if (last != null) {
                    ocrCenter = last
                    RunLog.i(
                        "翻页兜底：窗口内仅一帧拿到坐标（OCR 单帧≈1.1s < 两帧稳定窗口），" +
                            "题干未变直接采纳 (${last.x},${last.y})"
                    )
                } else {
                    RunLog.w("${FlowPolicy.NAV_WAIT_TIMEOUT_MS}ms 内未获得稳定「下一题」坐标（ROI 兜底也已尝试）")
                }
            }
        }

        repeat(FlowPolicy.TURN_MAX_RETRY) { attempt ->
            if (!isRunning || isPaused) return FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED
            if (attempt > 0) delay(FlowPolicy.TURN_RETRY_DELAY_MS)

            // 1) OCR 坐标点击
            val clickedByOcr = ocrCenter?.let { center ->
                try {
                    RunLog.i("点击「下一题」OCR 坐标 (${center.x},${center.y})")
                    withContext(Dispatchers.Main) { service.clickAt(center.x, center.y) }
                } catch (t: Throwable) {
                    RunLog.e("OCR 坐标翻页异常", t)
                    false
                }
            } ?: run {
                RunLog.w("快照与重采均未获得「下一题」坐标")
                false
            }

            // 2) 节点文本点击（OCR 坐标不可用或失败时）
            val clickedByNode = if (!clickedByOcr) {
                try {
                    withContext(Dispatchers.Main) { service.clickButtonByText(nextKeys) }
                } catch (t: Throwable) {
                    RunLog.e("翻页点击异常", t)
                    false
                }
            } else false

            if (!clickedByOcr && !clickedByNode) {
                RunLog.w("翻页：快照里没有「下一题」坐标，也没有可点击按钮节点 → 不点击")
                return@repeat
            }
            anyDispatched = true
            RunLog.i("翻页点击已派发(ocr=$clickedByOcr, node=$clickedByNode)，等待题目变化（最多观察 ${FlowPolicy.TURN_POLL_TIMES} 次，不补点）…")

            // 3) 轮询等待题目变化
            repeat(FlowPolicy.TURN_POLL_TIMES) { poll ->
                delay(FlowPolicy.TURN_POLL_INTERVAL_MS)
                if (!isRunning || isPaused) return FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED
                val newSnapshot = recapture(service)
                if (newSnapshot != null && FlowPolicy.pageTurned(oldStem, newSnapshot.stem)) {
                    RunLog.i("翻页确认：第 ${poll + 1} 次轮询检测到新题「${newSnapshot.stem.take(20)}」")
                    return FlowPolicy.TurnOutcome.TURNED
                }
            }
            RunLog.w("翻页第 ${attempt + 1} 次：轮询 ${FlowPolicy.TURN_POLL_TIMES} 次题目未变化")
        }
        return if (anyDispatched) FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED
        else FlowPolicy.TurnOutcome.BUTTON_NOT_FOUND
    }

    /** 重新采集当前题目（节点优先，OCR 兜底）；选中校验/翻页复核用，不做顶部屏蔽 */
    private suspend fun recapture(service: QuizAccessibilityService): ScreenSnapshot? = try {
        captureCoordinator?.capture(null)
            ?: NodeScreenParser.parse(withContext(Dispatchers.Main) { service.collectTextLines() })
    } catch (ce: kotlinx.coroutines.CancellationException) {
        // 真取消由上游判定（capture 内超时已转 null），此处透传不误记 E
        // （新设备 13:50 实锤：停止操作被误报「重新采集异常」E 级）
        throw ce
    } catch (t: Throwable) {
        RunLog.e("重新采集异常", t)
        null
    }

    private suspend fun autoPause(reason: String) = autoPause(reason, null)

    /** 悬浮窗提示区数据（异常场景：题干+答案+屏幕字母） */
    private data class AlertInfo(
        val stem: String, val answers: List<String>, val letters: String
    )

    private suspend fun autoPause(reason: String, alert: AlertInfo?) {
        isPaused = true
        setState(FlowState.PAUSED)
        if (alert != null) listener?.onAlert(alert.stem, alert.answers, alert.letters, reason)
        listener?.onPause(reason)
        Log.w(TAG, "自动暂停：$reason")
    }

    private fun setState(state: FlowState) {
        listener?.onState(state)
    }

    /** 是否是允许答题的目标应用 */
    private fun isTargetPackage(pkg: String): Boolean =
        targetPackages.isEmpty() || targetPackages.any { pkg == it || pkg.startsWith("$it.") }
}
