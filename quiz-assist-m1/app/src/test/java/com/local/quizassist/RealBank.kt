package com.local.quizassist

import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType

/**
 * 真实题库加载器：从测试资源 real_bank.tsv 读取。
 * 数据源：真机导出的 question_bank.db（含 WAL），177 题。
 */
object RealBank {

    private const val SEP = "\u001f"
    private const val NL = "\u0002"

    fun load(): List<Question> {
        val stream = RealBank::class.java.classLoader!!.getResourceAsStream("real_bank.tsv")
            ?: return emptyList()
        return stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() }.map { line ->
                val p = line.split(SEP)
                Question(
                    type = QuestionType.valueOf(p[1]),
                    stem = p[2].replace(NL, "\n"),
                    options = decodeOptions(p[3].replace(NL, "\n")),
                    answer = p[4],
                    answerTexts = p[5].replace(NL, "\n").split('\n').filter { it.isNotEmpty() }
                )
            }.toList()
        }
    }

    private fun decodeOptions(raw: String): List<BankOption> =
        raw.split('\n').filter { it.isNotEmpty() }.map { line ->
            val i = line.indexOf('\t')
            if (i < 0) BankOption(null, line)
            else BankOption(line.substring(0, i).firstOrNull(), line.substring(i + 1))
        }
}
