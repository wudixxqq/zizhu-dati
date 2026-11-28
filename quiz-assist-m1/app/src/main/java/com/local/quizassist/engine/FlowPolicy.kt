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
     */
    fun pageTurned(oldStem: String, newStem: String): Boolean {
        val a = com.local.quizassist.core.TextNormalizer.normalize(oldStem)
        val b = com.local.quizassist.core.TextNormalizer.normalize(newStem)
        if (b.isBlank()) return false
        if (a == b) return false
        return com.local.quizassist.core.Similarity.lcsRatio(a, b) < SAME_PAGE_SIMILARITY
    }

    /** 高于此相似度视为同一页（OCR 同页抖动） */
    const val SAME_PAGE_SIMILARITY = 0.90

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
}
