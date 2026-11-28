package com.local.quizassist.core.model

/** 题目类型 */
enum class QuestionType { SINGLE, MULTIPLE, JUDGE }

/**
 * 题库选项。
 * 单选/多选带字母（题库侧字母，仅用于把答案字母翻译成文字）；
 * 判断题 letter 为 null，文字即「对/错」。
 */
data class BankOption(
    val letter: Char?,
    val text: String
)

/**
 * 题库中的一道题。
 * answerTexts 是匹配引擎的核心：答案字母已翻译成本题选项文字，
 * 与屏幕 ABCD 顺序无关（乱序兼容的关键）。
 */
data class Question(
    val type: QuestionType,
    val stem: String,
    val options: List<BankOption>,
    val answer: String,
    val answerTexts: List<String>
)

/** 题干匹配结果 */
data class MatchResult(
    val question: Question,
    val score: Double,
    val byExact: Boolean,
    /**
     * 命中多道难以区分的题目（如题库中仅"20台/50台"两字之差的两道题）。
     * 为 true 时上层必须暂停等待人工，不得点击。
     */
    val ambiguous: Boolean = false,
    /** 是否通过「截断容错」命中（OCR 只取到题干首行） */
    val truncated: Boolean = false
)
