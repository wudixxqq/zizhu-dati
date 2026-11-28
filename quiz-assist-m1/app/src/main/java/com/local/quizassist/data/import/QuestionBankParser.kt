package com.local.quizassist.data.import

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.answer.AnswerResolver
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType

/**
 * 把 MiniXlsxReader 读出的行数据解析成 Question。
 *
 * 题库列布局（实测《2026年11月素质提升培训题库.xlsx》）：
 * 题干 | 选项（多选项以 # 分隔） | 答案 | 难度 | 题型 | 解析
 * 判断题选项固定「对#错」，答案为文字；单/多选答案为字母或字母组合。
 * 列位置按表头文字动态定位，不硬编码列序，容忍题目平台导出格式微调。
 */
object QuestionBankParser {

    data class Skip(val sheet: String, val row: Int, val reason: String)

    data class Parsed(val questions: List<Question>, val skipped: List<Skip>)

    private val optionPrefix = Regex("^\\s*([A-Za-z])\\s*[、.．,，:：)）]\\s*(.*)$")

    fun parse(sheetName: String, rows: List<List<String>>): Parsed {
        val questions = mutableListOf<Question>()
        val skipped = mutableListOf<Skip>()

        val header = rows.firstOrNull()
            ?: return Parsed(questions, skipped)

        val normHeader = header.map { TextNormalizer.normalize(it) }
        fun colOf(vararg names: String): Int =
            normHeader.indices.firstOrNull { i ->
                names.any { normHeader[i].contains(TextNormalizer.normalize(it)) }
            } ?: -1

        val stemCol = colOf("题干")
        val optCol = colOf("选项")
        val ansCol = colOf("答案")
        val typeCol = colOf("题型")

        if (stemCol < 0 || ansCol < 0) {
            skipped += Skip(sheetName, 1, "表头缺少题干/答案列")
            return Parsed(questions, skipped)
        }

        for ((idx, row) in rows.withIndex()) {
            if (idx == 0) continue // 表头
            val rowNo = idx + 1

            fun cell(c: Int): String = if (c in row.indices) row[c].trim() else ""

            val stem = cell(stemCol)
            if (stem.isEmpty()) { skipped += Skip(sheetName, rowNo, "题干为空"); continue }

            val rawAnswer = cell(ansCol)
            if (rawAnswer.isEmpty()) { skipped += Skip(sheetName, rowNo, "答案为空"); continue }

            val type = detectType(sheetName, cell(typeCol))
            if (type == null) { skipped += Skip(sheetName, rowNo, "无法识别题型"); continue }

            val options = parseOptions(cell(optCol), type)
            val answerTexts = AnswerResolver.resolve(type, options, rawAnswer)
            if (answerTexts.isEmpty()) {
                skipped += Skip(sheetName, rowNo, "答案[$rawAnswer]无法映射到选项文字")
                continue
            }

            questions += Question(
                type = type,
                stem = stem,
                options = options,
                answer = rawAnswer,
                answerTexts = answerTexts
            )
        }
        return Parsed(questions, skipped)
    }

    private fun detectType(sheetName: String, typeCell: String): QuestionType? = when {
        sheetName.contains("判断") || typeCell.contains("判断") -> QuestionType.JUDGE
        sheetName.contains("多选") || typeCell.contains("多选") -> QuestionType.MULTIPLE
        sheetName.contains("单选") || typeCell.contains("单选") -> QuestionType.SINGLE
        else -> null
    }

    fun parseOptions(raw: String, type: QuestionType): List<BankOption> {
        if (type == QuestionType.JUDGE) {
            if (raw.isEmpty()) return listOf(BankOption(null, "对"), BankOption(null, "错"))
            return raw.split('#')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { BankOption(null, it) }
        }
        return raw.split('#').mapNotNull { part ->
            val p = part.trim()
            if (p.isEmpty()) return@mapNotNull null
            val m = optionPrefix.matchEntire(p)
            if (m != null) BankOption(m.groupValues[1][0].uppercaseChar(), m.groupValues[2].trim())
            else BankOption(null, p)
        }
    }
}
