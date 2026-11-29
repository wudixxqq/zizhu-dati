package com.local.quizassist.engine

import com.local.quizassist.engine.model.FlowDecision

/**
 * 悬浮窗「当前题答案预览」文案（纯 Kotlin，可 JVM 单测）。
 *
 * 实时语义（2026-11-29）：
 * · 决策一出 → 立即填充（CLICK 显示答案；SKIP 显示未收录；Pause 显示待人工）；
 * · 翻页派发 / 新题刚识别到但尚未决策 → 显示「识别中…」占位。
 *
 * 铁律：**绝不保留上一题的答案**——屏幕已换新题时旧答案比没有答案更具误导性
 * （用户可能照旧答案点选）。占位与填充必须与「本轮快照」严格配对。
 */
object AnswerPreview {

    /** 尚无决策（识别/翻页过渡期）——清掉旧值 */
    const val PENDING = "识别中…"

    /** 题库未收录 / 题干无法唯一匹配 */
    const val UNMATCHED = "题库未收录"

    /** 已识别但答案无法确认（歧义/冲突）——具体候选见橙色提示区 */
    const val MANUAL = "待人工确认"

    /** 判断题答案词（单条命中时优先显示文字而非 A/B 字母） */
    private val judgeWords = setOf("对", "正确", "是", "√", "错", "错误", "否", "×")

    fun from(decision: FlowDecision): String = when (decision) {
        is FlowDecision.Click -> clickText(decision.answerTexts, decision.letters)
        is FlowDecision.Skip -> UNMATCHED
        is FlowDecision.Pause -> MANUAL
        else -> PENDING
    }

    /**
     * CLICK 决策的答案展示：
     * 判断题显示「对/错」文字（比字母直观）；单选/多选显示字母「A/B/C/D」；
     * 字母缺失时回退答案文字。
     */
    fun clickText(answerTexts: List<String>, letters: String): String {
        val single = answerTexts.singleOrNull()?.trim()
        if (single != null && single in judgeWords) return single
        if (letters.isNotEmpty()) return letters.map { it.toString() }.joinToString("/")
        if (answerTexts.isNotEmpty()) return answerTexts.joinToString("/")
        return PENDING
    }
}
