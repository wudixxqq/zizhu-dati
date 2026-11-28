package com.local.quizassist.data.import

import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType

/**
 * 明文题库格式解析器（用户提出的格式，答案直接写在题干后的括号里）：
 *
 * ```
 * 1.世界最高的山峰是(A)
 * A.珠穆朗玛峰
 * B.勃朗峰
 * C.汉科乌马山峰
 * D.腾格里峰
 *
 * 2.心肺复苏时胸外按压的深度为(B)
 * A.4-5cm
 * B.至少5cm
 * C.5-6cm
 *
 * 3.骨折伤员固定伤处力求稳妥牢固，要固定骨折的两端和上下两个关节。(对)
 * ```
 *
 * 规则：
 * - 题干行：可带序号（`1.` / `1、` / `1．`），行尾括号内是答案：
 *   字母(A/AB/ABC…) → 单选/多选；对/错 → 判断题；
 * - 选项行：`字母 + 分隔符(. 、 ． : :)` + 选项文字，按字母归属到上一道题；
 * - 空行或新的题干行表示上一题结束；一个题干占一行（多行题干请写成一行）；
 * - 缺答案标记、答案字母找不到对应选项的行会被跳过并给出原因。
 */
object BankTextParser {

    data class Skip(val line: Int, val reason: String)

    data class Result(
        val questions: List<Question>,
        val skipped: List<Skip>
    )

    /** 题干行尾的答案标记：如「(A)」「（AB）」「(对)」 */
    private val trailingAnswer = Regex("\\s*[（(]\\s*([A-Fa-f]{1,6}|[对错])\\s*[)）]\\s*$")

    /** 选项行：`A.` `A、` `A．` `A:` + 选项文字 */
    private val optionLine = Regex("^\\s*([A-Fa-f])\\s*[.、．:：]\\s*(.+)$")

    /** 题干行前缀的题号 */
    private val stemNumber = Regex("^\\s*\\d{1,3}\\s*[.、．]\\s*")

    fun parse(text: String): Result {
        val questions = mutableListOf<Question>()
        val skipped = mutableListOf<Skip>()

        var stem: String? = null
        var answerToken: String? = null
        var options = linkedMapOf<Char, String>()
        var stemLineNo = 0

        fun flush() {
            val s = stem
            val ans = answerToken
            if (s == null || ans == null) return
            val q = buildQuestion(s, ans, options)
            if (q == null) {
                skipped += Skip(stemLineNo, "题干「${s.take(18)}」无法解析答案「$ans」")
            } else {
                questions += q
            }
            stem = null
            answerToken = null
            options = linkedMapOf()
        }

        text.lines().forEachIndexed { idx, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) {
                flush()
                return@forEachIndexed
            }
            val opt = optionLine.matchEntire(line)
            if (opt != null && stem != null) {
                options[opt.groupValues[1].uppercase().first()] = opt.groupValues[2].trim()
                return@forEachIndexed
            }
            // 题干行
            flush()
            val body = stemNumber.replace(line, "")
            val m = trailingAnswer.find(body)
            stem = if (m != null) body.removeRange(m.range).trim() else body
            answerToken = m?.groupValues?.get(1)
            stemLineNo = idx + 1
            if (m == null) {
                skipped += Skip(idx + 1, "题干「${body.take(18)}」缺少答案标记（如 (A)）")
            }
        }
        flush()

        return Result(questions, skipped)
    }

    /** 由题干/答案标记/选项构造题目；无法构造返回 null */
    private fun buildQuestion(
        stem: String,
        answerToken: String,
        options: Map<Char, String>
    ): Question? {
        if (stem.isBlank()) return null

        // 判断题：对/错
        if (answerToken == "对" || answerToken == "错") {
            return Question(
                type = QuestionType.JUDGE,
                stem = stem,
                options = listOf(BankOption(null, "对"), BankOption(null, "错")),
                answer = answerToken,
                answerTexts = listOf(answerToken)
            )
        }

        // 单选/多选：答案字母必须都能在选项里找到
        val letters = answerToken.uppercase().toList()
        val answerTexts = letters.map { l ->
            options[l] ?: return null
        }
        val type = if (letters.size >= 2) QuestionType.MULTIPLE else QuestionType.SINGLE
        val bankOptions = options.entries.sortedBy { it.key }.map { (k, v) -> BankOption(k, v) }
        return Question(
            type = type,
            stem = stem,
            options = bankOptions,
            answer = letters.joinToString(""),
            answerTexts = answerTexts
        )
    }
}
