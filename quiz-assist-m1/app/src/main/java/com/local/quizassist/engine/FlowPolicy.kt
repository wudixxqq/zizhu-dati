package com.local.quizassist.engine

/**
 * 流程策略（纯 Kotlin，可 JVM 单测）：把状态机里的「判定与计数」逻辑抽离，
 * 便于脱离 Android 环境验证翻页判定、失败兜底等规则。
 */
object FlowPolicy {

    /**
     * 翻页最多点击次数。
     *
     * 真机实测：点击后页面偶尔会延迟数秒才变化（疑似小程序先向服务端提交本题答案），
     * 若在此期间补点，两次点击都会生效 → **连跳两题**（实测出现过 9→11）。
     * 因此只允许点一次，之后只观察不补点；超时未变化就暂停交给人工。
     */
    const val TURN_MAX_RETRY = 1

    /** 每次翻页重试间隔（毫秒）；TURN_MAX_RETRY=1 时不生效 */
    const val TURN_RETRY_DELAY_MS = 800L

    /**
     * 点击「下一题」前的等待：给「提交本题答案」请求留时间。
     * 真机实测立即点击时页面偶发 12 秒以上不响应（点击疑似被页面吞掉）。
     */
    const val BEFORE_NEXT_DELAY_MS = 1000L

    /**
     * 翻页点击后，轮询「题目是否已变化」的次数与间隔。
     * 小程序翻页有渲染/请求延迟，点击后立刻识别仍是旧题。
     * 15 次 × (700ms + 约 600ms 识别) ≈ 20 秒观察窗口。
     */
    const val TURN_POLL_TIMES = 15
    const val TURN_POLL_INTERVAL_MS = 700L

    /**
     * 翻页坐标缺失时的重采总时限与间隔（uiautomator2 隐式等待范式）。
     * 旧逻辑固定重采 2 帧：对渲染时机类缺失不够，对引擎层已兜底的稳定缺失纯属浪费。
     * 改为时限内轮询 + **相邻两帧坐标一致**才派发点击（两帧一致=页面已稳定，防转场中间帧）。
     */
    const val NAV_WAIT_TIMEOUT_MS = 1500L
    const val NAV_POLL_INTERVAL_MS = 400L

    /** 连续未匹配达到该值 → 判定页面改版/题库错位，自动暂停 */
    const val CONSECUTIVE_FAIL_LIMIT = 5

    /** 答题后等待渲染的稳定时间（毫秒） */
    const val AFTER_CLICK_DELAY_MS = 600L

    /** 每步循环的节流间隔（毫秒），避免主循环空转 */
    const val LOOP_TICK_MS = 220L

    /** 点击选项前的随机停顿范围（模拟人工节奏） */
    const val CLICK_JITTER_MIN_MS = 250L
    const val CLICK_JITTER_MAX_MS = 550L

    /** 点击后到首次选中校验的等待（给页面渲染时间） */
    const val VERIFY_FIRST_DELAY_MS = 450L

    /** 选中校验未通过时，补点后的再次校验间隔 */
    const val VERIFY_RETRY_DELAY_MS = 500L

    /** 选中校验（含补点）的最大轮数 */
    const val VERIFY_MAX_RETRY = 3

    /**
     * 翻页成功判定：新题干与旧题干不同即认为翻页成功。
     * 归一化后比较，吸收题号前缀/标点差异。
     *
     * 注意：不能只比「不相等」——真机实测同一页两帧 OCR 会有几处字差异
     * （「无关人/无美人」「区内/区內」），会把没翻页误判成已翻页；
     * 相似度 ≥0.90 视为同一页（保守方向：宁可暂停，不可连跳两题）。
     *
     * **题号证据优先**（真机 q73→q74 修复）：相邻题共用句式
     * （「以下哪些关于XX的条款，属于《…判定标准》中规定的…」）时相似度 ≈0.96，
     * 纯相似度会把已翻页误判成「未变化」→ 轮询 15 次全否 → 超时暂停。
     * 两帧题干都带开头题号且不同 → 已翻页；相同 → 同一页；无题号才退回相似度。
     */
    private val leadingNumber = Regex("^\\s*(\\d{1,3})\\s*[.、．]")

    fun pageTurned(oldStem: String, newStem: String): Boolean {
        if (newStem.isBlank()) return false
        // 题号证据**必须前置**（真机 q33→q34）：normalize 会剥掉「数字+分隔符」题号，
        // 同模板族相邻两题剥号后正文逐字相同——若先走 a==b 早退，题号检查永远执行不到，
        // 已翻页被 15 次轮询持续误判「未变化」。
        val na = leadingNumber.find(oldStem)?.groupValues?.get(1)?.toIntOrNull()
        val nb = leadingNumber.find(newStem)?.groupValues?.get(1)?.toIntOrNull()
        if (na != null && nb != null) return na != nb

        val a = com.local.quizassist.core.TextNormalizer.normalize(oldStem)
        val b = com.local.quizassist.core.TextNormalizer.normalize(newStem)
        if (b.isBlank() || a == b) return false
        return com.local.quizassist.core.Similarity.lcsRatio(a, b) < SAME_PAGE_SIMILARITY
    }

    /** 高于此相似度视为同一页（OCR 同页抖动） */
    const val SAME_PAGE_SIMILARITY = 0.90

    /**
     * 「屏幕未找到答案文字」重试窗口（真机 q7 数字6漏找，2026-11-29 10:25）：
     * 小程序翻页题干先渲染、选项区异步淡入（实测滞后 ~5s），判定可能读到残缺选项集。
     * 命中该原因时窗口内重采重判（5 次 × 1.2s = 6s），仍缺才暂停——保守语义不变。
     */
    const val ANSWER_MISS_RETRY_TIMES = 5
    const val ANSWER_MISS_RETRY_INTERVAL_MS = 1200L

    /**
     * 得分消歧的最小领先差（题干相似度维度）：命中数并列时，
     * 候选得分差 ≥0.05 才按最高分作答，否则维持「无法唯一确定」暂停。
     */
    const val STEM_SCORE_MARGIN = 0.05

    /**
     * 优化项3（题干匹配 v3.0）：零命中选项反查救援的题干相似度下限。
     * 题干三通道全灭（严重错字/首部噪声）时，若全库**有且仅有一道题**的答案文字
     * 完整无歧义命中屏幕选项，且其题干与屏幕题干仍有基础字符交集（≥0.45）才采纳；
     * 否则维持 Skip——屏幕选项清晰但题干毫不相关的纯巧合绝不点。
     */
    const val ZERO_HIT_STEM_SIM = 0.45

    /**
     * 选项区放大二次识别（ROI）触发判定（docs/stall-loop-investigation.md P0 + 多次扩展）：
     * ① 选项=0（q28 全漏）；② 存在 ≤2 字短选项（q7 数字6半漏）；
     * ③ 只有 1 个选项（真机 q41 12:39：B/C 两行并框成「二一、二」，选择题单选项必为坏帧）；
     * ④ 选项行**行中内嵌 B~F 标签**（真机 2026-12-02 18:37 q63：B「清除口腔内异物开放气道」与
     *    C「心脏按压」被 det 并成一行「…开放气道C。心脏按压」，两行都是长文本，①②③全不命中，
     *    并框原样保留 → 并框防御只能 PAUSE 报人工）。内嵌标签即并框特征，触发 ROI/投影拆行。
     *    误触代价近零：ROI/投影采纳条件都是「选项只增不减」，合法长文本不受影响；
     * ⑤ 标签序列不连续（真机 2026-12-02 18:49 q93：「A.风险评价」整行漏检，主档标签=[B,C,D,E]，
     *    答案「风险评价」被模糊兜底硬塞给「风险分级」行 → 冲突 PAUSE「命中多个屏幕选项」）。
     *    小程序选项标签永远从 A 连续编号——缺 A 或中间断号 = 漏行铁证。
     */
    fun needsRoiRecovery(optionTexts: List<String>, labels: List<String?> = emptyList()): Boolean =
        optionTexts.isEmpty() || optionTexts.size == 1 ||
            optionTexts.any { it.isNotBlank() && it.length <= 2 } ||
            optionTexts.any { mergedBoxLabel.containsMatchIn(it) } ||
            hasLabelGap(labels)

    /** 并框特征：汉字后紧跟「B~F 字母 + 选项分隔符」（正常选项行标签永远在行首） */
    private val mergedBoxLabel = Regex("[\\u4e00-\\u9fa5][B-F][.、．。:：]")

    /**
     * 标签缺号判定：非空单字母标签（A~F）排序后必须恰为从 A 起的连续序列。
     * [B,C,D,E]→缺 A→true；[A,C,D]→断号→true；[A,B,C,D]→false；全无标签→false。
     */
    fun hasLabelGap(labels: List<String?>): Boolean {
        val ls = labels.filterNotNull().map { it.trim().uppercase() }
            .filter { it.length == 1 && it[0] in 'A'..'F' }
            .map { it[0] }.distinct().sorted()
        if (ls.isEmpty()) return false
        return ls != ('A'..'F').take(ls.size).toList()
    }

    /**
     * 渲染时序自愈重采的 Pause 原因白名单（QuizFlowController 主循环使用）：
     * ①「屏幕未找到答案文字…」——选项区异步淡入未完成，答案行缺失（真机 q7 既有场景）；
     * ②「题干命中 N 道相似题目…」——半渲染帧题干带噪（既有场景）；
     * ③「答案文字命中多个屏幕选项（歧义）」——**冲突类（真机 2026-12-02 q93 新增）**：
     *    漏渲染行使某答案无处安放，模糊兜底把它硬塞给相邻行、与真答案撞车；
     *    整行淡入完成后重采即可解开（A/B 探针实证：完整渲染帧现役参数即可读全 5 选项）。
     * 其余 Pause（并框/窃取/未收录等）是帧内容问题而非时序问题，**不在重采范围**，
     * 维持原暂停行为——白名单外的判定路径零改动。
     */
    fun isTransientRenderPause(reason: String): Boolean =
        reason.startsWith("屏幕未找到答案文字") ||
            reason.startsWith("题干命中") ||
            reason.startsWith("答案文字命中多个屏幕选项")

    /** 重采触发类别（日志追溯用）：冲突类单列，便于统计新增路径的实际触发情况 */
    fun transientPauseKind(reason: String): String =
        if (reason.startsWith("答案文字命中多个屏幕选项")) "冲突类" else "缺字类"

    /**
     * ocr_v1.0 优化项3：Skip 半帧自愈——延迟重采间隔（单次，非窗口循环）。
     * 小程序翻页淡入实测在数百毫秒内完成首行+选项骨架，450ms 足够跨过半帧窗口；
     * 真未收录的题只多等这一次，保守语义不变。
     */
    const val SKIP_RETRY_DELAY_MS = 450L

    /** 题干「已渲染完」的尾部结束符（含全半角括号/问号/冒号/句号/感叹/省略号） */
    private val stemTerminalChars = "）)？?。．:：!！…"

    /**
     * 疑似半渲染帧判定（Skip 决策专用，任一特征命中即疑似）：
     * ① 选项 <2——选项区尚未淡入完成；
     * ② 题干字数偏短（<14）——首行都未必读全；
     * ③ 题干末尾无常见结束符——尾部还在渲染（翻页动画从下往上逐段出现）。
     * 仅用于决定「要不要多等 450ms 重采一次」，不改变任何匹配/决策判定。
     */
    fun isHalfRenderedFrame(stem: String, optionCount: Int): Boolean {
        if (optionCount < 2) return true
        val s = stem.trim()
        if (s.length < 14) return true
        return s.last() !in stemTerminalChars
    }

    /** 翻页结果（纯数据，便于单测与给出准确的暂停原因） */
    enum class TurnOutcome {
        /** 已检测到题目变化 */
        TURNED,
        /** 没找到可点击的「下一题」——**没有发出任何点击** */
        BUTTON_NOT_FOUND,
        /** 点击已派发，但观察窗口内题目未变化 */
        CLICKED_BUT_NOT_CHANGED
    }

    /**
     * 翻页失败时的暂停原因。
     * 必须区分「没点」和「点了没变」：旧提示对两种情况都说"已点下一题"，
     * 而实际是 OCR 把按钮识别成了繁体「下一題」导致根本没点击，排查时极具误导性。
     */
    fun turnPauseReason(outcome: TurnOutcome): String = when (outcome) {
        TurnOutcome.BUTTON_NOT_FOUND ->
            "未识别到「下一题」按钮，没有点击（OCR 可能把按钮识别成繁体「下一題」等变体）。请手动点「下一题」后点「继续」"
        TurnOutcome.CLICKED_BUT_NOT_CHANGED ->
            "已点「下一题」但 ${TURN_POLL_TIMES} 次观察内题目未变化，为避免重复点击跳题已暂停，请手动检查页面"
        TurnOutcome.TURNED -> ""
    }

    /** 连续失败计数器：成功答一题后清零，失败则 +1 */
    class FailCounter(private val limit: Int = CONSECUTIVE_FAIL_LIMIT) {
        private var count = 0

        fun recordSuccess() { count = 0 }
        fun recordFail() { count++ }

        /** 是否应触发自动暂停 */
        fun shouldPause(): Boolean = count >= limit

        fun current(): Int = count

        fun reset() { count = 0 }
    }

    /** 「题干正常但无选项」连续轮数上限：超过 → 自动暂停（旧逻辑静默空转的根因） */
    const val NO_QUESTION_STALL_LIMIT = 8

    /**
     * 同行重复框判定容差（px）：同一物理选项行的标签框与正文框中心 y 差实测 ≤45，
     * 真实相邻行间距 ≈100，q90 导航幻影距离 ≥250 → 55 既覆盖重复框又不掩盖真错位。
     */
    const val SAME_ROW_DY_PX = 55

    /**
     * 非目标「点击错位证据」过滤（真机 q31 2026-11-28 12:32）：
     * OCR/ROI 把同一物理选项行读成两个框——标签框（◯B 粘连误读「RB」）与正文框（「二」）——
     * 被登记为两个选项；点击正文框正确点亮该行后，标签框的扫描带读到**同一个蓝色选中圆点**，
     * 旧实现直接判「非目标选项被选中(idx=0)」→ 误报暂停。
     *
     * 规则：非目标中心与任一目标中心**行距 ≤ [SAME_ROW_DY_PX]** 视为同一物理行的重复框，
     * 不构成错位证据；坐标缺失（节点路径）无法证明同行 → 保守保留证据。
     * 真·MIUI 错位（点 B 亮了 A）发生在不同行（dy≈100），不会被豁免。
     */
    /**
     * 点前校验发现「非目标已被选中」时是否应当暂停（真机 q19/q41/q18 反复误停）：
     * - 单选题：点前存在非目标选中是**安全状态**——点击目标后单选控件会自动替换
     *   旧选中；真正的触摸错位由点后校验兜底（目标未点亮/非目标仍点亮 → 暂停）；
     * - 多选题/判断题：点击目标不会取消其他选中项，维持暂停等人工修正。
     */
    fun preClickWrongSelectionPauses(
        type: com.local.quizassist.core.model.QuestionType,
        targetsSelected: Boolean
    ): Boolean = if (targetsSelected) true else type != com.local.quizassist.core.model.QuestionType.SINGLE

    fun wrongSelectionEvidence(
        states: List<SelectionDetector.State>,
        targets: List<Int>,
        centers: List<com.local.quizassist.engine.model.Point?>
    ): List<Int> {
        val targetRows = targets.mapNotNull { centers.getOrNull(it) }
        return states.withIndex().filter { (i, s) ->
            if (i in targets || s != SelectionDetector.State.SELECTED) return@filter false
            val c = centers.getOrNull(i) ?: return@filter true
            targetRows.none { kotlin.math.abs(it.y - c.y) <= SAME_ROW_DY_PX }
        }.map { it.index }
    }

    /**
     * 「无选项」停滞探测器（真机 2026-11-28 q28：小程序页面只渲染出题干、
     * 选项区空白，旧 `NoQuestion` 分支静默 continue → 「识别中↔匹配中」无限空转 100+ 轮）。
     *
     * 按**归一化题干**计数：同一题连续 NoQuestion 累加；换题（翻页/刷新）从 1 重新计；
     * 任何非 NoQuestion 决策路径调用 [reset] 清零。
     */
    class NoQuestionStall(private val limit: Int = NO_QUESTION_STALL_LIMIT) {
        private var stem = ""
        private var streak = 0

        /** 记录一轮无选项；返回该题连续无选项轮数 */
        fun record(normalizedStem: String): Int {
            streak = if (normalizedStem == stem) streak + 1 else 1
            stem = normalizedStem
            return streak
        }

        fun reached(): Boolean = streak >= limit

        fun reset() {
            streak = 0
            stem = ""
        }
    }
}
