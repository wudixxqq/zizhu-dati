package com.local.quizassist.engine.model

/**
 * M2 流程层数据模型。
 * 全部为纯 Kotlin 数据类，零 Android 依赖，便于 JVM 单测。
 */

/** 屏幕坐标（像素），M3 OCR 路径点击定位用 */
data class Point(val x: Int, val y: Int)

/** 屏幕上的一个选项：文字已剥离字母前缀；index 为屏幕显示顺序（0..n-1）。 */
data class ScreenOption(
    val index: Int,
    val text: String,
    /** 屏幕上显示的字母标签（A/B/C/D），仅用于日志展示，绝不参与匹配 */
    val label: String? = null,
    /** 命中的无障碍节点原始文本，供点击引擎定位 */
    val nodeText: String = text,
    /** M3 OCR 路径的选项中心坐标；节点路径为 null（走 ACTION_CLICK） */
    val center: Point? = null
)

/** 由无障碍节点树解析出的当前题目快照 */
data class ScreenSnapshot(
    val stem: String,
    val type: com.local.quizassist.core.model.QuestionType,
    val options: List<ScreenOption>,
    val hasNextButton: Boolean,
    val isSubmitScreen: Boolean,
    /**
     * 「下一题」按钮的坐标（M3 OCR 路径用；节点路径为 null）。
     * 微信小程序的 WebView 不暴露节点，按钮只能靠 OCR 坐标点击。
     */
    val nextButtonCenter: Point? = null,
    /**
     * ocr_v1.0 优化项1：题干首行检测框的顶部 y（全屏坐标）。
     * OCR 路径由解析器选定题干行时填充；节点路径无坐标为 null。
     * 主循环据此学习「顶部动态锚点」——后续帧屏蔽锚点之上的状态栏/标题栏噪声框。
     */
    val stemTopY: Int? = null
) {
    /** 剥离字母后的纯选项文字，供 ScreenOptionMatcher 消费 */
    val optionTexts: List<String> get() = options.map { it.text }
}

/**
 * 匹配决策：状态机每一步的输出，纯数据、不含 Android 依赖。
 * M2 只产出决策，具体点击动作由 Android 层的点击引擎执行。
 */
sealed class FlowDecision {
    /**
     * 命中：需要点击这些屏幕选项下标。
     * answerTexts/letters 供悬浮窗异常提示展示（点选失败时用户能直接看到该选什么）。
     */
    data class Click(
        val indices: List<Int>, val stem: String, val score: Double,
        val answerTexts: List<String> = emptyList(), val letters: String = ""
    ) : FlowDecision()
    /** 题库未收录：不知道答案 → 暂停等人工，**不自动翻页**（否则会不作答直接跳题） */
    object Skip : FlowDecision()
    /** 歧义/缺失：暂停等待人工，不猜测。stem/answerTexts/letters 供悬浮窗提示区展示 */
    data class Pause(
        val reason: String, val detail: List<String>,
        val stem: String = "", val answerTexts: List<String> = emptyList(), val letters: String = ""
    ) : FlowDecision()
    /** 检测到提交试卷页：停止，代码层面禁止点击提交 */
    object StopAtSubmit : FlowDecision()
    /** 未解析出题目结构（可能页面未就绪） */
    object NoQuestion : FlowDecision()
}

/** 主循环状态（悬浮窗/日志展示用） */
enum class FlowState {
    IDLE, CAPTURING, PARSING, MATCHING, CLICKING, TURNING, PAUSED, STOPPED,
    /** 等待用户切换到目标应用（微信小程序） */
    WAITING_TARGET
}

/** 练习统计 */
data class QuizStats(
    var total: Int = 0,
    var answered: Int = 0,
    var skipped: Int = 0,
    var ambiguous: Int = 0
) {
    val matchRate: Double get() = if (total == 0) 0.0 else answered.toDouble() / total

    fun reset() {
        total = 0; answered = 0; skipped = 0; ambiguous = 0
    }

    override fun toString(): String =
        "总题 $total｜已答 $answered｜跳过 $skipped｜歧义 $ambiguous｜匹配率 ${(matchRate * 100).toInt()}%"
}
