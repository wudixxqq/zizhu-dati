package com.local.quizassist.core.answer

import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.QuestionType

/**
 * 题库答案解析：把「字母/对错」翻译成「文字答案」。
 * 这是乱序兼容的第一步——之后所有匹配只认文字。
 */
object AnswerResolver {

    private val judgeYes = setOf("对", "正确", "√", "是", "true", "yes", "y")
    private val judgeNo = setOf("错", "错误", "×", "x", "否", "false", "no", "n")

    /** 解析失败返回空列表，由解析层记录 Skip */
    fun resolve(type: QuestionType, options: List<BankOption>, rawAnswer: String): List<String> =
        when (type) {
            QuestionType.JUDGE -> resolveJudge(options, rawAnswer.trim())
            else -> {
                val letters = rawAnswer.uppercase().filter { it in 'A'..'Z' }.toSet().sorted()
                letters.mapNotNull { l -> options.firstOrNull { it.letter == l }?.text }.distinct()
            }
        }

    private fun resolveJudge(options: List<BankOption>, raw: String): List<String> {
        val n = raw.lowercase()
        return when {
            judgeYes.any { n == it } -> listOf("对")
            judgeNo.any { n == it } -> listOf("错")
            else -> {
                // 兼容个别题库用 A/B 表示 对/错
                when (raw.uppercase().firstOrNull()) {
                    'A', 'Y' -> listOf(options.getOrNull(0)?.text ?: "对")
                    'B', 'N' -> listOf(options.getOrNull(1)?.text ?: "错")
                    else -> emptyList()
                }
            }
        }
    }
}
