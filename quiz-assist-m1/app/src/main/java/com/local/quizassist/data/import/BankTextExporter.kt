package com.local.quizassist.data.import

import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType

/**
 * 把题库导出成[ BankTextParser ]的明文格式（答案写在题干后的括号里）。
 * 目的：让题库「可读、可搜、可手改」，补录题目时不必再动 Excel 列。
 */
object BankTextExporter {

    /** 导出为明文文本；numbering=false 时题干不带题号（便于按题库原有编号校对） */
    fun export(questions: List<Question>, numbering: Boolean = true): String {
        val sb = StringBuilder()
        questions.forEachIndexed { i, q ->
            // 题库单元格可能含换行（实测有），必须压成一行，否则明文格式会串题
            val stem = q.stem.replace(Regex("\\s+"), " ").trim()
            val answerMark = when (q.type) {
                QuestionType.JUDGE -> q.answerTexts.firstOrNull() ?: q.answer
                else -> q.answer.uppercase()
            }
            if (numbering) sb.append("${i + 1}.")
            sb.append(stem).append('(').append(answerMark).append(")\n")
            if (q.type == QuestionType.JUDGE) {
                // 判断题也列出选项，保持格式统一、便于人工核对
                sb.append("A.对\nB.错\n")
            } else {
                q.options.forEach { opt ->
                    val letter = opt.letter ?: return@forEach
                    sb.append(letter).append('.')
                        .append(opt.text.replace(Regex("\\s+"), " ").trim())
                        .append('\n')
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }
}
